(ns dvergr.benchmarks.coding-foerster
  "Enumerate two repair proposals at a dirty Dvergr workspace checkpoint.
   Run with -M:repair-bench -m dvergr.benchmarks.coding-foerster."
  (:refer-clojure :exclude [run!])
  (:require [clojure.string :as str]
            [clojure.edn :as edn]
            [datahike.api :as db]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.experiment.funding :as funding]
            [dvergr.resource :as resource]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.benchmarks.coding-workspace :as capture]
            [dvergr.discourse :as discourse]
            [dvergr.room.registry :as registry]
            [dvergr.room.store :as store]
            [dvergr.room.store.memory :as memory]
            [dvergr.rooms.forks :as forks]
            [dvergr.runtime.ctx :as runtime]
            [dvergr.runtime.host :as host]
            [dvergr.substrate.geschichte :as workspace]
            [dvergr.substrate.systems :as systems]
            [geschichte.bytes :as bytes]
            [geschichte.repo :as repo]
            [org.replikativ.foerster.core :as infer]
            [org.replikativ.foerster.dist :as dist]
            [org.replikativ.foerster.measure :as measure]
            [org.replikativ.foerster.weights :as weights]
            [org.replikativ.spindel.core :as spindel]
            [yggdrasil.adapters.geschichte :as gy])
  (:import [java.io PushbackReader StringReader]))

(def ^:private source-path "/quote-order.clj")
(def ^:private committed "n")
(def ^:private dirty "(+ fee n)")
(def ^:private strategies [:fix-rate :fix-rate-and-zero])
(def ^:private id :coding/foerster-repair)
(def ^:private task
  "Repair the Clojure expression for quote-order. For n=0 the total is 0; otherwise charge fee plus 2 per unit. Return one expression using n, fee, integer literals, +, *, zero?, and if.")

(defn scripted-proposer
  "Deterministic proposals with zero provider spend."
  [{:keys [strategy observation]}]
  {:source (case strategy
             :fix-rate "(+ fee (* 2 n))"
             :fix-zero "(if (zero? n) 0 (+ fee n))"
             :fix-rate-and-zero "(if (zero? n) 0 (+ fee (* 2 n)))"
             :finish
             (let [{:keys [after visible-example]} observation]
               (case [after (:actual visible-example)]
                 ["(+ fee (* 2 n))" 4] (str "(if (zero? n) 0 " after ")")
                 ["(if (zero? n) 0 (+ fee n))" 3] (str/replace after "(+ fee n)" "(+ (* n 2) fee)")
                 ;; Inconsistent feedback leaves the observed partial repair in place.
                 after)))
   :usage {:model-calls 0 :input-tokens 0 :output-tokens 0 :cost-microusd 0}})

(defn- elapsed-ms [start]
  (/ (- (System/nanoTime) start) 1e6))

