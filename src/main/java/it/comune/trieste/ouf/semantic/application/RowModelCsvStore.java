package it.comune.trieste.ouf.semantic.application;

import static java.nio.charset.StandardCharsets.UTF_8;

import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.nio.ByteBuffer;
import java.security.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.UUID;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** One authorized assessment attempt at a time. Never hold a transaction over the gateway. */
final class RowModelCsvStore {
  private static final int LEASE = 30;
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final ObjectMapper ACTORS = new ObjectMapper().registerModule(new JavaTimeModule());
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final SecretKey key;
  private final Clock clock;
  private final String destination;

  RowModelCsvStore(JdbcTemplate db, TransactionTemplate tx, SecretKey key, Clock clock) {
    this(db, tx, key, clock, "");
  }

  RowModelCsvStore(JdbcTemplate db, TransactionTemplate tx, SecretKey key, Clock clock, String destination) {
    this.destination = destination;
    this.db = db;
    this.tx = tx;
    this.key = key;
    this.clock = clock;
  }

  record Cursor(int pages, long offset, int bytes) {}
  record Claim(String scope, String pin, UUID session, int attempt, Instant deadline, Cursor cursor) {}
  private record Stored(Claim claim, Checkpoint state, Instant next) {}
  record Delivery(Claim claim, Review review, byte[] body, PrincipalContext actor) {}

  // The checkpoint is the only lease and capacity reservation, also while delivering.
  // A sealed review with a stopped checkpoint is RECONCILE (see TABLE_DISCOVERY).
  enum Checkpoint {
    READING, PAUSED, BLOCKED, EXHAUSTED;

    boolean active() { return this == READING || this == PAUSED; }
    static final String ACTIVE = "state in ('READING','PAUSED')";
  }

  private Stored stored(java.sql.ResultSet rs, int index) throws java.sql.SQLException {
    return new Stored(new Claim(rs.getString("scope_hash"), rs.getString("snapshot_hash"),
        rs.getObject("session_id", UUID.class), rs.getInt("attempt"), rs.getTimestamp("deadline").toInstant(),
        new Cursor(rs.getInt("page_count"), rs.getLong("next_offset"), rs.getInt("byte_count"))),
        Checkpoint.valueOf(rs.getString("state")), rs.getTimestamp("next_at").toInstant());
  }

  private Timestamp now() { return Timestamp.from(clock.instant()); }

  private void requireKey() {
    if (key == null || !"AES".equals(key.getAlgorithm())) throw new SecurityException();
    byte[] material = key.getEncoded();
    if (material == null) throw new SecurityException();
    try {
      if (material.length != 32) throw new SecurityException();
    } finally {
      java.util.Arrays.fill(material, (byte) 0);
    }
  }

