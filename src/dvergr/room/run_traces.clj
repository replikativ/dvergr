(ns dvergr.room.run-traces
  "Storage for a control room's agent Run chats. Rooms backed by Datahike
   borrow their store connection. Other rooms own one temporary database."
  (:require [datahike.api :as db]
            [dvergr.chat.schema :as schema]
            [dvergr.room.registry :as registry]))

(defn connection [room]
  (or (get-in room [:store :conn])
      (some-> room :run-traces deref :conn)))

(defn ensure-connection! [{:keys [run-traces] :as room}]
  (or (get-in room [:store :conn])
      (locking run-traces
        (when (= ::closed @run-traces)
          (throw (ex-info "Run trace store is closed" {:room (:id room)})))
        (or (:conn @run-traces)
            (let [cfg {:store {:backend :memory :id (random-uuid)}
                       :schema-flexibility :write :keep-history? false :value-caps :default
                       ;; Coding tools persist entire forms and file contents in the chat.
                       :max-string-length 0}]
              (db/create-database cfg)
              (try
                (let [conn (db/connect cfg)]
                  (try (schema/ensure-full-schema! conn)
                       (catch Throwable t (db/release conn) (throw t)))
                  (reset! run-traces {:cfg cfg :conn conn})
                  conn)
                (catch Throwable t
                  (db/delete-database cfg)
                  (throw t))))))))

(defn- close! [{:keys [run-traces]}]
  (when run-traces
    (locking run-traces
      (let [{:keys [cfg conn]} @run-traces]
        (when conn
          (db/release conn)
          (swap! run-traces dissoc :conn))
        (when cfg (db/delete-database cfg))
        (reset! run-traces ::closed)))))

(registry/add-pre-unregister-hook! ::close close!)
