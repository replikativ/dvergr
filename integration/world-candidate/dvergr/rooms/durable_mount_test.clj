(ns dvergr.rooms.durable-mount-test
  (:require [clojure.java.io :as io]
            [dvergr.resource :as budget]
            [dvergr.rooms.world-publication :as journal]
            [dvergr.rooms.workspace-test :as files]
            [dvergr.scheduler.occurrence :as occurrence]
            [geschichte.repo :as repo]
            [clojure.test :as test :refer [deftest is]]
            [datahike.api :as d]
            [dvergr.room.store :as store]
            [dvergr.drive.core :as drive]
            [dvergr.room.store.datahike :as control]
            [dvergr.rooms.world :as world]
            [dvergr.rooms.settlement :as settlement]
            [dvergr.rooms.world-test :as wt]
            [yggdrasil.adapters.datahike :as dh]
            [dvergr.substrate.datahike :as sdh]
            [dvergr.substrate.geschichte :as gs]
            [dvergr.substrate.home-lock :as home]
            [dvergr.substrate.paths :as paths]
            [dvergr.substrate.systems :as systems]
            [dvergr.system.db :as db]
            [dvergr.system.rooms :as rooms]
            [org.replikativ.spindel.stores :as stores])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.util.concurrent TimeUnit]))

(defn- open! [w slug]
  (let [spec (rooms/world-spec w slug)
        room {:ctx w :meta (atom {}) :id (store/slug->room-id slug)
              :store (control/make (rooms/msgs-conn-for-slug w slug))
              :incarnation (:incarnation spec)}]
    (systems/admit! room spec)
    room))

(defn- stop! []
  (rooms/release-room-stores!)
  (db/reset-conn!)
  (home/release!))

