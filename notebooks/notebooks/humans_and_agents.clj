(ns notebooks.humans-and-agents
  "Live Clay notebook: humans + agents in a long-lived dvergr.discourse Room —
   addressed routing, background tasks, and the fork→propose→merge/discard
   lifecycle (the coding-agent isolation story).

   Reuses `examples/humans_and_agents.clj`'s `scripted-agent` and
   `make-indexer` helpers and drives each demo inline (never calls the
   example's `run`/`-main`). All agents are scripted mocks — no API keys, no
   network; swapping in a real LLM agent doesn't change the primitives. Every
   demo's room owns a fresh world; closing the room releases it."
  (:require [notebooks.support :refer [settle]]
            [datahike.api :as dh]
            [dvergr.discourse :as d]
            [dvergr.discourse.human :as human]
            [dvergr.discourse.background :as bg]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.substrate.systems :as systems]
            [org.replikativ.spindel.combinators :as comb]
            [org.replikativ.spindel.core :as spindel]
            [yggdrasil.adapters.datahike :as ygg-dh]
            [scicloj.kindly.v4.kind :as kind]
            [humans-and-agents :as ha]))

;; # Humans, agents, and substrate forks
;;
;; This notebook walks four primitives that underpin coding-agent workflows
;; (the kind opencode / Claude Code subagents run on):
;;
;; 1. **Humans as discourse participants** (`dvergr.discourse.human`) — a
;;    human's id is a routing endpoint; an `on-receive` callback hands each
;;    inbox message to the embedding app's transport.
;; 2. **Background tasks with notifications**
;;    (`dvergr.discourse.background/spawn-task!`) — fire-and-forget a goal, get a
;;    typed `:task-complete` notification back.
;; 3. **Branch + merge** (`dvergr.discourse/fork-room` + `propose-merge!` +
;;    `merge-room` / `discard`) — fork the room, let an agent work in isolation,
;;    raise a merge proposal, then **accept** (`merge-room`) or **reject**
;;    (`discard`) through the fork's affine settlement handle.
;; 4. **Substrate isolation** — the worker's side effects (a datahike write) are
;;    real, but happen in a *branched copy*; the parent is untouched until accept.
;;
;; To capture what humans *receive* as data, we use a collecting `on-receive`.
;; `ask!` asks from the host: `d/ask` and its timeout are created in the room's
;; world (`d/with-room`), and `spindel/value` is the host's demand for the reply.

(defn collecting-receive
  "Returns [received-atom on-receive-fn]. The fn conj's each inbound message
   (the bits we care about) onto the atom."
  []
  (let [received (atom [])]
    [received
     (fn [msg]
       (swap! received conj
              {:from         (:from msg)
               :content      (:content msg)
               :notification (some-> msg :metadata :notification/type)}))]))

(defn ask! [room target content]
  (d/with-room room
    (spindel/value (comb/timeout (d/ask room target {:content content})
                          2000 {:content "[timed out]"}))))

;; ## Demo 1 — humans + agents, addressed routing
;;
;; Two humans (alice, bob) and one agent (sage). Each human asks sage a question
;; addressed directly; sage replies to each, addressed back.

