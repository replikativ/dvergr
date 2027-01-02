# Versioned room contract

The 0.3 daemon uses this contract for a single host controlling a durable
room. It supersedes the first-access branch model in [section 6](spec-v2.md).
The application and the host must agree on who controls each provider.
Test and migrate on a cold copy with no live predecessor, no unresolved
legacy settlement and an inventory of protected backend versions. Preserve
the original room and journal. Once any candidate publication starts, recover
forward on that copy.

## Datahike 0.8.2087

The host uses the released guarded writer. It does not depend on the
proposed branch-registry changes or on a new storage format. Keep automatic
storage GC off. A collector that snapshots the set of branch names can miss
a branch created while it walks that set, especially when its source moves
or is deleted and reused. Run destructive collection only with exclusive
ownership and no branch creation, deletion, writes or active worlds.

All branches in a Datahike store share one registry. Yggdrasil serializes
private branch creation and removal per physical store in this JVM. Run
checkpoint pins for Datahike and Geschichte take the same lock, including
when confirming a pin after a retry. Acquire the host grant before taking
the registry lock. Private writes and reads can still run concurrently.

Other processes and direct branch changes outside this lock can exhaust
the 0.8.2087 registry retry bound. Keep a single owner and retain failed
cleanup for reconciliation. A missing acknowledgement never permits
repeating a publication. The [cold upgrade rehearsal](upgrade-rehearsal.md)
covers restoring a clean copy and verifying the offline original.

## Authority and lifetime

1. A room is identified by its durable id and incarnation. A process-local
   operation also checks its exact world. Reopening an incarnation needs the
   original control store and store identities. Reusing a name creates a new
   incarnation. Deny admission during recovery and retirement.
2. The host owns provider leases. A fork inherits immutable registrations and
   writes privately through a task. No agent receives a provider, writer or
   connection. Resolve a mount and check current authorization before use and
   before returning a value, including a cache hit. Revocation invalidates
   outstanding results. Every operation owns its holds until physical completion.
3. The scheduler claims a slot once in the control store. The Run wallet
   exists there too. Forking a world cannot copy spending authority. A transfer
   consumes the old claim. A partition must be disjoint and exhaustive.
   Credit each child by a uniquely named transfer and close or refund once.
   A lost receipt remains pending until the ledger establishes its outcome.
4. Freeze selected writes and the full dependency set, including unchanged
   authorization inputs. Refuse a partial selection if omitted private edits
   could have contributed. Refuse untracked negative reads. Bind a decision
   to these entries, room, actor, grants and effect id. A moved target requires
   new preparation and review. Never silently replace a guard.
5. Check authority at decision and dispatch. Hold exclusion over changes to
   relevant grants and guard inputs through dispatch. Hosts that cannot
   provide this exclusion must refuse publication. Serialize a durable intent
   before an external effect. Never replay an uncertain dispatch. Observe
   exact versions and reconcile the successful prefix. Record adoption before
   exposing a late registration. A matching backend head alone cannot
   establish host membership. An interrupt while waiting for an accepted
   operation cannot turn a successful landing into a refusal. Keep the fence
   through the physical reply and record its outcome before restoring the
   caller's interrupted status. A failed review must release its own holds.
   The owner of a borrowed hold remains responsible for it.
6. On startup read every interrupted intent before cleanup. Prove former
   operations quiescent, reprotect versions and reconcile observations. Retain
   holds across timeouts and uncertain receipts. Require separate evidence of
   business and wallet settlement. A crash must never convert uncertainty
   into authorization, a refund or permission to delete.
7. Persist retirement before revoking access. Block further admission and
   drain operations, reviews, wallet obligations, publication records and
   dead-session roots. Delete owned physical data only after this barrier.
   Release attached providers without deleting them. Resume unfinished
   retirement at startup with the same effect identities.

### Reclaiming a stopped process

Inventory every provider, including stores that the fork inherited but
did not publish. A knowledge base can still have a hold when the only
publication was a file change. First prove that the prior process stopped,
protect the decisions and retained reviews it left behind, then settle
them. Only remove a session from a provider when the host controls all
uses of that session there. For a shared provider this may require
coordinating multiple rooms. A single publication receipt cannot authorize
this cleanup. Check the remaining holds again after reopening.

## History and interrupted publication

