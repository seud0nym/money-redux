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
manifest_version="$(unzip -p "$jar" META-INF/MANIFEST.MF | sed -n 's/^Implementation-Version: //p' | tr -d '\r')"
if [[ -z "$manifest_version" || "$version" != "money-redux $manifest_version ("* ]]; then
  echo "FAIL: the jar's version option does not match its manifest"
  exit 1
fi
metadata="$(unzip -p "$jar" git.properties)"
actual_keys="$(printf '%s\n' "$metadata" | sed -n '/^[^#]/s/=.*//p' | sort)"
expected_keys="$(printf '%s\n' git.build.time git.commit.id.abbrev git.commit.id.full git.commit.time git.dirty | sort)"
if [[ "$actual_keys" != "$expected_keys" ]]; then
  echo "FAIL: the jar contains unexpected build metadata"
  exit 1
fi
full_commit="$(printf '%s\n' "$metadata" | sed -n 's/^git.commit.id.full=//p')"
short_commit="$(printf '%s\n' "$metadata" | sed -n 's/^git.commit.id.abbrev=//p')"
if [[ ! "$full_commit" =~ ^[0-9a-f]{40}$ || "$short_commit" != "${full_commit:0:7}" ]]; then
  echo "FAIL: the jar's commit metadata is incomplete"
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

# The one route that needs no session.
ok=0
for _ in $(seq 1 30); do
  if curl -fs "http://127.0.0.1:$port/api/sign-in" | grep -q '"firstAccountNeeded":true'; then ok=1; break; fi
  sleep 1
done
if [ "$ok" != 1 ]; then echo "FAIL: /api/sign-in did not answer"; exit 1; fi
if [ "$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$port/api/book/state")" != 401 ]; then
  echo "FAIL: the API answered without a sign-in"; exit 1
fi
if ! curl -fs "http://127.0.0.1:$port/" | grep -qi 'id="root"'; then echo "FAIL: web UI not served"; exit 1; fi
echo "PASS: jar serves the API and the web UI"
