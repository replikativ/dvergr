(ns dvergr.sandbox.extensions-test
  "An AgentDef's :sandbox names extensions; a working context installs them,
   and only them; runs record what they resolved to."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.room-context :as room-context]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.turn :as turn]
            [dvergr.chat.context :as chat-context]
            [dvergr.discourse :as d]
            [dvergr.discourse.llm :as llm]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.room.store.memory :as mem]
            [dvergr.rooms.scheduler :as scheduler]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.extensions :as extensions]
            [org.replikativ.spindel.core :as spindel]
            [org.replikativ.foerster.sandbox :as foerster]
            [sci.core :as sci]
            [dvergr.runtime.ctx :as ctx]))

(deftest the-registry-checks-what-it-is-given
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"qualified keyword"
                        (extensions/register! :plain {:version 1 :install (fn [_ _])})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"positive integer"
                        (extensions/register! :test/x {:version 0 :install (fn [_ _])})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"function or a qualified symbol"
                        (extensions/register! :test/x {:version 1 :install "code"})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"portable data"
                        (extensions/register! :test/x {:version 1 :install (fn [_ _]) :basis {:f (fn [])}})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"a map"
                        (extensions/register! :test/x {:version 1 :install (fn [_ _]) :basis "1.0"})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown sandbox extension"
                        (extensions/refs [:test/never-registered])))
  (let [[ref] (extensions/refs [:foerster/inference])]
    (is (= :foerster/inference (:extension/id ref)))
    (is (= 1 (:extension/version ref)))
    (is (contains? (:extension/basis ref) :foerster))
    (is (roster/data-value? ref))))

