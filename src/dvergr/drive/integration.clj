(ns dvergr.drive.integration
  "Wire the room drive (dvergr.drive.*) into a running host: mount each room's
   drive at /drive in the agent shell, and configure the blob store from the
   host's config. A host calls `install!` once at startup (the full daemon does;
   simmis / custom hosts call the same fn)."
  (:require [dvergr.drive.core :as drive]
            [dvergr.drive.fs :as dfs]
            [dvergr.drive.blobs :as blobs]
            [dvergr.sandbox.mounts :as mounts]
            [dvergr.system.db :as sdb]
            [replikativ.logging :as log]))

(defn store-upload!
  "Store an uploaded file into `room`'s drive under `subdir`, returning
   {:note \"/drive/<subdir>/<name>\" :attachment {:node-id … :blob-id … :mime …}} (the shape
   channel handlers expect), or nil. Channel-agnostic — Telegram, the web upload
   route, mail, etc. all call this; only resolving the target Room is
   channel-specific. `room` is a discourse Room; the drive is resolved in its
   world."
  [room subdir {:keys [bytes file-name mime photo? source]}]
  (when (and room (seq bytes))
    (when-let [rid (some-> (sdb/room-by-slug (or (some-> room :meta deref :origin-slug) (:slug room))) :room/id)]
      (let [name (or file-name
                     (str (if photo? "photo-" "file-") (subs (blobs/sha256-hex bytes) 0 8)))
            node (drive/store-in-room! (:ctx room) rid [subdir] name bytes
                                       :mime mime
                                       :source (or source (if photo? :photo :upload)))]
        {:note (str "/drive/" subdir "/" (:fs.node/name node))
         :attachment {:node-id (str (:fs.node/id node))
                      ;; CAS id — hosts serve playback/download by blob hash
                      :blob-id (:fs.node/blob node)
                      :mime mime}}))))

(defn install-mounts!
  "Mount each room's drive at /drive for its agents' file tools, SCI and
   shell (`dvergr.sandbox.mounts`), once the room has one: a channel upload
   (`store-upload!`) or `drive/ensure-room-drive!` makes it; composing a
   filesystem never does. The room-owned drive is a room system, so it
   forks, merges and discards with the world. A host drive (`:drive-conn-fn`,
   a connection outside the world) mounts as a shared filesystem."
  []
  (mounts/register!
   ::drive
   (fn [{:keys [room-id]}]
     (when room-id
       (if-let [resolve-conn @drive/conn-resolver]
         (some->> (resolve-conn room-id) dfs/make mounts/shared (hash-map "/drive"))
         (some->> (drive/room-drive-system-id room-id) (hash-map "/drive")))))))

(defn install!
  "Configure the blob store from `config` (`:blob-store` = a konserve store
   config; filestore default when absent) and install the /drive mount. Idempotent."
  [config]
  (when-let [bs (:blob-store config)]
    (blobs/set-store-config! bs))
  (when-let [f (:drive-conn-fn config)]
    (drive/set-conn-resolver! f))
  (install-mounts!)
  (log/info ::drive-installed "Room drive installed (/drive mount + blob store)" {:blob-store (get-in config [:blob-store :backend] :file)}))
