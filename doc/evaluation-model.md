# The evaluation model: attempts as a first-class verb

Status: step 1 of *Order of work* is built (2026-09-20): every benchmark
provider and every room workflow is scored through `evaluate`. Of step 2,
model spend is debited from Run wallets and a sandbox can run an experiment
against the verifiers its host offers; the rest of steps 2-4 is not built.
Every claim about existing code names its namespace.

For an agent stepping through a coding task, [sampling a trajectory](trajectory-semantics.md) relates a Run, a search population, a verifier, and a benchmark.

## Why

Dvergr is a recursively self-programmable harness: an agent can hire agents
into forked worlds, which can hire further. Evaluation should be the same
kind of thing: something an agent does, at any depth, in a further nested
world. It is partly that: the generic machinery scores every benchmark, and
an agent can start an experiment (`dvergr.agent/run-experiment!` in the
sandbox), against exact verifiers and setups the host offers, or certify one
candidate on one environment as a task (`dvergr.agent/evaluate`), which a
body awaits like any other: an inference particle or a search step scores
its candidate this way, in a fork it discards. Funded LLM
candidates require explicit aggregate money/dispatch grants and narrowed
provider, tool and sandbox authority; source definitions do not self-admit a
verifier.

The goal is one verb, `attempt!`, from which tests, benchmarks, retries,
search and training data all follow, plus a small contract for what a
benchmark must bring itself.

## What exists

Three layers, each built on the one below.

1. **Conversation.** Rooms, participants, messages (`dvergr.discourse`).
2. **Delegation.** `hire!` (`dvergr.agent.program`) runs an AgentDef as a
   durable **Run** in a forked child world (`dvergr.agent.world`). When the
   Run ends the world is settled: merged, held for review, or discarded.
   Budgets are a conserved resource vector that thins as delegation nests,
   cancellation flows down to owned children, and every Run carries
   provenance.
3. **Evaluation.** `dvergr.agent.evaluation/evaluate` is delegation plus
   judgment. It hires the candidate into a world whose settlement is locked
   (`:deferred`), observes and verifies on a trusted host thread through an
   `Evaluator`, certifies an immutable **Attempt**, then unlocks and settles.
   `dvergr.agent.experiment/run` folds it over dataset x candidates into a
   **Scorecard**.

Definitions are portable, content-addressed values an agent can
author in its sandbox: `EnvironmentDef`, `DatasetDef`, `ExperimentDef`
(`dvergr.agent/environment`, `dataset`, `experiment` in SCI). An
EnvironmentDef *names* its verifier (`{:verifier/id :version :basis}`) and
never contains it. What it may contain is a check written as data (`:expect`),
which the trusted `:checks/expect` verifier interprets (`dvergr.agent.checks`):
the data has no power of its own, and the candidate is given only `:task`.

Forgery is prevented in three layers, all in place: value-level
cross-checks (`dvergr.agent.attempt`), an `Evaluator` that is a process-local
record unreachable from SCI, and a governed Datahike writer
(`dvergr.agent.attempt.governance`) that rejects unauthorized creation and
any mutation of Attempts and Scorecards.

So `evaluate` is most of `attempt!`.

Each evaluation returns a task owned by its caller or by the host-selected
room. An experiment admits at most `:parallelism` cells at once. Each cell is
a child of the experiment task. A host that cancels the experiment can observe
the task's join before releasing its resources. A bounded room close reports
any work still outstanding so the host can resume the close.

An evaluation certifies at one point: the claim that starts its commit, after
scoring. A cancel before it leaves no Attempt and discards the world; a cancel
after it waits until the Attempt is persisted. So a cancelled evaluation (or
experiment) can still leave committed Attempts: experiment runners and RL
loops reconcile through the store (`attempt_list`, `experiment_report`, a
resumed run), not through the task's outcome.

The evaluation holds its Run through a custody, a child of its task: when the
evaluation is cancelled, or its body ends without a certification (an
admission that lost the deadline race, a scoring failure), the custody cancels
the Run if the evaluation never received its result, waits for the Run's end
(the host's witness, `program/await-ended`, which does not depend on the
hiring world) and discards the Run's world if it is still held uncertified.
The evaluation task joins after its custody finishes the settlement attempt.
A host can call `evaluation/await-settlement` to join and read the outcome.
If discard committed and a cleanup hook failed, the report has
`:status :recovery-required`. Its `:settlement` identifies the decision and
the outstanding cleanup. An Attempt persisted before that failure remains
available. The durable Run records `:discard-recovery-required` until the
original process successfully retries the teardown. A fresh process can read
that marker even after the original native callback has gone.

### What is certified

Scoring needs a positive acknowledgement from the Run's finish
(`program/execution`) and complete evidence. Without them the evaluation fails
as a host fault: no Attempt, nothing is observed or verified, the uncertified
world is discarded, and the terminal Run stays in the store for diagnosis.

