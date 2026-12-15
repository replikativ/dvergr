# Room storage and migration

## Storage upgrades

Use the normal Datahike room store constructor on existing databases. It
installs the chat schema, including the write identity for message batches.
Custom store setup should call `dvergr.chat.schema/ensure-full-schema!`
before writing. Existing messages need no backfill.

Compaction retains the original messages and records covered IDs on the
summary. If `compact!` also returns `:snapshot-id`, use
`(dvergr.chat.compaction/snapshot chat-ctx id)` to read that chat's audit
copy. The store keeps the original messages and summary together in a
referenced artifact so long text stays outside indexed string values.
The reader also accepts legacy inline snapshots. Snapshot publication,
summary persistence and updates to older messages are separate operations.
An audit copy alone cannot prove completion.

For bounded hires, existing version 1 and 2 checkpoints remain readable.
A hire with an explicit delegation policy now writes version 3. It retains
the policy and the output reminder state in the checkpoint digest. Resume
checks the policy against current model routes before claiming the old
checkpoint. An older host will reject version 3. Keep a compatible host
available for those Runs during a rollback. Earlier checkpoints carry no
delegation policy, so review the old execution context before resuming them.

## Choose the recovery record

| Owner | What to retain | What to restore |
|---|---|---|
| Query policy | Reviewed Geschichte reference and Datahike observation journal | Replay accepted observations through the approved revision. |
| Continuous SCI program | Reviewed source matching the digest, committed state and pending obligation | Recreate the interpreter and reissue authority. Verify any uncertain outcome first. |
| Application with its own inbox | Durable domain commands, evidence and acknowledgements | Reconstruct the next head and supply a fresh installation. |
| Bounded model hire | Run checkpoint, conversation, limits and speaker identity | Use [Run resume](runs.md) under a new grant. |

Changing a policy can reinterpret its whole observation history. Replacing
a continuous program migrates a single committed state. Preserve historical
source for replay and use a fresh workflow when changing the meaning of
existing evidence. Both paths use [the portable data codec](../src/dvergr/portable.clj).
For new code see the [cookbook](room-cookbook.md).

## Optional resident journal

Supply `:storage {:conn conn :workflow uuid}` and a non-nil `:revision` to
enable [continuation storage](../src/dvergr/room/continuation.clj) on a
single authoritative Datahike writer. Provide a stable event UUID.
Opening checks the room, actor, source digest and revision. Each input
is claimed before execution. A commit atomically publishes the receipt,
state, position and link to the previous checkpoint. The same input under
the same program returns its saved result. A conflicting input fails.
A fork starts its own workflow with a link to the parent checkpoint.

Keep the input, committed state and result compact. The journal encodes
the entire checkpoint as one EDN string subject to the writer's value
limits. Store large documents separately and pass stable references.
A rejected commit after dispatch leaves the event pending.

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

## Metered operations on Datahike

A trusted host can install [the meter](../src/dvergr/room/meter.clj) with
`(meter/install! conn attrs)`, where `attrs` names the operation UUID and
EDN result attributes. Inside a funded handler use
`(meter/once! attrs {:id id :digest digest :resources costs} perform!)`.
The host chooses a stable operation ID, a UUID digest of the immutable
inputs and the price. Use ledger symbols as strings and strictly positive
BigDecimal amounts so costs compare directly with receipts. The active effect supplies the control room, payer
and optional workflow ticket. Only the synchronous invocation on its
own thread can use this binding. It is a trusted adapter API.

A durable resident binds its active journal generation to funded endpoints
on each activation. The meter checks that ticket on the control room writer.
When the application owns another journal, supply its `:workflow-ticket`
explicitly on the endpoint. A ticket from a different writer cannot authorize
a new dispatch. Without either ticket, serialization is local to one JVM. A successor can call `confirmed` to verify the digest,
original payer and exact consumption receipt before reusing an answer.
`evidence` reads a snapshot and makes no payment claim. An attempt or
debit without an answer requires reconciliation. An admitted late result
may be saved even after replacement. Publishing it still requires the
current owner's journal fence.

## Local serial delivery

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

## Durable replacement on Datahike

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

## Recoverable commands across two Datahike stores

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

## Acceptance exercises

The following conformance examples are in Simmis `4b96787`. Run
from its `runtime` directory with the sibling Dvergr checkout and JDK 22.

| Exercise | Required observation | Command |
|---|---|---|
| Intake and invoice | A lost result commit reuses paid evidence. A stale reviewer cannot adopt. A coalesced view loses no queued revision. | `./resident/run.sh programs` |
| Worker handoff | A new Run with a new grant recovers a saved answer, an uncertain debit and untouched work. | `./resident/intake.sh restart` |
| Coordinator replacement | A missing installation acknowledgement survives a new JVM. The final replay has no work. | `./resident/run.sh team` |
| Inference | Reversing the grader changes suggestions, preserves plans and consumes no provider grant. | `./resident/run.sh programs` |
| Organization | Two generations retain the rejected design and charge the shared deterministic evaluation once. | `./resident/run.sh programs` |

Simmis separates desktop intake observation from assessment.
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
