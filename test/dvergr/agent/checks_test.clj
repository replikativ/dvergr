(ns dvergr.agent.checks-test
  "Checks written as data (`:expect`) and the trusted `:checks/expect`
   verifier: each operator, nesting, refusal of a malformed check before any
   Run, the environment's identity, a room's own benchmark in SCI, and a
   candidate that is never given the check."
  (:require [dvergr.test-support :as ts]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [dvergr.agent.checks :as checks]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.evaluators :as evaluators]
            [dvergr.agent.experiment.runner :as runner]
            [dvergr.agent.room-context :as room-context]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.chat.context :as chat]
            [dvergr.ops :as ops]
            [dvergr.principal :as principal]
            [dvergr.discourse :as d]
            [dvergr.model.providers :as providers]
            [dvergr.room.registry :as room-registry]
            [dvergr.room.store :as room-store]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.ns.agent :as agent-ns]
            [dvergr.substrate.paths :as paths]
            [dvergr.system.db :as sdb]
            [org.replikativ.spindel.core :as spindel]))

(use-fixtures :once
  (fn [f]
    (let [prev (paths/home)]
      (paths/set-home! (str (System/getProperty "java.io.tmpdir") "/dvergr-checks-test-" (random-uuid)))
      (sdb/reset-conn!)
      (try (f)
           (finally (sdb/reset-conn!) (paths/set-home! prev))))))

(defn- holds? [check value] (:holds? (checks/evaluate check value)))

(defn- refusal [check]
  (try (checks/validate! check) nil
       (catch clojure.lang.ExceptionInfo e (ex-message e))))

