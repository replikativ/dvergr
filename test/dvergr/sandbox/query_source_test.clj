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
      (doseq [op ["transact" "transact!"]]
        (let [result (evaluate (str "(datahike.api/" op " view [{:item/value 99}])"))]
          (is (false? (:success result)))
          (is (re-find #"query source is read-only" (str result)))))
      (is (zero? @queries))
      (is (= #{[42]} (:value (evaluate q))))
      (is (= #{[42]} (:value (evaluate "(datahike.api/q {:query '[:find ?v :in $items :where [$items _ :item/value ?v]] :args [view]})"))))
      (is (= 2 @queries))
      (is (= (d/commit-id @conn) (:value (evaluate "(datahike.api/commit-id view)"))))
      (is (= (d/schema @conn) (:value (evaluate "(datahike.api/schema view)"))))
      (reset! enabled false)
      (is (false? (:success (evaluate q))))
      (is (false? (:success (evaluate "(datahike.api/schema view)"))))
      (is (false? (:success (evaluate "(datahike.api/commit-id view)"))))
      (is (false? (:success (evaluate "(dvergr.search.secondary/search view :idx/fulltext \"word\")"))))
      (is (= 8 @queries))
      (finally (d/release conn) (d/delete-database cfg)))))

(deftest restricted-source-uses-the-same-attributes-for-discovery-and-query
  (let [cfg {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}
        _ (d/create-database cfg)
        conn (d/connect cfg)
        source (sdh/query-source #(deref conn) #{:item/name})
        ctx (doto (sandbox/create-base-ctx :load-fn (constantly nil))
              (sdh/add-datahike-ns! :source nil nil)
              (sci/add-namespace! 'example {'source (constantly source)}))
        evaluate #(sandbox/eval-code ctx % :timeout-ms 20000)]
    (try
      (d/transact conn (mapv #(hash-map :db/ident % :db/valueType :db.type/string
                                        :db/cardinality :db.cardinality/one)
                             [:item/name :storage/metadata]))
      (d/transact conn [{:item/name "visible" :storage/metadata "internal"}])
      (is (:success (evaluate "(do (require '[datahike.api :as d]) (def view (example/source)) nil)")))
      (is (= (select-keys (d/schema @conn) [:item/name]) (:value (evaluate "(d/schema view)"))))
      (is (= (d/commit-id @conn) (:value (evaluate "(d/commit-id view)"))))
      (is (re-find #"whole query source"
                   (str (evaluate "(dvergr.search.secondary/search view :idx/fulltext \"word\")"))))
      (is (= #{[:item/name "visible"]} (:value (evaluate "(d/q '[:find ?a ?v :where [_ ?a ?v]] view)"))))
      (is (= {:item/name "visible"}
             (:value (evaluate "(d/pull view [:item/name :storage/metadata] (ffirst (d/q '[:find ?e :where [?e :item/name]] view)))"))))
      (is (= [{:item/name "visible"}]
             (:value (evaluate "(d/pull-many view [:item/name :storage/metadata] (d/q '[:find [?e ...] :where [?e :item/name]] view))"))))
      (is (= [[{:item/name "visible"}]]
             (:value (evaluate "(d/q '[:find (pull ?e [:item/name :storage/metadata]) :where [?e :item/name]] view)"))))
      (finally (d/release conn) (d/delete-database cfg)))))
