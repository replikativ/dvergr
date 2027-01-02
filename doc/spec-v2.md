# dvergr on spindel v2: programming-model spec (2026-11-18)

Status: **accepted 2026-11-18** (the proposed answers of §14 are decided). Normative; it supersedes the
documents listed in §13.
Engine terms (world, family, scope, task, computation, source, stream, position, run, handle,
release, completion, join, seal, merge) are those of the spindel v2 spec
(`spindel/docs/engine-spec.md`). This spec does not redefine them. "MUST" is normative; items
marked **[Q n]** refer to the decisions of §14.

Contracts are numbered (O, M, L, R, J, K, F, B, CP, H, E, S); tests cite them. Each contract states what
holds, not how it is implemented; the mechanism column of §12 records the one mechanism allowed.

The [programmable rooms extension](room-programs.md) proposes RP1–RP6
for composing these contracts across durable workflows, inference and review.
It leaves the accepted v2 mechanisms and decisions in force.

---

## 1. Entities and where they live

| Entity | Lives in | Owned by | Ends |
|---|---|---|---|
| Daemon | host (one per process, [Q12]) | the process | `stop!` |
| Control world | its own v2 world | the daemon | daemon stop (release + join) |
| Peer bus | an indexed log in the control world | control world | with it |
| Rooms tree | a signal in the control world | control world | with it |
| Room (top level, `:ctx` fork) | its own v2 world | the room registry (host) holds the Room; the world's root scope owns everything the room runs | close (L2), then store retirement (L6) |
| Room (`:none` fork) | its parent's world | an **owner task** in the parent world | close of the fork or of its parent |
| Participant, listener, relay, message fold, scheduler, clock, facts | tasks/computations in the room's world (or, for a `:none` fork, under its owner task) | the room's owning scope | room close |
| Message | the room's session log and store | the log | never (history) |
| Run | durable row in the control room's store + live entry (host) | its structural parent (Run family, R6) | finish (R1) |
| Turn | an `:agent-turn` Run + the handler task | the participant's task | Run end |
| Job | a durable Run + a process-local owner (host) | the job owner | J1 |
| Wallet | ledger accounts in the room msgs store | the ledger (outside the engine, B1) | return/drop |
| Projection (messages, facts) | a signal/computation in the room's world, read by the host with `observe!`/`value` | the room's scope | room close |
| Stats | host functions over the stores (pure reads, no state) | — | — |

**O1.** Every unit of work dvergr starts is a task or computation **owned** by exactly one scope:
the room world's root scope, a `:none` fork's owner task, a Run's task, or a job owner's world.
No work runs unowned (no bare futures, executors or threads outside `offload`/`blocking`, K4).

