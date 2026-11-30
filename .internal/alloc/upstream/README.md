# Allocation benchmarks for Datahike and hasch

This project resolves Datahike 0.8.1910, hasch 0.4.104 and Konserve 0.9.394.
It has no Dvergr dependency. From this directory on the campaign host, run

```sh
timeout --kill-after=10s 600s ~/Development/spindel-work/bin/slot.sh \
  alloc-upstream ../run-jvm.sh -M -m bench 32 300
```

The benchmark alternates the first arm over five pairs after warmup. Caller
and all-thread allocation come from HotSpot's ThreadMXBean. Every arm reports
bytes per operation and elapsed nanoseconds per operation. Each schema size
uses one memory database with history and the commit graph enabled. The
benchmarks use a fixed immutable basis for pure `with` and storage projection.
The separate connection benchmark makes consecutive data-only commits.

- `paired-data-vs-fresh` compares one ordinary fact with a batch of new schema
  declarations. `paired-data-vs-reassert` compares the same fact with a repeat
  of the installed declarations on that basis. A diagnostic counts calls to
  `datahike.db.utils/rschema` and their synchronous allocation. The measurement
  pairs run with the original functions.
- `db-projection-vs-uuid` compares Datahike's `db->stored` with hashing the
  exact schema metadata on its own. `uuid-vs-carried-key` compares a full hash
  with reading its already computed value. The second arm estimates the hash
  portion available to save. A patched commit path also pays for identity
  checks and cache initialization.
- `normal-vs-cloned-digest` compares Hasch's default SHA-512 factory with a
  cloned fresh digest on this OpenJDK provider. The benchmark verifies equal
  hash bytes. `hasch-encoding` compares the existing small-input encoders with
  byte-exact single-array implementations on input containing both signed byte
  values and escaped controls.
- `datom-serialization-input` compares generating the existing Fressian
  payload for 256 Datoms by sequencing them or reading their typed fields.
  The resulting vectors are asserted equal. Fressian and file I/O are outside
  this isolated conversion measurement.
