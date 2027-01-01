(ns dvergr.orchestration.daemon-lifecycle-test
  "Standalone daemon lifecycle contracts. Never nested inside a live daemon fixture."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [datahike.api :as dh]
            [dvergr.agent.run :as agent-run]
            [dvergr.discourse :as d]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.resource :as resource]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.resource.recovery :as recovery]
            [dvergr.runtime.control :as control]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.preparation :as preparation]
            [dvergr.room.store :as rstore]
            [dvergr.rooms :as droom]
            [dvergr.substrate.home-lock :as home-lock]
            [dvergr.system.db :as sdb]
            [dvergr.system.rooms :as rooms]
            [dvergr.room.registry :as registry]
            [dvergr.substrate.paths :as paths]
            [dvergr.substrate.datahike :as sdh]
            [dvergr.substrate.config :as config]
            [dvergr.security.allowlist :as allowlist]
            [dvergr.test-registries :as test-registries]
            [dvergr.test-support :as ts])
  (:import [java.util.concurrent Semaphore]))

(defn- tmp-db-path []
  (str (System/getProperty "java.io.tmpdir") "/dvergr-daemon-lifecycle-db-" (random-uuid)))

(use-fixtures :each
  (fn [f]
    (let [predecessor @daemon/current-daemon
          _ (when (and predecessor (not= :stopped @(:status predecessor)))
              (throw (ex-info "Lifecycle fixture requires no active predecessor daemon" {})))
          snap (test-registries/snapshot)
          previous-home (paths/home)
          joined? (atom false)]
      (try
        (paths/set-home! (str (System/getProperty "java.io.tmpdir") "/dvergr-daemon-lifecycle-home-" (random-uuid)))
        (sdb/reset-conn!)
        (f)
        (finally
          ;; Even assertion/exception exits must leave no active owner for the
          ;; next test. A normal test already stopped this daemon.
          (try
            (let [d @daemon/current-daemon]
              (when (and d (not (identical? d predecessor)) (not= :stopped @(:status d)))
                (daemon/stop! d))
              (reset! joined? true))
            (finally
              (try
                (test-registries/restore! snap)
                (finally
                  (try
                    ;; Unknown native shutdown is not permission to discard its
                    ;; remaining connection ownership or force-clear room state.
                    (when @joined? (sdb/reset-conn!))
                    (finally (paths/set-home! previous-home))))))))))))

