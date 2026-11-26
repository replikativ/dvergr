(ns dvergr.agent.conversation-capture-restart-probe
  "Opt-in TWO-PROCESS durability probe of a Run checkpoint (port step 7).
   Invoke write, let the JVM exit, then read against the SAME explicitly
   supplied fresh file store. Never auto-spawns a JVM. It creates no provider
   work and never deletes a caller's database.

   The record is a function of the Run UUID alone, so the reading process
   rebuilds it and checks that its content hash (the checkpoint id) is the one
   the writing process stored: hasch is stable across JVMs."
  (:require [clojure.edn :as edn]
            [datahike.api :as d]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.agent.conversation-capture :as capture]
            [dvergr.chat.schema :as schema]
            [dvergr.discourse :as discourse]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.room.store :as store]
            [dvergr.room.store.datahike :as native]))

(def ^:private room-id :conversation-restart-probe)

(defn- expected-messages [id]
  [{:message/id (java.util.UUID/nameUUIDFromBytes (.getBytes (str id "/message") "UTF-8"))
    :message/role :user :message/content "retained across actual process exit"
    :message/created-at (java.util.Date. 1) :message/compacted? false}])

(defn- expected-record [id]
  (checkpoint/make-record {:run id :control-room room-id :step 0
                           :agent {:agent/id :worker :agent/version 1}
                           :task "retained across actual process exit"
                           :conversation (capture/manifest (capture/prepare (expected-messages id)))
                           :bases {"room-kb-probe" {:snapshot (str (java.util.UUID/nameUUIDFromBytes
                                                                     (.getBytes (str id "/base") "UTF-8")))}}}))

(defn -main [mode config-edn run-uuid]
  (let [cfg (edn/read-string config-edn)
        id (parse-uuid run-uuid)]
    (when-not (and (= :file (get-in cfg [:store :backend])) (uuid? (get-in cfg [:store :id])) id)
      (throw (ex-info "Probe requires an explicit fresh file-store config and Run UUID" {})))
    (case mode
      "write"
      (do
        (when (d/database-exists? cfg) (throw (ex-info "Refusing existing probe database" {})))
        (d/create-database cfg)
        (let [conn (d/connect cfg)]
          (schema/ensure-full-schema! conn)
          (let [s (native/make conn)
                room (discourse/make-room {:id room-id :ctx (rctx/world) :store s})]
            (try
              (let [now (java.util.Date.)
                    chat (random-uuid)
                    run {:run/id id :run/kind :agent-task :run/room room-id :run/actor :worker
                         :run/trigger (random-uuid) :run/status :running :run/created-at now
                         :run/started-at now :run/updated-at now :run/chat-id chat}
                    prepared (capture/prepare (expected-messages id))
                    record (expected-record id)]
                (d/transact conn [(schema/create-chat-entity {:id chat})])
                (store/-store-run! s room-id run)
                (store/-record-run-checkpoint! s room-id id nil record prepared)
                (store/-store-run! s room-id (assoc run :run/status :failed :run/ended-at now))
                (println :written id :checkpoint (:checkpoint/id record)))
              (finally (discourse/close-room! room) (d/release conn))))))
      "read"
      (let [conn (d/connect cfg)
            s (native/make conn)]
        (try
          (let [run (store/-load-run s room-id id)
                expected (expected-record id)
                result (store/-load-run-checkpoint s room-id id)]
            (assert (= :failed (:run/status run)))
            (assert (= expected (:record result)))
            (assert (= (:checkpoint/id expected) (checkpoint/record-id (:record result))))
            (assert (= (expected-messages id) (:messages result)))
            ;; Original writer completion, not merely dispatch, precedes the
            ;; post-GC restore and release of this exact process-owned handle.
            (assert (set? @(d/gc-storage conn (java.util.Date. (inc (System/currentTimeMillis)))
                                         {:min-age-ms 0})))
            (assert (= (expected-messages id)
                       (:messages (store/-load-run-checkpoint s room-id id))))
            (println :restored-after-process-exit-and-gc id :checkpoint (:checkpoint/id (:record result))))
          (finally (d/release conn))))
      (throw (ex-info "Expected write or read mode" {})))))
