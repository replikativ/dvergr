(ns dvergr.agent.checkpoint-fixture-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as db]
            [datahike.gc-roots :as roots]
            [dvergr.agent.checkpoint-admission-test :as fixture]
            [dvergr.agent.checkpoint-prediction-test :as prediction]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.substrate.geschichte :as workspace]
            [geschichte.bytes :as bytes]
            [geschichte.repo :as repo]
            [muschel.fs :as fs]
            [dvergr.agent.checkpoint-prediction-lifetime-test :as lifetime]
            [dvergr.substrate.systems :as systems]
            [org.replikativ.spindel.core :as spindel]))

(defn- failure [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e e)))

(deftest fixture-construction-owns-only-its-fork-and-preserves-an-external-pin
  (@#'fixture/with-room-workspace
   (fn [room conn]
     (@#'fixture/commit! conn "C0")
     (let [selected (@#'prediction/checkpoint conn)
           branches (db/branches conn) root (random-uuid)]
       (try
         (let [result
               (evaluation/with-checkpoint-fixture!
                 room room selected
                 (fn []
                   (let [w (spindel/current-world)]
                     (systems/edit! w "workspace"
                                    (fn [child]
                                      (repo/write! child "case.md" (bytes/utf8 "CASE-ONLY"))
                                      (repo/stage-all! child)
                                      (repo/commit! child {:message "Build selected case"})
                                      :ok))
                     ;; The test owns the external pin. Install it once, after
                     ;; the retryable private edit has committed.
                     (systems/read! w "workspace"
                                    (fn [snapshot]
                                      (roots/pin! snapshot {:id root :ttl-ms nil :owner {:test :fixture}} {:sync? true})
                                      {:commit (db/commit-id snapshot)
                                       :observed (bytes/decode-utf8 (repo/read (delay snapshot) "case.md"))})))))]
           (is (= "CASE-ONLY" (:observed result)))
           (is (= branches (db/branches conn)))
           (is (false? (boolean (fs/exists? (workspace/filesystem (workspace/current-workspace (:ctx room))) "/case.md"))))
           (is (contains? (roots/roots (:store @conn) {:sync? true}) root))
           (let [snapshot (db/commit-as-db (:store @conn) (:commit result))]
             (is (= "CASE-ONLY" (bytes/decode-utf8 (repo/read (atom snapshot) "case.md")))))
           (is (empty? (run/runs room))))
         (finally (roots/release! @conn root {:sync? true})))))))

(deftest fixture-failure-holds-its-world-for-recovery
  (#'lifetime/with-failing-cleanup-workspace
   (fn [room conn]
     (@#'fixture/commit! conn "C0")
     (let [selected (@#'prediction/checkpoint conn) branches (db/branches conn)
           _ (reset! @#'lifetime/cleanup-refusal (ex-info "Test cleanup refusal" {:private/owner (atom conn)}))
           error (failure #(evaluation/with-checkpoint-fixture!
                             room room selected
                             (fn [] (systems/read! (spindel/current-world) "workspace" db/commit-id) (atom :not-portable))))
           token (:cleanup/token (ex-data error))]
       (try
         (is (= ::evaluation/checkpoint-fixture-cleanup-required (:type (ex-data error))))
         (is (uuid? token))
         (is (roster/data-value? (ex-data error)))
         (is (nil? (ex-cause error)))
         (is (= (inc (count branches)) (count (db/branches conn))))
         (reset! @#'lifetime/cleanup-refusal nil)
         (is (true? (evaluation/recover-native-cleanup! room token)))
         (is (= branches (db/branches conn)))
         (finally
           (reset! @#'lifetime/cleanup-refusal nil)
           (when (and token (not= branches (db/branches conn)))
             (evaluation/recover-native-cleanup! room token))))))))
