package it.comune.trieste.ouf.semantic.application;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Database-wide admission fence. No database lock spans a provider call. */
final class DiscoveryFrame {
  static final String DENIED="SEM_DISCOVERY_FRAME_NOT_DRAINED";
  enum State { ACTIVE, DRAINING, DRAINED, DRAIN_FAILED }
  record Gate(State state,long generation,boolean urgent,boolean local) {
    boolean runnable(){return local && (state==State.ACTIVE || state==State.DRAINING);}
  }

  private final JdbcClient db;
  private final String digest;
  private final AtomicReference<Long> boundGeneration=new AtomicReference<>();

  DiscoveryFrame(JdbcClient db,String digest){
    this.db=db;
    this.digest=digest;
  }

  String digest(){return digest;}

  // Observation only. A probe must never bind a control-only successor or
  // revive a replaced process, even when the new digest is identical.
  String readinessFailure(){
    Long bound=boundGeneration.get();
    if(bound==null)return null;
    var current=db.sql("select generation from ouf_sem.discovery_frame").query(Long.class).optional();
    if(current.isEmpty())return "SEM_DISCOVERY_FRAME_MISSING";
    return bound.equals(current.get()) ? null : "SEM_DISCOVERY_GENERATION_CHANGED_RESTART_REQUIRED";
  }

  long producer(){
    Gate gate=start();
    if(gate.state()!=State.ACTIVE)throw new ArtifactService.Conflict(DENIED);
    return gate.generation();
  }

  // Flyway reserves LEGACY for outstanding predecessor work. Concurrent first
  // starts can create only one generation zero, never rewrite an existing frame.
  private void bootstrap(){
    db.sql("""
        insert into ouf_sem.discovery_frame(configuration_digest)
        select ? where not exists(select from ouf_sem.discovery_frame)
          and ouf_sem.discovery_quiescent()
        on conflict(singleton) do nothing
        """).param(digest).update();
  }

  void initialize(){
    retireExecutions();
    bootstrap();
    // A control-only successor may inspect the outgoing frame before activation.
    db.sql("""
        select generation from ouf_sem.discovery_frame
        where configuration_digest=? and state in ('ACTIVE','DRAINING') for share
        """).param(digest).query(Long.class).optional().ifPresent(g->boundGeneration.compareAndSet(null,g));
  }

  // The caller holds this shared fence through INSERT or through claim + registration.
  Gate start(){
    if(boundGeneration.get()==null)bootstrap();
    return enter();
  }

  Gate enter(){
    return db.sql("""
        select ouf_sem.discovery_frame_state(f),generation,urgent,configuration_digest
        from ouf_sem.discovery_frame f for share
        """).query((rs,n)->{
          var gate=new Gate(State.valueOf(rs.getString(1)),rs.getLong(2),rs.getBoolean(3),digest.equals(rs.getString(4)));
          if(gate.state()==State.DRAINED || gate.state()==State.DRAIN_FAILED && !gate.urgent())return gate;
          String current=rs.getString(4);
          if(!gate.local()){
            if(gate.state()!=State.ACTIVE && "LEGACY".equals(current))return gate;
            throw new ArtifactService.Conflict(DENIED);
          }
          boundGeneration.compareAndSet(null,gate.generation());
          if(boundGeneration.get()!=gate.generation())throw new ArtifactService.Conflict(DENIED);
          return gate;
        }).optional().orElseThrow(()->new ArtifactService.Conflict(DENIED));
  }

  static boolean executionAllowed(JdbcClient db){
    return db.sql("""
        select configuration_digest<>'LEGACY' and ouf_sem.discovery_frame_state(f) in ('ACTIVE','DRAINING')
        from ouf_sem.discovery_frame f for share
        """).query(Boolean.class).single();
  }

  static void requireExecution(JdbcClient db){
    if(!executionAllowed(db))throw new JobDiscoveryTraffic.Stale();
  }

  void register(UUID execution,DiscoveryRecovery.Job job,long generation){
    db.sql("""
        insert into ouf_sem.discovery_execution(execution_id,request_id,worker_generation,frame_generation)
        values(?,?,?,?)
        """).param(execution).param(job.id()).param(job.generation()).param(generation).update();
  }

  void stopped(UUID execution){
    db.sql("delete from ouf_sem.discovery_execution where execution_id=? and stopped_by_decision is null")
        .param(execution).update();
  }

  // The job row serializes this proof with claim, cancellation and completion.
  // Never infer expiry from the age of the marker, or touch archived evidence.
  void retireExecutions(){
    db.sql("""
        with retired as (
          select x.execution_id from ouf_sem.discovery_execution x
          join ouf_sem.discovery_request r using(request_id)
          where x.stopped_by_decision is null and (
            x.worker_generation<r.worker_generation or
            (x.worker_generation=r.worker_generation and
              (r.lease_until<=clock_timestamp() or (r.lease_until is null and r.state<>'RUNNING'))))
          order by x.execution_id limit 64 for update of r,x skip locked
        )
        delete from ouf_sem.discovery_execution x using retired
        where x.execution_id=retired.execution_id and x.stopped_by_decision is null
        """).update();
  }

  // Recheck under an exclusive fence in a fresh statement, after all competing
  // producer/claim transactions have committed. Never certify after timeout.
  void progress(DiscoveryRecovery recovery,long expected){
    var frames=db.sql("""
        select generation,urgent from ouf_sem.discovery_frame
        where generation=? and (state='DRAINING' or (state='DRAIN_FAILED' and urgent))
        for update skip locked
        """).param(expected).query().listOfRows();
    if(frames.isEmpty())return;
    if(db.sql("""
        update ouf_sem.discovery_frame set state='DRAIN_FAILED'
        where state='DRAINING' and deadline<=clock_timestamp()
        """).update()!=0)return;
    var row=frames.getFirst();
    long generation=((Number)row.get("generation")).longValue();
    db.sql("select ouf_sem.reconcile_discovery_slots()").query().singleRow();
    recovery.retireOne();
    recovery.expireOne();
    recovery.reconcileDeferred();
    recovery.terminalOne(generation,Boolean.TRUE.equals(row.get("urgent")));
    db.sql("""
        update ouf_sem.discovery_frame set state='DRAINED'
        where ouf_sem.discovery_quiescent() and (urgent or deadline>clock_timestamp())
        """).update();
  }
}
