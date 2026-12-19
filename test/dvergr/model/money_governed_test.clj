(ns dvergr.model.money-governed-test
  "A Run allocated microdollars with `{:money-governed? true}` is governed by
   money alone: every dispatch reserves a bound of its cost before egress and
   settles it, with no `model-dispatches` unit. `:list-price?` charges a
   subscription model at its list price, and a Claude Code call in explicit
   text mode is one such dispatch (doc/worlds-and-forks.md, Worlds,
   savepoints and budgets)."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [datahike.api :as dh]
            [dvergr.agent.run :as run]
            [dvergr.chat.schema :as schema]
            [dvergr.discourse :as d]
            [dvergr.model.api.claude-code :as claude-code]
            [dvergr.model.api.codex-subscription :as codex]
            [dvergr.model.api.openai :as openai]
            [dvergr.model.chat :as chat]
            [dvergr.model.gateway :as gateway]
            [dvergr.model.pricing :as pricing]
            [dvergr.model.provider :as p]
            [dvergr.model.providers :as providers]
            [dvergr.model.registry :as registry]
            [dvergr.model.reservation-test :as fixture]
            [dvergr.resource :as resource]
            [dvergr.resource.dispatch :as dispatch]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.room.store :as store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.runtime.ctx :as rctx]
            [jsonista.core :as json])
  (:import [java.io ByteArrayInputStream IOException]
           [java.util.concurrent CountDownLatch TimeUnit]))

(use-fixtures :each
  (fn [f]
    (with-redefs-fn {#'registry/registry (atom registry/default-models)
                     #'registry/aliases (atom @registry/aliases)
                     #'registry/defaults (atom @registry/defaults)}
      #(do (registry/load-models-resource!)
           (f)))))

