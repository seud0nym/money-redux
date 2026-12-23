#!/usr/bin/env bash
# Starts a built Docker image and checks that it becomes healthy. Prints pass or fail only (and, on failure, the
# tail of the container's own log, which the server keeps free of user data).
set -u
image="${1:?usage: smoke-image.sh <image>}"
name="smoke-$$"
cleanup() { docker rm -f "$name" >/dev/null 2>&1; }
trap cleanup EXIT

docker run -d --name "$name" -p 8080:8080 "$image" >/dev/null || { echo "FAIL: the image did not start"; exit 1; }
for _ in $(seq 1 30); do
  if curl -fsS --max-time 5 http://127.0.0.1:8080/api/sign-in 2>/dev/null | grep -q '"firstAccountNeeded":true'; then
    # D18.7: crash files in an owner-only folder, and no core dumps.
    [ "$(docker exec "$name" stat -c %a /data/crash)" = "700" ] \
      || { echo "FAIL: /data/crash is not owner-only"; exit 1; }
    docker exec "$name" grep -Eq '^Max core file size +0 +0 ' /proc/1/limits \
      || { echo "FAIL: core dumps are not off"; exit 1; }
    echo "PASS: image is healthy"
    exit 0
  fi
  sleep 2
done
echo "FAIL: image did not become healthy"
docker logs "$name" 2>&1 | tail -n 20
exit 1
