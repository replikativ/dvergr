(ns dvergr.substrate.geschichte
  "Geschichte-backed room workspaces.

  A workspace is a Datahike branch and a Muschel virtual filesystem, not a
  native checkout. The only native repository access in this namespace is the
  trusted bootstrap import from `../dvergr-sandbox`; production bootstrap uses
  Geschichte smart HTTP directly."
  (:require [clojure.java.io :as io]
            [clojure.set :as set]
            [dvergr.substrate.datahike :as sdh]
            [clojure.string :as str]
            [datahike.api :as d]
            [dvergr.substrate.repository-profile :as profile]
            [dvergr.substrate.store-ids :as store-ids]
            [geschichte.git.command :as command]
            [geschichte.git.http :as git-http]
            [geschichte.git.local :as git-local]
            [geschichte.repo :as repo]
            [geschichte.query :as query]
            [dvergr.rooms.settlement :as settlement]
            [muschel.builtins.git :as git]
            [muschel.fs :as fs]
            [muschel.fs.mount :as mount]
            [muschel.fs.geschichte :as mgeschichte]
            [dvergr.substrate.systems :as systems]
            [org.replikativ.spindel.core :as spindel]
            [replikativ.logging :as log]
            [yggdrasil.adapters.geschichte :as gy]
            [yggdrasil.protocols :as p]
            [dvergr.substrate.config :as cfg]))

(def sandbox-repo-url
  "Published source for the sandbox standard library."
  "https://github.com/replikativ/dvergr-sandbox.git")

(defn default-sandbox-repo []
  (let [sibling (io/file ".." "dvergr-sandbox" ".git")]
    (if (.exists sibling) "../dvergr-sandbox" sandbox-repo-url)))

(defn sandbox-repo []
  (or (System/getenv "DVERGR_SANDBOX_REPO")
      (try (:sandbox-repo (cfg/config))
           (catch Throwable _ nil))
      (default-sandbox-repo)))

(defn legacy-store-id
  "The id versions before store id files derived for the repository store at
   `path`: from its scope, the directory holding it."
  [path]
  (store-ids/path-derived "dvergr-geschichte:" (.getParent (io/file path))))

(def repository-options
  "A Geschichte repository's Datahike options, without the store: shared by a
   file repository (`repository-config`) and an in-memory one."
  {;; 128, not 256 — measured knee on a room-shaped store; see
   ;; `dvergr.substrate.datahike/diff-buf-size` for the table.
   :index-config {:diff-buf-size sdh/diff-buf-size}
   :schema-flexibility :write
   ;; `:crypto-hash?` matches every other room store, so ONE mechanism
   ;; (`datahike.audit/verify-chain`) verifies books, wiki, chat AND code.
   ;; Geschichte needs it: its own hashing covers CONTENT only —
   ;; `:geschichte.content/id` is a hash of the bytes, verified on read — while
   ;; `:geschichte.commit/id` is a random uuid and refs are ordinary datoms. So
   ;; repointing a path at other content, or rewriting commit parentage, is
   ;; invisible to geschichte and visible only to datahike's merkle.
   ;;
   ;; It costs `:fuse-index-roots?`, which datahike disables under crypto-hash
   ;; (measured: 296 -> 840 objects over 60 commits). Accepted because the
   ;; object count matters most for a full-store sync handshake, and the
   ;; roadmap is windowed partial loading rather than full handshakes.
   :crypto-hash? true
   :commit-graph? true
   ;; The ONE flag that differs from the datom stores, and the reason is that
   ;; Geschichte already implements history at a higher layer: its commit graph
   ;; IS the version history, so datahike's temporal index is redundant here.
   ;; Keeping it would be actively harmful — under `:keep-history? true` a
   ;; retracted store-ref survives in the temporal AEVT and keeps its blob
   ;; whitelisted forever, so deleted files and media could NEVER be reclaimed
   ;; (measured: 10 MB retracted -> 10 MB retained; with history off the same
   ;; test freed 10.57 MB -> 0.017 MB). Repos hold media; unbounded growth is
   ;; not a trade worth making for a redundant index.
   :keep-history? false})

(defn repository-config
  "Portable Datahike configuration for one persistent Geschichte repository."
  [scope]
  (let [;; Keep the store below the repository scope. Besides leaving room for
        ;; future repository metadata, this lets callers hand us an existing
        ;; empty scope directory (the old native-worktree API commonly did).
        path (.getCanonicalPath (io/file scope "datahike"))]
    (assoc repository-options
           :store {:backend :file
                   :path path
                   ;; the id recorded beside the store, not one derived from
                   ;; the path: a moved home keeps its repositories
                   :id (store-ids/store-id path legacy-store-id)})))

