(ns dvergr.agent.sci-program-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.agent.authority :as authority]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.program :as program]
            [dvergr.agent.program-test :as fixtures]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.agent.sci-program :as source]
            [dvergr.agent.world :as world]
            [dvergr.catalog.workspace :as workspace]
            [dvergr.discourse :as discourse]
            [dvergr.resource :as resource]
            [dvergr.room.registry :as registry]
            [dvergr.room.store.memory :as memory]
            [dvergr.sandbox :as sandbox]
            [dvergr.substrate.git :as git]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.test-support :as ts]
            [dvergr.test-world :as tw]
            [org.replikativ.spindel.core :as spindel]
            [sci.core :as sci]))

(defn definition
  "A pinned SCI program running `body`. Its `:timeout-ms` is the Run's
   deadline: generous, since these tests check ownership, grants and
   settlement, not speed, and a loaded machine must not cancel them (a test
   of the deadline itself sets its own)."
  [body]
  {:kind :sci :source (str "(ns example.program)\n" body)
   :entrypoint 'example.program/main :args [] :timeout-ms 60000})

(defn execute [body & [args]]
  (source/execute! (sandbox/create-base-ctx)
                   (cond-> (definition body) args (assoc :args args)) :task (fn [])))

(defn team [program]
  (roster/make-agent (roster/make-roster)
                     {:id :coordinator :tools #{} :sandbox #{} :program program}))

(def policy {:tools #{} :sandboxes #{#{}} :providers #{}
             :program-kinds #{:sci :echo :scripted} :max-attempts 2 :max-parallelism 1})

(deftest source-contract-is-portable-bounded-and-closed
  (let [good (definition "(defn main [task & args] [task args])")]
    (is (= good (source/validate! good)))
    (doseq [bad [(assoc good :entrypoint 'main) (dissoc good :source)
                 (assoc good :source " ") (assoc good :timeout-ms 0)
                 (assoc good :timeout-ms 600001) (assoc good :unknown true)
                 (assoc good :args [(atom 1)])
                 (assoc good :args [(apply str (repeat 262144 "x"))])
                 (assoc good :args [(nth (iterate vector 0) 70)])
                 (assoc good :source (apply str (repeat 33000 "🦋")))]]
      (is (thrown? clojure.lang.ExceptionInfo (source/validate! bad))))))

(deftest direct-evaluation-keeps-actual-data-and-bounds-lazy-values
  (is (= [:task [1 2]] (:value (execute "(defn main [task & args] [task (vec args)])" [1 2]))))
  (is (= [1 2 3] (:value (execute "(defn main [_] (map inc [0 1 2]))"))))
  (doseq [body ["(defn main [_] (fn [] :opaque))"
                "(defn main [_] (atom 1))"
                "(defn main [_] (repeat :unbounded))"]]
    (is (thrown? Exception (execute body))))
  (is (nil? (:value (execute "(defn main [_] nil)"))))
  (is (false? (:value (execute "(defn main [_] false)")))))

(deftest diagnostics-are-bounded-and-the-limit-cannot-be-swallowed
  (is (= "hello\n" (:stdout (execute "(defn main [_] (println \"hello\") :ok)"))))
  (is (thrown? Exception
               (execute "(defn main [_] (try (dotimes [_ 20000] (print \"x\")) (catch Throwable _ :caught)))"))))

(deftest map-byte-accounting-includes-encoded-separators
  (is (= 15 (count (pr-str {1 1 2 2 3 3}))))
  (with-redefs [source/max-value-bytes 14]
    (is (thrown? clojure.lang.ExceptionInfo (source/portable-value! {1 1 2 2 3 3})))))

(deftest portable-data-does-not-retain-a-mutable-number-handle
  (is (thrown? clojure.lang.ExceptionInfo
               (source/portable-value! (java.util.concurrent.atomic.AtomicLong. 1))))
  (is (= [1 1.5 1/2 1M 1N] (source/portable-value! [1 1.5 1/2 1M 1N]))))

(deftest input-data-is-never-reparsed-as-executable-source
  (let [evil (symbol "x) (throw (ex-info \"injected\" {})) (quote x")
        task {:symbol evil :keyword (keyword "x) (throw :injected)")}
        code (assoc (definition "(defn main [task arg] [task arg])") :args [task])
        result (source/execute! (sandbox/create-base-ctx) code task (fn []))]
    (is (= [task task] (:value result))))
  (is (thrown? clojure.lang.ExceptionInfo
               (source/execute! (sandbox/create-base-ctx)
                                (definition "(defn main [task] task)")
                                (vec (repeat 10001 :large)) (fn [])))))

(deftest old-restrictive-policies-do-not-admit-a-new-interpreter
  (let [agent (roster/agent (team (definition "(defn main [task] task)")) :coordinator)]
    (is (thrown? clojure.lang.ExceptionInfo
                 (authority/check-agent! agent {:delegation-policy (dissoc policy :program-kinds)})))
    (is (= agent (authority/check-agent! agent {:delegation-policy policy})))
    (is (thrown? clojure.lang.ExceptionInfo
                 (authority/validate-policy! (assoc policy :program-kinds #{:native}))))))

(deftest source-entrypoint-args-and-policy-change-input-identity
  (let [agent (roster/agent (team (definition "(defn main [task] task)")) :coordinator)
        input #(program/inputs-id (program/run-inputs % nil {:delegation-policy policy}))]
    (is (uuid? (input agent)))
    (doseq [changed [(assoc-in agent [:agent/program :source] "(ns example.program)(defn main [_] 2)")
                     (assoc-in agent [:agent/program :entrypoint] 'example.program/other)
                     (assoc-in agent [:agent/program :args] [1])
                     (assoc-in agent [:agent/program :timeout-ms] 9000)]]
      (is (not= (input agent) (input changed))))
    (is (not= (input agent)
              (program/inputs-id
               (program/run-inputs agent nil {:delegation-policy (assoc policy :program-kinds #{:sci})}))))))

(deftest a-real-sci-run-needs-no-model-and-records-its-inputs
  (let [room (discourse/make-room {:id :sci-value-test :ctx (rctx/world) :store (memory/make)})]
    (try
      (spindel/with-world (:ctx room)
        (registry/register! room)
        (doseq [value [nil false :dvergr.agent.program/sci-timeout {:answer 42}]]
          (let [result @(program/hire! room
                                       (team (definition "(defn main [task] task)"))
                                       :coordinator {:task value :settlement :discard})]
            (is (= :completed (:run/status result)))
            (is (= value (:run/value result)))
            (is (uuid? (get-in result [:run/metrics :inputs-id]))))))
      (finally (discourse/close-room! room)))))

(deftest a-stored-program-with-a-retired-spelling-fails-and-runs-nothing
  (testing "direct evaluation rejects the source before its first form"
    (let [ctx (sandbox/create-base-ctx)]
      (doseq [[body use] [["(def ran? true) (require '[org.replikativ.spindel.spin.cps :refer [spin]]) (defn main [t] @(spin t))"
                           "org.replikativ.spindel.core/task"]
                          ["(def ran? true) (require '[spindel.comb :as comb]) (defn main [_] @(comb/sleep 1 :late))"
                           "spindel.comb/timer"]]]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo (re-pattern (str "use \\Q" use "\\E"))
                              (source/execute! ctx (definition body) :task (fn []))))
        (is (nil? (sci/eval-string* ctx "(find-ns 'example.program)"))))))
  (testing "a hired Run of the stored revision fails with the current name; a re-authored one runs"
    (let [room (discourse/make-room {:id :sci-retired-test :ctx (rctx/world) :store (memory/make)})
          stored (definition (str "(require '[org.replikativ.spindel.effects.await :refer [await]])\n"
                                  "(defn main [task] (await task))"))
          revised (definition (str "(require '[org.replikativ.spindel.core :refer [task await]])\n"
                                   "(defn main [t] @(task (await (task t))))"))]
      (try
        (spindel/with-world (:ctx room)
          (registry/register! room)
          (let [failed @(program/hire! room (team stored) :coordinator {:task :work :settlement :discard})]
            (is (= :failed (:run/status failed)))
            (is (str/includes? (pr-str (:run/error failed)) "use org.replikativ.spindel.core/await")
                (pr-str (select-keys failed [:run/error :run/reason]))))
          (let [result @(program/hire! room (team revised) :coordinator {:task :work :settlement :discard})]
            (is (= :completed (:run/status result)) (pr-str (select-keys result [:run/error :run/reason])))
            (is (= :work (:run/value result)))))
        (finally (discourse/close-room! room))))))

(deftest sci-programs-hire-sci-children-under-the-same-scope
  (let [room (discourse/make-room {:id :sci-recursive-test :ctx (rctx/world) :store (memory/make)})
        child (definition "(defn main [task n] {:child task :n n})")
        parent (definition
                 (str "(require '[dvergr.agent :as agent])\n"
                      "(defn main [task] (let [team (agent/make-agent (agent/roster) '"
                      (pr-str {:id :child :program (assoc child :args [7]) :tools #{} :sandbox #{}})
                      ") handle (agent/hire! team :child {:task task :role :worker :settlement :discard})"
                      " result @(agent/result-spin handle)] (:run/value result)))"))]
    (try
      (spindel/with-world (:ctx room)
        (registry/register! room)
        (let [h (program/hire-in! room room (team parent) :coordinator {:task :work :settlement :discard}
                                  {:delegation-policy policy})
              result @h
              children (filter :run/parent (run/runs room))]
          (is (= :completed (:run/status result)) (pr-str (select-keys result [:run/error :run/reason])))
          (is (= {:child :work :n 7} (:run/value result)))
          (is (= 1 (count children)))
          (is (= :worker (:run/role (first children))))
          (is (= :discarded (:run/settlement-status (first children))))
          (is (contains? (:run/caused-by (run/run room (program/run-id h))) (:run/id (first children))))))
      (finally (discourse/close-room! room)))))

(deftest program-kind-refusal-precedes-world-or-wallet-admission
  (let [room (discourse/make-room {:id :sci-refusal-test :ctx (rctx/world) :store (memory/make)})]
    (try
      (spindel/with-world (:ctx room)
        (with-redefs [world/open! (fn [& _] (throw (ex-info "unexpected world admission" {})))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"exceeds"
                                (program/hire-in! room room
                                                  (team (definition "(defn main [task] task)"))
                                                  :coordinator {:task nil}
                                                  {:delegation-policy (dissoc policy :program-kinds)}))))
        (is (empty? (run/runs room))))
      (finally (discourse/close-room! room)))))

(deftest a-funded-sci-driver-owns-a-child-experiment-and-returns-the-grant
  (let [[room conn] (#'fixtures/resource-test-room :sci-child-experiment-test)
        resources {"microUSD" 100M "model-dispatch" 2M}
        scorer (evaluation/make-evaluator
                {:id :sci/total :version 1
                 :observe (fn [{:keys [default]}] default)
                 :verify (fn [env evidence]
                           (let [task (:environment/task env)
                                 correct? (= (* (:units task) (:price task)) (:result evidence))]
                             {:checks {:total? correct?} :reward (if correct? 1.0 0.0)}))})
        code (definition
               "(require '[dvergr.agent :as agent])
                (defn main [seed]
                  (let [task {:units (inc (:base seed)) :price 7}
                        worker {:kind :sci :source (str \"(ns worker) (defn main [row] (* \"
                                                       \"(\" (:quantity seed) \" row) (\" (:rate seed) \" row)))\")
                                :entrypoint 'worker/main :args [] :timeout-ms 60000}
                        team (-> (agent/roster)
                                 (agent/make-agent {:id :echo :tools #{} :sandbox #{} :program {:kind :echo}})
                                 (agent/make-agent {:id :worker :tools #{} :sandbox #{} :program worker}))
                        env (agent/environment {:id :sci/env :task task :verifier {:id :sci/total :version 1}
                                               :world {:isolation :ctx :settlement :discard
                                                       :resources {\"microUSD\" 20M \"model-dispatch\" 1M}}})
                        exp (agent/experiment {:id :sci/experiment :dataset (agent/dataset {:id :sci/data :environments [env]})
                                               :candidates [(agent/lookup team :echo) (agent/lookup team :worker)] :repetitions 1})
                        result @(agent/run-experiment! team exp {:resources {\"microUSD\" 40M \"model-dispatch\" 2M}})]
                    {:status (:status result) :entries (count (get-in result [:scorecard :scorecard/entries]))
                     :scores (into {} (map (juxt :candidate/id :reward-mean)
                                            (get-in result [:scorecard :scorecard/summary])))
                     :winner (:candidate/id (apply max-key :reward-mean (get-in result [:scorecard :scorecard/summary])))
                     :job (:job result)}))")]
    (try
      (spindel/with-world (:ctx room)
        (registry/register! room)
        (resource/install-unit! room {:symbol "model-dispatch" :name "Dispatches" :precision 0})
        (ts/mint! room {:id (random-uuid) :resources resources})
        (let [h (program/hire-in! room room (team code) :coordinator
                                  {:task {:base 5 :quantity :units :rate :price} :resources resources :settlement :discard}
                                  {:delegation-policy policy
                                   :experiment-capabilities {:evaluators {(evaluation/evaluator-ref scorer) scorer}
                                                             :world-setups {}}})
              result @h]
          (is (= :completed (:run/status result)) (pr-str (select-keys result [:run/error])))
          (is (= :completed (get-in result [:run/value :status])))
          (is (= 2 (get-in result [:run/value :entries])))
          (is (= {:echo 0.0 :worker 1.0} (get-in result [:run/value :scores])))
          (is (= :worker (get-in result [:run/value :winner])))
          (is (= resources (resource/balance room)))
          (is (every? #(empty? (resource/run-wallet-balance room (:run/id %))) (run/runs room)))))
      (finally (#'fixtures/close-resource-test-room! room conn)))))

(deftest source-and-files-are-private-to-each-work-world
  (tw/with-room!
    {:id :sci-private-world-test :systems {"room-repo-test" {:type :repo}}}
    (fn [room]
      (let [code (definition "(def private-counter (atom 0)) (defn main [task] (spit \"/out/value.edn\" (pr-str task)) {:count (swap! private-counter inc) :file (slurp \"/out/value.edn\")})")]
        (try
          (spindel/with-world (:ctx room)
            (registry/register! room)
            (workspace/ensure-workspace! room)
            (workspace/seed! room {"/out/value.edn" "trunk"})
            (doseq [task [:one :two]]
              (let [result @(program/hire! room (team code) :coordinator {:task task :settlement :discard})]
                (is (= :completed (:run/status result)))
                (is (= {:count 1 :file (pr-str task)} (:run/value result)))))
            (is (= "trunk" (get (workspace/read-tree room "/out") "/out/value.edn"))))
          (finally (discourse/close-room! room)))))))

(deftest a-caught-timeout-cannot-be-published-as-success
  (let [room (discourse/make-room {:id :sci-timeout-test :ctx (rctx/world) :store (memory/make)})
        code (assoc (definition "(defn main [_] (try (loop [] (recur)) (catch Throwable _ :caught)))")
                    :timeout-ms 500)]
    (try
      (spindel/with-world (:ctx room)
        (registry/register! room)
        (let [handle (program/hire! room (team code) :coordinator {:task nil :settlement :discard})
              result @handle]
          ;; 5d: the program's timeout is the Run's one deadline; a Run its
          ;; deadline stopped ends :cancelled, reason :deadline
          (is (= :cancelled (:run/status result)))
          (is (= :deadline (:run/reason (program/observe room handle))))
          (is (not= :caught (:run/value result)))))
      (finally (discourse/close-room! room)))))

(deftest fatal-source-failure-cancels-its-owned-child-before-settlement
  (let [room (discourse/make-room {:id :sci-failed-parent-test :ctx (rctx/world) :store (memory/make)})
        code (definition
               "(require '[dvergr.agent :as agent])
                (defn main [_]
                  (let [team (agent/make-agent (agent/roster)
                               {:id :slow :tools #{} :sandbox #{} :program {:kind :echo :delay-ms 600000}})]
                    (agent/hire! team :slow {:task :pending :settlement :discard})
                    (throw (ex-info \"source failed\" {}))))")]
    (try
      (spindel/with-world (:ctx room)
        (registry/register! room)
        (let [h (program/hire-in! room room (team code) :coordinator {:task nil :settlement :discard}
                                  {:delegation-policy policy})
              result (deref (future @h) 25000 {:run/status :did-not-quiesce})
              child (first (filter :run/parent (run/runs room)))]
          (is (= :failed (:run/status result)))
          (is (= :cancelled (:run/status child)))
          (is (= :discarded (:run/settlement-status child)))))
      (finally (discourse/close-room! room)))))

(deftest cancellation-retains-the-wallet-until-native-work-acknowledges
  (let [[room conn] (#'fixtures/resource-test-room :sci-physical-cancel-test)
        entered (promise) release (promise) interrupted (promise) checked (promise)
        resources {"microUSD" 100M "model-dispatch" 2M}]
    (try
      (spindel/with-world (:ctx room)
        (registry/register! room)
        (resource/install-unit! room {:symbol "model-dispatch" :name "Dispatches" :precision 0})
        (ts/mint! room {:id (random-uuid) :resources resources})
        (with-redefs [source/execute!
                      (fn [_ _ _ check!]
                        (deliver entered true)
                        (loop []
                          (when-not (try @release (catch InterruptedException _ (deliver interrupted true) false))
                            (recur)))
                        ;; The native wait consumed the worker interrupt.
                        (try (check!) (deliver checked :continued)
                             (catch Exception e (deliver checked :stopped) (throw e)))
                        {:value :late})]
          (let [h (program/hire! room (team (definition "(defn main [_] :unused)"))
                                 :coordinator {:task nil :resources resources :settlement :discard})
                result (future @h)]
            (is (= true (deref entered 10000 :not-entered)))
            (program/cancel! room h)
            (is (= true (deref interrupted 5000 :missing)))
            (is (not (realized? result)))
            (is (every? zero? (vals (resource/balance room))))
            (is (= resources (resource/run-wallet-balance room (program/run-id h))))
            (deliver release true)
            (let [ended (deref result 25000 {})]
              (is (= :cancelled (:run/status ended)))
              (is (= :discarded (:run/settlement-status ended)))
              (is (= :sealed (:run/wallet-closure ended))))
            (is (= :stopped (deref checked 1000 :missing)))
            (is (= resources (resource/balance room))))))
      (finally
        (deliver release true)
        (#'fixtures/close-resource-test-room! room conn)))))

(deftest a-hired-run-cannot-overwrite-the-bare-rooms-physical-files
  (let [room (discourse/make-room {:id :bare-hire :ctx (rctx/world) :store (memory/make)})
        dir (fs/create-temp-dir)
        file (fs/file dir "decision")]
    (try
      (spit file "undecided")
      (with-redefs [git/safe-workspace-root (constantly (str dir))]
        (spindel/with-world (:ctx room)
          (registry/register! room)
          (let [handle (program/hire! room (team (definition "(defn main [_] (spit \"decision\" \"edited\"))"))
                                      :coordinator {:task :repair :settlement :discard})
                result @handle]
            (is (= :failed (:run/status result)))
            (is (str/includes? (str (:run/error result)) "Filesystem operations need a room workspace"))
            (is (= "undecided" (slurp file))))))
      (finally
        (discourse/close-room! room)
        (fs/delete-tree dir)))))

(defn- start-nested-repairs! [room observed]
  (let [scorer (evaluation/make-evaluator
                {:id :repair/alternatives :version 1
                 :observe (fn [{:keys [default]}] default)
                 :verify (fn [_ {:keys [result]}]
                           (swap! observed conj result)
                           (let [ok (and (= #{[:repair "undecided" :rate] [:repair "undecided" :zero]} (set (:alternatives result)))
                                         (= "undecided" (:after result)))]
                             {:checks {:both-alternatives? ok} :reward (if ok 1.0 0.0)}))})
        writer (definition
                 "(defn main [[request edit]]
                   (let [before (slurp \"/decision\")]
                     (spit \"/decision\" (name edit))
                     [request before (keyword (slurp \"/decision\"))]))")
        cell (definition
               (str "(require '[dvergr.agent :as agent]
                             '[org.replikativ.spindel.core :refer [task await]]
                             '[org.replikativ.foerster.effects :refer [sample]] '[dist] '[infer])
                    (defn main [request]
                      (spit \"/decision\" \"undecided\")
                      (let [model (fn [] (task (sample (dist/categorical [[:rate 1.0] [:zero 1.0]]) :id :edit)))
                            post @(task (await (infer/run model {:method :enumerate :max-branches 2 :seed 7})))
                            team (agent/make-agent (agent/roster) '"
                    (pr-str {:id :writer :tools #{} :sandbox #{} :program writer})
                    ")
                            execute (fn [edit]
                                      (let [h (agent/hire! team :writer {:task [request edit] :settlement :discard})
                                            result @(agent/result-spin h)]
                                        (:run/value result)))]
                        {:alternatives (mapv execute (:posterior/values post))
                         :after (slurp \"/decision\")}))"))
        candidate {:id :worker :tools #{} :sandbox #{:foerster/inference} :program cell}
        driver (definition
                 (str "(require '[dvergr.agent :as agent])
                      (defn main [request]
                        (let [team (agent/make-agent (agent/roster) '" (pr-str candidate) ")
                              env (agent/environment {:id :repair/task :task request
                                                      :verifier {:id :repair/alternatives :version 1}
                                                      :world {:isolation :ctx :settlement :discard}})
                              exp (agent/experiment {:id :repair/search
                                                     :dataset (agent/dataset {:id :repair/set :environments [env]})
                                                     :candidates [(agent/lookup team :worker)] :repetitions 1})
                              report @(agent/run-experiment! team exp)]
                          [:resumed (:status report) (:job report)]))"))]
    (registry/register! room)
    (workspace/ensure-workspace! room)
    (program/hire-in! room room (team driver) :coordinator
                      {:task :repair :settlement :discard}
                      {:delegation-policy (update policy :sandboxes conj #{:foerster/inference})
                       :experiment-capabilities {:evaluators {(evaluation/evaluator-ref scorer) scorer}
                                                 :world-setups {}}})))

(deftest nested-experiment-cell-enumerates-repairs-and-returns-to-its-driver
  (tw/with-room!
    {:id :nested-repairs :systems {"room-repo-test" {:type :repo}}}
    (fn [room]
      (let [observed (atom [])]
        (try
          (spindel/with-world (:ctx room)
            (let [handle (start-nested-repairs! room observed)
                  result @handle
                  [marker status job-id] (:run/value result)
                  runs (run/runs room)
                  cells (filter #(= job-id (:run/parent %)) runs)
                  writers (filter #(= (:run/id (first cells)) (:run/parent %)) runs)]
              (is (= :completed (:run/status result)) (pr-str (:run/error result)))
              (is (= [:resumed :completed] [marker status]))
              (is (= [#{[:repair "undecided" :rate] [:repair "undecided" :zero]}] (mapv (comp set :alternatives) @observed)))
              (is (= ["undecided"] (mapv :after @observed)))
              (is (= (program/run-id handle) (:run/parent (run/run room job-id))))
              (is (= 1 (count cells)))
              (is (= 2 (count writers)))
              (is (every? #(= :completed (:run/status %)) runs))
              (is (every? #(= :discarded (:run/settlement-status %)) writers))))
          (finally (discourse/close-room! room)))))))

(deftest cancelling-the-driver-joins-an-edit-inside-its-child-experiment
  (tw/with-room!
    {:id :nested-cancel :systems {"room-repo-test" {:type :repo}}}
    (fn [room]
      (let [entered (promise)
            interrupted (promise)
            release (promise)
            execute! source/execute!]
        (try
          (spindel/with-world (:ctx room)
            (with-redefs [source/execute!
                          (fn [sci-ctx program task check!]
                            (let [result (execute! sci-ctx program task check!)]
                              (when (and (vector? task) (= :repair (first task)))
                                (deliver entered true)
                                (loop []
                                  (when-not (try @release (catch InterruptedException _ (deliver interrupted true) false))
                                    (recur)))
                                (check!))
                              result))]
              (let [handle (start-nested-repairs! room (atom []))
                    ended (future @handle)]
                (is (= true (deref entered 30000 :missing-writer)))
                (let [stop (future (program/cancel! room handle))]
                  (try
                    (is (= true (deref interrupted 10000 :missing-interrupt)))
                    (is (not (realized? ended)))
                    (finally (deliver release true)))
                  (is (= :cancelled (:run/status (deref ended 30000 {}))))
                  (is (not= ::timeout (deref stop 10000 ::timeout)))
                  (let [runs (run/runs room)]
                    (is (= 4 (count runs)) "driver, experiment, cell and one writer")
                    (is (empty? (run/active-runs (:id room))))
                    (is (every? #(= :discarded (:run/settlement-status %))
                                (remove #(= :experiment (:run/kind %)) runs))))))))
          (finally (deliver release true) (discourse/close-room! room)))))))

(deftest evaluate-certifies-one-candidate-as-a-task
  (let [room (discourse/make-room {:id :sci-evaluate-test :ctx (rctx/world) :store (memory/make)})
        scorer (evaluation/make-evaluator
                {:id :sci/exact :version 1
                 :observe (fn [{:keys [default]}] default)
                 :verify (fn [environment evidence]
                           (let [exact? (= (:environment/task environment) (:result evidence))]
                             {:checks {:exact? exact?} :reward (if exact? 1.0 0.0)}))})
        code (definition
               "(require '[dvergr.agent :as agent] '[org.replikativ.spindel.core :as sp])
                (defn main [_]
                  (let [team (-> (agent/roster)
                                 (agent/make-agent {:id :right :program {:kind :scripted :reply 42}})
                                 (agent/make-agent {:id :wrong :program {:kind :scripted :reply 7}})
                                 (agent/make-agent {:id :paid :tools #{} :sandbox #{} :model-policy {:provider :fireworks}
                                                    :program {:kind :llm :max-model-steps 1}}))
                        env (agent/environment {:id :sci/eval :task 42 :verifier {:id :sci/exact :version 1}
                                                :world {:isolation :ctx :settlement :discard}})
                        rs @(sp/task (sp/await-all (mapv #(agent/evaluate team (agent/lookup team %) env)
                                                         [:right :wrong :right])))]
                    {:results (mapv #(select-keys % [:reward :passed? :checks]) rs)
                     :attempts (count (distinct (map :attempt rs)))
                     :paid (let [funded (agent/environment {:id :sci/eval-funded :task 42
                                                            :verifier {:id :sci/exact :version 1}
                                                            :world {:isolation :ctx :settlement :discard
                                                                    :resources {\"microUSD\" 1000000}}})]
                             (try @(agent/evaluate team (agent/lookup team :paid) funded) :ran
                                  (catch Exception e (:type (ex-data e)))))}))")]
    (try
      (spindel/with-world (:ctx room)
        (registry/register! room)
        (let [result (deref (program/hire-in! room room (team code) :coordinator
                                              {:task :work :settlement :discard}
                                              {:delegation-policy (-> policy
                                                                      (update :program-kinds conj :llm)
                                                                      (assoc :providers #{:fireworks}))
                                               :experiment-capabilities {:evaluators {(evaluation/evaluator-ref scorer) scorer}
                                                                         :world-setups {}}})
                            90000 :missing-completion)]
          (is (= :completed (:run/status result)) (pr-str (select-keys result [:run/error])))
          (testing "each call is one certified Attempt; the calls run as tasks a body awaits together"
            (is (= [1.0 0.0 1.0] (mapv :reward (get-in result [:run/value :results]))))
            (is (= [{:exact? true} {:exact? false} {:exact? true}]
                   (mapv :checks (get-in result [:run/value :results]))))
            (is (= 3 (get-in result [:run/value :attempts]))))
          (testing "a candidate that needs funding is refused: run-experiment! funds it"
            (is (= :dvergr.agent.experiment-admission/refused (get-in result [:run/value :paid]))))))
      (finally (discourse/close-room! room)))))

(deftest sci-can-coordinate-a-helper-without-a-model
  (let [room (discourse/make-room {:id :sci-mail :ctx (rctx/world) :store (memory/make)})
        child (definition
                "(require '[dvergr.agent :as a] '[org.replikativ.spindel.core :as sp])
                (defn main [task]
                  (let [q (a/ask-parent! task)
                        progress @(a/message-at 0)
                        answer @(sp/task (sp/await (a/message-at 1)))]
                    (assert (= q (:reply-to answer)))
                    (assert (= \"Working\" (:text progress)))
                    (assert (= answer @(a/message-at 1)))
                    (let [q2 (a/ask-parent! \"Confirm\")
                          again @(a/message-at 2)]
                      (assert (= q2 (:reply-to again)))
                      [(:text answer) (:text again)])))")
        parent (definition
                 "(require '[dvergr.agent :as a] '[org.replikativ.spindel.core :as sp])
                 (defn main [child]
                   (let [team (a/make-agent (a/roster) {:id :counter :tools #{} :sandbox #{} :program child})
                         h (a/hire! team :counter {:task \"Count?\" :settlement :discard})
                         q @(a/message-at 0)]
                     (assert (= (a/run-id h) (:from-run q)))
                     (a/send! h \"Working\")
                     (a/reply! h \"63\" (:question-id q))
                     (let [q2 @(sp/task (sp/await (a/message-at 1)))]
                       (assert (= \"Confirm\" (:text q2)))
                       (a/reply! h \"Confirmed\" (:question-id q2)))
                     (:run/value @(a/result h))))")]
    (try
      (spindel/with-world (:ctx room)
        (registry/register! room)
        (let [handle (program/hire-in! room room (team parent) :coordinator
                                       {:task child :settlement :discard} {:delegation-policy policy})
              result (deref handle 65000 nil)]
          (is (= :completed (:run/status result)) (pr-str (select-keys result [:run/error :run/reason])))
          (is (= ["63" "Confirmed"] (:run/value result)))
          (is (= 1 (count (:run/caused-by (run/run room (program/run-id handle))))))))
      (finally (discourse/close-room! room)))))
