# CLAUDE.md — Dvergr development notes

Dvergr is a Clojure agent harness built on the spindel FRP runtime: rooms, agents and their Runs are
reactive processes, each attempt runs in a forked world, and benchmarks are experiments over
certified Attempts. Rooms can run programs that agents write and that a supervisor searches over
on forks (`doc/room-programs.md`). Simmis (replikativ/simmis) is the user-facing application;
dvergr has no UI of its own (daemon, nREPL, MCP, Telegram). README.md is the product overview;
`doc/spec-v2.md` holds the accepted, normative contracts (it wins over older pages); `doc/` holds
the design (`doc/architecture.md`, `doc/programming-model.md`, `doc/worlds-and-forks.md`, `doc/runs.md`,
`doc/evaluation-model.md`, `doc/benchmarks.md`, `doc/room-workflows.md`; per-benchmark notes in
`benchmarks/doc/`, design history in `doc/design/`). `doc/homes.md` is what a home holds and how
an experiment uses one. `dvergr.doc-claims-test` checks that the docs' links, backticked
`ns/var` names and the `doc/…` paths in source exist: run it after moving or renaming either.

## Never use :reload-all

`:reload-all` reloads every library a namespace pulls in, and that has hung the REPL for good
(first seen with `io.aviso.ansi`). Use `:reload`:

```clojure
(require '[dvergr.core :as d] :reload)               ; good
(require '[dvergr.agent.program :as program] :reload)
;; (require '[dvergr.core :as d] :reload-all)        ; hangs; kill the REPL
```

## REPL

```bash
clj -M:dev:repl          # nREPL with dev + test + benchmarks/src on the classpath
clojure -M:cli           # daemon + nREPL (:7888), headless; --mcp adds MCP
```

`clj-nrepl-eval --discover-ports` finds a running nREPL. The README's "REPL quickstart" asks
two local reviewers with `d/fan-out` and closes the room in `finally`.
`dvergr.core/run` loads a stored Run (`(run room run-id)`); there is no one-shot "run this task"
call.

## Layout

```
dvergr.core              public facade (rooms, discourse, personas, Runs)
dvergr.chat.agent        agent turn loop; dvergr.chat.context per-chat state
dvergr.model.*           providers (api/{anthropic,openai,codex_subscription,claude_code}), gateway, registry
dvergr.tools             tool registry; the effect boundary is dvergr.effects
dvergr.agent.program     Runs: hire, supervisor, host work owned by a Run (on-worker!)
dvergr.agent.{evaluation,experiment,world,attempt,spend}   evaluation path
dvergr.agent.experiment.runner   run!/run-in/open-home!: experiments in a home's rooms, resume
dvergr.catalog.*         room workflows, case packs (casepack-cli), room-run, wiki benchmark, report
dvergr.mcp.*             MCP server (profiles; the `bench` profile has the catalog tools)
benchmarks/              tau2, BFCL, BIRD, SpreadsheetBench, AutomationBench, bank booking:
                         a separate artefact (org.replikativ/dvergr-benchmarks), on the
                         classpath with -A:benchmarks (included in :dev and :test);
                         benchmarks/reference/ runs BIRD and SpreadsheetBench as their
                         authors do (scripts, on no classpath)
examples/workflows/      room workflow bundles: bank-booking, competitors, contract-review (CUAD)
```

Tests: `clojure -M:test` (kaocha, both artefacts); one namespace with `--focus <ns>`. CI runs the
suite in 3 parallel containers, each on its share of the namespaces (`dvergr.test-split`, one
`test` check); `doc/testing.md` shows how to run a share locally and how to write waits that hold.
Format before committing: `clojure -M:ffix`.

## Models

`dvergr.model.registry` holds ids, prices (`:pricing`, per 1M tokens, incl. `:cache-read`) and
quirks; `resources/models.edn` adds Fireworks models, and `(registry/refresh-from-models-dev!
#{:fireworks})` overlays current prices.

