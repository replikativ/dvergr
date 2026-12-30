(ns dvergr.agent.run
  "Minimal durable Run lifecycle for causally bounded room execution.

   A Run is durable identity and correlation data. Live execution and
  cancellation handles remain private in this namespace and are never returned
   by snapshots, lifecycle events, or the Room store."
  (:require [clojure.edn :as edn]
            [dvergr.substrate.load :as load]
            [dvergr.agent.run.family :as family]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.room.evidence :as evidence]
            [dvergr.room.store :as store]
            [dvergr.runtime.host-scope :as host-scope]
            [replikativ.logging :as log]))

(def ^:private finish-statuses #{:waiting :completed :failed :cancelled})
(defonce ^:private active (atom {}))
(defonce ^:private subscribers (atom {}))
(def ^:private lifecycle-lock
  "Orders the in-memory lifecycle: `active` and the events subscribers see
   (`watch-runs!`'s snapshot is a frontier of that order). Held briefly, never
   across a store write."
  (Object.))

(defonce ^:private room-locks (java.util.concurrent.ConcurrentHashMap.))
(defonce ^:private room-lock-cleaner (java.lang.ref.Cleaner/create))

(defn- clean-room-lock! [room-id entry]
  (.remove ^java.util.concurrent.ConcurrentHashMap room-locks room-id entry))

(defn- room-lock
  "The read-write lock of one Room's Run lifecycle. Admission fences (open,
   close, fence, recover) hold it exclusively and see a fixed admitted set;
   a Run's admission and its durable writes hold it shared, together with
   their Run's own lock, so the writes of different Runs of one Room proceed
   together (an experiment's cells are Runs of one Room: one exclusive lock
   queued every cell's Run start behind the others' commits).
   Order: Room lock, then Run lock, then `lifecycle-lock`, then Room metadata."
  ^java.util.concurrent.locks.ReentrantReadWriteLock [room-id]
  (let [room-id (or room-id ::none)
        chosen (volatile! nil)]
    (.compute ^java.util.concurrent.ConcurrentHashMap room-locks room-id
              (reify java.util.function.BiFunction
                (apply [_ _ entry]
                  (if-let [lock (when entry (.get ^java.lang.ref.WeakReference entry))]
                    (do (vreset! chosen lock) entry)
                    (let [lock (java.util.concurrent.locks.ReentrantReadWriteLock.)
                          entry (java.lang.ref.WeakReference. lock)]
                      (vreset! chosen lock)
                      (.register room-lock-cleaner lock
                                 ^Runnable #(clean-room-lock! room-id entry))
                      entry)))))
    @chosen))

(def ^:private run-stripes
  "Run locks, striped by Run id: a fixed set, nothing to reclaim."
  (vec (repeatedly 256 #(Object.))))

(def ^:private ^ThreadLocal held-run (ThreadLocal.))

(defn- run-stripe [run-id]
  (nth run-stripes (mod (hash run-id) (count run-stripes))))

(defn- call-exclusive [room-id f]
  (let [lock (room-lock room-id)]
    (when (pos? (.getReadHoldCount lock))
      ;; a read hold cannot be upgraded: this would wait for itself
      (throw (ex-info "Room admission fence taken inside one of the Room's Run operations"
                      {:type ::lock-upgrade :room-id room-id})))
    (.lock (.writeLock lock))
    (try (f) (finally
               (.unlock (.writeLock lock))
               (java.lang.ref.Reference/reachabilityFence lock)))))

(defn- call-with-run-lock [room-id run-id f]
  (let [lock (room-lock room-id)
        stripe (run-stripe run-id)
        held (.get held-run)]
    (when (and (some? held) (not= held run-id))
      ;; two Run locks nested on one thread could deadlock against the
      ;; reverse nesting on another (also when the two Runs share a stripe:
      ;; the nested Room lock can queue behind a writer): refuse instead
      ;; of waiting. The same Run again is reentrant.
      (throw (ex-info "A Run operation nested inside another Run's"
                      {:type ::nested-run-locks :run/id run-id :held held})))
    (.lock (.readLock lock))
    (try
      (locking stripe
        (.set held-run run-id)
        (try (f) (finally (.set held-run held))))
      (finally
        (.unlock (.readLock lock))
        (java.lang.ref.Reference/reachabilityFence lock)))))

(defmacro ^:private with-room-exclusive [room-id & body]
  `(call-exclusive ~room-id (fn [] ~@body)))

(defmacro ^:private with-run-lock
  "Hold the shared lock of live Run `run-id`'s Room and the Run's own lock
   (any Room's when it is not live: the operation then finds no entry and
   does nothing)."
  [run-id & body]
  `(let [run-id# ~run-id]
     (call-with-run-lock (get-in @active [run-id# :run :run/room]) run-id# (fn [] ~@body))))

(def provenance-keys
  "Run fields an interpreter may add without changing core causal identity."
  #{:run/roster :run/agent-version :run/program-kind
    :run/interpreter-version :run/agent-def-hash :run/chat-id
    :run/world :run/isolation :run/settlement-policy
    :run/settlement-status :run/settlement-reason :run/settlement-error :run/role :run/access
    :run/job-offer :run/job-experiment})

(defn- public-entry [entry]
  (:run entry))

(defn- ordered-runs [entries]
  (->> entries
       (map public-entry)
       (sort-by (juxt #(some-> ^java.util.Date (:run/started-at %) .getTime)
                      #(str (:run/id %))))
       vec))

(defn active-runs
  "Return serializable snapshots of live Runs, never their ChatContexts or
   cancellation handles. With `room-id`, restrict to that runtime Room."
  ([] (ordered-runs (vals @active)))
  ([room-id]
   (ordered-runs (filter #(= room-id (get-in % [:run :run/room]))
                         (vals @active)))))

(defn- notify! [event]
  ;; Called while lifecycle-lock is held. Serializing snapshot registration and
  ;; transitions makes the initial snapshot a real subscription frontier.
  (doseq [[_ f] @subscribers]
    (try
      (f event)
      (catch Throwable t
        (log/warn ::subscriber-failed "Run lifecycle subscriber failed" {:error (.getMessage t)})))))

(defn watch-runs!
  "Subscribe `f` to Run lifecycle events. Registration first emits
   `{:type :runs/snapshot :runs [...]}`, then ordered `:run/started`,
   `:run/cancel-requested`, and `:run/finished` events. `key` is idempotent."
  [key f]
  (locking lifecycle-lock
    (swap! subscribers assoc key f)
    (try
      (f {:type :runs/snapshot :runs (active-runs)})
      (catch Throwable t
        (log/warn ::subscriber-failed "Run lifecycle subscriber failed during initial snapshot" {:error (.getMessage t)}))))
  key)

(defn unwatch-runs! [key]
  (locking lifecycle-lock
    (swap! subscribers dissoc key))
  nil)

;; Run admission of each room, by the room's world: world -> {room-id
;; :open|:closed}. A host record, not world state (spec Q6): a fork does not
;; copy it, and closing admission never writes into a (possibly released)
;; world. Worlds compare by identity; weakly held, an entry goes with its
;; world.
(defonce ^:private ^java.util.Map admissions
  (java.util.Collections/synchronizedMap (java.util.WeakHashMap.)))

(defn- set-admission! [w room-id state]
  (locking admissions
    (.put admissions w (assoc (.get admissions w) room-id state)))
  nil)

(defn admission
  "Run admission of `room` (`:open`, `:closed`, or nil before it was set)."
  [room]
  (get (.get admissions (:ctx room)) (:id room)))

(defn open-room-admission!
  "Open Run admission for a newly constructed Room in its world."
  [room-id execution-ctx]
  (with-room-exclusive room-id
    (set-admission! execution-ctx room-id :open))
  nil)

(defn initialize-unpublished-room-admission!
  "Initialize admission for a fresh Room before it is published.

   This deliberately does not acquire `lifecycle-lock`: callers may be holding
   a parent Room's metadata lock while constructing the child. It is only safe
   for a unique Room ID that is not registered, shared, or running yet."
  [room-id execution-ctx]
  (when (some #(= room-id (get-in % [:run :run/room])) (vals @active))
    (throw (ex-info "Cannot initialize admission for a Room with active Runs"
                    {:type ::room-already-active
                     :room-id room-id})))
  (set-admission! execution-ctx room-id :open)
  nil)

(defn close-room-admission!
  "Atomically close fork-local Run admission for `room` and return the fixed set
   admitted before the fence. Teardown drains exactly this set."
  [room]
  (let [room-id (:id room)]
    (with-room-exclusive room-id
      (set-admission! (:ctx room) room-id :closed)
      (->> (vals @active)
           (keep (fn [entry]
                   (when (= room-id (get-in entry [:run :run/room]))
                     (get-in entry [:run :run/id]))))
           set))))

(defn fence-room-admission!
  "Close Run admission and invoke `install-fence!` with the fixed admitted Run
   IDs and their public snapshots while holding the lifecycle frontier.

   `install-fence!` may acquire a Room lifecycle lock. This establishes the
   only nested order as Run lifecycle -> Room lifecycle; it must not publish
   Run events or invoke lifecycle subscribers."
  [room install-fence!]
  (let [room-id (:id room)]
    (with-room-exclusive room-id
      (set-admission! (:ctx room) room-id :closed)
      (let [entries (->> (vals @active)
                         (filter #(= room-id (get-in % [:run :run/room]))))
            admitted (into #{} (map #(get-in % [:run :run/id])) entries)
            runs (ordered-runs entries)]
        (install-fence! admitted runs)
        admitted))))

(defn recover-room-admission!
  "Atomically reopen a fenced Room when `recover-fence!` confirms and removes
   the exact Room lifecycle fence being recovered.

   The callback runs under the Run lifecycle lock and may acquire Room metadata,
   preserving the sole nested order Run lifecycle -> Room metadata. It must
   return truthy only when it removed the expected fence generation."
  [room recover-fence!]
  (with-room-exclusive (:id room)
    (when (recover-fence!)
      (set-admission! (:ctx room) (:id room) :open)
      true)))

;; Child admissions belong to this existing Run registry. Their semantic
;; transitions are pure; native references and callbacks never enter Room state.
(def ^:dynamic *child-admission* nil)

(declare cancel-room-run! with-owned-child! start!)

(defn- cancel-requested-entry?
  "Whether cancellation of the live Run `entry` was requested: the request is
   recorded on the Run (R7), when it was first made."
  [entry]
  (some? (:cancel-requested-nanos entry)))

(defn- family-entry! [room parent]
  (let [entry (get @active parent)]
    (when-not (and entry (= (:id room) (get-in entry [:run :run/room]))
                   (identical? (:ctx room) (:execution-context entry)))
      (throw (ex-info "Parent Run has no original live family owner"
                      {:type ::family-owner-unavailable :run/id parent})))
    entry))

(defn- apply-family-change!
  "Under the lifecycle lock: apply `f` to live Run `parent`'s family, owned by
   `owner`, and wake its waiters. Returns the new family."
  [parent owner f]
  (let [entry (get @active parent)]
    (when-not (and entry (identical? owner (:native-owner entry)))
      (throw (ex-info "Child admission owner changed" {:type ::family-owner-unavailable :run/id parent})))
    (let [changed (f (:family entry))
          ;; Native leases without an adapter hook release with bookkeeping
          ;; alone. No arbitrary callback executes under this frontier.
          next (reduce (fn [state [token value]]
                         (if (and (family/releasable? value) (nil? (:on-release value)))
                           (-> state (family/releasing token) (family/released token)) state))
                       changed (:leases changed))
          signal (:family-signal entry)]
      (swap! active update parent assoc :family next :family-signal (promise))
      (deliver signal true)
      next)))

(defn- change-family! [parent owner f]
  (locking lifecycle-lock
    (apply-family-change! parent owner f)))

(defn- current-admission? [room parent]
  (locking lifecycle-lock
    (let [entry (get @active parent) marker *child-admission*]
      (and marker entry (= parent (:parent marker))
           (identical? (:ctx room) (:execution-context entry))
           (identical? (:ctx room) (:context marker))
           (identical? (:owner marker) (:native-owner entry))
           (contains? (get-in entry [:family :leases]) (:token marker))))))

(defn seal-family!
  "Close new child admission without waiting. Existing reservations remain
   owned; this is a native Run-family fence, not a Spindel world fence."
  [room parent]
  (let [owner (locking lifecycle-lock (:native-owner (family-entry! room parent)))]
    (change-family! parent owner family/seal))
  nil)

(defn family-quiescent?
  "Whether live Run `run-id`'s family holds no child admission (no lease:
   none reserved, preparing, admitted and not returned, or releasing), read
   under the lifecycle lock. A turn gap is checkpointed only then (step 7,
   §2.3): a checkpoint never names a conversation that mentions a hired child
   whose merge its bases lack. False for a Run not live here."
  [run-id]
  (locking lifecycle-lock
    (let [f (get-in @active [run-id :family])]
      (boolean (and (family/valid? f) (empty? (:leases f)))))))

(defn- family-guard! [entry]
  (when-not (family/quiescent? (:family entry))
    (throw (ex-info "Run still owns child admissions or executions"
                    {:type ::family-pending :run/id (get-in entry [:run :run/id])}))))

(defn- claim-child! [room parent child-id]
  (when-not (current-admission? room parent)
    (throw (ex-info "Structural child has no original admission lease"
                    {:type ::child-admission-required :run/id child-id :parent parent})))
  (let [{:keys [owner token]} *child-admission*]
    (change-family! parent owner #(family/claim % token child-id))))

(defn call-with-child-admission!
  "Acquire/consume an original parent lease BEFORE a child creates a world,
   moves a grant, or constructs work. An inherited consumed marker cannot
   admit a second child. `f` receives this admission's fixed child UUID."
  [room parent child-id f]
  (if-not parent
    (binding [*child-admission* nil] (f child-id))
    (if (and (current-admission? room parent)
             (= :reserved (get-in @active [parent :family :leases (:token *child-admission*) :phase]))
             (not (get-in @active [parent :family :leases (:token *child-admission*) :callback-exited?])))
      (do (claim-child! room parent child-id) (f child-id))
      (with-owned-child! room parent
        #(do (claim-child! room parent child-id) (f child-id))))))

(defn child-preparation-entered!
  "Retain preparation ownership before creating a child's native work plane."
  []
  (when-let [{:keys [parent owner token]} *child-admission*]
    (change-family! parent owner #(family/preparation-entered % token))))

(defn retain-child-preparation!
  "Retain the original idempotent constructor cleanup before native effects.
   The original HOST constructor may dispose after failure before durable Run admission;
   otherwise only failed pre-admission HOST recovery may invoke this callback.
   Disposal runs off the engine, outside lifecycle/Run/Room locks."
  [cleanup!]
  (when-let [{:keys [parent owner token]} *child-admission*]
    (change-family! parent owner
                    #(do (when-not (= :preparing (:phase (family/lease % token)))
                           (throw (ex-info "Preparation no longer owns construction" {:type ::stale-preparation})))
                         (assoc-in % [:leases token :preparation-cleanup!] cleanup!)))))

(defn child-preparation-cleaned!
  "Acknowledge successful physical cleanup of a failed pre-admission plane."
  []
  (when-let [{:keys [parent owner token]} *child-admission*]
    (change-family! parent owner #(family/preparation-cleaned % token))))

(defn- begin-child-start! [room parent child-id command]
  (when parent
    (when-not (current-admission? room parent)
      (throw (ex-info "Structural child requires a live original admission lease"
                      {:type ::child-admission-required :run/id child-id :parent parent})))
    (let [{:keys [owner token]} *child-admission*]
      ;; Direct native Run creation can consume a reserved lease here. Public
      ;; programming boundaries consume it earlier, before native preparation.
      (change-family! parent owner
                      #(let [value (family/lease % token)
                             claimed (if (= :reserved (:phase value)) (family/claim % token child-id) %)]
                         (-> (family/starting claimed token child-id)
                             (assoc-in [:leases token :start-command] command)
                             (assoc-in [:leases token :start-fence]
                                       (assoc command :run/status :failed
                                              :run/ended-at (:run/updated-at command)
                                              :run/reason :admission-failed))))))))

(defn- child-started! [room parent child-id]
  (when parent
    (let [{:keys [owner token]} *child-admission*
          key [::child-family owner token]]
      (change-family! parent owner #(family/admitted % token child-id))
      ;; Snapshot + notifications share the lifecycle frontier. The callback
      ;; performs bookkeeping only; adapter hooks run on an external joiner.
      (watch-runs!
       key
       (fn [{:keys [type runs run]}]
         (when (or (and (= :runs/snapshot type) (not-any? #(= child-id (:run/id %)) runs))
                   (and (= :run/finished type) (= child-id (:run/id run))))
           (change-family! parent owner #(family/child-returned % token child-id))
           (unwatch-runs! key)))))))

(defn- replay-child-cancellation! [room parent child-id]
  (when parent
    (when (get-in @active [parent :family :leases (:token *child-admission*) :cancelled?])
      (cancel-room-run! (:id room) child-id))))

(defn- forward-family-cancellation! [room-id family-state]
  (doseq [[_ lease] (:leases family-state)
          :when (= :admitted (:phase lease))]
    (cancel-room-run! room-id (:child-id lease))))

(defn cancel-family!
  "Seal the original family and forward sticky cancellation outside its lock."
  [room parent]
  (let [state (locking lifecycle-lock
                (when (get @active parent)
                  (let [owner (:native-owner (family-entry! room parent))]
                    (apply-family-change! parent owner family/cancel))))]
    (forward-family-cancellation! (:id room) state))
  nil)

(defn require-child-publication!
  "Register an optional publication edge before the admission callback exits."
  []
  (let [{:keys [parent owner token]} *child-admission*]
    (change-family! parent owner #(family/require-publication % token))
    (fn []
      (locking lifecycle-lock
        (when (and (identical? owner (:native-owner (get @active parent)))
                   (get-in @active [parent :family :leases token]))
          (change-family! parent owner #(family/publication-acknowledged % token)))))))

(defn with-family-admission!
  "Original native owner implementation, shared by program and Job adapters.
   Native release hooks must be idempotent bookkeeping, with no external effect.
   Hooks execute only on a HOST joiner, outside all lifecycle/Run/Room locks."
  [room parent f & [{:keys [on-reserve on-release]}]]
  (let [token (random-uuid)
        owner (locking lifecycle-lock
                (let [entry (family-entry! room parent)]
                  (when (or (cancel-requested-entry? entry) (finish-statuses (get-in entry [:run :run/status])))
                    (throw (ex-info "Parent Run is no longer admitting children" {:type ::family-sealed :run/id parent})))
                  (:native-owner entry)))
        marker {:parent parent :owner owner :token token :context (:ctx room)}]
    (change-family! parent owner
                    #(-> (family/reserve % token)
                         (assoc-in [:leases token :on-release] on-release)))
    (binding [*child-admission* marker]
      (try
        (when on-reserve (on-reserve token))
        (f)
        (catch Throwable error
          (change-family! parent owner
                          #(-> % (assoc-in [:leases token :admission-error] error)
                               (assoc-in [:leases token :recovery-revision] (random-uuid))))
          (throw error))
        (finally
          ;; No return-value inference: run/start! recorded the actual child.
          ;; A callback exception after admission still owns that child.
          (change-family! parent owner #(family/callback-exited % token)))))))

(defn assert-unlocked-host-thread!
  "Refuse a blocking native observation while holding execution or lifecycle
   locks needed by the operation being observed. ERROR-TYPE belongs to the caller."
  [room error-type]
  (when (or (spindel/in-run?) (.get held-run) (Thread/holdsLock lifecycle-lock)
            (pos? (.getReadHoldCount (room-lock (:id room))))
            (.isWriteLockedByCurrentThread (room-lock (:id room))))
    (throw (ex-info "Native wait requires an external unlocked HOST thread" {:type error-type}))))

(defn await-family!
  "HOST join of the original native Run family. Seals admission, then waits
   for callback/preparation and child release, driving only native bookkeeping
   hooks. Never call while holding an engine drain or any Run/Room/owner lock."
  [room parent]
  (assert-unlocked-host-thread! room ::family-join-under-lock)
  (let [owner (locking lifecycle-lock (:native-owner (family-entry! room parent)))]
    (change-family! parent owner family/seal)
    (loop []
      (let [{:keys [done? claim signal]}
            (locking lifecycle-lock
              (let [entry (family-entry! room parent)
                    state (:family entry)
                    ready (some (fn [[token value]] (when (family/releasable? value) [token value])) (:leases state))]
                (cond
                  (family/quiescent? state) {:done? true}
                  ready
                  (let [[token value] ready]
                    (change-family! parent owner #(family/releasing % token))
                    {:claim [token value]})
                  :else {:signal (:family-signal entry)})))]
        (cond
          done? nil
          claim
          (let [[token value] claim
                error (try (when-let [release! (:on-release value)] (release! token)) nil
                           (catch Throwable t t))]
            (if error
              (do
                ;; Only idempotent native reference-release adapters are retried;
                ;; no provider, world, publication or money operation lives here.
                (change-family! parent owner
                                #(-> % (assoc-in [:leases token :phase] (:phase value))
                                     (assoc-in [:leases token :release-error] error)))
                (try (Thread/sleep 25) (catch InterruptedException _)))
              (change-family! parent owner #(family/released % token)))
            (recur))
          :else (do @signal (recur)))))))

(defn- admit-durable!
  "The durable admission of `run` (`start-unowned!`), inside its critical
   section: the store write of the new Run or, for a resumed Run's successor
   (`resume` `{:from predecessor :checkpoint id}`), the claim that admits it
   and moves the predecessor's checkpoint onto it in one transaction
   (`-admit-resumed-run!`). Returns `:committed`. A throw is the store's
   refusal (its typed writer refusals) or an unknown outcome
   (`::start-not-durable`, an unacknowledged claim)."
  [entry run resume]
  (when-let [room-store (:store entry)]
    (if resume
      (store/-admit-resumed-run! room-store (:store-room-id entry) run (:from resume) (:checkpoint resume))
      (when-not (store/-store-run! room-store (:store-room-id entry) run)
        (throw (ex-info "Run admission failed: start was not durable"
                        {:type ::start-not-durable
                         :run/id (:run/id run)
                         :run/room (:run/room run)})))))
  :committed)

(defn- publish-admitted!
  "Under the lifecycle lock: publish the admitted Run `run` (`entry`) into
   `active` and to subscribers, and record it in its parent's family."
  [room parent run entry]
  (swap! active assoc (:run/id run) entry)
  (notify! {:type :run/started :run run})
  (child-started! room parent (:run/id run)))

(defn- start-unowned!
  "Persist and publish one live Run before execution begins.

   `trigger` is the precise triggering message (or its UUID). `:parent` is
   optional explicit structural containment (the Run that spawned this Run),
   never inferred from causal message succession. `:caused-by` names terminal
   Runs this one continues, recorded with its admission. With `:resume`
   (`{:from predecessor :checkpoint id}`) the Run is a resumed Run's
   successor: it records `:run/resumes`, and its admission is the claim that
   moves the predecessor's checkpoint onto it (`admit-durable!`). Returns the
   public Run map."
  ([room actor trigger live-chat-ctx]
   (start! room actor trigger live-chat-ctx {}))
  ([room actor trigger live-chat-ctx {:keys [id kind parent caused-by now provenance native-controls resume]
                                      :or {kind :agent-turn}}]
   (when-let [unknown (seq (remove provenance-keys (keys provenance)))]
     (throw (ex-info "Run provenance may not override causal identity"
                     {:type ::invalid-provenance
                      :unknown (set unknown)
                      :allowed provenance-keys})))
   (let [now        (or now (java.util.Date.))
         trigger-id (if (map? trigger) (:id trigger) trigger)
         run        (store/validate-run!
                     (merge
                      (cond-> {:run/id         (or id (random-uuid))
                               :run/kind       kind
                               :run/room       (:id room)
                               :run/actor      actor
                               :run/trigger    trigger-id
                               :run/status     :running
                               :run/created-at now
                               :run/started-at now
                               :run/updated-at now}
                        parent (assoc :run/parent parent)
                        (seq caused-by) (assoc :run/caused-by (set caused-by))
                        resume (assoc :run/resumes (:from resume)))
                      provenance))
         entry      {:run run
                     :execution-context (:ctx room)
                     :room-incarnation (:incarnation room)
                     :native-owner (Object.)
                     :family (family/empty-family)
                     :family-signal (promise)
                     :chat-ctx live-chat-ctx
                     ;; Process-local: what stops the Run's work. A Run whose
                     ;; work is a task (`own!`) is stopped by cancelling the
                     ;; task (K1); the hooks remain only for interpreters whose
                     ;; workers are not tasks yet (the program supervisor).
                     ;; Never durable Run state.
                     :cancel-hooks (or (:cancel-hooks native-controls) {})
                     :own-child! (:own-child! native-controls)
                     :run-inbox (:run-inbox native-controls)
                     :settlement-observer (:settlement-observer native-controls)
                     :world-finish (:world-finish native-controls)
                     ;; recorded in the evidence plane of the Room's control
                     ;; room (`dvergr.room.evidence`), tagged with the Room
                     :store (evidence/store-of room)
                     :store-room-id (evidence/conversation-id room)}]
     (call-with-run-lock
      (:run/room run) (:run/id run)
      (fn []
        (when (and (:ctx room) (= :closed (admission room)))
          (throw (ex-info "Run admission is closed for Room teardown"
                          {:type ::room-admission-closed
                           :run/id (:run/id run)
                           :run/room (:id room)})))
        (begin-child-start! room parent (:run/id run) run)
        ;; Persistence is inside the same admission critical section as the
        ;; fence check: teardown can see either no Run or the fully admitted
        ;; Run, never a durable-but-unowned half-admission.
        (admit-durable! entry run resume)
        ;; Only a durably admitted Run owes its control room a later
        ;; parent-ended projection. Keep its identity without holding its store.
        (when-let [world-meta (and (:store entry) (:work-room-meta native-controls))]
          (swap! world-meta assoc :dvergr/recorded-run
                 {:id (:run/id run) :room-id (:id room) :incarnation (:incarnation room)}))
        (locking lifecycle-lock
          (publish-admitted! room parent run entry))))
     (replay-child-cancellation! room parent (:run/id run))
     run)))

(defn start!
  "Admit one native Run. Direct structural children acquire the same original
   family lease as programming/Job boundaries; closed parents fail before IO."
  ([room actor trigger live-chat-ctx] (start! room actor trigger live-chat-ctx {}))
  ([room actor trigger live-chat-ctx opts]
   (let [id (or (:id opts) (random-uuid)) parent (:parent opts)
         current? (and parent (current-admission? room parent)
                       (#{:reserved :preparing}
                        (get-in @active [parent :family :leases (:token *child-admission*) :phase])))]
     (if (or (nil? parent) current?)
       (if parent
         (start-unowned! room actor trigger live-chat-ctx (assoc opts :id id))
         (binding [*child-admission* nil]
           (start-unowned! room actor trigger live-chat-ctx (assoc opts :id id))))
       (call-with-child-admission!
        room parent id #(start-unowned! room actor trigger live-chat-ctx (assoc opts :id %)))))))

(defn record-cause!
  "Durably add `cause-run-id` to the causal inputs observed by a live Run.

   Structural ownership remains in `:run/parent`; this cardinality-many edge
   records that `run-id` actually crossed the completion boundary of another
   Run. Both Runs must have a store, and the cause must already be durable and
   terminal in that same Room store. Parallel
   observations serialize through the lifecycle lock, so additions cannot
   overwrite one another."
  [run-id cause-run-id]
  (when-not (and (uuid? run-id) (uuid? cause-run-id) (not= run-id cause-run-id))
    (throw (ex-info "Run causality requires two distinct Run UUIDs"
                    {:type ::invalid-cause
                     :run/id run-id
                     :cause-run/id cause-run-id})))
  (with-run-lock run-id
    (let [entry (or (get @active run-id)
                    (throw (ex-info "Causal consumer Run is not live"
                                    {:type ::run-not-active :run/id run-id})))
          room-store (:store entry)
          store-room-id (:store-room-id entry)]
      (when-not room-store
        (throw (ex-info "Durable Run causality requires a Room store"
                        {:type ::causal-store-required :run/id run-id})))
      (let [now (java.util.Date.)
            updated (-> (:run entry)
                        (update :run/caused-by (fnil conj #{}) cause-run-id)
                        (assoc :run/updated-at now))]
        (when room-store
          (when-not (store/-store-run! room-store store-room-id updated)
            (throw (ex-info "Run causality update was not durable"
                            {:type ::cause-not-durable
                             :run/id run-id
                             :cause-run/id cause-run-id}))))
        (locking lifecycle-lock (swap! active assoc-in [run-id :run] updated))
        updated))))

(defn- release-lease!
  "Under the lifecycle lock: release live Run `run-id`'s execution lease
   (`entry`) once its terminal or waiting row `run` is durable, and emit
   `:run/finished`. With `publish!`, `(publish! result)` runs between the two:
   when it throws, the lease is kept, so the durable terminal lease stays
   recoverable, and the error is rethrown."
  [run-id entry run publish! result]
  (swap! active dissoc run-id)
  (when publish!
    (try
      (publish! result)
      (catch Throwable t
        (swap! active assoc run-id entry)
        (throw t))))
  (notify! {:type :run/finished :run run}))

(defn finish!
  "End the live execution and persist its final/waiting projection. Idempotent
   after the live entry has gone. `:waiting` has no ended-at; terminal states do."
  ([run-id status] (finish! run-id status {}))
  ([run-id status {:keys [reason error now settlement-status settlement-reason settlement-error]}]
   (when-not (contains? finish-statuses status)
     (throw (ex-info "Invalid run finish status"
                     {:type ::invalid-finish-status :status status :run-id run-id})))
   (with-run-lock run-id
     (when-let [entry (get @active run-id)]
       (let [owner (:native-owner entry)]
         (change-family! run-id owner family/seal)
         (family-guard! (get @active run-id)))
       (let [now (or now (java.util.Date.))
             run (cond-> (assoc (:run entry)
                                :run/status status
                                :run/updated-at now)
                   (:store entry)
                   (assoc :run/family-return-ack (store/family-return-ack-id run-id))
                   (contains? store/terminal-run-statuses status)
                   (assoc :run/ended-at now)
                   reason (assoc :run/reason reason)
                   settlement-status (assoc :run/settlement-status settlement-status)
                   settlement-reason (assoc :run/settlement-reason settlement-reason)
                   settlement-error (assoc :run/settlement-error settlement-error)
                   error (assoc :run/error (or (ex-message error) (str error))))]
         (when-let [room-store (:store entry)]
           (when-not (store/-store-run! room-store (:store-room-id entry) run)
             ;; Keep the live entry: callers may retry and subscribers must not
             ;; observe a terminal projection that the Room store does not own.
             (throw (ex-info "Run finish was not durable"
                             {:type ::finish-not-durable
                              :run/id run-id
                              :run/status status}))))
         (locking lifecycle-lock
           (release-lease! run-id entry run nil nil))
         run)))))

(defn- retry-in-background!
  "Retry `attempt!` on the host executor (a Run's durable bookkeeping, O1a)
   with backoff (up to 5 s apart) while `pending?` holds, until it returns
   without throwing. Never gives up: what it retries would otherwise stay
   undone once the store recovers."
  [thread-name pending? attempt! log-data]
  (host-scope/settle!
   (fn []
     (.setName (Thread/currentThread) thread-name)
     (loop [delay-ms 25 attempt 1]
       (Thread/sleep (long delay-ms))
       (when (pending?)
         (let [outcome (try (attempt!) :done (catch Throwable t t))]
           (when (instance? Throwable outcome)
             (when (zero? (mod attempt 20))
               (log/error ::durable-write-still-refused "A durable Run write is still refused; retrying" (assoc log-data :attempts attempt
                                                                                                                :error (ex-message outcome))))
             (recur (min 5000 (* 2 delay-ms)) (inc attempt))))))))
  nil)

(defn- finish-durably-at! [run-id status opts]
  (try
    (finish! run-id status opts)
    (catch Throwable t
      (when (= ::invalid-finish-status (:type (ex-data t)))
        (throw t))
      (log/warn ::finish-retrying "Run finish refused; retrying off the caller's thread" {:run/id run-id :run/status status :error (ex-message t)})
      (retry-in-background! (str "dvergr-run-finish-" run-id)
                            #(contains? @active run-id)
                            #(do
                               (when-let [entry (get @active run-id)]
                                 (await-family! {:id (get-in entry [:run :run/room])
                                                 :ctx (:execution-context entry)} run-id))
                               (finish! run-id status opts))
                            {:run/id run-id :run/status status})
      nil)))

(defn finish-durably!
  "`finish!` for a caller that cannot wait for the store. When the terminal
   write is refused the Run stays live, as `finish!` leaves it, and the write
   is retried on a background thread until it is durable or the Run is no
   longer live; nothing is lost and Room teardown sees the Run until it is.
   Returns the finished Run, or nil while the write is retried."
  ([run-id status] (finish-durably! run-id status {}))
  ([run-id status opts]
   ;; One end for every attempt: a write that was stored although it reported
   ;; failure is then repeated exactly, which the store accepts (a terminal
   ;; Run's end is immutable).
   (let [opts (update opts :now #(or % (java.util.Date.)))]
     (finish-durably-at! run-id status opts))))

(defn retain-finished!
  "Durably write a final/waiting Run projection while retaining its live
   execution lease. Interpreters use this before publishing fork-local result
   state; `release-finished!` then removes the lease and emits `:run/finished`.

   This two-phase boundary prevents Room teardown from closing the execution
   context between durable terminal persistence and Deferred publication."
  ([run-id status] (retain-finished! run-id status {}))
  ([run-id status {:keys [reason error now settlement-status settlement-reason settlement-error job-result]}]
   (when (and job-result (not (and (map? job-result)
                                   (every? #{:run/job-scorecard :run/job-result-state} (keys job-result)))))
     (throw (ex-info "Invalid native Job result fields" {:type ::invalid-job-result})))
   (when-not (contains? finish-statuses status)
     (throw (ex-info "Invalid run finish status"
                     {:type ::invalid-finish-status :status status :run-id run-id})))
   (with-run-lock run-id
     (when-let [entry (get @active run-id)]
       (let [owner (:native-owner entry)]
         (change-family! run-id owner family/seal)
         (family-guard! (get @active run-id)))
       (when (and job-result (contains? finish-statuses (get-in entry [:run :run/status]))
                  (not= job-result (select-keys (:run entry) [:run/job-scorecard :run/job-result-state])))
         (throw (ex-info "Terminal Job result receipt cannot change" {:type ::invalid-job-result})))
       ;; Exactly one settlement path owns result publication. A graph callback
       ;; racing the normal Spin sees this retained terminal state and yields.
       (when-not (contains? finish-statuses (get-in entry [:run :run/status]))
         (let [now (or now (java.util.Date.))
               run (cond-> (assoc (:run entry)
                                  :run/status status
                                  :run/updated-at now)
                     (:store entry)
                     (assoc :run/family-return-ack (store/family-return-ack-id run-id))
                     (contains? store/terminal-run-statuses status)
                     (assoc :run/ended-at now)
                     reason (assoc :run/reason reason)
                     settlement-status (assoc :run/settlement-status settlement-status)
                     settlement-reason (assoc :run/settlement-reason settlement-reason)
                     settlement-error (assoc :run/settlement-error settlement-error)
                     error (assoc :run/error (or (ex-message error) (str error)))
                     job-result (merge job-result))]
           (when-let [room-store (:store entry)]
             (when-not (store/-store-run! room-store (:store-room-id entry) run)
               (throw (ex-info "Run finish was not durable"
                               {:type ::finish-not-durable
                                :run/id run-id
                                :run/status status}))))
           (locking lifecycle-lock (swap! active assoc-in [run-id :run] run))
           run))))))

(defn release-finished!
  "Release a Run whose terminal projection was written by `retain-finished!`.
   Emits the lifecycle finish event only as the execution lease disappears."
  [run-id]
  (with-run-lock run-id
    (when-let [entry (get @active run-id)]
      (family-guard! entry)
      (let [run (:run entry)]
        (when-not (contains? finish-statuses (:run/status run))
          (throw (ex-info "Cannot release a non-finished Run"
                          {:type ::run-not-finished
                           :run/id run-id
                           :run/status (:run/status run)})))
        (locking lifecycle-lock
          (release-lease! run-id entry run nil nil))
        run))))

(defn publish-finished!
  "Publish a retained result and release its live lease under one lifecycle
   fence. Room teardown cannot observe the lease disappear and close the
   execution context before `publish!` has written the fork-aware result."
  [run-id publish! result]
  (with-run-lock run-id
    (when-let [entry (get @active run-id)]
      (family-guard! entry)
      (let [run (:run entry)]
        (when-not (contains? finish-statuses (:run/status run))
          (throw (ex-info "Cannot publish a non-finished Run"
                          {:type ::run-not-finished
                           :run/id run-id
                           :run/status (:run/status run)})))
        (locking lifecycle-lock
          (release-lease! run-id entry run publish! result))
        run))))

(defn update-durable-settlement!
  "Update the settlement axis of an already-quiesced Run. This is the durable
   half of a later human/agent decision on a retained review world. Execution
   identity and status are preserved. An optional predicate receives the
   current Run under the same write lock. When it returns false, the Run
   is returned without writing."
  [room run-id status & [reason update?]]
  (when-not (keyword? status)
    (throw (ex-info "Run settlement status must be a keyword"
                    {:type ::invalid-settlement-status :status status})))
  ;; read and write under the Room's exclusive lock, as a search's record
  ;; does, so neither loses the other's write
  (with-room-exclusive (:id room)
    (when-let [room-store (evidence/store-of room)]
      (let [room-id (evidence/conversation-id room)
            existing (store/-load-run room-store room-id run-id)]
        (when-not existing
          (throw (ex-info "Run settlement owner is not durable in this Room"
                          {:type ::run-not-found
                           :run/id run-id
                           :run/room (:id room)})))
        (if (and update? (not (update? existing)))
          existing
          (let [updated (cond-> (assoc (dissoc existing :run/settlement-error)
                                       :run/settlement-status status
                                       :run/updated-at (java.util.Date.))
                          reason (assoc :run/settlement-reason reason))]
            (or (store/-store-run! room-store room-id updated)
                (throw (ex-info "Run settlement update was not durable"
                                {:type ::settlement-not-durable
                                 :run/id run-id
                                 :run/settlement-status status})))))))))

(defn acknowledge-job-cleanup!
  "Record one configured native Job cleanup boundary while its original
   execution lease protects this exact Room. Retry confirms a committed ACK
   and synchronizes the live projection without replaying cleanup."
  [room run-id stage]
  (let [attribute (get store/job-cleanup-attributes stage)
        ack (store/job-cleanup-ack-id run-id stage)
        attributes {attribute ack :run/family-return-ack (store/family-return-ack-id run-id)}
        confirmed? (fn [value] (= attributes (select-keys value (keys attributes))))]
    (with-run-lock run-id
      (let [entry (get @active run-id)]
        (when-not (and entry (= (:id room) (get-in entry [:run :run/room]))
                       (identical? (:ctx room) (:execution-context entry))
                       (identical? (evidence/store-of room) (:store entry)))
          (throw (ex-info "Job cleanup acknowledgement has no original live owner"
                          {:type ::cleanup-owner-unavailable :run/id run-id})))
        (change-family! run-id (:native-owner entry) family/seal)
        (family-guard! (get @active run-id))
        (let [st (:store entry) conversation (:store-room-id entry)
              durable (store/-load-run st conversation run-id)]
          (when-not durable
            (throw (ex-info "Job cleanup owner is not durable" {:type ::run-not-found :run/id run-id})))
          (when-not (confirmed? durable)
            (when-not (store/-store-run! st conversation (merge durable attributes {:run/updated-at (java.util.Date.)}))
              (throw (ex-info "Job cleanup acknowledgement was not durable"
                              {:type ::cleanup-ack-unconfirmed :run/id run-id :stage stage}))))
          (let [confirmed (store/-load-run st conversation run-id)]
            (when-not (confirmed? confirmed)
              (throw (ex-info "Job cleanup acknowledgement was not confirmed"
                              {:type ::cleanup-ack-unconfirmed :run/id run-id :stage stage})))
            (locking lifecycle-lock
              ;; Cancellation can update the live lifecycle without taking
              ;; this Run's persistence lock. Repair only the confirmed ACK
              ;; fields; never replace a concurrent :cancelling projection.
              (swap! active update-in [run-id :run]
                     merge (select-keys confirmed store/native-run-ack-attributes)))
            ack))))))

(def ^:private search-intent
  "What a search decided for a member, written once and never changed by a
   later record of the same search (only its outcome, status and error are)."
  [:search/policy :search/members :search/manifest :search/weight :search/decision])

(defn record-search!
  "Record on durable Run `run-id` in `room` the search it is a member of
   (`dvergr.agent.search`): `search` is portable data, kept as EDN. A Run is
   a member of one search: a record of another search is refused. A record of
   the same search keeps the intent already recorded (`search-intent`) and
   updates the outcome. Read and written under the Room's exclusive lock, as
   settlement updates are, so neither loses the other's write.
   Allowed on a terminal Run: it changes neither its lifecycle nor identity."
  [room run-id search]
  (when-let [room-store (evidence/store-of room)]
    (with-room-exclusive (:id room)
      (let [room-id (evidence/conversation-id room)
            existing (store/-load-run room-store room-id run-id)]
        (when-not existing
          (throw (ex-info "A search member is not a durable Run in this Room"
                          {:type ::run-not-found :run/id run-id :run/room (:id room)})))
        (let [prior (some-> (:run/search existing) edn/read-string)]
          (when (and prior (not= (:search/id prior) (:search/id search)))
            (throw (ex-info "This Run is a member of another search"
                            {:type ::claimed-by-another-search :run/id run-id
                             :search/id (:search/id search) :claimed-by (:search/id prior)})))
          (or (store/-store-run! room-store room-id
                                 (assoc existing
                                        :run/search (pr-str (merge search (select-keys prior search-intent)))
                                        :run/updated-at (java.util.Date.)))
              (throw (ex-info "A search record was not durable"
                              {:type ::search-not-durable :run/id run-id}))))))))

(defonce ^:private search-reservations
  ;; run id -> the search that reserved it in this process: made before a
  ;; claim's durable writes, so a claim a failed write left partial is still
  ;; this search's to resume (settling a member needs its live world, which
  ;; is this process's too). A claim whose writes all landed drops its
  ;; reservations: each member's record refuses another search from then on
  (atom {}))

(defn- store-claim!
  "The durable write of one member's claim (`claim-search!`)."
  [room-store room-id existing search]
  (or (store/-store-run! room-store room-id
                         (assoc existing :run/search (pr-str search)
                                :run/updated-at (java.util.Date.)))
      (throw (ex-info "A search claim was not durable"
                      {:type ::search-not-durable :run/id (:run/id existing)}))))

(defn claim-search!
  "Claim the Runs of `records` ({run-id search-record}) in `room` for one
   search, all or none: under the Room's exclusive lock, refuse when any is
   a member or reservation of another search, reserve them all in this
   process, then record each not yet claimed by this one. A claim a failed
   write left part way is resumed by claiming again, and no other search
   can take its members meanwhile."
  [room records]
  (when-let [room-store (evidence/store-of room)]
    (with-room-exclusive (:id room)
      (let [room-id (evidence/conversation-id room)
            loaded (into {} (map (fn [[run-id _]] [run-id (store/-load-run room-store room-id run-id)])) records)]
        (doseq [[run-id search] records
                :let [reserved (get @search-reservations run-id)]]
          (when (and reserved (not= reserved (:search/id search)))
            (throw (ex-info "This Run is reserved by another search"
                            {:type ::claimed-by-another-search :run/id run-id
                             :search/id (:search/id search) :claimed-by reserved}))))
        (doseq [[run-id search] records
                :let [existing (get loaded run-id)
                      prior (some-> (:run/search existing) edn/read-string)]]
          (when-not existing
            (throw (ex-info "A search member is not a durable Run in this Room"
                            {:type ::run-not-found :run/id run-id :run/room (:id room)})))
          (when (and prior (not= (:search/id prior) (:search/id search)))
            (throw (ex-info "This Run is a member of another search"
                            {:type ::claimed-by-another-search :run/id run-id
                             :search/id (:search/id search) :claimed-by (:search/id prior)}))))
        (swap! search-reservations into (map (fn [[run-id search]] [run-id (:search/id search)])) records)
        (doseq [[run-id search] records
                :let [existing (get loaded run-id)]
                :when (nil? (:run/search existing))]
          (store-claim! room-store room-id existing search))
        (swap! search-reservations #(apply dissoc % (keys records)))))))

(defn search-record
  "The search record of durable `run` (`record-search!`), as data, or nil."
  [run]
  (some-> (:run/search run) edn/read-string))

(defn live?
  "Whether Run `run-id` is live in this process: admitted here and its
   execution lease not released."
  [run-id]
  (contains? @active run-id))

(defn effect-owner
  "Host only. Capture a live Run's identity and a guard for later dispatch.
   A new Run under the same UUID or a reopened Room cannot reuse this grant."
  [room id]
  (let [entry (family-entry! room id)
        owner (:native-owner entry)
        check! (fn []
                 (let [current (get @active id)]
                   (when-not (and owner (identical? owner (:native-owner current))
                                  (= (:incarnation room) (:room-incarnation current))
                                  (identical? (evidence/store-of room) (:store current))
                                  (= :open (admission room))
                                  (= :running (get-in current [:run :run/status]))
                                  (not (cancel-requested-entry? current)))
                     (throw (ex-info "Room effect owner is no longer admitted"
                                     {:type ::effect-owner-closed :run/id id})))))]
    (check!)
    {:actor (get-in entry [:run :run/actor]) :check! check!}))

(defn run-inbox
  "Host only. Resolve one hop under the current Run's original family
   owner. A caller cannot supply the source identity through a message."
  [room sender target]
  (let [source (family-entry! room sender)
        parent? (= :parent target)
        id (if parent? (get-in source [:run :run/parent]) target)
        dest (get @active id)]
    (when-not (and (:run-inbox source) (:run-inbox dest)
                   (or parent? (= sender (get-in dest [:run :run/parent])))
                   (every? #(and (not (:joined? %)) (not (:ending? %))) [source dest]))
      (throw (ex-info "Need a live parent or direct helper with an inbox" {:type ::unavailable-recipient})))
    (effect-owner room sender)
    (effect-owner room id)
    [id (:run-inbox source) (:run-inbox dest)]))

(defn sci-inbox
  "Resolve only the calling SCI Run's own live inbox."
  [room id]
  (effect-owner room id)
  (let [box (:run-inbox (family-entry! room id))]
    (when-not (and box (= :sci (:kind @box)))
      (throw (ex-info "Expected an SCI Run" {:type ::no-sci-inbox})))
    box))

(defn parent-inbox
  "For a host wakeup after a child ends. No message or authority is transferred."
  [room parent]
  (when-let [entry (get @active parent)]
    (when (identical? (:ctx room) (:execution-context entry))
      (:run-inbox entry))))

(defn cancel-requested?
  "True when targeted cancellation has been requested for this live Run. The
  private token disappears with the live entry; durable cancellation is the
  executor's later `:cancelled` acknowledgement."
  [run-id]
  (boolean (some-> (get @active run-id) cancel-requested-entry?)))

(defn cancel-requested-nanos
  "When cancellation of this live Run was first requested (`System/nanoTime`),
   or nil. Process-local, like the cancellation token."
  [run-id]
  (:cancel-requested-nanos (get @active run-id)))

(defn- mark-cancel-requested!
  "Under the lifecycle lock: record a cancellation request on live Run
   `run-id` (of `expected-room`, when given): `:cancelling`, and when it was
   first asked. `{:accepted? true :entry e}` when this request is the first;
   `{:accepted? false :entry e}` when one was made before or the Run's outcome
   is already durable (a two-phase finisher retains its lease only to publish
   fork-local state: teardown waits for that lease, it does not turn the
   outcome back into `:cancelling` or interrupt its publication); nil when no
   such Run is live."
  [run-id expected-room]
  (when-let [entry (get @active run-id)]
    (when (or (nil? expected-room)
              (= expected-room (get-in entry [:run :run/room])))
      (if (or (cancel-requested-entry? entry)
              (contains? finish-statuses (get-in entry [:run :run/status])))
        {:accepted? false :entry entry}
        (let [entry' (-> entry
                         (assoc-in [:run :run/status] :cancelling)
                         (assoc :cancel-requested-nanos (System/nanoTime)))]
          (swap! active assoc run-id (assoc entry' :cancel-hooks {}))
          (notify! {:type :run/cancel-requested :run (public-entry entry')})
          {:accepted? true :entry entry'})))))

(defn- request-cancel!
  "R7: record the request on the live Run (`:cancelling`, first time) and stop
   its work: cancel its task (`own!`), or call the hooks of an interpreter
   whose work is not a task. The Run ends once the work has joined (R9)."
  [run-id expected-room]
  (let [[entry state]
        (locking lifecycle-lock
          (when-let [entry (:entry (mark-cancel-requested! run-id expected-room))]
            ;; A synchronous cancellation subscriber can finish the Run.
            ;; Its request belongs only to the execution that received it.
            [entry (when (identical? (:native-owner entry) (get-in @active [run-id :native-owner]))
                     (apply-family-change! run-id (:native-owner entry) family/cancel))]))]
    (forward-family-cancellation! (get-in entry [:run :run/room]) state)
    ;; Never call into the engine or interpreter code under lifecycle-lock: a
    ;; hook may settle the Run, which takes the same lock. A repeated request
    ;; cancels the task again (idempotent). The first request claims the
    ;; registered hooks. Later registrations observe the sticky request.
    (when-not (contains? finish-statuses (get-in entry [:run :run/status]))
      (when-let [h (:task entry)]
        (try (spindel/cancel-task! h)
             (catch Throwable t
               (log/debug ::cancel-task-refused {:run-id run-id :error (ex-message t)}))))
      (doseq [hook (vals (:cancel-hooks entry))]
        (try
          (hook)
          (catch Throwable t
            (log/warn ::cancel-hook-failed "Run cancellation hook failed" {:run-id run-id :error (.getMessage t)})))))
    (boolean entry)))

;; ---------------------------------------------------------------------------
;; Runs owned by a task (R6, R7, R9)
;;
;; A Run's work is a task (`own!`). Cancelling the Run cancels the task
;; (K1); the Run ends when two things are known: the task has joined (K3: it
;; and everything it ran have stopped) and the Run's outcome (`settle!`: the
;; work's own end, or the reply obligation's). Whichever comes second writes
;; the end, from the host (R9), never from a finalizer in the body. A task
;; that joined without an outcome was stopped: the Run is `:cancelled`.

(defn- joined-end
  "The end of a Run whose task joined without an outcome."
  [entry]
  (if (cancel-requested-entry? entry)
    [:cancelled {:reason :cancel-requested}]
    [:cancelled {:reason :abandoned}]))

(defn- claim-end!
  "Under the lifecycle lock: when Run `run-id`'s task has joined and its end is
   known, claim writing it (once) and return `[status opts]`."
  [run-id]
  (locking lifecycle-lock
    (let [entry (get @active run-id)]
      (when (and entry (:joined? entry) (not (:ending? entry))
                 ;; a reply carrying the Run's obligation is on its way: the
                 ;; obligation's settlement is the outcome (R3)
                 (or (:outcome entry) (not (:awaiting-reply? entry))))
        (swap! active assoc-in [run-id :ending?] true)
        (or (:outcome entry) (joined-end entry))))))

(defn- end-if-ready! [run-id]
  (when-let [[status opts] (claim-end! run-id)]
    ;; Only the winning finisher runs host cleanup, after physical join.
    ;; Retrying a refused durable write must not repeat the cleanup.
    (let [cleanup-error (when-let [close! (:before-finish (get @active run-id))]
                          (try (close!) nil (catch Throwable t t)))]
      (if cleanup-error
        (finish-durably! run-id :failed {:reason :cleanup-error :error cleanup-error})
        (finish-durably! run-id status opts)))))

(defn- joined!
  "Under the lifecycle lock: live Run `run-id`'s task `h` has joined. Records
   the join (`:joined-task`) on both paths; on the default path (not
   `custom?`, no `:on-joined` owner) also `:joined?`, which lets the Run's end
   be claimed (`claim-end!`); on the custom path the owner's own finisher is
   the only one. Returns whether the Run is live."
  [run-id h custom?]
  (when (get @active run-id)
    (swap! active update run-id #(cond-> (assoc % :joined-task h) (not custom?) (assoc :joined? true)))
    true))

(defn own!
  "The work of live Run `run-id` is task `h` (a task handle), started for
   it. Cancelling the Run cancels `h` (R7); a request made before is applied
   at once (sticky). The Run ends once `h` has joined and its outcome is
   known (`settle!`, R9). An optional `:before-finish` host function runs
   once before the default finisher persists the outcome, including on
   cancellation. With `:on-joined`, the caller's owner ends the Run
   itself instead: `(on-joined)` runs on the host once `h` has joined (a Job's
   cleanup stages). Call it before the work can end. Returns true when the Run
   is live."
  ([run-id h] (own! run-id h nil))
  ([run-id h {:keys [on-joined before-finish]}]
   (when (and before-finish on-joined)
     (throw (ex-info "A custom Run owner must handle its own cleanup" {})))
   (let [entry (locking lifecycle-lock
                 (when-let [entry (get @active run-id)]
                   (when (:task entry)
                     (throw (ex-info "A Run is owned by one task" {:type ::already-owned :run/id run-id})))
                   (swap! active assoc run-id (cond-> (assoc entry :task h)
                                                before-finish (assoc :before-finish before-finish)))
                   entry))]
     (when entry
       (when (cancel-requested-entry? entry)
         (try (spindel/cancel-task! h) (catch Throwable _ nil)))
       (spindel/on-joined h (fn []
                              (let [live? (locking lifecycle-lock (joined! run-id h (some? on-joined)))]
                                (cond
                                  on-joined (host-scope/settle! on-joined)
                                  live? (host-scope/settle! #(end-if-ready! run-id)))))))
     (some? entry))))

(defn- settle-decision!
  "Under the lifecycle lock: record `[status opts]` as live Run `run-id`'s
   outcome unless it has one; the first holds. `{:accepted? :task?}` (whether
   this outcome was recorded, whether a task owns the Run), or nil when the Run
   is not live."
  [run-id status opts]
  (when-let [entry (get @active run-id)]
    (let [accepted? (nil? (:outcome entry))]
      (when accepted?
        (swap! active assoc-in [run-id :outcome] [status opts]))
      {:accepted? accepted? :task? (boolean (:task entry))})))

(defn settle!
  "Record how live Run `run-id` ended: `status` (`:completed`, `:failed`,
   `:cancelled`, `:waiting`) with `opts` as for `finish!`. The first outcome
   holds. A Run owned by a task (`own!`) ends once the task has joined; one
   without a task ends now (`finish-durably!`). Safe from a body: it never
   blocks on a joined Run's end."
  ([run-id status] (settle! run-id status {}))
  ([run-id status opts]
   (when-not (contains? finish-statuses status)
     (throw (ex-info "Invalid run finish status"
                     {:type ::invalid-finish-status :status status :run-id run-id})))
   (let [opts (update opts :now #(or % (java.util.Date.)))
         task? (:task? (locking lifecycle-lock (settle-decision! run-id status opts)))]
     (cond
       (nil? task?) nil
       task? (when (:joined? (get @active run-id))
               (host-scope/settle! #(end-if-ready! run-id)))
       :else (finish-durably! run-id status opts)))
   nil))

(defn awaiting-reply!
  "The work of live Run `run-id` handed a reply carrying its obligation to the
   participant: its outcome is that obligation's settlement (`settle!` from
   its callbacks), also when the work's task has already joined."
  [run-id]
  (locking lifecycle-lock
    (when (get @active run-id)
      (swap! active assoc-in [run-id :awaiting-reply?] true)))
  nil)

(defn task
  "The task owning live Run `run-id` (`own!`), or nil."
  [run-id]
  (:task (get @active run-id)))

(defn observe-settlement
  "HOST read-only facts for this exact live Room incarnation. Missing native
   owner is unknown, not a durable acknowledgement of any family obligation."
  [room run-id]
  (let [entry (locking lifecycle-lock
                (let [value (get @active run-id)]
                  (when (and (= (:id room) (get-in value [:run :run/room]))
                             (identical? (:ctx room) (:execution-context value))) value)))
        facts (if-let [observe (:settlement-observer entry)] (observe)
                      {:reservation-reconciliation :unknown :usage-consumption :not-established})]
    (assoc facts :family
           (if-not (and entry (family/valid? (:family entry))) {:admission :unknown :return :unknown}
                   {:admission (if (get-in entry [:family :sealed?]) :sealed :open)
                    :return (if (family/quiescent? (:family entry)) :acknowledged :pending)
                    :leases (mapv (fn [[token value]]
                                    (assoc (select-keys value [:phase :child-id :callback-exited? :child-returned?
                                                               :preparation-safe? :publication-acknowledged? :cancelled?])
                                           :token token :kind :child-admission
                                           :revision (:recovery-revision value)
                                           :recovery-running? (boolean (:recovery-running? value))
                                           :error-type (:type (ex-data (or (:admission-error value) (:release-error value))))
                                           :error-class (some-> (or (:admission-error value) (:release-error value)) class .getName)))
                                  (get-in entry [:family :leases]))}))))

(defn- reconcile-child-admission! [room parent expected]
  (let [token (:token expected)
        owner (locking lifecycle-lock (:native-owner (family-entry! room parent)))
        claimed (change-family!
                 parent owner
                 (fn [state]
                   (let [value (family/lease state token)]
                     (when-not (and (uuid? (:revision expected))
                                    (= (:revision expected) (:recovery-revision value))
                                    (= (:phase expected) (:phase value))
                                    (#{:preparing :starting} (:phase value))
                                    (:callback-exited? value) (not (:recovery-running? value)))
                       (throw (ex-info "Child admission recovery changed" {:type ::stale-child-recovery})))
                     (assoc-in state [:leases token :recovery-running?] true))))
        value (family/lease claimed token)]
    (try
      (when (= :starting (:phase value))
        ;; Persistence and disposal are outside all native lifecycle locks. The
        ;; original callback has returned; an executing child is never disposed.
        (when (get @active (:child-id value))
          (throw (ex-info "Child admission already has an executing owner" {:type ::child-already-admitted})))
        (let [fence (:start-fence value) st (evidence/store-of room) cid (evidence/conversation-id room)]
          (when-not (and st fence (store/-store-run! st cid fence)
                         (= fence (store/-load-run st cid (:child-id value))))
            (throw (ex-info "Failed admission fence is not acknowledged" {:type ::admission-fence-unconfirmed})))
          (change-family! parent owner #(family/admission-fenced % token (:child-id value)))))
      (when-not (:preparation-safe? value)
        (if-let [cleanup! (:preparation-cleanup! value)]
          (cleanup!)
          (throw (ex-info "Original preparation cleanup is unavailable" {:type ::preparation-owner-unavailable}))))
      (when-let [fence (:start-fence value)]
        (when (:run/world fence)
          (let [final (assoc fence :run/settlement-status :discarded :run/settlement-reason :admission-failed)
                st (evidence/store-of room) cid (evidence/conversation-id room)]
            (when-not (and (store/-store-run! st cid final)
                           (= final (store/-load-run st cid (:child-id value))))
              (throw (ex-info "Disposed admission projection is not acknowledged" {:type ::admission-disposal-unconfirmed}))))))
      (change-family! parent owner
                      #(-> (family/preparation-cleaned % token)
                           (update-in [:leases token] dissoc :recovery-running? :recovery-revision)))
      nil
      (catch Throwable error
        (change-family! parent owner
                        #(-> % (assoc-in [:leases token :recovery-running?] false)
                             (assoc-in [:leases token :recovery-revision] (random-uuid))
                             (assoc-in [:leases token :admission-error] error)))
        (throw error)))))

(defn reconcile-settlement!
  "HOST-only advance of an original native owner's supported held obligation.
   Expected launch/phase tokens are coordination facts, never permission. No
   new inference, grant, worker code or replacement Room may be supplied."
  [room run-id expected]
  (when (or (spindel/in-run?) (.get held-run) (Thread/holdsLock lifecycle-lock))
    (throw (ex-info "Native settlement recovery requires an unlocked HOST worker" {:type ::engine-thread})))
  (if (= :child-admission (:kind expected))
    (reconcile-child-admission! room run-id expected)
    ;; a Run's own work is a task: nothing of it is held for recovery
    (throw (ex-info "Original native owner has no supported recovery adapter" {:type ::recovery-unavailable}))))

(defn with-owned-child!
  "Admit under the original live native Run family. Program supervisors attach
   their existing preparation/cleanup hooks; Jobs use the same canonical lease."
  [room run-id admit-child!]
  (let [owner (locking lifecycle-lock (:own-child! (family-entry! room run-id)))]
    (if owner (owner admit-child!)
        (with-family-admission! room run-id admit-child!))))

(defn register-cancel-hook!
  "Register process-local `f` for targeted cancellation of a live Run whose
   host adapter needs a wakeup. Use `own!` for the Run's task. Returns an
   exact zero-argument withdrawal, or nil if the Run has ended. Reusing a
   key replaces its previous registration. The withdrawal returns true if it
   removed the hook before cancellation claimed it, false otherwise. A
   request already made invokes `f` before registration returns."
  [run-id key f]
  (let [hook (fn [] (f))
        entry
        (locking lifecycle-lock
          (when-let [entry (get @active run-id)]
            (when-not (contains? finish-statuses (get-in entry [:run :run/status]))
              (when-not (cancel-requested-entry? entry)
                (swap! active assoc-in [run-id :cancel-hooks key] hook))
              entry)))]
    (when entry
      (when (cancel-requested-entry? entry) (hook))
      (fn []
        (locking lifecycle-lock
          (if (identical? hook (get-in @active [run-id :cancel-hooks key]))
            (do (swap! active update-in [run-id :cancel-hooks] dissoc key) true)
            false))))))

(defn cancel-run!
  "Request cooperative cancellation of exactly one live Run. Returns true when
   found/signalled, false for an unknown or already-finished Run. Durable status
  becomes `:cancelled` only when the executor acknowledges via `finish!`."
  [run-id]
  (request-cancel! run-id nil))

(defn join-world-finish!
  "Request cancellation of the Run that owns work world `world-id` and
   join its physical use of that world. The witness is delivered before
   settlement, so the Run can settle its own world."
  [run-id world-id timeout-ms]
  (let [{:keys [run world-finish]} (get @active run-id)]
    (if (and (= world-id (:run/world run)) world-finish (not (realized? world-finish)))
      (do (cancel-run! run-id)
          (deref world-finish timeout-ms false))
      true)))

(defn cancel-room-run!
  "Request cancellation only when `run-id` is live in `room-id`. This is the
   capability-scoped boundary for room SCI; UUID knowledge alone grants no
   cross-Room control. Trusted host/admin code may use `cancel-run!`."
  [room-id run-id]
  (request-cancel! run-id room-id))

(defn cancel-room-runs!
  "Request cancellation of every live Run in `room-id`; return the count."
  [room-id]
  (let [ids (mapv :run/id (active-runs room-id))]
    (doseq [run-id ids] (cancel-room-run! room-id run-id))
    (count ids)))

(defn register-live!
  "Compatibility registration for callers that only have the old
   `[room-id actor ChatContext]` tuple. New execution paths should call `start!`
   with the real Room and trigger message so the Run is durable and causal."
  [room-id actor live-chat-ctx]
  (:run/id (start! {:id room-id :store nil :meta (atom {})}
                   actor (random-uuid) live-chat-ctx)))

(defn unregister-live!
  "Compatibility live unregister. The run-id arity is targeted; the two-arity
   form removes every matching old-style room/actor registration."
  ([run-id]
   (when-let [entry (get @active run-id)]
     (finish! run-id
              (if (or (cancel-requested? run-id)
                      (when-let [chat (:chat-ctx entry)]
                        (= :cancelled ((load/resolve! 'dvergr.chat.context/get-status) chat))))
                :cancelled
                :completed))))
  ([room-id actor]
   (doseq [run-id (->> (vals @active)
                       (filter #(and (= room-id (get-in % [:run :run/room]))
                                     (= actor (get-in % [:run :run/actor]))))
                       (map #(get-in % [:run :run/id]))
                       vec)]
     (unregister-live! run-id))))

(def orphaned-reason
  "The `:run/reason` of a Run that was still running when its process stopped."
  :orphaned)

(defn reconcile-orphaned-runs!
  "Fail every Run `room`'s store records as `:running` that no live execution
   in this process owns: its process stopped while it ran, so nothing will
   finish it, and it would read as running forever. Its world did not
   survive the stop either (forks do not survive a restart), so a Run whose
   world was still open records it discarded (`:run/settlement-status
   :discarded`, reason `:orphaned`), also a Run of a fork of the room, which
   is recorded here. `:waiting` Runs are left alone; waiting is a state a Run
   may rest in. Call when a durable Room is opened, before it admits work.
   Returns the Runs it failed."
  [room]
  (if-let [room-store (evidence/store-of room)]
    (let [key (evidence/conversation-id room)]
      (locking lifecycle-lock
        (let [now (java.util.Date.)]
          (->> (store/-list-runs room-store key {:status :running :limit 100000})
               (remove #(contains? @active (:run/id %)))
               (map (fn [r]
                      (let [failed (cond-> (assoc r
                                                  :run/status :failed
                                                  :run/updated-at now
                                                  :run/ended-at now
                                                  :run/reason orphaned-reason
                                                  :run/error "The process stopped while this Run was running")
                                     (= :open (:run/settlement-status r))
                                     (assoc :run/settlement-status :discarded
                                            :run/settlement-reason orphaned-reason))]
                        (when-not (store/-store-run! room-store key failed)
                          (throw (ex-info "Orphaned Run update was not acknowledged"
                                          {:type ::orphan-write-failed :run/id (:run/id r)})))
                        failed)))
               vec))))
    []))

(defn run
  "Load one durable Run of `room`'s view (`dvergr.room.evidence/in-view?`)
   from the evidence store of its control room."
  [room run-id]
  (when-let [room-store (evidence/store-of room)]
    (let [r (store/-load-run room-store (evidence/conversation-id room) run-id)]
      (when (and r (evidence/in-view? room r)) r))))

(defn on-behalf-of
  "Whose rights Run `run-id` of `room` may use, and which of them:
   `{:run row :access access}`. `row` is the Run at the top of the chain of
   hires, and `access` what was handed down it, `{mount-path :read|:fork}`
   (`hire!` `:access`); `:all` for a Run that nobody hired. Nil unless every
   Run of the chain is live. What a hired Run says about itself, its actor
   and its sender, was chosen by its hirer and so gives no right. A host
   decides by this in its mounts' `:admit`."
  [room run-id]
  (loop [id run-id seen #{} access :all]
    (let [{:run/keys [status parent] handed :run/access :as row} (when (and (uuid? id) (not (seen id))) (run room id))]
      (when (= :running status)
        (if-not parent
          {:run row :access access}
          (let [handed (if handed (edn/read-string handed) {})]
            (recur parent (conj seen id)
                   (if (= :all access)
                     handed
                     (into {} (for [[path mode] access :when (handed path)]
                                [path (if (= :fork mode (handed path)) :fork :read)]))))))))))

(defn runs
  "List the durable Runs of `room`'s view from the evidence store of its
   control room: a control room's view holds every Run recorded there (its
   forks' are tagged by `:run/room`), a fork's those hired in it or in forks
   below it (`dvergr.room.evidence/in-view?`).

   Options: :limit, :status, :actor, and :root-run-id. The structural root
   restricts the query to that Run and descendants before applying the limit.
   :parent-run-id instead pages direct children using :offset and :limit."
  ([room] (runs room {}))
  ([room opts]
   (if-let [room-store (evidence/store-of room)]
     (let [cid (evidence/conversation-id room)]
       (if (= (:id (evidence/control-room room)) (:id room))
         (store/-list-runs room-store cid opts)
         ;; a fork's view: the plane's Runs filtered, then paged
         (let [{:keys [limit offset parent-run-id]} opts
               all (store/-list-runs room-store cid
                                     (-> (dissoc opts :offset)
                                         (assoc :limit (if parent-run-id 1000 100000))))]
           (->> all
                (filter #(evidence/in-view? room %))
                (drop (or offset 0))
                (take (or limit 100))
                vec))))
     [])))
