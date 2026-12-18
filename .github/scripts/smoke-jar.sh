#!/usr/bin/env bash
# Starts the runnable jar in server mode on a throwaway data folder and checks that the API and the bundled web UI
# answer. Prints pass or fail only: never the server's output.
set -u
jar="${1:?usage: smoke-jar.sh <jar>}"
version="$(java -jar "$jar" --version 2>/dev/null)"
if [[ ! "$version" =~ ^money-redux\ [^[:space:]]+\ \([0-9a-f]{7},\ [0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z\)$ ]]; then
  echo "FAIL: the jar did not report its version and commit"
  exit 1
fi
work="$(mktemp -d)"
java -jar "$jar" --mode=server --host=127.0.0.1 --port=0 \
  --data-dir="$work/data" --log-dir="$work/logs" >"$work/server-output" 2>&1 &
pid=$!
cleanup() { kill "$pid" 2>/dev/null; wait "$pid" 2>/dev/null; rm -rf "$work"; }
trap cleanup EXIT

# A free port chosen by the server, read from this process's own startup event (never a fixed port another
# instance could hold). Only the port number is taken from the output.
port=""
for _ in $(seq 1 60); do
  if ! kill -0 "$pid" 2>/dev/null; then echo "FAIL: the jar exited before it started"; exit 1; fi
  port="$(sed -n 's/.*event=server.started .*port=\([0-9][0-9]*\).*/\1/p' "$work/server-output" | head -n 1)"
  [ -n "$port" ] && break
  sleep 1
done
if [ -z "$port" ]; then echo "FAIL: the jar did not report that it started"; exit 1; fi

ok=0
for _ in $(seq 1 30); do
  if curl -fs "http://127.0.0.1:$port/api/health" | grep -q '"status":"ok"'; then ok=1; break; fi
  sleep 1
done
if [ "$ok" != 1 ]; then echo "FAIL: /api/health did not answer"; exit 1; fi
if ! curl -fs "http://127.0.0.1:$port/" | grep -qi 'id="root"'; then echo "FAIL: web UI not served"; exit 1; fi
echo "PASS: jar serves the API and the web UI"
