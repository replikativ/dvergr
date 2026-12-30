(ns dvergr.sandbox.mounts
  "Filesystems a host mounts into an agent's view of its world.

   An agent reaches files three ways: the file tools (`read_file`,
   `write_file`, `edit_file`), its SCI session's file functions (`slurp`,
   `spit`, `babashka.fs`) and its shell (and the media fns, which read
   through it). All see one filesystem: the world's Geschichte workspace at
   `/`, with the mounts of the room union-mounted over it
   (`muschel.fs.mount`).

   A mount is a path where something durable appears, and what it names
   decides what a write there means:

   - a **room system**: the Yggdrasil id of a system the world holds, a
     drive-format tree (`dvergr.drive.core`: a Datahike fs.node tree and
     content-addressed blobs). Reads open an immutable checkpoint in the
     asking world. Writes install a new entry there. A write under it names the system (`:system-id`), so the
     room's trunk policy applies as to any of its stores. The room drive at
     `/drive` is mounted this way.
   - a **repository** (`repository`): the Yggdrasil id of a Geschichte
     repository registered alongside the primary workspace. An exact
     version includes the worktree, index and refs. A host that needs Git
     commits in the review commits those paths in the private workspace
     before settlement. Use `repository` to declare these mounts explicitly.
   - a **shared** filesystem (`shared`): a host object outside the world,
     the same in every world. It is not forked, so a fork's writes reach it
     at once and a discard does not undo them; it enforces its own access.
     Use it for what is read-only or world-independent, and declare it so.

   A host registers providers; each answers `{absolute-path mount}` for a
   room, or nil when it has nothing yet:

     (mounts/register! ::memories
       (fn [{:keys [world room-id]}] {\"/memories/team\" team-system-id}))

   A provider is asked with `:world` and `:room-id`. A non-empty answer is
   kept: in the world, as plain data (a shared filesystem is kept in a host
   registry and the world holds a token for it), so a room's mounts resolve
   once per world and a fork inherits them, resolving each system in its own
   world. A provider registered with `{:per :chat}` is asked with `:chat-ctx`
   too, only where a chat is known (the file tools and the shell; SCI has
   none), and on every composition: what one chat may see is never kept for
   another. A provider answering nil or nothing is asked again at the next
   composition; a failing or malformed one mounts nothing that time and
   logs a warning. When registered with `:required? true`, a provider failure,
   invalid answer, or a declared mount that cannot be installed aborts
   filesystem composition. An explicit nil or empty answer still declares
   no mounts.

   A provider registered with `:admit` decides every operation under its
   system and repository mounts. Before each operation and again before
   delivering read results, `admit` is called with `{:world :room-id :mount
   :system :action :path}` (`:action` is `:read` or `:write`, `:path` the
   path under the mount) and the operation proceeds only when it answers
   truthy; it may throw its own refusal. What a mount shows can so follow a
   grant that changes while a world lives: the file tools, SCI and the shell
   all pass it. A shared filesystem enforces its own access; `admit` is not
   asked for it."
  (:require [datahike.api :as d]
            [dvergr.rooms.settlement :as settlement]
            [dvergr.substrate.geschichte :as geschichte]
            [dvergr.substrate.systems :as systems]
            [geschichte.repo :as repo]
            [muschel.builtins.git :as git]
            [muschel.fs :as mfs]
            [muschel.fs.mount :as fs.mount]
            [org.replikativ.spindel.core :as spindel]
            [replikativ.logging :as log]
            [yggdrasil.protocols :as yp])
  (:import [java.security MessageDigest]))

(defonce ^:private providers (atom (sorted-map)))

;; token -> shared filesystem, for the per-room answers kept in worlds
;; (world state holds plain data only, spec O2); dropped with its provider
(defonce ^:private shared-registry (atom {}))

(defn register!
  "Install provider `f` under `id`, replacing an earlier one with that id.
   `opts` `{:per :chat}` makes it chat-scoped (see the namespace doc); the
   default, `{:per :room}`, asks it once per room and world. `:admit` is a
   function asked before every operation under the provider's system and
   repository mounts (see the namespace doc). Use `:required? true` to
   prevent fallback to the workspace when a provider fails or a declared
   mount cannot be installed. Rooms that already resolved
   their mounts keep them. Returns `id`."
  ([id f] (register! id f {}))
  ([id f {:keys [per admit required?] :or {per :room}}]
   (when-not (fn? f)
     (throw (ex-info "A mount provider is a function" {:type ::invalid-provider :id id})))
   (when-not (#{:room :chat} per)
     (throw (ex-info "A mount provider is per :room or per :chat"
                     {:type ::invalid-provider :id id :per per})))
   (when-not (or (nil? admit) (fn? admit))
     (throw (ex-info "A mount provider's :admit is a function"
                     {:type ::invalid-provider :id id})))
   (locking shared-registry
     (swap! providers assoc id {:f f :per per :admit admit :required? required?
                                 :shared-tokens (java.util.IdentityHashMap.)}))
   id))

(defn unregister!
  "Remove the provider `id`. Its mounts disappear from every filesystem
   composed afterwards."
  [id]
  (locking shared-registry
    (swap! providers dissoc id)
    (swap! shared-registry #(into {} (remove (fn [[[pid] _]] (= pid id))) %)))
  nil)

(defn shared
  "Declare `filesystem` a shared mount: a host filesystem outside the world,
   not forked with it (see the namespace doc)."
  [filesystem]
  (when-not (some? filesystem)
    (throw (ex-info "A shared mount needs a filesystem" {:type ::invalid-mount})))
  {::shared filesystem})

(defn repository
  "A mount of the Geschichte repository the world holds as system
   `system-id`. A host requiring committed changes should commit the
   selected paths before handing the version to review.
   Mark at most one repository :working-directory? to start file tools,
   SCI and fresh shell sessions there. Absolute paths keep their meaning.
   Enable :git-read? only when read access covers the whole repository
   and its history. Each status, log or diff reads under fresh admission."
  ([system-id] (repository system-id {}))
  ([system-id {:keys [working-directory? git-read?]}]
   (when-not (and (string? system-id) (seq system-id))
     (throw (ex-info "A repository mount names a system id" {:type ::invalid-mount})))
   (cond-> {::repository system-id}
     git-read? (assoc ::git-read? true)
     working-directory? (assoc ::working-directory? true))))

;; ---------------------------------------------------------------------------
;; A system's filesystem, resolved on first use

(defn- drive-filesystem [w sid check]
  ;; The drive backend owns a separate registry dependency. A workspace
  ;; without a drive does not need to bootstrap that subsystem.
  (let [make (requiring-resolve 'dvergr.drive.fs/make)
        drive (fn [conn]
                (when-not (and conn (contains? (d/schema @conn) :fs.node/id))
                  (throw (ex-info (str "System " sid " is not a drive-format tree")
                                  {:type ::system-not-mountable :system sid})))
                (make conn))]
    (if (systems/versioned? w)
      (geschichte/versioned-filesystem
       (fn [f] (systems/read! w sid #(f (drive (delay %)))))
       (fn [f] (systems/edit! w sid #(f (drive %))))
       nil check)
      (let [handle (systems/system w sid)]
        (drive (when (and handle (not= :geschichte (yp/system-type handle))) (:conn handle)))))))

(defn- repository-workspace [w sid]
  (when-not (= :repo (get-in (systems/metas w) [sid :type]))
    (throw (ex-info (str "System " sid " is not a repository")
                    {:type ::system-not-mountable :system sid})))
  (geschichte/workspace-by-id! w sid))

(defn- admit!
  "Ask the provider's `admit`, when the mount has one, whether `action` on
   `path` may proceed; throw a refusal when it answers falsy."
  [{:keys [context admit]} action path]
  (when admit
    (let [request (assoc context :action action :path path)]
      (when-not (admit request)
        (throw (ex-info (str (:mount request)
                             (if (= :read action) " is not readable here" " is read-only here"))
                        (assoc (dissoc request :world) :type ::refused :muschel/denied true)))))))

(defn- authorized-read [mount path f]
  (admit! mount :read path)
  (let [answer (f)]
    (admit! mount :read path)
    answer))

(defrecord SystemFS [system resolved context admit git-workspace]
  git/MountedGit
  (-execute-git [this options args]
    (if (and git-workspace (#{"status" "diff" "log"} (first args)))
      (authorized-read this "/" #(geschichte/execute-git @git-workspace args options))
      {:exit 128 :stdout "" :stderr "fatal: Git command unavailable on this mount\n"}))
  mfs/FS
  (-resolve [_ path] (mfs/-resolve @resolved path))
  (-cwd [_] (mfs/-cwd @resolved))
  (-cd! [this path] (authorized-read this path #(mfs/-cd! @resolved path)))
  (-exists? [this path] (authorized-read this path #(mfs/-exists? @resolved path)))
  (-stat [this path] (authorized-read this path #(mfs/-stat @resolved path)))
  (-list-dir [this path] (authorized-read this path #(some-> (mfs/-list-dir @resolved path) vec)))
  (-read-file [this path] (authorized-read this path #(mfs/-read-file @resolved path)))
  (-read-bytes [this path] (authorized-read this path #(mfs/-read-bytes @resolved path)))
  (-open-source [this path] (authorized-read this path #(some-> (mfs/-read-bytes @resolved path) java.io.ByteArrayInputStream.)))
  (-open-sink [this path append?] (admit! this :write path) (mfs/-open-sink @resolved path append?))
  (-mkdir [this path] (admit! this :write path) (mfs/-mkdir @resolved path))
  (-delete [this path] (admit! this :write path) (mfs/-delete @resolved path))
  (-rename [this from to]
    (admit! this :write from)
    (admit! this :write to)
    (mfs/-rename @resolved from to))
  (-touch [this path] (admit! this :write path) (mfs/-touch @resolved path))
  (-chmod [this path mode] (admit! this :write path) (mfs/-chmod @resolved path mode))
  (-symlink [this target link-path]
    (admit! this :write link-path)
    (mfs/-symlink @resolved target link-path))
  (-chown [this path owner group] (admit! this :write path) (mfs/-chown @resolved path owner group))
  (-sandbox-relativize [_ real-path-str] (mfs/-sandbox-relativize @resolved real-path-str))
  (-physical-path [_ sandbox-path] (mfs/-physical-path @resolved sandbox-path)))

(defn- system-filesystem
  "The mount of system `sid` in world `w`, or nil, with a warning, when `w`
   does not hold it, or it is a repository not declared as one (`repository`:
   its writes stay uncommitted unless the host's merge policy commits them)
   or a declared repository that is none. Nothing is resolved until an
   operation under the mount; an error then fails that operation only.
   `admit`, when given, is asked before every operation."
  [w sid mount-point {:keys [repository? room-id admit git-read?]}]
  (let [type (get-in (systems/metas w) [sid :type])]
    (cond
      (nil? type) (log/warn ::system-not-held {:system sid :path mount-point})
      (not= (boolean repository?) (= :repo type))
      (log/warn ::system-not-mountable {:system sid :type type :path mount-point
                                        :declared (if repository? :repository :system)})
      :else
      (let [workspace (when repository? (delay (repository-workspace w sid)))
            context {:world w :room-id room-id :mount mount-point :system sid}
            check #(admit! {:context context :admit admit} :write %)]
        (with-meta
          (->SystemFS sid
                      (delay (if workspace (geschichte/filesystem @workspace check) (drive-filesystem w sid check)))
                      context
                      admit (when git-read? workspace))
          {:repository? (boolean repository?)})))))

;; ---------------------------------------------------------------------------
;; Providers' answers

(defn- valid-mounts? [m]
  (and (map? m)
       (every? (fn [[path mount]]
                 (and (string? path) (re-matches #"/[^\s]*[^/]" path)
                      (or (and (string? mount) (seq mount))
                          (and (map? mount)
                               (or (some? (::shared mount))
                                   (and (string? (::repository mount)) (seq (::repository mount))))))))
               m)))

(defn- unavailable! [id reason]
  (throw (ex-info "Required filesystem mount unavailable"
                  {:type ::unavailable :provider id :reason reason})))

(defn- answer [id {:keys [f required?]} context]
  (let [m (try (f context)
               (catch Throwable t
                 (when required? (unavailable! id :provider-failed))
                 (log/warn ::provider-failed {:provider id :error (.getMessage t)})
                 nil))]
    (cond
      (nil? m) nil
      (valid-mounts? m) (not-empty m)
      required? (unavailable! id :provider-invalid)
      :else (log/warn ::provider-invalid {:provider id}))))

(defn- shared-token! [id provider fs]
  ;; A static mount can be present in every Run. Keep one token for each
  ;; provider and filesystem object, even across concurrent resolutions.
  ;; Structural equality does not imply identical authority.
  (locking shared-registry
    (when-not (identical? provider (get @providers id))
      (unavailable! id :provider-changed))
    (let [^java.util.IdentityHashMap tokens (:shared-tokens provider)]
      (or (.get tokens fs)
          (let [token [id (str (random-uuid))]]
            (swap! shared-registry assoc token fs)
            (.put tokens fs token)
            token)))))

(defn- keepable
  "Keep only plain data in the world. Shared filesystems stay in the host."
  [id provider m]
  (update-vals m (fn [mount]
                   (if-let [fs (::shared mount)]
                     {::shared-ref (shared-token! id provider fs)}
                     mount))))

(def ^:private cache-path [::resolved])

(defn- room-answers
  "The per-room providers' answers for `room-id` in world `w`, asking those
   that have not answered yet. A fork inherits its parent's answers."
  [w room-id registered]
  (let [path (conj cache-path room-id)
        known (spindel/with-world w (spindel/get-in-world w path))
        fresh (into {}
                    (keep (fn [[id {:keys [per] :as provider}]]
                            (when (and (= :room per) (not (contains? known id)))
                              (some->> (answer id provider {:world w :room-id room-id})
                                       (keepable id provider)
                                       (vector id)))))
                    registered)]
    (if (seq fresh)
      (spindel/with-world w
        ;; first answer wins, so concurrent resolutions agree
        (get-in (spindel/update-in-world! w path #(merge fresh %)) path))
      known)))

(defn- mount-of
  "The filesystem mount value `mount` names in world `w`, or nil. `options`
   holds the room and the provider's `:admit`."
  [w mount-point mount options]
  (cond
    (string? mount) (system-filesystem w mount mount-point options)
    (::repository mount)
    (let [fs (system-filesystem w (::repository mount) mount-point
                                (assoc options :repository? true :git-read? (::git-read? mount)))]
      (if (::working-directory? mount)
        (if fs (vary-meta fs assoc ::working-directory? true)
            (throw (ex-info "Working directory is unavailable" {:mount mount-point})))
        fs))
    (::shared-ref mount) (or (get @shared-registry (::shared-ref mount))
                             (log/warn ::shared-mount-gone {:path mount-point}))
    :else (::shared mount)))

(defn mounts
  "The mounts of room `:room-id` in world `w`: every registered provider's
   answer, merged in provider-id order, as `{mount-point filesystem}`. A path
   two providers claim keeps the first and logs a warning. `context` holds
   `:room-id` and, where a chat is known, `:chat-ctx`."
  [w {:keys [room-id chat-ctx]}]
  (let [registered @providers
        per-room (room-answers w room-id registered)]
    (reduce (fn [acc [id {:keys [per admit required?] :as provider}]]
              (let [m (if (= :chat per)
                        (when chat-ctx (answer id provider {:world w :room-id room-id :chat-ctx chat-ctx}))
                        (get per-room id))]
                (reduce-kv (fn [acc mount-point mount]
                             (if (contains? acc mount-point)
                               (do (when required? (unavailable! id :mount-conflict))
                                   (log/warn ::mount-conflict {:provider id :path mount-point})
                                   acc)
                               (if-let [fs (mount-of w mount-point mount {:room-id room-id :admit admit})]
                                 (assoc acc mount-point fs)
                                 (do (when required? (unavailable! id :mount-unavailable))
                                     acc))))
                           acc m)))
            {} registered)))

(defn- same-mount? [a b]
  (if (and (instance? SystemFS a) (instance? SystemFS b))
    (and (= (:system a) (:system b)) (= (some? (:git-workspace a)) (some? (:git-workspace b))))
    (identical? a b)))

(defn sync!
  "Bring the mounts `mount-fs` (a MountFS) got from here, recorded in the
   atom `owned` (`{mount-point filesystem}`), in line with `m`: mount what is
   new or changed, unmount what is gone. A system mount naming the same
   system is kept, with what it resolved. Mounts others made are left alone.
   Returns `mount-fs`."
  [mount-fs owned m]
  (locking owned
    (doseq [[path child] @owned
            :when (not (same-mount? child (get m path)))]
      (fs.mount/unmount! mount-fs path)
      (swap! owned dissoc path))
    (doseq [[path child] m
            :when (not (contains? @owned path))]
      (fs.mount/mount! mount-fs path child {:allow-nested? true})
      (swap! owned assoc path child)))
  mount-fs)

(defn initial-directory
  "A fork inherits the room's mounts but may have narrower grants. Start
   in its own workspace when it cannot enter the suggested directory.
   The mount itself still checks admission on every explicit operation."
  [m]
  (let [[path & more] (keep (fn [[path fs]] (when (::working-directory? (meta fs)) path)) m)]
    (when more
      (throw (ex-info "Multiple mounts request the working directory" {:type ::ambiguous-directory})))
    (when path
      (try
        (admit! (get m path) :read "/")
        path
        (catch clojure.lang.ExceptionInfo e
          (let [{:keys [muschel/denied reason]} (ex-data e)]
            (when-not (or denied (= :denied reason))
              (throw e))))))))

(defn filesystem
  "World `w`'s agent filesystem for `workspace`: its Geschichte filesystem
   with the room's mounts in it. Each call composes a new view with its own
   working directory. The Geschichte root is itself a MountFS (its nested
   worktrees), which muschel's git builtin needs as the outermost
   filesystem, so the mounts go into it rather than over it."
  [w workspace context]
  (let [base (geschichte/filesystem workspace)
        m (mounts w context)
        fs (cond
             (empty? m) base
             (instance? muschel.fs.mount.MountFS base) (sync! base (atom {}) m)
             :else (fs.mount/make base m))]
    (when-let [path (initial-directory m)]
      (when-not (mfs/cd! fs path)
        (throw (ex-info "Working directory is unavailable" {:mount path}))))
    fs))

(defn read-review-file
  "Read one file of a stopped child. Resolve the path as the live hirer sees
   it and check its current read grant. A repository must have been handed
   over to write and changed by the child. Never give the caller
   a filesystem, or run a provider as a finished Run."
  [base parent context child access path]
  (let [view (fs.mount/make base (mounts parent context))]
    (if-let [[point mount] (fs.mount/owning-mount view path)]
      (when (and (= :fork (get access point))
                 (instance? SystemFS mount) (:repository? (meta mount)))
        ;; Keep the hirer's admission callback and world. Only the bytes
        ;; come from the child's held repository. MountFS rebases the path.
        (when (settlement/changed? child (:system mount))
          (let [source (delay (geschichte/filesystem (repository-workspace child (:system mount))))
                reviewed (assoc mount :resolved source :git-workspace nil)]
            (mfs/read-file (fs.mount/make base {point reviewed}) path))))
      (when (mfs/exists? base path) (mfs/read-file base path)))))

(defn repository-at
  "The mounted repository that `path` of `filesystem` is in, once `admit` allows to
   read it: `{:mount :system :world :filesystem}`, with its `:workspace` where the mount
   allows `:git-read?`. An admitted world exposes no connection."
  [filesystem path]
  (when (instance? muschel.fs.mount.MountFS filesystem)
    (when-let [[mount-point child] (fs.mount/owning-mount filesystem path)]
      (when (and (instance? SystemFS child) (:repository? (meta child)))
        (authorized-read
         child "/"
         (fn []
           (let [workspace (some-> (:git-workspace child) deref)]
             (cond-> {:mount mount-point :system (:system child) :world (:world (:context child))
                      :filesystem child :check-read! #(admit! child :read "/")}
               workspace (assoc :workspace workspace)
               (:conn workspace) (assoc :conn (:conn workspace))))))))))

(defn repositories
  "The mount points of the repositories in `filesystem`. Whether they may be read is
   for `repository-at` to say."
  [filesystem]
  (when (instance? muschel.fs.mount.MountFS filesystem)
    (filterv #(let [child (fs.mount/mounted-at filesystem %)]
                (and (instance? SystemFS child) (:repository? (meta child))))
             (fs.mount/mount-points filesystem))))

(defn owning-mount
  "`{:mount mount-point}` for the mount owning `path` in `filesystem`, with
   `:system`, the logical id of the room system it writes, for a system
   mount; nil when the path is the workspace's own (or a nested worktree)."
  [filesystem path]
  (when (instance? muschel.fs.mount.MountFS filesystem)
    (when-let [[mount-point child] (fs.mount/owning-mount filesystem path)]
      (cond
        (instance? SystemFS child) {:mount mount-point :system (:system child)}
        ;; a Geschichte nested worktree is the workspace's own
        (instance? muschel.fs.mount.MountFS child) nil
        (= "muschel.fs.geschichte.GeschichteFS" (.getName (class child))) nil
        :else {:mount mount-point}))))

;; ---------------------------------------------------------------------------
;; The files of a repository

(defn sha256
  "Of bytes, in hex."
  [^bytes bs]
  (apply str (map #(format "%02x" %) (.digest (MessageDigest/getInstance "SHA-256") bs))))

(def ^:private executable-mode 33261)

(defn repository-tree
  "`{path {:id :executable?}}` of the files in the worktree of `conn`, paths
   absolute (`/src/a.py`), without reading them."
  [conn]
  (into {} (for [[path {:keys [content mode]}] (repo/tree conn :worktree)
                 :when (#{33188 executable-mode} mode)]
             [(str "/" path) {:id content :executable? (= executable-mode mode)}])))

(defn walked-tree
  "As `repository-tree`, for a filesystem `fs` of which only the files can be read, by
   reading them all. Leaves out mounted repositories: they are projects of their own."
  [fs]
  (letfn [(walk [dir acc]
            (reduce (fn [acc {:keys [name type]}]
                      (let [p (str (if (= "/" dir) "" dir) "/" name)]
                        (case type
                          :dir (if (repository-at fs p) acc (walk p acc))
                          :file (if-let [bs (mfs/read-bytes fs p)]
                                  (assoc acc p {:id (sha256 bs)
                                                :executable? (pos? (bit-and 64 (long (or (:perms-mode (mfs/stat fs p)) 0))))})
                                  acc)
                          acc)))
                    acc (or (mfs/list-dir fs dir) [])))]
    (walk "/" {})))
