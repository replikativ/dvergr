(ns dvergr.agent.resume-world-test
  "A resumed Run's world (port step 7, C3), in daemon Rooms with production
   stores (a KB, the messages store, a Geschichte workspace): it starts at
   the checkpoint's bases; pins keep those through the old world's discard
   and a zero-grace storage GC, and without them the preflight refuses
   before anything is written; a base lost after the preflight fails the
   successor, which then holds the checkpoint; a resumed world merges back
   three-way, and a merge whose base is gone (D-7m M1) is refused and kept
   for review. Model steps are stubbed."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [datahike.api :as dh]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.agent.world :as world]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.chat.context :as chat-context]
            [dvergr.discourse :as discourse]
            [dvergr.model.providers :as providers]
            [dvergr.ops :as ops]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.principal :as principal]
            [dvergr.resource :as resource]
            [dvergr.substrate.geschichte :as gs]
            [dvergr.substrate.paths :as paths]
            [dvergr.substrate.systems :as systems]
            [dvergr.system.db :as sdb]
            [dvergr.system.forks :as forks]
            [dvergr.system.rooms :as rooms]
            [geschichte.bytes :as bytes]
            [geschichte.query :as gquery]
            [geschichte.repo :as repo]
            [org.replikativ.spindel.core :as spindel]
            [yggdrasil.adapters.datahike :as dh-adapter]))

(def ^:dynamic *daemon* nil)
(def ^:dynamic *base* nil)

(defn- git! [dir & args]
  (let [r (apply shell/sh "git" "-C" dir "-c" "user.email=t@t" "-c" "user.name=resume-test" args)]
    (when-not (zero? (:exit r)) (throw (ex-info (str "git " (str/join " " args) ": " (:err r)) r)))
    (str/trim (:out r))))

(defn- seed-repo! [dir]
  (.mkdirs (io/file dir))
  (git! dir "init" "-q" "-b" "main")
  (spit (io/file dir "README.md") "# resume test\n")
  (git! dir "add" ".")
  (git! dir "commit" "-qm" "seed")
  dir)

(use-fixtures :once
  (fn [f]
    (let [prev-home (paths/home)
          base (str (System/getProperty "java.io.tmpdir") "/dvergr-resume-world-" (random-uuid))
          seed (seed-repo! (str base "/seed"))]
      (paths/set-home! (str base "/home"))
      (sdb/reset-conn!)
      (with-redefs [gs/sandbox-repo (constantly seed)
                    providers/ensure-initialized! (constantly nil)]
        (let [dmn (daemon/start! {:agents {}})]
          (try
            (binding [*daemon* dmn *base* base] (f))
            (finally
              (try (daemon/stop! dmn) (catch Exception _))
              (sdb/reset-conn!)
              (paths/set-home! prev-home))))))))

(defn- op [k args] (ops/invoke *daemon* principal/local-principal k args))

(defn- room!
  "A new daemon Room: its live room, slug and system ids."
  [slug]
  (let [room (ops/resolve-room *daemon* (:id (op :room/create {:title slug :slug slug})))
        rid (:room/id (sdb/room-by-slug slug))]
    {:room room :slug slug :rid rid
     :kb (rooms/kb-system-name (:system/scope (:system (first (sdb/systems-for-room-of-type rid :kb)))))
     :repo (rooms/repo-system-name (:path (first (rooms/room-repos rid))))}))

(def ^:private team
  (-> (roster/make-roster {:id :resume-world-team})
      (roster/make-agent {:id :worker :tools #{} :model-policy {:provider :test :model "resume-test"}
                          :program {:kind :llm :max-model-steps 8 :auto-compact? false}})))

(def ^:private kb-schema
  [{:db/ident :ck/key :db/valueType :db.type/string :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident :ck/value :db/valueType :db.type/long :db/cardinality :db.cardinality/one}])

(defn- say [chat-ctx content]
  (chat-context/add-message! chat-ctx {:role :assistant :content content}))

(defn- work-world [opts] (get-in opts [:tool-ctx :execution-ctx]))

(defn- kb-conn [r w] (:conn (systems/system w (:kb r))))

(defn- write-kb! [r w k v]
  (let [conn (kb-conn r w)]
    (dh/transact conn kb-schema)
    (dh/transact conn [{:ck/key k :ck/value v}])))