(defn- fallback-workspace! [conn source error]
  (log/warn :workspace/seed-clone-failed "Geschichte sandbox seed import failed — creating an empty workspace" {:source source :error (ex-message error)})
  (repo/write! conn "user.clj" (.getBytes "(ns user)\n" "UTF-8"))
  (repo/stage-all! conn)
  (repo/commit! conn {:message "workspace: empty (stdlib source unreachable)"
                      :author "dvergr <agent@dvergr.local>"}))

(defn- import-seed! [conn source remote branch]
  (if-let [local-source (git-local/source-file (io/file ".") source)]
    (git-local/import! conn local-source
                       (cond-> {:remote remote :clone? true} branch (assoc :branch branch)))
    (git-http/clone! conn remote source)))

(def ^:private recovery-token (Object.))

(defn- retained-initialization-error [cleanup error & [initialization-error]]
  ;; Recovery is an opaque JVM field, NOT closure-valued ex-data. Normal
  ;; Throwable/ex-data wire/log projections contain only the safe descriptor.
  (let [retained (proxy [clojure.lang.ExceptionInfo clojure.lang.IDeref]
                        ["Repository initialization resources need recovery"
                         {:type ::initialization-recovery-required :phase ((:phase cleanup))} (or initialization-error error)]
                   (deref [] cleanup))]
    (when (and initialization-error (not (identical? initialization-error error)))
      (.addSuppressed retained error))
    retained))

(defn initialization-recovery-required?
  "HOST ONLY: recognize this initializer's opaque recovery owner, never a
   forgeable ex-data descriptor. Does not retry or release anything."
  [error]
  (let [{:keys [token retry!]} (when (instance? clojure.lang.IDeref error) @error)]
    (boolean (and (identical? recovery-token token) (fn? retry!)))))

(defn recover-initialization!
  "HOST ONLY: retry a failed unpublished initializer's retained cleanup. The
   original error holds the exact live resources privately; it is not a wire
   DTO. Abort is retryable and must be idempotent. Release/delete uncertainty
   requires explicit reconciliation, never a blind repeat or another writer."
  [error]
  (let [{:keys [token retry!] :as cleanup} (when (instance? clojure.lang.IDeref error) @error)]
    (when-not (and (identical? recovery-token token) (fn? retry!))
      (throw (ex-info "No retained initialization recovery" {:type ::invalid-recovery})))
    (try (retry!)
         (catch Throwable next-error (throw (retained-initialization-error cleanup next-error))))))

(defn- initialization-cleanup [cfg conn context hooks]
  ;; Native-resource ownership, scoped to ONE exclusive initialization call;
  ;; not an app-state cache or fork-shared registry. The exception retains this
  ;; closure if abort cannot positively establish that its work has joined.
  (let [phase (atom :owned)
        retry! (fn []
                 (locking phase
                   (when (= :owned @phase)
                     (reset! phase :aborting)
                     (try ((:abort-create! hooks) conn context)
                          (catch Throwable error (reset! phase :owned) (throw error)))
                     (reset! phase :joined))
                   (when (= :joined @phase)
                     (reset! phase :releasing)
                     (d/release conn)
                     (reset! phase :released))
                   (when (= :released @phase)
                     (reset! phase :deleting)
                     (sdh/delete-database! cfg)
                     (when (d/database-exists? cfg)
                       (throw (ex-info "Initialization database deletion was incomplete"
                                       {:type ::cleanup-delete-incomplete})))
                     (reset! phase :cleaned))
                   (when-not (= :cleaned @phase)
                     (throw (ex-info "Initialization cleanup needs reconciliation before retry"
                                     {:type ::cleanup-uncertain :phase @phase})))
                   true))]
    {:token recovery-token :retry! retry! :phase #(deref phase)
     :release! (fn []
                 (locking phase
                   (reset! phase :releasing)
                   (d/release conn)
                   (reset! phase :initialized-released)))}))

(defn- initialize-profile! [cfg scope profile hooks]
  (let [conn (sdh/connect cfg)
        context {:profile profile :scope scope :config cfg}
        cleanup (initialization-cleanup cfg conn context hooks)
        result (try ((:initialize! hooks) conn context) nil
                    (catch Throwable error error))]
    (try
      (if result ((:retry! cleanup)) ((:release! cleanup)))
      (catch Throwable cleanup-error
        (throw (retained-initialization-error cleanup cleanup-error result))))
    (when result (throw result))))