  private Stored lockCheckpoint(String scope) {
    db.query("select pg_advisory_xact_lock(hashtextextended('row-model-csv-admission',0))", rs -> {});
    var rows = db.query("""
        select * from ouf_sem.row_model_csv_checkpoint where scope_hash=? for update
        """, this::stored, scope);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  // Installed profiles have no Onboarding review. They share the same 32 slots.
  Claim open(String scope, String pin) {
    requireKey();
    var claim = tx.execute(status -> reserve(lockCheckpoint(scope), scope, pin));
    if (claim == null) throw new RowModelRemote.Stale();
    return claim;
  }

  private Claim reserve(Stored stored, String scope, String pin) {
    if (stored != null) return reclaim(stored, pin);
    if (db.queryForObject("select count(*) from ouf_sem.row_model_csv_checkpoint where " + Checkpoint.ACTIVE,
        Integer.class) >= 32) throw new RowModelGateway.Unavailable(Duration.ofSeconds(60));
    var start = clock.instant();
    var deadline = start.plus(Duration.ofHours(24));
    UUID session = UUID.randomUUID();
    if (db.update("""
        insert into ouf_sem.row_model_csv_checkpoint(scope_hash,snapshot_hash,session_id,state,attempt,next_at,deadline)
        values (?,?,?,'READING',1,?,?)
        """, scope, pin, session, Timestamp.from(start.plusSeconds(LEASE)), Timestamp.from(deadline)) != 1)
      throw new RowModelRemote.Stale();
    return new Claim(scope, pin, session, 1, deadline, new Cursor(0, 0, 0));
  }

  // Called with this checkpoint locked, for both HTTP re-entry and autonomous delivery.
  private Claim reclaim(Stored row, String pin) {
    var old = row.claim;
    String scope = old.scope;
    var start = clock.instant();
    var lease = Timestamp.from(start.plusSeconds(LEASE));
    if (!row.state.active()) throw new RowModelRemote.Stale();
    if (!old.pin.equals(pin)) {
      stop(scope, Checkpoint.BLOCKED);
      return null;
    }
    if (start.isBefore(row.next))
      throw new RowModelGateway.Unavailable(Duration.between(start, row.next));
    if (old.attempt >= 128 || start.plusSeconds(LEASE).isAfter(old.deadline)) {
      stop(scope, Checkpoint.EXHAUSTED);
      return null;
    }
    // Check custody before taking over a prefix. A mismatched replica must not
    // consume an attempt or cause the original worker's encrypted pages to be erased.
    var callbacks = db.queryForList("""
        select sealed from ouf_sem.row_model_csv_review where scope_hash=? and state='SENDING'
        """, byte[].class, scope);
    if (!callbacks.isEmpty()) java.util.Arrays.fill(crypt(old, -1, callbacks.getFirst(), false), (byte) 0);
    if (old.cursor.pages > 0) java.util.Arrays.fill(unseal(old, 0), (byte) 0);
    db.update("""
        update ouf_sem.row_model_csv_checkpoint set state='READING',attempt=attempt+1,next_at=? where scope_hash=?
        """, lease, scope);
    return new Claim(scope, pin, old.session, old.attempt + 1, old.deadline, old.cursor);
  }

  Delivery due() {
    return tx.execute(status -> {
      var rows = db.query("""
          select c.* from ouf_sem.row_model_csv_checkpoint c
          join ouf_sem.row_model_csv_review r using(scope_hash)
          where r.state='SENDING' and r.destination_hash=? and c.next_at<=? and c.%s
          order by c.next_at,c.scope_hash limit 1 for update of c skip locked
          """.formatted(Checkpoint.ACTIVE), this::stored, destination, now());
      if (rows.isEmpty()) return null;
      var row = rows.getFirst();
      try {
        var claim = reclaim(row, row.claim.pin);
        if (claim == null) return null;
        return delivery(claim);
      } catch (SecurityException invalid) {
        // Isolate an unauthenticatable payload instead of starving every later delivery.
        stop(row.claim.scope, Checkpoint.BLOCKED);
        return null;
      }
    });
  }

  private Delivery delivery(Claim claim) {
    return db.queryForObject("""
          select * from ouf_sem.row_model_csv_review where scope_hash=? and state='SENDING'
          """, (rs, i) -> {
            var review = new Review(rs.getString("practice_hash"), rs.getLong("expected_version"), rs.getLong("revision"),
                rs.getString("basis_hash"), claim.scope, rs.getString("pin_hash"), rs.getString("identity_hash"));
            try {
              var actor = ACTORS.readValue(crypt(claim, -2, rs.getBytes("sealed_actor"), false), PrincipalContext.class);
              return new Delivery(claim, review, crypt(claim, -1, rs.getBytes("sealed"), false), actor);
            } catch (java.io.IOException invalid) {
              throw new SecurityException();
            }
          }, claim.scope);
  }

  enum Phase { READING, SENDING, ACKED }

  // The only two changes of the immutable review. The checkpoint owns waits and stops.
  private enum Transition {
    SEAL(Phase.READING, Phase.SENDING), ACK(Phase.SENDING, Phase.ACKED);
    final Phase from, to;
    Transition(Phase from, Phase to) { this.from = from; this.to = to; }
  }

  private void transition(Claim claim, Review review, Transition event, byte[] body, byte[] actor, String receipt) {
    tx.executeWithoutResult(status -> {
      fence(claim, review, event.from);
      if (db.update("""
          update ouf_sem.row_model_csv_review set state=?,sealed=?,sealed_actor=?,destination_hash=?,receipt=cast(? as jsonb)
          where scope_hash=? and state=?
          """, event.to.name(), body, actor, actor == null ? null : destination, receipt, review.scope, event.from.name()) != 1)
        throw new RowModelRemote.Stale();
      if (event == Transition.ACK) complete(claim);
    });
  }
  record Review(String practice, long version, long revision, String basis, String scope, String pin, String identity) {}
  record Progress(Phase phase, Claim claim, byte[] body, String receipt) {}

  private Review head(String practice) {
    var rows = db.query("""
        select expected_version,revision,basis_hash,scope_hash,pin_hash,identity_hash from ouf_sem.row_model_csv_review
        where practice_hash=? order by expected_version desc limit 1
        """, (rs, i) -> new Review(practice, rs.getLong(1), rs.getLong(2), rs.getString(3),
            rs.getString(4), rs.getString(5), rs.getString(6)), practice);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private void fence(Claim claim, Review review, Phase phase) {
    if (!claim.scope.equals(review.scope)) throw new RowModelRemote.Stale();
    check(claim);
    // Only the head can create a result. From SEAL onwards Onboarding
    // deduplicates the original bytes by practice, expected version and digest.
    if (phase == Phase.SENDING) {
      if (!Boolean.TRUE.equals(db.queryForObject("""
          select exists(select 1 from ouf_sem.row_model_csv_review
            where scope_hash=? and practice_hash=? and expected_version=? and revision=?
            and basis_hash=? and pin_hash=? and identity_hash=? and state='SENDING')
          """, Boolean.class, review.scope, review.practice, review.version, review.revision,
          review.basis, review.pin, review.identity))) throw new RowModelRemote.Stale();
      return;
    }
    db.query("select pg_advisory_xact_lock(hashtextextended(?,0))", rs -> {}, review.practice);
    if (!review.equals(head(review.practice))) throw new RowModelRemote.Stale();
  }

  private void successor(Review last, Review review, long serial, com.fasterxml.jackson.databind.JsonNode change) {
    if (!last.identity.equals(review.identity)) throw new RowModelRemote.Stale();
    long steps = review.revision - last.revision;
    if (!change.isMissingNode()) {
      if (steps != 1 || change.path("previousRevision").asLong() != last.revision
          || !last.basis.equals(change.path("previousBasisHash").textValue())) throw new RowModelRemote.Stale();
    }
    if (steps == 1) return;
    // An unadmitted VERIFYING revision cannot have a receipt. Each skipped
    // revision needs a STALE transition, evidenced by the owner's pin serial.
    if (steps > (review.version - last.version) / 2 || last.pin.equals(review.pin)) throw new RowModelRemote.Stale();
    Long previous = db.queryForObject("""
        select pin_version from ouf_sem.row_model_csv_review where scope_hash=?
        """, Long.class, last.scope);
    if (previous == null || serial - previous < steps - 1) throw new RowModelRemote.Stale();
  }

  Progress admit(String tenant, Review review, String intent, com.fasterxml.jackson.databind.JsonNode change) {
    requireKey();
    var progress = tx.execute(status -> {
      // Same lock order as SEAL. ACK holds the checkpoint until its deletion commits.
      var stored = lockCheckpoint(review.scope);
      db.query("select pg_advisory_xact_lock(hashtextextended(?,0))", rs -> {}, review.practice);
      var serials = db.queryForList("""
          select pin_version from ouf_sem.row_model_pin_locator where tenant_id=? and pin_hash=? for share
          """, Long.class, tenant, review.pin);
      if (serials.size() != 1) throw new RowModelRemote.Stale();
      long serial = serials.getFirst();
      var last = head(review.practice);
      boolean replay = review.equals(last);
      if (replay) {
        var receipts = db.queryForList("""
            select receipt::text from ouf_sem.row_model_csv_review where scope_hash=? and state='ACKED'
            """, String.class, review.scope);
        if (!receipts.isEmpty()) return new Progress(Phase.ACKED, null, null, receipts.getFirst());
        // A missing lease on an unfinished review is never a fresh budget.
        if (stored == null) throw new RowModelRemote.Stale();
      } else if (last != null) {
        if (last.version >= review.version || last.revision >= review.revision) throw new RowModelRemote.Stale();
        successor(last, review, serial, change);
      }
      // A pre-upgrade prefix without a review can only resume its original intent.
      if (stored != null && !stored.claim.pin.equals(intent)) throw new RowModelRemote.Stale();
      var claim = reserve(stored, review.scope, intent);
      if (claim == null) return null;
      if (!replay) {
        if (db.update("""
            insert into ouf_sem.row_model_csv_review
            (practice_hash,expected_version,revision,basis_hash,scope_hash,pin_hash,identity_hash,state,pin_version)
            values(?,?,?,?,?,?,?,'READING',?)
            """, review.practice, review.version, review.revision, review.basis, review.scope, review.pin,
            review.identity, serial) != 1) throw new RowModelRemote.Stale();
        return new Progress(Phase.READING, claim, null, null);
      }
      return db.queryForObject("""
          select state,sealed,destination_hash from ouf_sem.row_model_csv_review where scope_hash=?
          """, (rs, i) -> {
            String target = rs.getString(3);
            if (target != null && !target.equals(destination)) throw new RowModelRemote.Stale();
            Phase phase = Phase.valueOf(rs.getString(1));
            return new Progress(phase, claim, phase == Phase.SENDING ? crypt(claim, -1, rs.getBytes(2), false) : null, null);
          }, review.scope);
    });
    // Commit the exhaustion recorded by reclaim before returning the conflict.
    if (progress == null) throw new RowModelRemote.Stale();
    return progress;
  }

  void sending(Claim claim, Review review, byte[] body) {
    sending(claim, review, body, null);
  }

  void sending(Claim claim, Review review, byte[] body, PrincipalContext actor) {
    byte[] encrypted = crypt(claim, -1, body, true);
    byte[] identity;
    try {
      identity = crypt(claim, -2, ACTORS.writeValueAsBytes(actor), true);
    } catch (java.io.IOException invalid) {
      throw new SecurityException();
    }
    transition(claim, review, Transition.SEAL, encrypted, identity, null);
  }

  void beforeSend(Claim claim, Review review) {
    tx.executeWithoutResult(status -> fence(claim, review, Phase.SENDING));
  }

  void acknowledge(Claim claim, Review review, String receipt) {
    transition(claim, review, Transition.ACK, null, null, receipt);
  }

  private static final String OWNED = """
       where scope_hash=? and snapshot_hash=? and session_id=? and attempt=? and state='READING' and next_at>? and deadline>?
      """;

  private void update(Claim claim, String assignment, Object value) {
    var time = now();
    if (db.update("update ouf_sem.row_model_csv_checkpoint set " + assignment + " " + OWNED,
        value, claim.scope, claim.pin, claim.session, claim.attempt, time, time) != 1) throw new RowModelRemote.Stale();
  }

  void check(Claim claim) {
    update(claim, "next_at=least(deadline,?)", Timestamp.from(clock.instant().plusSeconds(LEASE)));
  }

  byte[] load(Claim claim, int page) {
    check(claim);
    return unseal(claim, page);
  }

  private byte[] unseal(Claim claim, int page) {
    var sealed = db.queryForList("""
        select sealed from ouf_sem.row_model_csv_page where scope_hash=? and page_index=?
        """, byte[].class, claim.scope, page);
    if (sealed.size() != 1) throw new RowModelRemote.Stale();
    return crypt(claim, page, sealed.getFirst(), false);
  }

  private byte[] crypt(Claim claim, int page, byte[] input, boolean encrypt) {
    if (!encrypt && (input == null || input.length < 29)) throw new SecurityException();
    try {
      var nonce = new byte[12];
      if (encrypt) RANDOM.nextBytes(nonce);
      else ByteBuffer.wrap(input).get(nonce);
      var cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, nonce));
      cipher.updateAAD((claim.scope + "/" + claim.pin + "/" + claim.session + "/" + page).getBytes(UTF_8));
      if (page == -2) cipher.updateAAD(destination.getBytes(UTF_8));
      if (!encrypt) return cipher.doFinal(input, nonce.length, input.length - nonce.length);
      var ciphertext = cipher.doFinal(input);
      return ByteBuffer.allocate(nonce.length + ciphertext.length).put(nonce).put(ciphertext).array();
    } catch (GeneralSecurityException invalid) {
      throw new SecurityException();
    }
  }

