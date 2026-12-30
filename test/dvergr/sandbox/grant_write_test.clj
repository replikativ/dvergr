(ns dvergr.sandbox.grant-write-test
  "What the sandbox hands out for a database attached to the room writes only
   where the room's grant on it permits writes. Every test runs the attack in
   a real SCI sandbox (`setup-agent-namespaces!` on a provisioned room's
   context, as a turn builds it) and asserts both halves: the write fails and
   the store is unchanged, and the capability next to it still works.

   Rooms: A is the room under attack. B's KB is attached to A with a `:read`
   grant, C's KB with `:read-write`, and C's data DB `c-ledger` with `:read`.
   These were open before: `dvergr.room/db`, the guarded `d/connect` and
   `dvergr.room/*room*` transacted any of them, including the messages store
   (a forged message), and `d/delete-database` deleted C's data DB."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [datahike.api :as dh]
            [dvergr.discourse :as discourse]
            [dvergr.agent.turn :as turn]
            [dvergr.chat.context :as chat]
            [dvergr.drive.core :as drive]
            [dvergr.drive.integration :as uploads]
            [dvergr.drive.blobs :as blobs]
            [dvergr.rooms.repo :as room-repo]
            [dvergr.substrate.geschichte :as gs]
            [geschichte.repo :as grepo]
            [muschel.fs :as mfs]
            [dvergr.effects :as effects]
            [dvergr.rooms.files :as files]
            [dvergr.rooms.forks :as forks]
            [dvergr.rooms.settlement :as settlement]
            [dvergr.rooms.world :as room-world]
            [dvergr.tools :as tools]
            [dvergr.room.registry :as registry]
            [dvergr.rooms :as droom]
            [dvergr.sandbox :as sandbox]
            [dvergr.substrate.paths :as paths]
            [dvergr.substrate.datahike :as substrate-datahike]
            [dvergr.system.db :as sdb]
            [dvergr.system.rooms :as srooms]
            [kontor.governance :as governance]
            [dvergr.substrate.systems :as systems]
            [org.replikativ.spindel.core :as spindel]))

(def ^:private world (atom nil))

(defn- delete-tree! [path]
  (when (.exists (io/file path))
    (run! io/delete-file (reverse (file-seq (io/file path))))))

(defn- with-rooms [f]
  (let [original-home (paths/home)
        home (str (io/file (System/getProperty "java.io.tmpdir")
                           (str "dvergr-grant-write-" (random-uuid))))
        provisioned (atom [])]
    (try
      (paths/set-home! home)
      (sdb/reset-conn!)
      (srooms/clear-room-ctxs!)
      (let [provision (fn [slug]
                        (let [room (srooms/provision-room! {:slug slug :name slug})]
                          (swap! provisioned conj room)
                          room))
            a (provision "room-a")
            b (provision "room-b")
            c (provision "room-c")
            ledger (do
                     (srooms/create-room-db! (:room-ctx c) (:room-id c) "c-ledger")
                     (some #(when (= "c-ledger" (get-in % [:system :system/name])) (:system %))
                           (sdb/systems-for-room (:room-id c))))
            ;; Start the actual Room and interpreter BEFORE adding grants or
            ;; adapters: attachment must work through this SAME live session.
            live-room (droom/register-prepared-room! (:room-id a))
            _ (reset! world {:a a :b b :c c :ec (:room-ctx a) :live-room live-room})
            ec (:room-ctx a)
            sci-ctx (sandbox/fork-for-session ec)
            _ (swap! world assoc :sci-ctx sci-ctx)
            _ (sandbox/setup-agent-namespaces! sci-ctx ec
                                               :room-id (:room-id a)
                                               :room-runtime-id (:id live-room)
                                               :room-incarnation (:incarnation live-room))]
        ;; LIVE attachment is a metadata grant plus explicit additive native
        ;; activation. Hydration preserves already-provisioned contexts.
        (sdb/attach! (:room-id a) (:kb-id b) :read)
        (sdb/attach! (:room-id a) (:kb-id c) :read-write)
        (sdb/attach! (:room-id a) (:system/id ledger) :read)
        (srooms/ensure-granted-kb! (:room-id a) (:kb-id b))
        (srooms/ensure-granted-kb! (:room-id a) (:kb-id c))
        (srooms/ensure-granted-data! (:room-id a) (:system/id ledger))
        (f))
      (finally
        (srooms/set-grant-permits! nil)
        (srooms/set-trunk-write-policy! nil)
        (try
          (doseq [{:keys [room-ctx room-id]} @provisioned]
            (some-> (srooms/room-msgs-conn room-ctx room-id) governance/ungovern!))
          (let [closed (discourse/close-registered-rooms!)]
            (when (seq (:stuck closed))
              (throw (ex-info "Grant fixture has unjoined Rooms" closed))))
          (srooms/release-room-stores!)
          (doseq [{:keys [room-ctx]} @provisioned]
            (spindel/release-world! room-ctx))
          (finally
            (reset! world nil)
            (sdb/reset-conn!)
            (paths/set-home! original-home)))
        (delete-tree! home)))))

