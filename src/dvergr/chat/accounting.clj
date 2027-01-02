(ns dvergr.chat.accounting
  "Resource accounting with numéraire conversion.

   Tracks resource consumption in natural units (tokens, API calls, compute time)
   and converts to microdollars (1 USD = 1,000,000 μ$) as the numéraire.

   The numéraire is the reference commodity that makes all resources commensurable.
   Prices (conversion factors) are pulled from the model registry or static defaults.

   Key concepts:
   - Natural units: tokens, requests, milliseconds
   - Microdollars: common unit of account (avoids floating-point issues)
   - Pricing: conversion factors from natural units to microdollars
   - Budget: allocation of microdollars to a context
   - Ledger: immutable record of all transactions

   Threshold alerts follow logarithmic spacing: 50%, 75%, 90%, 95%"
  (:require [dvergr.model.registry :as registry]
            [datahike.api :as d]
            [clojure.string :as str]))

;; ============================================================================
;; Constants
;; ============================================================================

(def ^:const MICRODOLLARS-PER-DOLLAR 1000000)

;; Logarithmic thresholds for alerts (% used)
(def budget-thresholds
  [{:pct 0.50 :level :info     :message "Budget: 50% used"}
   {:pct 0.75 :level :notice   :message "Budget: 75% used, consider wrapping up"}
   {:pct 0.90 :level :warning  :message "Budget: 90% used, complete current task"}
   {:pct 0.95 :level :critical :message "Budget: 95% used, finishing..."}])

;; ============================================================================
;; Pricing Registry (Static Fallback)
;; ============================================================================

(def static-pricing
  "Static pricing for non-LLM resources (in microdollars per unit).
   LLM pricing comes from model registry."
  {;; Web search
   :web-search       3000      ; $0.003/request (Brave)
   :web-fetch        1000      ; $0.001/request

   ;; Tool overhead (estimated compute)
   :tool-invoke      100       ; $0.0001/call
   :clj-kondo        50        ; $0.00005/run
   :shell            200       ; $0.0002/call (includes process overhead)

   ;; Compute time
   :compute-ms       0         ; Free (already paid in LLM calls)

   ;; Budget transfers (pass-through: 1 microdollar per microdollar).
   ;; Child Run allocations will move to Kontor's resource vector rather than
   ;; being represented as synthetic chat usage.
   :budget-allocation 1
   :budget-return     1})

;; ============================================================================
;; Pricing Functions
;; ============================================================================

(defn get-model-pricing
  "Get pricing for a model in microdollars per token, as DOUBLES.

   The registry rate is $/M tokens — which is NUMERICALLY the μ$/token rate
   ($X per 10^6 tokens = X×10^6 μ$ per 10^6 tokens = X μ$/token) — so the
   registry map is returned as-is, fraction intact. Rounding to a long
   happens ONCE PER CALL in `calculate-cost`, never per token: the old
   per-token `(long …)` truncation zeroed every sub-$1/M rate (Kimi K2.5
   input $0.60/M ledgered as $0) and undercounted the rest (GLM 5.2 $1.40/M
   by 29%).

   Returns {:input μ$/token :output μ$/token :cache-read :cache-write}."
  [model-id]
  (registry/pricing-of model-id))

(defn get-static-pricing
  "Get static pricing for non-LLM resources."
  [resource-type]
  (get static-pricing resource-type 0))

(defn calculate-cost
  "Calculate cost in microdollars for a resource usage.

   Args:
     resource-type - Keyword (:token-input :token-output :web-search etc.)
     amount        - Amount in natural units
     opts          - {:model model-id} for token-based resources, and
                     :prompt-tokens, the request's whole input, for the
                     pricing band it is billed in

   Returns: Cost in microdollars (long)"
  [resource-type amount {:keys [model prompt-tokens]}]
  ;; Round to whole μ$ once per CALL (rates are fractional μ$/token doubles).
  (letfn [(cost [rate] (Math/round (double (* amount rate))))
          ;; the band the whole request is billed in
          (band [model] (or (registry/long-context-pricing model prompt-tokens)
                            (get-model-pricing model)))]
    (case resource-type
      ;; Token-based resources need model pricing
      (:token-input :input-tokens)
      (if-let [pricing (band model)]
        (cost (:input pricing 1))
        ;; Fallback: assume $1/M tokens = 1 μ$/token.
        ;; TODO(policy): replace the silent invented price with recorded-
        ;; usage-at-0 + an explicit unpriced flag — pending decision, see
        ;; simmis/.internal/identity-and-cost-convergence.md.
        amount)

      (:token-output :output-tokens)
      (if-let [pricing (band model)]
        (cost (:output pricing 1))
        amount)

      (:token-cache-read :cache-read-tokens)
      (if-let [pricing (band model)]
        (cost (:cache-read pricing (:input pricing 0)))
        0)

      (:token-cache-write :cache-write-tokens :cache-creation-tokens)
      (if-let [pricing (band model)]
        (cost (:cache-write pricing (:input pricing 0)))
        0)

      ;; cache writes kept an hour (Anthropic), billed higher
      :cache-write-1h-tokens
      (if-let [pricing (band model)]
        (cost (:cache-write-1h pricing (* 2 (:input pricing 0))))
        0)

      ;; already money: what a provider's calls to other models cost
      ;; (`dvergr.model.pricing`), nothing under a model that bills nothing
      :other-models-microdollars
      (let [{:keys [input output]} (band model)]
        (if (and (zero? (or input 1)) (zero? (or output 1))) 0 (long amount)))

      ;; Static pricing for everything else
      (long (* amount (get-static-pricing resource-type))))))

