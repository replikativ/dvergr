(ns humans-and-agents
  "End-to-end example: humans + agents in a long-lived dvergr.discourse Room.

   Demonstrates the four primitives that build the foundation for the
   coding-agent workflows you find in opencode, openclaw, and Claude
   Code's subagent mode:

   1. **Humans as discourse participants** — `dvergr.discourse.human`.
      The human's id is a routing endpoint; agents address them
      directly; an `on-receive` callback hands each inbox message off
      to whatever transport the embedding app provides (here: stdout).

   2. **Mention-routed posting** — broadcast vs `@`-addressed routing,
      driven by parsing the user's message. Patterns the simmis chat
      ships with.

   3. **Background tasks with notifications** —
      `dvergr.discourse.background/spawn-task!`. Fire-and-forget a goal
      to an agent, get a typed `:notification/type :task-complete`
      message back in the human's inbox when done — Claude-Code-style
      'I ran it in the background, ping when ready'.

   4. **Branching + merging** — `dvergr.discourse/fork-room` +
      `propose-merge!` + `merge-room` / `discard`. Fork the room, let an
      agent work in isolation, raise a merge proposal, hand the human the
      result; `merge-room` folds the fork back, `discard` drops it. This
      is the multi-shot 'agent proposes, human approves' pattern that
      opencode / coding agents run on every diff.

   Every demo's room owns a fresh world (`dvergr.runtime.ctx/world`);
   closing the room releases that world and joins everything it ran.

   Run as an alias (`clojure -X:examples humans-and-agents/run`) or step
   through in a REPL. Uses scripted mock agents only — no API keys, no network.

   To extend with a real LLM, swap the scripted participants for
   `(dvergr.discourse.llm/llm-agent {:spec {:provider :anthropic :model
   \"claude-sonnet-4-6\" :system-prompt \"…\"} :tools #{:web_fetch
   :clojure_eval}})`. The discourse primitives don't change."
  (:require [datahike.api :as dh]
            [dvergr.discourse :as d]
            [dvergr.discourse.human :as human]
            [dvergr.discourse.background :as bg]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.host :as host]
            [dvergr.substrate.systems :as systems]
            [org.replikativ.spindel.combinators :as comb]
            [org.replikativ.spindel.core :as spindel]
            [yggdrasil.adapters.datahike :as ygg-dh]))

;; ===========================================================================
;; A tiny scripted "agent" — replays a sequence of replies in order.
;; In a real app this is dvergr.discourse.llm/llm-agent (Anthropic /
;; Fireworks / OpenAI / local). The shape is identical.
;; ===========================================================================

(defn scripted-agent
  "Participant that, on each inbound message, returns the next entry of
   `replies` as the value of its handler's task. When exhausted, emits
   nothing. Has a `:factory` so `fork-room` clones it correctly."
  [id replies]
  (let [remaining (atom (vec replies))]
    (d/participant
     {:id id
      :on-message (fn [_p msg]
                    (spindel/task
                     (when-let [next-reply (first @remaining)]
                       (swap! remaining subvec 1)
                       {:to (:from msg) :content next-reply})))
      :factory (fn [_] (scripted-agent id (vec @remaining)))})))

;; ===========================================================================
;; Helpers: a human's on-receive that prints and records. Real apps swap
;; this for a WebSocket push, a DB transact, a desktop notification, etc.
;; ===========================================================================

(defn- receiver
  "An on-receive for `user-tag` that prints each inbox message and conj's
   it onto `received`."
  [user-tag received]
  (fn [msg]
    (let [nt (some-> msg :metadata :notification/type)]
      (swap! received conj {:from (:from msg) :content (:content msg) :notification nt})
      (if nt
        (println (format "[%s] (notification :%s) %s — from %s"
                         user-tag (name nt) (:content msg) (:from msg)))
        (println (format "[%s] <- %s: %s"
                         user-tag (:from msg) (:content msg)))))))

(defn- wait-until [pred timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (cond (pred) true
            (> (System/currentTimeMillis) deadline) false
            :else (do (Thread/sleep 10) (recur))))))

(defn- new-room [id] (d/make-room {:id id :ctx (rctx/world)}))

(defn- ask!
  "Ask `target` in `room` from the host and wait for the reply message, or
   `{:content \"[timed out]\"}` after 5 s. `d/ask` and the timeout are
   created in the room's world (`d/with-room`); `spindel/value` is the host's
   demand."
  [room target content]
  (d/with-room room
    (spindel/value (comb/timeout (d/ask room target {:content content})
                                 5000 {:content "[timed out]"}))))

