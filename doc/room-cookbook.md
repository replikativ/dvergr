# Room cookbook

Start with the [review tutorial](getting-started.md) to write a coordinator
at the REPL. For the loop inside a model participant, see the
[agent harness](agent-harness.md).

## Run a review with two agents

From a checkout with JDK 22 and the Clojure CLI, run the provider-free
[review example](../examples/room_review.clj).

~~~sh
clojure -M examples/room_review.clj
~~~

The parent submits draft A and waits for its review. It changes a signal,
then submits draft B. The same running coordinator selects the new reviewer.
Both reviewers use `d/echo`. The script checks the actual destinations and
closes the room on exit. Its last line should be

~~~text
Assignments [[:first Draft A] [:second Draft B]]
~~~

Open [the coordinator](../resources/dvergr/room/examples/resident.sci) beside
the host script. Follow one message from `sp/await` through `room/send` and
`room/commit`. The loop retains unfinished work while the host owns the
addresses, spending authority and lifetime. For a concurrency exercise,
see the [same-thread test](../test/dvergr/room/communication_test.clj)
where B finishes first.

## Choose a host

| Goal | Start here |
|---|---|
| Process a finite batch or run a simulation | [Run reviewed source](#running-reviewed-source) |
| Coordinate a team over time | [Join the bus](#communicating-on-the-room-bus), then [keep state](#keeping-a-program-alive-across-messages) |
| Answer queries from retained facts | [Local policies](local-participants.md) and [Geschichte revisions](resident-programs.md) |
| Author a model loop | [Listener](#exercising-the-sci-speaker) or [bounded hire](#programming-a-bounded-hire) |
| Substitute handlers or constrain spending | [Effect adapter](#rp2-host-adapter) and [metering](room-recovery.md#metered-operations-on-datahike) |
| Fork, score and resample | [Inference and review](#inference-and-review) |

These examples run reviewed source. A trusted host supplies grants and
checks results. Read [the specification](room-programs.md) for RP1–RP6.

## Running reviewed source

The [program runner](../src/dvergr/room/program.clj) exposes three entry
points. Choose by lifetime. All take the same captured `:source` string and
optional initial `:preference`. No source lookup or payer is implicit.

| Host call | Ownership |
|---|---|
| `(program/execute! opts inputs)` | Feed a finite sequence and close the inbox. Return the task result. The runner revokes and joins on every exit. The optional `:timeout-ms` limits result waiting only. |
| `(program/open! opts)` | Start a dedicated world and return `:world`, `:events`, `:preference` and `:task`. Transfer it to serial delivery or call `effect/close!` on its world in `finally`. |
| `(program/prepare world opts)` | The caller keeps its world, installs its own grants and invokes the returned `:start` under the desired dynamic bindings. The returned stream and signal support preloading and inference. |

For instance, run the [RP1 source](room-programs.md#rp1-compose-time-and-work) with a local interpretation. The host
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

## Communicating on the room bus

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

A step that fails answers its sender with a failure reply naming the
input, `:metadata {:failure {:kind :handler :input id ...}}`, and an ask
on the program fails with that cause; the program handles its next
message. A finite handler's result wait is bounded by `:timeout-ms`
(default `program/execute!`'s).

`:receive-from` filters the sender field of an already admitted message.
The host remains responsible for authenticating external inputs. A send
can cause work in another participant under that participant's own
admission policy. Sending grants no model steps. A committed send survives
a later failure of the source task. Crash-safe retry of the whole handler
still requires a durable obligation and reconciliation of prior sends.

## Keeping a program alive across messages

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
| `(resident/prefer! r value)` | Serialize a signal update between steps. The journal keeps committed state, not configuration: opening with `:storage` requires an explicit `:preference` (nil allowed), the value last set here, and takes `:timeout-ms` from the opener. |
| `(resident/replace! r :v1 opts)` | Require the expected revision, a new revision, source and fresh grant for the same identity. Optionally supply a pure `:migrate` function. Join the previous task before installing the successor. Reissue any allowed routes explicitly. The successor keeps the current `:preference`, `:timeout-ms` and `:validate-result!`; a key in opts, nil included, replaces it. |
| `(resident/fork! r {:workflow uuid :grant grant :preference pref})` | Start an independently owned resident at a committed state with its own authority. It keeps the parent's source, revision, current `:preference`, `:timeout-ms` and `:validate-result!`; `:preference` or `:timeout-ms` in opts, nil included, replaces them. The caller owns its close. Use Dvergr room forks for branching room stores and Spindel savepoints for live inference. |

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

## What owns a speaking turn?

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

## Exercising the SCI speaker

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

## Which native code can the speaker replace?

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

## Programming a bounded hire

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

[Compaction](../src/dvergr/chat/compaction.clj) can return a `:snapshot-id`.
See [storage upgrades](room-recovery.md#storage-upgrades) for its scope.

## What did an exchange cost?

One step can run a summary and a candidate. Either may retry. The host
grants the Run dispatch admissions and optionally microdollars. Every
attempt uses the [same gateway](../src/dvergr/model/gateway.clj) and
[settlement protocol](../src/dvergr/resource/dispatch.clj). A model switch
or an extra summary never replenishes the grant. A bounded hire pins the
summary model and provider together. An explicit delegation policy must
allow that provider. A successful transport retry can still have incomplete
usage when an earlier attempt may have reached the provider.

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

## RP2 host adapter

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

## Inference and review

Use `program/prepare` in the supervisor's world. An ordinary program can
publish `(room/checkpoint :desk/plan event-id plan)` and continue with
the returned value. In a live run that value defaults to the plan.
A supervisor can use a savepoint session to explore alternatives at that
address, run candidate continuations with simulated handlers, and choose a
proposal. The [intervention tests](../test/dvergr/room/program_test.clj)
exercise that boundary without a model provider.

Keep scoring in the driver. For example, Simmis intake uses the same
source for a live desk and a Foerster particle. The driver changes the
suggestion effect and records the grade. A grader can supply a heuristic
log factor. Record its interpretation and revision so a replay can
distinguish that score from a model likelihood. The business owner still
checks the selected proposal before adoption. See [RP5](room-programs.md#rp5-search-review-and-activate)
and the [cross-project exercises](room-recovery.md#acceptance-exercises).
