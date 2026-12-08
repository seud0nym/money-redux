#!/usr/bin/env bash
# Starts the runnable jar in server mode on a throwaway data folder and checks that the API and the bundled web UI
# answer. Prints pass or fail only: never the server's output.
set -u
jar="${1:?usage: smoke-jar.sh <jar>}"
work="$(mktemp -d)"
port=18099
java -jar "$jar" --mode=server --host=127.0.0.1 --port="$port" \
  --data-dir="$work/data" --log-dir="$work/logs" >"$work/server-output" 2>&1 &
pid=$!
cleanup() { kill "$pid" 2>/dev/null; wait "$pid" 2>/dev/null; rm -rf "$work"; }
trap cleanup EXIT

ok=0
for _ in $(seq 1 30); do
  if curl -fs "http://127.0.0.1:$port/api/health" | grep -q '"status":"ok"'; then ok=1; break; fi
  sleep 1
done
if [ "$ok" != 1 ]; then echo "FAIL: /api/health did not answer"; exit 1; fi
if ! curl -fs "http://127.0.0.1:$port/" | grep -qi 'id="root"'; then echo "FAIL: web UI not served"; exit 1; fi
echo "PASS: jar serves the API and the web UI"
