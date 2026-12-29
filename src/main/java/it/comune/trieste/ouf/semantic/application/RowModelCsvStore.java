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
  private static final int LEASE = OwnerDeadline.CALLBACK_LEASE_SECONDS;
  private static final Duration WINDOW = Duration.ofHours(24);
  private static final int ATTEMPTS = 128;
  // Until V39 the intent was a bare hash that included the whole permission policy. Nobody can tell such a stop
  // from a true one, so each of those rows gets one more verification, with every check. INHERITED marks the sealed
  // callbacks that had it: their body already carries the catalog, the generation and the basis to compare.
  private static final String CURRENT = "v2:", INHERITED = "inherited:";
  private static final String BARE = "snapshot_hash like 'sha256:%'";
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final ObjectMapper ACTORS = new ObjectMapper().registerModule(new JavaTimeModule());
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final SecretKey key;
  private final Clock clock;
  private final String destination;
  final CsvReaderRecovery readers;

  RowModelCsvStore(JdbcTemplate db, TransactionTemplate tx, SecretKey key, Clock clock) {
    this(db, tx, key, clock, "");
  }

  /** Two million cells, the contract, with 64 bytes each. */
  static final int MAX_BYTES = 128 << 20;
  /** The most bytes of pages for one file. */
  private final int maxBytes;

  RowModelCsvStore(JdbcTemplate db, TransactionTemplate tx, SecretKey key, Clock clock, String destination) {
    this(db, tx, key, clock, destination, MAX_BYTES);
  }

  RowModelCsvStore(JdbcTemplate db, TransactionTemplate tx, SecretKey key, Clock clock, String destination, int maxBytes) {
    if (maxBytes < RowModelRemote.LIMIT || maxBytes > 1 << 30) throw new IllegalArgumentException("CSV_MAX_BYTES");
    this.maxBytes = maxBytes;
    this.destination = destination;
    readers = new CsvReaderRecovery(db, tx, clock, destination);
    this.db = db;
    this.tx = tx;
    this.key = key;
    this.clock = clock;
  }

  void requireSize(int bytes) { if (bytes > maxBytes) throw new RowModelRemote.TooLarge(); }

  record Cursor(int pages, long offset, int bytes) {}
  record Claim(String scope, String pin, UUID session, int attempt, Instant deadline, Cursor cursor, boolean daily) {
    Claim(String scope, String pin, UUID session, int attempt, Instant deadline, Cursor cursor) {
      this(scope,pin,session,attempt,deadline,cursor,false);
    }
    boolean typed() { return pin.startsWith(CsvReaderRecovery.PREFIX); }
    String stateColumn() { return typed() ? "reader_state" : "state"; }
    boolean bare() { return pin.startsWith("sha256:"); }
    boolean inherited() { return pin.startsWith(INHERITED); }
    // The intent the pages and the callback were sealed with.
    private String sealedPin() { return inherited() ? pin.substring(INHERITED.length()) : pin; }
  }
  private record Stored(Claim claim, Checkpoint state, Instant next) {}
  record Delivery(Claim claim, Review review, byte[] body, PrincipalContext actor) {}

  static String intent(com.fasterxml.jackson.databind.JsonNode content) { return CURRENT + RowModelJson.hash(content); }

  // The checkpoint is the only lease and capacity reservation, also while delivering.
  // Only READY renews a budget. A slow attempt keeps the exhausted window open.
  // SUPERSEDED retains the evidence and can never be claimed again.
  // A sealed review with a stopped checkpoint is RECONCILE (see TABLE_DISCOVERY).
  enum Checkpoint {
    READING, PAUSED, BLOCKED, EXHAUSTED, READY, SUPERSEDED;

    boolean renewReader(Claim old, Instant now) {
      return switch (this) {
        case SUPERSEDED, BLOCKED -> throw new RowModelRemote.Stale();
        case EXHAUSTED -> throw new RowModelGateway.Unavailable(RowModelFailure.SLOW);
        case READY -> true;
        case READING, PAUSED -> {
          if (CsvReaderRecovery.exhausted(old, now)) throw new RowModelGateway.Unavailable(RowModelFailure.SLOW);
          yield false;
        }
      };
    }

    boolean active() { return this == READING || this == PAUSED; }
    static final String ACTIVE = "state in ('READING','PAUSED')";
    // Past the growing delays a review may wait for a person for days, or the recipient may ask for hours.
    // Neither takes the place of the others.
    static final String WORKING = """
        (coalesce(reader_state,state)='READING' and (not reader_daily or next_at>observed_at)
         or coalesce(reader_state,state)='PAUSED' and deadline>observed_at
             and next_at<=observed_at + interval '15 minutes' and attempt<
        """
        + RowModelFailure.DELAYS.length + ")";
  }

  private Stored stored(java.sql.ResultSet rs, int index) throws java.sql.SQLException {
    String reader = rs.getString("reader_state");
    return new Stored(new Claim(rs.getString("scope_hash"), rs.getString("snapshot_hash"),
        rs.getObject("session_id", UUID.class), rs.getInt("attempt"), rs.getTimestamp("deadline").toInstant(),
        new Cursor(rs.getInt("page_count"), rs.getLong("next_offset"), rs.getInt("byte_count")), rs.getBoolean("reader_daily")),
        Checkpoint.valueOf(reader == null ? rs.getString("state") : reader),
        rs.getTimestamp("next_at").toInstant());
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

  boolean readerCapacity() {
    requireKey();
    return db.queryForObject("""
        select count(*) from ouf_sem.row_model_csv_checkpoint cross join (select ?::timestamptz as observed_at) t
        where
        """ + Checkpoint.WORKING, Integer.class, now()) < 32;
  }

  private Claim reserve(Stored stored, String scope, String pin) {
    if (stored != null) return reclaim(stored, pin, true);
    if (!readerCapacity()) throw new RowModelGateway.Unavailable(Duration.ofSeconds(60));
    var start = clock.instant();
    var deadline = start.plus(WINDOW);
    UUID session = UUID.randomUUID();
    boolean typed = pin.startsWith(CsvReaderRecovery.PREFIX);
    if (db.update("""
        insert into ouf_sem.row_model_csv_checkpoint
          (scope_hash,snapshot_hash,session_id,state,reader_state,reader_destination,attempt,next_at,deadline)
        values (?,?,?,?,?,?,1,?,?)
        """, scope, pin, session, typed ? "BLOCKED" : "READING", typed ? "READING" : null,
        typed ? destination : null, Timestamp.from(start.plusSeconds(LEASE)), Timestamp.from(deadline)) != 1)
      throw new RowModelRemote.Stale();
    return new Claim(scope, pin, session, 1, deadline, new Cursor(0, 0, 0));
  }

  // Called with this checkpoint locked, for both HTTP re-entry and autonomous delivery.
  private Claim reclaim(Stored row, String pin, boolean codelists) {
    var old = row.claim;
    String scope = old.scope;
    var start = clock.instant();
    if (row.state == Checkpoint.SUPERSEDED || row.state == Checkpoint.BLOCKED && !old.bare())
      throw new RowModelRemote.Stale();
    if (old.typed() != pin.startsWith(CsvReaderRecovery.PREFIX) || old.typed() && !old.pin.equals(pin))
      throw new RowModelRemote.Stale();
    if (!old.pin.equals(pin) && !old.bare() && !old.inherited()) {
      if (!row.state.active()) throw new RowModelRemote.Stale();
      stop(scope, Checkpoint.BLOCKED);
      return null;
    }
    if (start.isBefore(row.next))
      throw new RowModelGateway.Unavailable(Duration.between(start, row.next));
    // A crashed slow attempt keeps its fence until the next quarter-hour.
    if (old.daily && row.state == Checkpoint.READING && start.isBefore(old.deadline))
      throw new RowModelGateway.Unavailable(Duration.between(start, old.deadline));
    boolean renewed = old.typed() && !old.daily && row.state.renewReader(old, start);
    // Check custody before taking over a prefix. A mismatched replica must not
    // consume an attempt or cause the original worker's encrypted pages to be erased.
    var callbacks = db.queryForList("""
        select sealed from ouf_sem.row_model_csv_review where scope_hash=? and state='SENDING'
        """, byte[].class, scope);
    boolean sealed = !callbacks.isEmpty();
    if (sealed) {
      byte[] body = crypt(old, -1, callbacks.getFirst(), false);
      try {
        if (!codelists && RowModelJson.extended(RowModelJson.read(body).path("model"))) {
          db.update("update ouf_sem.row_model_csv_checkpoint set requires_codelist=true where scope_hash=?", scope);
          return null;
        }
      } catch (IllegalArgumentException malformed) {
        throw new SecurityException();
      } finally {
        java.util.Arrays.fill(body, (byte) 0);
      }
    }
    // A stop erased the pages of a reading, and the prefix of another intent cannot be trusted.
    boolean restart = !old.typed() && !sealed && (!row.state.active() || !old.pin.equals(pin));
    if (!sealed && !restart && old.cursor.pages > 0) java.util.Arrays.fill(unseal(old, 0), (byte) 0);
    // The window bounds the counter, not the verification. The new one keeps the slowest pace reached.
    boolean renew = old.attempt >= ATTEMPTS || !start.isBefore(old.deadline);
    int attempt = old.daily ? old.attempt : renewed ? 1 :
        (renew ? Math.min(old.attempt, RowModelFailure.DELAYS.length) : old.attempt) + 1;
    var deadline = old.daily ? start.plus(RowModelFailure.SLOW) : renew || renewed ? start.plus(WINDOW) : old.deadline;
    var session = restart ? UUID.randomUUID() : old.session;
    var cursor = restart ? new Cursor(0, 0, 0) : old.cursor;
    String next = !sealed ? pin : old.bare() ? INHERITED + old.pin : old.pin;
    if (restart) db.update("delete from ouf_sem.row_model_csv_page where scope_hash=?", scope);
    if (db.update("""
        update ouf_sem.row_model_csv_checkpoint set %s='READING',database_failure=false,
          snapshot_hash=?,session_id=?,attempt=?,next_at=?,deadline=?,page_count=?,next_offset=?,byte_count=?
        where scope_hash=? and %s=?
        """.formatted(old.stateColumn(),old.stateColumn()), next, session, attempt, Timestamp.from(start.plusSeconds(LEASE)),
        Timestamp.from(deadline), cursor.pages, cursor.offset, cursor.bytes, scope, row.state.name()) != 1)
      throw new RowModelRemote.Stale();
    return new Claim(scope, next, session, attempt, deadline, cursor, old.daily);
  }

  Delivery due() { return due(true); }

  Delivery due(boolean codelists) { return due(codelists, false); }

  Delivery due(boolean codelists, boolean typed) {
    // Bound legacy classification per tick. Commit each skip before looking for another lease.
    for (int scanned = 0; scanned < 32; scanned++) {
      var result = tx.execute(status -> poll(codelists, typed));
      if (result == null) return null;
      if (!result.skipped()) return result.delivery();
    }
    return null;
  }

  private record Poll(Delivery delivery, boolean skipped) {}

  private Poll poll(boolean codelists, boolean typed) {
    var rows = db.query("""
        select c.* from ouf_sem.row_model_csv_checkpoint c
        join ouf_sem.row_model_csv_review r using(scope_hash)
        where r.state='SENDING' and r.destination_hash=? and c.next_at<=?
          and (? or not c.requires_codelist)
          and (c.state<>'BLOCKED' or c.%s or (? and
            (c.reader_state='READY'
              or c.reader_daily and (c.reader_state='EXHAUSTED' or c.reader_state='READING' and c.deadline<=?)
              or not c.reader_daily and c.reader_state in ('READING','PAUSED') and c.attempt<128 and c.deadline>?)))
        order by c.next_at,c.scope_hash limit 1 for update of c skip locked
        """.formatted(BARE), this::stored, destination, now(), codelists, typed, now(), now());
    if (rows.isEmpty()) return null;
    var row = rows.getFirst();
    try {
      var claim = reclaim(row, row.claim.pin, codelists);
      if (claim == null) return new Poll(null, true);
      return new Poll(delivery(claim), false);
    } catch (SecurityException invalid) {
      // Isolate an unauthenticatable payload instead of starving every later delivery.
      db.update("""
          update ouf_sem.row_model_csv_checkpoint set %s='BLOCKED',database_failure=false,
            snapshot_hash=case when %s then ?||snapshot_hash else snapshot_hash end where scope_hash=?
          """.formatted(row.claim.stateColumn(), BARE), INHERITED, row.claim.scope);
      return null;
    }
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
      if (claim.typed() && !review.equals(head(review.practice))) throw new RowModelRemote.Stale();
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
    // revision takes two transitions of the owner, VERIFYING and STALE, counted
    // by its version. The catalog need not have moved: the permissions or the
    // proofs of the columns can go out of date on the same pin. A pin that did
    // move must be newer than the last one admitted.
    if (steps > (review.version - last.version) / 2) throw new RowModelRemote.Stale();
    Long previous = db.queryForObject("""
        select pin_version from ouf_sem.row_model_csv_review where scope_hash=?
        """, Long.class, last.scope);
    if (previous == null || (last.pin.equals(review.pin) ? serial != previous : serial <= previous))
      throw new RowModelRemote.Stale();
  }

  Progress admit(String tenant, Review review, String intent, com.fasterxml.jackson.databind.JsonNode change) {
    return admit(tenant, review, intent, change, null);
  }

  Progress admit(String tenant, Review review, String intent, com.fasterxml.jackson.databind.JsonNode change, UUID model) {
    requireKey();
    var progress = tx.execute(status -> {
      // Same lock order as SEAL. ACK holds the checkpoint until its deletion commits.
      var stored = lockCheckpoint(review.scope);
      // The admission lock serializes changes of head. Lock its reader before
      // the practice lock, in the same order used by a concurrent SEAL.
      var last = head(review.practice);
      boolean replay = review.equals(last);
      var previous = last == null || replay ? null : readers.lockState(last.scope);
      if (previous != null && !intent.startsWith(CsvReaderRecovery.PREFIX)) throw new RowModelRemote.Stale();
      db.query("select pg_advisory_xact_lock(hashtextextended(?,0))", rs -> {}, review.practice);
      var serials = db.queryForList("""
          select pin_version from ouf_sem.row_model_pin_locator where tenant_id=? and pin_hash=? for share
          """, Long.class, tenant, review.pin);
      if (serials.size() != 1) throw new RowModelRemote.Stale();
      long serial = serials.getFirst();
      if (model != null && db.update("""
          update ouf_sem.csv_reader_practice set analysis_id=? where pin_hash=?
            and (analysis_id is null or analysis_id=?)
          """, model, review.pin, model) != 1) throw new RowModelRemote.Stale();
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
        if (previous != null) readers.supersede(last.scope, previous);
      }
      // A prefix can only resume its original intent.
      if (stored != null && !stored.claim.pin.equals(intent) && !stored.claim.bare() && !stored.claim.inherited())
        throw new RowModelRemote.Stale();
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
    // Commit the stop recorded by reclaim before returning the conflict.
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
       where scope_hash=? and snapshot_hash=? and session_id=? and attempt=? and deadline=? and coalesce(reader_state,state)='READING' and next_at>?
      """;

  private void update(Claim claim, String assignment, Object value) {
    var time = now();
    if (db.update("update ouf_sem.row_model_csv_checkpoint set " + assignment + " " + OWNED,
        value, claim.scope, claim.pin, claim.session, claim.attempt, Timestamp.from(claim.deadline), time) != 1) throw new RowModelRemote.Stale();
  }

  void check(Claim claim) {
    if (claim.typed() && !clock.instant().isBefore(claim.deadline))
      throw new RowModelGateway.Unavailable(Duration.ZERO, "WINDOW_ENDED");
    update(claim, "next_at=?", Timestamp.from(clock.instant().plusSeconds(LEASE)));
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

  byte[] material(String context, byte[] input, boolean encrypt) {
    return crypt("codelist-exchange-v1/" + context, true, input, encrypt);
  }

  record PendingVerification(byte[] request, PrincipalContext actor) {}

  byte[] sealVerification(String operation, byte[] request, PrincipalContext actor) {
    try {
      return crypt("codelist-v1/" + operation, true,
          ACTORS.writeValueAsBytes(new PendingVerification(request, actor)), true);
    } catch (java.io.IOException invalid) { throw new SecurityException(); }
  }

  PendingVerification verification(String operation, byte[] sealed) {
    try {
      return ACTORS.readValue(crypt("codelist-v1/" + operation, true, sealed, false), PendingVerification.class);
    } catch (java.io.IOException invalid) { throw new SecurityException(); }
  }

  private byte[] crypt(Claim claim, int page, byte[] input, boolean encrypt) {
    return crypt(claim.scope + "/" + claim.sealedPin() + "/" + claim.session + "/" + page,
        page == -2, input, encrypt);
  }

  private byte[] crypt(String context, boolean bindDestination, byte[] input, boolean encrypt) {
    if (!encrypt && (input == null || input.length < 29)) throw new SecurityException();
    try {
      var nonce = new byte[12];
      if (encrypt) RANDOM.nextBytes(nonce);
      else ByteBuffer.wrap(input).get(nonce);
      var cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, nonce));
      cipher.updateAAD(context.getBytes(UTF_8));
      if (bindDestination) cipher.updateAAD(destination.getBytes(UTF_8));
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
          byte_count=byte_count+?,next_at=?
          """ + OWNED + " and page_count=? and next_offset=? and byte_count=?",
          next, page.length, Timestamp.from(clock.instant().plusSeconds(LEASE)), claim.scope, claim.pin,
          claim.session, claim.attempt, Timestamp.from(claim.deadline), time, before.pages, before.offset, before.bytes) != 1)
        throw new RowModelRemote.Stale();
      db.update("insert into ouf_sem.row_model_csv_page(scope_hash,page_index,sealed) values(?,?,?)",
          claim.scope, before.pages, sealed);
    });
  }

  void complete(Claim claim) {
    if (!claim.daily) {
      deleteOwned(claim);
      return;
    }
    tx.executeWithoutResult(status -> {
      deleteOwned(claim);
      if (db.update("""
          update ouf_sem.csv_reader_window set recovered_at=? where scope_hash=? and session_id=?
            and recovered_at is null and superseded_at is null
          """, now(), claim.scope, claim.session) != 1) throw new RowModelRemote.Stale();
    });
  }

  private void deleteOwned(Claim claim) {
    var time = now();
    if (db.update("delete from ouf_sem.row_model_csv_checkpoint " + OWNED,
        claim.scope, claim.pin, claim.session, claim.attempt, Timestamp.from(claim.deadline), time) != 1) throw new RowModelRemote.Stale();
  }

  <T> T attempt(Claim claim, java.util.function.Supplier<T> work) {
    try (var window = OwnerDeadline.until(clock, claim.deadline())) {
      return work.get();
    } catch (RuntimeException failure) {
      if (claim.typed()) {
        var retry = RowModelFailure.readerRetry(failure);
        if (retry == null) {
          block(claim);
          throw failure;
        }
        var delay = RowModelFailure.backoff(claim.attempt);
        var requested = retry.after();
        if (requested != null && requested.compareTo(delay) > 0) delay = requested;
        var wait = readers.pause(claim, retry.dependency(), delay);
        throw new RowModelGateway.Unavailable(wait);
      }
      var delay = RowModelFailure.retryAfter(failure);
      if (delay != null) {
        var wait = pause(claim, delay);
        throw failure instanceof RowModelRemote.NotPermitted ? new RowModelRemote.NotPermitted(wait)
            : new RowModelGateway.Unavailable(wait);
      }
      block(claim);
      throw failure;
    }
  }

  Duration pause(Claim claim, Duration requested) {
    var delay = RowModelFailure.backoff(claim.attempt);
    if (requested.compareTo(delay) > 0) delay = requested;
    if (claim.typed()) throw new RowModelRemote.Stale();
    update(claim, "state='PAUSED',next_at=?", Timestamp.from(clock.instant().plus(delay)));
    return delay;
  }

  private void stop(String scope, Checkpoint state) {
    if (state.active() || db.update("update ouf_sem.row_model_csv_checkpoint set state=? where scope_hash=? and "
        + Checkpoint.ACTIVE, state.name(), scope) != 1)
      throw new RowModelRemote.Stale();
    // RECONCILE retains the encrypted callback, prefix and incident budget.
    db.update("""
        delete from ouf_sem.row_model_csv_page where scope_hash=? and not exists
        (select 1 from ouf_sem.row_model_csv_checkpoint c where c.scope_hash=row_model_csv_page.scope_hash
            and c.snapshot_hash like 'csv-reader-v1:%') and not exists
        (select 1 from ouf_sem.row_model_csv_review where scope_hash=? and state='SENDING')
        """, scope, scope);
  }

  void block(Claim claim) { stop(claim, Checkpoint.BLOCKED); }

  private void stop(Claim claim, Checkpoint state) {
    tx.executeWithoutResult(status -> {
      check(claim);
      if (claim.typed()) update(claim,"reader_state=?",state.name());
      else stop(claim.scope, state);
    });
  }

  int paused() {
    return db.queryForObject("""
        select count(*) from ouf_sem.row_model_csv_checkpoint where coalesce(reader_state,state) in ('PAUSED','EXHAUSTED')
        """, Integer.class);
  }

  int stopped() {
    return db.queryForObject("""
        select count(*) from ouf_sem.row_model_csv_checkpoint where coalesce(reader_state,state)='BLOCKED'
        """, Integer.class);
  }

  // Free the place of readings that no command has resumed for a whole window. A sealed callback has its own worker.
  void expire() {
    var time = now();
    tx.executeWithoutResult(status -> db.queryForList("""
        select scope_hash from ouf_sem.row_model_csv_checkpoint c
        where %s and deadline<=? and next_at<=?
          and (state='READING' or exists (select from ouf_sem.row_model_csv_review sent
            where sent.scope_hash=c.scope_hash and sent.state='SENDING'))
          and not exists (select 1 from ouf_sem.row_model_csv_review r
          where r.scope_hash=c.scope_hash and r.state='SENDING' and r.destination_hash=?) for update skip locked
        """.formatted(Checkpoint.ACTIVE), String.class, time, time, destination)
        .forEach(scope -> stop(scope, Checkpoint.EXHAUSTED)));
  }
}
