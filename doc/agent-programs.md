# Agent programs in the room REPL

Status: deterministic, pinned SCI and native LLM/tool interpreters, conserved resource
delegation, model-spend debiting from a Run's microdollar wallet, and resume
from turn savepoints (doc/runs.md, "Resuming a Run") are implemented. Simulation and
replay interpreters are not built.

Dvergr agents can construct specialized workers and compose their executions
from the SCI REPL. The initial surface separates four concepts:

| Concept | Meaning |
|---|---|
| `AgentDef` | Immutable, versioned executable data: role, prompt, skills, tools, model policy, and program reference. |
| `Roster` | Immutable collection of AgentDefs plus portable defaults and scope data. |
| `Run` | Durable identity and lifecycle of one bounded execution in a Room. |
| `RunHandle` | Process-local handle for observing or cancelling a Run. Use `agent/result` to get an awaitable result. |

An actor is durable identity; an AgentDef describes behavior; a Run is one
performance. They must not collapse into one mutable "agent object."

## Reactive process semantics

The primitive is a reactive process, not a chat turn. A model API exchange is a
discrete integration step inside one interpreter; a Run may instead be a single
calculation, a queued dialogue, a continuously updated monitor, a fork/join
workflow, or a probabilistic search. Room messages are the durable event source,
thread views select conversational context, and the Run is the causal/resource
lifetime that owns effects.

The current surface deliberately reuses Spindel's algebra:

| Composition | Conversational interpretation |
|---|---|
| `await` / join | depend on one or several completed computations |
| parallel tasks | gather independent evidence concurrently |
| `agent/race-runs` | take the first completed Run result and cancel the other Runs |
| signals / reactive atoms | accumulate beliefs, memory, or workflow state with fork semantics |
| context fork | explore a copy-on-write alternative or particle |
| cancellation | withdraw attention and terminate owned effects |

Structured attention decisions now separate memory, activation, control, and
execution-boundary requests. Queueing, merging observations, switch-to-latest
steering, approval gates, and long-lived output/effect streams should be derived
work-admission combinators over the same substrate. They must not be encoded as
special cases of a global turn loop. `:llm` is the first convenient process
interpreter, not the definition of an agent.

## Admit activity over time

A bounded hire starts with `hire!`. To handle a stream of revisions in a
room-bound SCI session, try a work controller. This example counts words
in the latest draft. Create the controller at the top level. Each item that starts
runs in a child task and may return a value or a task it owns.

```clojure
(require '[spindel.work :as work]
         '[org.replikativ.spindel.core :refer [task]])

(def revisions
  (work/latest (fn [draft] (task (count (re-seq #"\S+" draft))))))

(work/submit! revisions :a "First draft")
(work/submit! revisions :b "A revised draft")
(work/close! revisions)
@(work/completion revisions)
(work/snapshot revisions)
```

`submit!` returns the supplied ID, or nil when admission is closed or full.
The ID acknowledges receipt. The first draft might finish, be cancelled
while running, or be replaced before it starts. Check `:work/completed`,
`:work/cancelled` and `:work/dropped` in the snapshot. To start a Run, use `hire!` outside the
item task.

Choose a policy based on what should happen when inputs overlap.

| Policy | Meaning |
|---|---|
| `latest` | Keep the newest pending value. Cancel active work and wait for it to exit before starting the replacement. |
| `serial` | Preserve every accepted value in FIFO order. |
| `busy` | Drop a value if the processor is busy when it receives it. |
| `parallel` | Gather independent work up to a declared concurrency bound. |

