(ns dvergr.agent.experiment-test
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.activity :as activity]
            [dvergr.agent.environment :as environment-def]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.observation :as observation]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.discourse :as d]
            [dvergr.model.chat :as model-chat]
            [dvergr.model.providers :as providers]
            [dvergr.room.registry :as registry]
            [dvergr.room.store :as store]
            [dvergr.room.store.memory :as memory]
            [dvergr.rooms.forks :as forks]
            [hasch.core :as hasch]
            [dvergr.runtime.host :as host]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.runtime.ctx :as rctx])
  (:import [java.util.concurrent CountDownLatch TimeUnit]))

(defn- environment
  ([id task] (environment id 1 task))
  ([id version task]
   (environment-def/make-environment
    {:id id
     :version version
     :task task
     :verifier {:id :test/exact :version 1 :basis "experiment-test:v1"}
     ;; Allow cold database admission to finish before testing verifier and
     ;; settlement outcomes. Deadline behavior has dedicated evaluation tests.
     :limits {:timeout-ms 10000 :cancel-timeout-ms 1000}
     :world {:isolation :ctx :settlement :discard}})))

(def exact-evaluator
  (evaluation/make-evaluator
   {:id :test/exact
    :version 1
    :basis "experiment-test:v1"
    :observe (fn [{:keys [default]}] default)
    :verify (fn [definition evidence]
              (let [ok? (= (:environment/task definition) (:result evidence))]
                {:checks {:exact? ok?}
                 :reward (if ok? 1.0 0.0)}))}))

(defn- fixture []
  (let [team (-> (roster/make-roster {:id :experiment/team})
                 (roster/make-agent {:id :alpha :program {:kind :echo}})
                 (roster/make-agent {:id :beta :program {:kind :echo}}))
        dataset (experiment/make-dataset
                 {:id :experiment/tasks
                  ;; Logical IDs may recur across exact environment versions.
                  :environments [(environment :task/versioned 1 {:value 1})
                                 (environment :task/versioned 2 {:value 2})]})]
    {:team team
     :dataset dataset
     :definition
     (experiment/make-experiment
      {:id :experiment/paired
       :dataset dataset
       :candidates [(roster/agent team :alpha) (roster/agent team :beta)]
       :repetitions 2})}))

(defn- wait-until [pred timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (cond (pred) true
            (< (System/currentTimeMillis) deadline) (do (Thread/sleep 10) (recur))
            :else false))))

(deftest definitions-are-canonical-portable-values
  (let [{:keys [team dataset definition]} (fixture)
        reordered (experiment/make-dataset
                   {:environments (:dataset/environments dataset)
                    :id :experiment/tasks})]
    (is (= dataset reordered))
    (is (= dataset (experiment/validate-dataset dataset)))
    (is (= definition (experiment/validate-experiment definition)))
    (is (uuid? (:dataset/content-id dataset)))
    (is (uuid? (:experiment/content-id definition)))
    (is (= #{:alpha :beta}
           (set (map :candidate/id (:experiment/candidates definition)))))
    (is (every? uuid?
                (map :candidate/agent-content-id
                     (:experiment/candidates definition))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"content ID"
                          (experiment/validate-dataset
                           (assoc dataset :dataset/version 2))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"content ID"
                          (experiment/validate-experiment
                           (assoc definition :experiment/repetitions 3))))
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo #"duplicate"
         (experiment/make-dataset
          {:id :duplicate
           :environments [(first (:dataset/environments dataset))
                          (first (:dataset/environments dataset))]})))
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo #"portable"
         (experiment/make-experiment
          {:id :non-portable :dataset dataset
           :candidates [(assoc (roster/agent team :alpha)
                               :agent/metadata {:live (atom 1)})]})))))

