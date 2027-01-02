#!/usr/bin/env bash
set -euo pipefail
umask 022

drain_seconds="${CI_DISCOVERY_DRAIN_SECONDS-240}"
if [[ ! "$drain_seconds" =~ ^[1-9][0-9]{0,9}$ ]] || (( drain_seconds > 2147483647 )); then
  echo "::error::CI_DISCOVERY_DRAIN_SECONDS must be a positive PostgreSQL integer"
  exit 1
fi

here="$(cd "$(dirname "$0")" && pwd)"
root="$(git rev-parse --show-toplevel)"
previous_env="$root/src/test/resources/discovery/predecessor-v32.env"
previous_provider="$(sed -n 's/^OUF_DISCOVERY_LOGICAL_PROVIDER_ID=//p' "$previous_env")"
[[ "$previous_provider" =~ ^[A-Za-z0-9._-]{1,64}$ ]]
tmp="$(mktemp -d)"
db="semantic-return-db-$GITHUB_RUN_ID-$GITHUB_RUN_ATTEMPT"
fixture="$db-fixture"
previous="$db-previous"
candidate="$db-candidate"
cleanup() {
  docker rm -fv "$previous" "$candidate" "$fixture" "$db" >/dev/null 2>&1 || true
  sudo rm -rf -- "$tmp"
}
trap cleanup EXIT
note() {
  echo "$*"
  echo "- $*" >> "$GITHUB_STEP_SUMMARY"
}
mkdir "$tmp"/{old-sql,new-sql,fixture,private,state}
old_id="$(python3 "$here/images.py" "$root/target/predecessor" "$tmp/old-sql" predecessor)"
new_id="$(python3 "$here/images.py" "$root/target/governed-image" "$tmp/new-sql" candidate)"
[[ "$old_id" != "$new_id" ]]
note "Installed predecessor $PREDECESSOR_COMMIT, run $PREDECESSOR_RUN, image $old_id"
if [[ -n "${PREDECESSOR_DEPLOYED_IMAGE_ID:-}" ]]; then
  note "Verified deployed OCI manifest $PREDECESSOR_DEPLOYED_IMAGE_ID"
fi
note "Candidate $GITHUB_SHA, image $new_id"

# All runtime containers share only the database container's loopback interface.
# Fetch support images before entering the isolated qualification scenario.
postgres_image="${RETURN_POSTGRES_IMAGE:-postgres:17-alpine}"
node_image="${RETURN_NODE_IMAGE:-node:22-alpine}"
for image in "$postgres_image" "$node_image"; do
  if [[ "${RETURN_OFFLINE:-false}" == true ]]; then
    docker image inspect "$image" >/dev/null
  else
    docker pull "$image" >/dev/null
  fi
done
docker run --pull=never -d --network none --name "$db" \
  -e POSTGRES_DB=semantic -e POSTGRES_USER=semantic -e POSTGRES_PASSWORD=ci-only "$postgres_image" >/dev/null
shared=(--pull=never --network "container:$db")
sql() {
  docker exec -e PGPASSWORD=ci-only "$db" psql -XwAtq -h 127.0.0.1 -U semantic -d semantic -v ON_ERROR_STOP=1 -c "$1"
}
# Use TCP: the entrypoint's temporary bootstrap server listens on a socket only.
for ((i=0; i<60; i++)); do
  if docker exec "$db" pg_isready -q -h 127.0.0.1 -U semantic -d semantic; then break; fi
  sleep 1
done
db_identity() { sql "select system_identifier || '/' || oid from pg_control_system(), pg_database where datname=current_database()"; }
database="$(db_identity)"
note "PostgreSQL system/database $database"

openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj '/CN=127.0.0.1' \
  -addext 'subjectAltName=IP:127.0.0.1' -keyout "$tmp/private/tls.key" \
  -out "$tmp/private/tls.crt" >/dev/null 2>&1
