(ns dvergr.rooms.ephemeral
  "Single-process rooms for experiments with caller-owned stores. There is
   no startup recovery. Keep durable deployments on the daemon's host."
  (:require [datahike.api :as db]
            [dvergr.chat.schema :as schema]
            [dvergr.discourse :as discourse]
            [dvergr.resource :as resource]
            [dvergr.room.store :as store]
            [dvergr.room.store.datahike :as control]
            [dvergr.rooms.world :as world]
            [dvergr.runtime.ctx :as runtime]
            [dvergr.substrate.systems :as systems]
            [kontor.governance :as governance]
            [org.replikativ.spindel.core :as sp])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn with-room!
  "Call f with a fresh room. Each mount is [adapter type] keyed by its
   system id. The host grants read and write to those exact mounts for the
   experiment. The caller keeps the stores alive until cleanup completes."
  [id mounts f]
  (let [w (runtime/world)
        chat (random-uuid)
        cfg {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write :keep-history? true}
        directory (.toFile (Files/createTempDirectory "experiment-" (make-array FileAttribute 0)))
        grants (update-vals mounts (fn [_] {:system-id (random-uuid) :owned? false :release! (constantly nil)}))
        room (volatile! nil)]
    (db/create-database cfg)
    (let [evidence (db/connect cfg)]
      (try
        (schema/ensure-full-schema! evidence)
        (db/transact evidence [(merge (schema/create-chat-entity {:id chat :title (name id)})
                                      {:room/slug (store/room-id->slug id) :room/type :internal})])
        (resource/install-connection! evidence id chat)
        (doseq [[sid [adapter type]] mounts]
          (systems/register! w adapter type {:id sid}))
        (vreset! room
                 (discourse/make-room
                  {:id id :ctx w :store (control/make evidence)
                   :world-spec {:registry (world/->FixedRegistry (update-vals grants :system-id))
                                :directory directory :incarnation (random-uuid)
                                :registrations grants
                                :with-fence! (fn [run] (locking directory (run)))
                                :quiescent? (constantly true)
                                :authorize (fn [ids _ sid grant _]
                                             (when (= grant (get ids sid))
                                               {:revision grant}))}}))
        (f @room)
        (finally
          (try
            (if-let [r @room]
              (when-let [held (discourse/close-room! r)]
                (throw (ex-info "Experiment still running" held)))
              (do (sp/release-world! w) (sp/await-complete w)))
            (systems/unload! w)
            (catch Throwable error
              (throw (ex-info "Retain borrowed stores until the experiment closes"
                              {:type ::pending :room @room :world w :directory directory
                               :evidence evidence} error))))
          (governance/ungovern! evidence)
          (db/release evidence)
          (db/delete-database cfg)
          (run! #(.delete %) (reverse (file-seq directory))))))))
