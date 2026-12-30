(ns dvergr.drive.core
  "Drives — per-room file systems. A drive is the room's datahike fs.node TREE
   plus content in the CAS blob store (dvergr.drive.blobs); the tree references
   blobs by hash. The tree DB is a room-owned datahike system
   (`dvergr.system.rooms/create-room-db!`), so it forks / merges / discards WITH
   the room and its grant survives restart — no bespoke registry.

   API-first: consumers (the shell /drive mount via dvergr.drive.fs, the media
   fns, channel uploads) go through ls / put-file! / read-file / mkdir! / mv! /
   rm! — the fs.node schema is an implementation detail.

   Drives hold raw documents; the KB holds derived knowledge."
  (:require [datahike.api :as d]
            [dvergr.drive.blobs :as blobs]
            [dvergr.effects :as effects]
            [dvergr.rooms.world :as world]
            [dvergr.rooms.settlement :as settlement]
            [dvergr.substrate.systems :as systems]
            [org.replikativ.spindel.core :as sp]
            [dvergr.system.rooms :as srooms]
            [dvergr.substrate.datahike :as sdh]
            [clojure.string :as str]
            [replikativ.logging :as log]))

(def fs-node-schema
  [{:db/ident :fs.node/id     :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident :fs.node/name   :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one}
   {:db/ident :fs.node/parent :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/doc "Parent dir node; absent ⇒ child of the root"}
   {:db/ident :fs.node/kind   :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one :db/doc ":file | :dir"}
   {:db/ident :fs.node/blob   :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "Content hash into the CAS blob store — files only"}
   {:db/ident :fs.node/mime   :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one}
   {:db/ident :fs.node/size   :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one}
   {:db/ident :fs.node/mtime  :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one}
   {:db/ident :fs.node/source :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc ":upload :telegram :photo :voice :agent :mail …"}])

