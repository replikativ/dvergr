(ns dvergr.rooms.world
  "Control plane for one durable room. The registry, ledger and decision
   journal remain outside its speculative worlds. All entry points are host
   operations. The host must exclude other processes and fence every mutation
   of grants and canonical guard inputs through the supplied with-fence!."
  (:require [clojure.java.io :as io]
            [clojure.set :as set]
            [datahike.api :as d]
            [datahike.core :as dc]
            [dvergr.agent.run :as run]
            [dvergr.resource :as budget]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.resource.recovery :as recovery]
            [dvergr.room.store :as store]
            [dvergr.rooms.completion :as completion]
            [dvergr.rooms.world-publication :as journal]
            [dvergr.rooms.world-review :as review]
            [dvergr.scheduler.occurrence :as occurrence]
            [dvergr.system.db :as registry]
            [hasch.core :as hasch]
            [org.replikativ.spindel.core :as sp :refer [task]]
            [org.replikativ.spindel.stores :as stores]
            [org.replikativ.spindel.stores.store :as provider]))

;; An experiment's grant set is immutable for the lifetime of its host.
;; Give it the same snapshot interface as a registry connection, without
;; treating writes to the evidence journal as changes of authority.
(deftype FixedRegistry [grants]
  clojure.lang.IDeref
  (deref [_] grants))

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

(defn- current? [{:keys [room] :as h}]
  (identical? h (host (:ctx room))))

(defn active? [{:keys [state room ready?] :as h}]
  (and state (current? h) @ready? (= :active (:phase @state)) (empty? (:pending @state))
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
    (let [next-state (apply f @state args)]
      (try
        (reset! state (journal/save-room! directory @state next-state))
        (catch Throwable error
          ;; Rename may have succeeded. Only accept the exact attempted
          ;; transition. A different writer or missing evidence closes access.
          (try
            (let [actual (journal/room-state directory)]
              (cond
                (= @state actual) nil
                (= (dissoc actual :revision) (dissoc next-state :revision)) (reset! state actual)
                :else (swap! state assoc :phase :uncertain)))
            (catch Throwable observation
              (swap! state assoc :phase :uncertain)
              (.addSuppressed error observation)))
          (throw error))))))