(defn- with-run
  "A top-level Run allocated `resources` with allocation `opts`: `f` gets the
   control Room and the Run id, with the Run's model scope bound, and its
   spend wallet unless `spend?` is false."
  ([resources opts f] (with-run resources opts true f))
  ([resources opts spend? f]
   (let [cfg {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}
         id (keyword (str "money-governed-" (random-uuid)))
         chat-id (random-uuid)
         run-id (random-uuid)]
     (dh/create-database cfg)
     (let [conn (dh/connect cfg)]
       (schema/ensure-full-schema! conn)
       (dh/transact conn [(merge (schema/create-chat-entity {:id chat-id :title "money"})
                                 {:room/slug (store/room-id->slug id) :room/type :internal})])
       (resource/install-connection! conn id chat-id)
       (let [room (d/make-room {:id id :ctx (rctx/world) :store (datahike-store/make conn)})
             trigger (d/message :test :_runs "money" nil {:role :user})]
         (try
           (resource/install-unit! room {:symbol resource/model-dispatches
                                         :name "Native model dispatch admission" :precision 0})
           (resource/mint! room {:id (random-uuid) :resources resources})
           (d/post! room trigger)
           (run/start! room :test trigger nil {:id run-id})
           (resource/allocate-run! room run-id nil resources opts)
           (binding [resource/*model-scope* (resource/model-scope room run-id)
                     resource/*spend-wallet* (when spend?
                                               (resource/spending (resource/spend-wallet room run-id)
                                                                  [:test run-id]))]
             (f room run-id))
           (finally
             (lifecycle/close-wallet! room run-id)
             (lifecycle/await-closed! room run-id 10000)
             (run/finish! run-id :completed)
             (d/close-room! room)
             (dh/release conn))))))))

(defn- start-child!
  "A durable Run of `room` that can be allocated resources."
  [room]
  (let [child (random-uuid) trigger (d/message :test :_runs "child" nil {:role :user})]
    (d/post! room trigger)
    (run/start! room :test trigger nil {:id child})
    child))

(def ^:private governed {:money-governed? true})
(def ^:private list-price {:money-governed? true :list-price? true})
(def ^:private request @#'fixture/request)
(defn- left [room run-id] (resource/wallet-microdollars room run-id))

(defn- dispatch!
  "One gateway dispatch of a model call bounded at `bound`, settled at `cost`
   (nil: an answer without final usage)."
  [bound cost request-fn]
  (binding [gateway/*request-fn* request-fn
            dispatch/*dispatch-bound* bound]
    (dispatch/with-dispatch-accounting
      (gateway/request! request)
      (dispatch/settle-dispatches! cost))))

;; ---------------------------------------------------------------------------
;; D1: money-governed Runs
;; ---------------------------------------------------------------------------

(deftest the-scope-says-which-governance-applies-and-is-durable
  (with-run {resource/microdollars 10000M} governed
    (fn [room run-id]
      (is (= {:room room :run-id run-id :admission? false :money-governed? true :list-price? false}
             (resource/model-scope room run-id)))
      (is (= {:money-governed? true :list-price? false} (resource/run-dispatch-policy room run-id)))
      (testing "a replay of the allocation is answered from its receipt and keeps the policy"
        (is (some? (:receipt (resource/allocate-run! room run-id nil {resource/microdollars 10000M} governed))))
        (is (some? (:receipt (resource/allocate-run! room run-id nil {resource/microdollars 10000M})))))
      (testing "a replay asking for a policy the allocation was made without is refused"
        (is (= ::resource/dispatch-policy-conflict
               (:type (ex-data (try (resource/allocate-run! room run-id nil {resource/microdollars 10000M} list-price)
                                    nil (catch clojure.lang.ExceptionInfo e e)))))))))
  (with-run {resource/microdollars 10000M resource/model-dispatches 2M} governed
    (fn [room run-id]
      (is (= {:admission? true :money-governed? true :list-price? false}
             (select-keys (resource/model-scope room run-id) [:admission? :money-governed? :list-price?])))))
  (testing "a policy that cannot hold is refused before anything is allocated"
    (with-run {resource/microdollars 10000M} nil
      (fn [room _]
        (doseq [[resources opts] [[{resource/microdollars 10M} {:list-price? true}]
                                  [{resource/model-dispatches 1M} governed]
                                  [{resource/microdollars 10M} {:governed true}]]]
          (let [child (start-child! room)]
            (is (= ::resource/invalid-dispatch-policy
                   (:type (ex-data (try (resource/allocate-run! room child nil resources opts) nil
                                        (catch clojure.lang.ExceptionInfo e e))))))
            (run/finish! child :completed)))))))

(deftest a-money-governed-run-reserves-before-egress-and-settles-the-rest-back
  (with-run {resource/microdollars 10000M} governed
    (fn [room run-id]
      (let [seen (atom nil)]
        (dispatch! 5000M 1200M (fn [_] (reset! seen (left room run-id)) {:status 200}))
        (is (= 5000M @seen) "the bound left the wallet before the dispatch did")
        (is (= 8800M (left room run-id)) "settled at its cost, the unused bound returned")))))

(deftest a-money-governed-run-is-refused-before-egress-when-it-cannot-cover-the-bound
  (with-run {resource/microdollars 10000M} governed
    (fn [room run-id]
      (let [calls (atom 0)]
        (is (thrown? clojure.lang.ExceptionInfo
                     (dispatch! 10001M 1M (fn [_] (swap! calls inc) {:status 200}))))
        (testing "no bound is no dispatch, also without a spend wallet bound"
          (binding [resource/*spend-wallet* nil]
            (is (= ::dispatch/unbounded-dispatch
                   (:type (ex-data (try (dispatch! nil 1M (fn [_] (swap! calls inc) {:status 200})) nil
                                        (catch clojure.lang.ExceptionInfo e e))))))))
        (is (zero? @calls))
        (is (= 10000M (left room run-id)))
        (testing "an empty wallet stays governed"
          (dispatch! 10000M 10000M (fn [_] {:status 200}))
          (is (zero? (left room run-id)))
          (is (:money-governed? (resource/model-scope room run-id)))
          (is (thrown? clojure.lang.ExceptionInfo (dispatch! 1M 1M (fn [_] (swap! calls inc) {:status 200}))))
          (is (zero? @calls)))))))

(deftest a-priced-run-makes-more-than-ten-calls-without-a-dispatch-unit
  (with-run {resource/microdollars 10000M} governed
    (fn [room run-id]
      (let [calls (atom 0)]
        (dotimes [_ 12] (dispatch! 500M 10M (fn [_] (swap! calls inc) {:status 200})))
        (is (= 12 @calls))
        (is (= 9880M (left room run-id)))
        (is (= {resource/microdollars 9880M} (resource/run-balance room run-id)) "no admission unit appears")))))

(deftest the-payer-is-the-runs-wallet-without-a-spend-binding
  (with-run {resource/microdollars 10000M} governed false
    (fn [room run-id]
      (dispatch! 5000M 300M (fn [_] {:status 200}))
      (is (= 9700M (left room run-id))))))

(deftest concurrent-reservations-from-one-wallet-never-overdraw
  (with-run {resource/microdollars 10000M} governed
    (fn [room run-id]
      (let [n 5 attempted (CountDownLatch. n) release (CountDownLatch. 1) entered (atom 0)
            jobs (mapv (fn [_]
                         (future
                           (try
                             (dispatch! 4000M nil (fn [_]
                                                    (swap! entered inc)
                                                    (.countDown attempted)
                                                    (.await release 10 TimeUnit/SECONDS)
                                                    {:status 200}))
                             :answered
                             (catch clojure.lang.ExceptionInfo _
                               (.countDown attempted)
                               :refused))))
                       (range n))]
        (is (.await attempted 10 TimeUnit/SECONDS))
        (is (= 2 @entered) "only the reservations the wallet covers leave")
        (is (= 2000M (left room run-id)))
        (.countDown release)
        (is (= {:answered 2 :refused 3} (frequencies (map #(deref % 10000 :timeout) jobs))))
        (is (= 2000M (left room run-id)) "an answer without final usage keeps its bound")))))

(deftest a-microdollar-run-that-did-not-opt-in-behaves-as-before
  (with-run {resource/microdollars 10000M} nil
    (fn [room run-id]
      (is (nil? (resource/model-scope room run-id)))
      (is (= {:money-governed? false :list-price? false} (resource/run-dispatch-policy room run-id)))
      (let [seen (atom nil)]
        (binding [gateway/*request-fn* (fn [_] (reset! seen (left room run-id)) {:status 200})
                  dispatch/*dispatch-bound* 50000M]
          (gateway/request! request))
        (is (= 10000M @seen) "nothing is reserved, also with a bound above the balance"))
      (is (= {:charged 10000M :exhausted? true} (resource/charge-spend! 12000M))
          "spend is charged after the call, capped at what is left"))))

(deftest a-child-of-a-money-governed-run-is-governed
  (with-run {resource/microdollars 10000M resource/model-dispatches 2M} list-price
    (fn [room run-id]
      (let [close! (fn [child]
                     (lifecycle/close-wallet! room child)
                     (lifecycle/await-closed! room child 10000)
                     (run/finish! child :completed))]
        (let [child (start-child! room)]
          (resource/allocate-run! room child run-id {resource/microdollars 1000M})
          (is (= {:money-governed? true :list-price? true} (resource/run-dispatch-policy room child)))
          (is (:money-governed? (resource/model-scope room child)))
          (close! child))
        (testing "a child granted no money inherits nothing"
          (let [child (start-child! room)]
            (resource/allocate-run! room child run-id {resource/model-dispatches 1M})
            (is (= {:money-governed? false :list-price? false} (resource/run-dispatch-policy room child)))
            (is (= {:admission? true :money-governed? false :list-price? false}
                   (select-keys (resource/model-scope room child) [:admission? :money-governed? :list-price?])))
            (close! child)))))))

(deftest a-lost-settlement-acknowledgement-does-not-charge-twice
  (with-run {resource/microdollars 10000M} governed
    (fn [room run-id]
      (let [owner (dispatch/make-dispatch-owner) fail? (atom true) commands (atom [])]
        (binding [resource/*model-scope* (assoc resource/*model-scope* :dispatch-owner owner)]
          (@#'fixture/with-transfer-fault
           room
           (fn [commit! command]
             (swap! commands conj command)
             (let [result (commit!)]
               (when (and @fail? (= :consume (:kind command)))
                 (throw (IOException. "Settlement committed; acknowledgement lost")))
               result))
           (fn []
             (is (thrown? clojure.lang.ExceptionInfo (dispatch! 5000M 1200M (fn [_] {:status 200}))))
             (reset! fail? false)
             (is (= :complete (dispatch/reconcile-dispatch-owner! owner room run-id)))
             (is (= 8800M (left room run-id)) "the replayed settlement consumed the cost once")
             (doseq [[_ attempts] (group-by :id @commands)] (is (apply = attempts))))))))))

(deftest a-settled-answer-is-not-charged-again-by-its-consumer
  (with-run {resource/microdollars 10000000M} governed
    (fn [room run-id]
      (let [sse (str "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"hi\"}}]}\n\n"
                     "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                     "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":10}}\n\n"
                     "data: [DONE]\n\n")
            model "gpt-5.6-luna"
            {:keys [input output]} (:pricing (registry/get-model model))
            cost (bigdec (+ (* 100 input) (* 10 output)))]
        (binding [gateway/*request-fn* (fn [_] {:status 200 :body (ByteArrayInputStream. (.getBytes sse "UTF-8"))})]
          (with-redefs-fn {#'providers/get-provider! (constantly (openai/create {:api-key "test" :base-url "https://model.test"}))
                           #'providers/ensure-initialized! (constantly nil)}
            #(let [response (chat/chat [{:role "user" :content "hello"}] {:model model :max-tokens 100})]
               (is (true? (:usage-settled response)))
               (resource/charge-usage! model (:usage response) {:settled? (:usage-settled response)
                                                                :priced (:priced response)})
               (is (= (- 10000000M cost) (left room run-id)) "paid once, by its settlement"))))))))

;; ---------------------------------------------------------------------------
;; D2: list-price charging of subscription models
;; ---------------------------------------------------------------------------

(deftest list-price-prices-a-subscription-at-its-list-model-only-when-opted-in
  (let [sub (registry/get-model! "claude-code-haiku")
        bound #(dispatch/dispatch-bound (dispatch/charged-model-def sub) {} 1000 32000)]
    (binding [resource/*model-scope* {:room nil :run-id nil :admission? false :money-governed? true}]
      (is (= "claude-code-haiku" (dispatch/charged-model "claude-code-haiku")))
      (is (= 0M (bound)) "a governed Run without list price: a subscription is free, as before"))
    (binding [resource/*model-scope* {:admission? false :money-governed? true :list-price? true}]
      (is (= "claude-haiku-5-5" (dispatch/charged-model "claude-code-haiku")))
      (is (= "claude-haiku-5-5" (dispatch/charged-model "claude-code-haiku@high")))
      (is (= "gpt-5.6-luna" (dispatch/charged-model "gpt-5.6-luna")) "an API model keeps its own price")
      (is (= (dispatch/dispatch-bound (registry/get-model! "claude-haiku-5-5") {} 1000 32000) (bound))))))

(deftest a-list-priced-subscription-without-an-output-limit-is-bounded-by-its-max-output
  (let [codex-call (fn [room run-id wallet-seen calls]
                     (let [provider (codex/create {:credentials (gateway/static-credentials :fixture {} #{"https://chatgpt.com"})})]
                       ;; 400: a definite refusal, released whole, never retried
                       (binding [gateway/*request-fn* (fn [_] (swap! calls inc) (reset! wallet-seen (left room run-id)) {:status 400})]
                         (with-redefs [providers/ensure-initialized! (constantly nil) providers/get-provider! (constantly provider)]
                           (try (chat/chat [{:role "user" :content "hello"}] {:model "codex-subscription-sol"}) nil
                                (catch clojure.lang.ExceptionInfo e e))))))
        sub (registry/get-model! "codex-subscription-sol")]
    (testing "the request sets no limit, so the model's own maximum output bounds it"
      (binding [resource/*model-scope* {:list-price? true :money-governed? true}]
        (is (= 128000 (dispatch/output-limit sub nil)))
        (is (= 1000 (dispatch/output-limit sub 1000)) "a request's own limit wins"))
      (binding [resource/*model-scope* {:list-price? false :money-governed? true}]
        (is (nil? (dispatch/output-limit sub nil)) "without list price nothing is inferred")))
    (testing "a wallet below the bound is refused before egress"
      (with-run {resource/microdollars 1000M} list-price
        (fn [room run-id]
          (let [calls (atom 0)]
            (is (instance? clojure.lang.ExceptionInfo (codex-call room run-id (atom nil) calls)))
            (is (zero? @calls))
            (is (= 1000M (left room run-id)))))))
    (testing "a covered call reserves at list price before egress; a refusal releases it"
      (with-run {resource/microdollars 10000000M} list-price
        (fn [room run-id]
          (let [calls (atom 0) seen (atom nil)]
            (codex-call room run-id seen calls)
            (is (= 1 @calls))
            (is (< @seen 10000000M) "the bound left the wallet before the request did")
            (is (= 10000000M (left room run-id)) "the refused dispatch was released whole")))))))

;; ---------------------------------------------------------------------------
;; D3: governed Claude Code calls in explicit text mode
;; ---------------------------------------------------------------------------

(defn- result-line [usage]
  (json/write-value-as-string
   {:type "result" :result "governed ok" :session_id "s"
    :usage usage :modelUsage {"claude-haiku-5-5" {}}}))

(defn- with-cli
  "`f` with the Claude Code provider's CLI a script that records its output
   limit environment variable and its start in `dir`, then answers `line`."
  [line f]
  (let [dir (doto (.getAbsoluteFile (java.io.File/createTempFile "governed-cli" "")) (.delete) (.mkdirs))
        script (doto (java.io.File. dir "claude") (.createNewFile) (.setExecutable true))
        before (claude-code/settings-snapshot)]
    (try
      (spit script (str "#!/bin/sh\ncat >/dev/null\n"
                        "printf '%s' \"$CLAUDE_CODE_MAX_OUTPUT_TOKENS\" > '" dir "/max-output'\n"
                        (when line (str "printf '%s\\n' '" line "'\n"))))
      (claude-code/configure! {:cli (.getAbsolutePath script) :env nil})
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    providers/get-provider! (constantly (claude-code/create {}))]
        (f #(let [file (java.io.File. dir "max-output")] (when (.exists file) (slurp file)))))
      (finally
        (claude-code/restore-settings! before)
        (run! #(.delete ^java.io.File %) (reverse (file-seq dir)))))))

(def ^:private cli-call {:model "claude-code-haiku" :execution-mode :text})

(deftest a-governed-claude-code-text-call-reserves-and-settles-at-list-price
  (with-run {resource/microdollars 1000000M} list-price
    (fn [room run-id]
      (with-cli (result-line {:input_tokens 1000 :output_tokens 200})
        (fn [cap]
          (let [seen (atom nil)
                response (binding [p/*before-dispatch* #(reset! seen (left room run-id))]
                           (chat/chat [{:role "user" :content "hello"}] cli-call))
                cost (:microdollars (pricing/priced-usage "claude-haiku-5-5" {:input-tokens 1000 :output-tokens 200}))]
            (is (= "governed ok" (:content response)))
            (is (< @seen 1000000M) "the list-price bound was reserved before the CLI started")
            (is (= "32000" (cap)) "the CLI runs with the output limit the bound assumed")
            (is (pos? cost))
            (is (true? (:usage-settled response)))
            (is (= cost (:microdollars (:priced response))) "priced at the list price model")
            (is (= (- 1000000M (bigdec cost)) (left room run-id)) "the wallet is drawn down by the notional cost")
            (testing "a lower requested output limit is passed to the CLI"
              (chat/chat [{:role "user" :content "hello"}] (assoc cli-call :max-tokens 1000))
              (is (= "1000" (cap))))))))))

(deftest a-governed-claude-code-call-the-wallet-cannot-cover-does-not-start
  ;; the call's bound is its 32000 output tokens at Haiku's list price and
  ;; its few input tokens: about 16500 microdollars
  (with-run {resource/microdollars 10000M} list-price
    (fn [room run-id]
      (with-cli (result-line {:input_tokens 1 :output_tokens 1})
        (fn [cap]
          (is (thrown? clojure.lang.ExceptionInfo (chat/chat [{:role "user" :content "hello"}] cli-call)))
          (is (nil? (cap)) "the CLI never started")
          (is (= 10000M (left room run-id))))))))

(deftest a-governed-claude-code-call-refused-before-its-process-releases-its-reservation
  (with-run {resource/microdollars 1000000M} list-price
    (fn [room run-id]
      (with-cli (result-line {:input_tokens 1 :output_tokens 1})
        (fn [cap]
          (with-redefs [claude-code/usage-limited? (constantly true)]
            (is (thrown? clojure.lang.ExceptionInfo (chat/chat [{:role "user" :content "hello"}] cli-call))))
          (is (nil? (cap)))
          (is (= 1000000M (left room run-id))))))))

(deftest a-governed-claude-code-call-without-final-usage-forfeits-its-reservation
  (with-run {resource/microdollars 1000000M} list-price
    (fn [room run-id]
      (with-cli nil
        (fn [cap]
          (is (thrown? clojure.lang.ExceptionInfo (chat/chat [{:role "user" :content "hello"}] cli-call)))
          (is (some? (cap)) "the CLI ran")
          (is (< (left room run-id) 1000000M) "an unknown outcome keeps its bound"))))))

;; It was: the CLI's agent mode and its implicit text mode are refused under
;; any model scope (`::claude-code/unbounded-cli-call`). A call of many model
;; turns has no bound of its own, so under money governance it now reserves
;; all its Run's wallet holds and settles what the CLI reports (D5); a Run
;; governed by dispatch admissions alone still cannot make it.
(deftest a-cli-call-without-a-bound-reserves-the-whole-wallet-and-other-direct-chat-providers-stay-refused
  (with-run {resource/microdollars 1000000M} list-price
    (fn [room run-id]
      (with-cli (result-line {:input_tokens 1000 :output_tokens 100})
        (fn [cap]
          (let [haiku (registry/get-model! (:list-price-of (registry/get-model! "claude-code-haiku")))
                cost (:microdollars (pricing/priced-usage (:id haiku) {:input-tokens 1000 :output-tokens 100}))
                agent-mode {:model "claude-code-haiku" :room-id "work"
                            :tools [{:name "t" :description "t" :parameters {:type "object"}}]}]
            ;; neither the implicit text mode nor the agent mode has a bound
            ;; of its own (the agent mode is not started here: it would start
            ;; this process's MCP listener; `dvergr.catalog.room-run-test`
            ;; runs a CLI agent cell end to end)
            (doseq [opts [{:model "claude-code-haiku"} agent-mode]]
              (is (true? (:whole-grant? (p/dispatch-extent (claude-code/create {}) [{:role "user" :content "hello"}] opts)))))
            (let [response (chat/chat [{:role "user" :content "hello"}] {:model "claude-code-haiku"})]
              (is (true? (:usage-settled response)))
              (is (= (- 1000000M cost) (left room run-id))
                  "what the CLI reported is paid at list price, the rest of the wallet returned"))
            (is (some? (cap)) "the CLI ran"))))))
  (testing "a failed call of that kind forfeits what it reserved: the whole wallet"
    (with-run {resource/microdollars 5000M} list-price
      (fn [room run-id]
        (with-cli nil
          (fn [_]
            (is (thrown? Exception (chat/chat [{:role "user" :content "hello"}] {:model "claude-code-haiku"})))
            (is (= 0M (left room run-id)))
            (is (= ::dispatch/insufficient-funds
                   (:type (ex-data (try (chat/chat [{:role "user" :content "hello"}] {:model "claude-code-haiku"}) nil
                                        (catch clojure.lang.ExceptionInfo e e)))))
                "an empty wallet refuses the next one before the CLI starts"))))))
  (testing "a Run governed by dispatch admissions alone cannot make it"
    (with-run {resource/model-dispatches 2M} nil
      (fn [_ _]
        (with-cli (result-line {:input_tokens 1 :output_tokens 1})
          (fn [cap]
            (is (= ::dispatch/unbounded-dispatch
                   (:type (ex-data (try (chat/chat [{:role "user" :content "hello"}] {:model "claude-code-haiku"}) nil
                                        (catch clojure.lang.ExceptionInfo e e))))))
            (is (nil? (cap)) "the CLI never started"))))))
  (with-run {resource/microdollars 1000000M} list-price
    (fn [room run-id]
      (let [direct (reify p/LLMProvider (provider-id [_] :other)
                     p/DirectChat (direct-chat [_ _ _] (throw (AssertionError. "never called"))))]
        (with-redefs [providers/ensure-initialized! (constantly nil) providers/get-provider! (constantly direct)]
          (is (= ::chat/unsupported-dispatch-accounting
                 (:type (ex-data (try (chat/chat [{:role "user" :content "hello"}] {:model "claude-code-haiku"}) nil
                                      (catch clojure.lang.ExceptionInfo e e)))))))))))

(deftest an-ungoverned-claude-code-text-call-is-unchanged
  (with-cli (result-line {:input_tokens 3 :output_tokens 2})
    (fn [cap]
      (let [response (chat/chat [{:role "user" :content "hello"}] cli-call)]
        (is (= "governed ok" (:content response)))
        (is (= "" (cap)) "no output limit is set outside governance")
        (is (not (contains? response :usage-settled)))))))
