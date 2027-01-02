# Worlds, forks and state

For Dvergr 0.3 use the [versioned room contract](world-rooms.md). It
supersedes descriptions below of live connections, branches on first use
and the former Spindel Yggdrasil namespace. The control store stays on the
host. Application stores fork as immutable versions.

This historical overview describes where each kind of state lives and whether it forks
(first part), the fork contract shared by Yggdrasil, Spindel, Dvergr and Simmis
(second part), and how Run worlds, savepoints and budgets are instances of the
spindel primitives (third part). The on-disk layout of a home, moved and copied
homes, and the headless daemon are in [homes.md](homes.md). Design history: the
use cases and migration sequence of the fork contract
([design/fork-and-world-migration.md](design/fork-and-world-migration.md)) and
the plan that unified worlds, savepoints and budgets
([design/unified-worlds.md](design/unified-worlds.md)). Names marked
*provisional* describe semantics, not necessarily public function names.

## Where state lives

A fork copies what is in an execution context (copy-on-write) and branches the
Yggdrasil systems registered in it; everything else is shared or rebuilt. So
each kind of state is in one of four places (`dvergr.runtime.ctx` describes the
same split from the code's side).

### Forkable: a room's own context and systems

A [project room](../src/dvergr/system/rooms.clj) starts in an independent
Spindel world. It registers its own stores and any granted systems.
A `:none` fork shares the execution world. A `:ctx` fork branches the
world and its registered systems under one Spindel `ForkHandle`.
A system's branch can be created lazily on first access. Use the handle
to merge or discard the fork. A project room typically has these systems.

- **messages store** (`:msgs`, a Datahike DB of its own): the conversation,
  the room's Runs, certified Attempt indexes and the blobs of their payloads,
  and the room's resource governance (Kontor wallets). Its fulltext
  index is a native Datahike `:scriptum` secondary index whose files are a
  `-ft` sibling of the store directory (`dvergr.search.secondary`).
- **knowledge base** (`:kb`, Datahike): `:entity/*`, with its own `-ft`
  fulltext index.
- **repository** (`:repo`): a Geschichte workspace, a Datahike branch with a
  muschel virtual filesystem, not a native checkout. The agent's file edits
  land here.
- optionally a Kontor **business book** (`:book`, settles by replay) and the
  **data DBs** an agent created (`:data`).

The world also contains signals for each chat's messages, budget and status.
Process-local capabilities such as live Run handles stay with their owners.

A room may also attach another room's KB or repository (a `:grant` in the
system DB, `:read` or `:read-write`); the live attachment is a registration in
the room's composite. The grant's permission decides what the room may do with
it: sandbox code transacts a database only on a grant that permits `:write`
(`dvergr.system.rooms/grant-permits?`), the room's GC (`dvergr.room/gc!`)
skips the stores it may not write, and a merge that would change one (a fork
wrote it before the grant was downgraded or detached) is refused. A host that writes
grants with its own words (simmis adds `:merge`) answers for them through
`dvergr.system.rooms/set-grant-permits!`, a `(fn [permission action])` that
dvergr asks with `:write`; without it `:owner` and `:read-write` write.

Introducing a protected system that exists only in the child also requires a
current write grant, even when its database has no content changes. Ordinary
Room merges recheck after quiescence and inside the merge guard's substrate
callback, not only at early preflight. Missing deltas for protected mergeable
systems refuse settlement; unchanged shared non-mergeable systems and ordinary
unregistered extensions keep their existing behavior. This is a fresh check,
not an atomic transaction with an independent grant writer.

Provisioned rooms explicitly record `:room/default-repository`, a non-component
reference to their newly created repository registry entity. A room refresh
cannot replace this reference or infer one for an older room. A repository's
logical Geschichte UUID, its registry UUID and its runtime system name are
different identities; none can substitute for another.

For host publication into the room's default workspace, use
`dvergr.system.rooms/default-workspace`. It requires the explicit link, a current
`:owner` attachment and an unambiguous Geschichte runtime in the canonical room
context, with a matching physical store path. Registry aliases resolving to the
same canonical directory are rejected, including dot segments and symlinks.
It currently supports the file
stores created by the room provisioner. Missing markers, detached ownership,
unhydrated systems and identity mismatches refuse; it never selects the first
attached repository. Older rooms need an explicitly authorized configuration
operation before this API can be used—there is no automatic backfill here.
This resolver is not permission to publish: callers must still check the human's
current permissions, the full retained target identity and expected file state
at each publication effect.

Blocking trusted HOST work can hold an exact Room lifetime using
`dvergr.runtime.preparation/with-host-operation!`. It registers before invoking
the synchronous body, shares the bounded preparation lease table, and is joined
by Room close and unregister. Fork and replacement refuse outstanding work.
It does not join an agent, rebind context, create an executor or grant permission.
The body must physically join any resource work it starts before returning or
throwing; detached asynchronous access is outside this contract. Applications
also own their outer installation and root lifetime separately.

Room close reserves the exact registered Room before cancelling or draining
anything. A stale handle cannot close admission or interrupt work belonging to
a replacement with the same id. The existing registry reservation spans native
cleanup without holding its global monitor, so unrelated Rooms can proceed.
If registry removal commits but its acknowledgement or context cleanup fails,
the Room records the remaining context-close obligation. Retrying reserves the
empty slot and finishes only that obligation; it refuses a replacement and
never repeats teardown by id. Unregistering a handle manually does not grant
this retry authority.

Cancellation requests interruption, not completion. The lexical finalizer
retires its interrupt target before releasing ownership, so an old drain
snapshot cannot interrupt a later job reusing the thread. Agent-specific drains
do not select HOST leases. A HOST operation cannot drain itself; Room close
refuses this at entry, before quiescing listeners. A short owner-thread decision
can use `dvergr.runtime.preparation/with-host-current!` to refuse cancelled,
replaced or closing Room incarnations, but still needs ordinary authority checks.

