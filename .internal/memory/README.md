# Whole-Run JVM memory soak

Run from the dvergr worktree with a new result stem for every invocation.

```sh
.internal/memory/jrun2.sh baseline-a
.internal/memory/jrun2.sh baseline-b
PROFILE=1 .internal/memory/jrun2.sh baseline-jfr
.internal/memory/jrun2.sh baseline-rows '{:verify-rows? true}'
```

Use Linux, JDK 25 and the Clojure CLI. The runner resolves this checkout’s dependencies and uses the measurement helper in `dev/memory`. It records the Spindel revision from the resolved basis. On a shared machine, invoke the script through the local JVM slot runner. The process uses a 1 GiB heap. Set `LIMIT` to change the default 1200-second deadline.

The default fixture warms up for two rounds and measures five. Each round opens two fresh rooms. Each room runs three scripted multi-turn agent Runs through automatic `:ctx` merge into a writable KB, scores an echo evaluation, and resumes a stopped Run at the last durable checkpoint. Each normal Run executes three provider steps, and the stop/resume chain completes three in total. The driver counts the successful scripted provider steps plus one verified echo step. The allocation numerator also includes the simulated failed provider entry, room open/close, merges, evaluations, checkpoint publication, pin sweep and fixture storage lifecycle. No model calls leave the process. Override counts with `:warmup-rounds`, `:rounds`, `:rooms`, `:runs` and `:steps` (minimum two). For an extended soak, use `LIMIT=1800` and scale rounds and Runs after the ordinary fixture completes.

The room's message database and KB use separate real Datahike in-memory stores. The registry and fork history use a real file-backed system DB in the per-run scratch home. The driver performs actual pin creation, checkpoint claim and pin sweep. It verifies concrete merge writes, scored evidence, resumed lineage and pin cleanup before closing the room. It then disposes its scratch store acquisitions and control registrations. The folder under the result stem ending in `-tmp` holds that run's isolated home, including intentionally persisted fork audit rows. File and heap series distinguish that history from resources still open. The soak omits external model transports, a long-running daemon, Geschichte/Git stores, and cross-process restart.

After each round the driver records post-GC heap, platform and snapshot-estimated virtual threads, Linux tasks and FDs, scratch and durable store files, room/store/connection counts, Run counts, native pins and weak references to each registered object. The default world layout exposes unretired runs and engine pins. The separate `:verify-rows? true` run retains the engine registry with its commit log disabled and reports full row frequencies. It is a diagnostic workload with different allocation behavior. Exit 2 means a gate failed and the EDN was saved. A JFR run adds sampled hot spots and available old-object references. Compare repeats with the same options and inspect raw histogram/JFR files when a scalar gate fails. See [design.md](design.md) for the pass criteria.
