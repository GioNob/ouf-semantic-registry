-- Renewers have no discovery job or CSV checkpoint. Keep one floor per configured endpoint.
CREATE TABLE ouf_sem.tls_probe_schedule (
  destination text PRIMARY KEY CHECK (destination ~ '^[0-9a-f]{64}$'),
  next_at timestamptz NOT NULL
);
REVOKE ALL ON ouf_sem.tls_probe_schedule FROM PUBLIC;
