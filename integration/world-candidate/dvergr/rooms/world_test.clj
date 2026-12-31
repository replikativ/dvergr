(ns dvergr.rooms.world-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as d]
            [dvergr.agent.run :as run]
            [dvergr.substrate.systems :as systems]
            [dvergr.chat.schema :as chat]
            [dvergr.resource :as budget]
            [dvergr.room.store.datahike :as control]
            [dvergr.rooms.world :as world]
            [dvergr.rooms.settlement :as settlement]
            [dvergr.rooms.world-publication :as journal]
            [dvergr.scheduler.occurrence :as occurrence]
            [dvergr.scheduler.schema :as schedule]
            [dvergr.system.db :as sdb]
            [kontor.governance :as governance]
            [org.replikativ.spindel.core :as sp]
            [org.replikativ.spindel.stores :as stores]
            [org.replikativ.spindel.stores.yggdrasil :as y]
            [yggdrasil.adapters.datahike :as dh])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.util Date]))

(defn- conn [flex]
  (let [cfg {:store {:backend :memory :id (random-uuid)} :schema-flexibility flex
             :keep-history? true :commit-graph? true}]
    (d/create-database cfg)
    (d/connect cfg)))

(defn- refusal [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(defn room-fixture
  "Exercise the admitted host with optional application stores. Each setup
   gets a fresh connection and returns a native system."
  ([extra f] (room-fixture extra identity f))
  ([extra configure f]
   (let [dir (.toFile (Files/createTempDirectory "world-room-" (make-array FileAttribute 0)))
         registry (conn :write)
         evidence (conn :write)
         dbs (merge {:base (conn :read) :attached (conn :read)}
                    (update-vals extra (fn [_] (conn :write))))
         id (random-uuid)
         chat-id (random-uuid)
         actions (atom [])
         mounts (into {} (for [[sid db] dbs]
                           [sid {:system-id (random-uuid) :owned? (= sid :base)
                                 :provider (when-not (contains? extra sid) (y/world-store (dh/create db)))
                                 :release! #(swap! actions conj [:release sid %])
                                 :delete! #(swap! actions conj [:delete sid %])}]))
         room {:id :transport :incarnation id :ctx (sp/world) :meta (atom {})}
         opts {:registry registry :registrations mounts :directory dir
               :with-fence! (fn [f] (locking registry (f)))
               :quiescent? (constantly true)}
         grant (random-uuid)]
     (try
       (d/transact registry sdb/schema)
       (d/transact registry [{:room/id id :room/slug "transport"}])
       (doseq [[sid {:keys [system-id owned?]}] mounts]
         (d/transact registry [{:system/id system-id :system/name (name sid) :system/type (get-in extra [sid :type] :kb)}])
         (d/transact registry [{:grant/id (if owned? grant (random-uuid))
                                :grant/room [:room/id id] :grant/system [:system/id system-id]
                                :grant/permission (if owned? :owner :read-write)}]))
       (chat/ensure-full-schema! evidence)
       (d/transact evidence [(merge (chat/create-chat-entity {:id chat-id :title "World"})
                                    {:room/slug "transport" :room/type :internal})])
       (budget/install-connection! evidence (:id room) chat-id)
       (d/transact evidence schedule/schema)
       (doseq [[sid {:keys [type setup]}] extra]
         (systems/register! (:ctx room) (setup (get dbs sid)) type {:id sid}))
       (systems/register! (:ctx room) (dh/create (:base dbs)) :kb {:id :base})
       (systems/register! (:ctx room) (dh/create evidence) :msgs {:id :control})
       (let [root (assoc room :store (control/make evidence))
             host (systems/admit! root (configure (update-in opts [:registrations :base] dissoc :provider)))]
         (f {:host host :room root :control evidence :dbs dbs :grant grant :registry registry
             :actions actions :opts opts :dir dir}))
       (finally
         (when-let [h (world/host (:ctx room))]
           (world/retire! h)
           (world/drain! h))
         (governance/ungovern! evidence)
         (run! #(d/release % true) (concat (vals dbs) [registry evidence]))
         (run! #(.delete %) (reverse (file-seq dir))))))))

(defn- fixture [f] (room-fixture {} f))

(deftest retirement-fences-inflight-reads
  (fixture
   (fn [{:keys [host actions room dir]}]
     (let [ready (promise)
           continue (promise)
           child (world/workspace! host room :worker)
           _ (world/edit! host child :base #(do (d/transact % [{:n 1}]) :ok))
           review (world/review! host room child :worker)
           cached (world/read! host room :base (constantly :cached))
           reader (future (refusal #(world/read! host room :base
                                                 (fn [_] (deliver ready true) (deref continue 10000 nil)))))]
       (is (= :cached cached))
       (is (= true (deref ready 10000 ::timeout)))
       (world/retire! host)
       (is (= :retiring (:phase (journal/room-state dir))))
       (is (= ::world/revoked (refusal #(world/with-grant! host :base :read (constantly cached)))))
       (is (= :pending (:status (world/drain! host))))
       (deliver continue true)
       (is (= ::world/revoked (deref reader 10000 ::timeout)))
       (is (= :pending (:status (world/drain! host))))
       (is (empty? @actions))
       (world/release-review! host review)
       (is (= :retired (:status (world/drain! host))))
       (is (= :retired (:status (world/drain! host))))
       (is (= {[:release :base] 1 [:release :attached] 1 [:delete :base] 1}
              (frequencies (map #(subvec % 0 2) @actions))))))))

(defn scheduled!
  "Run the work inside a real scheduled claim and verify charging, retry and closure."
  [{:keys [host room control]} perform!]
  (let [id (random-uuid)
        unit budget/schedule-admissions
        fire {:schedule/id id :schedule/agent-id :agent :schedule/kind :once
              :schedule/code "model" :schedule/active? true :schedule/next-fire (Date. 0)}
        charges (atom [])]
    (budget/install-unit! room {:symbol unit :name "Admission" :precision 0})
    (budget/mint! room {:id (random-uuid) :resources {unit 10M}})
    (d/transact control [fire])
    (let [row (d/pull @control '[*] [:schedule/id id])
          work (fn [{:keys [run-id]}]
                 (let [charge {:id (random-uuid) :resources {unit 2M}}]
                   (dotimes [_ 2]
                     (swap! charges conj (:status (budget/consume! room run-id charge))))
                   (perform!)
                   "ok"))
          execute #(world/fire! host control row (Date.) {unit 5M} work)
          receipt (execute)]
      (is (= :ready (:schedule.fire/state receipt)))
      (is (nil? (execute)))
      (is (= [:committed :duplicate] @charges))
      (is (= {unit 7M} (budget/balance room)))
      (is (empty? (run/active-runs (:id room))))
      (is (= 1 (count (occurrence/outstanding @control :ready)))))))

(deftest schedule-claims-and-wallets-survive-retries
  (fixture #(scheduled! % (constantly nil))))

(deftest late-attachment-and-two-helpers
  (fixture
   (fn [{:keys [host room dbs dir]}]
     (let [workspace (world/workspace! host room :coordinator)
           a (world/workspace! host workspace :a)
           b (world/workspace! host workspace :b)
           edit (fn [w n] (world/edit! host w :base #(do (d/transact % [{:n n}]) :ok)))
           read-n (fn [db] (set (d/q '[:find [?x ...] :where [?e :n ?x]] db)))]
       (edit a 1)
       (edit b 2)
       (let [one (world/review! host workspace a :coordinator)
             two (world/review! host workspace b :coordinator)]
         (is (= :landed (:status (world/land! host workspace one (:state one)))))
         (is (= :conflict (:status (world/land! host workspace two (:state two)))))
         (let [prepared (world/prepare! host workspace two
                                        (fn [{:keys [writer after]}]
                                          (d/transact writer (mapv #(hash-map :n %) (read-n after)))))]
           (world/release-review! host one)
           (world/release-review! host two)
           (is (= ::world/unapproved (refusal #(world/land! host workspace prepared (:state two)))))
           (is (= :landed (:status (world/land! host workspace prepared (:state prepared)))))
           (world/release-review! host prepared)))
       (world/attach! host workspace :attached)
       (let [r (world/review! host room workspace :human)
             proposal (world/proposal host r [:base])]
         (is (= #{1 2} (world/read! host workspace :base read-n)))
         (is (= ::world/unapproved (refusal #(world/publish! host proposal (dissoc (:state proposal) :authority)))))
         (is (= :landed (:status (world/publish! host proposal (:state proposal)))))
         (is (= #{1 2} (read-n @(:base dbs))))
         (is (= #{:base :attached} (:members (journal/room-state dir))))
         (is (= #{:base :attached} (set (keys (stores/versions (:ctx room))))))
         (world/release-review! host r))))))

(deftest grant-change-refuses-dispatch
  (fixture
   (fn [{:keys [host room grant registry dir]}]
     (let [work (world/workspace! host room :helper)]
       (world/edit! host work :base #(do (d/transact % [{:n 8}]) :ok))
       (let [r (world/review! host room work :agent)
             proposal (world/proposal host r [:base])]
         (d/transact registry [{:grant/id grant :grant/permission :read}])
         (is (= ::world/revoked (refusal #(world/publish! host proposal (:state proposal)))))
         (is (empty? (journal/records dir)))
         (world/release-review! host r))))))

(deftest private-scope-and-exact-base
  (fixture
   (fn [{:keys [host room]}]
     (let [child (world/workspace! host room :worker)
           w (systems/inherit! (:ctx room) (:ctx child))
           query #(set (d/q '[:find [?x ...] :where [?e :n ?x]] %))]
       (try
         (is (= #{:base} (set (keys (stores/versions w)))))
         (is (empty? (systems/registered w)))
         (is (nil? (systems/system w :base)))
         (is (nil? (systems/system w :control)))
         (is (identical? (systems/provider w :base) (systems/provider (:ctx room) :base)))
         (is (= ::systems/unsafe-result (refusal #(systems/read! w :base identity))))
         (is (= ::systems/unsafe-result (refusal #(systems/edit! w :base identity))))
         (is (= :ok (systems/edit! w :base #(do (d/transact % [{:n 42}]) :ok))))
         (is (= #{42} (systems/read! w :base query)))
         (is (= #{} (systems/read-base! w :base query)))
         (is (= #{} (systems/read! (:ctx room) :base query)))
         (is (= ::world/wrong-room (refusal #(systems/edit! (:ctx room) :base identity))))
         (finally
           (stores/await-closed (stores/close! w) 10000)
           (systems/forget-world-state! w)))))))

(deftest unload-does-not-retire-or-delete
  (fixture
   (fn [{:keys [host room dbs opts actions]}]
     (is (= :unloaded (:status (world/unload! host))))
     (is (= :unloaded (:status (world/unload! host))))
     (let [root (assoc room :ctx (sp/world) :meta (atom {}))
           _ (systems/register! (:ctx root) (dh/create (:base dbs)) :kb {:id :base})
           reopened (systems/admit! root (update-in opts [:registrations :base] dissoc :provider))]
       (is (world/active? reopened))
       (is (= :unloaded (:status (world/unload! reopened))))
       (is (= 4 (count (set @actions))))
       (is (every? #(= :release (first %)) @actions))))))

(defn open-scope [room & [opts]]
  (settlement/open! room (merge {:meta {:room-id :work}
                                 :inherit! systems/inherit!
                                 :provider-of systems/provider :metas systems/metas} opts)))

(deftest transfer-one-claim-and-retry-only-the-hook
  (fixture
   (fn [{:keys [room dbs]}]
     (let [scope (open-scope room)
           w (:world scope)
           calls (atom 0)]
       (systems/edit! w :base #(do (d/transact % [{:n 42}]) :ok))
       (settlement/freeze! scope)
       (sp/release-world! w)
       (sp/await-complete w 10000 nil)
       (settlement/transfer! scope :alice nil)
       (is (= 42 (settlement/view! w :base :after #(d/q '[:find ?n . :where [?e :n ?n]] %))))
       (is (= ::settlement/not-owner (refusal #(settlement/settle! scope :merge {:owner :bob}))))
       (let [result (settlement/settle! scope :merge
                                        {:owner :alice
                                         :on-merge (fn [_]
                                                     (when (= 1 (swap! calls inc))
                                                       (throw (ex-info "Lost reply" {}))))})
             head (d/commit-id @(:base dbs))]
         (is (= :merged (:status result)))
         (is (= :failed (:hook-status result)))
         (is (:acknowledged? (settlement/retry! scope)))
         (is (:acknowledged? (settlement/retry! scope)))
         (is (= 2 @calls))
         (is (= head (d/commit-id @(:base dbs))))
         (is (= ::settlement/settled (refusal #(settlement/settle! scope :discard {:owner :alice})))))))))

(deftest restore-exact-private-version
  (fixture
   (fn [{:keys [room]}]
     (let [scope (open-scope room)
           w (:world scope)]
       (systems/edit! w :base #(do (d/transact % [{:n 1}]) :ok))
       (let [basis (get (stores/versions w) :base)]
         (systems/edit! w :base #(do (d/transact % [{:n 2}]) :ok))
         (let [restored (open-scope room {:bases {:base {:snapshot (str basis)}}})]
           (is (= basis (get (stores/versions (:world restored)) :base)))
           (is (:acknowledged? (settlement/settle! scope :discard {})))
           (is (= #{1} (systems/read! (:world restored) :base
                                      #(set (d/q '[:find [?x ...] :where [?e :n ?x]] %)))))
           (is (:acknowledged? (settlement/settle! restored :discard {})))))))))

(deftest partition-retains-one-authority
  (fixture
   (fn [{:keys [room host]}]
     (let [scope (open-scope room)
           w (:world scope)
           actor :owner
           claim {:owner actor}
           split {:changes #{:base} :attachment #{:attached}}]
       (systems/edit! w :base #(do (d/transact % [{:n 42}]) :ok))
       (world/attach! host {:ctx w} :attached)
       (settlement/freeze! scope)
       (sp/release-world! w)
       (sp/await-complete w 10000 nil)
       (settlement/transfer! scope actor nil)
       (is (= ::settlement/invalid-partition
              (refusal #(settlement/partition! scope split claim))))
       (let [opts (assoc claim :independent? (fn [entries partition]
                                               (and (= (set (keys entries)) #{:base :attached})
                                                    (= partition split))))
             parts (settlement/partition! scope split opts)]
         (is (= parts (settlement/partition! scope split opts)))
         (is (= ::settlement/partitioned (refusal #(settlement/settle! scope :merge claim))))
         (is (:acknowledged? (settlement/settle! (:attachment parts) :discard claim)))
         (is (settlement/retained? w))
         (is (:acknowledged? (settlement/settle! (:changes parts) :merge claim)))
         (is (not (settlement/retained? w)))
         (is (= #{:base} (set (keys (stores/versions (:ctx room)))))))))))

(defn- fresh-root [room dbs]
  (let [root (assoc room :ctx (sp/world) :meta (atom {}))]
    (systems/register! (:ctx root) (dh/create (:base dbs)) :kb {:id :base})
    root))

(deftest a-rejected-root-releases-its-holder-and-cannot-reopen-admission
  (fixture
   (fn [{:keys [host room dbs opts]}]
     (let [other (fresh-root room dbs)
           open #(systems/admit! other (update-in opts [:registrations :base] dissoc :provider))]
       (is (= ::world/wrong-room (refusal open)))
       (systems/unload! (:ctx other))
       (is (sp/complete? (:ctx other)))
       (is (world/active? host))
       (world/unload! host)
       (is (= ::world/wrong-room (refusal #(world/resume! host))))
       (is (= ::world/unsettled (refusal #(world/reconcile! host (random-uuid) (constantly true)))))))))

(deftest startup-retries-ledger-recovery-without-admitting-another-root
  (fixture
   (fn [{:keys [host room dbs opts]}]
     (world/unload! host)
     (let [root (fresh-root room dbs)
           spec (update-in opts [:registrations :base] dissoc :provider)
           status (with-redefs [run/reconcile-orphaned-runs! (fn [_] (throw (ex-info "interrupted" {})))]
                    (refusal #(systems/admit! root spec)))
           pending (world/host (:ctx root))]
       (is (= ::world/unsettled status))
       (is (not (world/active? pending)))
       (is (= :closed (run/admission root)))
       (is (= ::world/wrong-room (refusal #(world/retry-admission! pending
                                                                   (assoc root :incarnation (random-uuid)) spec))))
       (is (identical? pending (world/retry-admission! pending root spec)))
       (is (world/active? pending))
       (is (= :unloaded (:status (world/unload! pending))))))))

(deftest only-a-durable-activation-can-install-a-late-mount-during-recovery
  (doseq [stage [:before-journal :before-activation :lost-ack :installed]]
    (fixture
     (fn [{:keys [host room dir]}]
       (let [workspace (world/workspace! host room :late)
             _ (world/attach! host workspace :attached)
             r (world/review! host room workspace :human)
             p (world/proposal host r [])
             id (get-in p [:state :id])
             save! journal/save-room!
             publish! journal/publish!
             stop! #(throw (ex-info "Simulated interruption" {:type ::interrupted}))
             interrupted
             (with-redefs [journal/publish! (if (= stage :before-journal) (fn [& _] (stop!)) publish!)
                           journal/save-room!
                           (fn [dir prior next]
                             (let [activation? (and (contains? (:activation next) id)
                                                    (not (contains? (:activation prior) id)))]
                               (when (or (and activation? (= stage :before-activation))
                                         (and (contains? (:settled next) id) (= stage :installed)))
                                 (stop!))
                               (let [written (save! dir prior next)]
                                 (when (and activation? (= stage :lost-ack)) (stop!))
                                 written)))]
               (refusal #(world/publish! host p (:state p))))
             approvals (atom [])
             confirm! (fn [record observations] (swap! approvals conj [(:status record) observations]) true)
             durable? (boolean (#{:lost-ack :installed} stage))]
         (is (= ::interrupted interrupted) (name stage))
         (is (not (world/active? host)))
         (is (= ::world/unsettled (refusal #(world/release-review! host r))))
         (is (= durable? (contains? (:activation (journal/room-state dir)) id)))
         (with-redefs [stores/publish! (fn [& _] (throw (AssertionError. "redispatch")))]
           (dotimes [_ 2] (is (= :settled (:status (world/reconcile! host id confirm!))))))
         (is (= 1 (count @approvals)))
         (is (= (if (= :before-journal stage) :undispatched :included)
                (get-in @approvals [0 1 :attached])))
         (is (= durable? (contains? (stores/versions (:ctx room)) :attached)))
         (is (= durable? (contains? (:members (journal/room-state dir)) :attached)))
         (is (world/active? host))
         (world/release-review! host r))))))

(deftest only-new-runs-can-omit-explicitly-detached-proposals
  (room-fixture
   {}
   (fn [opts]
     (-> opts
         (assoc-in [:registrations :attached :proposal-only?] true)
         (assoc :exclude-at-fork? (fn [_ _ sid _] (= :attached sid)))))
   (fn [{:keys [host room registry opts]}]
     (let [held (open-scope room)
           parent (assoc room :ctx (:world held) :id :workspace)
           _ (world/attach! host parent :attached)
           old (open-scope parent {:run-world? true})
           edit! (fn [f n] (systems/edit! (:world f) :base #(do (d/transact % [{:n n}]) :ok)))
           grant (d/q '[:find ?g . :in $ ?sid :where [?s :system/id ?sid] [?g :grant/system ?s]]
                      @registry (get-in opts [:registrations :attached :system-id]))]
       (is (contains? (stores/versions (:world old)) :attached))
       (edit! old 0)
       (d/transact registry [[:db/retract grant :grant/permission :read-write]])
       (is (= ::settlement/refused (refusal #(settlement/settle! old :merge {}))))
       (is (contains? (settlement/entries old) :attached))
       (is (:acknowledged? (settlement/settle! old :discard {})))
       (let [fresh (open-scope parent {:run-world? true})]
         (is (= #{:base} (set (keys (stores/versions (:world fresh))))))
         (edit! fresh 1)
         (is (:acknowledged? (settlement/settle! fresh :merge {})))
         (is (= #{1} (systems/read! (:ctx parent) :base
                                    #(set (d/q '[:find [?n ...] :where [?e :n ?n]] %))))))
       (let [fresh (open-scope parent {:run-world? true})]
         (edit! fresh 2)
         (d/transact registry [[:db/add grant :grant/permission :read-write]])
         (is (= ::settlement/refused (refusal #(settlement/settle! fresh :merge {}))))
         (is (:acknowledged? (settlement/settle! fresh :discard {}))))
       (is (:acknowledged? (settlement/settle! held :discard {})))))))
