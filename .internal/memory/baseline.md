# Dvergr whole-Run memory baseline

Dvergr `01a013bd` ran with its declared Spindel `186f923d` pin. The host had an Intel Core Ultra 7 258V and eight visible processors. The JVM was OpenJDK `25.0.5.1+2-1-26.04.1-Ubuntu` with `-Xmx1g`. See the [joint design](design.md), [soak runbook](README.md), and [Spindel baseline](../../../spindel-v2-memory/.internal/memory/baseline.md).

Each measured round opened and closed one room. Three LLM-path Runs took three deterministic turns each and merged actual Datahike KB writes. An echo Run completed and was scored by an evaluator. A two-step Run stopped after its checkpoint and the successor completed the remaining step. Each round verified six durable Run results, 13 counted steps, a native pin for the stopped Run, and zero residual pins after the sweep. The failed simulated model entry is included in the allocation numerator. The run used two in-memory Datahike stores per room and one persistent system DB for the isolated home. The warmup round ran the same work.

## First unprofiled result

[Run B](results/baseline-b.edn) admitted at 11.28 GiB available. The one-minute host load at start was 17.92. The five rounds completed 30 Runs and 65 counted steps.

| Measurement per counted step | Min | Median | Max |
| --- | ---: | ---: | ---: |
| Caller MiB | 0.991 | 0.996 | 1.011 |
| JVM MiB | 120.80 | 122.78 | 124.63 |
| Wall time (ms) | 498.9 | 621.8 | 781.4 |

| Quiescent metric | Warmup boundary through round five |
| --- | --- |
| Post-GC heap (bytes) | 153,502,144 → 152,026,952 → 152,566,712 → 152,830,096 → 152,921,328 → 153,028,736 |
| Heap slope and endpoint | +16.2 KiB/round, −462.3 KiB endpoint. Heap gate passed. |
| Open rooms, worlds, room stores, live Runs | Zero at every boundary |
| Datahike connections, virtual threads, FDs | 1, 0, 270 respectively at every boundary |
| Platform threads | 40 → 46 → 47 → 47 → 48 → 50 |
| Native checkpoint pins | Four held before each sweep, zero after each sweep |
| Weakly probed survivors | Same five warmup identities at every boundary |
| Terminal worlds inspected | 35, with zero unretired engine runs and zero engine pins |
| Persisted fork audit rows | 6 → 12 → 18 → 24 → 30 → 36 |
| File count | Scratch 266 throughout. System DB 245 → 2,339. |

The gated resource census failed due to platform-thread excess and the five surviving warmup identities. The inspected host tables, live engine work and checkpoint pins stayed at their allowances. The system DB intentionally persists terminal fork rows. It grew by 30 fork rows and about 13.0 MiB of files across five rounds. In the live histogram, the main shallow-class increases included 10,371 object arrays (+951 KiB), 5,083 bitmap nodes (+119 KiB), and 1,540 Datahike datoms (+60 KiB). This is compatible with storage/index history and live JVM initialization while total live heap stayed flat. File growth is measured independently from heap/FD growth.
