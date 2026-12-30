(ns dvergr.rooms.settlement
  "Ownership of a room fork's decision and cleanup. Only Spindel's retained
   changes cross the boundary. Spending authority stays on the control ledger."
  (:require [clojure.set :as set]
            [dvergr.rooms.world :as world]
            [dvergr.rooms.completion :as completion]
            [org.replikativ.spindel.core :as sp]
            [org.replikativ.spindel.stores :as stores]
            [org.replikativ.spindel.stores.store :as provider])
  (:import [java.nio.charset StandardCharsets]
           [java.util UUID]))

;; Every record here owns either an open workspace or an outstanding obligation.
;; Remove it only after acknowledgment. A partition has one shared holder.
(defonce ^:private scopes (atom {}))

(defn- refuse! [type message]
  (throw (ex-info message {:type type})))

(defn- root [f] (or (:root f) f))

(defn status [{:keys [state]}]
  (select-keys @state [:status :operation :reason :owner :cleanup :hook-status :acknowledged?
                       :close-report :last-error :hook-error :pending-children]))

(defn- children [parent]
  (filterv #(identical? parent (:parent-world %)) (vals @scopes)))

(defn- check-parent! [parent]
  (when (or (sp/released? parent)
            (when-let [p (get @scopes parent)] (not= :open (:status (status p)))))
    (refuse! ::parent-ended "Parent workspace is closed to new work")))

(defn- origins [w bases provider-of]
  (into {}
        (for [[sid {:keys [snapshot checkpoint]}] bases
              :let [p (provider-of w sid)
                    identity (provider/-identity p)
                    version (if checkpoint (:commit checkpoint)
                                (when (string? snapshot) (or (parse-uuid snapshot) snapshot)))]]
          (do
            (when-not (and version (or (nil? checkpoint)
                                       (and (= :datahike (:kind checkpoint))
                                            (= (get-in checkpoint [:source :store]) (second identity)))))
              (refuse! ::wrong-store "Checkpoint belongs to another store"))
            [sid {:identity identity :version version}]))))

(declare entries)

(defn with-review!
  "Lend a frozen, open decision through a synchronous host operation.
   No holder or settlement authority moves to the borrower."
  [{:keys [world state] :as source} parent consume]
  (locking scopes
    (when-not (and (identical? source (get @scopes world))
                   (identical? parent (:parent-world source))
                   (= :open (:status @state)) (:frozen? @state))
      (refuse! ::unavailable "Review is not an open decision of this parent"))
    (swap! state update :readers (fnil inc 0)))
  (try (consume (entries source))
       (finally (swap! state update :readers dec))))

(defn- continue-cut! [source parent cut!]
  (with-review!
    source parent
    (fn [delta]
      (when (some (comp nil? :before val) delta)
        (refuse! ::unavailable "Continuation requires every inherited registration"))
      (let [side (fn [k]
                   (update-vals delta (fn [pair]
                                        (let [{:keys [reg version]} (get pair k)]
                                          {:identity (:identity reg) :version version}))))]
        (cut! (when (seq delta) {:begin (side :after) :review-basis (side :before)}))))))

(defn open!
  "Take one store cut. inherit! copies host metadata only. The caller holds
   any source checkpoint pins through construction."
  [parent {:keys [bases inherit! provider-of init-state] :as opts}]
  (let [w (:ctx parent)
        h (world/host w)
        _ (check-parent! w)
        cut (cond-> {}
              (:review-basis opts) (assoc :review-basis (:review-basis opts))
              init-state (assoc :init-state init-state)
              (seq bases) (assoc :begin (origins w bases provider-of)))
        fork! (fn [restore]
                (let [cut (merge cut restore)]
                  (if (and h (:run-world? opts))
                    (world/run-cut! h parent cut)
                    {:world (stores/fork! w cut) :excluded #{}})))
        {child :world excluded :excluded} (if-let [source (:continuation opts)]
                                            (continue-cut! source w fork!)
                                            (fork! nil))
        f (assoc (select-keys opts [:meta :journal :before-children :before-cleanup :on-discard :metas :forget!])
                 :world child :excluded excluded :host h :parent-world w :parent parent :id (random-uuid)
                 :state (atom {:status :open}))]
    (try
      (when h
        (world/begin-scope! h (:id f))
        (world/bind! h child))
      (when inherit! (inherit! w child))
      (locking scopes
        (check-parent! w)
        (swap! scopes assoc child f))
      f
      (catch Throwable error
        (world/unbind! child)
        (stores/close! child)
        (when h (world/end-scope! h (:id f)))
        (throw error)))))

(def ^:dynamic ^:private *final-editor* nil)

(defn with-edit!
  "Exclude settlement from an admitted host mutation, without holding
   the global scope lock across a store worker or user callback."
  [w operation edit]
  (if-let [state (:state (get @scopes w))]
    (do
      (locking scopes
        ;; A trusted precheck may finish a private Git commit before
        ;; freeze!. Bindings conveyed to an executor confer no authority.
        (when-not (and (not (:frozen? @state))
                       (or (= :open (:status @state))
                           (and (= :edit operation) (= :settling (:status @state))
                                (identical? state (:state *final-editor*))
                                (identical? (Thread/currentThread) (:thread *final-editor*)))))
          (refuse! ::settling "Workspace settlement is not open"))
        (swap! state update :active-edits (fnil inc 0)))
      (try (edit) (finally (swap! state update :active-edits dec))))
    (edit)))

(defn- retained [f]
  (when-let [p (:retention @(:state (root f)))]
    (let [{:keys [status error changes]} (completion/wait! p)]
      (if (= :retained status) changes (throw error)))))

(defn retained? [world]
  (boolean (some-> (get @scopes world) :state deref :retention)))

(defn- changes [f]
  (let [w (:world f)
        delta (or (retained f)
                  (let [written (set (keys @(stores/changes w)))
                        reads (set/difference (set (keys (stores/versions w))) written)]
                    (stores/changes w reads)))]
    (if-let [scope (:systems f)]
      (stores/select-changes delta scope)
      delta)))

(defn entries [f]
  (let [{:keys [frozen? retention]} @(:state (root f))]
    (if (and frozen? (not retention)) {} @(changes f))))

(defn changed?
  "Whether sid has an edit or a new attachment in this workspace."
  [w sid]
  (let [scope (get @scopes w)
        delta (if (and scope (:frozen? @(:state scope))) (entries scope) @(stores/changes w))
        {:keys [before after]} (get delta sid)]
    (and (contains? delta sid) (not= before after))))

(defn versions [w]
  (if (some-> (get @scopes w) :state deref :frozen?)
    (update-vals (entries (get @scopes w)) #(get-in % [:after :version]))
    (stores/versions w)))

(defn view!
  "A scoped immutable side, including after the runtime closed."
  [w sid side f]
  (let [source (or (get @scopes w) (refuse! ::settled "Workspace was released"))
        delta (changes source)
        read #(stores/view-change delta sid side f)]
    (when (get-in @delta [sid side])
      (if-let [h (world/host w)]
        (world/with-grant! h sid :read read)
        (read)))))

(defn freeze!
  "Pin the full cut after work joined and before releasing the engine world."
  [{:keys [state] :as f}]
  (locking state
    (when-not (or (:frozen? @state) (= :discard (:operation @state))
                  (:acknowledged? @state))
      (let [delta (changes f)]
        (when (seq @delta)
          (let [p (stores/retain! delta)
                {:keys [status error]} (completion/wait! p)]
            (when-not (= status :retained) (throw error))
            (swap! state assoc :retention p)))
        (swap! state assoc :frozen? true
               :membership (set (for [[sid {:keys [before]}] @delta :when before] sid)))))
    f))

(defn describe [f]
  (let [{:keys [id meta systems leaf]} f
        {:keys [locators plan done]} @(:state f)]
    (merge {:fork/id id :meta meta :partition-of (get-in f [:root :id]) :leaf leaf
            :systems systems :plan plan :done done :external? (boolean (:authorize (:host f)))
            :locators (or locators
                          (when-not (:acknowledged? @(:state f))
                            (update-vals (entries f)
                                         (fn [{:keys [before after]}]
                                           {:base (:version before)
                                            :version (:version after)
                                            :identity (get-in after [:reg :identity])}))))}
           (status f))))

(defn- journal! [f event]
  (when-let [write! (:journal f)]
    (write! (assoc (describe f) :event event))))

(defn leaf-id [fork-id key]
  ;; Keep the durable ids of components named before a rolling upgrade.
  (UUID/nameUUIDFromBytes
   (.getBytes (pr-str [:org.replikativ.spindel.yggdrasil/leaf fork-id key]) StandardCharsets/UTF_8)))

(defn transfer!
  "Assign the sole decision to the durable owner after the runtime joined."
  [{:keys [state world] :as f} owner on-settled]
  (locking scopes
    (when (pos? (:readers @state 0)) (refuse! ::settling "Review is still in use"))
    (when-not owner (refuse! ::invalid-owner "An owner is required"))
    (when-not (sp/complete? world) (refuse! ::runtime-live "The runtime still owns this workspace"))
    (when (seq (children world)) (refuse! ::open-children "Settle children before transfer"))
    (when-not (= :open (:status @state)) (refuse! ::fork-not-open "Fork has an owner"))
    (swap! state assoc :status :transferred :owner owner :on-settled on-settled))
  f)

(defn partition!
  "Split the decision, never the wallet. The host must certify independence
   before splitting edits across separate decisions."
  [{:keys [id state world metas] :as f} leaves {:keys [owner on-settled independent?]}]
  (let [delta (entries f)
        all (set (keys delta))
        parts (vals leaves)
        writes (set (for [[sid {:keys [before after]}] delta :when (not= before after)] sid))]
    (when-not (and (map? leaves) (seq leaves) (every? #(and (set? %) (seq %)) parts)
                   (= all (apply set/union parts)) (= (count all) (reduce + (map count parts))))
      (refuse! ::invalid-partition "Partition must cover each registration exactly once"))
    (when (and (> (count (filter #(seq (set/intersection writes %)) parts)) 1)
               (not (and independent? (true? (independent? delta leaves)))))
      (refuse! ::invalid-partition "Separate decisions require independent edits"))
    (locking scopes
      (when-not (= owner (:owner @state)) (refuse! ::not-owner "Only the owner may partition"))
      (cond
        (= leaves (:partition @state)) (:leaves @state)
        (not= :transferred (:status @state)) (refuse! ::partitioned "Decision is unavailable")
        :else
        (let [nodes (into {}
                          (for [[k systems] leaves]
                            [k (assoc f :id (leaf-id id k) :root f :leaf k :systems systems
                                      :state (atom {:status :transferred :owner owner
                                                    :on-settled (or on-settled (:on-settled @state))}))]))]
          (swap! state assoc :status :partitioned :partition leaves :leaves nodes)
          nodes)))))

(defn- claim! [{:keys [state world] :as f} operation owner]
  (locking scopes
    (let [prior @state]
      (when (pos? (:readers prior 0)) (refuse! ::settling "Review is still in use"))
      (when (pos? (:active-edits prior 0))
        (refuse! ::settling "Workspace edits are still in progress"))
      (case (:status prior)
        :partitioned (refuse! ::partitioned "A partition can only settle by its leaves")
        :settling (refuse! ::settling "Already settling")
        :incomplete (refuse! ::incomplete "Reconcile the previous outcome first")
        (:merged :discarded) (if (and (= :discarded (:status prior)) (:finishing? prior))
                               (refuse! ::settling "Settlement is completing")
                               (refuse! ::settled "Already settled"))
        nil)
      (when-not (= owner (:owner prior)) (refuse! ::not-owner "Another owner holds this decision"))
      (when (= operation :merge)
        (check-parent! (:parent-world f))
        (when (seq (children world)) (refuse! ::open-children "Settle children before merging")))
      (swap! state assoc :status :settling :operation operation)
      prior)))

(defn prepare-into!
  "Apply V16 to a fresh private sibling. This spends no settlement
   authority and returns no approval for either review."
  [{:keys [host parent-world state] :as source} sibling resolve!]
  (let [target (:ctx sibling)]
    (when-not (and host (identical? host (world/host target))
                   (identical? parent-world (:parent-world (get @scopes target)))
                   (not (identical? target (:world source)))
                   (empty? (:excluded source)))
      (refuse! ::wrong-parent "Preparation requires a sibling with the same authority"))
    (with-review!
      source parent-world
      (fn [_]
        (with-edit!
          target :prepare
          (fn []
            (let [review (world/frozen! host sibling (:id source) (get-in source [:meta :room-id])
                                        (retained source) (:holder (completion/wait! (:retention @state)))
                                        (:membership @state) #{})]
              (try
                (let [prepared (world/prepare! host sibling review resolve!)]
                  (try
                    (let [outcome (world/land! host sibling prepared (:state prepared))]
                      (when-not (= :landed (:status outcome))
                        (refuse! ::conflicts "The prepared target moved")))
                    (finally (world/release-review! host prepared))))
                (finally (world/release-review! host review))))))))))

(defn- publish-changes! [{:keys [parent parent-world world state meta] :as f} opts]
  (when-let [delta (retained f)]
    (let [delta (if (:systems f) (changes f) delta)
          writes (set (for [[sid {:keys [before after]}] @delta :when (not= before after)] sid))
          metadata ((:metas f) world)]
      (when (seq writes)
        (when-let [guard (:guard opts)]
          (doseq [sid writes]
            (when-not (true? (guard sid (get metadata sid)))
              (refuse! ::guard-refused "A store failed its merge guard"))))
        (let [h (or (world/host parent-world)
                    (refuse! ::guard-refused "A durable room host is required for publication"))
              original (world/frozen! h parent (:id f) (:room-id meta) delta
                                      (:holder (completion/wait! (:retention @(:state (root f)))))
                                      (:membership @(:state (root f))) (:excluded f))
              _ (swap! state assoc :decision original)
              decision (world/prepare-required! h parent original)
              _ (when-not (identical? original decision) (world/release-review! h original))
              adopted (into {} (for [[sid {:keys [before after]}] @delta :when (and (nil? before) after)]
                                 [sid (get-in @(:registrations h) [sid :meta])]))
              _ (swap! state assoc :decision decision :adopted adopted)
              result (if (identical? parent-world (:ctx (:room h)))
                       (let [order (vec (sort-by str
                                                 (filter (fn [sid]
                                                           (let [{:keys [before after]} (get @delta sid)]
                                                             (or before (not= (:version after) (get-in after [:reg :origin])))))
                                                         writes)))
                             p (world/proposal h decision order)]
                         (swap! state assoc :plan (cond-> {:kind :world-publication
                                                           :room (:room @(:state h))
                                                           :decision (get-in p [:state :id])}
                                                    (:history opts) (assoc :history (:history opts))))
                         (journal! f :dispatch)
                         (world/publish! h p (:state p)))
                       (world/land! h parent decision (:state decision)))]
          (case (:status result)
            :landed (swap! state assoc :landed? true :done writes)
            :conflict (refuse! ::conflicts "The reviewed parent moved")
            (refuse! ::incomplete "Publication requires reconciliation")))))))

(declare dispose-children!)

(defn- cleanup! [{:keys [state world] :as f}]
  (let [{:keys [callbacks operation]} @state
        r (root f)
        all? (or (nil? (:root f))
                 (every? #(or (identical? state (:state %)) (:acknowledged? (status %)))
                         (vals (:leaves @(:state r)))))]
    (when-let [decision (:decision @state)]
      (world/release-review! (:host f) decision))
    (when (and all? (not (:shared-closed? @(:state r))))
      (when (= :discard operation)
        ;; A Run is the sole owner of its work fork until it has ended.
        ;; Fence admission and let each owner settle before the generic
        ;; descendant traversal attempts to claim any remaining children.
        (when-let [drain (:before-children r)]
          (when-let [open (drain (:deadline-ms callbacks))]
            (swap! state assoc :close-report open)
            (refuse! ::incomplete "Hired Runs are still settling")))
        (let [pending (dispose-children! world :parent-discarded (:deadline-ms callbacks))]
          (swap! state assoc :pending-children pending)
          (when (seq pending)
            (refuse! ::children-settling "Descendant cleanup remains pending"))))
      (when-let [close (:close callbacks)]
        (when-let [report (close)]
          (swap! state assoc :close-report report)
          (refuse! ::incomplete "The runtime still holds the workspace")))
      (when-let [before (:before-cleanup r)] (before {:operation operation}))
      (doseq [resource (remove nil? [world (some-> @(:state r) :retention completion/wait! :holder)])]
        (when-not (= :deleted (:status (stores/await-closed
                                        (stores/close! resource) (or (:deadline-ms callbacks) 10000))))
          (refuse! ::incomplete "Store cleanup remains pending")))
      (swap! (:state r) assoc :shared-closed? true))
    (swap! state assoc :cleanup :done)
    all?))

(defn- finish! [{:keys [state id world] :as f}]
  ;; A shared holder survives all outstanding leaf acknowledgments.
  (locking (:state (root f))
    (let [{:keys [operation callbacks on-settled]} @state
          hook (if (= operation :merge) (:on-merge callbacks) (or (:on-discard callbacks) (:on-discard f)))
          payload {:fork/id id :status (:status @state) :operation operation :reason (:reason callbacks)
                   :hosted? (boolean (:host f)) :adopted (:adopted @state) :leaf (:leaf f)}]
      (try
        (let [all? (cleanup! f)]
          (when (and (= operation :discard) (not (:staged-clean? @state)))
            (when-let [discard! (:discard-staged! (:host f))]
              (discard! (:locators @state)))
            (swap! state assoc :staged-clean? true))
          (when-not (= :completed (:hook-status @state))
            (when (and hook (not (:hook-done? @state)))
              (hook payload)
              (swap! state assoc :hook-done? true))
            (when on-settled (on-settled payload))
            (swap! state assoc :hook-status :completed))
          (journal! f :settled)
          (swap! state assoc :acknowledged? true)
          (when all?
            (swap! scopes dissoc world)
            (when-let [h (:host f)] (world/end-scope! h (:id (root f))))
            (world/unbind! world)
            (when-let [forget! (:forget! f)] (forget! world))))
        (catch Throwable t
          (swap! state assoc :last-error t)
          (if (= :done (:cleanup @state))
            (swap! state assoc :hook-status :failed :hook-error t)
            (swap! state assoc :cleanup (if (#{::incomplete ::children-settling} (:type (ex-data t)))
                                          :pending :failed))))
        (finally (swap! state dissoc :finishing?))))
    (status f)))

(defn- commit-history! [{:keys [host parent state id] :as f} history]
  ;; A message-only merge cannot publish a store plan. Its exact daemon
  ;; row is the commit. Keep the original input guards through that write.
  (world/with-room!
    host parent
    #((:with-fence! host)
      (fn []
        (let [inputs (entries f)]
          (world/refresh! host)
          (when-not (= (update-vals inputs (fn [pair] (get-in pair [:before :version])))
                       (stores/versions (:ctx parent)))
            (refuse! ::conflicts "The parent moved before history import")))
        (swap! state assoc :plan {:kind :history-only :decision id
                                  :room (:room @(:state host)) :history history})
        (journal! f :dispatch)
        (swap! state assoc :landed? true)))))

(defn- settle-once!
  "Claim once, stop work, run the business checks, decide, then clean up.
   An uncertain backend outcome never restarts a live workspace."
  [{:keys [state world] :as f} operation {:keys [owner stop restart precheck] :as opts}]
  (let [prior (claim! f operation owner)]
    (try
      (journal! f :claimed)
      (when stop
        (when-let [open (stop)]
          (throw (ex-info "Fork failed to stop" {:type ::precheck-refused :open open}))))
      (when (= operation :merge)
        (when precheck
          (binding [*final-editor* {:state state :thread (Thread/currentThread)}]
            (precheck f)))
        (freeze! f)
        (let [history (when-let [capture (:history opts)] (capture))]
          (publish-changes! f (assoc opts :history history))
          (when (and history (not (:landed? @state)))
            (commit-history! f history))))
      (let [locators (:locators (describe f))]
        (swap! state assoc :locators locators))
      (swap! state assoc :status (if (= operation :merge) :merged :discarded)
             :cleanup :pending :hook-status :pending :finishing? true :reason (:reason opts) :callbacks opts)
      (finish! f)
      (catch Throwable t
        (let [h (world/host world)
              id (get-in @state [:decision :state :id])
              unknown? (or (:landed? @state) (= ::incomplete (:type (ex-data t)))
                           (and h (or (get-in @(:state h) [:pending id])
                                      (= :landed (:status (world/receipt h id))))))]
          (if unknown?
            (do (swap! state assoc :status :incomplete :callbacks opts)
                (throw (ex-info "A prior dispatch requires reconciliation" {:type ::incomplete} t)))
            (do
              (when-let [decision (:decision @state)] (world/release-review! h decision))
              (when (and (:retention @state) (not (:retention prior)))
                (stores/close! (:holder (completion/wait! (:retention @state)))))
              (reset! state prior)
              (when restart (restart))
              (throw (ex-info "Settlement was refused" {:type ::refused :reason :precheck} t)))))))))

(defn settle!
  "Own each submitted effect until its outcome is recorded. A cancelled
   wait never resubmits publication or loses the retained holder."
  [f operation opts]
  (completion/call! #(settle-once! f operation opts)))

(defn- confirm-history! [{:keys [host parent state] :as f} confirm!]
  (when-let [observe (get-in @state [:callbacks :history-receipt])]
    (world/with-room!
      host parent
      #((:with-fence! host)
        (fn []
          (when-let [row (observe (describe f))]
            (when (and (= (:room @(:state host)) (get-in row [:plan :room]))
                       (true? (confirm! row {})))
              {:receipt {:status :landed :published #{}}})))))))

(defn reconcile-merge!
  "Confirm a previously interrupted merge under its original owner. The
   confirmation must establish separate business and wallet settlement.
   Never dispatch again. Partial outcomes remain owned until the host
   resolves their business consequences."
  [{:keys [state host] :as f} owner confirm!]
  (locking state
    (when-not (= owner (:owner @state)) (refuse! ::not-owner "Another owner holds this decision"))
    (when-not (= :merge (:operation @state)) (refuse! ::incomplete "No merge to recover"))
    (when (= :incomplete (:status @state))
      (let [id (get-in @state [:decision :state :id])
            {:keys [receipt]} (if (= :history-only (get-in @state [:plan :kind]))
                                (confirm-history! f confirm!)
                                (world/reconcile!
                                 host id
                                 (fn [row observations]
                                   (let [{:keys [reads writes]} (:approval row)
                                         late? (seq (get-in @state [:decision :bindings]))]
                                     (and (or (not late?) (contains? (:activation @(:state host)) id))
                                          (every? #(= :included (get observations %)) writes)
                                          (every? #(= :unchanged (get observations %)) reads)
                                          (true? (confirm! row observations)))))))]
        (when-not (= :landed (:status receipt))
          (refuse! ::incomplete "No complete landing receipt"))
        (swap! state assoc :status :merged :cleanup :pending :hook-status :pending
               :locators (:locators (describe f)) :done (:published receipt))))
    (when-not (= :merged (:status @state)) (refuse! ::incomplete "No interrupted decision"))
    (if (:acknowledged? @state) (status f) (finish! f))))

(defn resolve-partial!
  "Explicitly accept the observed prefix and discard the unlanded remainder.
   The callback must acknowledge the business consequences and wallet outcome.
   This cannot turn a partial publication into a successful merge or remove
   anything already visible in a canonical store."
  [{:keys [state host] :as f} owner confirm!]
  (locking state
    (when-not (= owner (:owner @state)) (refuse! ::not-owner "Another owner holds this decision"))
    (when-not (and (= :merge (:operation @state)) (= :incomplete (:status @state)))
      (refuse! ::incomplete "No unresolved publication"))
    (let [id (get-in @state [:decision :state :id])
          {:keys [receipt]}
          (world/reconcile!
           host id
           (fn [row observations]
             (let [moves (get-in row [:approval :plan :order])]
               (and (not (contains? (:activation @(:state host)) id))
                    (some #(#{:pending :undispatched} (get observations %)) moves)
                    (every? #(#{:included :pending :undispatched} (get observations %)) moves)
                    (true? (confirm! row observations))))))]
      (when-not (= :reconciled (:status receipt))
        (refuse! ::incomplete "No explicit settlement of the partial result"))
      (swap! state assoc :operation :discard :status :discarded :cleanup :pending
             :hook-status :pending :reason :reconciled-prefix
             :locators (:locators (describe f)) :done (:published receipt))
      (finish! f))))

(defn retry!
  "Retry only a decided outcome's cleanup and acknowledgment."
  [f]
  (let [state (:state f)]
    (loop []
      (let [{:keys [status acknowledged? finishing?] :as prior} @state]
        (cond
          (not (#{:merged :discarded} status))
          (refuse! ::incomplete "Reconcile before retrying cleanup")

          ;; An in-flight callback may itself be waiting for its caller to
          ;; leave a control room. Observe pending work without joining it
          ;; under a room-close lock or consuming its acknowledgment twice.
          (or acknowledged? finishing?) (dvergr.rooms.settlement/status f)

          (compare-and-set! state prior (assoc prior :finishing? true)) (finish! f)
          :else (recur))))))

(defn abandon!
  "Shutdown can abandon ordinary work. A transferred or uncertain
   decision stays owned and must be reconciled."
  [f]
  (and (= :open (:status (status f)))
       (:acknowledged? (settle! f :discard {:reason :parent-ended}))))

(defn- dispose-one! [child reason deadline-ms]
  (let [{:keys [owner status] :as prior} (status child)
        opts {:reason reason :deadline-ms deadline-ms}]
    (case status
      :open (settle! child :discard opts)
      :partitioned
      (let [pending (into {}
                          (keep (fn [[leaf f]]
                                  (let [result (dispose-one! f reason deadline-ms)]
                                    (when-not (:acknowledged? result) [leaf result]))))
                          (:leaves @(:state child)))]
        (assoc prior :pending-children pending :acknowledged? (empty? pending)))
      :transferred
      ;; The standing hook accepts a final dismissal only after the parent
      ;; engine has actually ended. An ordinary discard cannot usurp it.
      (if (and (= :parent-ended reason) (sp/complete? (:parent-world child)))
        (settle! child :discard (assoc opts :owner owner))
        prior)
      (:merged :discarded) (retry! child)
      prior)))

(defn dispose-children! [parent reason deadline-ms]
  (into {}
        (keep (fn [child]
                (try
                  (let [result (dispose-one! child reason deadline-ms)]
                    (when-not (:acknowledged? result)
                      [(:id child) (assoc result :meta (:meta child))]))
                  (catch Throwable t
                    [(:id child) (assoc (status child) :meta (:meta child) :last-error t)]))))
        (children parent)))
