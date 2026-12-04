(ns dvergr.agent.checkpoint-boot-test
  "A Run checkpoint's pins survive the production boot and storage GC (port
   step 7, C2; the regression test of probe item 2 d/e): boot's orphan
   cleanup removes every other non-canonical workspace branch but keeps the
   pins, and a zero-grace collection after it keeps the pinned workspace
   state, the uncommitted file included, while an unpinned one is gone.
   The pins are named by a checkpoint a failed Run holds, so the boot's pin
   sweep (C4) keeps them; a pin no checkpoint names is deleted by it."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [datahike.versioning :as dv]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.agent.conversation-capture :as capture]
            [dvergr.agent.run :as run]
            [dvergr.agent.world :as world]
            [dvergr.discourse :as discourse]
            [dvergr.ops :as ops]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.principal :as principal]
            [dvergr.room.store :as room-store]
            [dvergr.storage-probe :as storage]
            [dvergr.substrate.geschichte :as gs]
            [dvergr.substrate.paths :as paths]
            [dvergr.substrate.systems :as systems]
            [dvergr.system.db :as sdb]
            [dvergr.system.forks :as forks]
            [dvergr.system.rooms :as rooms]
            [geschichte.bytes :as bytes]
            [geschichte.query :as gquery]
            [geschichte.repo :as repo]
            [geschichte.workspace :as gworkspace]
            [konserve.core :as k]
            [org.replikativ.spindel.core :as spindel]
            [org.replikativ.spindel.yggdrasil :as ygg]
            [yggdrasil.gc :as yg]
            [yggdrasil.protocols :as yp]))

