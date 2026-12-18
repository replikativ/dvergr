(ns dvergr.room.resident-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as dh]
            [dvergr.room.resident :as r]
            [dvergr.room.effect :as effect]
            [dvergr.effects :as effects]
            [org.replikativ.spindel.core :as sp]))

(def imports "(require '[org.replikativ.spindel.core :as sp] '[room :as room]) ")
(def counter
  (str imports
       "(def factor (sp/spin (latest (sp/track preference))))
        (sp/task
         (loop [xs inbox n initial ticks 0]
           (when-let [[event tail] (sp/await xs)]
             (let [v (+ n (* (sp/await factor) (:amount event)))]
               (room/commit (:id event) v [v ticks])
               (recur tail v (inc ticks))))))"))

(def opts {:source counter :initial 0 :revision :one :preference 1 :timeout-ms 10000
           :grant {:room :desk :actor :lead :operations {}}})

(defn event [] {:id (random-uuid) :amount 2})

(deftest live-state-and-signal
  (let [r (r/open! opts)]
    (try
      (is (= 0 (:position (r/observe r))))
      (is (= [2 0] (r/step! r (event))))
      (r/prefer! r 3)
      (is (= [8 1] (r/step! r (event))))
      (is (= 8 (:state (r/observe r))))
      (finally (r/close! r)))
    (is (thrown? Exception (r/step! r (event))))))

(deftest failed-delivery-retires-the-advanced-continuation
  (let [r (r/open! (assoc opts :source (str imports
                                            "(sp/task (let [[msg _] (sp/await inbox)] (room/commit :wrong 999 nil)))")))]
    (try
      (is (thrown? Exception (r/step! r (event))))
      (is (= 0 (:state (r/observe r))))
      (finally (r/close! r)))))

(defn- database [body]
  (let [cfg {:store {:backend :memory :id (random-uuid)} :value-caps :default
             :keep-history? false :schema-flexibility :write}
        _ (dh/create-database cfg)
        conn (dh/connect cfg)]
    (try (body {:conn conn :workflow (random-uuid)})
         (finally (dh/release conn) (dh/delete-database cfg)))))

(deftest branch-replace-and-recover
  (database
   (fn [storage]
     (let [parent (r/open! (assoc opts :storage storage))
           first-input (event)
           revised (assoc opts :revision :two :source (str counter "\n;; v2"))]
       (try
         (is (= [2 0] (r/step! parent first-input)))
         (is (= [2 0] (r/step! parent first-input)))
         (is (= 1 (:position (r/observe parent))))
         (let [child (r/fork! parent {:workflow (random-uuid) :preference 4
                                      :grant (assoc (:grant opts) :room :trial)})]
           (try
             (is (= (:checkpoint (r/observe parent)) (:parent (r/observe child))))
             (is (= [10 0] (r/step! child (event))))
             (is (= 2 (:state (r/observe parent))))
             (finally (r/close! child))))
         (is (thrown? Exception (r/replace! parent :wrong revised)))
         (is (thrown? Exception (r/replace! parent :one (assoc-in revised [:grant :operations :bad] {}))))
         (is (= [4 1] (r/step! parent (event))))
         (is (= 5 (:state (r/replace! parent :one (assoc revised :migrate inc)))))
         (is (= [7 0] (r/step! parent (event))))
         (finally (r/close! parent)))
       (is (thrown? Exception (r/open! (assoc opts :storage storage))))
       (let [successor (r/open! (assoc revised :storage storage))]
         (try
           (is (= 3 (:position (r/observe successor))))
           (is (= [9 0] (r/step! successor (event))))
           (finally (r/close! successor))))))))

(deftest uncertain-effect-is-not-dispatched-on-recovery
  (database
   (fn [storage]
     (let [calls (atom 0)
           options (-> opts
                       (assoc :storage storage :source
                              (str imports "(sp/task (sp/await inbox) (room/perform :charge 1)
                                                      (throw (ex-info \"lost\" {})))"))
                       (assoc-in [:grant :operations :charge] {:invoke #(swap! calls + %)}))
           e (event)
           first-owner (r/open! options)]
       (try
         (is (thrown? Exception (r/step! first-owner e)))
         (is (= 1 @calls))
         (finally (r/close! first-owner)))
       (let [owner (r/open! options)]
         (try
           (is (thrown? Exception (r/step! owner e)))
           (is (= (:id e) (get-in (r/observe owner) [:pending :event-id])))
           (r/resolve! owner (:id e) {:action :confirm :state 1 :result :verified
                                      :evidence {:actor :operator :receipt (random-uuid)}})
           (is (= :verified (r/step! owner e)))
           (is (= 1 @calls))
           (finally (r/close! owner))))))))

(deftest observation-is-passive-and-follows-commits
  (let [r (r/open! (assoc opts :initial 0))
        world (sp/world)]
    (try
      (sp/with-world world
        (let [stream (sp/stream)
              pos (sp/position stream)
              views (sp/task (let [[v tail] (sp/await pos)
                                   [v2 _] (sp/await tail)]
                               (mapv :position [v v2])))
              unsubscribe (r/watch! r stream)]
          (is (nil? @(:worker (:owner r))))
          (is (= [2 0] (r/step! r (event))))
          (is (= [0 1] (sp/value views 10000 :timeout)))
          (unsubscribe)))
      (finally (r/close! r) (effect/close! world)))))

(deftest ownership-is-rechecked-after-host-waits
  (database
   (fn [storage]
     (let [entered (promise)
           resume (promise)
           calls (atom 0)
           options (-> opts
                       (assoc :storage storage :source
                              (str imports "(sp/task (sp/await inbox) (room/perform :wait 1))"))
                       (assoc-in [:grant :operations :wait]
                                 {:invoke (fn [_] (deliver entered true) @resume
                                            (effect/check!) (swap! calls inc))}))
           first-owner (r/open! options)
           work (future (try (r/step! first-owner (event))
                             (catch Exception _ :failed)))]
       (try
         (is (true? (deref entered 10000 false)))
         (let [next-owner (r/open! (assoc-in options [:storage :replace]
                                             (get-in @(:store first-owner) [:ticket :generation])))]
           (try
             (deliver resume true)
             (is (= :failed (deref work 10000 :timeout)))
             (is (zero? @calls))
             (is (some? (:pending (r/observe next-owner))))
             (finally (r/close! next-owner))))
         (finally (deliver resume true) (r/close! first-owner)))))))

(deftest repeated-effects-get-distinct-keys
  (let [seen (atom [])
        perform effects/perform!
        r (r/open! (-> opts
                       (assoc :source (str imports "(sp/task (loop [cursor inbox]
                           (when-let [[m tail] (sp/await cursor)]
                             (room/perform :repeat 1)
                             (room/perform :repeat 1)
                             (room/commit (:id m) nil nil)
                             (recur tail))))"))
                       (assoc-in [:grant :operations :repeat] {:invoke identity})))]
    (try
      (with-redefs [effects/perform! (fn [boundary request execute]
                                       (when (= ":repeat" (get-in request [:resource :tool]))
                                         (swap! seen conj (:key request)))
                                       (perform boundary request execute))]
        (dotimes [_ 2] (r/step! r (event)))
        (is (= 4 (count @seen) (count (set @seen))))
        (is (every? uuid? @seen)))
      (finally (r/close! r)))))

(deftest resident-replace-keeps-preference-and-timeout
  (let [r (r/open! (assoc opts :timeout-ms 1000))
        successor (-> opts (dissoc :preference :timeout-ms) (assoc :revision :two))]
    (try
      (r/prefer! r 3)
      (r/replace! r :one (assoc successor :source (str counter "\n;; v2")))
      (is (= [6 0] (r/step! r (event))) "the successor reads the preferred value")
      (is (= {:preference 3 :timeout-ms 1000} (select-keys @(:config r) [:preference :timeout-ms])))
      (r/replace! r :two (assoc successor :revision :three
                                :source (str imports "(sp/task (sp/await inbox) (sp/await (sp/deferred)))")))
      (let [outcome (future (try (r/step! r (event)) :returned (catch Exception _ :failed)))]
        (is (= :failed (deref outcome 10000 :hung)) "the inherited bound still limits the wait"))
      (r/replace! r :three (assoc successor :revision :four :preference nil :source counter))
      (is (nil? (:preference @(:config r))) "an explicit nil resets")
      (finally (r/close! r)))))

(deftest resident-fork-inherits-preference-unless-given
  (let [r (r/open! opts)]
    (try
      (r/prefer! r 3)
      (is (= [6 0] (r/step! r (event))))
      (let [inherited (r/fork! r {:grant (assoc (:grant opts) :room :trial)})
            given (r/fork! r {:grant (assoc (:grant opts) :room :trial) :preference 5})]
        (try
          (is (= [12 0] (r/step! inherited (event))))
          (is (= [16 0] (r/step! given (event))))
          (is (= 10000 (:timeout-ms @(:config inherited))))
          (finally (r/close! inherited) (r/close! given))))
      (finally (r/close! r)))))

(deftest resident-reopen-requires-explicit-preference
  (database
   (fn [storage]
     (is (thrown? Exception (r/open! (-> opts (dissoc :preference) (assoc :storage storage))))
         "the journal does not keep the preference: the opener names it")
     (let [r (r/open! (-> opts (assoc :preference nil :storage storage)))]
       (r/close! r)))))
