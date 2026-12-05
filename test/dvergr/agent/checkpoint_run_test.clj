(ns dvergr.agent.checkpoint-run-test
  "Run checkpoints at turn gaps with pinned bases (port step 7, C2), in
   daemon Rooms with production stores: a KB (Datahike), the messages store
   and a Geschichte workspace. Model steps are stubbed; each test drives one
   Run and checks the record and its pins at the next step."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [datahike.api :as dh]
            [datahike.versioning :as dv]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.agent.world :as world]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.chat.context :as chat-context]
            [dvergr.model.providers :as providers]
            [dvergr.ops :as ops]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.principal :as principal]
            [dvergr.substrate.geschichte :as gs]
            [dvergr.substrate.git :as sgit]
            [dvergr.substrate.paths :as paths]
            [dvergr.substrate.systems :as systems]
            [dvergr.system.db :as sdb]
            [dvergr.system.forks :as forks]
            [dvergr.system.rooms :as rooms]
            [geschichte.bytes :as bytes]
            [geschichte.query :as gquery]
            [geschichte.repo :as repo]
            [geschichte.workspace :as gworkspace]
            [org.replikativ.spindel.core :as spindel]
            [org.replikativ.spindel.yggdrasil :as ygg]
            [yggdrasil.adapters.datahike :as dh-adapter]
            [yggdrasil.adapters.git :as git-adapter]
            [yggdrasil.protocols :as yp]
            [dvergr.agent.wait-support :refer [await!]]))

(def ^:dynamic *daemon* nil)
(def ^:dynamic *base* nil)

(defn- git! [dir & args]
  (let [r (apply shell/sh "git" "-C" dir "-c" "user.email=t@t" "-c" "user.name=checkpoint-test" args)]
    (when-not (zero? (:exit r)) (throw (ex-info (str "git " (str/join " " args) ": " (:err r)) r)))
    (str/trim (:out r))))

(defn- seed-repo!
  "A tiny Git repository a Room's workspace is imported from."
  [dir]
  (.mkdirs (io/file dir))
  (git! dir "init" "-q" "-b" "main")
  (spit (io/file dir "README.md") "# checkpoint test\n")
  (git! dir "add" ".")
  (git! dir "commit" "-qm" "seed")
  dir)

(use-fixtures :once
  (fn [f]
    (let [prev-home (paths/home)
          base (str (System/getProperty "java.io.tmpdir") "/dvergr-checkpoint-run-" (random-uuid))
          seed (seed-repo! (str base "/seed"))]
      (try
        (paths/set-home! (str base "/home"))
        (sdb/reset-conn!)
        (with-redefs [gs/sandbox-repo (constantly seed)
                      providers/ensure-initialized! (constantly nil)]
          (let [dmn (daemon/start! {:agents {}})]
            (try
              (binding [*daemon* dmn *base* base] (f))
              (finally
                (is (= :stopped (daemon/stop! dmn))
                    "the checkpoint fixture releases its daemon")))))
        (finally
          (sdb/reset-conn!)
          (paths/set-home! prev-home))))))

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
  (-> (roster/make-roster {:id :checkpoint-run-team})
      (roster/make-agent {:id :worker :tools #{} :model-policy {:provider :test :model "checkpoint-test"}
                          :program {:kind :llm :max-model-steps 8 :auto-compact? false}})))

(def ^:private kb-schema
  [{:db/ident :ck/key :db/valueType :db.type/string :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident :ck/value :db/valueType :db.type/long :db/cardinality :db.cardinality/one}])

(defn- say [chat-ctx content]
  (chat-context/add-message! chat-ctx {:role :assistant :content content}))

(defn- work-world [opts] (get-in opts [:tool-ctx :execution-ctx]))

(defn- held [{:keys [room]} run-id] (checkpoint/run-record (run/run room run-id)))

(defn- durable [{:keys [slug]} sid] (first (forks/room-system slug sid)))

(defn- pinned?
  "Whether the pin of `record`'s base of `sid` exists on the durable store."
  [r record sid]
  (let [pin (checkpoint/pin-name record)
        base (get-in record [:checkpoint/bases sid])
        h (durable r sid)]
    (case (yp/system-type h)
      :datahike (contains? (set (yp/branches h)) (keyword pin))
      :geschichte (and (contains? base :checkpoint)
                       (contains? (set (gworkspace/list (gs/gy-connection h))) (gworkspace/branch-key pin)))
      :git (zero? (:exit (shell/sh "git" "-C" (:repo-path h) "rev-parse" "--verify" "--quiet"
                                   (checkpoint/git-pin-ref pin)))))))

