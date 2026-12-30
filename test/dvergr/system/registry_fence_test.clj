(ns dvergr.system.registry-fence-test
  "Cancellation never exposes an unfinished registry transaction."
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as d]
            [dvergr.system.db :as sdb]))

(deftest an-interrupted-grant-write-keeps-the-fence-through-its-writer-outcome
  (doseq [fail? [false true]]
    (let [cfg {:store {:backend :memory :id (random-uuid)}
               :keep-history? true :schema-flexibility :read}
          _ (d/create-database cfg)
          conn (d/connect cfg)
          calls (atom 0)
          ready (promise)
          release (promise)
          result (promise)
          observing (promise)
          observed (promise)
          decision (fn [_]
                     (swap! calls inc)
                     (deliver ready true)
                     (when (deref release 15000 nil)
                       (when fail? (throw (ex-info "Refused" {:type ::refused})))
                       [{:value "guarded"}]))]
      (try
        (let [issuer (Thread/startVirtualThread
                      (fn []
                        (let [outcome (try
                                        (#'sdb/transact! conn [[:db.fn/call decision]])
                                        :written
                                        (catch Throwable t (:type (ex-data t))))]
                          (deliver result [outcome (Thread/interrupted)]))))]
          (is (true? (deref ready 5000 nil)))
          (.interrupt issuer)
          (let [observer (Thread/startVirtualThread
                          (fn []
                            (deliver observing true)
                            (sdb/with-publication-fence!
                              #(deliver observed (d/q '[:find ?v . :where [_ :value ?v]] @conn)))))]
            (is (true? (deref observing 5000 nil)))
            (is (= ::pending (deref result 100 ::pending)))
            (is (= ::pending (deref observed 100 ::pending)))
            (deliver release true)
            (.join issuer 5000)
            (.join observer 5000)
            (is (= [(if fail? ::refused :written) true] (deref result 0 nil)))
            (is (= (when-not fail? "guarded") (deref observed 0 ::pending)))
            (is (= 1 @calls))))
        (finally
          (deliver release true)
          (d/release conn)
          (d/delete-database cfg))))))
