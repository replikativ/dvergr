(ns dvergr.rooms.world
  "Control plane for one durable room. The registry, ledger and decision
   journal remain outside its speculative worlds. All entry points are host
   operations. The host must exclude other processes and fence every mutation
   of grants and canonical guard inputs through the supplied with-fence!."
  (:require [clojure.set :as set]
            [datahike.api :as d]
            [datahike.core :as dc]
            [dvergr.agent.run :as run]
            [dvergr.resource :as budget]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.resource.recovery :as recovery]
            [dvergr.room.store :as store]
            [dvergr.rooms.world-publication :as journal]
            [dvergr.rooms.world-review :as review]
            [dvergr.scheduler.occurrence :as occurrence]
            [dvergr.system.db :as registry]
            [hasch.core :as hasch]
            [org.replikativ.spindel.core :as sp :refer [task]]
            [org.replikativ.spindel.stores :as stores]
            [org.replikativ.spindel.stores.store :as provider]))

(defonce ^:private hosts (atom {}))

(defn host [world] (get @hosts world))

(defn bind! [h world]
  (swap! hosts assoc world h)
  world)

(defn unbind! [world]
  (swap! hosts dissoc world)
  nil)

(defn- refuse! [type message]
  (throw (ex-info message {:type type})))

(defn active? [{:keys [state room]}]
  (and state (= :active (:phase @state)) (empty? (:pending @state))
       (= :open (run/admission room))))

(defn- require-active! [h]
  (when-not (active? h) (refuse! ::revoked "Room admission is closed")))

(defn begin-scope! [{:keys [state scopes] :as h} id]
  (locking state
    (require-active! h)
    (swap! scopes conj id)))

(defn end-scope! [{:keys [scopes]} id] (swap! scopes disj id))

(defn- save! [{:keys [directory state]} f & args]
  (locking state
    (reset! state (journal/save-room! directory @state (apply f @state args)))))

