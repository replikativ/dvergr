(ns dvergr.formal.ledger.outcome
  "How the recorder (dvergr.formal.ledger.record) classifies one store call. Pure, so the oracle's
  tests check it (formal/test/dvergr/formal/ledger/outcome_test.clj).

  A call's return `r` is {:status s} or {:error class}, plus `:unchanged`: whether the store's
  resource facts were equal before and after the call. `committed?`: the writer committed a
  transaction carrying the call's key.")

(defn result
  "The outcome class. A call that commits nothing is classified by evidence, never by default:
  Kontor's `:duplicate` status for a transfer or allocation; for an :open or :unit call, resource
  facts left as they were."
  [op r committed?]
  (cond committed? :committed
        (:error r) (:error r)
        (#{:xfer :alloc} op) (if (= :duplicate (:status r)) :duplicate [:unexplained-status (:status r)])
        (:unchanged r) :duplicate
        :else [:unexplained-status (:status r) :changed]))

(defn status-mismatch?
  "Kontor's status disagrees with the writer: a committed transfer or allocation whose status is
  not :committed, or a :committed status without a commit."
  [op status committed?]
  (boolean (and (#{:xfer :alloc} op)
                (if committed? (not= :committed status) (= :committed status)))))
