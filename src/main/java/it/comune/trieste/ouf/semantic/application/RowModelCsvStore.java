package it.comune.trieste.ouf.semantic.application;

import static java.nio.charset.StandardCharsets.UTF_8;

import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.nio.ByteBuffer;
import java.security.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** One authorized assessment attempt at a time. Never hold a transaction over the gateway. */
final class RowModelCsvStore {
  private static final int[] DELAYS = {5, 15, 60, 300, 900};
  private static final int LEASE = 30;
  private static final SecureRandom RANDOM = new SecureRandom();
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final SecretKey key;
  private final Clock clock;

  RowModelCsvStore(JdbcTemplate db, TransactionTemplate tx, SecretKey key, Clock clock) {
    this.db = db;
    this.tx = tx;
    this.key = key;
    this.clock = clock;
  }

  record Cursor(int pages, long offset, int bytes) {}
  record Claim(String scope, String pin, UUID session, int attempt, Instant deadline, Cursor cursor) {}
  private record Stored(Claim claim, String state, Instant next) {}

  private Timestamp now() { return Timestamp.from(clock.instant()); }

  Claim open(String scope, String pin) {
    if (key == null || !"AES".equals(key.getAlgorithm())) throw new SecurityException();
    byte[] material = key.getEncoded();
    if (material == null) throw new SecurityException();
    try {
      if (material.length != 32) throw new SecurityException();
    } finally {
      java.util.Arrays.fill(material, (byte) 0);
    }
    var claim = tx.execute(status -> {
      db.query("select pg_advisory_xact_lock(hashtextextended('row-model-csv-admission',0))", rs -> {});
      var rows = db.query("""
          select * from ouf_sem.row_model_csv_checkpoint where scope_hash=? for update
          """, (rs, i) -> new Stored(new Claim(scope, rs.getString("snapshot_hash"),
              rs.getObject("session_id", UUID.class), rs.getInt("attempt"), rs.getTimestamp("deadline").toInstant(),
              new Cursor(rs.getInt("page_count"), rs.getLong("next_offset"), rs.getInt("byte_count"))),
              rs.getString("state"), rs.getTimestamp("next_at").toInstant()), scope);
      var start = clock.instant();
      var lease = Timestamp.from(start.plusSeconds(LEASE));
      if (rows.isEmpty()) {
        if (db.queryForObject("""
            select count(*) from ouf_sem.row_model_csv_checkpoint where state in ('READING','PAUSED')
            """, Integer.class) >= 32) throw new RowModelGateway.Unavailable(Duration.ofSeconds(60));
        var deadline = start.plus(Duration.ofHours(24));
        UUID session = UUID.randomUUID();
        db.update("""
            insert into ouf_sem.row_model_csv_checkpoint(scope_hash,snapshot_hash,session_id,state,attempt,next_at,deadline)
            values (?,?,?,'READING',1,?,?)
            """, scope, pin, session, lease, Timestamp.from(deadline));
        return new Claim(scope, pin, session, 1, deadline, new Cursor(0, 0, 0));
      }
      var row = rows.getFirst();
      var old = row.claim;
      if (!row.state.equals("PAUSED") && !row.state.equals("READING")) throw new RowModelRemote.Stale();
      if (!old.pin.equals(pin)) {
        stop(scope, "BLOCKED");
        return null;
      }
      if (start.isBefore(row.next))
        throw new RowModelGateway.Unavailable(Duration.between(start, row.next));
      if (old.attempt >= 128 || start.plusSeconds(LEASE).isAfter(old.deadline)) {
        stop(scope, "EXHAUSTED");
        return null;
      }
      // Check custody before taking over a prefix. A mismatched replica must not
      // consume an attempt or cause the original worker's encrypted pages to be erased.
      if (old.cursor.pages > 0) java.util.Arrays.fill(unseal(old, 0), (byte) 0);
      db.update("""
          update ouf_sem.row_model_csv_checkpoint set state='READING',attempt=attempt+1,next_at=? where scope_hash=?
          """, lease, scope);
      return new Claim(scope, pin, old.session, old.attempt + 1, old.deadline, old.cursor);
    });
    if (claim == null) throw new RowModelRemote.Stale();
    return claim;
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
    try {
      var nonce = new byte[12];
      if (encrypt) RANDOM.nextBytes(nonce);
      else ByteBuffer.wrap(input).get(nonce);
      var cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, nonce));
      cipher.updateAAD((claim.scope + "/" + claim.pin + "/" + claim.session + "/" + page).getBytes(UTF_8));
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

  Duration pause(Claim claim, Duration requested) {
    long base = DELAYS[Math.min(claim.attempt, DELAYS.length) - 1] * 1000L;
    var delay = Duration.ofMillis(base + ThreadLocalRandom.current().nextLong(base / 5 + 1));
    if (requested.compareTo(delay) > 0) delay = requested;
    var at = clock.instant();
    if (claim.attempt == 128 || delay.compareTo(Duration.between(at, claim.deadline.minusSeconds(LEASE))) > 0) {
      discard(claim, "EXHAUSTED");
      throw new RowModelRemote.Stale();
    }
    update(claim, "state='PAUSED',next_at=?", Timestamp.from(at.plus(delay)));
    return delay;
  }

  private void stop(String scope, String state) {
    db.update("update ouf_sem.row_model_csv_checkpoint set state=? where scope_hash=?", state, scope);
    db.update("delete from ouf_sem.row_model_csv_page where scope_hash=?", scope);
  }

  void discard(Claim claim, String state) {
    tx.executeWithoutResult(status -> {
      update(claim, "state=?", state);
      db.update("delete from ouf_sem.row_model_csv_page where scope_hash=?", claim.scope);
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
    tx.executeWithoutResult(status -> db.queryForList("""
        select scope_hash from ouf_sem.row_model_csv_checkpoint
        where state in ('READING','PAUSED') and deadline<=? for update skip locked
        """, String.class, now()).forEach(scope -> stop(scope, "EXHAUSTED")));
  }
}