(deftest exact-candidates-and-evaluators-fail-before-run-admission
  (let [{:keys [team definition]} (fixture)
        room (d/make-room {:id :experiment-preflight :ctx (rctx/world) :store (memory/make)})]
    (try
      (let [changed-team (roster/revise-agent team :alpha
                                              {:prompt "different definition"})]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"version"
                              (experiment/run room changed-team definition
                                              {(:ref exact-evaluator)
                                               exact-evaluator})))
        (is (empty? (run/active-runs (:id room)))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no exact host Evaluator"
                            (experiment/run room team definition {})))
      (let [wrong (evaluation/make-evaluator
                   {:id :test/wrong
                    :observe (constantly {})
                    :verify (fn [_ _] {:checks {} :reward 0.0})})]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"does not match"
             (experiment/run room team definition
                             {(:ref exact-evaluator) wrong}))))
      (let [retained-env
            (environment-def/make-environment
             {:id :test/retained
              :task :retained
              :verifier {:id :test/exact :version 1
                         :basis "experiment-test:v1"}
              :limits {:timeout-ms 2000 :cancel-timeout-ms 1000}
              :world {:isolation :ctx :settlement :review}})
            retained-dataset (experiment/make-dataset
                              {:id :test/retained
                               :environments [retained-env]})
            retained-experiment
            (experiment/make-experiment
             {:id :test/retained
              :dataset retained-dataset
              :candidates [(roster/agent team :alpha)]})]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"require :discard"
             (experiment/run room team retained-experiment
                             {(:ref exact-evaluator) exact-evaluator}))))
      (let [oversized (experiment/make-experiment
                       {:id :test/oversized
                        :dataset (:experiment/dataset definition)
                        :candidates [(roster/agent team :alpha)]
                        :repetitions 1000000000})]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"host admission ceiling"
             (experiment/run room team oversized
                             {(:ref exact-evaluator) exact-evaluator}))))
      (let [setup-ref {:setup/id :test/experiment-fixture :setup/version 1}
            setup-env
            (environment-def/make-environment
             {:id :test/setup
              :task :setup
              :verifier {:id :test/exact :version 1
                         :basis "experiment-test:v1"}
              :limits {:timeout-ms 2000 :cancel-timeout-ms 1000}
              :world {:isolation :ctx :settlement :discard
                      :setup setup-ref}})
            setup-experiment
            (experiment/make-experiment
             {:id :test/setup
              :dataset (experiment/make-dataset
                        {:id :test/setup :environments [setup-env]})
              :candidates [(roster/agent team :alpha)]})]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"no exact host WorldSetup"
             (experiment/run room team setup-experiment
                             {(:ref exact-evaluator) exact-evaluator}))))
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo #"parallelism exceeds"
           (experiment/run room team definition
                           {(:ref exact-evaluator) exact-evaluator}
                           {:parallelism 3 :max-parallelism 2})))
      (is (empty? (run/active-runs (:id room))))
      (finally
        (d/close-room! room)))))

