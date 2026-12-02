(ns dvergr.agent.run-handle-world-test
  "A RunHandle is used in the exact world that hired it (O3, H4). World ids
   are unique only within a family: two independent roots can both be world
   1, and the second must not observe or cancel the first one's Run."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.discourse :as d]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.substrate.paths :as paths]
            [dvergr.system.db :as sdb]
            [org.replikativ.spindel.core :as spindel]))

(use-fixtures :once
  (fn [f]
    (let [prev (paths/home)]
      (paths/set-home! (str (System/getProperty "java.io.tmpdir") "/dvergr-run-handle-world-test-" (random-uuid)))
      (sdb/reset-conn!)
      (try (f)
           (finally (sdb/reset-conn!) (paths/set-home! prev))))))

(defn- room [prefix]
  (d/make-room {:id (keyword (str prefix "-" (random-uuid))) :ctx (rctx/world) :store (memory/make)}))

(defn- foreign? [f]
  (try (f) false
       (catch clojure.lang.ExceptionInfo e
         (= ::program/foreign-world (:type (ex-data e))))))

(deftest an-unrelated-root-with-the-same-world-id-is-another-world
  (let [a (room "handle-a")
        b (room "handle-b")
        team (roster/make-agent (roster/make-roster) {:id :worker :program {:kind :echo :delay-ms 300}})
        h (binding [spindel/*world* (:ctx a)]
            (program/hire! a team :worker {:task 1 :settlement :discard}))]
    (try
      (is (= (spindel/world-id (:ctx a)) (spindel/world-id (:ctx b)))
          "two roots, one family-local id")
      (testing "the other root can neither observe nor cancel it"
        (binding [spindel/*world* (:ctx b)]
          (is (foreign? #(deref h 5000 ::timeout)))
          (is (foreign? #(program/result h)))
          (is (foreign? #(program/cancel! h)))
          (is (foreign? #(program/cancel! b h)))))
      (testing "its own world can"
        (binding [spindel/*world* (:ctx a)]
          (is (= :completed (:run/status (deref h 10000 ::timeout))))
          (is (= :completed (:run/status (run/run a (program/run-id h)))) "never cancelled")))
      (finally
        (d/close-room! a)
        (d/close-room! b)))))