For a daemon merge into the canonical Room, freeze the child's message
suffix at the stopped cut. Validate typed envelopes and require a lossless
portable data round trip before dispatch. Write the suffix into the same
fork row as the canonical decision. Preserve any preexisting wallet. A
message-only merge checks its read guards under exclusion and commits by
writing that row. When both the acknowledgment and immediate readback
fail, live reconciliation requires that exact row and a separate business
and wallet confirmation. Absence or a different row cannot approve import.
An interrupted waiter still owns any submitted store request through its reply and records its outcome before returning.

Boot verifies the room incarnation and checks the exact publication
receipt. Only a landed decision imports the suffix. A partial or
unresolved publication cannot import it. Import via the ordered durable
bus as history without live delivery. A retry deduplicates by message id
even after part of the suffix landed. Clear the pending suffix only after
successful import or proof that the decision did not land. The wallet
still requires its own settlement evidence. External hosts supply their
own control journal.

## Local mail

The daemon's first explicit mailbox configuration grants that room access
to the local Briefkasten database. The inventory records its physical
store identity and canonical path. Future starts require the same grant.
The configured account and IMAP service stay with the daemon. Forks inherit
the local store through the ordinary version cut. A sandbox inbox handle
always resolves in the selected world, including a handle kept across a cut.
A sync requires a current write grant, runs under canonical exclusion, and
refreshes the application view. A private triage edit cannot send mail
or touch IMAP. Shutdown joins sync before closing the host account.

## Embedding a room

A host can read a Room's identity (`:id`, `:incarnation`), its Spindel world
(`:ctx`) and whether it has a store (`:store`). Use `discourse/participant-ids`
to inspect addresses. Leave participant, bus and lifecycle state to Dvergr.
A trusted host can borrow the Room's own Datahike connection through
`dvergr.room.store/room-connection` to install its application schema or
pin a read. This forces a lazy store. Only the owner releases the connection.
For ephemeral host bookkeeping such as the last synchronized revision of a
workspace, use the application atom from `dvergr.agent.workspace/host-state`.
It is never merged, restored or used to decide access. Keep durable evidence
in the relevant store.

## Using a Memory

A host acquires the native providers once. A child inherits an immutable
map of registrations at the fork cut. A later attachment to the parent
leaves an existing child unchanged. A new Run inherits the authorized
registrations present at its own cut. A detached Memory can be excluded
from that new cut. Revocation after admission blocks use and publication.

* In a Spindel spin or task use `dvergr.substrate.systems/query` with
  a system id and a pure reader. A spin tracks its dependencies. In a
  private task use `systems/write` with a retryable writer.
* On a host use `systems/read!` or `systems/edit!` with an explicit world.
  A callback returns realized data. Keep native handles, lazy database
  cursors and external effects outside the callback result. A trusted
  command against the root can use `systems/host-edit!` after checking
  policy. It works in a private child and waits for settlement. A pending
  scope must be reconciled before another attempt.
* For an already granted database call `ensure-granted-data!` or
  `ensure-granted-kb!` on the canonical host. A database created inside
  a private workspace instead has a staged owner grant. It remains hidden
  from ordinary discovery and enrollment until approved publication.
  A discarded provisional database is reclaimed only with evidence
  of unload, exact ownership, physical identity and absence of other holds.
* To combine divergent work, retain the source review, call
  `dvergr.rooms.world/prepare!` with a resolver and inspect the new
  decision. Approve its exact state. A subsequent target move invalidates
  that approval. Release each review separately. A proposal-only mount
  requires a separate host decision. Business books replay against the
  target under their required resolver. Wallets and Run evidence always
  stay in the control room.

### Reading across stores

Choose the version boundary before starting a read.

* For the current contents of several application stores, a trusted host
  can scope one Spindel `stores/view-many` to the granted registrations
  in one world. It selects one immutable version map. Keep every grant
  through delivery and realize the result inside the callback. A read
  needs no private branch.
* For intentional historical comparisons,
  `dvergr.substrate.datahike/with-snapshots!` honors each requested commit.
  Two snapshots opened on opposite sides of a publication can legitimately
  describe different versions, even inside the same query.
* For durable messages, sample the control database once under the host's
  lease. Use `dvergr.room.store.datahike/list-messages-at` for store filters
  or `messages-at` for ordered pairs of entity id and message UUID selected
  on that same value. The latter checks row identity and room membership.
  The host supplies audience checks and page bounds.
