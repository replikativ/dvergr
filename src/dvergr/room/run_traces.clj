(ns dvergr.room.run-traces
  "Chat storage owned by a room. Datahike rooms borrow their store connection.
   Other rooms own one Run trace database and a private database for each
   conversational participant that needs one."
  (:require [datahike.api :as db]
            [dvergr.chat.schema :as schema]
            [dvergr.room.registry :as registry]))

(defn connection [room]
  (or (get-in room [:store :conn])
      (some-> room :run-traces deref (get-in [::runs :conn]))))

(defn ensure-connection!
  "Borrow the room database when present. In a storeless room, omitting the
   key selects the Run trace database. A participant uses its stable chat id."
  ([room] (ensure-connection! room ::runs))
  ([{:keys [run-traces] :as room} key]
   (or (get-in room [:store :conn])
       (locking run-traces
         (when (= ::closed @run-traces)
           (throw (ex-info "Room chat store is closed" {:room (:id room)})))
         (or (get-in @run-traces [key :conn])
             (let [cfg (cond-> {:store {:backend :memory :id (random-uuid)}}
                         ;; Preserve the Run ledger's policy for full coding transcripts.
                         (= key ::runs) (assoc :schema-flexibility :write :keep-history? false
                                               :value-caps :default :max-string-length 0))]
               (db/create-database cfg)
               (try
                 (let [conn (db/connect cfg)]
                   (try (schema/ensure-full-schema! conn)
                        (catch Throwable t (db/release conn) (throw t)))
                   (swap! run-traces assoc key {:cfg cfg :conn conn})
                   conn)
                 (catch Throwable t
                   (db/delete-database cfg)
                   (throw t)))))))))

(defn scratch-connection
  "The Run trace database of storeless `room` (`ensure-connection!`) as a
   delay: created when first dereferenced. A Run in a storeless room uses
   it as its work database, which most Runs never read. It holds only what
   `ensure-connection!` reads, not the room: a session that keeps it must
   not keep the Run's world."
  [room]
  (let [traces (select-keys room [:id :store :run-traces])]
    (delay (ensure-connection! traces))))

(defn- close! [{:keys [run-traces]}]
  (when run-traces
    (locking run-traces
      (when-not (= ::closed @run-traces)
        (doseq [[key {:keys [cfg conn]}] @run-traces]
          (when conn
            (db/release conn)
            (swap! run-traces update key dissoc :conn))
          (db/delete-database cfg)
          (swap! run-traces dissoc key))
        (reset! run-traces ::closed)))))

(registry/add-pre-unregister-hook! ::close close!)
