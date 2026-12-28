package it.comune.trieste.ouf.semantic.application;

import java.time.Duration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Limits of the archive of verifications, for one tenant. The installation sets them.
 *
 * @param bytes        sealed pages and proofs together
 * @param retention    idle time after which something nobody cites expires
 * @param whenFull     the same idle time while a verification is waiting for space
 * @param publications latest publications whose indexes are always kept
 */
record CodelistArchive(long bytes, Duration retention, Duration whenFull, int publications) {
  static final CodelistArchive DEFAULT = new CodelistArchive(1L << 30, Duration.ofDays(7), Duration.ofHours(1), 8);

  CodelistArchive {
    if (bytes < 1 || publications < 1 || whenFull.compareTo(Duration.ofMinutes(1)) < 0 || retention.compareTo(whenFull) < 0)
      throw new IllegalArgumentException("CODELIST_ARCHIVE_LIMITS");
  }

  /** One verification holds up to 64 MiB of pages: below four of them the archive would only wait. */
  static CodelistArchive configured(long bytes, Duration retention, Duration whenFull, int publications) {
    if (bytes < 256L << 20 || retention.compareTo(Duration.ofDays(1)) < 0)
      throw new IllegalArgumentException("CODELIST_ARCHIVE_LIMITS");
    return new CodelistArchive(bytes, retention, whenFull, publications);
  }

  static long used(JdbcTemplate db, String tenant) {
    Long used = db.queryForObject("""
        select coalesce((select sum(stored_bytes) from ouf_sem.codelist_upload where tenant_id=?),0)
             + coalesce((select sum(octet_length(sealed)) from ouf_sem.codelist_artifact where tenant_id=?),0)
        """, Long.class, tenant, tenant);
    return used == null ? 0 : used;
  }

  boolean room(JdbcTemplate db, String tenant, long more) { return used(db, tenant) + more <= bytes; }
}