  void append(Claim claim, Cursor before, long next, byte[] page) {
    var sealed = crypt(claim, before.pages, page, true);
    tx.executeWithoutResult(status -> {
      var time = now();
      if (db.update("""
          update ouf_sem.row_model_csv_checkpoint set page_count=page_count+1,next_offset=?,
          byte_count=byte_count+?,next_at=least(deadline,?)
          """ + OWNED + " and page_count=? and next_offset=? and byte_count=?",
          next, page.length, Timestamp.from(clock.instant().plusSeconds(LEASE)), claim.scope, claim.pin,
          claim.session, claim.attempt, time, time, before.pages, before.offset, before.bytes) != 1)
        throw new RowModelRemote.Stale();
      db.update("insert into ouf_sem.row_model_csv_page(scope_hash,page_index,sealed) values(?,?,?)",
          claim.scope, before.pages, sealed);
    });
  }

  void complete(Claim claim) {
    var time = now();
    if (db.update("delete from ouf_sem.row_model_csv_checkpoint " + OWNED,
        claim.scope, claim.pin, claim.session, claim.attempt, time, time) != 1) throw new RowModelRemote.Stale();
  }

  <T> T attempt(Claim claim, java.util.function.Supplier<T> work) {
    try {
      return work.get();
    } catch (RuntimeException failure) {
      var delay = RowModelFailure.retryAfter(failure);
      if (delay != null) throw new RowModelGateway.Unavailable(pause(claim, delay));
      block(claim);
      throw failure;
    }
  }

