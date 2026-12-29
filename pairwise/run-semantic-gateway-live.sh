#!/usr/bin/env bash
set -euo pipefail

OUF_LIVE_SPARQL_URL="${OUF_LIVE_SPARQL_URL:-https://schema.gov.it/sparql}"

repo_dir="$(cd "$(dirname "$0")/.." && pwd)"
evidence_dir="$repo_dir/pairwise/evidence/semantic-gateway-live-v1"
mkdir -p "$evidence_dir"
rm -f "$evidence_dir"/{results.tap,summary.json,gateway.log,semantic.log,postgres.log,live-probe.json,discovery-status.json}

postgres_name=ouf-pairwise-postgres
gateway_name=ouf-pairwise-gateway
semantic_name=ouf-pairwise-semantic
fixture_auth_dir="$(mktemp -d)"
cleanup() {
  docker logs "$gateway_name" >"$evidence_dir/gateway.log" 2>&1 || true
  docker logs "$semantic_name" >"$evidence_dir/semantic.log" 2>&1 || true
  docker logs "$postgres_name" >"$evidence_dir/postgres.log" 2>&1 || true
  docker rm -f "$semantic_name" "$gateway_name" "$postgres_name" >/dev/null 2>&1 || true
}
trap 'cleanup; rm -rf "$fixture_auth_dir"' EXIT
cleanup

retry_http() {
  local url="$1"
  local tls_args=()
  if [[ "$url" == https://* ]]; then tls_args=(--cacert "$fixture_auth_dir/gateway.crt"); fi
  for _ in $(seq 1 90); do
    curl --fail --silent --show-error --max-time 3 "${tls_args[@]}" "$url" >/dev/null && return 0
    sleep 1
  done
  echo "timeout waiting for $url" >&2
  return 1
}

# An explicit live preflight proves that this run reached the official service.
# Live CI v1: bound the wait for this read-only query to 105s plus four requests.
delays=(15 30 60)
for attempt in 1 2 3 4; do
  rc=0
  code="$(curl -q --silent --max-time 20 --write-out '%{http_code}' \
    --output "$evidence_dir/live-probe.json" \
    -H 'Accept: application/sparql-results+json' \
    -H 'Content-Type: application/x-www-form-urlencoded' \
    --data-urlencode 'query=SELECT DISTINCT ?g WHERE { GRAPH ?g { ?s ?p ?o } } LIMIT 1' \
    "$OUF_LIVE_SPARQL_URL")" || rc=$?
  case "$code" in
    4??) echo "Live preflight: HTTP $code" >&2; exit 22 ;;
    5??) reason="$code" ;;
    *)
      case "$rc" in
        0) [[ "$code" == 2?? ]] && break
           echo "Live preflight: HTTP $code" >&2; exit 22 ;;
        28) reason=timeout ;;
        5|6|7|18|52|55|56) reason="rete (curl $rc)" ;;
        *) echo "Live preflight: curl $rc" >&2; exit "$rc" ;;
      esac ;;
  esac
  if (( attempt == 4 )); then
    message="servizio nazionale non disponibile ($reason, $attempt tentativi)"
    echo "OUF_LIVE_UNAVAILABLE: $message" >&2
    echo "::error title=Servizio nazionale non disponibile::$message"
    exit 75
  fi
  sleep "${delays[attempt-1]}"
done
python3 - "$evidence_dir/live-probe.json" <<'PY'
import json,sys
d=json.load(open(sys.argv[1]))
assert d['results']['bindings'], 'official SPARQL endpoint returned no graph'
PY

docker run -d --name "$postgres_name" -p 127.0.0.1::5432 \
  -e POSTGRES_DB=ouf_semantic -e POSTGRES_USER=ouf_semantic -e POSTGRES_PASSWORD=ouf_semantic \
  postgres:17-alpine >/dev/null
for _ in $(seq 1 60); do
  postgres_logs="$(docker logs "$postgres_name" 2>&1 || true)"
  grep -q 'PostgreSQL init process complete; ready for start up.' <<<"$postgres_logs" && break
  sleep 1
done
postgres_logs="$(docker logs "$postgres_name" 2>&1 || true)"
grep -q 'PostgreSQL init process complete; ready for start up.' <<<"$postgres_logs"
for _ in $(seq 1 60); do
  docker exec "$postgres_name" psql -U ouf_semantic -d ouf_semantic -Atqc 'select 1' 2>/dev/null | grep -qx '1' && break
  sleep 1