keytool -importcert -noprompt -alias fixture -storetype PKCS12 -storepass fixture-only \
  -file "$tmp/private/tls.crt" -keystore "$tmp/fixture/trust.p12" >/dev/null
fixture_mounts=(-v "$here:/driver:ro" -v "$root/src/test/resources/discovery/ontopia:/ontopia:ro")
docker run --rm --pull=never --network none "${fixture_mounts[@]}" \
  -v "$tmp/fixture:/fixture" -v "$tmp/private:/private" "$node_image" node /driver/fixture.mjs init
sudo chown root:root "$tmp/fixture"
sudo chmod 0755 "$tmp/fixture"
sudo chmod 0644 "$tmp/fixture"/{bundle.json,application.properties,trust.p12}
docker run -d "${shared[@]}" --name "$fixture" "${fixture_mounts[@]}" \
  -v "$tmp/fixture:/fixture:ro" -v "$tmp/private:/private:ro" -v "$tmp/state:/state" \
  "$node_image" node /driver/fixture.mjs serve >/dev/null

test_db=(-e OUF_SEM_DB_URL=jdbc:postgresql://127.0.0.1:5432/semantic -e OUF_SEM_DB_USER=semantic -e OUF_SEM_DB_PASSWORD=ci-only)
create_app() {
  local name="$1" image="$2"
  shift 2
  local -a provider
  if [[ "$name" == "$previous" ]]; then
    provider=(--env-file "$previous_env")
  else
    provider=(
      -e OUF_DISCOVERY_V32_PROVIDER_ID="$previous_provider"
      -e OUF_SEMANTIC_PROVIDERS_CATALOGS_0_ID=first -e OUF_SEMANTIC_PROVIDERS_CATALOGS_0_NAME=Fixture
      -e OUF_SEMANTIC_PROVIDERS_CATALOGS_0_AUTHORITY=HIGH -e OUF_SEMANTIC_PROVIDERS_CATALOGS_0_ORDER=1
      -e OUF_SEMANTIC_PROVIDERS_CATALOGS_0_PROFILE=sparql-v1 -e OUF_SEMANTIC_PROVIDERS_CATALOGS_0_GATEWAYBASEURL=https://127.0.0.1:9443
      -e OUF_SEMANTIC_PROVIDERS_CATALOGS_0_SEARCHPATH=/search -e OUF_SEMANTIC_PROVIDERS_CATALOGS_0_FETCHPATH=/fetch
      -e OUF_SEMANTIC_PROVIDERS_CATALOGS_0_HLAZY_GRAPH=https://catalog.example/graph
      -e OUF_SEMANTIC_PROVIDERS_CATALOGS_0_NAMESPACEPREFIXES=https://w3id.org/italia/onto/
      -e OUF_SEMANTIC_PROVIDERS_CATALOGS_0_PROBETERM=latitudine -e OUF_SEMANTIC_PROVIDERS_CATALOGS_0_PROBERESOURCE=https://w3id.org/italia/onto/CLV/lat
      -e OUF_LIVE_CATALOG_GATEWAY_AUTH_ENABLED=true -e OUF_LIVE_CATALOG_TOKEN_ENDPOINT=https://127.0.0.1:9443/token
      -e OUF_LIVE_CATALOG_CLIENT_ID=semantic-ci -e OUF_LIVE_CATALOG_CLIENT_SECRET_FILE=/fixture/provider
      -e OUF_LIVE_CATALOG_WORKLOAD_SCOPE=fixture.invoke
    )
  fi
  docker create "${shared[@]}" --name "$name" -v "$tmp/fixture:/fixture:ro" \
    -e SPRING_CONFIG_ADDITIONAL_LOCATION=file:/fixture/application.properties \
    -e SPRING_FLYWAY_ENABLED=false -e MANAGEMENT_ENDPOINT_HEALTH_GROUP_CUTOVER_INCLUDE=livenessState,readinessState,db \
    "${test_db[@]}" \
    -e OUF_DISCOVERY_WORKER_ENABLED=true -e OUF_DISCOVERY_WORKER_DELAY=500ms \
    "${provider[@]}" \
    -e JAVA_TOOL_OPTIONS='-Djavax.net.ssl.trustStore=/fixture/trust.p12 -Djavax.net.ssl.trustStorePassword=fixture-only' \
    "$@" "$image" >/dev/null
}
migrate() {
  "$JAVA_HOME_21_X64/bin/javac" -proc:none -cp "$1/lib/*" -d "$1" "$here/Migrate.java"
  docker run --rm "${shared[@]}" -v "$1:/migration:ro" --entrypoint java "$2" \
    -cp '/migration:/migration/lib/*' Migrate
}
history() {
  sql "select version || ':' || script || ':' || checksum || ':' || success from ouf_sem.flyway_schema_history where type='SQL' order by installed_rank"
}
waiting_retry_after() {
  sql "select i.incident_id,d.generation,r.budget_deadline,r.next_attempt_at,d.retry_not_before
    from ouf_sem.discovery_request r
    join ouf_sem.discovery_dependency d on d.scope_subject=r.created_by_subject and d.provider_id='first'
    join ouf_sem.discovery_incident i using (incident_id)
    where r.request_id='$retry_after_request' and r.state='PENDING'
      and r.recovery_state='RETRY_WAIT' and r.attempt_count=1 and r.lease_until is null
      and r.next_attempt_at>=d.retry_not_before and d.retry_not_before>clock_timestamp()
      and d.state='RETRY_WAIT' and d.attempts=1 and d.cumulative_attempts=1
      and d.next_attempt_at=r.next_attempt_at and i.state='OPEN' and i.code='PROVIDER_HTTP_429'"
}
resumed_retry_after() {
  sql "select to_jsonb(d),to_jsonb(i),to_jsonb(a),to_jsonb(b)
    from ouf_sem.discovery_request r join ouf_sem.discovery_attempt a using(request_id)
    join ouf_sem.discovery_incident i on i.incident_id=a.incident_id
    join ouf_sem.discovery_dependency d on d.scope_subject=a.scope_subject and d.provider_id=a.provider_id
    join ouf_sem.discovery_attempt b on b.request_id=r.request_id and b.generation=d.generation and b.provider_id=d.provider_id
    where r.request_id='$retry_after_request' and r.state='SUCCEEDED' and r.attempt_count=2
      and a.outcome='TRANSIENT' and a.code='PROVIDER_HTTP_429' and i.state='RESOLVED'
      and b.outcome='SUCCESS' and b.started_at>='$retry_after_due'::timestamptz
      and d.state='HEALTHY' and d.cumulative_attempts=2 and d.retry_not_before is null"
}
exercise() {
  local name="$1" id="$2" phase="$3"
  shift 3
  [[ "$(docker inspect --format '{{.Image}}' "$name")" == "$id" && "$(db_identity)" == "$database" ]]
  docker start "$name" >/dev/null
  note "$phase started on image $id"
  docker exec -e PREDECESSOR_PROVIDER_ID="$previous_provider" "$fixture" node /driver/scenario.mjs "$phase" "$@"
  note "$phase passed readiness and HTTP scenario"
}

create_app "$previous" "$old_id" -e OUF_SEM_REVIEW_BATCH_ENABLED=false
create_app "$candidate" "$new_id" -e OUF_SEM_REVIEW_BATCH_ENABLED=true
migrate "$tmp/old-sql" "$old_id"
old_history="$(history)"
[[ -n "$old_history" ]]
old_last_migration="$(tail -1 <<<"$old_history")"
case "$(git rev-parse "$PREDECESSOR_COMMIT^{commit}")" in
  d9f0bf9cc3ed074371a8e337ac6f833e91c2f51b) [[ "$old_last_migration" == 18:V18__* ]] ;;
  528881d59a018d5fd3ad4ff62b2b3b95a2b62cd3) [[ "$old_last_migration" == 19:V19__* ]] ;;
  f630cc5c92297aaaf1ebc27d15f28122e963d0ee) [[ "$old_last_migration" == 24:V24__discovery_traffic.sql:*:true ]] ;;
  ffa81696d91c917e8d81a4762888cc4da3ae8196) [[ "$old_last_migration" == 26:V26__semantic_review_batch.sql:*:true ]] ;;
  6fe26f97a59b585d77bab32e5798b0bd2365dd6b) [[ "$old_last_migration" == 32:V32__row_model_csv_checkpoint.sql:*:true ]] ;;
