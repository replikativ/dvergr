# Canonical publication and restart

This opt-in host journal records one approved room decision per UUID. It
uses one trusted, pre-existing local directory with advisory locks, atomic
file replacement and fsync for files and the directory. Keep the directory
outside the stores being published. Its contents must survive restarts.
Back it up with the stores. A missing journal is never evidence that old
roots are disposable.

1. Register durable stores in the root and persist the room ID, incarnation,
   physical store configuration and session inventory before creating private
   roots. Each changed store needs the revision-fenced writer. Keep canonical
   history monotone and preserve every protected version. Memory stores and
   ephemeral room identities cannot support restart.
2. Retain a review with the root as parent. Include all unchanged read and
   grant dependencies. Inspect both versions through Spindel. Call
   `publication/proposal` with a fresh UUID, root, review and ordered vector
   of changed store IDs. Authorize the exact returned `:state`, including room
   incarnations, versions, roots, guards and order.
3. Under host exclusion of other changes to guards and external grants, call
   `publication/publish!` with directory, current root, original proposal and approved state.
   This blocks through the backend operation. The journal lock excludes
   competing dispatch and recovery in this directory. The host still owns
   fencing of independent writers and workers. The approval and all
   potentially affected stores are durable before dispatch. The next durable
   record contains acknowledged effects, uncertainty and outstanding work.
   A process loss between these writes leaves all changed stores uncertain.
   Reusing a decision ID always fails.
4. On restart, use `publication/records` before any cleanup. Reopen the same
   stores and room incarnation with a new world. Retain the original named
   protections. Call `publication/recover!` with directory, room, decision ID
   and a trusted predicate. It must confirm from independent host evidence
   that old operations have physically ended, no delayed request can commit
   and cleanup is excluded. A timeout, a missing client or acquiring the
   journal lock does not establish this. Recovery reacquires protected views
   and records canonical observations. It never publishes or compensates.
5. Preserve the returned holder until the host has settled or given up the
   work. Record business decisions and wallet outcomes separately. Observe
   `:included` as evidence of physical inclusion only. Every further dispatch
   requires fresh preparation and approval. Only clean proven dead sessions
   after all their decisions and other obligations have been reconciled.
   An interrupted recovery may leave additional roots in a session recorded
   in `:recoveries`. Keep all protections through uncertain journal writes.

The runtime room scheduler, wallet and boot cleanup are not switched by
this integration. Never discard a retained holder because a call threw.

Run the refusal checks with Datahike 0.8.2080 using
`clojure -M:world-versions:world-versions-test`. Exercise the guarded
writer, partial outcomes, lost replies and recovery after a child JVM
exits during the first publication with these commands.

```sh
clojure -X:deps prep :aliases '[:world-versions :guarded-writer :world-versions-test]'
clojure -M:world-versions:guarded-writer:world-versions-test
```