done
docker exec "$postgres_name" psql -U ouf_semantic -d ouf_semantic -Atqc 'select 1' | grep -qx '1'
postgres_port="$(docker port "$postgres_name" 5432/tcp | head -n1 | awk -F: '{print $NF}')"
test -n "$postgres_port"

if [[ "${OUF_CI_MAVEN_CACHE:-}" == 1 ]]; then
  bash "$repo_dir/scripts/ci-docker-maven.sh" "$repo_dir/pairwise/semantic-fixture/Dockerfile" "$repo_dir" -t ouf-semantic-pairwise
  bash "$repo_dir/scripts/ci-docker-maven.sh" "$repo_dir/pairwise/gateway-fixture/Dockerfile" "$repo_dir/pairwise/gateway-fixture" -t ouf-gateway-pairwise
else
  docker build -f "$repo_dir/pairwise/semantic-fixture/Dockerfile" -t ouf-semantic-pairwise "$repo_dir" >/dev/null
  docker build -t ouf-gateway-pairwise "$repo_dir/pairwise/gateway-fixture" >/dev/null
fi

# TLS and workload credentials exist only for this CI fixture and are removed on exit.
keytool -genkeypair -alias gateway -keyalg RSA -keysize 2048 -validity 2 \
  -dname 'CN=127.0.0.1' -ext 'SAN=ip:127.0.0.1' \
  -storetype PKCS12 -keystore "$fixture_auth_dir/gateway.p12" -storepass fixture-password >/dev/null 2>&1
keytool -exportcert -rfc -alias gateway -keystore "$fixture_auth_dir/gateway.p12" \
  -storepass fixture-password -file "$fixture_auth_dir/gateway.crt" >/dev/null 2>&1
keytool -importcert -noprompt -alias gateway -file "$fixture_auth_dir/gateway.crt" \
  -storetype PKCS12 -keystore "$fixture_auth_dir/trust.p12" -storepass fixture-password >/dev/null 2>&1
export OUF_PAIRWISE_PROVIDER_SECRET="$(python3 -c 'import secrets; print(secrets.token_hex(32))')"
export OUF_PAIRWISE_PROVIDER_TOKEN="$(python3 -c 'import secrets; print(secrets.token_hex(32))')"
printf '%s\n' "$OUF_PAIRWISE_PROVIDER_SECRET" >"$fixture_auth_dir/client-secret"
chmod 600 "$fixture_auth_dir/client-secret"
sudo chown 10001:10001 "$fixture_auth_dir/client-secret"
chmod 644 "$fixture_auth_dir/gateway.p12" "$fixture_auth_dir/trust.p12"

docker run -d --name "$gateway_name" --network host \
  -e PORT=18090 \
  -e OUF_PAIRWISE_PROVIDER_SECRET -e OUF_PAIRWISE_PROVIDER_TOKEN \
  -e SERVER_SSL_ENABLED=true -e SERVER_SSL_KEY_STORE=file:/fixture/gateway.p12 \
  -e SERVER_SSL_KEY_STORE_TYPE=PKCS12 -e SERVER_SSL_KEY_STORE_PASSWORD=fixture-password \
  --mount type=bind,src="$fixture_auth_dir/gateway.p12",dst=/fixture/gateway.p12,readonly \
  -e SCHEMA_GOV_SPARQL_UPSTREAM=https://schema.gov.it/sparql \
  -e SCHEMA_GOV_ALLOWED_HOSTS=schema.gov.it,w3id.org \
  ouf-gateway-pairwise >/dev/null
retry_http https://127.0.0.1:18090/actuator/health
# Missing/invalid workload bearer is denied by the fixture before any provider call.
for header in '' 'Bearer invalid'; do
  status=$(curl --silent --show-error --max-time 10 --cacert "$fixture_auth_dir/gateway.crt" \
    -H "Authorization: $header" -o /dev/null -w '%{http_code}' \
    'https://127.0.0.1:18090/semantic-providers/schema-gov/fetch?uri=https%3A%2F%2Fw3id.org%2Fitalia%2Fonto%2FCLV%2FAddress')
  test "$status" = 401
