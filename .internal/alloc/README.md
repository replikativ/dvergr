# Reproduce the Dvergr allocation comparison

Run from the Dvergr worktree. The baseline uses the product source from
`2ea2dae9` with the same dependency manifest, harness and settings used
for the candidate. Create its source overlay once.

```sh
mkdir -p .internal/alloc/baseline .internal/alloc/results
git archive 2ea2dae9 src | tar -x -C .internal/alloc/baseline
```

Run ordinary trials in A/B and B/A order. Each stem must be fresh.

```sh
slot=~/Development/spindel-work/bin/slot.sh
timeout --kill-after=10s 900s "$slot" alloc-a1 .internal/alloc/run-soak.sh a1 ordinary baseline
timeout --kill-after=10s 900s "$slot" alloc-b1 .internal/alloc/run-soak.sh b1 ordinary worktree
timeout --kill-after=10s 900s "$slot" alloc-b2 .internal/alloc/run-soak.sh b2 ordinary worktree
timeout --kill-after=10s 900s "$slot" alloc-a2 .internal/alloc/run-soak.sh a2 ordinary baseline
bb .internal/alloc/summarize.clj a1 b1 b2 a2
```

For JFR, use `jfr` in place of `ordinary`. The wrapper records transaction
spans with caller frames and groups weighted allocation samples from the
soak's measured windows. The JFR file, summarized stacks and soak counters
are under `results/`, along with the isolated data directory for each run.
The script waits for 6 GiB of available RAM before starting each JVM.

The separate library-only project reproduces the costs of reverse
schema, metadata hashing, Hasch encoding and Datom encoding.
[Standalone benchmark](upstream/README.md)
