# Runs

For a walkthrough of a model request and tool call, see the [agent harness](agent-harness.md).

A **Run** is one causally bounded execution by an actor in a Room. It is the
durable answer to: what started, what exact message caused it, who performed it,
what output/activity belongs to it, and how it ended?

The Run kind this page describes is `:agent-turn` (the default of
`run/start!`). One such Run spans every model round, tool call, same-thread
steer, and model switch needed to handle one trigger. Other subsystems admit
Runs of their own kinds: a hired agent task is `:agent-task`
(`dvergr.agent.program`), a job is a `:workflow` or `:experiment` Run of its
room (`dvergr.jobs`), and a conversation episode is an `:episode` Run of its
experiment room (`dvergr.agent.conversation`). A Run is not a Room, Thread, actor identity, model request, UI spinner,
or private copy of the transcript.

```text
trigger message
└── agent-turn Run
    ├── model round
    ├── tool activity
    ├── model round
    └── output message
```

Structural child admission, physical return and durable settlement evidence are
specified in [Native Run families](design/native-run-family.md). Parent settlement
waits for its admitted children and publication edges; terminal execution status
alone is not that acknowledgement.

A hired LLM Run opens its private working conversation with the system
instructions and task together. The model also sees earlier messages on a
follow-up. Those stay in their original Run. Resuming a checkpoint restores
its captured prefix directly.

When private chat persistence is enabled, the two opening messages share
one Datahike transaction. A retry reuses both message IDs. After two failed
attempts the in-memory dead-letter buffer holds the pair for inspection.
The Run can continue with its working conversation. The buffer is bounded
and does not survive restart. The room trigger, funding and checkpoints
have separate durability rules.

## Durable shape

```clojure
{:run/id         #uuid "..."
 :run/kind       :agent-turn
 :run/room       :research
 :run/actor      :researcher
 :run/trigger    trigger-message-id
 :run/parent     parent-run-id       ; optional explicit spawning/containment
 :run/status     :running
 :run/created-at instant
 :run/started-at instant
 :run/updated-at instant
 :run/ended-at   instant}            ; terminal only
```

The trigger is the canonical causal and topical link. Its
`:message/thread-root-id` determines the Run's Thread; Run rows do not duplicate
thread identity. When an output message from one Run triggers another agent, its
typed `:message/run-id` remains available through the trigger as a causal edge;
it does not become `:run/parent`. Parent is reserved for explicit structural
spawning/containment, which stays meaningful across fork/join and multi-input
workflows.

Output and `:_activity` messages carry `:message/run-id`. Activity messages also
reply to the trigger and preserve its thread root. Clients can therefore query
by Thread, by Run, or combine both without chronological heuristics.

Admission is durability-first: a Run is neither executed nor published to live
subscribers unless its initial row is stored. Likewise, `:run/finished` is
published only after the terminal projection is durable. When a turn returns a
visible reply, the Room persists that correlated output before the Run becomes
`:completed`, so a finished event is a safe query frontier for clients.

Durable statuses currently are:

| Status | Meaning |
|---|---|
| `:running` | The execution was admitted and may have a live handle. |
| `:waiting` | It stopped at a resumable product boundary, such as budget exhaustion or attention suspension. |
| `:completed` | It ended successfully, with or without a visible reply. |
| `:failed` | The turn failed or stopped without progress, its reply could not be posted, or its process stopped while it ran. |
| `:cancelled` | The executor acknowledged cancellation. |

A terminal or waiting row may carry `:run/reason` (and `:run/error` for a
failure). The reasons an `:agent-turn` Run ends with (`dvergr.discourse.llm`,
`dvergr.agent.run`):

| Status | `:run/reason` | When |
|---|---|---|
| `:completed` | none | The reply was posted, or the turn ended without one. |
| `:completed` | `:silent` | The reply opted for silence (`[SKIP]`, `[NO_REPLY]`, blank; `dvergr.discourse.enrichment/with-silence`). |
| `:completed` | `:withheld` | A wrapper dropped the reply without giving a reason. |
| `:completed` | another keyword | A wrapper dropped the reply and named its own reason (`withhold-reply!`). |
| `:waiting` | `:budget-exhausted`, `:attention-suspended` | The turn stopped at a resumable boundary, also when it posted a reply. |
| `:waiting` | `:speaker-paused` | The listener or its verified SCI speaker paused at an exchange boundary. Intermediate text is withheld even when a late charge changes the reason to `:budget-exhausted`. |
| `:failed` | `:error` | An exchange returned `:error` or an invalid result, or the turn or its handler threw. |
| `:failed` | `:context-limit` | The estimated request could not fit the model window. |
| `:failed` | `:runtime-initialization-failed` | Preparing the LLM Run's context, tools or model inputs failed before the turn began. The hirer receives the same reason as the Run row. The underlying exception stays with the host. |
| `:failed` | `:repeated-tool-call` | The turn repeated identical tool calls and results without progress. No placeholder is posted as an answer. |
| `:failed` | `:cleanup-error` | The listener session could not close. A pending answer is withheld. |
| `:failed` | `:reply-emission-failed` | Posting the reply failed. |
| `:failed` | `:orphaned` | The process stopped while the Run was running (see below). |
| `:cancelled` | `:cancel-requested` | The turn was cancelled (`cancel-run!`, `cancel-room-turn!`). |
| `:cancelled` | `:participant-left` | The agent left the room mid-turn. |

The repeated-tool guard returns an explicit stopped outcome from
`dvergr.chat.agent/run-agent-turn!`. Both native programs and room participants
retain its fixed reason and diagnostic as a failed Run. The model response that
triggered the guard was measured and remains accounted; required-output nudging
does not restart it. A genuine final answer with no output is different from a
controlled stop. Completion is still an execution outcome; the verifier decides
whether the task succeeded. Existing receipts are not reinterpreted.

