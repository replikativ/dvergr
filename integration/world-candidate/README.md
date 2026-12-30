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

Check the writer compatibility boundary in separate JVMs. The first run
uses Datahike 0.8.2080 and must refuse a missing guarded writer. The
second uses 0.8.2083 and must publish with an exact expected head.

```sh
clojure -M:world-versions:world-versions-test
clojure -M:world-versions:guarded-writer:world-versions-test
```

Before release replace the candidate Git coordinates with published artifacts
and repeat all three commands and the main suite. For a real deployment,
qualify migration on a cold copy under exclusive home ownership first.
