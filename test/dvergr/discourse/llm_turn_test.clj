(ns dvergr.discourse.llm-turn-test
  "An LLM turn's Run is owned by the turn's task (spec-v2 R7, R9, R2, K1, K3):
   cancelling the Run, a cancel directive or the agent leaving stops the turn
   by cancelling its task; the Run reads its end only once the task — and the
   provider call it ran — has joined.

   The working context is a SCI-free chat context: building the room's SCI
   working context needs the sandbox on Spindel (port step 6), so `stage-ctx!` is
   replaced by one that hands out a plain chat context per room and agent."
  (:refer-clojure :exclude [agent])
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [dvergr.agent.room-context :as room-context]
            [dvergr.agent.run :as run]
            [dvergr.chat.context :as cc]
            [dvergr.discourse :as d]
            [dvergr.discourse.llm :as llm]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [org.replikativ.spindel.core :as spindel]))

(def ^:private wait-ms 10000)

(defonce ^:private contexts (atom {}))

(defn- plain-stage [room agent-id _opts _lease _own-cleanup!]
  (let [k [(:id room) agent-id]]
    {:entry {:chat-ctx (or (get @contexts k)
                           (get (swap! contexts assoc k (cc/create-chat-context
                                                         {:with-sci? false :budget-dollars 10.0
                                                          :execution-context (:ctx room)}))
                                k))}}))

(use-fixtures :each
  (fn [f]
    (with-redefs [room-context/stage-ctx! plain-stage
                  room-context/publish-staged! (fn [stage] (get-in stage [:entry :chat-ctx]))
                  room-context/append-inbound! (fn [room agent-id _id role content & _]
                                                 (cc/add-message! (get @contexts [(:id room) agent-id])
                                                                  {:role role :content content}))]
      (f))))

(defn- room []
  (d/make-room {:id (keyword (str "llm-turn-" (random-uuid))) :ctx (rctx/world) :store (memory/make)}))

(defn- await-run-end
  "Wait on the lifecycle (not a poll) until no Run of `room-id` is live."
  [room-id ms]
  (let [ended (promise) key (Object.)]
    (run/watch-runs! key (fn [_] (when (empty? (run/active-runs room-id)) (deliver ended true))))
    (try (deref ended ms false) (finally (run/unwatch-runs! key)))))

(defn- blocking-turn
  "A run-turn-fn that blocks in host work until interrupted (no :cancel?
   polling), counting the calls that are in flight."
  [entered running]
  (fn [_chat-ctx _opts]
    (swap! running inc)
    (deliver entered true)
    (try (Thread/sleep 60000) :complete
         (finally (Thread/sleep 50) (swap! running dec)))))

(defn- reply-turn [text]
  (fn [chat-ctx _opts]
    (cc/add-message! chat-ctx {:role :assistant :content text})
    :complete))

(defn- agent [id turn-fn]
  (llm/llm-agent {:id id :spec {:provider :mock :model "mock"} :budget {:dollars 10.0}
                  :room-safe? false :run-turn-fn turn-fn}))

(defn- runs [r] (run/runs r {:limit 100}))

(deftest a-turn-replies-and-its-run-completes-after-the-reply
  (let [r (room)]
    (try
      (d/join r (agent :worker (reply-turn "hello back")))
      (let [reply (spindel/value (binding [spindel/*world* (:ctx r)] (d/ask r :worker {:content "hi"})) wait-ms nil)]
        (is (= "hello back" (:content reply)))
        (is (true? (await-run-end (:id r) wait-ms)))
        (is (= [:completed] (mapv :run/status (runs r))))
        (is (= (:run/id (first (runs r))) (get-in reply [:metadata :run-id]))))
      (finally (is (nil? (d/close-room! r {:deadline-ms wait-ms})))))))

(deftest cancelling-the-run-stops-the-turn-and-ends-it-after-the-join
  (let [r (room) entered (promise) running (atom 0)]
    (try
      (d/join r (agent :worker (blocking-turn entered running)))
      (d/post! r (d/message :alice :worker "work" nil))
      (is (true? (deref entered wait-ms false)) "the provider call is in flight")
      (let [run-id (:run/id (first (run/active-runs (:id r))))]
        (is (true? (run/cancel-run! run-id)))
        (is (true? (await-run-end (:id r) wait-ms)))
        (is (zero? @running) "R2: the call exited before the Run read cancelled")
        (is (= [[:cancelled :cancel-requested]] (mapv (juxt :run/status :run/reason) (runs r)))))
      (finally (is (nil? (d/close-room! r {:deadline-ms wait-ms})))
               (is (zero? @running))))))

(deftest a-cancel-directive-ends-the-running-turn-only
  (let [r (room) entered (promise) running (atom 0) calls (atom 0)
        turn (fn [chat-ctx opts]
               (if (= 1 (swap! calls inc))
                 ((blocking-turn entered running) chat-ctx opts)
                 ((reply-turn "second") chat-ctx opts)))]
    (try
      (d/join r (agent :worker turn))
      (d/post! r (d/message :alice :worker "first" nil))
      (is (true? (deref entered wait-ms false)))
      (d/post! r {:to :worker :type :directive/cancel})
      (is (true? (await-run-end (:id r) wait-ms)))
      (is (= [[:cancelled :cancel-requested]] (mapv (juxt :run/status :run/reason) (runs r))))
      (is (zero? @running))
      (let [reply (spindel/value (binding [spindel/*world* (:ctx r)] (d/ask r :worker {:content "next"})) wait-ms nil)]
        (is (= "second" (:content reply)) "a cancel directive does not mute later turns"))
      (finally (is (nil? (d/close-room! r {:deadline-ms wait-ms})))))))

(deftest leaving-mid-turn-joins-the-call-and-ends-the-run
  (let [r (room) entered (promise) running (atom 0)]
    (try
      (d/join r (agent :worker (blocking-turn entered running)))
      (d/post! r (d/message :alice :worker "work" nil))
      (is (true? (deref entered wait-ms false)))
      (d/leave r :worker)
      (is (zero? @running) "leave returned after the call exited (K3)")
      (is (true? (await-run-end (:id r) wait-ms)))
      (is (= [[:cancelled :participant-left]] (mapv (juxt :run/status :run/reason) (runs r))))
      (finally (is (nil? (d/close-room! r {:deadline-ms wait-ms})))))))

(deftest closing-the-room-mid-turn-ends-the-run-cancelled
  (let [r (room) entered (promise) running (atom 0)]
    (d/join r (agent :worker (blocking-turn entered running)))
    (d/post! r (d/message :alice :worker "work" nil))
    (is (true? (deref entered wait-ms false)))
    (is (nil? (d/close-room! r {:deadline-ms wait-ms})))
    (is (zero? @running))
    (is (empty? (run/active-runs (:id r))))
    (is (= [:cancelled] (mapv :run/status (runs r))))))