* On the same pinned control DB, `dvergr.room.store.datahike/run-family-at`
  returns a bounded tree of Run facts for that exact room, pruning fork
  edges before limiting. `dvergr.agent.run/runs` still includes fork evidence
  in a control room. Use `dvergr.scheduler.core/activity-at` on the room's
  own DB for schedule activity. Live progress and authority are separate.

A control database and a world map are independent. Joining them requires
an explicit relationship such as a Run's recorded input commits. Neither
a historical grant nor a wallet balance in a read result authorizes an
effect. Recheck live authority before delivery or dispatch.

### Refreshing a shared Memory

When room C publishes to a Memory also mounted in room A, A continues to
read its original version. Trying to publish an A decision based on that
version can already fail at the canonical guard, even before A refreshes.
This includes a decision that only changed a different store.

On A's trusted host, call `(systems/refresh! (:ctx room-a))` before opening
a new Run. The host checks room admission and read access to every root
registration under the publication fence. It reads the canonical heads in
sequence and returns `:refreshed`. A new Run can now read C's update.
Existing children keep their original versions and stale approvals remain
invalid. Rerun work that depended on an outdated input. For mergeable
edits, prepare against the new target and review the combined result again.

The [controlled room suite](../integration/world-candidate) exercises these
boundaries with the production dependencies. A world can protect versions
without granting authority to publish them. Publication across stores may
stop after a prefix. The host retains evidence and reconciles each effect.

## Release migration inventory

| Current owner | Responsibility during cutover |
| --- | --- |
| substrate/systems, substrate/geschichte, substrate/datahike, sandbox/mounts | Replace live system lookup by scoped reads and private task writes. Validate provider identity and retain leases. |
| runtime/preparation, system/room_preparation | Authorize mount registration. Route detach and lease release through retirement. |
| discourse, rooms/forks, system/forks | Inherit a world at the fork cut. Retain exact proposals. Transfer or partition settlement ownership separately from store changes. |
| agent/checkpoint, agent/evaluation | Protect exact checkpoints through recovery. Do not resume a Run from moving branch names. |
| rooms/scheduler, scheduler/occurrence | Keep admission, claim and result receipts in the control room. Prevent duplicate execution after restart. |
| resource/lifecycle, resource/ledger, resource/recovery | Keep Kontor authoritative. Reconcile receipts and seals before admission. |
| system/rooms | Fence deletion and release for owned databases and workspaces. Check incarnation and ownership on restart. |

An isolated store test cannot qualify these callers. Run the controlled room
against the real control store, scheduler and ledger with the pinned candidates,
then repeat on released artifacts. Exercise a late mount, divergent helpers,
a concurrent human change, a process loss after the first dispatch, a revoked
review and retirement with a pending read. Preserve the refusal suite on
Datahike 0.8.2080 separately from the guarded writer on 0.8.2087.

## Discarding a workspace

Fence admission before traversing child forks. A hired Run owns the
decision on its work fork. Cancel it and wait for its execution lease to
end before disposing of the remaining children. If the deadline expires,
report the pending close and keep the stores until that close can resume.

## Restoring a Run

A v5 checkpoint records two version maps with exactly the same keys. The
`:checkpoint/bases` map names the versions reached at the step gap.
`:checkpoint/review-basis` names the original parent version and physical
store identity for every inherited registration, including unchanged
dependencies. Both maps contribute to the checkpoint's content id. An
embedded host may opt a borrowed mount into checkpointing by supplying its
`:native` provider and setting `:dvergr.agent.checkpoint/durable?` in its
metadata. That permission allows the checkpoint owner to pin and sweep
this provider. It gives no permission to publish changes to its branch.

At restore the host presents both maps to Spindel. The private step versions
are pinned through admission, protecting their ancestry. The holder verifies
the original versions, ancestry, access and complete membership before the
successor claims the checkpoint or allocates resources. The successor starts
at the recorded step and retains the original versions as its merge guards.
A moved parent leaves the successor available for review. A legacy record
with store versions but no original comparison remains readable, and is
refused at resume on a hosted room. A new registration made inside the Run
has no inherited comparison and prevents writing a new checkpoint at that
gap.
