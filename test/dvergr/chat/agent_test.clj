(ns dvergr.chat.agent-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.chat.agent :as agent]
            [dvergr.chat.context :as chat-ctx]
            [dvergr.chat.outcome :as outcome]
            [dvergr.chat.accounting :as accounting]
            [datahike.api :as dh]
            [dvergr.substrate.log :as log]
            [dvergr.tools :as tools]
            [dvergr.tools.llm-call :as llm-call]
            [dvergr.model.provider :as provider]
            [dvergr.model.registry :as model-registry]
            [dvergr.model.chat :as model-chat]
            [dvergr.room.effect :as effect]
            [dvergr.room.program :as program]
            [dvergr.room.sci-speaker :as speaker]
            [dvergr.runtime.ctx :as runtime]
            [org.replikativ.spindel.core :as spindel]))

(defn- make-chat [title]
  (let [world (runtime/world)
        id (random-uuid)]
    (try
      (chat-ctx/create-chat-context {:title title :with-sci? false
                                     :execution-context world :chat-id id})
      (catch Throwable error
        (spindel/release-world! world)
        (let [config {:store {:backend :memory :id id}}]
          (when (dh/database-exists? config)
            (dh/delete-database config)))
        (throw error)))))

(defn- close-chat! [ctx]
  (try
    (chat-ctx/close-chat! ctx)
    (finally
      (try
        (spindel/release-world! (:spindel-ctx ctx))
        (finally
          (dh/delete-database {:store {:backend :memory :id (:chat-id ctx)}}))))))

(defn- response [content]
  {:content content
   :tool-calls []
   :usage {}
   :stop-reason :stop})

