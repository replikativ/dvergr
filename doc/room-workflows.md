# Workflows defined in a room

Status: **implemented** (see Landed); the Lifecycle below is the original design
(agreed 2026-09-27; decisions at the end).

Over MCP, the ops on this page (`catalog_check`, `catalog_calibrate`, `catalog_benchmark`,
`catalog_cases`, `catalog_freeze`, `catalog_deploy`, `catalog_export`, `catalog_import`) are in
the `bench` toolset: connect with `--profile bench` (the default `offload` profile does not
list them; doc/mcp.md). The profile also has the `files` toolset (`room_files`, `room_read`,
`room_write`), so a client can put a table into a room and read a bundle back. `catalog_promote`
is in the `admin` toolset.

## Why

A catalog workflow (`dvergr.catalog/workflows`: the wiki family) is code in dvergr: a task, an
evaluator, fixtures and gold, a benchmark plan. The goal is that dvergr (an agent in a room,
or a client over MCP such as Claude Code) **creates a workflow, benchmarks it, deploys it and
exports it**, for a user's own use case: competitor discovery for simmis first, then contract
review, CRM hygiene, a Monday account brief. That needs workflows that live in a room, as data
and sandbox code, with the same machinery the built-in ones have.

## A workflow bundle

A directory in the room's repository, `workflows/<name>/`:

