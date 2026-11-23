(ns dvergr.formal.ledger.oracle-test
  "The recorded fixtures replay through the model with no difference (formal/README.md, \"The
  oracle\"). Each fixture is one physical ledger (one Room store, the unbranched main branch)."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.formal.ledger.oracle :as o]))

(def dir "test/dvergr/formal/ledger/oracle")

(deftest fixtures-replay
  (let [fs (o/fixtures dir)]
    (is (= 16 (count fs)) "every committed fixture is replayed")
    (doseq [f fs
            :let [fx (o/read-fixture f) r (o/replay fx)]]
      (testing (.getName f)
        (is (= :db (get-in fx [:ledger :branch])) "the route writes the unbranched ledger")
        (is (pos? (:compared r)))
        (is (= [] (:diffs r)))))))

(deftest refusals-occur
  (testing "the intended refusals are reachable: every outcome class appears in some fixture"
    (let [seen (set (for [f (o/fixtures dir), e (:events (o/read-fixture f)) :when (:result e)] (:result e)))]
      (is (= (set o/results) seen)))))
