(ns dvergr.laws.funding-source-test
  "Laws of an experiment's funding source (funded program candidates, D8):
   dvergr creates no money. A job whose cells are granted money names the
   account its money comes from and how much of it it may take; what it
   takes is moved from that account once and what it does not spend returns
   there; cells the account or the amount does not cover do not run until a
   later job funds them; and money enters a Room's ledger only by a top-up
   that names who paid it in and why.

   The model calls go through the real model path with the transport stubbed
   (`gateway/*request-fn*`), as in `dvergr.laws.one-money-path-test`: the
   transfers are the ledger's. No provider is called."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [datahike.api :as dh]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.experiment.funding :as funding]
            [dvergr.agent.experiment.runner :as runner]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.chat.schema :as chat-schema]
            [dvergr.discourse :as d]
            [dvergr.model.api.openai :as openai]
            [dvergr.model.gateway :as gateway]
            [dvergr.model.providers :as providers]
            [dvergr.model.registry :as registry]
            [dvergr.resource :as resource]
            [dvergr.resource.ledger :as resource-ledger]
            [dvergr.resource.statement :as statement]
            [dvergr.room.ownership :as ownership]
            [dvergr.room.registry :as rreg]
            [dvergr.room.store :as room-store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.test-support :as ts]
            [kontor.gate :as gate]
            [kontor.governance :as kontor-governance]
            [kontor.resource.identity :as kontor]
            [org.replikativ.spindel.core :as spindel])
  (:import [java.io ByteArrayInputStream]))

;; ---------------------------------------------------------------------------
;; A priced model behind a stubbed transport

(def ^:private model "A priced model: $1 per 1M input tokens, $2 per 1M output." "law-fs-model")

(def ^:private call-cost "What one answered call costs: 100 input and 50 output tokens." 200M)

(def ^:private answer
  (str "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"hi\"}}]}\n\n"
       "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
       "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":50}}\n\n"
       "data: [DONE]\n\n"))

(def ^:private calls "How many requests reached the transport." (atom 0))

(def ^:private on-request "Called (when set) as a request reaches the transport." (atom nil))

(use-fixtures :each
  (fn [f]
    (registry/ensure-models-loaded!)
    (reset! calls 0)
    (reset! on-request nil)
    (with-redefs-fn {#'registry/registry (atom @registry/registry)
                     #'providers/ensure-initialized! (constantly nil)
                     #'providers/get-provider! (constantly (openai/create {:api-key "test" :base-url "https://model.test"}))
                     #'gateway/*request-fn* (fn [_]
                                              (swap! calls inc)
                                              (when-let [f @on-request] (f))
                                              {:status 200 :body (ByteArrayInputStream. (.getBytes ^String answer "UTF-8"))})}
      (fn []
        (registry/register-model! {:id model :provider :law-fs :pricing {:input 1.0 :output 2.0}})
        (f)))))

;; ---------------------------------------------------------------------------
;; A Room with a ledger, an experiment of two cells

(defn- with-ledger-room [id f]
  (let [cfg {:store {:backend :memory :id (random-uuid)} :keep-history? true :schema-flexibility :write}
        chat-id (random-uuid)]
    (dh/create-database cfg)
    (let [conn (dh/connect cfg)]
      (chat-schema/ensure-full-schema! conn)
      (dh/transact conn [(merge (chat-schema/create-chat-entity {:id chat-id :title (name id)})
                                {:room/slug (room-store/room-id->slug id) :room/type :internal})])
      (resource/install-connection! conn id chat-id)
      (let [room (d/make-room {:id id :ctx (rctx/world) :store (datahike-store/make conn)})]
        (try (spindel/with-world (:ctx room)
               (rreg/register! room)
               (f room))
             (finally
               (kontor-governance/ungovern! conn)
               (d/close-room! room)))))))

(def ^:private scorer
  (evaluation/make-evaluator
   {:id :law-fs/completion :version 1
    :observe (fn [{:keys [default]}] default)
    :verify (fn [_ evidence]
              (let [done? (= :completed (get-in evidence [:trace :runs 0 :run/status]))]
                {:checks {:completed? done?} :reward (if done? 1.0 0.0)}))}))

(defn- env [id]
  (environment/make-environment
   {:id id :task {:q 1}
    :verifier {:id :law-fs/completion :version 1}
    :limits {:timeout-ms 60000 :cancel-timeout-ms 5000}
    :world {:isolation :ctx :settlement :discard}}))