done

export OUF_PAIRWISE_TOKEN="$(python3 -c 'import secrets; print(secrets.token_hex(32))')"
docker run -d --name "$semantic_name" --network host \
  -e PORT=18080 \
  -e OUF_PAIRWISE_TOKEN \
  -e SPRING_DATASOURCE_URL=jdbc:postgresql://127.0.0.1:"$postgres_port"/ouf_semantic \
  -e SPRING_DATASOURCE_USERNAME=ouf_semantic \
  -e SPRING_DATASOURCE_PASSWORD=ouf_semantic \
  -e SPRING_CONFIG_IMPORT=classpath:pairwise-catalog.yml \
  -e JAVA_TOOL_OPTIONS='-Djavax.net.ssl.trustStore=/fixture/trust.p12 -Djavax.net.ssl.trustStorePassword=fixture-password' \
  --mount type=bind,src="$fixture_auth_dir/client-secret",dst=/fixture/client-secret,readonly \
  --mount type=bind,src="$fixture_auth_dir/trust.p12",dst=/fixture/trust.p12,readonly \
  -e OUF_DISCOVERY_WORKER_ENABLED=true \
  -e OUF_DISCOVERY_WORKER_DELAY=200ms \
  ouf-semantic-pairwise >/dev/null
retry_http http://127.0.0.1:18080/actuator/health