(deftest agent-definitions-name-extensions
  (let [team (roster/make-agent (roster/make-roster) {:id :analyst :sandbox [:foerster/inference]})]
    (is (= #{:foerster/inference} (get-in team [:roster/agents :analyst :agent/sandbox]))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"collection of keywords"
                        (roster/make-agent (roster/make-roster) {:id :analyst :sandbox ["foerster"]}))))

(defn- with-working-ctx [extensions f]
  (let [execution-ctx (ctx/world)
        cctx (turn/new-working-ctx (cond-> {:execution-ctx execution-ctx :title "extensions" :durable? false}
                                     extensions (assoc :sandbox-extensions extensions)))]
    (try (f (fn [code] (sandbox/eval-code (chat-context/sci-context-in cctx execution-ctx) code
                                          :execution-context execution-ctx :timeout-ms 60000)))
         (finally
           (chat-context/close-chat! cctx)
           (spindel/release-world! execution-ctx)))))

(def ^:private conjugate-run
  ;; μ ~ N(0, 1), y ~ N(μ, 1) at 1, 2, 1.5: μ | y ~ N(1.125, 0.5²)
  (str "(require '[org.replikativ.spindel.core :refer [task await]] "
       "         '[org.replikativ.foerster.effects :refer [sample observe]] '[dist] '[infer]) "
       "(let [model (fn [] (task (let [mu (sample (dist/normal 0.0 1.0))] "
       "                    (loop [ys [1.0 2.0 1.5]] (when (seq ys) (observe (dist/normal mu 1.0) (first ys)) (recur (rest ys)))) "
       "                    mu))) "
       "      post @(task (await (infer/run model {:method :mh :iterations 1500 :chains 2 :burn 300 :seed 1})))] "
       "  (select-keys (infer/summary post) [:mean :sd :chains]))"))

(deftest a-working-context-installs-its-extensions
  (testing "with :foerster/inference"
    (with-working-ctx #{:foerster/inference}
      (fn [ev]
        (let [{:keys [success value error]} (ev conjugate-run)]
          (is success (str error))
          (is (= 2 (:chains value)))
          (is (< (Math/abs (- 1.125 (:mean value))) 0.15))
          (is (< (Math/abs (- 0.5 (:sd value))) 0.15)))
        (testing "the namespaces are documented"
          (is (:success (ev "(clojure.repl/doc infer/run)")))))))
  (testing "without it, no foerster in the sandbox"
    (with-working-ctx nil
      (fn [ev]
        (let [{:keys [success error]} (ev "(infer/run nil {})")]
          (is (not success))
          (is (re-find #"infer" (str (:message error))))))))
  (testing "an unknown extension fails the construction"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown sandbox extension"
                          (with-working-ctx #{:test/never-registered} (fn [_]))))))

(deftest runs-record-what-the-extensions-resolved-to
  (let [identity-of #'evaluation/execution-identity
        with (identity-of {:agent/id :a :agent/version 1 :agent/sandbox #{:foerster/inference}
                           :agent/program {:kind :llm}} {} {})
        without (identity-of {:agent/id :a :agent/version 1 :agent/program {:kind :llm}} {} {})]
    (is (= [:foerster/inference] (mapv :extension/id (get-in with [:metrics :sandbox-extensions]))))
    (is (nil? (get-in without [:metrics :sandbox-extensions])))
    (is (not= (get-in with [:metrics :agent-def-hash]) (get-in without [:metrics :agent-def-hash])))))

(defn- busy-chain-threads []
  (->> (Thread/getAllStackTraces)
       (filter (fn [[t st]] (and (= Thread$State/RUNNABLE (.getState ^Thread t))
                                 (some #(re-find #"foerster\.(trace|kernel|core|nuts)" (str %)) st))))
       count))

(deftest a-timed-out-evaluation-stops-what-it-waited-for
  (with-working-ctx #{:foerster/inference}
    (fn [_]
      (let [execution-ctx (ctx/world)
            cctx (turn/new-working-ctx {:execution-ctx execution-ctx :title "timeout" :durable? false
                                        :sandbox-extensions #{:foerster/inference}})
            long-run (str "(require '[org.replikativ.spindel.core :refer [task await]] "
                          "         '[org.replikativ.foerster.effects :refer [sample observe]] '[dist] '[infer]) "
                          "@(task (await (infer/run (fn [] (task (let [mu (sample (dist/normal 0.0 1.0))] (observe (dist/normal mu 1.0) 1.0) mu))) "
                          "                         {:method :mh :iterations 100000 :chains 2})))")]
        (try
          (let [r (sandbox/eval-code (chat-context/sci-context-in cctx execution-ctx) long-run
                                     :execution-context execution-ctx :timeout-ms 2000)]
            (is (not (:success r)))
            (is (re-find #"Timed out" (str (get-in r [:error :message]))))
            (Thread/sleep 3000)
            (is (zero? (busy-chain-threads)) "the chains stopped with the evaluation"))
          (finally
            (chat-context/close-chat! cctx)
            (spindel/release-world! execution-ctx)))))))

(def ^:private prelude
  (str "(require '[org.replikativ.spindel.core :refer [task await]] "
       "         '[org.replikativ.foerster.effects :refer [sample observe]] '[dist] '[infer]) "
       "(def model (fn [] (task (let [mu (sample (dist/normal 0.0 1.0))] (observe (dist/normal mu 1.0) 1.0) mu)))) "))

(defn- with-agent-sandbox
  "`f` of an eval fn and the chat context of a working context with foerster."
  [f]
  (let [execution-ctx (ctx/world)
        cctx (turn/new-working-ctx {:execution-ctx execution-ctx :title "lifecycle" :durable? false
                                    :sandbox-extensions #{:foerster/inference}})
        ev (fn [code timeout] (sandbox/eval-code (chat-context/sci-context-in cctx execution-ctx) code
                                                 :execution-context execution-ctx :timeout-ms timeout))]
    (try (f ev cctx)
         (finally
           (try (chat-context/close-chat! cctx) (catch Throwable _ nil))
           (spindel/release-world! execution-ctx)))))

(deftest interruption-cleanup-holds-whatever-the-code-does
  (with-agent-sandbox
    (fn [ev _]
      (is (:success (ev (str prelude "(def cached (task 41)) @cached") 30000)))
      (testing "code that catches the interrupt still loses the work it waited for"
        (ev "(try @(task (await (infer/run model {:method :mh :iterations 100000 :chains 2}))) (catch Throwable _ :caught))" 2000)
        (Thread/sleep 3000)
        (is (zero? (busy-chain-threads))))
      (testing "a spin the timed-out eval had already dereferenced keeps its value"
        (ev "(do @cached @(task (await (infer/run model {:method :mh :iterations 100000 :chains 2}))))" 2000)
        (Thread/sleep 3000)
        (is (zero? (busy-chain-threads)))
        (is (= 41 (:value (ev "@cached" 10000))))))))

(deftest background-jobs-end-with-their-interpreter
  (let [started (promise)
        namespaces foerster/namespaces]
    (with-redefs [foerster/namespaces
                  (fn [opts]
                    (namespaces (update opts :on-start
                                        (fn [register!] (fn [job] (register! job) (deliver started job))))))]
      (with-agent-sandbox
        (fn [ev cctx]
          (let [r (ev (str prelude "(def job (infer/start model {:method :mh :iterations 100000 :chains 2})) (infer/status job)") 30000)
                job (deref started 5000 nil)
                joined (promise)]
            (is (= {:status :running} (:value r)) (pr-str (:error r)))
            (is (some? job))
            (when job
              (spindel/on-joined (:task job) #(deliver joined true))
              (is (not (realized? joined)) "the job outlives the evaluation")
              (chat-context/close-chat! cctx)
              (is (= :cancelled (:status (deref (:done job) 5000 nil))))
              (is (true? (deref joined 5000 nil)) "the cancelled job physically joined"))))))))

(defn- has-infer? [cctx execution-ctx]
  (:value (sandbox/eval-code (chat-context/sci-context-in cctx execution-ctx)
                             "(some? (find-ns 'infer))"
                             :execution-context execution-ctx :timeout-ms 30000)))

(deftest room-agents-name-extensions
  (testing "an agent's config names them; an unknown one fails its creation"
    (is (= #{:foerster/inference}
           (:sandbox (daemon/resolve-safe-config {:id :analyst :sandbox [:foerster/inference]}))))
    (is (not (contains? (daemon/resolve-safe-config {:id :analyst}) :sandbox)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown sandbox extension"
                          (daemon/resolve-safe-config {:id :analyst :sandbox #{:test/never-registered}})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown sandbox extension"
                          (llm/llm-agent {:id :analyst :spec {} :sandbox #{:test/never-registered}})))))

(deftest a-room-working-context-installs-the-agents-extensions
  (let [parent-ctx (ctx/world)
        child-room (atom nil)
        parent (d/make-room {:id :ext-parent :ctx parent-ctx :store (mem/make)})]
    (try
      (let [with (room-context/ensure-ctx! parent :analyst {:budget-dollars 1.0 :sandbox #{:foerster/inference}})
            without (room-context/ensure-ctx! parent :plain {:budget-dollars 1.0})]
        (is (true? (has-infer? with parent-ctx)))
        (is (false? (has-infer? without parent-ctx)))
        (testing "a context built without them (a scheduled task before the agent joined) gets them later"
          (let [upgraded (room-context/ensure-ctx! parent :plain {:sandbox #{:foerster/inference}})]
            (is (true? (has-infer? upgraded parent-ctx)))
            (is (identical? upgraded (room-context/ensure-ctx! parent :plain {:sandbox #{:foerster/inference}})))
            (is (identical? upgraded (room-context/ensure-ctx! parent :plain {})))))
        (testing "naming fewer rebuilds it: an interpreter cannot give back what its code holds"
          (let [plain (room-context/ensure-ctx! parent :plain {:sandbox #{}})]
            (is (false? (has-infer? plain parent-ctx)))
            (is (identical? plain (room-context/ensure-ctx! parent :plain {:sandbox #{}})))))
        (testing "a fork of the room keeps them"
          (let [child (reset! child-room (d/fork-room parent {:isolation :ctx}))
                c (:ctx child)
                projected (room-context/fork-ctx! parent child :analyst)]
            (is (some? projected))
            (is (true? (has-infer? projected c))))))
      (finally
        (when-let [child @child-room] (d/discard child))
        (d/close-room! parent)))))

(deftest a-room-joined-agent-has-its-extensions
  (let [room (d/room :ext-joined (ctx/world))
        seen (promise)]
    (try
      (binding [spindel/*world* (:ctx room)]
        (d/join room (llm/llm-agent
                      {:id :analyst
                       :spec {:provider :mock :model "mock"}
                       :sandbox #{:foerster/inference}
                       :run-turn-fn (fn [cctx _]
                                      (deliver seen (has-infer? cctx (:ctx room)))
                                      (chat-context/add-message! cctx {:role :assistant :content "ok"})
                                      :complete)})))
      (let [p (promise)]
        (binding [spindel/*world* (:ctx room)]
          (spindel/task (deliver p (spindel/await (d/ask room :analyst {:content "hi"})))))
        (is (= "ok" (:content (deref p 60000 ::timeout))))
        (is (true? (deref seen 1000 ::timeout)))
        (is (= #{:foerster/inference} (:sandbox (get @(:participants room) :analyst)))
            "the Participant names them for room code outside a turn (scheduled tasks)"))
      (finally
        (room-context/drop-ctx! :ext-joined :analyst)
        (d/close-room! room)))))

(deftest a-rejoined-agent-loses-the-extensions-it-no-longer-names
  (let [room (d/room :ext-rejoined (ctx/world))
        agent (fn [sandbox seen]
                (llm/llm-agent
                 (cond-> {:id :analyst
                          :spec {:provider :mock :model "mock"}
                          :run-turn-fn (fn [cctx _]
                                         (deliver seen (has-infer? cctx (:ctx room)))
                                         (chat-context/add-message! cctx {:role :assistant :content "ok"})
                                         :complete)}
                   sandbox (assoc :sandbox sandbox))))
        ask! (fn []
               (let [p (promise)]
                 (binding [spindel/*world* (:ctx room)]
                   (spindel/task (deliver p (spindel/await (d/ask room :analyst {:content "hi"})))))
                 (deref p 60000 ::timeout)))]
    (try
      (let [first-seen (promise)
            second-seen (promise)]
        (binding [spindel/*world* (:ctx room)]
          (d/join room (agent #{:foerster/inference} first-seen)))
        (is (= "ok" (:content (ask!))))
        (is (true? (deref first-seen 1000 ::timeout)))
        (binding [spindel/*world* (:ctx room)]
          (d/leave room :analyst)
          (d/join room (agent nil second-seen)))
        (is (= "ok" (:content (ask!))))
        (is (false? (deref second-seen 1000 ::timeout))
            "the cached interpreter of the first agent is not reused"))
      (finally
        (room-context/drop-ctx! :ext-rejoined :analyst)
        (d/close-room! room)))))

(deftest a-failed-installation-leaves-no-context-behind
  (let [registry @#'extensions/registry
        installs (atom 0)
        ctx (ctx/world)
        room (d/make-room {:id :ext-failing :ctx ctx :store (mem/make)})]
    (extensions/register! :test/flaky
                          {:version 1
                           :install (fn [sci-ctx _]
                                      (swap! installs inc)
                                      (sci/add-namespace! sci-ctx 'flaky-ext {'marker 1})
                                      (when (= 1 @installs)
                                        (throw (ex-info "installer failed part way" {}))))})
    (try
      (room-context/ensure-ctx! room :analyst {:budget-dollars 1.0})
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"part way"
                            (room-context/ensure-ctx! room :analyst {:sandbox #{:test/flaky}})))
      (is (nil? (room-context/lookup :ext-failing :analyst)) "the partly installed context is dropped")
      (let [rebuilt (room-context/ensure-ctx! room :analyst {:sandbox #{:test/flaky}})]
        (is (= 2 @installs) "the next call installs again")
        (is (true? (:value (sandbox/eval-code (chat-context/sci-context-in rebuilt ctx)
                                              "(some? (find-ns 'flaky-ext))"
                                              :execution-context ctx :timeout-ms 30000)))))
      (finally
        (swap! registry dissoc :test/flaky)
        (d/close-room! room)))))

(defn- scheduled-has-infer?
  "Fire a code schedule for `aid` in `room` the way the scheduler does and
   whether its code saw foerster's namespaces. `before-ctx`, when given, runs
   after the task started and before it takes its context."
  [room aid & [before-ctx]]
  (let [ensure-ctx! room-context/ensure-ctx!]
    (with-redefs [room-context/ensure-ctx! (fn [& args]
                                             (when before-ctx (before-ctx))
                                             (apply ensure-ctx! args))]
      (binding [spindel/*world* (:ctx room)]
        (spindel/value (#'scheduler/code-task! room aid {:schedule/code "(some? (find-ns 'infer))"})))
      (let [text (:content (last (d/log room)))]
        (cond (re-find #"→ true" (str text)) true
              (re-find #"→ false" (str text)) false
              :else text)))))

(deftest a-schedule-fired-by-a-task-evaluates-off-the-engine
  (let [room (d/room :ext-scheduled-drain (ctx/world))]
    (try
      (binding [spindel/*world* (:ctx room)]
        (d/join room (llm/llm-agent {:id :analyst :spec {:provider :mock :model "mock"}}))
        (spindel/value (spindel/task
                        (spindel/await (#'scheduler/code-task!
                                        room :analyst
                                        {:schedule/code "(require '[org.replikativ.spindel.core :refer [task]]) @(task (+ 1 2))"})))))
      (is (re-find #"→ 3" (str (:content (last (d/log room))))))
      (finally (d/close-room! room)))))

(defn- plain-agent [] (llm/llm-agent {:id :analyst :spec {:provider :mock :model "mock"}}))
(defn- inference-agent []
  (llm/llm-agent {:id :analyst :spec {:provider :mock :model "mock"} :sandbox #{:foerster/inference}}))

(deftest a-schedule-runs-with-the-extensions-the-participant-declares
  (let [room (d/room :ext-scheduled (ctx/world))]
    (try
      (binding [spindel/*world* (:ctx room)]
        (d/join room (inference-agent)))
      (is (true? (scheduled-has-infer? room :analyst)))
      (testing "after a rejoin without them, before the agent's first turn"
        (binding [spindel/*world* (:ctx room)]
          (d/leave room :analyst)
          (d/join room (plain-agent)))
        (is (false? (scheduled-has-infer? room :analyst))))
      (finally
        (room-context/drop-ctx! :ext-scheduled :analyst)
        (d/close-room! room)))))

(deftest a-schedule-reads-the-declaration-when-it-takes-the-context
  ;; the task starts while the agent declares inference; the agent rejoins
  ;; without it before the task takes its context
  (let [room (d/room :ext-scheduled-race (ctx/world))]
    (try
      (binding [spindel/*world* (:ctx room)]
        (d/join room (inference-agent)))
      (room-context/ensure-ctx! room :analyst {:sandbox #{:foerster/inference}})
      (is (false? (scheduled-has-infer?
                   room :analyst
                   (fn []
                     (binding [spindel/*world* (:ctx room)]
                       (d/leave room :analyst)
                       (d/join room (plain-agent)))))))
      (finally
        (room-context/drop-ctx! :ext-scheduled-race :analyst)
        (d/close-room! room)))))

(deftest a-context-rebuilt-by-a-schedule-gets-the-agents-prompt-on-its-next-turn
  (let [room (d/room :ext-prompt (ctx/world))
        system (fn [cctx] (mapv :message/content
                                (filter #(= :system (:message/role %)) (chat-context/get-messages cctx))))]
    (try
      (room-context/ensure-ctx! room :analyst {:system-prompt "be an analyst" :sandbox #{:foerster/inference}})
      (binding [spindel/*world* (:ctx room)]
        (d/join room (plain-agent)))
      (let [scheduled (room-context/ensure-ctx! room :analyst {:sandbox :participant})]
        (is (false? (has-infer? scheduled (:ctx room))))
        (is (= [] (system scheduled)) "the schedule names no prompt"))
      (let [turn (room-context/ensure-ctx! room :analyst {:system-prompt "be an analyst" :sandbox #{}})]
        (is (= ["be an analyst"] (system turn)))
        (is (= :system (:message/role (first (chat-context/get-messages turn)))) "it opens the conversation")
        (is (= ["be an analyst"] (system (room-context/ensure-ctx! room :analyst {:system-prompt "be an analyst" :sandbox #{}})))
            "once"))
      (finally
        (room-context/drop-ctx! :ext-prompt :analyst)
        (d/close-room! room)))))