(def demo1
  (let [room (d/make-room {:id :nb-demo-1 :ctx (rctx/world)})
        [alice-rx alice-recv] (collecting-receive)
        [bob-rx bob-recv]     (collecting-receive)]
    (d/join room (human/human-participant {:id :alice :on-receive alice-recv}))
    (d/join room (human/human-participant {:id :bob :on-receive bob-recv}))
    (d/join room (ha/scripted-agent :sage ["The weather is fine."
                                           "Cardinality is 3."]))
    (d/post! room (d/message :alice :sage "What's the weather?" nil nil))
    (d/post! room (d/message :bob :sage "Cardinality of a 3-set?" nil nil))
    (settle "both replies" #(and (seq @alice-rx) (seq @bob-rx)))
    (d/close-room! room)
    {:alice-received @alice-rx
     :bob-received   @bob-rx}))

;; What alice received (addressed to her):

(kind/table (:alice-received demo1))

;; What bob received (addressed to him):

(kind/table (:bob-received demo1))

;; ## Demo 2 — background task + notification
;;
;; Alice fires a background task and goes about her day. When sage finishes,
;; alice gets a typed `:task-complete` notification in her inbox.

(def demo2
  (let [room (d/make-room {:id :nb-demo-2 :ctx (rctx/world)})
        [alice-rx alice-recv] (collecting-receive)]
    (d/join room (human/human-participant {:id :alice :on-receive alice-recv}))
    (d/join room (ha/scripted-agent :sage ["Sources reviewed; PR ready."]))
    (bg/spawn-task! {:room   room
                     :agent  :sage
                     :task   {:content "Research X and prepare a PR"}
                     :notify :alice
                     :metadata {:project "X"}})
    (settle "the task notification" #(some (fn [m] (= :task-complete (:notification m))) @alice-rx))
    (d/close-room! room)
    @alice-rx))

;; Alice's inbox — note the `:notification` column carries `:task-complete`:

(kind/table demo2)

;; ## Demo 3 — propose → accept (fork → merge)
;;
;; Alice asks a coder for a feature; the coder works in a **forked** room
;; (`fork-room`) and raises a merge proposal (`propose-merge!`). The open
;; proposal shows up in `pending-proposals`. Alice accepts, and `merge-room`
;; folds the fork's log back into the parent room. This is the log/bus-based
;; model — no proposal schema, no datahike needed.

(def demo3
  (let [room  (d/make-room {:id :nb-demo-3 :ctx (rctx/world)})
        _     (d/join room (human/human-participant {:id :alice :on-receive (fn [_])}))
        ;; Fork the room; the coder works in isolation on the sibling. The coder
        ;; is NOT joined to the parent — it works only inside the fork.
        fork  (d/fork-room room)
        _     (d/join fork (ha/scripted-agent :coder ["Proposed: add :feature/x with default {}"]))
        ;; The coder does its work; we capture its reply as the proposal note.
        reply (ask! fork :coder "design :feature/x")
        ;; The coder signals the fork is ready for review.
        proposal (d/propose-merge! fork :from :coder :note (:content reply))
        ;; The open proposal is enumerable on the fork's log.
        pending  (d/pending-proposals fork)
        ;; Alice ACCEPTS → merge the fork back into the parent room's log.
        _        (d/merge-room room fork)
        result   {:proposal-note   (:note proposal)
                  :pending-before  (count pending)
                  :parent-log-size (count (d/log room))}]
    (d/close-room! room)
    result))

(kind/pprint demo3)

;; ## Demo 4 — propose → reject (fork → discard)
;;
;; Same setup, but alice rejects. The fork is `discard`ed — its participants are
;; dropped and nothing merges — so the parent room's log is left unchanged.

(def demo4
  (let [room  (d/make-room {:id :nb-demo-4 :ctx (rctx/world)})
        _     (d/join room (human/human-participant {:id :alice :on-receive (fn [_])}))
        log-before (count (d/log room))
        fork  (d/fork-room room)
        _     (d/join fork (ha/scripted-agent :coder ["Proposed: rename :feature/x to :feature/y"]))
        reply (ask! fork :coder "what should :feature/x be named?")
        proposal (d/propose-merge! fork :from :coder :note (:content reply))
        ;; Alice REJECTS → discard the fork; the parent log is untouched.
        _        (d/discard fork)
        result   {:proposal-note             (:note proposal)
                  :log-before                log-before
                  :parent-log-size-unchanged (count (d/log room))}]
    (d/close-room! room)
    result))

(kind/pprint demo4)

;; ## Demo 5 — substrate-isolated propose → accept (yggdrasil)
;;
;; The worker transacts into a yggdrasil-managed datahike registered in the
;; room's world. Until **accept**, the parent's datahike is unchanged — even
;; though the worker's transaction already ran in the branched copy. This is the
;; coding-agent isolation guarantee: the worker's side effects are real, they
;; just happen in a branched copy of the substrate.
;;
;; The worker is `ha/make-indexer`: its handler's task names the world it runs
;; in (`spindel/current-world`, the fork's when it is joined to the fork) and writes
;; to that world's `worker-kb` off the world (`host/blocking`); the store
;; resolves to the fork's branch. A `:ctx` fork has a world of its own, and
;; `merge-room` settles it through its yggdrasil record: the branched store
;; merges into the parent's.

(def demo5
  (let [;; A yggdrasil-managed datahike for the worker's knowledge base.
        worker-db-cfg {:store {:backend :memory :id (random-uuid)}
                       :keep-history? true :commit-graph? true
                       :schema-flexibility :write}
        _ (dh/create-database worker-db-cfg)
        worker-conn (dh/connect worker-db-cfg)
        _ (dh/transact worker-conn
                       [{:db/ident :kb/topic :db/valueType :db.type/string :db/cardinality :db.cardinality/one}
                        {:db/ident :kb/note  :db/valueType :db.type/string :db/cardinality :db.cardinality/one}])
        room (d/make-room {:id :nb-demo-5 :ctx (rctx/world)})
        notes #(count (dh/q '[:find ?n :where [_ :kb/note ?n]]
                            @(:conn (systems/system (:ctx room) "worker-kb"))))
        ;; Register the KB in the room's world: an explicit world, never an
        ;; ambient one.
        _ (systems/register! (:ctx room) (ygg-dh/create worker-conn {:system-name "worker-kb"}) :kb)
        _ (d/join room (human/human-participant {:id :alice :on-receive (fn [_])}))
        ;; A substrate-isolated fork: writes in the fork land on the BRANCHED
        ;; copy, invisible to the parent until merge.
        fork (d/fork-room room {:isolation :ctx})
        ;; The worker joins the fork only, so it runs in the fork's world.
        _ (d/join fork (ha/make-indexer))
        ;; The worker transacts a note — into the fork's branched KB.
        _ (ask! fork :indexer "index this note")
        ;; The worker signals the fork is ready for review.
        proposal (d/propose-merge! fork :from :indexer :note "note indexed in fork")
        ;; Before accept: parent's KB is UNCHANGED — the write is isolated.
        count-before (notes)
        ;; Accept → merge the fork's branched substrate back into the parent.
        _ (d/merge-room room fork)
        count-after (notes)
        result {:proposal-note       (:note proposal)
                :parent-notes-before count-before   ; 0 — fork isolated
                :parent-notes-after  count-after}]  ; 1 — merged on accept
    (d/close-room! room)
    (dh/release worker-conn)
    result))

(kind/pprint demo5)

;; Before accept the parent KB has **0** notes — the worker's write lives only
;; in the isolated fork; after accept it has **1**.

;; ---
;;
;; Source: [`examples/humans_and_agents.clj`](../../examples/humans_and_agents.clj).
