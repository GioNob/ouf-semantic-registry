-- D-080: isolated storage. The predecessor needs no new columns or command operation.
CREATE TABLE ouf_sem.discovery_assessment (
  assess_ref uuid PRIMARY KEY,
  scope_ref text NOT NULL,
  analysis_id text NOT NULL,
  verdict text NOT NULL CHECK (verdict IN ('FIT','INSUFFICIENT_EVIDENCE','INCOMPATIBLE')),
  binding jsonb NOT NULL,
  binding_hash text NOT NULL CHECK (binding_hash = encode(public.digest(convert_to(binding::text,'UTF8'),'sha256'),'hex')),
  created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  expires_at timestamptz NOT NULL
);