(deftest turn-logs-distinguish-refusal-from-provider-failure
  (let [ctx (make-chat "turn-logs")
        run (random-uuid)
        opts {:run-id run :turn-number 2 :provider :test :model "stub" :tools {} :auto-compact? false}
        turn (fn [e]
               (let [failure (volatile! nil)]
                 (binding [agent/*turn-failure* failure]
                   (with-redefs [agent/messages->api-format (fn [messages _ _] messages)
                                 model-chat/tracked-chat (fn [& _] (throw e))]
                     (let [{:keys [logs value]} (log/with-logs (agent/run-agent-turn! ctx opts))]
                       (is (= :error value))
                       (is (not (str/includes? (pr-str logs) "private")))
                       [@failure (mapv #(select-keys % [:level :id :data])
                                       (filter #(or (= :error (:level %)) (= :agent/dispatch-refused (:id %))) logs))])))))]
    (try
      (testing "a wrapped wallet refusal still counts as a model budget verdict"
        (let [refusal (ex-info "private" {:type :dvergr.resource.dispatch/insufficient-funds})]
          (is (= [{:kind :model :limit :budget-dollars :cause "budget exhausted"}
                  [{:level :info :id :agent/dispatch-refused :data {:run run :turn 2}}]]
                 (turn (ex-info "private wrapper" {} refusal))))))
      (testing "budget words in provider text never suppress an error"
        (let [[failure logs] (turn (java.io.IOException. "private budget exhausted"))]
          (is (= :infrastructure (:kind failure)))
          (is (= "private budget exhausted" (:cause failure)))
          (is (= [{:level :error :id :agent/turn-error
                   :data {:run run :turn 2 :exception "java.io.IOException"}}]
                 logs))))
      (finally (close-chat! ctx)))))

(deftest dispatch-correlates-each-tool-call
  (let [ctx (make-chat "tool-correlation")
        stages (atom [])
        calls [{:id "call-a" :name "fixture" :input {}}
               {:id "call-b" :name "fixture" :input {}}]
        observed (atom [])]
    (try
      (with-redefs [agent/messages->api-format (fn [messages _ _] messages)
                    model-chat/chat (fn [& _] (assoc (response "") :tool-calls calls))
                    tools/execute (fn [_ _ tool-ctx]
                                    (when (= "call-b" (:tool-use-id tool-ctx))
                                      (is (= :completed
                                             (dh/q '[:find ?s . :where [?c :tool-call/tool-use-id "call-a"]
                                                     [?c :tool-call/status ?s]] @(:db-conn ctx)))))
                                    (swap! observed conj (:tool-use-id tool-ctx))
                                    {:type :success :content "done"
                                     :authorization {:decision :authorized
                                                     :sources #{:test}}})]
        (is (= :continue
               (agent/run-agent-turn! ctx {:provider :test :model "stub" :tools {}
                                           :on-stage (fn [stage elapsed]
                                                       (swap! stages conj [stage elapsed])
                                                       (throw (ex-info "observer failed" {})))
                                           :tool-ctx {:tool-use-id "stale"}
                                           :auto-compact? false :turn-number 0})))
        (is (= ["call-a" "call-b"] @observed))
        (is (= @observed (keep :message/tool-use-id
                               (chat-ctx/load-messages (:db-conn ctx) (:chat-id ctx)))))
        (is (= (set @observed)
               (set (dh/q '[:find [?id ...] :where [?c :tool-call/tool-use-id "call-b"]
                            [?c :tool-call/status :completed ?tx]
                            [?m :message/tool-use-id ?id ?tx]] @(:db-conn ctx)))))
        (is (= [:provider :provider :tool :tool :tool :tool] (map first @stages)))
        (doseq [[[_ start] [_ end]] (partition 2 @stages)]
          (is (nil? start))
          (is (nat-int? end))))
      (finally (close-chat! ctx)))))

(deftest concurrent-usage-rolls-up-on-the-writer
  (let [ctx (make-chat "concurrent-usage")
        conn (:db-conn ctx) id (:chat-id ctx)
        write dh/transact
        gate (java.util.concurrent.CyclicBarrier. 2)
        record #(accounting/record-usage! conn id :tool-invoke 1 :cost %)]
    (try
      (with-redefs [dh/transact (fn [c tx]
                                  (when (identical? c conn)
                                    (.await gate 5 java.util.concurrent.TimeUnit/SECONDS))
                                  (write c tx))]
        (let [a (future (record 19)) b (record 23)]
          (is (= 19 (:cost-microdollars (deref a 5000 nil))))
          (is (= 23 (:cost-microdollars b)))))
      (is (= 42 (:chat/budget-used (dh/entity @conn [:chat/id id]))
             (accounting/get-total-cost conn id)))
      (finally (close-chat! ctx)))))

(deftest settled-answer-evidence-survives-write-failures
  (doseq [mode [:normal :lost-ack :before :fallback-lost-ack :bus]]
    (let [ctx (assoc (make-chat "settled-answer") :durable? (not= mode :bus))
          conn (:db-conn ctx)
          write dh/transact
          attempts (atom 0)
          lost? (atom false)
          reply {:usage-settled true :usage {:input-tokens 2 :output-tokens 1}}
          message {:role :assistant :content "answer"
                   :tool-uses [{:tool-use/id "one" :tool-use/name "clojure_eval"
                                :tool-use/input {:code "(+ 1 2)"}}]}]
      (try
        (with-redefs [dh/transact
                      (fn [c tx]
                        (if (and (identical? c conn) (vector? (first tx))
                                 (:message/id (second tx)))
                          (do (swap! attempts inc)
                              (when-not (#{:before :fallback-lost-ack} mode) (write c tx))
                              (when-not (= :normal mode) (throw (ex-info "interrupted" {}))))
                          (let [report (write c tx)]
                            (when (and (= :fallback-lost-ack mode)
                                       (seq (dh/q '[:find ?m :where [?m :message/role :assistant]] @conn))
                                       (compare-and-set! lost? false true))
                              (throw (ex-info "lost fallback acknowledgement" {})))
                            report)))]
          (chat-ctx/record-answer! ctx "claude-sonnet-4-5" reply (constantly [message])))
        (let [db @conn
              rows (dh/q '[:find ?l ?tx :where [?l :ledger/id _ ?tx]] db)
              messages (dh/q '[:find ?m ?tx :where [?m :message/id _ ?tx]] db)]
          (is (= (= :fallback-lost-ack mode) @lost?))
          (is (= 2 (count rows)))
          (is (= 21 (:used (chat-ctx/get-budget ctx))
                 (:chat/budget-used (dh/entity db [:chat/id (:chat-id ctx)]))))
          (is (= 1 (count (chat-ctx/get-messages ctx))))
          (if (= :bus mode)
            (do (is (zero? @attempts)) (is (empty? messages)))
            (do (is (= 1 @attempts (count messages)))
                (is (= 1 (dh/q '[:find (count ?t) . :where [?t :tool-use/id "one"]] db)))
                (when-not (#{:before :fallback-lost-ack} mode)
                  (is (apply = (map second (concat rows messages))))))))
        (finally (close-chat! ctx))))))

(deftest failed-answer-preparation-keeps-the-usage
  (let [ctx (make-chat "malformed-answer")
        conn (:db-conn ctx)
        id (:chat-id ctx)]
    (try
      (is (thrown? IllegalArgumentException
                   (chat-ctx/record-answer!
                    ctx "claude-sonnet-4-5"
                    {:usage-settled true :usage {:input-tokens 2 :output-tokens 1}}
                    (fn [_] (throw (IllegalArgumentException. "malformed reply"))))))
      (is (empty? (chat-ctx/get-messages ctx)))
      (is (= 21 (accounting/get-total-cost conn id)))
      (let [{:keys [tx]} (accounting/prepare-usages id [{:resource :tool-invoke :amount 1 :cost 2}])]
        (dh/transact conn [tx])
        (dh/transact conn [tx])
        (is (= 23 (accounting/get-total-cost conn id)
               (:chat/budget-used (dh/entity @conn [:chat/id id])))))
      (finally (close-chat! ctx)))))

(deftest failed-tool-analytics-never-drop-the-result-or-repeat-the-tool
  (let [ctx (make-chat "tool-fallback") write dh/transact
        calls (atom 0) rejected (atom 0)]
    (try
      (with-redefs [agent/messages->api-format (fn [messages _ _] messages)
                    model-chat/chat (fn [& _] (assoc (response "")
                                                     :tool-calls [{:id "one" :name "fixture" :input {}}]))
                    tools/execute (fn [& _] (swap! calls inc) {:type :success :content "worked"})
                    dh/transact (fn [c tx]
                                  (if (= :completed (:tool-call/status (first tx)))
                                    (do (swap! rejected inc) (throw (ex-info "analytics unavailable" {})))
                                    (write c tx)))]
        (is (= :continue (agent/run-agent-turn! ctx {:provider :test :model "stub" :tools {}
                                                     :auto-compact? false :turn-number 0}))))
      (is (= 1 @calls))
      (is (= 2 @rejected) "combined write, then standalone analytics")
      (is (= ["worked"] (mapv :message/content
                              (filter #(= :tool-result (:message/role %))
                                      (chat-ctx/load-messages (:db-conn ctx) (:chat-id ctx))))))
      (finally (close-chat! ctx)))))

(deftest provider-usage-is-accounted-once-with-model-pricing
  (doseq [model ["codex-subscription-sol" "claude-sonnet-4-5"]]
    (let [ctx (make-chat "usage")
          usage {:input-tokens 565 :output-tokens 328}]
      (try
        (with-redefs [agent/messages->api-format (fn [messages _ _] messages)
                      model-chat/chat (fn [& _] (assoc (response "verified") :usage usage))]
          (is (= :complete
                 (agent/run-agent-turn! ctx {:provider :test :model model :tools {}
                                             :auto-compact? false :turn-number 0})))
          (is (= usage (:by-type (chat-ctx/get-budget ctx))))
          (is (= #{[:input-tokens 565 model] [:output-tokens 328 model]}
                 (set (dh/q '[:find ?kind ?amount ?model
                              :in $ ?chat-id
                              :where [?c :chat/id ?chat-id]
                              [?l :ledger/context ?c]
                              [?l :ledger/resource ?kind]
                              [?l :ledger/amount ?amount]
                              [?l :ledger/model ?model]]
                            @(:db-conn ctx) (:chat-id ctx)))))
          (is (= 2 (dh/q '[:find (count ?l) . :in $ ?chat-id
                           :where [?c :chat/id ?chat-id] [?l :ledger/context ?c]]
                         @(:db-conn ctx) (:chat-id ctx))))
          (is (= (reduce + (for [[kind amount] usage]
                             (accounting/calculate-cost kind amount {:model model})))
                 (:used (chat-ctx/get-budget ctx))
                 (accounting/get-total-cost (:db-conn ctx) (:chat-id ctx)))))
        (finally (close-chat! ctx))))))

(deftest provider-failure-does-not-turn-previous-known-usage-into-a-complete-total
  (let [ctx (make-chat "failed-usage")]
    (try
      (chat-ctx/account-tokens! ctx :input-tokens 10 {:model "claude-code-haiku"})
      (chat-ctx/account-tokens! ctx :output-tokens 2 {:model "claude-code-haiku"})
      (with-redefs [agent/messages->api-format (fn [messages _ _] messages)
                    model-chat/chat (fn [& _] (throw (ex-info "Fixture provider timed out" {:status 504})))]
        (agent/run-agent-turn! ctx {:provider :test :model "claude-code-haiku" :tools {}
                                    :auto-compact? false :turn-number 1})
        (is (= #{:input-tokens :output-tokens} (:unreported-types (chat-ctx/get-budget ctx))))
        (is (= {:input-tokens 10 :output-tokens 2} (:by-type (chat-ctx/get-budget ctx)))))
      (finally (close-chat! ctx)))))

(deftest tool-usage-preserves-uncertainty
  (doseq [result [{:usage {:input-tokens 0 :output-tokens 0} :usage-forfeited nil}
                  {:usage {:input-tokens 10 :output-tokens 2} :usage-incomplete? true}
                  :lost]]
    (let [ctx (make-chat "uncertain tool")]
      (try
        (with-redefs [model-chat/chat (fn [& _]
                                        (if (= :lost result) (throw (ex-info "lost" {})) result))]
          (let [reply (llm-call/cheap-llm-call "question" "" {:model "gpt-5.6-luna"})]
            (is (true? (:usage-incomplete? reply)))
            (llm-call/account-response! ctx reply)
            (is (= #{:input-tokens :output-tokens} (:unreported-types (chat-ctx/get-budget ctx))))))
        (finally (close-chat! ctx))))))

(deftest response-execution-id-determines-the-charge
  (let [ctx (make-chat "execution identity")
        old "accounts/fireworks/models/kimi-k2p5"
        successor "accounts/fireworks/models/kimi-k3"]
    (try
      (model-registry/ensure-models-loaded!)
      ;; A stored charge keeps its identity and price when a new call resolves.
      (chat-ctx/account-tokens! ctx :input-tokens 1000 {:model old})
      (with-redefs [agent/messages->api-format (fn [messages _ _] messages)
                    model-chat/chat (fn [& _] (assoc (response "done")
                                                     :model successor
                                                     :usage {:input-tokens 1000}))]
        (is (= :complete (agent/run-agent-turn! ctx {:provider :test :model "stub" :tools {}
                                                     :auto-compact? false})))
        (is (= 3600 (:used (chat-ctx/get-budget ctx))
               (accounting/get-total-cost (:db-conn ctx) (:chat-id ctx))))
        (is (= #{[old 600] [successor 3000]}
               (set (dh/q '[:find ?model ?cost :in $ ?chat-id
                            :where [?c :chat/id ?chat-id] [?l :ledger/context ?c]
                            [?l :ledger/cost-microdollars ?cost]
                            [?l :ledger/model ?model]]
                          @(:db-conn ctx) (:chat-id ctx))))))
      (finally (close-chat! ctx)))))

(deftest message-token-metadata-does-not-charge-for-appending-history
  (let [ctx (make-chat "message-metadata")]
    (try
      (let [before (chat-ctx/get-budget ctx)]
        (doseq [role [:user :assistant]]
          (chat-ctx/add-message! ctx {:role role :content "retained history" :tokens 123}))
        (is (= [123 123] (mapv :message/tokens (chat-ctx/get-messages ctx))))
        (is (= before (chat-ctx/get-budget ctx))))
      (finally (close-chat! ctx)))))

(deftest empty-response-after-tools-cannot-complete-with-stale-placeholder
  (testing "one corrective integration step obtains a real final result"
    (let [ctx (make-chat "empty-response")
          run-id (random-uuid)
          responses (atom [(response "") (response "verified result")])]
      (try
        (chat-ctx/add-message!
         ctx {:role :assistant
              :content "Tool calls: [\"clojure_eval\"]"
              :tool-uses [{:tool-use/id "call-1"
                           :tool-use/name "clojure_eval"
                           :tool-use/input {:code "(+ 1 1)"}}]})
        (chat-ctx/add-message!
         ctx {:role :tool-result :tool-use-id "call-1" :content "2"})
        (with-redefs [agent/messages->api-format (fn [messages _ _] messages)
                      model-chat/chat (fn [& _]
                                        (let [result (first @responses)]
                                          (swap! responses subvec 1)
                                          result))]
          (is (= :continue
                 (agent/run-agent-turn!
                  ctx {:provider :test :model "stub" :tools {}
                       :auto-compact? false :turn-number 1 :run-id run-id})))
          (is (.startsWith ^String
               (-> (chat-ctx/get-messages ctx) last :message/content)
                           agent/empty-response-nudge))
          (is (= :complete
                 (agent/run-agent-turn!
                  ctx {:provider :test :model "stub" :tools {}
                       :auto-compact? false :turn-number 2 :run-id run-id})))
          (is (= "verified result"
                 (->> (chat-ctx/get-messages ctx)
                      (filter #(= :assistant (:message/role %)))
                      last
                      :message/content))))
        (finally
          (close-chat! ctx))))))

(deftest repeated-empty-response-fails-instead-of-reusing-old-assistant-content
  (let [ctx (make-chat "repeated-empty")
        run-id (random-uuid)]
    (try
      (with-redefs [agent/messages->api-format (fn [messages _ _] messages)
                    model-chat/chat (fn [& _] (response nil))]
        (is (= :continue
               (agent/run-agent-turn!
                ctx {:provider :test :model "stub" :tools {}
                     :auto-compact? false :turn-number 0 :run-id run-id})))
        (is (= :error
               (agent/run-agent-turn!
                ctx {:provider :test :model "stub" :tools {}
                     :auto-compact? false :turn-number 1 :run-id run-id}))))
      (finally
        (close-chat! ctx)))))

(defn- with-scripted-steps! [ctx responses run-id drive]
  (let [left (atom (vec responses))]
    (with-redefs [agent/messages->api-format (fn [messages _ _] messages)
                  model-chat/chat (fn [& _]
                                    (let [result (first @left)]
                                      (swap! left subvec 1)
                                      result))
                  tools/execute (fn [_ _ _]
                                  {:type :success :content "written"
                                   :authorization {:decision :authorized :sources #{:test}}})]
      (drive (fn [turn]
               (agent/run-agent-turn! ctx {:provider :test :model "stub" :tools {}
                                           :auto-compact? false :turn-number turn
                                           :run-id run-id}))))))

(defn- scripted-turns!
  "Drive the scripted exchanges directly, including any steps after a stop."
  [ctx responses & {:keys [run-id] :or {run-id (random-uuid)}}]
  (with-scripted-steps! ctx responses run-id #(mapv % (range (count responses)))))

(defn- acting
  "A reply that calls a tool; `n` keeps calls distinct (the doom-loop guard
   ends a turn that repeats one)."
  [n]
  (assoc (response "") :tool-calls [{:id (str "call-" n) :name "fixture" :input {:n n}}]))

(defn- speaker-grant [ctx id limit exchange]
  (let [activity (volatile! {})
        {:keys [invoke request!]} (speaker/supervisor ctx id limit
                                                      (fn [step]
                                                        (binding [agent/*run-activity* activity]
                                                          (exchange step))))]
    {:room :example :actor :speaker :operations {:exchange {:invoke invoke} :request {:invoke request!}}}))

(deftest room-speaker-drives-the-turn-harness
  (let [source (slurp (io/resource "dvergr/room/examples/speaker.sci"))
        repeated (acting 1)]
    (doseq [[mode limit responses expected steps]
            [[:advance 2 [(acting 1) (response "verified")] :complete [0 1]]
             [:advance 1 [(acting 1) (response "unreachable")] :step-limit [0]]
             [:pause 2 [(response "unreachable")] :paused []]
             [:pause-after-tool 2 [(acting 1) (response "unreachable")] :paused [0]]
             [:advance 4 [repeated repeated repeated (response "unreachable")]
              outcome/repeated-tool-call [0 1 2]]]]
      (let [ctx (make-chat "room speaker")
            id (random-uuid)
            run-id (random-uuid)
            calls (atom [])]
        (try
          (chat-ctx/add-message! ctx {:role :user :content "check"})
          (with-scripted-steps! ctx responses run-id
            (fn [exchange]
              (let [signal (promise)
                    grant (speaker-grant ctx id limit
                                         (fn [step]
                                           (swap! calls conj step)
                                           (let [result (exchange step)]
                                             (when (= :pause-after-tool mode)
                                               (reset! @signal :pause))
                                             result)))
                    invoke (get-in grant [:operations :exchange :invoke])
                    initial (if (= :pause-after-tool mode) :advance mode)
                    {:keys [world preference events task]}
                    (program/open! {:source source :preference initial :grant grant})]
                (try
                  (deliver signal preference)
                  (is (thrown? Exception (invoke [run-id 0])))
                  (is (thrown? Exception (invoke [id 1])))
                  (dotimes [_ (inc limit)] (spindel/append! events id))
                  (spindel/close! events)
                  (is (= expected (spindel/value task 10000 ::timeout)))
                  (when (seq steps)
                    (is (thrown? Exception (invoke [id 0]))))
                  (when (not= :paused expected)
                    (is (thrown? Exception (invoke [id (count steps)]))))
                  (is (= steps @calls))
                  (finally (effect/close! world))))))
          (let [messages (chat-ctx/get-messages ctx)]
            (is (= (count (filter (comp seq :tool-calls) (take (count steps) responses)))
                   (count (filter #(= :tool-result (:message/role %)) messages))))
            (when (= :complete expected)
              (is (= "verified" (:message/content (last messages))))))
          (finally (close-chat! ctx)))))))

(defn- called
  "An assistant message calling `code` and its tool result."
  [id code result]
  [{:message/role :assistant
    :message/tool-uses [{:tool-use/id id :tool-use/name "clojure_eval" :tool-use/input {:code code}}]}
   {:message/role :tool-result :message/tool-use-id id :message/content result}])

(deftest a-repeated-call-is-a-doom-loop-only-when-its-result-repeats
  (let [load "(load-string (slurp \"/out/model/m.clj\"))"]
    (testing "the same call, failing the same way, is a loop"
      (is (= "clojure_eval"
             (:tool-use/name (agent/detect-doom-loop
                              (mapcat #(called (str "c" %) load "Evaluation error: boom") (range 3)))))))
    (testing "reloading a file between edits sees the edits: progress"
      (is (nil? (agent/detect-doom-loop
                 (concat (called "c1" load "=> 1") (called "c2" load "=> 2") (called "c3" load "=> 3"))))))))

(deftest repeated-tools-stop-instead-of-completing-with-a-placeholder
  (let [ctx (make-chat "controlled-stop")
        call (assoc (response "") :tool-calls [{:id "same" :name "clojure_eval" :input {:code "(/ 1 0)"}}])]
    (try
      (chat-ctx/add-message! ctx {:role :user :content "compute"})
      (is (= [:continue :continue outcome/repeated-tool-call]
             (scripted-turns! ctx [call call call])))
      (is (= 3 (count (filter #(= :tool-result (:message/role %)) (chat-ctx/get-messages ctx)))))
      (is (= :repeated-tool-call (outcome/error-stop-reason (outcome/as-error outcome/repeated-tool-call))))
      (doseq [invalid [:complete {:status :stopped} (assoc outcome/repeated-tool-call :extra true)
                       {:status :stopped :reason :anything}]]
        (is (not (outcome/stopped? invalid))))
      (is (nil? (outcome/error-stop-reason (ex-info "arbitrary" {:reason :repeated-tool-call}))))
      (finally (close-chat! ctx)))))

(deftest silent-after-acting-completes-a-run-without-a-reply
  ;; Codex answers its output schema with {content: "", tool_calls: []} when
  ;; it is done: in a Run that acted, two empty replies end it with no reply
  (let [ctx (make-chat "silent-finish")]
    (try
      (chat-ctx/add-message! ctx {:role :user :content "book it"})
      (let [activity (volatile! {})]
        (binding [agent/*run-activity* activity]
          (is (= [:continue :continue :complete]
                 (scripted-turns! ctx [(acting 1) (response "") (response "")]))))
        (is (= {:acted? true :silent? true} @activity)))
      (testing "a later Run, with no user message since the first one acted, still fails on silence"
        (binding [agent/*run-activity* (volatile! {})]
          (is (= [:continue :error] (scripted-turns! ctx [(response "") (response "")])))))
      (testing "a user message mid-Run (steering) does not undo the Run's work"
        (let [activity (volatile! {})]
          (binding [agent/*run-activity* activity]
            (is (= [:continue] (scripted-turns! ctx [(acting 2)])))
            (chat-ctx/add-message! ctx {:role :user :content "also check the date"})
            (is (= [:continue :complete] (scripted-turns! ctx [(response "") (response "")]))))))
      (testing "outside a Run (room drivers, protocols) silence after acting still fails"
        (is (= [:continue :continue :error]
               (scripted-turns! ctx [(acting 3) (response "") (response "")]))))
      (finally (close-chat! ctx)))))

(deftest successful-run-does-not-consume-a-later-runs-empty-retry
  (let [ctx (make-chat "run-scoped-empty")
        first-run (random-uuid)
        later-run (random-uuid)
        responses (atom [(response "") (response "first result") (response "")])]
    (try
      (with-redefs [agent/messages->api-format (fn [messages _ _] messages)
                    model-chat/chat (fn [& _]
                                      (let [result (first @responses)]
                                        (swap! responses subvec 1)
                                        result))]
        (is (= :continue
               (agent/run-agent-turn!
                ctx {:provider :test :model "stub" :tools {}
                     :auto-compact? false :turn-number 0 :run-id first-run})))
        (is (= :complete
               (agent/run-agent-turn!
                ctx {:provider :test :model "stub" :tools {}
                     :auto-compact? false :turn-number 1 :run-id first-run})))
        (is (= :continue
               (agent/run-agent-turn!
                ctx {:provider :test :model "stub" :tools {}
                     :auto-compact? false :turn-number 0 :run-id later-run})))
        (is (= 2
               (->> (chat-ctx/get-messages ctx)
                    (filter #(and (= :system (:message/role %))
                                  (str/starts-with? (:message/content %)
                                                    agent/empty-response-nudge)))
                    count))))
      (finally
        (close-chat! ctx)))))

(defn- tool-call-rows [ctx]
  (dh/q '[:find [(pull ?c [:tool-call/tool-use-id :tool-call/status :tool-call/started-at
                           :tool-call/ended-at :tool-call/duration-ms :tool-call/result]) ...]
          :where [?c :tool-call/id _]]
        @(:db-conn ctx)))

(deftest a-tool-call-is-recorded-while-it-runs
  ;; Recorded when it starts, completed when it ends: a call in flight is
  ;; visible, and timed from its real start (the record used to appear only
  ;; afterwards, with the end time as its start).
  (let [ctx (make-chat "tool-in-flight")
        entered (promise)
        release (promise)]
    (try
      (with-redefs [agent/messages->api-format (fn [messages _ _] messages)
                    model-chat/chat (fn [& _] (assoc (response "")
                                                     :tool-calls [{:id "call-slow" :name "fixture" :input {}}]))
                    tools/execute (fn [_ _ _]
                                    (deliver entered true)
                                    (deref release 5000 nil)
                                    {:type :success :content "done"})]
        (let [turn (future (agent/run-agent-turn! ctx {:provider :test :model "stub" :tools {}
                                                       :auto-compact? false :turn-number 0}))]
          (is (true? (deref entered 5000 :timeout)))
          (let [[row] (tool-call-rows ctx)]
            (is (= :running (:tool-call/status row)) "visible while it runs")
            (is (inst? (:tool-call/started-at row)))
            (is (nil? (:tool-call/ended-at row))))
          (Thread/sleep 50)
          (deliver release true)
          (is (= :continue (deref turn 5000 :timeout)))
          (let [[row] (tool-call-rows ctx)]
            (is (= :completed (:tool-call/status row)))
            (is (= "call-slow" (:tool-call/tool-use-id row)))
            (is (not (.before ^java.util.Date (:tool-call/ended-at row)
                              ^java.util.Date (:tool-call/started-at row))))
            (is (<= 50 (:tool-call/duration-ms row)) "timed from its real start"))))
      (finally (close-chat! ctx)))))

(deftest a-tool-that-throws-still-closes-its-record
  (let [ctx (make-chat "tool-throws")
        stages (atom [])]
    (try
      (with-redefs [agent/messages->api-format (fn [messages _ _] messages)
                    model-chat/chat (fn [& _] (assoc (response "")
                                                     :tool-calls [{:id "call-bad" :name "fixture" :input {}}]))
                    tools/execute (fn [& _] (throw (ex-info "tool exploded" {})))]
        (try (agent/run-agent-turn! ctx {:provider :test :model "stub" :tools {}
                                         :on-stage (fn [k n] (swap! stages conj [k (some? n)]))
                                         :auto-compact? false :turn-number 0})
             (catch Throwable _ nil))
        (is (= [[:provider false] [:provider true] [:tool false] [:tool true]] @stages))
        (let [[row] (tool-call-rows ctx)]
          (is (= :error (:tool-call/status row)) "not left :running")
          (is (str/includes? (:tool-call/result row) "tool exploded"))))
      (finally (close-chat! ctx)))))

(deftest retired-model-charges-successor-price-and-persists-execution-id
  (let [ctx (make-chat "successor usage")
        old "accounts/fireworks/models/kimi-k2p5"
        successor "accounts/fireworks/models/kimi-k3"
        formatted (atom nil)
        executed (atom nil)]
    (try
      (with-redefs [agent/messages->api-format (fn [messages _ model] (reset! formatted model) messages)
                    model-chat/chat (fn [_ opts]
                                      (reset! executed (:model opts))
                                      (assoc (response "done") :usage {:input-tokens 1000}))]
        (is (= :complete (agent/run-agent-turn! ctx {:provider :fireworks :model old :tools {}
                                                     :auto-compact? false :turn-number 0})))
        (is (= successor @formatted @executed))
        (is (= 3000 (:used (chat-ctx/get-budget ctx))
               (accounting/get-total-cost (:db-conn ctx) (:chat-id ctx))))
        (is (= #{successor}
               (set (dh/q '[:find [?model ...] :in $ ?chat-id
                            :where [?c :chat/id ?chat-id] [?l :ledger/context ?c]
                            [?l :ledger/model ?model]]
                          @(:db-conn ctx) (:chat-id ctx)))))
        ;; Reading an old identity still uses its stored rate, never a successor's.
        (is (= 600 (accounting/calculate-cost :input-tokens 1000 {:model old}))))
      (finally (close-chat! ctx)))))

(deftest summary-routing-respects-the-turn-provider
  (with-redefs [model-registry/resolve-alias #(if (= % "short") "other" %)
                model-registry/get-default (constantly "other")
                model-registry/get-model (fn [id] (get {"other" {:provider :paid}
                                                        "local" {:provider :subscription}} id))]
    (let [turn {:model "local" :provider :subscription}
          other {:model "other" :provider :paid}]
      (is (= turn (agent/summary-route turn nil)))
      (is (= turn (agent/summary-route (dissoc turn :provider) nil)))
      (is (= other (agent/summary-route turn "short")))
      (is (= other (agent/summary-route {:model "large" :provider :paid} nil))))))

(deftest context-limit-stops-before-dispatch
  (let [ctx (make-chat "context admission")
        calls (atom [])
        opts {:provider :test :model "mock" :tools {}}
        msg (fn [role n] {:message/id (random-uuid) :message/content "fixture"
                          :message/role role :message/tokens n})
        history [(msg :system 10) (msg :user 200) (msg :user 10) (msg :user 10)]
        chat (assoc ctx :db-conn nil :durable? false)]
    (try
      (with-redefs [agent/turn-window (constantly 100)
                    agent/messages->api-format (fn [messages _ _] messages)
                    model-chat/chat (fn [_ opts]
                                      (swap! calls conj (if (:on-text opts) :candidate :summary))
                                      (response "ok"))]
        (doseq [[messages options]
                [[(assoc-in history [1 :message/important?] true) opts]
                 [history (assoc opts :auto-compact? false)]
                 [[(msg :system 100)] (assoc opts :system-suffix "note")]
                 [[(msg :user 91)] (assoc opts :model-opts {:max-tokens 10})]
                 [[(msg :user 99)] (assoc opts :tools {"read" {:name "read" :parameters {}}})]]]
          (chat-ctx/replace-messages! chat messages)
          (is (= outcome/context-limit (agent/run-agent-turn! chat options)))
          (is (= messages (chat-ctx/get-messages chat))))
        (chat-ctx/replace-messages! chat [(msg :user 1)])
        (with-redefs [agent/messages->api-format (fn [& _] [{:arguments (apply str (repeat 401 "x"))}])]
          (is (= outcome/context-limit (agent/run-agent-turn! chat opts))))
        (is (empty? @calls))
        (is (= :context-limit (outcome/error-stop-reason (outcome/as-error outcome/context-limit))))
        (is (not (outcome/stopped? (assoc outcome/context-limit :extra true))))
        (chat-ctx/replace-messages! chat [(msg :user 100)])
        (is (= :complete (agent/run-agent-turn! chat opts)))
        (is (= [:candidate] @calls))
        (reset! calls [])
        (chat-ctx/replace-messages! chat history)
        (let [entries (atom 0)]
          (with-redefs [model-chat/chat (fn [_ _]
                                          (provider/before-dispatch!)
                                          (throw (ex-info "Unexpected summary transport" {})))]
            (is (= :cancelled (agent/run-agent-turn!
                               chat (assoc opts :before-dispatch
                                           #(do (swap! entries inc)
                                                (throw (java.util.concurrent.CancellationException.)))))))
            (is (= 1 @entries))
            (is (= history (chat-ctx/get-messages chat)))))
        (is (= :complete (agent/run-agent-turn! chat opts)))
        (is (= [:summary :candidate] @calls))
        (chat-ctx/replace-messages! chat history)
        (with-redefs [model-chat/chat (fn [_ _]
                                        (chat-ctx/add-message! chat {:role :user :content "steer" :tokens 120})
                                        (response "ok"))]
          (is (= outcome/context-limit (agent/run-agent-turn! chat opts)))
          (is (some #(= "steer" (:message/content %)) (chat-ctx/get-messages chat)))))
      (finally (close-chat! ctx)))))

(deftest a-pinned-summary-route-survives-turn-admission
  (let [ctx (make-chat "pinned compaction")
        route {:model "candidate" :provider :custom}
        actual (atom nil)]
    (try
      (with-redefs [agent/summary-route (fn [& _] (throw (ex-info "unexpected second resolution" {})))
                    agent/messages->api-format (fn [messages _ _] messages)
                    dvergr.chat.compaction/maybe-compact!
                    (fn [_ & {:as opts}] (reset! actual (select-keys opts [:model :provider])))
                    model-chat/chat (fn [& _] (response "done"))]
        (chat-ctx/add-message! ctx {:role :user :content "hi"})
        (is (= :complete (agent/run-agent-turn! ctx (assoc route :summary-route route :tools {} :turn-number 0))))
        (is (= route @actual)))
      (finally (close-chat! ctx)))))
