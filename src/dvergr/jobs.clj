(ns dvergr.jobs
  "Long operations as durable Runs: started by one call, then polled, waited
   on or cancelled by later calls, from any client.

   A client's single call cannot outlast its timeout (Codex allows 60 s by
   default, Claude Code backgrounds a call after 2 minutes), while a set of
   agent attempts takes minutes. So such an op starts a job and returns its
   id; `status` long-polls it.

   A job IS a Run of its room (`:run/kind` in `kinds`), stored before its work
   starts, and the Runs its work starts are its structural children
   (`:run/parent`): an evaluation takes the job's id as `:parent-run`. So a
   job, its attempts and their Attempts are one tree in the room's store,
   visible to progress, the Run tree and simmis alike, and a job outlives the
   daemon: after a restart its Run reads `:failed` (orphaned) or whatever it
   finished as. Only the owner that waits on and cancels the work lives in
   this process (spec-v2 J1).

   The work is a task in the world of the room that admitted the job (J2):
   the job's task, created by its owner, runs `(work job-id)` in its body, so
   everything the work starts is the job task's child. Cancelling the job
   cancels its Run, which cancels the task (K1, R7); once the task has joined
   (K3) the owner finishes the job: the cleanup stages, then the Run's end
   (R2: `:cancelled` only after the join, R9)."
  (:require [dvergr.agent.run :as run]
            [dvergr.resource :as resource]
            [dvergr.resource.lifecycle :as wallet]
            [dvergr.room.evidence :as evidence]
            [dvergr.room.operation :as operation]
            [dvergr.room.registry :as rreg]
            [dvergr.room.store :as store]
            [dvergr.runtime.host :as host]
            [dvergr.runtime.preparation :as preparation]
            [dvergr.runtime.room-scope :as room-scope]
            [org.replikativ.spindel.core :as spindel]
            [replikativ.logging :as log]))

(def kinds
  "The Run kinds a job has."
  store/job-run-kinds)

(def max-wait-ms
  "Longest a status call blocks: below the shortest common client timeout."
  25000)

;; The process-local Job owner retains its task, cleanup stages/callbacks and
;; waiters until native acknowledgement. Execution status remains the Run's.
(defonce ^:private live (atom {}))

(defn- changed!
  "Wake the waiters of `owner`: its cleanup reached `:done` or `:held`."
  [{:keys [changed]}]
  (let [[old _] (swap-vals! changed (fn [_] (promise)))]
    (deliver old true)))

(defn- await-change!
  "Wait up to `ms` for `owner`'s next cleanup change (`changed!`)."
  [{:keys [changed]} ms]
  (deref @changed (max 0 (long ms)) nil))