  Duration pause(Claim claim, Duration requested) {
    var delay = RowModelFailure.backoff(claim.attempt);
    if (requested.compareTo(delay) > 0) delay = requested;
    var at = clock.instant();
    if (claim.attempt == 128 || delay.compareTo(Duration.between(at, claim.deadline.minusSeconds(LEASE))) > 0) {
      stop(claim, Checkpoint.EXHAUSTED);
      throw new RowModelRemote.Stale();
    }
    update(claim, "state='PAUSED',next_at=?", Timestamp.from(at.plus(delay)));
    return delay;
  }

  private void stop(String scope, Checkpoint state) {
    if (state.active() || db.update("update ouf_sem.row_model_csv_checkpoint set state=? where scope_hash=? and "
        + Checkpoint.ACTIVE, state.name(), scope) != 1)
      throw new RowModelRemote.Stale();
    // RECONCILE retains the encrypted callback, prefix and incident budget.
    db.update("""
        delete from ouf_sem.row_model_csv_page where scope_hash=? and not exists
        (select 1 from ouf_sem.row_model_csv_review where scope_hash=? and state='SENDING')
        """, scope, scope);
  }

  void block(Claim claim) { stop(claim, Checkpoint.BLOCKED); }

  private void stop(Claim claim, Checkpoint state) {
    tx.executeWithoutResult(status -> {
      check(claim);
      stop(claim.scope, state);
    });
  }

