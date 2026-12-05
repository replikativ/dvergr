# Matter memo (fake-model fixture)

A tiny legal-style bundle that runs end to end with the deterministic fake models
(`dvergr.model.fake`): no model is called, nothing is billed, and every run gives the same
Attempts. Each case writes `/out/memo.md` and `/out/tracker.edn`, and the bundle's `:judge` is
`fake/judge`.

- `cases/<id>/fake.edn`: the script `fake/replay` plays in that case's world.
- `cases/<id>/judgements.edn`: what `fake/judge` answers, by criterion id (the `:id` of the
  checker's `judge-requests`).
- `calibration.edn`: the reference answer and damaged variants (`catalog_calibrate`), with the
  judgements it is calibrated with.

Case `alpha` passes every check (reward 1.0); case `beta` gets one status wrong and leaves one
issue out of the memo (reward 2/3).

```bash
clojure -M -m dvergr.catalog.room-run examples/workflows/fake-memo \
  --models fake/replay --fake-models --home target/fake-memo
```

`--fake-models` enables the fakes on that home; without it, admission refuses `fake/replay` and
`fake/judge`. The report says that fake models ran. See `doc/room-workflows.md`, "Fake models".
