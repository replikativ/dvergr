#!/usr/bin/env bash
# The upstream sources and data that the benchmark and sandbox tests compare
# against, at pinned revisions. Without them those tests report pending (they
# skip). CI caches what this fetches, keyed by this file and
# fetch-sandbox.sh, so a pin bump fetches again. Run from the dvergr checkout:
# the checkouts go beside it (../tau2-bench, ../gorilla, ../dvergr-sandbox),
# the data where the providers read it by default (~/.cache/dvergr-bench).
set -euo pipefail

TAU2=b7ea9074c1cba482b30687fecdb5c8425fd6f619             # dvergr.benchmarks.tau2.telecom/upstream-revision
GORILLA=6ea57973c7a6097fd7c5915698c54c17c5b1b6c8          # dvergr.benchmarks.bfcl.core/upstream
SPREADSHEETBENCH=49b73a94775fb489063f60ca1865e3a650079a79 # benchmarks/reference/spreadsheetbench/fetch.sh
BIRD_ZIP=https://bird-bench.oss-cn-beijing.aliyuncs.com/dev.zip
BIRD_DBS="superhero"                                      # the databases the tests read

PARENT=$(cd .. && pwd)
DATA=${DVERGR_BENCH_CACHE:-$HOME/.cache/dvergr-bench}

# fetch URL SHA DIR [PATH...]: DIR at commit SHA, only PATHs when given
fetch() {
  local url=$1 sha=$2 dir=$3
  shift 3
  if [ "$(git -C "$dir" rev-parse HEAD 2>/dev/null || true)" = "$sha" ]; then
    echo "$dir at $sha (cached)"
    return
  fi
  rm -rf "$dir"
  git init -q "$dir"
  if [ $# -gt 0 ]; then
    git -C "$dir" sparse-checkout set --no-cone "$@"
  fi
  git -C "$dir" fetch -q --depth 1 "$url" "$sha"
  git -C "$dir" -c advice.detachedHead=false checkout -q FETCH_HEAD
  echo "$dir at $(git -C "$dir" rev-parse HEAD)"
}

fetch https://github.com/sierra-research/tau2-bench "$TAU2" "$PARENT/tau2-bench" /data/tau2/
fetch https://github.com/ShishirPatil/gorilla "$GORILLA" "$PARENT/gorilla"
# The sandbox stdlib whole: rooms import it as their workspace seed
# (DVERGR_SANDBOX_REPO, else ../dvergr-sandbox), and geschichte refuses to
# import a shallow repository.
"$(dirname "$0")/fetch-sandbox.sh" "$PARENT/dvergr-sandbox"

# SpreadsheetBench verified_400, unpacked from the pinned repository's tarball
SB=$DATA/spreadsheetbench/data/spreadsheetbench_verified_400
if [ ! -f "$SB/.revision" ] || [ "$(cat "$SB/.revision")" != "$SPREADSHEETBENCH" ]; then
  tmp=$(mktemp -d)
  fetch https://github.com/RUCKBReasoning/SpreadsheetBench "$SPREADSHEETBENCH" "$tmp/repo" \
    /data/spreadsheetbench_verified_400.tar.gz
  rm -rf "$SB"
  mkdir -p "$(dirname "$SB")"
  tar xzf "$tmp/repo/data/spreadsheetbench_verified_400.tar.gz" -C "$(dirname "$SB")"
  echo "$SPREADSHEETBENCH" > "$SB/.revision"
  rm -rf "$tmp"
fi
test -f "$SB/dataset.json"
echo "SpreadsheetBench verified_400 at $SB"

# BIRD's dev set: dev.json and the databases the tests read
BIRD=$DATA/bird/dev_20240627
have_bird() {
  test -f "$BIRD/dev.json" || return 1
  for db in $BIRD_DBS; do test -f "$BIRD/dev_databases/$db/$db.sqlite" || return 1; done
}
if ! have_bird; then
  tmp=$(mktemp -d)
  curl -sSfL -o "$tmp/dev.zip" "$BIRD_ZIP"
  mkdir -p "$(dirname "$BIRD")"
  (cd "$(dirname "$BIRD")" && jar xf "$tmp/dev.zip" dev_20240627/dev.json dev_20240627/dev_tables.json)
  (cd "$tmp" && jar xf dev.zip dev_20240627/dev_databases.zip)
  for db in $BIRD_DBS; do
    (cd "$BIRD" && jar xf "$tmp/dev_20240627/dev_databases.zip" "dev_databases/$db/$db.sqlite")
  done
  rm -rf "$tmp"
fi
have_bird
echo "BIRD dev set at $BIRD ($BIRD_DBS)"
