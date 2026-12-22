#!/usr/bin/env bash
set -euo pipefail

start_dir="$PWD"
tmp="$(mktemp -d)"
trap 'cd "$start_dir" && rm -rf "$tmp"' EXIT
mkdir "$tmp/pairwise"
cp "$(dirname "$0")/run-semantic-gateway-live.sh" "$tmp/pairwise/live.sh"
cd "$tmp"
if ! command -v python3 >/dev/null; then
  python3() { python "$@"; }
  export -f python3
fi

# Stop at the first container launch after JSON validation.
docker() { if [[ "$1" == run ]]; then return 42; fi; }
sleep() { echo "$1" >> waits; }
export -f docker sleep
export NO_PROXY=127.0.0.1 no_proxy=127.0.0.1

python3 - <<'PY' &
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

class Handler(BaseHTTPRequestHandler):
    def do_POST(self):
        self.rfile.read(int(self.headers['Content-Length']))
        with open('calls', 'a') as log:
            print(self.path, file=log)
        status = {'/recover': 503, '/down': 503, '/bad': 404}[self.path]
        if self.path == '/recover' and self.server.recover:
            status = 200
        self.server.recover = True
        self.send_response(status)
        self.end_headers()
        if status == 200:
            self.wfile.write(b'{"results":{"bindings":[{}]}}')

server = HTTPServer(('127.0.0.1', 0), Handler)
server.recover = False
Path('port').write_text(str(server.server_port))
server.timeout = 0.1
while not Path('stop').exists():
    server.handle_request()
server.server_close()
PY
pid=$!
trap ': > stop; wait "$pid" || true; cd "$start_dir" && rm -rf "$tmp"' EXIT
for _ in {1..100}; do
  [[ -s port ]] && break
  command sleep 0.05
done
port="$(cat port)"

check() {
  local rc=0
  : > calls
  : > waits
  OUF_LIVE_SPARQL_URL="http://127.0.0.1:$port/$1" bash pairwise/live.sh 2>err || rc=$?
  [[ $rc == "$2" && $(wc -l < calls) -eq $3 && $(paste -sd, waits) == "$4" ]] || {
    cat err calls waits >&2
    exit 1
  }
  if [[ $rc == 75 ]]; then
    grep -Fx 'OUF_LIVE_UNAVAILABLE: servizio nazionale non disponibile (503, 4 tentativi)' err
    grep -F '::error title=Servizio nazionale non disponibile::' err
  elif grep -qE 'OUF_LIVE_UNAVAILABLE|::error' err; then
    exit 1
  fi
}
check recover 42 2 15
check down 75 4 15,30,60
check bad 22 1 ''
echo 'Live preflight OK'
