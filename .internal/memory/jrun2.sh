#!/usr/bin/env bash
# Run with a JDK 25 Clojure CLI on Linux.
set -euo pipefail
cd "$(dirname "$0")/../.."
stem=${1:?supply a fresh result stem}
[[ $stem =~ ^[a-zA-Z0-9_-]+$ ]]
opts=${2:-'{}'}
out="$PWD/.internal/memory/results/$stem"
mkdir -p "$(dirname "$out")"
# mkdir claims the scratch directory atomically and preserves earlier runs.
export MEMORY_TMP="$out-tmp"
mkdir "$MEMORY_TMP"
export DVERGR_HOME="$MEMORY_TMP/home"
export MEMORY_PRODUCT=$(git rev-parse HEAD)
export MEMORY_HARNESS=$MEMORY_PRODUCT
export MEMORY_MEASURE_COMMIT=$(git log -1 --format=%H -- dev/memory/measure.clj)
flags=("-J-Xmx1g" "-J-Djava.io.tmpdir=$MEMORY_TMP" "-J-Dspindel.missing-state=throw")
if [[ ${PROFILE:-0} == 1 ]]; then
  flags+=("-J-XX:StartFlightRecording=name=memory,settings=profile,maxsize=64m,path-to-gc-roots=true"
          "-J-XX:FlightRecorderOptions=repository=$MEMORY_TMP")
fi
exec timeout --kill-after=10s "${LIMIT:-1200}s" clojure -Srepro "${flags[@]}" \
  -M:memory-soak -m dvergr.memory-soak "$out" "$opts"