**O1a. Host executors.** Besides the engine's own executors, dvergr has exactly these:
- the **host executor** (`dvergr.runtime.host`, virtual threads): host work no task can own, namely
  bookkeeping after a join (`after-join!`: a Run's durable end, a job's cleanup stages, a turn's
  preparation cleanups, which must run even after the room's world is released) and the I/O pumps
  of a process whose owner is a task (stdout/stderr readers). An `on-joined` callback runs on the
  world's processing thread and only hands work to this executor;
- the **bus committer** (virtual threads, never interrupted, M1);
- one **egress sender** per venue (ordered outbound sends).

The memory meter (`dvergr.runtime.memory`, §7a) uses the host executor too. It counts for the whole
process, so its work belongs to no room: it settles the counts after a collection of the JVM, and
measures a room once more, within five seconds, after code ended near the limit. It keeps numbers,
no room or world, and skips a room that has closed. The JVM calls it after a collection and when an
interpreter has become unreachable.

Periodic host work (mail sync, stream-stall detection) is an owned task with the engine's timer, not
a scheduled thread.

**O2.** World state holds plain data and world-neutral references only. Host objects (Room records,
buses' commit locks, stores, sessions, atoms, functions) live in host registries keyed by room id
or incarnation (H1).

**O3.** A world dvergr makes carries a lineage token; `selected-world` refuses a body running in a
world that does not descend from the selected owner (H5). Engine lineage (`descendant?`) is used
where both worlds are engine-related.

---

## 2. Messages

**M1 Durability before visibility.** For a room with a store, a message is durable before any
reader can reach it; a store failure fails the post at the caller and nothing is delivered.

**M2 Order.** The room log is one ordered history. Log order = admission order = post order (group commit:
one committer at a time, batches append in admission order). A host can call
`admit-post!` to start the same write as `post!` and dereference its result after releasing
its own admission lock. Stopping the wait leaves that write in the room order. A host
that assigns meaning to command ids can check `pending-post?` before a durable lookup
under its own admission lock. Only completion reports the outcome.

**M3 Reading.** A reader holds a position; reading consumes nothing; every reader reaching a message
sees it once and in log order. Nothing is redelivered.

**M4 Addressing.** `:to id` reaches `id`; `:metadata {:dvergr/recipients #{…}}` with `:to nil` reaches
exactly the named recipients (multicast, not broadcast); `:to nil` without recipients is broadcast;
`[:type tag]` subscriptions route by capability. One addressing rule for every frontend.

**M5 Once per participant.** A participant reads one inbox (the union of its topics) and receives
each matching message once. A topic added later applies from the inbox's current position
[Q10].

**M5a Read-ahead marks.** While its handler runs, a participant's active handler (the LLM arbiter)
may read its inbox ahead of the participant. It marks each message it reads: `consume!` (handled
in this turn; the participant skips it) or `defer!` with data (a later turn handles it, with the
data merged in). The participant's loop resumes at its own position and takes each mark as it passes
the message, so the order of the log is kept and the outcome does not depend on what the turn
returns (silenced and cancelled turns return nil). Only the active handler sets marks; reads are
sequential (the loop waits on the handler); the marks are dropped when the participant leaves. A
topic added while a handler reads ahead applies from the participant's position, not the
handler's.

**M6 Identity and dedup.** Every message has an `:id` stamped before admission. A post whose `:id` is
already in the log or the store is a duplicate: it is acknowledged and not appended again. This
holds for rooms without a store too [Q3]. A retry while a write is pending shares that write's
outcome. A failed write frees the id. A failed wakeup after commit leaves the id committed.

**M7 Reader policies.** A reader may read "latest n" (ticks: 1, sources: 8, telemetry: 32); the
producer never blocks and never drops for a slow reader.

**M8 Threads.** The thread root is decided at the room boundary; threads are projections of the log
by `:thread-root-id`.

**M9 Relay.** A room's log is relayed into the daemon's peer bus, tagged underneath; the relay never
blocks the room. Control events go only to the peer bus.

**M10 One entry path.** Every post goes through the room's admission (lock, fence, thread root,
durability, append). Host code calls `post!` or separates admission and completion with
`admit-post!` (M2). Bodies call `post` (via `blocking`, H3). There is no
second path to the log (no direct bus append, no unfenced reply) except history import (`append-log!`,
on record, never delivered). `post-batch!` resolves thread roots and validates routing
for all entries before admitting any. After admission each id has its own durable outcome.
A store failure can leave a committed prefix. A malformed address cannot.

**M11 Asks.** An ask takes its reply position before posting; race/quorum losers lose demand and
asks they created are cancelled.

**M12 Handler failures.** Every request answers its caller with a value or an error. A handler that
fails, also by throwing from `on-message` before it returns its task, is logged with the message
id, the sender, the participant, the error's ex-data and the error itself; the participant handles
its next message. An ask waiting on the failed handler fails with the handler's error, and so do
`fan-out`, `race`, `quorum` and `pipeline` built on it. A joined room program answers its sender
with a failure reply (`dvergr.discourse/handler-failure`: `:metadata {:failure {:kind :handler
:input id ...}}`); an ask receiving one fails with `::handler-failed`. A failure reply is not
answered with another one, and an LLM participant admits it into its context without starting a
turn.

---

## 3. Room lifecycle

**L1 Open.** A room is created with its world as a required argument (no fallback constructors). Its
admission is open from creation until close.

**L2 Close.** Close of an incarnation: fence admission (no new post, Run, host operation or child);
close the `:none` forks below it and the runtimes of its `:ctx` forks (which stay unsettled, F11);
cancel everything the room owns; then join it all — the world
(`release-world!` + `await-complete`), its host operations and its admitted Runs — against **one**
deadline. A close holds no other room's or the daemon's lock while it joins.

**L3 Stuck.** A close that misses its deadline returns `{:status :stuck :open …}` naming what is
still open (runs, obligations, host leases). The room stays registered, fenced and reachable; a
later close resumes the join. Nothing is torn down under live work.

**L4 Incarnations.** Close and every host operation name the exact incarnation; a stale handle cannot
fence or close a replacement.

**L5 A host operation cannot close its own room** (refused at entry).

**L6 Close ≠ retire ≠ delete.** Closing ends the runtime; retiring closes the stores; deleting removes
data. Each is its own operation.

**L7 Shutdown.** Daemon stop: stop ingress, ask every room to close, join each with the time left.
Rooms that end `:stuck` are reported; the control world stays alive while any room is registered,
and a later `stop!` resumes [Q4].

**L7 proof agenda.** For one exact native Room store acquisition, prove that release starts
only after fresh admission is sealed and every reserved use has physically exited or been
prevented from entering. A transfer to a child or cleanup must preserve the outstanding
obligation until that successor exits. A stuck stop keeps the acquisition available to a retry.
Reuse Spindel's `CloseLedger` and `published-close-sound` for acknowledgement accounting and
Dvergr's `dvergr.agent.run.family/quiescent?` for sealed Run families. A runtime refinement
must establish that the leases cover every store user and that acknowledgements follow the last
possible store access, including transferred cleanup and native callbacks. Embedders must supply
those guarantees for their own host operations. The stuck-stop trace exercises one leased host
operation through timeout, exit, and release of the same connection on retry.

**L8 Nothing outlives a closed room.** After a successful close no task, computation, offload,
timer or subscription the room owned is live, and its world is complete. (Census-tested, §11.)

---

## 4. Runs and jobs

**R1 Admission and durability.** No execution or publication before the initial Run row is durable;
`:run/finished` only after the terminal projection; a reply is persisted before `:completed`.

**R2 Status.** The status/reason table of `doc/runs.md` holds; `:cancelled` only after the work has
joined (K3).

**R3 Reply obligation.** Every handler's reply obligation is settled exactly once (`:replied`,
`:withheld`, `:handler-failed`, `:abandoned`).

