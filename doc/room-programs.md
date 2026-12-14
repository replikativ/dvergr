# Programmable rooms

**Proposed extension to [the accepted v2 contract](spec-v2.md).** V2 governs deployed
behavior. RP1–RP6 define requirements for adopting this extension. The example
bindings live in Simmis. Dvergr supplies the opt-in program runner, effect and delivery adapters.
Existing rooms keep the v2 executor, message path and ledger.

A room program decides what to do over time. It can be a Clojure task serving
a stream, a network of reactive computations, or both. A speaker is optional.
A coordinator, including one written by an agent, is ordinary room code.
Its host decides which consequences can occur.

### Which code do I write?

| Role | Responsibility | Example |
|---|---|---|
| Room author | Write a Spindel task over events, sample signals, ask for named effects and expose checkpoints. | The loop below. |
| Supervisor | Select the program and interpretation, grant a payer, intervene at checkpoints and decide when to replace a worker. | The same source under a stub, replay or a Foerster session. |
| Dvergr | Check grants and own effect execution, cancellation, physical joins and the lifecycle of an optional serial stream. | [Effects](../src/dvergr/room/effect.clj) and [delivery](../src/dvergr/room/delivery.clj). |
| Application | Admit domain commands, store and interpret evidence, authorize decisions and project views. | Simmis checks that a reviewer is acting on the correct proposal. |

Spindel supplies time, suspension, task ownership and forkable worlds. The
program can use arbitrary control flow within its interpreter. Serial
delivery is a host choice for durable inboxes. A coordinator can instead
run a whole team or an inference session in one task. A checkpoint gives
a supervisor an opportunity to intervene, never authority to spend.

## RP1. Compose time and work

Here is a small program using the experimental bindings. Each iteration
suspends for the next event, samples the latest preference and publishes an
interception point. A supervisor can intervene without adding an inference
loop to the room. A host running it must supply the named operations.

~~~clojure
(require '[org.replikativ.spindel.core :as sp] '[room :as room])

(def model (sp/spin (latest (sp/track preference))))

(sp/task
  (loop [cursor inbox]
    (when-let [[event tail] (sp/await cursor)]
      (let [plan (room/checkpoint :desk/plan (:id event)
                                  {:request event :model (sp/await model)})
            evidence (room/perform :assess plan)]
        (room/perform :emit [(:id event) evidence])
        (recur tail)))))
~~~

The host binds `inbox` to a stream position, `preference` to a signal and
`latest` to the interval reader. The checkpoint returns its payload unchanged
without intervention. An intervention returns a candidate value subject to the
same checks as any other input. A site that repeats within a trace needs a
stable occurrence address, for example a nested path, event ID, site and
iteration. Replaying the same occurrence must reproduce its address.

| Need | Use | Observable rule |
|---|---|---|
| Changes that must be handled | Admitted messages and stream positions | Subscribe at a cursor. Deduplicate overlapping delivery by envelope. Retain owed replies independently of subscriptions. |
| Current facts and preferences | Signals, pure derived computations, host observation | Views may coalesce. Reading or rebuilding a view cannot start an effect or acknowledge work. |
| Ordered work and coordination | Owned tasks, await, structured children, deadlines | Suspend explicitly. A timer fires through ordinary admission. Cancellation requires join before release. |
| Another agent or nested room | A resident address, representative, or bounded hire | Ask through granted interfaces. Validate exported fields, references and visibility at each boundary. |
| Consequences and intervention | Named effects and addressed checkpoints | The host interprets a request under current authority. Inference and review are optional interpretations. |

V2 O1, M10–M11, K1–K6, H1–H7 and S1–S4 apply. Data declarations may
configure topology, periods, routing and approved code. They do not constrain
all programs to a fixed set of callbacks. An individual room's local time,
the ordered durable inbox and an inference round are distinct. Preserve
source tick and causal identity when coupling rooms on different clocks.

### Running reviewed source

The [program runner](../src/dvergr/room/program.clj) exposes three entry
points. Choose by lifetime. All take the same captured `:source` string and
optional initial `:preference`. No source lookup or payer is implicit.

| Host call | Ownership |
|---|---|
| `(program/execute! opts inputs)` | Feed a finite sequence and close the inbox. Return the task result. The runner revokes and joins on every exit. The optional `:timeout-ms` limits result waiting only. |
| `(program/open! opts)` | Start a dedicated world and return `:world`, `:events`, `:preference` and `:task`. Transfer it to serial delivery or call `effect/close!` on its world in `finally`. |
| `(program/prepare world opts)` | The caller keeps its world, installs its own grants and invokes the returned `:start` under the desired dynamic bindings. The returned stream and signal support preloading and inference. |

For instance, run the RP1 source above with a local interpretation. The host
collects each publication while the program samples a signal and awaits work.