# Negative cases must fail before any discovery/adoption side effect.
status=$(curl --silent --show-error --max-time 10 -o /dev/null -w '%{http_code}' -X POST -H 'Content-Type: application/json' -H 'X-OUF-Subject: forged-human' --data '{}' http://127.0.0.1:18080/api/semantic/v1/discovery-requests)
test "$status" = 401
status=$(curl --silent --show-error --max-time 10 -o /dev/null -w '%{http_code}' -X POST -H 'Authorization: Bearer invalid' -H 'Content-Type: application/json' --data '{}' http://127.0.0.1:18080/api/semantic/v1/discovery-requests)
test "$status" = 401
status=$(curl --silent --show-error --max-time 10 -o /dev/null -w '%{http_code}' -X POST -H "Authorization: Bearer $OUF_PAIRWISE_TOKEN" -H 'Content-Type: application/json' --data '{}' http://127.0.0.1:18080/api/trusted-human/v1/semantic-approval-challenges/00000000-0000-0000-0000-000000000000/decision)
test "$status" = 403

local_json=$(curl --fail --silent --show-error --max-time 10 \
  -H 'Content-Type: application/json' -H "Authorization: Bearer $OUF_PAIRWISE_TOKEN" \
  --data '{"requestedArtifactType":"CLASS","intent":"Address","preferredLanguages":["en","it"]}' \
  http://127.0.0.1:18080/api/semantic/v1/discovery-requests)
python3 -c '
import json,sys
job=json.load(sys.stdin)
if job["state"]!="SUCCEEDED" or job["attemptCount"]!=0 or job["localOnlyReason"]!="TERMS_ORIGIN_UNVERIFIED":
    sys.exit("Unverified native intent did not stay local.")
' <<<"$local_json"

request_json=$(curl --fail --silent --show-error --max-time 10 -X POST \
  -H "Authorization: Bearer $OUF_PAIRWISE_TOKEN" http://127.0.0.1:18080/api/semantic/v1/fixture/address)
request_id=$(python3 -c 'import json,sys; print(json.load(sys.stdin)["requestId"])' <<<"$request_json")

discovery_url="http://127.0.0.1:18080/api/semantic/v1/discovery-requests/$request_id"
status_file="$evidence_dir/discovery-status.json"
for _ in $(seq 1 90); do
  status_json=$(curl --fail --silent --show-error --max-time 5 -H "Authorization: Bearer $OUF_PAIRWISE_TOKEN" \
    "$discovery_url")
  printf '%s\n' "$status_json" >"$status_file"
  read -r state recovery < <(python3 -c 'import json,sys; d=json.load(sys.stdin); print(d["state"], d["recoveryState"])' <"$status_file")
  case "$state/$recovery" in
    SUCCEEDED/*) break ;;
    PENDING/ACTIVE|PENDING/RETRY_WAIT|RUNNING/ACTIVE) sleep 1 ;;
    *) break ;;
  esac
done
if [[ "$state" != SUCCEEDED ]]; then
  echo "Discovery of CLV/Address did not succeed (state=$state, recovery=$recovery). See discovery-status.json and gateway.log." >&2
  exit 1
fi
candidates=$(curl --fail --silent --show-error --max-time 5 -H "Authorization: Bearer $OUF_PAIRWISE_TOKEN" \
  "$discovery_url/candidates")
candidate_id=$(python3 -c '
import json, sys
rows = json.load(sys.stdin)
for row in rows:
    if row["canonical_uri"] == "https://w3id.org/italia/onto/CLV/Address" and row["provider_id"] == "public" and row["provider_name"] == "Schema.gov.it" and row["provider_trust"] == "HIGH":
        print(row["candidate_id"])
        break
else:
    sys.exit(f"Discovery succeeded with {len(rows)} candidates but the public catalog did not return CLV/Address. See discovery-status.json.")
' <<<"$candidates")

adoption=$(curl --fail --silent --show-error --max-time 10 \
  -H 'Content-Type: application/json' -H "Authorization: Bearer $OUF_PAIRWISE_TOKEN" \
  --data '{"semanticId":"https://w3id.org/italia/onto/CLV/Address","namespace":"https://w3id.org/italia/onto/CLV/","localName":"Address","ownerRef":"schema.gov.it","authorityRef":"Catalogo Nazionale Dati"}' \
  "http://127.0.0.1:18080/api/semantic/v1/discovery-requests/$request_id/candidates/$candidate_id:adopt")
artifact_id=$(python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["status"]=="DRAFT"; print(d["artifactId"])' <<<"$adoption")
artifact=$(curl --fail --silent --show-error --max-time 10 -H "Authorization: Bearer $OUF_PAIRWISE_TOKEN" "http://127.0.0.1:18080/api/semantic/v1/artifacts/$artifact_id")
python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["semantic_id"]=="https://w3id.org/italia/onto/CLV/Address"' <<<"$artifact"

cat >"$evidence_dir/results.tap" <<'TAP'
TAP version 13
1..10
ok 1 - official schema.gov.it SPARQL endpoint reached live
ok 2 - Gateway fixture healthy as separate process
ok 3 - Semantic Registry healthy with PostgreSQL 17
ok 4 - discovery traversed Semantic -> Gateway -> schema.gov.it SPARQL
ok 5 - RDF CONSTRUCT traversed Gateway and candidate was persisted
ok 6 - live candidate was adopted as DRAFT and read back
ok 7 - missing credentials and forged identity header rejected
ok 8 - invalid credentials rejected
ok 9 - service identity denied human approval
ok 10 - HTTPS workload token transport and missing/invalid Gateway bearer denial
TAP
python3 - "$evidence_dir/summary.json" "$request_id" "$candidate_id" "$artifact_id" <<'PY'
import json,sys,datetime
out={
  'schemaVersion':'1.0', 'pairwiseId':'semantic-gateway-live-v1',
  'status':'PASS', 'tests':{'catalogued':10,'executed':10,'passed':10,'failed':0,'skipped':0},
  'modules':['Semantic Model Registry','minimal Gateway fixture'],
  'runtime':{'java':'21','postgresql':'17','deployment':'separate containers'},
  'externalDependency':{'name':'schema.gov.it','mode':'LIVE','endpoint':'https://schema.gov.it/sparql'},
  'requestId':sys.argv[2], 'candidateId':sys.argv[3], 'artifactId':sys.argv[4],
  'productionReady':False,
  'identityMode':'TEST_ONLY_AUTHENTICATED_SERVICE',
  'normativeBaseline':'Reality Baseline v1.7 / Semantic PET v1.3 / Matrix v1.7',
  'limitations':['minimal Gateway fixture, not the full Urban API Gateway','test-only ephemeral service credential, TLS issuer and fixed bounded policy; no production IAM/SSO','no Kubernetes or HA test'],
  'completedAt':datetime.datetime.now(datetime.timezone.utc).isoformat()
}
open(sys.argv[1],'w').write(json.dumps(out,indent=2,ensure_ascii=False)+'\n')
PY
echo "PAIRWISE PASS: Semantic Registry <-> Gateway fixture <-> live schema.gov.it"