- Subscriptions (no per-token bill; reports price them at list price via `:list-price-of`):
  `codex-subscription-luna`, `codex-subscription-sol` (Codex, GPT-5.6), `codex-subscription-luna-6`,
  `codex-subscription-sol-6.1`, `codex-subscription-astra-6`, `codex-subscription-sol-6.2`,
  `codex-subscription-astra-6.2` (Codex, GPT-6/6.1/6.2), `claude-code-haiku`,
  `claude-code-sonnet`, `claude-code-opus` (Claude Code CLI).
- Fireworks: `accounts/fireworks/models/minimax-m3`, `glm-5p3-flash`,
  `deepseek-v4p1-flash`, `glm-5p3`, `kimi-k3`. Key: `OPENAI_API_KEY` +
  `OPENAI_BASE_URL=https://api.fireworks.ai/inference/v1`, or `FIREWORKS_API_KEY`. An agent
  that pins no model and gets Fireworks as its provider runs `minimax-m3`
  (`providers/default-spec`); the registry's `:compaction-model` default and the `minimax`
  alias are `minimax-m3`.
- Vision defaults to Fireworks `accounts/fireworks/models/kimi-k3`; K3 and
  `glm-5p3-flash` accept images. Per-call `:model` overrides `DVERGR_VISION_MODEL`,
  which overrides `:defaults :vision-model` in models.edn. The registered provider
  must serve the selected model; known routing mismatches fail before HTTP with
  configuration guidance. `vision/describe` throws provider failures with
  `:status` (HTTP status) and `:message` (provider message) in ex-data.
- API: `claude-sonnet-4-6`, `claude-opus-4-7`, `claude-haiku-4-5`, `gpt-5.6-*`.

Claude Code CLI candidates call tools natively over MCP when they work in a room (room workflows;
`room/experiment!` starts a headless daemon for them) and through a text tool protocol otherwise
(protocol benchmarks such as BIRD and SpreadsheetBench). The Claude subscription's 7-day window is
shared with interactive use: the runner starts no new cell once a subscription window is 80 %
used or the experiment has taken ten points of it (`:allowance`, default `{:share 0.10 :pause-at
0.80}`; the result carries `:refused` and running again resumes). Separately, before each pass a
Claude Code experiment waits while a window is at least `:usage-pause-threshold` (0.97) used.

## Running benchmarks

- Each benchmark has `dvergr.benchmarks.<name>.experiment/run!`, or a room workflow
  (`clojure -M -m dvergr.catalog.room-run <bundle-dir> --models … --cases N --home DIR`). Both
  keep the experiment in a room of a dvergr **home** (`:dir` / `--home`): the system DB, the
  rooms' stores and `home.edn` (room-run adds its log, `dvergr.log`). `run!` is
  `runner/open-home!` (a headless daemon on that home, the process's for the call: no Telegram,
  web or MCP listener, no agents, schedules suspended, no storage GC) + `runner/run-in` +
  `runner/close-home!`: run it in its own JVM; in a process with a daemon pass `:daemon` (and
  `:experiment-id`) and it uses that daemon's home. A moved home is adopted, a copied one
  refused (`system.home/claim!`), and an old-layout dir (`artifacts/`) is refused (`doc/homes.md`).
- `room-run` calls in process the ops an MCP client calls (`ops/invoke` on the home's daemon,
  no MCP transport): `room_create` (once), `room_write` the bundle, `catalog_benchmark`, `job_status`
  until settled, `experiment_report`.
- Which room an experiment lives in depends on the path. `run!` keeps each ExperimentDef in a
  room of its own (`runner/experiment-slug`: readable id + the start of its content id), so a
  provider prompt or grader version bump is a new room. `room-run` keeps every version in the
  one room `<bundle name>`, as the experiment named `<bundle name>`; `catalog_benchmark` keeps it
  in its `room` (default: the new fixture room) under its `name` (deprecated alias `experiment`;
  default: a fresh one). A changed bundle or model list is a new ExperimentDef in that same
  room. `experiment_report` takes the ExperimentDef content id, which `catalog_benchmark`'s job
  returns as `experiment`.