(defn- pins-of
  "{sid pinned?} over `record`'s pinnable bases."
  [r record]
  (into {} (keep (fn [[sid base]]
                   (let [h (durable r sid)]
                     (when-not (and (= :geschichte (yp/system-type h)) (contains? base :snapshot))
                       [sid (pinned? r record sid)]))))
        (:checkpoint/bases record)))

(defn- run-steps!
  "Hire the worker in `r`'s Room whose model steps are `steps`; await its end."
  [{:keys [room]} steps & [{:keys [settlement] :or {settlement :discard}}]]
  (with-redefs [chat-agent/run-agent-turn! (fn [chat-ctx opts] ((nth steps (:turn-number opts)) chat-ctx opts))]
    (let [handle (binding [spindel/*world* (:ctx room)]
                   (program/hire! room team :worker {:task "checkpoint" :settlement settlement}))]
      [(program/run-id handle) (binding [spindel/*world* (:ctx room)] (deref handle 120000 ::timeout))])))

(defn- write-kb! [r w value]
  (let [conn (:conn (systems/system w (:kb r)))]
    (dh/transact conn kb-schema)
    (dh/transact conn [{:ck/key "k" :ck/value value}])
    (dh/commit-id @conn)))

(defn- workspace [r w] (gs/gy-connection (systems/system w (:repo r))))

(deftest each-gap-records-exact-bases-and-pins-them-and-supersedes-the-previous-pins
  (let [r (room! "ckpt-bases")
        s0 (atom nil) at-1 (atom nil) at-2 (atom nil)
        [id result]
        (run-steps!
         r [(fn [c opts]
              (let [w (work-world opts)
                    kb0 (write-kb! r w 0)
                    conn (workspace r w)]
                (repo/write! conn "committed.txt" (bytes/utf8 "committed\n"))
                (repo/stage-all! conn)
                (repo/commit! conn {:message "step 0" :author "checkpoint-test"})
                (repo/write! conn "uncommitted.txt" (bytes/utf8 "uncommitted\n"))
                (reset! s0 {:kb kb0 :origin (checkpoint/geschichte-origin (systems/system w (:repo r)))})
                (say c "step 0")
                :continue))
            (fn [c opts]
              (let [record (held r (:run-id opts))
                    named (fn [k] (str/includes? (name k) (str (:checkpoint/id record))))]
                (reset! at-1 {:record record :pins (pins-of r record)
                              :counts (into {} (map (fn [[sid _]]
                                                      (let [h (durable r sid)]
                                                        [sid (count (filter named (if (= :geschichte (yp/system-type h))
                                                                                    (gworkspace/list (gs/gy-connection h))
                                                                                    (yp/branches h))))])))
                                            (pins-of r record))})
                (write-kb! r (work-world opts) 1)
                (say c "step 1")
                :continue))
            (fn [c opts]
              (let [record (held r (:run-id opts))]
                (reset! at-2 {:record record :pins (pins-of r record)
                              :superseded (pins-of r (:record @at-1))})
                (say c "done")
                :complete))])]
    (is (= :completed (:run/status result)) (pr-str (select-keys result [:run/status :run/error])))
    (let [{rec0 :record pins0 :pins} @at-1
          {rec1 :record pins1 :pins superseded :superseded} @at-2]
      (testing "after step 0: the bases name the step-0 commits"
        (is (= 0 (:checkpoint/step rec0)))
        (is (= id (:checkpoint/run rec0)))
        (is (= {:snapshot (str (:kb @s0))} (get-in rec0 [:checkpoint/bases (:kb r)])))
        (is (= {:checkpoint (:origin @s0)} (get-in rec0 [:checkpoint/bases (:repo r)])))
        (testing "and an origin that includes the uncommitted file"
          (let [db (gworkspace/resolve-checkpoint (gs/gy-connection (durable r (:repo r))) (:origin @s0))]
            (is (contains? (gquery/worktree db) "uncommitted.txt"))
            (is (contains? (gquery/worktree db) "committed.txt")))))
      (testing "one pin per base"
        (is (contains? pins0 (:kb r)))
        (is (contains? pins0 (:repo r)))
        (is (every? true? (vals pins0)) (pr-str pins0))
        (is (every? #{1} (vals (:counts @at-1))) (pr-str (:counts @at-1))))
      (testing "after step 1: its own pins, and the step-0 pins are gone"
        (is (= 1 (:checkpoint/step rec1)))
        (is (every? true? (vals pins1)) (pr-str pins1))
        (is (every? false? (vals superseded)) (pr-str superseded))))
    (is (nil? (held r id)) "a completed Run holds no checkpoint")))

(deftest a-native-git-repository-keeps-its-own-nested-fork-basis
  (let [r (room! "ckpt-nested-git")
        dir (seed-repo! (str *base* "/nested-git-system"))
        sid "ckpt-nested-git-system"
        sys (sgit/create-git-system :repo-path dir :worktrees-dir (str *base* "/nested-git-worktrees")
                                    :system-name sid)
        rw (:ctx (:room r))]
    (systems/register! rw sys :repo {:id sid})
    (try
      (let [parent (systems/fork! rw {})]
        (try
          (let [pw (:world parent)
                ph (systems/system pw sid)
                worktree (#'git-adapter/current-wt (:repo-path ph) (:worktrees-dir ph) (:current-branch ph))]
            (spit (io/file worktree "parent.txt") "parent changes")
            (git! worktree "add" ".")
            (git! worktree "commit" "-qm" "parent edit")
            (let [child (systems/fork! pw {})]
              (try
                (is (= (git! worktree "rev-parse" "HEAD")
                       (yp/snapshot-id (systems/system (:world child) sid))))
                (finally (ygg/discard! child {})))))
          (finally (ygg/discard! parent {}))))
      (finally (systems/unregister! rw sid)))))

(deftest a-dirty-git-worktree-is-not-checkpointed
  (let [r (room! "ckpt-git")
        dir (seed-repo! (str *base* "/git-system"))
        sid "ckpt-git-system"
        sys (sgit/create-git-system :repo-path dir :worktrees-dir (str *base* "/git-worktrees") :system-name sid)
        rw (:ctx (:room r))
        _ (systems/register! rw sys :repo {:id sid})
        at-2 (atom nil)]
    (try
      (let [[_ result]
            (run-steps!
             r [(fn [c _] (say c "step 0") :continue)
                (fn [c opts]
                  ;; A native Git store registered as :repo still uses its own adapter.
                  (let [h (systems/system (work-world opts) sid)
                        wt (#'git-adapter/current-wt (:repo-path h) (:worktrees-dir h) (:current-branch h))]
                    (spit (io/file wt "dirty.txt") "dirty\n"))
                  (say c "step 1")
                  :continue)
                (fn [c opts]
                  (let [record (held r (:run-id opts))]
                    (reset! at-2 {:record record :pins (pins-of r record)}))
                  (say c "done")
                  :complete)])
            {:keys [record pins]} @at-2]
        (is (= :completed (:run/status result)) (pr-str (select-keys result [:run/status :run/error])))
        (is (= 0 (:checkpoint/step record)) "no checkpoint at the dirty gap: the previous one stays")
        (is (= {:snapshot (git! dir "rev-parse" "HEAD")} (get-in record [:checkpoint/bases sid]))
            "the clean gap recorded the Git head")
        (is (true? (get pins sid)) "and pinned it as a ref")
        (is (every? true? (vals pins)) (pr-str pins)))
      (finally (systems/unregister! rw sid)))))

(deftest a-store-without-its-commit-graph-is-not-checkpointed
  (let [r (room! "ckpt-nocg")
        cfg {:store {:backend :file :path (str *base* "/nocg") :id (random-uuid)}
             :keep-history? true :commit-graph? false :schema-flexibility :write}
        _ (dh/create-database cfg)
        conn (dh/connect cfg)
        sid "ckpt-nocg-system"
        rw (:ctx (:room r))
        _ (systems/register! rw (dh-adapter/create conn {:system-name sid}) :data {:id sid})
        pins (atom 0)
        pin! checkpoint/pin!
        at-1 (atom ::unset)]
    (try
      (with-redefs [checkpoint/pin! (fn [& args] (swap! pins inc) (apply pin! args))]
        (let [[_ result]
              (run-steps!
               r [(fn [c opts]
                    (let [h (systems/system (work-world opts) sid)]
                      (dh/transact (:conn h) kb-schema)
                      (dh/transact (:conn h) [{:ck/key "k" :ck/value 0}]))
                    (say c "step 0")
                    :continue)
                  (fn [c opts] (reset! at-1 (held r (:run-id opts))) (say c "done") :complete)])]
          (is (= :completed (:run/status result)))
          (is (nil? @at-1) "no checkpoint at that gap")
          (is (zero? @pins) "detected before any pin")))
      (finally
        (systems/unregister! rw sid)
        (dh/release conn)
        (dh/delete-database cfg)))))

(deftest a-gap-while-a-child-run-is-out-is-not-checkpointed
  (let [r (room! "ckpt-child")
        room (:room r)
        parent (atom nil)
        child-gate (promise)
        child (atom nil)
        at-1 (atom ::unset)
        at-2 (atom nil)
        returned? (atom nil)
        steps [(fn [c opts]
                 (reset! child (binding [spindel/*world* (:ctx room)]
                                 (program/hire-in! room (get-in opts [:tool-ctx :room]) team :worker
                                                   {:task "child" :parent-run (:run-id opts) :settlement :discard})))
                 (say c "hired")
                 :continue)
               (fn [c opts]
                 (reset! at-1 (held r (:run-id opts)))
                 (deliver child-gate true)
                 ;; the child's end is published under the lifecycle lock that
                 ;; also records its return to the family
                 (binding [spindel/*world* (:ctx room)] (await! @child 60000 "the child Run's end"))
                 (reset! returned? (run/family-quiescent? (:run-id opts)))
                 (say c "child returned")
                 :continue)
               (fn [c opts]
                 (reset! at-2 (held r (:run-id opts)))
                 (say c "done")
                 :complete)]]
    (with-redefs [chat-agent/run-agent-turn!
                  (fn [chat-ctx opts]
                    (compare-and-set! parent nil (:run-id opts))
                    (if (= @parent (:run-id opts))
                      ((nth steps (:turn-number opts)) chat-ctx opts)
                      (do (await! child-gate 60000 "the parent's release of the child")
                          (say chat-ctx "child done") :complete)))]
      (try
        (let [handle (binding [spindel/*world* (:ctx room)]
                       (program/hire! room team :worker {:task "parent" :settlement :discard}))
              result (binding [spindel/*world* (:ctx room)] (deref handle 120000 ::timeout))]
          (is (= :completed (:run/status result)) (pr-str (select-keys result [:run/status :run/error])))
          (is (true? @returned?) "the child returned")
          (is (nil? @at-1) "no checkpoint while the child was out")
          (is (= 1 (:checkpoint/step @at-2)) "the next gap, with the child returned, is checkpointed")
          (is (= :completed (:run/status (run/run room (program/run-id @child))))))
        (finally (deliver child-gate true))))))

(deftest a-failing-pin-or-record-write-keeps-the-previous-checkpoint-and-its-pins
  (let [r (room! "ckpt-fail")
        phase (atom :ok)
        seen (atom [])
        pin! checkpoint/pin!
        transact dh/transact
        capture! (fn [opts] (let [record (held r (:run-id opts))]
                              (swap! seen conj {:step (:checkpoint/step record) :pins (pins-of r record)})))]
    (with-redefs [checkpoint/pin! (fn [& args]
                                    (if (= :fail-pin @phase) (throw (ex-info "pin refused" {:type ::injected}))
                                        (apply pin! args)))
                  ;; at the submission: a protocol method's callers do not see a
                  ;; redefinition of its var
                  dh/transact (fn [& args]
                                (let [tx (second args)]
                                  (if (and (= :fail-record @phase) (sequential? tx) (sequential? (first tx))
                                           (= :db.fn/call (ffirst tx))
                                           (identical? @#'dvergr.room.store.datahike/record-run-checkpoint-tx
                                                       (second (first tx))))
                                    (throw (ex-info "record refused" {:type ::injected}))
                                    (apply transact args))))]
      (let [[id result]
            (run-steps!
             r [(fn [c opts] (write-kb! r (work-world opts) 0) (say c "step 0") :continue)
                (fn [c opts] (write-kb! r (work-world opts) 1) (reset! phase :fail-pin) (say c "step 1") :continue)
                (fn [c opts] (reset! phase :ok) (capture! opts)
                  (write-kb! r (work-world opts) 2) (reset! phase :fail-record) (say c "step 2") :continue)
                (fn [c opts] (reset! phase :ok) (capture! opts) (say c "done") :complete)])]
        (is (= :completed (:run/status result)) "the Run completes")
        (is (= [0 0] (mapv :step @seen)) "the previous checkpoint stays")
        (is (every? (fn [{:keys [pins]}] (and (seq pins) (every? true? (vals pins)))) @seen)
            (pr-str @seen))
        (is (nil? (held r id)))))))

(deftest pin!-is-idempotent-by-comparing-heads
  (let [r (room! "ckpt-pins")
        room (:room r)
        rw (binding [spindel/*world* (:ctx room)] (world/open! room (random-uuid) :discard))
        ww (:ctx (:work rw))
        kb0 (write-kb! r ww 0)
        conn (workspace r ww)
        _ (repo/write! conn "a.txt" (bytes/utf8 "a\n"))
        o0 (checkpoint/geschichte-origin (systems/system ww (:repo r)))
        hk (durable r (:kb r))
        hr (durable r (:repo r))
        pin #(str checkpoint/pin-prefix "ckpt-pins." (random-uuid) "." %)
        type-of (fn [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
        head (fn [h p] (some-> (dv/branch-as-db (:store @(if (= :geschichte (yp/system-type h))
                                                           (gs/gy-connection h) (:conn h))) p)
                               dh/commit-id))]
    (try
      (testing "a replay at the same commit is confirmed"
        (let [pk (pin "kb") pr (pin "repo")]
          (is (= :created (checkpoint/pin! hk {:snapshot (str kb0)} pk)))
          (is (= :confirmed (checkpoint/pin! hk {:snapshot (str kb0)} pk)))
          (is (= :created (checkpoint/pin! hr {:checkpoint o0} pr)))
          (is (= :confirmed (checkpoint/pin! hr {:checkpoint o0} pr)))
          (testing "another commit under the same name: a conflict, the pin unchanged"
            (let [kb1 (write-kb! r ww 1)
                  _ (repo/write! conn "a.txt" (bytes/utf8 "a1\n"))
                  o1 (checkpoint/geschichte-origin (systems/system ww (:repo r)))]
              (is (= ::checkpoint/pin-conflict (type-of #(checkpoint/pin! hk {:snapshot (str kb1)} pk))))
              (is (= kb0 (head hk (keyword pk))))
              (is (= ::checkpoint/pin-conflict (type-of #(checkpoint/pin! hr {:checkpoint o1} pr))))
              (is (= (:commit o0) (head hr (gworkspace/branch-key pr))))))))
      (testing "a lost acknowledgement, then a retry"
        (let [pk (pin "lost-kb") pr (pin "lost-repo")
              branch! dv/branch!]
          (with-redefs [dv/branch! (fn [& args] (apply branch! args) (throw (ex-info "ack lost" {:type ::ack-lost})))]
            (is (thrown? Exception (checkpoint/pin! hk {:snapshot (str kb0)} pk)))
            (is (thrown? Exception (checkpoint/pin! hr {:checkpoint o0} pr))))
          (is (= kb0 (head hk (keyword pk))) "the branch was written")
          (is (= :confirmed (checkpoint/pin! hk {:snapshot (str kb0)} pk)))
          (is (= :confirmed (checkpoint/pin! hr {:checkpoint o0} pr)))))
      (testing "partial creation over two systems, then a retry"
        (let [pk (pin "partial-kb") pr (pin "partial-repo")]
          (is (= :created (checkpoint/pin! hk {:snapshot (str kb0)} pk)))
          (with-redefs [gworkspace/fork-at-checkpoint! (fn [& _] (throw (ex-info "injected" {:type ::injected})))]
            (is (= ::injected (type-of #(checkpoint/pin! hr {:checkpoint o0} pr)))))
          (is (not (contains? (set (gworkspace/list (gs/gy-connection hr))) (gworkspace/branch-key pr))))
          (is (= [:confirmed :created] [(checkpoint/pin! hk {:snapshot (str kb0)} pk)
                                        (checkpoint/pin! hr {:checkpoint o0} pr)]))))
      (finally (world/settle! rw :failed)))))
