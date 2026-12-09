(ns dvergr.formal.ledger.outcome-test
  "How the recorder classifies a store call and computes its status flag (formal/gen's pure
  dvergr.formal.ledger.outcome; the recorder itself needs dvergr's classpath)."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.formal.ledger.outcome :as oc]))

(deftest status-flag
  (testing "a commit with Kontor's :committed status, a replay with :duplicate: no flag"
    (is (false? (oc/status-mismatch? :xfer :committed true)))
    (is (false? (oc/status-mismatch? :alloc :duplicate false))))
  (testing "Kontor's status disagreeing with the writer"
    (is (true? (oc/status-mismatch? :xfer :duplicate true)))
    (is (true? (oc/status-mismatch? :alloc :ok true)))
    (is (true? (oc/status-mismatch? :xfer :committed false))))
  (testing ":open and :unit return no status: never flagged"
    (is (false? (oc/status-mismatch? :open :ok true)))
    (is (false? (oc/status-mismatch? :unit :ok false)))))

(deftest outcome-class
  (is (= :committed (oc/result :xfer {:status :committed} true)))
  (is (= :refused-route (oc/result :alloc {:error :refused-route :unchanged true} false)))
  (is (= :duplicate (oc/result :xfer {:status :duplicate :unchanged true} false)))
  (is (= [:unexplained-status :ok] (oc/result :xfer {:status :ok :unchanged true} false)))
  (testing "an :open or :unit without a commit is a duplicate only if nothing changed"
    (is (= :duplicate (oc/result :unit {:status :ok :unchanged true} false)))
    (is (= [:unexplained-status :ok :changed] (oc/result :open {:status :ok :unchanged false} false)))))