(defn- registry-grant-at! [{:keys [registrations room permits?]} db sid action]
  (let [incarnation (:incarnation room)
        {:keys [system-id owned?]} (get @registrations sid)
        row (d/pull db [:room/slug :room/archived-at] [:room/id incarnation])
        matches (filter #(= system-id (get-in % [:system :system/id]))
                        (registry/mounts-for-room db incarnation))
        {:keys [permission system]} (first matches)]
    (when-not (and (= (:id room) (store/slug->room-id (:room/slug row)))
                   (nil? (:room/archived-at row)) (= 1 (count matches))
                   (or (not (or owned? (:staged? (first matches)))) (= permission :owner))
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
  ([root {:keys [world-id sid sids operation registration operation-context]}]
   (boolean
    (when-let [{:keys [state access] :as h} (host root)]
      (let [allowed @access]
        (and allowed (= :active (:phase @state))
             (or (and @(:ready? h) (empty? (:pending @state)))
                 (and (= world-id (sp/world-id root))
                      (seq (:pending @state))
                      (#{:publish :adopt} (or operation-context operation))))
             (case operation
               :membership (every? #(contains? (get allowed %) :read) (or sids (keys allowed)))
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
  (try (completion/call! f) (finally (swap! running dec))))

(defn with-room!
  "Keep the canonical room alive through one admitted control operation.
   The caller supplies the room selected by the scheduler or service."
  [h {:keys [ctx incarnation id]} f]
  (when-not (and (identical? ctx (get-in h [:room :ctx]))
                 (= [id incarnation] ((juxt :id :incarnation) (:room h))))
    (refuse! ::wrong-room "Only the current canonical room owns this control operation"))
  (admitted! h f))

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

(defn refresh!
  "Follow the current canonical heads at the host root. Hold the same
   fence as publication and verify authority on every head we read."
  [{:keys [with-fence! registry room] :as h}]
  (admitted!
   h (fn []
       (with-fence!
         (fn []
           (require-active! h)
           (let [root (:ctx room)
                 grants (fn []
                          (let [db @registry]
                            (into {} (for [sid (keys (stores/versions root))]
                                       [sid (grant-at! h db sid :read)]))))
                 before (grants)]
             (stores/refresh! root)
             (require-active! h)
             (when-not (= before (grants))
               (refuse! ::revoked "Authorization changed during refresh"))
             :refreshed))))))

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

(defn- required-resolvers [h state]
  (into {} (for [sid (:writes state)
                 :let [resolve! (get-in @(:registrations h) [sid :prepare!])]
                 :when resolve!]
             [sid resolve!])))

(defn- require-prepared! [h state]
  (when (and (seq (required-resolvers h state)) (not (:prepared? state)))
    (refuse! ::requires-preparation "Prepare the application changes before approving them")))

(defn- check-publication! [h review]
  (require-prepared! h (:state review))
  (when-let [check! (:check-additions! h)]
    (when (seq (:bindings review))
      (check! (mapv #(get-in @(:registrations h) [% :system-id]) (keys (:bindings review))))))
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

(defn- quiescent-publication? [{:keys [quiescent? physical]} row]
  ;; A terminal response was received from this exact engine session.
  ;; A durable :dispatching row alone is never sufficient evidence.
  (or (and (= stores/session (get-in row [:approval :plan :session]))
           (contains? @physical (get-in row [:approval :id])))
      (true? (quiescent? row))))

(defn enroll!
  "Host decision to add a pre-existing, granted canonical store. No backend
   move is authorized. Record membership first, so a stopped process or a
   lost reply can resume registration without losing the durable decision.
   Existing children retain their original cuts."
  [{:keys [state room registrations with-fence!] :as h} sid]
  (admitted!
   h (fn []
       (with-fence!
         (fn []
           (locking state
             (require-active! h)
             (assert-canonical-write! h sid)
             (grant! h sid :read)
             (let [w (:ctx room)
                   {:keys [provider system-id]} (get @registrations sid)]
               (when-let [check! (:check-enroll! h)] (check! system-id))
               (when-not (contains? (:members @state) sid)
                 (save! h update :members conj sid))
               (when-not (contains? (stores/versions w) sid)
                 (stores/register! w sid provider))
               sid)))))))

(defn- protect! [{:keys [directory room recovered quiescent?] :as h} {:keys [approval]}]
  (let [id (:id approval)
        entries (get-in approval [:plan :entries])
        old (get @recovered id)
        remember! (fn [result]
                    ;; Retain every acquired holder, including a lost journal
                    ;; acknowledgement, until settlement has been confirmed.
                    (let [all (cond-> (:holders old #{})
                                (:holder result) (conj (:holder result)))]
                      (swap! recovered assoc id (assoc result :holders all))))]
    (when-not (and (= :recovered (:status old))
                   (= (set (keys entries)) (set (keys (:observations old))))
                   (not-any? #{:unknown} (vals (:observations old))))
      (let [result (try
                     (journal/recover! directory room id #(quiescent-publication? h %) (providers h (additions entries)))
                     (catch Throwable error
                       (when-let [result (:recovery (ex-data error))]
                         (remember! (assoc result :status :uncertain)))
                       (throw error)))]
        (remember! result)
        (when-not (and (= :recovered (:status result))
                       (= (set (keys entries)) (set (keys (:observations result)))))
          (refuse! ::unsettled "Prior publication could not be protected"))))
    (get @recovered id)))

(defn- recover-decisions! [{:keys [state] :as h} records]
  (doseq [{:keys [approval] :as row} records
          :let [id (:id approval)]
          :when (not (contains? (:settled @state) id))]
    (let [result (protect! h row)]
      (save! h update-in [:pending id] merge
             {:status (:status row) :approval approval :observations (:observations result)}))))

(defn- open-if-ready! [{:keys [room state ready?] :as h}]
  (when (and (current? h) @ready? (= :active (:phase @state)) (empty? (:pending @state)))
    (run/open-room-admission! (:id room) (:ctx room))))

(defn- recover-startup* [{:keys [registry directory room ready?] :as h}]
  (when-not (current? h) (refuse! ::wrong-room "Stale room host"))
  (when-not @ready?
    (try
      (refresh-access! h @registry)
      (recover-decisions! h (journal/records directory))
      (recovery/ensure-ledger-recovered! room)
      (run/reconcile-orphaned-runs! room)
      (reset! ready? true)
      (catch Throwable error
        (throw (ex-info "Startup recovery requires retry on the fenced host"
                        {:type ::unsettled :host h} error)))))
  (open-if-ready! h)
  h)

(defn- recover-startup! [h]
  (completion/call! #(recover-startup* h)))

(defn resume!
  "Retry startup on the same fenced host. Pending decisions require reconcile!
   before Run or application admission can reopen."
  [{:keys [with-fence!] :as h}]
  (with-fence! #(recover-startup! h)))

(defn retry-admission!
  "Re-enter hydration after the constructor failed on ledger recovery or a
   pending decision. Reuse the exact original leases and physical room."
  [{old :room :as h} {:keys [ctx id incarnation store]} {:keys [registry directory registrations]}]
  (when-not (and (identical? (:ctx old) ctx) (= (:id old) id)
                 (= (:incarnation old) incarnation)
                 (identical? (:conn (:store old)) (:conn store))
                 (identical? (:registry h) registry)
                 (= (.getCanonicalFile (io/file (:directory h))) (.getCanonicalFile (io/file directory)))
                 (= (update-vals registrations :system-id)
                    (update-vals @(:registrations h) :system-id)))
    (refuse! ::wrong-room "The recovering room's providers or control identity changed"))
  (resume! h))

(defn- reserve-root! [{:keys [room directory] :as h}]
  (locking hosts
    (let [path (.getCanonicalPath (io/file directory))]
      (when (some (fn [[_ old]]
                    (or (= path (.getCanonicalPath (io/file (:directory old))))
                        (= (:incarnation room) (get-in old [:room :incarnation]))))
                  @hosts)
        (refuse! ::wrong-room "An existing host owns this room or journal"))
      (bind! h (:ctx room)))))

(defn- compatible-inventory? [prior inventory records staged]
  (let [previous (:catalog prior)
        omitted (set/difference (set (keys previous)) (set (keys inventory)))]
    (and (= (apply dissoc previous omitted) (select-keys inventory (keys previous)))
         (set/subset? (set/difference (set (keys inventory)) (set (keys previous))) staged)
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
   incarnation must survive restarts. A host with immutable grants can
   supply a FixedRegistry and its own :authorize function instead of a
   live Datahike connection."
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
                     :running (atom 0) :scopes (atom #{}) :reviews (atom {}) :recovered (atom {}) :physical (atom #{})
                     :ready? (atom false) :access (atom nil)
                     :listener (when-not (instance? FixedRegistry registry) (random-uuid))
                     :closing (atom nil) :wallets (atom #{}))]
        (when (or (host ctx) (seq (run/active-runs id))
                  (and (nil? prior) (seq records))
                  (not (set/subset? members (set (keys inventory))))
                  (and prior
                       (or (not= (select-keys prior [:format :room :members])
                                 (select-keys initial [:format :room :members]))
                           (not (compatible-inventory? prior inventory records (:staged opts #{}))))))
          (refuse! ::wrong-room "Room identity, control ledger or provider inventory changed"))
        (when (= :retired (:phase prior)) (refuse! ::retired "Room is retired"))
        (when (and prior (not (true? (quiescent? prior))))
          (refuse! ::unsettled "Old operations are not proven quiescent"))
        (when (or (nil? prior) (#{:active :unloaded :unloading} (:phase prior)))
          (doseq [sid members] (grant! h sid :read)))
        (reserve-root! h)
        (try
          (run/close-room-admission! room)
        ;; A host may drop an unused borrowed proposal lease on cold start.
        ;; Omission never resolves the revoked provider or dispatches cleanup.
          (when (and prior (not= inventory (:catalog prior)))
            (save! h assoc :catalog inventory))
          (if prior
            (when (#{:unloaded :unloading} (:phase prior))
              (save! h assoc :phase :active :lease (random-uuid) :completed #{} :drained? false))
            (save! h (constantly initial)))
          (when-let [listener (:listener h)]
            (dc/listen-commits! registry listener #(refresh-access! h (:db-after %))))
          (catch Throwable error
            (unbind! ctx)
            (throw error)))
        (recover-startup! h)))))

(defn- ensure-room! [h {:keys [ctx]}]
  (when-not (identical? h (host ctx))
    (refuse! ::wrong-room "World belongs to a different host")))

(defn- excludable?
  [{:keys [exclude-at-fork? registrations room] :as h} db sid]
  (let [{:keys [proposal-only? system-id]} (get @registrations sid)]
    (and proposal-only? exclude-at-fork?
         (true? (exclude-at-fork? db room sid system-id))
         (try (grant-at! h db sid :read) false
              (catch clojure.lang.ExceptionInfo e
                (if (= ::revoked (:type (ex-data e))) true (throw e)))))))

(defn- exclusions-valid? [h excluded]
  (or (empty? excluded)
      (let [db @(:registry h)]
        (every? #(excludable? h db %) excluded))))

(defn run-cut!
  "A new Run may omit a detached proposal-only mount only under explicit
   host policy and denied read access. The exclusion is part of the new cut.
   Never remove a read guard from an existing decision."
  [{:keys [with-fence! registry exclude-at-fork?] :as h} parent opts]
  (ensure-room! h parent)
  (admitted!
   h (fn []
       (with-fence!
         (fn []
           (require-active! h)
           (let [w (:ctx parent)
                 excluded (if exclude-at-fork?
                            (let [db @registry]
                              (into #{} (filter #(excludable? h db %)) (keys (stores/versions w))))
                            #{})]
             {:world (stores/fork! w (cond-> opts (seq excluded) (assoc :exclude excluded)))
              :excluded excluded}))))))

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
  (when (sp/in-run?) (refuse! ::invalid-call "An edit requires a host thread"))
  (with-grant! h sid :write
    (fn []
      ;; Withdrawing the value wait cannot undo an accepted private write.
      (let [reply (promise)
            handle (sp/with-world (:ctx workspace) (task (stores/write sid f)))
            _ (sp/value-async handle (fn [value error?] (deliver reply [value error?])))
            [value error?] (completion/wait! reply)]
        (if error? (throw value) value)))))

(defn- authority [h actor entries]
  (when-not actor (refuse! ::revoked "A review requires an actor"))
  {:actor actor :grants
   (into {} (for [[sid {:keys [before after]}] entries]
              [sid (grant! h sid (if (= before after) :read :write))]))})

(defn check-authority!
  "Check a selected delta under the same live authority as final dispatch."
  [h entries]
  (admitted! h #(do (authority h :preflight entries) true)))

(declare release-review!)

(defn- own-review! [h actor parent state retention]
  (let [id (random-uuid)
        {:keys [status changes error]} (completion/wait! retention)]
    (when (= status :failed) (throw error))
    (when (= status :conflict) (refuse! ::conflict "A review input changed"))
    (try
      (let [entries @changes
            decision (assoc state :id id :entries entries :authority (authority h actor entries))
            r {:state decision :retention retention :target (:ctx parent)
               :bindings (providers h (additions entries))}]
        (swap! (:reviews h) assoc id r)
        r)
      (catch Throwable error
        ;; No caller received this review. Keep failed cleanup visible to
        ;; drain! without granting authority to use the retained versions.
        (when-not (:borrowed? state)
          (let [r {:state {:id id :cleanup-only? true} :retention retention}]
            (swap! (:reviews h) assoc id r)
            (try (release-review! h r)
                 (catch Throwable cleanup (.addSuppressed error cleanup)))))
        (throw error)))))

(defn frozen!
  "Borrow the exact retained cut of a stopped room. The caller owns its
   holder through this decision and every dependent settlement."
  [h parent id actor changes holder membership excluded]
  (ensure-room! h parent)
  (let [entries @changes
        reads (set (for [[sid {:keys [before after]}] entries :when (= before after)] sid))
        state {:parent [(:id parent) (:incarnation parent) (sp/world-id (:ctx parent))]
               :fork id :borrowed? true
               :membership (into membership excluded) :excluded excluded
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
                 (exclusions-valid? h (:excluded state))
                 (= (:membership state) (set (keys (stores/versions target))))
                 (= (:authority state) (authority h (get-in state [:authority :actor]) (:entries state))))
    (refuse! ::unapproved "The exact decision, target or grant changed")))

(defn prepare! [h parent {:keys [state retention bindings] :as r} resolve!]
  (admitted!
   h #((:with-fence! h)
       (fn []
         (authorize! h parent r state)
         ;; A prepared decision owns its new holder even if the source
         ;; decision borrowed one from the stopped workspace.
         (let [mandatory (required-resolvers h state)
               dispatch (fn [{:keys [sid] :as inputs}]
                          (if-let [resolver (or (mandatory sid) resolve!)]
                            (resolver inputs)
                            (refuse! ::conflict "Moved input needs explicit resolution")))]
           (own-review! h (get-in state [:authority :actor]) parent
                        (-> state (dissoc :borrowed?) (assoc :prepared? true))
                        (stores/prepare! (review/retained retention) (:ctx parent)
                                         dispatch {:bindings bindings :merge (set (keys mandatory))})))))))

(defn prepare-required!
  "A routine settlement may replay an application policy on the reviewed
   base only. A changed parent requires explicit re-preparation and approval."
  [h parent {:keys [state] :as review}]
  (if (seq (required-resolvers h state))
    (let [prepared (prepare! h parent review nil)]
      (when-not (= (update-vals (:entries state) :before)
                   (update-vals (get-in prepared [:state :entries]) :before))
        (release-review! h prepared)
        (refuse! ::conflict "Parent moved before application preparation"))
      prepared)
    review))

(defn land! [h parent {:keys [retention bindings] :as r} approved]
  (admitted!
   h #((:with-fence! h)
       (fn []
         (authorize! h parent r approved)
         (require-prepared! h (:state r))
         (completion/wait! (stores/land-in-fork! (:ctx parent) (review/retained retention) {:bindings bindings}))))))

(defn release-review! [{:keys [state reviews]} r]
  (let [id (get-in r [:state :id])]
    (locking state
      (when (contains? (:pending @state) id)
        (refuse! ::unsettled "Reconcile publication before releasing its holder"))
      (when (identical? r (get @reviews id))
        (let [result (if (get-in r [:state :borrowed?])
                       {:status :deleted}
                       (let [holder (:holder @(:retention r))]
                         (stores/close! holder)
                         (stores/retry! holder)
                         (stores/await-closed holder 10000)))]
          (when (= :deleted (:status result)) (swap! reviews dissoc id))
          result)))))

(defn retire! [{:keys [room state with-fence!] :as h}]
  (with-fence!
    (fn []
      (when (seq (:pending @state))
        (refuse! ::unsettled "Resolve pending publication before retirement"))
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

(defn- detach! [h terminal]
  (when (current? h)
    (when-let [listener (:listener h)]
      (dc/unlisten-commits! (:registry h) listener))
    (swap! hosts (fn [m] (into {} (remove (fn [[_ x]] (identical? x h))) m))))
  {:status terminal})

(defn- stop! [{:keys [room state running reviews recovered registrations wallets with-fence!] :as h}
              phase terminal]
  (with-fence!
    (fn []
      (when (and (= phase :unloading) (seq (:pending @state)))
        (refuse! ::unsettled "Resolve pending publication before unloading"))
      (when (and (= phase :unloading) (= :active (:phase @state)))
        (save! h assoc :phase :unloading)
        (run/close-room-admission! room))
      (doseq [r (vals @reviews) :when (get-in r [:state :cleanup-only?])]
        (release-review! h r))
      (doseq [id @wallets
              :when (#{:sealed :absent} (:state (lifecycle/await-closed! room id 0)))]
        (swap! wallets disj id))
      (cond
        (= terminal (:phase @state)) (detach! h terminal)
        (not= phase (:phase @state)) (refuse! ::active "Incompatible room lifecycle transition")
        (or (pos? @running) (seq @reviews) (seq @recovered) (seq (:pending @state))
            (seq @wallets) (seq @(:scopes h)) (seq (run/active-runs (:id room)))) {:status :pending}
        (not (stop-anchor! h)) {:status :pending}
        (and (= phase :retiring) (not (:drained? @state))
             (some (fn [[_ {:keys [provider owned?]}]] (and owned? (seq (stores/leftovers provider))))
                   @registrations)) {:status :pending}
        :else
        (do
          (when-not (:drained? @state)
            (save! h assoc :drained? true))
          (doseq [[sid {:keys [release! owned? delete!]}] @registrations]
            (once! h sid :release release!)
            (when (and owned? (= phase :retiring)) (once! h sid :delete delete!)))
          (save! h assoc :phase terminal)
          (detach! h terminal))))))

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

(defn- settled
  ([state id new] (settled state id new :landed))
  ([state id new outcome]
   (let [{:keys [approval observations]} (get-in state [:pending id])
         published (case outcome
                     :landed (:writes approval)
                     :conflict #{}
                     (into #{} (filter #(= :included (get observations %)))
                           (get-in approval [:plan :order])))]
     (-> state
         (update :members into new)
         (update :pending dissoc id)
         (update :settled conj id)
         (assoc-in [:receipts id] {:status outcome :published published})))))

(defn receipt
  "Read a settled decision in the exact host that owned it."
  [h id]
  (get-in @(:state h) [:receipts id]))

(defn boot-receipt!
  "Before legacy fork cleanup, prove the room and decision match. No
   backend dispatch was possible if neither an intent nor a dispatch
   record exists. Check only after recovering an exclusive cold host."
  [{:keys [state directory with-fence!] :as h} {:keys [room decision]}]
  (with-fence!
    (fn []
      (when-not (and (active? h) (= room (:room @state)) (uuid? decision)
                     (not (contains? @(:reviews h) decision)))
        (refuse! ::unsettled "The recovering room has not settled this publication"))
      (or (receipt h decision)
          (when-not (or (contains? (:settled @state) decision)
                        (some #(= decision (get-in % [:approval :id])) (journal/records directory)))
            {:status :undispatched :published #{}})
          (refuse! ::unsettled "The publication receipt is unavailable")))))

(defn- activate! [{:keys [room state] :as h} id changes bindings]
  (when-not (contains? (:activation @state) id)
    (refuse! ::unapproved "No durable activation decision"))
  (let [result (completion/wait! (stores/activate! (:ctx room) changes {:bindings bindings}))]
    (when (= :landed (:status result))
      ;; Activation intent is durable and admission is still fenced. Recovery
      ;; can repeat this exact registry operation before reopening the room.
      (when-let [activate! (:activate-grants! h)]
        (activate! (mapv #(get-in @(:registrations h) [% :system-id]) (keys bindings))))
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
              (try
                (save! h assoc-in [:pending id] {:status :intent :approval approved})
                (let [result (journal/publish! directory room
                                               (assoc p :completed! (fn [] (swap! (:physical h) conj id))) approved)]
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
                    (do (save! h settled id nil :conflict) result)
                    (do
                      (save! h update-in [:pending id] merge (select-keys result [:status :published :remaining :unknown]))
                      result)))
                (finally
                  (if (contains? (:pending @state) id)
                    (run/close-room-admission! room)
                    (swap! (:physical h) disj id))))))))))

(defn- pending-row [{:keys [directory state quiescent?]} id]
  (let [pending (get-in @state [:pending id])
        recorded (first (filter #(= id (get-in % [:approval :id])) (journal/records directory)))]
    (when-not pending (refuse! ::unknown "Unknown pending decision"))
    (cond
      recorded recorded
      ;; The dispatch record is durable before any backend can be called.
      ;; An intent by itself can only have stopped before that boundary.
      (and (= :intent (:status pending)) (= id (get-in pending [:approval :id]))
           (not (contains? (:activation @state) id)) (true? (quiescent? pending)))
      (assoc pending :status :undispatched)
      :else (refuse! ::unsettled "Publication evidence is unavailable"))))

(defn- release-recovered! [recovered id]
  (doseq [holder (:holders (get @recovered id))]
    (stores/close! holder)
    (stores/retry! holder)
    (when-not (= :deleted (:status (stores/await-closed holder 10000)))
      (refuse! ::unsettled "Recovered holder cleanup remains pending")))
  (swap! recovered dissoc id))

(defn- reconcile*
  [{:keys [state recovered with-fence! ready?] :as h} id settled? reopen?]
  (with-fence!
    (fn []
      (locking state
        (when-not (and (current? h) @ready?)
          (refuse! ::unsettled "Resume startup on the current host first"))
        (when-not (contains? (:settled @state) id)
          (let [row (pending-row h id)
                entries (get-in row [:approval :plan :entries])
                {:keys [observations changes]}
                (if (= :undispatched (:status row))
                  {:observations (zipmap (keys entries) (repeat :undispatched))}
                  (protect! h row))
                auth (get-in row [:approval :authority])]
            (when (some #{:unknown} (vals observations))
              (refuse! ::unsettled "Physical settlement is still pending"))
            (when-not (get-in @state [:pending id :confirmed?])
              (when-not (true? (settled? row observations))
                (refuse! ::unsettled "Business settlement is still pending"))
              (save! h update-in [:pending id] merge {:confirmed? true :observations observations}))
            (if (contains? (:activation @state) id)
              (do
                (when-not (and (exclusions-valid? h (get-in row [:approval :excluded]))
                               (= auth (authority h (:actor auth) entries)))
                  (refuse! ::revoked "Grant changed before recovered activation"))
                (when-not (= :landed (:status (activate! h id changes (providers h (additions entries)))))
                  (refuse! ::unsettled "Activation requires another observation")))
              (let [landed? (and (empty? (additions entries))
                                 (every? #(= :included (get observations %)) (get-in row [:approval :writes]))
                                 (every? #(= :unchanged (get observations %)) (get-in row [:approval :reads])))]
                (save! h settled id nil (if landed? :landed :reconciled))))))
        (release-recovered! recovered id)
        (swap! (:physical h) disj id)
        (when reopen? (open-if-ready! h))
        {:status :settled :id id :receipt (receipt h id)}))))

(defn reconcile!
  "Observe a physically quiescent decision without re-dispatching it.
   The callback must confirm separate business and wallet settlement using
   the evidence supplied. It must be idempotent by approval id. A dispatch
   with no durable activation never adopts."
  [h id settled?]
  (completion/call! #(reconcile* h id settled? true)))

(defn reconcile-cold!
  "Host-only reconciliation of a withheld boot decision. Keep admission
   closed until a fresh boot can also restore the registered room and
   perform receipt-driven fork cleanup."
  [h id settled?]
  (when-not (and (not (active? h)) (= :closed (run/admission (:room h))))
    (refuse! ::wrong-room "The room is not withheld"))
  (completion/call! #(reconcile* h id settled? false)))