| The Run | Certified? |
|---|---|
| ended before its candidate's program was entered: world setup failed or ran out of time, resource allocation failed, its deadline passed before entry (`:candidate-not-entered`) | no |
| a registered cleanup failed after the candidate (`:cleanup-error`, `:cleanup-failed`): what was captured may be partial | no |
| the evaluator's capture failed | no |
| its effect log could not be written with the Attempt | no |
| completed or returned a model failure after its deadline (`:overdue-completion` or `:overdue-model-failure`) | no |
| native LLM reached its deadline before handing a candidate request to its provider (`:provider-not-entered`) | no |
| stopped at the deadline although its candidate had returned in time: the Run's own output missed it (`:late-publication`) | no |
| completed by the deadline | yes, a verdict |
| failed through the candidate's model (`:failure {:kind :model}`: no answer after a corrective retry, a step or budget bound or a SCI program's own timer without `:on-limit :fault`) | yes, a verdict |
| failed through the candidate's program (`:failure {:kind :program}`: its SCI code threw, an operation it requested was denied, its result was not portable data, or a protocol attributed the failure of the candidate's own handler to it); the receipt records the cause, its class and its portable ex-data | yes, a verdict (reward 0 unless the evaluator scores the evidence) |
| stopped at the environment's deadline while its candidate ran, with `:on-limit :verdict` | yes, a verdict (a model failure) |
| stopped at the environment's deadline while its candidate ran, with `:on-limit :fault` or none (the default) | yes, a fault |
| stopped at its step or budget bound or its program's own timer, with `:on-limit :fault` | yes, a fault |
| failed on the path to the model (`:failure {:kind :infrastructure}`) | yes, a fault |
| failed through the host while its candidate ran: I/O of a store or transport, an interrupt, a JVM error other than a stack overflow, an error marked `:dvergr/fault true`, or a protocol's own failure (a participant's handler failure included) that it does not attribute to the candidate | yes, a fault |
| cancelled by someone else while its candidate ran | yes, a fault |

Where a failure originates decides it: a candidate that crashes is scored
like one that answers wrongly, so a search over programs gains nothing by
failing on hard cases, while a failure of the host re-runs. An Attempt keeps
the classification it was certified with. A resumed experiment runs its
faulted cells again, and a candidate program's failure among them then
becomes a verdict.

An EnvironmentDef's `:on-limit` (`:fault` or `:verdict`) says what an Attempt
stopped by a limit is, whichever limit stopped it: the environment's deadline,
a SCI program's own timer, the step bound or the budget. Without it the rule is
per cause:

| Stopped by | `:on-limit` unset | `:on-limit :fault` | `:on-limit :verdict` |
|---|---|---|---|
| the deadline (`:timeout`) | a fault: the deadline may have passed for the host's reasons (a slow provider, a loaded machine), so the cell re-runs | a fault | a verdict |
| the model-step bound, or a SCI program's bound on its own model calls, `:max-model-calls` (`:model-steps`) | a verdict: how the candidate used the steps it was given | a fault | a verdict |
| the budget (`:budget`) | a verdict: how the candidate used the budget it was given | a fault | a verdict |
| a SCI program's own `:timeout-ms`, shorter than the environment's (`:program-timeout`) | a verdict: the candidate's own bound | a fault | a verdict |

The receipt names the limit, `:stopped-by` (`:timeout`, `:program-timeout`,
`:model-steps`, `:budget`), and evaluators are told it (`:stopped-by`), so one
may score the files a stopped Attempt left (a room workflow's
`:score-on-limit`). A deadline's receipt also says which timer it was and how
long (`:deadline {:timer :environment|:program :timeout-ms n}`); only the
environment's sets `:timed-out?`. `:stopped-by` is the evaluation's: a caller's
`:metrics` cannot set it, nor `:deadline`. A deadline the environment
does not name is its default (120000 ms), and the receipt says so.

The retired `:on-timeout` is refused for new work: in an EnvironmentDef
made today, at an evaluation's admission, in a protocol's `:limit-keys`
(with `:score-on-timeout`), and as an op's argument (an MCP or REPL call
naming `score-on-timeout` or `on-timeout` is told where the replacement
lives, before the op does anything; so is a `budget-dollars` that is not a
positive, finite number). An Attempt persisted with it is read as it was
written: its EnvironmentDef keeps its data and content ID.

An environment protocol's candidate has the step bound too. The Run gives
the protocol its LLM AgentDef's `:max-model-steps`, the environment's
override applied; the protocol applies it to the candidate's model calls,
never its driver's, and returns `dvergr.agent.program/candidate-limit` when
the bound stops the candidate. The Run then fails as an LLM program does at
that bound (`:stopped-by :model-steps`, certified by `:on-limit`; a fault's
cell runs again on resume) and its value stays the evaluator's. A
protocol's own ends (tau2's `:max-steps`, the `:max-turns` of BIRD,
SpreadsheetBench and AutomationBench) are not the candidate's limits: the
Run completes with them. The multi-turn benchmark protocols (tau2, BIRD,
SpreadsheetBench, AutomationBench) stop the candidate before a model call
past its bound; a SpreadsheetBench search is one candidate Run, its
particles taking their calls from one allowance. BFCL's single exchange is
within any bound. A protocol
cannot name another limit: whatever its `CandidateLimit` says, the stop is
the step bound's.

A fault Attempt stays certified: it records what happened for diagnosis and
for resume (a resumed experiment re-runs its cell). It is not a verdict
(`experiment/verdict?`), and its reward says nothing about the candidate.
Scorecards built from complete experiments (`:complete-only?`) and the
report's paired comparisons count verdicts only. Both `attempt_export` and
`attempt_list` return fault Attempts too. For training on rewards, filter
`verdict?` being true. A verdict has `status` `completed`, or `failed`
or `cancelled` with `failure.kind` `model` in its metrics.

The deadline's boundary is the candidate's return: the moment the Run's task
has the candidate program's value (or its own failure), on the monotonic
clock. The Run records that return against its deadline (`:overdue-ms` in its
acknowledgement), so an overdue completion is told apart from a late timer,
whichever the engine processed first. The comparison is made when the Run's
task has the return, so a busy world can only make a return look later, never
earlier.

