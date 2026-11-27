(ns dvergr.agent.checkpoint-boot-test
  "A Run checkpoint's pins survive the production boot and storage GC (port
   step 7, C2; the regression test of probe item 2 d/e): boot's orphan
   cleanup removes every other non-canonical workspace branch but keeps the
   pins, and a zero-grace collection after it keeps the pinned workspace
   state, the uncommitted file included, while an unpinned one is gone.
   The pins are named by a checkpoint a failed Run holds, so the boot's pin
   sweep (C4) keeps them; a pin no checkpoint names is deleted by it."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [datahike.versioning :as dv]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.agent.conversation-capture :as capture]
            [dvergr.agent.world :as world]
            [dvergr.ops :as ops]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.principal :as principal]
            [dvergr.room.store :as room-store]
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
            [org.replikativ.spindel.v2.core :as v2]
            [yggdrasil.protocols :as yp]))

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

(defn- with-zero-grace
  "Run `f` with deleting GC enabled and every Datahike collection at zero
   grace: the worst case (production spares objects younger than 15 minutes)."
  [f]
  (let [prev (rooms/storage-gc-enabled?)
        gc-storage dh/gc-storage]
    (try (rooms/enable-storage-gc! true)
         (with-redefs [dh/gc-storage (fn
                                       ([conn] (gc-storage conn (java.util.Date. 0) {:min-age-ms 0}))
                                       ([conn rb] (gc-storage conn rb {:min-age-ms 0}))
                                       ([conn rb opts] (gc-storage conn rb (assoc opts :min-age-ms 0))))]
           (f))
         (finally (rooms/enable-storage-gc! prev)))))

(defn- run-world-writes!
  "A Run world of `room` that writes a KB commit and committed, staged and
   uncommitted workspace files; returns its world and bases."
  [room {:keys [kb repo]} tag]
  (let [rw (binding [v2/*world* (:ctx room)] (world/open! room (random-uuid) :review))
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
  "A failed Run of `room` holding a checkpoint with `bases`: its pin name."
  [room bases]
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
    (room-store/-store-run! st rid (assoc row :run/status :failed :run/ended-at now))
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
                        pinned (run-world-writes! room sids "pinned")
                        control (run-world-writes! room sids "control")
                        ;; a failed Run holds the checkpoint naming the pinned
                        ;; bases: the boot sweep keeps its pins
                        pin (held-checkpoint! room {(:kb sids) (:kb-base pinned) (:repo sids) (:repo-base pinned)})]
                    (reset! pin-of pin)
                    (is (= :created (checkpoint/pin! hk (:kb-base pinned) pin)))
                    (is (= :created (checkpoint/pin! hr (:repo-base pinned) pin)))
                    ;; a pin no checkpoint names: the boot sweep deletes it
                    (is (= :created (checkpoint/pin! hk (:kb-base pinned) orphan)))
                    ;; a branch boot cleanup must remove: an ordinary workspace branch
                    (gworkspace/fork! (gs/gy-connection hr) "ckpt-boot-other")
                    (world/settle! (:rw control) :failed)
                    ;; the pinned Run world stays open: a stop leaves it as a crash does
                    (assoc sids :pinned (dissoc pinned :rw) :control (dissoc control :rw)))
                  (finally (stop! d))))
              d (start!)]
          (try
            (let [pin @pin-of
                  hk (first (forks/room-system slug (:kb state)))
                  hr (first (forks/room-system slug (:repo state)))
                  cr (gs/gy-connection hr)
                  listed (set (gworkspace/list cr))]
              (testing "boot's orphan cleanup keeps the pin and removes the other branches"
                (is (contains? listed (gworkspace/branch-key pin)) (pr-str listed))
                (is (not (contains? listed (gworkspace/branch-key "ckpt-boot-other"))))
                (is (every? checkpoint/pin-branch? listed) (pr-str listed))
                (is (contains? (set (yp/branches hk)) (keyword pin))))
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
