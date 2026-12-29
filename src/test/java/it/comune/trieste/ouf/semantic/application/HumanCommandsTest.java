package it.comune.trieste.ouf.semantic.application;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.authorization.TestAuthorization;
import it.comune.trieste.ouf.semantic.api.*;
import it.comune.trieste.ouf.semantic.api.ProposalCommandApi.Item;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.stream.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Wire examples from the owner controllers. The database boundary supplies deterministic rows.
 * Regenerate with -Dtest=HumanCommandsTest -DwriteHumanCommands=true test. */
class HumanCommandsTest {
  private static final String COMMAND="/api/semantic/v1/proposal-commands/";
  private static final String THS="/api/trusted-human/v1/semantic-approval-challenges/";
  private static final String CTX="a".repeat(64), ACTOR="fixture-human";
  private static final String CREATE="ouf.semantic.propose", VALIDATE="ouf.semantic.review.prepare",
      REVIEW="ouf.semantic.approval.request", READ="ouf.semantic.proposal.read", CARD="ouf.semantic.review";
  private static final UUID FIRST=id(100), NEXT=id(101), SET=id(102);
  private static final Path FILE=Path.of("src/test/resources/review-batch/human-commands.json");
  private final ObjectMapper json=new ObjectMapper().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
  private final ArrayNode cases=json.createArrayNode();
  private final JdbcClient db=mock(JdbcClient.class);
  private final List<ObjectNode> definitions=new ArrayList<>();
  private final List<Item> members=new ArrayList<>();
  private String latestReceipt;
  private final ReviewBatchCard cards=mock(ReviewBatchCard.class);
  private final ReviewBatchService writes=mock(ReviewBatchService.class);
  private final ReviewBatchLocks locks=mock(ReviewBatchLocks.class);
  private MockMvc mvc;
  private UUID batch=FIRST;
  private String hash;
  private int index;

