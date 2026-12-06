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
sandbox), against exact verifiers and setups the host offers. Funded LLM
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
never contains it.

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
| failed through the candidate itself (`:failure {:kind :model}`: no answer after a corrective retry, a step or budget bound) | yes, a verdict |
| stopped at the deadline while its candidate ran, with `:on-timeout :verdict` | yes, a verdict (a model failure) |
| stopped at the deadline while its candidate ran, with `:on-timeout :fault` (the default) | yes, a fault |
| failed on the path to the model (`:failure {:kind :infrastructure}`), or another program error | yes, a fault |
| cancelled by someone else while its candidate ran | yes, a fault |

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

A trajectory's `effects` carries the totals (`count`, `denials`, `once`).
Its full view (see Trajectory export below) adds `status`: `complete`,
`truncated`, `unknown` or `unavailable`. A truncated log includes the
retained receipts. An unavailable log has `receipts: null`. An empty array
denotes a known empty log. Older Attempts with a log at the 2,000-receipt
cap have unknown completeness and their reported counts are lower bounds
(`effects.exact?` is false). Older Attempts without effect metrics have
`effects: null` in the narrow view and unknown completeness, null counts and
null receipts in the full one. Workflow grounds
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
| Function candidates | A candidate is a versioned AgentDef; programs include `:echo :scripted :llm :sci`. SCI source/entrypoint programs require explicit host admission; arbitrary host closures are not portable candidates. |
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

### Trajectory export

