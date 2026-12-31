(ns dvergr.model.chat
  "Unified chat interface for LLM interactions.

   This is the main entry point for sending chat requests to any provider.
   Uses the provider abstraction to handle provider-specific details."
  (:require [dvergr.runtime.host-scope :as host-scope]
            [dvergr.model.provider :as p]
            [dvergr.model.gateway :as gateway]
            [dvergr.model.providers :as providers]
            [dvergr.model.registry :as registry]
            [dvergr.model.subscription :as subscription]
            [dvergr.resource :as resource]
            [dvergr.resource.dispatch :as dispatch]
            [dvergr.http :as http]
            [jsonista.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [replikativ.logging :as log]
            [dvergr.model.pricing :as pricing])
  (:import [java.io BufferedReader]
           [java.net SocketTimeoutException]
           [java.io IOException]))

;; ============================================================================
;; HTTP Client
;; ============================================================================

(def ^:dynamic *http-client* nil)

(defn- get-http-client []
  (or *http-client*
      (http/client {:connect-timeout 30000
                    :follow-redirects (if resource/*model-scope* :never :normal)})))

;; ============================================================================
;; Retry Configuration
;; ============================================================================

(def ^:private retry-config
  {:max-retries 3
   :base-delay-ms 1000
   :max-delay-ms 30000
   :retryable-statuses #{429 500 502 503 504}})

(defn- retryable-error?
  "Check if an error is retryable."
  [error]
  (or (instance? SocketTimeoutException error)
      (instance? IOException error)
      (and (instance? clojure.lang.ExceptionInfo error)
           (let [data (ex-data error)]
             (contains? (:retryable-statuses retry-config)
                        (:status data))))))

(defn- parse-retry-after
  "Parse a Retry-After header: seconds; anything else (an HTTP date) → 5000 ms."
  [value]
  (when value
    (try
      (* 1000 (Integer/parseInt value))
      (catch NumberFormatException _
        5000))))

(defn- calculate-backoff
  "Calculate exponential backoff delay with jitter. A `response`'s Retry-After
   would take precedence, but both callers pass nil, so it is never honoured."
  [attempt response]
  (let [retry-after (some-> response :headers (get "retry-after") parse-retry-after)
        base-delay (* (:base-delay-ms retry-config) (Math/pow 2 attempt))
        jitter (rand-int 1000)
        delay (+ base-delay jitter)]
    (min (or retry-after delay)
         (:max-delay-ms retry-config))))

;; ============================================================================
;; Error Handling
;; ============================================================================

(defn- parse-error-body
  "Parse error response body for detailed message."
  [body]
  (try
    (let [parsed (json/read-value (slurp body) json/keyword-keys-object-mapper)]
      (or (get-in parsed [:error :message])
          (:message parsed)
          (str parsed)))
    (catch Exception _
      "Unknown error")))

(defn- wrap-api-error
  "Wrap HTTP error response in ExceptionInfo."
  [response]
  (let [status (:status response)
        message (parse-error-body (:body response))]
    (ex-info (str "API error " status ": " message)
             {:status status
              :message message
              :headers (:headers response)})))

;; ============================================================================
;; SSE Parsing
;; ============================================================================

(defn- parse-sse-line
  "Parse a single SSE line. Returns nil for empty/comment lines."
  [line]
  (cond
    (str/blank? line) nil
    (str/starts-with? line ":") nil  ; comment
    (str/starts-with? line "data: ")
    (let [data (subs line 6)]
      (when (not= data "[DONE]")
        (try
          (json/read-value data json/keyword-keys-object-mapper)
          (catch Exception e
            {:parse-error (.getMessage e) :raw data}))))
    :else nil))

(defn- sse-seq
  "Returns a lazy seq of parsed SSE events from a BufferedReader."
  [^BufferedReader reader]
  (lazy-seq
   (when-let [line (.readLine reader)]
     (if-let [event (parse-sse-line line)]
       (cons event (sse-seq reader))
       (sse-seq reader)))))

;; ============================================================================
;; HTTP Request
;; ============================================================================

(def ^:dynamic *request-open-timeout-ms*
  "Maximum wait for HTTP response headers, before stream-idle supervision can
   begin. A TCP connect timeout alone does not bound a provider that accepts
   the request but never opens its response. Streaming bodies keep their own
   idle deadline after headers arrive. Ten minutes accommodates reasoning-only
   work before visible output; this is a per-dispatch bound, not a turn limit."
  600000)

(defn- make-request
  "Make HTTP request with error handling. Returns response or throws. The
   usage a subscription provider reports in the headers is recorded, also
   on a refusal."
  [provider-id url headers body credentials opts]
  (let [response (gateway/request! {:method :post
                                    :url url
                                    :headers headers
                                    :credentials credentials
                                    :body (json/write-value-as-string body)
                                    :as :stream
                                    :timeout *request-open-timeout-ms*
                                    :client (get-http-client)
                                    :throw false})]
    (try (subscription/observe-headers! provider-id (:headers response))
         (catch Exception _ nil))
    (if (>= (:status response) 400)
      (let [error (wrap-api-error response)
            config-key (or (:model-config-key opts) :model)]
        (if (and (= 404 (:status response))
                 (str/includes? (str/lower-case (:message (ex-data error))) "model not found"))
          (throw (ex-info (str "Model " (:model opts) " from " config-key
                               " is unavailable: " (.getMessage error))
                          (assoc (ex-data error) :type ::model-not-found
                                 :model (:model opts) :config-key config-key)
                          error))
          (throw error)))
      response)))

;; ============================================================================
;; Core Chat Implementation
;; ============================================================================

(def ^:dynamic *stream-idle-ms*
  "How long a response stream may send nothing before it counts as stalled
   (its stall bound, spec-v2 K5). Inside `dvergr.runtime.host/stall-bounded` work (a provider
   call's task) a stalled stream cancels the call, which closes the stream.
   A provider that holds a stream open without data otherwise blocks its
   caller until something above gives up."
  180000)

(defn- watched-stream
  "`in` whose reads are progress of the stall bound (`host-scope/progress!`)."
  ^java.io.InputStream [^java.io.InputStream in]
  (proxy [java.io.FilterInputStream] [in]
    (read
      ([] (let [b (.read in)] (host-scope/progress!) b))
      ([bs] (let [n (.read in ^bytes bs)] (host-scope/progress!) n))
      ([bs off len] (let [n (.read in ^bytes bs (int off) (int len))]
                      (host-scope/progress!) n)))))

(defn- http-extent [provider model-def body]
  ;; Under a list-price scope a subscription uses the API model's prices
  ;; but the serving provider's actual output limit and cache policy.
  (let [requested (some body [:max_tokens :max_completion_tokens :max_output_tokens])
        limit (dispatch/output-limit model-def requested)]
    {:bound (dispatch/dispatch-bound
             (dispatch/charged-model-def model-def) body
             (alength (.getBytes ^String (json/write-value-as-string body) "UTF-8"))
             limit {:provider (p/provider-id provider)})
     :max-output-tokens limit
     :output-limit-source (cond requested :request limit :model)}))

(defn- stream-chat-impl
  "Internal implementation of streaming chat with a provider."
  [provider model-def messages opts]
  (let [;; Build request using provider
        {:keys [url headers body credentials]} (p/build-request provider messages opts)

        ;; Make HTTP request; a funded dispatch reserves a bound of its cost
        ;; (`dispatch/reserve-dispatch!`)
        response (binding [dispatch/*dispatch-facts* (when resource/*model-scope*
                                                       (dispatch/dispatch-facts model-def))
                           dispatch/*dispatch-bound*
                           (when resource/*model-scope*
                             (:bound (http-extent provider model-def body)))]
                   (make-request (p/provider-id provider) url headers body credentials opts))
        ^java.io.InputStream raw (:body response)
        ;; a cancelled call (its task cancelled, K1, or stalled, K5) closes the
        ;; response body: a read blocked on it fails at once (K4). Not the
        ;; reader: a blocked readLine holds its lock.
        _ (host-scope/on-cancel! #(try (.close raw) (catch Exception _ nil)))
        _ (host-scope/watch-stream! {:stall-ms *stream-idle-ms*})
        reader (BufferedReader. (io/reader (watched-stream raw)))]
    {:events (sse-seq reader)
     :reader reader
     :close! (fn []
               (host-scope/unwatch-stream!)
               (.close reader))}))

(defn- determine-event-type
  "Determine event type for accumulator.
   Anthropic has explicit types, OpenAI uses structure."
  [provider event]
  (case (p/api-type provider)
    :anthropic-messages (:type event)
    :openai-chat "chunk"  ; OpenAI doesn't have explicit types
    :openai-responses (:type event)
    "chunk"))

(defn stream-chat
  "Stream a chat completion from a provider.

   Returns a map with:
   - :events  - Lazy seq of parsed SSE events
   - :close!  - Function to close the stream

   Includes automatic retry with exponential backoff for:
   - Rate limits (429)
   - Server errors (500, 502, 503, 504)
   - Network timeouts

   Args:
     provider  - Provider instance or keyword
     model-def - Model definition from registry
     messages  - Vector of message maps
     opts      - Options map"
  [provider model-def messages opts]
  (let [provider (if (keyword? provider)
                   (providers/get-provider! provider)
                   provider)]
    (loop [attempt 0
           last-error nil
           uncertain? false]
      (when (or (host-scope/cancelled?) (and (:cancel? opts) ((:cancel? opts))))
        (throw (java.util.concurrent.CancellationException. "Model call cancelled before dispatch")))
      (if (>= attempt (:max-retries retry-config))
        (throw (ex-info "Max retries exceeded"
                        {:provider (p/provider-id provider)
                         :attempts attempt
                         :last-error (when last-error (.getMessage last-error))}
                        last-error))
        (let [result (try
                       {:success (stream-chat-impl provider model-def messages opts)}
                       (catch Exception e
                         (if (and (not (host-scope/cancelled?)) (retryable-error? e))
                           {:error e}
                           (throw e))))]
          (if (:success result)
            (cond-> (:success result) uncertain? (assoc :usage-incomplete? true))
            (let [delay-ms (calculate-backoff attempt nil)]
              (when (> attempt 0)
                (log/warn :model/chat-retry "Retrying model chat after retryable error" {:attempt (inc attempt)
                                                                                         :max-retries (:max-retries retry-config)
                                                                                         :delay-ms delay-ms
                                                                                         :error (.getMessage (:error result))}))
              (Thread/sleep (long delay-ms))
              ;; A refused HTTP request has an explicit status. Without
              ;; a dispatch ledger, a transport failure has no such evidence.
              (recur (inc attempt) (:error result)
                     (or uncertain? (and (nil? resource/*model-scope*)
                                         (instance? IOException (:error result))))))))))))

(declare consume-stream)

(def ^:private ^:dynamic *refusal* nil)

(defn- settle-failed-call!
  "A governed model call failed with `e`: settle its dispatches (each one
   refused or never entered is released, the rest forfeited) and rethrow.
   Only a call whose every dispatch was released is a definite refusal
   (`tracked-chat`): one lost attempt defeats a later definite refusal."
  [e]
  (dispatch/settle-dispatches! nil)
  (when (and *refusal* resource/*model-scope*
             (every? #(= :release (get-in % [:settlement :kind]))
                     @dispatch/*dispatches*))
    (vreset! *refusal* true))
  (throw e))

(defn- complete-usage?
  "Does `usage` (a provider's reported usage under canonical keys) count
   both the tokens that went in and those that came out?"
  [usage]
  (and (map? usage) (number? (:input-tokens usage)) (number? (:output-tokens usage))))

(defn- settle-reported-failure!
  "A governed direct call failed with `e` after its provider reported what it
   used (`:usage` of its ex-data): settle that usage, as an answer's, and
   rethrow. Without a complete usage its reservation stands for its cost
   (`settle-failed-call!`)."
  [model-id e]
  (let [usage (:usage (ex-data e))
        {:keys [priced? microdollars]} (when (complete-usage? usage)
                                         (pricing/priced-usage (dispatch/charged-model model-id) usage))]
    (if-not priced?
      (settle-failed-call! e)
      (do (dispatch/dispatch-status! :answered)
          (binding [dispatch/*settled-usage* usage]
            (dispatch/settle-dispatches! microdollars))
          (throw e)))))

(defn- settle-answer!
  "Settle the dispatches of a governed model call that answered `response`
   under `model-id`, once each: the answer's consumes its usage's cost, the
   rest are kept unless the provider refused them
   (`dispatch/settle-dispatches!`). Only usage the provider reported as final
   (`:usage-final?`) settles: an answer without it, or an unpriced one,
   forfeits its reservation, which then stands for its cost, so no usage is
   left for the caller to charge. The answer's one price is carried on it
   (`:priced`, at `dispatch/charged-model`'s prices), so no consumer prices
   the same usage again, and a settled answer says it is paid
   (`:usage-settled`): its consumers record its usage without charging it.
   `at-least` (microdollars, optional) is a cost the call is known to have
   reached whatever usage it reports (a provider that stopped on its
   ceiling): the settlement consumes the greater of both, and that cost
   alone when no final usage prices the answer, which then says its usage
   is incomplete (`:usage-incomplete?`)."
  [model-id response & [at-least]]
  (let [reserved? (some :reserve-command @dispatch/*dispatches*)
        ;; a wallet pays the settled answer: its settlement debits it, also
        ;; beyond (or without) a reservation
        paid? (some #(get-in % [:payer :wallet]) @dispatch/*dispatches*)
        priced (when-let [usage (and (:usage-final? response) (:usage response))]
                 (pricing/priced-usage (dispatch/charged-model model-id) usage))
        response (cond-> response priced (assoc :priced priced))
        usage-cost (when (:priced? priced) (:microdollars priced))
        cost (cond
               (and usage-cost at-least) (max (bigdec usage-cost) (bigdec at-least))
               ;; the known minimum stands without the tokens behind it
               at-least (bigdec at-least)
               :else usage-cost)]
    (binding [dispatch/*settled-usage* (when usage-cost (:usage response))]
      (dispatch/settle-dispatches! cost))
    ;; A later answer settles only its own dispatch. A previous lost attempt
    ;; still makes the aggregate usage incomplete.
    (cond-> response
      (some #(= :forfeit (get-in % [:settlement :kind])) (butlast @dispatch/*dispatches*))
      (assoc :usage-incomplete? true)
      ;; settled at a known minimum: what it cost in tokens is not known
      (and (some? cost) (nil? usage-cost))
      (assoc :usage-incomplete? true)
      (and reserved? (nil? cost))
      (assoc :usage {:input-tokens 0 :output-tokens 0}
             :usage-forfeited (:usage response))
      (and paid? (some? cost)) (assoc :usage-settled true))))

(defn- governed-direct-chat
  "One call of a `p/BoundedDirectChat` provider (the Claude Code CLI in
   explicit text mode) under a model scope, accounted as one HTTP dispatch
   is (`dvergr.model.gateway`): its cost bound (`p/dispatch-extent` at
   `dispatch/charged-model`'s prices) is reserved and its admission spent
   before the transport starts, which marks the dispatch entered; a call
   refused before that releases the reservation, one that returned settles
   its reported usage, also one that failed and says what it used; any other
   outcome forfeits it. A call without a bound
   of its own (the CLI's agent mode, `:whole-grant?`) reserves all its Run's
   wallet holds, so what it reports at the end is paid up to the grant and
   nothing else of the Run runs beside it. The provider gets that
   reservation as the ceiling it enforces (`:budget-microdollars`). When it
   stopped on that ceiling (`:budget-stopped?`: the call then costs its
   whole reservation, the usage it reports being short of the response
   that crossed the ceiling), or its settled cost is above the reservation
   all the same, the Run's budget is spent: the call is
   settled, what the wallet could not pay is noted with it, and the call
   throws as a dispatch its wallet did not cover does
   (`dispatch/insufficient-funds?`), a budget stop of the Run."
  [provider model-def model-id messages opts]
  (dispatch/with-dispatch-accounting
    (let [whole (volatile! nil)
          response
          (try
            (let [{:keys [body body-bytes max-output whole-grant?] call-opts :opts}
                  (p/dispatch-extent provider messages opts)
                  ;; work that was granted nothing calls no model that costs
                  _ (when whole-grant?
                      (binding [dispatch/*dispatch-facts* (dispatch/dispatch-facts model-def)]
                        (dispatch/refuse-ungranted! nil)))
                  bound (if whole-grant?
                          ;; a call of many model turns (the CLI's agent
                          ;; mode): all its Run's wallet holds
                          (dispatch/whole-wallet-bound (dispatch/dispatch-facts model-def))
                          (dispatch/dispatch-bound (dispatch/charged-model-def model-def)
                                                   body body-bytes max-output
                                                   {:provider (p/provider-id provider)}))
                  record (binding [dispatch/*dispatch-bound* bound
                                   dispatch/*dispatch-facts* (dispatch/dispatch-facts model-def)]
                           (dispatch/reserve-dispatch!))
                  call-opts (cond-> call-opts whole-grant? (assoc :budget-microdollars bound))]
              (when whole-grant? (vreset! whole bound))
              (binding [dispatch/*dispatch-id* (:id record)]
                (try (dispatch/admit-model-dispatch!)
                     (catch Throwable e
                       (try (dispatch/dispatch-status! :refused)
                            (catch Throwable cleanup (.addSuppressed e cleanup)))
                       (throw e)))
                (let [outer p/*before-dispatch*
                      answer (binding [p/*before-dispatch* (fn []
                                                             (when outer (outer))
                                                             (dispatch/dispatch-entered!))]
                               (p/direct-chat provider messages call-opts))]
                  (dispatch/dispatch-status! :answered)
                  ;; the usage a bounded call returns is its final usage
                  ;; when it counts both what went in and what came out: a
                  ;; result with one of them, or with fields this does not
                  ;; know, prices nothing (its reservation stands)
                  (assoc answer :model model-id :usage-final? (complete-usage? (:usage answer))))))
            (catch Throwable e (settle-reported-failure! model-id e)))
          ;; The provider stopped on the ceiling it was given: its cost
          ;; reached the reservation. The usage it reports then leaves out
          ;; the response that crossed the ceiling (Claude Code's
          ;; `error_max_budget_usd`), so the call costs at least its
          ;; reservation, and what the provider itself counted (`:cost-usd`)
          ;; when that is more.
          stopped-at (when (and @whole (:budget-stopped? response))
                       (max @whole
                            (if-let [usd (:cost-usd response)]
                              (.setScale (* 1000000M (bigdec usd)) 0 java.math.RoundingMode/CEILING)
                              0M)))
          settled (settle-answer! model-id response stopped-at)
          usage-cost (get-in settled [:priced :microdollars])
          cost (cond (and usage-cost stopped-at) (max (bigdec usage-cost) stopped-at)
                     stopped-at stopped-at
                     :else usage-cost)]
      (when-let [reserved @whole]
        (when (or (:budget-stopped? settled) (and cost (> (bigdec cost) reserved)))
          ;; settled and noted: nothing of this call's cost is left
          ;; uncertain. Without final usage its tokens are: the caller is
          ;; told (`tracked-chat`'s `on-uncertain!`)
          (when (and *refusal* usage-cost) (vreset! *refusal* true))
          (throw (ex-info "The call spent the grant it reserved: the Run's budget is exhausted"
                          {:type ::dispatch/insufficient-funds :bound reserved
                           :cost cost :budget-stopped? (boolean (:budget-stopped? settled))
                           :after-call? true :model model-id}))))
      settled)))

(defn- prepare-chat [opts]
  ;; Ensure providers are initialized
  (providers/ensure-initialized!)

  (let [;; Resolve model
        model-id (or (:model opts)
                     (throw (ex-info "Model ID required" {:opts opts})))
        model-id (registry/resolve-candidate model-id (:effort opts))
        model-def (registry/get-model! model-id)

        ;; Get provider
        provider-key (or (:provider opts) (:provider model-def))
        ;; a fake model runs only on the built-in fake provider, and only
        ;; that pair is exempt from dispatch governance (below)
        fake? (:fake? model-def)
        _ (when (and fake? (not= :fake provider-key))
            (throw (ex-info (str "Model " model-id " is a fake model; it runs only on the :fake provider")
                            {:type ::fake-model-provider :model model-id :provider provider-key})))
        provider (providers/get-provider! provider-key)

        ;; Validate capabilities
        _ (when (and (seq (:tools opts))
                     (not (registry/supports? model-id :tools)))
            (throw (ex-info "Model does not support tools"
                            {:model model-id
                             :capabilities (registry/capabilities-of model-id)})))

        ;; Merge thinking params if requested
        opts (if (and (:thinking opts)
                      (p/implements-thinking? provider)
                      (registry/supports? model-id :thinking))
               (merge opts (p/thinking-params provider
                                              (get-in opts [:thinking :budget-tokens] 10000)))
               opts)

        ;; Apply default sampling params from model quirks when the caller didn't
        ;; set them — each model family ships the inference settings its authors
        ;; recommend (Kimi: top_p 0.95; MiniMax M2: temperature 1.0, top_p 0.95,
        ;; top_k 40). Caller-supplied values always win.
        opts (cond-> opts
               (and (not (:top-p opts))       (registry/get-quirk model-id :default-top-p))
               (assoc :top-p       (registry/get-quirk model-id :default-top-p))
               (and (not (:temperature opts)) (registry/get-quirk model-id :default-temperature))
               (assoc :temperature (registry/get-quirk model-id :default-temperature))
               (and (not (:top-k opts))       (registry/get-quirk model-id :default-top-k))
               (assoc :top-k       (registry/get-quirk model-id :default-top-k)))

        ;; Ensure model is in opts
        ;; Only the base id goes over the wire. Attribution and returned
        ;; responses retain the full candidate id, including effort.
        opts (cond-> (assoc opts :model (or (:base-model model-def) model-id))
               (:effort model-def) (assoc :effort (:effort model-def)))]
    [model-id model-def provider-key provider fake? opts]))

(defn estimate
  "Quote one HTTP dispatch in the current scope without sending or reserving.
   Direct transports have no HTTP quote. A later call checks funds again."
  [messages opts]
  (let [[model-id model-def _ provider _ opts] (prepare-chat opts)]
    (when-not (p/implements-direct-chat? provider)
      (let [body (:body (p/build-request provider messages opts))
            {:keys [bound] :as extent} (http-extent provider model-def body)]
        (when (some? bound)
          (merge (dispatch/quote-bound bound) (dissoc extent :bound) {:model model-id}))))))

(defn chat
  "Send a chat completion request and accumulate the full response.

   This is the main entry point for LLM interactions.

   Args:
     messages - Vector of message maps {:role \"user\" :content \"...\"}

   Options:
     :model     - Model ID (required)
     :model-config-key - Source config key for model error diagnostics (default :model)
     :provider  - Provider keyword (optional, inferred from model)
     :max-tokens - Max output tokens
     :system    - System prompt (overrides system message in messages)
     :tools     - Tool definitions
     :thinking  - {:budget-tokens N} for thinking models
     :effort    - Declared provider effort level; also accepted as model@effort
     :on-text   - Callback for streaming text: (fn [text-chunk])
     :on-event  - Callback for raw events: (fn [event])

   Returns:
     {:content    \"text response\"
      :tool-calls [{:id :name :input} ...]
      :usage      {:input-tokens N :output-tokens M}
      :stop-reason :end-turn | :tool-use | :max-tokens | ...}"
  [messages opts]
  (let [[model-id model-def provider-key provider fake? opts] (prepare-chat opts)]
    ;; Response identity is the execution id used for pricing and attribution.

    ;; DirectChat providers bypass the HTTP+SSE path entirely. A fake model
    ;; (`dvergr.model.fake`) dispatches nothing and is free, so a governed
    ;; Run may call it. Under a model scope only a call that is one bounded
    ;; dispatch (`p/BoundedDirectChat`) is made, accounted as an HTTP one.
    (if (p/implements-direct-chat? provider)
      (cond
        (or (nil? resource/*model-scope*) fake?)
        (assoc (p/direct-chat provider messages opts) :model model-id)

        (p/implements-bounded-direct-chat? provider)
        (governed-direct-chat provider model-def model-id messages opts)

        :else
        (throw (ex-info "Dispatch-governed Runs require a native HTTP provider or a bounded direct-chat call"
                        {:type ::unsupported-dispatch-accounting
                         :provider provider-key})))

      ;; Standard HTTP+SSE streaming path. A model call has no side effect,
      ;; so a stream that breaks while it is read is asked again, as a request
      ;; that fails to open is (`stream-chat`). A stream that stalls cancels
      ;; the call instead (its stall bound, `*stream-idle-ms*`, K5).
      ;; Every dispatch of a funded call reserved a bound of its cost; they
      ;; are settled here, once each: the answer's consumes its usage's cost,
      ;; the rest are kept unless the provider refused them
      ;; (`dispatch/settle-dispatches!`). A settled answer is paid: it says so
      ;; (`:usage-settled`), and its consumers record its usage without
      ;; charging it again.
      (dispatch/with-dispatch-accounting
        (let [response
              (try
                (loop [attempt 0]
                  (let [r (try {:response (consume-stream provider model-def messages opts)}
                               (catch IOException e
                                 ;; The cancel hook can break the read before
                                 ;; its worker receives the interrupt.
                                 (if (and (< attempt 2) (not (host-scope/cancelled?)))
                                   {:retry e}
                                   (throw e))))]
                    (if-let [e (:retry r)]
                      (do (log/warn :model/stream-retry "The response stream broke; asking again" {:attempt (inc attempt) :provider provider-key :model model-id
                                                                                                   :error (.getMessage ^Exception e)})
                          (Thread/sleep (long (calculate-backoff attempt nil)))
                          (recur (inc attempt)))
                      (cond-> (assoc (:response r) :model model-id)
                        (and (pos? attempt) (nil? resource/*model-scope*))
                        (assoc :usage-incomplete? true)))))
                (catch Throwable e (settle-failed-call! e)))]
          (settle-answer! model-id response))))))

(defn tracked-chat
  "Call chat, preserving the original failure. Notify the caller when
   a failed exchange may have incurred unreported usage."
  [messages opts on-uncertain!]
  (binding [*refusal* (volatile! false)]
    (try (chat messages opts)
         (catch Throwable error
           (when (and on-uncertain! (not @*refusal*))
             (try (on-uncertain!)
                  (catch Throwable marking (.addSuppressed error marking))))
           (throw error)))))

(defn- consume-stream
  "Stream one response and accumulate it (see `chat`)."
  [provider model-def messages opts]
  (let [{:keys [events close! usage-incomplete?]} (stream-chat provider model-def messages opts)
        on-text (:on-text opts)
        on-event (:on-event opts)
            ;; :cancel? - optional 0-arity predicate. Polled before each
            ;; SSE event; once true we close! the reader (kills the
            ;; underlying socket — Anthropic/Fireworks stop generating
            ;; billed tokens) and throw an explicit
            ;; CancellationException so the turn-loop catcher can bail
            ;; out instead of returning a half-baked response.
        cancel? (:cancel? opts)
        api-type (p/api-type provider)]
    (try
      (let [final-state
            (reduce
             (fn [state event]
               (when (and cancel? (cancel?))
                 (close!)
                 (throw (java.util.concurrent.CancellationException.
                         "LLM call cancelled")))

                    ;; Call event callback
               (when on-event (on-event event))

                    ;; Stream text callback - handle both API types
               (when on-text
                 (case api-type
                   :anthropic-messages
                   (when (and (= "content_block_delta" (:type event))
                              (= "text_delta" (get-in event [:delta :type])))
                     (on-text (get-in event [:delta :text])))

                   :openai-chat
                   (doseq [choice (:choices event)]
                     (when-let [text (get-in choice [:delta :content])]
                       (on-text text)))

                   :openai-responses
                   (when (= "response.output_text.delta" (:type event))
                     (when-let [text (:delta event)]
                       (on-text text)))

                   nil))

                    ;; Accumulate
               (let [event-type (determine-event-type provider event)]
                 (p/accumulate-event provider state event-type event model-def)))
             (p/create-accumulator provider model-def)
             events)]

            ;; Extract final response
        (cond-> (p/extract-response provider final-state)
          usage-incomplete? (assoc :usage-incomplete? true)))
      (finally
        (close!)))))

;; ============================================================================
;; Convenience Functions
;; ============================================================================

(defn quick-chat
  "Quick one-shot chat without streaming.

   Args:
     prompt - User prompt string
     model  - Model ID or alias

   Returns: Response content string"
  [prompt model]
  (:content (chat [{:role "user" :content prompt}]
                  {:model model})))
