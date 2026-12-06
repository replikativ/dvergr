(ns dvergr.agent.provenance-test
  "The provenance contract of an exported trajectory: who writes each
   public metric of a receipt (one certification boundary), the stamp that
   says so and the projection that reads only stamped receipts, exact tool
   arguments, tool-use positions and the strict occurrence join, and the
   export path's resource bounds."
  (:require [boring.core :as boring]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [dvergr.agent.attempt :as attempt]
            [dvergr.agent.conversation :as conversation]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.grounds :as grounds]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.agent.trajectory :as trajectory]
            [dvergr.cbor :as cbor]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.chat.compaction :as compaction]
            [dvergr.chat.context :as chat-context]
            [dvergr.chat.schema :as chat-schema]
            [dvergr.discourse :as d]
            [dvergr.model.api.codex-subscription :as codex]
            [dvergr.model.registry :as model-registry]
            [dvergr.room.registry :as rreg]
            [dvergr.room.run-traces :as run-traces]
            [dvergr.room.store :as store]
            [dvergr.room.store.datahike :as dhs]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [hasch.core :as hasch]
            [malli.core :as m]
            [org.replikativ.spindel.core :as spindel]))

;; ---------------------------------------------------------------------------
;; Fixtures

(def ^:private exact-evaluator
  (evaluation/make-evaluator
   {:id :provenance-test/exact :version 1 :basis "provenance-test:v1"
    :public-checks #{:exact?}
    :observe (fn [{:keys [default]}] default)
    :verify (fn [definition evidence]
              (let [ok? (= (:environment/task definition) (:result evidence))]
                {:checks {:exact? ok?} :reward (if ok? 1.0 0.0)}))}))

(def ^:private evaluators {(:ref exact-evaluator) exact-evaluator})

(defn- environment
  ([id] (environment id {}))
  ([id world]
   (environment/make-environment
    {:id id :task "answer"
     :verifier {:id :provenance-test/exact :version 1 :basis "provenance-test:v1"}
     :limits {:timeout-ms 20000 :cancel-timeout-ms 5000}
     :world (merge {:isolation :ctx :settlement :discard} world)})))

(defn- team []
  (-> (roster/make-roster {:id :provenance-test/team})
      (roster/make-agent {:id :alpha :program {:kind :echo}})))

(defn- with-room [id f]
  (let [room (d/make-room {:id id :ctx (rctx/world) :store (memory/make)})]
    (try (spindel/with-world (:ctx room)
           (rreg/register! room)
           (f room))
         (finally (d/close-room! room)))))

