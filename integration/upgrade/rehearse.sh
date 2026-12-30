#!/usr/bin/env bash
# Exercise only a new, disposable home. No home, data or credentials as inputs.
set -euo pipefail
umask 077
cd "$(dirname "$0")/../.."
driver="$PWD/integration/upgrade/exercise.clj"
baseline=28f1102d9ab85db57295836d256d4e5a8d7f7e47
candidate=$(git rev-parse HEAD)
scratch=$(mktemp -d /dev/shm/dvergr-upgrade.XXXXXXXX)
trap 'rm -rf -- "$scratch"' EXIT
mkdir "$scratch"/{user,tmp,active,old,new}
export TMPDIR="$scratch/tmp"
export DVERGR_HOME="$scratch/active"

# Resolve each tree's actual production dependencies. No candidate sources
# on the old classpath, user aliases, test overrides or classpath reuse.
prepare() {
    local tree=$1 commit=$2
    echo "$tree Dvergr $commit"
    git archive "$commit" deps.edn src resources | tar -x -C "$scratch/$tree"
    (cd "$scratch/$tree" && clojure -Srepro -J-Xmx512m -J-Djava.io.tmpdir="$TMPDIR" -Spath > classpath)
}
prepare old "$baseline"
prepare new "$candidate"

# Supply a local bootstrap repository. Only synthetic content and identity
# are visible to the applications, even when the caller has a daemon running.
isolated() {
    env -i PATH="$PATH" HOME="$scratch/user" LANG=C.UTF-8 TMPDIR="$TMPDIR" \
        DVERGR_HOME="$DVERGR_HOME" DVERGR_SANDBOX_REPO="$scratch/seed" "$@"
}
isolated git init -q -b main "$scratch/seed"
echo '(ns user)' > "$scratch/seed/user.clj"
isolated git -C "$scratch/seed" add user.clj
isolated git -C "$scratch/seed" -c user.name=Fixture -c user.email=test@example.invalid commit -qm seed

phase() {
    local tree=$1 action=$2
    echo "Starting $tree JVM for $action"
    (cd "$scratch/$tree" && isolated java -Xmx1024m -XX:TieredStopAtLevel=1 \
        -Duser.home="$scratch/user" -Djava.io.tmpdir="$TMPDIR" \
        -cp "$(cat classpath)" clojure.main "$driver" "$action")
}
manifest() {
    (cd "$1" && find . -type f -print0 | LC_ALL=C sort -z | xargs -0 sha256sum)
}

phase old create
# Each foreground process has stopped its daemon and exited. Keep the exact
# canonical path in home.edn, registry scopes and provider locators.
mv "$scratch/active" "$scratch/offline"
manifest "$scratch/offline" > "$scratch/before"
cp -a "$scratch/offline" "$scratch/active"
manifest "$scratch/active" | cmp "$scratch/before" -
phase new approve
phase new restart
manifest "$scratch/offline" | cmp "$scratch/before" -

# Rehearse rollback from the untouched original on a separate restore.
mv "$scratch/active" "$scratch/upgraded"
cp -a "$scratch/offline" "$scratch/active"
phase old restore
manifest "$scratch/offline" | cmp "$scratch/before" -
echo "PASS: private changes approved, restart verified, original unchanged, old restore readable"