  int paused() {
    return db.queryForObject("""
        select count(*) from ouf_sem.row_model_csv_checkpoint where state='PAUSED'
        """, Integer.class);
  }

  int stopped() {
    return db.queryForObject("""
        select count(*) from ouf_sem.row_model_csv_checkpoint where state in ('EXHAUSTED','BLOCKED')
        """, Integer.class);
  }

  void expire() {
    // The previous version stopped a review for any database failure. Within its window, resume it: a callback
    // kept its pages, an unfinished reading lost them and starts again.
    db.update("""
        update ouf_sem.row_model_csv_checkpoint c set state='PAUSED',database_failure=false,
          page_count=case when kept then page_count else 0 end,next_offset=case when kept then next_offset else 0 end,
          byte_count=case when kept then byte_count else 0 end
        from (select s.scope_hash,exists(select 1 from ouf_sem.row_model_csv_page p where p.scope_hash=s.scope_hash) as kept
              from ouf_sem.row_model_csv_checkpoint s) pages
        where pages.scope_hash=c.scope_hash and c.state='BLOCKED' and c.database_failure and c.deadline>?
        """, now());
    tx.executeWithoutResult(status -> db.queryForList("""
        select scope_hash from ouf_sem.row_model_csv_checkpoint
        where %s and deadline<=? for update skip locked
        """.formatted(Checkpoint.ACTIVE), String.class, now()).forEach(scope -> stop(scope, Checkpoint.EXHAUSTED)));
  }
}