(deftest each-operator-compares-the-value
  (is (holds? {:equals {:a [1 2]}} {:a [1 2]}))
  (is (not (holds? {:equals 1} 1.0)) "= semantics: 1 is not 1.0")
  (is (holds? {:in #{:a :b}} :b))
  (is (holds? {:in [:a :b]} :a) "a vector of choices too")
  (is (not (holds? {:in #{:a}} :c)))
  (is (holds? {:matches "ro+ute"} "rooute"))
  (is (not (holds? {:matches "route"} "a route here")) "the whole string")
  (is (holds? {:matches "(?s).*contract.*"} "the\ncontract\nterms"))
  (is (not (holds? {:matches ".*"} :not-a-string)))
  (is (holds? {:keys {:route {:equals :second} "n" {:in #{1 2}}}} {:route :second "n" 2}))
  (is (not (holds? {:keys {:route {:equals :second}}} [:route :second])) "not a map")
  (is (holds? {:keys {:missing {:equals nil}}} {}) "a missing key's value is nil")
  (is (holds? {:all [{:in #{1 2}} {:not {:equals 2}}]} 1))
  (is (not (holds? {:all [{:in #{1 2}} {:not {:equals 1}}]} 1)))
  (is (holds? {:any [{:equals 3} {:equals 1}]} 1))
  (is (not (holds? {:any [{:equals 3} {:equals 4}]} 1)))
  (is (holds? {:not {:equals 1}} 2)))

(deftest every-clause-is-named-by-its-path
  (let [check {:all [{:keys {:route {:equals :second}}}
                     {:any [{:matches ".*contract.*"} {:not {:in #{:x}}}]}]}
        {:keys [holds? checks]} (checks/evaluate check {:route :first})]
    (is (false? holds?))
    (is (= {:expect false
            :expect/all false
            :expect/all.0.keys false
            :expect/all.0.keys.route.equals false
            :expect/all.1.any true
            :expect/all.1.any.0.matches false
            :expect/all.1.any.1.not true
            :expect/all.1.any.1.not.in false}
           checks))
    (is (= (set (keys checks)) (set (keys (:checks (checks/evaluate check "anything")))))
        "the key set depends only on the check")))

(deftest a-malformed-check-is-refused-naming-where
  (is (re-find #"unknown operator :foo.*operators are" (refusal {:foo 1})))
  (is (re-find #"at \[:all 0 :keys :a\]: unknown operator :bar" (refusal {:all [{:keys {:a {:bar 1}}}]})))
  (is (re-find #"one operator" (refusal {:equals 1 :in #{1}})))
  (is (re-find #"one operator" (refusal :equals)))
  (is (re-find #"does not compile" (refusal {:matches "("})))
  (is (re-find #"regex string" (refusal {:matches 1})))
  (is (re-find #"longer than" (refusal {:matches (apply str (repeat (inc checks/max-pattern-length) "a"))})))
  (is (re-find #"set or a vector" (refusal {:in 1})))
  (is (re-find #"non-empty vector" (refusal {:all []})))
  (is (re-find #"non-empty map" (refusal {:keys {}})))
  (is (re-find #"deeper than" (refusal (reduce (fn [c _] {:not c}) {:equals 1} (range 20)))))
  (is (re-find #"more than 256" (refusal {:any (vec (repeat 300 {:equals 1}))})))
  (is (re-find #"portable" (refusal {:equals (atom 1)}))))

(deftest matching-is-bounded
  (testing "a string longer than the bound fails the clause"
    (is (not (holds? {:matches "a*"} (apply str (repeat (inc checks/max-input-length) "a"))))))
  (testing "catastrophic backtracking ends with the clause failed"
    (let [started (System/nanoTime)]
      (is (not (holds? {:matches "(a+)+b"} (apply str (repeat 5000 "a")))))
      (is (< (/ (- (System/nanoTime) started) 1e6) 10000)))))

(deftest the-verdict-is-completion-and-the-check
  (let [done {:result {:route :second} :trace {:runs [{:run/status :completed}]}}]
    (is (= 1.0 (:reward (checks/verify {:keys {:route {:equals :second}}} done))))
    (is (= 0.0 (:reward (checks/verify {:keys {:route {:equals :first}}} done))))
    (is (true? (get-in (checks/verify {:equals 1} (assoc done :result 1)) [:checks :completed?]))))
  (is (= {:checks {:completed? false :expect false} :reward 0.0}
         (checks/verify {:equals nil} {:result nil :trace {:runs [{:run/status :failed}]}}))
      "a Run that did not complete scores 0, even when its value would pass"))

(defn- env [opts]
  (environment/make-environment
   (merge {:id :route/case :task {:draft "the contract"}
           :verifier {:id :checks/expect :version 1}
           :expect {:equals :second}
           :world {:isolation :ctx :settlement :discard}}
          opts)))

(deftest the-environment-carries-the-check-in-its-identity
  (let [a (env {})
        b (env {:expect {:equals :first}})]
    (is (= {:equals :second} (:environment/expect a)))
    (is (not= (:environment/content-id a) (:environment/content-id b)))
    (is (= a (environment/validate-environment a)) "canonical with :expect")
    (is (thrown? clojure.lang.ExceptionInfo
                 (environment/validate-environment (assoc a :environment/expect {:equals :first})))
        "a changed check no longer matches its content id"))
  (testing "refused at construction"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unknown operator :is"
                          (env {:expect {:is :second}})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"needs the environment's :expect"
                          (environment/make-environment
                           {:id :x :task 1 :verifier {:id :checks/expect :version 1}})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"applied by the :checks/expect verifier"
                          (env {:verifier {:id :workflow/completion :version 1}}))))
  (testing "an environment without :expect keeps its identity"
    (let [plain {:id :x :task 1 :verifier {:id :workflow/completion :version 1}}]
      (is (not (contains? (environment/make-environment plain) :environment/expect))))))

(deftest the-verifier-is-offered-by-default
  (is (some #{{:verifier/id :checks/expect :verifier/version 1}} (:evaluators (evaluators/offered))))
  (is (= evaluators/expect-evaluator (evaluators/evaluator {:verifier/id :checks/expect :verifier/version 1})))
  (is (empty? (:evaluators (evaluators/offered {}))) "an explicit scope names what it offers"))

;; ---------------------------------------------------------------------------
;; In a room's SCI: a benchmark written without host code

(defn- sci-program [body]
  {:kind :sci :source (str "(ns router.program) " body)
   :entrypoint 'router.program/main :args [] :timeout-ms 60000})

(def ^:private always-first (sci-program "(defn main [task] {:route :first})"))
(def ^:private reads-the-draft
  (sci-program "(defn main [task]
                  {:route (if (clojure.string/includes? (:draft task) \"contract\") :second :first)})"))

(defn- with-sci-room
  "`(f room sci-ctx)` with `room`'s SCI session, which may run SCI candidates.
   The caller closes the room."
  [room f]
  (let [sci-ctx (sandbox/fork-for-session (:ctx room))]
    (spindel/with-world (:ctx room) (room-registry/register! room))
    (agent-ns/add-programming-ns! sci-ctx (:id room) (:ctx room)
                                  {:program-kinds #{:echo :scripted :sci}})
    (spindel/with-world (:ctx room) (f room sci-ctx))))

(defn- attempts [room]
  (room-store/-list-attempts (:store room) (room-store/conversation-id room) {}))

(deftest a-room-tells-two-routers-apart-with-a-data-check
  (let [room (d/make-room {:id :checks-routing :ctx (rctx/world) :store (memory/make)})]
    (try
      (with-sci-room
        room
        (fn [room sci-ctx]
          (let [code (str "(require '[dvergr.agent :as agent])
                       (let [team (-> (agent/roster)
                                      (agent/make-agent {:id :v1 :program '" (pr-str always-first) "})
                                      (agent/make-agent {:id :v2 :program '" (pr-str reads-the-draft) "}))
                             env (agent/environment
                                  {:id :route/contract :task {:draft \"Please check the contract terms.\"}
                                   :verifier {:id :checks/expect :version 1}
                                   :expect {:keys {:route {:equals :second}}}
                                   :world {:isolation :ctx :settlement :discard}})
                             exp (agent/experiment {:id :route/exp
                                                    :dataset (agent/dataset {:id :route/set :environments [env]})
                                                    :candidates [(agent/lookup team :v1) (agent/lookup team :v2)]
                                                    :repetitions 1})
                             r @(agent/run-experiment! team exp)]
                         {:offered (agent/offered)
                          :status (:status r)
                          :rewards (into {} (map (juxt :candidate/id :reward)) (get-in r [:scorecard :scorecard/entries]))})")
                r (sandbox/eval-code sci-ctx code)
                v (:value r)]
            (is (:success r) (pr-str (:error r)))
            (is (some #{{:verifier/id :checks/expect :verifier/version 1}} (get-in v [:offered :evaluators])))
            (is (= :completed (:status v)))
            (is (= {:v1 0.0 :v2 1.0} (:rewards v)))
            (is (= #{{:expect false :expect/keys false :expect/keys.route.equals false :completed? true}
                     {:expect true :expect/keys true :expect/keys.route.equals true :completed? true}}
                   (set (map #(get-in % [:attempt/receipt :attempt/checks]) (attempts room))))
                "the Attempts name each clause")
            (testing "a malformed check fails in agent/environment, before any Run"
              (let [runs (count (run/runs room))
                    bad (sandbox/eval-code sci-ctx "(agent/environment {:id :bad :task 1 :verifier {:id :checks/expect :version 1} :expect {:equal 1}})")]
                (is (not (:success bad)))
                (is (re-find #"unknown operator :equal" (str (:error bad))))
                (is (= runs (count (run/runs room)))))))))
      (finally (d/close-room! room)))))

;; ---------------------------------------------------------------------------
;; The candidate is given the task, never the check

(def ^:private secret "SECRET-EXPECT-7f3a")

(def ^:private probe
  ;; everything a candidate program can reach that could hold the environment:
  ;; its arguments, its room's database (where the room keeps the Attempts
  ;; certified before its world was forked), its knowledge base and the
  ;; databases it is offered
  (sci-program
   (str "(require '[datahike.api :as dh])
         (defn- all-datoms [conn]
           (when conn (pr-str (dh/q '[:find ?e ?a ?v :where [?e ?a ?v]] @conn))))
         (defn main [task & args]
           (let [seen (pr-str [task args
                               (try (all-datoms dvergr.room/*room*) (catch Throwable e (ex-message e)))
                               (try (all-datoms dvergr.room/*kb*) (catch Throwable e (ex-message e)))
                               (try (dvergr.room/databases) (catch Throwable e (ex-message e)))])]
             {:task task
              :attempts-seen (try (or (ffirst (dh/q '[:find (count ?e) :where [?e :attempt/id]] @dvergr.room/*room*)) 0)
                                  (catch Exception _ :unavailable))
              :saw-secret? (clojure.string/includes? seen \"" secret "\")}))")))

(deftest a-candidate-program-cannot-read-the-check
  ;; A room of a daemon, as an MCP client's REPL has it: its store is the
  ;; room's messages database, which a candidate's `dvergr.room/*room*` reads
  ;; in its forked world. Two repetitions: the second cells fork after the
  ;; first cells' Attempts (each with its EnvironmentDef) were kept.
  (runner/with-home
    (str (System/getProperty "java.io.tmpdir") "/dvergr-checks-home-" (random-uuid))
    (fn [daemon]
      (ops/invoke daemon principal/local-principal :room/create {:title "checks secret"})
      (let [room (ops/resolve-room daemon "checks-secret")
            sci-ctx (chat/sci-context-in (room-context/ensure-ctx! room :mcp/offload {}) (:ctx room))
            code (str "(require '[dvergr.agent :as agent])
                       (let [team (-> (agent/roster)
                                      (agent/make-agent {:id :echo :program {:kind :echo}})
                                      (agent/make-agent {:id :scripted :program {:kind :scripted :reply :fixed}})
                                      (agent/make-agent {:id :probe :program '" (pr-str probe) "}))
                             env (agent/environment
                                  {:id :secret/case :task {:draft \"plain\"}
                                   :verifier {:id :checks/expect :version 1}
                                   :expect {:any [{:equals \"" secret "\"} {:keys {:saw-secret? {:equals true}}}]}
                                   :world {:isolation :ctx :settlement :discard}})
                             exp (agent/experiment {:id :secret/exp
                                                    :dataset (agent/dataset {:id :secret/set :environments [env]})
                                                    :candidates (mapv #(agent/lookup team %) [:echo :scripted :probe])
                                                    :repetitions 2})]
                         (:status @(agent/run-experiment! team exp)))")
            r (spindel/with-world (:ctx room) (sandbox/eval-code sci-ctx code))
            kept (spindel/with-world (:ctx room) (attempts room))
            results (group-by first (map (juxt #(get-in % [:attempt/receipt :attempt/model])
                                               #(get-in % [:attempt/receipt :attempt/result]))
                                         kept))
            probes (map second (get results "sci"))]
        (is (:success r) (pr-str (:error r)))
        (is (= :completed (:value r)))
        (is (= 6 (count kept)))
        (is (= #{{:draft "plain"}} (set (map second (get results "echo")))) "an echo program is given the task")
        (is (= #{:fixed} (set (map second (get results "scripted")))))
        (is (= 2 (count probes)))
        (is (every? #(= {:draft "plain"} (:task %)) probes) "a SCI program is given the task")
        (is (every? #{:unavailable 0} (map :attempts-seen probes))
            "The control room's earlier Attempts are outside the candidate's world")
        (is (not-any? :saw-secret? probes) "but neither its arguments nor the room's databases hold the check")
        (is (every? #(= 0.0 (get-in % [:attempt/receipt :attempt/reward])) kept))))))

(deftest an-llm-candidate-is-given-the-task-not-the-check
  ;; a store with a ledger: an LLM candidate runs on a grant
  (let [room (d/make-room {:id :checks-llm :ctx (rctx/world) :store (ts/ledger-store :checks-llm)})
        seen (atom [])
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :tools #{}
                                 :model-policy {:provider :test :model "codex-subscription-luna-6"}
                                 :program {:kind :llm :max-model-steps 2 :auto-compact? false}})
        definition (env {:task {:draft "the contract"} :expect {:matches (str ".*" secret ".*")}})]
    (try
      (spindel/with-world (:ctx room)
        (let [r (with-redefs [providers/ensure-initialized! (constantly nil)
                              chat-agent/run-agent-turn!
                              (fn [ctx _]
                                (swap! seen conj (pr-str (chat/get-messages ctx)))
                                (chat/add-message! ctx {:role :assistant :content "routed"})
                                :complete)]
                  (spindel/value (evaluation/evaluate room team :candidate definition evaluators/expect-evaluator
                                                      (ts/granted room team :candidate definition))
                                 30000 ::timeout))]
          (is (not= ::timeout r))
          (is (seq @seen) "the model was asked")
          (is (every? #(str/includes? % "the contract") @seen) "it was given the task")
          (is (not-any? #(str/includes? % secret) @seen) "and never the check")
          (is (= 0.0 (get-in r [:attempt :attempt/receipt :attempt/reward])) (pr-str (keys r)))))
      (finally (d/close-room! room)))))
