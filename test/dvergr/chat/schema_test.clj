(ns dvergr.chat.schema-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as d]
            [dvergr.chat.schema :as schema]))

(deftest inherited-chat-schema-needs-no-transaction
  (let [cfg {:store {:backend :memory :id (random-uuid)}
             :schema-flexibility :write :commit-graph? true}]
    (d/create-database cfg)
    (let [conn (d/connect cfg)]
      (try
        (schema/ensure-full-schema! conn)
        (d/branch! conn :db :fork)
        (let [fork (d/connect (assoc cfg :branch :fork))]
          (try
            (let [before (d/commit-id @fork)]
              (is (identical? fork (schema/ensure-full-schema! fork)))
              (is (= before (d/commit-id @fork))))
            (finally (d/release fork))))
        (finally
          (d/release conn)
          (d/delete-database cfg))))))

(deftest older-chat-schema-is-upgraded-without-reasserting-installed-attributes
  (let [cfg {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}
        old-message-id (random-uuid)
        old-chat-id {:db/ident :chat/id
                     :db/valueType :db.type/uuid
                     :db/cardinality :db.cardinality/one
                     :db/unique :db.unique/identity
                     :db/doc "Old documentation"}]
    (d/create-database cfg)
    (let [conn (d/connect cfg)]
      (try
        (d/transact conn [old-chat-id (first (filter #(= :message/id (:db/ident %)) schema/message-schema))])
        (d/transact conn [{:message/id old-message-id}])
        (schema/ensure-full-schema! conn)
        (let [db @conn
              before (d/commit-id db)]
          (is (= (some #(when (= :chat/id (:db/ident %)) (:db/doc %)) schema/full-schema)
                 (:db/doc (d/entity db :chat/id))))
          (is (some? (d/entity db :message/id)))
          (is (some? (d/entity db :message/write-id)))
          (let [legacy (d/entity db [:message/id old-message-id])]
            (is (= old-message-id (:message/id legacy)))
            (is (nil? (:message/write-id legacy))))
          (schema/install-schema! conn)
          (is (= before (d/commit-id @conn))))
        (finally
          (d/release conn)
          (d/delete-database cfg))))))