| File | What |
|---|---|
| `workflow.edn` | `{:title :doc :params {…defaults} :task "template with {param}" :profile :capture ["/out"] :outputs ["/out/answer.edn"] :timeout-ms :score-on-limit :max-model-steps :budget-dollars :candidates {…}}` |
| `candidates/<name>.clj` | optional: the source of a program candidate that `:candidates` names ([Program candidates](#program-candidates)) |
| `checker.clj` | a namespace with `(check {:files … :params … :gold …}) → {:checks {k bool} :reward 0..1}`, over the files the Attempt left under the captured directories (receipts later) |
| `gold.edn`, `fixtures/` | the reference facts and the documents a benchmark world starts from, or |
| `generator.clj` | `(world seed opts) → {:docs … :gold …}`, for generated benchmark sets with splits |
| `calibration.edn` | a reference answer and damaged variants (see below) |
| `fake.edn`, `cases/<id>/fake.edn` | optional: the script the fake candidate `fake/replay` plays ([Fake models](#fake-models)) |
| `cases/<id>/judgements.edn` | optional: what the fake judge `fake/judge` answers for that case, by criterion id |

It is ordinary room content: versioned, forked and merged with the room, reviewable as a diff.

An Attempt stopped by a limit (it runs past `:timeout-ms`, reaches its model-step bound
`:max-model-steps` or, a program candidate, its `:max-model-calls`, exhausts its budget, or a
SCI program's own timer stops it) scores 0,
whatever it wrote. With `:score-on-limit
true` it is scored on the files it left instead, its `:completed?` check false: for tasks whose
answer is a file the agent keeps current while it works. Either way its receipt says which limit
stopped it, `:stopped-by` (`:timeout`, `:program-timeout`, `:model-steps` or `:budget`), beside the cause (timed out:
`:timed-out? true`; step bound: `:failure {:cause "model-step bound reached" :limit
:max-model-steps}`; budget: `:failure {:cause "budget exhausted" :limit :budget-dollars}`), so a
leaderboard can tell an Attempt that finished from one scored at a limit. Any other failure still
scores 0. A room workflow's Attempts count a limit stop against the candidate (`:on-limit
:verdict`, [evaluation-model.md](evaluation-model.md#what-is-certified)).

`:max-model-steps` (an integer from 1 to 256, the bound an LLM AgentDef's program allows) is
how many model steps a candidate may take in one Attempt; without it the program default, 128,
applies. A caller's value overrides the bundle's, as for `:timeout-ms`: `catalog_benchmark`'s
`max-model-steps` argument, `room-run --max-model-steps N`. The bound is part of the
candidate's AgentDef, so it is part of the ExperimentDef's content id: results at two bounds
are two experiments, never pooled. The default is not in the AgentDef; a changed default comes
with a new interpreter version (`dvergr.agent.program/interpreter-version`), which is part of
every LLM Attempt's inputs id, so a resume runs the cells made under the old default again.

`:budget-dollars` (a positive number of USD) is each candidate's budget in one Attempt: its
grant, which it cannot exceed. Without it the grant is sized to the work: the candidate's bound
on model calls times one worst-case call of its model, at least $2
(`dvergr.agent.experiment.funding/cell-grant`; doc/evaluation-model.md, "Funding"). A caller's
value overrides the bundle's, as for `:max-model-steps`: `catalog_benchmark`'s and
`catalog_start`'s `budget-dollars` argument, `room-run --budget-dollars USD`. A named budget is
the candidate's AgentDef's `:budget-dollars`, so a different budget is a different
ExperimentDef, never pooled; a derived grant is not part of it. A subscription candidate's calls
count at the list price of the model their tokens are worth. `catalog_benchmark` computes what
the experiment may cost at most before it starts (the cells' grants and the judge's line) and returns it as the job's `funding`; `max-total-dollars` (`room-run
--max-total-dollars USD`) refuses to start above it (and bounds what a `room-run` call takes
over its fault retries). Each attempt has a fixed grant. `run_spend {room, run: <job id>}` is the experiment's statement.

dvergr creates no money: a benchmark whose attempts are granted some names where it comes from
and how much of it it may take, `source` and `amount-dollars` (`room-run --source development
--amount-dollars USD`). The source is an account of the ledger of the room that keeps the
experiment: `development`, the room's development account, or a pool's id. Money enters a room
by `wallet_topup {room, dollars, who, why}`, which needs host-wide admin rights (`room-run
--top-up-dollars USD --who NAME --why TEXT` pays in before the benchmark; `room_wallet` shows
the account and its top-ups). A `catalog_benchmark` without `room` keeps its experiment in a
new room, whose ledger is empty: such a call pays in itself, `top-up {dollars, who, why}` with
`source: "development"` (the same rights), or it is refused. Without a source and an amount
nothing starts; attempts they do not cover do not run and are reported as
`unfunded`, and benchmarking again after a top-up runs them. What the experiment does not spend
returns to the source.

`:outputs` names the files the answer must be in. An LLM candidate that ends its turn while
one is missing is told so once and continues, instead of finishing with nothing to score (a
model sometimes ends by announcing its next step, or writes a tool call as text).

### Program candidates

A candidate need not be a model. A bundle may define programs that do the task in code and
call a model only where code cannot decide:

```clojure
;; workflow.edn
:candidates {"hybrid" {:source "candidates/hybrid.clj"
                       :entrypoint candidate.hybrid/run
                       :models ["claude-haiku-4-5"]
                       :budget-dollars 0.25
                       :timeout-ms 300000}
             "rules"  {:source "candidates/rules.clj"
                       :entrypoint candidate.rules/run}}
```

```clojure
;; candidates/hybrid.clj
(ns candidate.hybrid)
(require '[llm] '[clojure.string :as str])

(defn run [task]
  (let [invoice (slurp "/docs/invoice.txt")
        answer (:text (llm/call task invoice {:model "claude-haiku-4-5"}))]
    (spit "/out/total.txt" (str/trim answer))))
```

Each named candidate is a pinned SCI program
([agent-programs.md](agent-programs.md#pinned-sci-programs)) whose source is that bundle file:
the candidate `:candidate/<name>` of the experiment. Its entrypoint is called with the task
text (and `:args`, a vector, after it), in the Attempt's world: it reads the case's files and
writes its answer with the sandbox's file functions, and the checker reads the captured
directories as for any candidate. A checker never runs candidate source. `:timeout-ms` is the
program's own timer (at most, and by default, ten minutes), beside the Attempt's.

`:models` are the models the program may call
([Programs that call models](agent-programs.md#programs-that-call-models)): it names one in
each call, makes one call at a time, and its calls are metered and bounded as an LLM
candidate's are. Its budget is
the caller's `budget-dollars`, else the candidate's `:budget-dollars`, else the bundle's, else
its derived grant. `:max-model-calls` (a positive integer, default 50) is how many model calls one Attempt
may make: the bound that holds for a subscription model, which is priced at zero; reaching
it stops the Attempt as `:stopped-by :model-steps`. A candidate without `:models` calls no
model and has neither. The source, the models, the budget and the call bound are in the
candidate's AgentDef, so a changed program is another candidate of another ExperimentDef.

A model call that fails on the way to the model (an outage, a provider limit) faults the
cell, whatever the program does with the error it is returned: the cell runs again on
resume, as an LLM candidate's does.

`catalog_benchmark`'s `candidates` and `room-run --candidates hybrid,rules` name the ones to
run, beside the models; with no model named they run alone (no default model joins them).
`catalog_check` reports a candidate whose source is not a bundle file or whose program is not
a valid SCI program.

## Lifecycle

1. **Author**: write the bundle's files into `workflows/<name>/` of the room (from the
   sandbox or through MCP); `catalog_check` validates its shape.
2. **Calibrate**: a checker earns trust the way the wiki benchmark did. `catalog_calibrate`
   scores the reference answer (must score top) and each damaged variant (must lose what it
   damaged). An uncalibrated checker can run, but its Scorecards say so.
3. **Benchmark**: `catalog_benchmark {workflow: "<room>/<name>", models: […]}`; worlds are
   seeded from the fixtures or the generator; Scorecards, ranges, the baseline comparison and
   cost as for any workflow (billed and list price, see below). Candidates include external agents (a CLI or any
   MCP client working in the Attempt's world).
4. **Promote**: `catalog_promote` (the `admin` profile only) calibrates the bundle again and,
   when that holds, raises its checker's trust from `:ad-hoc` to `:room`
   (`dvergr.agent.evaluation/trust-tiers`), recorded on the host in
   `<home>/workflow-promotions.edn` (outside every workspace). Scorecards show the tier. It
   does not pick a winning candidate or variant, and nothing requires it: an unpromoted
   bundle benchmarks and deploys as well, its Scorecards say `ad-hoc`. Only host code is
   `:trusted`.
5. **Deploy**: `catalog_deploy` puts a schedule in a room (`dvergr.scheduler`) that gives the
   workflow's task to an agent you name (a participant of the room), e.g. "competitor watch,
   weekly"; you pick the agent, e.g. from the Scorecard.
6. **Export / import**: `catalog_export` returns the bundle (its files and a manifest:
   content id, the dvergr version it was exported from, the calibration result);
   `catalog_import` installs it in another room or on another machine, where
   `dvergr.catalog.room-run` or the local MCP server runs and benchmarks it (Part 3).

## Fake models

A bundle can run end to end without a model: in CI, to test the harness, a checker or a
bundle's plumbing, at no cost and the same way every time. Two registry models of the provider
`:fake`, both priced 0 and marked `:fake? true` (`dvergr.model.fake`), are selected by id like
any other model:

- **`fake/replay`**, a candidate (`--models fake/replay`, `models: ["fake/replay"]`), plays a
  script. The world setup installs the case's `cases/<id>/fake.edn`, else the bundle's
  `fake.edn`, in the room each Attempt's Run works in (`dvergr.model.fake/install-script!`),
  and the fake plays the script of the room it works in. The script is that room's own: a
  fork of the room has none. Benchmarks install scripts (`catalog_benchmark`, `room-run`);
  `catalog_start` on a user's room does not, so `fake/replay` fails there as below.
- **`fake/judge`**, a bundle's judge (`:judge {:model "fake/judge"}` in `workflow.edn`),
  answers each of the checker's `judge-requests` by its `:id` from the case's
  `cases/<id>/judgements.edn`, else from `calibration.edn`'s `:judgements`
  (`dvergr.catalog.room/judgements-of`). A criterion without a judgement is an error: the
  Attempt is not certified and its cell faults. It is never a default pass.

A script is a vector of assistant turns, each with text, tool calls with exact inputs, or both:

```clojure
{:turns [{:text "I read the matter first."
          :tool-calls [{:name "read_file" :input {:path "/docs/matter.md"}}]}
         {:tool-calls [{:name "write_file" :input {:path "/out/memo.md" :content "# Memo …"}}
                       {:name "write_file" :input {:path "/out/tracker.edn" :content "{\"I1\" :open}"}}]
          :usage {:input-tokens 1200 :output-tokens 90}}   ; optional
         {:text "Wrote /out/memo.md and /out/tracker.edn."}]}
```

Turn *i* is played when the conversation holds *i* assistant turns and the results of
exactly the tool calls of turns 0 to *i*−1, by call id. The tool calls run through the candidate's real tools (a
name must be one the Run offers: `read_file`, `write_file`, … for the `developer` profile),
so the checker scores the files they wrote. Tool call ids are `fake-<turn>-<call>`. Token
usage is synthetic and deterministic: a quarter of the characters of the conversation (input)
and of the turn (output), or the turn's `:usage`. A conversation the script does not fit
(asked for a turn past the last one, results of other calls than the turn expects, a tool not
offered, no script in the room) fails the model step as `{:kind :fake-script :cause …}`: on
the Attempt's `:failure`, a fault, not a verdict, and never a hang. A tool result's content is
not checked: a script that relies on a call succeeding states it in the fixtures. A turn
without tool calls ends the Run's turn loop as a real model's does; later turns are played
only when the Run asks again (an outputs nudge), so put the closing text last.

`judgements.edn` maps criterion ids to answers, `{"addresses-I1" "Yes." …}`; both files and
`calibration.edn`'s `:judgements` are checked with the bundle (`catalog_check`):
`dvergr.model.fake/Script` and `dvergr.model.fake/Judgements`. The judge answers at most the
judge's `:max-requests` requests, as a real judge does. `examples/workflows/fake-memo/` is a bundle that ships both.

**Enabling.** Admission refuses the fake models (as candidates and as a judge, and the
provider and the judge refuse each call) unless the process config sets `:fake-models? true`
(`config.local.edn` or `$DVERGR_CONFIG`) or the home enables them: `:home/fake-models? true`
in its `home.edn`. A process enables it on a home it holds
(`dvergr.system.home/enable-fake-models!`; `room-run --fake-models` and
`dvergr.catalog.room-run/benchmark!`'s `:fake-models? true` do so once they hold the home):

```bash
clojure -M -m dvergr.catalog.room-run examples/workflows/fake-memo \
  --models fake/replay --fake-models --home target/fake-memo
```

**Roles and separation.** `fake/replay` is only a candidate (or reviewer) and `fake/judge` only
a judge. A bundle runs fakes only with fakes: its candidates are all fake or all real, and
`fake/judge`, whose recorded answers say nothing of a real model's work, judges only fake
candidates (`catalog_benchmark` and `catalog_start` refuse otherwise). A
[program candidate](#program-candidates) counts by the models it calls: `fake/replay` answers
each of its calls with the first turn of the case's script (its text), and a program that calls no model
is real work. A fake model runs only
on the `:fake` provider, which registration cannot replace; only that pair is exempt from the
dispatch governance of a governed Run, since it sends nothing.

**Labelling.** The model id is part of the ExperimentDef and the judge model part of the
verifier's basis, so a fake score never shares a Scorecard with a real one. The report says
when fake models ran on the Attempts it shows (`**Fake models:** fake/judge, fake/replay ran
here …`, `dvergr.catalog.report/fake-note`), and every Attempt and export line names
`fake/replay` as its model; a program candidate's Attempt names `sci`, and the report's note
names the fake models its calls reached.

**Determinism.** The same bundle, cases and scripts give the same Attempts and
`attempt_export` lines, except for these volatile fields: an Attempt's `:id`, `:run-id`,
`:content-id` (it hashes them), `:started-at`, `:elapsed-ms`, `:certified-at`, the effect
log's id (`[:metrics :effects :log]`) and the Run ids in its trace (`:run/id`,
`:run/parent`); an export line's `:attempt` and each effect's `:ms`. `dvergr.model.fake-test`
runs a bundle twice and compares the rest.

## Trust

The checker receives captured evidence as data in a fresh base SCI interpreter,
without room/file/network namespaces or a load path. Its trust tier is part of
every Scorecard; a room-authored checker is `:ad-hoc` until promoted, then `:room`;
never `:trusted`.

`dvergr.catalog.checker` executes on the caller's owned blocking worker, never
on the engine drain and never in a detached future. Context creation, source
execution, result validation and allocation observation share that physical
worker. The default policy bounds source to 512 KiB UTF-8, cumulative allocation
to 128 MiB, eager output to 10,000 nodes/32 levels/2 MiB conservative encoded EDN, and checks
to 1,000. The encoded budget includes punctuation, scalar values and string
escaping. Numeric representations are bounded before serialization.
The 20-second deadline and interruption/allocation guards are cooperative, not
hard OS isolation. A blocking native host operation remains owned until it exits;
a cancellation request does not release that worker, its world or its capacity.

Verdicts retain bounded portable extension fields as plain snapshots without
collection metadata, and normalize numeric reward
to a finite double in [0,1]. Catalog check maps may be empty for compatibility;
a host can require at least one check. Lazy results are refused without
realization. Judge requests must be an eager vector of at most 50 requests with
unique IDs and bounded prompts; the entire vector is validated before the
workflow's lower request limit truncates it. Missing `judge-requests` still means
no judge calls.

A caller providing `:allocation-check` owns the surrounding allocation extent;
`:deadline-nanos` retains an absolute deadline across calls. These HOST hooks let
calibration share a cumulative budget without rebasing it between reference and
damaged answers. They are not sandbox authority or a new execution scheduler.

## Landed

Part 1 (`dvergr.catalog.room`): a bundle is read from `workflows/<name>/` (`bundle-files`,
`read-bundle`, `list-bundles`), checked for shape (`check-files`: a malli schema for
`workflow.edn`, a checker, fixtures), content-addressed (its id is the verifier's `:basis`,
so a changed checker is a different verifier), and turned into a world setup (fixtures
seeded at the world root), an Evaluator (captures `:capture`, runs the checker) and an
experiment plan. The checker runs in a fresh SCI interpreter with the base sandbox's core
and no load path: no files, network, arbitrary host classes or other code. Its
source, output and cooperative execution limits are described above. Ops: `catalog_check {room name answer?}` (problems, or the bundle and,
with an answer, the checker's verdict on it), `catalog_list {room}` lists a room's bundles,
`catalog_benchmark {workflow: "<room>/<name>"}` benchmarks one like a catalog workflow.

Part 2: `calibration.edn` holds a reference answer and damaged variants, each naming the
checks it damages. `catalog_calibrate` runs the checker on them: the reference must pass
every check and score highest, each variant must fail what it damaged and score lower.
`catalog_promote` (admin toolset: the owner's connection) calibrates the bundle now and, when
that holds, records its content id and current checker-policy identity on the host,
under the state root and outside every workspace, so sandbox code cannot forge a
promotion. From then on its verifier is `:room`; a changed bundle or execution
policy requires fresh calibration/promotion. Older policy-less promotion records
remain on disk but do not confer the current tier. The evaluator basis includes
the complete default checker-policy identity, so historical Attempts retain their
original meaning. `catalog_list {room}` shows each bundle's
tier and `scorecard_detail` lists the tiers among a Scorecard's Attempts
(`:verifier-trust`).

Part 3: `catalog_export {room name}` returns `{manifest files}` (format `dvergr-workflow/1`,
the bundle's content id, the dvergr version, its calibration there); `catalog_import {room
export as?}` installs it as `workflows/<as>/`, committed, refused when the files are not the
bundle the manifest names. Trust does not travel: a host promotes a bundle itself (the same
content on the same host is already promoted).

An export is an EDN map, not an archive. To run it from a directory, write its `:files`
under a directory named like the bundle: `(dvergr.catalog.casepack/write-dir!
"competitors" export)` writes every path of `:files` under `competitors/`. Then run it
from the shell, without a daemon of your own:

```
clojure -M -m dvergr.catalog.room-run path/to/competitors --check
clojure -M -m dvergr.catalog.room-run path/to/competitors --models claude-haiku-4-5,codex-subscription-luna --repetitions 2 --home runs/competitors \
  --source development --amount-dollars 10 --budget-dollars 2
```

`room-run` is a client of the room path, the one an MCP client takes: it calls the same ops in
process (`dvergr.ops/invoke` on the home's daemon, no MCP transport). It opens the dvergr
home `--home` (default `$DVERGR_HOME/workflow-runs/<bundle name>` when `DVERGR_HOME` is set,
else `workflow-runs/<bundle name>` in the working directory) with a headless daemon, creates the room
`<bundle name>` there once, writes the bundle into its workspace as `workflows/<bundle name>/`
with `room_write` (and removes what the bundle no longer has), and runs `catalog_benchmark`
into that room as the experiment `<bundle name>`; `--check` runs `catalog_calibrate` instead.
Everything it keeps is in the home's stores: the bundle in the room's repository, the Runs,
Attempts and Scorecard in the room's Datahike store. Running it again resumes, keeping cells
that have a verdict made with the current inputs (the assembled system prompt, the tools, the
resolved model: doc/running-benchmarks.md); cells that faulted run once more within the run. A
changed bundle or model list is a new experiment in the same room, so its cells run afresh.
`--max-model-steps N` sets the
candidates' model-step bound over the bundle's `:max-model-steps` (a different bound is a new
experiment too); `--timeout-ms MS` likewise overrides the bundle's `:timeout-ms`, and `--budget-dollars USD` the bundle's `:budget-dollars`. `--cases N` takes the
first N cases of a dataset in a fixed shuffle (seed 20261001), so the same N gives the same
cases every time. It prints each candidate's reward and two costs, then the report from
`experiment_report` (to stdout, or to `--report FILE` when given), and exits 1 when cells did
not finish. A `claude-code-*` candidate works through dvergr's MCP tools, which the home's
daemon serves on its home's Unix domain socket. `dvergr.catalog.room/experiment!` (and
`dvergr.catalog.room-run/benchmark!`) is the same path from the REPL.

**Billed and list price.** `billed` is what the run was charged: about $0 for subscription
candidates (`codex-subscription-*`, `claude-code-*`). `list price` is the same tokens at the
list price of the API model a subscription model corresponds to (its registry entry's
`:list-price-of`; for any other model it equals the bill), which is what compares models
(`dvergr.agent.spend`); the report uses it.

**In a daemon**, `catalog_benchmark` runs the experiment in a room (`runner/run-in`) as a
job (budget per attempt: its grant, sized to the work unless given; `cases` takes the first N cases, as above).
With `name` (`experiment` is its deprecated alias) the experiment keeps its identity: benchmarking again with the
same name, workflow and models into the same `room` resumes it (cells with a verdict made with
the current inputs are kept). Without `room` the results stay in the new fixture room, and
without `name` every call is a new experiment, so neither resumes. `case-ids` names the
cases instead of `cases`; `params` and `prompt` override the workflow's task parameters and the
candidates' system prompt. `experiment_report {room, experiment?}` renders the report from the
room's store. Its `experiment` is not the `name`: it is the ExperimentDef content id, which the
job returns as `experiment` (beside its `scorecard` once completed).

A bundle with `:fetched true` in `workflow.edn` records its Attempts' effects (`:world
:effects {:record true}`), and its checker is given `:fetched {url body}`: the successful GET
responses of the Attempt, as text (at most 40 pages, 200,000 characters each: markup can be
most of a page, and the words a citation quotes may lie past any cut of the raw HTML). A citation counts only
if the Attempt fetched the page. `calibration.edn` may give `:fetched` for its reference and
variants.

A `:judge {:model … :max-requests n}` in `workflow.edn` answers what a checker cannot decide
by itself (is this new find relevant?): its `judge-requests` returns `[{:id :prompt}]`, the
host asks the model once when the Attempt is observed and keeps the answers as evidence,
and `check` receives them as `:judgements {id answer}`. The checker stays pure; the model is
in the verifier's basis; re-verifying asks no one; `calibration.edn` gives `:judgements` for
its cases.

`:allowed-sources ["dust.tt" "github.com"]` names the only hosts a task may read (and their
subdomains): `[:allow-hosts …]`, refusing others with `:not-allowed`. Two allowlists meet in
what both allow (`{x.com}` and `{docs.x.com}` meet in `{docs.x.com}`, kept minimal so
composition stays associative); with a blocklist, a host must be allowed and not blocked.

`:blocked-sources ["simm.is"]` names the hosts a task's answer is published on: the
environment refuses requests to them and their subdomains (`[:deny-hosts …]`, a filter in the
effect algebra that composes by union and sits outside answering handlers, so a frozen web or
a replay cannot answer them either), and freezing leaves them out. An attempt that
reached for one fails the check `:no-blocked-fetch?`: each Attempt's world has a receipt sink
every sandbox in it writes to, and the capture counts its denials by who decided them
(`:denials {:blocked n :authority n …}`, kept as evidence).

`catalog_freeze {room name as?}` makes a stable benchmark of a live one: a new bundle
(`<name>-frozen`) whose `web.edn` is the pages its live Attempts fetched (as text) and whose
`workflow.edn` says `:web :frozen`. Every attempt in it meets the same web
(`dvergr.io.frozen-web`: pages by URL, search lexical over them, 404 otherwise, no network),
so its scores are comparable over time. It is a bundle of its own, calibrated and promoted
on its own.

**Datasets.** A bundle with `cases/<id>/fixtures/…` and `cases/<id>/gold.edn` is a dataset:
one environment per case (its fixtures over the shared ones, its gold), the case in the
environment's metadata; `calibration.edn` names the case whose gold it scores against
(`:case`). `examples/workflows/contract-review/` is one: eight CUAD contracts
(`dev/cuad_bundle.py` builds more).

Fixtures can also be stored as inert data in `fixture-pack.edn`, or
`cases/<id>/fixture-pack.edn`, outside the `fixtures/` directory:

```clojure
{:kind :dvergr/fixture-pack :version 1
 :files {"/wiki/Company.md" "exact original Markdown, including its identities"}}
```

This keeps a copied document from becoming an authored page in the repository
that holds the workflow. Packs contain exactly one EDN value with the three
keys above. Paths must already be canonical absolute workspace file paths and
pass the normal sensitive-path policy. Bodies are strict UTF-8 text, preserved
without parsing or formatting. Pack syntax permits maps, short scalar tokens,
strings and comments; reader dispatch, discard and metadata forms are refused.
Nesting and unquoted token lengths are bounded before EDN parsing. Each pack
and decoded file is at most 512 KiB,
each pack has at most 100 files, and all packs together decode to at most 2 MiB.
At most 100 packs are accepted. Inspection validates every case's pack before
execution. Directory and packed fixtures may coexist but cannot name the same
runtime path within a shared/case scope, even with identical content. Existing
case-over-shared overrides remain unchanged. Only decoded selected fixtures
enter the attempt; the pack wrappers and evaluator-held gold are not seeded.
The bundle identity continues to cover the original source files, including
the pack text. Existing directory-fixture bundles retain their behavior.

Forked rooms retain schedule definitions as data but do not start real-time
scheduler handles or fire inherited schedules, including direct calls to
`dvergr.rooms.scheduler/fire-due!`. The canonical `:forked-from` marker is
present before registration hooks; the later Run-world tag is not required.
This is fork containment, not an explicit simulated-clock execution capability.

`catalog_deploy {room name agent every on? at? params?}` schedules the bundle's task for an
agent of the room (the Scorecard's pick); the room's REPL lists and cancels it
(`dvergr.scheduler/list`, `cancel`).

## The first one: competitor discovery

Task: find products competing with a given one (simmis), each with its site, a one-line
claim and a quote from a page the Run actually fetched. Reference: the simm.is comparison
(Wato, PromptQL, Dust, Buzz). Checks: recall of the reference, every entry's quote present in
a fetched page (HTTP receipts, as `benchmarks/discovery_citations.clj` does), every URL
resolved, no duplicates, and relevance of new finds (a cheap judge tier, or reviewed). A live
run is recorded and frozen by replay (doc/effects.md) into a stable benchmark, with a "live"
variant. Search through the configured `BRAVE_API_KEY` (approved; queries counted).

## Decisions (agreed 2026-09-27)

- **Layout**: `workflows/<name>/` with `workflow.edn`, `checker.clj`, `gold.edn`, `fixtures/`,
  optional `generator.clj`, `calibration.edn`.
- **Checkers run in SCI**: sandboxed and portable (the same checker in dvergr, simmis and on
  a user's machine after export); a host fast path later if checkers get slow.
- **Export**: the bundle's files plus a manifest (content id, the dvergr version it was
  exported from, the calibration result), as one EDN map; history stays in the room.
- **Search**: the configured `BRAVE_API_KEY` may be used, sparingly; queries are counted in
  the benchmark's records.

## Case packs: a benchmark from your own history

`catalog_cases {room name table spec}` (`dvergr.catalog.casepack`) turns a table of
historical cases in a room's workspace into a dataset bundle: the same workflow,
benchmarked against the outcomes those cases actually had. Most organisations have this
already: invoices with the account they were booked to, tickets with the team that solved
them, applications with the decision.

- **The table** is CSV (`,`, `;` or tab, whichever the header line has most; quotes, a
  byte-order mark, as Excel and DATEV write it),
  JSON lines or EDN. `spec` names its columns: `id`, `inputs` (written to the case's
  `/docs/case.edn`), `attachments` (text files beside the table, copied to `/docs/`),
  `expected {column {:rule …}}`, and optionally `title`, `task` (else one is written from the
  fields) and `doc`. The task always ends with the answer contract, generated from
  `expected`: write `/out/answer.edn`, an EDN map from each expected column (as a string) to
  its value. A task you write says what to do with a case; it need not repeat where the
  answer goes.
- **Rules** per expected field: `exact` (numbers as numbers), `ci` (ignoring case and
  spacing), `number` (within `tolerance`; `1.234,56` and `1,234.56` both read), `set` (a
  vector, or text split on `, ; |`) and `date` (`yyyy-mm-dd` or `dd.mm.yyyy`). The generated
  checker scores the attempt's `/out/answer.edn` field by field; the reward is the share right.
- **Certification** keeps only cases that can grade an answer and says why the others
  cannot: no id or a duplicate one (every row with that id is dropped, not just the second:
  which one is right is not known), an outcome left empty, a missing attachment, the same
  inputs with different outcomes (the history disagrees with itself), or an outcome the
  checker does not accept as right (an amount that is not a number). `certification.edn` in
  the bundle lists every excluded case with its reasons; the op returns the counts. On real
  data this report is a first result in itself: which of your cases are usable.
- **Calibration** is generated: the reference is a certified case's outcome, and each field
  has a damaged variant that must lose that field's check. Then `catalog_calibrate`,
  `catalog_benchmark` and the rest apply as to any bundle.

Attachments are text for now (a PDF needs its text extracted first).

**Without a daemon.** The table need not be in a room. From the shell,
`dvergr.catalog.casepack-cli` writes the bundle directory (its name is the bundle's), which
`room-run` then benchmarks:

```bash
clojure -M -m dvergr.catalog.casepack-cli export/bookings.csv \
  --id no --inputs vendor,text --outcome account:exact --outcome amount:number:0.01 \
  [--attachments document] [--task "…"] [--title "…"] [--delimiter ";"] --out packs/bookings
clojure -M -m dvergr.catalog.room-run packs/bookings --check
clojure -M -m dvergr.catalog.room-run packs/bookings --models claude-code-haiku,codex-subscription-luna
```

`--outcome column:rule[:tolerance]` is given once per expected column. The same from Clojure:
`dvergr.catalog.casepack/from-table` reads the table (attachments beside it) and `write-dir!`
writes the bundle:

```clojure
(require '[dvergr.catalog.casepack :as casepack])
(casepack/write-dir! "bookings" (casepack/from-table spec "export/bookings.csv"))
```

**Over MCP, from scratch.** In a daemon, `catalog_cases` reads `table` from the room's
workspace, and `room_write` puts it there (the `bench` profile has both): a client needs no
checkout and no agent in the room. The whole flow:

1. `room_create {title: "Books", slug: "books"}`
2. `room_write {room: "books", files: {"data/cases.csv": {"text": "no;vendor;…"}, "data/inv1.txt":
   {"text": "…"}}, message: "Cases from 2025"}`: one commit with exactly these paths. Binary
   files (an .xlsx export, a scanned PDF) go as `{"base64": …}`; `null` removes a path.
3. `catalog_cases {room: "books", name: "invoice-coding", table: "/data/cases.csv", spec: {…}}`
   writes the bundle to `/workflows/invoice-coding/`; `room_files` and `room_read` show it
   (`certification.edn` says which cases were kept and why the others were not).
4. `catalog_calibrate {room: "books", name: "invoice-coding"}`
5. `catalog_benchmark {workflow: "books/invoice-coding", models: [...], room: "books",
   name: "invoice-coding"}`, then `job_status` until it is over and `settled`.
   Each `job_status` waits up to 25 s and shows `progress` (cells done of the total, faults,
   the phase).
6. `scorecard_list {room: "books"}` and `scorecard_detail {room: "books", id}`.
7. `experiment_report {room: "books", experiment}` (the `experiment` content id
   `catalog_benchmark` returned, not the name given): the report as Markdown, with the
   frontier, the resources, the paired comparisons of the candidates (`baseline` to compare
   each against one), the failing checks and the cases that could not grade.

To change the table, `room_write` it again and rerun `catalog_cases`; the room's history keeps
every version.

## Review: from a retained world to a decision

A workflow Run that keeps its world (`:settlement :review`) leaves a fork to adopt.
`dvergr.agent.review/review!` decides on it under a spec (portable data, e.g. on the
bundle):

```clojure
{:review/checks     [:fork/review-tier [:diff/only-paths ["wiki/"]] [:diff/max-files 40] :wiki/v4]
 :review/reviewer   {:model "claude-haiku-4-5"
                     :instructions "Approve faithful updates; escalate anything that contradicts a source."}
 :review/on-pass    :merge        ; or :propose: approved, the merge left to a person
 :review/on-fail    :escalate     ; or :discard
 :review/spot-check {:rate 0.1 :seed 7}}
```

1. Checks, deterministic and first: no conflicts; every changed or uncommitted file under
   the workflow's declared paths and no other system changed (a workflow writes only what
   it declares: membership, grants, code, schedules and the bundle itself always go to a
   person); at most N files; a catalog checker without gold (`:wiki/v4` scores the
   world's wiki with `score-structure`). A failed check escalates (or discards) and the
   reviewer is never asked.
2. The reviewer, when the spec names one: a function the host passes, given the world,
   its state token, the changed files and the check results, returning
   `{:review/verdict :approve|:escalate :review/reasons [..] :review/concerns [..]}`.
   Scripted in tests; a model-backed reviewer runs as its own Run and never edits the
   world.
3. A deterministic spot check (`hash(review id, seed) < rate`) sends a sample of approved
   reviews to a person.
4. The decision: merged, pinned to the state token that was reviewed (a world that
   changed since is not merged and escalates), through `ops` as a principal when the host
   passes `:invoke`; escalated, with a `:review/escalated` message in the room; or
   discarded.

Each review is one immutable Review record in the room's store (`PReviewStore`, memory
and Datahike): world, state token, checks with evidence, verdict, decision, the policy's
content id. `review_list` (MCP toolset `reviews`; `decision: escalated` is what waits
for a person) lists them.

For KB wikis, `wiki-v4/kb->pages` projects tiptap blocks into the same scorer
input, and `:diff/only-kb-pages` restricts review to wiki datoms in one named KB.
See [the KB wiki contract](kb-wiki.md) for the projection and composing it with
`only-paths`.

For a model reviewer, the host constructs a callback for one review:

```clojure
(review/review! room world spec
  :reviewer (review/model-reviewer daemon room world spec caller-principal))
```

`model-reviewer` takes `[daemon room world spec caller]`. The spec's
`:review/reviewer` requires `:model` (a registry model id or alias) and `:instructions`.
It hires a separate `:llm` Run in `room`, with `:settlement :discard`, a four-step
limit and a $0.50 budget allocated from the room ledger, or from the caller’s
Run wallet when `:principal/run` supplies its UUID. Model usage debits this
allocation; unused funds return to the payer after quiescence. Optional
`[:review/reviewer :timeout-ms]` (default 60000) bounds the wait. Timeout or
interruption cancels the Run; settlement continues independently of the caller
and discards its world after quiescence. The model has no callable tools: its
read access is an EDN snapshot in the task containing the usual review input, plus `:review/fork-diff`,
`:review/fork-review` and `:review/files`. The last maps changed paths to `room_read`
file data (including text or base64), or `{:deleted? true}`. Declared paths come from
`[:diff/only-paths prefixes]`; unreadable or oversized files fail closed. Instructions
and checks' evidence are included. File contents are identified as untrusted data.
The reviewer cannot edit the retained fork, and its Run's world is discarded,
including when it exhausts its limit and stops at `:waiting`.

The final answer must be exactly one EDN map, without fences or trailing text:
`{:review/verdict :approve|:escalate :review/reasons ["…"] :review/concerns ["…"]}`.
Both lists are vectors of strings. Malformed answers, failed Runs, and approvals
with non-empty concerns escalate to a person.

The callback carries an ops invocation in its metadata, which `review!` uses for
settlement when no explicit `:invoke` is supplied. Its principal is an agent run
token with actor `:reviewer`, pinned to the retained fork id, with tools
`#{"room_diff" "room_review" "room_merge"}` and the caller's
`:principal/delegation` and `:principal/delegation-scope` claims unchanged when
present. Without both claims it uses the caller's principal for reads and
settlement, creating no reviewer principal. Diff/review reads and the state-pinned merge
pass through `ops/invoke` and the host authorizer as that principal. The parent's
`:merge` authorization request keeps the parent in `:resolved :room` and adds
`:resolved :via-room` naming the already authorized fork, so the fork pin permits
this parent check. Other room operations remain pinned. The model never
receives the token or the merge capability. `review!` revokes the token after the
decision, also when checks fail; the callback is for one `review!` invocation.
The principal has no discard permission in its tool pins.

Declare the spec under `:review` in a catalog workflow map or the bundle's
`workflow.edn`. `catalog/plan` and `catalog.room/plan` carry it into
`workflow/start`; `catalog_start` also accepts a room bundle as `<room>/<name>`
(on its source room by default). A workflow without a spec retains its world
for manual review as before. Benchmarks still discard their worlds.

After each attempt settles `:review`, workflow finish commits its workspace and
runs `review!` with the work Run's `:run-id` on a supervised native worker
(`program/on-worker!`, using `start-worker!`). Finish waits at the boundary;
review never blocks a Spin. The Run stays `:review` on escalation; merge and
discard update its durable settlement status through the existing fork operations.
When the spec names `:review/reviewer`, `model-reviewer` constructs the callback
from `:model`, `:instructions` and optional `:timeout-ms`. Catalog jobs supply the
daemon and invoking principal, including its `:principal/delegation` claim.
Host callers of `workflow/start` supply `:daemon` and `:principal` (or an explicit
`:reviewer` callback). The host-only `:on-settlement` callback receives
`{:room :world :run-id :result}` on the same worker after review, for general
settlement work. Its world may already have been merged or discarded.

Next: the reviewer benchmark (generated good and damaged updates: does it approve
the good and escalate the bad?).

Automatic settlement treats a bundle's review specification as a request. The
host always adds the conflict check and scope checks from the intersection of
the trusted delegation scope and
`:workflow/writes {:repo ["wiki/"] :kb {system-id #{:wiki/atom :wiki/overview :wiki/index}}}`.
A KB set of system ids uses those three wiki kinds. The trusted host mints the
caller's run token using `dvergr.principal/mint-run-token!` with host-supplied claims:

```clojure
{:claims {:principal/delegation delegation-id
          :principal/delegation-scope
          {:paths ["wiki/"] :kb {system-id #{:wiki/atom :wiki/overview}}}}}
```

Both claims are required to use delegated authority; the scope must be a map.
Bundle data never supplies these claims. Paths are intersected by containment:
a bundle path within a delegated path is retained; a broader bundle prefix is
restricted to the delegated prefix. A bundle's `"/"` or empty prefix therefore
cannot widen the delegation. KB systems and page-kind sets are intersected too.
An empty intersection disables automatic merge. The Review's effective policy
records `:review/declared-writes`, `:review/delegation-scope` and the enforced
`:review/write-scope {:paths [...] :kb {...}}`; the Review also carries these
three fields directly. With no declared writes,
approval is proposed to a person. Extra bundle checks can further restrict the
scope; they cannot widen it.

Merge and discard go through `ops/invoke`, using the caller's principal or a
fork-pinned reviewer principal carrying the caller's delegation. A reviewer
principal is created and considered for automatic action only when both trusted
claims exist. Its token carries both claims unchanged. Authorization requests,
including the final `:room/merge` and its parent check, include
`:principal/delegation` and `:principal/delegation-scope` in `:args` so the host's
`:authorize` can validate them. A caller with an unscoped delegation never falls
back to reviewer authority.
Without an authorized principal, merge becomes propose and discard becomes
escalate. The Review's `:review/effective-policy` records the checks, bounded
reviewer configuration and `:review/downgrades` with reasons. Reviewer models use
the same admission as workflow candidates, including the host authorization
request for `[:model id]` and any `:principal/models` cap. Reviewer spending is
bounded by the requested budget, the workflow's caller budget cap
(`:budget-dollars`, default $0.50), `:principal/budget-dollars`, and the caller
Run wallet's remaining balance. A caller Run funds the reviewer when present.

As soon as finish starts, settlement durably writes a `:pending` intent for
every attempt before claiming or reviewing any of them. A separate atomic claim
keyed by the attempt Run selects one reviewer. The final Review has a separate
deterministic identity.
Concurrent finish calls share that decision; retries never start another review.
Pending intents are internal records, omitted from `review_list`. Startup
escalates each intent without a final decision, retaining its world and effective
policy in the durable Review and posting `:review/escalated`. Setup and execution
failures also escalate per attempt, allowing subsequent attempts to settle.
Settlement workers have a room-owned lifecycle Run and a job cancellation hook;
job cancellation interrupts them and room teardown waits for their termination.

Cancellation durably escalates every remaining undecided attempt before it
propagates, including attempts whose reviewer has not started.

### Ordinary program validation

`dvergr.catalog.room/check-files` and `dvergr.catalog.room/bundle` default to
strict benchmark validation. Their explicit `:program` purpose validates the
same workflow definition but does not require `checker.clj` or fixtures/cases.
This supports ordinary execution with no evaluation pack. Hosts still validate
supported execution policies, inputs and resource limits before admission.
Benchmark consumers retain the default strict validation. The two purposes
produce the same file-derived bundle identity for identical files; neither
purpose executes the checker during parsing or inspection.

## Partitioned experiments

An optional `benchmark.edn` in the room workflow folder assigns every case
directory to exactly one split. Development is required. Validation and
held-out are optional. A split must have at least one case.

```clojure
{:version 1
 :splits {:development ["first" "repeat"]
          :validation ["dispute"]
          :held-out ["retraction"]}}
```

Pass `--split development` to room-run, `:split "development"` to
catalog_benchmark or `:split :development` to catalog.room/experiment-plan.
With a manifest, omitting the split fails before execution. Calibration
alone checks the bundle independently. A count samples within the split
using the fixed shuffle. Explicit IDs must be distinct members of that
split. Unpartitioned workflows need no split. The built-in wiki generator
retains its own dev, test and real modes.

The native DatasetDef records the bundle, selected cases and partition
identity. The partition digest covers the manifest, fixtures, gold and
replay inputs. Changing a candidate in the same suite changes the bundle
identity while preserving this dataset identity. Compare outcomes with
`dvergr.agent.experiment.comparison/paired-cases` only on the same split,
evidence basis, execution conditions and case keys. The host supplies the
scoring rule and decides whether a result warrants review.

A split limits selection. Anyone with read access to the bundle can inspect
all cases, including gold. Use an evaluator-controlled room for blind tests.
