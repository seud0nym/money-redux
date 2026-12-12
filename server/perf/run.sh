#!/usr/bin/env bash
# The performance check of docs/schema-design.md D18.11, on a large synthetic book (synthetic data only).
#
#   server/perf/run.sh [runs]     # default 20 runs per configuration
#
# Compares xerial plain, sqlite-jdbc-crypt plain and sqlite-jdbc-crypt SQLCipher 4, each with SQLite's default page
# cache and with cache_size = -65536 (64 MiB). Every measurement is a fresh JVM. Books, results and the summary go
# to server/target/perf/. Run from anywhere; needs JDK 25 and Maven, like the build.
set -euo pipefail

runs="${1:-20}"
root="$(cd "$(dirname "$0")/../.." && pwd)"
out="$root/server/target/perf"
sample="$root/importer/mny/src/test/resources/synthetic/sample.mny"
mkdir -p "$out/books"
cd "$root"

for driver in crypt xerial; do
  profile=""
  if [ "$driver" = xerial ]; then profile="-Psqlite-xerial"; fi
  # One invocation, so the reactor resolves the sibling modules from their compiled classes. The classes are the
  # same on both drivers, which share their API.
  # shellcheck disable=SC2086
  mvn -B -q -ntp -pl server -am -Dweb.skip=true -DskipTests $profile test-compile dependency:build-classpath \
    -Dmdep.includeScope=test -Dmdep.outputFile="$out/classpath-$driver.txt"
done

cp_for() {
  # The server module's own classpath file is the last one written for it.
  echo "$root/server/target/test-classes:$root/server/target/classes:$(cat "$out/classpath-$1.txt")"
}

run() { # driver, then PerfCheck's arguments
  local driver="$1"
  shift
  java --enable-native-access=ALL-UNNAMED -cp "$(cp_for "$driver")" \
    io.github.seud0nym.moneyredux.server.PerfCheck "$@"
}

configs=("xerial plain" "crypt plain" "crypt cipher")
for c in "${configs[@]}"; do
  read -r driver format <<<"$c"
  book="$out/books/$driver-$format.book"
  if [ ! -f "$book" ]; then
    echo "generating $driver $format"
    run "$driver" generate "$book" "$format"
  fi
done

results="$out/results.txt"
: >"$results"
for cache in 0 65536; do
  for c in "${configs[@]}"; do
    read -r driver format <<<"$c"
    label="$driver-$format-cache$cache"
    echo "measuring $label"
    for _ in $(seq "$runs"); do
      run "$driver" measure "$out/books/$driver-$format.book" "$format" "$cache" "$label" "$sample" | tee -a "$results"
    done
  done
done

run crypt summarize "$results" | tee "$out/summary.md"