For native LLM timeouts, formatting, credential lookup and admission run
before the provider handoff. Dvergr records entry immediately before invoking
the HTTP transport or a built-in provider runner. Each retry checks the
deadline again. A custom DirectChat adapter supplies the same acknowledgement
with `provider/before-dispatch!`. The witness establishes local dispatch.
Remote execution would require an acknowledgement from the provider.

An Attempt's retained effect receipts are written with the Attempt, under
its commit claim, and referenced by its GC-tracked `:attempt/artifact-refs`.
The log retains the latest 2,000 receipts. New Attempts record totals for
every receipt, including `count`, `denials` by handler, and `once` for receipts
with that idempotency class. `retained` records how many receipts fit in the
window. Workflow verification uses the cumulative denial counts. A capped
log can accompany a certified verdict when verification has its complete
evidence independently of the dropped receipts.

A trajectory reports `effects-status` as `complete`, `truncated`, `unknown`
or `unavailable`. A truncated log includes the retained receipts. An
unavailable log has `effects: null`. An empty array denotes a known empty
log. Older Attempts with a log at the 2,000-receipt cap have unknown
completeness and their reported counts are lower bounds
(`effects-totals.exact?` is false). Older Attempts without effect metrics
have unknown completeness and null receipts and totals. Workflow grounds
and source-overlap comparisons only use complete logs, and each workflow
row reports its `grounds-status`.

### Two planes

One separation in the existing code makes the rest compositional.

- **Work plane**: the forked world where a candidate acts. It holds
  application state and is settled by merge, review or discard.
- **Control plane**: a native Run's original control Room, captured by its
  supervisor. Runs, the resource ledger and Attempts are recorded there, even
  when work descends from an independent clean fixture, linked by `:run/parent`.
  `control-room!` in `dvergr.sandbox.ns.agent` uses this exact ephemeral owner;
  ancestry walking remains only for legacy unscoped participants. World files
  and databases still follow the selected work context. The ledger is never
  forked or settled with a world, and a closed owner is never replaced by lookup.

Discarding a world discards its side effects and keeps the evidence.

The durable experiment runner (`experiment.runner/run-in`) preserves explicit
`:delegation-policy` and `:experiment-capabilities` for candidate child work.
These are independent of the outer host's `:capabilities` used for scoring and
setup. An explicit empty child scope stays empty; omitting it retains the trusted
host default. A composite candidate must receive its own deliberately admitted
child scope, never the outer evaluator merely because that evaluator scores it.
For nested experiments, `subexperiment/start!` has a HOST-only
`:candidate-options` override with both an explicit capability map and a valid
delegation policy. It replaces only the candidate's child options. The original
authority still governs experiment admission, parent ownership, resources and
cleanup; an empty or partial override is refused rather than restoring defaults.
The HOST chooses and admits this distinct scope; the option does not itself
prove that arbitrary supplied capabilities attenuate another scope.

The native owner is a control capability, not a lifetime lease or world-data
capability. Existing supervisor/family guards still own child admission and
physical completion. It is not stored in sandbox bindings, portable Run inputs,
artifacts or AgentDefs. LLM input identities include the interpreter semantics
version, so changes to these routing rules invalidate old resume comparisons
without hashing process-local Room objects.

## What was wrong, and what still blocks

Until step 1 (2026-09-20), tau2 went around this path: its episodes ran in
plain child Rooms rather than forks, its grader was called inline with no
evaluator boundary, and it re-implemented the job matrix and resume. tau2
now runs as a provider (`dvergr.benchmarks.tau2.provider`: world setup,
conversation protocol, grader as Evaluator), and `experiment/run` resumes.
Only checkpoints and branches (`episode/run!`, `branch!`) still use the
Room path (`dvergr.agent.conversation`).

**Invariants that block the rest of the direction:**

| Wanted | Blocked by |
|---|---|
| Function candidates | A candidate is a versioned AgentDef; programs include `:echo :scripted :llm :sci`. SCI source/entrypoint programs require explicit host admission; one that declares `:models` calls them from its own code, one call at a time, and is a paid candidate, metered and bounded as an LLM candidate is, with a bound on its calls for models priced at zero; a call that fails on the way to the model is a fault, as an LLM candidate's (`doc/agent-programs.md`, "Programs that call models"); arbitrary host closures are not portable candidates. |
| Agent-authored verifiers | `Evaluator` is a host record matched by exact ref (`dvergr.agent.evaluation/make-evaluator`); the sandbox can only name a verifier its host offers (`dvergr.agent.evaluators`) |
| Nested evaluation | SCI `hire!` forbids `:deferred`; `run-experiment!` uses exact offered verifier/setup refs and discard settlement. Funded native LLM cells require aggregate grants and transitive delegation bounds; `invoke-experiment!` resolves an exact host-admitted plan. |
| Branch any Run | A world can only be branched when nothing runs in it; `RunHandle` rejects cross-fork use; the Run registry is process-local; RunWorlds fork with `:forkable-components #{}` |

Two unrelated things share a name: `dvergr.agent.episode` (a read-only join
over Attempts) and `dvergr.benchmarks.tau2.episode` (a live runner). The
latter should be renamed when it is folded in.

## The model

### `attempt!`

`attempt!` is `hire!` with a verdict attached.