`attempt_export {room view? environment? min-reward? limit? file?}`
(`dvergr.agent.trajectory`) returns the trajectories of a room's certified
Attempts, newest first; with `file` (a name ending in `.cbor`) it writes them
to a file under the state root's `exports/` instead and returns `{file
count}`. `attempt_detail {room id view?}` gives one Attempt in the same view.

A trajectory is Clojure data described by a malli schema, one per view
(`trajectory/narrow-schema`, `trajectory/full-schema`, which are also the ops'
`:result` in `dvergr.ops/specification`). Ids are UUIDs, kinds and statuses
keywords, times as they are stored; the task, a tool's argument, the
verifier's measurements and a failure's cause are the values themselves,
never text that stands for them. Each trajectory names its `schema`; this is
schema 1. Every key of its view is always present, nil when the Attempt has
no value for it, and a boolean that may be unknown is nil when it is. A
change to the keys or their types is a new schema
(`dvergr.agent.trajectory/schema`, pinned by `dvergr.agent.trajectory-test`).

**Encodings.** dvergr has no serialization format of its own; every encoding
of a trajectory is a standard codec of that data.

- **The file** is a CBOR sequence (RFC 8742) written with boring's
  `write-seq!` (`org.replikativ/boring`): a header item, then one trajectory
  per Attempt, each made and written one at a time, with boring's sealed
  index, so a reader can seek to the nth item. The supported reader is `trajectory/reduce-export` on a
  JVM (`read-export` collects its items): it decodes one item at a time
  (`boring.core/decode-seq-from`), so memory is bounded by the largest item,
  within `trajectory/export-limits`, which a caller's options merge over:
  `:max-bytes` for the whole file (1 GiB), and for each item `:max-depth`
  (1024, as deep as the writer writes) and `:max-items` (10^8); boring
  refuses a map with a duplicate key. These are a file's limits; a tool
  argument has smaller ones of its own (below). Other readers (boring's
  Python and Rust ones) are not supported for this file yet. A file is
  published whole or not at all: the items go to a temporary file beside it,
  which replaces the file only once complete, so a failed export leaves an
  earlier export as it was. Any failure, from creating the directory to
  removing the temporary file, is one error that names neither the path nor
  the data (`reason`: `unencodable`, a value boring refuses to encode; `io`;
  `error`), its cause the first failure.
- **Over HTTP** a client chooses by `Accept`. `application/cbor` is boring's
  encoding of the op's value as it is; a value boring refuses to encode is a
  406 that names no data, and JSON still serves it. `application/edn` and
  `application/transit+json` (or `+msgpack`) are muuntaja's, exact only for
  values in their domains: EDN is printed with `pr-str`, so a record or an
  object does not read back, and Transit refuses a type it has no handler for.
- **JSON**, HTTP's default and MCP's encoding, is a lossy projection: a key
  loses its namespace on HTTP, and keyword values, UUIDs and instants become
  strings. dvergr never reads it back, and it is not an export format.

**Views and access.** There are two views, and the view is the access check:

- `narrow`, the default, needs room `:read`. It says who ran what and how it
  went, and omits everything an Attempt read or wrote: the task, message
  text, reasoning, tool inputs and results, the verifier's measurements, the
  failure's cause, the effect receipts, and every ref or digest but the two
  startup ids: no case content id, no ExperimentDef content id (a digest of
  the definition and its dataset), no workflow bundle content id.
- `full` needs room `:admin` (`dvergr.ops/specification`: the action of both
  ops is `:admin` for any view other than `narrow`). It is the narrow view
  plus all of that. `attempt_detail`'s full view is the Attempt itself, with
  its evidence (transcript, calls, traces, captured files, result), task and
  metrics.

A file is also `:admin` on `[:global]` (the host's state root). The two
startup ids hash whole values, so they confirm an exact guess of the system
prompt, tools and task; this is accepted, since they group a cell. Both ops
check `view` (`narrow` or `full`, a string or a keyword) and `limit` (1 to
1000) once, before authorization, for every binding alike: anything else is a
400. A read that fails says only that it failed and the exception's class,
never its message, which may name a host path.

**Labels.** Every string the narrow view carries beyond ids, counts and
timestamps is one the harness or an author declared, never one a model, a
verifier or an effect handler produced at run time:

- `checks` lists only the checks the verifier declares public
  (`evaluation/make-evaluator`'s `:public-checks`, stable ids such as
  `:completed?`; the receipt lists those it reported as `:public-checks`). A
  check a verifier labels after what it saw (a gold fact, a file name, an error
  type) is in the full view only.
- `effects.denials` counts denials by dvergr's own handler ids
  (`effects/public-handler-ids`); any other handler's are counted as `:other`.
- A message's `tool-calls` names a tool only when the Run offered it to its
  model: the names it recorded at its start (`:offered-tools`, the tools as
  offered, `program`). A call to any other name, a provider-returned name that
  is no tool's included, is nil, and so is every name of a Run that recorded
  none (a protocol, or a Run from before it was recorded): an export names the
  same tools whenever it is read.
- A spend's `by-model` names a model id only when it was a model of the
  registry when the Attempt was certified; the parts of any other label (one
  an observer chose) are folded into one part, `"other"`, combined with the
  part of a registered model of that id if there is one. Certification checks
  the spend before it folds it (a negative cost is refused, even when the
  parts sum to a valid one), and a token count one part did not report (nil)
  leaves the folded count unreported.
- `seed` is an integer within ±(2^53−1) (`environment/public-seed?`): an
  evaluation refuses any other fault seed, `false` and nil included, and a
  trajectory shows any other value an older Attempt's definition holds as
  nil.
- `environment.id` is the EnvironmentDef's id, except for a workflow task
  given without one: that id is a digest of the task
  (`workflow/task-environment-id`), so narrow names it `:workflow/task`, and
  `attempt_export` filters by such an id only in the full view.
- `failure.type` is the failure's kind: `:model`, `:infrastructure` or
  `:fake-script`; an older receipt's other kind is `:unclassified`. An
  exception names its own failure only as a fake model's script that does
  not fit (`chat.agent/failure-of-exception`).

**Provenance.** The fields a trajectory reads from a receipt's metrics are
its public metrics (`environment/public-metric-types`), and one certification
boundary writes them (`environment/certify-receipt`), each from its owner's
record:

- the experiment's cell (`:experiment-content-id`, `:experiment-candidate`,
  `:experiment-repetition`): the experiment runner admits it
  (`evaluation/evaluate-cell`: the candidate, the case and the repetition are
  those of the ExperimentDef the run validated, indexed once by that run for
  its cells alone, and the roster's AgentDef for the candidate is the exact
  one it names, by content id), and the room's store gives the
  experiment's opaque key (`:experiment-key`);
- what the Run recorded at its start (`:context-id`, `:inputs-id`,
  `:inputs-drifted?`, `:offered-tools`; a field the runtime did not record
  is absent, never inferred);
- what the evaluation measured: the failure, the spend and the judging's
  spend (absent when the judging recorder saw no call), the effect totals,
  the deadline, the verifier's trust, its public checks and its
  measurements.

The boundary checks each type and stamps the receipt `:attempt/provenance
1`, which is part of the receipt's content id; a receipt naming another
version is refused. Nothing else names a public metric, not even with a nil
value: an evaluation's host `:metrics` (`::evaluation/owned-metrics`), a
conversation's metrics and the raw constructor `make-attempt-receipt` (which
never stamps) refuse it, and `evaluate` takes no cell. A conversation's
receipt is stamped with no public metric. A trajectory reads a public field
from a stamped receipt only, and only when it has its type; a receipt from
before the stamp shows each as nil (the narrow `checks` empty, `verdict?` nil
for a failed or cancelled Attempt), and its full effect log is not read.
`attempt_detail`'s full view still shows its raw metrics, and resume and
Scorecards, which read receipts rather than trajectories, still use its cell.

A **header** item is `{:type :header :schema 1 :view … :basis {:observed-at
…} :attempts […]}`: the view, when the Attempts were selected (ms since the
epoch) and the ids of the trajectories that follow, in order. Each
trajectory's `:settlement :observed-at` says when its own live field was
read.

A **trajectory**, in both views:

| Key | Type | What |
|---|---|---|
| `:type` | keyword | `:trajectory` |
| `:schema` | integer | `1` |
| `:view` | keyword | `:narrow` or `:full` |
| `:attempt` | uuid | the Attempt |
| `:run` | uuid or nil | its Run |
| `:parent-run` | uuid or nil | the Run its Run ran under (a benchmark job's, a hiring Run's) |
| `:candidate` | keyword or nil | the AgentDef id |
| `:model` | string or nil | the model the candidate ran |
| `:environment` | map | `:id` (keyword); full adds `:content-id` (uuid: the case) and `:task` (the EnvironmentDef's task) |
| `:experiment` | uuid or nil | the experiment's opaque id in its room (`room.store/-experiment-key!`: random, recorded by the room's store once per room and ExperimentDef, so concurrent first runs share it and another room has another; nil outside an experiment) |
| `:repetition` | integer or nil | the cell's repetition. The ExperimentDef, `candidate`, the case and `repetition` are the cell a resume keys on; one cell may have several Attempts (a stale cell re-runs), the newest is the cell's |
| `:seed` | integer or nil | the seed of the faults the environment injects (`:world :effects :faults`) |
| `:startup` | map | `:context-id` (uuid or nil: `program/context-id`, a grouping key over normalized startup data: the system prompt as sent, the tools offered sorted by name, the task; a protocol's task typed), `:inputs-id` (uuid or nil: what the Run resolved at its start, `program/run-inputs`; what a resume compares), `:drift` (boolean or nil: a model's registry entry changed during the Run, so no single inputs id holds; nil when not recorded) |
| `:status` | keyword | `:completed`, `:failed` or `:cancelled` |
| `:verdict?` | boolean or nil | whether it says something about the candidate (as `experiment/verdict?`): completed, or failed or cancelled by the candidate's own failure; nil when that is not known (an unstamped receipt). Train on rewards only where true |
| `:reward` | double | the verifier's scalar reward: certification coerces a finite number to a double and refuses any other (`environment/make-attempt-receipt`) |
| `:checks` | vector | `{:name :pass}` (pass: the check was `true`), by name: the public checks (above); full: every check |
| `:verifier-trust` | keyword or nil | `:trusted`, `:room` or `:ad-hoc` |
| `:timed-out?` | boolean or nil | its Run was stopped at the environment's deadline |
| `:failure` | map or nil | `:type`: why it did not complete (`:model`: the candidate's own failure, a verdict; any other type a fault of the path to the model); full adds `:cause` (a fault class such as `rate-limited` or `provider-rejected`, or one of the harness's fixed diagnostics, as the receipt boundary retains it; an older receipt's raw text is `unclassified`; never a provider's text, see below) |
| `:started-at`, `:elapsed-ms` | integer or nil | when the evaluation started (ms since the epoch), how long it took: a receipt keeps both as Longs, whatever integral box it was given |
| `:spend` | spend or nil | what the candidate cost (below) |
| `:judge-spend` | spend or nil | what judging it cost: the experiment's cost, not the candidate's; nil when no judging call was recorded |
| `:settlement` | map | `:status` (keyword or nil: what became of its world, `:discarded`, `:review`, `:merged`, …) and `:observed-at` (when that was read: just after its Run was, so the status held then): live, so a later read can differ; there is no `final?` |
| `:effects` | map or nil | `:count`, `:denials` (by public handler id, above), `:once`; full: `:denials` by every handler, and `:status`, `:retained`, `:exact?` and `:receipts` (above) |
| `:messages` | vector | the Run's chat, every message in its durable order (below) |
| `:capture` | map | `{:status :disabled}`: no Run captures its model requests yet |

The full view adds `:verification` (what the verifier measured beside its
checks, or nil), `:experiment-content-id` (uuid or nil: the ExperimentDef's
content id) and `:bundle` (uuid or nil: the workflow bundle's content id, for
a catalog room workflow).

A **spend** is `:microdollars` (integer, what was paid), `:tokens` (`:input`
including cached input, `:output`, `:cache-read`, `:cache-write`,
`:reasoning`: each an integer, or nil when the provider did not report it),
`:priced?` (boolean: false when a model had no price),
`:notional-microdollars` (integer: the same tokens at list price for a
subscription model, else the cost), `:by-model` (model id, a string → the
same four keys) and `:basis` (`:receipt`: what the Attempt's receipt
recorded, priced with the registry at the time of the Attempt).

A **message** is `:id` (uuid), `:seq` (its place in the chat's durable
order), `:role` (keyword), `:chars` (the content's size in Unicode code
points), `:tool-calls` (the names of the tools it called, offered ones only,
above), `:compacted?` (boolean) and `:compacted-message-ids` (a vector of
message ids, or nil). The full view adds `:content` and `:reasoning`,
`:turn` (integer or nil), `:tool-uses`, `:tool-use-id` (the call a tool
result answers), `:output-tokens` and `:created-at`.

A **tool use** is `{:id :name :argument :exact? :basis}` and, for an
argument known only as text, `:text`: the name as the model made it, and the
argument the tool was called with. `:basis` says how that is known:

- `:call`: the Run's call record of exactly that call. A call record keeps
  the argument the call was dispatched with (`tools/execute`'s, after the
  provider client's mapping; a denied or unknown-tool call too) as its boring
  encoding (`:tool-call/argument`, the `:archival` profile) and its EDN text
  (`:tool-call/input`), within the argument's limits
  (`chat.schema/argument-limits`: nested at most 64 deep, at most 10^6
  values, at most 1 MiB of encoding and as many characters of text, which
  each attribute declares as its own cap, whatever a store's default). The
  recorder walks the argument against them before it encodes or prints it,
  stops an encoding or a print at the limit, and decodes what it wrote as
  one item, nothing after it; an argument beyond them is recorded without
  either, and a store that refuses them gets the call without them, never no
  record. It keeps whether that encoding decodes to exactly the argument
  (`:tool-call/exact?`, `dvergr.cbor/exactly=`): equal, and at every level of
  the same kind (a list is not a vector, a sorted collection not an unsorted
  one or one of its own order, a symbol not a keyword, a Float not a Double,
  a BigInt not a Long; an Integer, Short or Byte is the Long boring reads, as
  a provider's JSON integer is one), with exactly the same metadata (an empty
  metadata map is not none), the same floating-point bits (-0.0 is not 0.0, a
  NaN is exactly a NaN of the same bits) and a BigDecimal's scale. A record
  type without a constructor boring knows is not exact. A record names its assistant message and the call's place in
  it (`:tool-use/position`, numbered 0 to n−1 in the message's order when the
  message is first stored, `chat.schema/assign-message-seq`, by every writer:
  the Run's chat and the room store, singly or in a batch; a replay of a
  stored message writes nothing, so a place never changes). `:exact?` is true
  only for a record that was proven exact and is the only record at its
  occurrence (message, call id, place); two records there make neither
  exact. A message from before tool uses kept their place takes a record of
  its message only when it uses that id once, and a record from before records
  named their message is taken only when the Run uses that id and name once
  and has one record of it: neither is ever exact. A record from before
  arguments were kept gives its EDN text as `:text` and no argument, and
  bytes that are not one item within the argument's limits (decoded as the
  recorder checked them, its size first) give no argument, and their text if
  the record kept one; the exporter parses no text.
- `:stored`: as the message stored it: a tool not registered then keeps its
  input as EDN text (`:text`, no argument; never parsed, so a print cut short
  by `*print-length*` stays text; within the argument's limits, else no text
  at all, and the message replays the call with `{}`), a call without input
  `{}`.
- `:schema`: rebuilt from its typed store entity with the tool's registered
  schema: parameter names as declared, nested objects included, but values
  coerced to their declared types, an array of scalars as a set, undeclared
  parameters dropped.
- `:guessed`: no schema registered now: names read from the stored
  attributes.

Only `:call` is ever exact. The durable order is the store's: a message
added since `:message/seq` gets one past its chat's greatest inside the
transaction that adds it, and a retried write of a message already stored
(its acknowledgement lost) writes nothing; older messages come first, by
creation time and then entity id (`chat.context/read-messages`). A chat that
cannot be read fails the trajectory, never passes for an empty one. A resumed
Run's trajectory shows the messages its own chat persisted; the prefix it
resumed from was its predecessor's, whose trajectory shows it. The chat keeps
no per-turn cost, latency or input tokens: `:spend` covers the whole Run. A
compaction marks the messages it covered `:compacted?` and adds a `:system`
summary, `:compacted?` too, whose `:compacted-message-ids` lists them: from
the summary on, the model saw the summary in their place. A protocol Run
(tau2, BIRD, SpreadsheetBench, AutomationBench, BFCL) keeps its conversation
in the Attempt's evidence instead, and its `:messages` is empty;
`attempt_detail`'s full view shows it under `:evidence`.

**What a Run keeps of its start.** Request capture is off (`capture`
above), so a Run writes no export or capture artifact of its startup values:
its metrics, and its Attempt's receipt, keep only the content ids of what its
model started with (`:context-id`, `:inputs-id`). An export an administrator
asks for in the full view contains the startup messages the Run's chat
kept. The model's part of the
inputs is an allowlist of the registry fields that shape its requests
(`program/run-inputs`); a field a host adds to an entry's top level never
reaches it. To resume, a Run keeps operational state that does hold those
values, under the room's ordinary retention:

- its chat: the system prompt, the task as the first user message, and every
  message after them;
- its checkpoint, when it reaches a gap between model steps
  (`dvergr.agent.checkpoint`): the task and the conversation so far,
  including the schemas of the tools used, until the Run's checkpoint is
  released;
- the Attempt's EnvironmentDef (`:attempt/environment`), task included.

Through the trajectory ops these are read in the full view only, at room
`:admin`. `attempt_list`, `scorecard_detail`, `run_detail`, `run_list`,
`experiment_progress` and a workflow's `job_status` still show parts of them
(the task, metrics, a Run's error) at room `:read`; narrowing those is the next
step.

A Run's failure is retained typed: a fault of the path to the model as its
class (`rate-limited`, `unauthorized`, `timeout`, `provider-unavailable`,
`provider-rejected`, `retries-exhausted`, `connection`,
`provider-not-registered`, `interrupted`, or `harness`), the HTTP status a
provider answered with and the exception's class
(`model.provider-errors/exception-failure`), never the message, which may
echo a URL, a request excerpt or a host path. The receipt keeps only those
keys, and a cause that is neither a fault class nor one of the harness's
fixed diagnostics (`chat.outcome/harness-causes`) as `unclassified`. The file
tools name workspace-relative paths, never the host's, in what they return and
in their errors (an I/O error they do not word themselves included):
`read_file`, `write_file`, `edit_file`, `clojure_edit`,
`glob` (an entry that resolves outside the workspace through a link is left
out) and `clj_kondo` (file names and messages). Effect receipts record a
path as the model gave it; they are in the full view only.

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
  Trajectory export exists (Trajectory export above, schema 1): one
  trajectory per certified Attempt, a CBOR sequence as a file, narrow for a
  room reader, and for a room
  administrator the full view with the task, every model turn with its tool
  calls and results and the effect receipts. Preference pairs are not built
  yet.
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
   remain distinct from portable source programs.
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