An optional `:exclusive-key` in the HOST operation's options refuses another
retained native owner of that key, including a recovery owner. It is
non-reentrant and grants no authority. Hosts handling failed resource retirement
can call `dvergr.runtime.preparation/retain-host-cleanup!` on their exact current
lease. This transfers the same slot and exclusive key without requiring spare
capacity, including during cancellation or teardown. The original owning thread
must cease access to transferred resources. Cleanup first waits for its physical
exit; successful entries are removed and failed entries remain for a later
physical drain to retry. Waiting for that original exit respects the join bound;
resource-release callbacks retain their ordinary synchronous cleanup contract.
Self-drain and stale-thread interrupt protection survive transfer. These leases
remain private runtime resources, excluded from persisted and copied metadata.
Drains follow selected slots by their current lease identity, including a cleanup
transfer occurring after the drain snapshot; the old owner's exit alone cannot
acknowledge its replacement cleanup. The original join deadline is retained.

Cached agent interpreters use the same retryable Room cleanup receipts when a
projection is rebuilt, synchronous cache setup fails, or an agent is removed. Construction reserves
a receipt before allocating; publication transfers its exact acquisition to the
cache under the Room monitor. Release callbacks run outside that monitor. A
failed release retains its interpreter and original callback for a later Room or
agent drain, and prevents synchronous reuse by that agent until cleanup succeeds.
Extension acquisitions capture their installer/destructor pair and acknowledge
successful releases individually, in reverse acquisition order. Scratch database
cleanup selects the exact owning world and retains connection-release progress
when database deletion fails.

Participant-cloning forks reserve a parent Room cleanup receipt before acquiring
the child. Publication transfers that ownership under the Room monitor. A failed
constructor leaves both monitors before cleanup, retains partial projections
before namespace installation, and releases those resources before discarding
their workspace. Cleanup keeps per-phase and per-store acknowledgements; an
incomplete affine operation stays retained for native recovery rather than being
blindly replayed. Cloning is a synchronous HOST operation: reactive callers use
an owned worker, the enclosing task's `offload` (`dvergr.runtime.host/blocking`)
or a demanded `org.replikativ.spindel.core/blocking` computation. Run worlds with
`:clone-participants? false` keep their existing construction path; its broader
rollback integration remains separate.

These receipts do not establish a general Spindel task-tree join or enable
automatic SCI retirement. Extension callbacks remain responsible for joining
their own native work. The separate Run/preparation supervisor currently records
cleanup failure without retrying that callback; recovering that path is a further
supervisor change, not a guarantee of these cache cleanup receipts.

The SCI host adapters also distinguish immutable data from consuming cursors.
Regex matches and entity attributes are finite snapshots. Datom streams remain
lazy and sealed; a fork replays a cursor from the same immutable database
snapshot and offset. Callback-filtered databases and unknown consuming results
can be read locally but refuse cursor forks. Lazy backend errors retain no raw
database/store values in their causes or data. Native test implementation Var
identities are declared before first installation; ordinary imported Vars are
fresh per interpreter, and retiring a user Var does not make it readable again.

### Owned native SCI invocations

Trusted hosts call `dvergr.sandbox/eval-code` with an interpreter and its
execution world. From a task body, call it inside `dvergr.runtime.host/blocking`
so the task owns the host work. Cancelling the task interrupts evaluation.
Joining the task acknowledges physical exit, including native work that took
time to respond to the interrupt.

The evaluator checks `:timeout-ms` at interpreted function entries and sandbox
dereferences. Its timer also interrupts blocking host calls. Output is bounded
as it is written. A stopped evaluation returns its partial output and error
after the code exits. Hosts that own an interpreter retain it through this
boundary.

To publish to that exact resolved system without changing a Room's execution
selection, trusted hosts can use `dvergr.rooms.files/write-to!` with the Room,
its exact registered Geschichte object, the file batch and ordinary write
options. `dvergr.substrate.geschichte/workspace-for-system!` rejects missing,
replaced, ambiguous, wrong-type and foreign-world objects, including distinct
logical identities aliasing one native connection. One validated native
descriptor follows the filesystem, canonical connection lock, compare/write,
staging, restoration and `dvergr.rooms.forks/commit-paths-in-workspace!` commit.
The commit helper validates its descriptor independently, including the canonical
filesystem configuration: an EDN descriptor is not a capability. Repository UUID,
store/backend, Datahike branch and checked-out Git ref remain pinned; unrelated
HEAD advances are still governed by the existing file/index basis checks.

These host operations neither select another workspace nor add a permission,
SCI function or RPC. Existing world effects, current authorization callbacks,
expected-worktree checks and atomic durable publication receipts still apply.
Registration/target checks run again under the workspace lock and at physical
dispatch boundaries, but they are snapshots, not a lifetime lease against
uncoordinated trusted-host registry mutation. Participating hosts must coordinate
such mutations. In particular, a trusted inner filesystem-effect handler that
changes registration before forwarding can cross a prior snapshot: the later
commit validation refuses and compensates the retained target, but does not
promise zero temporary writes or zero rollback transactions. Arbitrary repository writers remain covered by writer-side basis
checks, not by the process-local monitor. Legacy `dvergr.rooms.files/write!`
still resolves ambient selection once and uses this same pinned implementation.

For a host that must distinguish a refused original claim from an unresolved
publication, `dvergr.rooms.files/write-to-completion!` is a separate API. Its
normal envelope has `:completion :not-started`, `:returned`, or `:pending`, a
native `:result`, and an optional diagnostic `:error`. Only not-started proves
this invocation entered no canonical file/index/schema/publication mutation.
Consume that evidence only for the exact separately authorized original claim;
it never authorizes aborting an applying operation. A winning native
applied/recovered result is returned even when a surrounding handler throws.
Handler response maps and exception metadata are not completion authority.

The new API permits only synchronous forwarding on its calling native worker
thread. One private bottom gate covers outer and inner executors and seals
permanently before the envelope is constructed: saved `next` callbacks cannot
write later or from another thread. Pure preflight precedes receipt-schema
installation; recovery still precedes opened-version refusal. Entered failures
remain pending, even if existing best-effort compensation reports no conflicts.
This does not certify rollback or arbitrary trusted-host handler I/O. Legacy
`write!` and `write-to!` retain their prior contracts; no new executor or grant
is introduced.