(deftest experiment-applies-an-exact-world-setup-to-every-cell
  (let [{:keys [team]} (fixture)
        setup-ref {:setup/id :test/experiment-fixture :setup/version 1}
        setup-env
        (environment-def/make-environment
         {:id :test/setup-cells
          :task :setup-cells
          :verifier {:id :test/exact :version 1
                     :basis "experiment-test:v1"}
          :limits {:timeout-ms 2000 :cancel-timeout-ms 1000}
          :world {:isolation :ctx :settlement :discard :setup setup-ref}})
        definition
        (experiment/make-experiment
         {:id :test/setup-cells
          :dataset (experiment/make-dataset
                    {:id :test/setup-cells :environments [setup-env]})
          :candidates [(roster/agent team :alpha) (roster/agent team :beta)]
          :repetitions 2})
        prepared (atom [])
        setup (evaluation/make-world-setup
               {:id :test/experiment-fixture
                :prepare (fn [{run-id :run/id}]
                           (swap! prepared conj run-id)
                           {:prepared run-id})})
        room (d/make-room {:id :experiment-world-setups :ctx (rctx/world)
                           :store (memory/make)})]
    (try
      (binding [spindel/*world* (:ctx room)]
        (let [{:keys [attempts scorecard execution]}
              (spindel/value (experiment/run room team definition
                                             {(:ref exact-evaluator) exact-evaluator}
                                             {:parallelism 2
                                              :world-setups {setup-ref setup}}))]
          (is (= 4 (count attempts)))
          (is (= 4 (count @prepared)))
          (is (= (set (map :attempt/run-id attempts)) (set @prepared)))
          (is (= 4 (count (:scorecard/entries scorecard))))
          (is (every? #(= :discarded (:run/settlement-status %))
                      (run/runs room {:limit 10})))))
      (finally
        (d/close-room! room)))))

(deftest finite-cell-rewards-cannot-overflow-scorecard-aggregates
  (let [team (-> (roster/make-roster {:id :experiment/overflow-team})
                 (roster/make-agent {:id :candidate :program {:kind :echo}}))
        definition
        (experiment/make-experiment
         {:id :experiment/overflow
          :dataset
          (experiment/make-dataset
           {:id :experiment/overflow
            :environments [(environment :experiment/overflow :ok)]})
          :candidates [(roster/agent team :candidate)]
          :repetitions 2})
        evaluator
        (evaluation/make-evaluator
         {:id :test/exact
          :version 1
          :basis "experiment-test:v1"
          :observe (fn [{:keys [default]}] default)
          :verify (fn [_ _]
                    {:checks {:finite-cell? true}
                     :reward Double/MAX_VALUE})})
        room (d/make-room {:id :experiment-overflow :ctx (rctx/world)
                           :store (memory/make)})]
    (try
      (binding [spindel/*world* (:ctx room)]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"aggregates must be finite"
             (spindel/value (experiment/run room team definition
                                            {(:ref evaluator) evaluator})))))
      (is (= 2 (count (store/-list-attempts (:store room) (:id room) {})))
          "every finite cell Attempt remains certified for diagnosis")
      (is (empty? (store/-list-scorecards (:store room) (:id room) {}))
          "the constructor never exposes or persists an invalid Scorecard")
      (finally
        (d/close-room! room)))))

(deftest repeated-paired-experiment-composes-ordinary-certified-evaluations
  (let [{:keys [team definition]} (fixture)
        room (d/make-room {:id :experiment-run :ctx (rctx/world) :store (memory/make)})
        evaluator-ref (:ref exact-evaluator)]
    (try
      (binding [spindel/*world* (:ctx room)]
        (let [task (experiment/run room team definition
                                   {evaluator-ref exact-evaluator}
                                   {:parallelism 2})]
          (let [{:keys [results attempts scorecard execution]} (spindel/value task)]
            (try
              (is (= 8 (count results) (count attempts)))
              (is (= {:parallelism 2
                      :attempt-count 8}
                     execution))
              (is (= 8 (count (set (map :attempt/id attempts)))))
              (is (= 8 (count (:scorecard/entries scorecard))))
              (is (= [{:candidate/id :alpha :attempt-count 4
                       :passed-count 4 :reward-sum 4.0 :reward-mean 1.0}
                      {:candidate/id :beta :attempt-count 4
                       :passed-count 4 :reward-sum 4.0 :reward-mean 1.0}]
                     (mapv #(dissoc % :spend :microdollars-per-attempt :microdollars-per-pass)
                           (:scorecard/summary scorecard))))
              (is (every? #(and (map? (:spend %)) (integer? (:microdollars (:spend %))))
                          (:scorecard/summary scorecard))
                  "every candidate's summary carries its bill")
              (is (= scorecard (experiment/validate-scorecard scorecard)))
              (is (= scorecard
                     (experiment/scorecard room
                                           (:scorecard/content-id scorecard))))
              (is (= [scorecard]
                     (experiment/scorecards
                      room {:experiment-content-id
                            (:experiment/content-id definition)
                            :dataset-content-id
                            (get-in definition [:experiment/dataset
                                                :dataset/content-id])
                            :candidate-id :alpha
                            :candidate-content-id
                            (get-in definition [:experiment/candidates 0
                                                :candidate/agent-content-id])})))
              (is (= scorecard (experiment/persist-scorecard! room scorecard))
                  "repeating the same immutable projection is idempotent")
              (testing "a new content hash cannot forge certified rewards"
                (let [forged (-> scorecard
                                 (assoc-in [:scorecard/entries 0 :reward] 99.0)
                                 (assoc-in [:scorecard/summary 0 :reward-sum]
                                           102.0)
                                 (assoc-in [:scorecard/summary 0 :reward-mean]
                                           25.5)
                                 (dissoc :scorecard/content-id))
                      forged
                      (assoc forged :scorecard/content-id
                             (hasch/uuid
                              [:dvergr/experiment-scorecard forged]))]
                  (is (= forged (experiment/validate-scorecard forged)))
                  (is (thrown-with-msg?
                       clojure.lang.ExceptionInfo #"certified Attempt"
                       (experiment/persist-scorecard! room forged)))))
              (testing "a self-consistent content hash cannot forge certified spend"
                (let [entries (update-in (:scorecard/entries scorecard)
                                         [0 :spend :microdollars] (fnil inc 0))
                      forged (-> scorecard
                                 (assoc :scorecard/entries entries
                                        :scorecard/summary (#'experiment/summarize entries))
                                 (dissoc :scorecard/content-id))
                      forged (assoc forged :scorecard/content-id
                                    (hasch/uuid [:dvergr/experiment-scorecard forged]))]
                  (is (= forged (experiment/validate-scorecard forged)))
                  (is (thrown-with-msg?
                       clojure.lang.ExceptionInfo #"certified Attempt"
                       (experiment/persist-scorecard! room forged)))))
              (is (every? #(= % (store/-load-attempt
                                 (:store room) (:id room) (:attempt/id %)))
                          attempts))
              (is (empty? (run/active-runs (:id room))))
              (testing "entry and aggregate tampering are rejected"
                (is (thrown-with-msg?
                     clojure.lang.ExceptionInfo #"summary"
                     (experiment/validate-scorecard
                      (assoc-in scorecard [:scorecard/summary 0 :reward-mean]
                                0.5))))
                (is (thrown-with-msg?
                     clojure.lang.ExceptionInfo #"content ID"
                     (experiment/validate-scorecard
                      (assoc scorecard :scorecard/content-id (random-uuid))))))
              (testing "one certified attempt cannot fill two repetitions"
                (let [same-cell-results
                      (-> results
                          vec
                          (assoc-in [1 :attempt] (:attempt (first results))))]
                  (is (thrown-with-msg?
                       clojure.lang.ExceptionInfo #"distinct Attempts"
                       (experiment/make-scorecard definition
                                                  same-cell-results)))))
              (testing "exact environment identity determines canonical order"
                (let [entries (:scorecard/entries scorecard)
                      ;; This order is canonical under the old
                      ;; [candidate logical-environment-id repetition] key:
                      ;; versions compare equal within each repetition. It is
                      ;; not canonical under exact environment identity.
                      alternate-entries
                      (into [(nth entries 2) (nth entries 0)
                             (nth entries 3) (nth entries 1)]
                            (drop 4 entries))
                      swapped (-> scorecard
                                  (assoc :scorecard/entries alternate-entries)
                                  (dissoc :scorecard/content-id))
                      swapped (assoc swapped :scorecard/content-id
                                     (hasch/uuid
                                      [:dvergr/experiment-scorecard swapped]))]
                  (is (thrown-with-msg?
                       clojure.lang.ExceptionInfo #"canonical cell order"
                       (experiment/validate-scorecard swapped)))))
              (finally
                (doseq [result results]
                  (when-let [fork (some-> result :run/result :run/world
                                          registry/lookup)]
                    (d/discard fork))))))))
      (finally
        (d/close-room! room)))))

(deftest later-cell-failure-leaves-no-retained-run-worlds
  (let [{:keys [team definition]} (fixture)
        room (d/make-room {:id :experiment-partial-failure :ctx (rctx/world)
                           :store (memory/make)})
        failing-evaluator
        (evaluation/make-evaluator
         {:id :test/exact
          :version 1
          :basis "experiment-test:v1"
          :observe (fn [{:keys [default]}] default)
          :verify (fn [definition _]
                    (if (= 2 (:environment/version definition))
                      (throw (ex-info "deliberate verifier failure" {}))
                      {:checks {:first-cell? true} :reward 1.0}))})]
    (try
      (binding [spindel/*world* (:ctx room)]
        (let [task (experiment/run room team definition
                                   {(:ref failing-evaluator) failing-evaluator}
                                   {:parallelism 1})]
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo #"certification failed"
               (spindel/value task)))
          ;; fail-fast: the experiment has stopped once its task joined, and
          ;; an abandoned cell's world is discarded by its owner after that
          (is (true? (spindel/await-joined task 10000 false)))
          (is (wait-until #(and (empty? (run/active-runs (:id room)))
                                (every? (fn [r] (nil? (registry/lookup (:run/world r))))
                                        (run/runs room {:limit 20})))
                          10000))
          (let [runs (run/runs room {:limit 20})]
            (is (seq runs))
            (is (every? #(= :discarded (:run/settlement-status %)) runs)))))
      (finally
        (d/close-room! room)))))

(deftest parallel-cell-failure-cancels-its-siblings-and-keeps-a-failed-discard
  (let [team (-> (roster/make-roster {:id :experiment/cleanup-team})
                 (roster/make-agent {:id :alpha :program {:kind :echo}}))
        dataset (experiment/make-dataset
                 {:id :experiment/cleanup-tasks
                  :environments [(environment :cleanup/slow-a 1 :slow-a)
                                 (environment :cleanup/slow-b 1 :slow-b)
                                 (environment :cleanup/fail 1 :fail)]})
        definition (experiment/make-experiment
                    {:id :experiment/parallel-cleanup
                     :dataset dataset
                     :candidates [(roster/agent team :alpha)]})
        slow-started (CountDownLatch. 2)
        evaluator
        (evaluation/make-evaluator
         {:id :test/exact
          :version 1
          :basis "experiment-test:v1"
          :observe (fn [{:keys [default]}] default)
          :verify
          (fn [environment _]
            (if (contains? #{:slow-a :slow-b}
                           (:environment/task environment))
              (do
                (.countDown slow-started)
                (Thread/sleep 10000)
                {:checks {:unexpected? true} :reward 0.0})
              (do
                (when-not (.await slow-started 5 TimeUnit/SECONDS)
                  (throw (ex-info "slow verifiers did not start" {})))
                (throw (ex-info "deliberate parallel verifier failure" {})))))})
        room (d/make-room {:id :experiment-parallel-cleanup :ctx (rctx/world)
                           :store (memory/make)})
        discard! forks/discard-deferred!
        discard-count (atom 0)
        failing-fork (atom nil)
        ;; the second world discarded refuses every discard but the test's
        ;; own recovery: it stays held for recovery
        failing-discard
        (fn failing-discard
          ([fork reason]
           (failing-discard fork reason (constantly true)))
          ([fork reason claim!]
           (when (= 2 (swap! discard-count inc)) (reset! failing-fork (:id fork)))
           (if (and (= (:id fork) @failing-fork) (not= :test-recovery reason))
             {:ok? false
              :fork/id (:id fork)
              :error :deliberate-discard-failure}
             (discard! fork reason claim!))))]
    (try
      (with-redefs [forks/discard-deferred! failing-discard]
        (binding [spindel/*world* (:ctx room)]
          (let [task (experiment/run room team definition
                                     {(:ref evaluator) evaluator}
                                     {:parallelism 3})]
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo #"certification failed"
                 (spindel/value task)))
            ;; the slow siblings' certifications were cancelled (their
            ;; verifiers interrupted) and joined with the experiment
            (is (true? (spindel/await-joined task 10000 false)))
            (is (wait-until #(<= 3 @discard-count) 10000)
                "every sibling's uncertified world was discarded, one failing"))))
      (is (wait-until #(empty? (run/active-runs (:id room))) 10000))
      (let [runs (run/runs room {:limit 10})]
        (is (= 3 (count runs)))
        (is (= 2 (count (filter #(= :discarded
                                    (:run/settlement-status %))
                                runs))))
        ;; Recover the one retained affine world before closing the fixture.
        (binding [spindel/*world* (:ctx room)]
          (doseq [run runs
                  :let [fork (registry/lookup (:run/world run))]
                  :when fork]
            (is (:ok? (failing-discard fork :test-recovery))))))
      (finally
        (d/close-room! room)))))

(deftest a-governor-stops-new-cells-and-a-resume-runs-them
  (let [{:keys [team definition]} (fixture)
        room (d/make-room {:id :experiment-governed :ctx (rctx/world) :store (memory/make)})
        admitted (atom 0)
        ;; admits three cells, then refuses (as a subscription allowance would)
        admit (fn [_cell] (when (> (swap! admitted inc) 3) {:reason :allowance-used}))
        evaluators {(:ref exact-evaluator) exact-evaluator}]
    (try
      (binding [spindel/*world* (:ctx room)]
        (let [first-pass (spindel/value (experiment/run room team definition evaluators
                                                        {:resume? true :complete-only? true :admit admit}))]
          (is (= {:reason :allowance-used} (:refused first-pass)))
          (is (= 3 (count (remove nil? (:attempts first-pass))))
              (str "refused cells do not run " (pr-str (keep :error (:results first-pass)))))
          (is (= {:cells 5 :refused 5} (select-keys (:incomplete (:scorecard first-pass)) [:cells :refused]))
              "and no Scorecard is persisted"))
        (let [second-pass (spindel/value (experiment/run room team definition evaluators
                                                         {:resume? true :complete-only? true}))]
          (is (nil? (:refused second-pass)))
          (is (= 8 (count (:attempts second-pass))))
          (is (= 8 (count (:scorecard/entries (:scorecard second-pass)))))
          (is (= 8 (count (run/runs room {:limit 20}))) "the resume ran only the five refused cells")))
      (finally
        (d/close-room! room)))))

(deftest a-slow-cell-does-not-idle-the-others
  ;; a worker starts a new cell as soon as its last one ends: with 2 workers,
  ;; one slow cell and four quick ones, the quick ones all finish while the
  ;; slow one runs
  (let [room (d/make-room {:id :experiment-window :ctx (rctx/world) :store (memory/make)})
        order (atom [])
        slow (fn [k ms] (spindel/task (spindel/sleep (long ms)) (swap! order conj k) k))]
    (try
      (binding [spindel/*world* (:ctx room)]
        (let [cells [#(slow :slow 1500) #(slow :q1 100) #(slow :q2 100) #(slow :q3 100) #(slow :q4 100)]
              result (spindel/value (experiment/run-admitted cells 2))]
          (is (= [:slow :q1 :q2 :q3 :q4] result) "results in the cells' order")
          (is (= :slow (peek @order)) "the quick ones did not wait for the slow one's batch")))
      (finally (d/close-room! room)))))

(deftest at-most-parallelism-cells-run-at-once
  (let [room (d/make-room {:id :experiment-admission-limit :ctx (rctx/world) :store (memory/make)})
        running (atom 0) peak (atom 0)
        cell (fn [] (spindel/task (host/blocking
                                   (swap! peak max (swap! running inc))
                                   (Thread/sleep 100) (swap! running dec) :done)))]
    (try
      (binding [spindel/*world* (:ctx room)]
        (is (= (vec (repeat 12 :done)) (spindel/value (experiment/run-admitted (repeat 12 cell) 3))))
        (is (= 3 @peak) "three slots, all used, never more"))
      (finally (d/close-room! room)))))

(deftest cancelling-the-experiment-cancels-its-cells
  ;; the experiment's task owns the cells it started (K2): cancelling it
  ;; interrupts the running ones and the queued ones never start
  (let [room (d/make-room {:id :experiment-admission-cancel :ctx (rctx/world) :store (memory/make)})
        started (atom 0) interrupted (atom 0)
        cell (fn [] (spindel/task (host/blocking
                                   (swap! started inc)
                                   (try (Thread/sleep 30000) :slept
                                        (catch InterruptedException _ (swap! interrupted inc) :interrupted)))))]
    (try
      (binding [spindel/*world* (:ctx room)]
        (let [run (experiment/run-admitted (repeat 6 cell) 2)]
          (is (loop [n 0] (or (= 2 @started) (when (< n 500) (Thread/sleep 10) (recur (inc n))))))
          (spindel/cancel-task! run)
          (is (true? (spindel/await-joined run 5000 false)) "it has stopped once it joined")
          (is (= 2 @interrupted) "the running cells were interrupted")
          (Thread/sleep 300)
          (is (= 2 @started) "the queued cells never started")))
      (finally (d/close-room! room)))))
