# Running benchmarks

How to run a benchmark or a case pack, what the numbers in its report mean,
and what an experiment guarantees. `doc/benchmarks.md` lists the benchmarks,
`benchmarks/doc/` describes each one, and `doc/room-workflows.md` the bundle format.

## Run one

Every benchmark has an `experiment/run!` in `benchmarks/` (on the classpath
with `-M:benchmarks`, included in `:dev` and `:test`). Its `:dir` is a dvergr
**home** ([homes.md](homes.md)): `run!` opens it with a headless daemon (no
Telegram or MCP listener, no agents, schedules suspended, no storage GC;
`runner/open-home!`), keeps the experiment in a room of it, runs it
(`runner/run-in`) and closes the home again, whatever happens. The home is the
process's for the call, so run it in its own JVM; in a process that runs a
daemon, pass `:daemon` (and an `:experiment-id`) and it runs in that daemon's
home. A moved home is adopted; a copied one is refused.

```clojure
(require '[dvergr.benchmarks.bird.experiment :as bird])
(bird/run! {:dir "runs/bird-held-out" :split :eval :sample 10 :seed 1
            :parallelism 2
            :source :development :amount-dollars 100
            :candidates [{:id :sqlite  :model "codex-subscription-luna" :engine :sqlite}
                         {:id :datalog :model "codex-subscription-luna" :engine :datalog}]})
```

The same shape for `spreadsheetbench.experiment`, `tau2.experiment`,
`bfcl.experiment` and `automationbench.experiment`. A room workflow or case
pack (a directory with `workflow.edn`, `checker.clj`, cases) runs from the
command line:

```bash
clojure -M -m dvergr.catalog.room-run examples/workflows/bank-booking \
  --models codex-subscription-luna,claude-code-haiku --cases 30 --home runs/bank-booking \
  --source development --amount-dollars 100 --budget-dollars 1
```

Both examples assume a funded development account. For a new CLI home an operator can
include `--top-up-dollars 100 --who lab --why "initial benchmark budget"` on the first
invocation. Omit those flags on subsequent invocations. Each CLI top-up is a new payment.
For a retryable payment use `wallet_topup` with a stable UUID.