(defn- registry-grant-at! [{:keys [registrations room permits?]} db sid action]
  (let [incarnation (:incarnation room)
        {:keys [system-id owned?]} (get @registrations sid)
        row (d/pull db [:room/slug :room/archived-at] [:room/id incarnation])
        matches (filter #(= system-id (get-in % [:system :system/id]))
                        (registry/systems-for-room db incarnation))
        {:keys [permission system]} (first matches)]
    (when-not (and (= (:id room) (store/slug->room-id (:room/slug row)))
                   (nil? (:room/archived-at row)) (= 1 (count matches))
                   (or (not owned?) (= permission :owner))
                   (if permits?
                     (true? (permits? permission action))
                     (case action
                       :read (#{:owner :read-write :read} permission)
                       :write (#{:owner :read-write} permission)
                       false)))
      (refuse! ::revoked "Mount is unavailable or permission has changed"))
    ;; A revoke and regrant with the same permission is still a new decision.
    {:system (dissoc system :db/id) :permission permission
     :revision (d/q '[:find [?grant ?tx] :in $ ?room ?sid
                      :where [?r :room/id ?room] [?s :system/id ?sid]
                      [?g :grant/room ?r] [?g :grant/system ?s]
                      [?g :grant/id ?grant] [?g :grant/permission _ ?tx]]
                    db incarnation system-id)}))

(defn- grant-at! [{:keys [authorize registrations room] :as h} db sid action]
  (let [id (:system-id (get @registrations sid))]
    (when-not (uuid? id) (refuse! ::revoked "Unknown provider"))
    (if authorize
      (let [proof (authorize db room sid id action)]
        (when-not (and (map? proof) (some? (:revision proof)))
          (refuse! ::revoked "The host did not authorize this operation"))
        {:room (:incarnation room) :system id :action action :proof proof})
      (registry-grant-at! h db sid action))))

(defn- grant! [h sid action]
  (grant-at! h @(:registry h) sid action))

(defn- refresh-access! [{:keys [access registrations] :as h} db]
  ;; A failed or incomplete refresh denies access. Engine threads only
  ;; inspect this immutable snapshot and the local admission fence.
  (reset! access nil)
  (reset! access
          (into {}
                (for [sid (keys @registrations)]
                  [sid (set (filter (fn [action]
                                      (try (grant-at! h db sid action)
                                           (catch clojure.lang.ExceptionInfo e
                                             (when-not (= ::revoked (:type (ex-data e))) (throw e)))))
                                    [:read :write]))]))))

(defn access?
  "Spindel access predicate. Bind the root before installation so ordinary
   engine forks inherit the same gate. Do not do IO on the engine thread."
  ([{:keys [world-id] :as event}]
   (boolean (some (fn [[w _]] (when (= world-id (sp/world-id w)) (access? w event))) @hosts)))
  ([root {:keys [world-id sid operation operation-context registration]}]
   (boolean
    (when-let [{:keys [state access] :as h} (host root)]
      (let [allowed @access]
        (and allowed (= :active (:phase @state))
             (or (empty? (:pending @state))
                 (#{:publish :adopt} operation)
                 (and (= :read operation) (#{:publish :adopt} operation-context)))
             (case operation
               :membership (every? #(contains? % :read) (vals allowed))
               (and (not (and (or (= :publish operation)
                                  (and (= :adopt operation) (= world-id (sp/world-id root))))
                              (get-in @state [:catalog sid :proposal-only?])))
                    (= (:identity registration) (get-in @state [:catalog sid :identity]))
                    (contains? (get allowed sid)
                               (case operation
                                 (:read :restore) :read
                                 (:write :prepare :publish :adopt) :write
                                 nil))))))))))

(defn- admitted! [{:keys [state running] :as h} f]
  (locking state (require-active! h) (swap! running inc))
  (try (f) (finally (swap! running dec))))

(defn with-grant!
  "Fence admission and delivery, including delivery of already computed values.
   Writes hold the host fence through physical completion. Read callbacks must
   return realized values and must have no externally visible effects."
  [{:keys [with-fence!] :as h} sid action f]
  (admitted!
   h (fn []
       (let [invoke (fn []
                      (let [before (grant! h sid action)
                            value (try (f)
                                       (catch clojure.lang.ExceptionInfo error
                                         (if (= ::stores/denied (:type (ex-data error)))
                                           (throw (ex-info "Store access was revoked"
                                                           {:type ::revoked :sid sid} error))
                                           (throw error))))]
                        (require-active! h)
                        (when-not (= before (grant! h sid action))
                          (refuse! ::revoked "Authorization changed during use"))
                        value))]
         (if (= action :write) (with-fence! invoke) (invoke))))))

(defn- providers [h sids]
  (update-vals (select-keys @(:registrations h) sids) :provider))

(defn- additions [entries]
  (set (for [[sid {:keys [before]}] entries :when (nil? before)] sid)))

(defn- catalog [mounts]
  (let [entries
        (update-vals
         mounts
         (fn [{:keys [system-id owned? provider release! delete! proposal-only?]}]
           (when-not (and (uuid? system-id) (boolean? owned?) provider
                          (fn? release!) (or (not owned?) (fn? delete!)))
             (refuse! ::invalid-mount "A mount needs identity, ownership and cleanup"))
           (cond-> {:system-id system-id :owned? owned? :identity (provider/-identity provider)}
             proposal-only? (assoc :proposal-only? true))))]
    (doseq [k [:system-id :identity]]
      (when-not (= (count entries) (count (set (map k (vals entries)))))
        (refuse! ::invalid-mount "Two mounts cannot represent the same store")))
    entries))

(defn assert-canonical-write! [h sid]
  (when (:proposal-only? (get @(:registrations h) sid))
    (refuse! ::proposal-only "This Memory requires a separate proposal decision")))

(defn- check-publication! [h review]
  (doseq [[sid {:keys [before after]}] (get-in review [:state :entries])
          :when (not= before after)]
    (assert-canonical-write! h sid)))

(defn stage!
  "Record a new provider lease without changing any world's membership.
   Reopening the host requires the same physical identity, registry identity
   and policy. The caller must retain the lease on an uncertain outcome."
  [{:keys [with-fence! state registrations registry] :as h} sid mount]
  (admitted!
   h (fn []
       (with-fence!
         (fn []
           (locking state
             (require-active! h)
             (when (contains? @registrations sid)
               (refuse! ::invalid-mount "A provider is already registered under this name"))
             (let [next-mounts (assoc @registrations sid mount)
                   inventory (catalog next-mounts)
                   next-h (assoc h :registrations (atom next-mounts))
                   db @registry]
               (grant-at! next-h db sid :read)
               (save! h assoc :catalog inventory)
               (reset! registrations next-mounts)
               (refresh-access! h db)
               sid)))))))

(defn- recover-decisions! [{:keys [directory room state quiescent? recovered] :as h} records]
  (doseq [{:keys [approval] :as row} records
          :let [id (:id approval)]
          :when (not (contains? (:settled @state) id))]
    (let [new (additions (get-in approval [:plan :entries]))
          result (journal/recover! directory room id quiescent? (providers h new))]
      (swap! recovered assoc id result)
      (when-not (= :recovered (:status result))
        (refuse! ::unsettled "Prior publication could not be protected"))
      (save! h assoc-in [:pending id] {:status (:status row) :observations (:observations result)}))))

(defn- compatible-inventory? [prior inventory records]
  (let [previous (:catalog prior)
        omitted (set/difference (set (keys previous)) (set (keys inventory)))]
    (and (= inventory (select-keys previous (keys inventory)))
         (or (empty? omitted)
             (and (#{:active :unloaded} (:phase prior))
                  (empty? (:pending prior))
                  (every? #(contains? (:settled prior) (get-in % [:approval :id])) records)
                  (every? (fn [sid]
                            (let [{:keys [owned? proposal-only?]} (get previous sid)]
                              (and proposal-only? (false? owned?)
                                   (not (contains? (:members prior) sid)))))
                          omitted))))))

(defn admit!
  "Admit one cold room, or return its fenced host for reconciliation.
   Register durable member stores in the root first. :registrations includes
   providers held for unactivated proposals. The same directory and registry
   incarnation must survive restarts."
  [{:keys [id incarnation ctx] :as room}
   {:keys [registry directory registrations with-fence! quiescent?] :as opts}]
  (when-not (and (keyword? id) (uuid? incarnation) registry directory ctx
                 (fn? with-fence!) (fn? quiescent?) (lifecycle/ledger-of room))
    (refuse! ::invalid-room "A durable room requires registry, ledger, journal and host fences"))
  (with-fence!
    (fn []
      (let [records (journal/records directory)
            prior (journal/room-state directory)
            key [id incarnation (lifecycle/ledger-of room)]
            members (set (keys (stores/versions ctx)))
            inventory (catalog registrations)
            initial {:format 1 :room key :catalog inventory :members members
                     :phase :active :lease (random-uuid) :pending {} :settled #{} :activation #{} :completed #{}}
            state (atom prior)
            h (assoc opts :room room :state state :registrations (atom registrations)
                     :running (atom 0) :scopes (atom #{}) :reviews (atom {}) :recovered (atom {})
                     :access (atom nil) :listener (random-uuid)
                     :closing (atom nil) :wallets (atom #{}))]
        (when (or (host ctx) (seq (run/active-runs id))
                  (and (nil? prior) (seq records))
                  (not (set/subset? members (set (keys inventory))))
                  (and prior
                       (or (not= (select-keys prior [:format :room :members])
                                 (select-keys initial [:format :room :members]))
                           (not (compatible-inventory? prior inventory records)))))
          (refuse! ::wrong-room "Room identity, control ledger or provider inventory changed"))
        (when (= :retired (:phase prior)) (refuse! ::retired "Room is retired"))
        (when (and prior (not (true? (quiescent? prior))))
          (refuse! ::unsettled "Old operations are not proven quiescent"))
        (when (or (nil? prior) (#{:active :unloaded :unloading} (:phase prior)))
          (doseq [sid members] (grant! h sid :read)))
        (run/close-room-admission! room)
        ;; A host may drop an unused borrowed proposal lease on cold start.
        ;; Omission never resolves the revoked provider or dispatches cleanup.
        (when (and prior (not= inventory (:catalog prior)))
          (save! h assoc :catalog inventory))
        (if prior
          (when (#{:unloaded :unloading} (:phase prior))
            (save! h assoc :phase :active :lease (random-uuid) :completed #{}))
          (save! h (constantly initial)))
        (dc/listen-commits! registry (:listener h) #(refresh-access! h (:db-after %)))
        (refresh-access! h @registry)
        (bind! h ctx)
        (recover-decisions! h records)
        (recovery/ensure-ledger-recovered! room)
        (run/reconcile-orphaned-runs! room)
        (when (and (= :active (:phase @state)) (empty? (:pending @state)))
          (run/open-room-admission! id ctx))
        h))))

(defn- ensure-room! [h {:keys [ctx]}]
  (when-not (identical? h (host ctx))
    (refuse! ::wrong-room "World belongs to a different host")))

(defn workspace!
  "A reviewable working world within this room's lifetime."
  [h parent id]
  (ensure-room! h parent)
  (admitted! h #(let [child (review/fork! parent id)]
                  (bind! h (:ctx child))
                  (assoc child ::membership (set (keys (stores/versions (:ctx child))))))))

(defn attach!
  "Attach a provider already held by the host to a private workspace."
  [h workspace sid]
  (ensure-room! h workspace)
  (when (identical? (:ctx workspace) (:ctx (:room h)))
    (refuse! ::wrong-room "Canonical attachment requires a durable decision"))
  (with-grant! h sid :read
    #(stores/register! (:ctx workspace) sid (get-in @(:registrations h) [sid :provider]))))

(defn read! [h workspace sid f]
  (ensure-room! h workspace)
  (with-grant! h sid :read #(stores/view-in (:ctx workspace) sid f)))

(defn edit! [h workspace sid f]
  (ensure-room! h workspace)
  (when (identical? (:ctx workspace) (:ctx (:room h)))
    (refuse! ::wrong-room "Use a private workspace for edits"))
  (with-grant! h sid :write
    #(sp/value (sp/with-world (:ctx workspace) (task (stores/write sid f))))))

(defn- authority [h actor entries]
  (when-not actor (refuse! ::revoked "A review requires an actor"))
  {:actor actor :grants
   (into {} (for [[sid {:keys [before after]}] entries]
              [sid (grant! h sid (if (= before after) :read :write))]))})

(defn- own-review! [h actor parent state retention]
  (let [id (random-uuid)
        {:keys [status changes error]} @retention]
    (when (= status :failed) (throw error))
    (when (= status :conflict) (refuse! ::conflict "A review input changed"))
    (let [entries @changes
          decision (assoc state :id id :entries entries :authority (authority h actor entries))
          r {:state decision :retention retention :target (:ctx parent)
             :bindings (providers h (additions entries))}]
      (swap! (:reviews h) assoc id r)
      r)))

(defn frozen!
  "Borrow the exact retained cut of a stopped room. The caller owns its
   holder through this decision and every dependent settlement."
  [h parent id actor changes holder membership]
  (ensure-room! h parent)
  (let [entries @changes
        reads (set (for [[sid {:keys [before after]}] entries :when (= before after)] sid))
        state {:parent [(:id parent) (:incarnation parent) (sp/world-id (:ctx parent))]
               :fork id :borrowed? true
               :membership membership
               :writes (set/difference (set (keys entries)) reads) :reads reads}]
    (own-review! h actor parent state
                 (deliver (promise) {:status :retained :changes changes :holder holder}))))

(defn review!
  "Require the whole private delta. Every inherited unchanged registration is
   guarded, including inputs used only for authorization."
  [h parent child actor]
  (ensure-room! h parent)
  (ensure-room! h child)
  (admitted!
   h #((:with-fence! h)
       (fn []
         (let [delta @(stores/changes (:ctx child))
               writes (set (keys delta))
               reads (set/difference (set (keys (stores/versions (:ctx child)))) writes)
               bindings (providers h (additions delta))
               _ (authority h actor (merge (zipmap reads (repeat {})) delta))
               r (review/retain! parent child writes reads bindings)]
           (own-review! h actor parent (assoc (:state r) :membership (::membership child)) (:retention r)))))))

(defn- authorize! [h parent {:keys [state target] :as r} approved]
  (ensure-room! h parent)
  (when-not (and (identical? target (:ctx parent))
                 (= (:parent state) [(:id parent) (:incarnation parent) (sp/world-id target)])
                 (identical? r (get @(:reviews h) (:id state)))
                 (= approved state)
                 (= (:membership state) (set (keys (stores/versions target))))
                 (= (:authority state) (authority h (get-in state [:authority :actor]) (:entries state))))
    (refuse! ::unapproved "The exact decision, target or grant changed")))

(defn prepare! [h parent {:keys [state retention bindings] :as r} resolve!]
  (admitted!
   h #((:with-fence! h)
       (fn []
         (authorize! h parent r state)
         (own-review! h (get-in state [:authority :actor]) parent state
                      (stores/prepare! (review/retained retention) (:ctx parent)
                                       resolve! {:bindings bindings}))))))

(defn land! [h parent {:keys [retention bindings] :as r} approved]
  (admitted!
   h #((:with-fence! h)
       (fn []
         (authorize! h parent r approved)
         @(stores/land-in-fork! (:ctx parent) (review/retained retention) {:bindings bindings})))))

(defn release-review! [{:keys [state reviews]} r]
  (let [id (get-in r [:state :id])]
    (locking state
      (when (contains? (:pending @state) id)
        (refuse! ::unsettled "Reconcile publication before releasing its holder"))
      (when (identical? r (get @reviews id))
        (let [result (if (get-in r [:state :borrowed?])
                       {:status :deleted}
                       (stores/await-closed (stores/close! (:holder @(:retention r))) 10000))]
          (when (= :deleted (:status result)) (swap! reviews dissoc id))
          result)))))

(defn retire! [{:keys [room state with-fence!] :as h}]
  (with-fence!
    (fn []
      (when (= :active (:phase @state))
        (save! h assoc :phase :retiring)
        (run/close-room-admission! room))
      (:phase @state))))

(defn- once! [{:keys [state] :as h} sid op f]
  (let [id (hasch/uuid [(:room @state) sid op (when (= op :release) (:lease @state))])]
    (when-not (contains? (:completed @state) id)
      (f id)
      (save! h update :completed conj id))))

(defn- stop-anchor! [{:keys [room closing]}]
  (let [ctx (:ctx room)]
    (if-let [holder (or @closing (stores/holder ctx))]
      (do
        (reset! closing holder)
        (stores/close! holder)
        (stores/retry! holder)
        (= :deleted (:status (stores/await-closed holder 10000))))
      (do
        (sp/release-world! ctx)
        (sp/await-complete ctx 10000 nil)
        (sp/complete? ctx)))))

(defn- stop! [{:keys [room state running reviews recovered registrations wallets with-fence!] :as h}
              phase terminal]
  (with-fence!
    (fn []
      (when (and (= phase :unloading) (= :active (:phase @state)))
        (save! h assoc :phase :unloading)
        (run/close-room-admission! room))
      (doseq [id @wallets
              :when (#{:sealed :absent} (:state (lifecycle/await-closed! room id 0)))]
        (swap! wallets disj id))
      (cond
        (= terminal (:phase @state)) {:status terminal}
        (not= phase (:phase @state)) (refuse! ::active "Incompatible room lifecycle transition")
        (or (pos? @running) (seq @reviews) (seq @recovered) (seq (:pending @state))
            (seq @wallets) (seq @(:scopes h)) (seq (run/active-runs (:id room)))) {:status :pending}
        (not (stop-anchor! h)) {:status :pending}
        (and (= phase :retiring)
             (some (fn [[_ {:keys [provider owned?]}]] (and owned? (seq (stores/leftovers provider))))
                   @registrations)) {:status :pending}
        :else
        (do
          (doseq [[sid {:keys [release! owned? delete!]}] @registrations]
            (once! h sid :release release!)
            (when (and owned? (= phase :retiring)) (once! h sid :delete delete!)))
          (save! h assoc :phase terminal)
          (dc/unlisten-commits! (:registry h) (:listener h))
          (swap! hosts (fn [m] (into {} (remove (fn [[_ x]] (identical? x h))) m)))
          {:status terminal})))))

(defn drain!
  "Retry explicit retirement and purge. Effect callbacks must recognize
   their stable id after a lost acknowledgment."
  [h]
  (stop! h :retiring :retired))

(defn unload!
  "Stop a room for restart. Release leases without deleting any provider.
   Reopen the same incarnation with a new root and fresh provider leases."
  [h]
  (stop! h :unloading :unloaded))

(defn fire!
  "Claim once. Leave a claimed receipt on an interrupted evaluation, and a
   ready receipt on successful durable completion. Only delivery may retry."
  [{:keys [room wallets] :as h} conn schedule now funds work]
  (admitted!
   h (fn []
       (when-not (identical? conn (:conn (:store room)))
         (refuse! ::wrong-room "Schedule must use the room control store"))
       (when-let [receipt (occurrence/claim! conn (:id room) schedule now)]
         (let [id (:schedule.fire/claim receipt)]
           (run/start! room (:schedule.fire/agent receipt) (:schedule.fire/id receipt) nil {:id id})
           (swap! wallets conj id)
           (try
             (budget/allocate-run! room id nil funds)
             (let [line (work {:run-id id :receipt receipt})]
               (require-active! h)
               (run/finish! id :completed)
               (occurrence/save-result! conn receipt line))
             (catch Throwable e
               (run/finish! id :failed {:error e})
               (throw e))
             (finally
               (lifecycle/close-wallet! room id)
               (when (#{:sealed :absent} (:state (lifecycle/await-closed! room id 10000)))
                 (swap! wallets disj id)))))))))

(defn proposal
  "Return the exact business decision to approve. Order only backend advances."
  [{:keys [room with-fence!] :as h} {:keys [state] :as r} order]
  (admitted! h #(with-fence!
                  (fn []
                    (authorize! h room r state)
                    (check-publication! h r)
                    (journal/proposal (:id state) room r order)))))

(defn- settled [state id new]
  (-> state
      (update :members into new)
      (update :pending dissoc id)
      (update :settled conj id)))

(defn- activate! [{:keys [room state] :as h} id changes bindings]
  (when-not (contains? (:activation @state) id)
    (refuse! ::unapproved "No durable activation decision"))
  (let [result @(stores/activate! (:ctx room) changes {:bindings bindings})]
    (when (= :landed (:status result))
      (save! h settled id (keys bindings)))
    result))

(defn publish!
  "Dispatch once under exclusion. New membership is decided durably after
   backend publication and before it becomes visible in the root."
  [{:keys [room directory state with-fence!] :as h} {:keys [review] :as p} approved]
  (admitted!
   h #(with-fence!
       (fn []
         (locking state
           (require-active! h)
           (let [{:keys [id]} approved
                 {:keys [bindings retention]} review]
             (when-not (= approved (:state p))
               (refuse! ::unapproved "The publication approval changed"))
             (authorize! h room review (:state review))
             (check-publication! h review)
             (when (contains? (:settled @state) id)
               (refuse! ::duplicate "A settled decision cannot be dispatched again"))
             (save! h assoc-in [:pending id] {:status :intent})
             (let [result (journal/publish! directory room p approved)]
               (case (:status result)
                 :landed
                 (if (seq bindings)
                   (do
                     (save! h update :activation conj id)
                     (let [activation (activate! h id (review/retained retention) bindings)]
                       (if (= :landed (:status activation)) result
                           (assoc result :status :incomplete :activation activation))))
                   (do (save! h settled id nil) result))
                 :conflict
                 (do (save! h settled id nil) result)
                 (do
                   (save! h assoc-in [:pending id] (select-keys result [:status :published :remaining :unknown]))
                   result)))))))))

(defn reconcile!
  "Observe a physically quiescent decision without re-dispatching it.
   The callback must confirm separate business and wallet settlement using
   the evidence supplied. A dispatch with no durable activation never adopts."
  [{:keys [state recovered with-fence! directory room] :as h} id settled?]
  (with-fence!
    (fn []
      (locking state
        (when-not (contains? (:settled @state) id)
          (let [row (first (filter #(= id (get-in % [:approval :id])) (journal/records directory)))]
            (when-not (and row (get-in @state [:pending id]))
              (refuse! ::unknown "Unknown pending decision"))
            (when-not (get @recovered id) (recover-decisions! h [row]))
            (let [{:keys [observations changes]} (get @recovered id)
                  entries (get-in row [:approval :plan :entries])
                  new (additions entries)
                  auth (get-in row [:approval :authority])]
              (when (or (some #{:unknown} (vals observations))
                        (not (true? (settled? row observations))))
                (refuse! ::unsettled "Business or physical settlement is still pending"))
              (if (contains? (:activation @state) id)
                (do
                  (when-not (= auth (authority h (:actor auth) entries))
                    (refuse! ::revoked "Grant changed before recovered activation"))
                  (when-not (= :landed (:status (activate! h id changes (providers h new))))
                    (refuse! ::unsettled "Activation requires another observation")))
                (save! h settled id nil)))))
        (when-let [k (:holder (get @recovered id))]
          (when (= :deleted (:status (stores/await-closed (stores/close! k) 10000)))
            (swap! recovered dissoc id)))
        (when (and (= :active (:phase @state)) (empty? (:pending @state)))
          (run/open-room-admission! (:id room) (:ctx room)))
        {:status :settled :id id}))))
