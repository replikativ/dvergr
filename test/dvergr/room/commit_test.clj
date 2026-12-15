(ns dvergr.room.commit-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as dh]
            [dvergr.room.commit :as commit]
            [dvergr.room.ownership :as own]))

(defn- with-store [f]
  (let [cfg {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}
        _ (dh/create-database cfg)
        conn (dh/connect cfg)]
    (try (f conn) (finally (dh/release conn) (dh/delete-database cfg)))))

(deftest interrupted-command
  (with-store
    (fn [control]
      (with-store
        (fn [dest]
          (own/install! control)
          (dh/transact dest [{:db/ident :example/decision :db/valueType :db.type/keyword
                              :db/cardinality :db.cardinality/one}])
          (let [workflow (random-uuid) basis (random-uuid)
                ticket (own/acquire! control workflow basis nil)
                replace! #(own/acquire! control workflow basis (:generation ticket))
                intent {:command (random-uuid) :op :approve :actor :a :target (random-uuid)}
                submit #(commit/execute! control ticket dest %1 (constantly true) %2)
                publish #(vector [{:example/decision :approved}] :approved)
                write (fn [write!] (write! (fn [_] (publish))))
                delayed (promise)
                crash (fn [write!] (deliver delayed write!) (throw (Error. "interrupted")))
                pending #(commit/pending @control workflow)]
            (is (thrown? Error (submit intent crash)))
            (is (thrown-with-msg? Exception #"busy" (replace!)))
            (let [old (pending)]
              (is (= intent (:intent old)))
              (is (thrown-with-msg? Exception #"wrong-destination" (commit/reconcile! control control old)))
              (is (= :cancelled (:status (commit/reconcile! control dest old))))
              (is (thrown-with-msg? Exception #"cancelled" (write @delayed)))
              (is (nil? (pending)))
              (is (thrown-with-msg? Exception #"missing-commit" (submit intent (constantly :approved))))
              (is (nil? (pending)))
              (is (thrown-with-msg? Exception #"changed-preparation"
                                    (submit (assoc intent :prepared (random-uuid)) write)))
              (is (thrown-with-msg? Exception #"conflict" (submit (assoc intent :actor :b) write)))
              ;; Lose the control acknowledgement after destination commit.
              (with-redefs-fn {#'commit/finish (fn [& _] (throw (ex-info "unavailable" {})))}
                #(is (thrown? Exception (submit intent write))))
              (let [current (pending)]
                (is (not= (:token old) (:token current)))
                (is (= :cancelled (:status (commit/reconcile! control dest old))))
                (is (= current (pending)))
                (is (= :approved (:result (commit/reconcile! control dest current))))
                (is (nil? (pending)))
                (is (= :approved (submit (assoc intent :prepared (random-uuid))
                                         (fn [write!] (write write!) :ignored))))
                (is (thrown-with-msg? Exception #"denied"
                                      (commit/execute! control ticket dest intent (constantly false) write)))
                (is (= 1 (count (dh/q '[:find ?e :where [?e :example/decision]] @dest))))
                (is (= workflow (:workflow (replace!))))
                (is (thrown-with-msg? Exception #"stale" (submit intent write)))))))))))
