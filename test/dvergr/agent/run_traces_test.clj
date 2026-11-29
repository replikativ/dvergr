(ns dvergr.agent.run-traces-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as db]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.chat.context :as chat]
            [dvergr.discourse :as d]
            [dvergr.model.chat :as model]
            [dvergr.model.providers :as providers]
            [dvergr.room.run-traces :as traces]
            [dvergr.room.store.datahike :as store]
            [dvergr.room.store.memory :as mem]
            [dvergr.runtime.ctx :as ctx]
            [konserve.memory :as k]
            [org.replikativ.spindel.blocking]
            [org.replikativ.spindel.v2.core :as v2]))

(defn- run-chat! [room task]
  (let [team (roster/make-agent (roster/make-roster)
                                {:id :writer :tools #{} :model-policy {:provider :test :model "stub"}
                                 :program {:kind :llm :max-model-steps 1 :auto-compact? false}})]
    (with-redefs [providers/ensure-initialized! (constantly nil)
                  chat-agent/messages->api-format (fn [messages _ _] messages)
                  model/chat (fn [_ _] {:content task :usage {:input-tokens 1 :output-tokens 1}
                                        :stop-reason :end-turn})]
      (binding [v2/*world* (:ctx room)]
        (let [h (program/hire! room team :writer {:task task :settlement :discard})]
          (is (= :completed (:run/status (v2/value (program/owned-result h) 30000 ::timeout))))
          (program/run-chat-id (program/run-id h)))))))

(defn- answer [conn chat-id]
  (:message/content (last (filter #(= :assistant (:message/role %)) (chat/load-messages conn chat-id)))))

(deftest discarded-work-preserves-control-room-traces
  (let [room (d/make-room {:id :trace-owner :ctx (ctx/world) :store (mem/make)})
        before (set (keys @k/memory-store-registry))]
    (try
      (let [ids (mapv #(run-chat! room (str "attempt " %)) (range 40))
            conn (traces/connection room)]
        (is (= "attempt 0" (answer conn (first ids))))
        (is (= "attempt 39" (answer conn (peek ids))))
        (is (= #{(get-in @conn [:config :store :id])}
               (set (remove before (keys @k/memory-store-registry))))))
      (finally (d/close-room! room)))
    (is (empty? (remove before (keys @k/memory-store-registry))))))

(deftest host-can-reopen-borrowed-traces
  (let [cfg {:store {:backend :memory :id (random-uuid)}
             :schema-flexibility :write :keep-history? false :value-caps :default}]
    (db/create-database cfg)
    (try
      (let [conn (db/connect cfg)
            create-db db/create-database
            scratch-stores (atom 0)
            id (try
                 (let [room (d/make-room {:id :borrowed-traces :ctx (ctx/world) :store (store/make conn)})]
                   (try
                     (with-redefs [db/create-database (fn [config]
                                                        (when (= :memory (get-in config [:store :backend]))
                                                          (swap! scratch-stores inc))
                                                        (create-db config))]
                       (run-chat! room "borrowed"))
                     (finally (d/close-room! room))))
                 (finally (db/release conn)))
            reopened (db/connect cfg)]
        (try
          (is (zero? @scratch-stores) "Borrowed traces need no database in an unprovisioned work fork")
          (is (= "borrowed" (answer reopened id)))
          (finally (db/release reopened))))
      (finally (db/delete-database cfg)))))
