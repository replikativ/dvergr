(ns dvergr.substrate.systems
  "Host inventory and scoped application data for Dvergr rooms.

   Preparation acquires native leases. Admission binds the application's
   immutable versions to the root only after preparation has succeeded.
   A workspace inherits membership at its cut and never a native handle.
   Control databases stay with the host."
  (:require [datahike.api :as dh]
            [dvergr.rooms.world :as room]
            [dvergr.rooms.settlement :as settlement]
            [dvergr.rooms.world-publication :as journal]
            [geschichte.query :as gquery]
            [org.replikativ.spindel.core :as spindel]
            [org.replikativ.spindel.stores :as stores]
            [org.replikativ.spindel.stores.yggdrasil :as ygg]
            [yggdrasil.adapters.geschichte :as gy]
            [yggdrasil.protocols :as yp])
  (:import [java.util Collections Map WeakHashMap]))

(defonce ^:private ^Map records (Collections/synchronizedMap (WeakHashMap.)))
;; A sealed world can never go back to boot-time handle access, even after
;; the host is detached. A value in this weak map must not retain its key.
(defonce ^:private ^Map sealed (Collections/synchronizedMap (WeakHashMap.)))
(defonce ^:private ^Map retained-states (Collections/synchronizedMap (WeakHashMap.)))