;; ============================================================================
;; Budget Status
;; ============================================================================

(defn budget-status
  "Calculate budget status from raw values.

   Args:
     total-microdollars - Total budget allocated
     used-microdollars  - Budget consumed

   Returns:
     {:total :used :remaining :pct-used :pct-remaining}"
  [total-microdollars used-microdollars]
  (let [remaining (- total-microdollars used-microdollars)
        pct-used (if (pos? total-microdollars)
                   (/ (double used-microdollars) total-microdollars)
                   0.0)
        pct-remaining (- 1.0 pct-used)]
    {:total total-microdollars
     :used used-microdollars
     :remaining remaining
     :pct-used pct-used
     :pct-remaining pct-remaining}))

(defn check-thresholds
  "Check which thresholds have been crossed.

   Returns the highest threshold crossed, or nil if none."
  [pct-used crossed-thresholds]
  (->> budget-thresholds
       (filter #(>= pct-used (:pct %)))
       (remove #(contains? crossed-thresholds (:pct %)))
       (last)))

(defn format-budget
  "Format budget for display.

   Args:
     status - Budget status map from budget-status

   Returns: Formatted string"
  [{:keys [total used remaining pct-used]}]
  (let [fmt-dollars (fn [micros]
                      (format "$%.4f" (/ micros (double MICRODOLLARS-PER-DOLLAR))))]
    (str "Budget Status:\n"
         "  Total:     " (fmt-dollars total) "\n"
         "  Used:      " (fmt-dollars used) "\n"
         "  Remaining: " (fmt-dollars remaining)
         " (" (int (* 100 (- 1.0 pct-used))) "%)")))

(defn format-detailed-budget
  "Format detailed budget including breakdown by resource.

   Args:
     status      - Budget status map
     by-cost     - Map of resource-type -> microdollars used
     by-units    - Map of resource-type -> natural units (tokens), optional

   Returns: Formatted string"
  ([status by-cost] (format-detailed-budget status by-cost nil))
  ([{:keys [total used remaining pct-used] :as status} by-cost by-units]
   (let [fmt-dollars (fn [micros]
                       (format "$%.6f" (/ micros (double MICRODOLLARS-PER-DOLLAR))))
         resource-lines (->> by-cost
                             (sort-by val >)
                             (take 5)
                             (map (fn [[k v]]
                                    (str "  " (name k) ": " (fmt-dollars v)
                                         (when-let [n (get by-units k)] (str " (" n ")"))))))]
     (str (format-budget status)
          (when (seq resource-lines)
            (str "\n\nTop Resources:\n" (str/join "\n" resource-lines)))))))

;; ============================================================================
;; Cost Estimation (Pre-execution)
;; ============================================================================

(defn estimate-chat-cost
  "Estimate cost of a chat request before execution.

   Args:
     model-id      - Model to use
     input-tokens  - Estimated input tokens
     output-tokens - Estimated output tokens (use historical avg, default 500)
     opts          - {:tools? :web-search? :thinking-budget}

   Returns:
     {:estimated-microdollars N :breakdown {...}}"
  [model-id input-tokens output-tokens & {:keys [tools? web-search? thinking-budget]
                                          :or {output-tokens 500}}]
  (let [input-cost (calculate-cost :token-input input-tokens {:model model-id})
        output-cost (calculate-cost :token-output output-tokens {:model model-id})
        tool-overhead (if tools? 50000 0)  ; ~$0.05 buffer for tool calls
        search-cost (if web-search? 10000 0)  ; ~$0.01 for web search
        thinking-cost (if thinking-budget
                        (calculate-cost :token-output thinking-budget {:model model-id})
                        0)
        total (+ input-cost output-cost tool-overhead search-cost thinking-cost)]
    {:estimated-microdollars total
     :breakdown {:input input-cost
                 :output output-cost
                 :tool-overhead tool-overhead
                 :search search-cost
                 :thinking thinking-cost}}))

;; ============================================================================
;; Ledger Operations
;; ============================================================================

(defn- usage-rows [chat-id usages]
  (let [now (java.util.Date.)
        rows (vec (for [{:keys [resource amount model provider tool metadata prompt-tokens] :as usage} usages
                        ;; `:cost`, a price the usage already has (nil: unpriced,
                        ;; recorded at 0 and said so in its metadata); else priced here
                        :let [given? (contains? usage :cost)
                              metadata (cond-> metadata
                                         (and given? (nil? (:cost usage))) (assoc :unpriced true))]]
                    (cond-> {:ledger/id (random-uuid)
                             :ledger/context [:chat/id chat-id]
                             :ledger/timestamp now
                             :ledger/resource resource
                             :ledger/amount (long amount)
                             :ledger/cost-microdollars
                             (long (if given?
                                     (or (:cost usage) 0)
                                     (calculate-cost resource amount {:model model :prompt-tokens prompt-tokens})))}
                      model (assoc :ledger/model model)
                      provider (assoc :ledger/provider provider)
                      tool (assoc :ledger/tool tool)
                      metadata (assoc :ledger/metadata (pr-str metadata)))))]
    rows))

(defn- post-usages [db chat-id rows]
  ;; The rollup must include earlier writers that committed while this
  ;; command was in the queue. A retry carries the same immutable row ids.
  (when-not (d/entity db [:ledger/id (:ledger/id (first rows))])
    (let [chat [:chat/id chat-id]
          prior (or (:chat/budget-used (d/entity db chat)) 0)]
      (conj rows {:db/id chat
                  :chat/budget-used (transduce (map :ledger/cost-microdollars) + prior rows)}))))

(defn prepare-usages
  "Prepare one chat usage event once. Its rows and rollup can share the
   transaction with the message they describe."
  [chat-id usages]
  (when-let [rows (not-empty (usage-rows chat-id usages))]
    {:tx [:db.fn/call post-usages chat-id rows] :rows rows}))

(defn record-usages!
  "Record what one event consumed: a ledger row for each of `usages`, maps of
   `:resource`, `:amount` and the options of `record-usage!`, and the
   `:chat/budget-used` rollup, in one transaction. Returns `record-usage!`'s
   result for each."
  [conn chat-id usages]
  (if-let [{:keys [tx rows]} (prepare-usages chat-id usages)]
    (do (d/transact conn [tx])
        (mapv (fn [row] {:ledger-id (:ledger/id row)
                         :cost-microdollars (:ledger/cost-microdollars row)})
              rows))
    []))

(defn record-usage!
  "Record resource consumption in the ledger.

   Args:
     conn          - Datahike connection
     chat-id       - UUID of the chat/context
     resource-type - Resource type keyword
     amount        - Amount in natural units
     opts          - {:model :provider :tool :metadata}

   The ONE ledger writer: the row and the `:chat/budget-used` rollup land in
   a single transact (atomically), so every consumer of the rolled-up counter
   sees the real total. `chat.context/account-usage!` (the turn path) and
   simmis billing both route through here — no inline duplicates. What one
   event consumed of several resources is `record-usages!`.

   Returns:
     {:ledger-id uuid :cost-microdollars N}"
  [conn chat-id resource-type amount & {:as opts}]
  (first (record-usages! conn chat-id [(assoc opts :resource resource-type :amount amount)])))

(defn get-total-cost
  "Get total cost for a chat/context.

   Args:
     conn    - Datahike connection
     chat-id - UUID of the chat/context

   Returns: Total cost in microdollars"
  [conn chat-id]
  (or (d/q '[:find (sum ?cost) .
             :in $ ?cid
             :where
             [?l :ledger/context ?c]
             [?c :chat/id ?cid]
             [?l :ledger/cost-microdollars ?cost]]
           @conn chat-id)
      0))

(comment
  ;; Example usage

  ;; Get pricing for a model
  (get-model-pricing "claude-sonnet-4-5")
  ;; => {:input 3 :output 15 :cache-read 0 :cache-write 3}

  ;; Calculate cost
  (calculate-cost :token-input 1000 {:model "claude-sonnet-4-5"})
  ;; => 3000 (μ$, i.e. $0.003)

  ;; Estimate chat cost
  (estimate-chat-cost "claude-sonnet-4-5" 5000 2000 :tools? true)
  ;; => {:estimated-microdollars N :breakdown {...}}

  ;; Format budget
  (format-budget (budget-status 5000000 1234567))
  ;; => "Budget Status:\n  Total: $5.0000\n  Used: $1.2346\n  Remaining: $3.7654 (75%)"
  )
