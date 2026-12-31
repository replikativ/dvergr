# Controlled room qualification

Run from the repository root with the same dependencies as the daemon.

```sh
clojure -X:deps prep
clojure -J-Xmx1600m -M:world-candidate:world-candidate-test
```

The suite uses disposable stores. It exercises the production registry,
Run lifecycle, scheduler receipts, Kontor wallet and durable publication
journal. See the [versioned room contract](../../doc/world-rooms.md) for
ownership, cutover and reopening requirements.

The Geschichte test runs two sibling helpers concurrently. A later
human edit requires fresh approval. The [durable room test](dvergr/rooms/durable_mount_test.clj)
also schedules this work, checks the charge and halts a child JVM after
the guarded writer advances but before the host receives its reply. On
restart, admission stays closed until settlement. The test repeats the
decision, checks both helper files and the human edit, then reopens once
more to check the receipt, wallet and hold inventory. The [Scriptum fixture](dvergr/rooms/scriptum_test.clj)
runs a scheduled helper with three stores. It edits a file, writes a newly
attached Datahike database and prepares a search index against a newer
private target. After another edit it restores the exact versions held
for review while the owner remains open.

This fixture uses a new dedicated index registered as `:data`. The host
persists independent enrollment and authority UUIDs, sets
`:proposal-only? true` to reject canonical publication before dispatch, and keeps the owner
open through cleanup. The test checks the wallet and schedule receipt,
then reopens the index and checks the immutable seed. Existing daemon
search indexes stay unchanged.

Check the writer compatibility boundary in separate JVMs. The first run
uses Datahike 0.8.2080 and must refuse a missing guarded writer. The
second uses 0.8.2087 and must publish with an exact expected head.

```sh
clojure -M:world-versions:world-versions-test
clojure -M:world-versions:guarded-writer:world-versions-test
```

Before release replace the candidate Git coordinates with published artifacts
and repeat all three commands and the main suite. For a real deployment,
qualify migration on a cold copy under exclusive home ownership first.