;; the world-state paths a closed world is still read at (plain data):
;; registered by the namespaces that read them (`retain-path!`)
(defonce ^:private retained-paths (atom #{}))

;; fork world -> java.lang.ref.WeakReference of its parent world, for the
;; forks dvergr made
(defonce ^:private ^Map fork-parents (Collections/synchronizedMap (WeakHashMap.)))

(defn- record-of [w]
  (locking records
    (or (.get records w)
        (let [a (atom {})] (.put records w a) a))))

(defn- complete? [w] (spindel/complete? w))

(defn require-world!
  "`w`, or a refusal naming `op` when it is nil."
  [w op]
  (when (nil? w)
    (throw (ex-info (str op ": needs the world as its first argument, got nil")
                    {:type ::no-world :op op})))
  w)

(def merge-ranks
  "`:merge-rank` per system type; every other type ranks 2."
  {:repo 0 :book 1})

(defn merge-rank [type] (get merge-ranks type 2))

(defn retain-path!
  "Declare that world state at `path` (plain data) is read after the world's
   runtime closed (`get-in-world`), so a close keeps it. Returns nil."
  [path]
  (when-not (and (vector? path) (seq path))
    (throw (ex-info "A retained world-state path is a non-empty vector" {:type ::invalid-path :path path})))
  (swap! retained-paths conj path)
  nil)

(defn- project-state
  "The parts of `state` at the retained paths, nothing else."
  [state paths]
  (reduce (fn [acc path]
            (let [v (get-in state path ::absent)]
              (if (= ::absent v) acc (assoc-in acc path v))))
          {} paths))

(defn retain-world-state!
  "Keep the retained paths of `w`'s state (`retain-path!`) as they are now,
   so they can still be read once `w` is released (`get-in-world`): a room's
   close calls this before it releases its world. Only those plain-data
   parts are kept, never host objects world state may hold. Host only."
  [w]
  (require-world! w "retain-world-state!")
  (when-not (complete? w)
    (try (.put retained-states w (project-state (spindel/world-state w) @retained-paths))
         (catch clojure.lang.ExceptionInfo e
           (when-not (= ::spindel/released (:type (ex-data e))) (throw e)))))
  nil)

(defn forget-world-state!
  "Drop what was retained of `w`'s state at its close: its fork settled, and
   nothing reviews it any more. Returns nil."
  [w]
  (when w
    (.remove retained-states w)
    (when (.containsKey fork-parents w)
      (.remove records w)
      (room/unbind! w)))
  nil)

(defn- retained-at [state path]
  (when (some #(= % (subvec path 0 (min (count path) (count %)))) @retained-paths)
    (get-in state path)))

(defn get-in-world
  "`spindel/get-in-world` that also answers for a released world from what
   was retained at its close (nil when none was, and for a path below no
   retained path)."
  [w path]
  (require-world! w "get-in-world")
  (if-let [state (when (complete? w) (.get retained-states w))]
    (retained-at state path)
    (try (spindel/get-in-world w path)
         (catch clojure.lang.ExceptionInfo e
           (if (= ::spindel/released (:type (ex-data e)))
             (some-> (.get retained-states w) (retained-at path))
             (throw e))))))

(defn geschichte-origin
  "Capture a Geschichte workspace's exact physical basis, including the
   index and worktree. All fields come from the same immutable database."
  [handle]
  (let [db @(gy/connection handle)]
    (when (false? (get-in db [:config :commit-graph?]))
      (throw (ex-info "An exact Geschichte fork requires the repository commit graph"
                      {:type ::workspace-commit-graph-disabled
                       :system/id (yp/system-id handle)})))
    {:version 1 :kind :datahike :commit (dh/commit-id db)
     :source {:store (get-in db [:config :store :id])
              :repository (:geschichte.repo/id (gquery/repository db))}}))

(defn parent-world
  "The world `w` was forked from when dvergr made the fork (`fork!`), else
   nil."
  [w]
  (some-> (.get fork-parents w) (.get)))

(def application-types #{:kb :repo :data :git :book :mail})

(defn versioned? [w]
  (require-world! w "versioned?")
  (or (.containsKey sealed w) (some? (room/host w))))

(defn- refuse! [type sid]
  (throw (ex-info "Room store operation refused" {:type type :system/id sid})))

(defn register!
  "Stage a native lease on the host. Registration during preparation is
   reversible. Once admitted, a new mount requires a host decision."
  ([w sys type] (register! w sys type nil))
  ([w sys type {:keys [id meta policy]}]
   (require-world! w "register!")
   (let [sid (or id (yp/system-id sys))
         state (record-of w)
         row {:handle sys :policy policy
              :meta (assoc meta :type type :merge-rank (merge-rank type))}]
     (locking state
       (when (versioned? w) (refuse! ::requires-attachment sid))
       (when (contains? @state sid) (refuse! ::already-registered sid))
       (swap! state assoc sid row))
     sid)))

(defn unregister! [w sid]
  (let [state (record-of (require-world! w "unregister!"))]
    (locking state
      (when (and (versioned? w) (not= :unloaded (.get sealed w))) (refuse! ::requires-retirement sid))
      (contains? (first (swap-vals! state dissoc sid)) sid))))

(defn parent-world? [w] (.containsKey fork-parents w))

(defn registered
  "Host administration only. A child never receives a native lease."
  ([w] (registered w nil))
  ([w types]
   (require-world! w "registered")
   (if (parent-world? w)
     {}
     (let [h (room/host w)
           late (when (and h (identical? w (get-in h [:room :ctx])) (room/active? h))
                  (for [[sid {:keys [native meta]}] @(:registrations h)
                        :when (and native (or (nil? types) (types (:type meta)))
                                   (contains? (:members @(:state h)) sid))]
                    [sid native]))]
       (into (into {} late)
             (for [[sid {:keys [handle meta]}] @(record-of w)
                   :when (and handle (or (nil? types) (types (:type meta))))]
               [sid handle]))))))

(defn held [w]
  (if (versioned? w) {} (registered w)))

(defn system [w sid]
  (when-not (versioned? w)
    (get-in @(record-of w) [sid :handle])))

(defn registrations
  "The host's inventory includes pending providers. Membership is separate."
  [w]
  (require-world! w "registrations")
  (if-let [host (room/host w)]
    @(:registrations host)
    (into {} (keep (fn [[sid {:keys [registration]}]]
                     (when registration [sid registration]))) @(record-of w))))

(defn registration [w sid] (get (registrations w) sid))
(defn provider [w sid] (:provider (registration w sid)))

(defn metas [w]
  (require-world! w "metas")
  (let [state @(record-of w)]
    (if (and (versioned? w) (not (complete? w)))
      (let [inventory (registrations w)]
        (into {} (for [sid (keys (stores/versions w))
                       :let [reg (get inventory sid)]]
                   [sid (merge (get-in state [sid :meta]) (:meta reg)
                               {:system-id (:system-id reg)})])))
      (update-vals state :meta))))

(defn has? [w sid] (contains? (metas w) sid))

(defn inherit!
  "Remember only the memberships in the Spindel cut. Hold no connections."
  [parent child]
  (let [entries (stores/versions child)
        h (room/host parent)]
    ;; An ephemeral room can still fork pure engine state.
    (when (and (nil? h)
               (or (seq entries) (seq @(record-of parent)) (versioned? parent)))
      (refuse! ::missing-host nil))
    (when h (.put sealed child true))
    (.put fork-parents child (java.lang.ref.WeakReference. parent))
    (when h (room/bind! h child))
    (reset! (record-of child)
            (into {} (for [sid (keys entries)]
                       [sid {:registration (registration parent sid)
                             :meta (get (metas parent) sid)}])))
    child))

(defn admit!
  "Bind prepared systems once. The host supplies durable registry identity,
   ownership and lifecycle callbacks for every application store. Providers
   for pending mounts may also be present, without becoming members."
  [{:keys [ctx] :as root} {:keys [registrations] :as opts}]
  (let [state (record-of (require-world! ctx "admit!"))]
    (locking state
      (when (versioned? ctx) (refuse! ::already-admitted nil))
      (let [apps (filter (fn [[_ row]] (application-types (:type (:meta row)))) @state)
            inventory
            (reduce (fn [m [sid {:keys [handle meta policy]}]]
                      (let [spec (get m sid)]
                        (when-not (and (uuid? (:system-id spec)) (not (:provider spec)))
                          (refuse! ::invalid-registration sid))
                        (when (and (= :book (:type meta)) (not (fn? (:prepare! policy))))
                          (refuse! ::missing-book-resolver sid))
                        (assoc m sid (cond-> (assoc spec :meta meta :provider (ygg/world-store handle))
                                       (:prepare! policy) (assoc :prepare! (:prepare! policy))))))
                    registrations apps)]
        (.put sealed ctx true)
        (try
          (stores/set-access-check! ctx #(room/access? ctx %))
          ;; A grant may have been promoted just before the process stopped.
          ;; Journal membership decides the cut until activation is reconciled.
          (doseq [sid (if-let [prior (journal/room-state (:directory opts))]
                        (:members prior)
                        (remove (:staged opts #{}) (map key apps)))]
            (let [binding (or (get inventory sid) (refuse! ::missing-registration sid))]
              (stores/register! ctx sid (:provider binding))
              (swap! state assoc-in [sid :registration] binding)))
          (room/admit! root (assoc opts :registrations inventory))
          (catch Throwable error
            ;; A bound host retains the root for startup retry. Until then
            ;; the constructor owns it and must initiate physical cleanup.
            (when-not (room/host ctx)
              (.put sealed ctx :rejected)
              (try
                (when-let [k (stores/holder ctx)] (stores/close! k))
                (catch Throwable cleanup (.addSuppressed error cleanup))))
            (throw error)))))))

(defn- require-host! [w sid]
  (or (room/host (require-world! w "store access")) (refuse! ::missing-host sid)))

(def ^:private floats-class (class (float-array 0)))
(def ^:private doubles-class (class (double-array 0)))

(defn ^:no-doc realized-data [v]
  ;; Do this inside the lease and, for writes, before installing the result.
  (cond
    (bytes? v) (aclone ^bytes v)
    (instance? floats-class v) (aclone ^floats v)
    (instance? doubles-class v) (aclone ^doubles v)
    (symbol? v) (with-meta v nil)
    (or (nil? v) (string? v) (number? v) (boolean? v) (keyword? v)
        (uuid? v) (char? v)) v
    (inst? v) (java.util.Date. (inst-ms v))
    (and (map? v) (not (record? v)))
    (into {} (map (fn [[k x]] [(realized-data k) (realized-data x)])) v)
    (vector? v) (mapv realized-data v)
    (set? v) (into #{} (map realized-data) v)
    (list? v) (apply list (map realized-data v))
    :else (refuse! ::unsafe-result nil)))

(defmacro query
  "Tracked read in a spin or snapshot in a task, including inference particles.
   Like read!, the callback must be pure and return data."
  [sid f]
  `(let [f# ~f] (stores/query ~sid (fn [db#] (realized-data (f# db#))))))

(defmacro write
  "Private edit from a task. Validate results before each attempt installs."
  [sid f]
  `(let [f# ~f] (stores/write ~sid (fn [writer#] (realized-data (f# writer#))))))

(defn read!
  "Read an immutable database. Return realized data while access is held."
  [w sid f]
  (room/read! (require-host! w sid) {:ctx w} sid #(realized-data (f %))))

(defn read-base!
  "Read the retained fork base, never the parent's later head."
  [w sid f]
  (room/with-grant!
    (require-host! w sid) sid :read
    (fn []
      (let [edited (stores/changes w)
            snapshot (if (contains? @edited sid) edited (stores/changes w [sid]))]
        (when (get-in @snapshot [sid :before])
          (stores/view-change snapshot sid :before #(realized-data (f %))))))))

(defn edit!
  "Run a retryable operation on a private writer. No external effects."
  [w sid f]
  (settlement/with-edit!
    w :edit (fn [] (room/edit! (require-host! w sid) {:ctx w} sid #(realized-data (f %))))))

(defn- canonical-host! [w]
  (let [h (require-host! w nil)]
    (when-not (and (identical? w (get-in h [:room :ctx]))
                   (not (spindel/in-run?))
                   (or (nil? (spindel/current-world)) (identical? w (spindel/current-world))))
      (refuse! ::not-canonical nil))
    h))

(defn refresh!
  "Have a trusted room host follow the current canonical versions before
   opening another workspace. Existing children and decisions keep their
   original inputs. Requires read authority over the entire root."
  [w]
  (room/refresh! (canonical-host! w)))

(defn host-edit!
  "Apply an authorized host command once in a temporary child of the root.
   The caller checks command policy. Store grants and the reviewed basis
   are rechecked during settlement. Reconcile a pending scope before retry."
  [w apply!]
  (let [room (:room (canonical-host! w))
        scope (settlement/open! room {:inherit! inherit! :metas metas
                                      :forget! forget-world-state!
                                      :meta {:room-id (:id room)}})
        w (:world scope)]
    (try
      (let [result (spindel/with-world w (realized-data (apply! w)))
            report (settlement/settle! scope :merge {})]
        (when-not (:acknowledged? report)
          (throw (ex-info "Room settlement is pending" {:type ::pending})))
        result)
      (catch Throwable error
        (when (= :open (:status (settlement/status scope)))
          (try (settlement/settle! scope :discard {})
               (catch Throwable cleanup (.addSuppressed error cleanup))))
        (if (:acknowledged? (settlement/status scope))
          (throw error)
          (throw (ex-info "Reconcile the existing room operation before retry"
                          {:type ::pending :scope scope} error)))))))

(defn with-canonical!
  "Trusted host dispatch for an operation that owns its own durable receipt
   and conditional write. Invoke f once, under the publication fence. Refresh
   the root even after an ambiguous result. Never supply this to user code."
  [w sid f]
  (let [h (require-host! w sid)]
    (when-not (and (identical? w (:ctx (:room h))) (not (spindel/in-run?)))
      (refuse! ::not-canonical sid))
    (room/with-grant!
      h sid :write
      (fn []
        (room/assert-canonical-write! h sid)
        (let [handle (or (:native (registration w sid)) (get (registered w application-types) sid))]
          (when-not (and handle (contains? (stores/versions w) sid))
            (refuse! ::missing-registration sid))
          (try (f handle)
               (finally (stores/refresh! w))))))))

(defn unload!
  "Join the application holder before the native preparation owner may
   release a connection. A pending operation keeps the owner installed."
  [w]
  (when (= :rejected (.get sealed w))
    (when-let [k (stores/holder w)]
      (stores/close! k)
      (stores/retry! k)
      (when-not (= :deleted (:status (stores/await-closed k 10000)))
        (refuse! ::pending-unload nil)))
    (.put sealed w :unloaded))
  (when-let [h (room/host w)]
    (when-not (and (identical? w (:ctx (:room h)))
                   (= :unloaded (:status (room/unload! h)))
                   (or (nil? (:leases h)) (empty? @(:leases h))))
      (refuse! ::pending-unload nil))
    (.put sealed w :unloaded)))

(defn versions [w]
  (stores/versions (require-world! w "versions")))

(defn mount
  "Construct a provider and its host policy without registering it."
  [system type spec]
  (when-not (application-types type) (refuse! ::invalid-mount (:system-id spec)))
  (let [meta (assoc (:meta spec) :type type :merge-rank (merge-rank type))]
    (assoc spec :provider (ygg/world-store system) :meta meta)))

(defn stage!
  "Hold a new provider for the host without attaching it to any world."
  [w sid system type spec]
  (room/stage! (require-host! w sid) sid (mount system type spec)))

(defn attach!
  "Install an already authorized provider in one private workspace."
  [w sid]
  (settlement/with-edit! w :attach #(room/attach! (require-host! w sid) {:ctx w} sid)))

(defn read-origin!
  "Read the immutable checkpoint where a registration was first attached."
  [w sid f]
  (room/with-grant!
    (require-host! w sid) sid :read
    (fn []
      (let [edited (stores/changes w)
            snapshot (if (contains? @edited sid) edited (stores/changes w [sid]))]
        (stores/view-change snapshot sid :origin #(realized-data (f %)))))))