| Step | What happens | Piece |
|---|---|---|
| 1 | Fork a child world for the candidate, settlement locked | `world/open!`, `:deferred` (exists) |
| 2 | Prepare the world; start the environment's driver if it has one | `WorldSetup` (exists); driver (new) |
| 3 | Run the candidate to the end under limits and budget | `hire!` machinery (exists) |
| 4 | Observe and verify on the trusted side | `Evaluator` (exists) |
| 5 | Record an immutable Attempt: reward, checks, evidence, verifier identity and trust | governed certification (exists) |
| 6 | Unlock and settle the world, normally discard | `settle!` (exists) |

`evaluate` stays the host-side implementation and the only writer of
Attempts. `attempt!` is that path, widened in three places and exposed to
the sandbox. `evaluate!` over an experiment is a fold of `attempt!`, with
resume.

Everything else is a policy over attempts, differing only in what is done
with the verdict:

| Use | Policy |
|---|---|
| Delegation | ignore the verdict (`hire!`) |
| Test | assert it: function candidate, deterministic verifier |
| Benchmark | aggregate it over dataset x candidates x repetitions |
| Retries, best-of-N | select on it, from one snapshot |
| Search (SMC, MCTS) | resample or back up on it |
| Training | learn from it |

Snapshot and branch is orthogonal: it answers *from when* an attempt
starts; `attempt!` answers who runs, against what, judged by whom.

### Candidates

A candidate is an AgentDef ref or a function. A function candidate is a new
program kind, `:fn`, whose portable identity is its source (content-addressed,
like every other definition), interpreted in the child world's sandbox. It
needs no model call, which makes a test the cheapest attempt and lets an
agent iterate on its own code before it spends tokens.

