(ns dvergr.model.money-governed-test
  "A Run allocated microdollars with `{:money-governed? true}` is governed by
   money alone: every dispatch reserves a bound of its cost before egress and
   settles it, with no `model-dispatches` unit. `:list-price?` charges a
   subscription model at its list price, and a Claude Code call in explicit
   text mode is one such dispatch (doc/worlds-and-forks.md, Worlds,
   savepoints and budgets)."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [datahike.api :as dh]
            [dvergr.agent.run :as run]
            [dvergr.chat.schema :as schema]
            [dvergr.discourse :as d]
            [dvergr.media.vision :as vision]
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
            [dvergr.resource.statement :as statement]
            [dvergr.room.store :as store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.test-support :as ts]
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
           (ts/mint! room {:id (random-uuid) :resources resources})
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
          (is (= 10000M (left room run-id)))
          (testing "the Run's statement lists the call it refused, with the bound the wallet did not cover"
            (let [s (statement/statement room run-id)
                  [r] (:refused s)]
              (is (= [] (:calls s)))
              (is (= 1 (get-in s [:totals :refused])))
              (is (= {:model "claude-code-haiku" :charged-model "claude-haiku-5-5" :basis :list}
                     (select-keys r [:model :charged-model :basis])))
              (is (> (:bound r) 10000M)))))))))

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
;; any model scope (`::claude-code/unbounded-cli-call`). Then (D5) both
;; reserved all their Run's wallet holds. Review 2 (findings 1 and 2): only
;; the Run's own agent call has no bound of its own. Every other call under a
;; model scope, also one whose caller named no mode (a judge, a tool's model
;; call, a compaction), is one bounded text call; and the agent call's
;; reservation is the ceiling the CLI is given, beyond which the Run's budget
;; is spent.
(def ^:private agent-call
  "The options of a Run's own CLI agent call into its work room."
  {:model "claude-code-haiku" :room-id "work"
   :tools [{:name "t" :description "t" :parameters {:type "object"}}]})