Finalized host-owned binary files use
`dvergr.rooms.file-source/with-finalized-file!` and
`dvergr.rooms.files/write-file-to-completion!`. The first owns an opaque,
single-use source on the calling worker; the second writes to the exact
registered system through the same file effect, byte quota, transactional
expected-content guard and sealed completion gate. Stream size and logical
identity are verified again before metadata publication. File handles and host
paths never enter effects, transaction data or receipts. The host guarantees
exclusive immutable ownership of the finalized source during the call.

This creation-only entry requires `:expected-worktree` to name the destination
with nil. Existing destinations, even identical ones, refuse; a transactional
absence guard also rejects incomplete path rows. Replacements and
validated-basis/subtree combinations are unsupported.
After native dispatch it performs no compensation: failed or
unacknowledged publication stays pending for inspection, preserving concurrent
index and mode edits. A pending result does not permit automatic retry.
Successful native receipts contain the exact committed file entry. The public
SCI/MCP file and batch byte limits are unchanged; this is not a new agent tool,
file-path capability, executor or permission grant.

Durable publication also accepts an optional trusted HOST `:validate-basis!`
function. `dvergr.rooms.publication/prepare` captures one immutable DB, prepares
the Geschichte commit from that exact value and passes the same value to this
function after the batch's file writes/staging. Only literal synchronous true
permits applying admission. The existing prepared checkpoint/max-tx guard then
fences the final receipt/ref transaction, including a no-op. It is not a
serialized predicate, transport capability, authority grant or second writer.
Hosts must verify complete semantic validity, exact output identities and their
own preservation policy. If acceptance promises the originally reviewed basis,
they must additionally compare unchanged-file and definition read sets; fresh
validity alone does not prove unchanged meaning. Duplicate receipt recovery is
historical and runs before this fresh validator. A refusal may leave intermediate
worktree writes subject to existing conditional cleanup and uncertainty rules;
it never implies a successful rollback. `files/write-capabilities` advertises
`:validated-publication-basis`; hosts requiring it must not silently omit it on
older dependencies. No RPC or SCI surface accepts this function.

Execution selection is separate from that registry resolver. A trusted host
can call `dvergr.substrate.geschichte/select-workspace!` with the exact runtime
system name in the **Run world's** context before constructing its tools.
The portable selection is context-owned computation state, not a connection,
permission grant or global default. Workspace/file/sandbox resolution then
requires that exact registered Geschichte system; a missing, ambiguous or
malformed selection throws instead of switching to another repository or a
native fallback. Only unselected legacy callers retain their prior fallback.
Following forks follow untouched computation state; writing the selection in
the Run context pins that choice locally. Frozen forks snapshot it. Nested
forks inherit it, while substrate merges publish system changes, not the
child's computation selection. Review diffs resolve the parent's counterpart
by the child's exact system identity, not by the parent's current selection.

### Shared, durable: the system DB

One Datahike DB per home (`dvergr.system.db`), not per room and not forked:
parties (humans and agents, `:party/*`, with their actor rows), the registry
of rooms (`:room/*`), of systems and their store scopes (`:system/*`),
assignments and grants. The daemon rehydrates the room registry and every
room's context from it at boot (`dvergr.rooms/hydrate-registry!`,
`dvergr.system.rooms/hydrate-rooms!`). A `:ctx` fork that creates a data DB defers its system-DB
grant (reconciled on merge, dropped on discard), so a fork's DB does not
resurrect on restart.

### Shared views in the control world

The [daemon control plane](../src/dvergr/runtime/control.clj) owns a
separate world for the rooms tree and the peer bus. Rooms relay messages
through host workers. A standalone room with no daemon has no peer bus
to relay to. The live [room registry](../src/dvergr/room/registry.clj)
and statistics cache live on the host.

### Files, and transient daemon state

The bytes of all those stores, the sandbox workspace clone, blobs, mail, the
MCP token and the log live in the home directory ([homes.md](homes.md)); a
store's *content* forks, its directory is just where the bytes land.

In memory only, rebuilt on restart and never forked: the `Daemon` record
(`config`, `control`, `discourse-room`, `telegram-ch`, `http-server`,
`status`; `dvergr.orchestration.daemon`), `current-daemon`, the live Run
registry (the turn API in `dvergr.agent.turn` is a projection over it), the
map of room contexts, live participants and tasks, and the stats/diff caches.
All of it is a projection of the durable state: agents and rooms rehydrate
from actor rows and the registry, budgets from the ledger, Geschichte
workspaces re-open. Losing it loses nothing durable.

## The chat-state `ChatContext` (per `[room, agent]`)

The working state an agent reasons with is one cached `ChatContext` per
room-agent pair (`dvergr.agent.room-context/ensure-ctx!`), a fold of the
forkable state:

- `messages-signal`: deltaable vector of the conversation (in-memory projection)
- `budget-signal`: `{:total :used :by-type}` token accounting
- `status-signal`: `:active` / `:paused` / `:completed`
- `db-conn`: the Datahike connection it persists to (in a fork: the branched one)
- `sci-component`: a stable Spindel component reference selecting the agent's
  **SCI sandbox** (`clojure_eval` world) in the current execution context

The [working context](../src/dvergr/agent/room_context.clj) has
`:durable? false`. The room store persists conversation messages before
publication. The listener decides which messages enter its model input.
On recovery it rebuilds that input from Run triggers, its own replies and
messages explicitly marked `:include`. A `:remember` decision preserves
awareness in the room without adding the message to the model request.

`ChatContext` exposes no raw `:sci-ctx` field. Embedders call
`dvergr.chat.context/sci-context-in` with the intended execution context, or
`sci-context` while that context is bound. `:sci-component` is an opaque
stable reference and must not be passed to SCI directly. Tool contexts still
use `:sci-ctx`; supply the interpreter returned by one of those resolvers.

## What a `:isolation :ctx` fork forks