  private static UUID id(int i) { return UUID.fromString("00000000-0000-4000-8000-%012d".formatted(i)); }
  private static String key(int i,String op) { return "csv1:"+id(99)+":"+id(i)+":"+op; }
  private static Timestamp time(int hour) { return Timestamp.from(Instant.parse("2026-12-29T%02d:00:00Z".formatted(hour))); }
  private static String digest(String value) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
  }

  private JdbcClient.StatementSpec sql(String fragment) {
    var statement=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    doReturn(statement).when(db).sql(contains(fragment));
    return statement;
  }

  // Run the production row mappers and result set extractors, including the anonymous PENDING projection.
  private static ResultSet cursor(List<Map<String,Object>> rows) {
    int[] at={-1};
    return mock(ResultSet.class,call->{
      var method=call.getMethod().getName();
      if(method.equals("next")) return ++at[0]<rows.size();
      if(!method.startsWith("get")) return RETURNS_DEFAULTS.answer(call);
      Object column=call.getArgument(0);
      var value=rows.get(at[0]).get(column);
      return switch(method) {
        case "getString" -> Objects.toString(value,null);
        case "getInt" -> ((Number)value).intValue();
        case "getLong" -> ((Number)value).longValue();
        default -> value;
      };
    });
  }

  @SuppressWarnings({"rawtypes","unchecked"})
  private void rows(String fragment,List<Map<String,Object>> rows) {
    var statement=sql(fragment);
    var result=mock(JdbcClient.ResultQuerySpec.class);
    when(statement.query()).thenReturn(result);
    when(result.listOfRows()).thenReturn(rows);
    if(rows.size()==1) when(result.singleRow()).thenReturn(rows.getFirst());
    when(statement.query(any(RowMapper.class))).thenAnswer(call->{
      RowMapper mapper=call.getArgument(0);
      var rs=cursor(rows);
      var values=new ArrayList<>();
      while(rs.next()) values.add(mapper.mapRow(rs,values.size()));
      var mapped=mock(JdbcClient.MappedQuerySpec.class);
      when(mapped.list()).thenReturn(values);
      when(mapped.optional()).thenReturn(values.stream().findFirst());
      return mapped;
    });
    when(statement.query(any(ResultSetExtractor.class))).thenAnswer(call->
        ((ResultSetExtractor)call.getArgument(0)).extractData(cursor(rows)));
  }

  @SuppressWarnings("unchecked")
  private <T> void scalar(String fragment,Class<T> type,T value) {
    var statement=sql(fragment);
    JdbcClient.MappedQuerySpec<T> result=mock(JdbcClient.MappedQuerySpec.class);
    when(statement.query(type)).thenReturn(result);
    when(result.single()).thenReturn(value);
  }

  private void setup() throws Exception {
    var config=new ReviewBatchProperties(true,100,Duration.ofHours(1),4096);
    var governance=new GovernanceService(db,json,locks,"");
    var rules=mock(TermGovernanceRules.class);
    var reads=new SemanticReadService(db,json,262144);
    var observations=new ProposalObservation(db,json,governance);
    var groups=new ReviewBatchObservation(db,json,config,governance);
    var decisions=new ReviewBatchGovernance(db,json,locks,governance,rules);
    var artifacts=new ArtifactService(db,json,reads,locks) {
      @Override public Map<String,Object> create(ArtifactApi.CreateArtifact body,String actor,String type,String correlation) {
        var result=new LinkedHashMap<>(super.create(body,actor,type,correlation));
        result.put("artifactId",id(10+index));
        result.put("revisionId",id(20+index));
        return result;
      }
    };
    var service=new ProposalCommandService(db,json,artifacts,new ValidationService(db,reads,json,rules),
        governance,null,null,writes,config,locks,observations,null);
    var actors=new TrustedActorResolver();
    mvc=MockMvcBuilders.standaloneSetup(new ProposalCommandApi(service,actors,observations,groups),
        new SemanticTrustedHumanApi(governance,null,actors,decisions,json,null),new SemanticPublishedTermsApi(reads,actors))
        .setControllerAdvice(new ProblemHandler())
        .setMessageConverters(new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter()).build();
    sql("insert into ouf_sem.semantic_artifact");
    sql("insert into ouf_sem.artifact_revision");
    sql("insert into ouf_sem.audit_event");
    rows("select a.semantic_id,rdf.content_bytes",List.of());
    rows("with proposed as",List.of());
    rows("select row_version,lifecycle_status",List.of(Map.of("row_version",0L,"lifecycle_status","DRAFT")));
    scalar("select encode(public.digest(convert_to(cast(:p",String.class,"b".repeat(64));
    var insert=sql("insert into ouf_sem.proposal_command_receipt");
    when(insert.update()).thenReturn(1);
    var update=sql("update ouf_sem.proposal_command_receipt");
    when(update.param(eq("r"),any(String.class))).thenAnswer(call->{
      latestReceipt=call.getArgument(1);
      return update;
    });
    var submissions=new ReviewBatchService(db,locks,config,cards,groups);
    when(writes.command(anyString(),eq(ACTOR),any(),anyString())).thenAnswer(call->{
      ProposalCommandApi.Review command=call.getArgument(2);
      if("SUBMIT".equals(command.batchAction())) {
        var submitted=submissions.command("tenant-a",ACTOR,command,"fixture");
        observe("UNDER_REVIEW",6);
        return submitted;
      }
      return batch;
    });
    // D-219. The domain is already published. Both quantities are integers.
    quantity("Posti per spettatori","posti","Numero di posti disponibili per gli spettatori");
    quantity("Numero di spogliatoi","spogliatoi","Numero di spogliatoi disponibili");
    define("VOCABULARY","Discipline sportive");
    var scheme=definitions.get(2).get("semanticId").asText();
    define("CONCEPT","Pallavolo").put("vocabularyRef",scheme).put("notation","D01");
    define("CONCEPT","Pallacanestro").put("vocabularyRef",scheme).put("notation","D02");
    define("PROPERTY","Disciplina").put("vocabularyRef",scheme);
  }

  private static String local(int i) { return "csv"+id(i).toString().replace("-",""); }
  private static final String NS="https://example.org/ouf/";
  private ObjectNode define(String type,String label) {
    var name=local(definitions.size());
    var body=json.createObjectNode().put("semanticId",NS+name).put("artifactType",type)
        .put("namespace",NS).put("localName",name).put("ownerRef","owner-ente").put("authorityRef","authority-ente")
        .put("semanticVersion","1.0.0");
    body.putObject("labels").put("it",label);
    definitions.add(body);
    var definition=body.putObject("definition");
    if("PROPERTY".equals(type)) definition.putArray("domainRefs").add(NS+"ImpiantoSportivo");
    return definition;
  }
  private void quantity(String label,String unit,String description) {
    var definition=define("PROPERTY",label).put("datatype","http://www.w3.org/2001/XMLSchema#integer").put("maxCardinality",1);
    definition.putObject("description").put("it",description);
    definition.putObject("unit").put("label",unit);
  }

  // PostgreSQL jsonb::text ordering and spaces for these documents with ASCII keys.
  private String stored(JsonNode value) {
    if(value.isArray()) return StreamSupport.stream(value.spliterator(),false).map(this::stored).collect(Collectors.joining(", ","[","]"));
    if(!value.isObject()) return value.toString();
    return value.properties().stream().map(Map.Entry::getKey).sorted(Comparator.comparingInt(String::length).thenComparing(k->k))
        .map(k->"\""+k+"\": "+stored(value.get(k))).collect(Collectors.joining(", ","{","}"));
  }
  private String fingerprint(int i) throws Exception {
    var term=definitions.get(i);
    return digest(stored(term.get("labels"))+"{}"+stored(term.get("definition")));
  }

  private JsonNode call(String name,String route,String key,Object body,int status,String... caps) throws Exception {
    var request=body==null?get(route):post(route);
    if(body!=null) request.contentType("application/json").content(json.writeValueAsBytes(body));
    if(key!=null) request.header("Idempotency-Key",key);
    var exchange=mvc.perform(request.with(r->{TestAuthorization.bind(r,ACTOR,"HUMAN",Set.of(caps));return r;})).andReturn();
    if(route.startsWith(COMMAND)) {
      var handler=(org.springframework.web.method.HandlerMethod)exchange.getHandler();
      assertEquals(caps[0],handler.getMethodAnnotation(SemanticCapability.class).value());
    }
    var response=exchange.getResponse();
    assertEquals(status,response.getStatus(),name+" "+response.getContentAsString());
    var result=json.readTree(response.getContentAsByteArray());
    var entry=cases.addObject().put("case",name).put("route",route).put("method",body==null?"GET":"POST");
    entry.set("requiredPermissions",json.valueToTree(caps));
    if(key!=null) entry.putObject("headers").put("Idempotency-Key",key);
    entry.set("body",body==null?NullNode.instance:json.readTree(exchange.getRequest().getContentAsByteArray()));
    entry.put("httpStatus",response.getStatus()).set("response",result);
    return result;
  }

  private JsonNode readReceipt(String name,String operation,String key,UUID revision,UUID group) throws Exception {
    var identity=new HashMap<String,Object>();
    identity.put("operation",operation);
    identity.put("revision",revision);
    identity.put("batch",group);
    rows("select operation,coalesce",List.of(identity));
    rows("select operation,result_json::text",List.of(Map.of("operation",operation,"result",latestReceipt)));
    return call(name,COMMAND+"read",key+":read",Map.of("commandKey",key),200,READ,
        switch(operation){case "CREATE"->CREATE;case "VALIDATE"->VALIDATE;default->REVIEW;});
  }

  private void draft(String name,ObjectNode body) throws Exception {
    rows("select r.row_version,case",List.of(Map.of("row_version",0L,"lifecycle_status","DRAFT")));
    var key=key(index,"C");
    var reply=call(name,COMMAND+"create",key,body,200,CREATE);
    var revision=UUID.fromString(reply.required("revisionId").asText());
    if(index==0) {
      replay("CREATE");
      assertEquals(reply,call("create-replay",COMMAND+"create",key,body,200,CREATE));
    }
    var read=readReceipt("read-"+name,"CREATE",key,revision,null);
    assertTrue(read.path("historicalSnapshot").asBoolean());
    assertEquals("DRAFT",read.path("state").asText());
    if(index==0) {
      call("read-unchanged",COMMAND+"read",key+":read",Map.of("commandKey",key,
          "expectedVersion",read.get("version")),200,READ,CREATE);
      rows("select r.row_version,case",List.of());
      assertEquals("UNKNOWN",readReceipt("read-historical-only","CREATE",key,revision,null).path("state").asText());
    }
  }

  private void replay(String operation) {
    rows("select operation,request_hash",List.of(Map.of("operation",operation,"request_hash","b".repeat(64),
        "result",latestReceipt)));
    when(db.sql("insert into ouf_sem.proposal_command_receipt").update()).thenReturn(0,1);
  }

  private void validateMember() throws Exception {
    var revision=id(20+index);
    var run=id(30+index);
    scalar("select ouf_sem.validate_revision",UUID.class,run);
    rows("select validation_run_id,revision_id,status",List.of(Map.of("validation_run_id",run,"revision_id",revision,
        "status","PASS","error_count",0,"warning_count",1,"validated_row_version",0L,
        "validated_content_hash",fingerprint(index),"validator_version","ouf-sem-validator/1.0",
        "created_by_subject",ACTOR,"created_at",time(8))));
    rows("from ouf_sem.validation_issue",List.of(new HashMap<>(Map.of("level","L2","rule_id","VAL-008",
        "severity","WARN","path","description","message","Descrizione mancante","details_json",Map.of()))));
    rows("select r.row_version,case",List.of(Map.of("row_version",0L,"lifecycle_status","DRAFT",
        "validation_status","PASS","validation_run_id",run)));
    var key=key(index,"V0");
    var body=Map.of("revisionId",revision,"expectedRowVersion",0);
    var reply=call("validate-"+index,COMMAND+"validate",key,body,200,VALIDATE);
    if(index==0) {
      replay("VALIDATE");
      assertEquals(reply,call("validate-replay",COMMAND+"validate",key,body,200,VALIDATE));
    }
    var read=readReceipt("read-validate-"+index,"VALIDATE",key,revision,null);
    assertEquals(reply.required("validation_run_id"),read.required("currentValidationRunId"));
    members.add(new Item(revision,read.required("rowVersion").longValue(),run));
  }

  private List<Map<String,Object>> itemRows(int count,boolean positions) {
    var rows=new ArrayList<Map<String,Object>>();
    for(int i=0;i<count;i++) {
      var term=definitions.get(i);
      var row=new HashMap<String,Object>();
      row.put("revision_id",id(20+i));
      row.put("artifact_type",term.get("artifactType").asText());
      row.put("semantic_id",term.get("semanticId").asText());
      row.put("validation_run_id",id(30+i));
      row.put("row_version",0L);
      if(positions) row.put("position",i+1);
      rows.add(row);
    }
    return rows;
  }

  private void observe(String state,int count) {
    var head=new HashMap<String,Object>();
    head.put("observed",state);
    head.put("context_ref",CTX);
    head.put("review_batch_id",batch);
    boolean card=!"COLLECTING".equals(state);
    if(card) head.put("expires_at",time(batch.equals(FIRST)?10:11));
    rows("select b.*,case",count==0?List.of():List.of(head));
    rows("select m.revision_id,m.position",itemRows(count,card));
  }

  private void prepare() throws Exception {
    rows("select operation,coalesce",List.of());
    call("read-not-found",COMMAND+"read",key(0,"C:read"),Map.of("commandKey",key(0,"C")),404,READ);
    observe("NONE",0);
    call("read-context",COMMAND+"read",key(99,"context"),Map.of("reviewContextRef",CTX),200,READ,REVIEW);
    for(index=0;index<6;index++) draft("create-"+index,definitions.get(index));
    for(index=0;index<6;index++) validateMember();
    for(index=0;index<6;index++) {
      observe("COLLECTING",index+1);
      var key=key(index,"A1");
      var add=Map.of("batchAction","ADD","reviewContextRef",CTX,"item",members.get(index));
      call(index==0?"open":"add-"+index,COMMAND+"review",key,add,200,REVIEW);
      if(index==0) readReceipt("read-add","REVIEW",key,null,batch);
    }
    var group=Map.of("reviewBatchId",batch,"itemsOffset",0);
    var page=call("read-collecting",COMMAND+"read",key(99,"COLLECTING0"),group,200,READ,REVIEW);
    var submit=Map.of("batchAction","SUBMIT","reviewBatchId",batch,"reviewContextRef",CTX,
        "expectedBatchVersion",page.required("version"),"requireComplete",true,"expectedItemCount",6,"expectedItems",members);
    rows("select state,context_ref",List.of(Map.of("state","COLLECTING","context_ref",CTX)));
    when(locks.lockMembers(FIRST)).thenReturn(6);
    var collection=sql("select revision_id,expected_row_version,validation_run_id");
    var mapped=mock(JdbcClient.MappedQuerySpec.class);
    when(collection.query(any(RowMapper.class))).thenReturn(mapped);
    when(mapped.list()).thenReturn(members);
    var changed=json.<ObjectNode>valueToTree(submit);
    ((ObjectNode)changed.at("/expectedItems/0")).put("revisionId",id(75).toString());
    call("submit-changed",COMMAND+"review",key(99,"changed"),changed,409,REVIEW);
    when(cards.prepare(FIRST,100)).thenReturn(new ReviewBatchCard.Prepared(5,"[]"),new ReviewBatchCard.Prepared(6,"[]"));
    call("submit-too-large",COMMAND+"review",key(99,"oversized"),submit,422,REVIEW);
    rows("reason,row_version as",List.of());
    rows("select ouf_sem.submit_review_batch",List.of(Map.of()));
    var submitted=call("submit",COMMAND+"review",key(99,"S1"),submit,200,REVIEW);
    replay("REVIEW");
    assertEquals(submitted,call("submit-replay",COMMAND+"review",key(99,"S1"),submit,200,REVIEW));
    readReceipt("read-submit","REVIEW",key(99,"S1"),null,batch);
    call("read-under-review",COMMAND+"read",key(99,"UNDER_REVIEW0"),group,200,READ,REVIEW);
  }

  private void duplicates() throws Exception {
    for(String status:List.of("ACTIVE","DRAFT")) {
      var body=definitions.getFirst().deepCopy().put("localName",local(index)).put("semanticId",NS+local(index));
      rows("with proposed as",List.of(Map.of("lifecycle_status",status,"created_by_subject","other",
          "semantic_id",NS+local(0),"revision_id",id(20))));
      draft("duplicate-"+("ACTIVE".equals(status)?"published":"pending"),body);
      if("DRAFT".equals(status)) assertEquals(json.readTree("{\"status\":\"PENDING\"}"),
          cases.get(cases.size()-1).at("/response/result/possibleDuplicates/0"));
      index++;
    }
  }

  private JsonNode card(String state,String outcome) throws Exception {
    var items=itemRows(6,true);
    int hour=batch.equals(FIRST)?9:10;
    rows("select b.tenant_id,b.review_batch_id",List.of(Map.of("tenant_id","tenant-a","review_batch_id",batch)));
    rows("select review_batch_id challenge_id",List.of(Map.of("challenge_id",batch,"target_content_hash",hash,
        "created_at",time(hour),"expires_at",time(hour+1),"status",state)));
    for(int i=0;i<6;i++) {
      var row=items.get(i);
      var term=definitions.get(i);
      var snapshot=json.createObjectNode().put("position",i+1).put("challengeId",id((hour==9?40:50)+i).toString())
          .put("revision_id",id(20+i).toString()).put("artifact_id",id(10+i).toString())
          .put("semantic_id",term.get("semanticId").asText()).put("artifact_type",term.get("artifactType").asText())
          .put("local_name",term.get("localName").asText()).put("namespace",term.get("namespace").asText())
          .put("owner_ref",term.get("ownerRef").asText()).put("authority_ref",term.get("authorityRef").asText())
          .put("revision_no",1).put("semantic_version","1.0.0").put("row_version",0);
      snapshot.set("label_json",term.get("labels"));
      snapshot.putObject("description_json");
      snapshot.set("definition_json",term.get("definition"));
      if(term.at("/definition/vocabularyRef").isTextual()) snapshot.putArray("dependsOnPositions").add(3);
      else snapshot.putArray("dependsOnPositions");
      snapshot.putArray("externalDependencies");
      row.put("snapshot",snapshot.toString());
      row.put("lifecycle_status",outcome==null?"UNDER_REVIEW":"APPROVED".equals(outcome)?"ACTIVE":"DRAFT");
      if(outcome!=null) {
        row.put("outcome",outcome);
        if("APPROVED".equals(outcome)) row.put("publication_set_id",SET);
        else row.put("comment","Controllare le definizioni proposte");
      }
    }
    rows("select i.submitted_content::text snapshot",items);
    return call("card-"+state+"-"+(outcome==null?batch:outcome),THS+batch,null,null,200,CARD);
  }

  private void decision(JsonNode card,String outcome) throws Exception {
    boolean approve="APPROVED".equals(outcome);
    var body=json.createObjectNode().put("expectedContentHash",card.required("target_content_hash").asText());
    var items=body.putArray("items");
    for(var row:card.required("items")) {
      var item=items.addObject().put("position",row.get("position").asInt())
          .put("revisionId",row.get("revision_id").asText()).put("decision",outcome);
      if(!approve) item.put("comment","Controllare le definizioni proposte");
    }
    rows("select * from ouf_sem.review_batch where",List.of(Map.of("state","UNDER_REVIEW","content_hash",hash)));
    var records=itemRows(6,true);
    for(var row:records) {
      row.put("bound",true);
      row.put("status","OPEN");
      row.put("lifecycle_status","UNDER_REVIEW");
      row.put("outcome",outcome);
      row.put("publication_set_id",SET);
      row.put("version","1.0.0");
      if(!"PROPERTY".equals(row.get("artifact_type")) || (NS+local(5)).equals(row.get("semantic_id")))
        row.put("scheme",NS+local(2));
    }
    rows("select i.position,i.revision_id,c.status",records);
    rows("select i.revision_id,a.artifact_type,case",records);
    rows("with choices as",List.of());
    scalar("select ouf_sem.decide_review_batch",Boolean.class,true);
    rows("select position,revision_id,outcome",records);
    rows("select s.publication_set_id,s.checksum",approve?List.of(Map.of("publication_set_id",SET,
        "checksum",digest(records.stream().map(r->r.get("semantic_id")+":"+r.get("revision_id")).sorted()
            .collect(Collectors.joining("|"))))):List.of());
    String[] permissions=approve?new String[]{"ouf.semantic.approve","ouf.semantic.publish"}:new String[]{"ouf.semantic.reject"};
    if(approve) {
      var wrong=body.deepCopy().put("expectedContentHash","0".repeat(64));
      call("stale-card",THS+batch+"/decision",null,wrong,412,permissions);
    }
    var result=call("decision-"+outcome,THS+batch+"/decision",null,body,200,permissions);
    assertEquals(6,result.required("items").size());
    if(approve) {
      rows("select * from ouf_sem.review_batch where",List.of(Map.of("state","EXPIRED")));
      call("decision-expired",THS+batch+"/decision",null,body,409,permissions);
    }
    card("DECIDED",outcome);
  }

  private void published() throws Exception {
    var data=itemRows(6,true);
    for(int i=0;i<6;i++) {
      var row=data.get(i);
      var term=definitions.get(i);
      row.put("publication_set_id",SET);
      row.put("lifecycle_status","ACTIVE");
      row.put("publisher",term.get("authorityRef").asText());
      row.put("semantic_version","1.0.0");
      row.put("label_it",term.at("/labels/it").asText());
      row.put("description_it",term.at("/definition/description/it").textValue());
      row.put("datatype",term.at("/definition/datatype").textValue());
      row.put("unit_label",term.at("/definition/unit/label").textValue());
      row.put("vocabulary_ref",term.at("/definition/vocabularyRef").textValue());
    }
    for(var selection:List.of(data,data.stream().filter(r->"PROPERTY".equals(r.get("artifact_type"))).toList())) {
      rows("select r.revision_id, a.semantic_id, a.artifact_type",selection);
      var ids=selection.stream().map(r->r.get("revision_id").toString()).collect(Collectors.joining(","));
      var result=call("published-"+selection.size(),"/api/trusted-human/v1/semantic-published-terms?revisionIds="+ids,
          null,null,200,CARD);
      assertEquals(selection.size(),result.required("terms").size());
    }
  }

  @Test void humanCommands() throws Exception {
    setup();
    prepare();
    var hashes=new StringJoiner("|");
    for(int i=0;i<6;i++) hashes.add((i+1)+":"+id(20+i)+":"+fingerprint(i));
    hash=digest(hashes.toString());
    var open=card("OPEN",null);
    // Mutually exclusive continuations of the same frozen card, not successive decisions.
    decision(open,"APPROVED");
    published();
    decision(open,"REJECTED");
    decision(open,"CHANGES_REQUESTED");
    card("EXPIRED",null);
    observe("EXPIRED",6);
    var expired=call("read-expired",COMMAND+"read",key(99,"EXPIRED0"),Map.of("reviewBatchId",FIRST,"itemsOffset",0),200,READ,REVIEW);
    batch=NEXT;
    observe("UNDER_REVIEW",6);
    var resubmit=Map.of("batchAction","RESUBMIT","reviewBatchId",FIRST,"reviewContextRef",CTX,
        "expectedBatchVersion",expired.required("version"),"requireComplete",true,"expectedItemCount",6,"expectedItems",members);
    call("resubmit",COMMAND+"review",key(99,"R1"),resubmit,200,REVIEW);
    card("OPEN",null);
    duplicates();
    var vector=json.createObjectNode().put("contract","ouf.semantic.human-commands.v1").put("actorType","HUMAN");
    vector.putArray("alternatives").add("APPROVED").add("REJECTED").add("CHANGES_REQUESTED").add("EXPIRED");
    vector.set("cases",cases);
    var canonical=json.writerWithDefaultPrettyPrinter().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
        .writeValueAsString(json.treeToValue(vector,Object.class)).replace("\r\n","\n")+"\n";
    if(Boolean.getBoolean("writeHumanCommands")) Files.writeString(FILE,canonical);
    assertEquals(digest(Files.readString(FILE).replace("\r\n","\n")),digest(canonical),
        "Human command contract changed. Inspect the responses before regenerating the fixture.");
  }
}
