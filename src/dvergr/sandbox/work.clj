(ns dvergr.sandbox.work
  "Room-owned admission for SCI spindel.work. Dvergr authenticates the
   room incarnation, bounds ingress and orders shutdown with submissions.
   A fork-local task in the room feeds one Spindel processor, which owns
   dispatch, replacement, task validation, cancellation and physical joins."
  (:require [org.replikativ.spindel.core :as spindel]
            [org.replikativ.spindel.work :as work]
            [dvergr.room.registry :as room-registry]
            [dvergr.runtime.ctx :as runtime-ctx]
            [dvergr.substrate.load :as load]))

(def default-ceiling
  {:controllers 16
   :concurrency 8
   :capacity 1024
   :ingress-capacity 1024
   :event-taps 8})

(deftype Native [task ingress state])

(deftype Controller [native room-id lifecycle-key generation owner-context])

(defonce ^:private lifecycle-lock (Object.))
(defonce ^:private rooms* (atom {}))

(defn- positive-limit! [ceiling k]
  (let [value (get ceiling k)]
    (when-not (and (integer? value) (pos? value))
      (throw (ex-info "SCI work-admission ceiling must be a positive integer"
                      {:type ::invalid-ceiling :limit k :value value})))
    value))

(defn normalize-ceiling
  "Validate an optional attenuation of the host's SCI work-admission limits."
  [ceiling]
  (let [unknown (seq (remove (set (keys default-ceiling)) (keys ceiling)))
        effective (merge default-ceiling ceiling)]
    (when unknown
      (throw (ex-info "Unknown SCI work-admission ceiling keys"
                      {:type ::invalid-ceiling :unknown-keys (vec unknown)})))
    (doseq [k (keys default-ceiling)]
      (positive-limit! effective k)
      (when (> (get effective k) (get default-ceiling k))
        (throw (ex-info "SCI work-admission ceiling cannot exceed the host maximum"
                        {:type ::invalid-ceiling
                         :limit k
                         :requested (get effective k)
                         :maximum (get default-ceiling k)}))))
    effective))

(defn- native-controller [controller]
  (if (instance? Controller controller)
    (.-native ^Controller controller)
    (throw (ex-info "Expected a spindel.work controller"
                    {:type ::invalid-controller}))))

(defn- ensure-room! [room-id]
  (when-not room-id
    (throw (ex-info "Structured work admission requires a room-scoped SCI session"
                    {:type ::room-required}))))

(defn- lifecycle-key
  "Room admission is keyed by room id, as the host room registry is."
  [_ctx room-id]
  room-id)

(defn work-task?
  "False for plain values, true for tasks owned by the current item body.
   Other handles fail the item before they are demanded."
  [x]
  (when (spindel/handle? x)
    (when-not (spindel/owned-task? x)
      (throw (ex-info "Work must return a task owned by the item"
                      {:type ::unowned-work-task})))
    true))

(defn- processor-options [strategy {:keys [capacity concurrency]}]
  (case strategy
    :latest {:policy :latest :max-outstanding 2}
    :busy {:max-outstanding 1}
    ;; SCI capacity excludes active jobs. Spindel bounds both together.
    (:serial :parallel) {:concurrency concurrency :max-outstanding (+ capacity concurrency)}))

(defn- notify-joined! [ingress]
  ;; World release can retire both the mailbox and its reader before join.
  (try
    (spindel/post! ingress [::joined])
    (catch clojure.lang.ExceptionInfo e
      (when-not (= ::spindel/released (:type (ex-data e)))
        (throw e)))))

(defn- forward! [state processor value]
  ;; Transfer a single reservation from ingress to the processor atomically
  ;; with respect to submitters and readers of the SCI counters.
  (locking state
    (let [result (work/offer! processor value)]
      (swap! state #(cond-> (update % :queued dec)
                      (not= :accepted result) (update :dropped inc))))))

(defn- terminal! [state]
  (locking state
    (swap! state assoc :phase :terminal :queued 0))
  nil)