`dvergr.discourse/fork-room` calls `spindel.yggdrasil/fork!`, retains its
process-local `ForkHandle`, and forks every registered system of the room as
a unit. Each system is branched when the fork first uses it (a fork's room
store resolves on first use, `dvergr.room.store.datahike/lazy`); a fork that
never touches a store leaves no branch to settle or clean up:

- **the messages store** → branched: messages, Runs, Attempt indexes, all
  isolated until merge. The fork's own store wraps the branched
  connection under the parent's conversation id, so the fork's messages are
  the same logical conversation on a Datahike branch and a merge collapses
  them natively. Exact Attempt payloads are immutable blobs in the room's own
  Datahike store (`dvergr.artifact/datahike-store`, tracked by its GC); only a
  branch's typed reference makes one part of that world. Older string
  references are read from the legacy global blob CAS.
- **the KB** → branched.
- **The Geschichte workspace.** An ordinary room fork starts with the parent's
  HEAD, index and worktree, including untracked files. It captures the current
  state of an open workspace or reuses the unopened parent's recorded base.
  An explicit logical commit in `:fork-opts {:bases …}` gives the child a clean
  index and worktree at that commit. To sample several repairs from the same
  partially edited state, give each evaluation's world setup the same explicit
  Geschichte checkpoint origin. A resumed Run uses its captured store bases.
  See [Run checkpoints](runs.md). Workspace settlement requires a clean
  parent. A Run's own world is made clean: what the Run has written so far is
  committed ("Work so far") when it hires another Run and when hired work
  merges, so a hirer can keep writing meanwhile. To publish a path inherited with uncommitted edits, commit the
  inherited work in the parent and use workspace settlement, which holds
  the parent workspace lock. A merge without that lock can publish disjoint
  changes. Settlement refuses paths whose inherited edits the parent discarded
  or replaced, including edits that survive only in an intermediate commit.
- **The Muschel shell session.** Dvergr stores session state per workspace.
  A new workspace branch starts a fresh shell session, so a repair that
  depends on a particular working directory or exported variable should
  establish it in the child.