An LLM candidate can be a fake too: `fake/replay` plays a script the bundle ships, and
`fake/judge` answers a bundle's judge requests from recorded judgements. Both are free,
deterministic and refused unless the config or the home enables them; reports label them.
[room-workflows.md](room-workflows.md#fake-models) says how a bundle ships them.

### Verifiers and trust

As built, the trust tier is a field of the `Evaluator` record
(`dvergr.agent.evaluation`, `trust-tiers`), set by the host code that
constructs it (`make-evaluator :tier`, default `:trusted`), and every receipt
records it as `:verifier-trust` in its metrics:

- **trusted**: host code (the benchmark providers' graders, tau2's among
  them).
- **room**: a room workflow's checker whose bundle the host promoted after
  calibration (`dvergr.catalog.room/promote!`, `catalog_promote`).
- **ad-hoc**: an unpromoted bundle's checker. Usable for an agent's own
  iteration.

Every Attempt is stored, in every tier: trust is a field on the record, not
a storage decision. An agent cannot claim a higher tier, because only host
code constructs an Evaluator and agent code can only name one by ref. The host
registry `dvergr.agent.evaluators` holds what the sandbox's
`run-experiment!` may use (the wiki benchmark and the workflow completion
check). The shared runner (`dvergr.agent.experiment.runner`) builds the
capability maps `experiment/run` takes from the provider's
`{:world-setup :protocol :evaluator}` directly.

Not built: a minimum tier for Scorecards (one more check in
`validate-scorecard-attempts`, which already re-verifies every entry);
today a Scorecard aggregates Attempts of any tier, and `scorecard_detail`
lists the tiers among its Attempts. Agent-authored verifiers
outside the room-workflow checkers are not built either.

The checks are split in two. `observe` runs on the host with the live world
and may do IO: a room workflow's observer asks its judge model and keeps the
answers in the evidence (`:judgements`), and its `capture` reads the world's
files. `verify` is a function of the EnvironmentDef and the portable evidence
`observe` returned, so such a verdict can be re-derived from the stored
evidence. tau2's observer, too, asks its judge model for a task's
natural-language assertions (`nl-assertion-checks` in
`dvergr.benchmarks.tau2.core`) and keeps the answers in the evidence
(`:nl-assertions`); its verify grades from them, so a certified tau2 Attempt
re-verifies without a model call (grader version 4; Attempts of version 3
asked the judge in verify and do not mix with them). A score means what its
verifier's identity says, not what its reporter claims.

A verifier may offer a **partial** form, called at checkpoints, returning
reward components so far. It is optional; without it a benchmark has
terminal rewards only (see Caveats).

### What a benchmark brings

Four things. The rest is shared.

1. **World setup**: the initial world (tau2's store, the customer's phone).
2. **Protocol and driver**. By default an `:llm` program is one task, one
   answer: the Run completes on the model's first text reply
   (`program/execute-llm-program`). An EnvironmentDef may instead name a
   protocol by exact ref in its world (`{:protocol/id :protocol/version
   :protocol/basis}`); the host resolves it to a `Protocol` capability
   (`evaluation/make-protocol`) whose `run` hosts the whole interaction in
   the Run's work world, under the Run's supervisor, and returns the Run's
   value. Each provider brings its own: tau2's `:tau2/conversation` joins the
   candidate and a trusted **driver** (the simulated customer with its own
   tools and private scenario) and runs the turn loop under `:max-steps` and
   `:max-errors`; BFCL, BIRD, SpreadsheetBench and AutomationBench have
   theirs. A protocol's `inputs` says what it presents to the candidate
   beyond the AgentDef (tau2: the system prompt), which enters the Attempt's
   inputs id.

   Exposing the customer as a tool inside one ordinary Run was rejected:
   customer messages would reach the model as tool results rather than user
   turns, which is a different benchmark from upstream's.
3. **Verifier**, terminal and optionally partial.
4. **Private data**: what the candidate must never see (gold actions). The
   interpreter projects tasks through this boundary, so the same mechanism
   serves tau2's test split and a benchmark one agent authors for another.

Single-turn benchmarks use the `:task` protocol and have no driver. Container-bound ones keep an external
adapter as their world setup.

### Recursion, and what surfaces

A candidate inside an attempt may call `attempt!` and gets a grandchild
world. Controls are those of `hire!`: budgets thin out, cancellation flows
down, authority narrows.

What comes back travels on two channels, which stay separate:

- **Value channel, programmable.** A Run returns `:run/value`; the nested
  program decides what that is (a Scorecard, a summary, the winner). Values
  carry references (attempt ids, content ids), not copies.
- **Record channel, automatic.** Attempts and Runs go to the control plane
  whatever the program returns. A parent reads them with the scope
  `agent/inspect` already has: a Run and its structural descendants. So
  reading attempts means "attempts in my subtree". Visibility follows
  ancestry, and no agent has to remember to return its evidence.

An attempt may designate a child Room as its control plane, so a bulk
experiment does not flood its parent (what tau2's experiment Room does
informally).

### Comparing candidates

Every candidate of an experiment runs on every case, so two candidates
compare **paired**: on the same cases, looking only at the ones where they
disagree. The report's *Paired comparisons* section (`experiment_report`;
the data is its `:paired`, and `scorecard_detail`'s) gives, per pair: the
cases compared, both passed / A only / B only / both failed, the exact
McNemar p (the two-sided exact binomial test of "A only" against
Binomial(A only + B only, 1/2), `dvergr.agent.experiment.stats/mcnemar-p`)
and a verdict: A better, B better, or no detectable difference at these
cases. 12 cases against 2 decides (p = 0.013); 6 against 5 says nothing
(p = 1).

- **The pass** is the Scorecard's `:passed?`: every check of the receipt
  held. A reward in (0, 1) that is not a pass is a fail here, whatever its
  value; the reward difference stays in `scorecard_detail`'s `comparison`.
- **Only verdicts count.** A case enters a pair when both candidates have a
  verdict on it; a faulted cell (a failure of the path to the model) or one
  not run yet leaves its case out of that pair, and the report says how
  many; so does a Scorecard entry whose Attempt cannot be loaded. Without a
  Scorecard the section covers the Attempts certified so far (cases no
  candidate has reached yet are not counted).
- **Repetitions.** Repetitions of a case are exchangeable, not paired with
  each other (repetition 2 of A has nothing to do with repetition 2 of B),
  and they are not independent cases either. So a case counts once: on the
  repetitions both candidates have, the one with the higher pass rate wins
  the case, equal rates tie (*Tied*: neither always nor never). That is the
  exact sign test over cases, which is McNemar's test at one repetition.
- **Many candidates.** Up to five candidates every pair is compared (ten
  pairs); beyond that, each candidate against the one with the highest pass
  rate. With `baseline`, each candidate against that one.
- **Multiple comparisons.** The p-values are Holm-adjusted, and the verdict
  uses the adjusted p (below 0.05). The family is every pair, also when only
  those against the best are shown (choosing the best looked at all of
  them); against a `baseline` named in advance, its comparisons. A pair whose
  disagreements are too few for even a clean sweep to reach 0.05 (five or
  fewer) says so.

"No detectable difference" is not "equal": it means these cases do not
separate the two. More cases, or harder ones, may.

### Funding: grants and statements

A candidate that calls models that cost runs on a **grant**, or not at all:
`evaluate` refuses it before any Run (`:dvergr.agent.evaluation/unfunded-candidate`) unless
its cell has a `:grant` (a host option: a resource vector with microdollars) or its
environment's world names microdollars in `:resources`. Candidates of fake models and programs
that call no model need none. A grant is not part of the EnvironmentDef or the AgentDef: the
same experiment under another grant is the same experiment.

- **A grant is a hard ceiling.** The cell's Run gets a wallet of its own with that much
  (`resource/allocate-run!`, money-governed, at list prices). Each call reserves an upper bound
  from the wallet before it starts (`dvergr.resource.dispatch/dispatch-bound`). The bound
  includes text bytes and image allowances at the highest applicable input rate, plus the
  output limit at the output rate. For recognized inline images a model-specific allowance
  replaces the Base64 payload. Other formats keep their full byte count. When the call
  returns, Dvergr charges for usage and releases the balance. A call the
  wallet does not cover does not start (`:dvergr.resource.dispatch/insufficient-funds`): that is
  the cell's budget verdict (`:stopped-by :budget`), not a fault. Calls made together start only
  while the wallet covers their reservations. A call whose outcome is unknown (the transport
  broke after the request left) forfeits its whole reservation; one the provider refused costs
  nothing. Headroom is not pooled across cells.
- **A fixed grant per attempt.** Even when the parent has money left, a cell cannot draw
  more. The host can give a new attempt a larger grant within the program and environment
  limits. A judge has its own grant. The host's separate on-demand funding chains
  (`resource/allocate-run!` with `:draw-from`) are never installed by evaluation.
- **The default grant is sized to the work** (`dvergr.agent.experiment.funding/cell-grant`): a
  named budget (the program's `:budget-dollars`, the environment's limit, the least of both) is
  the grant; else the candidate's bound on model calls (`dvergr.agent.program/model-call-bound`:
  an LLM program's `:max-model-steps`, default 128; a SCI program's `:max-model-calls`, default
  50) times one worst-case call of its model (a 40 KB request at its output limit, an LLM
  program's `:max-output-tokens` when it names one), at least $2.
- **Subscription models at list price.** A granted cell's calls are reserved and settled at the
  list price of the model their tokens are worth (`:list-price-of`). That money is notional:
  the ledger charges it, nobody was billed it (see "An Attempt's spend" below).
- **A Claude Code agent call reserves its whole grant, and the CLI enforces it.** The call a
  Run's own Claude Code agent makes into its work room (MCP tools, many model turns:
  `dvergr.model.api.claude-code/agent-call?`) has no bound of its own. It reserves all its
  Run's wallet holds before the CLI starts, the CLI gets that amount as its ceiling
  (`--max-budget-usd`), and the usage it reports at the end is settled (nothing reported: the
  whole reservation is forfeited). When the CLI stops on the ceiling, or reports a cost above
  the reservation all the same, the Run's budget is spent: the wallet is charged what it held
  and no more, the Attempt is a verdict `:stopped-by :budget`, and the cost beyond the grant is
  on the statement and the spend as unpaid (`:unpaid`, `:unpaid-microdollars`). The CLI's usage
  at such a stop leaves out the response that crossed the ceiling, so the call counts as its
  whole reservation, plus what the CLI itself counted beyond it. Every other Claude Code call
  under a grant (a judge, a tool's model call, a compaction, a vision call) is one bounded
  text call with its own reservation. The price of a call with several model requests uses the
  long-context rate only when one of its requests was that long, not their sum.
- **Models no granted Run can call are refused in the plan.** A granted candidate whose model
  has no price (no bound of a call's cost can be reserved), is not in the registry, or answers
  through a provider whose call cannot be bounded (the Codex CLI fallback) starts nothing:
  `funding/plan` and `workflow/start` throw `:dvergr.agent.experiment.funding/unboundable` with
  the reason per candidate and model (`funding/unboundable`). Content without a bound (a remote
  URL, a PDF) is known only at the call, which is refused then
  (`:dvergr.resource.dispatch/unbounded-dispatch`, a fault).
- **Where the money comes from.** dvergr creates no money. Whoever creates an experiment names
  its funding source and an amount (`:source`, `:amount-dollars`): an account of the Room's
  ledger (`dvergr.resource/source-wallet`), which is the Room's development account
  (`:development`, its root wallet) or a pool its caller opened (`resource/open-pool!`). Money
  enters a Room's ledger in one way, a top-up (`dvergr.resource/pay-in!`, the `wallet_topup`
  op): one mint into the development account, written with who paid it in and why
  (`resource/top-ups`, `room_wallet`), under an id its caller chooses, so a repeated top-up pays
  in once. A ledger transfer has both its accounts in one ledger: a caller whose money is in
  another book (a company's budget) posts its side there and pays in here under the same id. An
  experiment whose cells are granted money and that names no source or no amount starts nothing
  (`:dvergr.agent.experiment.funding/no-source`).
- **The experiment's wallet.** An experiment's funding (`funding/plan`, `runner/funding-plan`)
  is computed before anything starts: the cells' grants over every
  repetition, and the judge's line (cells x the judge's requests x one worst-case call). Its
  total is what the experiment may cost at most, and what dvergr proposes its caller grants it.
  The job Run that runs the experiment becomes its wallet (`funding/open!`): what the cells it
  funds need is moved from the source into it in the Run's one allocation (a replay moves
  nothing more), every cell is its child Run granted from it, each judge gets a separate grant from it,
  and what is left returns to the source when the job ends (`funding/close!`, which waits for
  it). `:max-total-dollars` refuses to start an experiment whose total is above it
  (`:dvergr.agent.experiment.funding/over-total`), and bounds what a call of `runner/run!` or
  `room-run` takes in all: its pilot and its retries of faulted cells are jobs of their own
  and get what the earlier ones left of it. `runner/run-in` derives the plan when its
  caller gives none; `experiment/run` takes it as `:funding`.