~~~clojure
(require '[dvergr.room.program :as program])

(defn simulate [source inputs]
  (let [out (atom [])]
    (program/execute!
      {:source source :preference :stub
       :grant {:room :desk :actor :worker
               :operations {:assess {:invoke (fn [plan] (select-keys plan [:model]))}
                            :emit {:invoke (fn [entry] (swap! out conj entry) nil)}}}}
      inputs)
    @out))
~~~

Both dedicated paths install the explicit `:grant` before evaluation. The
optional trusted `:effects` map replaces the SCI effect symbols, for example
to interpret a suggestion using a Foerster proposal. It does not populate
the operation table. Only run reviewed source and trusted interpreters here.
This API does not provide isolation for arbitrary agent submissions.
The [runner tests](../test/dvergr/room/program_test.clj) cover addressed
intervention, isolation and startup cleanup.

### What owns a speaking turn?

A room names a shared history and its participants. A world executes
computations. A fork can copy the latter while the supervisor still has
to decide which history, installations and authority to give the child.
An address selects a participant. Its installed program can change without
changing that address. A [Run](runs.md) owns one admitted execution and
can span many provider calls. An effect requests one consequence. The
payer and the request's caller can differ. A checkpoint makes a decision
observable. Recovering that decision requires retained evidence.

The [executable speaker example](../resources/dvergr/room/examples/speaker.sci)
waits for the listener to open each decision by sending the current
trigger ID. Each event represents a new opportunity to act on the same
message. The program samples a signal and publishes a checkpoint at
`[message-id step]`. The host admits the step at most once. The program
can pause or ask to continue. It never receives the chat context,
provider, tools, wallet or reply obligation.

| Layer | Responsibility |
|---|---|
| [Exchange](../src/dvergr/chat/agent.clj) | Format context, compact when enabled, call the model, record usage, pair tools with results and classify the outcome. |
| [Shared outcome](../src/dvergr/chat/outcome.clj) | Both `:continue` and `:budget-exhausted` require a new admission decision. A controlled stop ends the loop. |
| [Listening participant](../src/dvergr/discourse/llm.clj) | Arbitrate steering and running calls. Carry the reply obligation through durable posting or withholding. A waiting Run can still have a reply. |
| [Bounded hire](../src/dvergr/agent/program.clj) | Check the step limit and spend scope, capture resumable gaps and settle the hired world before returning its result. |

Both drivers use [disposition](../src/dvergr/chat/outcome.clj) after each
exchange. It has no authority to dispatch or settle a Run.

| Exchange result | Host action |
|---|---|
| `:continue` or `:budget-exhausted` | Recheck admission. A summary can consume budget without a candidate call. |
| `:complete` | Evaluate the result. A bounded hire may request a missing output once, subject to admission. |
| `:cancelled` | End the execution without publishing an answer. |
| Exact controlled stop | Fail with the recorded reason and diagnostic. |
| `:error`, transport failure or unknown result | Fail without publishing earlier text as an answer. A hire distinguishes an accounted model verdict from uncertain usage. |

A budget wait or attention suspension can carry a reply. An explicit
speaker pause withholds intermediate text even if a late summary changes
the waiting reason to budget exhaustion. The listening participant owns
publication. A bounded hire returns its value to the caller and records
continuation checkpoints between steps.

### Communicating on the room bus

Use [communication/join!](../src/dvergr/room/communication.clj) to join a
reviewed SCI program as a participant. The [coordinator example](../resources/dvergr/room/examples/coordinator.sci)
accepts an assignment, sends it to a reviewer and reports the result to
the host. The host may be another agent. With a running room and host
participant, the following installs the two other participants.

```clojure
(require '[clojure.java.io :as io]
         '[dvergr.discourse :as d]
         '[dvergr.room.communication :as comm])

(d/join room (d/echo :reviewer))
(comm/join! room {:id :coordinator
                  :receive-from #{:host :reviewer}
                  :routes {:reviewer :reviewer :host :host}
                  :source (slurp (io/resource "dvergr/room/examples/coordinator.sci"))})
(d/post! room (d/message :host :coordinator "Check the draft"))
```

The ordinary bus owns order, direct and broadcast delivery, subscriptions
and history. The joined participant stays alive until `d/leave` or room
close. By default each accepted message runs a fresh task with a one-event `inbox`.
Transient SCI bindings end with that task. Return `{:reply text}` for the
native threaded reply or nil for silence. A send returns the posted UUID,
so explicitly return nil when a send is the last action. A local send
keeps the incoming thread. The program receives scalar envelope fields
only. It cannot set the sender, reply parent, provenance or Run identity.

A host route such as `{:review {:room child :to :reviewer}}` lets SCI
call `(room/send :review text)`. The host fixes the target room instance
and recipient. The existing `:room/post` authority check, both rooms'
effect handlers and the program world's handlers still apply. A crossing
starts a new thread in the destination. A return message requires its own
route and authority, for example membership in the parent. No grant is
cloned into a fork. See the [round-trip tests](../test/dvergr/room/communication_test.clj).

`:receive-from` filters the sender field of an already admitted message.
The host remains responsible for authenticating external inputs. A send
can cause work in another participant under that participant's own
admission policy. Sending grants no model steps. A committed send survives
a later failure of the source task. Crash-safe retry of the whole handler
still requires a durable obligation and reconciliation of prior sends.

### Keeping a program alive across messages

A parent can host a [resident](../src/dvergr/room/resident.clj) at a normal
room address. In this example the host and two reviewers already belong to
the room. The supervisor retains the returned handle.

~~~clojure
(require '[dvergr.room.resident :as resident])

(def lead
  (comm/join! room
    {:id :coordinator :continuous? true :initial {} :revision :v1
     :receive-from #{:host :first :second}
     :routes {:host :host :first :first :second :second}
     :preference :first
     :source (slurp (io/resource "dvergr/room/examples/resident.sci"))}))

(def r (:resident lead))
(d/post! room (d/message :host :coordinator "Check draft A"))
;; After observing the first assignment
(resident/prefer! r :second)
(d/post! room (d/message :host :coordinator "Check draft B"))
(resident/observe r)
;; When the parent is finished
(d/leave room :coordinator (:participant/incarnation lead))
~~~

The [whole SCI loop](../resources/dvergr/room/examples/resident.sci) samples
a signal for each assignment. It saves the UUID returned by each
`room/send` with the selected reviewer. A reply must name that UUID as
its parent and come from that reviewer. B can finish before A, even if
both assignments share a thread. A preference change leaves A with its
original reviewer. Sending and processing are asynchronous. Wait for a
committed assignment before switching if the distinction matters.

A resident receives `initial`, `inbox`, `preference` and `latest`. Its
ordinary Spindel loop calls `(room/commit (:id event) state result)` once
per admitted event and recurs with the tail and state. The host checks
correlation, requires running effects to have returned, and accepts
portable EDN. The bus additionally requires nil or `{:reply text}`.
Continue the loop to keep live bindings. Rebuild every fact needed after
restart from committed state or explicit domain evidence. A
`room/checkpoint` exposes a decision to a supervising interpreter.
`room/commit` hands a completed step to its owner.

| Supervisor action | Contract |
|---|---|
| `(resident/open! opts)`, `(resident/step! r event)` | For direct hosting, supply source and an explicit `:grant` containing room, actor and operations. Opening is passive. The first input starts a dedicated SCI world. Direct hosting owns `resident/close!` in `finally`. A joined participant owns its own delivery and cleanup. |
| `(resident/observe r)`, `(resident/watch! r stream)` | Read a snapshot or follow views in a caller-owned Spindel stream. The return value of `watch!` removes the subscription. Treat views as projections. Reading one cannot admit work. |
| `(resident/prefer! r value)` | Serialize a signal update between steps. The supervisor supplies the current value on reopen. |
| `(resident/replace! r :v1 opts)` | Require the expected revision, a new revision, source and fresh grant for the same identity. Optionally supply a pure `:migrate` function. Join the previous task before installing the successor. Reissue any allowed routes explicitly. |
| `(resident/fork! r {:workflow uuid :grant grant :preference pref})` | Start an independently owned resident at a committed state with its own authority. The caller owns its close. Use Dvergr room forks for branching room stores and Spindel savepoints for live inference. |

To expose a funded child or a read tool, install the table produced by
[capabilities/operations](../src/dvergr/room/capabilities.clj) as
`:operations` on the continuous participant or inside a direct grant.
For example, the supervisor can bind `:review` to a roster entry,
resource transfer, step limit and settlement policy. For a pinned speaker,
include matching reviewed `:speaker-source` in the alias specification. SCI calls
`(room/perform :review draft)` and receives the child's portable result
and settlement fields. The existing Run and wallet enforce the transfer.
Direct tools are limited to approved registry reads. The host selects
the controlling Run, and must manage review forks it retains. A new
installation needs its own grants. A message route alone pays for no work.

### Exercising the SCI speaker

The listener keeps its inbox open across messages. Each admitted trigger
gets its own Run. A trusted host may install `:open-turn!` on
[`llm-agent`](../src/dvergr/discourse/llm.clj) when the interpreter must
keep state between exchanges. Existing stateless adapters can continue
using `:run-turn-fn`.

Pass `:communication {:routes {:supervisor :manager}}` to
`sci-speaker/open!` to enable the same `room/send` operation and a
separate `messages` stream. Use `:communication {}` for read access alone.
The first permit follows the trigger envelope. Before later permits the
host appends newly included messages in fold order. Queued or ignored
messages stay out. Wait for the next permit before consuming a correction
scheduled for that boundary. A replacement activation sees the turn's
included history again. The program should avoid repeating prior sends.
The original sender is reserved for verified reply publication even if a
route names it. A speaker can notify a supervisor and pause without calling
the model.

| Boundary | Contract |
|---|---|
| Open | On first demand the host receives `:room`, `:actor`, `:message`, `:run-id`, `:chat-ctx` and an `:included` reader. It returns `:close!` and exactly one of `:program!` or `:exchange!`. It must unwind a partially failed open. |
| Exchange | The listener passes the current options for **one** exchange. The program must request another admission. Legacy exchanges use the native continuation policy. The listener records activity, applies pending attention and checks limits again. |
| Close | Join outstanding work and settle grants before returning. Successful cleanup precedes reply publication. The Run finisher handles interrupted turns after physical join. Both paths share one close result. |

The [conformance host](../test/dvergr/room/speaker_support.clj) starts the
[SCI program](../resources/dvergr/room/examples/speaker.sci) in a dedicated
world. A request for the next exchange waits for the listener's permission.
Only the listener applies attention. The program cannot ask another agent
to pay by editing its request. The host claims each step, checks the
returned value against the actual exchange and permits a pause only at
an open gap. A fabricated completion cannot publish a tool round as an
answer.

The [funded exercise](../test/dvergr/resource/wallet_closure_test.clj)
uses a Datahike room, real dispatch units, a scripted transport and a
stub tool. Each Run gets one grant. An ordinary correction at the next
boundary preserves the SCI world. Restarting after a cancelled exchange
or changing the model can replace that world. The activation ordinal
and provider policy distinguish the new effects. The wallet and step
allowance remain those of the original Run. A new trigger after reopening
uses durable conversation history and a fresh Run. Joining a listener
never dispatches old messages by itself.

The funding policy remains test-only. A fork needs its own adapter.
Sessions currently require synchronous or disabled compaction because
a racing summary could start outside the grant. The native listener
still owns steering and reply settlement.

### Which native code can the speaker replace?

The [shared loop](../src/dvergr/room/speaker.clj) runs inside the existing
Spindel task. It advances the absolute step, retries the same logical
step after a switch or finishes. The listener owns the inbox and races
the active request against incoming attention. The bounded host owns
checkpoints and evaluation. Neither passes provider credentials or a
wallet into the program.

For the [listener adapter](../src/dvergr/room/sci_speaker.clj), the
program stays alive across ordinary tool rounds. After an exchange,
`:again` means a request is possible. At that point the program can
return `:paused` or perform `:request [id (inc step)]` and wait on its
inbox. Only the accepted request opens another admission. A repeated,
skipped or out-of-order step fails. The next inbox event arrives after
pending corrections have been applied. The program can still pause
before the next call. The host validates completion against the actual
exchange, so substituting a simulated result for the entire operation
cannot certify a reply. To simulate a model, supply a stub **inside**
the exchange. The model task owns the stream stall watch.

The [paired exercise](../test/dvergr/resource/wallet_closure_test.clj)
runs identical scripted inputs in separate rooms under both policies.
It compares delivery, activity, Run attribution, usage, dispatch debits
and step numbers. Never run two drivers against one live obligation.

### Programming a bounded hire

The [bounded example](../resources/dvergr/room/examples/hire.sci) is a
finite Spindel task evaluated at each eligible gap. It receives only
`{:step n :next-step (inc n)}` and has no granted operations. It can
return `[:request (inc n)]` or `:pause`. The first exchange is the
hire itself. Budget and step limits take precedence at subsequent gaps.
The host verifies the source identity before opening a world or claiming
a checkpoint. For a roster built with this AgentDef program, call the
following from the owning world with reviewed source in `source`.

```clojure
;; AgentDef :program
{:kind :llm :max-model-steps 3 :speaker-id (program/speaker-id source)}

;; program aliases dvergr.agent.program
(def h (program/hire-in! room room roster :worker {:task "calculate"}
                         {:speaker-source source}))
;; After the paused Run has joined and settled
(program/resume! room room (program/run-id h) {:speaker-source source})
```

The [resume tests](../test/dvergr/agent/run_resume_test.clj) exercise
the entire path. Each decision gets a fresh world. The checkpoint
retains the program identity, conversation, limits, absolute step and
whether the required-output reminder was already issued. It carries
no live SCI continuation. A pause requires a current checkpoint and
ends the hire as `:cancelled` with reason `:speaker-paused`. A deferred
evaluation records a failure instead. Single-use agents cannot install
this policy. Ordinary hires retain automatic continuation.

These are opt-in host APIs for reviewed source. The funded listener
fixture remains test-only. Switching every participant to SCI, recovering
a live listener after a process crash and migrating the desktop remain
separate work.

A separate storage issue surfaced in the paid fixture. Strict Datahike
rejects the optional `:compaction-snapshot/id` write in
[compaction](../src/dvergr/chat/compaction.clj). The schema supports
original messages and exact coverage IDs on the summary. Their round
trip is tested separately. Do not rely on the extra snapshot for
recovery or assume these writes are atomic.

### What did an exchange cost?

One step can run a summary and a candidate. Either may retry. The host
grants the Run dispatch admissions and optionally microdollars. Every
attempt uses the [same gateway](../src/dvergr/model/gateway.clj) and
[settlement protocol](../src/dvergr/resource/dispatch.clj). A model switch
or an extra summary never replenishes the grant.

| Evidence | Wallet | Usage report |
|---|---|---|
| Admission denied before egress | Return any reservation. | Preserve earlier measurements. |
| Definite HTTP refusal | Keep the admission and release the money. | Preserve earlier measurements. |
| Final input and output counts on a priced call | Consume the catalog price and release the difference. | Count each part once, including a reported zero. |
| Lost response or missing final usage after entry | Consume the reservation. | Keep known amounts and mark totals incomplete, even if a retry succeeds. |

The reservation limits concurrent liability. Its size is a poor estimate
of the expected bill. A forfeiture records lost authority, not a provider
invoice. A subscription may have zero incremental cost and substantial
token use. Preserve its measured usage separately from its list-price
equivalent.

For context capacity count the whole prompt. For [pricing](../src/dvergr/model/pricing.clj)
split it into uncached input, cache reads and cache writes. Reasoning is
part of output. A missing cache breakdown supplies no evidence of a hit.
Do not infer a discount from a repeated prefix or use a previous hit to
authorize a larger grant. To reduce the amount held per call, prefer
smaller enforced output limits where the task permits them. Record a
provider charge separately from a catalog estimate if one becomes
available. Current chat settlement uses registry rates.

The synchronous summary and candidate share the host's cancellation
and provider-entry checks, including the deadline check on each retry.
The chat budget uses the same answer accounting for both and for
one-shot tool responses. A judge records its own calls in the observation's
spending scope. An incomplete judge report retains known charges while
excluding the total from comparisons that require complete measurements.

The paid exercise uses synthetic SSE responses through the OpenAI adapter,
the real gateway and the Datahike ledger. It covers synchronous compaction,
cache reads, admission exhaustion, interruption, refusal and retries.
It does not restore in-flight continuations, reconcile a provider invoice
after a crash or measure cache behavior on a live endpoint. See the
[offline reservation experiment](reservation-replay.md) for the effect
of different output limits on recorded requests.

### Identities that must remain separate

| Identity | What survives |
|---|---|
| Workflow, case, immutable input revision | Redelivery, worker replacement and restart. A correction creates a new revision. |
| Address, executable reference, installation ticket | An address may survive replacement. A reference pins repository, commit, path and digest. A fresh installation gets a fresh generation even for identical code. |
| Run, world, payer | One admitted execution and its charge scope. A successor requires fresh authority. |
| Logical operation, physical attempt | One intended consequence can have several independently admitted attempts. One receipt can be read by many continuations. |
| Cut, component basis, decision | Review concerns immutable evidence. A decision names that evidence and the expected target state. |
| Inference run, nested path, round, particle slot | A statistical lineage. Copy count confers no authority. |

## RP2. Interpret effects outside the program

Follow [E1–E4](spec-v2.md#9-effects-and-capabilities) in order. The host derives
the subject from the executing owner and world. It resolves the requested
operation against the current installation, target, allowed interpretation
and payer. Reject missing or stale bindings. Admitting a changed plan requires
the same checks. An actor may propose a child or role change, including a
replacement for itself. Only the controller can install approved code, expose
a capability or transfer authority.

A dynamic binding may supply a scoped preference. A signal can change the
next request. Neither changes an in-flight request. A fork can inherit
narrowed configuration under E3. A copied handler closure, world number or
request field cannot establish a live grant. Bind host capabilities to the
actual world and incarnation and revoke them at teardown.

| Interpretation | Allowed consequence |
|---|---|
| Live | Dispatch the admitted operation under its authorized resource envelope. |
| Cheaper model | Recheck provider, data visibility, scope and budget. Record the actual interpretation and version. |
| Simulation | Apply the domain change only to the simulation. Meter real computation and paid grading separately. |
| Replay | Return matching retained evidence under current read authority. Missing evidence cannot trigger live fallback. |

Keep the room's model harness subject to the same rules. Check the complete
rendered request plus reserved output. Preserve instructions, unresolved
obligations, approvals and tool groups through bounded compaction. Refuse
when they cannot fit. A summary is a scoped projection. It cannot advance
the cursor, replace a receipt or grant access to its sources.

### RP2 host adapter

[Dvergr's opt-in adapter](../src/dvergr/room/effect.clj) interprets named
operations for reviewed Spindel SCI programs. A host installs a table in a
dedicated world. Only the operation name and input cross from authored code.
For example, given a live funded Run and an assessment function owned by the
host, the host can expose the following binding.

~~~clojure
(require '[dvergr.room.effect :as effect])

(defn bind-desk! [world control run-id workflow assess!]
  (effect/install! world
    {:room :desk :actor :worker
     :operations {:assess {:control control :run run-id :scope workflow
                           :revision :v1 :invoke assess!}}}))
~~~

The standard runner binds `room/perform` for SCI. Install each additional operation
explicitly. The returned sink holds bounded receipts. Host callbacks enforce
domain validation and charge actual work. A lease protects an allocation
during execution. It does not debit it. A callback that waits for a domain
lock calls `effect/check!` again before charging or dispatching. Keep
`:accept!` and stream output callbacks local and nonblocking.

* An operation starts a child task and awaits its result. Native work runs
  inside `host/cancellable`, with `host/stall-bounded` for model calls.
  A funded operation checks the original live Run,
  room incarnation, store and admission. Cancelling the payer also cancels
  the child. The lease lasts through native exit, including when an
  interrupted handler needs time to finish.
* Dvergr composes the control and executing worlds' policies. A named model
  uses `:model/call`, a named hire uses `:run/start` and a route uses
  `:room/post`. Other operations use `:tool/call`. Host-only tools without a Run rely on the trusted host's
  fixed address and domain permissions. They cannot declare a model.
* A fork needs its own installation. Replacement fences later dispatch and
  handoff. It cannot undo an already-started action. For shutdown call
  `effect/close!` on the dedicated world and wait for completion before
  relinquishing the workflow. A noncooperative handler can delay shutdown.
* Process-local replay keys include subject, operation, workflow or Run,
  revision and input. Residents also bind the program, event and occurrence.
  Replay obeys current filters and skips the executor.
  A saved business answer still requires the workflow's durable operation
  identity and input checks under RP4. Keep replay away from real publication
  targets unless the host verifies the evidence independently.

Foerster or the outer host owns the savepoint session under B5. Sampling and
grading stay in the inference task. This adapter supplies no isolation for
untrusted source and no cross-process lease.

## RP3. Conserve resources through delegation and branching

For each commodity, the ledger's minted amount equals balances in all
wallets, including holds, plus consumption in the sink. Count each account
once. A grant of `g` requires an authorized source with at least `g`. One
idempotent transfer subtracts `g` there and adds it to the child. A grant
between accounts changes neither mint nor consumption. A delegated child
cannot mint. A new child starts with no spendable allocation until funded.
At quiescence settle obligations and return the remainder through the
ledger's lifecycle. A resampled slot, a merged store and a resumed
continuation each change the ledger by zero on their own.

Apply B1–B5 and R6–R11. Host-selected shared evaluation is charged to an
explicit controller allowance. An autonomous worker spends from its own
transfer. A logical assessment unit, a provider dispatch, tokens and money
are different commodities or measurements. Record who paid and which
attempt ran. A real retry after verified non-execution requires a new
admission with a linked attempt ID. Scoring or pruning a branch cannot refund
its past work. A high score can inform a proposed transfer only.

### Metered operations on Datahike

A trusted host can install [the meter](../src/dvergr/room/meter.clj) with
`(meter/install! conn attrs)`, where `attrs` names the operation UUID and
EDN result attributes. Inside a funded handler use
`(meter/once! attrs {:id id :digest digest :resources costs} perform!)`.
The host chooses a stable operation ID, a UUID digest of the immutable
inputs and the price. Use ledger symbols as strings and strictly positive
BigDecimal amounts so costs compare directly with receipts. The active effect supplies the control room, payer
and optional workflow ticket. Only the synchronous invocation on its
own thread can use this binding. It is a trusted adapter API.

A durable worker supplies `:workflow-ticket` on the endpoint for reservation
and admission before charge and dispatch. Without it, serialization is
local to one JVM. A successor can call `confirmed` to verify the digest,
original payer and exact consumption receipt before reusing an answer.
`evidence` reads a snapshot and makes no payment claim. An attempt or
debit without an answer requires reconciliation. An admitted late result
may be saved even after replacement. Publishing it still requires the
current owner's journal fence.

## RP4. Recover obligations and hand off work

Derive a stable operation key from the owning domain, workflow, immutable
event and effect occurrence. Distinct intended consequences need distinct
keys even if their payloads match. Bind the key to a digest of canonical
inputs, reviewed plan, interpretation and relevant program versions.
Reusing it with a changed digest is a conflict. A new paying Run alone
does not change a continuing obligation's identity.

| Authoritative evidence | Recovery action |
|---|---|
| Accepted input, no claim | Recheck current authority, version and funding. Claim before dispatch. |
| Claim or debit, no trusted outcome | Stop automatic dispatch. Reconcile with the owner, including any still-running attempt. Explicit abandonment records the actor and advances only that obligation. It implies neither success nor refund. |
| Matching durable answer, cursor behind | Reuse the answer. Commit one output and its cursor position together, without another charge. |
| Result already committed | Rebuild the projection. Never deliver the same action from projection replay. |
| Newer input or installation | Preserve late evidence and its cost. Reject stale publication or approval. The current owner decides whether the evidence remains applicable. |

Freeze a lost ledger command and retry that command under R10. A missing
provider response is a different failure. There is no atomic transaction
between a provider and the local ledger. If the resource owner has a separate
store, reconcile a possible orphan there before another attempt.

For replacement, fence new delivery, identify the cursor, outstanding
requests, effects and acknowledgements, then cancel and join the old
handler's work. Independently owned work remains with its owner. Validate
the successor's replay basis, restore facts without dispatch and issue a new
ticket. Re-read the current lead after each acknowledgement. Bind an
acknowledgement to the completed assignment. After a lost acknowledgement,
check the installed reference before repeating a transition. On failure,
leave the address stopped with recoverable obligations. Keep publication
and the generation check under one serialization boundary.

A stream continuation can resume in a live world. Restart reconstructs a
new owner from portable records. A stopped LLM Run uses R11's successor
claim. Live handles, interpreter heaps, model credentials and grants are
excluded from durable data. The serial stream and its durable
workflow have different lifetimes. The first must be joined in its own
process. The second can survive a process failure.

### Optional resident journal

Supply `:storage {:conn conn :workflow uuid}` and a non-nil `:revision` to
enable [continuation storage](../src/dvergr/room/continuation.clj) on a
single authoritative Datahike writer. Provide a stable event UUID.
Opening checks the room, actor, source digest and revision. Each input
is claimed before execution. A commit atomically publishes the receipt,
state, position and link to the previous checkpoint. The same input under
the same program returns its saved result. A conflicting input fails.
A fork starts its own workflow with a link to the parent checkpoint.

If execution fails after claim, the next live handler waits for explicit
reconciliation. Direct callers see a conflict. Inspect `:pending` through
`resident/observe`, join or stop old work and verify external evidence.
Call `(resident/resolve! r id {:action :confirm :state state :result result
:evidence {:actor actor :receipt ref}})` or record `:abandon` with an
actor and reason. A stale generation cannot commit or pass a subsequent
`effect/check!`. A generation change cannot recall a dispatch already
in flight. Acquisition after process loss needs the exact previous
generation as `:replace` in storage when the claim is still active.

This journal covers the admitted step. The native participant still
advances its own cursor before the handler and publishes any threaded
reply after the step. Rejoining starts at the live bus tail. There is
no atomic transaction across that cursor, a send, a provider and the
journal. Applications needing catch-up must retain their durable inbox
and evidence. Operation keys distinguish workflow, program, event and
creation order within a step. Parallel scheduling can change that order.
Use explicit stable domain operation IDs for replayable paid work.
The [recovery tests](../test/dvergr/room/continuation_test.clj) and
[resident tests](../test/dvergr/room/resident_test.clj) exercise these
boundaries, including file-backed reopen and a takeover during a wait.

### Local serial delivery

The [delivery adapter](../src/dvergr/room/delivery.clj) serves a dedicated
stream that replies once per request. Use it when the next head depends on
the preceding result. It holds no business data or durable cursor of its own.

1. Rebuild facts and claim the workflow locally. Construct an owner with the
   application's admission monitor. Opening and reading remain passive.
2. Under that monitor, check admission, append the command durably, then
   wake the service. A wakeup can coalesce. The journal retains every event.
3. The supervisor starts the loop explicitly. A step selects the head under
   `with-delivery` and calls `exchange!`. Other commands can be admitted
   during a long evaluation. The host verifies the reply and commits the
   result under the admission monitor after Dvergr rechecks the fence.
4. A failed exchange retires the stream. A failed journal acknowledgement
   also fences the owner. Close and reconstruct from the store before
   retrying. A debit without a trusted answer requires reconciliation.
5. The supervisor closes from outside the worker. Close wakes idle and
   active waits, cancels the dedicated world and waits for physical exit
   before releasing the claim. An operation starting a task in another world
   must own that task through its join as well.

The [lifecycle tests](../test/dvergr/room/delivery_test.clj) cover terminal
streams, deadlines, rejected replies, self-join refusal and retryable cleanup.
The local fence cannot exclude a second process.

### Durable replacement on Datahike

[Workflow ownership](../src/dvergr/room/ownership.clj) gives the journal
writer a generation to check inside each transaction. Use one authoritative
database with writer fencing appropriate to the deployment. The
[ownership tests](../test/dvergr/room/ownership_test.clj) race two replacements
from the same generation and check conditional release.

* Ordinary open requires an inactive workflow. A trusted supervisor may
  replace exactly the generation it observed, with the same program basis.
  A mismatch requires a new decision. Never loop by fetching a fresher token.
* The new worker reconstructs from committed events. An old worker cannot
  append, release the successor, or acquire another attempt. Stop and join
  the old worker separately when it is reachable.
* A stable operation UUID reserves one attempt across generations. The
  writer separately admits the charge and dispatch in order. Each step
  checks the generation and the preceding phase. The ledger receipt is
  evidence of payment. A dispatch admission can still be followed by a
  crash before the provider sees the request.
* Work admitted before replacement may finish later. Preserve an answer
  as evidence under the original ID, digest and payer. Only the current
  generation may publish a result. An unresolved attempt blocks retry,
  including when there is no proof of spending.
* A synchronous write to another store can exclude replacement with
  `exclusive!`. If the process dies in that section, reconcile the other
  store before clearing the block. There is no timed unlock or atomic
  transaction across stores.

The two-JVM check in Simmis uses a shared file store with machine fencing.
It exercises the same workflow writer from separate live connections.
The protected boundary is admission. A remote call already authorized
cannot be revoked by changing a database row.

### Recoverable commands across two Datahike stores

Use [room.commit](../src/dvergr/room/commit.clj) when the destination can
write the entire decision and a receipt in one transaction. Ordinary
same-store decisions can put the receipt directly in the journal.
Keep external sends, model calls and other irreversible I/O outside
transaction functions.

1. The supervisor supplies an authenticated actor and a command UUID stable
   across retries. The control writer binds this UUID within its workflow
   to the intent and destination store and branch. Each delivery gets a
   fresh section token. Replacement and release wait for resolution.
2. The trusted preparation callback calls `write!` synchronously with a pure
   function of the destination database returning `[tx-data result]`.
   Authorization runs on that writer, including before receipt replay.
   Eligibility and target revision checks belong in the transaction function.
   Optional `:prepared` pins the first artifact fingerprint for a new write.
3. The destination commits the domain update, command receipt and attempt
   outcome together. On retry a matching receipt supplies the original
   result. Reuse with changed intent conflicts.
4. In recovery, read `(commit/pending @control workflow)`. Check the intent
   and call `(commit/reconcile! control destination entry)` with that exact
   entry. The destination returns the attempt outcome or writes a cancellation
   that prevents a late commit. Control records the outcome and retires the
   matching section in one transaction. A cancelled attempt says nothing
   about earlier attempts of that command. Retry the same command ID to
   recover a prior receipt.

Only trusted supervisors may reconcile. A missing store, legacy opaque
section or unknown outcome requires investigation. Never clear the fence
on timeout. This protocol assumes durable, serialized writers and stable
store identities. Independent rollback or a clone masquerading as the same
store breaks those assumptions. [Tests](../test/dvergr/room/commit_test.clj)
exercise both race orders and delayed recovery against a newer section.

## RP5. Search, review and activate

A host can fork at an addressed checkpoint, supply observations or grades,
and resample. Record proposal and scoring revisions, seed, inputs or
immutable references, score kind, weights, effective sample size and parent
slots at each barrier. Distinguish a likelihood under a declared model from
a heuristic log factor. An LLM grade can be a factor. Its interpretation,
calibration evidence, provenance and cost remain visible. Reject invalid
scores and surface an all-zero population explicitly. A normalized heuristic
weight alone is insufficient evidence of calibrated probability.

Share a captured prefix and its costs once. Only reuse a deterministic
evaluation if the design, scenario, objective, execution version and relevant
inputs match. Distinct stochastic draws retain their own identities. Every
new real dispatch requires admission. A nested winner still faces the
enclosing decision. Maintain separate relations for structural ancestry,
workflow nesting and resampling. Append actor-attributed assessments and
rejections. Retain rejected experiments until an explicit release checks
dependent pins. Preserve provenance subject to visibility and retention policy.

For whole-room review, fence capture through child creation and fence the
candidate at review. Record the basis of each store, code, conversation,
interpreter bindings, resident references, subscriptions, schedules, pending
obligations and receipts. Mark each component copied, reconstructible,
shared, excluded or blocking. Missing coverage permits only a scoped review.
Recheck the target basis, reviewed bytes, acting party and current grants
at use. A changed binding can invalidate review with unchanged store tokens.

Apply F1–F9. A message-only probe runs no tools. Settle a context fork once
into its immediate live parent after descendants settle. Use the existing
Yggdrasil store plan. An explicitly declared CRDT join needs matching schema,
identity, semantics and causal metadata. It cannot decide permission,
uniqueness of an effect or conservation. Keep interpreter activation separate.
The merger chooses to defer, reload ordered namespaces or reset and rebuild
from approved sources. Never merge arbitrary heaps. Record store settlement,
activation, behavior checks and the resulting cut separately. Keep admission
fenced on partial failure. F6a reports interrupted settlement at boot and
cleans up branches. Retaining a review cut preserves evidence without keeping a live fork.

### Review boundary for Simmis

The desktop needs a filtered snapshot of the latest facts and a separate
history query for intervening events. For example, an intake view and a
decision request could use the following data. The symbols stand for
opaque values. These are semantic fields, independent of transport or widget.

~~~clojure
;; Host to reviewer
{:workflow w :position 42 :case c :revision r :status :review
 :evidence [report] :target basis :actions #{:approve :reject}}

;; Reviewer to host
{:command command-id :workflow w :case c :revision r
 :target basis :action :approve}
~~~

The host derives the actor from the authenticated session. It checks the
current party, target, revision, eligibility and any separation rule under
the decision owner's commit fence. A visible action is a hint. Duplicate
commands with identical intent return the recorded outcome subject to read
authority. A changed intent under the same ID conflicts. A stale decision
leaves the target untouched and requests a refresh. An unrelated case
advancing the stream position need not invalidate this revision. If the
target is a whole room, the basis includes the reviewed cut and coverage.
Separate approval, settlement, activation and any external dispatch in the
history. Never infer completion from the disappearance of a UI row.

## RP6. Evidence and limits

The [delivery model](../formal/src/dvergr/formal/room/delivery.clj) and
[proof guide](../formal/README.md#room-delivery) isolate a single operation.
The existing ledger and coding trajectory models cover complementary
properties. No refinement from the runtime to these models is assumed.

The following conformance examples are in Simmis commit `3947c60`. Run
from its `runtime` directory with the sibling Dvergr checkout and JDK 22.

| Exercise | Required observation | Command |
|---|---|---|
| Intake and invoice | A lost result commit reuses paid evidence. A stale reviewer cannot adopt. A coalesced view loses no queued revision. | `./resident/run.sh programs` |
| Worker handoff | A new Run with a new grant recovers a saved answer, an uncertain debit and untouched work. | `./resident/intake.sh restart` |
| Coordinator replacement | A missing installation acknowledgement survives a new JVM. The final replay has no work. | `./resident/run.sh team` |
| Inference | Reversing the grader changes suggestions, preserves plans and consumes no provider grant. | `./resident/run.sh programs` |
| Organization | Two generations retain the rejected design and charge the shared deterministic evaluation once. | `./resident/run.sh programs` |

Simmis `60a83a7` separates desktop intake observation from assessment.
The host starts recovered queues before serving clients. Opening the view
and listing a pending case leave the cursor, journal and balance unchanged.
The programs group forces a commit between snapshot and history reads and
checks that both show the same position. Shutdown retains local ownership
through native exit. This is a single-process synthetic example. It does
not provide general room adoption or cross-process fencing.

The cross-checkout acceptance suite is described in Simmis `doc/room-contracts.md`.
The [replay tests](../test/dvergr/replay_contract_test.clj) cover concurrent
claims within one process. Durable occurrence identity and recovery remain open
under RP4. Spindel `1f773352` on the bounded-work branch checks that a
cancelled capacity waiter can join while the processor remains full. The
three initial regressions now run in the regular acceptance groups.
Dvergr still uses its own room-scoped SCI work controller.

The [batch checks](../test/dvergr/runtime/group_commit_bus_test.clj) cover
pre-existing IDs, lost acknowledgements, failed writes and short responses.
Datahike records one host-generated `:message/write-id` per store call on the
envelopes it inserts. Transaction retries reuse that ID. Fresh calls cannot
claim an earlier insert. Older envelopes require no backfill. Install the
updated chat schema before writing. The bus can recover an ambiguous batch
retry from an immutable pre-write snapshot under a single room writer.
A custom hook without a snapshot must report its own committed writes.
This is M6 message delivery evidence, independent of RP4 effect identity.

The [registration checks](../test/dvergr/prepared_room_registration_test.clj)
exercise startup, targeted registration and re-opening a provisioned slug.
A failed reconciliation leaves the room unloaded. Retrying recovery can
open it once both steps succeed. An already live incarnation skips recovery.
The [Run checks](../test/dvergr/agent/run_test.clj) include refused orphan
writes, live ownership and waiting Runs.

The [harness checks](../test/dvergr/discourse/llm_budget_test.clj) exercise
compaction alongside a turn. Both scheduling strategies use history capacity
after tool schemas, system text and an explicit output cap. The final
formatted request check remains an estimate. The
[funded cancellation check](../test/dvergr/agent/sci_program_test.clj)
holds native work open after interruption. It checks grant custody before
join and separately checks execution, world settlement, wallet closure and
the balance after release. [Resume funding](../test/dvergr/agent/resume_funding_test.clj)
covers pending closure and the previous grant's return after recovery.

The [adapter checks](../test/dvergr/room/effect_test.clj) exercise exact-world
admission, cancellation, physical join, stale output and replacement. A
caller waiting for a result and the Run funding it can have different owners.

Open work includes multi-machine failover, recovery of legacy opaque sections,
nontransactional destinations, general checkpoint migration and authenticated
whole-room review. The examples exercise continuation resampling and
organizational design selection separately.
