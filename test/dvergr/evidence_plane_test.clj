(ns dvergr.evidence-plane-test
  "Two planes (doc/worlds-and-forks.md): a fork's Runs are recorded and
   funded in its control room, outside the fork's stores, and a world's
   merge refuses a settlement that carries evidence (A4)."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.discourse :as d]
            [dvergr.ops :as ops]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.principal :as principal]
            [dvergr.resource :as resource]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.room.evidence :as evidence]
            [dvergr.room.store :as room-store]
            [dvergr.substrate.paths :as paths]
            [dvergr.system.db :as sdb]
            [dvergr.system.forks :as forks]
            [dvergr.test-support :as ts]
            [org.replikativ.spindel.core :as spindel]))

(def ^:dynamic *daemon* nil)

(use-fixtures :once
  (fn [f]
    (let [prev-home (paths/home)]
      (paths/set-home! (str (System/getProperty "java.io.tmpdir") "/dvergr-evidence-plane-test-" (random-uuid)))
      (sdb/reset-conn!)
      (let [dmn (daemon/start! {:agents {}})]
        (try
          (binding [*daemon* dmn] (f))
          (finally
            (try (daemon/stop! dmn) (catch Exception _))
            (sdb/reset-conn!)
            (paths/set-home! prev-home)))))))

(def usd resource/microdollars)

(defn- room! [slug funds]
  (ops/invoke *daemon* principal/local-principal :room/create {:title slug :slug slug})
  (let [room (ops/resolve-room *daemon* slug)]
    (when funds (ts/mint! room {:id (random-uuid) :resources {usd funds}}))
    room))

(def team
  (roster/make-agent (roster/make-roster {:id :evidence}) {:id :echo :program {:kind :echo} :tools #{} :sandbox #{}}))

(defn- hire! [room opts]
  (let [h (spindel/with-world (:ctx room) (program/hire! room team :echo opts))]
    [(program/run-id h) (spindel/with-world (:ctx room) (deref h 30000 ::timeout))]))

(defn- forged-run [room]
  (let [now (java.util.Date.)]
    {:run/id (random-uuid) :run/kind :agent-task :run/room (:id room) :run/actor :forger
     :run/trigger (random-uuid) :run/status :running
     :run/created-at now :run/started-at now :run/updated-at now}))

(deftest a-forks-runs-are-recorded-and-funded-in-its-control-room
  (let [room (room! "evidence-funded" 1000M)
        fork (d/fork-room room {:isolation :ctx :fork-opts {:grant {usd 50M}}})
        grant (forks/wallet-id (:id (d/fork-handle fork)))]
    (try
      (is (= room (evidence/control-room fork)))
      (is (= grant (resource/funding-wallet fork)) "a granted fork funds its Runs from its grant (A5)")
      (let [[id result] (hire! fork {:task "funded" :resources {usd 5M}})
            recorded (run/run room id)]
        (is (= :completed (:run/status result)))
        (testing "the Run is recorded in the control room, tagged with a world below the fork"
          (is (= :completed (:run/status recorded)))
          (is (evidence/within? (:id fork) (:run/world recorded)))
          (is (= id (:run/id (run/run fork id))) "the fork's view shows it")
          (is (nil? (room-store/-load-run (:store fork) (room-store/conversation-id fork) id))
              "the fork's own store does not hold it"))
        (testing "its wallet refunds the grant"
          (is (#{:sealed :absent} (:state (lifecycle/await-closed! room id 20000))))
          (is (= {usd 50M} (resource/balance fork))))
        (testing "a fork of the granted fork without a grant of its own funds no Run"
          (let [inner (d/fork-room fork {:isolation :ctx})]
            (try
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"funds no Run"
                                    (spindel/with-world (:ctx inner)
                                      (program/hire! inner team :echo {:task "inherited" :resources {usd 1M}}))))
              (is (= :completed (:run/status (second (hire! inner {:task "unfunded"})))))
              (finally (d/discard inner)))))
        (testing "discarding the fork keeps its Runs, terminal, and returns its grant (A2, A3)"
          (d/discard fork)
          (is (= :completed (:run/status (run/run room id))))
          (is (some #(= id (:run/id %)) (run/runs room)))
          (is (#{:sealed :absent} (:state (lifecycle/await-closed! room grant 20000))))
          (is (= {usd 1000M} (resource/balance room)))))
      (finally
        (when-not (d/settlement fork) (d/discard fork))))))

(deftest a-merge-refuses-a-delta-that-carries-evidence
  (let [room (room! "evidence-refused" nil)]
    (testing "a fork whose own store holds a Run record cannot merge (A4)"
      (let [fork (d/fork-room room {:isolation :ctx})]
        (d/post! fork (d/message :tester :all "work"))
        (room-store/-store-run! (:store fork) (room-store/conversation-id fork) (forged-run fork))
        (let [e (try (d/merge-room room fork) nil (catch clojure.lang.ExceptionInfo e e))]
          (is (some? e))
          (is (= ::evidence/evidence-in-settlement
                 (some #(:type (ex-data %)) (take-while some? (iterate ex-cause e))))
              (pr-str (ex-data e))))
        (is (= :open (d/fork-status fork)) "refused before anything was written")
        (is (= fork (d/discard fork)))))
    (testing "a fork that wrote only work merges"
      (let [fork (d/fork-room room {:isolation :ctx})
            m (d/post! fork (d/message :tester :all "kept"))]
        (is (= room (d/merge-room room fork)))
        (is (some #(= (:id m) (:id %)) (d/messages room {:limit 1000})))))))