(deftest orphan-sweep-counts-successful-removals-and-retries-the-rest
  (let [pin :ws/dvergr-checkpoint.pinned
        branches (atom #{pin :ws/orphan-a :ws/orphan-b})
        fail? (atom true)]
    (with-redefs [sdb/all-rooms (constantly [{:room/id :room}])
                  rooms/room-ctx-for (constantly :world)
                  rooms/room-repos (constantly [{:path "repo"}])
                  systems/system (constantly :repo)
                  gs/gy-connection (constantly :conn)
                  gworkspace/list (fn [_] @branches)
                  gworkspace/remove! (fn [_ branch]
                                       (when (and (= :ws/orphan-a branch) @fail?)
                                         (throw (ex-info "workspace busy" {})))
                                       (swap! branches disj branch)
                                       branch)]
      (is (= 1 (rooms/gc-orphan-fork-branches!)))
      (is (= #{pin :ws/orphan-a} @branches))
      (reset! fail? false)
      (is (= 1 (rooms/gc-orphan-fork-branches!)))
      (is (= #{pin} @branches))
      (is (zero? (rooms/gc-orphan-fork-branches!))))))

(defn- git! [dir & args]
  (let [r (apply shell/sh "git" "-C" dir "-c" "user.email=t@t" "-c" "user.name=checkpoint-test" args)]
    (when-not (zero? (:exit r)) (throw (ex-info (str "git " (str/join " " args) ": " (:err r)) r)))
    (str/trim (:out r))))

(defn- seed-repo! [dir]
  (.mkdirs (io/file dir))
  (git! dir "init" "-q" "-b" "main")
  (spit (io/file dir "README.md") "# checkpoint boot test\n")
  (git! dir "add" ".")
  (git! dir "commit" "-qm" "seed")
  dir)

(def ^:private kb-schema
  [{:db/ident :ck/key :db/valueType :db.type/string :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident :ck/value :db/valueType :db.type/long :db/cardinality :db.cardinality/one}])

(defn- with-zero-grace [f]
  (let [prev (rooms/storage-gc-enabled?)]
    (try
      (rooms/enable-storage-gc! true)
      (storage/with-zero-age f)
      (finally (rooms/enable-storage-gc! prev)))))

(defn- run-world-writes!
  "A Run world of `room` that writes a KB commit and committed, staged and
   uncommitted workspace files; returns its world and bases."
  [room {:keys [kb repo]} tag]
  (let [rw (binding [spindel/*world* (:ctx room)] (world/open! room (random-uuid) :review))
        ww (:ctx (:work rw))
        hk (systems/system ww kb)
        conn (gs/gy-connection (systems/system ww repo))]
    (dh/transact (:conn hk) kb-schema)
    (dh/transact (:conn hk) [{:ck/key tag :ck/value 1}])
    (repo/write! conn (str tag "-committed.txt") (bytes/utf8 "committed\n"))
    (repo/stage-all! conn)
    (repo/commit! conn {:message tag :author "checkpoint-boot-test"})
    (repo/write! conn (str tag "-staged.txt") (bytes/utf8 "staged\n"))
    (repo/stage-all! conn)
    (repo/write! conn (str tag "-untracked.txt") (bytes/utf8 "untracked\n"))
    {:rw rw :kb-base {:snapshot (str (dh/commit-id @(:conn hk)))}
     :repo-base {:checkpoint (checkpoint/geschichte-origin (systems/system ww repo))}}))

(defn- held-checkpoint!
  "A failed Run of `room` holding a checkpoint with `bases` (that ended at
   `ended-at`, default now): its pin name."
  [room bases & [ended-at]]
  (let [st (:store room) rid (room-store/conversation-id room)
        id (random-uuid) now (java.util.Date.)
        row {:run/id id :run/kind :agent-task :run/room (:id room) :run/actor :worker
             :run/trigger (random-uuid) :run/status :running :run/created-at now :run/started-at now
             :run/updated-at now}
        prepared (capture/prepare [{:message/id (random-uuid) :message/role :user :message/content "boot"
                                    :message/created-at now}])
        record (checkpoint/make-record {:run id :control-room (:id room) :step 0 :agent {:agent/id :worker}
                                        :task "boot" :conversation (capture/manifest prepared) :bases bases})]
    (room-store/-store-run! st rid row)
    (room-store/-record-run-checkpoint! st rid id nil record prepared)
    (room-store/-store-run! st rid (assoc row :run/status :failed :run/ended-at (or ended-at now)))
    (checkpoint/pin-name record)))

(deftest pins-survive-boot-cleanup-and-zero-grace-gc
  (let [prev-home (paths/home)
        base (str (System/getProperty "java.io.tmpdir") "/dvergr-checkpoint-boot-" (random-uuid))
        seed (seed-repo! (str base "/seed"))
        home (str base "/home")
        start! (fn [] (paths/set-home! home) (sdb/reset-conn!) (daemon/start! {:agents {}}))
        stop! (fn [d] (try (daemon/stop! d) (finally (sdb/reset-conn!))))
        slug "ckpt-boot"
        pin-of (atom nil)
        legacy-id (random-uuid)
        orphan (str checkpoint/pin-prefix "ckpt-boot." (random-uuid) "." (random-uuid))]
    (try
      (with-redefs [gs/sandbox-repo (constantly seed)]
        (let [state
              (let [d (start!)]
                (try
                  (let [room (ops/resolve-room d (:id (ops/invoke d principal/local-principal :room/create
                                                                  {:title slug :slug slug})))
                        rid (:room/id (sdb/room-by-slug slug))
                        sids {:kb (rooms/kb-system-name (:system/scope (:system (first (sdb/systems-for-room-of-type rid :kb)))))
                              :repo (rooms/repo-system-name (:path (first (rooms/room-repos rid))))}
                        hk (first (forks/room-system slug (:kb sids)))
                        hr (first (forks/room-system slug (:repo sids)))
                        trunk (gs/gy-connection hr)
                        trunk-state {:commit (dh/commit-id @trunk) :refs (repo/refs trunk)
                                     :tree (repo/tree trunk :head)}
                        pinned (run-world-writes! room sids "pinned")
                        control (run-world-writes! room sids "control")
                        fork-room (:work (:rw pinned))
                        fork (discourse/fork-handle fork-room)
                        fork-id (:id fork)
                        fork-conn (gs/gy-connection (systems/system (:ctx fork-room) (:repo sids)))
                        branch (get-in @fork-conn [:config :branch])
                        locator (get-in (sdb/fork-row fork-id) [:locators (:repo sids)])
                        ;; a failed Run holds the checkpoint naming the pinned
                        ;; bases: the boot sweep keeps its pins
                        pin (held-checkpoint! room {(:kb sids) (:kb-base pinned) (:repo sids) (:repo-base pinned)})]
                    (reset! pin-of pin)
                    (is (= :main (yp/current-branch hr)))
                    (is (contains? (set (gworkspace/list trunk)) branch))
                    (is (= [(get-in @trunk [:config :store :id]) branch] (:workspace-id locator)))
                    (is (not (contains? locator :branch)))
                    (is (= locator (get-in (discourse/fork-descriptor fork-room)
                                           [:fork/locators (:repo sids)])))
                    (testing "a missing workspace diff still fails the merge grant check"
                      (with-redefs [ygg/diff (constantly {})
                                    rooms/system-write-check (fn [_ _] #(not= (:repo sids) %))]
                        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"may not write"
                                              (rooms/assert-merge-permitted! slug fork)))))
                    (is (= :created (checkpoint/pin! hk (:kb-base pinned) pin)))
                    (is (= :created (checkpoint/pin! hr (:repo-base pinned) pin)))
                    ;; a pin no checkpoint names: the boot sweep deletes it
                    (is (= :created (checkpoint/pin! hk (:kb-base pinned) orphan)))
                    ;; a branch boot cleanup must remove: an ordinary workspace branch
                    (gworkspace/fork! trunk "ckpt-boot-other")
                    (sdb/write-fork-row! legacy-id {:status :open :origin-slug slug
                                                    :locators {(:repo sids) {:base (:base locator) :branch :main}}})
                    (world/settle! (:rw control) :failed)
                    (is (= :open (:status (sdb/fork-row fork-id))))
                    (assoc sids :pinned (dissoc pinned :rw) :control (dissoc control :rw)
                           :fork-id fork-id :branch branch :trunk trunk-state))
                  (finally
                    ;; Retain the crash-time row and physical workspace while
                    ;; closing this daemon's handles for the next boot.
                    (let [write! sdb/write-fork-row!]
                      (with-redefs [sdb/write-fork-row! (fn [id row]
                                                          (when-not (= :abandoned (:status row))
                                                            (write! id row)))]
                        (stop! d))))))
              d (start!)]
          (try
            (let [pin @pin-of
                  hk (first (forks/room-system slug (:kb state)))
                  hr (first (forks/room-system slug (:repo state)))
                  cr (gs/gy-connection hr)
                  listed (set (gworkspace/list cr))]
              (testing "boot's orphan cleanup keeps the pin and removes the other branches"
                (is (= :cleaned (:status (sdb/fork-row (:fork-id state)))))
                (is (= :cleaned (:status (sdb/fork-row legacy-id))))
                (is (not (contains? listed (:branch state))))
                (is (contains? listed (gworkspace/branch-key pin)) (pr-str listed))
                (is (not (contains? listed (gworkspace/branch-key "ckpt-boot-other"))))
                (is (every? checkpoint/pin-branch? listed) (pr-str listed))
                (is (contains? (set (yp/branches hk)) (keyword pin))))
              (testing "boot leaves the canonical workspace and its logical refs intact"
                (is (= gworkspace/canonical-branch (get-in @cr [:config :branch])))
                (is (= (:trunk state) {:commit (dh/commit-id @cr) :refs (repo/refs cr)
                                       :tree (repo/tree cr :head)})))
              (testing "the boot's pin sweep deleted the pin no checkpoint names"
                (is (not (contains? (set (yp/branches hk)) (keyword orphan)))))
              (with-zero-grace #(rooms/gc-stores!))
              (testing "after a zero-grace collection the pinned state is whole"
                (let [origin (get-in state [:pinned :repo-base :checkpoint])
                      db (gworkspace/resolve-checkpoint cr origin)
                      tree (gquery/worktree db)]
                  (is (= :ok (try (yp/validate-checkpoint-origin! hr origin {:sync? true}) :ok
                                  (catch Throwable t (ex-message t)))))
                  (is (every? #(contains? tree %) ["pinned-committed.txt" "pinned-staged.txt" "pinned-untracked.txt"])
                      (pr-str (keys tree))))
                (let [commit (parse-uuid (get-in state [:pinned :kb-base :snapshot]))
                      pinned-db (dv/commit-as-db (:store @(:conn hk)) commit)]
                  (is (some? pinned-db))
                  (is (= 1 (dh/q '[:find ?v . :where [?e :ck/key "pinned"] [?e :ck/value ?v]] pinned-db)))))
              (testing "an unpinned origin is gone: the collection was effective"
                (is (= :geschichte.workspace/checkpoint-unavailable
                       (try (gworkspace/resolve-checkpoint cr (get-in state [:control :repo-base :checkpoint])) nil
                            (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
              (stop! d))
            (catch Throwable t (stop! d) (throw t)))))
      (finally (paths/set-home! prev-home)))))

(deftest boot-expires-checkpoints-by-retention-with-collection-off
  ;; `:gc {:retention-days n}` without `:enabled? true`: no storage collection
  ;; runs, but the boot's sweep still releases what the retention expired
  (let [prev-home (paths/home)
        base (str (System/getProperty "java.io.tmpdir") "/dvergr-checkpoint-boot-expiry-" (random-uuid))
        seed (seed-repo! (str base "/seed"))
        home (str base "/home")
        start! (fn [config] (paths/set-home! home) (sdb/reset-conn!) (daemon/start! config))
        stop! (fn [d] (try (daemon/stop! d) (finally (sdb/reset-conn!))))
        slug "ckpt-boot-expiry"
        old (java.util.Date. (- (System/currentTimeMillis) (* 10 24 3600 1000)))]
    (try
      (with-redefs [gs/sandbox-repo (constantly seed)]
        (let [state
              (let [d (start! {:agents {}})]
                (try
                  (let [room (ops/resolve-room d (:id (ops/invoke d principal/local-principal :room/create
                                                                  {:title slug :slug slug})))
                        rid (:room/id (sdb/room-by-slug slug))
                        kb (rooms/kb-system-name (:system/scope (:system (first (sdb/systems-for-room-of-type rid :kb)))))
                        hk (first (forks/room-system slug kb))
                        kb-base {:snapshot (str (dh/commit-id @(:conn hk)))}
                        expired (held-checkpoint! room {kb kb-base} old)
                        recent (held-checkpoint! room {kb kb-base})]
                    (is (= :created (checkpoint/pin! hk kb-base expired)))
                    (is (= :created (checkpoint/pin! hk kb-base recent)))
                    {:kb kb :expired expired :recent recent})
                  (finally (stop! d))))
              d (start! {:agents {} :gc {:retention-days 1}})]
          (try
            (let [room (ops/resolve-room d slug)
                  hk (first (forks/room-system slug (:kb state)))
                  branches (set (yp/branches hk))
                  holders (into {} (keep (fn [r] (when-let [rec (checkpoint/run-record r)]
                                                   [(checkpoint/pin-name rec) (:run/id r)])))
                                (run/runs room))]
              (is (not (rooms/storage-gc-enabled?)) "storage collection is off")
              (is (not (contains? holders (:expired state))) "the expired checkpoint was released at boot")
              (is (not (contains? branches (keyword (:expired state)))) "and its pin deleted")
              (is (contains? holders (:recent state)) "a checkpoint within the retention is kept")
              (is (contains? branches (keyword (:recent state)))))
            (finally (stop! d)))))
      (finally (paths/set-home! prev-home)))))

(def ^:private crash-room "storage-crash")

(defn- check-crash! [condition message data]
  (when-not condition
    (throw (ex-info message data))))

(defn- storage-conns [{:keys [kb repo]}]
  (let [rid (:room/id (sdb/room-by-slug crash-room))]
    {:system (sdb/get-conn)
     :messages (rooms/room-msgs-conn (rooms/room-ctx-for rid) rid)
     :kb (:conn (first (forks/room-system crash-room kb)))
     :geschichte (gs/gy-connection (first (forks/room-system crash-room repo)))}))

(defn- census [sids]
  (update-vals (storage-conns sids) storage/store))

(defn- trunk-state [sids]
  (let [{:keys [kb geschichte]} (storage-conns sids)]
    {:kb (dh/commit-id @kb) :geschichte (dh/commit-id @geschichte)
     :refs (repo/refs geschichte) :tree (repo/tree geschichte :head)}))

(defn- churn! [room sids]
  ;; Discard the same number of forks each round on a fixed trunk. This
  ;; isolates discarded fork work from accepted room and repository history.
  (storage/with-zero-age
    (fn []
      (storage/sweep! {})
      (into [(census sids)]
            (for [round (range 1 6)]
              (let [before (census sids)
                    live (mapv #(run-world-writes! room sids (str "discard-" round "-" %)) (range 3))
                    allocated (census sids)
                    _ (doseq [{:keys [rw]} live]
                        (let [result (world/settle! rw :failed)]
                          (check-crash! (= :discarded (:status result)) "Fork discard did not settle" result)))
                    discarded (census sids)
                    _ (doseq [kind [:kb :geschichte]]
                        (check-crash! (= (get-in before [kind :branches]) (get-in discarded [kind :branches]))
                                      "Orderly discard left a branch registered" {:kind kind :round round}))
                    report (storage/sweep! {})]
                {:round round :live-forks 3 :before before :live allocated
                 :discarded discarded :sweep report :after-gc (census sids)}))))))

(defn- crash-write! [state-file]
  (check-crash! (not (.exists (io/file state-file))) "Crash state file already exists" {:path state-file})
  (let [d (daemon/start! {:agents {}})
        room (ops/resolve-room d (:id (ops/invoke d principal/local-principal :room/create
                                                  {:title crash-room :slug crash-room})))
        rid (:room/id (sdb/room-by-slug crash-room))
        sids {:kb (rooms/kb-system-name (:system/scope (:system (first (sdb/systems-for-room-of-type rid :kb)))))
              :repo (rooms/repo-system-name (:path (first (rooms/room-repos rid))))}
        settled-rounds (churn! room sids)
        trunk (trunk-state sids)
        held (run-world-writes! room sids "held")
        dead (run-world-writes! room sids "crashed")
        bases {(:kb sids) (:kb-base held) (:repo sids) (:repo-base held)}
        pin (held-checkpoint! room bases)
        orphan (str checkpoint/pin-prefix crash-room "." (random-uuid) "." (random-uuid))
        hk (first (forks/room-system crash-room (:kb sids)))
        hr (first (forks/room-system crash-room (:repo sids)))
        live-forks (mapv (comp :id discourse/fork-handle :work :rw) [held dead])]
    (doseq [[system base] [[hk (:kb-base held)] [hr (:repo-base held)]]]
      (check-crash! (= :created (checkpoint/pin! system base pin)) "Could not create held pin" {}))
    (check-crash! (= :created (checkpoint/pin! hk (:kb-base dead) orphan)) "Could not create orphan pin" {})
    (doseq [id live-forks]
      (check-crash! (= :open (:status (sdb/fork-row id))) "Fork was not live at halt" {:fork id}))
    (spit state-file
          (pr-str {:sids sids :trunk trunk :bases bases :pin pin :orphan orphan :forks live-forks
                   :discard-rounds settled-rounds :before-halt (census sids)
                   :dead (dissoc dead :rw)}))
    (println "Halting with two open forks and a held checkpoint")
    (flush)
    (.halt (Runtime/getRuntime) 73)))

(defn- room-sweep! [sids]
  (let [rid (:room/id (sdb/room-by-slug crash-room))
        collect yg/gc-system!
        reports (atom {})]
    (with-redefs [yg/gc-system! (fn [system opts]
                                  (let [sid (yp/system-id system)
                                        result (promise)
                                        sweep (collect system opts)]
                                    (swap! reports assoc sid result)
                                    (fn [ok reject]
                                      (sweep (fn [v] (deliver result [:ok v]) (ok v))
                                             (fn [e] (deliver result [:error e]) (reject e))))))]
      (let [started (rooms/gc-room! (rooms/room-ctx-for rid) rid)
            results (update-vals @reports storage/await-gc)]
        (check-crash! (and (every? #(= :ok (first %)) (vals results))
                           (every? started (vals sids))
                           (= (set (keys started)) (set (keys results))))
                      "Room GC failed to complete" {:started started :results results})
        (update-vals results second)))))

(defn- unreadable-head-probe! [conn]
  (let [store (:store @conn)
        opts {:sync? true}
        branches (k/get store :branches nil opts)
        before (storage/store conn)]
    (let [failure (try
                    (k/assoc store :branches (conj branches :missing-head) opts)
                    (storage/await-gc (dh/gc-storage conn (java.util.Date. 0) {:min-age-ms 0}))
                    (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))
                    (finally (k/assoc store :branches branches opts)))
          after (storage/store conn)]
      (check-crash! (and (= :gc-branch-head-unreadable failure)
                         (= before after))
                    "A failed mark changed the fixture store" {:failure failure :before before :after after})
      {:error failure :before before :after after})))

(defn- crash-reopen! [state-file result-file]
  (let [{:keys [sids trunk bases pin orphan forks dead before-halt] :as state}
        (edn/read-string (slurp state-file))
        stages (atom {})
        cleanup forks/cleanup-fork-rows!
        pins checkpoint/sweep-pins!
        orphans rooms/gc-orphan-fork-branches!
        record-stage! (fn [stage f args]
                        (let [report (apply f args)]
                          (swap! stages assoc stage {:report report :stores (census sids)})
                          report))
        d (with-redefs [forks/cleanup-fork-rows!
                        (fn [& args]
                          (swap! stages assoc :before-boot-cleanup {:stores (census sids)})
                          (record-stage! :fork-rows cleanup args))
                        checkpoint/sweep-pins! (fn [& args] (record-stage! :boot-pins pins args))
                        rooms/gc-orphan-fork-branches! (fn [& args] (record-stage! :boot-orphans orphans args))]
            (daemon/start! {:agents {}}))]
    (try
      (let [boot (census sids)
            {:keys [kb geschichte]} (storage-conns sids)
            stock (storage/sweep! {})
            after-stock (census sids)
            aged (storage/with-zero-age #(storage/sweep! {}))
            after-aged (census sids)
            repo-tree (gquery/worktree (gworkspace/resolve-checkpoint geschichte
                                                                      (get-in bases [(:repo sids) :checkpoint])))
            commit-db #(dv/commit-as-db (:store @kb) (parse-uuid (:snapshot %)))]
        (check-crash! (and (= (set forks) (set (get-in @stages [:fork-rows :report])))
                           (every? #(= :cleaned (:status (sdb/fork-row %))) forks))
                      "Boot did not clean the live fork rows" {:forks forks})
        (check-crash! (and (pos? (get-in @stages [:boot-orphans :report]))
                           (some #(= orphan (:pin %)) (get-in @stages [:boot-pins :report :deleted])))
                      "Boot did not report both orphan cleanup paths" {:stages @stages})
        (check-crash! (and (= #{:db (keyword pin)} (get-in boot [:kb :branches]))
                           (= #{:db (gworkspace/branch-key pin)} (get-in boot [:geschichte :branches]))
                           (contains? (get-in before-halt [:kb :pins]) (keyword orphan)))
                      "Boot left orphan branches or lost a held pin" {:before before-halt :boot boot})
        (check-crash! (= trunk (trunk-state sids)) "Boot or GC changed the trunk" {:expected trunk})
        (check-crash! (and (commit-db (get bases (:kb sids)))
                           (every? #(contains? repo-tree %) ["held-committed.txt" "held-staged.txt" "held-untracked.txt"])
                           (nil? (commit-db (:kb-base dead)))
                           (= :geschichte.workspace/checkpoint-unavailable
                              (try (gworkspace/resolve-checkpoint geschichte (get-in dead [:repo-base :checkpoint]))
                                   nil
                                   (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
                      "Collection lost held state or retained an unpinned crash snapshot" {})
        (let [released (checkpoint/sweep-pins! {:release-before (java.util.Date. Long/MAX_VALUE)})
              after-release (census sids)
              report (with-zero-grace #(room-sweep! sids))
              after-room-gc (census sids)]
          (check-crash! (and (seq (:released released))
                             (empty? (get-in after-room-gc [:geschichte :pins]))
                             (empty? (get-in after-room-gc [:kb :pins]))
                             (nil? (commit-db (get bases (:kb sids))))
                             (= trunk (trunk-state sids)))
                        "Releasing the held checkpoint changed the trunk or kept a pin" released)
          (spit result-file
                (pr-str (assoc state :jdk (System/getProperty "java.runtime.version")
                               :boot @stages :stock-sweep {:report stock :stores after-stock}
                               :aged-sweep {:report aged :stores after-aged}
                               :pin-release {:report released :stores after-release}
                               :room-sweep {:report report :stores after-room-gc}
                               :unreadable-head (unreadable-head-probe! kb)
                               :passed? true)))))
      (finally (daemon/stop! d)))))

(defn -main [phase dir]
  (let [root (io/file dir)
        seed (io/file root "seed")
        state (io/file root "before-halt.edn")]
    (paths/set-home! (io/file root "home"))
    (with-redefs [gs/sandbox-repo (constantly (str seed))]
      (case phase
        "halt" (do (check-crash! (zero? (:files (storage/disk (paths/home))))
                                 "Crash fixture needs an empty home" {:home (paths/home)})
                   (seed-repo! (str seed))
                   (crash-write! state))
        "boot" (crash-reopen! state (io/file root "boot.edn"))))
    (shutdown-agents)))