(deftest test-daemon-start-stop-no-telegram
  (testing "Daemon starts and stops without Telegram"
    (let [d (daemon/start! {:db-path (tmp-db-path)
                            :agents {:echo {:provider :fireworks
                                            :model "test-model"
                                            :system-prompt "Echo agent"
                                            :tags #{:echo}
                                            :description "Test echo agent"}}})]
      (try
        (is (= :running @(:status d)))
        (is (nil? (:telegram-ch d)))

      ;; Check the config agent is registered. Presence (online-actors) is a
      ;; JVM-global view across all daemons in the test JVM (single-daemon-per-JVM
      ;; design), so assert membership of THIS daemon's :echo, not an exact count.
        (let [by-id (into {} (map (juxt :id identity)) (daemon/list-agents d))]
          (is (contains? by-id :echo) ":echo agent is hosted")
          (is (= #{:echo} (:tags (by-id :echo)))))

      ;; Check daemon status
        (let [status (daemon/daemon-status d)]
          (is (= :running (:status status)))
          (is (pos? (:agents status)))
          (is (false? (:telegram-connected? status))))

      ;; Stop
        (let [release rooms/release-room-stores!]
          (with-redefs [rooms/release-room-stores!
                        (fn []
                          (is (empty? (registry/list-rooms))
                              "shutdown releases stores after every room closed")
                          (release))]
            (is (= :stopped (daemon/stop! d)))))
        (is (= :stopped @(:status d)))
        (finally (when (not= :stopped @(:status d)) (daemon/stop! d)))))))

(deftest test-daemon-start-initialises-allowlist
  (testing "every start installs the configured allowlist policy, empty lists included,
            so a restart never keeps the previous process's state"
    (let [outsider {:id 999 :username "outsider"}]
      (try
        (let [d (daemon/start! {:db-path (tmp-db-path) :allowed-users [{:id 123}]})]
          (try
            (is (true? (allowlist/allowed? {:id 123})))
            (is (false? (allowlist/allowed? outsider)))
            (finally (daemon/stop! d))))
        (let [d (daemon/start! {:db-path (tmp-db-path)
                                :allowed-users [] :strict-allowlist? true})]
          (try
            (is (false? (allowlist/allowed? {:id 123})) "previous users are cleared")
            (is (false? (allowlist/allowed? outsider)) "strict + empty denies")
            (finally (daemon/stop! d))))
        (let [d (daemon/start! {:db-path (tmp-db-path)})]
          (try
            (is (true? (allowlist/allowed? outsider))
                "no allowlist and no strict flag: open, as documented")
            (finally (daemon/stop! d))))
        (finally
          (allowlist/configure! {:users []}))))))

(deftest test-start-from-config-rereads-the-file
  (testing "a restart through start-from-config! applies an edited config file"
    (let [file   (java.io.File/createTempFile "dvergr-daemon-config" ".edn")
          cfg    @#'config/config-atom
          saved  @cfg
          start! (fn [m]
                   (spit file (pr-str m))
                   (with-redefs-fn {#'config/getenv (fn [k] (when (= k "DVERGR_CONFIG")
                                                              (str file)))}
                     #(daemon/start-from-config! {:db-path (tmp-db-path)})))]
      (try
        (let [d (start! {:allowed-users [{:id 123}]})]
          (try (is (true? (allowlist/allowed? {:id 123})))
               (finally (daemon/stop! d))))
        (let [d (start! {:allowed-users [] :strict-allowlist? true})]
          (try (is (false? (allowlist/allowed? {:id 123})) "the revoked user is out")
               (finally (daemon/stop! d))))
        (finally
          (reset! cfg saved)
          (.delete file)
          (allowlist/configure! {:users []}))))))

(deftest test-daemon-no-agents-config
  (testing "Daemon starts cleanly with no :agents in config — the file-driven
            var secretary (resources/agents/var.md, autostart: true) still boots"
    (let [d (daemon/start! {:db-path (tmp-db-path)})]
      (try
        (is (= :running @(:status d)))
        (is (contains? (into #{} (map :id) (daemon/list-agents d)) :var)
            "var autostarts from its definition file even with no :agents config")
        (finally (daemon/stop! d))))))

(deftest a-start-recovers-every-ledger-before-any-room-admits
  ;; the home lock is the process's from start to stop, and a restart in the
  ;; same process takes it again; at the restart every hydrated Room's ledger
  ;; recovers, and each Room's orphaned Runs are failed, before any Room
  ;; admits work; an archived Room is in the boot report, recovering when it
  ;; is admitted again
  (let [db-path (tmp-db-path)
        slugs ["ledgered-a" "ledgered-b"]
        ids (set (map rstore/slug->room-id slugs))]
    (let [d (daemon/start! {:db-path db-path})]
      (try
        (is (home-lock/held?) "the start holds the home")
        (doseq [slug (conj slugs "ledgered-archived")]
          (droom/create-room! {:slug slug :parent-id false}))
        (sdb/archive-room! (:room/id (sdb/room-by-slug "ledgered-archived")))
        (finally (daemon/stop! d))))
    (is (not (home-lock/held?)) "the stop releases it")
    (let [events (atom [])
          report (atom nil)
          ensure recovery/ensure-ledger-recovered!
          reconcile agent-run/reconcile-orphaned-runs!
          admit agent-run/open-room-admission!
          recover droom/recover-ledgers!]
      (with-redefs [recovery/ensure-ledger-recovered! (fn [room]
                                                        (ensure room)
                                                       ;; its first completion (later calls find it done)
                                                        (swap! events #(cond-> %
                                                                         (not (some #{[:recovered (:id room)]} %))
                                                                         (conj [:recovered (:id room)]))))
                    agent-run/reconcile-orphaned-runs! (fn [room]
                                                         (swap! events conj [:reconciled (:id room)])
                                                         (reconcile room))
                    agent-run/open-room-admission! (fn [room-id ctx]
                                                     (swap! events conj [:admitted room-id])
                                                     (admit room-id ctx))
                    droom/recover-ledgers! (fn [] (reset! report (recover)))]
        (let [d (daemon/start! {:db-path db-path})]
          (try
            (is (home-lock/held?) "the restart takes the home again")
            (let [es (filterv (fn [[_ id]] (contains? ids id)) @events)
                  at (fn [k id] (first (keep-indexed (fn [i e] (when (= [k id] e) i)) es)))
                  recovered (keep #(at :recovered %) ids)
                  admitted (keep #(at :admitted %) ids)]
              (is (= 2 (count recovered)) "both ledgers recovered")
              (is (= 2 (count admitted)) "both Rooms admit work")
              (is (< (apply max recovered) (apply min admitted))
                  "every ledger recovered before the first Room admitted work")
              (doseq [id ids]
                (is (< (at :reconciled id) (at :admitted id)) "orphaned Runs failed before the Room admits")))
            ;; the first start created the global Room (default "boardroom"):
            ;; it is hydrated with them, so its ledger is recovered too
            (is (= (conj (set slugs) "boardroom") (set (:recovered @report)))
                "every hydrated Room's ledger is recovered")
            (is (= :recovers-on-re-admission (get-in @report [:archived "ledgered-archived"]))
                "the archived Room is reported, not recovered")
            (finally (daemon/stop! d))))))))

(defn- live-ledger-writer!
  "A provisioned Room whose Run wallet is closing under a held `:scope`
   lease: a live ledger writer of the Room's store."
  [slug]
  (droom/create-room! {:slug slug :parent-id false})
  (let [room (registry/lookup (rstore/slug->room-id slug))
        run-id (random-uuid)
        trigger (d/message :test :_runs "live writer" nil {:role :user})]
    (ts/mint! room {:id (random-uuid) :resources {resource/microdollars 1000M}})
    (d/post! room trigger)
    (agent-run/start! room :test trigger nil {:id run-id})
    (resource/allocate-run! room run-id nil {resource/microdollars 100M})
    (let [holder (lifecycle/acquire-lease! room run-id :scope :test)]
      ;; the Run's owner ended; the scope's code still runs
      (lifecycle/close-wallet! room run-id)
      (agent-run/finish! run-id :completed)
      {:room room :wallet run-id :holder holder :ledger (lifecycle/ledger-of room)})))

(deftest room-store-release-follows-the-exact-host-users-exit
  (let [daemon (daemon/start! {:db-path (tmp-db-path)})
        slug "held-host-store"
        _ (droom/create-room! {:slug slug :parent-id false})
        room (registry/lookup (rstore/slug->room-id slug))
        conn (:conn (:store room))
        release dh/release
        gate (Semaphore. 0)
        entered (promise)
        events (atom [])
        record! (fn [event connection] (swap! events conj [event connection]))]
    (is (some? conn))
    (with-redefs [dh/release (fn [connection & args]
                               (when (identical? conn connection)
                                 (record! :native-release-invoked connection))
                               (apply release connection args))]
      (let [worker (future
                     (let [count (preparation/with-host-operation!
                                   room (fn [lease]
                                          (record! :use-admitted conn)
                                          (deliver entered lease)
                                          (.acquireUninterruptibly gate)
                                          (Thread/interrupted)
                                          (dh/q '[:find (count ?e) . :where [?e :db/ident]]
                                                (dh/db conn))))]
                       (record! :use-exited conn)
                       count))]
        (try
          (let [lease (deref entered 5000 nil)]
            (is (some? lease))
            (when lease
              (is (identical? room (:room lease)))
              (is (identical? lease (get-in @(:meta room) [preparation/leases-key (:id lease)])))
              (let [result (daemon/stop! daemon {:deadline-ms 300})]
                (is (= :stuck (:status result)))
                (is (contains? (:rooms result) (:id room)))
                (record! :stop-timed-out conn))
              (is (identical? room (registry/lookup (:id room))))
              (is (identical? lease (get-in @(:meta room) [preparation/leases-key (:id lease)])))
              (is (false? ((:finished? lease))))
              (is (= [:use-admitted :stop-timed-out] (mapv first @events)))
              (.release gate)
              (is (pos-int? (deref worker 5000 nil)) "the held use can still read its store after timeout")
              (is (true? ((:finished? lease))))
              (record! :retry-started conn)
              (is (= :stopped (daemon/stop! daemon {:deadline-ms 5000})))
              (record! :retry-returned conn)
              (is (= [:use-admitted :stop-timed-out :use-exited :retry-started
                      :native-release-invoked :retry-returned]
                     (mapv first @events)))
              (is (every? #(identical? conn (second %)) @events))))
          (finally
            (.release gate)
            (deref worker 5000 nil)))))))

(deftest a-stop-with-a-live-ledger-writer-keeps-its-stores-until-a-later-stop
  ;; the drain's ledgers are those of the stores the stop releases, so a
  ;; second stop (the Room unregistered by the first) still drains them
  (let [d (daemon/start! {:db-path (tmp-db-path)})
        {:keys [wallet holder ledger]} (live-ledger-writer! "live-writer")]
    (try
      (dotimes [attempt 2]
        (testing (str "stop " (inc attempt) " while the writer lives")
          (let [r (daemon/stop! d {:deadline-ms 100})]
            (is (= :stuck (:status r)))
            (is (= {:live-writers [wallet]} (get-in r [:rooms :ledgers ledger]))))
          (is (contains? (droom/released-ledgers) ledger) "its store is kept")
          (is (contains? (lifecycle/stopping-ledgers) ledger))
          (is (home-lock/held?) "and the home")
          (is (identical? d @daemon/current-daemon))))
      (lifecycle/release-lease! holder)
      (is (= :stopped (daemon/stop! d {:deadline-ms 5000})) "the writer is done: the stop resumes and ends")
      (is (empty? (lifecycle/stopping-ledgers)))
      (is (empty? (droom/released-ledgers)) "its store was released")
      (is (not (home-lock/held?)))
      (finally (lifecycle/release-lease! holder)))))

(deftest a-stop-whose-release-throws-keeps-the-daemon-until-a-later-stop
  (let [plane (Object.)
        instance {:control plane :status (atom :running)}
        current (atom instance)
        failure (ex-info "Store owner still held" {})
        events (atom [])]
    (with-redefs-fn
      {#'daemon/current-daemon current
       #'daemon/release-rooms! (fn [_] (when (= [:rooms] (swap! events conj :rooms)) (throw failure)))
       #'control/stop! (fn [p] (is (identical? plane p)) (swap! events conj :control) true)
       #'daemon/release-home! #(swap! events conj :home)}
      (fn []
        (is (identical? failure (try (daemon/stop! instance) nil (catch Throwable error error))))
        (is (identical? instance @current))
        (is (= [:rooms] @events))
        (is (= :stopped (daemon/stop! instance)))
        (is (= [:rooms :rooms :control :home] @events))
        (is (nil? @current))))))

(deftest a-stale-stop-keeps-the-replacement-daemon
  (let [old {:control (control/create!) :status (atom :running) :config {}}]
    (reset! daemon/current-daemon old)
    (is (= :stopped (daemon/stop! old)))
    (let [control (control/create!)
          room (d/make-room {:id :replacement-daemon-room :ctx (rctx/world)})
          replacement {:control control :status (atom :running)}]
      (try
        (reset! daemon/current-daemon replacement)
        (registry/set-discourse-root! room)
        (is (= :stopped (daemon/stop! old)))
        (is (= ::daemon/stale-daemon
               (try (daemon/stop! (assoc old :status (atom :running)))
                    (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
        (is (= ::control/already-running
               (try (daemon/start! {})
                    (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
        (is (= ::control/already-running
               (try (daemon/abort-start!)
                    (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
        (is (identical? replacement @daemon/current-daemon))
        (is (identical? control (control/current)))
        (is (identical? room (registry/discourse-root)))
        (is (identical? room (registry/lookup (:id room))))
        (finally
          (daemon/stop! replacement))))))

(deftest a-room-that-cannot-be-opened-is-withheld-and-the-start-goes-on
  ;; a Room whose store refuses to open (here: written with another Datahike
  ;; configuration, as by an older dvergr) is withheld; the other Rooms and
  ;; the daemon start, and the failure says which Room and why
  (let [db-path (tmp-db-path)
        stale (atom nil)]
    (let [d (daemon/start! {:db-path db-path})]
      (try
        (droom/create-room! {:slug "stale-store" :parent-id false})
        (droom/create-room! {:slug "fine-store" :parent-id false})
        (let [id (:room/id (sdb/room-by-slug "stale-store"))
              scope (some #(when (= :msgs (get-in % [:system :system/type]))
                             (get-in % [:system :system/scope]))
                          (sdb/systems-for-room id))]
          (reset! stale (#'rooms/msgs-cfg scope)))
        (finally (daemon/stop! d))))
    (let [connect sdh/connect]
      (with-redefs [sdh/connect (fn [cfg]
                                  (if (= cfg @stale)
                                    (throw (ex-info "Configuration does not match stored configuration."
                                                    {:type :config-does-not-match-stored-db
                                                     :diff [{:crypto-hash? true} {:crypto-hash? false} nil]}))
                                    (connect cfg)))]
        (let [d (daemon/start! {:db-path db-path})]
          (try
            (is (some? (registry/lookup (rstore/slug->room-id "fine-store"))) "the other Room is there")
            (is (nil? (registry/lookup (rstore/slug->room-id "stale-store"))) "the stale one is withheld")
            (is (= [{:room/slug "stale-store" :stale? true
                     :reason "its store was written with another Datahike configuration (now {:crypto-hash? true}, stored {:crypto-hash? false})"}]
                   (mapv #(dissoc % :room/id) (rooms/withheld-rooms)))
                "the failure says which Room and why")
            (finally (daemon/stop! d))))))))

(deftest exclusive-system-writer-handoff
  (let [conn (sdb/get-conn)
        release home-lock/release!
        entered (promise) resume (promise) opened (promise)]
    (is (= :exclusive (get-in @conn [:config :writer :writer-ownership])))
    (with-redefs [home-lock/release! (fn []
                                       (deliver entered true)
                                       (deref resume 10000 nil)
                                       (release))]
      (let [stop (future (daemon/release-home!))]
        (try
          (is (true? (deref entered 5000 false)))
          (is (thrown? Exception @conn))
          (let [open (future (deliver opened true) (sdb/get-conn))]
            (is (true? (deref opened 5000 false)))
            (is (= :waiting (deref open 100 :waiting)))
            (deliver resume true)
            (is (nil? (deref stop 5000 :timeout)))
            (is (identical? (deref open 10000 :timeout) (sdb/get-conn)))
            (is (home-lock/held?)))
          (finally (deliver resume true)))))
    (daemon/release-home!)))

(deftest failed-system-open-and-close-retain-ownership
  (let [close dh/release
        failed (promise)]
    (with-redefs-fn {#'sdb/transact! (fn [& _] (throw (ex-info "schema" {})))
                     #'dh/release (fn [conn _]
                                    (deliver failed conn)
                                    (throw (ex-info "close" {})))}
      #(do
         (is (thrown-with-msg? Exception #"close" (sdb/get-conn)))
         (is (thrown-with-msg? Exception #"close" (daemon/release-home!)))
         (is (home-lock/held?))))
    (is (realized? failed))
    (let [opts (atom nil)]
      (with-redefs [dh/release (fn [conn options]
                                 (reset! opts options)
                                 (close conn options))]
        (daemon/release-home!))
      (is (= {:release-all? true :sync? true} @opts)))
    (is (not (home-lock/held?)))
    (is (thrown? Exception @(deref failed 1000 nil)))
    (is (some? (sdb/get-conn)))
    (daemon/release-home!)))

(deftest system-writes-drain-before-home-release
  (let [conn (sdb/get-conn)
        entered (promise) resume (promise) releasing (promise)
        release dh/release
        id (random-uuid)
        pending (dh/transact! conn [[:db.fn/call
                                     (fn [_]
                                       (deliver entered true)
                                       (deref resume 15000 nil)
                                       [{:party/id id}])]])]
    (is (true? (deref entered 10000 false)))
    (with-redefs [dh/release (fn [c opts]
                               (deliver releasing true)
                               (release c opts))]
      (let [stop (future (daemon/release-home!))]
        (try
          (is (true? (deref releasing 5000 false)))
          (is (= :waiting (deref stop 100 :waiting)))
          (is (home-lock/held?))
          (finally (deliver resume true)))
        (is (nil? (deref stop 10000 :timeout)))))
    (is (some? (:db-after @pending)))
    (is (not (home-lock/held?)))
    (is (= id (:party/id (dh/entity @(sdb/get-conn) [:party/id id]))))
    (daemon/release-home!)))
