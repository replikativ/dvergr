# Rehearsing a cold upgrade from Dvergr 0.2.463

Run this from the repository root on Linux with Git, Bash, GNU coreutils,
Clojure CLI, a supported JDK and writable space in `/dev/shm`.

```sh
integration/upgrade/rehearse.sh
```

The script takes no arguments. It creates a disposable synthetic home and a
local Git seed in a private temporary directory. Each application process
gets an isolated user home and a clean environment. Dependency resolution
uses the usual Maven and Git caches and may need network access.

The script prints the two source revisions. The baseline is
`28f1102d9ab85db57295836d256d4e5a8d7f7e47`, the 463rd revision with the
`0.2` build version. Keep that commit available in your clone. The candidate
is the current committed `HEAD`. Each source archive supplies its own
`deps.edn`, `src` and `resources`. This tests the source dependency graphs.
Packaged JARs and uncommitted changes are outside its coverage.

The rehearsal passed against candidate
`d6a7b909b0f5654e83630c6b4290379b509984aa` on Linux with OpenJDK 25
and Clojure CLI 1.12.0.1530. The four JVMs ran sequentially with 1 GiB
maximum heap each.

## What a pass establishes

1. The old JVM starts a headless daemon, creates a room, adds a fact to
   its Datahike knowledge base and commits a file in Geschichte. It checks
   both reads and records the home, room, registered systems, absolute
   scopes, grant permissions and physical store UUIDs for messages,
   knowledge and the repository. It closes the daemon and exits.
2. The launcher moves the stopped original offline and restores a complete
   copy at the **same absolute path**. It compares relative file paths and
   SHA-256 digests before opening the copy. The candidate checks the recorded
   identities and reads the original fact and file. It edits both stores
   in a private child, checks that the parent still reads the old values,
   approves the exact reviewed state and checks the published result.
3. A fresh candidate JVM reopens the home, checks the identities again
   and reads both facts and the updated file.
4. The launcher verifies that the offline original still matches its
   manifest, sets aside the upgraded copy and restores a second pristine
   copy at the same path. The old JVM checks the original data and
   identities. The launcher checks the offline manifest once more before
   reporting success. Temporary files are removed on exit.

## Boundaries

Dvergr records its canonical home path in `home.edn` and stores absolute
provider paths in its registry. Its home claim rejects a copy opened at
another path while the original is present. The rehearsal keeps one active
home throughout. It never rewrites provider paths, regenerates sidecar
identities or opens the offline original.

A restore returns to the pre-upgrade snapshot and loses subsequent writes.
This exercise does not establish that the old binary can open upgraded
data. It covers a clean shutdown of an idle, local, file-backed room.
Active Runs, outstanding approvals or publications, interrupted shutdown,
external providers, relocation and deployment-specific schemas need
separate checks. The two-store approval is observed after successful
completion. This exercise makes no claim of atomic cross-store publication.

## Recovering a withheld publication

A process may stop after a store advanced and before Dvergr saved its
receipt. Keep the original home, control ledger, providers and journals
together. Start one daemon with exclusive ownership of the home. The room
stays out of the registry while any decision is pending.

Use the trusted host API in `dvergr.orchestration.daemon`. Call
`(pending-publications daemon)` to list the withheld room incarnation UUIDs
and their approval UUIDs. Pass an exact pair to
`(reconcile-publication! daemon room-id decision-id confirm!)`.
The host function receives the durable journal row and the observed
outcome of each guarded store. Check the approval identity, the observed
effects and independent business and wallet receipts. The function must
be idempotent by approval UUID, and may return literal `true` only for a
verified settlement. Reject missing evidence. An advance of one store
alone cannot confirm the business decision.

Reconciliation never dispatches a store change again. Record the returned
receipt, including any partially published stores. After all withheld
decisions are resolved, stop the daemon normally and restart it. This
keeps admission closed until the regular boot sequence can rebuild the
room, recover reviews and finish receipt-based fork cleanup. Recheck the
room and its application state before sending it work.

The separate test `dvergr.system.publication-recovery-test` terminates a
writer JVM after a backend advance and exercises this path on a synthetic
file-backed home. It uses an unfunded fork and a single changed store.