(deftest reopen-a-durable-room
  (let [dir (.toFile (Files/createTempDirectory "dvergr-room-" (make-array FileAttribute 0)))
        old (paths/home-override)
        slug "transport"]
    (paths/set-home! (.getPath dir))
    (try
      (let [{:keys [room-id room-ctx kb-path repo-path]}
            (with-redefs-fn {#'gs/import-seed! (fn [& _] (throw (ex-info "offline" {})))}
              #(rooms/provision-room! {:slug slug :name "Transport" :type :internal}))
            root (open! room-ctx slug)
            repo (rooms/repo-system-name repo-path)
            kb (rooms/kb-system-name kb-path)
            registered (stores/versions room-ctx)
            h (world/host room-ctx)
            child (world/workspace! h root :helper)
            w (systems/inherit! room-ctx (:ctx child))]
        (is (= room-id (:incarnation root)))
        (is (= #{repo kb} (set (keys registered))))
        (is (not (contains? (systems/metas w) :msgs)))
        (is (= (registered kb) (systems/read! w kb d/commit-id)))
        (is (nil? (systems/system w kb)))
        (is (= :deleted (:status (stores/await-closed (stores/close! w) 10000))))
        (systems/forget-world-state! w)
        (stop!)
        (rooms/hydrate-room! (db/room-by-slug slug) {})
        (let [again (open! (rooms/room-ctx-for room-id) slug)]
          (is (= room-id (:incarnation again)))
          (is (= registered (stores/versions (:ctx again))))))
      (finally
        (try (stop!)
             (finally (paths/set-home! old)))
        (run! #(.delete %) (reverse (file-seq dir)))))))

(deftest a-late-proposal-only-mount-stays-private
  (wt/room-fixture
   {}
   (fn [{:keys [host room registry]}]
     (let [sid "memory" id (random-uuid)
           cfg {:store {:backend :memory :id id} :schema-flexibility :read}
           _ (d/create-database cfg)
           conn (d/connect cfg)
           release! (fn [_] (d/release conn true))
           actor (world/workspace! host room :agent)
           run (world/workspace! host actor :run)
           spec {:system-id id :owned? false :release! release! :proposal-only? true}]
       (d/transact registry [{:system/id id :system/type :kb :system/name sid}])
       (d/transact registry [{:grant/id (random-uuid) :grant/room [:room/id (:incarnation room)]
                              :grant/system [:system/id id] :grant/permission :read-write}])
       (is (= sid (systems/stage! (:ctx room) sid (dh/create conn) :kb spec)))
       (is (not (systems/has? (:ctx actor) sid)))
       (is (not (systems/has? (:ctx room) sid)))
       (systems/attach! (:ctx run) sid)
       (let [original (d/commit-id @conn)]
         (systems/edit! (:ctx run) sid #(do (d/transact % [{:edit "local"}]) :ok))
         (let [review (world/review! host actor run :agent)]
           (is (= :landed (:status (world/land! host actor review (:state review)))))
           (world/release-review! host review))
         (is (= original (systems/read-origin! (:ctx actor) sid d/commit-id)))
         (is (not= original (systems/read! (:ctx actor) sid d/commit-id)))
         (let [review (world/review! host room actor :agent)]
           (is (= ::world/proposal-only
                  (try (world/proposal host review [sid]) nil
                       (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
           (world/release-review! host review))
         (is (= original (d/commit-id @conn)))
         (is (not (systems/has? (:ctx room) sid))))))))

(deftest read-only-attachment
  (wt/room-fixture
   {}
   (fn [{:keys [host room registry dbs]}]
     (let [child (world/workspace! host room :worker)
           w (:ctx child)
           id (:system-id (systems/registration w :attached))]
       (try
         (let [grant (d/q '[:find ?g . :in $ ?id :where [?s :system/id ?id] [?g :grant/system ?s]]
                          @registry id)]
           (d/transact registry [[:db/add grant :grant/permission :read]]))
         (systems/attach! w :attached)
         (is (= (d/commit-id @(:attached dbs)) (systems/read! w :attached d/commit-id)))
         (is (= ::world/revoked (try (systems/edit! w :attached (constantly :unexpected)) nil
                                     (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
         (finally (stores/await-closed (stores/close! w) 10000)))))))

(deftest cold-start-without-reopening-an-unused-proposal-mount
  (wt/room-fixture
   {}
   (fn [{:keys [host room dbs opts]}]
     (let [id (random-uuid)
           release! (fn [_] nil)
           spec {:system-id id :owned? false :proposal-only? true :release! release!}
           initial (fn [options]
                     (let [root (assoc room :ctx (org.replikativ.spindel.core/world) :meta (atom {}))]
                       (systems/register! (:ctx root) (dh/create (:base dbs)) :kb {:id :base})
                       (systems/admit! root (update-in options [:registrations :base] dissoc :provider))))]
       (is (= :unloaded (:status (world/unload! host))))
       ;; An ordinary pending mount must still be present on reopen.
       (is (= ::world/wrong-room
              (try (initial (update opts :registrations dissoc :attached)) nil
                   (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
       (let [h (initial opts)
             cfg {:store {:backend :memory :id id} :schema-flexibility :read}
             _ (d/create-database cfg)
             conn (d/connect cfg)]
         (try
           (d/transact (:registry h) [{:system/id id :system/name "borrowed" :system/type :kb}])
           (d/transact (:registry h) [{:grant/id (random-uuid) :grant/permission :read
                                       :grant/system [:system/id id]
                                       :grant/room [:room/id (:incarnation room)]}])
           (world/stage! h :borrowed (systems/mount (dh/create conn) :kb spec))
           (is (= :unloaded (:status (world/unload! h))))
           (let [fresh (initial opts)]
             (is (world/active? fresh))
             (is (not (contains? (:catalog @(:state fresh)) :borrowed)))
             (is (= :unloaded (:status (world/unload! fresh)))))
           (finally (d/release conn true) (d/delete-database cfg))))))))

(deftest promote-a-staged-database-and-reopen
  (let [dir (.toFile (Files/createTempDirectory "dvergr-stage-" (make-array FileAttribute 0)))
        old (paths/home-override)
        slug "late-database"]
    (paths/set-home! (.getPath dir))
    (try
      (let [{:keys [room-id room-ctx]}
            (with-redefs-fn {#'gs/import-seed! (fn [& _] (throw (ex-info "offline" {})))}
              #(rooms/provision-room! {:slug slug :name "Late database" :type :internal}))
            root (open! room-ctx slug)
            h (world/host room-ctx)
            scratch (settlement/open! root {:inherit! systems/inherit! :metas systems/metas
                                            :forget! systems/forget-world-state!})
            _ (rooms/create-room-db! (:world scratch) room-id "new" :schema-flexibility :read)
            provisional (first (rooms/room-data-dbs (:world scratch) room-id))
            child (world/workspace! h root :agent)
            peer (world/workspace! h root :peer)
            w (:ctx child)
            db (rooms/create-room-db! w room-id "new" :schema-flexibility :read)
            sid (-> (rooms/room-data-dbs w room-id) first :path rooms/data-system-name)
            read-x #(sdh/with-db!
                      % (fn [view] (d/q '[:find ?x . :where [_ :x ?x]] view)))]
        (is db)
        (is (thrown? Exception (db/attach! room-id (:system-id provisional) :read)))
        (is (= ::rooms/unpublished-grant
               (try (world/enroll! h sid) nil
                    (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
        (is (not (contains? (:members @(:state h)) sid)))
        (is (empty? (rooms/room-data-dbs room-id)))
        (is (nil? (rooms/room-db-conn room-ctx room-id "new")))
        (is (nil? (rooms/room-db-conn (:ctx peer) room-id "new")))
        (is (true? (:writable? (rooms/room-database-by-name w room-id "new"))))
        (sdh/edit! db (fn [writer] (d/transact writer [{:x 42}]) :ok))
        (is (= 42 (read-x db)))
        (let [r (world/review! h root child :human)
              p (world/proposal h r [sid])]
          (is (= :landed (:status (world/publish! h p (:state p)))))
          (world/release-review! h r))
        (is (= ::db/name-conflict
               (try (db/check-data-names! room-id [(:system-id provisional)]) nil
                    (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
        (is (:acknowledged? (settlement/settle! scratch :discard {})))
        (is (.exists (clojure.java.io/file (:path provisional))))
        (is (= ["new"] (mapv :slug (rooms/room-data-dbs room-id))))
        (is (= 42 (read-x (rooms/room-db-conn room-ctx room-id "new"))))
        (is (nil? (rooms/room-db-conn (:ctx peer) room-id "new")))
        (doseq [workspace [child peer]]
          (is (= :deleted (:status (stores/await-closed (stores/close! (:ctx workspace)) 10000)))))
        (let [drive (drive/ensure-room-drive! room-ctx room-id)]
          (is (empty? (drive/ls drive)))
          (drive/store-in-room! room-ctx room-id ["web"] "traffic.txt" (.getBytes "traffic" "UTF-8"))
          (is (= "traffic.txt" (:fs.node/name (drive/resolve-path drive "web/traffic.txt")))))
        (stop!)
        (is (not (.exists (clojure.java.io/file (:path provisional)))))
        (is (nil? (db/system-by-id (:system-id provisional))))
        (rooms/hydrate-room! (db/room-by-slug slug) {})
        (let [again (open! (rooms/room-ctx-for room-id) slug)]
          (is (= "traffic.txt" (:fs.node/name (drive/resolve-path
                                               (drive/room-drive-conn (:ctx again) room-id)
                                               "web/traffic.txt"))))
          (is (= 42 (read-x (rooms/room-db-conn (:ctx again) room-id "new"))))))
      (finally
        (try (stop!) (finally (paths/set-home! old)))
        (run! #(.delete %) (reverse (file-seq dir)))))))

(def ^:private slug "transport")

(defn- approval! []
  (let [{:keys [room-ctx repo-path]}
        (with-redefs-fn {#'gs/import-seed! (fn [& _] (throw (ex-info "offline" {})))}
          #(rooms/provision-room! {:slug slug :name "Transport" :type :internal}))
        room (open! room-ctx slug)
        host (world/host room-ctx)
        sid (rooms/repo-system-name repo-path)
        control (rooms/msgs-conn-for-slug room-ctx slug)
        result (promise)]
    (gs/select-workspace! room-ctx sid)
    (gs/with-canonical! (gs/current-workspace room-ctx)
      #(repo/write! (:conn %) "seed.txt" (.getBytes "old" "UTF-8")))
    (wt/scheduled! {:room room :host host :control control}
                   #(deliver result (files/prepare-collaboration! host room sid)))
    [host (deref result 0 nil)]))

(defn -main [dir]
  (when-not (and (Boolean/getBoolean "dvergr.test.room-child")
                 (.isDirectory (io/file dir))
                 (= 0 (count (.listFiles (io/file dir)))))
    (throw (ex-info "Expected a fresh child home" {})))
  (paths/set-home! dir)
  (binding [test/*report-counters* (ref test/*initial-report-counters*)]
    (let [[host proposal] (approval!)
          publish d/compare-and-fast-forward!]
      (when-not (and proposal (test/successful? @test/*report-counters*))
        (throw (ex-info "Collaboration failed before dispatch" {})))
      ;; The backend advances durably. The host never sees its response.
      (with-redefs [d/compare-and-fast-forward!
                    (fn [conn expected prepared]
                      (publish conn expected prepared)
                      (.halt (Runtime/getRuntime) 17))]
        (world/publish! host proposal (:state proposal)))
      (throw (ex-info "Did not reach publication" {})))))

(defn- crash! [dir]
  (let [log (io/file dir "writer.log")
        home (io/file dir "home")
        _ (.mkdir home)
        cmd [(str (io/file (System/getProperty "java.home") "bin" "java"))
             "-Ddvergr.test.room-child=true" "-Dspindel.missing-state=throw"
             "-Xmx1100m" "-XX:TieredStopAtLevel=1" "-XX:ActiveProcessorCount=2"
             "-cp" (System/getProperty "java.class.path")
             "clojure.main" "-m" "dvergr.rooms.durable-mount-test" (.getPath home)]
        child (.start (doto (ProcessBuilder. ^java.util.List cmd)
                        (.redirectErrorStream true)
                        (.redirectOutput log)))]
    (try
      (when-not (and (.waitFor child 240 TimeUnit/SECONDS) (= 17 (.exitValue child)))
        (throw (ex-info "Child failed to publish" {:log (slurp log)})))
      home
      (finally
        (when (.isAlive child)
          (.destroyForcibly child)
          (.waitFor child))))))

(defn- recover-collaboration! []
  (let [row (db/room-by-slug slug)
        _ (rooms/hydrate-room! row {})
        w (rooms/room-ctx-for (:room/id row))
        room (open! w slug)
        h (world/host w)
        control (rooms/msgs-conn-for-slug w slug)
        records (journal/records (:directory h))
        {:keys [approval status]} (first records)
        {:keys [plan id]} approval
        sid (first (:order plan))
        session (:session plan)
        provider (systems/provider w sid)
        confirmations (atom 0)
        confirm! (fn [record observations]
                   (swap! confirmations inc)
                   (and (= approval (:approval record))
                        (= :included (observations sid))
                        (= 7M (get (budget/balance room) budget/schedule-admissions))
                        (= 1 (count (occurrence/outstanding @control :ready)))))]
    (is (= 1 (count records)))
    (is (= :dispatching status))
    (is (not= stores/session session))
    (is (not (world/active? h)))
    (is (thrown? clojure.lang.ExceptionInfo (world/workspace! h room :early)))
    ;; No other owner or live process can be using this disposable home.
    (is (seq (get (stores/leftovers provider) session)))
    (with-redefs [stores/publish! (fn [& _] (throw (AssertionError. "redispatch")))]
      (dotimes [_ 2]
        (is (= {:status :landed :published #{sid}}
               (:receipt (world/reconcile! h id confirm!))))))
    (is (= 1 @confirmations))
    (is (world/active? h))
    ;; Inherited stores can also have holds in the dead process. The
    ;; fixture owns the entire home and has settled its only decision.
    (doseq [{:keys [provider]} (vals (systems/registrations w))]
      (stores/remove-session! provider session)
      (is (empty? (stores/leftovers provider))))
    (is (= ["bus" "walk" "human"] (world/read! h room sid files/collaboration-files)))
    (is (= 7M (get (budget/balance room) budget/schedule-admissions)))
    (is (= 1 (count (occurrence/outstanding @control :ready))))
    [id sid]))

(defn- check-settled! [[id sid]]
  (let [row (db/room-by-slug slug)
        _ (rooms/hydrate-room! row {})
        w (rooms/room-ctx-for (:room/id row))
        room (open! w slug)
        h (world/host w)]
    (is (world/active? h))
    (is (= {:status :landed :published #{sid}} (world/receipt h id)))
    (is (= ["bus" "walk" "human"] (world/read! h room sid files/collaboration-files)))
    (is (= 7M (get (budget/balance room) budget/schedule-admissions)))
    (is (every? #(empty? (stores/leftovers (:provider %))) (vals (systems/registrations w))))))

(deftest recover-scheduled-collaboration
  (let [dir (.toFile (Files/createTempDirectory "dvergr-collaboration-" (make-array FileAttribute 0)))
        old (paths/home-override)]
    (try
      (let [home (crash! dir)]
        (paths/set-home! (.getPath home))
        (let [decision (try (recover-collaboration!)
                            (finally (stop!)))]
          (try (check-settled! decision)
               (finally (stop!)))))
      (finally
        (paths/set-home! old)
        (run! io/delete-file (reverse (file-seq dir)))))))
