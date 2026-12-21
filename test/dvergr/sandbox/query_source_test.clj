(ns dvergr.sandbox.query-source-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as d]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.ns.datahike :as sdh]
            [sci.core :as sci]))

(deftest host-source-is-resolved-at-query-time
  (let [cfg {:store {:backend :memory :id (random-uuid)} :schema-flexibility :read}
        _ (d/create-database cfg)
        conn (d/connect cfg)
        enabled (atom true)
        queries (atom 0)
        source (sdh/query-source #(do (swap! queries inc) (when @enabled @conn)))
        ctx (doto (sandbox/create-base-ctx :load-fn (constantly nil))
              (sdh/add-datahike-ns! :source nil nil)
              (sci/add-namespace! 'example {'source (constantly source)}))
        evaluate #(sandbox/eval-code ctx % :timeout-ms 20000)
        q "(datahike.api/q '[:find ?v :where [_ :item/value ?v]] view)"]
    (try
      (d/transact conn [{:item/value 42}])
      (is (:success (evaluate "(do (def view (example/source)) nil)")))
      (is (zero? @queries))
      (is (= #{[42]} (:value (evaluate q))))
      (is (= #{[42]} (:value (evaluate "(datahike.api/q {:query '[:find ?v :in $items :where [$items _ :item/value ?v]] :args [view]})"))))
      (is (= 2 @queries))
      (reset! enabled false)
      (is (false? (:success (evaluate q))))
      (is (= 3 @queries))
      (finally (d/release conn) (d/delete-database cfg)))))