(defn- kb-value
  "`k`'s value in world `w`'s KB, or nil."
  [r w k]
  (let [db @(kb-conn r w)]
    (when (some #(= :ck/key (:db/ident %)) (dh/q '[:find [(pull ?e [:db/ident]) ...] :where [?e :db/ident]] db))
      (dh/q '[:find ?v . :in $ ?k :where [?e :ck/key ?k] [?e :ck/value ?v]] db k))))

(defn- workspace [r w] (gs/gy-connection (systems/system w (:repo r))))

(defn- in-world [{:keys [room]} f] (binding [spindel/*world* (:ctx room)] (f)))

(defn- error-type [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(defmacro ^:private with-model [f & body]
  `(with-redefs [chat-agent/run-agent-turn! (fn [c# o#] (~f (:run-id o#) (:turn-number o#) c# o#))]
     ~@body))

(defn- stopped-run!
  "A Run of `r` that runs `(step0 work-world)` (its gap is then checkpointed),
   then `(step1 work-world)` and fails: its id."
  [r settlement step0 & [step1]]
  (with-model (fn [_ step c opts]
                (if (zero? step)
                  (do (step0 (work-world opts)) (say c "step 0") :continue)
                  (do (when step1 (step1 (work-world opts)))
                      (throw (ex-info "the model failed" {})))))
    (let [h (in-world r #(program/hire! (:room r) team :worker {:task "resume" :settlement settlement}))]
      (is (= :failed (:run/status (in-world r #(deref h 120000 ::timeout)))))
      (program/run-id h))))

(defn- resume!
  "Resume `run-id` of `r`; the successor's step runs `(f run-id step chat-ctx
   opts)`: `[successor-id result]`."
  [r run-id f]
  (with-model f
    (let [h (in-world r #(program/resume! (:room r) (:room r) run-id))]
      [(program/run-id h) (in-world r #(deref h 120000 ::timeout))])))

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

(defn- durable [{:keys [slug]} sid] (first (forks/room-system slug sid)))

(defn- unpin!
  "Delete by hand the pin of `run-id`'s checkpoint base of `sid`."
  [r run-id sid]
  (let [record (checkpoint/run-record (run/run (:room r) run-id))]
    (is (true? (checkpoint/unpin! (durable r sid) (get-in record [:checkpoint/bases sid])
                                  (checkpoint/pin-name record))))))

(defn- step-0-writes! [r w]
  (write-kb! r w "k" 0)
  (let [conn (workspace r w)]
    (repo/write! conn "committed.txt" (bytes/utf8 "committed\n"))
    (repo/stage-all! conn)
    (repo/commit! conn {:message "step 0" :author "resume-test"})
    (repo/write! conn "committed.txt" (bytes/utf8 "staged edit"))
    (repo/stage-all! conn)
    (repo/write! conn "committed.txt" (bytes/utf8 "unstaged edit"))
    (repo/write! conn "uncommitted.txt" (bytes/utf8 "uncommitted\n"))))

(defn- observed
  "What a resumed Run's world shows at its first step."
  [r w]
  (let [conn (workspace r w)]
    {:kb (kb-value r w "k")
     :file-versions (mapv #(bytes/decode-utf8 (repo/read-entry conn (get (repo/tree conn %) "committed.txt")))
                          [:head :index :worktree])
     :untracked-bytes (some-> (repo/read conn "uncommitted.txt") bytes/decode-utf8)
     :files (set (keys (gquery/worktree @conn)))
     :uncommitted (set (map :path (repo/status-entries conn)))}))

(deftest the-resumed-world-starts-at-the-step-0-writes
  (let [r (room! "resume-bases")
        t (stopped-run! r :discard #(step-0-writes! r %) #(write-kb! r % "k" 1))
        seen (atom nil)
        [s result] (resume! r t (fn [_ _ c opts] (reset! seen (observed r (work-world opts))) (say c "done") :complete))]
    (is (= :completed (:run/status result)) (pr-str (select-keys result [:run/status :run/error])))
    (is (= t (:run/resumes (run/run (:room r) s))))
    (is (= ["committed\n" "staged edit" "unstaged edit"] (:file-versions @seen)))
    (is (= "uncommitted\n" (:untracked-bytes @seen)))
    (is (= 0 (:kb @seen)) "the KB as the step-0 gap left it, not the interrupted step's write")
    (is (every? (:files @seen) ["committed.txt" "uncommitted.txt"]) (pr-str @seen))
    (is (contains? (:uncommitted @seen) "uncommitted.txt") "the uncommitted file is still uncommitted")
    (testing "the parent is unchanged"
      (is (nil? (kb-value r (:ctx (:room r)) "k")))
      (is (not-any? #{"committed.txt" "uncommitted.txt"}
                    (keys (gquery/worktree @(workspace r (:ctx (:room r))))))))))

(deftest pins-keep-the-bases-through-gc-and-without-them-the-preflight-refuses
  (let [r (room! "resume-gc")
        [ok lost-kb lost-repo] (repeatedly 3 #(stopped-run! r :discard (fn [w] (step-0-writes! r w))))
        _ (unpin! r lost-kb (:kb r))
        _ (unpin! r lost-repo (:repo r))
        report (with-zero-grace #(rooms/gc-stores!))
        _ (is (not-any? #(contains? % :error) (vals (get-in report [:systems (:rid r)])))
              (pr-str (get-in report [:systems (:rid r)])))
        calls (atom {})
        counting (fn [k f] (fn [& args] (swap! calls update k (fnil inc 0)) (apply f args)))]
    (testing "with the pins removed by hand and GC run: refused by the preflight, before the claim"
      (doseq [[t sid] [[lost-kb (:kb r)] [lost-repo (:repo r)]]]
        (let [before (run/run (:room r) t)
              n (count (run/runs (:room r)))
              e (with-redefs [world/open! (counting :world world/open!)
                              run/start! (counting :claim run/start!)
                              resource/allocate-run! (counting :allocation resource/allocate-run!)]
                  (try (resume! r t (fn [& _] :complete)) nil
                       (catch clojure.lang.ExceptionInfo e (ex-data e))))]
          (is (= ::checkpoint/checkpoint-unavailable (:type e)))
          (is (= sid (:sid e)) "the store whose pin is gone")
          (is (= before (run/run (:room r) t)) "the Run unchanged: no claim")
          (is (= n (count (run/runs (:room r)))) "no successor row")
          (is (empty? @calls) "no world, no claim, no allocation"))))
    (testing "with its pins: resumes after the old world's discard and the collection"
      (let [seen (atom nil)
            [_ result] (resume! r ok (fn [_ _ c opts] (reset! seen (observed r (work-world opts))) (say c "done") :complete))]
        (is (= :completed (:run/status result)) (pr-str (select-keys result [:run/status :run/error])))
        (is (= 0 (:kb @seen)))
        (is (every? (:files @seen) ["committed.txt" "uncommitted.txt"]) (pr-str @seen))))))

(deftest a-system-unregistered-since-the-checkpoint-is-refused
  (let [r (room! "resume-systems")
        cfg {:store {:backend :file :path (str *base* "/extra-" (random-uuid)) :id (random-uuid)}
             :keep-history? true :schema-flexibility :write}
        _ (dh/create-database cfg)
        conn (dh/connect cfg)
        sid "resume-extra-system"
        rw (:ctx (:room r))
        _ (systems/register! rw (dh-adapter/create conn {:system-name sid}) :data {:id sid})]
    (try
      (let [t (stopped-run! r :discard (fn [_]))
            _ (is (contains? (:checkpoint/bases (checkpoint/run-record (run/run (:room r) t))) sid))
            _ (systems/unregister! rw sid)
            before (run/run (:room r) t)
            n (count (run/runs (:room r)))]
        (let [calls (atom {})
              counting (fn [k f] (fn [& args] (swap! calls update k (fnil inc 0)) (apply f args)))]
          (with-redefs [world/open! (counting :world world/open!)
                        run/start! (counting :claim run/start!)
                        resource/allocate-run! (counting :allocation resource/allocate-run!)]
            (is (= ::checkpoint/checkpoint-systems-changed (error-type #(resume! r t (fn [& _] :complete))))))
          (is (empty? @calls) "no world, no claim, no allocation"))
        (is (= before (run/run (:room r) t)))
        (is (= n (count (run/runs (:room r))))))
      (finally
        (systems/unregister! rw sid)
        (dh/release conn)
        (dh/delete-database cfg)))))

(deftest a-base-lost-after-the-preflight-fails-the-successor-which-holds-the-checkpoint
  (let [r (room! "resume-lost-base")
        t (stopped-run! r :discard #(write-kb! r % "k" 0))
        preflight! checkpoint/preflight!
        [s result] (with-redefs [checkpoint/preflight!
                                 (fn [& args]
                                   (apply preflight! args)
                                   ;; between the preflight and the first use: a
                                   ;; hand deletion and a collection
                                   (unpin! r t (:kb r))
                                   (with-zero-grace #(rooms/gc-stores!)))]
                     (resume! r t (fn [_ _ c opts]
                                    (kb-value r (work-world opts) "k")
                                    (say c "done") :complete)))]
    (is (= :failed (:run/status result)) "the successor fails at its first use of the base")
    (is (= s (:run/resumed-by (run/run (:room r) t))))
    (is (= t (:checkpoint/run (checkpoint/run-record (run/run (:room r) s))))
        "the successor holds the checkpoint")))

(deftest a-resumed-world-merges-back-three-way-unless-its-merge-base-is-lost
  (let [r (room! "resume-merge")
        pw (:ctx (:room r))]
    (write-kb! r pw "gone" 7)
    (write-kb! r pw "gone-2" 7)
    (testing "a datom retracted before the gap is absent in the parent afterwards"
      (let [t (stopped-run! r :automatic (fn [w]
                                           (dh/transact (kb-conn r w) [[:db/retractEntity [:ck/key "gone"]]])
                                           (write-kb! r w "t-added" 1)))
            [_ result] (resume! r t (fn [_ _ c opts] (write-kb! r (work-world opts) "s-added" 2)
                                      (say c "done") :complete))]
        (is (= [:completed :merged] [(:run/status result) (:run/settlement-status result)])
            (pr-str (select-keys result [:run/status :run/error :run/settlement-status :run/settlement-reason])))
        (is (= [nil 1 2] (mapv #(kb-value r pw %) ["gone" "t-added" "s-added"])))))
    (testing "with the merge base unresolvable (standing in for a history cut): kept for review"
      (let [t (stopped-run! r :automatic (fn [w]
                                           (dh/transact (kb-conn r w) [[:db/retractEntity [:ck/key "gone-2"]]])
                                           (write-kb! r w "t2-added" 1)))
            [_ result] (with-redefs [systems/merge-base (constantly nil)]
                         (resume! r t (fn [_ _ c opts] (write-kb! r (work-world opts) "s2-added" 2)
                                        (say c "done") :complete)))]
        (is (= :completed (:run/status result)))
        (is (= [:review ::systems/merge-base-lost]
               [(:run/settlement-status result) (:run/settlement-reason result)]))
        (is (= [7 nil nil] (mapv #(kb-value r pw %) ["gone-2" "t2-added" "s2-added"]))
            "nothing reached the parent")))))

(deftest every-ctx-merge-refuses-a-lost-merge-base
  ;; client and sandbox merges call `merge-room` with no options; the
  ;; reconciler forces past conflicts: the check is the layer precheck's,
  ;; for all of them
  (let [r (room! "resume-every-merge")
        parent (:room r)
        pw (:ctx parent)
        fork! #(binding [spindel/*world* pw] (discourse/fork-room parent {:isolation :ctx}))]
    ;; the schema in the parent: a store's merge carries datoms, not schema
    (write-kb! r pw "parent" 0)
    (doseq [[label opts] [["a merge without options" {}] ["a forced merge" {:force? true}]]]
      (testing label
        (let [fork (fork!)]
          (write-kb! r (:ctx fork) label 1)
          (is (= ::systems/merge-base-lost
                 (with-redefs [systems/merge-base (constantly nil)]
                   (error-type #(discourse/merge-room parent fork opts)))))
          (is (nil? (kb-value r pw label)) "nothing reached the parent")
          (is (= :open (discourse/fork-status fork)) "the fork stays open")
          (discourse/merge-room parent fork opts)
          (is (= 1 (kb-value r pw label)) "with its merge base, it merges"))))))
