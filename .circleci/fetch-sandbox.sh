#!/usr/bin/env bash
# fetch-sandbox.sh DIR: the sandbox stdlib (replikativ/dvergr-sandbox) at its
# pinned revision, as a full clone in DIR. Rooms import it as their workspace
# seed (point DVERGR_SANDBOX_REPO at DIR); geschichte refuses to import a
# shallow repository. Without it every new room clones the stdlib from GitHub.
# CI caches DIR, keyed by this file, so a pin bump here fetches again.
set -euo pipefail

SANDBOX=6e5315f7f96146bfb9205bacd20c868ba1766ae4 # replikativ/dvergr-sandbox
DIR=$1

if [ "$(git -C "$DIR" rev-parse HEAD 2>/dev/null || true)" = "$SANDBOX" ] &&
  [ "$(git -C "$DIR" rev-parse --is-shallow-repository)" = "false" ]; then
  echo "$DIR at $SANDBOX (cached)"
  exit 0
fi
rm -rf "$DIR"
git clone -q https://github.com/replikativ/dvergr-sandbox "$DIR"
git -C "$DIR" checkout -q -B main "$SANDBOX"
echo "$DIR at $(git -C "$DIR" rev-parse HEAD)"