- **per-agent SCI sandbox** → the SCI interpreter is a Spindel world
  component. Forking the execution context forks its heap (vars, atoms,
  bindings, and continuations) from the effective parent state. The child
  reuses the stable `ChatContext` identity while resolving an independent
  interpreter; `(def x …)` in one fork is invisible to its parent and
  siblings. Discard unregisters the child realization rather than merging
  transient interpreter state. Interpreters never merge: they move only by
  fast-forward, when a completed Run in a workspace replaces the workspace's
  session with its own by a compare-and-set on the interpreter registry
  ([Runs in a workspace](runs.md#runs-in-a-workspace)).

Resources are the exception: resource facts live in the control Room's store,
and a work-world fork never copies or settles that authority. A child receives
resources only through one governed Kontor transfer from its parent's wallet
(`dvergr.resource`).

Model clients can load that resource vocabulary without initializing its
database. `resource/install-connection!` remains the trusted host boot boundary;
it loads the Datahike installer, installs Kontor and recomposes the Attempt
writer governor before opening the Room wallet. Loading the model gateway does
not grant a wallet or relax dispatch accounting. Tool-schema conversion is
similarly independent of its database installer; installing schemas still uses
one writer-serialized claim that rejects incompatible durable attribute shapes.

Injected host capabilities follow a stricter rule than ordinary SCI values.
They never close over a Room, Datahike connection, Geschichte workspace, or
filesystem. Each interpreter component owns a stable capability identity whose
serializable binding lives in the Spindel execution context. A copied function
therefore resolves that identity in the currently selected descendant world at
call time. This is why a helper defined *before* a fork cannot write back into
its parent even though the helper's SCI function value itself was inherited.
Namespace refresh after projection exposes new APIs; it is not the isolation
mechanism.

The fork's conversation is **seeded from the branched store**, so the agent
sees inherited (pre-fork) messages *plus* its own, exactly what the UI shows.
`merge-room` and `discard` settle that same handle exactly once. A fork is thus
a fully **substrate-isolated world** you can review (`diff`) before adopting or
discarding. The live handle is process-local; `dvergr.discourse/fork-descriptor`
is the portable projection used by Runs, proposals, UIs, and audit state.

## Personas and agent config: managed, not files

An agent's model/provider/skills/budget/description live in its **actor row**
in the system DB, and so does the system prompt (`:actor/system-prompt`),
edited only through the API (`dvergr.agent.ops/update-agent!`, the web
textarea, the REPL). Agents mutate dvergr through controlled surfaces (the
REPL, the git-backed shell, the API), not by writing unmanaged files outside
the substrate; one row is the single source of truth for an agent's settings.

The built-in `resources/agents/<id>.md` files remain read-only seeds and
defaults on the classpath. `dvergr.agent.persona/resolve-prompt` reads the
actor row first, falling back to the built-in definition's body.

Editing surfaces: `ops/update-agent!` (the `agent_update` op, Simmis) and the
REPL write the row directly.

## As a library

No client/server boilerplate; the host owns its state root and config:

- **State root** (a dvergr *home*): `paths/set-home!` / `DVERGR_HOME` /
  `./.dvergr`. One home per process; a moved home is adopted, a copied one
  refused; to try something on a home's data, fork a room instead
  ([homes.md](homes.md)).
- **Config**: `config.local.edn` (or `$DVERGR_CONFIG`), loaded once by
  `dvergr.substrate.config/load-config`; it is a **seed**: after first boot
  the actor rows are authoritative.
- **Boot**: `(config/load-config)` → `(daemon/start! (config/daemon-config))`.
- **APIs**: `dvergr.core` (room/participant/ask/fork facade) and
  `dvergr.ops/invoke` (every operation of the MCP surface, by name, for a principal).

The host owns the home directory, `config.local.edn`, and any agent overrides;
the library owns the rest, and all durable meaning is in forkable stores and
the system DB.

# The fork contract

## Objective

There must be one implementation of state forking while still allowing each
layer to add its own meaning:

```text
Simmis Proposal / ForkSet     durable governance and review
             │ adopts or references
Dvergr RunWorld / RoomBranch  discourse, execution policy, quiescence
             │ wraps
Spindel ForkHandle            one fork of a reactive execution world
             │ automatically forks
Yggdrasil systems             Datahike, Geschichte, CRDTs, other substrates
```

Higher layers may project, govern, or own a fork. They must not independently
implement substrate branches, fork identity, or settlement.

## Canonical vocabulary

### Yggdrasil: one system

- A **snapshot** is an immutable identity for one system state.
- A **branch** is a durable named reference to snapshots.
- An **overlay** is a transient, abandonable isolated workspace over a parent
  system, with an observation mode such as `:frozen` or `:following`.
- A **system merge** combines one lineage into another according to that
  adapter's semantics.

Yggdrasil does not own Rooms, Runs, agents, proposals, or execution graphs.
Geschichte workspaces and Datahike branches are implementations of this layer,
not additional orchestration worlds.

### Spindel: one executing world

Dvergr creates a Spindel **world** with `dvergr.runtime.ctx/world`. It holds

- the reactive graph and its values;
- fork-local queues, continuations, timers, and subscriptions;
- context bindings and simulation metadata;
- registered [Yggdrasil systems](../src/dvergr/substrate/systems.clj) that can branch on first access.

A **world fork** is the existing Spindel Yggdrasil `ForkHandle`. Forking the
context creates a CoW reactive overlay and automatically forks each selected
registered Yggdrasil system. Nested forks always fork the effective state of
their immediate parent.

The live handle is a process-local capability. A portable **ForkDescriptor**
(*provisional*) records the durable basis of the fork:

```clojure
{:fork/id       fork-id
 :fork/parent   parent-world-id
 :fork/purpose  :run|:workroom|:particle|:proposal|:experiment
 :fork/systems
 {system-id {:base-snapshot snapshot-id
             :branch        branch-id
             :head          snapshot-id
             :mode          :frozen|:following
             :rights        :write}}
 :fork/owner    owner-id}
```

The descriptor schema should extend or reuse Spindel's existing distributed
workspace checkout/fork descriptor rather than introduce a competing manifest.

### Dvergr: discourse and execution policy

A **Room** is a long-lived social and work environment. It is not a synonym for
a Spindel fork.

A **discourse branch** is an alternate message/participant projection used for
an imagined conversation. It need not fork state.

A **RoomBranch** (*provisional*) is a Room facade over a Spindel world fork. It
adds a bus, conversation projection, participant policy, registration, and
control-plane events. It does not own a second substrate fork.

A **Run** is the durable identity of one causally bounded execution. It is not a
fork. A Run may execute in a private world fork, share an ambient world, or
produce no substrate changes.

A **RunWorld** is a Run's lease and policy over one world fork. As built
(`dvergr.agent.world`):

```clojure
(defrecord RunWorld [id parent work policy settlement])
;; id          the work Room's id
;; parent      the Room it forks
;; work        the work Room, opened by `d/fork-room` with :isolation :ctx
;; policy      :automatic | :review | :discard | :deferred
;; settlement  an atom caching the one settlement decision
```

The Run's id is in the work Room's meta (`:run-id`, beside `:run-world?`,
`:record-room-id` and `:settlement-policy`) and in its context state
(`[:dvergr/run-id]`, for the resource authority). Its fork identity, parent,
child context, and live settlement capability come from the canonical handle
`ygg/fork!` returned, which the work Room keeps (`fork-handle` in
`dvergr.discourse`), and are not recreated in Dvergr. `settle!` decides
once: failure or cancellation discards; `:deferred` holds the world until the
host releases it; `:waiting` and `:review` retain it; `:discard` drops it;
otherwise it merges. Automatic
settlement drains the fork's work, refuses a dirty parent (a parent that is
itself a Run's world commits its files instead), commits pending
workspace edits, and rechecks current merge permissions before adopting those
commits. Binary contents, modes and deletions therefore settle with the Run,
not just changes the agent explicitly committed. A pinned review-state merge
keeps its separate guard: preparing different contents would invalidate its pin.
A failed merge is ordinary review only while the canonical
handle is still open. The Run then says why in `:run/settlement-error`; with
reason `:dvergr.agent.world/unsettled-forks` it left forks of its own neither
merged nor discarded, and the message names them. Failure after substrate mutation begins remains fenced
and registered as `:recovery-required` (`:settlement-incomplete`); it is not a
fresh review/adoption capability. Fully merged substrate whose later cleanup
fails remains `:merged` with reason `:settlement-cleanup-failed`.

Search selection uses canonical terminal substrate disposition as merge
evidence, never an inactive lifecycle claim. A partially settled member has
`:search/outcome :recovery-required` and `:search/status :incomplete`, is not a
selected winner, and retries repair failed durable projections without merging
again. This retains branches/topology for recovery, not provider allowance:
unused Run resources still return after physical execution quiesces.

### Simmis: governance

A **Proposal/ForkSet** is a durable governance object over one or more fork
contributions. It adds rationale, contributors, checks, comments, conflicts,
authorization, per-scope decisions, and resolution provenance.

It does not implement another execution fork. Promotion adopts an existing fork
descriptor and transfers settlement authority. A Proposal message, Tasks,
Futures, Feed, and Timelines are projections of that same governance object.

## Fork lifecycle and affine ownership

The canonical lifecycle is:

```text
                         merge
                    ┌────────────▶ merged
                    │
open ────────────────┼── discard ─▶ discarded
                    │
                    └── transfer ─▶ adopted by proposal/room
```

Only an open handle can be settled. Merge, discard, and transfer consume its
settlement authority exactly once. After transfer, only the adopter may settle
the fork. A RunWorld cannot retain a hidden second merge/discard path.

The live affine token should not be made copyable merely to make it
"fork-aware". It is intentionally process-local authority. Durable ownership
and status are facts in the Room/Simmis store; semantic state remains forkable.

Parent control is structural:

- code executing in a world can fork children;
- it may settle children it owns into itself;
- it cannot merge itself into its parent;
- transferring a child requires explicit authority from its current owner;
- a nested merge targets the immediate parent, never an inferred ancestor.

## What settlement means

Forking and merging are deliberately asymmetric.

### Durable substrate state

Registered Yggdrasil systems are merged or discarded through their native
protocols. This includes Datahike data, Geschichte files/history, and registered
CRDT systems.

### Reactive runtime state

Spindel's generic `OverlayBackend` contains both semantic values and execution
machinery. Its child delta must not be wholesale merged into the parent:

- continuations and subscriptions belong to one execution graph;
- mailbox claims and pending events have single-world delivery semantics;
- timers, cancellation tokens, provider streams, and native handles are live
  capabilities;
- copying cached graph nodes back can corrupt dependency identity.

An SCI interpreter is not merged either. Its heap leaves a fork in one way:
a completed Run in a workspace hands its session to the workspace, which has
not moved since the Run forked it (one active Run per workspace), so the
session replaces the workspace's as a whole, as the workspace's stores take the
Run's by a fast-forward merge. Adopting a workspace into its Room merges its
stores and ends its session; the Room's own interpreters keep their heaps.

Pure workflow results therefore return explicitly. When a reactive value should
contribute to its parent, the program supplies an explicit reducer/join, or the
value is promoted to a Yggdrasil-managed convergent system. A later
`PSettletableValue`-like hook may make selected signal settlement convenient,
but it must remain opt-in and algebra-specific.

### Conversation and execution facts

Room messages, Run lifecycle, activity, accounting receipts, and proposal facts
are durable control-plane facts written to their authoritative stores. They are
not recovered by merging arbitrary Spindel engine state.

## Two planes: work and evidence

What a world holds and what is recorded about it are kept apart.

- The **work plane** is the tree of worlds: a room's world, its `:ctx` fork
  rooms, workspaces, and the Run and Attempt worlds below them. A world holds
  registered systems (messages, KBs, repository branches), interpreters and
  reactive state. Worlds fork, merge, fast-forward or are discarded.
- The **evidence plane** of a room is on the main line of its store: Run
  records, the conserved-resource ledger (wallets, grants, transfers,
  receipts, seals), Attempts, Scorecards, Reviews, and the Run facts (a Run's
  trigger and output messages, its model trace). It is never forked or
  merged, only appended to; a Run's status only moves forward.

**control(world).** Every world has exactly one control room, the room whose
evidence plane records what happens in it
(`dvergr.room.evidence/control-room`): a room that is no fork is its own; a
fork, at any depth, has the room its fork chain started from. Its evidence
store is `dvergr.room.evidence/store`. A Run has `:run/world`, the world it
executes in, and is recorded and funded in `control(world)`
(`dvergr.agent.program/hire!` and every hire path resolve the control room
once); it is admitted in the room it was hired in (`:run/room`), whose close
cancels and drains it. The Run tree (parent, funding chain) and the world tree
are separate trees; a Run's world descends from its parent Run's world. A
fork's id extends its parent's, so `:run/world` tags each Run with the fork it
was hired in: the view of a fork (`dvergr.agent.run/runs`, `run`) shows the
Runs whose world is the fork or a fork below it, the view of a control room
every Run of its plane, its forks' tagged by their world.

What a Run posts in the world it runs in (an agent's replies and tool
activity in its conversation) is that world's work and settles with it. A
fork's messages store checks the Run-correlated activity posted there
against the Run as its control room records it
(`dvergr.room.store.datahike/with-run-store`).

A fork of a room that has no store keeps today's behaviour: it has no control
room with a store, so it is its own control room and records only what its
own store (if any) holds. A Run hired there leaves no durable record, and a
funded hire there is refused for want of a ledger
(`:dvergr.resource/resource-store-unavailable`). A memory room has a store,
so a fork of it records its Runs in the memory room.

**Laws.**

- **A1 one ledger.** Every wallet, grant, Run record, Attempt and receipt is
  in exactly one control room's evidence plane; no world holds any.
- **A2 conservation.** Per commodity, minted = Σ balances + Σ spent, in every
  reachable state, whatever worlds fork, merge or are discarded: a fork has no
  ledger of its own.
- **A3 settlement independence.** Merging or discarding a world neither
  removes nor changes evidence: a discarded world's Runs stay, terminal,
  tagged with their world.
- **A4 disjointness.** A world's settlement delta never carries evidence
  attributes. Every `:ctx` merge refuses one
  (`:dvergr.room.evidence/evidence-in-settlement`, in its precheck, before
  anything is written), so no merge can add, change or revert evidence. The
  evidence attributes are those of the Run, Attempt, Scorecard and Review
  schemas and of the conserved-resource ledger, derived from their schemas in
  one place (`dvergr.room.evidence.attributes/attribute-namespaces`).
- **A5 grants.** A fork's grant (`:fork-opts {:grant …}`) is a wallet in its
  control room owned by the fork's world; it returns to its funder when the
  fork settles, either way. A top-level Run hired in a fork is funded from
  the fork's grant, or from the control room's root wallet when the fork has
  none (`dvergr.resource/funding-wallet`); a fork whose world inherited a
  grant it does not own (a fork of a granted fork, without a grant of its
  own) funds no Run (`:dvergr.resource/unfunded-world`).
- **L-isolation.** Discarding world W leaves its parent's work plane exactly
  as before; the evidence plane may have grown only by records tagged with W
  or a world below it.
- **L-terminal.** Every Run reaches a terminal status, and its settlement
  status records what happened to its world. A Run a stopped process left
  running is failed at the next start, and its world, which did not survive
  the stop, is recorded discarded (`dvergr.agent.run/reconcile-orphaned-runs!`).

Chat usage records (`:ledger/*` and `:budget/*` of a chat,
`dvergr.chat.accounting`) are a chat's own accounting, written where the chat
is kept, and are not evidence attributes.

## Multi-system settlement guarantee

The universal guarantee is **prechecked, journaled, and recoverable**, not
cross-backend ACID atomicity.

Spindel can preflight every system and then settle them in a deterministic
order. Because heterogeneous stores do not share a transaction coordinator, a
failure can occur after one system has merged. Settlement must therefore record
per-system progress and be safely resumable or compensatable.

A Yggdrasil `CompositeSystem` may provide a single causal visibility gate where
all readers resolve through that composite, especially for co-located CRDT
systems. It does not make arbitrary external backends universally rollbackable.
Dvergr and Simmis must not claim stronger atomicity than the selected systems
provide.

## Fork policy

What a world fork receives is decided where it is created. `ygg/fork!` (spindel) takes:

```clojure
{:purpose   :run | :workroom | :room | :particle | :proposal | ...  ; descriptor tag
 :owner     owner-id                     ; initial affine settlement owner
 :systems   :all | :none | #{system-id ...}   ; systems visible and branched
 :mode      :following | :frozen         ; overlay relation to the parent
 :snapshots {system-id snapshot-id}      ; pin systems at fixed values
 :rights    {system-id :write}}          ; explicit grants
```

Dvergr adds the rest on its own layers: a Run world's settlement policy
(`:automatic`, `:review`, `:discard`, `:deferred`, on the RunWorld), the effect
policy of the world (handlers in world state, [effects.md](effects.md)), and its
resources (a governed transfer from the parent's wallet, below). A room's own
context is a fork with `:systems :none` that registers only that room's systems;
a Run world is a `:purpose :run` fork of it, with all of them.

Spindel accepts only the enforceable `:write` right. It rejects `:read` and
`:fork` instead of placing an unenforced label in the descriptor; those rights
belong here once the substrate and SCI capability boundary can enforce them.
Simulations and inference should default to no live external effects unless
explicitly granted; eventually Kontor allocations should bound the fork policy
a child may receive.

Inference worlds follow this. The sandbox's `infer/smc-infer`,
`infer/importance-sampling` and `infer/kernel-infer` (foerster's inference on
Spindel worlds) run in fresh worlds by default (`:world-policy :fresh`): a fresh
world has no room state, and a stable handle called from an inference world
outside its owner's lineage throws (`dvergr.runtime.ctx/selected-world`). A
model that needs room state passes `{:world-policy :fork}`: each particle and
resampling descendant then owns a frozen canonical Yggdrasil fork, discarded
once the particle results are captured ([agent-programs.md](agent-programs.md)).

## Adoption: handing a fork to a durable owner

A Run that completes in review mode keeps its world open. Promotion hands that
open fork to a durable owner (a Simmis ForkSet, a long-lived child Room) through
`dvergr.rooms.forks/adopt!`. Its `:prepare!` callback must persist the
prospective descriptor and owner before Spindel transfers authority. A
successful transfer detaches the transient Room and returns the adopter's sole
process-local `ForkHandle`; a preparation failure leaves the review world open.
If durable preparation succeeds but transfer fails, `adopt!` returns
`:prepared? true` and the receipt. The adopter owns compensation in its
durable store. Persist the descriptor and the fork ancestry needed for
settlement. The handle is process-local.

`dvergr.rooms.forks/partition-adoption!` divides the adopted fork into named,
disjoint sets of systems covering the whole fork. The owner can derive the
leaf ids before partitioning. Repeating the same split returns the same leaves.
For each leaf, `dvergr.rooms.forks/settle-adoption!` runs the host's preparation
and settlement callbacks. If the post-commit hook fails after a decision lands,
`dvergr.rooms.forks/retry-settlement-commit!` retries that hook. Release the
adoption with `dvergr.rooms.forks/release-adoption!` once the whole tree settles.

| Recovery state | Owner and retry |
|---|---|
| The adopted root is still `:transferred` after the split was refused | Retry `partition-adoption!` with the recorded leaf plan. |
| The root is `:partitioned` and filing its leaf descriptors failed | The adopter retries its durable filing transaction with the same proposal and leaf IDs. Repeating `partition-adoption!` with the same plan returns the same leaves. |
| Settlement was refused and compensation failed | The adopter retries its own compensation transaction against the original settlement intent. The node is still owned by the adopter. |
| The stores settled and the node reports `:fork/settlement {:status :commit-failed}` | Call `retry-settlement-commit!` with the node. The original callback runs against the landed outcome. |
| The substrate reports `:incomplete` | The substrate owner must recover the affine operation before any application commit retry. |
| A deferred Run's discard projection could not be compensated | Use `retry-deferred-discard-abort!` on that deferred Run world. |

Affine possession is not a current grant on the merge targets. Product adopters
must check human decision authority and current originating-room grants before
journaling a merge. `dvergr.system.rooms/assert-fork-merge-permitted!` supplies
the room-grant preflight for a fixed partition leaf; partition even a singleton
world before using it. Call it in the trusted `prepare!` callback with the
actual leaf handle and origin slug resolved from the adopter's durable room
identity, not caller-supplied descriptor ancestry. It checks only that leaf,
refuses unavailable protected deltas, and leaves discard/commit-only recovery
possible after revocation. This preflight is not atomic with an independent
grant writer. `dvergr.system.rooms/registry-system-for` resolves runtime system
names through the canonical registry rules so a product can separately enforce
its human per-target permissions without duplicating those naming rules.

The durable half belongs to the adopter and is not in this repository: store the
descriptor as a GC root, index its systems, journal per-system settlement, and
after a restart reopen the named Datahike/Geschichte branches under that
ownership claim (never deserialize the old Spindel reactive context).

## Laws and characterization tests

The implementation should satisfy these laws before higher-level APIs depend on
it:

1. **Isolation:** a child write is invisible to parent and siblings before
   settlement.
2. **Basis:** every system contribution is diffed from the fork-time basis, not
   from timestamps or a moving parent head.
3. **Immediate parent:** settling a nested fork changes only its explicit parent.
4. **Single settlement:** merge, discard, and transfer are mutually exclusive and
   idempotent at the public boundary.
5. **Transfer:** after adoption, the previous owner cannot settle.
6. **Quiescence:** no worker may access a substrate after settlement begins.
7. **Explicit runtime reduction:** generic child engine state never leaks back by
   substrate settlement.
8. **Recoverability:** interruption after any per-system settlement step can be
   detected and safely resumed or surfaced.
9. **Restart:** adopted durable branches remain live GC roots; abandoned
   process-local branches are reclaimable.
10. **Particle independence:** resampled particle worlds never alias writable
    external systems unless the policy explicitly declares sharing.
11. **Attenuation:** a child cannot acquire systems, effects, or resource rights
    not delegated by its parent.
12. **Projection identity:** Room, Run, Proposal, UI, and audit projections refer
    to the same fork ID/descriptor rather than minting parallel fork identities.

# Worlds, savepoints and budgets

dvergr's Run worlds, budgets, resume and Attempt worlds are instances of the
spindel primitives, so the laws spindel states (and tests) hold for them too.
How each maps, as built:

| dvergr | spindel primitive | as built |
|---|---|---|
| Run world: `dvergr.agent.world/open!` → `d/fork-room` → a `ygg/fork!` handle the work Room owns and settles (merge, review, discard) | a world fork (`ForkHandle`) | the Room keeps the canonical handle; RunWorld adds only Run policy |
| Run budget: `dvergr.resource` wallets (Kontor), conserved transfers keyed by Run | `PResourceAuthority`: `grant!` on fork, `return!` on discard, `escrow!`/`claim!` across a process boundary | not used: v2 worlds own wallets directly (a Run world its Run's, a granted `:ctx` fork its own, `dvergr.system.forks`); the old engine's `PResourceAuthority` over the ledger was removed with the old engine's scopes, and escrow across a process boundary comes back with step 7 |
| model spend of a Run | a resource in the authority | a Run allocated microdollars pays its model spend from its wallet: `chat.context/account-usage!` charges each cost through `resource/*spend-wallet*` (bound by the LLM loop; unlike `*model-scope*` it restricts no provider); a cost beyond what is left takes the rest and exhausts the budget, and the Run's budget is at most its wallet. Each debit has a fresh id (`resource/charge-spend!`), so a retried call is not charged effectively once |
| model dispatch governance of a Run | — (host policy over the ledger) | `resource/model-scope` resolves it from the Run's durable allocation, never its balance. A `model-dispatches` allocation spends one per egress (`:admission?`, `dispatch/admit-model-dispatch!`). A Run allocated with `{:money-governed? true}` (`resource/allocate-run!`, recorded as a ledger marker in the wallet transaction, even when the wallet opens empty, `resource/run-dispatch-policy`; a child of such a Run inherits it) reserves a conservative bound of each dispatch's cost from its wallet before egress (`dispatch/reserve-dispatch!`), is refused before egress when the wallet cannot cover it or no bound exists (`::dispatch/unbounded-dispatch`), settles the reported cost and returns the rest, with no `model-dispatches` unit needed. `:list-price? true` also reserves and settles a subscription model (`:list-price-of`) at its list price model's prices (`dispatch/charged-model`), so its calls draw the wallet down; a subscription request that sets no output limit is bounded by the model's own `:max-output` (`dispatch/output-limit`). A microdollars-only Run that opted into neither is not governed: its spend is charged after each call, as in the row above |
| pools and funding chains of Runs | — (host policy over the ledger) | a trusted host opens pools, closable wallets under the Room root, and funds and empties them from the root under its own stable ids (`resource/open-pool!`, `resource/fund-pool!`, `resource/return-from-pool!`, `resource/pool-balance`, `resource/close-pool!`). A money-governed Run allocated with `{:draw-from [pool root]}` (initial allocation possibly empty; the chain is written with its wallet and is part of `resource/run-dispatch-policy` and `resource/model-scope`) draws what a reservation lacks, whole, from the first wallet of its chain that covers it, before egress (`resource/top-up!`, under the Run wallet's lock); none covers it: `::dispatch/insufficient-funds`. Its seal returns its draws in reverse order, each up to what it supplied (the seal predicate bounds each return to a source by what was drawn from it), the rest to its refund-to, and a pool seals after the Runs that drew from it (`dvergr.resource.seal`). Pools are durable: only the host's close ends one (a durable request); boot recovery keeps an open pool open with its balance, returns the dead Runs' draws to it and restores its custody, so the next process uses it as before. A child's chain only narrows its parent's (its parent's wallet and the parent's entries); a child drawing from its short parent tops the parent up from the parent's chain |
| turn savepoints (`:conversation/turn`, persisted on the Run) | `savepoint`, `savepoint.portable/persist` | persisted without an escrow |
| `program/resume!`: a new Run in a Run world forked at the savepoint's snapshots | `portable/hydrate-into!` | dvergr forks the world and keeps the handle; `hydrate-into!` makes it the savepoint's continuation (seed and sequence, bookkeeping cleared, pinned components repinned, `continue-llm-run` started as the session's computation before the Run's first step); the supervisor drives the loop from the recorded step, and the session ends with the Run. Resume comes back with step 7: a stopped Run's wallet closes with it (its remainder returns to its grant source), and the resumed Run is granted its own; escrow is for a planned handoff across a process boundary ([runs.md](runs.md)). A resumed Run without a wallet starts with its budget minus what the stopped Run's chat spent |
| effect handler configuration in world state (`[:dvergr/effects :handlers]`, inherited by forks, composed) | savepoint handler tables in world state (`[:savepoint/handlers]`, inherited by forks, replaceable) | two tables: dvergr's holds portable effect specs with a composition algebra, spindel's maps savepoint sites to functions; one convention would rename keys and add no guarantee |
| Attempt worlds: one forked world per cell, discarded after scoring | a `world-scope` over the experiment's worlds | not a scope: each cell's Run pays from a wallet of its candidate's budget (the preflight reports the cells × per-Run cap), cells settle `:discard` after certification and cleanup groups join the teardown. A scope pays once an algorithm runs over Attempts (SMC, MCTS: resampling agent runs, branching at savepoints) |

SCI effects stay tail-resumptive handlers ([effects.md](effects.md)): SCI code
is not CPS-transformed, so its effects cannot be spindel effects. The effect
*mechanism* in the sandbox stays dvergr's.
