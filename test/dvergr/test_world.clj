(ns dvergr.test-world
  "Admitted rooms for tests of private workspaces. Test authorization is
   limited to explicitly registered provider identities in this fixture."
  (:require [clojure.test :as t]
            [datahike.api :as d]
            [dvergr.discourse :as discourse]
            [dvergr.rooms.world :as world]
            [dvergr.rooms.settlement :as settlement]
            [dvergr.runtime.ctx :as ctx]
            [dvergr.substrate.systems :as systems]
            [dvergr.test-support :as support]
            [geschichte.repo :as repo]
            [org.replikativ.spindel.stores :as stores]
            [kontor.governance :as governance])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- register! [w sid {:keys [type system files] :or {type :kb}}]
  (cond
    system (do (systems/register! w system type {:id sid}) nil)
    (= :repo type) (support/register-repository! w sid (or files {"identity.txt" sid}))
    :else (support/register-datahike! w sid type)))

(defn with-room!
  "Run f in an admitted room with a fresh ledger and temporary journal.
   :systems maps sid to {:type :kb} or {:type :repo :files {path text}}.
   Supply :system to retain setup and cleanup ownership of a prepared adapter.
   :registrations is a map of approved pending provider mounts.
   Existing registrations on an explicitly supplied :ctx remain caller-owned."
  [{:keys [id systems registrations] :as opts} f]
  (let [w (or (:ctx opts) (ctx/world))
        id (or id (keyword (str "experiment-" (random-uuid))))
        store (support/ledger-store id)
        evidence (:conn store)
        dir (.toFile (Files/createTempDirectory "test-room-" (make-array FileAttribute 0)))
        owned (atom [])]
    (try
      (doseq [[sid spec] systems]
        (when-let [conn (register! w sid spec)] (swap! owned conj conn)))
      (let [inventory (into (or registrations {}) (for [sid (keys (systems/registered w systems/application-types))]
                                                    [sid {:system-id (random-uuid) :owned? false :release! (constantly nil)}]))
            spec {:incarnation (random-uuid)
                  :directory dir :registry evidence :registrations inventory
                  :with-fence! (fn [f] (locking inventory (f))) :quiescent? (constantly true)
                  :authorize (fn [_ _ sid system-id _]
                               (when (= system-id (get-in inventory [sid :system-id]))
                                 {:revision system-id}))}
            ;; A registry-backed fixture supplies real grants and revision
            ;; checks instead of the fixture's identity-only authority.
            spec (if-let [registry-spec (:world-spec opts)]
                   (merge (dissoc spec :authorize) registry-spec)
                   spec)
            room (discourse/make-room (assoc (dissoc opts :systems :registrations) :id id :ctx w :store store :world-spec spec))]
        (try (f room)
             (finally
               (t/is (nil? (discourse/close-room! room)) "The test room closed"))))
      (finally
        (when (world/host w) (systems/unload! w))
        (governance/ungovern! evidence)
        (run! #(d/release % true) (conj @owned evidence))
        (run! #(.delete %) (reverse (file-seq dir)))))))

(defn fork!
  "An isolated store scope in an admitted test room, without a runtime."
  [w opts]
  (let [room (:room (world/host w))]
    (settlement/open!
     (assoc room :ctx w)
     (merge {:inherit! systems/inherit! :metas systems/metas
             :forget! systems/forget-world-state! :provider-of systems/provider
             :meta {:room-id (:id room)}} opts))))

(defn discard! [fork]
  (let [result (settlement/settle! fork :discard {})]
    (t/is (:acknowledged? result) "The store scope joined before fixture cleanup")
    result))

(defn approve-addition!
  "Approve one new file against a moving parent. A stopped helper already
   owns its retained checkpoint. A live fork supplies guards for every
   unchanged store, including inputs used to authorize the publication."
  [parent fork path]
  (let [h (world/host (:ctx parent))
        scope (discourse/fork-handle fork)
        _ (t/is (identical? (:ctx parent) (:parent-world scope)))
        retained (:retention @(:state scope))
        w (:ctx fork)
        live-cut (fn []
                   (let [changed @(stores/changes w)]
                     (stores/retain! (stores/changes w (remove (set (keys changed)) (keys (stores/versions w)))))))
        {:keys [changes holder]} @(or retained (live-cut))
        membership (set (for [[sid {:keys [before]}] @changes :when before] sid))
        review (world/frozen! h parent (:id scope) :reviewer changes holder membership (:excluded scope))
        resolve! (fn [{:keys [before target after writer]}]
                   (when (or (repo/read (delay before) path) (repo/read (delay target) path))
                     (throw (ex-info "Destination is no longer absent" {})))
                   (repo/write! writer path (repo/read (delay after) path))
                   (repo/stage! writer [path])
                   (repo/commit! writer {:message "Accept reviewed addition"}))]
    (try
      (let [prepared (world/prepare! h parent review resolve!)
            prepared-holder (:holder @(:retention prepared))]
        (try
          (t/is (thrown? clojure.lang.ExceptionInfo (world/land! h parent prepared (:state review))))
          (if (identical? (:ctx parent) (get-in h [:room :ctx]))
            (let [proposal (world/proposal h prepared (vec (get-in prepared [:state :writes])))]
              (t/is (= :landed (:status (world/publish! h proposal (:state proposal))))))
            (t/is (= :landed (:status (world/land! h parent prepared (:state prepared))))))
          (finally
            (world/release-review! h prepared)
            (t/is (= :deleted (:status (stores/await-closed prepared-holder 1000)))))))
      (finally
        (world/release-review! h review)
        (when-not retained
          (t/is (= :deleted (:status (stores/await-closed (stores/close! holder) 10000)))))))))
