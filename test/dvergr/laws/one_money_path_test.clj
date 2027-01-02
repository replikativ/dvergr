(ns dvergr.laws.one-money-path-test
  "Laws of the one money path (funded program candidates, D1, D2, D6): every
   model call a candidate makes is paid from a grant, a grant is a hard
   ceiling for each evaluation.

   The model calls here go through the real model path (`dvergr.model.chat`,
   the OpenAI provider, `dvergr.model.gateway`) with the transport stubbed
   (`gateway/*request-fn*`): the reservations, refusals and settlements are
   the ledger's, not a test double's. No provider is called."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [datahike.api :as dh]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.harness :as harness]
            [dvergr.agent.program :as program]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.experiment.funding :as funding]
            [dvergr.agent.experiment.runner :as runner]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.agent.spend :as spend]
            [dvergr.agent.workflow]
            [dvergr.chat.schema :as chat-schema]
            [dvergr.discourse :as d]
            [dvergr.model.api.openai :as openai]
            [dvergr.model.chat :as model-chat]
            [dvergr.model.gateway :as gateway]
            [dvergr.model.provider]
            [dvergr.ops]
            [dvergr.model.providers :as providers]
            [dvergr.model.registry :as registry]
            [dvergr.resource :as resource]
            [dvergr.resource.dispatch :as dispatch]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.resource.statement :as statement]
            [dvergr.room.registry :as rreg]
            [dvergr.room.operation :as operation]
            [dvergr.room.store :as room-store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.test-support :as ts]
            [dvergr.tools.llm-call :as llm-call]
            [kontor.governance :as kontor-governance]
            [org.replikativ.spindel.core :as spindel])
  (:import [java.io ByteArrayInputStream]
           [java.util.concurrent CountDownLatch TimeUnit]))

;; ---------------------------------------------------------------------------
;; A priced model behind a stubbed transport

(def ^:private model "A priced model: $1 per 1M input tokens, $2 per 1M output." "law-omp-model")
(def ^:private provider-key :law-omp)

(def ^:private call-cost
  "What one answered call costs: 100 input and 50 output tokens."
  200M)

(def ^:private answer
  "An OpenAI chat stream: one answer with its usage."
  (str "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"hi\"}}]}\n\n"
       "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
       "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":50}}\n\n"
       "data: [DONE]\n\n"))

(defn- answered [] {:status 200 :body (ByteArrayInputStream. (.getBytes ^String answer "UTF-8"))})

(def ^:private transport
  "What the stubbed transport does with a request: a fn of the request."
  (atom nil))

(def ^:private entered
  "The reservation bound (`dispatch/*dispatch-bound*`) of every request that
   reached the transport, in order."
  (atom []))

