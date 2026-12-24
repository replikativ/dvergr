(ns dvergr.model.pricing
  "One price for one provider usage record (design v4 §9).

   Settlement prices an answer here and carries the result on the response
   (`:priced`); the turn's accounting, `llm_call`, the judge and the spend
   reports take that value, nobody prices the same usage again.

   - `:input-tokens` counts every input token, cached ones included (as
     Codex, Claude Code and Anthropic report them): the cached part is billed
     at the cache rates, the rest at the input rate.
   - `:cache-creation-tokens` and `:cache-write-tokens` are one thing under
     two names: the larger counts when both are given.
   - `:reasoning-output-tokens` is a breakdown of `:output-tokens`, reported
     and never priced on its own.
   - A model without an input and an output rate is unpriced: its price is
     nil, never an invented one.
   - `:other-models-microdollars` is what the provider itself says the calls it
     made to other models for this answer cost at list price (the Claude Code
     CLI, when a safety classifier stops the model it was asked for). It is
     billed as it is, or as nothing under a model that bills nothing.
   - The band (`registry/long-context-pricing`) is chosen by the whole
     request's input, and each component is rounded once. A usage that sums
     several requests says how large the largest was
     (`:largest-request-tokens`), which then chooses the band."
  (:require [dvergr.model.registry :as registry]
            [replikativ.logging :as log]))

(defn- count-of [usage k]
  (let [v (get usage k)]
    (if (number? v) (max 0 (long v)) 0)))

(defn normalize-usage
  "`usage` under canonical keys, every count a non-negative long. Total:
   it never throws."
  [usage]
  (let [usage (if (map? usage) usage {})
        creation (count-of usage :cache-creation-tokens)
        writes (count-of usage :cache-write-tokens)
        _ (when (and (pos? creation) (pos? writes) (not= creation writes))
            (log/warn ::usage-alias-conflict "Cache writes reported under two names with two counts: the larger counts" {:cache-creation-tokens creation :cache-write-tokens writes}))
        output (count-of usage :output-tokens)
        reasoning (count-of usage :reasoning-output-tokens)]
    (when (> reasoning output)
      (log/warn ::reasoning-above-output "Reasoning tokens above output tokens: reported clamped" {:reasoning-output-tokens reasoning :output-tokens output}))
    {:input-tokens (count-of usage :input-tokens)
     :output-tokens output
     :cache-read-tokens (count-of usage :cache-read-tokens)
     :cache-write-tokens (max creation writes)
     :cache-write-1h-tokens (count-of usage :cache-write-1h-tokens)
     :largest-request-tokens (count-of usage :largest-request-tokens)
     :other-models-microdollars (count-of usage :other-models-microdollars)
     :reasoning-output-tokens (min reasoning output)}))

(defn components
  "`usage`'s billed parts in tokens: `:input` (uncached), `:cache-read`,
   `:cache-write` (kept five minutes), `:cache-write-1h`, `:output`; and in
   microdollars `:other-models`, when there is any."
  [usage]
  (let [{:keys [input-tokens output-tokens cache-read-tokens cache-write-tokens
                cache-write-1h-tokens other-models-microdollars]} (normalize-usage usage)
        hour (min cache-write-tokens cache-write-1h-tokens)]
    (cond-> {:input (max 0 (- input-tokens cache-read-tokens cache-write-tokens))
             :cache-read cache-read-tokens
             :cache-write (- cache-write-tokens hour)
             :cache-write-1h hour
             :output output-tokens}
      (pos? other-models-microdollars) (assoc :other-models other-models-microdollars))))

(defn rates
  "The rates (μ$ per token) `usage` under `model` is billed at, or nil when
   the model is unpriced (no input or output rate)."
  [model usage]
  (let [{:keys [input-tokens largest-request-tokens]} (normalize-usage usage)
        request (if (pos? largest-request-tokens) largest-request-tokens input-tokens)
        p (and model (or (registry/long-context-pricing model request)
                         (registry/pricing-of model)))
        in (:input p) out (:output p)]
    (when (and (number? in) (number? out))
      {:input in
       :cache-read (or (:cache-read p) in)
       :cache-write (or (:cache-write p) in)
       :cache-write-1h (or (:cache-write-1h p) (* 2 in))
       :output out
       :other-models (if (every? zero? [in out]) 0 1)})))

(defn priced-usage
  "The one price of `usage` under `model`:
   `{:priced? :microdollars :components {part {:tokens :microdollars}}}`,
   with `:microdollars` nil (and no part priced) when the model is
   unpriced."
  [model usage]
  (let [parts (components usage)]
    (if-let [r (rates model usage)]
      (let [priced (into {} (map (fn [[k n]] [k {:tokens n :microdollars (Math/round (double (* n (double (r k)))))}]))
                         parts)]
        {:priced? true
         :microdollars (reduce + 0 (map :microdollars (vals priced)))
         :components priced})
      {:priced? false
       :microdollars nil
       :components (update-vals parts (fn [n] {:tokens n}))})))

(def component-resource-types
  "The chat accounting resource type of each billed part."
  {:input :input-tokens
   :cache-read :cache-read-tokens
   :cache-write :cache-creation-tokens
   :cache-write-1h :cache-write-1h-tokens
   :output :output-tokens
   :other-models :other-models-microdollars})