- **Unfunded cells.** Cells are funded in the order they run while the amount, and what the
  source holds, cover them (`funding/fund`). The others do not run, never on credit: the result
  carries `:unfunded` (how many, what they need), the job's reason is `unfunded`, and no
  Scorecard is persisted. Running the experiment again after a top-up, or with a larger amount,
  runs them and keeps the rest. The amount is per job; `runner/run!` and `room-run`, which may
  start more than one job in a call (a pilot, a retry of faulted cells), give a later job what
  the earlier ones left of it. A workflow's attempts (`workflow_start`) are no resumable cells:
  when the amount or the source does not cover all of them, none starts
  (`:dvergr.agent.experiment.funding/short`).
- **The statement.** `dvergr.resource.statement/statement` reads a Run's statement from the
  ledger: what it was granted, any host funding chain draws, and one entry per model
  call in order (model, tokens, price basis, reserved, settled, released, forfeited), the calls
  the wallet did not cover (`:refused`: refused before they were sent, with the bound they
  asked for), with totals (`:charged`, the part of it at list price `:charged-list`, and
  `:unpaid`); `statement/subtree` adds the Runs under it and the spend by role
  (`dvergr.agent.budget/spend-by-role`). The `run_spend {room, run}` op returns it; for an
  experiment's job Run it shows the experiment's wallet and its cells. `statement/account` is
  the funding source's side: what the account holds, what was paid into it (its top-ups, with
  who and why), and per Run funded from it what the Run took and gave back; its balance is
  paid-in + returned - granted (and what moved between it and a pool). `room_wallet` returns it
  as `development`, and for a pool with `source`.