(use-fixtures :each
  (fn [f]
    (registry/ensure-models-loaded!)
    (reset! entered [])
    (reset! transport (fn [_] (answered)))
    (with-redefs-fn {#'registry/registry (atom @registry/registry)
                     #'providers/ensure-initialized! (constantly nil)
                     #'providers/get-provider! (constantly (openai/create {:api-key "test" :base-url "https://model.test"}))
                     #'gateway/*request-fn* (fn [request]
                                              (swap! entered conj dispatch/*dispatch-bound*)
                                              (@transport request))}
      (fn []
        (registry/register-model! {:id model :provider provider-key :pricing {:input 1.0 :output 2.0}})
        (f)))))

;; ---------------------------------------------------------------------------
;; Rooms with a ledger, Runs with a wallet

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

(defn- usd [room] (get (resource/balance room) resource/microdollars 0M))
(defn- left [room run-id] (resource/wallet-microdollars room run-id))

(defn- start-run!
  "A durable Run of `room`, allocated `microdollars` from `parent` (a Run id,
   or nil: the Room's root) with allocation `opts`."
  [room parent microdollars opts]
  (let [id (random-uuid) trigger (d/message :test :_runs "run" nil {:role :user})]
    (d/post! room trigger)
    ;; `::child?`: also its parent's child Run (`:run/parent`)
    (run/start! room :test trigger nil (cond-> {:id id} (::child? opts) (assoc :parent parent)))
    (try (resource/allocate-run! room id parent
                                 (if (pos? microdollars) {resource/microdollars microdollars} {})
                                 (not-empty (dissoc opts ::child?)))
         ;; a refused allocation leaves no Run running
         (catch Throwable e (run/finish! id :failed) (throw e)))
    id))

(defn- end-run! [room run-id]
  (lifecycle/close-wallet! room run-id)
  (lifecycle/await-closed! room run-id 10000)
  (run/finish! run-id :completed))

(def ^:private governed {:money-governed? true :list-price? true})

(defn- call!
  "One model call of Run `run-id` through the real model path: `:answered`,
   or the `:type` of what it threw."
  [room run-id]
  (binding [resource/*model-scope* (resource/model-scope room run-id)]
    (try (model-chat/chat [{:role "user" :content "hello"}] {:model model :max-tokens 100})
         :answered
         (catch Throwable e (or (:type (ex-data e)) (class e))))))

(defn- call-bound
  "What one `call!` reserves: measured on a Run of its own."
  [room]
  (ts/mint! room {:id (random-uuid) :resources {resource/microdollars 1000000M}})
  (let [run-id (start-run! room nil 1000000M governed)]
    (reset! entered [])
    (is (= :answered (call! room run-id)))
    (let [bound (first @entered)]
      (is (= (- 1000000M call-cost) (left room run-id)) "an answered call costs its usage")
      (end-run! room run-id)
      (reset! entered [])
      bound)))

;; ---------------------------------------------------------------------------
;; Candidates and evaluations

(def ^:private scorer
  (evaluation/make-evaluator
   {:id :law-omp/completion :version 1
    :observe (fn [{:keys [default stopped-by]}] (assoc default :stopped-by stopped-by))
    :verify (fn [_ evidence]
              (let [done? (= :completed (get-in evidence [:trace :runs 0 :run/status]))]
                {:checks {:completed? done?} :reward (if done? 1.0 0.0)}))}))

(defn- env [id]
  (environment/make-environment
   {:id id :task {:q 1}
    :verifier {:id :law-omp/completion :version 1}
    :limits {:timeout-ms 60000 :cancel-timeout-ms 5000}
    :world {:isolation :ctx :settlement :discard}}))

(defn- looping
  "A SCI program that calls `model` `n` times, swallowing every refusal, and
   returns what each call gave."
  [n more]
  (merge {:kind :sci
          :source (str "(ns law.omp)\n(require '[llm])\n"
                       "(defn main [_]"
                       " (mapv (fn [i] (try (let [r (llm/call \"extract\" (str i) {:model " (pr-str model) " :max-tokens 100})]"
                       "                      (if (:error r) :error (:text r)))"
                       "                    (catch Throwable _ :caught)))"
                       "       (range " n ")))")
          :entrypoint 'law.omp/main :args [] :timeout-ms 60000
          :models #{model}}
         more))

(defn- team [program]
  (roster/make-agent (roster/make-roster {:id :law-omp})
                     {:id :candidate :tools #{} :sandbox #{} :program program}))

(defn- evaluate! [room team environment opts]
  (spindel/with-world (:ctx room)
    (spindel/value (evaluation/evaluate room team :candidate environment scorer opts))))

(defn- refusal [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

;; ---------------------------------------------------------------------------
;; M1: every paid call is funded

(deftest m1-a-candidate-that-calls-models-runs-on-a-grant-or-not-at-all
  (with-ledger-room :law-omp-m1
    (fn [room]
      (let [paid (team (looping 1 nil))
            llm (roster/make-agent (roster/make-roster {:id :law-omp-llm})
                                   {:id :candidate :tools #{} :sandbox #{}
                                    :model-policy {:provider provider-key :model model}
                                    :program {:kind :llm :max-model-steps 2}})
            unnamed (roster/make-agent (roster/make-roster {:id :law-omp-unnamed})
                                       {:id :candidate :tools #{} :sandbox #{}
                                        :program {:kind :llm :max-model-steps 2}})]
        (testing "a SCI program that declares a model, an LLM program, one that names no model"
          (doseq [candidates [paid llm unnamed]]
            (is (= ::evaluation/unfunded-candidate
                   (refusal #(evaluation/validate-evaluation room candidates :candidate (env :law-omp/m1) scorer)))))
          (is (= ::evaluation/unfunded-candidate
                 (refusal #(evaluate! room paid (env :law-omp/m1) {}))))
          (is (empty? @entered) "nothing reached the transport"))
        (testing "an experiment without funding refuses it before any cell starts"
          (let [definition (experiment/make-experiment
                            {:id :law-omp/m1-experiment
                             :dataset (experiment/make-dataset {:id :law-omp/m1-data :environments [(env :law-omp/m1)]})
                             :candidates [(roster/agent paid :candidate)]})]
            (is (= ::evaluation/unfunded-candidate
                   (refusal #(experiment/run room paid definition
                                             {(evaluation/evaluator-ref scorer) scorer}
                                             {:complete-only? true}))))))
        (testing "a program that calls no model needs none"
          (let [unpaid (team {:kind :sci :source "(ns law.omp)\n(defn main [_] :done)"
                              :entrypoint 'law.omp/main :args [] :timeout-ms 60000})]
            (is (false? (funding/needs-grant? (roster/agent unpaid :candidate))))
            (is (nil? (evaluation/validate-evaluation room unpaid :candidate (env :law-omp/m1) scorer)))))
        (testing "a grant without microdollars is none"
          (is (= ::evaluation/invalid-grant
                 (refusal #(evaluation/validate-evaluation room paid :candidate (env :law-omp/m1) scorer
                                                           {:grant {resource/model-dispatches 3M}})))))))))

;; ---------------------------------------------------------------------------
;; M2 / D1: a grant is a hard ceiling

(deftest d1-calls-made-together-start-only-while-the-grant-covers-their-reservations
  (with-ledger-room :law-omp-parallel
    (fn [room]
      (let [bound (call-bound room)
            k 2 n 6
            ;; covers k reservations and half of another
            grant (+ (* k bound) (quot bound 2))
            run-id (start-run! room nil grant governed)
            release (CountDownLatch. 1)
            lowest (atom grant)]
        ;; a call that reached the transport holds its reservation until
        ;; every call has been admitted or refused
        (reset! transport (fn [_]
                            (swap! lowest min (left room run-id))
                            (.await release 20 TimeUnit/SECONDS)
                            (answered)))
        (let [calls (mapv (fn [_] (future (call! room run-id))) (range n))
              refused #(count (filter (fn [c] (and (realized? c) (not= :answered @c))) calls))
              deadline (+ (System/currentTimeMillis) 20000)]
          (while (and (< (+ (count @entered) (refused)) n) (< (System/currentTimeMillis) deadline))
            (Thread/sleep 10))
          (is (= k (count @entered)) "only the calls the grant covers reached the transport")
          (is (= (- n k) (refused)))
          (.countDown release)
          (let [outcomes (frequencies (map deref calls))]
            (is (= {:answered k ::dispatch/insufficient-funds (- n k)} outcomes)))
          (is (every? #(= bound %) @entered) "each reserved its bound before it started")
          (is (not (neg? @lowest)) "the wallet never went below zero")
          (is (= (- grant (* k bound)) @lowest) "while they ran it held the grant less their reservations")
          (is (= (- grant (* k call-cost)) (left room run-id))
              "each answered call settled at its usage; a refused one cost nothing")
          (testing "once the reservations settled the grant covers further calls again"
            (is (= :answered (call! room run-id))))
          (end-run! room run-id))))))

(deftest d1-a-refused-reservation-is-the-cells-budget-verdict
  (with-ledger-room :law-omp-verdict
    (fn [room]
      (let [candidates (team (looping 5 nil))
            ;; one cell with a large grant, to measure a call's reservation
            _ (resource/pay-in! room {:microdollars 1000000M :who "test" :why "a grant"})
            pilot (evaluate! room (team (looping 1 nil)) (env :law-omp/pilot)
                             {:grant {resource/microdollars 1000000M}})
            bound (first @entered)
            _ (reset! entered [])
            before (usd room)
            ;; the first call fits; after it settled the second still does;
            ;; the third does not
            grant (+ bound 300M)
            _ (resource/pay-in! room {:microdollars grant :who "test" :why "a grant"})
            result (evaluate! room candidates (env :law-omp/verdict) {:grant {resource/microdollars grant}})
            receipt (:attempt-receipt result)
            metrics (:attempt/metrics receipt)]
        (is (= 1.0 (get-in pilot [:attempt-receipt :attempt/reward])))
        (is (= 2 (count @entered)) "the third call was refused before it started; none followed it")
        (is (= :failed (:attempt/status receipt)))
        (is (= :budget (:stopped-by metrics)))
        (is (= {:kind :model :limit :budget-dollars} (select-keys (:failure metrics) [:kind :limit])))
        (is (true? (experiment/verdict? (:attempt result))) "a verdict, not a fault")
        (is (= 2 (:model-calls metrics)) "a refused call is no model call")
        (is (= (* 2 call-cost) (bigdec (get-in metrics [:spend :microdollars]))))
        ;; review 2, finding 14: on the real path nothing is spent beyond
        ;; the grant, so nothing stays unpaid, and the refusal is on the
        ;; receipt's ledger block
        (is (not (contains? (:spend metrics) :unpaid-microdollars)))
        (is (<= (get-in metrics [:spend :microdollars]) grant))
        (is (= 1 (get-in metrics [:spend :ledger :refused])) "the call the grant did not cover")
        (testing "the run_spend op lists the refused call, with the bound the wallet did not cover"
          (let [s (#'dvergr.ops/run-spend-data room (:attempt/run-id receipt))]
            (is (= 2 (count (:calls s))))
            (is (= 1 (get-in s [:totals :refused])))
            (is (= [{:model model :bound (double (/ bound 1000000M))}]
                   (mapv #(select-keys % [:model :bound]) (:refused s))))
            (is (string? (:at (first (:refused s)))))))
        (is (= (- (+ before grant) (* 2 call-cost)) (usd room))
            "the Run's wallet paid two calls and returned the rest")))))

(deftest d1-a-call-whose-outcome-is-unknown-forfeits-its-reservation
  (with-ledger-room :law-omp-forfeit
    (fn [room]
      (let [bound (call-bound room)
            grant (* 3 bound)
            run-id (start-run! room nil grant governed)]
        (testing "the transport failed after the request left: what it cost is not known"
          (reset! transport (fn [_] (throw (IllegalStateException. "the connection broke"))))
          (is (not= :answered (call! room run-id)))
          (is (= 1 (count @entered)))
          (is (= (- grant bound) (left room run-id)) "the whole reservation is consumed"))
        (testing "a provider that refuses the request (4xx) costs nothing"
          (reset! transport (fn [_] {:status 400 :body (ByteArrayInputStream. (.getBytes "{\"error\":{\"message\":\"bad request\"}}" "UTF-8"))}))
          (is (not= :answered (call! room run-id)))
          (is (= (- grant bound) (left room run-id)) "its reservation was released"))
        (end-run! room run-id)))))

;; ---------------------------------------------------------------------------
;; D6: the judge is paid from a grant of its own (review 3, findings 3, 6,
;; 10 and 11). Before review 3 the judge's calls reserved from the
;; experiment's wallet itself when that was money-governed, and were charged
;; after they returned otherwise: the first shared one wallet with every
;; cell, the second was paid work outside a grant. Both are gone, and the
;; assertions that pinned them are changed here.

(defn- judge-runs
  "The judge Runs under `parent` in `room`."
  [room parent]
  (filter #(= :judge (:run/actor %)) (run/runs room {:root-run-id parent :limit 1000})))

(deftest a-lost-judge-allocation-acknowledgement-returns-the-grant
  (with-ledger-room :law-omp-judge-ack
    (fn [room]
      (ts/mint! room {:id (random-uuid) :resources {resource/microdollars 100000M}})
      (let [job (start-run! room nil 100000M governed)
            allocate resource/allocate-run!
            child (atom nil)]
        (with-redefs [resource/allocate-run!
                      (fn [r id parent grant opts]
                        (allocate r id parent grant opts)
                        (reset! child id)
                        (throw (ex-info "ack lost" {})))]
          (is (thrown? Throwable
                       (spindel/with-world (:ctx room)
                         (program/on-granted-worker! room job :judge {resource/microdollars 50000M}
                                                     (fn [_ _] (is false "no work after failed admission")))))))
        (is (uuid? @child))
        (is (= 100000M (left room job)))
        (is (nil? (lifecycle/closure-state (resource/run-wallet-id @child))))
        (end-run! room job)
        (is (= 100000M (usd room)))))))

(deftest d6-a-judge-is-paid-from-a-grant-of-its-own
  (with-ledger-room :law-omp-judge
    (fn [room]
      (let [judge-model (atom model)
            asks (atom 1)
            ;; called when the judge has made its calls
            asked (atom (fn []))
            judged (evaluation/make-evaluator
                    {:id :law-omp/judged :version 1
                     :observe (fn [{:keys [default]}]
                                (let [answers (vec (repeatedly
                                                    @asks
                                                    #(let [{:keys [error usage] :as r}
                                                           (llm-call/cheap-llm-call "judge" "the answer" {:model @judge-model :max-tokens 50})]
                                                       (when-not error
                                                         (resource/charge-usage! @judge-model usage {:settled? (:usage-settled r) :priced (:priced r)}))
                                                       (cond (:budget-refused? r) :refused error :failed :else :judged))))]
                                  (@asked)
                                  (assoc default :judgement (if (every? #{:judged} answers) :judged :refused)
                                         :answers answers)))
                     :verify (fn [_ evidence]
                               {:checks {:judged? (= :judged (:judgement evidence))}
                                :reward (if (= :judged (:judgement evidence)) 1.0 0.0)})})
            environment (environment/make-environment
                         {:id :law-omp/judge :task {:q 1}
                          :verifier {:id :law-omp/judged :version 1}
                          :limits {:timeout-ms 60000 :cancel-timeout-ms 5000}
                          :world {:isolation :ctx :settlement :discard}})
            unpaid (team {:kind :sci :source "(ns law.omp)\n(defn main [_] :done)"
                          :entrypoint 'law.omp/main :args [] :timeout-ms 60000})
            judge! (fn [job judge-grant]
                     (spindel/with-world (:ctx room)
                       (spindel/value (evaluation/evaluate room unpaid :candidate environment judged
                                                           (cond-> {:parent-run job}
                                                             judge-grant (assoc :judge-grant judge-grant))))))
            bound (call-bound room)
            ;; what one call of the judge reserves
            judge-bound (atom nil)
            judge-spend #(get-in % [:attempt-receipt :attempt/metrics :judge-spend])]
        (ts/mint! room {:id (random-uuid) :resources {resource/microdollars 1000000M}})
        (testing "the judge's grant is a wallet of its own, split from the experiment's: each call reserves from it"
          (let [job (start-run! room nil 100000M governed)
                result (judge! job (* 3 bound))
                [judge :as judges] (judge-runs room job)]
            (is (= 1.0 (get-in result [:attempt-receipt :attempt/reward])))
            (is (= 1 (count @entered)))
            (is (pos? (first @entered)) "the judge's call reserved a bound")
            (reset! judge-bound (first @entered))
            (is (= 1 (count judges)) "the observation is a Run of its own")
            (is (= job (:run/parent judge)))
            (is (= :completed (:run/status judge)))
            (testing "its statement: granted exactly the judge's grant, charged the call, the rest returned"
              (let [s (statement/statement room (:run/id judge))]
                (is (= (* 3 bound) (:granted s)))
                (is (= call-cost (get-in s [:totals :charged])))
                (is (= (- (* 3 bound) call-cost) (:returned s)))
                (is (zero? (:left s)))
                (is (zero? (get-in s [:totals :outstanding] 0M)) "no reservation is left behind its closed wallet")))
            (is (= (- 100000M call-cost) (left room job)) "the experiment's wallet paid the judge's call, once")
            (testing "the judge's spend is the ledger's"
              (is (= call-cost (bigdec (:microdollars (judge-spend result)))))
              (is (= (* 3 bound) (bigdec (get-in (judge-spend result) [:ledger :granted]))))
              (is (= call-cost (bigdec (get-in (judge-spend result) [:ledger :charged])))))
            (end-run! room job)))
        (testing "subscription judges need a grant and record list price separately from bills"
          (registry/register-model! {:id "law-omp-sub" :provider provider-key
                                     :pricing {:input 0.0 :output 0.0} :list-price-of model})
          (reset! judge-model "law-omp-sub")
          (reset! entered [])
          (let [job (start-run! room nil 100000M governed)]
            (is (= :refused (get-in (judge! job nil) [:evidence :judgement])))
            (is (empty? @entered))
            (let [spend (judge-spend (judge! job (* 3 bound)))]
              (is (= 1 (count @entered)))
              (is (zero? (:microdollars spend)))
              (is (= call-cost (bigdec (:notional-microdollars spend))))
              (is (= (- 100000M call-cost) (left room job))))
            (end-run! room job))
          (reset! judge-model model))
        (testing "the judge's grant bounds the judge, whatever the experiment's wallet holds"
          (reset! entered [])
          (reset! asks 2)
          (let [job (start-run! room nil 100000M governed)
                ;; one call's bound, and what a first call leaves does not
                ;; cover a second
                result (judge! job (+ @judge-bound 1M))]
            (is (= [:judged :refused] (get-in result [:evidence :answers])))
            (is (= 1 (count @entered)) "the second call was refused before it was sent")
            (is (= (- 100000M call-cost) (left room job)) "nothing beyond the judge's grant left the experiment's wallet")
            (is (= 1 (get-in (judge-spend result) [:ledger :refused])))
            (end-run! room job))
          (reset! asks 1))
        (testing "a judge's grant the experiment's wallet does not cover starts no observation"
          (reset! entered [])
          (let [job (start-run! room nil 100M governed)]
            (is (thrown? Throwable (judge! job (* 3 bound))))
            (is (empty? @entered))
            (is (= 100M (left room job)))
            (end-run! room job)))
        (testing "without a grant the judge calls no model that costs, although the experiment's wallet could pay"
          (reset! entered [])
          (let [job (start-run! room nil 100000M governed)
                result (judge! job nil)]
            (is (empty? @entered) "refused before it was sent")
            (is (= :refused (get-in result [:evidence :judgement])))
            (is (= 100000M (left room job)))
            (is (empty? (judge-runs room job)))
            (is (nil? (judge-spend result)))
            (end-run! room job)))
        ;; Review 2, finding 8 kept the judge of an admission-only parent (a
        ;; sandbox child experiment's job, whose plan has no judge term)
        ;; charged after its call. Review 3, finding 3: that is paid work
        ;; without a grant too, so it is refused; the parent's admissions
        ;; stay its cells'.
        (testing "nor under a parent governed by admissions alone"
          (reset! entered [])
          (let [job (random-uuid) trigger (d/message :test :_runs "run" nil {:role :user})
                admissions #(get (resource/run-balance room job) resource/model-dispatches 0M)
                before (usd room)]
            (d/post! room trigger)
            (run/start! room :test trigger nil {:id job})
            (resource/install-unit! room {:symbol resource/model-dispatches :name "Admission" :precision 0})
            (ts/mint! room {:id (random-uuid) :resources {resource/model-dispatches 1M}})
            (resource/allocate-run! room job nil {resource/model-dispatches 1M} nil)
            (is (= {:admission? true :money-governed? false}
                   (select-keys (resource/model-scope room job) [:admission? :money-governed?])))
            (let [result (judge! job nil)]
              (is (= :refused (get-in result [:evidence :judgement])))
              (is (empty? @entered) "no call was sent")
              (is (= before (usd room)) "and the Room's account paid nothing")
              (is (= 1M (admissions)) "nor the job's admissions"))
            (end-run! room job)))
        (testing "a settlement that kept failing during the judge's call is settled before the judge's wallet closes"
          (reset! entered [])
          (let [job (start-run! room nil 100000M governed)
                submit @#'dispatch/submit-settlement!
                failing? (atom true)
                failed (atom 0)]
            ;; every submission of the settlement fails while the judge
            ;; works; only the reconciliation after it can settle the call
            (reset! asked #(reset! failing? false))
            (binding [lifecycle/*close-await-ms* 5000]
              (with-redefs-fn {#'dispatch/submit-settlement!
                               (fn [{:keys [id settle-command] :as record}]
                                 (if (and settle-command @failing?)
                                   (do (swap! failed inc)
                                       (throw (ex-info "Model dispatch accounting requires reconciliation"
                                                       {:type ::dispatch/dispatch-accounting-failed :dispatch id :phase :settlement})))
                                   (submit record)))}
                (fn []
                  (let [result (judge! job (* 3 bound))
                        [judge] (judge-runs room job)
                        s (statement/statement room (:run/id judge))]
                    (is (pos? @failed) "the judge's settlement failed while it worked")
                    (is (= 1 (count @entered)))
                    (is (= call-cost (get-in s [:totals :charged])) "the call is settled at its cost, not left reserved")
                    (is (zero? (get-in s [:totals :outstanding] 0M)))
                    (is (= (- (* 3 bound) call-cost) (:returned s)))
                    (is (= (- 100000M call-cost) (left room job))
                        "the experiment's wallet has the rest of the judge's grant back")
                    (is (= call-cost (bigdec (get-in (judge-spend result) [:ledger :charged]))))))))
            (reset! asked (fn []))
            (end-run! room job)))))))

;; ---------------------------------------------------------------------------
;; M1: an experiment's job Run is its wallet

(deftest m1-an-experiments-cells-are-granted-from-its-job-runs-wallet
  (with-ledger-room :law-omp-experiment
    (fn [room]
      (let [candidates (team (looping 2 {:budget-dollars 0.05}))
            definition (experiment/make-experiment
                        {:id :law-omp/experiment
                         :dataset (experiment/make-dataset
                                   {:id :law-omp/data
                                    :environments [(env :law-omp/cell-a) (env :law-omp/cell-b)]})
                         :candidates [(roster/agent candidates :candidate)]})
            plan (runner/funding-plan candidates definition {})]
        (testing "what it may cost at most is known before it starts"
          (is (= 100000M (:total plan)) "two cells, each granted the candidate's budget")
          (is (= {:total-dollars 0.1 :grants-dollars 0.1 :judge-dollars 0.0 :cells 2
                  :cell-grants [{:dollars 0.05 :basis :explicit :cells 2}]}
                 (funding/summary plan)))
          (is (= ::funding/over-total
                 (refusal #(runner/funding-plan candidates definition {:max-total-dollars 0.09})))))
        ;; D8: the job mints nothing. Its operator paid the total into the
        ;; Room's development account, and the plan names it as its source
        ;; (before, the job authorized its own total in the root).
        (resource/pay-in! room {:microdollars 100000M :who "test" :why "the experiment's cells"})
        (let [result (runner/run-funded room {:capabilities {:evaluator scorer} :team candidates
                                              :experiment definition :benchmark :law-omp
                                              :funding (assoc plan :source :development :amount 100000M)})
              attempts (:attempts result)]
          (is (= 2 (count attempts)))
          (is (every? #(= :completed (get-in % [:attempt/receipt :attempt/status])) attempts))
          (is (= 4 (count @entered)) "every call went through the gateway, reserved")
          (is (every? pos? @entered))
          (testing "the source was debited the total and got back what was not spent"
            (is (= (- 100000M (* 4 call-cost)) (usd room))))
          (testing "each cell's Run was the job Run's child with a wallet of its own"
            (doseq [a attempts
                    :let [run-id (get-in a [:attempt/receipt :attempt/run-id])
                          r (run/run room run-id)]]
              (is (uuid? (:run/parent r)))
              (is (= {:money-governed? true :list-price? true}
                     (select-keys (resource/run-dispatch-policy room run-id) [:money-governed? :list-price?])))))
          ;; review 2, finding 14: the `run_spend` op's data for a job of
          ;; more than one cell
          (testing "the job's statement, as the run_spend op gives it, shows the experiment: its cells and what each cost"
            (let [job (:run/parent (run/run room (get-in (first attempts) [:attempt/receipt :attempt/run-id])))
                  s (#'dvergr.ops/run-spend-data room job)
                  cost (double (/ call-cost 1000000M))]
              (is (:available s))
              (is (= 0.1 (:granted s)))
              (is (= [] (:calls s) (:refused s)) "the job made no call of its own")
              (is (= 2 (count (:children s))))
              (is (= #{(str (get-in (first attempts) [:attempt/receipt :attempt/run-id]))
                       (str (get-in (second attempts) [:attempt/receipt :attempt/run-id]))}
                     (set (map :run (:children s)))))
              (doseq [c (:children s)]
                (is (= 0.05 (:granted c)))
                (is (= 2 (get-in c [:totals :calls])))
                (is (= 0 (get-in c [:totals :refused])) "a count, not an amount")
                (is (< (Math/abs (- (:charged c) (* 2 cost))) 1e-12)))
              (is (< (Math/abs (- (:charged s) (* 4 cost))) 1e-12) "what the experiment cost: its cells' calls")
              (is (== 0 (:charged-list s)) "none of it at a subscription's list price")
              (is (not (contains? s :unpaid)))
              (is (< (Math/abs (- (:returned s) (- 0.1 (* 4 cost)))) 1e-12) "the rest went back to the source"))))))))

;; ---------------------------------------------------------------------------
;; D2: an evaluation can spend only its grant

(deftest d2-a-grant-is-a-hard-ceiling
  (with-ledger-room :law-omp-grant
    (fn [room]
      (let [bound (call-bound room)
            _ (ts/mint! room {:id (random-uuid) :resources {resource/microdollars 1000000M}})
            job (start-run! room nil 500000M governed)
            ;; the first call fits the grant; the second lacks 100, the third 300
            grant (+ bound 100M)
            child! (fn [opts] (start-run! room job grant opts))]
        (testing "the second call cannot draw from the parent"
          (let [cell (child! nil)]
            (is (= {:money-governed? true :list-price? true}
                   (select-keys (resource/run-dispatch-policy room cell) [:money-governed? :list-price?]))
                "a child granted money is governed as its parent is")
            (is (= :answered (call! room cell)))
            (is (= ::dispatch/insufficient-funds (call! room cell)))
            (is (= (- grant call-cost) (left room cell)))
            (is (= (- 500000M grant) (left room job)) "nothing was drawn from the experiment's wallet")
            (end-run! room cell)
            (is (= (- 500000M call-cost) (left room job)) "what the cell did not spend returned")))
        (is (= ::resource/invalid-dispatch-policy
               (refusal #(child! {:draw-from [(resource/run-wallet-id job)] :overdraft 100M}))))
        (end-run! room job)))))

(deftest d2-an-evaluation-cannot-extend-its-grant
  (with-ledger-room :law-omp-cell-grant
    (fn [room]
      (let [_ (resource/pay-in! room {:microdollars 1000000M :who "test" :why "a grant"})
            pilot (evaluate! room (team (looping 1 nil)) (env :law-omp/pilot) {:grant {resource/microdollars 1000000M}})
            bound (first @entered)
            _ (reset! entered [])
            _ (ts/mint! room {:id (random-uuid) :resources {resource/microdollars 500000M}})
            job (start-run! room nil 500000M governed)
            grant (+ bound 300M)]
        (is (= 1.0 (get-in pilot [:attempt-receipt :attempt/reward])))
        (let [opts {:parent-run job :grant {resource/microdollars grant}}
              candidates (team (looping 5 nil))
              e (env :law-omp/fixed)]
          (is (= ::evaluation/unknown-evaluation-options
                 (refusal #(evaluation/validate-evaluation room candidates :candidate e scorer
                                                           (assoc opts :overdraft 100M)))))
          (let [result (evaluate! room candidates e opts)]
            (is (= :budget (get-in result [:attempt-receipt :attempt/metrics :stopped-by])))
            (is (= 2 (count @entered)))
            (is (= (- 500000M (* 2 call-cost)) (left room job))
                "unused funds return to the job, which never pays a third call")))
        (end-run! room job)))))

;; ---------------------------------------------------------------------------
;; D4: a cell's grant is sized to its work

(deftest d4-a-cells-grant-is-derived-from-its-work-unless-a-budget-is-named
  (let [llm (fn [program policy]
              (roster/agent (roster/make-agent (roster/make-roster {:id :law-omp-d4})
                                               {:id :candidate :tools #{} :sandbox #{}
                                                :model-policy policy :program program})
                            :candidate))
        cheap {:provider provider-key :model model}
        opus {:provider :anthropic :model "claude-opus-5-5"}
        e (env :law-omp/d4)]
    (testing "no budget named: its bound on model calls times one worst-case call"
      (let [call (funding/worst-case-call "claude-opus-5-5" nil)
            g (funding/cell-grant (llm {:kind :llm :max-model-steps 40} opus) e)]
        (is (= {:basis :derived :calls 40 :call-microdollars call :microdollars (* 40 call)} g))
        (is (> (:microdollars g) funding/floor-microdollars))
        (is (= (* 128 call) (:microdollars (funding/cell-grant (llm {:kind :llm} opus) e)))
            "an LLM program that names no step bound has the default, 128")
        (is (< (funding/worst-case-call "claude-opus-5-5" 1000) call)
            "a lower output limit is a lower worst case")
        (is (= (* 40 (funding/worst-case-call "claude-opus-5-5" 1000))
               (:microdollars (funding/cell-grant (llm {:kind :llm :max-model-steps 40 :max-output-tokens 1000} opus) e))))))
    (testing "at least the floor, $2"
      (let [g (funding/cell-grant (llm {:kind :llm :max-model-steps 3} cheap) e)]
        (is (= :derived (:basis g)))
        (is (< (* (:calls g) (:call-microdollars g)) funding/floor-microdollars))
        (is (= 2000000M funding/floor-microdollars (:microdollars g)))))
    (testing "a named budget is the grant: the program's, the environment's, the least of both"
      (is (= {:microdollars 50000M :basis :explicit}
             (funding/cell-grant (llm {:kind :llm :max-model-steps 40 :budget-dollars 0.05} opus) e)))
      (let [limited (environment/make-environment
                     {:id :law-omp/d4-limited :task {:q 1} :verifier {:id :law-omp/completion :version 1}
                      :limits {:timeout-ms 60000 :cancel-timeout-ms 5000 :budget-dollars 0.02}
                      :world {:isolation :ctx :settlement :discard}})]
        (is (= {:microdollars 20000M :basis :explicit}
               (funding/cell-grant (llm {:kind :llm :budget-dollars 0.05} opus) limited)))
        (is (= {:microdollars 20000M :basis :explicit}
               (funding/cell-grant (llm {:kind :llm} opus) limited)))))
    (testing "a candidate that calls no model that costs is granted nothing"
      (is (nil? (funding/cell-grant (llm {:kind :echo} nil) e))))
    (testing "the total is known before anything starts"
      (let [candidates (roster/make-agent (roster/make-roster {:id :law-omp-d4-team})
                                          {:id :candidate :tools #{} :sandbox #{}
                                           :model-policy cheap :program {:kind :llm :max-model-steps 3}})
            definition (experiment/make-experiment
                        {:id :law-omp/d4-experiment
                         :dataset (experiment/make-dataset {:id :law-omp/d4-data
                                                            :environments [(env :law-omp/d4-a) (env :law-omp/d4-b)]})
                         :candidates [(roster/agent candidates :candidate)] :repetitions 3})
            plan (runner/funding-plan candidates definition {})]
        (is (= {:total-dollars 12.0 :grants-dollars 12.0 :judge-dollars 0.0 :cells 6
                :cell-grants [{:dollars 2.0 :basis :derived :cells 6}]}
               (funding/summary plan)))
        (is (= ::funding/over-total
               (refusal #(runner/funding-plan candidates definition {:max-total-dollars 11.99}))))))))

;; ---------------------------------------------------------------------------
;; Review 2, findings 5 and 11: an Attempt's spend keeps the spend contract.
;; `:microdollars` is what was paid; what a subscription's calls are worth at
;; list price is notional money, in its own field; reservations that are not
;; settled yet are named as provisional.

(deftest a-spend-keeps-what-was-paid-apart-from-list-price-money
  (let [statement (fn [m] (merge {:granted 5000M :returned 0M :children []
                                  :totals {:calls 2 :refused 0 :reserved 0M :settled 0M :released 0M
                                           :forfeited 0M :direct 0M :outstanding 0M}}
                                 m))
        spend (fn [usage s] (:spend (statement/reconcile (merge {:priced? true :tokens {:input 10 :output 2}} usage) s)))]
    (testing "a subscription's calls: nothing was paid, the ledger's charge is notional"
      (let [s (spend {:microdollars 0 :notional-microdollars 880}
                     (statement {:calls [{:basis :list}] :subtree-charged 900M :subtree-charged-list 900M}))]
        (is (= 0 (:microdollars s)))
        (is (= 900 (:notional-microdollars s)))
        (is (= 900 (get-in s [:ledger :charged])))))
    (testing "billed calls: the charge is what was paid, and no notional money appears"
      (let [s (spend {:microdollars 690}
                     (statement {:calls [{:basis :billed}] :subtree-charged 700M :subtree-charged-list 0M}))]
        (is (= 700 (:microdollars s)))
        (is (not (contains? s :notional-microdollars)))))
    (testing "a Run of both: the billed part is paid, all of it is the worth at list price"
      (let [s (spend {:microdollars 400 :notional-microdollars 1000}
                     (statement {:calls [{:basis :list} {:basis :billed}]
                                 :subtree-charged 1000M :subtree-charged-list 600M}))]
        (is (= 400 (:microdollars s)))
        (is (= 1000 (:notional-microdollars s)))))
    (testing "reservations not settled yet are counted at their bound, and named"
      (let [settled (spend {:microdollars 700}
                           (statement {:calls [{:basis :billed}] :subtree-charged 700M :subtree-charged-list 0M}))
            pending (spend {:microdollars 700}
                           (statement {:calls [{:basis :billed}] :subtree-charged 1200M :subtree-charged-list 0M
                                       :totals {:calls 2 :outstanding 300M}
                                       :children [{:totals {:outstanding 150M}
                                                   :children [{:totals {:outstanding 50M}}]}]}))]
        (is (not (contains? settled :provisional-microdollars)))
        (is (= 1200 (:microdollars pending)))
        (is (= 500 (:provisional-microdollars pending)))))))

;; ---------------------------------------------------------------------------
;; Review 2, finding 3: a granted candidate whose model no Run on a grant can
;; call is refused in the funding plan, with the reason, before anything
;; starts; it was an infrastructure fault of every cell at its first call.

(deftest a-granted-candidate-on-a-model-that-cannot-be-bounded-is-refused-before-anything-starts
  (let [candidate (fn [model-id]
                    (roster/make-agent (roster/make-roster {:id :law-omp-unboundable})
                                       {:id :candidate :tools #{} :sandbox #{}
                                        :model-policy {:provider provider-key :model model-id}
                                        :program {:kind :llm :max-model-steps 3}}))
        definition (fn [team]
                     (experiment/make-experiment
                      {:id :law-omp/unboundable
                       :dataset (experiment/make-dataset {:id :law-omp/unboundable-data
                                                          :environments [(env :law-omp/unboundable-a)]})
                       :candidates [(roster/agent team :candidate)]}))
        plan! (fn [model-id]
                (let [team (candidate model-id)]
                  (try (runner/funding-plan team (definition team) {:source :development :amount-dollars 5.0})
                       (catch clojure.lang.ExceptionInfo e (ex-data e)))))
        cli-only (reify dvergr.model.provider/LLMProvider (provider-id [_] :law-omp-cli)
                   dvergr.model.provider/DirectChat (direct-chat [_ _ _] (throw (AssertionError. "never called"))))]
    (registry/register-model! {:id "law-omp-unpriced" :provider provider-key})
    (registry/register-model! {:id "law-omp-free" :provider provider-key :pricing {:input 0.0 :output 0.0}})
    (registry/register-model! {:id "law-omp-cli-model" :provider :law-omp-cli :pricing {:input 1.0 :output 2.0}})
    (testing "a priced model is planned"
      (is (pos? (:total (plan! model))))
      (is (nil? (funding/unboundable (roster/agent (candidate model) :candidate)))))
    (testing "a model priced at zero can be bounded (at nothing): planned"
      (is (pos? (:total (plan! "law-omp-free")))))
    (testing "a model without a price: no bound of a call's cost can be reserved"
      (is (= {:type ::funding/unboundable :candidates {:candidate {"law-omp-unpriced" :unpriced}}}
             (plan! "law-omp-unpriced"))))
    (testing "a model the registry does not know"
      (is (= {:type ::funding/unboundable :candidates {:candidate {"law-omp-nowhere" :unknown-model}}}
             (plan! "law-omp-nowhere"))))
    (testing "a provider that answers through a CLI whose call cannot be bounded (the Codex CLI fallback)"
      (with-redefs [providers/get-provider (fn [k] (when (= :law-omp-cli k) cli-only))]
        (is (= {:type ::funding/unboundable :candidates {:candidate {"law-omp-cli-model" :unbounded-provider}}}
               (plan! "law-omp-cli-model")))))
    (testing "what the plan refuses is what the call would refuse: the unpriced model's first call faults, unsent"
      (with-ledger-room :law-omp-unboundable
        (fn [room]
          (resource/pay-in! room {:microdollars 1000000M :who "test" :why "a grant"})
          (let [run-id (start-run! room nil 100000M governed)]
            (is (= ::dispatch/unbounded-dispatch
                   (binding [resource/*model-scope* (resource/model-scope room run-id)]
                     (refusal #(model-chat/chat [{:role "user" :content "hello"}]
                                                {:model "law-omp-unpriced" :max-tokens 100})))))
            (is (= [] @entered) "nothing reached the transport")
            (end-run! room run-id)))))
    (testing "a workflow's attempts are refused the same way"
      (with-ledger-room :law-omp-unboundable-workflow
        (fn [room]
          (with-redefs [dvergr.agent.workflow/candidates
                        (fn [_] {:team (candidate "law-omp-unpriced") :ids [:candidate]})]
            (is (= ::funding/unboundable
                   (refusal #(dvergr.agent.workflow/start room {:task "t" :source :development :amount-dollars 5.0
                                                                :validate-only? true}))))))))))

;; ---------------------------------------------------------------------------
;; D7: a Run's statement is read from the ledger, and so is an Attempt's spend

(defn- broken [_] (throw (IllegalStateException. "the connection broke")))
(defn- refused-400 [_]
  {:status 400 :body (ByteArrayInputStream. (.getBytes "{\"error\":{\"message\":\"bad request\"}}" "UTF-8"))})

(deftest d7-a-runs-statement-lists-each-call-with-what-it-reserved-settled-released-and-forfeited
  (with-ledger-room :law-omp-statement
    (fn [room]
      (let [bound (call-bound room)
            grant (* 3 bound)
            run-id (start-run! room nil grant governed)]
        (is (= :answered (call! room run-id)))
        (reset! transport broken)
        (is (not= :answered (call! room run-id)))
        (reset! transport refused-400)
        (is (not= :answered (call! room run-id)))
        (let [s (statement/statement room run-id)
              calls (:calls s)]
          (is (= grant (:granted s)))
          (is (empty? (:draws s)))
          (is (= [1 2 3] (map :ordinal calls)))
          (is (= [:settle :forfeit :release] (map :outcome calls)))
          (is (= [model model model] (map :model calls)))
          (is (= [:billed :billed :billed] (map :basis calls)))
          (is (= [{:input 100 :output 50} nil nil] (map :tokens calls)))
          (is (= [[bound call-cost (- bound call-cost) 0M]
                  [bound 0M 0M bound]
                  [bound 0M bound 0M]]
                 (map (juxt :reserved :settled :released :forfeited) calls)))
          (is (every? #(= (:reserved %) (+ (:settled %) (:released %) (:forfeited %))) calls)
              "every reservation is accounted for")
          ;; review 2: the totals also say what was charged at list price
          ;; (none: these calls are billed), what stayed unpaid and how many
          ;; calls were refused
          (is (= {:calls 3 :refused 0 :reserved (* 3 bound) :settled call-cost :released (- (* 2 bound) call-cost)
                  :forfeited bound :outstanding 0M :direct 0M :charged (+ call-cost bound)
                  :charged-list 0M :unpaid 0M
                  :tokens {:input 100 :output 50}}
                 (:totals s)))
          (is (= (- grant call-cost bound) (:left s) (left room run-id))))
        (end-run! room run-id)
        (let [s (statement/statement room run-id)]
          (is (= (- grant call-cost bound) (:returned s)) "what was left returned where the grant came from")
          (is (= 0M (:left s))))
        (testing "a Run without a wallet has no statement"
          (is (nil? (statement/statement room (random-uuid)))))))))

(deftest a-hire-can-draw-its-first-call-and-returns-the-rest
  (with-ledger-room :law-draw-hire
    (fn [room]
      (resource/pay-in! room {:microdollars 1000000M :who "test" :why "host draws"})
      (let [agents (roster/make-agent (roster/make-roster)
                                      {:id :candidate :tools #{} :sandbox #{}
                                       :model-policy {:provider provider-key :model model}
                                       :program {:kind :llm :max-model-steps 2 :budget-dollars 1.0
                                                 :max-output-tokens 512 :auto-compact? false}})
            chain [(resource/funding-wallet room)]]
        (doseq [setup [nil (operation/named ::setup (constantly nil))]]
          (let [before (usd room)
                op-id (random-uuid)
                estimate (program/preview-llm (roster/agent agents :candidate) "hi")
                handle (program/hire-prepared-in! room room agents :candidate {:task "hi" :op-id op-id}
                                                  setup nil {:allocation (assoc governed :draw-from chain)})
                result @handle
                id (:run/id result)
                s (statement/statement room id)]
            (is (= 512 (:output-reserve estimate)))
            (is (:fits? estimate))
            (is (= (:prompt-id estimate) (get-in result [:run/metrics :prompt-id])))
            (is (not= op-id id))
            (is (= [id :completed true call-cost]
                   ((juxt :run :execution-status :settled? :charged) (harness/receipt room op-id))))
            (is (= :completed (:run/status result)) (pr-str (select-keys result [:run/status :run/error :run/reason])))
            (is (some? (lifecycle/wallet-seal room (resource/run-wallet-id id))))
            (is (= 0M (:granted s)))
            (is (= call-cost (get-in s [:totals :charged])))
            (is (= (:drawn s) (+ call-cost (:returned s))))
            (is (= call-cost (- before (usd room))))))))))

(deftest d7-a-statement-shows-host-funding-chain-draws-and-child-runs
  (with-ledger-room :law-omp-statement-tree
    (fn [room]
      (let [bound (call-bound room)
            job (start-run! room nil 500000M governed)
            grant (+ bound 100M)
            cell (start-run! room job grant {:draw-from [(resource/run-wallet-id job)]
                                             ::child? true})]
        (is (= :answered (call! room cell)))
        (is (= :answered (call! room cell)))
        (let [s (statement/statement room cell)]
          (is (= grant (:granted s)) "a draw is not the grant")
          (is (= 100M (:drawn s)))
          (is (= [{:from (resource/run-wallet-id job) :microdollars 100M}]
                 (:draws s))
              "each draw names where it came from and how much"))
        (end-run! room cell)
        (let [tree (statement/subtree room job)]
          (is (= 500000M (:granted tree)))
          (is (= 0 (get-in tree [:totals :calls])) "the job made no call itself")
          (is (= [{:run cell :calls 2 :charged (* 2 call-cost)}]
                 (map (fn [c] {:run (:run c) :calls (get-in c [:totals :calls]) :charged (:charged c)})
                      (:children tree))))
          (is (= (* 2 call-cost) (:subtree-charged tree))))
        (end-run! room job)))))

(defn- attempts-of [room]
  (room-store/-list-attempts (:store room) (room-store/conversation-id room) {}))

(defn- caused-by [^Throwable t type]
  (boolean (some #(= type (:type (ex-data %))) (take-while some? (iterate ex-cause t)))))

(deftest d7-an-attempts-spend-is-what-the-ledger-charged
  (with-ledger-room :law-omp-spend
    (fn [room]
      (resource/pay-in! room {:microdollars 200000M :who "test" :why "a grant"})
      (testing "the receipt's spend is the Run's statement"
        (let [r (evaluate! room (team (looping 2 nil)) (env :law-omp/spend) {:grant {resource/microdollars 100000M}})
              receipt (:attempt-receipt r)
              spent (get-in receipt [:attempt/metrics :spend])
              s (statement/statement room (:attempt/run-id receipt))]
          (is (= 2 (count @entered)))
          (is (= (* 2 call-cost) (get-in s [:totals :charged])))
          (is (== (get-in s [:totals :charged]) (:microdollars spent)))
          ;; review 2: the receipt's ledger block also carries what the
          ;; report shows: granted, charged, returned, refused calls
          (is (= (statement/plain (merge (select-keys (:totals s) [:calls :refused :reserved :settled :released :forfeited :direct])
                                         {:granted 100000M :charged (* 2 call-cost) :returned (- 100000M (* 2 call-cost))}))
                 (:ledger spent)))
          (is (not (contains? spent :notional-microdollars)) "billed calls: the bill is the cost")
          (is (= {:input 200 :output 100} (get-in s [:totals :tokens])
                 (select-keys (:tokens spent) [:input :output]))
              "the tokens the Run reported are the tokens the ledger's calls settled")))
      (testing "a forfeited reservation is part of the cost though no usage reports it"
        (reset! entered [])
        (reset! transport broken)
        (let [r (evaluate! room (team (looping 1 nil)) (env :law-omp/spend-forfeit) {:grant {resource/microdollars 100000M}})
              spent (get-in r [:attempt-receipt :attempt/metrics :spend])]
          (is (= 1 (count @entered)))
          (is (== (first @entered) (:microdollars spent)) "the whole reservation")
          (is (== (first @entered) (get-in spent [:ledger :forfeited])))))
      (testing "usage a Run reports that cost more than its wallet was charged is a fault: no Attempt"
        (reset! transport (fn [_] (answered)))
        (let [before (count (attempts-of room))
              ;; an observer that reports provider usage no ledger entry paid
              unpaid (evaluation/make-evaluator
                      {:id :law-omp/completion :version 1
                       :observe (fn [{:keys [default]}]
                                  (assoc default :spend (spend/of-usage model {:input-tokens 100000 :output-tokens 0})))
                       :verify (fn [_ _] {:checks {:completed? true} :reward 1.0})})
              error (try (spindel/with-world (:ctx room)
                           (spindel/value (evaluation/evaluate room (team (looping 1 nil)) :candidate
                                                               (env :law-omp/spend-mismatch) unpaid
                                                               {:grant {resource/microdollars 100000M}})))
                         nil
                         (catch Throwable t t))]
          (is (some? error))
          (is (caused-by error ::evaluation/spend-mismatch))
          (is (= before (count (attempts-of room))) "nothing was certified"))))))

(deftest d7-a-resumed-experiment-does-not-charge-a-settled-cell-again
  (with-ledger-room :law-omp-resume
    (fn [room]
      (let [candidates (team (looping 2 {:budget-dollars 0.05}))
            definition (experiment/make-experiment
                        {:id :law-omp/resume
                         :dataset (experiment/make-dataset
                                   {:id :law-omp/resume-data
                                    :environments [(env :law-omp/resume-a) (env :law-omp/resume-b)]})
                         :candidates [(roster/agent candidates :candidate)]})
            ;; D8: paid in once by the test's operator; each run names the
            ;; development account as its source
            _ (resource/pay-in! room {:microdollars 100000M :who "test" :why "the experiment's cells"})
            run! #(runner/run-funded room {:capabilities {:evaluator scorer} :team candidates
                                           :experiment definition :benchmark :law-omp :resume? true
                                           :funding (runner/funding-plan candidates definition
                                                                         {:source :development :amount-dollars 0.1})})
            spends (fn [result] (set (map #(get-in % [:attempt/receipt :attempt/metrics :spend]) (:attempts result))))
            first-run (run!)
            balance (usd room)
            again (run!)]
        (is (= 4 (count @entered)))
        (is (= (- 100000M (* 4 call-cost)) balance))
        (testing "the second run keeps both cells: no call, no charge, the same spend"
          (is (every? :resumed? (:results again)))
          (is (= 4 (count @entered)) "nothing reached the transport again")
          (is (= balance (usd room)) "nothing was authorized or consumed again")
          (is (= (spends first-run) (spends again)))
          (is (= #{(* 2 (long call-cost))} (set (map :microdollars (spends again))))))))))
