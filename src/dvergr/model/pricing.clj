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
   - The band (`registry/long-context-pricing`) is chosen by the whole
     request's input, and each component is rounded once."
  (:require [dvergr.model.registry :as registry]
            [taoensso.telemere :as tel]))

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
            (tel/log! {:level :warn :id ::usage-alias-conflict
                       :data {:cache-creation-tokens creation :cache-write-tokens writes}}
                      "Cache writes reported under two names with two counts: the larger counts"))
        output (count-of usage :output-tokens)
        reasoning (count-of usage :reasoning-output-tokens)]
    (when (> reasoning output)
      (tel/log! {:level :warn :id ::reasoning-above-output
                 :data {:reasoning-output-tokens reasoning :output-tokens output}}
                "Reasoning tokens above output tokens: reported clamped"))
    {:input-tokens (count-of usage :input-tokens)
     :output-tokens output
     :cache-read-tokens (count-of usage :cache-read-tokens)
     :cache-write-tokens (max creation writes)
     :cache-write-1h-tokens (count-of usage :cache-write-1h-tokens)
     :reasoning-output-tokens (min reasoning output)}))

(defn components
  "`usage`'s billed parts in tokens: `:input` (uncached), `:cache-read`,
   `:cache-write` (kept five minutes), `:cache-write-1h`, `:output`."
  [usage]
  (let [{:keys [input-tokens output-tokens cache-read-tokens cache-write-tokens
                cache-write-1h-tokens]} (normalize-usage usage)
        hour (min cache-write-tokens cache-write-1h-tokens)]
    {:input (max 0 (- input-tokens cache-read-tokens cache-write-tokens))
     :cache-read cache-read-tokens
     :cache-write (- cache-write-tokens hour)
     :cache-write-1h hour
     :output output-tokens}))

(defn rates
  "The rates (μ$ per token) `usage` under `model` is billed at, or nil when
   the model is unpriced (no input or output rate)."
  [model usage]
  (let [p (and model (or (registry/long-context-pricing model (:input-tokens (normalize-usage usage)))
                         (registry/pricing-of model)))
        in (:input p) out (:output p)]
    (when (and (number? in) (number? out))
      {:input in
       :cache-read (or (:cache-read p) in)
       :cache-write (or (:cache-write p) in)
       :cache-write-1h (or (:cache-write-1h p) (* 2 in))
       :output out})))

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

(defn list-price-model
  "The model whose list price `model`'s tokens are worth: its `:list-price-of`
   (a subscription model, which bills nothing per call), else itself."
  [model]
  (or (some-> model registry/get-model :list-price-of) model))

(defn notional-usage
  "The price of `usage` at list price: `priced-usage` under
   `list-price-model`. For a model without `:list-price-of` it is its
   own price."
  [model usage]
  (priced-usage (list-price-model model) usage))

(def component-resource-types
  "The chat accounting resource type of each billed part."
  {:input :input-tokens
   :cache-read :cache-read-tokens
   :cache-write :cache-creation-tokens
   :cache-write-1h :cache-write-1h-tokens
   :output :output-tokens})