Use `(work/parallel {:concurrency 2 :capacity 8} f)` for up to two
running jobs and eight waiting values. The [scheduling contract](architecture.md#scheduling-room-work)
explains how room limits and Spindel interact.

Use `snapshot` for counters and lifecycle. The SCI controller rejects
`events`, `next-event` and `untap!`. `close!` drains accepted work and
`cancel!` cancels owned work. Both commands let the controller finish
cleanup before its completion task returns. Direct task cancellation or
world release may notify awaiters sooner. Check `:terminal?` in the
snapshot for physical completion. After restart, reconstruct a controller
from durable intent in the room store.

Attention is the conversational policy layer above this mechanism. A policy may
remember an utterance without admission, enqueue it for serial work, or request
switch-to-latest integration at a supported execution boundary. That mapping is
an interpreter owned by the participant; message tags themselves never acquire
cancellation authority. Native LLM attention decisions are durable typed Room
projections rather than synthetic speech: `include` admits model input at the
next supported boundary, `remember` preserves awareness outside provider
context, and unsupported plans remain explicitly deferred for a future capable
interpreter. Stable decision facts and separate applied dispositions make crash
windows observable without pretending that replaying a model/tool effect is
always safe; recovery reconciles unapplied decisions with durable Runs first.

## Construct and compose

Inside a room-bound agent sandbox:

```clojure
(require '[dvergr.agent :as agent]
         '[org.replikativ.spindel.core :refer [task await]])

(let [team (-> (agent/roster {:id :investigation})
               (agent/make-agent
                {:id :analyst
                 :skills #{:research}
                 :program {:kind :scripted :reply "evidence"}})
               (agent/make-agent
                {:id :reviewer
                 :skills #{:review}
                 :program {:kind :echo}}))
      analyst (agent/hire! team :analyst {:task "inspect the claim"})
      reviewer (agent/hire! team :reviewer {:task {:claim 42}})]
  @(task
     {:evidence (-> (await (agent/result analyst)) :run/value)
      :review   (-> (await (agent/result reviewer)) :run/value)}))
```

`roster`, `make-agent`, and `revise-agent` have no bang because they are pure:
each returns a new value and leaves its input unchanged. `hire!` has a bang
because it admits a durable `:agent-task` Run, posts the precise trigger, and
starts its task in the current Room. It is a top-level operation: inside a
task or spin body it refuses (so do model calls, HTTP and shell commands). Admission is synchronous and
durability-first: once `hire!` returns, `observe` and `cancel!` can address the
Run without a startup race. If trigger persistence or spawning fails, the
already-admitted Run is durably failed.

A recursive `hire!` is structurally owned by the current Run. Ownership does
not depend on retaining or awaiting the returned handle: parent cleanup, world
settlement, and resource return wait until every owned child is durably
terminal, and parent cancellation propagates to them. This prevents an ignored
child from returning resources into an already-settled parent wallet. Long-lived
ambient work will require an explicit detached/service operation with its own
durable owner and resource grant; dropping a handle is not detachment.

Use `await` on `(agent/result handle)` inside a task or `@` at the SCI top
level. The result is a deferred in the hiring world. Inside a consuming Run,
`agent/result` wraps it in a task that records the causal dependency.
This is a passive observer: several branches may await one Run, and cancelling
one observation does not cancel the shared work. `(agent/owned-result handle)`
owns the Run: when it ends without the result, the Run is cancelled.
`(agent/race-runs a b …)` returns the first result and cancels the other Runs
(`spindel.comb/race` never cancels a task passed in). `task` is one-shot work;
`spin` is a cached computation that may re-run, so keep side effects in tasks. The opaque handle does not
pretend to implement Spindel's graph protocol; the explicit distinction keeps
ownership and dependency tracking visible in the owning fork. Dereference is
available at a REPL or test boundary, but workflow code should stay
compositional. A top-level blocking `await` shim is not required.

The handle supports:

```clojure
(agent/run-id handle)        ; durable UUID
(agent/result handle)        ; passive result, safe to share
(agent/owned-result handle)  ; owning task; ending without the result cancels the Run
(agent/race-runs a b)        ; first result; the other Runs are cancelled
(agent/observe handle)       ; durable Run projection
(agent/cancel! handle)       ; targeted cooperative cancellation
```

## Pinned SCI programs

An AgentDef can run reviewed Clojure directly, without a model generating the
orchestration calls. Source, entrypoint, arguments and execution timeout are
ordinary immutable program data:

```clojure
(def team
  (agent/make-agent
   (agent/roster)
   {:id :driver :tools #{} :sandbox #{}
    :program {:kind :sci
              :source "(ns example.driver) (defn run [task suffix] {:task task :suffix suffix})"
              :entrypoint 'example.driver/run
              :args ["review"]
              :timeout-ms 10000}}))

(def work (agent/hire! team :driver {:task {:claim 42} :settlement :discard}))
@(agent/result work)
```

The entrypoint receives the task followed by the optional argument vector's
elements. Inputs are passed as data, not interpolated into executable source.
It returns portable data synchronously; a pending task or computation,
RunHandle, function, atom or record is not a result. Finite lazy sequences are
realized inside the SCI context. Orchestration may await owned child results
from this native worker boundary, or compose `task`/`await` and dereference the
outer task here; it must never block inside a body.

The interpreter uses the same fork-local working context, namespace extensions,
effects, child ownership and resource ledger as the LLM interpreter. Direct
provider effects remain closed, except for the models a program declares
([Programs that call models](#programs-that-call-models)); funded child LLM
Runs use their own attenuated grants. A host delegation policy must explicitly include `:sci` in its optional
`:program-kinds` set. Policies that omit that key admit only the pre-existing
`:echo`, `:scripted` and `:llm` kinds, not this new interpreter. No policy remains
the trusted host boundary, not a sandbox grant. Both `hire!` and child experiments
enforce this policy before admitting work.

Source is bounded to 65536 UTF-8 bytes. Arguments (at most 32), the task and
returned data each have a 262144-byte encoded bound, 10000-node bound and depth
64. Each diagnostic stream is bounded to 16384 UTF-8 bytes. Timeout is an
explicit 1–600000 ms execution bound, narrowed by any host execution deadline.
Cancellation/deadline checks remain sticky even if code catches an interruption.
An uncaught source failure cancels its owned children before settlement.
The Run retains physical ownership, its world and its wallet until the worker
and every owned child really quiesce; no untracked eval future is used.

Program data, interpreter version, sandbox extension revisions and offered
delegation/verification scope enter the execution inputs identity, and for a
program that declares models each granted model as the registry resolves it. A changed
source, entrypoint or argument is a different candidate, not a live module
reload. Workspace imports still read the selected world; reproducible fixtures
must pin that world too. SCI Runs do not currently have LLM turn savepoints or automatic restart
resumption. This interpreter does not admit new checkers, make inherited files
into clean benchmark fixtures, or certify the returned answer's correctness.

### Programs that call models

A workflow is often a program that calls a small model where code cannot
decide. A `:sci` program may declare the models it calls:

```clojure
{:kind :sci
 :source "(ns example.extract) (require '[llm])
          (defn run [task] (:text (llm/call \"Extract the total:\" (:text task) {:model \"haiku\"})))"
 :entrypoint 'example.extract/run
 :timeout-ms 60000
 :models #{"haiku"}
 :budget-dollars 0.25
 :max-model-calls 20}
```

`:models` is a non-empty set of model ids or aliases (at most 16),
`:budget-dollars` a positive number (without one the Run's grant is its budget;
`dvergr.agent.sci-program/default-budget-dollars` only for a Run without a wallet) and `:max-model-calls` a
positive integer (default 50, `dvergr.agent.sci-program/default-max-model-calls`).
All three are program data, so the same source with another model, budget or
call bound is another candidate. A program without `:models` calls no model
and has neither a budget nor a call bound; either key without `:models` is
refused.

The Run of such a program carries a model grant in its ceiling
(`dvergr.sandbox.model-grant`): the granted models, each alias resolved when
the Run starts. `:provider-effects?` stays false. The grant is the Run's own.
It admits calls from that Run's program while it runs, and a child the Run
hires inherits none: a child's ceiling is built from the child's own program.

- **The call.** `llm/call`, `llm/summarize`, `vision/describe` and
  `vision/extract` name their model in `:model`, and it must resolve to a
  granted one; a call that names another, or none, is refused with
  `:dvergr.sandbox.model-grant/model-not-granted`. There is no default model:
  the environment's default is not in the Run's inputs. Calls stay host-only:
  none from inside a body. Of a call's options only `:model`, `:max-tokens`
  and `:system` are the program's; `:max-tokens` is at most 4096
  (`dvergr.sandbox.model-grant/max-output-tokens`).
- **One call at a time.** A grant admits one model call at a time
  (`dvergr.sandbox.model-grant/call!`): a call made while another of the same
  Run has not returned is refused with
  `:dvergr.sandbox.model-grant/call-in-flight`. The budget check, the call
  bound and the call are one step holding the grant, so calls a program fans
  out through its tasks cannot pass the budget check together. A call made
  from an `offload` is outside the Run's charge scope and refused
  (`:dvergr.sandbox.model-grant/outside-run`), as is one made through a
  function an earlier Run of a workspace session kept.
- **The budget** is the least of the program's `:budget-dollars`, the
  environment's `:budget-dollars` limit and the Run's wallet, as for an LLM
  program; a program that names none has its grant. A call that would start with the budget exhausted is refused and
  stops the Run, whatever the program does with the refusal: the Run fails
  with `{:kind :model :cause "budget exhausted" :limit :budget-dollars}`,
  which an evaluation scores as `:stopped-by :budget`. So does a call whose
  worst case the Run's wallet does not cover: every call reserves its bound
  before it starts, and the wallet's refusal
  (`:dvergr.resource.dispatch/insufficient-funds`) is the same budget stop, not
  a fault (doc/evaluation-model.md, "Funding").
- **The call bound.** A budget in dollars bounds nothing for a model priced at
  zero (a subscription's). The call that would exceed `:max-model-calls`
  stops the Run in the same way: `{:kind :model :cause "model-call bound
  reached" :limit :max-model-calls}`, scored as `:stopped-by :model-steps`, a
  verdict. One `vision/extract` with `:verify-fields` makes several model
  calls; the bound is checked when it starts.
- **A failed path to the model is a fault.** `llm/call` returns a failed call
  as data (`{:error …}`), and `vision/extract` goes on without a failed
  read. When the failure is on the way to the model (transport, a provider's
  limits or errors, a refused admission, a subscription window), the Run ends
  as a fault whatever the program does with it: `:failure {:kind
  :infrastructure}`, as an LLM program's failed model step, so the cell runs
  again on resume and an outage writes no zeros into a Scorecard. A refusal
  by the grant itself (`model-not-granted`, `call-in-flight`) is the
  program's own: handled, the Run goes on; thrown, it is a program failure,
  a verdict.
- **Metering.** The Run's metrics carry the granted models (`:models`), the
  number of calls (`:model-calls`) and what they used per model (`:usage`),
  from which an Attempt's `:spend` is derived as for an LLM candidate.
  `:model-calls` counts the calls that entered the provider path, answered or
  not: not a call the grant refused, nor one an effect handler of the world
  denied or answered. A Run with a microdollar wallet pays each call from it
  on the ledger, in charge scope `[:sci-program run-id]`, each debit once by
  its ordinal.
- **Claude Code models.** A granted call to a Claude Code model runs the CLI
  in explicit text mode (`:execution-mode :text`), held to the execution
  policy the Run's inputs record. Under a dispatch-governed Run it is one
  bounded dispatch, reserved from the Run's wallet before the CLI starts, at
  the list price of the model its tokens are worth; a call the wallet does
  not cover starts no CLI and is the Run's budget stop.
- **Inputs.** `dvergr.agent.program/run-inputs` adds `:models`: each granted
  model's resolved id, provider, registry entry and rates, in id order, and
  the Claude Code execution policy when one of them is a Claude Code model.
  A registry entry that changes while the Run executes leaves it without an
  inputs id (`:inputs-drifted?`).
- **Admission.** A program that declares models is a paid candidate
  (`dvergr.agent.roster/paid?`) wherever paid and unpaid are told apart. A
  child experiment needs a funded per-cell grant and accounted providers for
  it; a host delegation policy's `:providers` must hold the provider of each
  granted model (`dvergr.agent.authority/agent-providers`); a Run's sandbox
  hires it only with a grant that funds it; `agent/evaluate`, which admits
  unfunded candidates only, refuses it. An experiment's subscription meters
  count the models its programs declare
  (`dvergr.agent.experiment.runner/granted-models`). Of an environment's
  model limits only `:budget-dollars` applies to it; `:max-model-steps` is
  refused.
- **Cancellation.** A call, a vision call included, takes the Run's
  cancellation check, so it ends with the Run's one deadline.
- **Documents.** `doc/extract-text` calls no model: over budget it is
  refused, and stops nothing.

A granted program that an evaluation runs has a wallet: `evaluate` refuses a
candidate that calls models that cost without a grant (its cell's `:grant`, or
microdollars in its environment's `:resources`), and an LLM candidate alike
(doc/evaluation-model.md, "Funding"). Only a program hired directly by a trusted
host caller without `:resources` runs without one, bounded by its budget alone.

## Native model and tool programs

For the division of responsibility between a listening participant and a
bounded hire, see [the speaking turn](room-cookbook.md#what-owns-a-speaking-turn).
The experimental SCI example drives individual exchanges using scripted
responses. It leaves native Run ownership and settlement in place.

An `:llm` program lifts Dvergr's existing single-exchange model/tool core directly behind
the same Run boundary:

```clojure
(let [team (agent/make-agent
            (agent/roster {:id :research})
            {:id :analyst
             :prompt "Investigate the task and report evidence with caveats."
             :tools #{:clojure_eval :knowledge_search}
             :model-policy {:provider :codex-subscription
                            :model "codex-subscription-sol"}
             :program {:kind :llm
                       :max-model-steps 32
                       :budget-dollars 0.50}})
      work (agent/hire! team :analyst {:task "Test the strongest contrary case"})]
  @(agent/result work))
```

Every hire opens a cheap isolated Run world. The orchestration graph, trigger,
tool-activity summaries, output, and durable Run projection remain in the parent
Room's control plane; database, Geschichte/filesystem, SCI, and nested-agent
effects resolve through the world's forked Room/context. Parallel hires therefore
have independent dialogue and budget state while starting from the same parent
substrate. The AgentDef tool set is both
the schema shown to the model and the authoritative execution allowlist. An
omitted tool set means no tools.

An LLM Run records a deterministic `:run/chat-id`. With a Datahike-backed Room,
that ID addresses the persistent model/tool trace; an ephemeral Room owns and
closes the per-Run chat database when the worker has physically terminated.
Automatic reconstruction of an interrupted live exchange is not implemented yet:
the durable trace supports inspection and a later explicit retry/resume policy,
not resurrection of native streams after process loss.

Blocking provider I/O runs off Spindel's drain thread. Dvergr owns prompt and
context assembly, compaction, tool dispatch, SCI isolation, cancellation,
activity messages, and Run settlement; providers—including Codex and Claude
subscription transports—only supply model responses.

`:max-model-steps` bounds automatic model/effect integration (default 128,
maximum 256). A step is one provider exchange, not a conversational turn and
not Dvergr's scheduling clock. Reactive attention may queue, merge, observe,
fork, or switch work around these discrete transport boundaries.
`:budget-dollars` is still a provider-loop ceiling (default $1), not itself a
Kontor debit. When it is exceeded after a tool-bearing model step, an interactive
Run settles as `:waiting` with reason `:budget-exhausted`; no process remains active,
and its partial world is retained for review. A Run under deferred settlement (an
evaluation) has no one to raise it: it fails with `{:kind :model :cause "budget
exhausted" :limit :budget-dollars}`, which its evaluation scores like a step-bound
stop (`:stopped-by :budget`,
[evaluation-model.md](evaluation-model.md#what-is-certified)). The summary an
automatic compaction asks for is one of the Run's model calls: its bill counts
against the budget once, and a summary that spends what was left ends the step
before the candidate's model is called again. A Run funded in `microUSD` also charges
measured spend to its wallet. The chat threshold, dispatch admissions
and monetary debits are separate checks.

### Automatic compaction

Set `:auto-compact? false` on an LLM program to disable automatic compaction.
For a room speaker the equivalent setting is `:compaction {:auto? false}`,
including when the strategy is `:race-with-turn`.

A Run with a single user request can accumulate many tool steps inside
the protected recent turns. Set `:compact-tool-steps? true` on an LLM
program to let automatic compaction summarize older complete tool groups
within those turns. Keep the last two tool steps, the request, important
messages and any incomplete or ambiguous groups intact. This option is
off by default. It changes eligibility under pressure and does not request
a summary on every step.

An explicit `:compaction-model` (room setting `{:compaction {:model id}}`) selects
that model's registered provider and may incur charges there. Otherwise
the registry default is used when it belongs to the turn's provider.
When the default belongs to another provider, the turn model also summarizes.
This can change summary cost and the recorded inputs of a resumed experiment.
Both strategies measure pressure against the turn model's window.

Old tool outputs marked important survive pruning. If another message arrives
during pruning, the edit is retried once against the new history. A blank
summary leaves the originals active. The synchronous turn reports an error,
while a background failure is logged and the running turn continues.
Reported summary usage counts in either case.

### Context admission

A standard LLM turn stops with `{:status :stopped :reason :context-limit}`
when its estimated request exceeds the candidate model's context window.
The room driver and hired programs record a failed Run with reason
`:context-limit`. A caller can narrow the input or choose a permitted model
with a larger window. A stopped turn does not retry itself.

If protected history alone exceeds the available space, the turn skips the
summary and the candidate. Otherwise an oversized history can trigger one
synchronous compaction attempt even with few messages. A room configured
to race a summary uses this synchronous path when the current request needs
the space and no background summary has started. Disabling compaction still
leaves the size checks in force. A summary already made counts toward the
budget even if the candidate cannot fit afterwards.

The estimate reserves space for tool definitions, transient instructions
and an explicit `:model-opts :max-tokens` allowance. It checks the active
snapshot again after compaction and checks formatted message text and tool
arguments before calling the model. The estimate uses stored counts and
character lengths. Provider-specific envelope costs, implicit output
defaults and media tokenization can differ. A provider can still reject a
request. This check covers standard candidate turns. A custom turn function,
a direct model call and the summarizer itself have separate admission needs.

## Conserved resource delegation

When the Room has a Datahike resource store, `hire!` may atomically split a
positive resource vector from the current Run (or the Room root at top level):

First, a trusted host pays money into the Room's development account (its root
wallet) as a top-up that names who paid it in and why, with an idempotent
receipt ID; this API is deliberately absent from SCI, and it is the one way
money enters a Room's ledger:

```clojure
(require '[dvergr.resource :as resource])

(resource/pay-in! room
                  {:id #uuid "3f1e13e2-f5ca-4f88-a847-f45978599d40"
                   :microdollars 1000000
                   :who "operator" :why "a pilot"})
```

The stable `:id` is part of the effect protocol: retrying the same top-up
cannot pay in twice. An operator may instead install and provision other
coordinates through the same trusted host boundary (`resource/mint!`).

The room-bound SCI program can then inspect and split only its available
authority:

```clojure
(let [child (agent/hire! team :analyst
                         {:task "Inspect the evidence"
                          :resources {"microUSD" 250000}})]
  {:remaining (agent/balance)
   :result @(agent/result child)})
```

Coordinates are extensible strings; `"microUSD"` is merely the first installed
unit. Kontor records the allocation and return as balanced, idempotent receipts,
and its Datahike writer predicate rejects overdrafts or unreceipted changes.
Allocation happens after durable Run admission and persistence of its private
causal trigger, but before any agent effect. If it fails, the Run is durably
failed and no agent effect starts. After all owned work quiesces, unused
resources return to the structural parent; recursive vectors therefore remain
conserved across fork/join.

SCI exposes only `agent/balance` and the `:resources` argument to `hire!`. It
does not expose connections, minting, arbitrary transfers, or a way to redirect
`:parent-run`. Installation and minting remain trusted host operations.

### Opt-in native model dispatch allowance

The trusted host can install and provision a conserved `"model-dispatch"`
coordinate, then allocate part of it with the existing `:resources` option:

```clojure
(resource/install-unit! room {:symbol resource/model-dispatches
                              :name "Native model dispatch admission" :precision 0})
(resource/mint! room {:id (random-uuid)
                      :resources {resource/model-dispatches 20M}})
;; In the room's Spindel context, with an existing LLM AgentDef:
(agent/hire! team :researcher
             {:task "Investigate the supplied evidence"
              :resources {"model-dispatch" 8M}})
```

An AgentDef Run whose original allocation contains this coordinate spends one
unit **before each native gateway dispatch**, including explicit authentication
and transient-error retries. Main and compaction calls made by its supervised
model worker use the same wallet. Kontor rejects concurrent overdrafts atomically;
an empty balance does not disable enforcement. Exhaustion fails the Run rather
than resuming it automatically. Unspent units return through normal Run cleanup.

The unit buys admission, not a successful answer: a failed or ambiguous dispatch
remains spent, as does one cancelled between debit and network handoff. Discarding
a work world does not refund it. Cancellation observed before admission spends
nothing. Receipts live in the control store and reference the Run's wallet.

Governed calls reject redirects and require a non-redirecting HTTP client.
Opaque DirectChat/CLI providers are rejected under this allowance because their
internal dispatches are not observable here; native Codex subscription HTTP is
supported. Runs without this coordinate retain their previous behavior.

This counts gateway admissions, not transport-internal reconnects, tokens,
elapsed time, heap, or provider charges. It is not an equal-token team budget.
Model spend in `"microUSD"` is a separate debit. A funded child draws from
its parent under the [dispatch settlement](dispatch-settlement.md) rules.
The host can govern money at list price, including for a subscription.
Unmetered access to a provider is never implied by a free transport.

## Execution and world settlement

Execution and settlement are independent durable axes. `:run/status` describes
what the program did (`:completed`, `:waiting`, `:failed`, or `:cancelled`).
`:run/settlement-status` describes what happened to its isolated effects
(`:merged`, `:review`, or `:discarded`). `hire!` accepts:

- `:settlement :automatic` (default): merge completed work;
- `:settlement :review`: retain completed work in the Room tree;
- `:settlement :discard`: execute for its result/trace, then drop its effects.
- `:settlement :deferred`: host-owned two-phase gate; retain the world but
  reject merge/adoption until the host explicitly releases it.

Failure and cancellation always discard the work plane. Waiting and automatic
merge conflicts retain it for review. If publication finds a changed parent,
the result can pair `:run/status :completed` with `:run/settlement-status :review`
and `:run/settlement-reason :parent-moved`. Even siblings adding different files
can share an outdated base. Inspect the retained work and prepare it against
the current parent for review, or reject it. A later merge/discard through
`dvergr.rooms.forks` updates the owning Run's settlement projection. World
settlement runs only after the executor and native-worker supervisor have
physically quiesced, outside the Spindel drain graph that used the fork.

Recursive execution separates the durable control Room from the immediate world
parent. If root Run `A` hires child `B`, `B` is recorded beside `A` in the root
Room but its world is `fork(A-world)`, so automatic settlement changes `A-world`
rather than trunk. `hire-in!` is the host boundary carrying those two Rooms;
the SCI `hire!` closure and model-tool adapters resolve them automatically.

An LLM-created sandbox can still build and revise arbitrary immutable rosters,
but its `hire!` authority accepts provider-free `:echo` and `:scripted`
children, and `:llm` children only when their `:resources` fund their provider
calls: microdollars and model dispatch admissions
(`dvergr.resource/funded-grant?`), split from the hiring Run's wallet. Such a
child's calls are admitted from its own grant and each dispatch reserves a bound
of its cost before it leaves (`dvergr.resource.dispatch/reserve-dispatch!`), so the
parent's grant bounds what the child can spend; what it leaves returns to the
parent. A child may be hired with a `:role` (`:candidate`, `:judge`, ...): `split`
divides a grant among roles, and `spend-by-role` sums what the current Run's
subtree consumed by role (`dvergr.agent.budget`). Provider calls made from the
Run's own sandbox (`llm/call`), and model
candidates of an experiment it runs, stay closed; the one opening is the
models a `:sci` program declares for its own Run
([Programs that call models](#programs-that-call-models)), and a `:sci` child
that declares models is hired, like an `:llm` child, only with a grant that
funds it. A top-level Room REPL has no
such program-kind ceiling.

The `spawn_agent` and `propose_change` model tools are convenience adapters over
this same boundary. They construct a portable one-agent Roster, call `hire!`,
carry the current Run as explicit structural parent, and select `:automatic` or
`:review` settlement. The native-tool and SCI paths receive the same delegation
ceiling, so changing interface cannot mint provider authority. A trusted
top-level Participant/tool context may delegate an LLM child; a paid AgentDef
Run must first receive an eventual Kontor-backed provider allocation.

### Working with helpers

A model agent that hires others from its REPL gets this without asking for it:

```clojure
(def team (agent/make-agent (agent/roster)
            {:id :packer :prompt "…" :tools :dev-toolbelt
             :model-policy {:provider :claude-code :model "claude-code-haiku"}
             :program {:kind :llm :max-model-steps 40}}))
(def grant {"microUSD" 500000M})
(def a (agent/hire! team :packer {:task "Improve pack.py" :settlement :review :resources grant}))
```

- **Tools and money are named.** `make-agent` in the sandbox refuses a model
  agent without `:tools` (`#{}` is one that only answers), and `hire!` one
  without a grant, both saying what to write.
- **News.** When a hired Run ends, its hirer is told between its model steps,
  with the answer and what became of the changes. A hirer with nothing else to
  do just answers. The answer is held back, the Run waits without cost, and it
  answers again on a message or when a hired Run ends. A result it has read itself, with
  `agent/result`, is not told again.
- **Live questions.** A model helper with `:clojure-eval` can call
  `(agent/ask-parent! "Which baseline should I use?")`. Its tool returns a UUID.
  Before the next model call its task waits up to 30 seconds. The coordinator
  receives the question as quoted data with `:question-id` and `:from-run`.
  Match the sender against `(agent/run-id a)`, then call
  `(agent/reply! a "Use the baseline from Monday" question-id)` with that UUID.
  A wrong, expired or repeated reply is refused. A timeout leaves an
  `:expired-question` note. The helper may ask one question at a time.
- **Progress.** `(agent/send! :parent "Checking the second sample")` and
  `(agent/send! a "Check both samples")` post a note without asking for a reply.
  A post returns the message UUID. It cannot guarantee another model step.
  A coordinator expecting questions should finish its current step and let
  the runtime wake it. Blocking on a result inside a tool keeps it from
  answering until that tool returns. A message never interrupts a tool or
  provider call. Each recipient admits up to 16 messages of at most 1024
  characters each per Run. A message confers no access to an artifact.
  Live delivery ends with the Run. Keep restartable work in a
  [room program](room-cookbook.md#keeping-a-program-alive-across-messages).
- **Its own copy.** Each hired Run works in a fork of the hirer's files.
  `:automatic` merges it at the end. `:review` keeps it: `(agent/read-file a
  "pack.py")` reads it, `room/review` shows the changes, and `room/merge!` or
  `room/discard!` decides. A hirer that answers while such forks are
  undecided is asked once to decide them, since they keep its own work from
  being merged.
- **Reviewing a mount.** After a direct child hired with `:settlement :review`
  finishes, take `(def r (room/review fork))` with the result's `:run/world`
  as `fork`. The committed diff can be empty while `:pending-repositories`
  counts uncommitted files by system outside the selected workspace. Read
  the expected files, for example `(agent/read-file a "/memories/plans/Rules.md")`.
  That requires a repository handed over with `:fork` and current permission
  to read the path. If satisfied, `(room/merge! (agent/room-id) fork (:state r))`
  binds the decision to the version inspected. A changed fork needs a fresh
  review. The two-argument form skips this check. Discard work you cannot verify.
- **Follow-ups.** `(agent/hire! team :packer {:task "Why this order?" :continue a})`
  goes on with the conversation of the ended Run `a`. While the work of `a`
  waits, it also starts from the files `a` left, so two follow-ups of one Run
  are two branches of it. Otherwise it starts from the hirer's current files.
  The handle keeps the conversation, in memory: it does not survive a restart.
- **What it may use.** A mount whose host checks access, such as a Memory, is
  closed to a hired Run unless `:access {"/memories/plans" :read}` names it.
  `:read` is read only. `:fork` also lets the Run write, in its own fork, which
  settles as its files do. Nothing is copied: both modes branch the mount when
  the Run first touches it. A hired Run hands on at most what it was handed.
  The host reads this with `dvergr.agent.run/on-behalf-of` and enforces it.

Repeating the last three steps is a search over agents: hire some, score what
they left, continue the good ones more often than the others.

### Coordinating in SCI

A pinned SCI Run can use the same family messages as an LLM Run.
The SCI program chooses its own response to a question. Here `worker` is
a live direct hire and the program expects a single question.

```clojure
(require '[dvergr.agent :as agent] '[org.replikativ.spindel.core :as sp])
(let [event @(sp/task
               (sp/await-any [(agent/message-at 0) (agent/result worker)]))]
  (when (and (:question-id event) (= (agent/run-id worker) (:from-run event)))
    (agent/reply! worker "63" (:question-id event)))
  (:run/value @(agent/result worker)))
```

A position is zero-based. Observe the next position or revisit one already
delivered, up to the inbox bound of sixteen. The returned task is passive.
A cancelled observation does not advance a shared cursor, change the question
or cancel a helper. Keep your own position, and advance it when you accept
a message. For multiple helpers, dispatch by `:from-run` and keep the original
handle for each one. Combine observations in tasks. Perform sends, replies
and hires at the SCI entrypoint outside task and spin bodies.

An SCI helper can ask with `agent/ask-parent!`. While waiting for the matching
`:reply-to`, it can handle notes or other helpers. One question stays open
until the answer or Run end, even if an individual wait times out. The SCI
deadline bounds the whole program. A model helper still uses the automatic
30-second wait and model step delivery. Neither kind can resume a live
exchange after restart.

A host can wake a model coordinator parked on its hires. Pass a per-Run
`:guidance-ready?` atom and the existing `:take-guidance!` operation to
`hire-prepared-in!`. Set the flag after committing the input. The callback
supplies the text at the next boundary. Optional `:on-wait` receives true
on parking and false on normal wake. Terminal status supersedes this
projection on cancellation or failure.

### Runs in a workspace

A Run's interpreter belongs to its world, so on its own a Run starts from an
empty session and its definitions end with it. To keep an agent's session and
stores across Runs, hire it into a workspace (`dvergr.agent.workspace`), a fork
the agent holds. Each Run there is a transaction: its world forks the
workspace with a copy of the agent's session; a completed Run moves the
workspace forward to its stores and session; a failed or cancelled one leaves
nothing; one Run at a time. [Runs in a workspace](runs.md#runs-in-a-workspace)
states the rules and the laws.

```clojure
(require '[dvergr.agent.program :as program]
         '[dvergr.agent.roster :as roster]
         '[dvergr.agent.workspace :as workspace])

(defn sci [body]
  {:kind :sci :source (str "(ns example.step)\n" body)
   :entrypoint 'example.step/main :args [] :timeout-ms 60000})

(defn team [program]
  (roster/make-agent (roster/make-roster) {:id :analyst :tools #{} :sandbox #{} :program program}))

(def ws (workspace/open! room :analyst))

;; the first Run defines a var and completes: the workspace moves forward
@(program/hire! room (team (sci "(defn main [t] (intern 'user 'total t) t)"))
                :analyst {:task 40 :workspace (:workspace/id ws)})

;; a failing Run's definition is discarded with its world
@(program/hire! room (team (sci "(defn main [t] (intern 'user 'total t) (throw (ex-info \"no\" {})))"))
                :analyst {:task 0 :workspace (:workspace/id ws)})
;; => {:run/status :failed :run/settlement-status :discarded …}

;; the next Run sees the first Run's definition, not the failed one's
(:run/value @(program/hire! room (team (sci "(defn main [t] (+ @(resolve 'user/total) t))"))
                            :analyst {:task 2 :workspace (:workspace/id ws)}))
;; => 42
```

Sandbox code hires the same way: `(agent/hire! team :analyst {:task t
:workspace :default})` uses the agent's default workspace in the Room, opening
it on the first hire.

## Scoped reflective observation

The host REPL and a nested SCI harness use the same bounded projection over
execution facts. From a hired program, `(agent/inspect)` returns the ambient Run
and its structural descendants, correlated trigger/output/activity messages,
active frontier, failures, settlement facts, and conserved balances when
installed. It cannot enumerate its parent or siblings. A trusted Room operator
uses `dvergr.agent.observation/snapshot` with a nil scope to inspect the whole
Room, or supplies a Run UUID to inspect exactly that subtree.

```clojure
(let [child (agent/hire! team :analyst {:task :renewal-risk})
      _     @(agent/result child)
      view  (agent/inspect)]
  {:actors   (mapv :run/actor (:observation/runs view))
   :frontier (:observation/frontier view)
   :failures (:observation/failures view)})
```

The snapshot is a read model, not a second trace or mutable harness object.
Durable Runs, Room messages, semantic activities, and Kontor receipts remain
authoritative. Tool names and compact content previews are included; raw tool
inputs are intentionally omitted. Per-message detail, total preview content,
and live resource balances are independently capped because the value may enter
an LLM context. A later reactive observer should fold the same facts into a
Spindel signal rather than introduce another event family.

SCI inspection also emits a correlated semantic observation receipt and returns
its UUID. The durable activity is the audit projection; a bounded, single-use
process-local issuance record supplies verifier authority, so writable Room data
cannot forge proof that the trusted closure ran. This lets a live evaluator
distinguish an actual inspection from generated code that merely mentions the
API. A future cross-process verifier should replace the live issuance record
with a governed signed receipt. The host snapshot remains a pure Room-operator
query.

## Evaluation ladder

An evaluation environment is an immutable `EnvironmentDef`, separate from any
attempt to execute it:

```clojure
(agent/environment
 {:id :programming/review-v1
  :task {:artifact "candidate.edn"}
  :verifier {:id :checks/review-v1 :version 1
             :basis "git:<verifier-commit>"}
  :limits {:timeout-ms 120000 :max-model-steps 8}
  :world {:isolation :ctx :settlement :review}})
```

The value has a Hasch-derived `:environment/content-id`; map ordering does not
affect it, while changing the task, verifier reference, limits, or world policy
does. A verifier is deliberately a versioned reference rather than an embedded
function: untrusted SCI can author and fork definitions, but only the trusted
runner resolves exact verifier and world-setup references and computes reward.
The benchmark interpreter derives its timeout, restrictive
model-step and dollar limits, settlement policy, and resource grants from that
validated definition. It rejects unsupported policy keys instead of silently
certifying a different scenario. A world `:setup` is an exact portable
reference resolved to a process-local trusted `WorldSetup`; the preparer runs
as supervised, cancellable host work against the already-forked candidate world
after durable Run admission and its private causal trigger, but before resource
allocation or model work. Setup failure/cancellation is audited on the Run but
never scored as a candidate Attempt. Setup evidence is portable and visible
only to the trusted observer. Missing or mismatched setup capabilities fail
during experiment preflight. Each attempt still receives a fresh Run ID, so
content identity never collapses distinct executions. The current REPL
benchmark reports retain both the exact definition and its compact reference.

### Checks as data

A room can write its own benchmark without host code: an environment may carry
`:expect`, a check written as data, scored by the trusted `:checks/expect`
verifier (`dvergr.agent.checks`, registered by default in
`dvergr.agent.evaluators`). The check applies to the candidate Run's value
(`:run/value`):

```clojure
(agent/environment
 {:id :route/contract
  :task {:draft "Please check the contract terms."}
  :verifier {:id :checks/expect :version 1}
  :expect {:all [{:keys {:route {:equals :second}}}
                 {:not {:keys {:reason {:matches "(?s).*unsure.*"}}}}]}
  :world {:isolation :ctx :settlement :discard}})
```

| Check | Holds when the value |
|---|---|
| `{:equals v}` | is `v` (`=`) |
| `{:in #{v …}}` | is one of them (a set or a vector) |
| `{:matches "regex"}` | is a string the Java regex matches whole (`(?s).*word.*` finds a word anywhere) |
| `{:keys {k check …}}` | is a map whose value at each `k` passes its check |
| `{:all [check …]}` / `{:any [check …]}` | passes every / at least one check |
| `{:not check}` | fails the check |

Reward is 1.0 when the Run completed and the whole check holds, else 0.0. The
Attempt's `:checks` name every clause by its path (`:expect` for the whole,
`:expect/all.0.keys.route.equals`, `:completed?`), so a report says which part
failed. `agent/environment` refuses a malformed check (an unknown operator, a
regex that does not compile or is longer than 512 characters, more than 256
clauses, nesting deeper than 16), `:checks/expect` without `:expect`, and `:expect` with
any other verifier, before any Run. Matching reads at most 10,000 characters
and is bounded in steps: a pattern that backtracks without end fails its
clause. The check is part of the environment's content id. Only `:task`
reaches the candidate, whatever its program kind (`:echo`, `:scripted`,
`:sci`, `:llm`); the check stays with the trusted verifier.

Trusted preparation also receives a process-local `:register-cleanup!`
capability. Every acquired database, browser, process, session, or other live
lease must register its release immediately. The Run supervisor unwinds all
registrations in reverse acquisition order after candidate work quiesces and
before world settlement; one failing release does not skip the remaining
releases. A cleanup callback must complete—or internally await—the physical
release before it returns; launching detached asynchronous cleanup does not
extend the supervisor's quiescence fence. This is the common affine lifecycle
for later resource arenas, not a second world/fork mechanism. The registrar and
live resources are never part of portable EnvironmentDefs, SCI bindings, or
mergeable world state.

Every opt-in REPL attempt returns a content-addressed `:attempt-receipt`. It binds the
unique root Run to the exact EnvironmentDef, provider/model, exact assembled
system-prompt ID, per-resource usage, timing, trusted checks/reward, Run/tool
trace, and Kontor receipts when present. SCI does not receive the receipt
constructor or verifier registry, so an evaluated agent can propose an
environment but cannot certify its own reward.

When the Room has a store, trusted certification persists an immutable Attempt
before the world can become reviewable or be discarded. The typed Datahike row
indexes Run, environment, verifier, provider/model, status, timing, reward,
checks, prompt/program/interpreter provenance, the inputs id, and evidence
references. The inputs id (`:attempt/inputs-id`, from the receipt's metrics) is
the content id of what the Run resolved when it started (`program/run-inputs`):
for an LLM Run the assembled system prompt's id, the tools offered and the
resolved model; for a protocol Run its ref, the resolved model and what the
protocol declares with `make-protocol`'s `:inputs`; none for a deterministic
program. An experiment resume keeps a cell only while it matches. The exact
EnvironmentDef, AgentDef, receipt, and portable evidence live together as an
immutable blob in the room's own Datahike store (`artifact/datahike-store`),
tracked by its GC; the row holds the content reference rather than an opaque
EDN/JSON column. Older string references are still read from the legacy global
blob CAS. SCI can query this projection but its Datahike surface
rejects writes or retractions in the `:attempt/*` and `:attempt.check/*`
namespaces. A Hasch identity detects content mutation; it does not authenticate
an external writer, so cross-process imports require a trusted manifest or
signature before their rewards are admitted.

The host function `dvergr.agent.evaluation/evaluate` starts a Spindel task.
It admits a Run in an isolated world, waits for physical quiescence,
then invokes a version-matched host `Evaluator` to produce portable evidence,
checks, reward, and the receipt. Successful evaluation worlds may be retained
for review or discarded, but first settle as `:deferred`; ordinary merge and
adoption/discard reject that same world until trusted scoring atomically claims
release or trusted cleanup. Observer and verifier callbacks run on an external
worker rather than Spindel's drain path. Cancellation and certification race at
the settlement claim: a cancelled evaluation can never later make its world
landable, even if an uncooperative callback returns late. Certification failure
discards the uncertified world while preserving the Run ID in the structured
error. The evaluator capability contains functions and therefore remains
process-local and absent from SCI; SCI can author the portable EnvironmentDef
it names.

An Episode is a pure export/read projection, not another durable lifecycle:

```text
Episode = immutable certified Attempt
        + current durable Run settlement
        + referenced Runs/messages/activity/resource facts
```

Review may later merge or discard the Run world. That changes the joined Run
projection while the historical AttemptReceipt stays content-identical.
Dataset acceptance, train/eval splits, particles, and proposal status are
separate projections; none mutate certification.

A `DatasetDef` groups exact EnvironmentDefs. An `ExperimentDef` binds that
dataset to the complete Hasch identity of every candidate AgentDef and a
repetition count. In the host REPL, given a room, roster, three discard-only
environments and a verifier map, use the JVM constructors.

```clojure
(require '[dvergr.agent.experiment :as experiment]
         '[dvergr.agent.roster :as roster]
         '[org.replikativ.spindel.core :as sp])

(let [dataset (experiment/make-dataset
               {:id :programming/core-v1
                :environments [review-env race-env resource-env]})
      definition (experiment/make-experiment
                  {:id :models/paired-v1
                   :dataset dataset
                   :candidates [(roster/agent team :codex)
                                (roster/agent team :claude)]
                   :repetitions 5})]
  (sp/value (experiment/run room team definition evaluator-map
                            {:parallelism 2 :max-attempts 100})))
```

The host supplies the evaluator map. For asynchronous use, keep the task
returned by `experiment/run`. Cancelling that task cancels its child cells.
Use `org.replikativ.spindel.core/on-joined` to observe physical completion
before releasing resources that those cells use.

SCI programs can construct datasets and experiments and
[request a child experiment](benchmarks.md#experiments-inside-agent-programs).
The host must supply the verifier and authorize execution. An agent cannot
install its own verifier or certify itself. Before any
Run is admitted, execution rejects a changed candidate definition or a missing
exact Evaluator. Host policy caps the attempt matrix and parallelism. The experiment
admits evaluation tasks as capacity becomes available.
Batch execution accepts only `:discard` environments so a late
failure cannot orphan earlier reviewable worlds without a recoverable partial
experiment identity.
The result contains every certified Attempt plus a content-addressed Scorecard
with one entry per candidate/environment/repetition cell and deterministic
per-candidate aggregates. Scorecards are immutable projections, not a mutable
leaderboard or scheduler. When the Room has a store, completion durably writes
the exact Scorecard only after all referenced Attempts are certified. The
Datahike projection joins those same-Room Attempts and indexes experiment,
dataset, and candidate identities; its mandatory writer predicate rejects raw
creation or later mutation. Host code can use `experiment/scorecard` and
`experiment/scorecards` to reconstruct exact comparisons without replaying
model work. A failed partial batch still leaves its individual Attempts but no
misleading complete Scorecard.

Attempts and Scorecards are certified control-plane facts, not candidate-world
state. They are written through the trusted Room store after effects settle and
are never admitted merely because a Datahike branch was merged. Fork/proposal
settlement may carry the work that an Attempt evaluated, while certification is
re-established through its one-use host writer capability in the authoritative
Room. Every Scorecard identity consequently has one Room owner.

Pure policy can rank/select the scorecards. Existing room-fork
merge/discard/adoption remains the only settlement authority. SMC, MCTS,
Anglican-style inference, and Raster training can consume the same Attempts
without changing Run, Room, or world semantics.

For training, an accepted episode is a projection across the exact
EnvironmentDef, AgentDef/interpreter identity, Run/tool trajectory, conserved
resources, checks/reward, and world/memory basis. Raster can consume that
projection, while a `pretrained-rstr` git-like memory is simply another forked
system in the episode world. Neither training nor a particular inference
algorithm changes the execution algebra.

Dollar/token, elapsed-time, and conserved resource limits are the ordinary
governors. `:max-model-steps` remains only a high emergency fuse for a provider
loop that keeps returning tool continuations; it is not the conversational or
FRP unit of progress.

The API and the instructions that teach it are evaluated together at three
levels:

1. Deterministic law/contract tests exercise fork ownership, parallel join,
   race cancellation, admission, drain, authority, and durability without a
   provider.
2. Stub-model interpreter tests exercise prompt/context assembly, exact tool
   schemas, model-step continuation, activity correlation, budgets, and cleanup.
3. Opt-in model environments give the same room-REPL tasks to Codex, Claude
   Code, API models, and local models. A trusted host verifier scores the exact
   result plus durable Room/Run facts; model prose is never the reward source.
   Reports retain individual checks, binary reward, generated SCI, leaked
   Runs/resources, model steps, token/cost usage, wall time, task version,
   model, typed allowlisted tool diagnostics, and a stable ID of the exact assembled system
   prompt. Exact trusted world setup and durable receipt persistence now guard
   the attempt; trusted-writer authorization and settlement against a retained
   benchmark world remain follow-ups.

The initial model-facing task set should include pure roster specialization,
parallel research/review and reduction, race-with-loser-cancellation, explicit
structural child Runs, delegation-ceiling recognition, and creation of a nested
durable Room. Provider-free attention tests cover capability negotiation,
queue/observe/restart, run-local cancellation, and reactive boundaries;
`latest`/`serial`/`busy`/`parallel` work admission covers computation overlap as
a separate FRP layer.
Passing only one model is not sufficient evidence that the programming surface
is clear. The broader business and machine-work portfolio, simulation ladder,
and related Hermes reliability findings are tracked in
[`benchmarks/doc/discovery.md`](../benchmarks/doc/discovery.md).

The first opt-in environments live in `dvergr.agent.program-bench` on the
`:dev` classpath. They run through the production prompt, provider, tool, SCI,
Spindel, and Run paths while retaining every generated `clojure_eval` call in
their reports:

```clojure
(require '[dvergr.agent.program-bench :as bench])
(bench/run-v1! :codex-subscription "codex-subscription-sol")
(bench/run-race-v1! :claude-code "claude-code-sonnet")
(bench/run-resource-v1! :codex-subscription "codex-subscription-sol")
(bench/run-self-programming-v1! :codex-subscription "codex-subscription-sol")
(bench/run-renewal-risk-v1! :codex-subscription "codex-subscription-sol")

;; The generic entry point makes the task/version explicit.
(bench/run-environment! :programming/race-v1
                        :codex-subscription "codex-subscription-sol")

;; Generic, repeated full-factorial comparison. The prompt is exact AgentDef
;; content, so prompt policy can vary without changing the environment/verifier.
(bench/run-paired-experiment!
 {:environment-ids [:programming/join-v1]
  :candidates
  [{:id :codex-safe
    :provider :codex-subscription
    :model "codex-subscription-sol"
    :prompt bench/effect-safe-repl-prompt-v1}
   {:id :claude-safe
    :provider :claude-code
    :model "claude-code-sonnet"
    :prompt bench/effect-safe-repl-prompt-v1}]
  :repetitions 3
  :parallelism 2
  :max-attempts 20})
```

It is an explicit REPL benchmark rather than a CI test because it is
nondeterministic, needs local subscription authentication, and consumes model
resources. Its language and lifecycle contracts are duplicated as
provider-free deterministic tests. The renewal-risk environment is the first
simulated business workflow: a model must construct sales/support specialists,
join their evidence, and use scoped reflection while a private sibling Run
exists in the control Room. Withheld Run and durable inspection-receipt UUIDs
must be copied from the projection, so returning the right static business facts
without actually inspecting cannot pass. The trusted verifier also checks the
durable execution topology. In the 2026-08-28 probe, Codex Sol and Claude
Code Sonnet each discovered the API, created and joined two child Runs, and
returned the expected value with two `clojure_eval` calls. Earlier attempts
exposed two real harness defects: the native interpreter omitted the shared
sandbox prelude, and Claude Code's own native tools shadowed Dvergr's supplied
tool protocol. The first race probe exposed a missing `:delay-ms` contract in
progressive help and a deeper cancellation bug: a cancelled nested graph could
also cancel/reap its own durable settlement Spin. Settlement now runs as a
detached process-local watcher after executor and native-supervisor quiescence,
and the exact SCI program is covered provider-free.

On 2026-08-28, after that correction, Codex Sol solved
`:programming/race-v1` in three model exchanges and Claude Code in five. Every
verifier check passed: exact `:fast` result, completed winner, durably cancelled
loser, structural parentage, completed root, and zero active Runs.

The resource-delegation environment adds a Datahike/Kontor control plane. The
root Run receives a conserved vector, splits it between two specialists from
SCI, and awaits both results. Its trusted verifier checks the canonical
Kontor allocation and return receipts for every wallet edge, durable child
parentage and settlement, empty terminal Run wallets, the restored Room balance,
and global quiescence. In the 2026-08-30 Codex Sol probe it passed all checks in
three model exchanges. This evaluates affine delegation and return; the probe
predates model-spend debiting (#196, 2026-09-27) and does not exercise it.

The self-programming environment asks the root model to construct two cheap
simulated particles plus an independent verifier specification, join all three
through Spindel, and interpret the verifier data as a pure check. Trusted host
code scores the exact answer, structural parentage, child completion and
settlement, durable causal observation of every child result, durable root
completion, and global quiescence. This deliberately
uses stubbed child effects: it tests whether a model can author recursive
orchestration before paid recursive LLM delegation is enabled. In the
2026-08-30 Codex Sol probe, the model discovered the programming API through
the REPL, authored and executed the three-specialist program, and passed every
check in six model exchanges and 31.823 seconds. The durable root's causal
inputs exactly matched the three child Runs.

This is only the seed of a training environment, not yet a reinforcement
learning system. The intended general contract is: initialize a forked Room and
resource authority; run an AgentDef/workflow; verify durable effects and
artifacts with trusted code; settle a reward/resource vector; retain the trace
for replay, comparison, or learning. A durable environment definition should
eventually reference versioned verifier code stored with the room repository,
while Kontor receipts supply resource-aware objectives and constraints.

An explicit `:parent-run` on `hire!` records structural spawning. Causal
succession remains derivable through the new Run's trigger message and that
message's `:run-id`; it is not mislabelled as parenthood.

## Selection and specialization

AgentDefs are ordinary data, so roles and policies can be generated, selected,
revised, stored, reviewed, and passed into reusable workflow functions:

```clojure
(agent/select team {:skill :research})
(agent/select team {:skills #{:legal :research}})

(let [v1  (agent/lookup team :analyst)
      ref (agent/ref v1)
      v2  (agent/revise-agent team :analyst
                              {:prompt "Challenge the strongest contrary case"})]
  ;; A stale reference fails instead of silently running revised behavior.
  (agent/lookup v2 ref))
```

Portable data is enforced at construction. Functions, JVM atoms, provider
clients, connections, streams, and other live handles cannot be embedded in an
AgentDef or Roster.

## State and fork semantics

A Roster is a value, not a hidden registry. Thread it through functions or carry
it as a Spin result. Forked computations can therefore use different derived
rosters without synchronization or leakage.

The evaluation path follows the same placement rule end to end:

| State | Representation |
|---|---|
| workflow dependency, awaiting, cancellation | tasks, computations and their continuations in the Room's world |
| changing beliefs, populations, queues, or search policy | Spindel signals and world state in that world |
| Room, Run, message, ledger, and certified Attempt facts | the Datahike Yggdrasil system registered in that world |
| files and other world substrates | their registered Yggdrasil systems |
| Roster, AgentDef, EnvironmentDef, evidence, receipt | immutable values flowing through Spins |
| provider stream, native worker, verifier function, live Run/Fork handle | process-local capability, never semantic or portable state |

The task returned by `evaluate` starts immediately. It hires
an ordinary Run in a Yggdrasil-forked world, awaits that Run through Spindel,
and returns values. Certification writes one immutable Attempt into the
branch-correct Room store while the affine world-settlement gate is held.
`episode/export` is only a read projection joining that Attempt to current Run
facts; it introduces no lifecycle, clock, mutable cell, or settlement authority.

Probabilistic programs (foerster's inference, run on Spindel worlds) run in
fresh worlds by default (`:world-policy :fresh`). A fresh world has no room
state: a model there that calls a sandbox capability fails instead of acting on
the room. A model can pass `{:world-policy :fork}` to inherit
Spindel world state. In the pinned engine a savepoint branch has no writable
Geschichte workspace. To try candidate edits, return choices from inference
and run each edit in a discardable Dvergr Run with a managed workspace.
See [nested repair experiments](trajectory-semantics.md#trying-edits-inside-another-agents-experiment).
Before a result crosses into SCI, Dvergr removes the
execution contexts and exposes only portable results, weights, statistics, and
world descriptors. `infer/predict` likewise receives values rather than native
contexts. For example:

A model is a function of no arguments returning a task (each particle calls it
in its own world; `sample`/`observe` need a task body):

```clojure
(task
  (let [posterior (await (infer/smc-infer scenario-model 64 {:world-policy :fork}))]
    {:values  (infer/values posterior)
     :weights (infer/log-weights posterior)
     :ess     (infer/ess posterior)
     :worlds  (infer/worlds posterior)}))
```

An AgentDef with `:sandbox #{:foerster/inference}` also gets foerster's sandbox
namespaces (`infer/run`, background jobs with `infer/start`, `model/` blocks,
`opt/`, `diag/`, `lp/`; see `dvergr.sandbox.extensions`). A room agent names
them the same way: `:sandbox` in its daemon config (`:agents`), or the
`llm-agent` option; its working context in every room it joins, and in forks
of those rooms, has them. Inference
does not introduce an `AgentParticle` entity and does not turn every sample into
a Run. A Run remains the durable identity of an application-level computation;
particles are its internal execution placements unless the program explicitly
launches separately audited evaluations.

Particle-independent Metropolis-Hastings and particle Gibbs are not exposed in
SCI yet. Their repeated-sweep ownership and settlement contract must be made
canonical before they become part of this surface.

The current canonical fork covers Spindel execution state and every registered
Yggdrasil system. It does not yet fork mutable cells allocated inside SCI: a
captured SCI atom or Var is shared by model invocations. Treat SCI closures as
pure apart from the fork-aware operations above. Full interpreter-state
isolation depends on the forkable SCI runtime work and will strengthen this
contract without changing the portable posterior shape.

Small JVM atoms used inside a native-worker supervisor or verifier hand-off are
short-lived synchronization primitives for non-forkable capabilities. They may
decide which already-durable transition wins, but their contents are not the
workflow's recoverable meaning. If a value must survive a continuation, affect
branch semantics, or be available after restart, it belongs in Spindel state or
one of the registered Yggdrasil systems instead.

If a workflow needs changing state, allocate it through Spindel's fork-aware
state vocabulary (signals or reactive atoms) in the relevant execution context.
Do not place semantic workflow state in a JVM atom, dynamic singleton, or
process-global registry. SCI vars, atoms, bindings, and continuations now fork
with the interpreter world, so top-level definitions are valid transient
branch-local program state. They are deliberately discarded rather than merged;
a Run in a workspace hands them on whole, as its workspace's next session
([Runs in a workspace](#runs-in-a-workspace)). Durable or reviewable meaning
still belongs in Room substrates and Run/effect records.

A RunHandle is intentionally not durable state and should not be stored inside
an AgentDef. Its awaitable result belongs to the Room's Spindel world;
provider streams and cancellation capabilities remain process-local. The
completion value and admission fence are allocated in the Room's Spindel
world, so those runtime values follow copy-on-write fork semantics. The live
Run registry is likewise an explicitly process-local control plane, not
workflow state: moving only one token into a forkable cell would not make native
handles serializable or restorable. Durable meaning belongs to the Room's
messages, Run projection, artifacts, and later
effect receipts. Rehydrate those facts and construct fresh live handles rather
than serializing a native handle.

A live handle is confined to the Spindel world (fork) that created it.
Using it from a child or sibling fork fails explicitly: observe the durable Run
facts there, or start a branch-local Run. A future cross-context result bridge
must copy values deliberately rather than sharing continuations across forks.

## Current boundary and next interpreters

The deterministic interpreter proves the bounded programming contract without an LLM:
parallel composition, targeted cancellation, exact trigger/output correlation,
and room-scoped execution all run through the same SCI surface an agent uses.

The native `:llm` interpreter now lifts Dvergr's existing single-exchange core rather
than wrapping another harness. It preserves:

- Dvergr-owned ChatContext assembly and compaction;
- the room-bound SCI sandbox and forked Geschichte/Datahike workspace;
- authoritative tool allowlists and approval boundaries;
- native API, Codex subscription, Claude Code subscription, and local providers;
- Run-correlated activity/output and resource accounting;
- blocking provider I/O off the Spindel drain thread;
- delegation attenuation before child execution.

`:roster/scope` is still portable policy data, not an enforced resource grant.
The native interpreter enforces its concrete tool allowlist, model-step bound, and
ChatContext spending ceiling, but does not pretend those are an affine resource
split. The opt-in native dispatch allowance above makes one resource coordinate
executable at the gateway; token/cost reservation and reconciliation are still
required before scopes can delegate paid model work to child Runs.


## Fixed host experiment invocations

A host may add `:invocations {ref handler}` to its existing
`:experiment-capabilities` scope. A reference is closed portable data:
`{:invocation/id :host/benchmark :invocation/version 1 :invocation/basis ...}`.
The non-nil basis follows the ordinary portable AgentDef data convention.
Handlers never enter SCI, Run inputs or `agent/offered`; only exact references
do. Offers follow the existing child authority and have no global fallback.
Changing a handler's admitted semantics requires a new reference/basis.

An offer may explicitly include `:invocation/public-feedback`:

```clojure
{:version 1
 :verifier {:verifier/id :host/check :verifier/version 1 :verifier/basis ...}
 :checks {:label-correct? "Agreement with the reference label."}}
```

This HOST declaration authorizes a fixed post-evaluation projection, not access
to the verifier. It is part of the invocation identity; a changed disclosure
cannot observe an earlier offer's results. No declaration means no criteria.
Declare public meanings explicitly rather than deriving them from private
checker output, calibration or gold. Descriptions state the admitted rubric,
not independently verified correctness. At most 16 criteria and 4096 encoded
declaration bytes are allowed; individual descriptions are at most 512 characters.

`await_child` returns only declared boolean checks of the exact certified
Attempts, after binding their identities, candidate, environment, repetition,
experiment and verifier to the returned Scorecard. An absent criterion is listed
under `:feedback :unavailable-checks`, never turned into `false`. Certified
`:attempt/status` and current `:run/status` / `:run/settlement-status` are separate
facts. Unknown status values project to `:unavailable`. No evidence, answers,
trace, metrics or error text is disclosed through this feedback projection.

Descriptions and a content identity of the verifier appear once under
`:public-feedback`; its raw verifier basis is not copied into that envelope.
Invocation references themselves remain public portable data. Feedback pages contain up to
eight entries and fit within 24000 encoded bytes. Follow `:next-offset` to read
remaining entries of the same saved result; paging does not start another
experiment. Offers without feedback retain the aggregate projection and up to
32 entries per page.

`(agent/invoke-experiment! ref roster opts)` dispatches that exact offer with
the current host-issued control room, caller world and ambient Run authority.
The trusted handler must validate a closed options schema, enforce its fixed
dataset/evaluator/setup, apply candidate restrictions, and use native child
ownership before starting work. The generic bridge does not interpret `opts`
as authority. Fixed benchmark handlers must not expose their verifier/setup
capabilities through arbitrary agent-built EnvironmentDefs.

The HOST-only extra arity of `subexperiment/start!` accepts
`{:world-parent clean-fixture-room}` separately from the caller world. This
selects candidate ancestry without moving Run records or grants out of the
control room; the result task still belongs to the caller world. Ordinary SCI
`run-experiment!` cannot select this argument. The host retains the exact
fixture and any physical checker capacity until descendant cleanup joins;
deleting author files alone does not hide their Git history. Neither API
mints money or provider admissions.


That HOST arity also accepts optional `:admit! (fn [job-id] ...)` and
`:settled! (fn [status value] ...)` physical-owner hooks. Admission runs before
resource allocation or experiment work. Settlement runs only after native
physical cleanup and resource return, before result delivery and the parent's
owned-child acknowledgement. A failed settlement hook leaves the native Job
held for explicit recovery; it must not release a permit or publish success
prematurely. Hooks must be idempotent across acknowledged recovery stages.
A fixed host can thus bound concurrent checker work without observing an
otherwise ignored result task or inventing a second lifetime mechanism.
