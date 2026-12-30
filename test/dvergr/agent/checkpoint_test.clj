(ns dvergr.agent.checkpoint-test
  "Run checkpoints at turn gaps (port step 7, C2) without a daemon: the Git
   clean rule and Git pins on plain repositories; the record write held at
   the writer while its caller is interrupted or the Run cancelled; which
   stopped Runs hold a checkpoint; a failed or unacknowledged write costs
   resumability, not progress. Rooms here have a Datahike store and no
   yggdrasil systems, so their checkpoints have no bases."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.agent.conversation-capture :as capture]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.chat.context :as chat-context]
            [dvergr.chat.schema :as chat-schema]
            [dvergr.discourse :as d]
            [dvergr.model.providers :as providers]
            [dvergr.room.store :as room-store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.substrate.systems :as systems]
            [dvergr.test-world :as tw]
            [dvergr.system.forks :as forks]
            [dvergr.agent.wait-support :refer [await!]]
            [geschichte.repo :as repo]
            [org.replikativ.spindel.core :as spindel]
            [yggdrasil.adapters.datahike :as datahike]
            [yggdrasil.adapters.datahike.versions :as versions]
            [yggdrasil.adapters.geschichte :as geschichte]
            [yggdrasil.adapters.git :as git-adapter]))

(deftest native-run-pins-share-the-world-store-branch-registry
  (let [config {:store {:backend :memory :id (random-uuid)}
                :schema-flexibility :write :keep-history? true :commit-graph? true}
        registry! versions/with-branch-registry!]
    (dh/create-database config)
    (let [conn (dh/connect config)]
      (try
        (repo/init! conn)
        (let [workspace (geschichte/create conn)]
          (doseq [[system base] [[(datahike/create conn) {:snapshot (str (dh/commit-id @conn))}]
                                 [workspace {:checkpoint (checkpoint/geschichte-origin workspace)}]]]
            (let [pin (str checkpoint/pin-prefix (random-uuid))
                  create! #(checkpoint/pin! system base pin)
                  drop! #(checkpoint/unpin! system base pin)
                  blocked? (atom true)
                  results (atom [])]
              ;; Simulate interruption before entry. Observe the result inside
              ;; the real registry lock, including collision and absence checks.
              (with-redefs [versions/with-branch-registry!
                            (fn [c f]
                              (if-not (identical? conn c)
                                (registry! c f)
                                (do
                                  (when @blocked? (throw (InterruptedException.)))
                                  (registry! c #(let [result (f)]
                                                  (swap! results conj result)
                                                  result)))))]
                (is (thrown? InterruptedException (create!)))
                (reset! blocked? false)
                (is (= :created (create!)))
                (reset! blocked? true)
                (is (thrown? InterruptedException (drop!)))
                (reset! blocked? false)
                (is (= :confirmed (create!)))
                (is (true? (drop!)))
                (is (false? (drop!)))
                (is (= [:created :confirmed true false] @results))))))
        (finally (dh/release conn) (dh/delete-database config))))))

;; ---------------------------------------------------------------------------
;; Git

(defn- tmp-dir [prefix]
  (str (.toAbsolutePath
        (java.nio.file.Files/createTempDirectory
         prefix (make-array java.nio.file.attribute.FileAttribute 0)))))

(defn- git [dir & args]
  (let [r (apply shell/sh "git" "-C" dir "-c" "user.email=t@t" "-c" "user.name=checkpoint-test"
                 "-c" "protocol.file.allow=always" args)]
    (assoc r :out (str/trimr (:out r)))))

(defn- git! [dir & args]
  (let [r (apply git dir args)]
    (when-not (zero? (:exit r)) (throw (ex-info (str "git " (str/join " " args) ": " (:err r)) r)))
    (:out r)))

(defn- write! [dir path s] (let [f (io/file dir path)] (io/make-parents f) (spit f s)))

