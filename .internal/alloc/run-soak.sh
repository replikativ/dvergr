#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
stem=${1:?fresh result stem}
profile=${2:-ordinary}
product=${3:-worktree}
[[ $stem =~ ^[a-zA-Z0-9_-]+$ ]]
out="$PWD/.internal/alloc/results/$stem"
export JAVA_CMD=/usr/lib/jvm/java-25-openjdk-amd64/bin/java
export MEMORY_TMP="$out-tmp"
export DVERGR_HOME="$MEMORY_TMP/home"
export MEMORY_HARNESS=$(git rev-parse 2ea2dae9)
export MEMORY_MEASURE_COMMIT=$(git log -1 --format=%H -- dev/memory/measure.clj)
export MEMORY_PRODUCT=$(git rev-parse HEAD)
if [[ $product == worktree ]] && ! git diff --quiet HEAD -- src; then
  export MEMORY_PRODUCT="$MEMORY_PRODUCT+$(git diff HEAD -- src | git hash-object --stdin)"
fi
admission=$(awk '/MemAvailable:/ {print $2}' /proc/meminfo)
while (( admission < 6291456 )); do
  sleep 10
  admission=$(awk '/MemAvailable:/ {print $2}' /proc/meminfo)
done
export MEMORY_ADMITTED_KIB=$admission
mkdir "$MEMORY_TMP"
flags=("-J-Xmx1g" "-J-Djava.io.tmpdir=$MEMORY_TMP" "-J-Dspindel.missing-state=throw")
if [[ $profile == jfr ]]; then
  flags+=("-J-XX:StartFlightRecording=name=memory,settings=profile,maxsize=256m,jdk.ObjectAllocationSample#throttle=1000/s"
          "-J-XX:FlightRecorderOptions=repository=$MEMORY_TMP,stackdepth=128")
fi
paths='"src" "resources" ".internal/alloc"'
main=dvergr.memory-soak
if [[ $profile == jfr ]]; then main=alloc-profile; fi
if [[ $product == baseline ]]; then
  export MEMORY_PRODUCT=$(git rev-parse 2ea2dae9)
  paths='".internal/alloc/baseline/src" "resources" ".internal/alloc"'
fi
exec clojure -Srepro -Sdeps "{:paths [$paths]}" "${flags[@]}" -M:memory-soak \
  -m "$main" "$out" '{:verify-rows? false}'
