(ns dvergr.ops-evaluation-test
  "The evaluation read model in `dvergr.ops`: Runs, Attempts and Scorecards as
   the plain data every binding (MCP, web) renders — checked against a real
   certified experiment."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.agent.environment :as environment-def]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.spend :as spend]
            [dvergr.discourse :as d]
            [dvergr.ops :as ops]
            [dvergr.room.registry :as rreg]
            [dvergr.room.store.memory :as memory]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.runtime.ctx :as rctx]))

(def ^:private exact-evaluator
  (evaluation/make-evaluator
   {:id :ops-test/exact :version 1 :basis "ops-evaluation-test:v1"
    :observe (fn [{:keys [default]}] default)
    :verify (fn [definition evidence]
              (let [ok? (= (:environment/task definition) (:result evidence))]
                {:checks {:exact? ok?} :reward (if ok? 1.0 0.0)}))}))

(defn- environment [id task]
  (environment-def/make-environment
   {:id id :task task
    :verifier {:id :ops-test/exact :version 1 :basis "ops-evaluation-test:v1"}
    :limits {:timeout-ms 2000 :cancel-timeout-ms 1000}
    :world {:isolation :ctx :settlement :discard}}))

(deftest workflow-model-rewards-exclude-host-faults
  (let [row (fn [model kind reward]
              {:attempt {:attempt/receipt {:attempt/model model :attempt/status :failed
                                           :attempt/reward reward
                                           :attempt/metrics {:failure {:kind kind}}}}})
        rows [(row "mixed" :model 0.0) (row "mixed" :infrastructure 1.0)
              (row "offline" :infrastructure 0.0)]
        models (with-redefs-fn {#'ops/wallet-data (constantly nil)}
                 #(:by-model (@#'ops/workflow-result nil {} "fixture" rows)))
        counts (juxt :attempts :verdicts :faults :completed :mean-reward)]
    (is (= {"mixed" [2 1 1 0 0.0] "offline" [1 0 1 0 nil]}
           (into {} (map (juxt :model counts)) models)))))

(deftest model-breakdowns-never-present-folded-partial-usage-as-complete
  (let [leaf {:microdollars 10 :priced? true :tokens {:input 5 :output 1}}
        known (assoc leaf :by-model {"m" leaf})
        unreported {:microdollars 0 :priced? false :tokens {}}]
    (doseq [unknown [(assoc unreported :by-model {})
                     (assoc unreported :by-model {"m" unreported})]]
      (let [raw [known unknown]
            data (@#'ops/spend-data (spend/total raw) raw)]
        (is (nil? (:microdollars data)))
        (is (false? (:usage-reported? data)))
        (is (false? (:model-attribution-complete? data)))
        (is (= {} (:by-model data)))))
    (let [other (assoc leaf :tokens {:input 3} :by-model {"m" (assoc leaf :tokens {:input 3})})
          data (@#'ops/spend-data (spend/total [known other]) [known other])]
      (is (false? (:usage-reported? data)))
      (is (= {} (:by-model data)))))
  (testing "missing model attribution stays incomplete even when billed cost is zero"
    (doseq [extra [{:notional-microdollars 100}
                   {:tokens {:input 0 :output 0 :reasoning 7}}
                   {:tokens {:input 0 :output 0 :cache-read 3}}]]
      (let [recorded (merge {:microdollars 0 :priced? true
                             :tokens {:input 0 :output 0} :by-model {}} extra)
            data (@#'ops/spend-data recorded)]
        (is (= 0 (:microdollars data)))
        (is (= (get extra :notional-microdollars 0) (:notional-microdollars data)))
        (is (false? (:model-attribution-complete? data)))
        (is (= {} (:by-model data)))))))

(deftest unreported-spend-is-unknown-without-changing-certified-scorecard-identities
  (let [team (-> (roster/make-roster {:id :ops-test/unknown-team})
                 (roster/make-agent {:id :alpha :program {:kind :echo}}))
        evaluator (evaluation/make-evaluator
                   {:id :ops-test/exact :version 1 :basis "ops-evaluation-test:v1"
                    :observe (fn [{:keys [default]}]
                               (assoc default :spend {:microdollars 0 :tokens {} :by-model {} :priced? false}))
                    :verify (fn [_ _] {:checks {:exact? true} :reward 1.0})})
        definition (experiment/make-experiment
                    {:id :ops-test/unknown
                     :dataset (experiment/make-dataset {:id :ops-test/unknown-tasks
                                                        :environments [(environment :ops-test/unknown-task "task")]})
                     :candidates [(roster/agent team :alpha)]})
        room (d/make-room {:id :ops-evaluation-unknown :ctx (rctx/world) :store (memory/make)})]
    (try
      (binding [spindel/*world* (:ctx room)]
        (rreg/register! room)
        (let [{:keys [scorecard]} (spindel/value (experiment/run room team definition {(:ref evaluator) evaluator}))
              original-id (:scorecard/content-id scorecard)
              original-summary (:scorecard/summary scorecard)
              detail (@#'ops/scorecard-data scorecard)
              row (first (:leaderboard detail))
              progress (experiment/progress room)]
          (is (some? original-id))
          (is (= 0 (get-in original-summary [0 :microdollars-per-attempt])) "historical canonical summary is not rewritten")
          (is (nil? (:microdollars-per-attempt row)))
          (is (nil? (:microdollars-per-pass row)))
          (is (nil? (:notional-microdollars-per-attempt row)))
          (is (false? (get-in row [:spend :priced?])))
          (is (false? (get-in row [:spend :usage-reported?])))
          (is (nil? (:microdollars progress)))
          (is (= 1 (:unpriced-attempts progress)))
          (is (nil? (get-in progress [:experiments 0 :candidates 0 :microdollars])))
          (is (= scorecard (experiment/validate-scorecard scorecard)))
          (is (= original-id (:scorecard/content-id scorecard)))
          (is (= original-summary (:scorecard/summary scorecard)))))
      (finally (d/close-room! room)))))

(deftest runs-attempts-and-scorecards-are-readable-through-the-ops-spec
  (let [team (-> (roster/make-roster {:id :ops-test/team})
                 (roster/make-agent {:id :alpha :program {:kind :echo}}))
        definition (experiment/make-experiment
                    {:id :ops-test/exp
                     :dataset (experiment/make-dataset
                               {:id :ops-test/tasks
                                :environments [(environment :ops-test/t1 {:value 1})
                                               (environment :ops-test/t2 {:value 2})]})
                     :candidates [(roster/agent team :alpha)]
                     :repetitions 1})
        room (d/make-room {:id :ops-evaluation-test :ctx (rctx/world) :store (memory/make)})
        daemon {:execution-ctx (:ctx room)}]
    (try
      (binding [spindel/*world* (:ctx room)]
        (rreg/register! room)
        (let [{:keys [scorecard]} (spindel/value (experiment/run room team definition
                                                                 {(:ref exact-evaluator) exact-evaluator}
                                                                 {:parallelism 1}))]
          (is (some? scorecard))
          (testing "the spec classifies the read model as reads, named for every binding"
            (doseq [op [:run/list :run/detail :attempt/list :attempt/detail
                        :scorecard/list :scorecard/detail]]
              (is (= :read (:kind (ops/specification op))) (str op))
              (is (string? (ops/op->name op)))))
          (testing "attempts are leaderboard rows with a bill"
            (let [rows (ops/invoke daemon dvergr.principal/local-principal :attempt/list {:room "ops-evaluation-test"})]
              (is (= 2 (count rows)))
              (doseq [row rows]
                (is (= "alpha" (:agent row)))
                (is (= "completed" (:status row)))
                (is (= 1.0 (:reward row)))
                (is (= {:exact? true} (:checks row)))
                (is (= "trusted" (:verifier-trust row)))
                (is (map? (:spend row)))
                (is (number? (:dollars (:spend row))))
                (is (not (contains? row :evidence)) "list rows carry no evidence"))
              (let [one (ops/invoke daemon dvergr.principal/local-principal :attempt/detail
                                    {:room "ops-evaluation-test" :id (:id (first rows)) :view "full"})
                    narrow (ops/invoke daemon dvergr.principal/local-principal :attempt/detail
                                       {:room "ops-evaluation-test" :id (:id (first rows))})]
                (is (= (:id (first rows)) (:id one) (:attempt narrow)))
                (is (contains? one :evidence) "the full detail carries the evidence")
                (is (= "narrow" (:view narrow)) "a detail is narrow unless asked for full")
                (is (not (contains? narrow :evidence))))
              (is (= 1 (count (ops/invoke daemon dvergr.principal/local-principal :attempt/list
                                          {:room "ops-evaluation-test" :environment "ops-test/t1"}))))))
          (testing "runs are listed and readable one by one"
            (let [runs (ops/invoke daemon dvergr.principal/local-principal :run/list {:room "ops-evaluation-test"})]
              (is (<= 2 (count runs)))
              (is (every? #(and (string? (:id %)) (string? (:status %))) runs))
              (is (= (:id (first runs))
                     (:id (ops/invoke daemon dvergr.principal/local-principal :run/detail {:room "ops-evaluation-test" :id (:id (first runs))}))))))
          (testing "a scorecard is a leaderboard"
            (let [[sc :as scs] (ops/invoke daemon dvergr.principal/local-principal :scorecard/list {:room "ops-evaluation-test"})]
              (is (= 1 (count scs)))
              (is (= "ops-test/exp" (get-in sc [:experiment :id])))
              (is (= 2 (:cells sc)))
              (is (= [{:candidate "alpha" :attempts 2 :passed 2}]
                     (mapv #(select-keys % [:candidate :attempts :passed]) (:leaderboard sc))))
              (is (= 1.0 (:pass-rate (first (:leaderboard sc)))))
              (let [[lo hi] (:pass-rate-interval (first (:leaderboard sc)))]
                (is (< 0.3 lo 0.9) "two passes of two: a wide range")
                (is (= 1.0 hi)))
              (is (= [1.0 1.0] (:reward-interval (first (:leaderboard sc)))))
              (is (map? (:spend (first (:leaderboard sc)))))
              (is (not (contains? sc :entries)))
              (let [full (ops/invoke daemon dvergr.principal/local-principal :scorecard/detail {:room "ops-evaluation-test" :id (:id sc)})]
                (is (= 2 (count (:entries full))))
                (is (every? :passed? (:entries full)))
                (is (= {"alpha" {"exact?" 1.0}} (:check-rates full)) "each check's pass rate"))))))
      (finally
        (d/close-room! room)))))

(deftest a-cheaper-model-against-the-baseline
  (let [comparison @#'ops/comparison
        env (fn [i] {:environment/content-id (keyword (str "env" i))})
        entries (vec (concat (for [i (range 4)] {:candidate/id :big :environment (env i) :reward 1.0})
                             (for [i (range 4)] {:candidate/id :small :environment (env i) :reward (if (= i 3) 0.5 1.0)})))
        rows [{:candidate "big" :attempts 4 :passed 4 :microdollars-per-pass 400000
               :notional-microdollars-per-attempt 400000}
              {:candidate "small" :attempts 4 :passed 3 :microdollars-per-pass 40000
               :notional-microdollars-per-attempt 30000}]
        {:keys [baseline candidates]} (comparison entries rows nil)
        [small] candidates]
    (is (= "big" baseline) "the top of the leaderboard by default")
    (is (= "small" (:candidate small)))
    (is (< 0.0 (:p-pass-rate-higher small) 0.5) "one fail in four: probably, not surely, worse")
    (is (< (:p-pass-rate-higher small) (:p-pass-rate-no-worse small)))
    (is (= 4 (:paired-worlds small)))
    (is (= -0.125 (:reward-difference small)))
    (is (= 360000 (:microdollars-per-pass-saved small)) "a pass costs a tenth")
    (is (= 0.1 (:cost-per-pass-ratio small)))
    (is (= 0.075 (:notional-cost-ratio small)) "at list price per attempt: defined even when nothing passes")
    (is (= ["big"] (mapv :candidate (:candidates (comparison entries rows "small")))) "any baseline")
    (is (nil? (comparison entries rows "nobody")))))

(deftest a-check-rate-counts-the-attempts-that-have-the-check
  ;; two real corpora: each Attempt has its own corpus's checks
  (let [check-rates @#'ops/check-rates
        attempts {1 {:attempt/receipt {:attempt/checks {:fact/a true :fact/b false}}}
                  2 {:attempt/receipt {:attempt/checks {:fact/c true :fact/b true}}}}
        entries [{:candidate/id :m :attempt/id 1} {:candidate/id :m :attempt/id 2}]]
    (is (= {"m" {"fact/a" 1.0 "fact/b" 0.5 "fact/c" 1.0}}
           (check-rates entries attempts)))))

(deftest scorecard-detail-pairs-the-candidates
  (let [scorecard-data @#'ops/scorecard-data
        env (fn [i] {:environment/content-id (keyword (str "env" i))})
        entry (fn [c i passed?] {:candidate/id c :environment (env i) :repetition 0 :attempt/id (keyword (str (name c) i))
                                 :reward (if passed? 1.0 0.0) :passed? passed?})
        entries (vec (concat (for [i (range 10)] (entry :big i true))
                             (for [i (range 10)] (entry :small i (< i 3)))))
        summary (for [c [:big :small]
                      :let [es (filter #(= c (:candidate/id %)) entries)]]
                  {:candidate/id c :attempt-count 10 :passed-count (count (filter :passed? es))
                   :reward-mean (/ (reduce + (map :reward es)) 10.0)})
        sc {:scorecard/experiment {} :scorecard/entries entries :scorecard/summary summary}
        ;; one of small's cells faulted: its case leaves the pair
        attempts (assoc (into {} (map (fn [e] [(:attempt/id e) {:attempt/receipt {:attempt/status :completed}}])) entries)
                        :small9 {:attempt/receipt {:attempt/status :failed :attempt/metrics {:failure {:kind :transport}}}})
        {:keys [paired]} (scorecard-data sc {:compare? true :load-attempt #(get attempts %)})
        [c] (:comparisons paired)]
    (is (= "all-pairs" (:policy paired)))
    (is (= ["big" "small"] ((juxt :a :b) c)))
    (is (= [9 1 6 0 "a-better"] ((juxt :cases :excluded-cases :a-only :b-only :verdict) c)) "6 against 0: p = 0.031")
    (is (= "against-baseline" (:policy (:paired (scorecard-data sc {:compare? true :baseline "big"})))))))