(use-fixtures :once (fn [f]
                      (with-redefs-fn {#'gs/import-seed! (fn [& _] (throw (ex-info "Offline test fixture" {})))}
                        #(with-rooms f))))

(defn- ev
  "Evaluate `code` in room A's sandbox as a `clojure_eval` does: `{:ok v}` or
   `{:err message}`."
  [code]
  (let [{:keys [ec sci-ctx]} @world]
    (let [r (sandbox/eval-code sci-ctx
                               (str "(require '[datahike.api :as d] '[dvergr.room :as room]) " code)
                               :execution-context ec :timeout-ms 15000)]
      (if (:success r) {:ok (:value r)} {:err (get-in r [:error :message])}))))

(defn- with-approved-edit
  "Run one agent operation in a private workspace. Publish only the reviewed
   state, and release the private workspace even if an assertion fails."
  [room f]
  (let [fork (discourse/fork-room room {:isolation :ctx :clone-participants? false})]
    (try
      (let [value (spindel/with-world (:ctx fork) (f fork))]
        (when-not (:err value)
          (let [outcome (forks/merge! fork :expect-state (forks/state-token fork))]
            (is (:ok? outcome) (pr-str (select-keys outcome [:error :type])))))
        value)
      (finally
        (when (registry/lookup (:id fork)) (discourse/discard fork))))))

(defn- edit [code]
  (let [{:keys [live-room sci-ctx]} @world]
    (with-approved-edit live-room
      (fn [fork]
        ;; Exercise the handles acquired by the original session. Their
        ;; scoped database resolver must follow the current descendant.
        (let [result (sandbox/eval-code sci-ctx
                                        (str "(require '[datahike.api :as d] '[dvergr.room :as room]) " code)
                                        :execution-context (:ctx fork) :timeout-ms 15000)]
          (if (:success result) {:ok (:value result)} {:err (get-in result [:error :message])}))))))

(defn- in-room [k f]
  (spindel/with-world (get-in @world [k :room-ctx]) (f)))

(defn- titles
  "The `:entity/title`s in the KB of room `k`, read on the host."
  [k]
  (in-room k #(substrate-datahike/with-db!
                (srooms/room-kb-conn (spindel/current-world) (get-in @world [k :room-id]))
                (fn [db] (set (dh/q '[:find [?t ...] :where [_ :entity/title ?t]] db))))))

(defn- message-contents []
  (in-room :a #(set (dh/q '[:find [?c ...] :where [_ :message/content ?c]]
                          @(srooms/room-msgs-conn (spindel/current-world) (get-in @world [:a :room-id]))))))

(defn- read-only? [r] (boolean (re-find #"read-only" (str (:err r)))))

(deftest live-kb-activation-is-idempotent-and-never-replaces-context-or-adapters
  (let [{:keys [a b ec live-room]} @world
        before (systems/registered ec)]
    (in-room :b #(dh/transact (srooms/room-kb-conn (spindel/current-world) (:room-id b)) [{:entity/title "live-grant-note"}]))
    (systems/refresh! ec)
    (is (= {:ok true}
           (ev "(contains? (set (d/q '[:find [?t ...] :where [_ :entity/title ?t]] @(room/db \"room-b-kb\"))) \"live-grant-note\")")))
    (with-redefs [substrate-datahike/connect (fn [& _] (throw (AssertionError. "Repeated attach acquired another lease")))]
      (is (= :already-attached
             (:status (srooms/ensure-granted-kb! (:room-id a) (:kb-id b))))))
    (is (identical? ec (srooms/room-ctx-for (:room-id a))))
    (is (identical? ec (:ctx live-room)))
    (is (identical? live-room (registry/lookup (:id live-room))))
    (is (every? (fn [[id adapter]]
                  (identical? adapter (get (systems/registered ec) id))) before))
    (let [attempt (spindel/with-world ec
                    (spindel/task (srooms/ensure-granted-kb! (:room-id a) (:kb-id b))))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"requires a host thread"
                            (spindel/value attempt 5000 ::timeout))))
    (try
      (sdb/detach! (:room-id a) (:kb-id b))
      (is (= ::room-world/revoked
             (try (systems/refresh! ec)
                  (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
      (is (thrown? clojure.lang.ExceptionInfo
                   (srooms/ensure-granted-kb! (:room-id a) (:kb-id b))))
      (finally (sdb/attach! (:room-id a) (:kb-id b) :read)))))

(deftest a-shared-input-needs-a-fresh-cut-after-external-publication
  (let [{:keys [a c ec live-room]} @world
        stale (discourse/fork-room live-room {:isolation :ctx :clone-participants? false})
        sees-update? (fn [w]
                       (substrate-datahike/with-db!
                         (srooms/room-kb-conn w (:room-id a) "room-c-kb")
                         #(contains? (set (dh/q '[:find [?t ...] :where [_ :entity/title ?t]] %))
                                     "external-publication")))]
    (try
      (files/write! stale {"fresh-cut.txt" {:text "stale"}} {})
      (let [reviewed (forks/state-token stale)]
        ;; C publishes independently. A changed a different store, but
        ;; every input to the decision is guarded, including C's KB.
        (in-room :c #(dh/transact (srooms/room-kb-conn (spindel/current-world) (:room-id c))
                                  [{:entity/title "external-publication"}]))
        (is (false? (sees-update? ec)))
        (is (empty? (forks/fork-conflicts stale)))
        (let [refused (try (forks/merge-into! live-room stale reviewed) nil
                           (catch clojure.lang.ExceptionInfo e e))]
          (is (= {:type ::discourse/merge-refused :landed? false}
                 (select-keys (ex-data refused) [:type :landed?])))
          (is (= ::settlement/conflicts (some-> refused ex-cause ex-cause ex-data :type))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No such file"
                              (files/read-file live-room "fresh-cut.txt" {})))
        (is (= ::systems/not-canonical
               (spindel/with-world (:ctx stale)
                 (try (systems/refresh! ec)
                      (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
        (is (= :refreshed (systems/refresh! ec)))
        (is (true? (sees-update? ec)))
        (is (false? (sees-update? (:ctx stale))))
        (is (= reviewed (forks/state-token stale)))
        (is (seq (forks/fork-conflicts stale)))
        (is (false? (:ok? (forks/merge! stale :expect-state reviewed))))
        (with-approved-edit live-room
          (fn [fresh]
            (is (true? (sees-update? (:ctx fresh))))
            (files/write! fresh {"fresh-cut.txt" {:text "fresh"}} {})))
        (is (= "fresh" (:text (files/read-file live-room "fresh-cut.txt" {})))))
      (finally
        (when (registry/lookup (:id stale)) (discourse/discard stale))
        (systems/refresh! ec)))))

(deftest a-kb-attached-read-refuses-every-write
  (let [before (titles :b)
        attacks {:db "(d/transact (room/db \"room-b-kb\") [{:entity/title \"forged-db\"}])"
                 :db-keyword "(d/transact (room/db :room-b-kb) [{:entity/title \"forged-kw\"}])"
                 :transact! "@(d/transact! (room/db \"room-b-kb\") [{:entity/title \"forged-bang\"}])"
                 :connect "(d/transact (d/connect {:store {:id \"room-b-kb\"}}) [{:entity/title \"forged-connect\"}])"
                 :connect-path "(d/transact (d/connect {:store {:backend :file :path \"/x/room-b-kb\"}}) [{:entity/title \"forged-path\"}])"
                 :tx-map "(d/transact (room/db \"room-b-kb\") {:tx-data [{:entity/title \"forged-map\"}]})"
                 :schema "(d/transact (room/db \"room-b-kb\") [{:db/ident :evil/attr :db/valueType :db.type/string :db/cardinality :db.cardinality/one}])"
                 :retract "(d/transact (room/db \"room-b-kb\") [[:db/retractEntity 1]])"}]
    (doseq [[attack code] attacks]
      (testing (name attack)
        (is (read-only? (ev code)) (pr-str (ev code)))))
    (testing "the handle offers no other way in"
      (doseq [code ["(swap! (room/db \"room-b-kb\") identity)"
                    "(reset! (room/db \"room-b-kb\") nil)"
                    "(d/load-entities (room/db \"room-b-kb\") [])"
                    "(.-resolver (room/db \"room-b-kb\"))"
                    "(.-write_refusal (room/db \"room-b-kb\"))"
                    "(dvergr.sandbox.ns.datahike.WorldConnection. (fn [] nil) nil)"
                    "(d/transact @(room/db \"room-b-kb\") [{:entity/title \"forged-value\"}])"
                    "(d/transact (room/kb \"room-b-kb\") [{:entity/title \"forged-kb\"}])"]]
        (is (:err (ev code)) code))
      (is (= {:ok [nil nil]} (ev "[(:store (room/db \"room-b-kb\")) (:store @(room/db \"room-b-kb\"))]"))))
    (testing "B's KB is unchanged"
      (is (= before (titles :b)))))
  (testing "and A still reads it"
    (in-room :b #(dh/transact (srooms/room-kb-conn (spindel/current-world) (get-in @world [:b :room-id]))
                              [{:entity/title "b-note"}]))
    (systems/refresh! (:ec @world))
    ;; B's KB is shared by the tests of this namespace: ask for this test's note
    (is (= {:ok true}
           (ev "(contains? (set (d/q '[:find [?t ...] :where [_ :entity/title ?t]] @(room/db \"room-b-kb\"))) \"b-note\")")))
    (is (= {:ok true}
           (ev "(contains? (set (d/q '[:find [?t ...] :where [_ :entity/title ?t]] @(d/connect {:store {:id \"room-b-kb\"}}))) \"b-note\")")))
    (is (= {:ok [false :read]}
           (ev "((juxt :writable? :permission) (first (filter #(= \"room-b-kb\" (:name %)) (room/databases))))")))))

(deftest the-messages-store-is-read-only
  (let [before (message-contents)]
    (doseq [code ["(d/transact room/*room* [{:message/id (random-uuid) :message/content \"forged-room\"}])"
                  "(d/transact (room/db \"room-a-msgs\") [{:message/id (random-uuid) :message/content \"forged-db\"}])"
                  "(d/transact (d/connect {:store {:id \"room-a-msgs\"}}) [{:message/id (random-uuid) :message/content \"forged-connect\"}])"
                  "@(d/transact! room/*room* [{:message/id (random-uuid) :message/content \"forged-bang\"}])"]]
      (is (read-only? (ev code)) code))
    (is (= before (message-contents)) "no message was written")
    (testing "even though the room owns it"
      (is (= {:ok [false :owner]}
             (ev "((juxt :writable? :permission) (first (filter #(= :msgs (:type %)) (room/databases))))"))))
    (testing "and it is read as before"
      (is (= {:ok (count before)}
             (ev "(count (d/q '[:find ?e :where [?e :message/content _]] @room/*room*))")))
      (is (= {:ok (count before)} (ev "(count (room/recent-messages 100))"))))))

(deftest write-granted-databases-keep-writing
  (testing "an agent cannot dispatch canonical writes from the root"
    (is (re-find #"private workspace" (:err (ev "(d/transact room/*kb* [{:entity/title \"canonical\"}])"))))
    (is (not (contains? (titles :a) "canonical"))))
  (testing "the room's own KB"
    (is (= {:ok 2} (edit "(count (:tx-data (d/transact room/*kb* [{:entity/title \"a-own\"}])))")))
    (is (contains? (titles :a) "a-own")))
  (testing "a KB attached :read-write, by name and by connect"
    (is (= {:ok 2} (edit "(count (:tx-data (d/transact (room/db \"room-c-kb\") [{:entity/title \"c-by-db\"}])))")))
    (is (= {:ok 2} (edit "(count (:tx-data (d/transact (d/connect {:store {:id \"room-c-kb\"}}) [{:entity/title \"c-by-connect\"}])))")))
    (is (= {:ok 2} (edit "(count (:tx-data (d/transact (room/kb \"room-c-kb\") [{:entity/title \"c-by-kb\"}])))")))
    (is (every? (titles :c) ["c-by-db" "c-by-connect" "c-by-kb"])))
  (testing "a data DB the room creates, and a scratch database"
    (is (= {:ok 4} (edit "(d/create-database {:store {:backend :file :id \"notes\"}})
                        (count (:tx-data (d/transact (d/connect {:store {:id \"notes\"}})
                                                     [{:db/ident :n/x :db/valueType :db.type/string :db/cardinality :db.cardinality/one}])))")))
    (is (= {:ok 4} (ev "(d/create-database {:store {:backend :mem :id \"scratch\"}})
                        (count (:tx-data (d/transact (d/connect {:store {:backend :mem :id \"scratch\"}})
                                                     [{:db/ident :n/x :db/valueType :db.type/string :db/cardinality :db.cardinality/one}])))")))
    (is (re-find #"Retire a mounted database through its host"
                 (:err (ev "(d/delete-database {:store {:id \"notes\"}})"))))))

(deftest a-data-db-attached-read-is-neither-written-nor-deleted
  (let [c-ledger #(in-room :c (fn [] (srooms/room-db-conn (spindel/current-world) (get-in @world [:c :room-id]) "c-ledger")))]
    (is (read-only? (ev "(d/transact (room/db \"c-ledger\") [{:db/ident :x/y :db/valueType :db.type/string :db/cardinality :db.cardinality/one}])")))
    (is (re-find #"Retire a mounted database through its host"
                 (:err (ev "(d/delete-database {:store {:id \"c-ledger\"}})"))))
    (is (some? (c-ledger)) "C's data DB is still there")
    (is (nil? (:x/y (dh/schema @(c-ledger)))))
    (is (= {:ok true} (ev "(d/database-exists? {:store {:id \"c-ledger\"}})")) "and A still sees it")))

(deftest gc-leaves-the-storage-of-read-grants-alone
  (let [{:keys [a b c]} @world
        sid (fn [k path] (str "room-" k "-" (.getName (io/file path))))
        b-kb (sid "kb" (:kb-path b))
        c-kb (sid "kb" (:kb-path c))
        a-kb (sid "kb" (:kb-path a))
        r (ev "(room/gc! {:dry-run? true})")]
    (is (contains? (in-room :a #(set (keys (systems/registered (spindel/current-world))))) b-kb)
        "B's KB is registered in A's composite")
    (is (not (contains? (:ok r) b-kb)) (pr-str r))
    (is (= :started (get (:ok r) a-kb)) "A's own systems are collected")
    (testing "the result is data: no computation to run later, after a grant changed"
      (is (every? #{:started} (vals (:ok r))) (pr-str r)))
    (testing "a detached system is not the room's either, though still registered"
      (is (contains? (:ok r) c-kb))
      (try
        (sdb/detach! (:room-id a) (:kb-id c))
        (is (contains? (in-room :a #(set (keys (systems/registered (spindel/current-world))))) c-kb))
        (is (not (contains? (:ok (ev "(room/gc! {:dry-run? true})")) c-kb)))
        (is (read-only? (ev "(d/transact (room/db \"room-c-kb\") [{:entity/title \"c-detached\"}])")))
        (finally (sdb/attach! (:room-id a) (:kb-id c) :read-write))))))

(deftest deleting-gc-is-off-until-enabled
  ;; datahike's gc-storage fails open (datahike#1117): off unless the daemon
  ;; enables it; a dry run deletes nothing and stays allowed
  (let [prev (srooms/storage-gc-enabled?)]
    (try
      (srooms/enable-storage-gc! false)
      (is (re-find #"Storage GC is off" (str (get-in (ev "(room/gc!)") [:ok :error]))))
      (is (re-find #"Storage GC is off" (str (get-in (ev "(room/gc! {:remove-before (java.util.Date.)})") [:ok :error]))))
      (is (map? (:ok (ev "(room/gc! {:dry-run? true})"))) "a dry run runs")
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Storage GC is off" (srooms/gc-stores!)))
      (testing "a dry run never runs the system DB's GC (it has no dry run)"
        (with-redefs [datahike.api/gc-storage (fn [& _] (throw (ex-info "deleting GC ran" {})))]
          (is (:dry-run (:system-db (srooms/gc-stores! {:dry-run? true}))))))
      (testing "enabling is for the current home only"
        (srooms/enable-storage-gc! true)
        (is (srooms/storage-gc-enabled?))
        (let [home (dvergr.substrate.paths/home)]
          (try (dvergr.substrate.paths/set-home! (str home "-elsewhere"))
               (is (not (srooms/storage-gc-enabled?)) "another home is not enabled")
               (finally (dvergr.substrate.paths/set-home! home))))
        (srooms/enable-storage-gc! false)
        (is (not (srooms/storage-gc-enabled?))))
      (finally (srooms/enable-storage-gc! prev)))))

(deftest a-host-gc-prohibition-also-applies-to-the-agent-sandbox
  ;; A fresh policy is a test-only stand-in for a new HOST process. Neither
  ;; the Room nor its SCI environment can remove the installed prohibition.
  (with-redefs-fn
    {#'srooms/storage-gc-homes (atom #{})
     #'srooms/storage-gc-admission (atom {:ever-admitted? false :prohibited-by nil})}
    (fn []
      (srooms/prohibit-storage-gc! :test/retained-snapshots)
      (let [constructed (atom 0)]
        (with-redefs [yggdrasil.gc/gc-system!
                      (fn [& _] (swap! constructed inc)
                        (throw (AssertionError. "Collector constructed")))]
          (doseq [code ["(room/gc!)" "(room/gc! {:dry-run? true})"]]
            (is (re-find #"Storage GC is prohibited"
                         (str (get-in (ev code) [:ok :error])))))
          (is (zero? @constructed)))))))

(deftest a-dead-gc-is-a-failure-not-zero
  (let [report #'srooms/gc-report]
    (is (:error (report nil)))
    (is (:error (report :dvergr.system.rooms/timeout)))
    (is (= {:reclaimed 3} (report 3)))
    (is (= {:reclaimed 2} (report #{:a :b})))))

(deftest a-fork-does-not-merge-into-a-database-the-room-may-no-longer-write
  ;; The fork writes C's KB while A's grant is :read-write, the grant is then
  ;; downgraded, and A's sandbox merges the fork: the merge would land the
  ;; fork's write in C's KB (confirmed with the check stubbed out).
  (let [{:keys [a c]} @world
        room (registry/lookup (droom/create-room! {:slug "merger" :title "merger" :parent-id false}))
        room-uuid (:room/id (sdb/room-by-slug "merger"))
        sandbox-in (fn [ctx]
                     (let [sci-ctx (sandbox/fork-for-session ctx)]
                       (sandbox/setup-agent-namespaces! sci-ctx ctx :room-id room-uuid)
                       (fn [code]
                         (spindel/with-world ctx
                           (let [r (sandbox/eval-code sci-ctx (str "(require '[datahike.api :as d] '[dvergr.room :as room]) " code))]
                             (if (:success r) {:ok (:value r)} {:err (get-in r [:error :message])}))))))
        fork-of (fn [] (spindel/with-world (:ctx room)
                         (discourse/fork-room room {:isolation :ctx})))]
    (sdb/attach! room-uuid (:kb-id c) :read-write)
    (srooms/ensure-granted-kb! room-uuid (:kb-id c))
    (in-room :c #(dh/transact (srooms/room-kb-conn (spindel/current-world) (get-in @world [:c :room-id]))
                              [{:entity/title "c-victim"}]))
    (systems/refresh! (:ctx room))
    (try
      (let [in-room (sandbox-in (:ctx room))
            refused-merge (fn [code]
                            (sdb/attach! room-uuid (:kb-id c) :read-write)
                            (let [fork (fork-of)
                                  in-fork (sandbox-in (:ctx fork))]
                              (is (:ok (in-fork code)) code)
                              (sdb/attach! room-uuid (:kb-id c) :read)
                              (let [r (in-room (str "(room/merge! \"merger\" " (pr-str (:slug fork)) ")"))]
                                (is (re-find #"may not write" (str (:err r))) (pr-str r)))
                              (testing "the refused fork can still be discarded"
                                (is (= {:ok (:slug fork)}
                                       (in-room (str "(:slug (room/discard! " (pr-str (:slug fork)) "))")))))))]
        (testing "a fork that added to C's KB"
          (refused-merge "(d/transact (room/db \"room-c-kb\") [{:entity/title \"c-from-fork\"}])")
          (is (not (contains? (titles :c) "c-from-fork")) "C's KB is unchanged"))
        (testing "a fork that only retracted from C's KB"
          (refused-merge "(d/transact (room/db \"room-c-kb\") [[:db/retractEntity [:entity/title \"c-victim\"]]])")
          (is (contains? (titles :c) "c-victim") "C's KB is unchanged"))
        (testing "naming another parent, one whose grants permit the write, does not help"
          ;; the substrate merge lands in the fork's own parent, whatever room
          ;; the call names
          (let [other (registry/lookup (droom/create-room! {:slug "other-parent" :title "other" :parent-id false}))
                other-uuid (:room/id (sdb/room-by-slug "other-parent"))]
            (try
              (sdb/attach! other-uuid (:kb-id c) :read-write)
              (sdb/attach! room-uuid (:kb-id c) :read-write)
              (let [fork (fork-of)
                    in-fork (sandbox-in (:ctx fork))]
                (is (:ok (in-fork "(d/transact (room/db \"room-c-kb\") [{:entity/title \"c-via-other\"}])")))
                (sdb/attach! room-uuid (:kb-id c) :read)
                (let [r (in-room (str "(room/merge! \"other-parent\" " (pr-str (:slug fork)) ")"))]
                  (is (re-find #"merges into its own parent only" (str (:err r))) (pr-str r)))
                (let [r (in-room (str "(room/merge! \"merger\" " (pr-str (:slug fork)) ")"))]
                  (is (re-find #"may not write" (str (:err r))) (pr-str r)))
                (is (not (contains? (titles :c) "c-via-other")) "C's KB is unchanged")
                (in-room (str "(room/discard! " (pr-str (:slug fork)) ")")))
              (finally
                (spindel/with-world (:ctx other)
                  (try (governance/ungovern! (:conn (:store other))) (catch Throwable _))
                  (discourse/close-room! other))))))
        (testing "a fork that writes only what the room may write merges"
          (let [fork (fork-of)
                in-fork (sandbox-in (:ctx fork))]
            (is (= {:ok 2} (in-fork "(count (:tx-data (d/transact room/*kb* [{:entity/title \"own-from-fork\"}])))")))
            (is (= {:ok :merger} (in-room (str "(:id (room/merge! \"merger\" " (pr-str (:slug fork)) "))"))))
            (is (= {:ok #{"own-from-fork"}}
                   (in-room "(set (d/q '[:find [?t ...] :where [_ :entity/title ?t]] @room/*kb*))")))))
        (testing "and so does a fork of a fork, into it: the durable room's grants govern"
          (let [fork (fork-of)
                in-fork (sandbox-in (:ctx fork))
                nested (spindel/with-world (:ctx fork)
                         (discourse/fork-room fork {:isolation :ctx}))
                in-nested (sandbox-in (:ctx nested))]
            (is (= {:ok 2} (in-nested "(count (:tx-data (d/transact room/*kb* [{:entity/title \"own-from-nested\"}])))")))
            (is (= {:ok (:id fork)}
                   (in-fork (str "(:id (room/merge! " (pr-str (:slug fork)) " " (pr-str (:slug nested)) "))"))))
            (is (= {:ok true}
                   (in-fork "(contains? (set (d/q '[:find [?t ...] :where [_ :entity/title ?t]] @room/*kb*)) \"own-from-nested\")")))
            (in-room (str "(room/discard! " (pr-str (:slug fork)) ")")))))
      (finally
        ;; C's owner advanced its store above. The independent room A
        ;; intentionally holds its old read guard until the host refreshes.
        (systems/refresh! (:ec @world))
        (spindel/with-world (:ctx room)
          (try (governance/ungovern! (:conn (:store room))) (catch Throwable _))
          (discourse/close-room! room))))))

(deftest the-host-answers-for-its-own-permissions
  ;; a host whose vocabulary has more words (simmis: :merge implies :write)
  (let [{:keys [a b]} @world]
    (try
      (srooms/set-grant-permits! (fn [permission action]
                                   (and (= :write action)
                                        (contains? #{:read-write :merge :owner} permission))))
      (sdb/attach! (:room-id a) (:kb-id b) :merge)
      (is (= {:ok [true 2]}
             (edit "[(:writable? (first (filter #(= \"room-b-kb\" (:name %)) (room/databases))))
                   (count (:tx-data (d/transact (room/db \"room-b-kb\") [{:entity/title \"b-merge\"}])))]")))
      (is (contains? (titles :b) "b-merge"))
      (testing "a handle asks at every write: a downgrade holds at once"
        (is (= {:ok true} (ev "(def held (room/db \"room-b-kb\")) true")))
        (sdb/attach! (:room-id a) (:kb-id b) :read)
        (is (read-only? (ev "(d/transact held [{:entity/title \"b-after-downgrade\"}])")))
        (is (not (contains? (titles :b) "b-after-downgrade"))))
      (testing "the messages store stays read-only whatever the host answers"
        (srooms/set-grant-permits! (constantly true))
        (is (read-only? (ev "(d/transact room/*room* [{:message/id (random-uuid) :message/content \"forged\"}])"))))
      (finally
        (srooms/set-grant-permits! nil)
        (sdb/attach! (:room-id a) (:kb-id b) :read)))))

(deftest trunk-policy-makes-held-handles-read-only
  (let [{:keys [a c ec]} @world
        before (titles :a)
        calls (atom [])]
    (is (= {:ok true} (ev "(def trunk-held (room/db \"room-a-kb\")) true")))
    (try
      (srooms/set-trunk-write-policy!
       (fn [rid sid]
         (swap! calls conj [rid sid])
         (when (and (= rid (:room-id a)) (= sid (:kb-id a))) :fork-only)))
      (doseq [target ["room/*kb*" "trunk-held" "(room/db \"room-a-kb\")"
                      "(room/kb \"room-a-kb\")" "(d/connect {:store {:id \"room-a-kb\"}})"]
              tx ["d/transact" "d/transact!"]]
        (let [r (ev (str "(" tx " " target " [{:entity/title \"trunk-refused\"}])"))]
          (is (re-find #"this room's workflow writes through forks" (str (:err r))) (pr-str r))))
      (is (= before (titles :a)))
      (is (= {:ok false} (ev "(:writable? (first (filter #(= \"room-a-kb\" (:name %)) (room/databases))))")))
      (is (= {:ok true} (ev "(set? (set (d/q '[:find [?t ...] :where [_ :entity/title ?t]] @trunk-held)))")))
      (is (contains? (set @calls) [(:room-id a) (:kb-id a)]))
      (testing "another attached system is unaffected"
        (is (:ok (edit "(d/transact (room/db \"room-c-kb\") [{:entity/title \"unrestricted-attached\"}])")))
        (is (contains? (titles :c) "unrestricted-attached"))
        (with-approved-edit (:live-room @world)
          (fn [fork]
            (is (= :success
                   (:type ((:execute (get @tools/registry "knowledge_add"))
                           {:title "unrestricted-tool"}
                           {:kb-conn (srooms/room-kb-conn (:ctx fork) (:room-id a) "room-c-kb")
                            :room-id (:room-id a) :execution-ctx (:ctx fork)}))))))
        (is (contains? (titles :c) "unrestricted-tool")))
      (testing "the system predicate includes the trunk policy"
        (spindel/with-world ec
          (is (false? ((srooms/system-write-check (:room-id a))
                       (str "room-kb-" (.getName (io/file (:kb-path a)))))))))
      (finally (srooms/set-trunk-write-policy! nil)))
    (testing "removing the policy restores held handles"
      (is (:ok (edit "(d/transact trunk-held [{:entity/title \"trunk-restored\"}])")))
      (is (contains? (titles :a) "trunk-restored")))
    (testing "an installed hook returning nil keeps normal writes"
      (try
        (srooms/set-trunk-write-policy! (fn [_ _] nil))
        (is (:ok (edit "(d/transact trunk-held [{:entity/title \"nil-policy\"}])")))
        (finally (srooms/set-trunk-write-policy! nil))))))

(deftest fork-only-world-writes-and-merges
  (let [room (registry/lookup (droom/create-room! {:slug "fork-policy" :title "policy" :parent-id false}))
        rid (:room/id (sdb/room-by-slug "fork-policy"))
        evaluate (fn [ctx code]
                   (let [sci-ctx (sandbox/fork-for-session ctx)]
                     (sandbox/setup-agent-namespaces! sci-ctx ctx :room-id rid)
                     (spindel/with-world ctx
                       (sandbox/eval-code sci-ctx (str "(require '[datahike.api :as d] '[dvergr.room :as room]) " code)))))]
    (try
      (srooms/set-trunk-write-policy! (fn [room-id _] (when (= rid room-id) :fork-only)))
      (is (false? (:success (evaluate (:ctx room) "(d/transact room/*kb* [{:entity/title \"refused\"}])"))))
      (testing "a fork sharing the trunk context does not unlock its handles"
        (let [fork (spindel/with-world (:ctx room)
                     (discourse/fork-room room {:isolation :none}))]
          (try
            (is (re-find #"this room's workflow writes through forks"
                         (get-in (evaluate (:ctx room) "(d/transact room/*kb* [{:entity/title \"shared-refused\"}])")
                                 [:error :message])))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                  #"this room's workflow writes through forks"
                                  (files/write! fork {"policy.txt" {:text "shared-refused"}} {})))
            (finally (discourse/close-room! fork)))))
      (testing "file batches and tool gates refuse before their executors"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"this room's workflow writes through forks"
                              (files/write! room {"policy.txt" {:text "refused"}}
                                            {:boundary (constantly nil)})))
        (spindel/with-world (:ctx room)
          (is (= :error
                 (:type ((:execute (get @tools/registry "knowledge_add"))
                         {:title "tool-refused"}
                         {:room room :kb-conn (srooms/room-kb-conn (spindel/current-world) rid)})))))
        (doseq [effect [{:effect :fs/write :resource {:path "/policy.txt"}}
                        {:effect :git/commit :resource {:message "refused"}}
                        {:effect :db/transact :resource {:datoms 1}}
                        {:effect :tool/call :resource {:tool "opaque"}}
                        {:effect :eval/native :resource {:code "opaque"}}
                        {:effect :process/run :resource {:cmd "opaque"}}]]
          (let [ran (atom false)]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                  #"this room's workflow writes through forks"
                                  (effects/perform! (tools/effect-boundary {:room room})
                                                    effect #(reset! ran true))))
            (is (false? @ran))))
        (is (re-find #"this room's workflow writes through forks"
                     (get-in (evaluate (:ctx room) "(spit \"/policy.txt\" \"refused\")") [:error :message]))))
      (let [fork (spindel/with-world (:ctx room)
                   (discourse/fork-room room {:isolation :ctx}))]
        (is (string? (:commit (files/write! fork {"policy.txt" {:text "accepted"}} {}))))
        (is (true? (effects/perform! (tools/effect-boundary {:room fork})
                                     {:effect :tool/call :resource {:tool "opaque"}}
                                     (constantly true))))
        (is (:success (evaluate (:ctx fork) "(d/transact room/*kb* [{:entity/title \"fork-accepted\"}])")))
        (is (= true (:value (evaluate (:ctx fork) "(:writable? (first (filter #(= \"fork-policy-kb\" (:name %)) (room/databases))))"))))
        (spindel/with-world (:ctx room)
          (is (:ok? (forks/merge! fork :expect-state (forks/state-token fork))))))
      (is (= "accepted" (:text (files/read-file room "policy.txt" {}))))
      (spindel/with-world (:ctx room)
        (is (= #{"fork-accepted"}
               (substrate-datahike/with-db! (srooms/room-kb-conn (spindel/current-world) rid)
                 #(set (dh/q '[:find [?t ...] :where [_ :entity/title ?t]] %))))))
      (finally
        (srooms/set-trunk-write-policy! nil)
        (spindel/with-world (:ctx room)
          (try (governance/ungovern! (:conn (:store room))) (catch Throwable _)))
        (discourse/close-room! room)))))

(defn- with-policy-room
  ([slug f] (with-policy-room slug nil f))
  ([slug other f]
   (let [{:keys [room-ctx room-id]} (srooms/provision-room! {:slug slug :name slug})
         _ (when other
             (let [id (:repo-id other)
                   repo (:system (some #(when (= id (get-in % [:system :system/id])) %)
                                       (sdb/systems-for-room (:room-id other))))]
               (sdb/attach! room-id id :read-write)
               (#'srooms/register-system-into! room-ctx repo)))
         room (droom/register-prepared-room! room-id)]
     (try
       (spindel/with-world room-ctx (f room room-id))
       (finally
         (srooms/set-trunk-write-policy! nil)
         (discourse/close-room! room))))))

(deftest working-context-shell-obeys-trunk-policy
  (with-policy-room
    "policy-shell"
    (fn [room rid]
      (let [working (turn/new-working-ctx {:execution-ctx (:ctx room) :room-id rid})
            sci (chat/sci-context-in working (:ctx room))
            ws (gs/current-workspace (:ctx room))
            head #(gs/read-workspace! ws (comp :geschichte.commit/id grepo/head-commit))
            before (head)]
        (try
          (srooms/set-trunk-write-policy! (fn [r _] (when (= r rid) :fork-only)))
          (doseq [command ["echo refused > /shell-policy.txt" "git add ." "git commit -m refused"]]
            (let [result (sandbox/eval-code sci (str "(require '[babashka.process :as p]) (p/shell "
                                                     (pr-str command) ")"))]
              (is (false? (:success result)))
              (is (re-find #"this room's workflow writes through forks" (get-in result [:error :message])))))
          (is (nil? (get (gs/read-workspace! ws grepo/worktree) "shell-policy.txt")))
          (is (= before (head)))
          (srooms/set-trunk-write-policy! nil)
          (with-approved-edit room
            (fn [fork]
              (let [w (:ctx fork)
                    session (turn/new-working-ctx {:execution-ctx w :room-id rid})
                    child (chat/sci-context-in session w)]
                (try
                  (let [result (sandbox/eval-code child "(require '[babashka.process :as p]) (p/shell \"echo allowed > /shell-policy.txt\")")]
                    (is (:success result) (pr-str (:error result))))
                  (finally (chat/release-sci-in! session w))))))
          (is (some? (get (gs/read-workspace! ws grepo/worktree) "shell-policy.txt")))
          (finally (chat/release-sci-in! working (:ctx room))))))))

(deftest daemon-uploads-check-the-target-drive-before-mutation
  (with-policy-room
    "policy-upload"
    (fn [room rid]
      (let [conn (drive/ensure-room-drive! (:ctx room) rid)
            upload {:file-name "policy.txt" :bytes (.getBytes "upload") :mime "text/plain"}
            sid (:system/id (some #(when (= "drive" (get-in % [:system :system/name])) (:system %))
                                  (sdb/systems-for-room rid)))
            stored (atom 0)]
        (is (some? sid))
        (srooms/set-trunk-write-policy! (fn [r s] (when (and (= rid r) (= sid s)) :fork-only)))
        (with-redefs [blobs/store! (fn [& _] (swap! stored inc) (throw (ex-info "unexpected blob write" {})))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"this room's workflow writes through forks"
                                (uploads/store-upload! room "telegram" upload))))
        (is (zero? @stored))
        (is (empty? (drive/ls conn)))
        (let [fork (discourse/fork-room room {:isolation :ctx})]
          (try
            (is (some? (uploads/store-upload! fork "web" upload)))
            (is (empty? (drive/ls conn)))
            (finally
              (is (= :discarded (:outcome (discourse/discard-outcome fork))))
              (is (nil? (registry/lookup (:id fork)))))))
        (srooms/set-trunk-write-policy! nil)
        (is (some? (uploads/store-upload! room "web" upload)))
        (is (some? (drive/resolve-path conn "web/policy.txt")))))))

(deftest export-refuses-to-commit-a-protected-trunk
  (with-policy-room
    "policy-export"
    (fn [room rid]
      (let [workspace (gs/current-workspace (:ctx room))
            head #(gs/read-workspace! workspace (comp :geschichte.commit/id grepo/head-commit))
            index #(gs/read-workspace! workspace (comp :staged grepo/status))]
        (gs/with-canonical! workspace
          (fn [native]
            (is (zero? (:exit (gs/execute-git native ["tag" room-repo/import-tag]))))
            (mfs/write-string! (gs/filesystem native) "/export-policy.txt" "pending" false)))
        (let [before (head)
              staged (index)]
          (srooms/set-trunk-write-policy! (fn [r _] (when (= rid r) :fork-only)))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"this room's workflow writes through forks"
                                (room-repo/export room)))
          (is (= before (head)))
          (is (= staged (index)))
          (srooms/set-trunk-write-policy! nil)
          (is (some #(= "export-policy.txt" (:path %)) (:files (room-repo/export room)))))))))

(deftest file-and-git-gates-target-one-repository
  (with-policy-room
    "policy-two-repos" (:b @world)
    (fn [room rid]
      (let [other (:b @world)
            other-id (:repo-id other)
            own-system (srooms/repo-system-name (:path (first (srooms/room-repos rid))))]
        (gs/select-workspace! (:ctx room) own-system)
        (let [workspace (gs/current-workspace (:ctx room))]
          (let [sci (sandbox/fork-for-session (:ctx room))]
            (sandbox/setup-agent-namespaces! sci (:ctx room) :room-id rid)
            (srooms/set-trunk-write-policy! (fn [r s] (when (and (= rid r) (= other-id s)) :fork-only)))
            (is (string? (:commit (files/write! room {"repo-a.txt" {:text "allowed"}} {}))))
            (spindel/with-world nil
              (is (string? (:commit (files/write! room {"repo-a-host.txt" {:text "allowed"}}
                                                  {:boundary (tools/effect-boundary {:room room})})))))
            (with-approved-edit room
              (fn [fork]
                (let [private (sandbox/fork-for-session (:ctx fork))]
                  (sandbox/setup-agent-namespaces! private (:ctx fork) :room-id rid)
                  (doseq [code ["(spit \"/repo-a-sci.txt\" \"allowed\")"
                                "(require '[babashka.fs :as fs]) (fs/create-dir \"/repo-a-dir\")"
                                "(dvergr.skills/author! \"repo-a-skill\" {:description \"d\"} \"body\")"
                                "(dvergr.skills/lift! \"repo-a-lifted\" \"source\" \"body\")"
                                "(dvergr.skills/promote! \"repo-a-skill\" \"reviewer\" \"2026-10-16\")"
                                "(require '[git :as git]) (git/add \"repo-a-sci.txt\") (git/commit \"allowed\")"]]
                    (is (:success (sandbox/eval-code private code)) code)))))
            (sandbox/eval-code sci "(require '[git :as git])")
            (is (= "allowed" (:text (files/read-file room "repo-a.txt" {}))))
            (is (true? (get-in (sandbox/eval-code sci "(get (dvergr.skills/all) \"repo-a-skill\")")
                               [:value :vetted])))
            (is (false? (get-in (sandbox/eval-code sci "(get (dvergr.skills/all) \"repo-a-lifted\")")
                                [:value :vetted])))
            (gs/select-workspace! (:ctx room) (srooms/repo-system-name (:repo-path other)))
            (try
              (let [other-sci (sandbox/fork-for-session (:ctx room))]
                (sandbox/setup-agent-namespaces! other-sci (:ctx room) :room-id rid)
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"this room's workflow writes through forks"
                                      (files/write! room {"repo-b.txt" {:text "refused"}} {})))
                (doseq [code ["(spit \"/repo-b.txt\" \"refused\")"
                              "(dvergr.skills/author! \"repo-a-skill\" {:description \"d\"} \"body\")"
                              "(dvergr.skills/lift! \"repo-a-lifted\" \"source\" \"body\")"
                              "(dvergr.skills/promote! \"repo-a-skill\" \"reviewer\" \"2026-10-16\")"
                              "(require '[git :as git]) (git/add \".\")"
                              "(git/commit \"refused\")"]]
                  (is (re-find #"this room's workflow writes through forks"
                               (get-in (sandbox/eval-code other-sci code) [:error :message])))))
              (finally (gs/select-workspace! (:ctx room) own-system)))
            (let [own-id (:system-id workspace)]
              (is (some? own-id))
              (srooms/set-trunk-write-policy! (fn [r s] (when (and (= rid r) (= own-id s)) :fork-only))))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"this room's workflow writes through forks"
                                  (files/write! room {"repo-a.txt" {:text "refused"}} {})))
            (doseq [code ["(spit \"/repo-a-sci.txt\" \"refused\")" "(git/add \".\")" "(git/commit \"refused\")"
                          "(dvergr.skills/author! \"refused-skill\" {} \"body\")"
                          "(dvergr.skills/lift! \"refused-lifted\" \"source\" \"body\")"
                          "(dvergr.skills/promote! \"repo-a-lifted\" \"reviewer\" \"2026-10-16\")"]]
              (is (re-find #"this room's workflow writes through forks"
                           (get-in (sandbox/eval-code sci code) [:error :message]))))
            (is (= "allowed" (:text (files/read-file room "repo-a.txt" {}))))
            (is (nil? (get (gs/read-workspace! workspace grepo/worktree) "skills/refused-skill.md")))
            (is (nil? (get (gs/read-workspace! workspace grepo/worktree) "skills/refused-lifted.md")))
            (is (false? (get-in (sandbox/eval-code sci "(get (dvergr.skills/all) \"repo-a-lifted\")")
                                [:value :vetted])))))))))

(deftest knowledge-edit-checks-the-attempt-after-effect-admission
  (let [{:keys [live-room a]} @world]
    (with-approved-edit live-room
      (fn [fork]
        (let [conn (srooms/room-kb-conn (:ctx fork) (:room-id a) "room-a-kb")
              add! #((:execute (get @tools/registry "knowledge_add"))
                     {:title "Concurrent mention" :summary %}
                     {:kb-conn conn :room-id (:room-id a) :execution-ctx (:ctx fork)})
              edit! substrate-datahike/edit!]
          (doseq [n [1 2]]
            ;; Schedule a competing create, then a competing increment, between
            ;; the tool's initial read and acquisition of its private writer.
            (let [entered? (atom false)
                  result (with-redefs [substrate-datahike/edit!
                                       (fn [target f]
                                         (when (compare-and-set! entered? false true)
                                           (is (= :success (:type (add! "winner")))))
                                         (edit! target f))]
                           (add! "stale"))]
              (is (= :error (:type result)))
              (is (re-find #"Knowledge changed" (str (:error result))))
              (is (= #{[n "winner"]}
                     (substrate-datahike/with-db! conn
                       #(dh/q '[:find ?n ?s
                                :where [?e :entity/title "Concurrent mention"]
                                [?e :entity/mention-count ?n] [?e :entity/summary ?s]] %)))))))))))