- Running again on the same home (same experiment) resumes: cells with a verdict are kept,
  faulted cells re-run (and once more within the same run, `:fault-retries`). What a Run
  resolves only when it starts (the assembled system prompt, e.g. the sandbox pointer; the tools
  offered; the model an alias names) is not in the ExperimentDef: each Attempt records it as its
  inputs id (`program/run-inputs`), and a resume keeps a cell only while its candidate would
  get the same inputs now; the others re-run, their old Attempts stay in the store but count in
  no Scorecard (the report says how many re-ran). Attempts from before inputs ids (LLM and
  protocol candidates) count as stale and re-run once.
- The report is the room's, read through the `experiment_report` op (`runner/report dir`, the
  result's `:report`, `room-run` prints it or writes `--report FILE`): frontier with 95 %
  intervals, resources (tokens: input incl. cached, output; median/p90/summed/wall time;
  list-price cost), paired comparisons, failed checks. `runner/progress dir` and
  `runner/open-experiment` read a home back.
- Tune on the `:dev` split, report on `:eval`, and confirm a tuned change on questions not used
  for tuning. To compare candidates, read the report's Paired comparisons (exact McNemar on the
  cases where two candidates differ, Holm-adjusted; `baseline` picks the one to compare
  against); `doc/running-benchmarks.md` explains the table.
- One experiment JVM at a time on this machine, with an `-Xmx` cap.

## Spindel (the FRP runtime)

Namespaces: `org.replikativ.spindel.core :as spindel` (worlds, tasks, computations, effects,
combinators), `org.replikativ.spindel.yggdrasil :as ygg` (managed forks). Docs: `../spindel/docs/` (`concepts.md`, `engine.md`, `forking.md`, `effects.md`).

```clojure
(require '[org.replikativ.spindel.core :as spindel])

(def w (spindel/world))                       ; a room's world: dvergr.runtime.ctx/world
(spindel/with-world w
  (def a (spindel/signal 1))
  (def total (spindel/spin (* 2 (spindel/await (spindel/task (+ 1 2))))))  ; reactive computation
  (spindel/value total))                      ; host read, ONLY at the REPL/test/host boundary
(spindel/release-world! w)
```

Rules:

1. **Compose with `await`/`track` inside `task`/`spin` bodies; never `@deref` there.** `value`
   and deref are for the REPL/test/host boundary.
2. **Never block inside a body.** Bodies run on their world's gate, so blocking I/O there stalls
   the world. Run blocking work as the enclosing task's `offload` (`dvergr.runtime.host/blocking`,
   `spindel/await-op` for cancellable host work) or as a demanded `spindel/blocking` computation, as
   dvergr's evaluation and Run code does. Host work that belongs to a Run runs as that Run's
   task (`dvergr.agent.program/on-worker!`, `host/blocking` in its body), so cancelling the Run
   cancels it. Engine threads are never interrupt targets; cancel through the engine (`spindel/cancel-task!`,
   `spindel/race`, `spindel/timeout`).
3. **Select the world with `spindel/with-world`** where host code creates tasks, computations or sources; evaluate a
   room's work in the room's world (`dvergr.discourse/with-room`).
4. **Signals for the external world** (UI input, clocks, config); **sync primitives for internal
   coordination**: `spindel/deferred`/`deliver!`, `spindel/mailbox`/`post!`,
   `spindel/semaphore`, `spindel/stream`/`append!`; admission of concurrent work:
   `dvergr.sandbox.work`.
5. **Fork for isolation**: `spindel/fork!` is O(1) copy-on-write; an attempt's world is a fork,
   certified then discarded or settled (`ygg/fork!`, `ygg/merge!`, `ygg/discard!`).
6. **Combinators**: `spindel/parallel`, `spindel/race`, `spindel/timeout`, `spindel/timer` (a
   computation that settles after ms; `spindel/sleep` suspends a body), …

An agent is a long-lived reactive process (inbox mailbox, outbox, control deferred), not a
function call; multi-agent patterns (pipeline, fan-out, race, debate, manager–worker,
request–response) compose these primitives. `doc/programming-model.md` and
`doc/runs.md` describe the real ones; sketches elsewhere (and `doc/design/`, the design history)
are pseudocode.