;; ===========================================================================
;; Walk through each piece
;; ===========================================================================

(defn demo-1-humans-and-agents
  "Two humans, one agent, mention-routed broadcast vs addressed."
  []
  (println "\n=== Demo 1: humans + agents in a room ===")
  (let [room (new-room :demo-1)
        alice-rx (atom [])
        bob-rx (atom [])]
    (try
      (d/join room (human/human-participant {:id :alice :on-receive (receiver "alice" alice-rx)}))
      (d/join room (human/human-participant {:id :bob :on-receive (receiver "bob" bob-rx)}))
      (d/join room (scripted-agent :sage ["The weather is fine."
                                          "Cardinality is 3."
                                          "I'd suggest pair programming."]))
      ;; Alice asks sage directly.
      (d/post! room (d/message :alice :sage "What's the weather?" nil nil))
      ;; Bob asks sage.
      (d/post! room (d/message :bob :sage "Cardinality of a 3-set?" nil nil))
      (wait-until #(and (seq @alice-rx) (seq @bob-rx)) 10000)
      (println "(both humans saw sage's replies addressed to them)")
      {:alice-received @alice-rx :bob-received @bob-rx}
      (finally (d/close-room! room)))))

(defn demo-2-background-with-notification
  "Alice fires a background task; sage works on it; alice gets a
   :task-complete notification when done."
  []
  (println "\n=== Demo 2: background task + notification ===")
  (let [room (new-room :demo-2)
        alice-rx (atom [])]
    (try
      (d/join room (human/human-participant {:id :alice :on-receive (receiver "alice" alice-rx)}))
      (d/join room (scripted-agent :sage ["Sources reviewed; PR ready."]))
      ;; Alice doesn't block — she kicks off the task and goes about her day.
      (bg/spawn-task!
       {:room   room
        :agent  :sage
        :task   {:content "Research X and prepare a PR"}
        :notify :alice
        :metadata {:project "X"}})
      (wait-until #(some :notification @alice-rx) 10000)
      (println "(alice received a :task-complete notification when sage was done)")
      @alice-rx
      (finally (d/close-room! room)))))

(defn demo-3-propose-accept
  "Alice asks coder for a feature; coder works in a forked room and raises a
   merge proposal; alice accepts; `merge-room` folds the fork into the parent's
   log."
  []
  (println "\n=== Demo 3: propose → accept (fork → merge) ===")
  (let [room (new-room :demo-3)]
    (try
      (d/join room (human/human-participant {:id :alice :on-receive (fn [_])}))
      ;; coder is NOT joined to the parent — it works only inside the fork.
      (let [fork  (d/fork-room room)
            _     (d/join fork (scripted-agent :coder ["Proposed: add :feature/x with default {}"]))
            reply (ask! fork :coder "design :feature/x")
            proposal (d/propose-merge! fork :from :coder :note (:content reply))
            pending (d/pending-proposals fork)]
        (println "(alice sees proposal:" (:note proposal) ")")
        (println "(open proposals on fork:" (count pending) ")")
        ;; Alice approves; the fork's log merges into the parent.
        (d/merge-room room fork)
        (println "(merged — parent room log size:" (count (d/log room)) ")")
        {:proposal-note (:note proposal)
         :pending-before (count pending)
         :parent-log-size (count (d/log room))})
      (finally (d/close-room! room)))))

(defn demo-4-propose-reject
  "Same setup but alice rejects — `discard` drops the fork, parent untouched."
  []
  (println "\n=== Demo 4: propose → reject (fork → discard) ===")
  (let [room (new-room :demo-4)]
    (try
      (d/join room (human/human-participant {:id :alice :on-receive (fn [_])}))
      (let [log-before (count (d/log room))
            fork  (d/fork-room room)
            _     (d/join fork (scripted-agent :coder ["Proposed: rename :feature/x to :feature/y"]))
            reply (ask! fork :coder "what should :feature/x be named?")
            proposal (d/propose-merge! fork :from :coder :note (:content reply))]
        (println "(alice sees proposal:" (:note proposal) ")")
        ;; Alice rejects; the fork is discarded and nothing merges.
        (d/discard fork)
        (println "(discarded — parent room log size, should be unchanged:"
                 (count (d/log room)) "was" log-before ")")
        {:proposal-note (:note proposal)
         :log-before log-before
         :parent-log-size (count (d/log room))})
      (finally (d/close-room! room)))))

(defn make-indexer
  "A worker that, when asked, transacts the message into the `worker-kb`
   store of the world it runs in, then replies. Joined to a `:ctx` fork, that
   world is the fork's: the store resolves to the fork's branch (the first
   resolution branches it). The store write is host work, so it runs off the
   world (`host/blocking`); the world is named explicitly."
  []
  (d/participant
   {:id :indexer
    :on-message
    (fn [_p msg]
      (spindel/task
       ;; only what is addressed to it (a proposal is a broadcast)
       (when (= :indexer (:to msg))
         (let [w (spindel/current-world)]
           (host/blocking
            (dh/transact (:conn (systems/system w "worker-kb"))
                         [{:kb/topic "X" :kb/note (:content msg)}]))
           {:to (:from msg) :content "Indexed."}))))
    :factory (fn [_] (make-indexer))}))

(defn- kb-notes [room]
  (count (dh/q '[:find ?n :where [_ :kb/note ?n]]
               @(:conn (systems/system (:ctx room) "worker-kb")))))

(defn demo-5-substrate-fork
  "Substrate-isolated propose/accept: the worker transacts into a
   yggdrasil-managed datahike registered in the room's world. Until accept,
   the parent's datahike is unchanged — even though the worker's task
   already ran the transaction. Demonstrates ToM/coding-agent isolation: the
   worker's side effects ARE real, they just happen in a branched copy of the
   substrate."
  []
  (println "\n=== Demo 5: substrate-isolated propose → accept (yggdrasil) ===")
  (let [;; A yggdrasil-managed datahike. In a real coding-agent run this
        ;; would also pair with a git-managed worktree; we keep just the
        ;; datahike here for a small self-contained demo.
        worker-db-cfg {:store {:backend :memory :id (random-uuid)}
                       :keep-history? true :commit-graph? true
                       :schema-flexibility :write}
        _ (dh/create-database worker-db-cfg)
        worker-conn (dh/connect worker-db-cfg)
        ;; Tiny schema so the worker's transact has somewhere to land.
        _ (dh/transact worker-conn
                       [{:db/ident :kb/topic :db/valueType :db.type/string :db/cardinality :db.cardinality/one}
                        {:db/ident :kb/note  :db/valueType :db.type/string :db/cardinality :db.cardinality/one}])
        room (new-room :demo-5)]
    (try
      ;; Register the worker's KB in the room's world (an explicit receiver,
      ;; never an ambient one). A `:ctx` fork of the world branches it on its
      ;; first resolution in the fork.
      (systems/register! (:ctx room) (ygg-dh/create worker-conn {:system-name "worker-kb"}) :kb)
      (d/join room (human/human-participant {:id :alice :on-receive (fn [_])}))
      ;; A substrate-isolated fork: a world of its own, forked from the
      ;; room's, settled through its yggdrasil record.
      (let [fork (d/fork-room room {:isolation :ctx})]
        ;; The worker joins the fork only, so it runs in the fork's world.
        (d/join fork (make-indexer))
        ;; The worker transacts a note — into the fork's branched KB.
        (ask! fork :indexer "index this note")
        (let [proposal (d/propose-merge! fork :from :indexer
                                         :note "note indexed in fork")
              ;; Before accept: parent's datahike is UNCHANGED.
              before (kb-notes room)
              _ (println "(alice sees proposal:" (:note proposal) ")")
              _ (println "(parent KB has" before "notes before accept — expect 0)")
              ;; Accept → merge the fork's branched substrate into the parent.
              _ (d/merge-room room fork)
              after (kb-notes room)]
          (println "(parent KB has" after "notes after accept — expect 1)")
          {:proposal-note (:note proposal)
           :parent-notes-before before
           :parent-notes-after after}))
      (finally
        (d/close-room! room)
        (dh/release worker-conn)))))

(defn run
  "Run all demos sequentially. Invoke from `clojure -X` or REPL.

       clojure -X:examples humans-and-agents/run"
  [& _]
  (demo-1-humans-and-agents)
  (demo-2-background-with-notification)
  (demo-3-propose-accept)
  (demo-4-propose-reject)
  (demo-5-substrate-fork)
  (println "\nDone."))