(def ^:private grant "What each cell is granted: the candidate's budget, $0.05." 50000M)

(def ^:private candidates
  "One candidate: a SCI program that calls the model twice, on a budget of
   $0.05."
  (delay
    (roster/make-agent
     (roster/make-roster {:id :law-fs})
     {:id :candidate :tools #{} :sandbox #{}
      :program {:kind :sci
                :source (str "(ns law.fs)\n(require '[llm])\n"
                             "(defn main [_]"
                             " (mapv (fn [i] (:text (llm/call \"extract\" (str i) {:model " (pr-str model) " :max-tokens 100})))"
                             "       (range 2)))")
                :entrypoint 'law.fs/main :args [] :timeout-ms 60000
                :models #{model} :budget-dollars 0.05}})))

(defn- experiment-of [id]
  (experiment/make-experiment
   {:id id
    :dataset (experiment/make-dataset
              {:id (keyword "law-fs" (str (name id) "-data"))
               :environments [(env (keyword "law-fs" (str (name id) "-a")))
                              (env (keyword "law-fs" (str (name id) "-b")))]})
    :candidates [(roster/agent @candidates :candidate)]}))

(defn- run-funded!
  "The experiment as a funded job of `room`, with funding options `opts`."
  [room definition opts]
  (runner/run-funded room {:capabilities {:evaluator scorer} :team @candidates
                           :experiment definition :benchmark :law-fs :resume? true
                           :funding (runner/funding-plan @candidates definition opts)}))

(defn- pay-in! [room microdollars]
  (resource/pay-in! room {:microdollars microdollars :who "operator" :why "the experiment's cells"}))

(defn- source-left [room] (resource/account-microdollars room (resource/development-account room)))

(defn- transfers [room] (:transfers (room-store/-resource-read-view (:store room))))

(defn- money [t] (get (:resources t) resource/microdollars 0M))

(defn- from-source
  "The transfers that moved money out of `room`'s development account."
  [room]
  (filter #(and (= (resource/development-account room) (:source %)) (pos? (money %))) (transfers room)))

(defn- refusal [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(defn- job-runs [room] (filter #(nil? (:run/parent %)) (run/runs room {:limit 1000})))

;; ---------------------------------------------------------------------------
;; No job starts without a source

(deftest a-host-can-pay-in-with-one-owned-journal-entry
  (with-ledger-room :paid-admission
    (fn [room]
      (let [conn (room-store/room-connection room)
            workflow (random-uuid)
            basis (random-uuid)
            attrs [:host/slot :host/workflow :host/event]
            _ (ownership/install! conn)
            _ (dh/transact conn (mapv (fn [a t] (cond-> {:db/ident a :db/valueType t :db/cardinality :db.cardinality/one}
                                                  (= a :host/slot) (assoc :db/unique :db.unique/value)))
                                      attrs [:db.type/uuid :db.type/uuid :db.type/string]))
            ticket (ownership/acquire! conn workflow basis nil)
            payment {:id (random-uuid) :microdollars 100M :who "operator" :why "held"}
            entry {:conn conn :ticket ticket :attributes attrs :slot (random-uuid) :event "event"}
            submit #(resource/pay-in! room %1 %2)
            before (:max-tx @conn)]
        (is (= :committed (:status (submit payment entry))))
        (is (= (inc before) (:max-tx @conn)))
        (is (= "event" (:host/event (dh/entity @conn [:host/slot (:slot entry)]))))
        (is (= (:db/id (dh/entity @conn [:host/slot (:slot entry)]))
               (datahike-store/pay-in-entry-at @conn (:id payment))))
        (is (= :duplicate (:status (submit payment entry))))
        (is (some? (refusal #(resource/pay-in! room payment))))
        (doseq [other [(assoc entry :event "other") (assoc entry :slot (random-uuid))
                       (assoc entry :conn (atom @conn))]]
          (is (some? (refusal #(submit payment other)))))
        (doseq [other [(assoc payment :id (random-uuid)) (assoc payment :who "different")
                       (assoc payment :why "other") (assoc payment :microdollars 200M)]]
          (is (some? (refusal #(submit other entry)))))
        (is (= (inc before) (:max-tx @conn)))
        (let [other (assoc payment :id (random-uuid))
              fresh (assoc entry :slot (random-uuid))
              next-ticket (ownership/acquire! conn workflow basis (:generation ticket))]
          (is (some? (refusal #(submit other fresh))) "a replaced writer")
          (is (some? (refusal #(submit payment entry))) "even for an exact replay")
          (is (= :duplicate (:status (submit payment (assoc entry :ticket next-ticket)))))
          (is (some? (refusal #(submit other (assoc fresh :ticket next-ticket :attributes (reverse attrs))))))
          (is (= 100M (source-left room)))
          (is (= :committed (:status (resource/pay-in! room other))))
          (is (some? (refusal #(submit other (assoc fresh :ticket next-ticket))))
              "a standalone receipt cannot admit the missing event")
          (is (nil? (dh/entity @conn [:host/slot (:slot fresh)])))
          (is (= 200M (source-left room)))
          ;; A different slot wins after the first receipt read. Even an
          ;; identical payment does not allow the loser to append its row.
          (let [pay (assoc payment :id (random-uuid))
                loser (assoc fresh :ticket next-ticket)
                winner (assoc loser :slot (random-uuid))
                send! gate/transact-with-validation]
            (with-redefs [gate/transact-with-validation
                          (fn [c tx]
                            (with-redefs [gate/transact-with-validation send!]
                              (submit pay winner))
                            (send! c tx))]
              (is (some? (refusal #(submit pay loser)))))
            (is (nil? (dh/entity @conn [:host/slot (:slot loser)])))
            (is (= :duplicate (:status (submit pay winner))))
            (is (= 300M (source-left room)))))))))

(deftest d8-a-job-that-grants-money-names-its-source-and-amount-or-does-not-start
  (with-ledger-room :law-fs-no-source
    (fn [room]
      (let [definition (experiment-of :law-fs/no-source)]
        ;; the account holds enough: what is missing is the caller's word
        (pay-in! room 100000M)
        (testing "what it may cost at most is proposed without a source"
          (is (= 100000M (:total (runner/funding-plan @candidates definition {})))))
        (testing "without a source, or without an amount, nothing starts: no job Run, no cell, no call"
          (is (= ::funding/no-source (refusal #(run-funded! room definition {}))))
          (is (= ::funding/no-source (refusal #(run-funded! room definition {:source :development}))))
          (is (= ::funding/no-source (refusal #(run-funded! room definition {:amount-dollars 0.1}))))
          (is (= ::funding/no-source
                 (refusal #(experiment/run room @candidates definition
                                           {(evaluation/evaluator-ref scorer) scorer}
                                           {:funding (runner/funding-plan @candidates definition {})}))))
          (is (= ::funding/no-source
                 (refusal #(runner/run-in room {:capabilities {:evaluator scorer} :team @candidates
                                                :experiment definition :benchmark :law-fs}))))
          (is (empty? (run/runs room {:limit 1000})))
          (is (zero? @calls))
          (is (= 100000M (source-left room)) "and nothing left the account"))
        (testing "a source is an account of this ledger: the development account or an open pool"
          (is (= ::resource/invalid-source
                 (refusal #(run-funded! room definition {:source (random-uuid) :amount-dollars 0.1}))))
          (is (= ::resource/invalid-source
                 (refusal #(run-funded! room definition {:source :elsewhere :amount-dollars 0.1}))))
          (is (zero? @calls)))
        (testing "an amount is positive"
          (is (= ::funding/invalid-amount
                 (refusal #(runner/funding-plan @candidates definition {:source :development :amount-dollars 0})))))
        (testing "with both it runs"
          (let [result (run-funded! room definition {:source :development :amount-dollars 0.1})]
            (is (= 2 (count (filter some? (:attempts result)))))
            (is (= 4 @calls))))))))

;; ---------------------------------------------------------------------------
;; Review 3, finding 1: money an environment names is funded as any grant

(deftest r3-money-an-environment-names-is-part-of-the-experiments-funding
  (with-ledger-room :law-fs-env
    (fn [room]
      (let [own 20000M
            environment (fn [id]
                          (environment/make-environment
                           {:id id :task {:q 1}
                            :verifier {:id :law-fs/completion :version 1}
                            :limits {:timeout-ms 60000 :cancel-timeout-ms 5000}
                            ;; the environment gives its cell its money
                            :world {:isolation :ctx :settlement :discard
                                    :resources {resource/microdollars own}}}))
            definition (experiment/make-experiment
                        {:id :law-fs/env
                         :dataset (experiment/make-dataset
                                   {:id :law-fs/env-data
                                    :environments [(environment :law-fs/env-a) (environment :law-fs/env-b)]})
                         :candidates [(roster/agent @candidates :candidate)]})
            plan (runner/funding-plan @candidates definition {})]
        (pay-in! room 100000M)
        (testing "the plan counts it: a cell's grant is what its environment names"
          (is (= (* 2 own) (:total plan)))
          (is (= #{{:grant own :basis :environment}} (set (vals (:cells plan)))))
          (is (= {} (or (funding/cell-funding plan (first (keys (:cells plan)))) {}))
              "the cell takes no second grant beside its environment's"))
        (testing "so the experiment names its source and amount, or nothing starts"
          (is (= ::funding/no-source (refusal #(run-funded! room definition {}))))
          (is (= ::funding/no-source
                 (refusal #(experiment/run room @candidates definition
                                           {(evaluation/evaluator-ref scorer) scorer} {})))
              "nor does the experiment run on the Room's account without a plan")
          (is (empty? (run/runs room {:limit 1000})))
          (is (zero? @calls))
          (is (= 100000M (source-left room))))
        (testing "funded, the money moves from the source into the job, and each cell reserves from its own"
          (let [result (run-funded! room definition {:source :development :amount-dollars 0.04})
                job (:run (:funded result))
                s (statement/subtree room job)
                cells (filter #(pos? (or (:granted %) 0M)) (:children s))]
            (is (= 4 @calls))
            (is (= [(* 2 own)] (mapv money (from-source room))) "one transfer, of what the cells' environments name")
            (is (= [own own] (mapv :granted cells)) "each cell's Run was granted its environment's, from the job")
            (doseq [{:keys [run]} cells]
              (is (= {:money-governed? true :list-price? true}
                     (select-keys (resource/model-scope room run) [:money-governed? :list-price?]))
                  "a hard ceiling its calls reserve from, at list prices")
              (is (= 2 (get-in (statement/statement room run) [:totals :calls])) "each call reserved"))
            (is (= (- 100000M (* 4 call-cost)) (source-left room)) "what was not spent returned to the source")))))))

;; ---------------------------------------------------------------------------
;; Review 3, findings 9 and 17: what a subscription model is charged as
;;
;; A granted cell of a subscription model reserves and settles at the list
;; price of the model it stands for, so that registry entry decides where
;; its grant stops it. It is recorded with the Attempt beside its inputs id
;; (its charging id), not in it: the inputs id of a cell stored before list
;; prices were charged stays what it was. A resume keeps a cell only while
;; its models would be charged the same, and a Run during which the list
;; price entry changes drops its inputs id.

(deftest r3-a-changed-list-price-runs-a-subscription-s-cells-again
  (let [sub "law-fs-subscription"
        list-model "law-fs-list"
        ;; only the referenced list-price entry changes
        list-price! (fn [input] (registry/register-model! {:id list-model :provider :law-fs
                                                           :pricing {:input input :output 2.0}}))
        _ (registry/register-model! {:id sub :provider :law-fs :pricing {:input 0.0 :output 0.0}
                                     :list-price-of list-model})
        _ (list-price! 1.0)
        team (roster/make-agent
              (roster/make-roster {:id :law-fs-sub})
              {:id :candidate :tools #{} :sandbox #{}
               :program {:kind :sci
                         :source (str "(ns law.fs.sub)\n(require '[llm])\n"
                                      "(defn main [_] (:text (llm/call \"extract\" \"x\" {:model " (pr-str sub) " :max-tokens 100})))")
                         :entrypoint 'law.fs.sub/main :args [] :timeout-ms 60000
                         :models #{sub} :budget-dollars 0.05}})
        agent (roster/agent team :candidate)
        definition (experiment/make-experiment
                    {:id :law-fs/sub
                     :dataset (experiment/make-dataset {:id :law-fs/sub-data :environments [(env :law-fs/sub-a)]})
                     :candidates [agent]})
        run! (fn [room]
               (runner/run-funded room {:capabilities {:evaluator scorer} :team team
                                        :experiment definition :benchmark :law-fs :resume? true
                                        :funding (runner/funding-plan team definition
                                                                      {:source :development :amount-dollars 0.05})}))
        metrics #(get-in (first (:results %)) [:attempt :attempt/receipt :attempt/metrics])
        inputs #(program/inputs-id (program/run-inputs agent))
        charging #(program/run-charging-id agent)]
    (testing "the charging id names the list price entry; the inputs id does not"
      (let [inputs-before (inputs)
            charging-before (charging)]
        (is (uuid? charging-before))
        (list-price! 3.0)
        (is (= inputs-before (inputs)) "a stored cell's inputs id does not depend on a list price")
        (is (not= charging-before (charging)))
        (list-price! 1.0)
        (is (= charging-before (charging)))
        (is (nil? (program/run-charging-id (roster/agent @candidates :candidate)))
            "a model at its own rates has none: they are in its inputs")))
    (with-ledger-room :law-fs-list-price
      (fn [room]
        (pay-in! room 1000000M)
        (let [first-run (run! room)
              charged-at-one (charging)]
          (testing "the Attempt records what its model was charged as"
            (is (= 1 @calls))
            (is (= charged-at-one (:charging-id (metrics first-run))))
            (is (= (inputs) (:inputs-id (metrics first-run)))))
          (testing "resumed with the same list price, the cell is kept"
            (let [again (run! room)]
              (is (= 1 @calls) "no call")
              (is (every? :resumed? (:results again)))
              (is (zero? (:stale-cells again)))))
          (testing "resumed after only the list price entry changed, the cell runs again"
            (list-price! 3.0)
            (let [rerun (run! room)
                  attempts (#'experiment/experiment-attempts room (:experiment/content-id definition))]
              (is (= 2 @calls) "it ran again")
              (is (= 1 (:stale-cells rerun)))
              (is (not-any? :resumed? (:results rerun)))
              (is (= (charging) (:charging-id (metrics rerun))))
              (is (not= charged-at-one (:charging-id (metrics rerun))))
              (is (= (:inputs-id (metrics first-run)) (:inputs-id (metrics rerun))) "the same inputs id")
              (is (= 2 (count attempts)))
              (is (= [(:charging-id (metrics rerun))]
                     (mapv experiment/charging-id (experiment/current-attempts attempts)))
                  "and only the Attempt charged as now counts as current")))
          (testing "a list price entry that changes while the Run executes leaves it without an inputs id"
            (list-price! 4.0)
            (reset! on-request #(list-price! 5.0))
            (let [drifted (run! room)
                  m (metrics drifted)]
              (reset! on-request nil)
              (is (= 3 @calls))
              (is (true? (:inputs-drifted? m)))
              (is (nil? (:inputs-id m)))
              (is (nil? (:charging-id m)))
              (is (true? (experiment/inputs-drifted? (:attempt (first (:results drifted)))))
                  "it counts in no Scorecard")))
          (testing "a price change between planning and admission cannot enter the Scorecard"
            (let [result (runner/run-funded
                          room {:capabilities {:evaluator scorer} :team team
                                :experiment definition :benchmark :law-fs
                                :admit (fn [_] (list-price! 6.0) nil)
                                :funding (runner/funding-plan team definition
                                                              {:source :development :amount-dollars 0.05})})]
              (is (= 1 (get-in result [:scorecard :incomplete :unpredicted])))
              (is (nil? (get-in result [:scorecard :scorecard/content-id]))))))))))

;; ---------------------------------------------------------------------------
;; Conservation: what leaves the source is spent or returns

(deftest d8-what-a-job-takes-from-its-source-is-spent-or-returned-when-it-settles
  (with-ledger-room :law-fs-conservation
    (fn [room]
      (let [definition (experiment-of :law-fs/conservation)
            _ (pay-in! room 300000M)
            result (run-funded! room definition {:source :development :amount-dollars 0.25})
            job (:run (:funded result))
            s (statement/subtree room job)
            spent (* 4 call-cost)]
        (is (= 4 @calls))
        (testing "one transfer moved what the cells need from the source into the job Run's wallet"
          (let [out (from-source room)]
            (is (= 1 (count out)))
            (is (= {:id (resource/allocation-id job) :kind :grant :destination (resource/run-wallet-id job)}
                   (select-keys (first out) [:id :kind :destination])))
            (is (= (* 2 grant) (money (first out)))
                "what its two cells are granted: less than the amount, more than they spent")))
        (testing "moved = spent + returned, on the job's statement and on the source"
          (is (= (* 2 grant) (:granted s)))
          (is (= spent (:subtree-charged s)))
          (is (= (- (* 2 grant) spent) (:returned s)))
          (is (= (:granted s) (+ (:subtree-charged s) (:returned s))))
          (is (= {:state :sealed :granted (* 2 grant) :returned (- (* 2 grant) spent)} (:settlement result))
              "the job's settlement says so, once its wallet is sealed")
          (is (= (- 300000M spent) (source-left room)) "the source lost what was spent, nothing else")
          (is (zero? (get-in s [:left] 0M)) "and the job's wallet holds nothing"))
        (testing "the source's statement says the same from its side: what each Run took and gave back"
          (let [a (statement/account room :development)]
            (is (= :development (:source a)))
            (is (= 300000M (:paid-in a)))
            (is (= [{:who "operator" :why "the experiment's cells" :microdollars 300000M}]
                   (mapv #(select-keys % [:who :why :microdollars]) (:top-ups a))))
            (is (= [{:run job :granted (* 2 grant) :returned (- (* 2 grant) spent)}] (:runs a)))
            (is (= (:granted s) (:granted a)))
            (is (= (:returned s) (:returned a)))
            (is (= {:in 0M :out 0M} (:other a)))
            (is (= (source-left room) (:balance a) (- (+ (:paid-in a) (:returned a)) (:granted a)))))))
      (testing "a pool is a source too: the job is funded from it and returns to it"
        (let [definition (experiment-of :law-fs/pool)
              pool (random-uuid)
              _ (resource/open-pool! room pool)
              _ (resource/fund-pool! room pool {:id (random-uuid) :resources {resource/microdollars 120000M}})
              root-before (source-left room)
              result (run-funded! room definition {:source pool :amount-dollars 0.12})]
          (is (= 2 (count (filter some? (:attempts result)))))
          (is (= (- 120000M (* 4 call-cost)) (resource/account-microdollars room pool)))
          (is (= root-before (source-left room)) "the development account was not touched")
          (testing "each account's statement balances"
            (let [p (statement/account room pool)
                  d (statement/account room :development)
                  balances? (fn [a] (= (:balance a)
                                       (- (+ (:paid-in a) (:returned a) (get-in a [:other :in]))
                                          (:granted a) (get-in a [:other :out]))))]
              (is (= :pool (:source p)))
              (is (= [] (:top-ups p)) "a top-up pays into the development account")
              (is (= {:in 120000M :out 0M} (:other p)) "it was funded from the development account")
              (is (= [{:run (:run (:funded result)) :granted (* 2 grant) :returned (- (* 2 grant) (* 4 call-cost))}]
                     (:runs p)))
              (is (= 120000M (get-in d [:other :out])))
              (is (= 1 (count (:runs d))) "the pool's job is no Run of the development account")
              (is (balances? p))
              (is (balances? d)))))))))

;; ---------------------------------------------------------------------------
;; A short amount: unfunded cells, never on credit, funded after a top-up

(deftest d8-cells-the-funding-does-not-cover-do-not-run-until-a-top-up-funds-them
  (with-ledger-room :law-fs-short
    (fn [room]
      (let [definition (experiment-of :law-fs/short)
            ;; the account holds one cell's grant; the caller grants two
            _ (pay-in! room grant)
            short (run-funded! room definition {:source :development :amount-dollars 0.1})]
        (testing "one cell ran, the other is reported unfunded and no Scorecard is persisted"
          (is (= 2 @calls) "only the funded cell called the model")
          (is (= 1 (count (filter some? (:attempts short)))))
          (is (= {:cells 1 :short-microdollars grant :available-microdollars grant
                  :source (resource/development-account room)}
                 (:unfunded short)))
          (is (= 1 (get-in short [:scorecard :incomplete :unfunded])))
          (is (nil? (get-in short [:scorecard :scorecard/content-id])))
          (is (= 1 (count (filter :unfunded (:results short)))))
          (testing "the unfunded cell was not started: one Run under the job, no fault"
            (is (= 2 (count (:results short))))
            (is (not-any? :error (:results short)))
            (is (= [] (get-in short [:scorecard :incomplete :errors])))
            (is (= 1 (count (filter :run/parent (run/runs room {:limit 1000})))))))
        (testing "nothing ran on credit: the source never went below zero, and paid for one cell only"
          (is (= (- grant (* 2 call-cost)) (source-left room)))
          (is (= [grant] (mapv money (from-source room)))))
        (testing "running again without a top-up funds nothing: the account holds less than a cell's grant"
          (let [again (run-funded! room definition {:source :development :amount-dollars 0.1})]
            (is (= 2 @calls))
            (is (= 1 (:cells (:unfunded again))))
            (is (= [grant] (mapv money (from-source room))) "and nothing was moved")))
        (testing "after a top-up a resume runs the unfunded cell and keeps the other"
          (pay-in! room grant)
          (let [resumed (run-funded! room definition {:source :development :amount-dollars 0.1})]
            (is (= 4 @calls) "two more calls: the cell that had not run")
            (is (nil? (:unfunded resumed)))
            (is (= 1 (count (filter :resumed? (:results resumed)))))
            (is (uuid? (get-in resumed [:scorecard :scorecard/content-id])) "now every cell has a verdict")
            (is (= (- (* 2 grant) (* 4 call-cost)) (source-left room))))))))
  (with-ledger-room :law-fs-short-amount
    (fn [room]
      (testing "the amount is a ceiling too: a full account and an amount of one cell's grant fund one cell"
        (reset! calls 0)
        (let [definition (experiment-of :law-fs/short-amount)
              _ (pay-in! room 500000M)
              result (run-funded! room definition {:source :development :amount-dollars 0.05})]
          (is (= 2 @calls))
          (is (= 1 (:cells (:unfunded result))))
          (is (= [grant] (mapv money (from-source room))))
          (is (= (- 500000M (* 2 call-cost)) (source-left room))))))))

;; ---------------------------------------------------------------------------
;; Only a top-up creates money

(defn- mints
  "The transfers of `room`'s ledger that created microdollars."
  [room]
  (filter #(and (= :mint (:kind %)) (pos? (money %))) (transfers room)))

(deftest d8-no-ledger-entry-creates-money-except-a-top-up
  (with-ledger-room :law-fs-mint
    (fn [room]
      (testing "a top-up names who pays in and why, and is on the ledger with both"
        (is (= ::resource/invalid-top-up (refusal #(resource/pay-in! room {:microdollars 1M :who "operator"}))))
        (is (= ::resource/invalid-top-up (refusal #(resource/pay-in! room {:microdollars 1M :who " " :why "x"}))))
        (is (= ::resource/invalid-top-up (refusal #(resource/pay-in! room {:microdollars 0M :who "o" :why "x"}))))
        (is (empty? (mints room)) "a refused top-up created nothing")
        (testing "the ledger itself refuses money minted without them: no caller of its gate creates money unseen"
          (let [unlogged (fn [resources]
                           {:id (random-uuid) :kind :mint :source kontor/source-account
                            :destination (kontor/account-ref (resource/development-account room))
                            :resources resources})
                gate-refusal (fn [resources]
                               (try (room-store/-transfer-resources! (:store room) (unlogged resources)) nil
                                    (catch Throwable t
                                      (some #(:type (ex-data %)) (take-while some? (iterate ex-cause t))))))]
            (resource/install-unit! room {:symbol resource/model-dispatches :name "Dispatches" :precision 0})
            (is (= ::resource-ledger/unlogged-money
                   (refusal #(resource/mint! room {:id (random-uuid) :resources {resource/microdollars 5M}}))))
            (is (= ::resource-ledger/unlogged-money (gate-refusal {resource/microdollars 5M})))
            (is (= ::resource-ledger/unlogged-money
                   (gate-refusal {resource/microdollars 5M resource/model-dispatches 1M}))
                "nor beside another unit")
            (is (empty? (mints room)))
            (is (zero? (source-left room)))
            (is (nil? (gate-refusal {resource/model-dispatches 2M}))
                "a unit that is not money is minted as before")
            (is (= 2M (get (resource/balance room (kontor/account-ref (resource/development-account room)))
                           resource/model-dispatches)))))
        (let [id (random-uuid)
              first-time (resource/pay-in! room {:id id :microdollars 200000M :who "operator" :why "a pilot"})
              replay (resource/pay-in! room {:id id :microdollars 200000M :who "operator" :why "a pilot"})]
          (is (= :committed (:status first-time)))
          (is (= :duplicate (:status replay)) "the same top-up again pays in nothing")
          (is (= 200000M (source-left room)))
          (is (some? (refusal #(resource/pay-in! room {:id id :microdollars 300000M :who "operator" :why "a pilot"})))
              "its id names no other amount")
          (is (some? (refusal #(resource/pay-in! room {:id id :microdollars 200000M :who "someone else" :why "a pilot"})))
              "nor another payer")
          (is (= [{:id id :who "operator" :why "a pilot" :account (resource/development-account room)
                   :resources {resource/microdollars 200000M}}]
                 (mapv #(dissoc % :at) (resource/top-ups room))))))
      (testing "an experiment, a resume of it and a cell evaluated on its own create none"
        (let [definition (experiment-of :law-fs/mint)]
          (run-funded! room definition {:source :development :amount-dollars 0.1})
          (run-funded! room definition {:source :development :amount-dollars 0.1})
          (spindel/with-world (:ctx room)
            (spindel/value (evaluation/evaluate room @candidates :candidate (env :law-fs/mint-alone) scorer
                                                {:grant {resource/microdollars grant}})))
          (is (= 6 @calls))
          (is (= (set (map :id (resource/top-ups room))) (set (map :id (mints room))))
              "every mint of money on the ledger is a top-up")
          (is (= 1 (count (mints room))))
          (is (= (- 200000M (* 6 call-cost)) (source-left room))
              "the account holds what was paid in less what was spent: it did not grow by itself")
          (is (every? #(= kontor/source-id (:source %)) (mints room)))))))
  (testing "in the sources, money is minted in one place"
    ;; `resource/mint!` is the host primitive under the top-up; the renewal
    ;; arena mints its own review unit, not money
    (let [files (->> ["src" "benchmarks/src"]
                     (mapcat #(file-seq (io/file %)))
                     (filter #(re-find #"\.cljc?$" (.getName ^java.io.File %))))
          minting (->> files
                       (filter #(re-find #"resource/mint!|kontor/mint!|:kind :mint|-top-up!\s" (slurp %)))
                       (map #(str/replace (.getPath ^java.io.File %) "\\" "/"))
                       set)]
      (is (= #{"src/dvergr/resource.clj"               ; mint! (the primitive) and pay-in!
               "src/dvergr/resource/ledger.clj"        ; top-up!: the mint with its who and why
               "src/dvergr/room/store.clj"             ; the protocols' docs
               "src/dvergr/room/store/datahike.clj"    ; the protocol's implementation
               "src/dvergr/agent/arenas/renewal.clj"}  ; a review unit, not money
             minting)))))

;; ---------------------------------------------------------------------------
;; A resume does not move the total twice

(deftest d8-a-resume-moves-nothing-for-cells-that-are-done
  (with-ledger-room :law-fs-resume
    (fn [room]
      (let [definition (experiment-of :law-fs/resume)
            _ (pay-in! room 100000M)
            first-run (run-funded! room definition {:source :development :amount-dollars 0.1})
            after-first (source-left room)
            jobs-before (count (job-runs room))
            again (run-funded! room definition {:source :development :amount-dollars 0.1})]
        (is (= 4 @calls))
        (is (= (- 100000M (* 4 call-cost)) after-first))
        (testing "the resumed job keeps both cells and takes nothing from the source"
          (is (every? :resumed? (:results again)))
          (is (= (inc jobs-before) (count (job-runs room))) "it was a job Run of its own")
          (is (= 1 (count (from-source room))) "one transfer ever left the source: the first job's")
          (is (nil? (:funded again)))
          (is (nil? (:settlement again)) "its job Run was given no wallet")
          (is (= after-first (source-left room))))
        (testing "the same job Run opened twice moves its cells' money once"
          (let [plan (runner/funding-plan @candidates definition {:source :development :amount-dollars 0.1})
                cells (vec (keys (:cells plan)))
                trigger (d/message :test :_runs "run" nil {:role :user})
                job (random-uuid)
                _ (d/post! room trigger)
                _ (run/start! room :test trigger nil {:id job})
                opened (funding/open! room job plan cells)
                replayed (funding/open! room job plan cells)]
            (is (= #{0} (:funded opened)) "the account holds one cell's grant and a little: one cell is funded")
            (is (= (select-keys opened [:funded :unfunded :microdollars])
                   (select-keys replayed [:funded :unfunded :microdollars]))
                "a replay funds the cells its allocation funded")
            (is (= 2 (count (from-source room))))
            (is (= (- after-first grant) (source-left room)) "the source was debited once")
            (is (= {:state :sealed :granted grant :returned grant} (funding/close! room job)))
            (run/finish! job :completed)
            (is (= after-first (source-left room)) "and got it back when the job closed")))))))
