(ns dvergr.agent.checkpoint-prediction-lifetime-test
  "Checkpoint worlds (`evaluation/with-checkpoint-world!`): a layer fork at
   checkpoint bases, the computation with the fork's world bound, then one
   discard. A discard that does not finish holds the fork under the
   failure's cleanup token until `recover-native-cleanup!` (the layer's
   `recover!`) finishes it."
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as db]
            [dvergr.agent.checkpoint-admission-test :as fixture]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.run :as run]
            [dvergr.agent.roster :as roster]
            [dvergr.substrate.geschichte :as gs]
            [dvergr.substrate.systems :as systems]
            [geschichte.query :as query]
            [org.replikativ.spindel.core :as spindel]
            [yggdrasil.protocols :as yp])
  (:import [java.util.concurrent CountDownLatch TimeUnit]))

(defn- selected [conn]
  {"workspace" {:version 1 :kind :datahike :commit (db/commit-id @conn)
                :source {:store (get-in @conn [:config :store :id])
                         :repository (:geschichte.repo/id (query/repository @conn))}}})
(defn- error [f] (try (f) nil (catch Throwable error error)))
(defn- worker [f]
  (let [result (promise)
        thread (Thread. (fn []
                          (try (deliver result {:value (f) :interrupted? (.isInterrupted (Thread/currentThread))})
                               (catch Throwable error
                                 (deliver result {:error error :interrupted? (.isInterrupted (Thread/currentThread))})))))]
    (.setDaemon thread true)
    (.start thread)
    {:thread thread :result result}))
(defn- finished! [{:keys [thread result]}]
  (let [outcome (deref result 5000 ::timeout)]
    (is (not= ::timeout outcome))
    (.join ^Thread thread 5000)
    (is (not (.isAlive ^Thread thread)))
    outcome))
(defn- branch!
  "In the checkpoint world: resolve the workspace store, which branches it."
  []
  (systems/system (spindel/current-world) "workspace"))

(def ^:private cleanup-refusal
  "When set, the workspace's settlement cleanup (its overlay's discard)
   throws it."
  (atom nil))

(defn- with-failing-cleanup-workspace
  "`fixture/with-room-workspace`, with the workspace registered under a
   cleanup policy that throws `@cleanup-refusal` while it is set."
  [f]
  (#'fixture/with-room-workspace
   (fn [room conn]
     (let [sys (systems/system (:ctx room) "workspace")]
       (systems/unregister! (:ctx room) "workspace")
       (systems/register! (:ctx room) sys :repo
                          {:id "workspace"
                           :policy {:cleanup (fn [{:keys [handle]}]
                                               (when-let [e @cleanup-refusal] (throw e))
                                               (yp/discard! handle))}})
       (try (f room conn) (finally (reset! cleanup-refusal nil)))))))

(deftest failed-computation-and-failed-discard-hold-one-recoverable-token
  (with-failing-cleanup-workspace
    (fn [room conn]
      (#'fixture/commit! conn "C1")
      (let [branches (db/branches conn) selected (selected conn)
            computation-error (ex-info "Prediction body failed" {})
            cleanup-error (ex-info "Injected cleanup refusal" {})
            failure (do (reset! cleanup-refusal cleanup-error)
                        (error #(evaluation/with-checkpoint-world!
                                  room room selected (fn [] (branch!) (throw computation-error)))))
            token (:cleanup/token (ex-data failure))]
        (is (= ::evaluation/checkpoint-prediction-cleanup-required (:type (ex-data failure))))
        (is (= "Prediction body failed" (get-in (ex-data failure) [:prediction-error :message])))
        (is (some? (:cleanup-error (ex-data failure))))
        (is (roster/data-value? (ex-data failure)))
        (is (nil? (ex-cause failure)))
        (is (uuid? token))
        (is (= (inc (count branches)) (count (db/branches conn))) "the fork's branch is held")
        (let [retry (error #(evaluation/recover-native-cleanup! room token))]
          (is (= ::evaluation/native-cleanup-recovery-required (:type (ex-data retry))))
          (is (roster/data-value? (ex-data retry)))
          (is (nil? (ex-cause retry))))
        (reset! cleanup-refusal nil)
        (is (true? (evaluation/recover-native-cleanup! room token)))
        (is (= branches (db/branches conn)))
        (is (= ::evaluation/unknown-native-cleanup
               (:type (ex-data (error #(evaluation/recover-native-cleanup! room token)))))
            "a recovered token is gone")
        (is (empty? (run/runs room)))))))

(deftest a-prediction-reads-the-checkpoint-and-leaves-nothing
  (#'fixture/with-room-workspace
   (fn [room conn]
     (#'fixture/commit! conn "C1")
     (let [at-c1 (selected conn)
           _ (#'fixture/commit! conn "C2")
           branches (db/branches conn)
           value (evaluation/with-checkpoint-world!
                   room room at-c1
                   (fn [] (String. ^bytes (geschichte.repo/read (:conn (gs/current-workspace (spindel/current-world))) "state.md")
                                   "UTF-8")))]
       (is (= "C1" value))
       (is (= branches (db/branches conn)))))))

(deftest interrupting-an-active-prediction-joins-resources-and-restores-interruption
  (#'fixture/with-room-workspace
   (fn [room conn]
     (#'fixture/commit! conn "C1")
     (let [branches (db/branches conn) entered (CountDownLatch. 1) release (CountDownLatch. 1)
           selected (selected conn)
           task (worker #(evaluation/with-checkpoint-world!
                           room room selected
                           (fn [] (branch!) (.countDown entered) (.await release) :done)))]
       (try
         (is (.await entered 5000 TimeUnit/MILLISECONDS))
         (.interrupt ^Thread (:thread task))
         (let [outcome (finished! task)]
           (is (= ::evaluation/checkpoint-prediction-failed (:type (ex-data (:error outcome)))))
           (is (= "java.lang.InterruptedException" (get-in (ex-data (:error outcome)) [:prediction-error :class])))
           (is (true? (:interrupted? outcome))))
         (is (= branches (db/branches conn)))
         (finally (.countDown release) (.interrupt ^Thread (:thread task))))))))

(deftest throwing-error-accessors-cannot-strand-the-checkpoint-world
  (#'fixture/with-room-workspace
   (fn [room conn]
     (#'fixture/commit! conn "C1")
     (let [branches (db/branches conn)
           hostile (proxy [RuntimeException] []
                     (getMessage [] (throw (IllegalStateException. "Accessor failure"))))
           failure (error #(evaluation/with-checkpoint-world! room room (selected conn)
                             (fn [] (branch!) (throw hostile))))]
       (is (= ::evaluation/checkpoint-prediction-failed (:type (ex-data failure))))
       (is (= {:class "java.lang.Throwable" :message "Native error details unavailable"}
              (:prediction-error (ex-data failure))))
       (is (nil? (:cleanup-error (ex-data failure))) "the discard finished")
       (is (= branches (db/branches conn)))))))

(deftest a-checkpoint-computation-refuses-a-body
  (#'fixture/with-room-workspace
   (fn [room conn]
     (#'fixture/commit! conn "C1")
     (let [sel (selected conn)
           refused (spindel/value (spindel/with-world (:ctx room)
                                    (spindel/task (try (evaluation/with-checkpoint-world! room room sel (constantly :x))
                                                       (catch Throwable t (:type (ex-data t)))))))]
       (is (= ::evaluation/native-on-drain refused))))))
