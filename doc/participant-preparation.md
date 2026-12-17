# Participant preparation

Joined conversational participants prepare their SCI context, extension namespaces,
tool context and model metadata on the existing supervised native executor, not
on Spindel's event drain. A cold namespace compilation therefore does not prevent
another participant in the same Room from making reactive progress.

Preparation precedes creation of the turn's Run. Its Room retains a process-local
lease **before** worker dispatch, scoped to the exact Room and participant
incarnations. Admission is nonblocking and bounded (64 outstanding preparations or
context retirements per Room, with one logically active preparation per joined
participant). These native handles are excluded from persisted metadata and from
forked Room copies.

Publication contends with cancellation under the Room and worker-scope fences.
Leaving a participant requests cancellation but does not treat Future cancellation
as worker exit. Forking, replacing or closing a Room requires physical worker and
cleanup acknowledgement. Failed cleanup keeps ownership retained and prevents
unsafe context release. A successful reactive handoff can admit the next FIFO turn
before its final physical acknowledgement; the native lease still fences snapshots
and teardown until that acknowledgement arrives.

Extension expansion forks the SCI interpreter and publishes it through the stable
Spindel component reference with expected-identity replacement. User vars, functions
and atoms survive expansion. Native extension resources remain owned by the exact
interpreter environment that installed them; projected children receive their own
ownership records, not their parent's cleanup chain. Narrowing retains the existing
fresh-context semantics. Tools for the first expanded turn use the staged interpreter,
not the previously published interpreter.

The daemon and lite client stop ingress, join dashboard refreshes, close
rooms and drain ledgers before releasing stores. If shutdown stalls,
[release-rooms!](../src/dvergr/orchestration/daemon.clj) reports the
outstanding work and retains resources for a retry.

## Speculation and shutdown

The [speculative combinators](../src/dvergr/discourse.clj)
`simulate-reply` and `imagine-conversation` return a shared Spindel
computation. Its host worker creates a `:none` fork, waits for the reply
or workflow result, then discards the fork in `finally`. This fork shares
the execution world. Its messages stay out of the parent transcript,
but external effects can still occur. A failed discard can leave a
registered child for explicit cleanup.

Call `dvergr.discourse/close-room!` on the host. It fences new work,
cancels existing work and waits for physical completion. A top-level
room owns its world. A `:none` fork owns its tasks in the shared world.
Closing a `:ctx` fork stops its runtime and leaves the settlement
decision open. Use `merge-room` or `discard` to settle it.

If work remains at the deadline, close returns a map with `:status :stuck`
and an `:open` report. Keep the room and its resources available and
retry close. Successful close returns nil. The
[REPL client](../src/dvergr/clients/client.clj) returns `:closed` on
success and passes through the stuck report.

Room cache teardown also retains a native receipt before detaching any cached
interpreter. It attempts every entry, acknowledges only successful releases, and
keeps failed entries for an explicit close retry. Unregister and context closure
cannot proceed while that receipt is incomplete; successful entries are not
released again on retry.

Cached interpreters are also checked against the exact Room monitor and execution
context before synchronous or staged reuse. The existing sandbox-work lifecycle
already refuses raw registry replacement by another incarnation or execution
context; no second replacement policy is introduced here. The host must close the
old Room first, then retry registration. The defensive cache identity check also fails closed if host
code otherwise introduces a stale cache entry; it never transfers or releases the
predecessor's authority on the replacement's behalf.

## Boundaries

- An inbox cancel directive is still queued behind initialization; leaving, host
  stop and Room lifecycle cancellation reach preparation directly.
- Roomless participants do not have a Room lifecycle lease.
- Direct synchronous host context constructors are not universally asynchronous;
  competing mutation of a joined participant's live context is fenced.
- This is in-process resource ownership, not durable resumption of native workers
  after process loss, and does not change Run accounting or model-call timeouts.
- The existing child-context partial extension-rebind failure cleanup gap is not
  resolved by this change.
- The existing extension registry's `release!` skips individual extension release
  failures. Cleanup receipts fence errors propagated by the SCI/resource release
  boundary; they do not strengthen that separate extension-release contract.
- Retained cache release runs synchronously on the host teardown thread. Native
  release functions are not interruptibly bounded by the preparation-worker join
  deadline; a stuck native release can still require operator intervention.

Deterministic tests intercept a real host namespace-load boundary, verify sibling
progress and cancellation, and retain resources until native exit. Further tests
cover interpreter expansion, per-world cleanup, rejoining the same Participant,
cleanup failure, shutdown retries and retained context receipts. No paid provider
or timeout increase is required.