esac
exercise "$previous" "$old_id" baseline
docker stop "$previous" >/dev/null
[[ "$(history)" == "$old_history" ]]
note "Predecessor seeded through $old_last_migration"

migrate "$tmp/new-sql" "$new_id"
new_history="$(history)"
[[ "$new_history" == "$old_history"* ]]
actual_versions="$(cut -d: -f1 <<<"$new_history" | paste -sd,)"
inventory=("$root/src/main/resources/db/migration"/V*__*.sql)
packaged=("$tmp/new-sql/sql"/V*__*.sql)
[[ ${#inventory[@]} -eq ${#packaged[@]} ]]
expected_versions="$(seq -s, 1 "${#inventory[@]}")"
for migration in "${inventory[@]}"; do
  name="${migration##*/}"
  cmp "$migration" "$tmp/new-sql/sql/$name"
  version="${name%%__*}"
  grep -Eq "^${version#V}:${name%.sql}\\.sql:-?[0-9]+:true$" <<<"$new_history"
done
[[ "$actual_versions" == "$expected_versions" ]] || {
  echo "::error::Expected Flyway SQL versions $expected_versions, found $actual_versions"
  exit 1
}
exercise "$candidate" "$new_id" candidate
[[ "$(sql 'select count(*) from ouf_sem.row_model_catalog_outbox')" == 0 ]]
# No callbacks. Retain the identity and finite budget of a paused notification across predecessor return.
catalog_checkpoint="$(sql "insert into ouf_sem.row_model_catalog_outbox
  (tenant_id,epoch,event_id,catalog_version,publication_set_id,catalog_hash,generation,
   destination_hash,state,attempts,deadline,next_at)
  values(gen_random_uuid()::text,2,gen_random_uuid(),'fixture',gen_random_uuid(),'sha256:'||repeat('a',64),
         repeat('b',64),repeat('c',64),'READY',3,now()+interval '1 hour',now()+interval '5 minutes')
  returning event_id::text")"
catalog_state() { sql "select to_jsonb(o) from ouf_sem.row_model_catalog_outbox o where event_id='$catalog_checkpoint'"; }
candidate_classes="$tmp/new-sql"
"$JAVA_HOME_21_X64/bin/javac" -proc:none -cp "$candidate_classes/classes:$candidate_classes/lib/*" \
  -d "$candidate_classes/classes" "$here/RowModelCandidate.java" "$here/FrameCandidate.java"
docker run --rm "${shared[@]}" -v "$candidate_classes:/migration:ro" \
  -v "$root/contracts/ouf.row-model.v2:/vectors:ro" \
  "${test_db[@]}" \
  --entrypoint java "$new_id" -cp '/migration/classes:/migration/lib/*' \
  it.comune.trieste.ouf.semantic.application.RowModelCandidate /vectors
proof_state() { sql "select to_jsonb(p) from ouf_sem.row_model_codelist_proof p"; }
csv_state() {
  sql "select to_jsonb(c) from ouf_sem.row_model_csv_checkpoint c
    where c.scope_hash='denied' and c.state='BLOCKED' and c.attempt=1
      and not exists(select 1 from ouf_sem.row_model_csv_page)
      and not exists(select 1 from ouf_sem.row_model_csv_checkpoint where state in ('READING','PAUSED'))"
}
[[ "$(sql 'select count(*) from ouf_sem.row_model_codelist_proof')" == 1 ]]
note "Candidate wrote a deduplicated V31 proof, resumed and drained V32, preserved a blocked scope."
csv_before="$(csv_state)"
[[ -n "$csv_before" ]]
proof_before="$(proof_state)"
[[ -n "$proof_before" ]]
catalog_before="$(catalog_state)"
[[ -n "$catalog_before" ]]
# Start the finite hold after the Java drivers, immediately before the interrupted restart.
docker exec "$fixture" node /driver/scenario.mjs hold
retry_after_request="$(docker exec "$fixture" node -p "require('/state/retry-after.json').requestId")"
[[ "$retry_after_request" =~ ^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$ ]]
retry_after_checkpoint="$(waiting_retry_after)"
[[ -n "$retry_after_checkpoint" ]] || { echo "::error::Missing Retry-After hold"; exit 1; }
[[ "$(sql "select string_agg(state,',' order by state) from ouf_sem.review_batch")" == COLLECTING,DECIDED,UNDER_REVIEW ]]
# Stop the poller while the candidate driver creates reproducible interruption points.
docker stop "$candidate" >/dev/null
docker run --rm "${shared[@]}" -v "$candidate_classes:/migration:ro" "${test_db[@]}" \
  --entrypoint java "$new_id" -cp '/migration/classes:/migration/lib/*' \
  it.comune.trieste.ouf.semantic.application.FrameCandidate
[[ "$(sql "select string_agg(r.created_by_subject||':'||a.code||':'||r.attempt_count,',' order by r.created_by_subject)
  from ouf_sem.discovery_request r join ouf_sem.discovery_attempt a using(request_id)
  where r.state='RUNNING' and r.lease_until>clock_timestamp() and a.request_generation=r.worker_generation
    and a.outcome is null and a.completed_at is null and r.provider_policy->>'frameGeneration'='0'")" \
  == ci-reserved:RESERVED:0,ci-resuming:RESUMING:1 ]]
[[ "$(sql "select state from ouf_sem.discovery_request where request_id='$retry_after_request'")" == PENDING ]]
[[ "$(waiting_retry_after)" == "$retry_after_checkpoint" ]]
retry_after_due="$(sql "select next_attempt_at from ouf_sem.discovery_request where request_id='$retry_after_request'")"
note "D-141 candidate has RESERVED, RESUMING and RETRY_WAIT work before drain."
# Allow two-minute execution leases to expire naturally. No SQL changes to clocks or tokens.
[[ "$(sql "select ouf_sem.begin_discovery_drain(0,$drain_seconds,'ci-predecessor-return')")" == t ]]
[[ "$(sql "select ouf_sem.activate_discovery_frame(0,'LEGACY','ci-premature')")" == f ]]
exercise "$candidate" "$new_id" drain
[[ "$(waiting_retry_after)" == "$retry_after_checkpoint" ]]
for ((i=0; i<=drain_seconds; i++)); do
  state="$(sql 'select state from ouf_sem.discovery_drain_status where generation=0')"
  [[ "$state" == DRAINED ]] && break
  [[ "$state" == DRAINING ]] || { echo "::error::Unexpected drain state $state"; exit 1; }
  sleep 1
done
drained() { sql "select state='DRAINED' and ouf_sem.discovery_quiescent() from ouf_sem.discovery_drain_status where generation=0"; }
[[ "$(drained)" == t ]]
# D-141 cannot drain a pending job. Its second attempt must run naturally on the candidate.
docker exec "$fixture" node /driver/scenario.mjs resumed
retry_after_result="$(resumed_retry_after)"
[[ -n "$retry_after_result" ]]
provider_times="$(docker exec "$fixture" cat /state/provider-times.json)"
[[ "$(sql "select string_agg(r.created_by_subject||':'||a.outcome,',' order by r.created_by_subject,a.generation)
  from ouf_sem.discovery_request r join ouf_sem.discovery_attempt a using(request_id)
  join ouf_sem.discovery_dependency d using(scope_subject,provider_id)
  where r.created_by_subject in ('ci-reserved','ci-resuming') and r.state='SUCCEEDED'
    and r.attempt_count=1 and d.cumulative_attempts=1 and a.completed_at is not null")" \
  == ci-reserved:DEFERRED,ci-reserved:SUCCESS,ci-resuming:SUCCESS ]]
docker stop "$candidate" >/dev/null
[[ "$(drained)" == t ]]
[[ "$(sql "select ouf_sem.activate_discovery_frame(0,'LEGACY','ci-return')")" == t ]]
[[ "$(history)" == "$new_history" ]]

no_legacy_claims() {
  [[ "$(sql "select ouf_sem.discovery_quiescent() from ouf_sem.discovery_frame
    where generation=1 and state='ACTIVE' and configuration_digest='LEGACY'")" == t ]]
  # Probe both historical ABIs without committing a claim even on regression.
  [[ "$(sql "begin; select count(*) from ouf_sem.claim_discovery_owner_job(array['$previous_provider']::text[]);
    select count(*) from ouf_sem.claim_discovery_owner_job(array['first']::text[]);
    select count(*) from ouf_sem.claim_discovery_job('ci-predecessor',120); rollback")" == $'0\n0\n0' ]]
}
frame_jobs() {
  sql "select to_jsonb(r) from ouf_sem.discovery_request r
    where r.provider_policy->>'frameGeneration'='0' order by r.request_id"
}
no_legacy_claims
jobs_before="$(frame_jobs)"
[[ "$(wc -l <<<"$jobs_before")" == 4 ]]
note "D-141 DRAINED verified twice for generation 0, LEGACY generation 1 active, both legacy claims empty."

# Restart the same container. No migration, clean, snapshot restore or SQL repair.
exercise "$previous" "$old_id" return "${old_last_migration%%:*}"
no_legacy_claims
[[ "$(frame_jobs)" == "$jobs_before" ]]
note "D-141 predecessor completed fresh v1 work without changing or claiming any of the four candidate jobs."
[[ "$(csv_state)" == "$csv_before" ]]
[[ "$(proof_state)" == "$proof_before" ]]
[[ "$(catalog_state)" == "$catalog_before" ]]
[[ "$(history)" == "$new_history" && "$(db_identity)" == "$database" ]]
[[ "$(resumed_retry_after)" == "$retry_after_result" && "$(docker exec "$fixture" cat /state/provider-times.json)" == "$provider_times" ]] || {
  echo "::error::Retry-After evidence changed after predecessor return"
  exit 1
}
[[ "$(sql "select count(*) from ouf_sem.approval_challenge where created_by_subject='agent'")" == 10 ]]
[[ "$(sql "select count(*) from ouf_sem.semantic_artifact a join ouf_sem.artifact_active_revision r using (artifact_id) where a.artifact_type='VALUE_MAP'")" == 1 ]]
[[ "$(sql "select count(*) from ouf_sem.value_map_proposal_source s join ouf_sem.artifact_active_revision r using (revision_id) where s.field_name='codice_servizio' and s.source_id='source-1'")" == 1 ]]
[[ "$(sql "select count(*) from ouf_sem.proposal_command_receipt where tenant_id='tenant-a' and principal_id='agent' and operation='ADOPT'")" == 3 ]]
# The returned predecessor created and reviewed POIState on the candidate schema.
[[ "$(sql "select count(distinct r.revision_id) from ouf_sem.artifact_revision r
  join ouf_sem.semantic_artifact a using (artifact_id)
  join ouf_sem.revision_batch_term t using (revision_id)
  where a.local_name='POIState' and r.lifecycle_status='UNDER_REVIEW'
    and t.kind='LOCAL' and t.term=convert_to('poistate','UTF8')")" == 1 ]]
note "D-080 passed through $(tail -1 <<<"$new_history") with three adoptions, four native publications, ten review challenges including three batch rows, and a single recovery respecting Retry-After."