(defn- fresh-repo [root name]
  (let [dir (str root "/" name)]
    (.mkdirs (io/file dir))
    (git! dir "init" "-q" "-b" "main")
    (write! dir "a.txt" "a\n")
    (git! dir "add" ".")
    (git! dir "commit" "-qm" "c0")
    dir))

(deftest the-git-clean-rule
  (let [root (tmp-dir "checkpoint-git-clean-")
        dir (fresh-repo root "clean")
        sub-src (fresh-repo root "sub-src")
        clean? #(checkpoint/git-clean? dir)]
    (write! dir ".gitignore" "ignored.log\n")
    (git! dir "add" ".gitignore")
    (git! dir "commit" "-qm" "ignore")
    (is (clean?) "a clean checkout")
    (write! dir "a.txt" "changed\n")
    (is (not (clean?)) "unstaged")
    (git! dir "add" "a.txt")
    (is (not (clean?)) "staged")
    (git! dir "checkout" "-q" "HEAD" "--" "a.txt")
    (is (clean?))
    (write! dir "new/deep/untracked.txt" "u\n")
    (is (not (clean?)) "untracked")
    (shell/sh "rm" "-rf" (str dir "/new"))
    (write! dir "ignored.log" "i\n")
    (is (clean?) "an ignored file is outside the contract")
    (write! dir "a.txt" "hidden change\n")
    (git! dir "update-index" "--assume-unchanged" "a.txt")
    (is (not (clean?)) "a change hidden by assume-unchanged")
    (git! dir "update-index" "--no-assume-unchanged" "a.txt")
    (git! dir "update-index" "--skip-worktree" "a.txt")
    (is (not (clean?)) "a change hidden by skip-worktree")
    (git! dir "update-index" "--no-skip-worktree" "a.txt")
    (git! dir "checkout" "-q" "HEAD" "--" "a.txt")
    (is (clean?))
    (git! dir "submodule" "add" "-q" sub-src "sub")
    (git! dir "commit" "-qm" "add sub")
    (is (clean?) "a submodule at its gitlink")
    (let [sub (str dir "/sub")]
      (write! sub "b.txt" "b\n")
      (git! sub "add" ".")
      (git! sub "commit" "-qm" "moved")
      (is (not (clean?)) "a submodule off its gitlink")
      (git! dir "config" "-f" ".gitmodules" "submodule.sub.ignore" "all")
      (git! dir "add" ".gitmodules")
      (git! dir "commit" "-qm" "ignore all")
      (is (= "" (git! dir "status" "--porcelain=v1" "--untracked-files=all"))
          "plain porcelain hides the moved submodule under ignore=all")
      (is (not (clean?)) "the rule does not")
      (git! dir "config" "-f" ".gitmodules" "--unset" "submodule.sub.ignore")
      (git! dir "add" ".gitmodules")
      (git! dir "commit" "-qm" "unignore")
      (git! sub "checkout" "-q" "HEAD~1")
      (is (clean?) "back at its gitlink")
      (write! sub "dirty.txt" "d\n")
      (is (not (clean?)) "untracked content inside a submodule")
      (shell/sh "rm" "-f" (str sub "/dirty.txt"))
      (is (clean?))
      (git! dir "submodule" "deinit" "-q" "-f" "sub")
      (is (= "" (git! dir "status" "--porcelain=v1" "--untracked-files=all"))
          "porcelain calls an uninitialized submodule clean")
      (is (not (clean?)) "the rule does not"))))

(deftest a-git-pin-is-a-create-only-ref-confirmed-by-its-head
  (let [root (tmp-dir "checkpoint-git-pin-")
        dir (fresh-repo root "repo")
        h (git-adapter/create dir {:system-name "checkpoint-git-pin"})
        c0 (git! dir "rev-parse" "HEAD")
        _ (do (write! dir "b.txt" "b\n") (git! dir "add" ".") (git! dir "commit" "-qm" "c1"))
        c1 (git! dir "rev-parse" "HEAD")
        pin (str checkpoint/pin-prefix "room." (random-uuid) "." (random-uuid))
        ref (checkpoint/git-pin-ref pin)]
    (is (= :created (checkpoint/pin! h {:snapshot c0} pin)))
    (is (= c0 (git! dir "rev-parse" ref)))
    (is (= :confirmed (checkpoint/pin! h {:snapshot c0} pin)) "a replay at the same commit")
    (is (= ::checkpoint/pin-conflict
           (try (checkpoint/pin! h {:snapshot c1} pin) nil
                (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
        "another commit under the same name")
    (is (= c0 (git! dir "rev-parse" ref)) "the pin is unchanged")
    (testing "the pin keeps its commit through reflog expiry and gc --prune=now"
      (git! dir "reset" "-q" "--hard" c0)
      (git! dir "reset" "-q" "--hard" c1)
      (git! dir "checkout" "-q" "-b" "gone")
      (write! dir "gone.txt" "gone\n") (git! dir "add" ".") (git! dir "commit" "-qm" "gone")
      (let [pinned (git! dir "rev-parse" "HEAD")
            unpinned (do (write! dir "x.txt" "x\n") (git! dir "add" ".") (git! dir "commit" "-qm" "x")
                         (git! dir "rev-parse" "HEAD"))
            pin2 (str checkpoint/pin-prefix "room." (random-uuid) "." (random-uuid))]
        (checkpoint/pin! h {:snapshot pinned} pin2)
        (git! dir "checkout" "-q" "main")
        (git! dir "branch" "-D" "gone")
        (git! dir "reflog" "expire" "--expire=now" "--all")
        (git! dir "gc" "-q" "--prune=now")
        (is (zero? (:exit (git dir "cat-file" "-e" (str pinned "^{commit}")))))
        (is (not (zero? (:exit (git dir "cat-file" "-e" (str unpinned "^{commit}"))))) "GC was effective")))
    (is (true? (checkpoint/unpin! h {:snapshot c0} pin)))
    (is (not (zero? (:exit (git dir "rev-parse" "--verify" "--quiet" ref)))))))

;; ---------------------------------------------------------------------------
;; Rooms with a Datahike store

(defn- datahike-room [id]
  (let [cfg {:store {:backend :memory :id (random-uuid)} :keep-history? false :schema-flexibility :write}]
    (dh/create-database cfg)
    (let [conn (dh/connect cfg)]
      (chat-schema/ensure-full-schema! conn)
      [(d/make-room {:id id :ctx (rctx/world) :store (datahike-store/make conn)}) conn])))

(deftest embedded-pins-are-explicit-and-scoped-to-the-control-room
  (let [[room conn] (datahike-room :embedded)
        local (update room :store checkpoint/embedded-store)
        dir (fresh-repo (tmp-dir "embedded-pin-") "repo")
        h (git-adapter/create dir {:system-name "repo"})
        base {:snapshot (git! dir "rev-parse" "HEAD")}
        pin #(checkpoint/pin-name {:checkpoint/control-room % :checkpoint/run (random-uuid)
                                   :checkpoint/id (random-uuid)})
        mine (pin :embedded)
        other (pin :other)]
    (try
      (with-redefs [forks/room-system (fn [& _] (throw (AssertionError. "daemon lookup")))]
        (systems/register! (:ctx room) h :repo {:id "repo" :meta {::checkpoint/durable? true}})
        (is (nil? (checkpoint/preflight! local local {:checkpoint/bases {"repo" base}})))
        (is (= ::checkpoint/no-durable-store
               (try (checkpoint/pin-bases! {:stores {}} {:checkpoint/control-room :embedded
                                                         :checkpoint/bases {"repo" base}})
                    (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
        (doseq [p [mine other]] (checkpoint/pin! h base p))
        (is (= [{:sid "repo" :pin mine}] (:deleted (checkpoint/sweep-embedded! local))))
        (is (= (:snapshot base) (git! dir "rev-parse" (checkpoint/git-pin-ref other))))
        (is (zero? (:listed (checkpoint/sweep-embedded! local)))))
      (finally (d/close-room! room) (dh/release conn)))))

(deftest revoked-borrowed-provider-keeps-its-checkpoint-until-reauthorized
  (let [dir (fresh-repo (tmp-dir "embedded-borrowed-") "repo")
        h (git-adapter/create dir {:system-name "repo"})
        sid "repo"
        id :borrowed-pin
        system-id (random-uuid)
        active? (atom true)
        read! (atom 0)
        mount (systems/mount h :git {:native h :system-id system-id :meta {::checkpoint/durable? true}
                                     :owned? false :proposal-only? true :release! (constantly nil)})
        base {:snapshot (git! dir "rev-parse" "HEAD")}
        record {:checkpoint/control-room id :checkpoint/run (random-uuid)
                :checkpoint/id (random-uuid) :checkpoint/bases {sid base}}
        pin (checkpoint/pin-name record)]
    (tw/with-room!
      {:id id :registrations {sid mount}
       :world-spec {:authorize (fn [_ _ name uuid _]
                                 (when (and @active? (= name sid) (= uuid system-id))
                                   {:revision uuid}))}}
      (fn [room]
        (let [owner (update room :store checkpoint/embedded-store)
              durable (#'checkpoint/durable-room owner)
              list-pins @#'checkpoint/listed-pins]
          (is (= {sid :created} (checkpoint/pin-bases! durable record)))
          (reset! active? false)
          (with-redefs-fn {#'checkpoint/listed-pins (fn [lease] (swap! read! inc) (list-pins lease))}
            (fn []
              (is (zero? (:listed (checkpoint/sweep-embedded! owner))))
              (is (zero? @read!) "detached providers must not be queried")))
          (is (thrown? clojure.lang.ExceptionInfo (checkpoint/pin-bases! durable record)))
          (is (= {sid false} (checkpoint/unpin-bases! durable record)))
          (is (= (:snapshot base) (git! dir "rev-parse" (checkpoint/git-pin-ref pin))))
          (reset! active? true)
          (is (= [{:sid sid :pin pin}] (:deleted (checkpoint/sweep-embedded! owner))))
          (is (zero? (:listed (checkpoint/sweep-embedded! owner)))))))))

(def ^:private team
  (roster/make-agent
   (roster/make-roster {:id :checkpoint-team})
   {:id :worker :tools #{} :model-policy {:provider :test :model "checkpoint-test"}
    :program {:kind :llm :max-model-steps 8 :auto-compact? false}}))

(defn- say [chat-ctx content]
  (chat-context/add-message! chat-ctx {:role :assistant :content content}))

(defn- held [room run-id]
  (checkpoint/run-record (run/run room run-id)))

(defn- run-steps!
  "Hire `team`'s worker in `room` whose model steps are `steps` (a vector of
   `(fn [chat-ctx opts] outcome)`), and await its end: `[run-id result]`."
  [room steps & [{:keys [settlement] :or {settlement :discard}}]]
  (with-redefs [providers/ensure-initialized! (constantly nil)
                chat-agent/run-agent-turn! (fn [chat-ctx opts] ((nth steps (:turn-number opts)) chat-ctx opts))]
    (let [handle (spindel/with-world (:ctx room)
                   (program/hire! room team :worker {:task "checkpoint" :settlement settlement}))]
      [(program/run-id handle) (spindel/with-world (:ctx room) (deref handle 60000 ::timeout))])))

(defn- record-tx? [args]
  (let [tx (second args)]
    (and (sequential? tx) (sequential? (first tx)) (= :db.fn/call (ffirst tx))
         (identical? datahike-store/record-run-checkpoint-tx (second (first tx))))))

(defn- terminal-tx?
  "Whether `d/transact`'s `args` are a Run row's write to a terminal status."
  [args]
  (let [tx (second args)
        [op _ _ r] (when (and (sequential? tx) (sequential? (first tx))) (first tx))]
    (and (= :db.fn/call op) (map? r) (contains? room-store/terminal-run-statuses (:run/status r)))))

(deftest stopped-runs-hold-a-checkpoint-only-when-failed-or-cancelled
  (let [[room conn] (datahike-room :checkpoint-stopped)]
    (try
      (testing "completed: released at its terminal write"
        (let [seen (atom nil)
              [id result] (run-steps! room [(fn [c _] (say c "step 0") :continue)
                                            (fn [c opts] (reset! seen (held room (:run-id opts))) (say c "done") :complete)])]
          (is (= :completed (:run/status result)))
          (is (= 0 (:checkpoint/step @seen)) "the gap after step 0 was checkpointed")
          (is (= id (:checkpoint/run @seen)))
          (is (nil? (:run/checkpoint (run/run room id))))
          (is (nil? (:run/conversation-ref (run/run room id))))))
      (testing "waiting: released at its stopping write"
        (let [checks (atom 0)
              seen (atom nil)]
          (with-redefs [chat-context/budget-exceeded? (fn [_] (> (swap! checks inc) 1))]
            (let [[id result] (run-steps! room [(fn [c _] (say c "step 0") :continue)
                                                (fn [c opts] (reset! seen (held room (:run-id opts)))
                                                  (say c "step 1") :continue)])]
              (is (= :waiting (:run/status result)))
              (is (= 0 (:checkpoint/step @seen)))
              (is (nil? (:run/checkpoint (run/run room id))))))))
      (testing "failed: holds its latest"
        (let [[id result] (run-steps! room [(fn [c _] (say c "step 0") :continue)
                                            (fn [c _] (say c "step 1") :continue)
                                            (fn [_ _] (throw (ex-info "the model failed" {})))])
              record (held room id)]
          (is (= :failed (:run/status result)))
          (is (= 1 (:checkpoint/step record)))
          (is (= {} (:checkpoint/bases record)))
          (is (= [:system :user :assistant :assistant]
                 (mapv :message/role (:messages (room-store/-load-run-checkpoint (:store room) (:id room) id)))))
          (is (= :worker (get-in record [:checkpoint/agent :agent/id])))
          (is (= "checkpoint" (:checkpoint/task record)))))
      (finally (d/close-room! room) (dh/release conn)))))

(deftest a-failed-or-unacknowledged-record-write-costs-resumability-not-progress
  (let [[room conn] (datahike-room :checkpoint-write-failures)]
    (try
      (testing "a refused write: the Run goes on, the previous checkpoint stays"
        ;; injected at the submission: a protocol method's callers do not see
        ;; a redefinition of its var
        (let [transact dh/transact
              fail? (atom false)
              seen (atom [])]
          (with-redefs [dh/transact
                        (fn [& args]
                          (if (and @fail? (record-tx? args))
                            (throw (ex-info "the writer refused" {:type ::injected}))
                            (apply transact args)))]
            (let [[id result] (run-steps! room [(fn [c _] (say c "step 0") :continue)
                                                (fn [c _] (reset! fail? true) (say c "step 1") :continue)
                                                (fn [c opts] (swap! seen conj (held room (:run-id opts)))
                                                  (reset! fail? false) (say c "done") :complete)])]
              (is (= :completed (:run/status result)))
              (is (= [0] (mapv :checkpoint/step @seen)) "the gap after step 1 kept step 0's")
              (is (nil? (held room id)))))))
      (testing "an unacknowledged write that committed: the next gap's compare-and-set reads the row"
        (let [transact dh/transact
              lose? (atom true)
              seen (atom [])]
          (with-redefs [dh/transact (fn [& args]
                                      (let [report (apply transact args)]
                                        (if (and (record-tx? args) @lose?)
                                          (do (reset! lose? false) (throw (ex-info "lost ACK" {})))
                                          report)))]
            (let [[id result] (run-steps! room [(fn [c _] (say c "step 0") :continue)
                                                (fn [c opts] (swap! seen conj (held room (:run-id opts)))
                                                  (say c "step 1") :continue)
                                                (fn [_ _] (throw (ex-info "the model failed" {})))])]
              (is (= :failed (:run/status result)))
              (is (= [0] (mapv :checkpoint/step @seen)) "the unacknowledged write had committed")
              (is (= 1 (:checkpoint/step (held room id))) "and the next gap wrote over it")))))
      (finally (d/close-room! room) (dh/release conn)))))

;; ---------------------------------------------------------------------------
;; The record transaction held before the writer

(def ^:private ^:dynamic *held* nil)

(defn- running-row! [room conn]
  (let [now (java.util.Date.)
        r {:run/id (random-uuid) :run/kind :agent-task :run/room (:id room) :run/actor :worker
           :run/trigger (random-uuid) :run/status :running :run/created-at now :run/started-at now
           :run/updated-at now}]
    (room-store/-store-run! (:store room) (:id room) r)
    r))

(defn- record-of [r step]
  (let [prepared (capture/prepare [{:message/id (random-uuid) :message/role :user
                                    :message/content (str "step " step) :message/created-at (java.util.Date.)}])]
    [(checkpoint/make-record {:run (:run/id r) :control-room (:run/room r) :step step :agent {:agent/id :worker}
                              :task "checkpoint" :conversation (capture/manifest prepared) :bases {}})
     prepared]))

(deftest an-interrupted-submission-commits-before-the-terminal-write-or-is-refused
  (doseq [order [:writer-commits :terminal-first]]
    (let [[room conn] (datahike-room (keyword (str "checkpoint-interrupted-" (name order))))]
      (try
        (let [s (:store room)
              r (running-row! room conn)
              [r0 p0] (record-of r 0)
              _ (room-store/-record-run-checkpoint! s (:id room) (:run/id r) nil r0 p0)
              transact dh/transact
              gate (promise)
              submitted (promise)
              submission (promise)
              made (promise)
              outcome (promise)
              ;; the caller captures on its own thread, as the gap's host work
              ;; does: an artifact's identity is its `pr-str` bytes, which
              ;; depend on that thread's printer bindings
              caller (Thread.
                      (fn []
                        (deliver outcome
                                 (try (let [[r1 p1] (record-of r 1)]
                                        (deliver made r1)
                                        (binding [*held* true]
                                          (room-store/-record-run-checkpoint! s (:id room) (:run/id r)
                                                                              (:checkpoint/id r0) r1 p1)))
                                      (catch Throwable t t)))))
              wait (fn [p] (await! p 30000 "the held submission"))
              landed (fn [] (let [f (wait submission)] (if (future? f) (wait f) f)))]
          (try
            (with-redefs [dh/transact (fn [& args]
                                        (if (and *held* (record-tx? args))
                                        ;; in flight to the writer: the caller waits for it
                                          (let [f (future (await! gate 60000 "the test's release of the held write")
                                                          (try (apply transact args) (catch Throwable t t)))]
                                            (deliver submission f)
                                            (deliver submitted true)
                                            (let [v (deref f 120000 ::timeout)]
                                              (if (instance? Throwable v) (throw v) v)))
                                          (apply transact args)))]
              (.start caller)
              (is (true? (deref submitted 30000 false)))
              (.interrupt caller)
              (let [error (wait outcome)]
                (is (= ::datahike-store/checkpoint-unacknowledged (:type (ex-data error))) (pr-str error)))
              (case order
                :writer-commits
                (do (deliver gate true)
                    (is (some? (landed)))
                    (is (= (wait made) (held room (:run/id r))) "the writer committed the interrupted caller's record")
                    (testing "the next gap's compare-and-set reads the row"
                      (let [[r2 p2] (record-of r 2)]
                        (is (thrown? Exception (room-store/-record-run-checkpoint! s (:id room) (:run/id r)
                                                                                   (:checkpoint/id r0) r2 p2)))
                        (room-store/-record-run-checkpoint! s (:id room) (:run/id r) (:checkpoint/id (wait made)) r2 p2)
                        (is (= r2 (held room (:run/id r))))))
                    (room-store/-store-run! s (:id room) (assoc r :run/status :failed :run/ended-at (java.util.Date.)))
                    (is (= 2 (:checkpoint/step (held room (:run/id r))))))
                :terminal-first
                (do (room-store/-store-run! s (:id room) (assoc r :run/status :failed :run/ended-at (java.util.Date.)))
                    (deliver gate true)
                    (is (instance? Throwable (landed)) "the late transaction is refused")
                    (is (= r0 (held room (:run/id r))) "never a commit after the terminal write"))))
            (finally
             ;; never leave a write queued past the redefinitions or the store
              (deliver gate true)
              (let [f (deref submission 0 nil)]
                (when (future? f) (is (not= ::timeout (deref f 30000 ::timeout)) "the held write landed")))
              (.join caller 30000)
              (is (not (.isAlive caller)) "the caller joined"))))
        (finally (d/close-room! room) (dh/release conn))))))

(deftest cancellation-while-the-record-write-is-held
  (doseq [order [:commit-before-terminal :absent]]
    (let [[room conn] (datahike-room (keyword (str "checkpoint-cancel-" (name order))))]
      (try
        (let [transact dh/transact
              gate (promise)
              held-at-writer (promise)
              submission (promise)
              handle (atom nil)
              landed (fn [] (let [f (await! submission 30000 "the held submission")]
                              (if (future? f) (await! f 30000 "the held write") f)))]
          (try
            (with-redefs [providers/ensure-initialized! (constantly nil)
                          chat-agent/run-agent-turn! (fn [c _] (say c "step 0") :continue)
                          dh/transact (fn [& args]
                                        (cond
                                          (record-tx? args)
                                          (let [f (future (await! gate 60000 "the test's release of the held write")
                                                          (try (apply transact args) (catch Throwable t t)))]
                                            (deliver submission f)
                                            (deliver held-at-writer true)
                                            (let [v (deref f 120000 ::timeout)]
                                              (if (instance? Throwable v) (throw v) v)))
                                        ;; force the order: the held record transaction
                                        ;; reaches the writer before the terminal write
                                          (and (= :commit-before-terminal order) (terminal-tx? args)
                                               (realized? submission))
                                          (do (deliver gate true)
                                              (landed)
                                              (apply transact args))
                                          :else (apply transact args)))]
              (reset! handle (spindel/with-world (:ctx room)
                               (program/hire! room team :worker {:task "checkpoint" :settlement :discard})))
              (is (true? (deref held-at-writer 30000 false)) "the gap's record write is held")
              (spindel/with-world (:ctx room) (program/cancel! @handle))
              (let [result (spindel/with-world (:ctx room) (deref @handle 60000 ::timeout))
                    id (program/run-id @handle)]
                (is (= :cancelled (:run/status result)) "it ends cancelled, after the join")
                (case order
                  :commit-before-terminal
                  (is (= 0 (:checkpoint/step (held room id))) "committed before the terminal write")
                  :absent
                  (do (deliver gate true)
                      (is (instance? Throwable (landed)) "the late write is refused")
                      (is (nil? (held room id)) "no commit after the terminal write")))))
            (finally
              (deliver gate true)
              (let [f (deref submission 0 nil)]
                (when (future? f) (is (not= ::timeout (deref f 30000 ::timeout)) "the held write landed"))))))
        (finally (d/close-room! room) (dh/release conn))))))
