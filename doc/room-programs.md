# Programmable rooms

The [program runner](../src/dvergr/room/program.clj), [resident](../src/dvergr/room/resident.clj)
and [room adapter](../src/dvergr/room/communication.clj) are available
today as opt-in APIs. The [accepted v2 contract](spec-v2.md) governs
deployed behavior. RP1–RP6 below are proposed requirements for adopting
the extension. Simmis supplies application workflows and cross-project
acceptance tests.

Start with the [room cookbook](room-cookbook.md) to run the examples.
See [storage and migration](room-recovery.md) for implementation choices,
upgrade requirements, evidence and known limits.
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

A handler failure answers its request. When a joined program's step
fails, the sender receives a failure reply naming the input
(`dvergr.discourse/handler-failure`), and an ask waiting on any failing
handler fails with the handler's error. A stored resident's failed input
stays pending and parks the inbox until it is reconciled. A failure reply
is never answered with another failure.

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

See the [acceptance exercises](room-recovery.md#acceptance-exercises) for
the behaviors checked in Dvergr and Simmis. The opt-in resident journal
covers one serial step on one authoritative writer. Native inbox catch-up,
external dispatch reconciliation and whole-room adoption still require
application support.

## Implementation guides

The examples and host APIs are organized by task.

- <a id="running-reviewed-source"></a>[Running reviewed source](room-cookbook.md#running-reviewed-source)
- <a id="communicating-on-the-room-bus"></a>[Communicating on the room bus](room-cookbook.md#communicating-on-the-room-bus)
- <a id="keeping-a-program-alive-across-messages"></a>[Keeping a program alive across messages](room-cookbook.md#keeping-a-program-alive-across-messages)
- <a id="what-owns-a-speaking-turn"></a>[What owns a speaking turn?](room-cookbook.md#what-owns-a-speaking-turn)
- <a id="exercising-the-sci-speaker"></a>[Exercising the SCI speaker](room-cookbook.md#exercising-the-sci-speaker)
- <a id="which-native-code-can-the-speaker-replace"></a>[Which native code can the speaker replace?](room-cookbook.md#which-native-code-can-the-speaker-replace)
- <a id="programming-a-bounded-hire"></a>[Programming a bounded hire](room-cookbook.md#programming-a-bounded-hire)
- <a id="what-did-an-exchange-cost"></a>[What did an exchange cost?](room-cookbook.md#what-did-an-exchange-cost)
- <a id="rp2-host-adapter"></a>[RP2 host adapter](room-cookbook.md#rp2-host-adapter)
- <a id="optional-resident-journal"></a>[Optional resident journal](room-recovery.md#optional-resident-journal)
- <a id="metered-operations-on-datahike"></a>[Metered operations on Datahike](room-recovery.md#metered-operations-on-datahike)
- <a id="local-serial-delivery"></a>[Local serial delivery](room-recovery.md#local-serial-delivery)
- <a id="durable-replacement-on-datahike"></a>[Durable replacement on Datahike](room-recovery.md#durable-replacement-on-datahike)
- <a id="recoverable-commands-across-two-datahike-stores"></a>[Recoverable commands across two Datahike stores](room-recovery.md#recoverable-commands-across-two-datahike-stores)