`:cancelling` exists only in the live snapshot between request and
acknowledgement. A durable `:running` row after process loss means unfinished,
not that work is still live: when the daemon loads its durable Rooms again,
before a Room admits work, `run/reconcile-orphaned-runs!` fails every `:running` Run no live
execution owns, with reason `:orphaned`. `:waiting` Runs are left as they are.
Targeted cancellation uses a private per-Run token. It does not cancel or poison
the actor's reusable ChatContext, so a later Run by the same actor can proceed.

`:waiting` currently means this execution stopped at a resumable product
boundary; it is no longer live and therefore does not appear in `active-runs`.
A later message starts a new Run. A `:waiting` Run holds no checkpoint; a
`:failed` or `:cancelled` LLM Run that holds one can be resumed on request
(`program/resume!`, the `run_resume` op): the resume is a new Run whose cause
is the old one ([Resuming a Run](#resuming-a-run)).

## Where a Run is recorded and funded

A Run is recorded in the control room of the room it was hired in
([worlds-and-forks.md](worlds-and-forks.md#two-planes-work-and-evidence)):
the room itself, or for a `:ctx` fork room, a workspace or a Run world, the
room its fork chain started from (`dvergr.room.evidence/control-room`). Its
record, its wallet and allocation, its checkpoints, its Attempts and Reviews
and its trigger and output messages are written there, on the main line of
that room's store, never in a fork's branch. `:run/world` is the world the
Run executes in, a fork below the room it was hired in, and tags the record
with it; `:run/room` is the room it was hired and admitted in.

- **Views.** `run/runs` and `run/run` of a fork room show the Runs whose
  world is the fork or a fork below it; the control room's view shows every
  Run of its plane, the forks' tagged by `:run/world`. A Run of a fork stays
  in that view after the fork merged or was discarded, terminal (A3). A Run
  is admitted in the room it was hired in, so a fork's close cancels and
  drains the Runs hired in it, and `program/cancel!` there cancels them.
- **Funding.** A top-level Run with `:resources` is funded from what the room
  it was hired in funds its Runs from (`dvergr.resource/funding-wallet`): a
  room's root wallet; a granted fork's grant (A5); the control room's root
  wallet for a fork without a grant. A fork of a granted fork without a grant
  of its own funds no Run (`:dvergr.resource/unfunded-world`). A child is
  funded from its parent Run's wallet as everywhere. The wallet is on the
  control room's ledger and returns there when the Run ends.
  A host using `program/hire-in!` can instead pass
  `:allocation {:money-governed? true :draw-from [(resource/funding-wallet room)]}`
  in host options and omit initial resources. Both direct and setup hires
  then own an initially empty wallet. Each reservation checks the funding
  chain before dispatch. The program or default budget still applies.
  Settlement returns the unused money and seals the wallet. A fixed grant
  alone already bounds spending, so callers need no matching program budget.
- **Settlement.** A fork's merge refuses a delta that carries Run records or
  any other evidence (A4), so merging a fork neither brings nor reverts a Run
  record.
- **Restart.** A Run a stopped process left `:running` is failed `:orphaned`
  when its control room opens again, a fork's Runs included, and recorded
  `:discarded`: its world did not survive the stop.

## Operation ids

An operation that starts work may be named by an id its caller chooses, so
that repeating it is safe (`dvergr.room.operation`): `jobs/start!` (with
`:op-args`, the work described as data), `program/hire!`/`hire-in!` and
`runner/run!` take `:op-id`, and
the `catalog_benchmark` and `catalog_start` ops take `op-id`
([mcp.md](mcp.md)). Without one, nothing changes: the operation runs as one
no one else can name, and nothing is recorded for it.

- **Record.** The control room of the room the operation names keeps
  `(room, op-id) → {kind, args hash, status, the Run it starts}`, admitted
  by one write that succeeds only while the id is absent in that room. The
  write carries a token its caller drew: the caller whose token the record
  holds runs the operation, also when its write was not acknowledged. An id
  names one operation of its room; in another room it is another one.
- **Arguments.** What identifies the call: a job's descriptor (room, kind,
  owner, parent, observation, callbacks) and its `:op-args`; a hire's agent,
  AgentDef, task and options and what the host gives it (experiment
  capabilities by reference, delegation policy, operations, allocation, checkpoints or
  bases, a resume, the reviewed speaker source, the protocol by its ref);
  an experiment run's ExperimentDef inputs, its capabilities by reference
  and the settings that change how it runs (the Claude Code CLI, its
  environment, by hash, and context note, the preflight's budget and
  stratum function, retries, funding including the judge allowance); an op's arguments and principal. A function
  among them (a job's `:finish`, `:reason-of`, `:before-finish` or
  `:settled`, a preflight's stratum function, a world preparer) counts by
  a stable name: a var (`#'my.ns/f`) or `(dvergr.room.operation/named ref
  f)`; an unnamed one is refused (`:dvergr.room.operation/unidentified-fn`),
  since two functions must not read as the same call.
- **One writer.** A home has one writer (its lock), so an admitted
  operation runs in that process or nowhere. In the process, callers of
  one operation are ordered by what keeps its record (the store's
  connection: two store values over one connection, such as one that
  resolves lazily and one that does not, order them as one). The caller
  registers its token before writing. As soon as the admission is visible,
  a matching live token identifies the start in progress. A retry has a
  fresh token and cannot revive an abandoned start. A record that is admitted,
  has neither a Run nor an outcome, and that no caller of this process
  runs, was left by a process that stopped: it reads `:failed`, reason
  `:orphaned`.
- **Repeat.** The same id with the same kind and arguments joins: while the
  first call is starting it, the repeat waits for it; then, and after the
  operation ended, it is answered from the record and never starts anything
  (a job: the same job, or the Run its resume chain ends in; a hire: the record, whose `:run/id` is the Run; an
  experiment run: the first call's result while it runs, then what the
  record kept, including the funding summary and any unfunded cells).
  The same id with other arguments is refused
  (`:dvergr.room.operation/op-conflict`).
- **Outcome.** An operation that starts a Run records the Run's id at
  admission, before the Run starts, and its status is the Run's (at the end
  of its resume chain): `:running`, `:waiting` with the Run's reason (a
  budget or attention boundary; a restart leaves it waiting), or how it
  ended. So a restart's reconciliation is the operation's
  outcome: a Run the stopped process left running is failed `:orphaned`
  (Restart, above), and so is the operation; one admitted whose Run never
  started reads `:failed`, reason `:orphaned`, and is not run again under
  its id. An operation without a Run (`runner/run!`) records its outcome
  when it ends. `dvergr.room.operation/status` and the `op_status` op read
  it.
- **Who reads it.** Each record keeps, from its admission, who may read it
  (`:operation/authz`): an operation that starts a Run, who may read that
  job (its owner and room, also before or without the job); a host
  operation without a Run (`runner/run!`), who may administer the home.
  `op_status` decides on that record.

## Durable evidence within a model step

A private conversation can write the assistant message and its usage rows
together once the model dispatch has settled. The writer adds those rows to
the current chat total in the same transaction. That total reports usage.
The wallet remains the authority for spending. An unsettled answer still
records usage before a separate debit. A room fold leaves durable message
publication to the bus.

Each tool records its start before execution. Earlier calls finish before
the next tool starts. The last completion can share a transaction with
the ordered result messages. If a tool throws, its error is recorded
immediately. Cancellation still supplies a result for each skipped call.

These groups reduce writes. They do not define a new recovery protocol.
If a combined write fails without a visible receipt, usage is still required,
tool analytics remain best effort, and messages use the usual retry and
dead-letter policy. Retrying persistence never runs a tool or model again.
Room publication, the checkpoint between steps and the terminal Run receipt
remain separate.

## How a turn ends

Cancellation and failed exchanges suppress intermediate assistant text
from earlier rounds. Previously a listener could answer with that text
after `:error` and settle as completed. A failed exchange now records a
non-triggering activity row. Tool activity already recorded remains visible.
A resumed hire starts its activity count after the restored conversation,
so only new calls are attributed to the successor.
When a turn stops at a resumable boundary, posting or withholding its
reply preserves the waiting reason. Silence and withholding complete an
otherwise successful turn. A failed post still fails the Run.

A [listener session](room-cookbook.md#exercising-the-sci-speaker)
opens lazily once per Run. Closing it is host work. The default task owner
can register `:before-finish` for cleanup after join and before the durable
end. Only the winning finisher invokes this function. A retry of the
durable write never repeats cleanup. A custom `:on-joined` owner takes
responsibility for its own cleanup instead.

The handler of an LLM agent owns its turn's Run, but its reply passes through
wrappers it does not know (silence filters, reply gating). So the Run is
finished through a *reply obligation* (`dvergr.discourse`):

- `reply-obligation!` registers one for the running handler, with callbacks for
  a posted reply (`:on-emitted`), a failed post (`:on-failed`) and a dropped
  reply (`:on-dropped`, with a reason);
- `carry-obligation` marks the reply that settles it;
- `withhold-reply!` is what a wrapper calls when it drops a reply, so its reason
  (e.g. `:silent`) reaches the Run;
- `release-obligation!` takes it back when the handler finishes the Run itself.

The participant settles every obligation exactly once. One still open when the
handler ends is settled as `:withheld`, as `:handler-failed` when the handler
threw, and as `:abandoned` when the participant left; the table above shows the
Run status each becomes.

## Resuming a Run

A [programmed hire](room-cookbook.md#programming-a-bounded-hire) can
stop at a durable gap with `:cancelled` and `:speaker-paused`. Pass
the same reviewed `:speaker-source` to `resume!`. Missing or changed
source is refused before the claim. The successor uses the next absolute
step and a fresh allocation under the usual funding rules. A waiting
listener follows its own inbox lifecycle.

The host writes the gap **before** asking the speaker. A crash or invalid
decision can therefore leave a checkpoint with no decision. No further
exchange starts automatically. An explicit host `resume!` authorizes the
next step from that checkpoint, including when the speaker paused or
failed to answer. It does not repeat the previous decision. Enforce
mandatory stops in host admission policy.

Version 1 checkpoints remain readable. After the host issues a required
output reminder it writes version 2 with `:checkpoint/outputs-nudged?`
set to true. The successor cannot spend another call on that reminder.
Older hosts cannot resume these version 2 records.

An LLM Run checkpoints itself between model steps; a stopped Run that holds a checkpoint can
be continued as a new Run, its successor (`program/resume!`, the `run_resume` op). The
checkpoint is dvergr's own record (`dvergr.agent.checkpoint`).

- **The record.** After each model step that continues, the Run's task writes, as host work,
  one EDN record onto its own row (`:run/checkpoint`): the step, the AgentDef the loop runs,
  the task, the limits its hire set (`:checkpoint/limits`), the captured conversation (a
  GC-tracked artifact, `:run/conversation-ref`) and one base per store. Its id is the content
  hash of the record. `:checkpoint/run` names the Run that produced it and never changes.
  Only LLM Runs whose control store is Datahike write one. A gap is skipped while the Run's
  family holds a child admission, when a store has no exact base, when the conversation is
  over the capture's bounds (`:too-large`) or when the host byte pool has no room for it
  (`:memory-budget`); the row then keeps its previous record. A failed write is logged and
  costs resumability, never progress.
- **The captured conversation.** An EDN envelope (`dvergr.agent.conversation-capture`,
  version 2) with the messages, the definitions of the tools they call, and `:texts`. A
  `:message/content` or `:message/reasoning` string may be replaced by a typed reference
  `{:text/ref id :text/bytes n}` to its own blob, the string's exact UTF-8 bytes; `:texts`
  lists exactly the references used, once each, sorted. Every such string of at least
  4096 UTF-8 bytes is externalized; if what stays inline is still over the envelope's
  budget (6 bytes per character, 2 MiB), the remaining ones of at least 256 bytes follow,
  largest first, ties in message order. The choice depends only on the conversation, so an
  unchanged text keeps its id; a per-Run identity cache (holding only the last gap's texts)
  saves hashing it again. Tool inputs stay inline, and a conversation over the inline
  budget is skipped. Bounds, checked before anything is encoded: 64 MiB of unique text
  bytes and per text, 8192 references, 128 MiB of text once every reference is
  substituted. A gap reserves its bytes from the host pool (`dvergr.runtime.byte-pool`,
  256 MiB) first.
- **Text roots.** The row roots the texts its envelope references under
  `:run/conversation-text-refs`, beside `:run/conversation-ref`. The checkpoint transaction
  makes that set exactly the new envelope's texts (adding the new, retracting the gone)
  under the same compare-and-set on the current record, so a text a later gap pruned is
  collectable. A text the row already roots is not written again: the transaction refuses
  unless it is still rooted then, and the write is published again in full. The claim moves
  the whole set to the successor, a release and the `:completed`/`:waiting` write retract
  it, and a plain Run write cannot name it. The writes are published under one GC guard
  that lasts until the transaction commits.
- **Restoring it.** The loader reads the envelope with its bound, checks the text list
  against the bounds and the row's roots, reserves 3 bytes per text byte from the host pool
  (waiting at most 30 s), reads each text at its declared length (verifying its hash,
  exact length and UTF-8), substitutes them, and checks the messages' shape, fields and
  tool boundaries. Records written before version 2 (every string inline) are read as they
  were; every new gap writes version 2.
- **Bases.** A store the Run world branched: a Datahike store's physical commit, a
  Geschichte workspace's checkpoint origin (worktree and index included, uncommitted files
  too), a Git worktree's head only when clean (porcelain with `--ignore-submodules=none`, no
  assume-unchanged or skip-worktree entry, no submodule off its gitlink, uninitialized or in
  conflict). A store it did not branch keeps the base the fork recorded. A Datahike store
  without its commit graph has no exact base. The bases of one record are each exact; they
  are not a consistent cut across stores.
- **Pins.** Before the record is written, each base the control Room may write is pinned on
  the durable Room's store: a branch `dvergr-checkpoint.<room>.<producer>.<id>` (Datahike at
  the commit, Geschichte at the origin) or a ref `refs/dvergr-checkpoint/…` (Git). Pinning is
  idempotent by comparing heads. A committed write deletes the superseded record's pins.
  Boot's orphan-branch cleanup keeps pins.
- **Who holds it.** One row holds a record. `:completed` and `:waiting` Runs release theirs
  at that write; `:failed` and `:cancelled` Runs keep it. The loader accepts a record held by
  its producer or by a `:run/resumes` descendant whose links the predecessors confirm.
- **Resume.** `resume!` follows `:run/resumed-by` to the chain's last Run and checks, writing
  nothing: not live (`::run-live`), `:failed` or `:cancelled` (`::run-not-stopped`, also for
  completed and waiting Runs), holds a record (`::no-checkpoint`, also legacy rows), an LLM
  agent-task Run that is not single-use (`::resume-denied`). Then it loads and validates the
  record, works out the funding, and preflights every base read-only on the durable store
  (`::checkpoint-systems-changed` when the world parent no longer holds a system,
  `::checkpoint-unavailable` when a base no longer loads). The hire path then admits the
  successor by the claim: one transaction admits it (`:run/resumes`, caused by the
  predecessor) and moves the record onto it, setting the predecessor's `:run/resumed-by`
  once. A concurrent second claim is refused (`::already-resumed`). The successor keeps the
  predecessor's parent, settlement policy, role and hire limits (the step bound counts the
  chain's steps); its world forks the world parent at the record's bases; its conversation is
  the captured one, system prompt included (its inputs id names that prompt); its steps
  count on from the record's. A child Run resumes only while its parent admits children.
- **Authority.** A successor's authority is at most its predecessor's. A Run with a host
  capability scope (`:experiment-capabilities`; none means the whole host catalog) or a
  deadline writes version 4 records with `:checkpoint/authority`: the scope's refs by kind
  (`:capability-refs`) and the deadline as epoch ms (`:deadline-at`). `resume!` then requires
  a scope offering no ref the record lacks (`::capabilities-required`,
  `::capabilities-widened`) and gives the successor the earlier of the caller's
  `:deadline-nanos` and the recorded deadline; a recorded deadline that passed refuses the
  resume (`::deadline-passed`). Both are checked before anything is written. A record
  without authority (an unscoped Run with no deadline, or a record written before
  version 4) leaves the caller's options as given.
- **After the claim.** A successor that fails (trigger post, allocation, spawn, a base lost
  after the preflight, a crash) holds the record and is resumed in turn. A lost claim
  acknowledgement leaves a `:running` successor that the Room's next opening fails
  (`:orphaned`).
- **Funding.** The predecessor's wallet sealed at its end (or at the ledger's recovery) and
  returned its remainder to its grant source. The successor is an ordinary allocation from
  that source (the parent Run's wallet or the Room root), by default asking for what the
  seal of the nearest allocated Run of the chain returned: `::wallet-not-sealed` while that
  close is pending, `::nothing-left` for a seal without a return. `:resources` replace the
  default. The request is not a reservation; a refused allocation fails the successor, which
  then holds the record. The chat budget is `min(configured, wallet)` as for any Run.
- **Merge-back.** A resumed `:automatic` world merges like any Run world. Every `:ctx` merge,
  forced ones too, first checks that each Datahike store the fork branched still has a merge
  base with the parent (`discourse/merge-room`'s layer precheck); otherwise it is refused
  (`:dvergr.substrate.systems/merge-base-lost`, nothing written) and an automatic settlement
  keeps the world for review with that reason.
- **Sweep and expiry.** `checkpoint/sweep-pins!` deletes pins no record names: at boot after
  the fork-row cleanup and at the start of each storage-GC sweep (not on a dry run). It
  releases first, when given a cutoff, the records of `:failed`/`:cancelled` Runs that ended
  before it (boot and GC pass the `:gc :retention-days` cutoff, also with storage collection
  off), lists the pins of the durable Rooms' writable stores, snapshots the live Runs, reads
  each control Room's inventory from one database value (held id, holder, status, ended-at),
  and deletes a pin only when its Room has an inventory without its id and its producer is
  not live. A Room whose inventory cannot be read keeps its pins.
- **Host only.** Resume and the checkpoint operations (`write!`, `pin!`, `unpin!`,
  `preflight!`, `sweep-pins!`, `room-inventory`, `exact-bases`) refuse inside a body.
- **Not restored.** The engine continuation (the step a Run stopped in is redone; its
  `:once` effects are the caller's to reconcile, `run_resume`'s doc says so), the SCI heap,
  systems registered after the checkpoint (they start at the parent's state), protocol Runs
  (not resumable).
- **Open.** A storage collection that cuts room history (D15) would remove merge bases;
  clamping such a cut to the oldest base a held record or an open fork needs comes with
  that change. Room stores are collected at epoch today, so the check never fires. Until
  then the room's history also keeps a superseded or released record's conversation and
  texts reachable: the roots decide what the current rows hold, and the bytes become
  collectable once history is cut.

### Test conversation capture across a restart

Run the capture probe from the repository root. Use a fresh file store and the same
config and Run UUID for both commands. Let the write JVM exit before running the read
command, which verifies the restored messages and checkpoint after garbage collection.

```sh
probe_dir=$(mktemp -d)
store_id=$(uuidgen)
run_id=$(uuidgen)
config="{:store {:backend :file :path \"$probe_dir/db\" :id #uuid \"$store_id\"} :schema-flexibility :write :keep-history? false}"
probe_alias='{:aliases {:capture-probe {:main-opts ["-m" "dvergr.agent.conversation-capture-restart-probe"]}}}'
clojure -Sdeps "$probe_alias" -M:test:capture-probe write "$config" "$run_id"
clojure -Sdeps "$probe_alias" -M:test:capture-probe read "$config" "$run_id"
```

## Runs in a workspace

A hired Run's world is a fork of the world that hired it, settled once when the
Run ends ([Execution and world settlement](agent-programs.md#execution-and-world-settlement)).
What its code defines lives in that world's interpreter and ends with it. A
**workspace** (`dvergr.agent.workspace`) is a fork that one actor holds across
Runs: a `:ctx` fork of a Room holding the actor's REPL session (an SCI
interpreter registered in the fork's world) and the fork's branched stores. An
actor may hold several workspaces in a Room, one of them its default.

```clojure
(require '[dvergr.agent.program :as program]
         '[dvergr.agent.workspace :as workspace])

(def ws (workspace/open! room :analyst))   ; or (workspace/default! room :analyst)
@(program/hire! room team :analyst {:task t1 :workspace (:workspace/id ws)})
@(program/hire! room team :analyst {:task t2 :workspace (:workspace/id ws)}) ; sees t1's defs
(workspace/adopt! ws)                       ; a reviewed merge of its stores into the Room
```

A Run in a workspace is a transaction on it:

| The Run | The workspace |
|---|---|
| starts | is reserved for it; the Run's world forks it with a copy of the session (`dvergr.agent.room-context/fork-plan` `{:copy #{key}}`), so the Run's code sees what the Runs before it defined |
| completes | moves forward: the Run world's stores merge into it, and the Run's session replaces its session |
| fails or is cancelled | is unchanged: the Run's world is discarded |
| waits, or its world is retained for review | stays reserved while that world is open; settling the world through `dvergr.rooms.forks` ends the reservation, and only a completed Run moves the session |

`hire!` (host and SCI `agent/hire!`) takes `:workspace`, a workspace id or
`:default`: the hired agent's default workspace in the Room, opened when it
has none. A workspace runs only its owner's agent (`::workspace/not-owner`) and
belongs to the Room that records its Runs. Its Runs settle `:automatic` (the
default) or `:discard`. A second hire while a Run is active in the workspace is
refused (`::workspace/busy`); concurrency comes from holding more workspaces.
`resume!` with `:workspace` continues a stopped Run there, with the session the
workspace holds: the stopped Run's own session was discarded with its world.

A session is copied from Run to Run. Values that are only memory, like a date, a
seeded `Random` or a `StringWriter`, are copied with it. What cannot be copied, such
as an open reader, ends with the Run that made it: the next Run finds a note in its
place. It never fails the Run (`dvergr.sci.fork`).

**Fast-forward.** One active Run per workspace means nothing else moves the
workspace while its Run runs, so the merge has the workspace's head as its base.
It is also checked. At the reservation the workspace's stores are branched and
its state token taken (`dvergr.rooms.forks/state-token`: every store's snapshot
id and the uncommitted files). The merge's precheck runs on the stopped Run
world before any store is written; when the token or the session differ it
refuses with `::workspace/moved`, writes nothing and retains the Run's world
for review. The session then moves by a compare-and-set on the interpreter
registry (`dvergr.sandbox.interpreters/replace!`), refused when the workspace's
session is no longer the one the Run copied.

**Authority.** The owner's authority is given when the workspace is opened
(`:experiment-capabilities`, `:delegation-policy`, `:operations`); the
initiator's is the hire's host options. A Run in the workspace gets their
intersection: delegation policies intersect
(`dvergr.agent.authority/intersect-policies`), a capability scope the initiator
supplies may offer no ref the owner's lacks (`::program/capabilities-widened`)
and without one the owner's applies, and the owner's `:operations` derives a
room-effect table for this Run, narrowed to the operation keys the initiator
names. That table is installed on the Run's world, never on the workspace or a
fork of it, and revoked when the Run's cleanups run.

**What a session keeps.** Each Run sets its sandbox up again in its fork of
the session, so the namespaces it installs act in that Run's world, with that
Run's authority. The session is one SCI lineage, and a lineage keeps every
Var, volatile and namespace it ever registered, with its value, for as long as
it lives; each fork copies them. So the setup registers no new Var per Run
(host libraries such as malli are mirrored once, as built-in Vars every
interpreter shares; namespaces of plain functions are installed with
`sci/add-namespace!`, never `sci/merge-opts`, which re-initialises the
environment and, up to SCI 0.15.60-replikativ.3, re-creates
`clojure.core/global-hierarchy` and `*loaded-libs*`), and nothing it installs
holds the Run's context or its Room: the session after a Run keeps no earlier
Run. In a storeless Room the Run's work database (its Run trace database,
`dvergr.room.run-traces/scratch-connection`) is created when the Run first
reads it.

**Laws.**

- W1: a failed or cancelled Run changes nothing in its workspace.
- W2: after a completed Run the workspace has the Run world's final stores and
  session; the next Run continues from them.
- W3: at most one active Run per workspace.
- W4: a Run's authority never exceeds its workspace owner's and its initiator's.
- W5: interpreters never merge: adoption merges a workspace's stores into its
  Room, the Room's session and other workspaces' keep their own heaps, and the
  adopted workspace's session ends with it.

`dvergr.agent.workspace-test` checks each law, for SCI and model Runs and for
the SCI `agent/hire!` path; `dvergr.laws.programs-test` checks W1–W3 and W5
over generated programs ([testing.md](testing.md#laws-over-generated-programs)).

A workspace's Runs are recorded in its Room's control room and granted
`:resources` like any Run hired in the Room ([Where a Run is recorded and
funded](#where-a-run-is-recorded-and-funded)).

A workspace's session starts with its first Run that has one (an `:sci` or
`:llm` program). Inspecting it (`workspace/interpreter`) is not running code in
it: code runs there only through a Run. Workspaces are process-local, like the
interpreters they hold: a daemon restart ends them, and their forks are cleaned
at boot like every unsettled fork. Transient Spindel state of a Run's world
outside its registered systems and its session does not settle, as for every
Run.

## Processes: checkpoints and directives

A process (the record `dvergr.agent.process.Proc`, named so it does not collide with
`java.lang.Process`) wraps long-running work so a manager (the user at the REPL, or
the agent looking at its own running processes) can inspect it, and the work can wait at a
checkpoint for a decision: continue (after running effects), or abort. Two-state ("running
or killed") is the wrong model for agentic work: a timeout may better check in, and a worker
over budget may better get more budget than fail. A process is not a Run; it lives in the
chat-ctx of the agent whose work it tracks.

- A `clojure_eval` in a chat's SCI session registers a tracked process.
  An `:abort` directive marks it aborted. The evaluator polls this status
  and the enclosing turn's cancellation flag. This is cooperative, so
  marking the process aborted does not prove evaluation has exited.
- At budget exhaustion the listener records a process with status
  `:awaiting-decision` and ends the turn. Raise the budget and send a new
  message to continue. No worker waits for the human decision.
- `->process` runs a body on a host worker. Its `checkpoint!` can block
  that worker until a directive or the grace timeout. `register!` tracks
  work owned elsewhere and starts no worker.

- **Checkpoint**: a call inside the body that snapshots state and waits for a directive.
- **Directive**: data that says whether the process resumes, aborts, or runs effects first.
- **Effect**: a change to the chat-ctx (extend the budget, inject a message) applied before
  the process resumes.

```clojure
{:type :continue
 :effects [{:op :extend-budget  :dollars 0.5}
           {:op :inject-message :role :system :content "Focus on …"}]}

{:type :abort :reason "user pressed esc"}
```

`directive!` runs the effects against the chat-ctx *before* delivering the directive (a
latch the body waits on), so by the time `checkpoint!` returns the chat-ctx is already in the
new state. `run-effect!` is a multimethod (`[chat-ctx op]`); unknown ops are logged and
skipped, never crash the process.

| Op | Implementation | Use |
|---|---|---|
| `:extend-budget` `{:dollars N}` | `swap!` on the chat-ctx's `:budget-signal` | "Keep going, here's more money" |
| `:inject-message` `{:role :content}` | `chat-ctx/add-message!` | "Refocus on …" |

Sugar types desugar to `:continue` with one effect: `{:type :extend-budget :dollars 0.5}`,
`{:type :refocus :hint "…"}` (a system message). The `:swap-model` and `:set-temperature`
sugar types desugar to ops that land on the `:default` method and are skipped.

Defaults: if no directive arrives within `:grace-ms` (5000) after a checkpoint,
`checkpoint!` returns `{:type :continue :effects-applied []}` and the process keeps going.
The first directive wins; later `directive!` calls return `:already-decided`.

```
        :running ──── checkpoint! ───► :awaiting-decision
            ▲                                 │
            │   directive! (effects ran)      │
            └─────────────────────────────────┤
                                              │ :abort
                                              ▼
                                         :aborted
            :running ──── body returns ──► :completed
```

`:completed` and `:aborted` are terminal. Nothing removes a terminated process from the
registry until its world completes.

```clojure
;; create + register; the 0-arity body runs on a host worker
(->process chat-ctx {:description "Vár turn"          ; required
                     :id (random-uuid) :grace-ms 5000  ; optional
                     :on-complete (fn [result]) :on-abort (fn [reason])}
           (fn [] … (checkpoint! {:state {:elapsed-ms 30000} :description "still computing"}) …))
;; checkpoint! → {:type :continue :effects-applied [...]}, or throws CancellationException on abort

(register! chat-ctx {:description "…"})   ; tracking only: the owner polls (aborted? proc)

(directive! chat-ctx process-id {:type :continue :effects [...]})
;; → :delivered | :already-decided | :no-such-process
(snapshot process)          ; latest progress value
(list-processes chat-ctx)   ; vector of snapshots
```

The [process registry](../src/dvergr/agent/process.clj) lives on the host.
The chat context selects its world. A fork has its own registry and inherits
no live processes. World completion removes the registry.

### Inspect processes

- **SCI sandbox**: `(processes/list)`, `(processes/snapshot pid)`,
  `(processes/directive! pid dir)` (`ns-io/add-process-ns!`, installed with each chat's
  sandbox), so an agent can see and direct its own running processes from `clojure_eval`. A
  directive that extends a budget is refused there: a budget is extended by whoever gave it.
- **Vár's prompt** (`resources/agents/var.md`) tells her about `(processes/list)`.

## REPL use

The most common operations are re-exported from `dvergr.core` and the REPL
client:

```clojure
(require '[dvergr.core :as d])

(d/active-runs)                 ; every live Run
(d/active-runs :research)       ; one runtime Room id
(d/runs room)                   ; recent durable Runs, newest first
(d/runs room {:actor :researcher :status :failed :limit 20})
(d/run room run-id)             ; one durable Run
(d/cancel-run! run-id)          ; targeted cooperative cancellation
```

Lifecycle subscription emits one atomic initial frontier followed by changes:

```clojure
(d/watch-runs!
 ::ui
 (fn [{:keys [type run runs]}]
   (case type
     :runs/snapshot       (render-all! runs)
     :run/started         (render! run)
     :run/cancel-requested (render! run)
     :run/finished        (render! run))))

(d/unwatch-runs! ::ui)
```

Snapshots and events contain only serializable Run fields. The live ChatContext,
per-Run cancellation token, Spindel context, provider stream, and SCI context
remain process-local.

The existing room-wide surface remains compatible:

```clojure
(dvergr.agent.turn/room-turn-running? :research)
(dvergr.agent.turn/cancel-room-turn! :research)
```

It is now a projection over active Runs; room-wide cancel delegates to targeted
cancellation for every Run in that Room.

## Host preview and settlement

Before hiring, bind the workspace world (or the seeded parent for a new
workspace) and call `program/preview-llm` with the roster agent and task.
It assembles the initial messages, skills, workspace guide and tool set.
The result includes `:fits?`, `:capacity`, `:estimated-input`, `:output-reserve`,
`:tools` and `:prompt-id`. The ID covers the instructions only. The estimate
uses the turn's history accounting before provider formatting. It reserves
nothing, runs no compaction and cannot predict later tool results. Dispatch
still checks the formatted request and available funds.

For an idempotent hire, read `dvergr.agent.harness/receipt` with the room
and operation ID. It reports the original Run's execution and settlement
separately. `:settled?` indicates a sealed wallet. Inspect `:charged` and
`:accounting` for grants, draws, returns and uncertain spend. A successor
named by `:resumed-as` has its own wallet. In-flight receipts can be partial.

Use `program/cancel!` for live work. After join, a host can call
`harness/abandon-automatic!` with the room and Run ID to release an automatic
hire held after waiting for funds or a failed merge. Discard is repeatable.
Explicit review and deferred publication remain under their own policies.

## UI projection

Simmis and other clients can build active/recent Run cards directly:

```text
researcher · running · 2m 14s
8 correlated activity messages
[Cancel] [Details]
```

Use the live subscription for immediate status and the room store for durable
history. Join `:message/run-id` to `:run/id` for raw activity/output, and join
`:run/trigger` to `:message/id` for Thread membership. Do not infer ownership
from timestamps or assume the final reply is the completion record.

Some neighbouring pieces exist beside the Run row rather than in it: each Run
has its own conserved wallet (`dvergr.resource/run-wallet-id`), a stopped Run can
be resumed from its checkpoint ([Resuming a Run](#resuming-a-run)), and the sandbox
effect boundary keeps receipts and can answer effects from a recording
([effects.md](effects.md)). An ordinary Run's receipts are held in memory; an
evaluated Attempt stores its world's receipts as an effect-log artifact linked
from the Attempt (`dvergr.agent.evaluation`). Not built: a durable receipt log
for every Run, retrying a failed Run (a new
trigger or a resume starts a new Run), and replaying a Run's external effects.
These can extend the stable Run identity without replacing it.

## Explicit Claude text execution

An LLM AgentDef may select `:execution-mode :text` in `:agent/program` when
its model policy uses `:claude-code`. Dvergr keeps its SCI/model-step loop;
the CLI only returns text and proposed tool calls. A working room and an
installed MCP relay cannot change explicit text mode into the CLI's own agent
loop. Omitted mode retains the existing behavior.

For a finite benchmark cell, add `:single-use? true`, disable compaction with
`:auto-compact? false`, and grant exactly one `"cli-run-admission"` resource.
The trusted host must install and explicitly fund that unit. Initialization
consumes the admission before model execution. Each physical entry uses a new
atomic debit, so a duplicate entry cannot reuse an idempotent charge. These
Runs cannot be resumed; a new task requires a new admission. The bounded model
steps count corrective replies too. This is not internal HTTP-request accounting
or a dollar-spend guarantee, and it does not authorize recursive provider work.

Explicit text mode is also the one Claude Code call a dispatch-governed Run
(`dvergr.resource/model-scope`) may make: the CLI runs once with no agent
loop, so the call is one dispatch, accounted as an HTTP dispatch is
(`dvergr.model.provider/BoundedDirectChat`). Before the CLI starts, a bound of
its cost is reserved: its prompt and system prompt bytes plus
`dispatch/dispatch-overhead-tokens` and each image, and its output limit (the
registry's `:max-output`, or a lower requested `:max-tokens`), which the CLI is
given as `CLAUDE_CODE_MAX_OUTPUT_TOKENS`, at the prices of the model its tokens
are worth when the Run opted into list-price charging. A call refused before
its process starts releases the reservation; a call that returns settles the
usage the CLI reported and returns the rest, and so does a call that failed when
the CLI's report counts all it used (the API answered with an error, or the
model refused); any other outcome forfeits it. The usage is the CLI's
`modelUsage`: every request it made for the call, retries included, by model. A
request it made on another model than the one asked for costs what the CLI says
it cost (`:other-models-microdollars`). A cost beyond the bound is debited from
the wallet, what is left of it. Without `:execution-mode :text` a governed call
is refused (`::claude-code/unbounded-cli-call`): the CLI's MCP agent mode takes
up to 60 model turns in one call, and nothing pins the implicit mode's output
limit.

Every text call starts a new CLI process and gives it the whole conversation,
so the CLI never answers from a history that differs from the Run's. A
conversation that goes on (it has tools or several messages) is sent as one
content block per answer and per everything between two answers, with a
prompt-cache breakpoint on the last. The next call reads from the cache all that
the two have in common and writes only what was added, also after a restart or in
a fork, and an edited history is read up to the edit. A note the harness adds
while a Run goes on (a budget alert, a correction) is sent where it was added,
as `System: …`; in the system prompt it would change the start of every later
call.

Cache writes are kept for an hour and cost twice the input price, reads a tenth
of it. The bound reserves the prompt at the price of a one-hour write.

Explicit text execution currently requires Linux `setsid` and procfs. The CLI
is a trusted inference executable, not an untrusted native-code sandbox. Its
owned process session is stopped before the provider returns; unreadable process
state keeps cleanup pending. Processes deliberately escaping the session are not
supported. The environment is restricted to the existing Claude authentication
configuration plus fixed runtime variables; no agent-selected executable or
environment is accepted. CLI identity and non-secret policy changes invalidate
the admitted policy. Credentials are not included in public provenance.

## Evaluation deadlines and stall diagnosis

An evaluation has one monotonic execution deadline, starting before admission.
Admission, trusted setup, resource allocation and candidate execution consume
that same budget; no transition grants a fresh timeout. An admission timeout
is an infrastructure fault, not a scored model failure. The late admission
remains in the evaluation's cleanup group until any resulting Run is cancelled
and physically joined. A timeout never proves that an external process stopped.

The absolute deadline is host-only supervisor coordination, not an AgentDef,
durable model input or forkable simulation value. Normal workers check it before
physical entry, candidate execution checks again after allocation, and model/tool
cancellation predicates include expiry. Cleanup workers are exempt: their work
must still finish, with the existing cancellation grace period. Verification and
certification follow quiescence and are outside the execution timeout.
The deadline's boundary is the candidate's return: the Run records when its task
had the candidate program's value or failure, on the monotonic clock, against
the deadline (`program/execution`, `:overdue-ms`). A Run that completed with an
overdue return (its timer was processed late) fails certification as a host
fault and discards the uncertified world, even with `:on-limit :verdict`; so
does a Run stopped at its deadline after its candidate had returned in time
(its own output was late). Neither rewrites the durable Run or manufactures a
quality verdict ([evaluation-model.md](evaluation-model.md#what-is-certified)).

For diagnostics, enable debug events `:dvergr.agent.program/worker-stage` and
`:claude-code/lifecycle`. Worker events distinguish entry, publication,
acknowledgement and LLM continuation resumption. CLI events distinguish spawn,
watchdog arming/firing, stdin completion, first stdout line, process exit and
physical cleanup. They contain IDs and monotonic elapsed times, never argv,
authentication, prompt/response content or stderr. They are observational, not
watchdog healing or an alternative completion authority. Compare their timeline
with virtual-thread dumps, cgroup pressure deltas and GC measurements; an idle
snapshot or cumulative pressure counter alone does not diagnose a past stall.

Usage completeness is independent of task quality. A model-quality failure
after successful accounting retains measured usage. Interrupted calls, missing
usage and malformed/post-response accounting failures cannot certify known-zero
cost, even when an earlier step was measured.
