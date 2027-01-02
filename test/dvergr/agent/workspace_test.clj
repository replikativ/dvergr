(ns dvergr.agent.workspace-test
  "Workspaces: a Run is a transaction on a held fork (`dvergr.agent.workspace`).
   W1 a failed or cancelled Run changes nothing in its workspace; W2 a
   completed Run's workspace has its stores and session, and the next Run
   continues from them; W3 one active Run per workspace, and workspaces of
   one actor run concurrently and stay isolated; W4 a Run's authority never
   exceeds its workspace owner's and its initiator's; W5 interpreters never
   merge. Also what a session keeps across Runs: no earlier Run, no Var per
   Run, its hierarchy, and no reason to fail one; and a storeless Run's work database exists once the
   Run reads it."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.workspace :as ws]
            [dvergr.catalog.workspace :as files]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.chat.context :as chat-context]
            [dvergr.discourse :as d]
            [dvergr.model.providers :as providers]
            [dvergr.retention-support :as rs]
            [dvergr.room.effect :as room-effect]
            [dvergr.room.registry :as registry]
            [dvergr.room.run-traces :as run-traces]
            [dvergr.test-world :as tw]
            [dvergr.agent.run :as run]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.mounts :as mounts]
            [muschel.fs.disk :as disk]
            [babashka.fs]
            [org.replikativ.spindel.core :as spindel]))

(defn- with-room! [f]
  (tw/with-room! {:systems {"room-repo-workspace" {:type :repo :files {"out/value.edn" "trunk"}}}}
    f))