(defn- with-agent-cli
  "`f` with the CLI a script that records its arguments and then answers
   `line`, and with the agent mode's MCP side left out (it would start this
   process's MCP listener; `dvergr.catalog.room-run-test` runs a CLI agent
   cell end to end): the call is accounted as an agent call and runs the
   script. `(f args)`: `args` reads the arguments the CLI started with."
  [line f]
  (let [dir (doto (.getAbsoluteFile (java.io.File/createTempFile "governed-agent-cli" "")) (.delete) (.mkdirs))
        script (doto (java.io.File. dir "claude") (.createNewFile) (.setExecutable true))
        before (claude-code/settings-snapshot)]
    (try
      (spit script (str "#!/bin/sh\ncat >/dev/null\n"
                        "printf '%s\\n' \"$@\" > '" dir "/args'\n"
                        (when line (str "printf '%s\\n' '" line "'\n"))))
      (claude-code/configure! {:cli (.getAbsolutePath script) :env nil})
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    providers/get-provider! (constantly (claude-code/create {}))
                    claude-code/agent-invocation (constantly nil)]
        (f #(let [file (java.io.File. dir "args")]
              (when (.exists file) (str/split-lines (slurp file))))))
      (finally
        (claude-code/restore-settings! before)
        (run! #(.delete ^java.io.File %) (reverse (file-seq dir)))))))

(defn- refusal-of [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e e)))

(deftest only-a-run-s-own-cli-agent-call-reserves-its-whole-wallet
  (let [extent #(p/dispatch-extent (claude-code/create {}) [{:role "user" :content "hello"}] %)]
    (testing "the agent call into the work room has no bound of its own"
      (is (true? (:whole-grant? (extent agent-call)))))
    (testing "a call that names no mode is one bounded text call: a judge, a tool's model call, a compaction"
      (doseq [opts [{:model "claude-code-haiku"}
                    {:model "claude-code-haiku" :max-tokens 200}
                    ;; tools without a work room, a work room without tools
                    (dissoc agent-call :room-id)
                    (dissoc agent-call :tools)]]
        (let [e (extent opts)]
          (is (nil? (:whole-grant? e)) (pr-str opts))
          (is (pos-int? (:max-output e)))
          (is (= :text (get-in e [:opts :execution-mode])) "and runs in the explicit text mode"))))
    (testing "the explicit text mode stays a text call, also with a work room and tools"
      (is (nil? (:whole-grant? (extent (assoc agent-call :execution-mode :text)))))))
  (testing "such a call reserves its own bound, not the wallet: a judge beside it still finds money"
    (with-run {resource/microdollars 1000000M} list-price
      (fn [room run-id]
        (with-cli (result-line {:input_tokens 1000 :output_tokens 100})
          (fn [cap]
            (let [seen (atom nil)
                  cost (:microdollars (pricing/priced-usage "claude-haiku-5-5" {:input-tokens 1000 :output-tokens 100}))
                  bound (binding [resource/*model-scope* list-price]
                          (dispatch/dispatch-bound (registry/get-model! "claude-haiku-5-5") {} 1000 200))
                  response (binding [p/*before-dispatch* #(reset! seen (left room run-id))]
                             (chat/chat [{:role "user" :content "hello"}] {:model "claude-code-haiku" :max-tokens 200}))]
              (is (true? (:usage-settled response)))
              (is (= "200" (cap)) "the CLI ran with the output limit the call asked for")
              (is (< 900000M @seen 1000000M) "a bound of a 200-token answer left the wallet, not the wallet")
              (is (<= (- 1000000M @seen) (* 2 bound)))
              (is (= (- 1000000M cost) (left room run-id)))))))))
  (testing "a failed call of that kind forfeits its own bound, not the wallet"
    (with-run {resource/microdollars 1000000M} list-price
      (fn [room run-id]
        (with-cli nil
          (fn [_]
            (is (thrown? Exception (chat/chat [{:role "user" :content "hello"}] {:model "claude-code-haiku" :max-tokens 200})))
            (is (< 900000M (left room run-id) 1000000M)))))))
  (testing "a Run governed by dispatch admissions alone cannot make an agent call"
    (with-run {resource/model-dispatches 2M} nil
      (fn [_ _]
        (with-agent-cli (result-line {:input_tokens 1 :output_tokens 1})
          (fn [args]
            (is (= ::dispatch/unbounded-dispatch (:type (ex-data (refusal-of #(chat/chat [{:role "user" :content "hello"}] agent-call))))))
            (is (nil? (args)) "the CLI never started"))))))
  (with-run {resource/microdollars 1000000M} list-price
    (fn [room run-id]
      (let [direct (reify p/LLMProvider (provider-id [_] :other)
                     p/DirectChat (direct-chat [_ _ _] (throw (AssertionError. "never called"))))]
        (with-redefs [providers/ensure-initialized! (constantly nil) providers/get-provider! (constantly direct)]
          (is (= ::chat/unsupported-dispatch-accounting
                 (:type (ex-data (try (chat/chat [{:role "user" :content "hello"}] {:model "claude-code-haiku"}) nil
                                      (catch clojure.lang.ExceptionInfo e e)))))))))))

;; Review 2, finding 1: a CLI agent call reserves its Run's whole wallet, the
;; CLI is given that reservation as the ceiling it enforces, and a cost at or
;; beyond it ends the Run's budget: settled, visible on the statement, and
;; thrown as a dispatch the wallet did not cover.
(deftest a-cli-agent-call-cannot-spend-past-its-grant-unseen
  (let [price #(bigdec (:microdollars (pricing/priced-usage "claude-haiku-5-5" %)))
        [call] [(fn [] (chat/chat [{:role "user" :content "hello"}] agent-call))]]
    (testing "a call within the grant: the whole wallet is reserved, the CLI gets it as its ceiling, the rest returns"
      (with-run {resource/microdollars 1000000M} list-price
        (fn [room run-id]
          (with-agent-cli (result-line {:input_tokens 1000 :output_tokens 100})
            (fn [args]
              (let [seen (atom nil)
                    response (binding [p/*before-dispatch* #(reset! seen (left room run-id))] (call))
                    argv (args)]
                (is (= 0M @seen) "all the wallet held was reserved before the CLI started")
                (is (= "1.000000" (second (drop-while #(not= "--max-budget-usd" %) argv)))
                    "the reservation is the CLI's own ceiling")
                (is (true? (:usage-settled response)))
                (is (= (- 1000000M (price {:input-tokens 1000 :output-tokens 100})) (left room run-id)))))))))
    (testing "a governed subscription refuses an explicit API billing override before launching"
      (with-run {resource/microdollars 1000000M} list-price
        (fn [room run-id]
          (with-agent-cli (result-line {:input_tokens 1 :output_tokens 1})
            (fn [args]
              (claude-code/configure! {:env {"ANTHROPIC_API_KEY" "fixture"}})
              (is (thrown? Exception (call)))
              (is (nil? (args)))
              (is (= 1000000M (left room run-id))))))))
    ;; The usage of an `error_max_budget_usd` result leaves out the response
    ;; that crossed the ceiling (Claude Code's cost tracking), so it is short
    ;; of what the call cost: the call costs its whole reservation, and what
    ;; the CLI itself counted (`total_cost_usd`) beyond it stays unpaid.
    (testing "the CLI stops on its ceiling: the call costs its whole reservation and the Run's budget is spent"
      (doseq [[cli-cost unpaid] [[nil 0M] [1.0 0M] [1.25 250000M]]]
        (with-run {resource/microdollars 1000000M} list-price
          (fn [room run-id]
            (with-agent-cli (json/write-value-as-string
                             (cond-> {:type "result" :subtype "error_max_budget_usd" :is_error true :session_id "s"
                                      :usage {:input_tokens 400000 :output_tokens 2000}
                                      :modelUsage {"claude-haiku-5-5" {}}}
                               cli-cost (assoc :total_cost_usd cli-cost)))
              (fn [_]
                (let [usage-cost (price {:input-tokens 400000 :output-tokens 2000})
                      e (refusal-of call)
                      s (statement/statement room run-id)
                      [c] (:calls s)]
                  (is (< 0M usage-cost 1000000M) "the usage it reports is short of the ceiling")
                  (is (dispatch/insufficient-funds? e) "a budget stop, as a dispatch the wallet does not cover")
                  (is (true? (:budget-stopped? (ex-data e))))
                  (is (= (+ 1000000M unpaid) (bigdec (:cost (ex-data e)))))
                  (is (= [:settle 1000000M] ((juxt :outcome :settled) c)) "the whole reservation is consumed")
                  (is (= {:input 400000 :output 2000} (select-keys (:tokens c) [:input :output]))
                      "with the tokens it did report")
                  (is (= 0M (get-in s [:totals :forfeited])) "nothing is forfeited")
                  (is (= unpaid (get-in s [:totals :unpaid])) (str "the CLI's own count beyond the grant: " cli-cost))
                  (is (= 0M (left room run-id))))))))))
    (testing "a cost beyond the reservation: the grant is consumed, the rest is on the statement as unpaid, and the Run's budget is spent"
      (with-run {resource/microdollars 5000M} list-price
        (fn [room run-id]
          (with-agent-cli (result-line {:input_tokens 400000 :output_tokens 2000})
            (fn [args]
              (let [cost (price {:input-tokens 400000 :output-tokens 2000})
                    e (refusal-of call)
                    s (statement/statement room run-id)
                    [c] (:calls s)]
                (is (> cost 5000M))
                (is (= "0.005000" (second (drop-while #(not= "--max-budget-usd" %) (args)))))
                (is (dispatch/insufficient-funds? e))
                (is (= {:bound 5000M :cost (:microdollars (pricing/priced-usage "claude-haiku-5-5" {:input-tokens 400000 :output-tokens 2000}))}
                       (select-keys (ex-data e) [:bound :cost])))
                (is (= 0M (left room run-id)) "the wallet paid what it held")
                (is (= 5000M (:settled c)))
                (is (= (- cost 5000M) (:excess c) (:unpaid c)) "the cost beyond the grant, which no wallet paid")
                (is (= (- cost 5000M) (get-in s [:totals :unpaid])))
                (is (= 5000M (get-in s [:totals :charged])) "the ledger never charged more than the grant")
                (testing "the next call is refused before the CLI starts, and the statement lists it"
                  (is (dispatch/insufficient-funds? (refusal-of call)))
                  (let [after (statement/statement room run-id)]
                    (is (= 1 (count (:calls after))) "it reserved nothing")
                    (is (= 1 (get-in after [:totals :refused])))
                    (is (= ["claude-code-haiku"] (map :model (:refused after))))))))))))
    (testing "a failed agent call forfeits what it reserved: the whole wallet"
      (with-run {resource/microdollars 5000M} list-price
        (fn [room run-id]
          (with-agent-cli nil
            (fn [_]
              (is (thrown? Exception (call)))
              (is (= 0M (left room run-id)))
              (is (= ::dispatch/insufficient-funds (:type (ex-data (refusal-of call))))
                  "an empty wallet refuses the next one before the CLI starts"))))))))

;; Review 3, findings 7, 8 and 16: what a CLI result says about usage decides
;; what its call costs. A result prices its call only when its usage counts
;; both the tokens that went in and those that came out. Any other result
;; (no usage, one count alone, nothing but fields this does not know) prices
;; nothing: the call's reservation stands for its cost. A budget stop keeps
;; what is known of it whatever the usage says: the whole reservation is
;; consumed and what the CLI itself counted beyond it stays on the statement
;; as unpaid.
(deftest a-cli-result-without-complete-usage-prices-nothing
  (let [agent (fn [] (chat/chat [{:role "user" :content "hello"}] agent-call))
        line (fn [m] (json/write-value-as-string
                      (merge {:type "result" :result "ok" :session_id "s" :modelUsage {"claude-haiku-5-5" {}}} m)))
        stop (fn [m] (line (merge {:subtype "error_max_budget_usd" :is_error true :total_cost_usd 1.25} m)))
        ;; no usage at all; one count alone; nothing this knows
        incomplete [["absent" {}]
                    ["null input" {:usage {:input_tokens nil :output_tokens 0}}]
                    ["negative output" {:usage {:input_tokens 1 :output_tokens -1}}]
                    ["fractional cache" {:usage {:input_tokens 1 :output_tokens 2 :cache_read_input_tokens 0.5}}]
                    ["output tokens alone" {:usage {:output_tokens 2000}}]
                    ["input tokens alone" {:usage {:input_tokens 400000}}]
                    ["unfamiliar fields alone" {:usage {:server_tool_use {:web_search_requests 3}}}]]]
    (testing "the CLI's usage is read by the fields this knows"
      (let [parse #'claude-code/parse-result-usage]
        (is (nil? (parse {})))
        (is (= {:input-tokens 0 :raw-input-tokens 0 :output-tokens 0}
               (parse {:usage {:input_tokens 0 :output_tokens 0}})))
        (is (nil? (parse {:usage {:server_tool_use {:web_search_requests 3}}})) "nothing known: no usage")
        (is (= {:output-tokens 2000} (parse {:usage {:output_tokens 2000}})) "one count alone stays one count")
        (is (= {:input-tokens 10 :raw-input-tokens 10 :output-tokens 2}
               (parse {:usage {:input_tokens 10 :output_tokens 2 :service_tier "standard"}})))))
    (testing "a budget stop keeps the known excess, whatever usage it reports"
      (doseq [[what usage] incomplete]
        (testing what
          (with-run {resource/microdollars 1000000M} list-price
            (fn [room run-id]
              (with-agent-cli (stop usage)
                (fn [_]
                  (let [uncertain (atom 0)
                        e (refusal-of #(chat/tracked-chat [{:role "user" :content "hello"}] agent-call
                                                          (fn [] (swap! uncertain inc))))
                        s (statement/statement room run-id)
                        [c] (:calls s)]
                    (is (dispatch/insufficient-funds? e) "a budget stop of the Run")
                    (is (true? (:budget-stopped? (ex-data e))))
                    (is (= 1250000M (bigdec (:cost (ex-data e)))) "the CLI's own count")
                    (is (= [:settle 1000000M] ((juxt :outcome :settled) c)) "charged: the whole reservation")
                    (is (= 0M (:released c)) "released: nothing")
                    (is (= 0M (get-in s [:totals :forfeited])) "forfeited: nothing, its cost is known")
                    (is (= 250000M (get-in s [:totals :unpaid])) "unpaid: the known excess")
                    (is (= 1000000M (get-in s [:totals :charged])))
                    (is (= 0M (left room run-id)))
                    (is (= 1 @uncertain) "the tokens behind it are not known, and the caller is told")))))))))
    (testing "a result that is no budget stop prices nothing: its reservation stands for its cost"
      (doseq [[what usage] incomplete]
        (testing (str what ": a bounded text call forfeits its bound")
          (with-run {resource/microdollars 1000000M} list-price
            (fn [room run-id]
              (with-cli (line usage)
                (fn [_]
                  (let [response (chat/chat [{:role "user" :content "hello"}] cli-call)
                        s (statement/statement room run-id)
                        [c] (:calls s)]
                    (is (= {:input-tokens 0 :output-tokens 0} (:usage response)) "no usage is left to charge")
                    (is (not (:usage-settled response)))
                    (is (= :forfeit (:outcome c)))
                    (is (pos? (:reserved c)))
                    (is (= [0M 0M (:reserved c)] ((juxt :settled :released :forfeited) c)))
                    (is (= 0M (get-in s [:totals :unpaid])))
                    (is (= (- 1000000M (:reserved c)) (left room run-id)))))))))
        (testing (str what ": an agent call forfeits the grant it reserved")
          (with-run {resource/microdollars 1000000M} list-price
            (fn [room run-id]
              (with-agent-cli (line usage)
                (fn [_]
                  (let [response (agent)
                        s (statement/statement room run-id)
                        [c] (:calls s)]
                    (is (= {:input-tokens 0 :output-tokens 0} (:usage response)))
                    (is (= [:forfeit 0M 0M 1000000M] ((juxt :outcome :settled :released :forfeited) c)))
                    (is (= 1000000M (get-in s [:totals :charged])))
                    (is (= 0M (get-in s [:totals :unpaid])))
                    (is (= 0M (left room run-id)))))))))))
    (testing "complete usage prices the call: charged its cost, the rest released"
      (with-run {resource/microdollars 1000000M} list-price
        (fn [room run-id]
          (with-agent-cli (line {:usage {:input_tokens 1000 :output_tokens 100}})
            (fn [_]
              (let [cost (bigdec (:microdollars (pricing/priced-usage "claude-haiku-5-5" {:input-tokens 1000 :output-tokens 100})))
                    response (agent)
                    [c] (:calls (statement/statement room run-id))]
                (is (true? (:usage-settled response)))
                (is (= [:settle cost (- 1000000M cost) 0M] ((juxt :outcome :settled :released :forfeited) c)))))))))))

;; A call is charged what the CLI reports for all its requests: cache writes kept
;; an hour at their own rate, requests a classifier stopped, other models; and a
;; failed call no more than that.
(def ^:private two-models-usage
  {:claude-haiku-5-5 {:inputTokens 1000 :outputTokens 200 :cacheReadInputTokens 5000 :cacheCreationInputTokens 3000
                      :cacheCreationEphemeral5mInputTokens 1000 :cacheCreationEphemeral1hInputTokens 2000 :costUSD 0.000775}
   :claude-sonnet-5 {:inputTokens 100 :outputTokens 10 :costUSD 0.0003}})

(deftest a-governed-claude-code-call-is-charged-what-the-cli-reports
  (with-run {resource/microdollars 1000000M} list-price
    (fn [room run-id]
      (with-cli (json/write-value-as-string {:type "result" :result "ok" :total_cost_usd 0.001075
                                             :usage {:input_tokens 1 :output_tokens 1} :modelUsage two-models-usage})
        (fn [_]
          (let [response (chat/chat [{:role "user" :content "hello"}] cli-call)
                s (statement/statement room run-id)]
            (is (= 1075 (:microdollars (:priced response))))
            (is (= (- 1000000M 1075M) (left room run-id)))
            (is (= 1075M (get-in s [:totals :charged]) (get-in s [:totals :charged-list])))))))))

(deftest a-governed-claude-code-call-that-failed-is-charged-what-it-used
  (doseq [[what result charged] [["requests a classifier stopped" {:subtype "success" :total_cost_usd 0.001075 :modelUsage two-models-usage} 1075M]
                                 ["a request the API refused" {:subtype "success" :api_error_status 400
                                                               :usage {:input_tokens 0 :output_tokens 0} :modelUsage {}} 0M]
                                 ["a connection that broke" {:subtype "success" :api_error "connection_failed" :total_cost_usd 0
                                                             :usage {:input_tokens 0 :output_tokens 0} :modelUsage {}} :bound]
                                 ["a crash that reports zeros" {:subtype "error_during_execution" :total_cost_usd 0
                                                                :usage {:input_tokens 0 :output_tokens 0}} :bound]
                                 ["a failure without a usage" {:subtype "success"} :bound]]]
    (testing what
      (with-run {resource/microdollars 1000000M} list-price
        (fn [room run-id]
          (with-cli (json/write-value-as-string (merge {:type "result" :is_error true :result "API Error"} result))
            (fn [_]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"claude CLI error"
                                    (chat/chat [{:role "user" :content "hello"}] cli-call)))
              (let [[c] (:calls (statement/statement room run-id))
                    charged (if (= :bound charged) (:reserved c) charged)]
                (is (pos? (:reserved c)))
                (is (= 0M (:outstanding c)))
                (is (= (- 1000000M charged) (left room run-id)))))))))))

(deftest a-cancelled-governed-claude-code-call-forfeits-its-bound-and-ends-its-process
  (with-run {resource/microdollars 1000000M} list-price
    (fn [room run-id]
      (with-cli nil
        (fn [_]
          (let [started (promise)
                start-process @#'claude-code/start-process]
            (with-redefs-fn {#'claude-code/build-command (constantly ["sh" "-c" "cat >/dev/null; exec sleep 30"])
                             #'claude-code/start-process (fn [cmd] (let [process (start-process cmd)]
                                                                     (deliver started process)
                                                                     process))}
              (fn []
                (is (thrown? java.util.concurrent.CancellationException
                             (chat/chat [{:role "user" :content "hello"}]
                                        (assoc cli-call :cancel? #(realized? started)))))))
            (is (realized? started))
            (is (false? (.isAlive ^Process @started)))
            (let [[c] (:calls (statement/statement room run-id))]
              (is (= 0M (:outstanding c)))
              (is (= (- 1000000M (:reserved c)) (left room run-id)))
              (is (pos? (:reserved c))))))))))

(deftest an-ungoverned-claude-code-text-call-is-unchanged
  (with-cli (result-line {:input_tokens 3 :output_tokens 2})
    (fn [cap]
      (let [response (chat/chat [{:role "user" :content "hello"}] cli-call)]
        (is (= "governed ok" (:content response)))
        (is (= "" (cap)) "no output limit is set outside governance")
        (is (not (contains? response :usage-settled)))))))

(deftest the-vision-quote-matches-the-reservation-without-spending
  (let [provider (codex/create {:credentials (gateway/static-credentials :fixture {} #{"https://chatgpt.com"})})
        raw (byte-array 479039)
        opts {:model "codex-astra-6.3@high" :prompt "Count the straps" :detail "original"}]
    (with-redefs [providers/ensure-initialized! (constantly nil)
                  providers/providers (atom {:codex-subscription provider})]
      (doseq [funds [500000M 1000M]]
        (with-run {resource/microdollars funds} list-price
          (fn [room run-id]
            (let [seen (atom [])]
              (binding [gateway/*request-fn* (fn [_]
                                               (swap! seen conj (- funds (left room run-id)))
                                               {:status 400})]
                (let [{:keys [model reservation-microdollars wallet-microdollars fits-wallet?
                              max-output-tokens output-limit-source]}
                      (vision/estimate raw "image/png" opts)]
                  (is (empty? @seen))
                  (is (= [1024 :request] [max-output-tokens output-limit-source]))
                  (is (= {:max-output-tokens 128000 :output-limit-source :model}
                         (select-keys (chat/estimate [{:role "user" :content "Hi"}] (select-keys opts [:model]))
                                      [:max-output-tokens :output-limit-source])))
                  (is (= "codex-subscription-astra-6.3@high" model))
                  (is (= funds wallet-microdollars (left room run-id)))
                  (is (< 440000M reservation-microdollars 500000M))
                  (is (= (> funds reservation-microdollars) fits-wallet?))
                  (is (thrown? clojure.lang.ExceptionInfo (vision/describe raw "image/png" opts)))
                  (is (= (if fits-wallet? [reservation-microdollars] []) @seen))
                  (is (= funds (left room run-id))))))))))))

(deftest native-cutoff-settles-final-usage-without-running-partial-tools
  (let [provider (codex/create {:credentials (gateway/static-credentials :fixture {} #{"https://chatgpt.com"})})
        messages [{:role "user" :content "Count"}]
        opts {:model "codex-astra-6.3@high" :max-tokens 32}
        funds 100000M
        usage {:input_tokens 100 :output_tokens 32
               :input_tokens_details {:cached_tokens 25 :cache_write_tokens 10}
               :output_tokens_details {:reasoning_tokens 20}}]
    (with-redefs [providers/ensure-initialized! (constantly nil)
                  providers/providers (atom {:codex-subscription provider})]
      (doseq [report [usage (dissoc usage :output_tokens) nil]]
        (with-run {resource/microdollars funds} list-price
          (fn [room run-id]
            (let [held (:reservation-microdollars (chat/estimate messages opts))
                  sse (apply str (map #(str "data: " (json/write-value-as-string %) "\n\n")
                                      [{:type "response.output_item.done"
                                        :item {:type "function_call" :name "write" :arguments "{"}}
                                       {:type "response.incomplete"
                                        :response {:model "gpt-6.3-astra" :usage report
                                                   :incomplete_details {:reason "max_output_tokens"}}}]))]
              (is (< 40960M held funds))
              (binding [gateway/*request-fn*
                        (fn [request]
                          (is (= 32 (get (json/read-value (:body request)) "max_output_tokens")))
                          (is (= held (- funds (left room run-id))))
                          {:status 200 :body (ByteArrayInputStream. (.getBytes sse "UTF-8"))})]
                (let [r (chat/chat messages opts)]
                  (is (= :max-tokens (:stop-reason r)))
                  (is (nil? (:tool-calls r)))
                  (if (= usage report)
                    (do
                      (is (true? (:usage-settled r)))
                      (is (= 20 (get-in r [:usage :reasoning-output-tokens])))
                      ;; 65 fresh, 25 cached, 10 written, 32 output including reasoning.
                      (is (= 1910M (- funds (left room run-id)))))
                    (do
                      (is (contains? r :usage-forfeited))
                      (is (= held (- funds (left room run-id)))))))))))))))
