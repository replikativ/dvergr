(ns dvergr.room.program-test
  (:require [clojure.test :refer [deftest is]]
            [dvergr.room.effect :as effect]
            [dvergr.room.program :as program]
            [dvergr.room.sci-speaker :as speaker]
            [org.replikativ.spindel.core :as sp]
            [org.replikativ.spindel.savepoint :as sv]))

(def imports
  "(require '[org.replikativ.spindel.core :as sp] '[room :as room])\n")

(defn- options [body ops]
  {:source (str imports body)
   :grant {:room :desk :actor :clerk :operations ops}})

(deftest finite-stream
  (let [opts (options
              "(def model (sp/spin (latest (sp/track preference))))
               (sp/task
                 (loop [cursor inbox out []]
                   (if-let [[event tail] (sp/await cursor)]
                     (let [plan (room/checkpoint :desk/plan (:id event) event)
                           answer (room/perform :ask [(sp/await model) plan])]
                       (recur tail (conj out answer)))
                     out)))"
              {:ask {:invoke identity}})]
    (is (= [[:stub {:id 1}] [:stub {:id 2}]]
           (program/execute! (assoc opts :preference :stub) [{:id 1} {:id 2}])))
    (is (thrown-with-msg? Exception #"Operation denied"
                          (program/execute! (assoc-in opts [:grant :operations] {}) [{:id 1}]))))
  (is (= ::program/timeout
         (program/execute! (options "(sp/task :dvergr.room.program/timeout)" {}) []))))

(deftest caller-owned-checkpoint
  (let [world (sp/world)
        cut (promise)
        session (sv/open! world {:handlers {:desk/plan #(deliver cut %)}})]
    (try
      (let [{:keys [events start]}
            (program/prepare world
                             (options "(sp/task (let [[x _] (sp/await inbox)]
                                   (room/checkpoint :desk/plan (:id x) x)))" {}))]
        (sp/append! events {:id 42})
        (is (not (realized? cut)))
        (let [task (sv/start! session start)
              point (deref cut 5000 nil)]
          (is (= [:desk/plan 42] (:savepoint/address point)))
          (when point
            (sv/resume! point :edited)
            (is (= :edited (sp/value task 5000 nil))))))
      (finally
        (let [done (promise)]
          ((sv/close-op session) (fn [_] (deliver done :closed)) #(deliver done %))
          (is (= :closed (deref done 5000 nil))))
        (effect/close! world)))))

(deftest independent-installations
  (let [opts #(options "(sp/task (room/perform :ask (first (sp/await inbox))))"
                       {:ask {:invoke (constantly %)}})
        a (program/open! (opts :first))]
    (try
      (is (= :second (program/execute! (opts :second) [:go])))
      (sp/append! (:events a) :go)
      (is (= :first (sp/value (:task a) 5000 nil)))
      (finally (effect/close! (:world a))))))

(deftest startup-failure-revokes-the-grant
  (doseq [body ["(missing-function)" "42" "preference"]]
    (let [started (atom nil)
          install! effect/install!]
      (with-redefs [effect/install! (fn [w grant]
                                      (let [sink (install! w grant)]
                                        (reset! started [w (effect/output-ticket w)])
                                        sink))]
        (is (thrown? Exception
                     (program/open! (assoc-in (options body {}) [:grant :output] identity)))))
      (let [[world ticket] @started]
        (is (uuid? ticket))
        (is (nil? (effect/output-ticket world)))
        (is (sp/complete? world))))))

(deftest timeout-joins-the-world
  (let [opened (atom nil)
        open! program/open!
        opts (options "(sp/task (sp/sleep 60000))" {})]
    (with-redefs [program/open! (fn [opts] (reset! opened (open! opts)))]
      (is (thrown-with-msg? Exception #"Room timed out"
                            (program/execute! (assoc opts :timeout-ms 10) []))))
    (is (sp/complete? (:world @opened)))
    (is (true? (sp/await-joined (:task @opened) 1000 false)))))

(deftest a-bounded-decision-can-only-request-the-next-step-or-pause
  (let [decision (fn [value]
                   (speaker/gap-decision! (str imports "(sp/task " (pr-str value) ")")
                                          :desk :worker 3))]
    (is (= :dvergr.room.speaker/request (decision [:request 4])))
    (is (= :dvergr.room.speaker/paused (decision :pause)))
    (doseq [bad [:complete :continue [:request 3] [:request 5]]]
      (is (thrown-with-msg? Exception #"Invalid bounded speaker decision" (decision bad))))))

(deftest a-closed-speaker-cannot-reopen-an-activation
  (let [{:keys [program! close!]} (speaker/open! {} {:limit 1 :exchange! identity})]
    (close!)
    (is (thrown-with-msg? Exception #"Closed speaker session" (program! {:model "stub"})))))