(defn- sci [body & [timeout-ms]]
  {:kind :sci :source (str "(ns example.program)\n" body)
   :entrypoint 'example.program/main :args [] :timeout-ms (or timeout-ms 60000)})

(defn- team [program]
  (roster/make-agent (roster/make-roster) {:id :worker :tools #{} :sandbox #{} :program program}))

(defn- hire! [r program opts & [host-options]]
  (spindel/with-world (:ctx r)
    @(program/hire-in! r r (team program) :worker opts (or host-options {}))))

(defn- file [r-or-ws]
  (get (files/read-tree r-or-ws "/out") "/out/value.edn"))

(defn- session-value
  "Inspect a var of `interpreter`, nil when it has none."
  [interpreter sym]
  (when interpreter
    (:value (sandbox/eval-code interpreter (str "(some-> (resolve '" sym ") deref)")))))

(def ^:private define-and-write
  (sci "(defn main [task] (intern 'user 'x task) (spit \"/out/value.edn\" (pr-str task)) task)"))

(def ^:private read-back
  (sci "(defn main [_] [(some-> (resolve 'user/x) deref) (slurp \"/out/value.edn\")])"))

(deftest host-state-follows-only-the-open-workspace
  (with-room!
    (fn [r]
      (let [a (ws/open! r :worker) b (ws/open! r :worker)]
        (swap! (ws/host-state a) assoc ::basis "revision")
        (is (= "revision" (::basis @(ws/host-state (:workspace/id a)))))
        (is (= {} @(ws/host-state b)))
        (is (= a (ws/lookup a)))
        (ws/discard! a)
        (is (thrown? clojure.lang.ExceptionInfo (ws/host-state a)))
        (is (= {} @(ws/host-state b)))))))

(deftest a-completed-run-fast-forwards-its-workspace
  (with-room!
    (fn [r]
      (let [w (ws/open! r :worker)
            first-run (hire! r define-and-write {:task 41 :workspace (:workspace/id w)})]
        (testing "W2: the workspace has the Run's stores and session"
          (is (= :completed (:run/status first-run)))
          (is (= :merged (:run/settlement-status first-run)))
          (is (= "41" (file (ws/room-of w))))
          (is (= 41 (session-value (ws/interpreter w) 'user/x))))
        (testing "the next Run continues from them (REPL continuity across Runs)"
          (let [second-run (hire! r read-back {:task :read :workspace (:workspace/id w)})]
            (is (= [41 "41"] (:run/value second-run)))))
        (testing "the Room is untouched until adoption"
          (is (= "trunk" (file r))))))))

(deftest a-failed-or-cancelled-run-leaves-its-workspace-unchanged
  (with-room!
    (fn [r]
      (let [w (ws/open! r :worker)
            _ (hire! r define-and-write {:task 1 :workspace (:workspace/id w)})
            session (ws/interpreter w)
            failed (hire! r (sci (str "(defn main [task] (intern 'user 'x task) (intern 'user 'y task)"
                                      " (spit \"/out/value.edn\" \"failed\") (throw (ex-info \"boom\" {})))"))
                          {:task 2 :workspace (:workspace/id w)})
            cancelled (hire! r (sci (str "(defn main [task] (intern 'user 'x task) (intern 'user 'y task)"
                                         " (spit \"/out/value.edn\" \"cancelled\") (loop [] (recur)))")
                                    500)
                             {:task 3 :workspace (:workspace/id w)})]
        (is (= [:failed :discarded] ((juxt :run/status :run/settlement-status) failed)))
        (is (= [:cancelled :discarded] ((juxt :run/status :run/settlement-status) cancelled)))
        (testing "W1: neither Run's def nor its write reached the workspace"
          (is (identical? session (ws/interpreter w)) "the session did not move")
          (is (= 1 (session-value (ws/interpreter w) 'user/x)))
          (is (nil? (session-value (ws/interpreter w) 'user/y)))
          (is (= "1" (file (ws/room-of w)))))
        (testing "and the workspace is free for the next Run"
          (is (= [1 "1"] (:run/value (hire! r read-back {:task :read :workspace (:workspace/id w)})))))))))

(deftest one-active-run-per-workspace
  (with-room!
    (fn [r]
      (let [a (ws/open! r :worker)
            b (ws/open! r :worker)
            slow (team {:kind :scripted :delay-ms 3000 :reply :slow})
            running (spindel/with-world (:ctx r)
                      (program/hire! r slow :worker {:task :hold :workspace (:workspace/id a)}))]
        (testing "W3: a second Run in the same workspace is refused"
          (is (= ::ws/busy
                 (try (hire! r define-and-write {:task 9 :workspace (:workspace/id a)})
                      (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
        (testing "another workspace of the same actor runs meanwhile, isolated"
          (is (= :completed (:run/status (hire! r define-and-write {:task :b :workspace (:workspace/id b)}))))
          (is (= ::pending (spindel/with-world (:ctx r) (deref running 0 ::pending))) "the first Run is still running")
          (is (= ":b" (file (ws/room-of b))))
          (is (= "trunk" (file (ws/room-of a))))
          (is (nil? (session-value (ws/interpreter a) 'user/x))))
        (is (= :completed (:run/status (spindel/with-world (:ctx r) @running))))
        (testing "the ended Run released its workspace"
          (is (= :completed (:run/status (hire! r define-and-write {:task :a :workspace (:workspace/id a)}))))
          (is (= ":a" (file (ws/room-of a)))))))))

(deftest adoption-merges-stores-and-never-interpreters
  (with-room!
    (fn [r]
      (let [room-session (spindel/with-world (:ctx r)
                           (sandbox/sci-context-in (:ctx r) (sandbox/register-interpreter! (:ctx r))))
            _ (sandbox/eval-code room-session "(def x :room)")
            a (ws/open! r :worker)
            b (ws/open! r :worker)
            _ (hire! r define-and-write {:task :a :workspace (:workspace/id a)})
            _ (hire! r define-and-write {:task :b :workspace (:workspace/id b)})
            b-session (ws/interpreter b)]
        (testing "an active Run refuses adoption"
          (let [h (spindel/with-world (:ctx r)
                    (program/hire! r (team {:kind :scripted :delay-ms 1000 :reply :ok}) :worker
                                   {:task :hold :workspace (:workspace/id a)}))]
            (is (= ::ws/busy (try (ws/adopt! a) (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
            (spindel/with-world (:ctx r) @h)))
        (is (:ok? (ws/adopt! a)))
        (testing "the stores merged into the Room"
          (is (= ":a" (file r))))
        (testing "W5: the Room's and the other workspace's sessions are as they were"
          (is (= :room (session-value room-session 'user/x)))
          (is (identical? b-session (ws/interpreter b)))
          (is (= :b (session-value b-session 'user/x)))
          (is (= ":b" (file (ws/room-of b)))))
        (testing "the adopted workspace ended"
          (is (nil? (ws/lookup a)))
          (is (= ::ws/not-found (try (hire! r read-back {:task :x :workspace (:workspace/id a)})
                                     (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))))))

(deftest a-workspace-runs-its-owner-and-settles-forward
  (with-room!
    (fn [r]
      (with-room!
        (fn [other]
          (let [w (ws/open! r :someone-else)
                foreign (ws/open! other :worker)
                refused (fn [opts] (try (hire! r read-back opts)
                                        (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))]
            (is (= ::ws/not-owner (refused {:task 1 :workspace (:workspace/id w)})))
            (is (= ::program/workspace-of-another-room (refused {:task 1 :workspace (:workspace/id foreign)})))
            (is (= ::program/invalid-workspace-settlement
                   (refused {:task 1 :workspace (:workspace/id w) :settlement :review})))
            (is (= ::program/invalid-workspace (refused {:task 1 :workspace "w"})))
            (testing "a discarded Run in a workspace leaves it as it was"
              (let [own (ws/open! r :worker)]
                (is (= [:completed :discarded]
                       ((juxt :run/status :run/settlement-status)
                        (hire! r define-and-write {:task 5 :workspace (:workspace/id own) :settlement :discard}))))
                (is (= "trunk" (file (ws/room-of own))))))
            (testing "`:workspace :default` opens the actor's default workspace once"
              (hire! r define-and-write {:task :d :workspace :default})
              (let [[default & more] (filter :workspace/default? (ws/workspaces r :worker))]
                (is (some? default))
                (is (empty? more))
                (is (= [:d ":d"] (:run/value (hire! r read-back {:task :x :workspace :default}))))))
            (testing "a discarded workspace is gone"
              (ws/discard! w)
              (is (nil? (ws/lookup w))))))))))

(deftest a-runs-authority-never-exceeds-owner-and-initiator
  (with-room!
    (fn [r]
      (let [owner-policy {:tools #{} :sandboxes #{#{}} :providers #{} :program-kinds #{:sci :scripted}
                          :max-attempts 2 :max-parallelism 1}
            derived (atom [])
            w (ws/open! r :worker
                        {:delegation-policy owner-policy
                         :experiment-capabilities {:evaluators {} :world-setups {}}
                         :operations (fn [{:keys [world initiator] :as m}]
                                       (swap! derived conj (assoc (select-keys m [:actor]) :initiator initiator :world world))
                                       {:room (:id r) :actor :worker
                                        :operations {:a {:invoke (fn [_] :a)} :b {:invoke (fn [_] :b)}}})})
            installed (fn [world] (some-> (get @@#'room-effect/installations (:ctx world)) :table keys set))]
        (testing "the owner's policy bounds a Run whatever the initiator offers"
          (is (= :dvergr.agent.authority/exceeds-policy
                 (try (spindel/with-world (:ctx r)
                        (program/hire-in! r r (team {:kind :echo}) :worker
                                          {:task 1 :workspace (:workspace/id w)}
                                          {:delegation-policy (assoc owner-policy :program-kinds #{:echo :sci :scripted})}))
                      (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
        (testing "an initiator's capability scope cannot widen the owner's"
          (is (= ::program/capabilities-widened
                 (try (hire! r read-back {:task 1 :workspace (:workspace/id w)}
                             {:experiment-capabilities {:evaluators {{:id :x :version 1} :scorer} :world-setups {}}})
                      (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
        (testing "the Run's table is derived for it, narrowed by its initiator, on its world only"
          (let [h (spindel/with-world (:ctx r)
                    (program/hire-in! r r (team {:kind :scripted :delay-ms 1000 :reply :ok}) :worker
                                      {:task 1 :from :operator :workspace (:workspace/id w)}
                                      {:operations #{:a}}))]
          ;; the table is derived, then installed on the Run's world: wait for both
            (is (loop [n 0] (or (some-> (first @derived) :world installed)
                                (when (< n 200) (Thread/sleep 10) (recur (inc n))))))
            (let [{:keys [world initiator actor]} (first @derived)]
              (is (= [:operator :worker] [initiator actor]))
              (is (= #{:a} (installed world)))
              (is (nil? (installed (ws/room-of w))) "never on the workspace's world")
              (is (= :completed (:run/status (spindel/with-world (:ctx r) @h))))
              (is (nil? (installed world)) "revoked when the Run ended"))))))))

(deftest an-llm-run-keeps-its-session-across-runs
  (with-room!
    (fn [r]
      (let [agent-team (roster/make-agent
                        (roster/make-roster)
                        {:id :worker :tools #{} :model-policy {:provider :test :model "stub"}
                         :program {:kind :llm :max-model-steps 2 :auto-compact? false}})
            seen (atom [])]
        (with-redefs [providers/ensure-initialized! (constantly nil)
                      chat-agent/run-agent-turn!
                      (fn [ctx _]
                        (let [session (chat-context/sci-context-in ctx (:spindel-ctx ctx))
                              before (:value (sandbox/eval-code session "(some-> (resolve 'user/y) deref)"))]
                          (swap! seen conj before)
                          (sandbox/eval-code session (str "(def y " (inc (or before 0)) ")")))
                        (chat-context/add-message! ctx {:role :assistant :content "done"})
                        :complete)]
          (let [w (ws/open! r :worker)]
            (dotimes [_ 2]
              (is (= :completed (:run/status (spindel/with-world (:ctx r)
                                               @(program/hire! r agent-team :worker
                                                               {:task "count" :workspace (:workspace/id w)}))))))
            (is (= [nil 1] @seen) "the second Run sees the first's def")
            (is (= 2 (session-value (ws/interpreter w) 'user/y)))))))))

(declare said model-team)

(deftest follow-ups-branch-from-the-files-of-a-run-that-waits-for-review
  (with-room!
    (fn [r]
      (let [seen (atom [])
            go! (fn [opts]
                  (let [h (program/hire! r (model-team) :worker opts)] (is (= :completed (:run/status @h))) h))
            text (fn [r path] (get (files/read-tree r "/") path))]
        (with-redefs [providers/ensure-initialized! (constantly nil)
                      chat-agent/run-agent-turn!
                      (fn [ctx _]
                        (let [task (first (re-seq #"[a-z]+" (second (peek (said ctx)))))
                              v (sandbox/eval-code (chat-context/sci-context-in ctx (:spindel-ctx ctx))
                                                   (str "(let [old (try (slurp \"/log\") (catch Exception _ \"\"))] (spit \"/log\" (str old \"" task " \")) old)"))]
                          (swap! seen conj [task (:value v)]))
                        (chat-context/add-message! ctx {:role :assistant :content "done"})
                        :complete)]
          (spindel/with-world (:ctx r)
            (let [a (go! {:task "one" :settlement :review})
                  b (go! {:task "two" :continue a :settlement :review})
                  c (go! {:task "three" :continue a})]
              (is (= [["one" ""] ["two" "one "] ["three" "one "]] @seen) "each has its own copy of what the first left")
              (is (= ["one " "one two "] (mapv #(program/read-file % "log") [a b])))
              (is (= "one three " (text r "/log")) "it merges with what it started from")
              (doseq [h [a b]] (d/discard (registry/lookup (:run/world @h))))
              (is (= ::program/fork-not-open (try (program/read-file a "log") (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
              (go! {:task "four" :continue a})
              (is (= ["four" "one three "] (peek @seen)) "nothing of it is left: the current files"))))))))

(defn- model-team []
  (roster/make-agent
   (roster/make-roster)
   {:id :worker :tools #{} :model-policy {:provider :test :model "stub"}
    :program {:kind :llm :max-model-steps 4 :auto-compact? false}}))

(defn- said [ctx]
  (into [] (comp (remove #(= :system (:message/role %))) (map (juxt :message/role :message/content))) (chat-context/get-messages ctx)))

(deftest a-follow-up-continues-the-conversation-from-the-current-files
  (with-room!
    (fn [r]
      (let [seen (atom []) current (atom [])
            ask! (fn [opts]
                   (let [h (spindel/with-world (:ctx r) (program/hire! r (model-team) :worker opts))]
                     (is (= :completed (:run/status (spindel/with-world (:ctx r) @h))))
                     h))]
        (with-redefs [providers/ensure-initialized! (constantly nil)
                      chat-agent/run-agent-turn!
                      (fn [ctx _]
                        (swap! seen conj (said ctx))
                        (swap! current conj (:value (sandbox/eval-code (chat-context/sci-context-in ctx (:spindel-ctx ctx)) "(slurp \"/out/value.edn\")")))
                        (chat-context/add-message! ctx {:role :assistant :content "found one"})
                        :complete)]
          (let [first-run (ask! {:task "review" :settlement :discard})]
            (files/seed! r {"/out/value.edn" "changed since"})
            (ask! {:task "why?" :continue first-run})
            (is (= [[:user "review"]] (first @seen)))
            (is (= [[:user "review"] [:assistant "found one"]] (pop (second @seen))))
            (is (re-find #"^why\\?" (second (peek (second @seen)))))
            (is (= ["trunk" "changed since"] @current))
            (testing "only its own agent, and only a Run"
              (doseq [bad [(random-uuid) nil]]
                (is (= ::program/invalid-continue
                       (try (ask! {:task "x" :continue bad}) nil
                            (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))))))))))

(deftest a-model-run-is-told-when-what-it-hired-ends
  (doseq [read? [false true]]
    (with-room!
      (fn [r]
        (let [seen (atom [])
              code (str "(require '[dvergr.agent :as agent])
                     (def h (agent/hire! (agent/make-agent (agent/roster) {:id :helper :program {:kind :scripted :delay-ms 400 :reply :pong}}) :helper {:task :ping}))"
                        (when read? "(deref (agent/result h) 20000 :late)"))]
          (with-redefs [providers/ensure-initialized! (constantly nil)
                        chat-agent/run-agent-turn!
                        (fn [ctx {:keys [turn-number]}]
                          (when (zero? turn-number)
                            (let [{:keys [error] :as v} (sandbox/eval-code (chat-context/sci-context-in ctx (:spindel-ctx ctx)) code)]
                              (is (nil? error) (pr-str v))))
                          (swap! seen conj (said ctx))
                          (chat-context/add-message! ctx {:role :assistant :content (str "answer " turn-number)})
                          :complete)]
            (let [result (spindel/with-world (:ctx r) @(program/hire! r (model-team) :worker {:task "lead"}))]
              (if read?
                (is (= ["answer 0" 1] [(:run/value result) (count @seen)]) "a result it read is not told again")
                (do (is (= ["answer 1" 2] [(:run/value result) (count @seen)]))
                    (is (re-find #"(?s):?helper, Run .*completed.*pong" (second (peek (second @seen))))))))))))))

(deftest a-hire-hands-over-only-what-it-names
  (with-room!
    (fn [r]
      (let [seen (atom []) id ::plans
            dir (str (babashka.fs/create-temp-dir))
            hire (fn [parent access]
                   (program/hire! r (team {:kind :scripted :delay-ms 1000 :reply :ok}) :worker
                                  (cond-> {:task "x" :access access} parent (assoc :parent-run (:run/id parent)))))
            behalf #(run/on-behalf-of r (:run/id %))
            refused (fn [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))]
        (mounts/register! id (constantly {"/m/plans" (mounts/shared (disk/make dir {:mount-at "/"}))
                                          "/m/draft" (mounts/shared (disk/make dir {:mount-at "/"}))}))
        (try
          (spindel/with-world (:ctx r)
            (let [top (program/hire! r (team {:kind :scripted :delay-ms 5000 :reply :ok}) :worker {:task "top"})
                  child (hire top {"/m/plans" :read "/m/draft" :fork})
                  grandchild (hire child {"/m/draft" :read})
                  bare (hire top {})]
              (is (= :all (:access (behalf top))))
              (is (= {"/m/plans" :read "/m/draft" :fork} (:access (behalf child))))
              (is (= {"/m/draft" :read} (:access (behalf grandchild))))
              (is (= {} (:access (behalf bare))))
              (is (every? #(= (:run/id top) (:run/id (:run (behalf %)))) [top child grandchild bare]))
              (is (= ::program/access-exceeded (refused #(hire child {"/m/plans" :fork}))))
              (is (= ::program/access-exceeded (refused #(hire bare {"/m/plans" :read}))))
              (is (= ::program/access-not-mounted (refused #(hire top {"/m/other" :read}))))
              (is (= ::program/invalid-access (refused #(hire top {"/m/plans" :write}))))
              (is (= [:completed :completed] (mapv #(:run/status @%) [child grandchild])))
              (is (nil? (behalf child)) "nothing once it ended")
              @top))
          (finally (mounts/unregister! id) (babashka.fs/delete-tree dir)))))))

(deftest a-model-agent-names-its-tools
  (with-room!
    (fn [r]
      (let [error (atom nil)]
        (with-redefs [providers/ensure-initialized! (constantly nil)
                      chat-agent/run-agent-turn!
                      (fn [ctx _]
                        (reset! error (sandbox/eval-code (chat-context/sci-context-in ctx (:spindel-ctx ctx))
                                                         "(dvergr.agent/make-agent (dvergr.agent/roster) {:id :a :program {:kind :llm}})"))
                        (chat-context/add-message! ctx {:role :assistant :content "done"})
                        :complete)]
          (spindel/with-world (:ctx r) @(program/hire! r (model-team) :worker {:task "hire"}))
          (is (re-find #"names its :tools" (pr-str @error))))))))

(deftest sandbox-code-hires-into-a-workspace
  (with-room!
    (fn [r]
      (let [child-def {:id :child :tools #{} :sandbox #{}
                       :program (sci "(defn main [task] (let [before (some-> (resolve 'user/n) deref)] (intern 'user 'n task) [before task]))")}
            parent (sci (str "(require '[dvergr.agent :as agent])\n"
                             "(defn main [_] (let [team (agent/make-agent (agent/roster) '" (pr-str child-def) ")"
                             " run (fn [t] (:run/value @(agent/result-spin (agent/hire! team :child {:task t :workspace :default}))))]"
                             " [(run 1) (run 2)]))"))]
        (let [result (hire! r parent {:task :go :settlement :discard}
                            {:delegation-policy {:tools #{} :sandboxes #{#{}} :providers #{}
                                                 :program-kinds #{:sci} :max-attempts 4 :max-parallelism 1}})]
          (is (= :completed (:run/status result)) (pr-str (select-keys result [:run/error])))
          (is (= [[nil 1] [1 2]] (:run/value result)) "the second child continues the first's session")
          (is (= 2 (session-value (ws/interpreter (first (ws/workspaces r :child))) 'user/n))))))))

(defn- lineage-vars
  "How many Vars the SCI lineage of `interpreter` registers. A lineage keeps
   every handle it registered for its lifetime (`sci.impl.world`), so a Var
   minted per Run is a lasting cost of the session and of each fork of it."
  [interpreter]
  (let [^sci.impl.world.DenseWorld w (:sci.impl/world interpreter)]
    (count (filter (comp #{:var} :kind val) (:descriptors @(.-registry w))))))

(deftest a-session-does-not-grow-with-its-runs
  (with-room!
    (fn [r]
      (let [w (ws/open! r :worker)
            run! #(hire! r define-and-write {:task % :workspace (:workspace/id w)})]
        (run! 1)
        (run! 2)
        (let [vars (lineage-vars (ws/interpreter w))
              earlier (java.lang.ref.WeakReference. (ws/interpreter w))]
          (doseq [i (range 3 7)]
            (is (= :completed (:run/status (run! i)))))
          (testing "a Run's sandbox setup registers no Var in the session's lineage"
            (is (= vars (lineage-vars (ws/interpreter w)))))
          (testing "the session keeps no earlier Run: what a Run's sandbox holds (its context, its Room) does not lead to the session it forked"
            (is (rs/collected? earlier)))
          (is (= 6 (session-value (ws/interpreter w) 'user/x))))))))

(deftest a-leftover-of-the-session-never-costs-the-run
  (with-room!
    (fn [r]
      (doseq [[made shown]
              [["(doto (java.io.StringWriter.) (.write \"report\"))" "report"]
               ["(atom (doto (java.io.StringWriter.) (.write \"report\")))" "report"]
               ["(java.util.Date. 86400000)" "1970"]
               ["(java.util.Random. 1)" "Random"]
               ["(java.io.StringReader. \"open\")" "#<StringReader that ended with the Run that made it>"]
               ["(re-matcher #\"a\" \"a\")" "#<Matcher that ended with the Run that made it>"]
               ["(transient [])" "that ended with the Run that made it>"]]]
        (testing made
          (let [w (ws/open! r :worker)
                run! (fn [body] (hire! r (sci (str "(defn main [_] " body ")")) {:task 1 :workspace (:workspace/id w)}))]
            (is (= :completed (:run/status (run! (str "(intern 'user 'x " made ") (spit \"/out/value.edn\" \"done\") :ok")))))
            (is (= "done" (file (ws/room-of w))) "the Run's files stay")
            (is (str/includes? (str (:run/value (run! "(let [x @(resolve 'user/x)] (str (if (instance? clojure.lang.IDeref x) @x x)))"))) shown)
                "the next Run finds the value, or what became of it")
            (ws/discard! w)))))))

(deftest a-session-keeps-its-hierarchy
  (with-room!
    (fn [r]
      (let [w (ws/open! r :worker)]
        (hire! r (sci "(defn main [_] (derive ::circle ::shape) :derived)") {:task 1 :workspace (:workspace/id w)})
        (testing "a Run's sandbox setup keeps clojure.core's global hierarchy (and *loaded-libs*)"
          (is (true? (:run/value (hire! r (sci "(defn main [_] (isa? ::circle ::shape))")
                                        {:task 2 :workspace (:workspace/id w)})))))))))

(deftest a-storeless-run-creates-its-work-database-when-it-reads-it
  (with-room!
    (fn [r]
      (let [created (atom [])
            ensure! run-traces/ensure-connection!]
        (with-redefs [run-traces/ensure-connection!
                      (fn ([room] (swap! created conj (:id room)) (ensure! room))
                        ([room k] (ensure! room k)))]
          (let [w (ws/open! r :worker)
                work-dbs #(count (remove #{(:id r)} @created))]
            (is (= :completed (:run/status (hire! r define-and-write {:task 1 :workspace (:workspace/id w)}))))
            (is (zero? (work-dbs)) "a Run that does not read its work database creates none")
            (is (= [] (:run/value (hire! r (sci (str "(require '[dvergr.room :as room] '[datahike.api :as d])\n"
                                                     "(defn main [_] (d/q '[:find [?m ...] :where [?m :message/content _]] @room/*room*))"))
                                         {:task 2 :workspace (:workspace/id w)}))))
            (is (= 1 (work-dbs)) "one that reads it creates it")))))))