(defn- refusal [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(def ^:private receipt-opts
  {:run-id #uuid "5b8a3f0e-4c1d-4b6e-9a51-3f2d9c0e7a11" :provider :dvergr :model "echo" :status :failed
   :started-at 1 :elapsed-ms 1 :metrics (assoc (#'conversation/agent-provenance (roster/agent (team) :alpha)) :host-note "fine")
   :checks {:exact? false :derived? true} :reward 0.0})

(def ^:private case-def (environment :provenance-test/case))

(def ^:private public-values
  ;; every public metric, well-typed; the experiment key is the case's own
  ;; content id, as a host that wrote it could have
  {:experiment-content-id #uuid "11111111-2222-4333-8444-555555555555"
   :experiment-key (:environment/content-id case-def)
   :experiment-candidate :alpha
   :experiment-repetition 1
   :context-id #uuid "3c4d5e6f-7a8b-4c9d-8e0f-1a2b3c4d5e6f"
   :inputs-id #uuid "7e0c2a9b-3f4d-4e5a-b6c7-d8e9f0a1b2c3"
   :inputs-drifted? false
   :offered-tools ["write_file"]
   :failure {:kind :model}
   :spend {:microdollars 5 :tokens {:input 1} :priced? true :by-model {"claude-haiku-4-5" {:microdollars 5}}}
   :judge-spend {:microdollars 1 :tokens {:input 1} :priced? true}
   :effects {:log "a1b2" :count 3 :retained 3 :denials {:read-only 1} :once 0}
   :timed-out? true
   :verifier-trust :room
   :public-checks [:exact?]
   :verification {:cells 1}})

(defn- legacy-receipt
  "A receipt from before the stamp: the raw receipt with `metrics` as a host
   wrote them then, under a valid content id."
  [metrics]
  (let [r (-> (environment/make-attempt-receipt case-def receipt-opts)
              (update :attempt/metrics merge metrics)
              (dissoc :attempt/content-id))]
    (assoc r :attempt/content-id (hasch/uuid [:dvergr/environment-attempt r]))))

(defn- attempt-of [receipt]
  (attempt/make-attempt case-def (roster/agent (team) :alpha) receipt {} :discard))

(defn- export
  "`attempt`'s trajectory in view `v`, read with no chat, no Run and an
   effect log that must not be read."
  [attempt v]
  (with-redefs [chat-context/read-messages (fn [_ _] [])
                run/run (fn [_ _] nil)
                grounds/effect-log (fn [_ _] (throw (ex-info "the log was read" {})))
                grounds/attempt-effects (fn [_ _] (throw (ex-info "the log was read" {})))]
    (trajectory/trajectory {} attempt {:view v :observed-at 1})))

;; ---------------------------------------------------------------------------
;; R1: one certification boundary

(deftest only-the-boundary-writes-public-metrics
  (testing "the boundary is called from the evaluation and the conversation entries only"
    (let [callers (for [dir ["src" "dev" "benchmarks/src"]
                        f (file-seq (io/file dir))
                        :when (and (.isFile ^java.io.File f) (str/ends-with? (str f) ".clj")
                                   (str/includes? (slurp f) "certify-receipt"))]
                    (str f))]
      (is (= #{"src/dvergr/agent/environment.clj" "src/dvergr/agent/evaluation.clj"
               "src/dvergr/agent/conversation.clj"}
             (set callers)))))
  (testing "the raw constructor refuses any public metric, even nil, and never stamps"
    (is (nil? (:attempt/provenance (environment/make-attempt-receipt case-def receipt-opts))))
    (doseq [m [{:experiment-key (random-uuid) :experiment-repetition 3} {:experiment-key nil}
               {:judge-spend {:by-model {"label" {}}}} {:offered-tools nil} {:timed-out? false}]]
      (is (= ::environment/public-metrics
             (refusal #(environment/make-attempt-receipt case-def (assoc receipt-opts :metrics m))))
          (pr-str m))))
  (testing "the certified constructor checks each measured metric and stamps"
    (let [r (environment/certify-receipt case-def receipt-opts {:timed-out? true :experiment-repetition nil})]
      (is (= environment/provenance (:attempt/provenance r)))
      (is (= {:host-note "fine" :timed-out? true}
             (select-keys (:attempt/metrics r) [:host-note :timed-out? :experiment-repetition]))
          "a nil measurement is absent")
      (is (= r (environment/validate-attempt-receipt r))))
    (is (= ::environment/invalid-public-metric
           (refusal #(environment/certify-receipt case-def receipt-opts {:experiment-key "descriptive"}))))
    (is (= ::environment/unknown-public-metrics
           (refusal #(environment/certify-receipt case-def receipt-opts {:host-note "x"}))))
    (is (= ::environment/public-metrics
           (refusal #(environment/certify-receipt case-def (assoc receipt-opts :metrics {:spend nil}) {})))))
  (testing "the stamp is part of the receipt's content id, and only its version is accepted"
    (let [raw (environment/make-attempt-receipt case-def receipt-opts)
          stamped (environment/certify-receipt case-def receipt-opts {})]
      (is (not= (:attempt/content-id raw) (:attempt/content-id stamped)))
      (is (= ::environment/unknown-provenance
             (refusal #(environment/validate-attempt-receipt (assoc stamped :attempt/provenance 2)))))
      (is (= ::environment/invalid-public-metric
             (refusal #(environment/validate-attempt-receipt
                        (assoc-in stamped [:attempt/metrics :experiment-key] "descriptive")))))))
  (testing "a conversation's receipt is stamped, with no public metric, and names none"
    (with-room :provenance-certify
      (fn [room]
        (with-redefs [attempt/persist! (fn [_ a] a)]
          (let [agent (roster/agent (team) :alpha)
                certify #(conversation/certify! room case-def agent
                                                {:run-id (random-uuid) :status :completed :started-at 1
                                                 :elapsed-ms 1 :checks {:exact? true} :reward 1.0 :metrics %
                                                 :evidence {:trace {:runs []}}})]
            (is (= ::environment/public-metrics
                   (refusal #(certify {:experiment-key (:environment/content-id case-def)}))))
            (let [a (certify {:tau2/repetition 0})
                  r (:attempt/receipt a)]
              (is (= environment/provenance (:attempt/provenance r)))
              (is (empty? (select-keys (:attempt/metrics r) (keys environment/public-metric-types)))))
            (testing "its times are Longs, whatever integral box they came in"
              (let [a (conversation/certify! room case-def agent
                                             {:run-id (random-uuid) :status :completed :started-at (int 1)
                                              :elapsed-ms 1N :checks {:exact? true} :reward 1.0 :metrics {}
                                              :evidence {:trace {:runs []}}})
                    r (:attempt/receipt a)]
                (is (= [Long Long] (mapv class [(:attempt/started-at r) (:attempt/elapsed-ms r)])))
                (is (m/validate trajectory/narrow-schema (export a nil)))))))))))

(deftest an-evaluation-s-host-names-no-public-metric
  (with-room :provenance-host-metrics
    (fn [room]
      (let [t (team)
            refused #(refusal (fn [] (evaluation/validate-evaluation room t :alpha case-def exact-evaluator %)))]
        (is (nil? (refused {:metrics {:host-note "fine"}})))
        (doseq [m [{:judge-spend {:by-model {"label" {}}}} {:offered-tools nil} {:experiment-key (random-uuid)}
                   {:experiment-repetition 0} {:context-id nil} {:verification {}}]]
          (is (= ::evaluation/owned-metrics (refused {:metrics m})) (pr-str m)))
        (is (= ::evaluation/unknown-evaluation-options
               (refused {:experiment-cell {:experiment-content-id (random-uuid) :experiment-candidate :alpha
                                           :experiment-repetition 0}}))
            "the cell is the runner's (`evaluate-cell`), no option of `evaluate`")))))

(deftest a-cell-is-admitted-from-its-experiment-def
  (with-room :provenance-cells
    (fn [room]
      (let [t (team)
            definition (experiment/make-experiment
                        {:id :provenance-test/exp
                         :dataset (experiment/make-dataset {:id :provenance-test/ds :environments [case-def]})
                         :candidates [(roster/agent t :alpha)] :repetitions 2})
            job {:candidate-id :alpha :environment-content-id (:environment/content-id case-def) :repetition 1}
            cells (#'experiment/cell-index definition)
            refused #(refusal (fn [] (evaluation/evaluate-cell room %1 cells %2 exact-evaluator {})))
            changed (roster/make-agent (roster/make-roster {:id :provenance-test/team})
                                       {:id :alpha :program {:kind :echo} :tools #{:write-file}})]
        (doseq [j [(assoc job :candidate-id :beta)
                   (assoc job :environment-content-id (random-uuid))
                   (assoc job :repetition 2) (assoc job :repetition -1) (assoc job :repetition 1.0)]]
          (is (= ::evaluation/unadmitted-cell (refused t j)) (pr-str j)))
        (is (= ::evaluation/unadmitted-cell (refused changed job))
            "the candidate's id names another AgentDef in this roster")
        (is (= ::experiment/experiment-content-id-mismatch
               (refusal #(#'experiment/cell-index (assoc definition :experiment/content-id (random-uuid)))))
            "a run's cells are those of an ExperimentDef it validated")
        (let [{:keys [attempt-receipt]} (spindel/value (evaluation/evaluate-cell room t cells job
                                                                                 exact-evaluator {}))
              metrics (:attempt/metrics attempt-receipt)]
          (is (= environment/provenance (:attempt/provenance attempt-receipt)))
          (is (= {:experiment-content-id (:experiment/content-id definition) :experiment-candidate :alpha
                  :experiment-repetition 1}
                 (select-keys metrics [:experiment-content-id :experiment-candidate :experiment-repetition])))
          (is (uuid? (:experiment-key metrics)))
          (is (not (contains? metrics :judge-spend)) "no judging call was recorded: none"))))))

(def ^:private sci-program
  {:kind :sci :source "(ns provenance.program)\n(defn main [task] task)"
   :entrypoint 'provenance.program/main :args [] :timeout-ms 60000})

(deftest protocol-and-sci-cells-certify-their-recorded-inputs-and-resume
  (with-room :provenance-resume
    (fn [room]
      (let [protocol (evaluation/make-protocol
                      {:id :provenance-test/protocol :version 1
                       :run (fn [{:keys [task]}] task)
                       :inputs (fn [_agent] {:system-prompt "protocol prompt"})})
            t (-> (roster/make-roster {:id :provenance-test/kinds})
                  ;; a candidate with a model, whose Run the protocol hosts
                  (roster/make-agent {:id :echo :model-policy {:provider :test :model "provenance-test-model"}
                                      :program {:kind :llm}})
                  (roster/make-agent {:id :sci :program sci-program})
                  ;; a candidate with no model policy, whose Run calls no model
                  (roster/make-agent {:id :plain :program {:kind :echo}}))
            protocol-env (environment :provenance-test/protocol-case
                                      {:protocol (evaluation/protocol-ref protocol)})
            cases [[(experiment/make-experiment
                     {:id :provenance-test/protocol-exp
                      :dataset (experiment/make-dataset {:id :provenance-test/p :environments [protocol-env]})
                      :candidates [(roster/agent t :echo)]})
                    {:protocols {(evaluation/protocol-ref protocol) protocol}}
                    [:context-id :inputs-id]]
                   [(experiment/make-experiment
                     {:id :provenance-test/protocol-plain-exp
                      :dataset (experiment/make-dataset {:id :provenance-test/pp :environments [protocol-env]})
                      :candidates [(roster/agent t :plain)]})
                    {:protocols {(evaluation/protocol-ref protocol) protocol}}
                    [:context-id :inputs-id]]
                   [(experiment/make-experiment
                     {:id :provenance-test/sci-exp
                      :dataset (experiment/make-dataset {:id :provenance-test/s :environments [case-def]})
                      :candidates [(roster/agent t :sci)]})
                    {}
                    [:inputs-id]]]]
        (doseq [[definition opts recorded] cases
                :let [go #(spindel/value (experiment/run room t definition evaluators
                                                         (merge {:resume? true :complete-only? true} opts)))
                      first-pass (go)
                      runs (count (run/runs room {:limit 100}))
                      second-pass (go)
                      [a] (:attempts first-pass)
                      metrics (get-in a [:attempt/receipt :attempt/metrics])]]
          (is (= 1.0 (get-in a [:attempt/receipt :attempt/reward])) (pr-str (:id definition)))
          (is (= environment/provenance (get-in a [:attempt/receipt :attempt/provenance])))
          (doseq [k recorded]
            (is (uuid? (get metrics k)) (str (:experiment/id definition) " " k)))
          (is (not (:inputs-drifted? metrics)) (str (:experiment/id definition) ": no model entry changed"))
          (is (uuid? (:experiment (trajectory/trajectory room a {}))))
          (is (true? (get-in second-pass [:results 0 :resumed?])) (pr-str (:experiment/id definition)))
          (is (= runs (count (run/runs room {:limit 100}))) "the resume ran nothing"))))))

(deftest an-observer-s-label-is-not-a-public-model-id
  (let [spend {:microdollars 7 :tokens {:input 3 :output 2} :priced? true
               :by-model {"private label" {:microdollars 2 :tokens {:input 1} :priced? true}
                          "claude-haiku-4-5" {:microdollars 5 :tokens {:input 2 :output 2} :priced? true}}}
        public (#'evaluation/public-spend :spend spend)
        r (environment/certify-receipt case-def receipt-opts {:judge-spend public :spend public})
        t (export (assoc (attempt-of r) :attempt/receipt r) nil)]
    (is (= #{"claude-haiku-4-5" "other"} (set (keys (:by-model public)))))
    (is (= 2 (get-in public [:by-model "other" :microdollars])))
    (is (= #{"claude-haiku-4-5" "other"} (set (keys (get-in t [:judge-spend :by-model])))))
    (is (not (str/includes? (pr-str t) "private label"))))
  (testing "a spend is checked before its parts are folded"
    (is (= ::environment/invalid-public-metric
           (refusal #(#'evaluation/public-spend
                      :spend {:microdollars 2 :tokens {} :priced? true
                              :by-model {"label a" {:microdollars -1} "label b" {:microdollars 3}}})))
        "two parts that sum to a valid cost are still malformed"))
  (testing "a count a part did not report leaves the folded count unreported"
    (let [s {:microdollars 2 :tokens {:input nil} :priced? true
             :by-model {"label a" {:microdollars 1 :tokens {:input nil}}
                        "label b" {:microdollars 1 :tokens {:input nil :output 2}}}}]
      (is (= {:microdollars 2 :tokens {:input nil :output 2}}
             (select-keys (get-in (#'evaluation/public-spend :spend s) [:by-model "other"])
                          [:microdollars :tokens])))))
  (testing "a registered model named other and the folded labels combine"
    (model-registry/register-model! {:id "other" :provider :test})
    (try
      (let [s {:microdollars 7 :tokens {} :priced? true
               :by-model {"other" {:microdollars 5 :tokens {:input 1}} "label a" {:microdollars 2 :tokens {:input 2}}}}]
        (is (= {:microdollars 7 :tokens {:input 3}}
               (select-keys (get-in (#'evaluation/public-spend :spend s) [:by-model "other"])
                            [:microdollars :tokens]))))
      (finally (model-registry/unregister-model! "other")))))

;; ---------------------------------------------------------------------------
;; R2: the stamp and the projection

(deftest an-unstamped-receipt-s-public-fields-are-unknown
  (let [legacy (attempt-of (legacy-receipt public-values))
        stamped (let [r (environment/certify-receipt case-def receipt-opts public-values)]
                  (attempt-of r))]
    (is (= (:attempt/receipt legacy) (environment/validate-attempt-receipt (:attempt/receipt legacy)))
        "a valid legacy receipt")
    (doseq [v [nil :full]]
      (let [t (export legacy v)]
        (is (m/validate (if v trajectory/full-schema trajectory/narrow-schema) t))
        (doseq [k (cond-> [:experiment :repetition :spend :judge-spend :effects :failure :timed-out?
                           :verifier-trust :verdict?]
                    v (conj :verification :experiment-content-id))]
          (is (nil? (get t k)) (str v " " k)))
        (is (= {:context-id nil :inputs-id nil :drift nil} (:startup t)))
        (when-not v (is (= [] (:checks t)) "no public checks are known"))))
    (testing "the same values through the boundary are exported"
      (with-redefs [grounds/attempt-effects (fn [_ _] {:status :complete :receipts [] :totals {:exact? true}})]
        (let [t (with-redefs [chat-context/read-messages (fn [_ _] []) run/run (fn [_ _] nil)]
                  (trajectory/trajectory {} stamped {:view :full :observed-at 1}))]
          (is (= (:experiment-key public-values) (:experiment t)))
          (is (= 1 (:repetition t)))
          (is (= {:type :model :cause nil} (:failure t))
              "the failure's type, and its cause as retained: the measured failure has none")
          (is (true? (:verdict? t)))
          (is (= 3 (get-in t [:effects :count])))
          (is (= {:context-id (:context-id public-values) :inputs-id (:inputs-id public-values) :drift false}
                 (:startup t))))))))

;; ---------------------------------------------------------------------------
;; R3: exact tool arguments

(def ^:private run-id #uuid "6b8a3f0e-4c1d-4b6e-9a51-3f2d9c0e7a12")

(defn- with-chat
  "`f` of a room, its trace connection and the Run's chat."
  [id f]
  (let [room (d/make-room {:id id :ctx (rctx/world) :store (memory/make)})
        conn (run-traces/ensure-connection! room)
        chat (chat-context/create-chat-context {:chat-id (program/run-chat-id run-id) :db-conn conn
                                                :execution-context (:ctx room) :with-sci? false})]
    (try (f room conn chat) (finally (d/close-room! room)))))

(defn- tool-uses
  "The full trajectory's tool uses of the Run in `room`, per message."
  [room]
  (with-redefs [grounds/effect-log (fn [_ _] nil) run/run (fn [_ _] nil)]
    (let [t (trajectory/trajectory room {:attempt/id run-id :attempt/run-id run-id :attempt/receipt {}}
                                   {:view :full})]
      (is (m/validate trajectory/full-schema t))
      (mapv :tool-uses (:messages t)))))

(defn- call!
  "Message one tool use with `argument` and record its dispatch, as the
   agent's tool loop does; the record's id."
  [conn chat argument]
  (let [m (chat-context/add-message! chat {:role :assistant :content ""
                                           :tool-uses [{:tool-use/id "c1" :tool-use/name "no_such_tool"
                                                        :tool-use/input {:x 1}}]})]
    (#'chat-agent/record-tool-call-start! conn {:name "no_such_tool" :input argument :tool-use-id "c1"
                                                :run-id run-id :started-at 0
                                                :message-id (:message/id m) :position 0})))

(deftype Opaque [x])

(deftest an-argument-is-exact-only-when-its-encoding-is-exactly-it
  (doseq [[label argument exact?]
          [["a keyword a provider's key made" {(keyword "a 1 :b") 2} true]
           ["a keyword and a string key alike" {:payload {"x" 1 :x 2}} true]
           ;; as the Codex provider parses a call's arguments (JSONista's
           ;; keyword-key mapper): a small integer is an Integer, which
           ;; boring reads back as the same Long
           ["a provider's JSON integer" (#'codex/parse-arguments "{\"payload\":{\"n\":2}}") true]
           ["metadata" {:m ^{:m 1} {:a 1}} true]
           ["signed zero" {:z -0.0} true]
           ["a vector" {:v [1 2]} true]
           ["a list" {:l '(1 2)} true]
           ["NaN, the same bits" {:n ##NaN} true]
           ["a deftype" {:o (->Opaque 1)} false]
           ;; `=` to their decodings, not exactly them
           ["empty metadata inside metadata" {:m (with-meta {:a 1} {:k (with-meta [1] {})})} false]
           ["a sorted map of its own order" {:s (sorted-map-by > 1 :a 2 :b)} false]]]
    (with-chat (keyword (str "provenance-exact-" (hash label)))
      (fn [room conn chat]
        (is (uuid? (call! conn chat argument)) (str label ": the call is recorded"))
        (let [[[u]] (tool-uses room)]
          (is (= exact? (:exact? u)) label)
          (when exact?
            (is (cbor/exactly= argument (:argument u)) label)
            (when (contains? argument :l)
              (is (seq? (get-in u [:argument :l])) "a list stays a list"))
            (is (= (meta (get-in argument [:m])) (meta (get-in u [:argument :m]))) label)
            (when (contains? argument :z)
              (is (= (Double/doubleToRawLongBits -0.0) (Double/doubleToRawLongBits (get-in u [:argument :z]))))))))))
  (testing "a legacy record is its text, never parsed"
    (with-chat :provenance-legacy-text
      (fn [room conn chat]
        (let [m (chat-context/add-message! chat {:role :assistant :content ""
                                                 :tool-uses [{:tool-use/id "c1" :tool-use/name "no_such_tool"
                                                              :tool-use/input {:x 1}}]})]
          (dh/transact conn [{:tool-call/id (random-uuid) :tool-call/name "no_such_tool"
                              :tool-call/input "{:x 1 :y #{1 2}}" :tool-call/tool-use-id "c1"
                              :tool-call/run-id run-id :tool-call/status :completed
                              :tool-call/started-at (java.util.Date.)
                              :tool-call/message-id (:message/id m) :tool-call/position 0}])
          (let [[[u]] (with-redefs [edn/read-string (fn [& _] (throw (ex-info "parsed" {})))
                                    read-string (fn [& _] (throw (ex-info "parsed" {})))]
                        (tool-uses room))]
            (is (= {:basis :call :argument nil :exact? false :text "{:x 1 :y #{1 2}}"}
                   (select-keys u [:basis :argument :exact? :text])))))))))

;; ---------------------------------------------------------------------------
;; R4: positions and the strict occurrence join

(defn- store-with-room []
  (let [cfg {:store {:backend :memory :id (random-uuid)} :keep-history? false :schema-flexibility :write}]
    (dh/create-database cfg)
    (let [conn (dh/connect cfg)]
      (chat-schema/ensure-full-schema! conn)
      [conn (dhs/make conn)])))

(defn- positions
  "Message `id`'s tool uses as `[position input-path]`, by position."
  [conn id]
  (->> (dh/pull @conn [{:message/tool-uses [:tool-use/position :tool-use/id :tool-use/name]}] [:message/id id])
       :message/tool-uses
       (sort-by :tool-use/position)
       (mapv (juxt :tool-use/position :tool-use/name))))

(deftest every-first-insert-numbers-its-tool-uses
  (let [[conn st] (store-with-room)
        uses [{:tool-use/id "dup" :tool-use/name "first"} {:tool-use/id "dup" :tool-use/name "second"}]
        msg (fn [id us] {:id id :from :var :content "tools" :metadata {:role :tool :tool-uses us}})
        [a b c] (repeatedly 3 random-uuid)]
    (try
      (store/-store-room! st :positions {:slug "positions" :title "T"})
      (is (= :inserted (store/-store-message! st :positions (msg a uses))))
      (is (= [:inserted :inserted] (store/store-messages! st :positions [(msg b uses) (msg c (reverse uses))])))
      (is (= [[0 "first"] [1 "second"]] (positions conn a)) "a single write")
      (is (= [[0 "first"] [1 "second"]] (positions conn b)) "a batch write")
      (is (= [[0 "second"] [1 "first"]] (positions conn c)) "in each message's own order")
      (testing "a replay with another order changes nothing"
        (is (= :duplicate (store/-store-message! st :positions (msg a (reverse uses)))))
        (is (= [[0 "first"] [1 "second"]] (positions conn a))))
      (testing "the room's read gives them in their order"
        (is (= ["first" "second"]
               (mapv :tool-use/name (:tool-uses (some #(when (= a (:id %)) %)
                                                      (store/-list-messages st :positions {}))))))
        (is (not-any? #(contains? % :tool-use/position)
                      (mapcat :tool-uses (store/-list-messages st :positions {})))))
      (finally (dh/release conn)))))

(deftest positions-survive-compaction-and-a-duplicated-record-is-not-exact
  (with-chat :provenance-positions
    (fn [room conn chat]
      (let [m (chat-context/add-message! chat {:role :assistant :content "" :turn-number 1
                                               :tool-uses [{:tool-use/id "dup" :tool-use/name "no_such_tool"
                                                            :tool-use/input {:n 0}}
                                                           {:tool-use/id "dup" :tool-use/name "no_such_tool"
                                                            :tool-use/input {:n 1}}]})
            pos #(->> (dh/pull @conn [{:message/tool-uses [:tool-use/position :tool-use/input]}]
                               [:message/id (:message/id m)])
                      :message/tool-uses (map :tool-use/position) sort vec)]
        (doseq [msg [{:role :tool-result :content "ok" :tool-use-id "dup" :turn-number 1}
                     {:role :user :content "next" :turn-number 2} {:role :assistant :content "a" :turn-number 2}
                     {:role :user :content "again" :turn-number 3} {:role :assistant :content "b" :turn-number 3}]]
          (chat-context/add-message! chat msg))
        (is (= [0 1] (pos)))
        (with-redefs [compaction/compaction-needed-tokens (fn [& _] 1)]
          (compaction/compact! chat :summarizer (fn [_ _] "summary")))
        (is (true? (:message/compacted? (dh/pull @conn [:message/compacted?] [:message/id (:message/id m)]))))
        (is (= [0 1] (pos)) "compaction marks the message, its tool uses keep their places")
        (doseq [_ (range 2)]
          (#'chat-agent/record-tool-call-start! conn {:name "no_such_tool" :input {:n 0} :tool-use-id "dup"
                                                      :run-id run-id :started-at 0
                                                      :message-id (:message/id m) :position 0}))
        (#'chat-agent/record-tool-call-start! conn {:name "no_such_tool" :input {:n 1} :tool-use-id "dup"
                                                    :run-id run-id :started-at 0
                                                    :message-id (:message/id m) :position 1})
        (let [[u0 u1] (first (tool-uses room))]
          (is (false? (:exact? u0)) "two records at one occurrence: neither is its")
          (is (= [:call {:n 1} true] ((juxt :basis :argument :exact?) u1))))))))

;; ---------------------------------------------------------------------------
;; R5: resource bounds

(deftest the-export-path-is-bounded-and-parses-no-text
  (testing "an argument nested past 64 levels is recorded without its encoding"
    (with-chat :provenance-depth
      (fn [room conn chat]
        (call! conn chat (reduce (fn [a _] [a]) 1 (range 63)))
        (call! conn chat (reduce (fn [a _] [a]) 1 (range 64)))
        (let [[[ok] [deep]] (tool-uses room)]
          (is (true? (:exact? ok)))
          (is (= [:call nil false] ((juxt :basis :argument :exact?) deep)) "its record keeps no argument")
          (is (= [false nil] (mapv (dh/pull @conn [:tool-call/exact? :tool-call/argument]
                                            (dh/q '[:find ?c . :in $ ?p :where [?c :tool-call/input ?p]]
                                                  @conn (pr-str (reduce (fn [a _] [a]) 1 (range 64)))))
                                   [:tool-call/exact? :tool-call/argument])))))))
  (testing "a stored argument crafted 10^5 levels deep exports without it, and without overflowing"
    (with-chat :provenance-crafted
      (fn [room conn chat]
        (let [m (chat-context/add-message! chat {:role :assistant :content ""
                                                 :tool-uses [{:tool-use/id "c1" :tool-use/name "no_such_tool"
                                                              :tool-use/input {:x 1}}]})
              crafted (byte-array (concat (repeat 100000 (unchecked-byte 0x81)) [(byte 1)]))]
          (is (thrown? Exception (boring/decode crafted {:max-depth 64})))
          (dh/transact conn [{:tool-call/id (random-uuid) :tool-call/name "no_such_tool"
                              :tool-call/argument crafted :tool-call/exact? true :tool-call/tool-use-id "c1"
                              :tool-call/run-id run-id :tool-call/status :completed
                              :tool-call/started-at (java.util.Date.)
                              :tool-call/message-id (:message/id m) :tool-call/position 0}])
          (let [[[u]] (tool-uses room)]
            (is (= {:basis :call :argument nil :exact? false} (select-keys u [:basis :argument :exact?]))))))))
  (testing "the trajectory namespace reads no EDN and no JSON"
    (let [src (slurp "src/dvergr/agent/trajectory.clj")]
      (doseq [x ["read-string" "edn/read" "json" "jsonista" "cheshire"]]
        (is (not (str/includes? src x)) x)))))

;; ---------------------------------------------------------------------------
;; Round 6: collections, cells, exactness, bounds, lossless files

(deftest a-caller-s-collections-do-not-cross-the-boundary
  (with-room :provenance-collections
    (fn [room]
      (let [;; one declared check, in a set ordered by local name only
            by-name (sorted-set-by #(compare (name %1) (name %2)) :overall/pass)
            evaluator (evaluation/make-evaluator
                       {:id :provenance-test/exact :version 1 :basis "provenance-test:v1"
                        :public-checks by-name
                        :observe (fn [{:keys [default]}] default)
                        :verify (fn [_ _] {:checks {:overall/pass true :private.derived/pass true} :reward 1.0})})
            ;; host metrics in a map that takes the judge's bill for the spend
            spend-alike (fn [k] (if (= k :judge-spend) :spend k))
            host (sorted-map-by #(compare (spend-alike %1) (spend-alike %2)))
            {:keys [attempt]} (spindel/value (evaluation/evaluate room (team) :alpha case-def evaluator
                                                                  {:metrics host}))
            narrow (trajectory/trajectory room attempt {})]
        (is (m/validate trajectory/narrow-schema narrow))
        (is (= [{:name :overall/pass :pass true}] (:checks narrow)) "only the declared check")
        (is (not (str/includes? (pr-str narrow) "private.derived")))
        (is (some? (:spend narrow)))
        (is (nil? (:judge-spend narrow)) "no judge ran: no judge's bill")))))

(deftest a-run-executes-its-own-experiment-def
  (with-room :provenance-equal-defs
    (fn [room]
      (let [seen (atom [])
            protocol (evaluation/make-protocol
                      {:id :provenance-test/seen :version 1
                       :run (fn [{:keys [task]}] (swap! seen conj (vec (keys task))) task)})
            definition (fn [task]
                         (experiment/make-experiment
                          {:id :provenance-test/equal
                           :dataset (experiment/make-dataset
                                     {:id :provenance-test/eq
                                      :environments [(environment/make-environment
                                                      {:id :provenance-test/eq-case :task task
                                                       :verifier {:id :provenance-test/exact :version 1
                                                                  :basis "provenance-test:v1"}
                                                       :limits {:timeout-ms 20000 :cancel-timeout-ms 5000}
                                                       :world {:isolation :ctx :settlement :discard
                                                               :protocol (evaluation/protocol-ref protocol)}})]})
                           :candidates [(roster/agent (team) :alpha)]}))
            ;; equal by `=` and by content id; their tasks' keys in two orders
            ab (definition (array-map :a 1 :b 2))
            ba (definition (array-map :b 2 :a 1))
            run! #(spindel/value (experiment/run room (team) % evaluators
                                                 {:protocols {(evaluation/protocol-ref protocol) protocol}}))]
        (is (= ab ba))
        (run! ab)
        (run! ba)
        (is (= [[:a :b] [:b :a]] @seen) "each run gave its cell its own task")))))

(deftest exactly-is-stricter-than-equal
  (let [v {:m (with-meta {:a 1} {:k (with-meta [1] {})})}
        back (boring/decode (boring/encode v))]
    (is (= v back) "boring keeps the value `=`")
    (is (not (cbor/exactly= v back)) "and drops the inner empty metadata"))
  (is (cbor/exactly= {:n (int 2)} {:n 2}) "an Integer is the Long boring reads")
  (is (not (cbor/exactly= {:n 2} {:n 2N})) "a BigInt is not")
  (is (not (cbor/exactly= {:n 2} {:n 2.0})))
  (is (not (cbor/exactly= 1.0M 1.00M)) "a BigDecimal keeps its scale"))

(deftest the-file-keeps-an-argument-exactly
  (with-chat :provenance-file-exact
    (fn [room conn chat]
      (let [argument {:l '(1 2) :m ^{:k 1} {:a 1} :n (int 2)}
            f (java.io.File/createTempFile "provenance" ".cbor")]
        (try
          (call! conn chat argument)
          (let [t (with-redefs [grounds/effect-log (fn [_ _] nil) run/run (fn [_ _] nil)]
                    (trajectory/trajectory room {:attempt/id run-id :attempt/run-id run-id :attempt/receipt {}}
                                           {:view :full}))
                _ (trajectory/write-export! f (trajectory/header [] {:view :full :observed-at 1}) [t])
                [_ line] (trajectory/read-export f)
                [[u]] (mapv :tool-uses (:messages line))]
            (is (true? (:exact? u)))
            (is (cbor/exactly= argument (:argument u)))
            (is (seq? (get-in u [:argument :l])) "a list after the file, too")
            (is (= {:k 1} (meta (get-in u [:argument :m])))))
          (finally (.delete f)))))))

(deftest recording-an-argument-is-bounded
  (testing "a large string: neither its encoding nor its text, and the call is recorded"
    (with-chat :provenance-large
      (fn [_ conn chat]
        (let [id (call! conn chat {:s (apply str (repeat (inc (* 1024 1024)) "x"))})]
          (is (uuid? id))
          (is (= {:tool-call/exact? false :tool-call/status :running}
                 (dh/pull @conn [:tool-call/exact? :tool-call/status :tool-call/argument :tool-call/input]
                          [:tool-call/id id])))))))
  (testing "an argument 10^5 levels deep: its message and its record are written, nothing overflows"
    (with-chat :provenance-deep
      (fn [room conn chat]
        (let [deep {:x (reduce (fn [a _] [a]) 1 (range 100000))}
              m (chat-context/add-message! chat {:role :assistant :content ""
                                                 :tool-uses [{:tool-use/id "c1" :tool-use/name "no_such_tool"
                                                              :tool-use/input deep}]})
              id (#'chat-agent/record-tool-call-start! conn {:name "no_such_tool" :input deep :tool-use-id "c1"
                                                             :run-id run-id :started-at 0
                                                             :message-id (:message/id m) :position 0})]
          (is (uuid? id) "the call is recorded")
          (is (= {:tool-call/exact? false}
                 (dh/pull @conn [:tool-call/exact? :tool-call/argument :tool-call/input] [:tool-call/id id])))
          (let [[[u]] (tool-uses room)]
            (is (= {:basis :call :argument nil :exact? false} (select-keys u [:basis :argument :exact? :text])))))))
    (testing "a record the store refuses leaves the call to run"
      (with-chat :provenance-refused
        (fn [_ conn _]
          (with-redefs [dh/transact (fn [& _] (throw (ex-info "store down" {})))]
            (is (nil? (#'chat-agent/record-tool-call-start! conn {:name "t" :input {:x 1} :tool-use-id "c1"
                                                                  :run-id run-id :started-at 0}))))))))
  (testing "an argument of more values than the limit is not proven, and its record keeps none"
    (with-chat :provenance-many
      (fn [room conn chat]
        (let [id (call! conn chat {:v (vec (repeat 1000001 nil))})]
          (is (= {:tool-call/exact? false}
                 (dh/pull @conn [:tool-call/exact? :tool-call/argument] [:tool-call/id id])))
          (is (= [:call nil false] ((juxt :basis :argument :exact?) (ffirst (tool-uses room))))))))))

(deftest stored-arguments-decode-as-one-bounded-item
  (doseq [[label bytes expected]
          [["an item and trailing bytes" (byte-array (concat (boring/encode {:x 1}) (boring/encode 2)))
            [:call nil false]]
           ["the keyword a reader once used as its own marker"
            (boring/encode :dvergr.agent.trajectory/none {:profile :archival})
            [:call :dvergr.agent.trajectory/none true]]]]
    (with-chat (keyword (str "provenance-stored-" (hash label)))
      (fn [room conn chat]
        (let [m (chat-context/add-message! chat {:role :assistant :content ""
                                                 :tool-uses [{:tool-use/id "c1" :tool-use/name "no_such_tool"
                                                              :tool-use/input {:x 1}}]})]
          (dh/transact conn [{:tool-call/id (random-uuid) :tool-call/name "no_such_tool"
                              :tool-call/argument bytes :tool-call/exact? true :tool-call/tool-use-id "c1"
                              :tool-call/run-id run-id :tool-call/status :completed
                              :tool-call/started-at (java.util.Date.)
                              :tool-call/message-id (:message/id m) :tool-call/position 0}])
          (is (= expected ((juxt :basis :argument :exact?) (ffirst (tool-uses room)))) label))))))

(deftest a-borrowed-store-records-every-call
  (let [cfg {:store {:backend :memory :id (random-uuid)} :keep-history? false :schema-flexibility :write
             :value-caps :default}
        _ (dh/create-database cfg)
        conn (dh/connect cfg)
        _ (chat-schema/ensure-full-schema! conn)
        room (d/make-room {:id :provenance-borrowed :ctx (rctx/world) :store (dhs/make conn)})
        argument {:s (apply str (repeat 10000 "x"))}]
    (try
      (is (identical? conn (run-traces/ensure-connection! room)) "the room's own store, its default caps")
      (let [chat (chat-context/create-chat-context {:chat-id (program/run-chat-id run-id) :db-conn conn
                                                    :execution-context (:ctx room) :with-sci? false})
            pull #(dh/pull @conn [:tool-call/exact? :tool-call/argument :tool-call/input :tool-call/status]
                           [:tool-call/id %])]
        (testing "an argument above the store's 4096-byte default"
          (let [r (pull (call! conn chat argument))]
            (is (true? (:tool-call/exact? r)))
            (is (some? (:tool-call/argument r)))
            (is (= (pr-str argument) (:tool-call/input r)))))
        (testing "a store that caps the argument tighter still records the call, not exact"
          (dh/transact conn [{:db/ident :tool-call/argument :db/valueType :db.type/bytes
                              :db/cardinality :db.cardinality/one :db/maxLength 100}])
          (let [r (pull (call! conn chat argument))]
            (is (= {:tool-call/exact? false :tool-call/status :running} r)))))
      (finally (d/close-room! room) (dh/release conn)))))

(deftest export-failures-are-classified-from-setup-to-cleanup
  (let [dir (doto (java.io.File/createTempFile "provenance-dir" "") (.delete) (.mkdirs))
        a-file (doto (io/file dir "a-file") (spit "x"))]
    (try
      (let [e (try (trajectory/write-export! (io/file a-file "t.cbor") (trajectory/header [] {:observed-at 1}) [])
                   nil
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (= {:type ::trajectory/export-failed :reason "io"} (ex-data e)) "its directory is a file")
        (is (not (str/includes? (ex-message e) (str dir)))))
      (finally (.delete a-file) (.delete dir)))))

(deftest the-reader-is-bounded-and-streams
  (let [f (java.io.File/createTempFile "provenance" ".cbor")
        deep (reduce (fn [a _] [a]) 1 (range 300))]
    (try
      (trajectory/write-export! f (trajectory/header [] {:observed-at 1}) [{:deep deep} {:n 2}])
      (is (= [:header {:deep deep} {:n 2}]
             (update (trajectory/read-export f) 0 :type))
          "what the writer writes, the reader reads with its defaults")
      (is (= ::trajectory/too-large
             (:type (ex-data (try (trajectory/read-export f {:max-bytes 64}) nil
                                  (catch clojure.lang.ExceptionInfo e e)))))
          "the whole file is bounded")
      (is (= 3 (trajectory/reduce-export (fn [n _] (inc n)) 0 f {:max-items 1000}))
          "an option merges with the defaults")
      (finally (.delete f))))
  (testing "trajectories are made one at a time"
    (let [made (atom 0)]
      (with-redefs [trajectory/trajectory (fn [& _] (swap! made inc) {})]
        (first (trajectory/trajectories {} (vec (range 40)) {})))
      (is (= 1 @made)))))