- **An Attempt's spend is the ledger's.** For a Run that ran on a grant the receipt's `:spend`
  is read from what its wallet (and the wallets of the Runs under it) was charged
  (`statement/reconcile`), and keeps the spend contract: `:microdollars` is what was paid (the
  charges at the calls' own prices), `:notional-microdollars` all the charges at list price
  when a subscription's call was among them, so subscription work never counts as billed
  money. `:ledger` carries the Run's totals (calls, refused calls, granted, charged, returned,
  reserved, settled, released, forfeited), `:provisional-microdollars` the part of the cost
  that is reservations not settled yet (counted at their bound), and the report's Grants
  section reads them.
  A Run that reports usage costing more than its wallet was charged, while the wallet had money
  left, made a call outside the ledger: the evaluation certifies nothing
  (`:dvergr.agent.evaluation/spend-mismatch`, a fault, so the cell runs again). Usage beyond an
  exhausted wallet is no mismatch (`:unpaid-microdollars` on the spend says how much). A
  resumed experiment keeps its settled cells: it funds only the cells that remain and charges
  nothing for the kept ones.

### Accounting

Model spend reaches the conserved ledger (`dvergr.resource`, Kontor) when a
Run is allocated microdollars: the LLM program binds the Run's wallet
(`resource/*spend-wallet*`, `dvergr.agent.program`) around its model steps,
and every model call's cost is debited from it with `consume!`
(`charge-spend!`, called from `dvergr.chat.context`). An empty wallet ends
the Run's budget; a resumed Run spends what the stopped one left (a new Run,
so new debit ids; what the stopped Run paid stays paid). Model
dispatches can also be admitted one by one (`admit-model-dispatch!`), and
arena commands debit their own units (`dvergr.agent.arenas.renewal`).

| | Conserved ledger | Chat budget (`budget-signal`) |
|---|---|---|
| Lives in | control Room store; never forked | the working context; forks with the world |
| Tracks | a grant at hire, model spend debited per call, the remainder returned | tokens x price; stops the Run on budget |
| Idempotence | each debit's id is derived from its charge scope (the Run and model step) and its ordinal there, so a retried step debits once | not conserved; only capped by the wallet when one is bound |

Presentation distinguishes a recorded zero from an unknown cost or token
dimension. `dvergr.agent.measurements/summarize` checks individual recorded
spends before aggregation: one unpriced/missing amount makes the group's cost
and cost-per-attempt/pass unknown; one missing token dimension makes that
dimension unknown. Reported tokens can still be known when pricing is not.
Reports render unknown values as a dash, including judge totals. Typed Attempt
projections carry `:attempt/spend-priced?`, `:attempt/notional-priced?` and
`:attempt/usage-reported?` (the
latter means both input and output counts, including explicit zeros). Legacy
rows without these flags still reconstruct their exact payload. These are read
models: stored receipts, Scorecard summaries, validation and content identities
are unchanged.

A protocol Run's model calls (a tau2 conversation's, the candidate's and the
customer's alike) are debited from the Run's wallet too, in the charge scope
`[:protocol run-id]`: the protocol worker binds the wallet, and
`dvergr.benchmarks.live/scoped` carries the binding to the threads its
participants call models on. A protocol's observer still reports those calls
as the Attempt's `:spend` on its receipt. The model calls an Attempt's
observation makes, a judge's (a room workflow's `model-judge` in
`dvergr.catalog.room`, tau2's NL-assertion judge), are paid by the wallet the
candidate's Run was granted from, its parent Run's or else the control Room's,
never by the candidate's own (scope `[:observe run-id]`). A wallet is charged
only when it holds microdollars. Those calls are recorded, wallet or not, as
`:judge-spend` in the receipt's metrics, apart from `:spend`: `report.md`
lists them in a Judge table (list price and billed), `scorecard_detail` as
`judge-spend` on each leaderboard row, and no candidate's cost per attempt or
per pass includes them. A nested model Run is admitted only when its grant
funds it (money and dispatch admissions, `dvergr.resource/funded-grant?`),
each dispatch reserving a bound of its cost first.

Not built: attempt wallets. The plan: an attempt is funded as follows. The caller grants an **attempt
wallet**; the attempt sub-grants to each paid role, each an ordinary Run with
its own wallet: the **candidate**, the **driver**, the **judge**. Per-role
limits come from the EnvironmentDef; unused amounts return upward as today;
the receipt's `:resources` reports spend per role.

- Every candidate gets the same candidate budget whatever the simulator
  does, so verdicts are comparable.
- The environment's own cost is visible separately.
- The total is bounded by the caller's grant, so recursion cannot overspend.