(defn- executable [form]
  (cond
    (#{'n 'fee} form) #(get % form)
    (and (integer? form) (<= -1000 form 1000)) (constantly form)
    (list? form)
    (let [[op & args] form
          arity ({'+ 2 '* 2 'if 3 'zero? 1} op)]
      (when-not (= arity (count args))
        (throw (ex-info "Unsupported repair expression" {})))
      (let [[a b c] (mapv executable args)]
        (case op
          + #(+ (a %) (b %))
          * #(* (a %) (b %))
          zero? #(zero? (a %))
          if #(if (a %) (b %) (c %)))))
    :else (throw (ex-info "Unsupported repair expression" {}))))

(defn- outcomes [source inputs]
  (try
    (with-open [reader (PushbackReader. (StringReader. source))]
      (let [eof (Object.)
            expression (edn/read reader)
            _ (when-not (identical? eof (edn/read {:eof eof} reader))
                (throw (ex-info "Expected exactly one expression" {})))
            calculate (executable expression)]
        (mapv (fn [[n fee]] (calculate {'n n 'fee fee})) inputs)))
    (catch Exception _ nil)
    (catch StackOverflowError _ nil)))

(defn- task-value! [task]
  (try
    (spindel/value task)
    (catch InterruptedException e
      (spindel/cancel-task! task)
      (spindel/await-joined task)
      (throw e))))

(defn- evaluate! [room captures {:keys [label mode program args setup metadata hold?]}]
  (let [team (roster/make-agent
              (roster/make-roster)
              {:id label :tools #{} :sandbox #{}
               :program {:kind :sci :source program :entrypoint 'quote-repair/main
                         :args args :timeout-ms 60000}})
        basis (cond (= label :prefix) :prefix (= mode :visible) :visible :else :terminal)
        evaluator
        (evaluation/make-evaluator
         {:id id
          :basis basis
          :capture (fn [{work-room :world/room run-id :run-id}]
                     (swap! captures assoc run-id (:ctx work-room))
                     (capture/capture work-room [source-path] 4096))
          :observe (fn [{:keys [default result] evidence :execution/evidence}]
                     (let [file (get-in evidence [:files source-path])]
                       (cond-> (assoc default :file file :provenance metadata
                                      :completed? (= :completed (:run/status result)))
                         (= mode :visible)
                         (assoc :visible-example
                                {:n 1 :fee 2 :expected 4
                                 :actual (when (= :ok (:status file))
                                           (first (outcomes (:source file) [[1 2]])))}))))
          :verify (fn [_ {:keys [result file completed? visible-example]}]
                    (let [answers (when (and (= basis :terminal) (= :ok (:status file)))
                                    (outcomes (:source file) [[0 2] [3 2] [9 4]]))
                          checks (if (= label :prefix)
                                   {:observed? (= {:base dirty :example 4} result)
                                    :dirty-source? (= dirty (:source file))}
                                   (merge
                                    {:checkpoint? (= (:base metadata) (:before result))
                                     :written? (and (= :ok (:status file))
                                                    (= (:after result) (:source file)))}
                                    (if (= mode :visible)
                                      {:visible-example? (= (:expected visible-example)
                                                            (:actual visible-example))}
                                      {:zero? (= 0 (first answers))
                                       :positive? (= [8 22] (when answers (subvec answers 1)))})))
                          checks (assoc checks :completed? completed?)]
                      {:checks checks :reward (if (every? true? (vals checks)) 1.0 0.0)}))})
        definition
        (environment/make-environment
         {:id id :task task :verifier {:id id :version 1 :basis basis}
          :limits {:timeout-ms 60000}
          :world (cond-> {:isolation :ctx :settlement :discard}
                   setup (assoc :setup (evaluation/world-setup-ref setup)))})]
    (spindel/with-world (:ctx room)
      (let [;; a candidate that calls models runs on a grant, split from
            ;; the Room's development account, which its host paid into
            ;; (`dvergr.resource/pay-in!`); the Run's wallet is a hard
            ;; ceiling (`dvergr.agent.experiment.funding`)
            grant (some-> (roster/agent team label) (funding/cell-grant definition) :microdollars)
            evaluation (evaluation/evaluate room team label definition evaluator
                                            (cond-> {:from :foerster
                                                     :hold? hold? :metrics metadata}
                                              grant (assoc :grant {resource/microdollars grant})
                                              setup (assoc :world-setup setup)))]
        (task-value! evaluation)))))

(defn- attempt-summary [result]
  (let [receipt (:attempt-receipt result)]
    {:run-id (:run/id result)
     :workspace-id (get-in result [:run/result :run/world])
     :receipt-id (:attempt/content-id receipt)
     :status (:attempt/status receipt)
     :elapsed-ms (:attempt/elapsed-ms receipt)
     :evidence (:attempt/result receipt)
     :visible-example (get-in result [:evidence :visible-example])
     :checks (:attempt/checks receipt)
     :reward (:attempt/reward receipt)
     :effects (get-in receipt [:attempt/metrics :effects])}))

(def ^:private prefix-source
  "(ns quote-repair)
   (defn main [_ path dirty]
     (spit path dirty)
     (let [base (slurp path)
           calculate (load-string (str \"(fn [n fee] \" base \")\"))]
       {:base base :example (calculate 2 2)}))")

(def ^:private repair-source
  "(ns quote-repair)
   (defn main [_ path replacement]
     (let [before (slurp path)]
       (spit path replacement)
       {:before before :after (slurp path)}))")

(defn- with-cleanups
  "Run every registered cleanup in reverse order. Keep the first failure and
   attach later failures so that cleanup never obscures a failed experiment."
  [work]
  (let [actions (atom [])
        failure (volatile! nil)
        result (try (work #(swap! actions conj %))
                    (catch Throwable e (vreset! failure e) nil))]
    (doseq [close! (rseq @actions)]
      (try (close!)
           (catch Throwable e
             (if-let [primary @failure]
               (when-not (identical? primary e) (.addSuppressed ^Throwable primary e))
               (vreset! failure e)))))
    (if-let [error @failure] (throw error) result)))

(defn- retain! [{:keys [worlds on-close!]} summary]
  (let [fork (registry/lookup (:workspace-id summary))]
    (when-not fork
      (throw (ex-info "Attempt did not retain its workspace" summary)))
    (on-close! #(let [report (forks/discard-deferred! fork :coding-benchmark)]
                  (when-not (:ok? report)
                    (throw (ex-info "Retained workspace discard failed" report)))))
    (swap! worlds conj fork)
    {:summary summary :fork fork
     :checkpoint {"workspace" (checkpoint/geschichte-origin
                               (workspace/current-system (:ctx fork)))}}))

(defn- prefix! [room {:keys [captures] :as lifetime}]
  (let [summary (attempt-summary
                 (evaluate! room captures {:label :prefix :program prefix-source
                                           :args [source-path dirty] :hold? true}))
        prefix (retain! lifetime summary)]
    (when-not (= 1.0 (:reward summary))
      (throw (ex-info "The sandbox prefix did not produce its observation" summary)))
    ;; A later write gives the retained parent a different worktree. Children
    ;; must select the physical checkpoint to see what the prefix read.
    (let [h (workspace/current-system (:ctx (:fork prefix)))]
      (repo/write! (workspace/gy-connection h) (subs source-path 1) (bytes/utf8 "999")))
    prefix))

(defn- propose! [proposer request]
  (let [{:keys [source usage]} (proposer request)
        counters [:model-calls :input-tokens :output-tokens :cost-microusd]]
    (when-not (and (string? source) (<= (count source) 1024)
                   (= (set counters) (set (keys usage)))
                   (every? #(and (integer? %) (<= 0 % Long/MAX_VALUE)) (vals usage)))
      (throw (ex-info "Invalid repair proposal or usage counters" {:strategy (:strategy request)})))
    {:source source :usage usage}))

(defn- branch!
  [room proposer {:keys [captures] :as lifetime} mode strategy {:keys [summary checkpoint]}]
  (let [start (System/nanoTime)
        observation (:evidence summary)
        provenance {:strategy strategy :stage mode
                    :parent-run (:run-id summary) :parent-receipt (:receipt-id summary)
                    :checkpoint checkpoint :base (or (:after observation) (:base observation))}
        {:keys [source usage]}
        (propose! proposer {:strategy strategy :stage mode :task task
                            :observation (cond-> observation
                                           (:visible-example summary)
                                           (assoc :visible-example (:visible-example summary)))})
        setup (evaluation/make-world-setup
               {:id id :basis provenance :checkpoints checkpoint
                :prepare (fn [{run-id :run/id}]
                           (run/record-cause! run-id (:run-id summary))
                           nil)})
        result (evaluate! room captures {:label strategy :mode mode :program repair-source
                                         :args [source-path source] :setup setup
                                         :hold? (= mode :visible)
                                         :metadata (assoc provenance :proposal-usage usage)})
        action (assoc (attempt-summary result) :action (assoc provenance :source source :usage usage)
                      :elapsed-with-proposal-ms (elapsed-ms start))]
    (if (= mode :visible)
      (retain! lifetime action)
      action)))

(defn- enumerate! [room proposer lifetime]
  (task-value!
   (infer/infer
    (fn []
      (spindel/task
       (let [prefix (host/blocking (prefix! room lifetime))
             strategy (infer/sample (dist/categorical (mapv #(vector % 1.0) strategies)) :id :repair)
             result (host/blocking (branch! room proposer lifetime :exact strategy prefix))]
         (infer/factor (* (Math/log 2.0) (:reward result)))
         result)))
    {:method :enumerate :max-branches 2 :seed 7})))

(defn- smc! [room proposer lifetime prefix threshold]
  (task-value!
   (infer/infer
    (fn []
      (spindel/task
       (let [strategy (infer/sample (dist/categorical [[:fix-zero 1.0] [:fix-rate 1.0]]) :id :repair)
             ancestor (host/blocking (branch! room proposer lifetime :visible strategy prefix))
             visible-score (* (Math/log 4.0) (get-in ancestor [:summary :reward]))]
         ;; Foerster copies selected continuations here. Their immutable
         ;; workspace checkpoints can each be forked multiple times.
         (infer/factor visible-score :barrier true)
         (let [result (host/blocking (branch! room proposer lifetime :final :finish ancestor))]
           ;; Cancel the visible tilt in the terminal target.
           (infer/factor (- (* (Math/log 2.0) (:reward result)) visible-score))
           result))))
    {:method :smc :particles 4 :seed 7 :resample-threshold threshold :genealogy? true})))

(defn- retained-report [attempt]
  (let [receipt (:attempt/receipt attempt)]
    (assoc (select-keys receipt [:attempt/content-id :attempt/status :attempt/checks
                                 :attempt/reward :attempt/elapsed-ms])
           :effects (get-in receipt [:attempt/metrics :effects]))))

(defn- experiment! [room conn proposer method]
  (let [start (System/nanoTime)
        baseline-branches (db/branches conn)
        worlds (atom [])
        captures (atom {})
        posterior (with-cleanups
                    (fn [on-close!]
                      (let [lifetime {:worlds worlds :captures captures :on-close! on-close!}]
                        (case method
                          :enumerate (enumerate! room proposer lifetime)
                          (:smc :independent)
                          (smc! room proposer lifetime (prefix! room lifetime)
                                (if (= :smc method) ##Inf 0.0))))))
        particles (:particles posterior)
        weights (weights/normalize-log-weights (mapv second particles))
        branches (->> (map (fn [[particle _] weight]
                             (assoc (measure/get-value particle) :posterior-weight weight))
                           particles weights)
                      (sort-by (juxt (comp :strategy :action) :run-id)) vec)
        attempts (store/-list-attempts (:store room) (:id room) {})
        prefix (first (filter #(= :prefix (get-in % [:attempt/agent :agent/id])) attempts))
        candidate-attempts (remove #(= (:attempt/id prefix) (:attempt/id %)) attempts)
        prefix-summary (assoc (retained-report prefix)
                              :run-id (:attempt/id prefix)
                              :receipt-id (:attempt/content-id prefix)
                              :workspace-id (:id (first @worlds))
                              :evidence (get-in prefix [:attempt/evidence :result]))
        cleanup {:all-worlds-unregistered?
                 (every? #(nil? (registry/lookup (:run/world (run/run room (:attempt/id %))))) attempts)
                 :retained-worlds-released? (every? #(spindel/released? (:ctx %)) @worlds)
                 :all-worlds-released?
                 (and (= (set (map :attempt/id attempts)) (set (keys @captures)))
                      (every? spindel/released? (vals @captures)))
                 :all-runs-discarded?
                 (every? #(= :discarded (:run/settlement-status (run/run room (:attempt/id %)))) attempts)
                 :no-extra-repository-branches? (= baseline-branches (db/branches conn))
                 :parent-source-unchanged? (= committed (bytes/decode-utf8 (repo/read conn (subs source-path 1))))
                 :no-active-runs? (empty? (run/active-runs (:id room)))}]
    {:method method
     :shared-checkpoint (get-in (first (filter #(#{:visible :exact} (:stage %))
                                               (map #(get-in % [:attempt/evidence :provenance]) candidate-attempts)))
                                [:checkpoint])
     :prefix prefix-summary :branches branches :attempt-ids (set (map :attempt/id attempts))
     :candidate-attempts (mapv #(assoc (retained-report %) :run-id (:attempt/id %)
                                       :evidence (get-in % [:attempt/evidence :result])
                                       :visible-example (get-in % [:attempt/evidence :visible-example])
                                       :caused-by (:run/caused-by (run/run room (:attempt/id %)))
                                       :action (get-in % [:attempt/evidence :provenance]))
                               candidate-attempts)
     :foerster-branches (or (get-in posterior [:enumeration :branches]) (count particles))
     :resampling (:history posterior)
     :prefix-evaluations (- (count attempts) (count candidate-attempts))
     :attempt-elapsed-ms (reduce + (map #(get-in % [:attempt/receipt :attempt/elapsed-ms]) attempts))
     :effect-count (reduce + (map #(get-in % [:attempt/receipt :attempt/metrics :effects :count]) attempts))
     :proposal-usage (apply merge-with + (map #(get-in % [:attempt/evidence :provenance :proposal-usage]) candidate-attempts))
     :through-cleanup-ms (elapsed-ms start)
     :cleanup cleanup}))

(defn run!
  "Run :enumerate (two branches, terminal-score oracle), :smc (four particles,
   visible example, resampling, a second edit and a terminal verifier), or
   :independent (same two stages with resampling disabled).

   A proposer receives :strategy, :stage, :task and :observation. It returns
   :source and :usage (integer :model-calls, :input-tokens, :output-tokens and
   :cost-microusd). SMC calls it concurrently; only :final requests include
   visible feedback from the sampled ancestor. The caller owns model
   credentials and any provider requests made by the proposer."
  ([] (run! scripted-proposer :enumerate))
  ([proposer] (run! proposer :enumerate))
  ([proposer method]
   (let [config {:store {:backend :memory :id (random-uuid)}
                 :schema-flexibility :write :value-caps :default :keep-history? true :commit-graph? true}
         store-in-use? (volatile! false)]
     (with-cleanups
       (fn [on-close!]
         (db/create-database config)
         (on-close! #(when-not @store-in-use? (db/delete-database config)))
         (let [conn (db/connect config)]
           (on-close! #(when-not @store-in-use? (db/release conn)))
           (let [ctx (runtime/world)
                 room (try
                        (discourse/make-room {:id (keyword (str "coding-" (random-uuid)))
                                              :ctx ctx :store (memory/make)})
                        (catch Throwable e
                          (try (spindel/release-world! ctx)
                               (spindel/await-complete ctx)
                               (catch Throwable cleanup (.addSuppressed e cleanup)))
                          (throw e)))]
             (vreset! store-in-use? true)
             (on-close! #(do
                           (when-let [open (discourse/close-room! room)]
                             (throw (ex-info "Benchmark room is still using its store"
                                             (assoc open :database-config config))))
                           (vreset! store-in-use? false)))
             (repo/init! conn)
             (repo/write! conn (subs source-path 1) (bytes/utf8 committed))
             (repo/stage-all! conn)
             (repo/commit! conn {:message "Seed quote-order fixture" :author "coding benchmark"})
             (spindel/with-world (:ctx room)
               (systems/register! (:ctx room) (gy/create conn {:system-name "workspace"}) :repo)
               (workspace/select-workspace! (:ctx room) "workspace")
               (experiment! room conn proposer method)))))))))

(defn -main [& [method]]
  (prn (run! scripted-proposer (keyword (or method "enumerate"))))
  (shutdown-agents))