;; =============================================================================
;; Room drive connection (reuses dvergr's room-owned, fork-aware DB machinery)
;; =============================================================================

(def ^:private drive-db-name "drive")

(defn room-drive-conn
  "The room's drive tree conn in world `w` (the room's), or nil if not yet
   provisioned."
  [w room-id]
  (srooms/room-db-conn w room-id drive-db-name))

(defn room-drive-system-id
  "The Yggdrasil id of the room's own drive, or nil when it has none; resolves
   it in no world (a fork does not branch it)."
  [room-id]
  (srooms/room-db-system-id room-id drive-db-name))

(defonce ^{:doc "Host-pluggable room-id → drive tree conn resolver. Hosts with
  their own drive topology (e.g. simmis: named drives in a registry, attached
  to rooms via grants) install a resolver via `set-conn-resolver!` /
  `integration/install! :drive-conn-fn`; nil (default) uses the room-owned
  drive DB below. The resolver returns a datahike conn (schema: fs-node-schema)
  or nil to fall through."}
  conn-resolver (atom nil))

(defn set-conn-resolver! [f] (reset! conn-resolver f))

(defn- host-root [w room-id]
  (when-let [h (world/host w)]
    (when (identical? w (get-in h [:room :ctx]))
      (when-not (and (= room-id (get-in h [:room :incarnation]))
                     (not (sp/in-run?))
                     (or (nil? (sp/current-world)) (identical? w (sp/current-world))))
        (throw (ex-info "Drive upload requires the owning host" {:type ::wrong-host})))
      (:room h))))

(defn- host-upload!
  "A trusted channel operation has one workspace and one receipt. Keep a
   settlement handle on an uncertain outcome for a host retry or recovery."
  [room apply!]
  (let [scope (settlement/open! room {:inherit! systems/inherit! :metas systems/metas
                                      :forget! systems/forget-world-state!
                                      :meta {:room-id (:id room)}})
        w (:world scope)]
    (try
      (let [result (sp/with-world w (apply! w))
            report (settlement/settle! scope :merge {})]
        (when-not (:acknowledged? report)
          (throw (ex-info "Drive settlement is pending" {:type ::pending})))
        result)
      (catch Throwable error
        (when (= :open (:status (settlement/status scope)))
          (try (settlement/settle! scope :discard {})
               (catch Throwable cleanup (.addSuppressed error cleanup))))
        (if (:acknowledged? (settlement/status scope))
          (throw error)
          (throw (ex-info "Reconcile the existing drive operation before retry"
                          {:type ::pending :scope scope} error)))))))

(defn ensure-room-drive!
  "The room's drive tree conn: the host resolver when installed, else the
   room-owned datahike system (forks/merges with the room; grant persisted),
   provisioned on first need in world `w` (the room's)."
  [w room-id & {:keys [owner-id]}]
  (or (when-let [f @conn-resolver] (f room-id))
      (room-drive-conn w room-id)
      (if-let [root (host-root w room-id)]
        (do
          (host-upload! root (fn [child]
                               (srooms/create-room-db! child room-id drive-db-name
                                                       :schema fs-node-schema :owner-id owner-id)
                               :created))
          (room-drive-conn w room-id))
        (srooms/create-room-db! w room-id drive-db-name
                                :schema fs-node-schema :owner-id owner-id))))

;; =============================================================================
;; The tree API — the contract every consumer programs against
;; =============================================================================

(defn- node-eid [db node-id]
  (d/q '[:find ?e . :in $ ?id :where [?e :fs.node/id ?id]] db node-id))

(defn- child-by-name
  "Child of `parent-id` (nil ⇒ root level) named `name`, or nil."
  [db parent-id name]
  (if parent-id
    (d/q '[:find (pull ?c [*]) . :in $ ?pid ?n
           :where [?p :fs.node/id ?pid] [?c :fs.node/parent ?p] [?c :fs.node/name ?n]]
         db parent-id name)
    (d/q '[:find (pull ?c [*]) . :in $ ?n
           :where [?c :fs.node/name ?n] [(missing? $ ?c :fs.node/parent)]]
         db name)))

(defn ls
  "Children of `parent-id` (nil ⇒ root), sorted dirs-first by name."
  [conn & [parent-id]]
  (sdh/with-db! conn
    (fn [db]
      (let [rows (if parent-id
                   (d/q '[:find [(pull ?c [*]) ...] :in $ ?pid
                          :where [?p :fs.node/id ?pid] [?c :fs.node/parent ?p]]
                        db parent-id)
                   (d/q '[:find [(pull ?c [*]) ...]
                          :where [?c :fs.node/id _] [(missing? $ ?c :fs.node/parent)]]
                        db))]
        (->> rows
             (mapv #(dissoc % :db/id))
             (sort-by (juxt #(if (= :dir (:fs.node/kind %)) 0 1)
                            #(str/lower-case (or (:fs.node/name %) ""))))
             vec)))))

(defn mkdir!
  "Ensure a directory `name` under `parent-id` (nil ⇒ root). Idempotent; returns
   the dir node's id."
  [conn parent-id name]
  (sdh/edit! conn
    (fn [conn]
      (if-let [existing (child-by-name @conn parent-id name)]
        (:fs.node/id existing)
        (let [id (random-uuid)]
          (d/transact conn [(cond-> {:fs.node/id id :fs.node/name name
                                     :fs.node/kind :dir :fs.node/mtime (java.util.Date.)}
                              parent-id (assoc :fs.node/parent [:fs.node/id parent-id]))])
          id)))))

(defn ensure-path!
  "Ensure the directory path `segments` (e.g. [\"telegram\"]) exists; returns the
   deepest dir's node id (nil for empty path = root)."
  [conn segments]
  (sdh/edit! conn
    (fn [conn]
      (reduce (fn [parent-id seg] (mkdir! conn parent-id seg)) nil segments))))

(defn link-blob!
  "Upsert a file node pointing at an EXISTING CAS blob: bytes go to the blob
   store first, then the node transact references the hash (no double
   transfer). Nothing in dvergr calls it yet."
  [conn parent-id name blob-id mime size source]
  (sdh/edit! conn
    (fn [conn]
      (let [existing (child-by-name @conn parent-id name)
            id (or (:fs.node/id existing) (random-uuid))
            node (cond-> {:fs.node/id id
                          :fs.node/name name
                          :fs.node/kind :file
                          :fs.node/blob (str blob-id)
                          :fs.node/mime (or mime "application/octet-stream")
                          :fs.node/size (long size)
                          :fs.node/mtime (java.util.Date.)
                          :fs.node/source (or source :upload)}
                   parent-id (assoc :fs.node/parent [:fs.node/id parent-id]))]
        (d/transact conn [node])
        node))))

(defn put-file!
  "Store `bytes` in the CAS and upsert a file node `name` under `parent-id`
   (nil ⇒ root). Same name ⇒ new version (node points at the new hash; datahike
   history keeps the old). Returns the node map."
  [conn parent-id name bytes & {:keys [mime source]
                                :or {mime "application/octet-stream" source :upload}}]
  (let [blob (blobs/store! bytes mime)
        node (link-blob! conn parent-id name (:blob/id blob) mime (count bytes) source)]
    (log/info ::file-put {:name name :size (count bytes) :blob (:blob/id blob)})
    node))

(defn stat
  "Node map by id, or nil."
  [conn node-id]
  (sdh/with-db! conn
    (fn [db]
      (when-let [e (d/q '[:find (pull ?e [*]) . :in $ ?id
                          :where [?e :fs.node/id ?id]] db node-id)]
        (dissoc e :db/id)))))

(defn read-file
  "File bytes by node id (nil when absent or a dir)."
  [conn node-id]
  (when-let [hash (:fs.node/blob (stat conn node-id))]
    (blobs/get-bytes hash)))

(defn resolve-path
  "Node map for a /-joined `path` (e.g. \"telegram/report.pdf\"), or nil."
  [conn path]
  (sdh/with-db! conn
    (fn [db]
      (let [segs (remove str/blank? (str/split (or path "") #"/"))]
        (loop [parent-id nil, [s & more] segs, node nil]
          (if-not s
            node
            (when-let [n (child-by-name db parent-id s)]
              (recur (:fs.node/id n) more (dissoc n :db/id)))))))))

(defn mv!
  "Rename and/or reparent a node (no args but node-id ⇒ bump mtime only)."
  [conn node-id & {:keys [name parent-id]}]
  (sdh/edit! conn
    (fn [conn]
      (when (stat conn node-id)
        (d/transact conn [(cond-> {:fs.node/id node-id :fs.node/mtime (java.util.Date.)}
                            name      (assoc :fs.node/name name)
                            parent-id (assoc :fs.node/parent [:fs.node/id parent-id]))])
        (stat conn node-id)))))

(defn rm!
  "Retract a node (dirs must be empty). Blobs stay in the CAS (other versions may
   reference them; GC is a later concern)."
  [conn node-id]
  (sdh/edit! conn
    (fn [conn]
      (let [db @conn]
        (when-let [eid (node-eid db node-id)]
          (when (seq (d/q '[:find ?c :in $ ?p :where [?c :fs.node/parent ?p]] db eid))
            (throw (ex-info "Directory not empty" {:node-id node-id})))
          (d/transact conn [[:db/retractEntity eid]])
          :removed)))))

(defn tree
  "Whole tree as nested maps (children under :fs.node/children) — for a files
   panel. Founder-scale; paginate later."
  [conn & [parent-id]]
  (sdh/with-db! conn
    (fn [db]
      (let [conn (delay db)]
        (mapv (fn [n]
              (if (= :dir (:fs.node/kind n))
                (assoc n :fs.node/children (tree conn (:fs.node/id n)))
                n))
            (ls conn parent-id))))))

;; =============================================================================
;; Convenience — store bytes into a room's drive at a /-path
;; =============================================================================

(defn store-in-room!
  "Ensure the room's drive, put `bytes` at directory `dir-segs` under `name`,
   returning the node. The one call channels use to land an upload. `w` is
   the room's world."
  [w room-id dir-segs name bytes & {:keys [mime source] :or {source :upload}}]
  (let [conn (ensure-room-drive! w room-id)
        system-id (srooms/connection-system-id w conn)
        _ (when-let [reason (srooms/trunk-write-refusal w room-id system-id)]
            (effects/deny! {:effect :db/transact
                            :resource {:system-id system-id}}
                           :trunk-write-policy reason))
        put! (fn [tree]
               (let [dir (ensure-path! tree (vec dir-segs))]
                 (put-file! tree dir name bytes :mime mime :source source)))]
    (if-let [root (and (sdh/bound-database? conn) (host-root w room-id))]
      (host-upload! root (fn [child] (put! (room-drive-conn child room-id))))
      (put! conn))))