Attempt wallets are one instance of the general budget tree in [design/runs-as-worlds.md](design/runs-as-worlds.md#budgets-as-a-tree): funded child Runs with a role and a split declared by the parent, which is also how searches, experiments and optimizers divide a budget.

(tau2 today budgets only the candidate's chat; with a Run wallet, the
customer's calls come out of that same wallet and the judge's out of the
caller's.)

### One log

An Attempt's evidence carries a step log. Its key is the **prefix id**: the
content hash of everything before the step.

```clojure
{:step/attempt-id  uuid     :step/seq     long
 :step/prefix-id   uuid     :step/parent  [prefix-id seq]   ; branch lineage
 :step/world       {...}    ; snapshot / fork descriptor
 :step/role        :assistant|:tool|:user
 :step/action      {...}
 :step/candidate   {:agent-def-hash .. :provider .. :model ..}
 :step/verifier    {:verifier/id .. :version .. :trust ..}
 :step/reward      {:terminal n? :partial n? :components {kw n}}
 :step/log-weight  double   ; search
 :step/tokens      {:input n :output n :cached n}
 ;; only a model we serve ourselves can fill these:
 :step/token-ids [long] :step/loss-rows [long] :step/logprobs [double]}
```

Benchmarks group by attempt. Search groups by generation. Two steps with
one prefix and different rewards are a preference pair. A prefix, its action
and its reward are a policy-gradient sample. tau2's trajectory log already
has most of the first half.

## Caveats, stated plainly

- **Terminal-only rewards make SMC equal to best-of-N.** tau2 and the
  current `Evaluator` score at the end. Particle filtering needs partial
  verifiers, or a value estimate of the reward to come. foerster (0.1.45)
  has the machinery: `(factor w :barrier true)` weighs and resamples at a
  scored step, particles that end early are carried along, and
  `infer/steer` builds the twisted step loop — a value estimate ψ at each
  step, the reward at the end, target p(trajectory)·exp(reward). With no
  value estimate it is exactly best-of-N weighted by the reward. MCTS
  (`spindel.search.mcts`, in 0.1.49) fits terminal rewards too.
- **A model step cannot be forked.** A step is blocking host work. Snapshots
  are taken between steps.
- **Training starts at SFT.** `finetune-rstr` has real SFT with
  response-only loss masks. There is no DPO, RL, reward model or logprob
  path in the raster repositories, and `pretrained-rstr`'s KV-cache fork is
  real but cannot be requested by a client. `claude -p` gives no logprobs,
  token ids or seeds, ever. So now: export successful trajectories and
  same-prefix preference pairs as data. RL needs a policy we serve.
  Trajectory export exists: `attempt_export {room min-reward? file?}`
  (`dvergr.agent.trajectory`) gives one JSON object per certified Attempt with
  the task, the candidate and model, every model turn with its tool calls and
  results, the effects on its world (receipts with idempotency and result
  digests, from the Attempt's effect log) and the verdict (reward, checks,
  verifier trust, spend). Preference pairs are not built yet.
- **Providers are nondeterministic.** Branches are samples, not replays.

## Order of work

Refactor first. Each step keeps the suite green.

1. **Fold tau2 into `evaluate`.** DONE (2026-09-20), except the last item.
   - Trust tiers on the Evaluator (`make-evaluator :tier`), recorded on
     every receipt.
   - Environment protocols (`evaluation/make-protocol`): a Run hosts a
     trusted interaction in its world, under its own supervisor.
   - `experiment/run`: protocols, each Attempt's cell identity, `:resume?`,
     `:complete-only?`. A resume keeps a cell only while its Attempt's inputs
     id (`program/run-inputs`: what the Run resolved at its start and
     presented to the candidate, the assembled system prompt, the tools
     offered, the resolved model, a protocol's `:inputs`) equals the one the
     cell would get now; stale cells re-run and their Attempts count in no
     Scorecard (doc/benchmarks.md, "Resume and inputs ids").
   - `dvergr.benchmarks.tau2.provider`: world setup, conversation protocol,
     grader as Evaluator. `tx/run!` is `experiment/run`; the host runner
     (`tau2.runner/run!`) remains for unrecorded batches only. All four domains and all three candidates verified on it.
   - OPEN: checkpoints and branches (`episode/run!`, `branch!`) still use the
     Room path, which keeps `dvergr.agent.conversation`'s certification
     alive. They move with step 3. The tau2 episode namespace is not renamed
     yet.
2. **Widen the primitive.** First the prerequisite: debit model spend from
   Run wallets (`consume!`; built, a debit once per charge), then attempt wallets with
   per-role sub-grants; this is also what lets `:provider-effects?` open for
   delegation generally. Then `:fn` candidates; agent-authored verifiers in
   the `:room` and `:ad-hoc` tiers; a minimum tier for Scorecards;
   `attempt!`, `evaluate!` and reading the subtree's Attempts in the sandbox,
   with the attenuation `hire!` already applies. Built so far: the sandbox's
   `run-experiment!` (`dvergr.sandbox.ns.agent`) runs an experiment as a job
   under the calling Run, against host-offered verifiers/setups, with explicit
   funding for native LLM candidates and inherited delegation bounds. Pinned
   SCI programs are admitted explicitly; arbitrary host-function candidates
   remain distinct from portable source programs. A SCI program that declares
   `:models` calls them under its Run's own model grant, with
   `:provider-effects?` still false, and is funded as an LLM candidate is.
   `evaluate` certifies one
   unfunded candidate on one environment as a task (per-room permits bound
   how many run at once).
3. **Run-level snapshot and branch** in `dvergr.agent.world`, replacing
   tau2's. The seam exists: `hire-prepared-in!` already separates the control
   Room from the world parent, so a branch is an evaluation whose world
   parent is a retained snapshot world. Then the step log with prefix ids.
4. **Policies.** Best-of-N and retries from a snapshot; per-turn value
   curves; partial verifiers; then search: SMC over steps with
   `infer/steer` (partial verifiers or value estimates as twists), and MCTS.

## Decided

- Attempts of every trust tier are stored; tiers gate aggregation.
- Paid roles (candidate, driver, judge) are separate Runs with their own
  wallets under one attempt wallet.
- Nested worlds return what their program returns; records always reach the
  control plane and are read by ancestry.