**R4 Orphans.** A Run found non-terminal at hydrate without a live owner finishes `:orphaned`.

**R5 Admission fence.** Close, fork and transfer fix the set of admitted Runs, which is then joined
with the room (L2).

**R6 Run family.** reserve → prepare → start → admitted → physical return; cancel is sticky; the
family return is acknowledged once (`:run/family-return-ack`).

**R7 Cancellation is a request.** Cancelling a Run requests interruption; the Run is cancelled when
its task has joined (K3).

**R8 One deadline.** A Run has one monotonic deadline covering admission and execution (K5).

**R9 Settlement of a cancelled Run.** The Run's owner finishes the Run **after** the task joined, from
the host (`on-joined`), not from a finalizer in the body [Q9].

**R10 Lost receipts.** A lost receipt is recovered by retrying the frozen command under the same
identity, never by re-running a callback.

**R11 Resume.** A stopped (`:failed`/`:cancelled`) LLM Run's checkpoint is resumed claim-first: one
transaction admits the successor and moves the checkpoint onto it; each Run has at most one committed
successor. Nothing is reserved or withdrawn. The old wallet sealed at its end; the successor is an
ordinary allocation from the same grant source, by default asking for the sealed return
(`doc/runs.md`, "Resuming a Run"). A successor's authority is at most its predecessor's: no
wider host capability scope, no later deadline.