(defn- control-task [ingress state options work-fn]
  (spindel/task
   (let [processor (work/start! options work-fn)]
     (swap! state assoc :processor processor)
     (spindel/on-joined (work/completion processor) #(notify-joined! ingress))
     ;; Keep reading after close so teardown can escalate a drain to cancel.
     (loop []
       (let [[op value] (spindel/take! ingress)]
         (case op
           :submit (forward! state processor value)
           :close (work/close! processor)
           :cancel (work/cancel! processor)
           ::joined (terminal! state))
         (when-not (= ::joined op) (recur)))))))

(defn- start-native! [room strategy {:keys [capacity ingress-capacity] :as opts} work-fn]
  (let [state (atom {:strategy strategy :capacity capacity :ingress-capacity ingress-capacity
                     :queued 0 :dropped 0 :phase :open})
        ;; Reserve one slot each for close, cancel and processor join.
        ingress (spindel/mailbox (:ctx room) {:capacity (+ ingress-capacity 3)})
        options (processor-options strategy opts)
        task ((load/resolve! 'dvergr.discourse/spawn-in!)
              room #(control-task ingress state options work-fn))]
    ;; Direct owner cancellation can bypass the normal ::joined message.
    (spindel/on-joined task #(terminal! state))
    (Native. task ingress state)))

(defn- bounded-opts [strategy ceiling opts]
  (when-not (#{:serial :parallel :latest :busy} strategy)
    (throw (ex-info "Unknown SCI work strategy" {:type ::invalid-options :strategy strategy})))
  (let [allowed #{:concurrency :capacity :ingress-capacity}
        unknown (seq (remove allowed (keys opts)))
        defaults {:concurrency (if (= strategy :parallel)
                                 (min 4 (:concurrency ceiling))
                                 1)
                  :capacity (min 1024 (:capacity ceiling))
                  :ingress-capacity (min 1024 (:ingress-capacity ceiling))}
        effective (merge defaults opts)]
    (when unknown
      (throw (ex-info "Unknown SCI work-admission options"
                      {:type ::invalid-options :unknown-keys (vec unknown)})))
    (doseq [[option limit] [[:concurrency :concurrency]
                            [:capacity :capacity]
                            [:ingress-capacity :ingress-capacity]]]
      (let [value (get effective option)]
        (when-not (and (integer? value)
                       (if (= option :capacity) (not (neg? value)) (pos? value)))
          (throw (ex-info "SCI work-admission option is outside its numeric domain"
                          {:type ::invalid-options :option option :value value})))
        (when (> value (get ceiling limit))
          (throw (ex-info "SCI work-admission option exceeds this sandbox's ceiling"
                          {:type ::ceiling-exceeded
                           :option option
                           :requested value
                           :ceiling (get ceiling limit)})))))
    (cond-> effective
      (#{:serial :latest :busy} strategy) (assoc :concurrency 1))))

(defn- forget-controller! [^Controller controller]
  (locking lifecycle-lock
    (let [room-id (.-room-id controller)
          key (.-lifecycle-key controller)
          generation (.-generation controller)]
      (swap! rooms*
             (fn [rooms]
               (if (= generation (get-in rooms [key :generation]))
                 (update-in rooms [key :controllers]
                            (fn [controllers] (disj (or controllers #{}) controller)))
                 rooms)))))
  nil)

(defn- admit!
  "Check the room's lifecycle and ceiling and reserve a controller slot
   (`reservation` counts until the controller replaces it). Under the lock."
  [key room-id incarnation owner-context ceiling reservation]
  (let [{:keys [state controllers generation]
         lifecycle-owner :owner-context
         :as lifecycle} (get @rooms* key)]
    (when-not lifecycle
      (throw (ex-info "Room work admission has no live lifecycle owner"
                      {:type ::room-not-registered :room-id room-id})))
    (when-not (= incarnation generation)
      (throw (ex-info "SCI session belongs to a stale Room incarnation"
                      {:type ::stale-room-incarnation :room-id room-id})))
    (when-not (identical? lifecycle-owner owner-context)
      (throw (ex-info "SCI session does not own this Room incarnation"
                      {:type ::stale-room-incarnation :room-id room-id})))
    (when-not (= :open state)
      (throw (ex-info "Room work admission is closed for teardown"
                      {:type ::admission-closed :room-id room-id})))
    (when (>= (count controllers) (:controllers ceiling))
      (throw (ex-info "SCI work-admission controller limit reached"
                      {:type ::ceiling-exceeded
                       :limit :controllers
                       :ceiling (:controllers ceiling)})))
    (swap! rooms* update-in [key :controllers] conj reservation)
    generation))

(defn create!
  "Create and register an opaque, room-owned controller: a task in the
   room's runtime (host only). The room's lifecycle lock is not held while
   the room's owner starts it; a slot is reserved meanwhile. The work fn
   returns a plain value or a fresh child task created during the call.
   Keep that task and its effectful work owned by the item until it ends.
   Returning a borrowed or already detached task fails the item. Transferring
   ownership after acceptance is outside the work function contract.
   Use task effects such as offload and await-op for native work."
  [room-id incarnation owner-context ceiling strategy opts work-fn]
  (ensure-room! room-id)
  (let [key (lifecycle-key owner-context room-id)
        ceiling (normalize-ceiling ceiling)
        opts (bounded-opts strategy ceiling opts)
        reservation (Object.)
        generation (locking lifecycle-lock
                     (admit! key room-id incarnation owner-context ceiling reservation))
        release! #(locking lifecycle-lock
                    (swap! rooms* (fn [rooms]
                                    (if (contains? rooms key)
                                      (update-in rooms [key :controllers] disj reservation)
                                      rooms))))]
    (try
      (let [room (or (spindel/with-world owner-context (room-registry/lookup room-id))
                     (throw (ex-info "Room work admission has no live lifecycle owner"
                                     {:type ::room-not-registered :room-id room-id})))
            native (start-native! room strategy opts work-fn)
            controller (Controller. native room-id key generation owner-context)
            admitted? (locking lifecycle-lock
                        (let [{:keys [state controllers] gen :generation} (get @rooms* key)]
                          (when (and (= :open state) (= gen generation)
                                     (contains? controllers reservation))
                            (swap! rooms* update-in [key :controllers]
                                   #(-> % (disj reservation) (conj controller)))
                            true)))]
        (if admitted?
          ;; joining releases the controller's slot
          (spindel/on-joined (.-task ^Native native) #(forget-controller! controller))
          ;; the room began its teardown meanwhile: the controller never ran
          ;; admitted work
          (do (release!)
              (spindel/cancel-task! (.-task ^Native native))
              (throw (ex-info "Room work admission is closed for teardown"
                              {:type ::admission-closed :room-id room-id}))))
        controller)
      (catch Throwable t
        (release!)
        (throw t)))))

(defn submit!
  "Hand `value` to the controller without waiting; returns its correlation
   id, or nil when the controller is closed or its capacity is full."
  ([controller value] (submit! controller (random-uuid) value))
  ([controller id value]
   (let [^Native n (native-controller controller)
         state (.-state n)]
     ;; Only enqueue here. The correlation id is a receipt, never a job key.
     (locking state
       (let [{:keys [phase queued ingress-capacity capacity processor]} @state]
         (when (and (= :open phase) (< queued ingress-capacity)
                    (< (+ queued (if processor (:queued (work/snapshot processor)) 0)) capacity))
           (swap! state update :queued inc)
           (spindel/on-receipt
            (spindel/submit! (.-ingress n) [:submit value])
            (fn [status failed?]
              (when (or failed? (not= :accepted status))
                (swap! state #(if (= :terminal (:phase %)) %
                                  (-> % (update :queued dec) (update :dropped inc)))))))
           id))))))

(defn snapshot
  "Counters and lifecycle of the controller, no live handles."
  [controller]
  (let [state (.-state ^Native (native-controller controller))]
    (locking state
      (let [{:keys [processor phase strategy queued dropped]} @state
            stats (when processor (work/snapshot processor))]
        {:work/active (get stats :running 0) :work/queued (+ queued (get stats :queued 0))
         :work/strategy strategy :work/completed (get stats :completed 0)
         :work/failed (get stats :failed 0) :work/cancelled (get stats :cancelled 0)
         :work/dropped (+ dropped (get stats :discarded 0))
         :phase phase :terminal? (= :terminal phase)}))))

(defn completion
  "The controller's task (passive: awaiting it never cancels the
   controller). A controller counts an item done, and frees its slot, only
   once the item and its owned work have joined. The `close!` and
   `cancel!` commands both drain the controller before it returns.
   Direct task cancellation or world release can notify awaiters earlier.
   Its physical end is its join (`spindel/on-joined`, `:terminal?` in
   `snapshot`)."
  [controller]
  (.-task ^Native (native-controller controller)))

(defn- stop! [controller cancel?]
  (let [^Native n (native-controller controller)
        state (.-state n)]
    (locking state
      (let [phase (:phase @state)]
        (when (or (= :open phase) (and cancel? (= :closing phase)))
          (let [op (if cancel? :cancel :close)]
            (swap! state assoc :phase (if cancel? :cancelling :closing))
            ;; World release cancels the task tree itself. It can retire
            ;; ingress between close and a teardown cancellation. The
            ;; caller must still join the task before retiring its owner.
            (try (spindel/submit! (.-ingress n) [op])
                 (catch clojure.lang.ExceptionInfo e
                   (when-not (= ::spindel/released (:type (ex-data e)))
                     (swap! state assoc :phase phase)
                     (throw e)))))))))
  nil)

(defn close!
  "Stop admission; accepted values still run, then the controller ends."
  [controller]
  (stop! controller false))

(defn cancel!
  "Stop admission, drop waiting values, cancel running items; the controller
   ends once they have joined."
  [controller]
  (stop! controller true))

(defn acting!
  "Refuse operation `op` on `controller` unless the calling code acts in the
   controller's own room world: a fork of it (a `:ctx` fork, a Run world, a
   `:world-policy :fork` particle) must not drive the room's work, and a fresh
   inference world is refused like any capability
   (`runtime-ctx/selected-world`). Returns `controller`."
  [controller op]
  (let [^Controller c (if (instance? Controller controller)
                        controller
                        (throw (ex-info "Expected a spindel.work controller" {:type ::invalid-controller})))
        owner (.-owner-context c)]
    (when-not (identical? owner (runtime-ctx/selected-world owner))
      (throw (ex-info (str "spindel.work/" op ": a controller belongs to its room's world; "
                           "a fork of that world cannot drive it")
                      {:type ::foreign-world :op op})))
    c))

(defn not-ported
  "Event taps (`events`, `next-event`, `untap!`) are not ported to Spindel
   (port step 6c, W3)."
  [& _]
  (throw (ex-info "spindel.work event taps are not available on this engine; use completion and snapshot"
                  {:type ::not-ported})))

(defn- cancel-controller! [^Controller controller]
  (cancel! controller))

(defn- await-controller! [^Controller controller deadline-ms]
  (let [^Native n (native-controller controller)
        remaining (max 0 (- deadline-ms (System/currentTimeMillis)))]
    (when-not (true? (spindel/await-joined (.-task n) remaining false))
      (throw (ex-info "Room teardown timed out waiting for SCI work"
                      {:type ::teardown-timeout
                       :room-id (.-room-id controller)
                       :snapshot (snapshot controller)})))))

(defn close-room-work!
  "Fence, broadcast cancellation to, and join every SCI controller owned by
   `room`. Returns the fence generation. Repeated calls join the same fence."
  [room]
  (when room
    (let [room-id (:id room)
          key (lifecycle-key (:ctx room) room-id)
          {:keys [controllers fence]}
          (locking lifecycle-lock
            (when-let [lifecycle (get @rooms* key)]
              (when-not (and (= (:incarnation room) (:generation lifecycle))
                             (identical? (:owner-context lifecycle) (:ctx room)))
                (throw (ex-info "Room instance does not own its work lifecycle"
                                {:type ::stale-room-incarnation :room-id room-id})))
              (let [fence (or (:fence lifecycle) (random-uuid))
                    lifecycle (assoc lifecycle :state :closing :fence fence)]
                (swap! rooms* assoc key lifecycle)
                {:controllers (:controllers lifecycle) :fence fence})))
          deadline (+ (System/currentTimeMillis) 5000)
          failures (transient [])]
      ;; Cancellation is a broadcast. A broken controller must not prevent its
      ;; siblings from receiving the teardown signal.
      (doseq [controller controllers]
        (try
          (cancel-controller! controller)
          (catch Throwable error
            (conj! failures {:phase :cancel :controller controller :error error}))))
      ;; Then join every controller against one common deadline, aggregating all
      ;; failures so callers can retry or enter explicit recovery.
      (doseq [controller controllers]
        (try
          (await-controller! controller deadline)
          (catch Throwable error
            (conj! failures {:phase :join :controller controller :error error}))))
      (let [failures (persistent! failures)]
        (when (seq failures)
          (throw (ex-info "Room teardown failed waiting for SCI work"
                          {:type ::room-work-teardown-failed
                           :room-id room-id
                           :fence fence
                           :failures (mapv #(select-keys % [:phase]) failures)}
                          (:error (first failures)))))
        fence))))

(defn recover-room-work!
  "Reopen exactly the fenced Room incarnation identified by `fence`. Returns
   true when recovery won, false for a stale/missing fence."
  [room fence]
  (when (and room fence)
    (locking lifecycle-lock
      (let [room-id (:id room)
            key (lifecycle-key (:ctx room) room-id)
            lifecycle (get @rooms* key)]
        (when (and (= fence (:fence lifecycle))
                   (= :closing (:state lifecycle))
                   (= (:incarnation room) (:generation lifecycle))
                   (identical? (:owner-context lifecycle) (:ctx room)))
          (swap! rooms* assoc key
                 (-> lifecycle (assoc :state :open) (dissoc :fence)))
          true)))))

(defn- register-room! [room]
  (let [room-id (:id room)
        owner-context (:ctx room)
        key (lifecycle-key owner-context room-id)
        incarnation (:incarnation room)]
    (locking lifecycle-lock
      (if-let [lifecycle (get @rooms* key)]
        (cond
          (not= incarnation (:generation lifecycle))
          (throw (ex-info "Room id is still owned by another live incarnation"
                          {:type ::room-incarnation-conflict :room-id room-id}))

          (not (identical? owner-context (:owner-context lifecycle)))
          (throw (ex-info "Room id is still owned by another live incarnation"
                          {:type ::room-incarnation-conflict :room-id room-id}))

          (not= :open (:state lifecycle))
          (throw (ex-info "Room work lifecycle is fenced"
                          {:type ::admission-closed :room-id room-id}))

          :else
          ;; Idempotent refresh of the same Room context preserves controllers,
          ;; ceilings, and the lifecycle generation.
          nil)
        (swap! rooms* assoc key
               {:state :open
                :generation incarnation
                :owner-context owner-context
                :controllers #{}}))))
  nil)

(defn- unregister-room! [room-id]
  ;; The pre-unregister fence leaves this incarnation :closing. Removing it
  ;; makes stale SCI sessions fail closed instead of attaching to a later Room
  ;; that happens to reuse the durable id.
  (locking lifecycle-lock
    (swap! rooms* dissoc (lifecycle-key nil room-id)))
  nil)

;; The safety hook runs before add-or-replace registration and may reject a
;; stale incarnation. Pre-unregister is the common settlement boundary for
;; close, fork discard, and merge cleanup.
(room-registry/add-pre-register-hook! ::work-admission register-room!)
(room-registry/add-pre-unregister-hook! ::work-admission close-room-work!)
(room-registry/add-unregister-hook! ::work-admission unregister-room!)
