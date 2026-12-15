# Versioned query policies

Use this interface for deterministic observations and queries. For an
effectful agent that waits on events, see [continuous programs](room-cookbook.md#keeping-a-program-alive-across-messages).

An opt-in extension to [local participants](local-participants.md) for trusted controllers. Use the existing Geschichte repository registered in the room world and its existing Datahike room store. Other addresses can remain session-local.

## Program contract

Commit a single UTF-8 Clojure file, for example `agents/reviewer.clj`. Evaluating the file must return a policy. Keep the fold deterministic, total over the retained event history and small enough to replay. There is no namespace loading or dynamic dependency resolver in this first loader.

~~~clojure
{:revision :v2
 :initial {}
 :observe (fn [state {:keys [value]}]
            (let [job (:job value)
                  previous (get state job)]
              (if (> (:step value) (get previous :step 0))
                (assoc state job value)
                state)))
 :answer (fn [state job] (:status (get state job) :unknown))}
~~~

The host resolves a registered repository by system name. A logical commit UUID, relative path and SHA-256 digest identify the code within that repository. A keyword such as `:v2` is a descriptive revision. An installation ticket also contains a fresh generation and the exact program reference.

## Host lifecycle

The host supplies the live room, its stable room UUID, a trusted repository system name, a committed revision UUID and a predicate `approved?` that checks the exact address and program against reviewed references. These values come from the host's own registry and policy.

~~~clojure
(require '[dvergr.participant :as p]
         '[dvergr.participant.workspace :as ws]
         '[dvergr.participant.datahike :as pd]
         '[dvergr.participant.journal :as journal])

(def address [(:id room) :reviewer])
(def review (ws/describe room repository-id commit-id "agents/reviewer.clj"))
;; Review (:source review) and authorize (:program review) separately.
(def store (pd/journal room room-uuid approved?))
(def c (p/controller {:rooms {(:id room) room}
                      :speaker :lead :addresses #{address}
                      :journals {address store}}))
(def ticket (p/install! c address {:program (:program review)}))
(p/tell! c address :build-2 {:job :parser :step 2 :status :pass})
(p/ask! c address :parser)
(p/close! c)
~~~

Use `p/expose!` to provide the same five local operations in a trusted SCI session. Keep the journal and approval predicate in the host. A controller with a durable address refuses inline callbacks for it. An editor cannot grant itself approval by putting an approval field in its source.

After reopening the room and repository, build a new journal and controller with the same stable room UUID, address and repository registration. Call `(p/restore! new-controller address)` once the previous runtime has stopped. The host can inspect `(journal/snapshot store room address)` to see the current binding and ordered observations. Startup is explicit. There is no daemon-wide autoactivation.

* **Close** joins the local process and leaves an active durable binding for recovery.
* **Stop** records an inactive generation and retains history. Restore refuses it. A new explicit install can reuse that history.
* **Replace** loads a reviewed reference and replays the same events under it. Rollback uses replace with an older approved reference. It never resets the worktree, restores an old ticket or undoes already incurred effects.
* **Uncertain acknowledgement** requires reconciliation. Reopen the journal and restore in a fresh controller after stopping the old runtime. Reuse the original observation ID and payload. No automatic provider retry occurs.

## Storage boundaries

[The loader](../src/dvergr/participant/workspace.clj) reads Geschichte's committed tree, verifies the bytes and creates a retention ref under `refs/dvergr-residents/`. It uses a restricted SCI vocabulary. Review is required even with this restriction. The loader does not bound CPU or memory. The reference is retained conservatively, including after a failed evaluation or later rollback. No automatic ref pruning is implemented.

[The journal](../src/dvergr/participant/datahike.clj) adds a small schema on explicit initialization. A binding is keyed by room UUID and address. Each change records its generation, predecessor, program coordinates, active flag and replay position. Each observation points to its binding and records its accepting generation and sequence. The head and history are read from a single Datahike value. A missing position or duplicate observation identity stops replay.

A writer checks the current generation and cursor inside the Datahike transaction. The transaction stores an accepted observation before the live projection is updated. Installing or restoring a policy checks the expected binding and cursor before publishing its new generation. Failed activation after retirement can leave the local address empty. Inspect the durable binding before retrying. A new process must still pass approval and integrity checks.

The repository ref and Datahike binding are separate writes. A retained ref alone carries no authority. There is no cross-store atomic commit, general distributed lease or external authorization transaction. A host must keep approval current at activation and manage revocation separately. The journal covers participant history, not provider effects, budgets or outstanding reply delivery. Keep those with their existing owners. Full replay and an in-memory event index currently scale with address history.

[Lifecycle and fault tests](../test/dvergr/participant/datahike_test.clj) exercise real in-memory stores. The source of truth for approval belongs outside a candidate's branch.