**R12 Live Run messages.** A model or SCI Run can address its direct parent or an owned direct
child with an inbox in the same live family. The runtime supplies the endpoints. A Run message is a
`:run/message` effect recorded by `post!` at the private Run address (M1, M10). It grants no Room
posting right, Memory, model access or credit. The post receipt attests to admission only.
Model Runs receive notes between admitted steps and wait there for one correlated answer
or a bounded timeout. An SCI Run observes its own bounded sequence by position (M3).
Observers can race a message against a result without consuming either. The SCI program
chooses when to wait. Its question stays open until the matching answer or Run end. The model's step, spend, deadline and
cancellation limits still apply. No waiter or pending question is restored from the Room log.
A parked model coordinator wakes on messages, completed hires or a host signal to check
for guidance. Only the host callback can supply guidance. An empty wakeup never buys a
model step. Waking does not imply a child completed. See `coordination-test` and
`program-test/a-helper-can-wake-and-hear-its-coordinator-before-it-finishes`.

**J1 Jobs.** A job is a durable Run plus a process-local owner; finishing order and the two
append-only acknowledgement witnesses of `doc/jobs-lifecycle.md` hold; recovery is a host
`recover!` (`:retry`/`:acknowledge`), never automatic replay.

**J2 Where job work runs.** Job work is a task in the world of the room that admitted it (the control
room's world for daemon jobs), owned by the job owner's scope there [Q8b].

---

## 5. Cancellation, deadlines and native work

**K1 One way to stop work.** Work stops by cancelling its owner (task cancel, room close, fork
close). No cancellation flags, status atoms or interrupt fields; a status is derived from the
task's completion (value, error, `::cancelled`). A refusal is not a stop: code that asks for more
money (B3) or capacity (CP4) than it may have gets an error, which it can handle, and its owner lives on.

**K2 Structured children.** Work a task starts is its child (owned by its run scope) unless it is
explicitly handed to another owner; a cancelled task's children are cancelled with it.

**K3 Join.** "Stopped" means joined: the task and everything it owns have completed (C1c joins;
world completion for rooms). A cancelled `offload`/`blocking` is interrupted, and its task joins only
when the host work has acknowledged its exit.

**K4 Native work.** Host work (I/O, provider calls, SCI evaluation, processes) runs only as a
resource of a task: the `offload` effect or `await-op` in the task's own body (dvergr's `blocking`
macro expands to `(offload (bound-fn* f))`; the effect returns the work's value). The engine's `blocking` combinator is a computation: a task
join does not wait for it (only world completion does), so task bodies do not use it.
`Future.cancel` is never an exit acknowledgement.

**K5 Deadlines.** A deadline is a race between the work and a sleep **inside one task**: the work is
created inside the racing task, so on timeout it is a loser and is cancelled; the caller continues at
once, and the loser is joined by its owner (ultimately the room's close) [Q8]. Exactly one deadline per operation; no polled deadlines, watchdog threads or hard
`deref` timeouts. A stall bound (no progress for a while, e.g. a model stream) is an owned timer task
that cancels the work, whose `on-cancel!` closes the stream.

**K6 Shutdown joins.** Room close (L2) and daemon stop (L7) are the only places that wait with a wall
clock; everything else waits on joins.

---

## 6. Forks and settlement

The [versioned room contract and migration inventory](world-rooms.md) tracks the candidate replacement for this section.

**F1 Two kinds.** A `:none` fork is a message-only probe living in its parent's world under its own
owner task; the parent may await its asks. A `:ctx` fork is a v2 host fork of the room's world,
owned by the parent's root scope, plus a fork of the yggdrasil-on-v2 layer
(`org.replikativ.spindel.yggdrasil`): the layer records each store's base at the fork, and a store
branches the first time the fork resolves it (`system`); `view` reads without branching. Side effects
are isolated until settlement.

For a Dvergr-managed Geschichte workspace, the ordinary fork captures HEAD,
the index and the worktree, including untracked files. Opening the workspace
for inspection before the fork preserves the bytes a child will observe.
An explicit repository commit selects the committed tree. A checkpoint origin
selects the recorded physical workspace. This guarantee is per store. Shell
session state, process-local owners and wallet authority follow their own
contracts. See [trajectory semantics](trajectory-semantics.md).

**F2 `:none` forks run no Runs or tools** [Q7]: they share the parent's world state and
cannot narrow effects; anything with side effects needs a `:ctx` fork.

**F3 Affine settlement.** A `:ctx` fork is settled exactly once: merge, discard, transfer (the
settlement record moves to another owner, who then settles) or partition (the record splits into
leaves with disjoint, exhaustive store sets; each leaf settles once). Transfer and partition act on a
fork whose runtime has ended (simmis proposals). The layer's settlement record is the one claim.

**F4 Immediate parent.** A fork merges only into its immediate parent, and only while the parent's
runtime is live; a world never merges itself. A fork with open forks does not merge (they settle
first); a discard cascades to them.

**F5 Stop, merge, close.** A merge first stops the fork **without releasing it**: fence admission,
engine `seal!`, cancel and join the fork's runtime owner (and host operations), against one deadline.
Then the precheck and guards, then the store merges (F6). On success the fork is closed (release and
join) and the hook runs. On a refusal before any store changed, the fork is unsealed and its runtime
restarted (participants from their factories); its world, SCI state and chat context survive. A Run
world settles after its task joined, so its stop step is empty.

**F6 Recoverable, not atomic.** Settlement is prechecked, journaled and recoverable; it is not ACID
across stores. The plan merges the stores that can refuse at merge time first: the repo (dirty parent,
conflict), then the book, then the datahike stores. Each per-store step is idempotent (the adapter
contract); a failure mid-plan leaves the record `:incomplete` and `recover!` resumes it in the
process. Hooks run once and are retryable.

**F6a Durable fork rows.** A `:ctx` fork has a durable row from the moment it holds something durable
(a store branch, a Geschichte workspace, a child-only store, a wallet, a settlement plan): fork id,
parent room, store locators (branch names, bases, child-only store configs), wallet, and later the
settlement plan and done set. A fork's stores branch on first use, so a fork that never writes a
store has no branch and no row. At boot, before GC, the rows of forks that did not reach a terminal
state are used to report interrupted settlements to the parent room (which stores landed), delete
exactly the listed branches and stores. Their wallets are the ledger's: its cold-start recovery seals
them before the Room is admitted. A step that changes nothing of this is not written by itself: a merge
writes its claim, each store that landed and its end, a discard its end. Settlements are not resumed across a restart; forks do not survive
one. Run checkpoint pins are not fork branches: no row lists them, and they are swept separately.

**F7 What merges.** Stores merge through the layer (per store, with its policy). Engine world state
does not merge (law 7 kept); data that must survive a merge lives in a store. Engine `merge!` (with a
resolver) is used only for signals the fork contract lists explicitly [Q2: none in v1].

**F8 Grants.** Grants a fork makes are pending until merge, committed on merge, dropped on discard;
a transient fork never resurrects a grant. A store created in a fork is a child-only registration
carrying its grant as metadata: the merge adopts it and its hook commits the grant; a discard deletes
it. Merge grants are rechecked at the substrate frontier: a guard immediately before each store's
durable merge.

**F9 Inert inheritance.** The room's runtime (participant loops, listeners, relay, fold, facts,
scheduler, clock, Run tasks) runs under one runtime owner task started **fork-local** (★ engine:
work in a fork-local subtree is retired in every fork, whoever makes it: never resumed, no finalizers,
no timers; engine Z#77). Sources the runtime subtree owns are closed in the fork; everything else
(world state, signals, root-owned sources, computations, other tasks) is inherited live, which
foerster's forks rely on. Coordination sources the runtime shares with outside work live inside the
runtime. Schedules and other autonomous work start in a fork only when
started explicitly in it.

**F10 Forks dvergr does not make.** foerster's `:world-policy :fork` source for room state is a layer
fork dvergr makes and passes as foerster's frozen source. A fork the layer did not make reads the
stores of its nearest managed ancestor through `view` (read-only, frozen bases) and cannot resolve
`system` (writes). A fork with no managed ancestor resolves no store. A missing project workspace grants no project-file access. Hosted
file tools, SCI and the shell require a workspace for project operations. A host may explicitly
supply a native project directory for an execution it owns. A bare room may still compute,
and its prompt and SCI loader may use configured defaults and authorized libraries. Neither
reads project instructions or source from another room's directory by default.

Implementation status for F10: the pinned Foerster builds its frozen source with a raw Spindel
fork. The managed-source handoff is outstanding. SCI agents trying alternative file edits
can run each one in a managed Dvergr Run. See [nested repair experiments](trajectory-semantics.md#trying-edits-inside-another-agents-experiment).

**F11 Closing an unsettled fork.** Closing a `:ctx` fork ends its runtime only; it stays unsettled
and reviewable (the state of a `:review` Run world after its join). Deleting or archiving its parent
room is refused while it has unsettled `:ctx` forks, unless the caller asks to discard them. Purging
the parent, and the end of the parent's world, discard them. Daemon stop closes fork runtimes, returns
their wallet remainders (B2) and leaves their branches to boot cleanup (F6a).

**F12 Reviewing a helper's files.** The live hirer can read a named file in the open review
fork of its ended direct child. For a mounted repository the child must have received
`:fork` on that mount and already hold the repository. The hirer's current mount must admit
the read. Reviewing does not open a new branch in the child. Pending edits in held repositories
make the fork at least reviewable even when no commit changed. The review state covers these
edits as well as the selected workspace and snapshot IDs. A merge with that state must refuse
a changed fork before applying it. It does not reserve the parent or decide publication
in a host application.

---

## 7. Budgets

**B1 Outside the engine.** Wallets are ledger accounts; the engine knows nothing of them. A world's
wallet is keyed by `(room id, v2 world-id)` [Q1], so state copied into a fork that
dvergr did not fund cannot spend (its world-id differs).

**B2 Conservation.** Budget is moved, never copied: a grant debits the source and credits the
child in one ledger transfer with an idempotent id; the remainder returns after the child's
quiescence.

**B3 Attenuation and accountability.** A child never spends more than it was granted; every spend
names the world and Run that spent it.

**B4 Who grants.** Whoever creates a funded world grants: dvergr's fork, discard and resume
wrappers; foerster's inference when given an authority. A world nobody funded spends nothing.
This holds for top-level cells too: an evaluation refuses a candidate that calls models that
cost without a grant, an experiment's job Run is its wallet and grants each cell, and a grant is
a hard ceiling for that cell
(`doc/evaluation-model.md`, "Funding"). dvergr creates no money: an experiment's caller names
the account of the Room's ledger its money comes from and the amount it may take, what the job
does not spend returns there, cells the account or the amount does not cover do not run, and
money enters a ledger only by a top-up that names who paid it in and why
(`dvergr.resource/pay-in!`).

**B4a Paid admission.** A trusted host can commit a named top-up and one journal entry
together through `dvergr.resource/pay-in!`. The control Room writer checks the workflow's
active generation, fresh slot and payment identity. Neither half commits on refusal.
Replay requires the current owner, matching payment and the same entry. A standalone
payment cannot prove admission. A duplicate confirms the earlier commit and gives no
permission to start work again. An outside book still owns its own hold and recovery.

**B5 Escrow.** Dropped: dvergr opens no savepoint session; a resumed Run is funded by an ordinary
allocation (R11).

---

## 7a. Capacities (added 2026-12-25)

A budget is spent. A capacity, such as memory, is held for a time and given back. `dvergr.room.capacity`
is its host interface. Dvergr counts and enforces `:heap`. A host may provide others, for example for the
processes that run a room's programs (`provide!`); these contracts bind its provider as well.

**CP1 Held, not spent.** A capacity has a limit and an amount held now. It has no balance and no
history, and it is not in the ledger: nothing is granted, moved or returned (B2 does not apply).

**CP2 One account per room.** A room, its forks and the Runs hired in it share the account of the
room's world, found by lineage (O3). Forking gives nobody more. Budgets differ: a fork has a wallet of
its own (B1).

**CP3 Warned first.** From 80 % of the limit on, the agent is told with every evaluation and the host
through `on-level!`. Anyone allowed to see the room can ask at any time what it holds.

**CP4 At the limit, taking more is refused; giving back is not.** The refusal is an error of the
evaluation that takes more, says what is held and what to do, and ends neither its task nor its room.
It follows a measurement, never a mere suspicion, and there is always room for an evaluation that frees something.

**CP5 Each capacity states how exact it is.** `:heap` is an estimate, a few percent off, of what
interpreted code keeps ([what is not counted](tools-and-sandbox.md#memory)); where the JVM offers no
meter it is not limited, and a warning says so. When the whole heap runs short, the running room that
holds most is refused more, also below its limit. Work that needs a hard limit runs in a process of
its own.

**CP6 Limits come from the host and end with the room.** A limit lasts while the room is loaded; a
host that lets people set limits keeps them and sets them when it opens the room. Code in a room
cannot change them. Closing the room drops its account and its limit.

---

## 8. Host and body

**H1** World state: plain data only (O2).
**H2** Host-only operations (`post!`, close, owner start, durable writes) refuse inside a body.
**H3** Blocking work in a body goes through dvergr's `blocking` macro, i.e. the `offload` effect (K4).
**H4** Worlds cross only through `send-world!`, host `observe!`/`value`, and handles resolved by
lineage; a body never awaits another world's source.
**H5** `selected-world` refuses worlds outside the owner's lineage (O3).
**H6** Every constructor takes its world explicitly.
**H7** A live handle is confined to its world and its forks; it is never made durable.

---

## 9. Effects and capabilities

**E1** One effect boundary; the handler chain is admission → authority → resources → containment →
mode → receipt. **E2** The subject comes from the runtime, never from the caller. **E3** Handler
configuration is world state; forks inherit it and may only narrow it. **E4** SCI effects stay
tail-resumptive dvergr effects, not engine effects.

---

## 10. Scheduler, clock and projections

**S1** A room's schedules live in its store and fork/merge with it; a fire is an ordinary inbound
message. **S2** Each room has its own clock: a sleep task in the room's world, ticking on the
minute boundary; it ends with the room. **S3** Code schedules run as owned tasks (`blocking` with
the schedule's deadline), never as unowned futures (O1). **S4** Projections (messages, facts, the
rooms tree) are signals/computations in their world; the host reads them with `observe!`/`value`;
no projection holds a host registry entry that outlives its world. Stats and bounded history
pages are host reads over the stores. A host can select and decode messages at one immutable
Datahike value with `dvergr.room.store.datahike/messages-at`. The host owns the lifetime of
that value, the page bounds and viewer authorization. Reading a page neither advances a
participant position (M3, M5) nor subscribes to the live transcript. A host may enroll
Datahike dependency tracking in the existing `dvergr.room.ownership/acquire!` transaction.
A failed acquisition cannot install or replace a selector. A dependency token proves
nothing about access or ownership.

---

## 11. Invariants checked by tests

Each contract above is cited by at least one acceptance test. In addition, these census checks run
in CI on every port step:

- **Close census (L8):** after closing N rooms with activity, no live run, offload, timer or
  subscription remains, every room world is complete, and per-room host registries are empty.
- **Retention (O1, L8):** heap per finished attempt is flat over 1,000 attempts (the old 1.8 MB
  leak is a regression test).
- **Message contract (M1–M6):** durability before visibility under injected store failures; order
  under concurrent posters; once per reader; duplicate ids never appended twice.
- **Budget conservation (B2):** the ledger's total is invariant over fork/merge/discard/resume
  sequences (property test).
- **Capacities (CP1–CP6):** `dvergr.runtime.memory-test`.

---

## 12. One mechanism per concern (the dedup table)

| Concern | The one mechanism | Replaces |
|---|---|---|
| Stop work | owner cancel + join (K1, K3) | ~8 flags/atoms (Run `:cancelled?`, supervisor cancel, LLM `cancelled?`, process `:aborted`, background status, invocation `aborted?`, listener lifecycle, `spin-cancellation?` string matching) |
| Deadlines | one race per operation (K5) | ~7: polled `:deadline-nanos`, double deadlines in programs, watchdog threads, hard `deref` timeouts, `comb/timeout` assuming cancel |
| Native work | `offload`/`blocking` owned by a task (K4) | 5 owners: program supervisor FutureTasks, evaluation `start-task!`, invocation, `future-handle`, jobs `native-future` (+ tool futures, process latch) |
| Message entry | Room admission via `admit-post!`, `post!` or `post` (M2, M10) | `bus/post!` bypass, `emit-reply!` without fence, `propose-merge!` direct post |
| Dedup | message id at admission (M6) | the store-only dedup |
| Memory that code keeps | the room's account (CP2) | the allocation cap of one evaluation, which counts garbage and stays for checkers only |
| Read-ahead | per-participant marks set by the active handler (M5a) | a resume value threaded through every reply wrapper |
| Host threads | the host executor, bus committer and egress senders (O1a) | settler pool, `native-executor`, `threads/future` sites, mail and watchdog scheduled threads |
| Room teardown | close (L2) | merge/discard/rollback drains |
| "Closing" state | one host record per incarnation | meta transfer state, world-state admissions, registry transitions |
| Per-room host registries | owned by the room scope, dropped at completion | 9 maps with their own unregister hooks |

---

## 13. Superseded documents

On acceptance this spec replaces the runtime parts of: `doc/programming-model.md` (Rooms/Bus,
buffers, subscriptions, forks), `doc/worlds-and-forks.md`, `doc/architecture.md` (runtime layer),
`doc/runs.md` (durable shape stays; lifecycle moves here), `doc/jobs-lifecycle.md`,
`doc/dispatch-settlement.md` (ownership), `doc/scheduling.md` (clock, placement),
`doc/room-runtime-retirement.md`, `doc/participant-preparation.md`, `doc/checkpoint-admission.md`
(lifecycle), `doc/effects.md` (§Spindel), `doc/agent-programs.md` (process/settlement semantics), and
`doc/design/{native-run-family,runs-as-worlds,speculation,unified-worlds,fork-and-world-migration,orchestration}.md`
(history). Those documents are rewritten against this spec at the end of the port, not before.

---

## 14. Decisions (user, 2026-11-18: all as proposed)

1. **Wallet key** — `(room id, world-id)`: world-ids are unique only within a family.
2. **What a `:ctx` fork merges** — stores only; engine world state never (law 7 stays); no signal
   is merged by `merge!` in v1.
3. **Dedup without a store** — storeless buses keep the id index of their log (M6 holds everywhere).
4. **Daemon stop with stuck rooms** — legal; the control world lives on while rooms are registered;
   a later `stop!` resumes the joins.
5. **Unowned work** — scheduler code tasks, facts watchers and stats refreshes become owned tasks
   (O1, S3).
6. **"Closing" state** — one host record per incarnation; world state holds no admission flag.
7. **`:none` forks** — message-only: no Runs, no tools (F2).
8. **Deadlines** — (a) race, the caller continues at once (no engine change; the room join still
   catches the loser), or (b) the caller waits until the loser joined (engine stage C). Proposed:
   (a) now; (b) only where a test shows a caller must not continue before the stop. **Decided: (a).**
   8b. Job work runs in the admitting room's world under the job owner (J2).
9. **Cancelled Run settlement** — the owner finishes it after the join (R9).
10. **Late topics** — apply from the inbox's current position (M5).
11. **Replies after a fence** — a reply to an admitted message is allowed until the close joins;
    after `:stuck`, replies are refused.
12. **Daemon** — one per process by spec; registries and slots are process-wide.

Step 5 decisions from the 2026-11-18 review.

13. **Inherited work in forks** — fork-local runtime owner (F9, ★ engine item); not a per-fork flag,
    which leaves forks dvergr does not make exposed.
14. **Merge order** — stop without release, merge, close; a refused merge leaves the fork live (F5).
15. **Unsettled forks on close** — close keeps them reviewable; parent delete/archive refuses unless
    told to discard; purge and parent end discard; stop returns budgets (F11).
16. **Durability** — durable fork rows for cleanup and budget return, no resume; refusable stores
    merge first (F6, F6a).
17. **Transfer and partition** — kept, on forks whose runtime ended (F3; simmis proposals).
18. **foerster forks of rooms** — dvergr provides the frozen source; unmanaged forks read only (F10).