`room-run` calls the ops an MCP client calls, in process (`dvergr.ops/invoke`
on the home's daemon, no MCP transport): it opens the home (default
`$DVERGR_HOME/workflow-runs/<bundle name>` when `DVERGR_HOME` is set, else
`workflow-runs/<bundle name>` in the working directory; a home of its own, since a
daemon may have `DVERGR_HOME` itself open), creates the room `bank-booking` there, writes
the bundle into its workspace with `room_write`, runs `catalog_benchmark` into
that room, polls `job_status` until the job is over and settled, and prints the report from
`experiment_report` (or writes it to `--report FILE`). stdout has progress lines (the job
status's `progress`: cells done of the total, faults, phase) and the report; the
log goes to `<home>/dvergr.log`. The exit code is 1 when cells did not finish. Inside a
daemon, use the `catalog_benchmark` MCP tool (the `bench` profile) or
`runner/run-in`.

A table of historical cases becomes a case pack with
`clojure -M -m dvergr.catalog.casepack-cli <table.csv> --id … --inputs … --outcome col:rule
--out <dir>` (or `dvergr.catalog.casepack/from-table` and `write-dir!`); certification
(`certification.edn`) lists the cases that cannot grade an answer and why: no id, a
duplicate id (every row with it is dropped), unlabelled, conflicting outcomes, a missing
attachment, or a recorded outcome the checker does not accept as the right answer
(`outcome-not-gradable`, e.g. an amount that is not a number).

## What runs where

Every benchmark takes the same path: `runner/run!` → `experiment/run` → one
evaluation per cell in a fork of the experiment Room, certified into its store,
then discarded. What lives in the fork differs:

| Benchmark | The candidate's world |
| --- | --- |
| Room workflows, case packs, wiki | the fork's files and sandbox (Claude Code CLI candidates reach them over MCP) |
| tau2, AutomationBench | world state in the fork's context; tools are host functions over it |
| SpreadsheetBench | an immutable workbook value per episode (isolated by immutability) |
| BIRD | shared databases on the host, read-only: one SELECT/WITH statement per query, no ATTACH, a fresh read-only pg-datahike session per query |
| BFCL | nothing executes; calls are recorded and compared |

## Resume, identity and faults

- Running again on the same home resumes: cells with a verdict made with
  the current inputs (below) are kept, the rest run. A directory of the
  layout before homes (`artifacts/` beside `store/`) is refused, not read.
- Where an experiment is kept depends on the path. `run!` keeps each
  ExperimentDef in a room of its own (`runner/experiment-slug`: its readable
  id and the start of its content id), so a changed experiment never resumes
  into another's room. `room-run` keeps every version in the room `<bundle
  name>` as the experiment `<bundle name>`, and `catalog_benchmark` in its
  `room` under its `name`; a changed bundle or model list there is
  a new ExperimentDef in the same room, and its cells start afresh.
- A cell that faults (the host failed: the path to the model, transport,
  provider limits, a sidecar, a store, world setup, the environment's
  deadline) has no verdict and runs again, once more within the same run by
  default (`:fault-retries`, default 1), and on every resume. A model that
  answers wrongly, or not at all, and a candidate program that throws, is
  refused an operation or returns a malformed result, get a verdict: that is
  a result, a failed case in the report (`doc/evaluation-model.md`, "What is
  certified").
- An ExperimentDef's identity covers its environments, candidates, the
  providers' prompt and grader versions, and the versions of the libraries
  it runs on (spindel, datahike, pg-datahike, rechentafel, kontor). Changing
  any of them starts a new experiment instead of mixing two in one Scorecard.
- What a Run resolves only when it starts is not in the ExperimentDef: the
  assembled system prompt (the sandbox pointer, skills, the workspace's
  AGENTS.md), the tools offered, and the model an alias names. Each Attempt
  records these as its inputs id (`program/run-inputs`); a benchmark protocol
  adds what it declares as its `:inputs` (its own prompt and tool schemas).
  Before any cell starts, the run computes the inputs id each candidate would
  get now and keeps a cell only when its Attempt recorded exactly that. The
  others run again; their old Attempts stay in the store and count in no
  Scorecard, and `run!`'s result counts them as `:stale-cells`. Attempts
  from before inputs ids count as stale for LLM and protocol candidates, so
  such an experiment re-runs their cells once.
- A Scorecard exists only when every cell has a verdict; until then the
  report says how many cells did not finish.

## The report

The report is the experiment room's, rendered from its store by the
`experiment_report` op (MCP, REPL `runner/report dir`, the `:report` of
`run!`'s result, `room-run`'s output). It is no file beside the store:

- **Frontier**: per candidate, attempts, passes with a 95 % interval
  (Jeffreys), mean reward, cost per attempt and per pass, tokens per attempt,
  median time.
- **Resources**: input tokens per attempt (cached ones included), output
  tokens, the share of input read from the provider's cache (– where not
  recorded), median and p90 time per attempt, *summed* time (every attempt's
  own time added up) and *wall clock* (first start to last end), total cost.
- **Paired comparisons**: each pair of candidates on the cases both have a
  verdict for (see below).
- **Where answers fail**: how often each check failed.
- **Cases**: for a case pack, which cases could grade an answer.
- **Inputs changed** (only when it applies): how many cells ran again, or
  await a re-run, because their candidate's inputs changed, and how many
  earlier Attempts are superseded.

Costs are at the models' **list prices**, whether or not a subscription paid
for them: a subscription model names the API model its tokens are worth
(`:list-price-of` in the registry). Cached input is billed at the cache rate.
The console of `room-run` prints both what was billed and the list price.
When a judge model graded the attempts, a **Judge** table under Resources
shows what judging each candidate cost (list price and billed): the
experiment's cost, in none of the candidates' costs.

To compare two candidates, compare them on the same cases (paired): the
experiment runs every candidate on every case, and a paired test (McNemar on
the cases where they differ) separates a difference from run-to-run
variance, which is several points on 100 questions. The report's **Paired
comparisons** table does this for you:

| A | B | Cases | Both passed | A only | B only | Both failed | p | p (Holm) | Verdict |
|---|---|---:|---:|---:|---:|---:|---:|---:|---|
| a | b | 100 | 50 | 12 | 2 | 36 | 0.013 | 0.039 | a better |
| a | c | 99 | 44 | 18 | 7 | 30 | 0.043 | 0.087 | no detectable difference at these cases |

- Read *A only* against *B only*: the cases one passed and the other failed.
  Cases both passed or both failed say nothing about which is better.
- *p* is the exact McNemar test on those two counts; the verdict takes the
  Holm-adjusted p (when more than one pair is shown) below 0.05. 12 against 2
  decides; 6 against 5 does not, and five or fewer disagreements never can
  ("too few disagreements to decide").
- A pass is the Frontier's: every check held (a partial reward is a fail).
- A case counts only where both candidates have a verdict; faulted cells
  leave their case out, and the report says how many.
- With repetitions, a case counts once: the candidate with the higher pass
  rate over the case's repetitions wins it (an exact sign test; *Tied* are
  equal rates that are neither all passes nor all fails).
- Up to five candidates every pair is shown; beyond, each against the one with
  the highest pass rate (Holm still over every pair: picking the best looked
  at all of them). `experiment_report` and `scorecard_detail` take
  `baseline` to compare each candidate against one of your choice, and both
  return the table as data (`paired`).
- "No detectable difference" is not "equal": more cases, or cases where the
  candidates differ, can still separate them.

## What a run may cost

Every candidate that calls models that cost runs on a grant it cannot exceed
(doc/evaluation-model.md, "Funding"): each call reserves its worst case from the cell's wallet
before it starts, and a call the wallet does not cover does not start (the cell's budget
verdict). A cell's grant is the budget its candidate names, else sized to its work (its bound on
model calls times one worst-case call, at least $2); subscription models count at list price.

- **Where the money comes from.** dvergr creates no money. An experiment whose cells are granted
  some names its source and an amount: `run!`'s `:source` and `:amount-dollars`,
  `catalog_benchmark`'s `source` and `amount-dollars`, `room-run --source development
  --amount-dollars USD`. The source is an account of the ledger of the experiment's room:
  `:development` (its development account) or a pool's id. Money enters a room only by a top-up
  that names who paid it in and why: the `wallet_topup` op (host-wide admin rights; also as
  `catalog_benchmark`'s `top-up`, paid into the room that keeps the experiment), `run!`'s
  `:top-up {:dollars :who :why}` (paid in before the first cell), `room-run --top-up-dollars USD
  --who NAME --why TEXT`, or `runner/top-up!` on a home whose experiment room exists.
  `room_wallet` shows the account, its top-ups and what each job took from it and gave back.
  Without a source and an amount nothing starts. The amount is the call's ceiling: cells it, or
  what the source holds, does not cover do not run, the result carries `:unfunded {:cells
  :short-dollars :available-dollars}`, and running again after a top-up (or with a larger
  amount) runs them.
- **Before it starts** the runner computes what the experiment may cost at most: `run!` logs it
  (`:experiment/funding`), calls `:on-funding` with it and returns it as `:funding`;
  `catalog_benchmark` returns it as the job's `funding`; `room-run` prints `Funding: at most
  $…`. `:max-total-dollars` (`--max-total-dollars`) refuses to start above a total, and
  bounds what the call takes in all, its pilot and fault retries included.
  Each attempt has a fixed grant. If a reservation cannot fit, that attempt stops on its
  budget even if its parent has funds left. A derived grant is a bound, not an estimate: 128 model steps of
  a dear model is tens of dollars per cell. Name a budget, a step bound or an output limit
  (an LLM program's `:max-output-tokens`) to lower it.
- **While it runs and after**, `run_spend {room, run}` is a Run's statement from the ledger: its
  grant, any host funding chain draws, each model call (model, tokens, price basis, reserved, settled,
  released, forfeited), the calls its wallet did not cover (`refused`) and the Runs under it.
  For the experiment's job Run it shows the experiment's wallet, the judge's calls and every
  cell.
- **The report's cost** is each Attempt's `:spend`, which for a granted cell is read from what
  the ledger charged it (settled answers and forfeited reservations). Its **Grants** section
  shows the ledger's side per candidate: granted, charged, paid (not a subscription's calls),
  returned, forfeited, the calls refused before they were sent, the attempts stopped by their
  budget, and what stayed unpaid (cost a Claude Code agent reported beyond the ceiling it was
  given).
- **A candidate no granted Run can call** (a model without a price or outside the registry, the
  Codex CLI fallback) is refused before anything starts, with the reason.
- What an experiment does not spend returns to its source when its job ends.
- `run!` keeps each ExperimentDef in a room of its own, so a new ExperimentDef (a changed
  provider prompt, a grader version) has a development account of its own, empty until it is
  topped up; what an earlier room holds stays there.

### Paying for observation and review

A cell's candidate and its judge have separate wallets. For example,
`:judge {:model "claude-code-haiku" :requests 1 :max-output-tokens 1024}`
budgets one observation per cell at the subscription's list price. A fixed
`:judge {:dollars-per-cell 0.05}` also works. The experiment funds the
judge from its own account, even when the candidate is free. An observation
without a grant can still use a free fixture. A paid call, including one
through a subscription, is refused before dispatch. The receipt records
`:judge-spend` separately from the candidate's spend. Check
`:notional-microdollars` for subscription value and `:microdollars` for
billed cost.

The tau2 runner includes its model judge in the plan unless the caller
supplies a local `:judge-fn`. A workflow's model reviewer also needs a
budget. Tools called through a Claude Code agent's relay run under that
Run's dispatch owner. The CLI reserves the available wallet for its own
call. An additional paid tool call needs available funds or an authorized
draw. A governed agent CLI uses the subscription environment and retains
PATH for its relay. Only CLAUDE_CONFIG_DIR and CLAUDE_CODE_OAUTH_TOKEN
are accepted as explicit environment overrides.

A resume compares each stored Attempt's inputs ID and, for subscription
models, its charging ID. Changing the referenced list-price entry can
change which calls fit the grant, so affected cells run again. An older
Attempt with no charging ID retains the previous inputs-only comparison.
New cells must match the charging ID selected at planning, including when
rates change between repetitions. A mismatch leaves the experiment
incomplete and produces no Scorecard for that execution.

## Candidates

- **API models** (Codex subscription, OpenAI-compatible such as Fireworks,
  Anthropic API) call tools natively.
- **Claude Code CLI models** (`claude-code-haiku/-sonnet/-opus`): in a room
  workflow they work in the attempt's world through Dvergr's MCP tools (the
  home's daemon serves them on a loopback server on an ephemeral port);
  in a protocol benchmark (BIRD, SpreadsheetBench, BFCL, tau2) they use a text
  tool protocol: only the calls a response opens with run (later ones were
  written without seeing a result), arguments are typed by the tool's
  schema.
- **Subscriptions** are metered by their usage windows. The runner starts
  no new cell once a window is 80 % used or the experiment has taken ten
  points of it since it started (`:allowance`, default `{:share 0.10
  :pause-at 0.80}`; `nil` for no bound): the result carries `:refused`, and
  running again after the reset resumes the rest. Separately, an experiment
  with a Claude Code candidate waits before each pass while a window is at
  least `:usage-pause-threshold` used (default 0.97). The Claude subscription
  is shared with interactive use.

## Tuning and reporting

- Tune on the `:dev` split, report on `:eval` (a fixed third of the questions
  is dev, by digest).
- Confirm a change tuned on any results on questions those results did not
  include: a fresh sample (another seed, excluding the questions already
  looked at).
- Report intervals, and the cost and time beside the success rate.

## Limits today

- One home per JVM at a time (`run!` makes `:dir` the process's home for
  the call); inside a daemon, `run!` takes `:daemon`.
- At `:parallelism` 8 a scripted experiment spends about 0.35 s per cell in
  the harness: every cell writes to the experiment's one store (datahike's
  single writer). A cell's admission (forking its world, the Run's durable
  start) runs off the experiment's drain (spindel `blocking`).

## Reasoning effort

A model id can fix its reasoning effort: `claude-code-sonnet@medium`,
`codex-subscription-sol-6.1@medium`, or
`accounts/fireworks/models/kimi-k3@low`. Aliases work too (`cc-sonnet@medium`).
The registry validates the level against that model's declared `:reasoning-efforts`;
an undeclared level or a model without that metadata is refused before dispatch.
These ids remain distinct candidates in experiments, resolved inputs and usage
attribution. The provider receives its base model id and its own effort parameter.
The level names are provider-specific controls, not equal amounts of computation.

An LLM program can set `:effort :medium`; a direct `model.chat/chat` call can do the
same. Both resolve to the fixed-effort candidate. Specifying a conflicting effort
alongside `model@effort` is an error. Omitting effort preserves provider defaults.
Thinking token budgets retain their existing adapter-specific meaning.

The Chat Completions workaround for GPT-5.6 function tools requires effort `none`.
An explicit non-`none` effort with those tools is refused; use the Codex Responses
provider for reasoning and tools together. Fireworks model entries declare only
verified meaningful levels: Kimi K3 and DeepSeek V4.1 expose `none`, `low`, `high`,
and `max`, avoiding provider aliases that promote `medium` or `xhigh` to other levels.
New deployments can declare supported levels in models.edn.

Wire contracts: [OpenAI reasoning](https://developers.openai.com/api/docs/guides/reasoning),
[Anthropic effort](https://platform.claude.com/docs/en/build-with-claude/effort), and
[Fireworks reasoning effort](https://docs.fireworks.ai/api-reference/post-chatcompletions).

## Warm SCI repair attempts

From the repository root, run `clojure -M:repair-bench -m dvergr.benchmarks.repair 3`.
The runner prints one EDN record per cohort. It loads a small inventory pricing
project in Dvergr's SCI interpreter and applies the same ordered patches to
cohorts of 1, 2, 4 and 8 candidates. Visible clojure.test examples admit a
plausible but incorrect patch. The host checks additional inputs and the
expected public test counts before crediting a repair.

The fresh arm creates and loads an interpreter per candidate. The reset arm
explicitly restores the known function, fee Var and fixture atom before each
attempt. The fork arm loads the project once and retires a private SCI child
for every attempt. A separate fixture-only control deliberately leaves the
fee Var modified and checks that the following otherwise-correct patch fails.
All three comparable arms must produce identical verdicts and starting state.
The script covers deterministic patches, independent of a model or a live
Dvergr Run. The host verifier assumes the scripts are trusted.

`:first-pass-ms` includes initial project load and runs through verification of
the first correct repair. `:through-cleanup-ms` covers the whole cohort through
retirement. `:heap-used-after-bytes` is whole-JVM used heap sampled after
retirement and includes garbage awaiting collection. For comparisons, repeat
in fresh JVMs and record the SCI version, hardware, and JVM options.

CircleCI schedules five repetitions on `main` each Monday at 06:17 UTC
and stores the raw EDN results as an artifact. Ordinary PR tests check isolation,
verdicts and retirement without a wall-clock performance threshold.

For the coding repair experiment, including scripted runs, local-model
proposals and shared-prefix accounting, see [Run the coding trajectory](trajectory-semantics.md#run-the-coding-trajectory).