(defn ensure-repository!
  "Create and seed a persistent Geschichte repository at `scope`. Existing
  repositories are left untouched. Returns the Datahike config.

  `:source` (default the sandbox stdlib) is a local checkout or a Git URL, with
  `:branch` for a local one. When the stdlib seed cannot be imported the
  repository starts empty; with `:fallback? false` (a user's repository) the
  failure is an error and nothing is created.

  Trusted hosts may instead request :repository-profile from their explicit
  :repository-profiles map. Its initializer receives a pristine connection;
  no ordinary init/import is appended. All hooks are synchronous and must join
  their own work before returning. Abort must be idempotent; uncertain abort
  retains its connection through recover-initialization!. Lifecycle hooks must
  not call recovery reentrantly. prepare-open! is restricted to synchronous
  validation/governance registration; it must not start asynchronous work.
  Creation requires
  an exclusively owned fresh scope (e.g. a new room's random UUID), not an
  exists?/create pair used as a cross-process ownership lock. Existing stores
  are never reinitialized."
  ([scope] (ensure-repository! scope {}))
  ([scope {:keys [source branch fallback? remote repository-profile repository-profiles] :or {fallback? true}}]
   (let [cfg (repository-config scope)
         hooks (profile/resolve! repository-profiles repository-profile)]
     (when (and hooks (or source branch remote))
       (throw (ex-info "A profiled repository cannot also request a sandbox clone"
                       {:type ::conflicting-initialization})))
     (when-not (d/database-exists? cfg)
       (when-let [parent (.getParentFile (io/file scope))]
         (.mkdirs parent))
       (d/create-database cfg)
       (if hooks
         (initialize-profile! cfg scope repository-profile hooks)
         (let [conn (sdh/connect cfg)]
           (try
             (repo/init! conn {:name "dvergr workspace"})
             (let [source (or source (sandbox-repo))]
               (try
                 (import-seed! conn source (or remote (if fallback? "upstream" "origin")) branch)
                 (catch Throwable error
                   (if fallback?
                     (fallback-workspace! conn source error)
                     (do (d/release conn)
                         (sdh/delete-database! cfg)
                         (throw (ex-info (str "Could not import " source ": " (ex-message error))
                                         {:type ::import-failed :source source}
                                         error)))))))
             (finally (try (d/release conn) (catch Throwable _ nil)))))))
     cfg)))

(defn prepare-system!
  "HOST ONLY: prepare an ALREADY OWNED existing connection and construct its
   adapter without registering it. This function neither acquires nor releases
   a lease; the caller retains cleanup ownership even if preparation fails."
  [conn {:keys [scope system-name repository-profile repository-profiles]}]
  (let [hooks (profile/resolve! repository-profiles repository-profile)]
    (when hooks
      ((:prepare-open! hooks) conn {:profile repository-profile :scope scope :config (:config @conn)}))
    (gy/create conn {:system-name system-name})))

(defn create-system
  "Open a persistent repository as a Geschichte Yggdrasil system. A trusted
   profile's prepare-open! must succeed before the adapter can be published.
   The host supplies the repository scope."
  [& {:keys [scope system-name source repository-profile repository-profiles]}]
  (when-not scope
    (throw (ex-info "A persistent Geschichte workspace requires :scope" {:type ::missing-scope})))
  (let [cfg (ensure-repository! scope (cond-> {:repository-profile repository-profile
                                               :repository-profiles repository-profiles}
                                        source (assoc :source source)))
        conn (sdh/connect cfg)]
    (try
      (prepare-system! conn {:scope scope :system-name system-name :repository-profile repository-profile
                             :repository-profiles repository-profiles})
      (catch Throwable error
        ;; This opening attempt does not own persisted data or store-global
        ;; governance. Never delete/ungovern a pre-existing/shared repository.
        (try
          (d/release conn)
          (catch Throwable release-error
            (throw (retained-initialization-error
                    {:token recovery-token :phase (constantly :releasing)
                     :retry! (fn []
                               ;; Retain the exact handle for host diagnosis;
                               ;; an uncertain release cannot be blindly retried.
                               (throw (ex-info "Repository opening release needs reconciliation"
                                               {:type ::cleanup-uncertain :phase :releasing
                                                :store (get-in @conn [:config :store :id])})))}
                    release-error error))))
        (throw error)))))

(defn handle
  "Build a native registration for the host's prepared repository lease."
  [sid conn]
  (gy/create conn {:system-name sid}))

(defn register!
  "Register a prepared Geschichte connection before admission. Its owner
   retains responsibility for releasing the native lease."
  [w sid conn]
  (systems/register! w (handle sid conn) :repo {:id sid}))

(defn delete-repository! [scope]
  (let [cfg (repository-config scope)]
    (when (d/database-exists? cfg)
      (sdh/delete-database! cfg))))

(def ^:private selection-path [:dvergr :workspace :selected-system])

;; a closed fork's workspace selection is still read (F11)
(systems/retain-path! (pop selection-path))

(defn- selection-state [w]
  ;; also of a closed fork, from the state retained at its close (F11)
  (let [state (systems/get-in-world (systems/require-world! w "workspace selection") (pop selection-path))]
    (when-not (or (nil? state) (map? state))
      (throw (ex-info "Workspace selection state is malformed"
                      {:type ::invalid-workspace-selection})))
    state))

(defn workspace-selected?
  "Whether world `w` has an explicit selection marker. Presence matters:
   a corrupt nil/invalid selected id must never enable legacy fallback."
  [w]
  (contains? (selection-state w) (peek selection-path)))

(defn selected-system-id
  "The explicit logical workspace selection in world `w` (world state), or
   nil when no host selection was made. Portable data only: forks inherit
   the identity, not a parent connection or filesystem handle."
  [w]
  (get (selection-state w) (peek selection-path)))

(defn- assert-selection-id! [id]
  (when-not (and (string? id) (<= 1 (count id) 4096) (not (str/blank? id)))
    (throw (ex-info "Workspace selection requires an exact logical system id"
                    {:type ::invalid-workspace-selection}))))

(defn- selected-system! [id system]
  (when-not (and (satisfies? p/SystemIdentity system)
                 (= id (str (p/system-id system)))
                 (= :geschichte (p/system-type system)))
    (throw (ex-info "Selected Geschichte workspace is missing or ambiguous"
                    {:type ::selected-workspace-unavailable :system/id id})))
  system)

(defrecord WorkspaceRef [world sid registration]
  p/SystemIdentity
  (system-id [_] sid)
  (system-type [_] :geschichte)
  (capabilities [_] {}))

(defn- system-at [w sid]
  (if (systems/versioned? w)
    (let [{:keys [type system-id]} (get (systems/metas w) sid)]
      (when (and (= type :repo) (uuid? system-id))
        (->WorkspaceRef w sid system-id)))
    (systems/system w sid)))

(defn select-workspace!
  "HOST API: select one registered Geschichte system of world `w` by its
   exact string id. Returns the id. This is resolution, NOT authorization. It neither
   changes registry ownership nor returns a connection/capability. The
   selection is world state, so a fork inherits it. Missing selections
   never fall back to another repo. Validation is a snapshot, not a lease
   against concurrent unregistration."
  [w id]
  (assert-selection-id! id)
  (selected-system! id (system-at w id))
  (spindel/assoc-in-world! w selection-path id)
  id)

(defn- legacy-workspace-id [w]
  (let [repos (sort (keep (fn [[sid meta]] (when (= :repo (:type meta)) sid))
                          (systems/metas w)))]
    (or (first (filter #(str/starts-with? (str %) "room-repo-") repos))
        (first repos))))

(defn current-system
  "The selected Geschichte system of world `w`. An explicit host selection
   must resolve exactly, including after a fork; unavailable selections
   throw. Only unselected legacy callers use the room-prefix/first
   registered fallback (among the world's `:repo` systems, resolving only
   the one chosen)."
  [w]
  (let [selection (selection-state w)]
    (if (contains? selection (peek selection-path))
      (let [id (get selection (peek selection-path))]
        (assert-selection-id! id)
        (selected-system! id (system-at w id)))
      (let [system (some->> (legacy-workspace-id w) (system-at w))]
        (when (and system (= :geschichte (p/system-type system)))
          system)))))

;; Small named accessors keep dvergr.system.rooms independent of Geschichte's
;; record fields while it resolves a specific attached repository by system id.
(def gy-connection gy/connection)
(def gy-workspace-id gy/workspace-id)

(defn- workspace-descriptor
  ([w system] (workspace-descriptor w system (gy/connection system)))
  ([w system conn]
   (when-not (instance? clojure.lang.IDeref conn)
     (throw (ex-info "Geschichte workspace has no active connection"
                     {:type ::workspace-unavailable})))
   (let [db @conn
         config (:config db)
         branch (get config :branch :db)
         physical {:repository (:geschichte.repo/id (query/repository db))
                   :store (get-in config [:store :id])
                   :backend (get-in config [:store :backend])
                   :branch branch :ref (query/current-ref db)}]
     (when-not (every? some? (vals physical))
       (throw (ex-info "Geschichte workspace is not initialized"
                       {:type ::workspace-unavailable})))
     {:system system
      :world w
      :conn conn
      :id [(:store physical) branch]
      ::physical-target physical
      :repository {:conn conn :config config :workspace-branch branch}})))

(defn- native-workspace!
  "HOST API: resolve this exact registered Geschichte SystemIdentity object in
   world `w`, independently of its selection. Its logical id and
   connection must be unique; aliases cannot select another system's policy.
   A parent/facade/replacement object is not the registered capability.
   The descriptor freezes repository/store/branch/ref identity, not HEAD.
   Resolution is a snapshot, NOT authorization or a registration lifetime lease.
   The descriptor names `w` (`:world`), where `assert-workspace-current!`
   revalidates it."
  [w system]
  (systems/require-world! w "workspace-for-system!")
  (when-not (and (satisfies? p/SystemIdentity system)
                 (string? (p/system-id system))
                 (not (str/blank? (p/system-id system)))
                 (= :geschichte (p/system-type system)))
    (throw (ex-info "Expected a registered Geschichte SystemIdentity object"
                    {:type ::invalid-workspace-system})))
  (let [id (p/system-id system)
        ;; the handles `w` holds: a fork branches no other system for this
        registered (vec (vals (systems/held w)))
        matches (filterv #(and (satisfies? p/SystemIdentity %)
                               (= id (p/system-id %)))
                         registered)]
    (when-not (and (= 1 (count matches)) (identical? system (first matches)))
      (throw (ex-info "Geschichte workspace is missing, replaced or ambiguous"
                      {:type ::workspace-unavailable :system/id id})))
    (let [conn (gy/connection system)]
      (when-not (identical? conn (gy/connection (first matches)))
        (throw (ex-info "Geschichte workspace connection changed"
                        {:type ::workspace-changed :system/id id})))
      (when-not (= 1 (count (filter #(and (satisfies? p/SystemIdentity %)
                                          (identical? conn
                                                      (if (= :geschichte (p/system-type %))
                                                        (gy/connection %)
                                                        (:conn %))))
                                    registered)))
        (throw (ex-info "Geschichte connection has ambiguous registered system ownership"
                        {:type ::workspace-unavailable :system/id id})))
      (workspace-descriptor w system conn))))

(defn workspace-for-system!
  "Resolve one system in its owning world. An admitted workspace carries
   only a logical binding and the exact registration id."
  [w system]
  (if (systems/versioned? w)
    (let [system (if (instance? WorkspaceRef system)
                   system
                   (when-let [sid (some (fn [[sid native]] (when (identical? native system) sid))
                                        (systems/registered w #{:repo}))]
                     (system-at w sid)))
          {:keys [world sid registration]} system]
      (when-not (and (instance? WorkspaceRef system) (identical? w world)
                     (= system (system-at w sid)))
        (throw (ex-info "The workspace is not registered in this world"
                        {:type ::workspace-unavailable :system/id sid})))
      {:world w :sid sid :system-id registration :system system
       :id [registration (spindel/world-id w)] :repository {:sid sid :registration registration}})
    (assoc (native-workspace! w system) :sid (str (p/system-id system)))))

(defn workspace-by-id!
  "Resolve an exact registered workspace, independently of selection."
  [w sid]
  (workspace-for-system! w (selected-system! sid (system-at w sid))))

(def ^:private ^:dynamic *canonical-workspace* nil)
(def ^:private ^:dynamic *editing-workspace* nil)

(defn- canonical-scope? [workspace]
  (and *canonical-workspace*
       (identical? workspace (:workspace *canonical-workspace*))
       (identical? (Thread/currentThread) (:owner *canonical-workspace*))))

(defn assert-workspace-current!
  "HOST API: revalidate a retained descriptor's exact registered system (in
   the world the descriptor names, `:world`), connection, canonical
   filesystem configuration and frozen physical target.
   Returns the ORIGINAL descriptor. Does not change selection or admit writes;
   callers retain their existing effect/permission gates and physical lock."
  [workspace]
  (when-not (and (map? workspace) (map? (:repository workspace)) (some? (:world workspace)))
    (throw (ex-info "Expected a host workspace descriptor naming its world"
                    {:type ::invalid-workspace-descriptor})))
  (let [current (cond
                  (identical? workspace *editing-workspace*) workspace
                  (canonical-scope? workspace)
                  (merge (workspace-descriptor (:world workspace) (:system workspace))
                         (select-keys workspace [:sid :system-id]))
                  :else (workspace-for-system! (:world workspace) (:system workspace)))
        conn (:conn current)]
    (when-not (and (identical? conn (:conn workspace))
                   (identical? conn (get-in workspace [:repository :conn]))
                   (= (:sid current) (:sid workspace))
                   (= (:system-id current) (:system-id workspace))
                   (= (:id current) (:id workspace))
                   (= (::physical-target current) (::physical-target workspace))
                   (= (dissoc (:repository current) :conn)
                      (dissoc (:repository workspace) :conn)))
      (throw (ex-info "Retained Geschichte workspace target changed"
                      {:type ::workspace-changed})))
    workspace))

(defn with-canonical!
  "Execute a trusted host operation once on a scoped native descriptor.
   Direct canonical mutations must own their conditional writes and receipts.
   A fork can never enter this scope."
  [{:keys [world sid] :as workspace} f]
  (if (and world (systems/versioned? world) (not (canonical-scope? workspace)))
    (do (assert-workspace-current! workspace)
        (systems/with-canonical!
          world sid
          (fn [system]
            (let [native (merge (workspace-descriptor world system)
                                (select-keys workspace [:sid :system-id]))]
              (binding [*canonical-workspace* {:workspace native :owner (Thread/currentThread)}]
                (f native))))))
    (f workspace)))

(defn current-workspace
  "Virtual workspace descriptor of world `w`, or nil."
  [w]
  (some->> (current-system w) (workspace-for-system! w)))

(defn held-workspace
  "The selected registration in this cut, including a retained review."
  [w]
  (current-workspace w))

(defn- read-side! [w sid side f]
  (cond
    (settlement/retained? w) (settlement/view! w sid side f)
    (= :before side) (when (systems/parent-world? w) (systems/read-base! w sid f))
    :else (systems/read! w sid f)))

(defn read-workspace!
  "Run a read on a dereferenceable snapshot. Realize the result inside f."
  [{:keys [world sid conn] :as workspace} f]
  (if (and world (systems/versioned? world) (not (canonical-scope? workspace)))
    (do (assert-workspace-current! workspace)
        (read-side! world sid :after #(f (delay %))))
    (f conn)))

(defn read-origin!
  "Read the immutable registration checkpoint in a live world. This can
   predate the current fork and exists even for a late registration."
  [{:keys [world sid] :as workspace} f]
  (assert-workspace-current! workspace)
  (systems/read-origin! world sid #(f (delay %))))

(defn edit-workspace!
  "Apply a retryable repository edit. f may use only its private writer."
  [{:keys [world sid conn] :as workspace} f]
  (if (and world (systems/versioned? world) (not (canonical-scope? workspace)))
    (do (assert-workspace-current! workspace)
        (systems/edit! world sid (fn [conn]
                                   ;; The store has admitted this exact binding.
                                   ;; A native commit guard must not re-enter the layer.
                                   (binding [*editing-workspace* workspace]
                                     (f conn)))))
    (f conn)))

(defn optional-workspace
  "Compatibility boundary for legacy callers that have no workspace. Resolve
   world `w`'s virtual workspace, or nil after an unselected resolution error
   (and nil when there is no world, `w` nil). An explicit marker before OR
   after a failed lookup makes the error fatal, including a corrupt
   nil/invalid selection: never switch those callers to a native or
   other-repository fallback."
  [w]
  (when w
    (let [selected? (workspace-selected? w)]
      (try
        (current-workspace w)
        (catch Throwable e
          (when (or selected? (systems/versioned? w) (workspace-selected? w)) (throw e))
          nil)))))

(defn workspace-available?
  "Whether world `w` has a workspace for `optional-workspace` to resolve,
   without resolving it (in a fork, resolving branches the parent's). An
   explicit selection must name a system the world holds: a corrupt or
   missing selection throws here, as resolving it would."
  [w]
  (boolean
   (when w
     (if (workspace-selected? w)
       (let [sid (selected-system-id w)]
         (assert-selection-id! sid)
         (when-not (systems/has? w sid) (selected-system! sid nil))
         true)
       (legacy-workspace-id w)))))

(defonce ^:private workspace-locks (java.util.WeakHashMap.))

(defn workspace-lock
  "The monitor that serializes dvergr's Git operations on the repository of
   `conn` (`execute-git`, and the add-then-commit sequences built on it), so a
   commit is made of the index its caller staged. Not the connection itself:
   Datahike may synchronize on that."
  [target]
  (let [key (or (:conn target) (:world target) target)
        sid (when (and (:world target) (nil? (:conn target))) (:sid target))]
    (locking workspace-locks
      (let [locks (.get ^java.util.WeakHashMap workspace-locks key)]
        (or (get locks sid)
            (let [lock (Object.)]
              (.put ^java.util.WeakHashMap workspace-locks key (assoc locks sid lock))
              lock))))))

(defn execute-git
  "Run local Git-compatible argv in the selected world. Read-only commands
   open a checkpoint. Mutations operate on a private attempt."
  ([workspace argv] (execute-git workspace argv {}))
  ([workspace argv {:keys [root repo-relative]}]
   (if workspace
     (let [run (if (#{"status" "diff" "log" "show" "ls-files" "rev-parse" "ls-tree" "blame"} (first argv))
                 read-workspace! edit-workspace!)]
       (locking (workspace-lock workspace)
         (run workspace
              (fn [conn]
                (command/execute {:conn conn :root (or root "/") :config (atom {})
                                  :repo-relative (or repo-relative
                                                     #(let [path (str %)]
                                                        (if (contains? #{"." "/"} path)
                                                          ""
                                                          (str/replace path #"^/+" ""))))}
                                 argv)))))
     {:stdout "" :stderr "fatal: not a Geschichte repository\n" :exit 128})))

(defn- absolute [cwd path]
  (when (string? path)
    (let [p (if (str/starts-with? path "/") path (str @cwd "/" path))]
      (when-let [parts (fs/normalize-segments (fs/split-path p))]
        (let [absolute (fs/join-path "" parts)] (if (str/blank? absolute) "/" absolute))))))

(defn- buffered-sink
  "Capture the path at open and own the bytes until close. Each retry
   reopens the sink at the attempt's base, including for append."
  [edit path append? check]
  (let [closed (atom false)]
    (proxy [java.io.ByteArrayOutputStream] []
      (close []
        (when (compare-and-set! closed false true)
          (let [data (.toByteArray ^java.io.ByteArrayOutputStream this)]
            (when check (check path))
            (edit
             (fn [filesystem]
               (let [out (or (fs/-open-sink filesystem path append?)
                             (throw (ex-info "Cannot open file" {:path path})))]
                 (if (map? out)
                   (do (swap! (:acc out) str (String. ^bytes data "UTF-8"))
                       (fs/commit-sink! out))
                   (with-open [stream ^java.io.OutputStream out] (.write stream ^bytes data)))
                 true)))))))))

(defn versioned-filesystem
  "An FS with a local cwd. read and edit provide a fresh, operation-scoped
   filesystem. Neither a repository nor an open stream escapes a callback."
  [read edit execute check]
  (let [cwd (atom "/")]
    (reify
      git/MountedGit
      (-execute-git [_ context args]
        (if execute
          (execute args context)
          {:exit 128 :stdout "" :stderr "fatal: no Git repository\n"}))
      fs/FS
      (-resolve [_ p] (absolute cwd p))
      (-cwd [_] @cwd)
      (-cd! [this p]
        (when-let [p (absolute cwd p)]
          (when (= :dir (:type (fs/-stat this p))) (reset! cwd p))))
      (-exists? [_ p] (when-let [p (absolute cwd p)] (read #(fs/-exists? % p))))
      (-stat [_ p] (when-let [p (absolute cwd p)] (read #(fs/-stat % p))))
      (-list-dir [_ p] (when-let [p (absolute cwd p)] (read #(fs/-list-dir % p))))
      (-read-file [_ p] (when-let [p (absolute cwd p)] (read #(fs/-read-file % p))))
      (-read-bytes [_ p] (when-let [p (absolute cwd p)] (read #(fs/-read-bytes % p))))
      (-open-source [this p] (some-> (fs/-read-bytes this p) java.io.ByteArrayInputStream.))
      (-open-sink [_ p append?] (when-let [p (absolute cwd p)] (buffered-sink edit p append? check)))
      (-mkdir [_ p] (when-let [p (absolute cwd p)] (edit #(fs/-mkdir % p))))
      (-delete [_ p] (when-let [p (absolute cwd p)] (edit #(boolean (fs/-delete % p)))))
      (-rename [_ from to]
        (when-let [from (absolute cwd from)]
          (when-let [to (absolute cwd to)] (edit #(fs/-rename % from to)))))
      (-touch [_ p] (when-let [p (absolute cwd p)] (edit #(fs/-touch % p))))
      (-chmod [_ p mode] (when-let [p (absolute cwd p)] (edit #(fs/-chmod % p mode))))
      (-symlink [_ target p] (when-let [p (absolute cwd p)] (edit #(fs/-symlink % target p))))
      (-chown [_ p user group] (when-let [p (absolute cwd p)] (edit #(fs/-chown % p user group))))
      (-sandbox-relativize [_ p] p)
      (-physical-path [_ _] nil))))

(defn filesystem
  "Build a fresh MountFS. In an admitted world every operation follows that
   world's current version, even through a cached mount."
  ([workspace] (filesystem workspace nil))
  ([{:keys [repository world] :as workspace} check]
   (when workspace
     (if (and world (systems/versioned? world) (not (canonical-scope? workspace)))
       (mount/make
        (versioned-filesystem
         (fn [f] (read-workspace! workspace #(f (mgeschichte/make %))))
         (fn [f] (edit-workspace! workspace #(f (mgeschichte/make %))))
         #(execute-git workspace %1 %2)
         check)
        {})
       (mgeschichte/make-root repository)))))

(def review-excluded-prefixes
  "Worktree prefixes kept OUT of fork/merge review.

   These paths are versioned like everything else — this is not `.gitignore`,
   which means \"never tracked\". They are excluded from the REVIEW because a
   merge review is a judgement about code, and user media is neither reviewable
   as a diff nor mergeable as text: a room member uploading a voice note should
   not be able to put a binary conflict in front of whoever approves the fork.

   Consumer-side convention for now. The honest home for this is geschichte
   itself (repo-config-backed exclusion honoured by `repo/changes`, `status` and
   `git diff`), so that the CLI and the review agree — until then `git status`
   inside the sandbox will still show these paths."
  ["media/"])

(defn- reviewable?
  "Is this change part of the code review, or user data riding along?"
  [{:keys [path]}]
  (let [p (str/replace (str path) #"^/+" "")]
    (not-any? #(str/starts-with? p %) review-excluded-prefixes)))

(defn- changed-paths [before after]
  (into [] (filter #(not= (get before %) (get after %)))
        (sort (set/union (set (keys before)) (set (keys after))))))

(defn- checkpoint-head [db]
  (get (query/refs db) (query/current-ref db)))

(defn fork-base
  "Materialize only the review data of a registered workspace's exact cut.
   A late registration has no inherited worktree."
  ([w sid]
   (read-side! w sid :before
               (fn [db]
                 (let [conn (delay db)
                       head (checkpoint-head db)]
                   {:commit head
                    :worktree (query/worktree db)
                    :ref (query/current-ref db)
                    :index (repo/index-tree conn)
                    :tree (repo/tree conn (or head :empty))
                    :commits (into #{} (map :geschichte.commit/id) (query/commits db))}))))
  ([w sid _] (fork-base w sid)))

(defn- assert-workspace-publication-basis!
  [{:keys [world parent-world]} sid tip]
  (when-let [basis (fork-base world sid)]
    (let [{:keys [tree worktree index commits]} basis
          inherited (into (set (changed-paths tree index)) (changed-paths tree worktree))]
      (when (seq inherited)
        (let [parent (workspace-by-id! parent-world sid)
              locked? (Thread/holdsLock (workspace-lock parent))
              {:keys [ref trees]}
              (read-side! world sid :after
                          (fn [db]
                            (let [conn (delay db)
                                  sources (if (= :head tip)
                                            (repo/log conn {:limit Long/MAX_VALUE :exclude commits})
                                            [tip])]
                              {:ref (query/current-ref db)
                               :trees (mapv #(select-keys (repo/tree conn %) inherited) sources)})))
              parent-trees (if locked?
                             (read-workspace!
                              parent
                              (fn [conn]
                                (let [db @conn refs (query/refs db)]
                                  (mapv #(select-keys (repo/tree conn %) inherited)
                                        (distinct [(or (get refs ref) :empty)
                                                   (or (get refs (query/current-ref db)) :empty)])))))
                             [nil])
              conflicts (filterv
                         (fn [path]
                           (let [original (get tree path)
                                 inherited-work (get worktree path)]
                             (some (fn [parent-tree]
                                     (let [ours (get parent-tree path)]
                                       (and (not (and parent-tree
                                                      (not= original inherited-work)
                                                      (= ours inherited-work)))
                                            (some (fn [new-tree]
                                                    (let [theirs (get new-tree path)]
                                                      (and (not= original theirs)
                                                           (or (nil? parent-tree)
                                                               (not= ours theirs)))))
                                                  trees))))
                                   parent-trees)))
                         (sort inherited))]
          (when (seq conflicts)
            (throw (ex-info (if locked?
                              "Parent has diverged from the inherited workspace edits"
                              "Publishing paths with inherited edits requires the parent workspace lock")
                            {:type (if locked? ::inherited-edits-diverged ::inherited-edits-need-lock)
                             :system/id sid :paths conflicts}))))))))

(defn assert-publication-basis!
  "Check inherited uncommitted edits against the retained bases of reviewed
   repositories. Only an unchanged, locked parent can approve those paths."
  ([fork tip]
   (doseq [[sid {:keys [before]}] (settlement/entries fork)
           :when (and before (= :repo (get-in (systems/metas (:world fork)) [sid :type])))]
     (assert-workspace-publication-basis! fork sid tip)))
  ([fork sid tip]
   (when (get-in (settlement/entries fork) [sid :before])
     (assert-workspace-publication-basis! fork sid tip))))

(defn diff-since-fork
  "Committed and dirty changes against the exact inherited worktree and
   index. The parent's later head cannot change this diff."
  [w]
  (when-let [{:keys [sid id] :as ws} (current-workspace w)]
    (let [{:keys [worktree index commit ref]} (fork-base w sid)
          parent (systems/parent-world w)]
      (when (and (workspace-selected? w) (not (and parent (systems/has? parent sid))))
        (throw (ex-info "Selected workspace diff requires its parent counterpart"
                        {:type ::selected-workspace-unavailable :system/id sid})))
      (read-workspace!
       ws
       (fn [conn]
         (let [head (checkpoint-head @conn)
               paths (into (sorted-set)
                           (concat (changed-paths worktree (repo/worktree conn))
                                   (changed-paths index (repo/index-tree conn))))
               files (filterv #(reviewable? {:path %}) paths)
               commits (when (and head (not= commit head))
                         (->> (repo/log conn {:limit 100})
                              (take-while #(not= commit (:geschichte.commit/id %)))
                              (mapv (fn [c] {:sha (str (:geschichte.commit/id c))
                                             :subject (:geschichte.commit/message c)}))))
               stat (when (seq files)
                      (str (str/join "\n" (map #(str " " % " | changed") files))
                           "\n " (count files) " file"
                           (when (not= 1 (count files)) "s") " changed\n"))]
           {:branch (query/current-ref @conn)
            :parent-branch ref
            :workspace-id id :worktree-path nil :commits (or commits [])
            :stat stat :files files :empty? (empty? files)}))))))
