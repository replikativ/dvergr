(ns dvergr.rooms.messages-test
  "Tests for the room-level reactive message signal: seed from store, live bus
   fold, id-dedup, and signal↔store consistency."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.discourse :as d]
            [dvergr.room.store :as store]
            [dvergr.room.store.memory :as mem]
            [dvergr.rooms.messages :as rmsg]
            [dvergr.runtime.ctx :as runtime]
            [org.replikativ.spindel.core :as spindel]))

(defmacro ^:private with-room [[name id] & body]
  `(let [~name (d/make-room {:id ~id :ctx (runtime/world) :store (mem/make)})]
     (try ~@body (finally (d/close-room! ~name)))))

(defn- await-view [signal pred]
  (let [result (promise)
        unobserve (spindel/observe! signal (fn [value error?]
                                             (when (or error? (pred value))
                                               (deliver result value))))]
    (try
      (let [view (deref result 5000 ::timeout)]
        (when (= ::timeout view)
          (throw (ex-info "Timed out waiting for the room transcript" {})))
        (if (instance? Throwable view) (throw view) view))
      (finally (unobserve)))))

(deftest seeds-from-store-and-caches
  (with-room [room :rm-seed]
    (rmsg/drop-room! (:id room))
    (d/post! room (d/message :alice :var "earlier" nil {:role :user}))
    (let [s1 (rmsg/messages-signal room)
          s2 (rmsg/messages-signal room)]
      (is (identical? s1 s2) "one signal per room (cached)")
      (is (some #(= "earlier" (:content %)) (spindel/value s1 5000 [])) "seeded from store"))))

(deftest folds-live-bus-messages-including-activity
  (with-room [room :rm-fold]
    (let [sig (rmsg/messages-signal room)]
      (d/post! room (d/message :alice :var "user msg" nil {:role :user}))
      (d/post! room (d/message :var :alice "agent reply"))
      (d/post! room (d/message :var :_activity "🔧 grep" nil {:role :tool}))
      (let [cs (set (map :content (await-view sig #(some (fn [m] (= "🔧 grep" (:content m))) %))))]
        (is (contains? cs "user msg"))
        (is (contains? cs "agent reply") "room signal includes agent replies (unlike per-agent ctx)")
        (is (contains? cs "🔧 grep") "room signal includes tool-activity rows")))))

(deftest normalizes-semantic-activity-and-run-correlation
  (with-room [room :rm-semantic-activity]
    (let [run-id (random-uuid)
          fact {:activity/id (random-uuid)
                :activity/run-id run-id
                :activity/kind :tool
                :activity/verb :invoke
                :activity/tool-name "clojure_eval"}
          sig (rmsg/messages-signal room)
          now (java.util.Date.)]
      (store/-store-run! (:store room) (:id room)
                         {:run/id run-id
                          :run/kind :agent-turn
                          :run/room (:id room)
                          :run/actor :var
                          :run/trigger (random-uuid)
                          :run/status :running
                          :run/created-at now
                          :run/started-at now
                          :run/updated-at now})
      (d/post! room (d/message :var :_activity "tool activity" nil
                               {:role :tool :run-id run-id :activities [fact]}))
      (let [activity? #(= "tool activity" (:content %))
            view (some #(when (activity? %) %) (await-view sig #(some activity? %)))]
        (is (= run-id (:run-id view)))
        (is (= [fact] (:activities view)))))))

(deftest dedups-by-id-and-matches-store
  (testing "the room signal and the store are two folds of the same bus"
    (with-room [room :rm-cons]
      (let [sig (rmsg/messages-signal room)
            posts (mapv (fn [[from text]] (d/message from :var text nil {:role :user}))
                        [[:alice "a"] [:bob "b"] [:alice "c"]])]
        (doseq [m [(first posts) (first posts) (second posts) (last posts)]]
          (d/post! room m))
        (let [view (await-view sig #(some (fn [m] (= (:id (last posts)) (:id m))) %))
              signal-ids (mapv :id view)
              stored (d/messages room {:limit 50})]
          (is (= (count signal-ids) (count (set signal-ids))) "no duplicate ids in the signal")
          (is (= (mapv :id stored) signal-ids))
          (is (= (set (map :content view)) (set (map :content stored)))
              "signal content == store content"))))))
