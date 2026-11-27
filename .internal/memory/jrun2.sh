#!/usr/bin/env bash
# Usage: [JAVA=/path/to/java] [LIMIT=1200] [PROFILE=0] jrun2.sh <stem> ['{:options ...}']
set -euo pipefail
cd "$(dirname "$0")/../.."
stem=${1:?supply a result stem}
[[ $stem =~ ^[a-zA-Z0-9_-]+$ ]]
opts=${2:-'{}'}
spindel=${SPINDEL_MEMORY_ROOT:-"$HOME/Development/spindel-v2-memory"}
cp_file=${DVERGR_TEST_CP:-"$HOME/Development/dvergr-v2-ledgerfix/.internal/ledgerfix/test.cp"}
export LIMIT=${LIMIT:-1200}
export MEMORY_PRODUCT=$(git rev-parse "${MEMORY_BASE:-01a013bd}")
git merge-base --is-ancestor "$MEMORY_PRODUCT" HEAD
git diff --quiet "$MEMORY_PRODUCT" -- src src-clients resources deps.edn
export MEMORY_HARNESS=$(git rev-parse HEAD)
export MEMORY_MEASURE_COMMIT=$(git -C "$spindel" rev-parse HEAD)
# Extract the exact pin from the pinned source entry in the provided classpath.
cp=$(<"$cp_file")
pin_path=$(tr ':' '\n' <<<"$cp" | sed -n 's@.*/org\.replikativ/spindel/\([0-9a-f]\{40\}\)/src$@\1@p')
pin=$(sed -n '/org.replikativ\/spindel \+{:git\/url/{n;s/.*:git\/sha "\([0-9a-f]*\)".*/\1/p;}' deps.edn)
[[ -n $pin && $pin == "$pin_path" ]] || { echo "Spindel pin in test classpath must match deps.edn" >&2; exit 2; }
export MEMORY_SPINDEL_PIN=$pin
export MEMORY_JAVA=${JAVA:-/usr/lib/jvm/java-25-openjdk-amd64/bin/java}
out="$PWD/.internal/memory/results/$stem"
export MEMORY_TMP="$out-tmp"
export DVERGR_HOME="$MEMORY_TMP/home"
if [[ -e $MEMORY_TMP ]]; then
  echo "Choose a fresh result stem or move the prior scratch directory: $MEMORY_TMP" >&2
  exit 2
fi
mkdir -p "$MEMORY_TMP"
flags=()
if [[ ${PROFILE:-0} == 1 ]]; then
  flags+=("-XX:StartFlightRecording=name=memory,settings=profile,maxsize=64m,path-to-gc-roots=true"
          "-XX:FlightRecorderOptions=repository=$MEMORY_TMP")
fi
args=(-Dspindel.missing-state=throw -cp "dev:$spindel/dev:$cp" clojure.main
      -m dvergr.memory-soak "$out" "$opts")
exec bash "$spindel/.internal/memory/slot-run.sh" "dvergr-memory-$stem" \
  "$spindel/.internal/memory/java25.sh" "${flags[@]}" "${args[@]}"