(defn job-room
  "The room job `id` (its Run's uuid) is stored in, or nil."
  [id]
  (when (uuid? id)
    (or (get-in @live [id :room])
        (some (fn [room]
                (when (and (:store room) (run/run room id))
                  room))
              (rreg/list-rooms :where #(some? (:store %)))))))

(defn owner
  "Who started job `id`: `{:room <Room> :owner <actor>}` (its Run's actor,
   `:dvergr` unless `start!` was given one), or nil for an unknown job."
  [id]
  (when-let [room (job-room id)]
    {:room room
     :owner (:run/actor (run/run room id))}))

(defn- job [room r]
  (when r
    {:id (:run/id r)
     :kind (:run/kind r)
     :room (:id room)
     :owner (:run/actor r)
     :status (:run/status r)
     :started-at (:run/started-at r)
     :finished-at (:run/ended-at r)
     :error (:run/error r)
     :reason (:run/reason r)}))

(defn- error-message [error]
  (try
    (let [message (or (ex-message error) (.getName (class error)))]
      (subs message 0 (min 4096 (count message))))
    (catch Throwable _ "Job failed")))

(def ^:private next-stage
  {:before-finish :core-ack :core-ack :persist :persist :settled
   :settled :adapter-ack :adapter-ack :release :release :done})

(defn- retained-run! [{:keys [id room state]}]
  (let [{:keys [outcome]} @state
        {:keys [status opts]} outcome
        active (some #(when (= id (:run/id %)) %) (run/active-runs (:id room)))]
    (when-not (and active (= status (:run/status active))
                   (= (:now opts) (:run/ended-at active))
                   (= (:reason opts) (:run/reason active))
                   (= (some-> (:error opts) ex-message) (:run/error active))
                   (= (or (:job-result opts) {})
                      (select-keys active [:run/job-scorecard :run/job-result-state])))
      (throw (ex-info "Job terminal persistence is not confirmed"
                      {:type ::terminal-unconfirmed :job id})))
    active))

(defn- validate-result-binding! [{:keys [observation]} value]
  (when (and observation (get-in value [:scorecard :scorecard/content-id])
             (not= (:experiment observation)
                   (get-in value [:scorecard :scorecard/experiment :experiment/content-id])))
    (throw (ex-info "Job result does not match its admitted experiment"
                    {:type ::result-binding-mismatch}))))

(defn- perform-stage! [{:keys [id room before-finish settled state] :as owner} stage]
  (let [{:keys [status value error opts]} (:outcome @state)]
    ;; Host callbacks: they run after the job's task joined, on the host.
    (case stage
      :before-finish (do (run/await-family! room id)
                         (when before-finish (before-finish id status (or error value))))
      :core-ack (run/acknowledge-job-cleanup! room id :core)
      :adapter-ack (run/acknowledge-job-cleanup! room id :adapter)
      :persist (do (validate-result-binding! owner value)
                   (run/retain-finished! id status opts) (retained-run! owner))
      :settled (when settled (settled status (or error value)))
      :release (when (some #(= id (:run/id %)) (run/active-runs (:id room)))
                 (retained-run! owner)
                 (run/release-finished! id)))))

(defn- drive-finish! [{:keys [id done state] :as owner}]
  (loop []
    (let [stage (:stage @state)]
      (if (= :done stage)
        (do
          ;; No Room/context access follows release of the active Run lease.
          (reset! state {:phase :done})
          (swap! live dissoc id)
          (deliver done true)
          (changed! owner)
          {:id id :settled? true})
        (let [failure (try (perform-stage! owner stage) nil (catch Throwable error error))]
          (if failure
            (do
              ;; Keep the original callbacks/outcome private in this existing
              ;; Job owner. Every failed attempt gets a distinct recovery token.
              (swap! state assoc :phase :held :error failure :token (random-uuid))
              (changed! owner)
              (log/warn ::cleanup-held "Job cleanup requires explicit HOST recovery" {:job id :stage stage :error (error-message failure)})
              {:id id :settled? false :cleanup-required? true :cleanup-stage stage})
            (do (swap! state assoc :stage (get next-stage stage)) (recur))))))))

(defn- finish-owned! [{:keys [state observation] :as owner} status value error reason]
  (let [result (when observation
                 (cond
                   (and (= status :completed) (get-in value [:scorecard :scorecard/content-id]))
                   {:run/job-result-state :available
                    :run/job-scorecard (get-in value [:scorecard :scorecard/content-id])}
                   (= status :completed) {:run/job-result-state :incomplete}
                   :else {:run/job-result-state :unavailable}))
        opts (cond-> {:now (java.util.Date.)}
               result (assoc :job-result result)
               error (assoc :error (ex-info (error-message error) {}))
               reason (assoc :reason reason))]
    (reset! state {:phase :finishing :stage :before-finish
                   :outcome {:status status :value value :error error :opts opts}})
    (drive-finish! owner)))

(defn recovery-state
  "HOST-only exact held-stage locator. Not a tool or SCI capability. Callers
   reconcile the original native operation before retrying or acknowledging it;
   tokens are coordination data, not authorization or proof of cleanup."
  [id]
  (when-let [state (:state (get @live id))]
    (let [current @state]
      (when (= :held (:phase current)) (select-keys current [:stage :token])))))

(defn recover!
  "HOST-only recovery of this process's original Job owner. EXPECTED is the
   exact recovery-state read after native reconciliation. ACTION is :retry
   (only if safe to repeat that failed callback) or :acknowledge (HOST attests
   that stage's physical outcome, without calling it again). Successful stages
   never repeat. No timers, new execution or recovery from replacement Rooms."
  [id expected action]
  (when (spindel/in-run?)
    (throw (ex-info "Job recovery requires a HOST worker thread" {:type ::engine-thread})))
  (when-not (#{:retry :acknowledge} action)
    (throw (ex-info "Invalid Job recovery action" {:type ::invalid-recovery})))
  (let [{:keys [state] :as owner} (get @live id)
        current (when state @state)]
    (when-not (and state (= :held (:phase current))
                   (= expected (select-keys current [:stage :token]))
                   (compare-and-set! state current (-> current (assoc :phase :finishing) (dissoc :token :error))))
      (throw (ex-info "Job cleanup recovery does not own this held stage"
                      {:type ::stale-recovery :job id})))
    (try
      (when (= :acknowledge action)
        ;; A persistence acknowledgement cannot invent a missing durable ACK.
        (when-let [ack-stage ({:core-ack :core :adapter-ack :adapter} (:stage current))]
          (let [room (:room owner)
                durable (run/run room id)]
            (when-not (and (store/job-cleanup-acknowledged? durable ack-stage)
                           (store/family-return-acknowledged? durable))
              (throw (ex-info "Job cleanup acknowledgement is not durable"
                              {:type ::cleanup-ack-unconfirmed :job id :stage (:stage current)})))
            ;; Lost ACK may have left the live Run cache stale. Confirm and
            ;; synchronize it through the same original-owner writer.
            (run/acknowledge-job-cleanup! room id ack-stage)))
        ;; A persistence acknowledgement cannot invent the retained Run lease.
        (when (= :persist (:stage current)) (retained-run! owner))
        (when (and (= :release (:stage current))
                   (some #(= id (:run/id %)) (run/active-runs (:id (:room owner)))))
          (throw (ex-info "Job execution lease release is not confirmed"
                          {:type ::release-unconfirmed :job id})))
        (swap! state assoc :stage (get next-stage (:stage current))))
      (drive-finish! owner)
      (catch Throwable error
        (swap! state assoc :phase :held :error error :token (random-uuid))
        (changed! owner)
        (throw error)))))

(defn- fail-unwired!
  "Finish job `owner` `:failed` with `error` when its task could not be
   spawned or wired to the job (no `joined!` will run): the cleanup stages,
   then the Run's end. A held stage keeps the owner for recovery, as for any
   job; a failure here is added to `error`."
  [{:keys [state] :as owner} error]
  (try
    (swap! state assoc :work {:error error})
    (finish-owned! owner :failed nil error nil)
    (catch Throwable e (.addSuppressed ^Throwable error e))))

(defn- joined!
  "The job's task has joined (K3): derive its outcome from what the work
   recorded and finish the job (the cleanup stages, then the Run's end). Host,
   on the Run settler."
  [{:keys [id state finish reason-of] :as owner}]
  (let [{:keys [work]} @state
        cancelled? (run/cancel-requested? id)
        [status value error reason]
        (cond
          (contains? work :value)
          (let [value (:value work)]
            (try (when finish (finish value))
                 [:completed value nil (when reason-of (reason-of value))]
                 ;; a finish the job's cancellation stopped (its settlement
                 ;; children are the job Run's family, R6) is the cancel's
                 (catch Throwable error
                   (if (run/cancel-requested? id) [:cancelled nil nil nil] [:failed nil error nil]))))
          (and (:error work) (not cancelled?)) [:failed nil (:error work) nil]
          ;; stopped: cancelled through its Run, or its room's world released
          :else [:cancelled nil nil nil])]
    (finish-owned! owner status value error reason)))

(defn- start-unowned!
  "Start `(work job-id)` as one durable Job Run. `work` runs in the body of
   the job's task, in `room`'s world (J2), and returns a handle (a task,
   computation or deferred) whose value is the job's; what it creates is the
   job task's child, cancelled and joined with it. Host work inside it goes
   through `dvergr.runtime.host/blocking`. A failure constructing the work is
   thrown here, after the job finished `:failed`.

   Once the task has joined, `:before-finish` joins physical work/returns
   resources before terminal persistence and `:settled` retires adapters
   after terminal persistence while the Run's execution lease is still held;
   both are host callbacks. Cleanup failure retains this Job owner and its
   active lease until explicit HOST recovery; :settled? remains false.
   :parent names a parent Run and :actor the owner (default :dvergr). `finish`
   observes the work value; `reason-of` supplies an optional reason keyword."
  [room {:keys [id kind parent actor observation]} work & {:keys [finish settled reason-of before-finish]}]
  (when-not (satisfies? store/PRoomStore (evidence/store-of room))
    (throw (ex-info "Jobs require a durable Room store" {:type ::durable-store-required})))
  (when-not (contains? kinds kind)
    (throw (ex-info "Unknown job kind" {:type ::unknown-kind :kind kind :kinds kinds})))
  (when (and observation
             (not (and (= kind :experiment) (uuid? parent) (map? observation)
                       (= #{:offer :experiment} (set (keys observation)))
                       (every? uuid? (vals observation)))))
    (throw (ex-info "Invalid native Job observation descriptor" {:type ::invalid-observation})))
  (let [r (run/start! room (or actor :dvergr) (random-uuid) nil
                      (cond-> {:id id :kind kind}
                        parent (assoc :parent parent)
                        observation (assoc :provenance {:run/job-offer (:offer observation)
                                                        :run/job-experiment (:experiment observation)})))
        id (:run/id r)
        state (atom {:phase :working})
        owner {:id id :room room :observation observation :done (promise) :state state
               :changed (atom (promise))
               :before-finish before-finish :settled settled :finish finish :reason-of reason-of}
        constructed (promise)
        ;; the owner exists before the work can run: the work (and a HOST
        ;; admission hook) observes its job by id
        _ (swap! live assoc id owner)
        ;; the room's runtime owns it (F9): fork-local, never run in a fork
        ;; of the room's world
        task (try
               (room-scope/spawn!
                (:ctx room) (some-> (:runtime room) deref)
                #(spindel/task
                  (let [h (try (work id)
                               (catch Throwable t
                                 (swap! state assoc :work {:error t})
                                 (deliver constructed t)
                                 (throw t)))]
                    (deliver constructed nil)
                    (try
                      (let [value (spindel/await h)]
                        (swap! state assoc :work {:value value})
                        value)
                      (catch Throwable t
                         ;; a cancellation records nothing: the work was stopped
                        (when-not (spindel/cancelled? t) (swap! state assoc :work {:error t}))
                        (throw t))))))
               (catch Throwable t
                 ;; the durable Run exists: the job finishes `:failed` (its
                 ;; cleanup stages, then the Run's end) before this throws.
                 ;; No handle came back: a task the spawn created is
                 ;; cancelled by it, its join is not observed here
                 (fail-unwired! owner t)
                 (throw t)))
        joined (promise)
        subscribed? (volatile! false)]
    (try
      ;; a task that never ran (its world released) constructed nothing
      (spindel/on-joined task #(do (deliver constructed nil) (deliver joined true)))
      (vreset! subscribed? true)
      (run/own! id task {:on-joined #(joined! owner)})
      (catch Throwable t
        ;; nothing would finish the job from the task's join: stop the task,
        ;; wait for its join when it is observed (K3), finish the job
        ;; `:failed`, then throw
        (try (spindel/cancel-task! task) (catch Throwable e (.addSuppressed t e)))
        (when @subscribed? @joined)
        (fail-unwired! owner t)
        (throw t)))
    (when-let [error @constructed]
      ;; No caller owns the failed construction: the job finished `:failed`
      ;; (or is held for recovery) before this throws.
      (loop []
        (when-not (or (realized? (:done owner)) (= :held (:phase @state)))
          (await-change! owner max-wait-ms)
          (recur)))
      (throw error))
    (job room r)))

(defn- start-admitted!
  [room opts work options]
  (let [id (or (:id opts) (random-uuid))]
    (run/call-with-child-admission!
     room (:parent opts) id
     (fn [_] (apply start-unowned! room (assoc opts :id id) work options)))))

(defn operation-args
  "What identifies a `start!` under an operation id: the job's descriptor
   (its room, kind, owner, parent, native observation, whether it names the
   world its task runs in, and its host callbacks, `:finish`, `:reason-of`,
   `:before-finish` and `:settled`, each by its stable name,
   `dvergr.room.operation/identify`: an unnamed one is refused) and
   `:op-args`, the caller's description of the work, which a function
   cannot carry. The caller's data adds to the descriptor and never
   replaces it."
  [room opts options]
  {:job {:room (:id room)
         :kind (:kind opts)
         :actor (or (:actor opts) :dvergr)
         :parent (:parent opts)
         :observation (:observation opts)
         :world? (contains? opts :ctx)
         :options (into (sorted-map)
                        (map (fn [[k f]] [k (operation/identify k f)]))
                        (apply hash-map options))}
   :work (:op-args opts)})

(defn start!
  "Start a durable Job under its original parent's admission lease. The lease
   precedes work construction and survives exceptions after Run admission.
   Host only.

   With `:op-id` (an operation id, `dvergr.room.operation`) the job is
   started once per id in `room`'s control room. `:op-args` (required with
   it) describes the work as data; with the job's descriptor it is the
   operation's arguments (`operation-args`), its callbacks named (a var, or
   `dvergr.room.operation/named`). A repeat with the same
   arguments returns the job the first call started (with `:op-id` and
   `:repeated? true`; a resumed job's last Run), never a second one; other
   arguments under the id are refused (`:dvergr.room.operation/op-conflict`)."
  [room opts work & options]
  (host/refuse-in-body! "jobs/start!" {:room-id (:id room)})
  (if-let [op-id (:op-id opts)]
    (do
      (when-not (contains? opts :op-args)
        (throw (ex-info "A job started under an operation id describes its work as :op-args"
                        {:type ::op-args-required :op-id op-id})))
      (operation/admit!
       room (let [run (random-uuid)]
              {:id op-id :kind (keyword "job" (name (:kind opts)))
               :args (operation-args room opts options)
               :run? true :run run
               :authz (operation/job-authz run (:id (evidence/control-room room)) (or (:actor opts) :dvergr))})
       (fn [{:operation/keys [id run]}]
         (assoc (start-admitted! room (assoc (dissoc opts :op-id :op-args) :id run) work options)
                :op-id id))
       :observe (fn [{:keys [id run resumed-as status]}]
                  (assoc (job room (run/run room (or resumed-as run)))
                         :op-id id :op-status status :repeated? true))))
    (start-admitted! room opts work options)))

(defn- settlement-observation [room r]
  (let [id (:run/id r)]
    (when (and r (evidence/within? (:id room) (:run/room r)) (kinds (:run/kind r)))
      (let [family? (store/family-return-acknowledged? r)
            core? (store/job-cleanup-acknowledged? r :core)
            adapter? (store/job-cleanup-acknowledged? r :adapter)
            owner (get @live id)
            lease? (some #(= id (:run/id %)) (run/active-runs (:id room)))
            terminal? (contains? store/terminal-run-statuses (:run/status r))]
        {:id id :outcome (:run/status r)
         :family-return (cond-> {:state (if family? :acknowledged (if owner :pending :unknown))}
                          family? (assoc :ack (:run/family-return-ack r)))
         :core-cleanup (cond-> {:state (if core? :acknowledged (if owner :pending :unknown))}
                         core? (assoc :ack (:run/job-core-cleanup-ack r)))
         :adapter-cleanup (cond-> {:state (if adapter? :acknowledged (if owner :pending :unknown))}
                            adapter? (assoc :ack (:run/job-adapter-cleanup-ack r)))
         :owner-state (if owner :live :missing)
         :execution-lease (if lease? :held :absent)
         :settled? (boolean (and terminal? family? core? adapter? (not owner) (not lease?)))}))))

(defn observe-settlement
  "HOST facts for a Job in an explicit Room, including after restart. Native
   witnesses certify configured hooks, not arbitrary effects or acceptance.
   Missing owner without witnesses is unknown, never settled."
  [room id]
  (settlement-observation room (run/run room id)))

(defn status-in
  "HOST observation in an explicit original control Room. Does not search the
   global room registry or expose a Room value. Authorization belongs to the
   calling adapter; a Job UUID alone conveys no authority."
  [room id]
  (let [owner (get @live id)]
    (when (and owner (not (identical? room (:room owner))))
      (throw (ex-info "Job belongs to another control Room" {:type ::foreign-owner})))
    (let [r (run/run room id)]
      (when (and r (evidence/within? (:id room) (:run/room r)) (kinds (:run/kind r)))
        (let [current (some-> owner :state deref)]
          (cond-> (assoc (job room r)
                         :settled? (true? (:settled? (settlement-observation room r))))
            (= :held (:phase current))
            (assoc :cleanup-required? true :cleanup-stage (:stage current))))))))

(defn- check-await-deadline! [id deadline-nanos]
  (when (.isInterrupted (Thread/currentThread))
    (throw (InterruptedException. "Job observation interrupted")))
  (when-not (pos? (- deadline-nanos (System/nanoTime)))
    (throw (ex-info "Job observation deadline expired" {:type ::await-deadline :job id}))))

(defn await-in!
  "HOST wait on the existing native Job owner, outside engine execution.
   DEADLINE-NANOS is an absolute finite host deadline. No model polling, admission,
   cancellation or recovery is performed here. Interruption propagates to the
   waiting thread only. Returns only positively settled status; held/missing
   ownership is refused rather than inferred as successful completion. Waits
   on the owner: it wakes when the job settles or its cleanup is held."
  [room id deadline-nanos]
  (run/assert-unlocked-host-thread! room ::worker-required)
  (when-not (and (uuid? id) (integer? deadline-nanos))
    (throw (ex-info "Job await requires an id and finite host deadline" {:type ::invalid-await})))
  (loop []
    (check-await-deadline! id deadline-nanos)
    (let [owner (get @live id)
          ;; the next change is taken before the status is read: a change
          ;; between the two wakes the wait at once
          change (some-> owner :changed deref)
          status (or (status-in room id)
                     (throw (ex-info "Job is unavailable in this Room" {:type ::unknown-job})))]
      (when (and owner (not (identical? room (:room owner))))
        (throw (ex-info "Job belongs to another control Room" {:type ::foreign-owner})))
      (cond
        (:settled? status) (do (check-await-deadline! id deadline-nanos) status)
        (:cleanup-required? status)
        (throw (ex-info "Job requires native cleanup recovery"
                        {:type ::cleanup-held :job id :stage (:cleanup-stage status)}))
        ;; The owner may have completed between the two reads. Reobserve its
        ;; durable witnesses once before declaring an unknown outcome.
        (nil? owner)
        (let [latest (status-in room id)]
          (if (:settled? latest) (do (check-await-deadline! id deadline-nanos) latest)
              (throw (ex-info "Job settlement is unconfirmed" {:type ::settlement-unconfirmed :job id}))))
        :else
        (let [remaining (- deadline-nanos (System/nanoTime))]
          (when-not (pos? remaining)
            (throw (ex-info "Job observation deadline expired" {:type ::await-deadline :job id})))
          ;; wait for the owner's next change (settled or held), not a poll
          (deref change (long (Math/ceil (/ remaining 1000000.0))) nil)
          (recur))))))

(defn await-resource-return!
  "Join the Job in its control Room, then await the ledger's durable seal of
   its remaining Run wallet. Returns `{:state :sealed :seal receipt}` or
   `{:state :absent}` for a Job without a wallet. Uses one absolute host
   deadline. Call from a host owner outside the Job's own callbacks.
   Safe to repeat after reopen. Missing adapter and family
   acknowledgements leave the return unconfirmed, even with a wallet seal."
  [room id deadline-nanos]
  (run/assert-unlocked-host-thread! room ::worker-required)
  (preparation/with-host-operation!
    room
    (fn [_]
      (await-in! room id deadline-nanos)
      (let [wallet-id (resource/run-wallet-id id)
            current (wallet/await-closed! room wallet-id 0)
            returned (if (= :pending (:state current))
                       (do
                         (check-await-deadline! id deadline-nanos)
                         (wallet/close-wallet! room wallet-id)
                         (wallet/await-closed! room wallet-id
                                               (max 0 (quot (- deadline-nanos (System/nanoTime)) 1000000))))
                       current)]
        (check-await-deadline! id deadline-nanos)
        (when (= :pending (:state returned))
          (throw (ex-info "Job wallet return is unconfirmed"
                          {:type ::resource-return-unconfirmed :job id})))
        returned))))

(defn- await-settled!
  "Wait up to `ms` until `owner` has settled or its cleanup is held."
  [{:keys [done state] :as owner} ms]
  (let [deadline (+ (System/nanoTime) (* 1000000 (long ms)))]
    (loop []
      (let [change @(:changed owner)
            remaining (quot (- deadline (System/nanoTime)) 1000000)]
        (when-not (or (realized? done) (= :held (:phase @state)) (not (pos? remaining)))
          (deref change remaining nil)
          (recur))))))

(defn status
  "The job `id` (its Run's id), waiting up to `wait-ms` (capped at
   `max-wait-ms`) for it to finish; nil for an unknown id. Also returns the
   room it is stored in (`:room-value`) for callers that read its results.
   Held native cleanup reports :cleanup-required? and a stage keyword; private
   errors, callbacks, outcome handles and recovery tokens are not projected."
  ([id] (status id 0))
  ([id wait-ms]
   (when-let [room (job-room id)]
     (when (pos? (or wait-ms 0))
       (when-let [owner (get @live id)]
         (await-settled! owner (min max-wait-ms (long wait-ms)))))
     (let [r (run/run room id)]
       ;; Terminal persistence alone is insufficient: the retained lease and
       ;; this owner remain until every native cleanup stage acknowledges.
       (let [current (some-> (get @live id) :state deref)]
         (some-> (job room r)
                 (assoc :room-value room :settled? (true? (:settled? (settlement-observation room r))))
                 (cond-> (= :held (:phase current))
                   (assoc :cleanup-required? true :cleanup-stage (:stage current)))))))))

(defn cancel!
  "Stop the job `id`: request cancellation of its Run, which stops its work
   and settles it `:cancelled`. Returns the job, or nil for an unknown id. A
   finished job is returned unchanged."
  [id]
  (when (job-room id)
    (when (run/cancel-run! id)
      (when-let [owner (get @live id)]
        (await-settled! owner max-wait-ms)))
    (status id)))

(defn jobs
  "Jobs, newest first: the job Runs of `room`, or of every durable room."
  ([] (jobs nil))
  ([room]
   (->> (if room [room] (rreg/list-rooms :where #(some? (:store %))))
        (mapcat (fn [r]
                  (->> (run/runs r {:limit 1000})
                       (filter #(contains? kinds (:run/kind %)))
                       (map #(job r %)))))
        (sort-by #(some-> ^java.util.Date (:started-at %) .getTime) #(compare %2 %1))
        vec)))
