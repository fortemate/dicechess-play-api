#!/usr/bin/env bash
# Hermetic tests for scripts/post-deploy-check.sh rulesVersion checks (PLAY_GAME=0, local mock server).
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SCRIPT="$REPO_ROOT/scripts/post-deploy-check.sh"

TMPDIR_ROOT="$(mktemp -d)"
SERVER_PID=""
cleanup() {
  if [ -n "$SERVER_PID" ]; then
    kill "$SERVER_PID" 2>/dev/null || true
    wait "$SERVER_PID" 2>/dev/null || true
  fi
  rm -rf "$TMPDIR_ROOT"
}
trap cleanup EXIT

cat >"$TMPDIR_ROOT/mock_api.py" <<'PY'
import http.server
import json
import os
import sys

health_payload = json.loads(sys.argv[2])
port_file = sys.argv[1]

class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, format, *args):
        pass
    def do_GET(self):
        if self.path == "/health":
            body = json.dumps(health_payload).encode()
        elif self.path == "/version":
            body = json.dumps("v0.16.9").encode()
        elif self.path == "/lobby/bots":
            body = json.dumps({"bots": [{"team": "demo", "name": "bot", "available": True, "provisional": True}]}).encode()
        else:
            self.send_response(404)
            self.end_headers()
            return
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

server = http.server.HTTPServer(("127.0.0.1", 0), Handler)
with open(port_file, "w") as f:
    f.write(str(server.server_port))
server.serve_forever()
PY

MOCK_PORT=""
start_server() {
  local payload="$1"
  local port_file="$TMPDIR_ROOT/port"
  rm -f "$port_file"
  python3 "$TMPDIR_ROOT/mock_api.py" "$port_file" "$payload" >/dev/null 2>&1 &
  SERVER_PID=$!
  for _ in $(seq 1 30); do
    if [ -s "$port_file" ]; then
      MOCK_PORT="$(cat "$port_file")"
      return 0
    fi
    sleep 0.1
  done
  echo "mock server failed to start" >&2
  exit 1
}

stop_server() {
  if [ -n "$SERVER_PID" ]; then
    kill "$SERVER_PID" 2>/dev/null || true
    wait "$SERVER_PID" 2>/dev/null || true
    SERVER_PID=""
  fi
}

# Case 1: matching EXPECT_RULES_VERSION passes and prints rulesVersion
start_server '{"status":"ok","version":"v0.16.9","rulesVersion":"0.19.2"}'
OUT=$(BASE_URL="http://127.0.0.1:$MOCK_PORT" PLAY_GAME=0 EXPECT_VERSION=v0.16.9 EXPECT_RULES_VERSION=0.19.2 bash "$SCRIPT")
stop_server
printf '%s\n' "$OUT" | grep -q "rulesVersion=0.19.2" || { echo "FAIL [match]: missing rulesVersion in output" >&2; exit 1; }
echo "PASS [match]"

# Case 2: mismatched EXPECT_RULES_VERSION fails loudly
start_server '{"status":"ok","version":"v0.16.9","rulesVersion":"0.19.2"}'
rc=0
OUT_ERR=$(BASE_URL="http://127.0.0.1:$MOCK_PORT" PLAY_GAME=0 EXPECT_RULES_VERSION=0.19.1 bash "$SCRIPT" 2>&1) || rc=$?
stop_server
[ "$rc" -ne 0 ] || { echo "FAIL [mismatch]: expected non-zero exit" >&2; exit 1; }
printf '%s\n' "$OUT_ERR" | grep -q "expected 0.19.1" || { echo "FAIL [mismatch]: unexpected error $OUT_ERR" >&2; exit 1; }
echo "PASS [mismatch]"

# Case 3: missing rulesVersion in /health fails
start_server '{"status":"ok","version":"v0.16.9"}'
rc=0
OUT_MISSING=$(BASE_URL="http://127.0.0.1:$MOCK_PORT" PLAY_GAME=0 bash "$SCRIPT" 2>&1) || rc=$?
stop_server
[ "$rc" -ne 0 ] || { echo "FAIL [missing]: expected non-zero exit" >&2; exit 1; }
echo "PASS [missing]"

echo "All post-deploy-check rulesVersion tests passed."
