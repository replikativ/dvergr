#!/usr/bin/env bash
# The test namespaces that skip without the upstream sources and data
# fetch-upstream.sh provides: those whose skip message names one of them.
set -euo pipefail
cd "$(dirname "$0")/.."
grep -rlE 'skip! .*(no \.\./tau2-bench|no \.\./gorilla|no \.\./dvergr-sandbox|no BIRD|no SpreadsheetBench)' \
  test benchmarks/test --include='*_test.clj' --include='*_test.cljc' |
  sed -e 's|^benchmarks/test/||' -e 's|^test/||' -e 's|\.cljc\?$||' -e 's|/|.|g' -e 's|_|-|g' | sort
