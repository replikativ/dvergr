(ns dvergr.agent.spend
  "What an Attempt cost, in one shape, whatever produced the usage.

   Usage reaches a receipt in two shapes. An LLM program's Run carries the chat
   budget (`chat.context/get-budget`: `:used` in microdollars, `:by-type` in
   natural units); a protocol Run (a benchmark's conversation or model step)
   carries what its provider counted, typically raw token counts, per role.
   Neither says on its own what the Attempt cost. `spend` folds either into

     {:microdollars N   ;; priced with the registry at the time of the Attempt
      :tokens {:input N :output N :cache-read N :cache-write N}
      :by-model {model-id {:microdollars N :tokens {...}}}
      :priced? bool}    ;; false when a model has no registry price

   so a Scorecard can put a bill next to a reward and a leaderboard can rank by
   cost per solved task. Prices are the registry's at the time of the Attempt;
   the receipt keeps the tokens so a later price can be applied again.

   A subscription model (Claude Code, Codex) costs nothing per call, which
   says nothing about what the work is worth. Its registry entry names the API
   model its tokens correspond to (`:list-price-of`), and its spend also
   carries `:notional-microdollars`: the same tokens at that model's list
   price. For any other model the notional cost is the cost. So cost per
   solved task compares across a subscription, a customer's own key and a
   paid run; the bill (`:microdollars`) stays what was paid."
  (:require [dvergr.agent.measurements :as measurements]
            [dvergr.model.pricing :as pricing]))

(def ^:private token-keys
  ;; provider usage key -> canonical token key -> accounting resource type
  {:input-tokens          [:input :input-tokens]
   :output-tokens         [:output :output-tokens]
   :cache-read-tokens     [:cache-read :cache-read-tokens]
   :cache-creation-tokens [:cache-write :cache-write-tokens]
   :cache-write-tokens    [:cache-write :cache-write-tokens]
   :reasoning-output-tokens [:reasoning :reasoning-output-tokens]})

(defn- usage-map?
  "A provider usage record: token counts keyed by kind."
  [x]
  (and (map? x) (some #(contains? x %) (keys token-keys))))

(def ^:private normalized-key
  ;; canonical token key -> its count in `pricing/normalize-usage`
  {:input :input-tokens :output :output-tokens :cache-read :cache-read-tokens
   :cache-write :cache-write-tokens :reasoning :reasoning-output-tokens})

(defn- tokens-of
  "`usage`'s token counts under the canonical keys it reports, counted as
   its price counts them (`pricing/normalize-usage`): cache writes reported
   under both names are one count, not their sum."
  [usage]
  (let [normalized (pricing/normalize-usage usage)]
    (into {}
          (keep (fn [[k [canonical _]]]
                  (when (contains? usage k) [canonical (get normalized (normalized-key canonical))])))
          token-keys)))

(defn- price
  "Microdollars for `usage` under `model`, or nil when the model is unpriced:
   the one price (`dvergr.model.pricing/priced-usage`; reasoning tokens are
   a breakdown of output and never priced apart)."
  [model usage]
  (:microdollars (pricing/priced-usage model usage)))

(defn- notional
  "Microdollars `usage` would cost at list price, or nil when `model` has no
   list price model (then the notional cost is the cost)."
  [model usage]
  (let [reference (pricing/list-price-model model)]
    (when (not= reference model)
      (price reference usage))))

(defn notional-microdollars
  "What `spend` is worth at list price: `:notional-microdollars` when it
   carries one (a subscription), else what it cost."
  [spend]
  (get spend :notional-microdollars (:microdollars spend 0)))

(defn- merge-spend [a b]
  (cond-> {:microdollars (+ (:microdollars a 0) (:microdollars b 0))
           :tokens (merge-with + (:tokens a {}) (:tokens b {}))
           :by-model (merge-with merge-spend (:by-model a {}) (:by-model b {}))
           :priced? (and (:priced? a true) (:priced? b true))}
    ;; Only when one of them carries it: spends recorded before notional
    ;; costs existed fold to exactly what they folded to then (stored
    ;; Scorecards recompute their summary from their entries).
    (or (contains? a :notional-microdollars) (contains? b :notional-microdollars))
    (assoc :notional-microdollars (+ (notional-microdollars a) (notional-microdollars b)))))

(def zero {:microdollars 0 :tokens {} :by-model {} :priced? true})

(defn measurements
  "Presentation-only completeness; see dvergr.agent.measurements/summarize.
   Does not change canonical spend or stored Scorecard identities."
  [spends]
  (measurements/summarize spends))

(defn total
  "Fold spends."
  [spends]
  (reduce merge-spend zero (remove nil? spends)))

(defn of-usage
  "The spend of one provider usage record under `model`, at its own price
   (`priced`, `pricing/priced-usage` as its answer carried it), else at the
   registry's now."
  ([model usage] (of-usage model usage nil))
  ([model usage priced]
   (let [tokens (tokens-of usage)
         md (if priced (:microdollars priced) (price model usage))
         worth (notional model usage)
         one (cond-> {:microdollars (or md 0) :tokens tokens :priced? (some? md)}
               worth (assoc :notional-microdollars worth))]
     (assoc one :by-model (if model {model one} {})))))

(defn- of-budget-part
  "The spend of the part of a chat budget one model used (`by-type` natural
   units, `used` microdollars and, under a `:notional` basis, the
   `notional-used` it counted)."
  [model {:keys [used by-type notional-used] :as part} unreported-types unpriced?]
  ;; a chat budget accounts uncached input under :input-tokens and cached
  ;; input apart (`dvergr.chat.agent`); a spend's input counts both
  ;; and the writes kept an hour apart from the other writes, a usage counts
  ;; them among its writes
  (let [hour (get by-type :cache-write-1h-tokens 0)
        by-type (cond-> by-type (pos? hour) (update :cache-creation-tokens (fnil + 0) hour))
        cached (+ (get by-type :cache-read-tokens 0) (get by-type :cache-creation-tokens 0))
        by-type (cond-> by-type (pos? cached) (update :input-tokens (fnil + 0) cached))
        by-type (apply dissoc by-type unreported-types)
        tokens (tokens-of by-type)
        ;; what the budget counted, call by call, each at its own band: the
        ;; amount that stopped the Run is the amount on its receipt
        worth (if (contains? part :notional-used)
                (long notional-used)
                (when-not (seq unreported-types) (notional model by-type)))
        one (cond-> {:microdollars (long (or used 0)) :tokens tokens
                     :priced? (and (not (seq unreported-types)) (not unpriced?))}
              worth (assoc :notional-microdollars worth))]
    (assoc one :by-model (if model {model one} {}))))

(defn of-budget
  "The spend a chat budget already accounted (`:used` microdollars, `:by-type`
   natural units, `:notional-used` under a `:notional` basis), each model's
   part attributed to it (`:by-model`) and the rest, usage no model made, to
   `model`."
  [model {:keys [used by-type notional-used by-model unreported-types unpriced?] :as budget}]
  (if (seq by-model)
    (let [parts (vals by-model)
          rest-used (- (long (or used 0)) (reduce + 0 (map #(long (:used % 0)) parts)))
          rest-by-type (into {} (remove (comp zero? val))
                             (apply merge-with - (or by-type {}) (map :by-type parts)))
          rest (cond-> {:used rest-used :by-type rest-by-type}
                 (contains? budget :notional-used)
                 (assoc :notional-used (- (long notional-used)
                                          (reduce + 0 (map #(long (:notional-used % 0)) parts)))))]
      (total (cons (when (or (pos? rest-used) (seq rest-by-type) (pos? (:notional-used rest 0)))
                     (of-budget-part model rest unreported-types unpriced?))
                   (map (fn [[m part]] (of-budget-part m part unreported-types unpriced?)) by-model))))
    (of-budget-part model (select-keys budget [:used :by-type :notional-used]) unreported-types unpriced?)))

(defn of-metrics
  "The spend of a Run's `:run/metrics`, as an LLM program leaves them:
   `{:model m :usage {:used μ$ :by-type {...}}}`, or the evaluated
   candidate's whole attempt, its delegates' Runs included, when it drew
   from an attempt allowance (`:attempt-usage`, the same shape)."
  [{:keys [model usage attempt-usage]}]
  (cond (map? attempt-usage) (of-budget model attempt-usage)
        (map? usage) (of-budget model usage)
        :else zero))

(defn of-roles
  "The spend of per-role usage as a protocol reports it,
   `{role usage-or-budget-or-spend}` with the model per role in `models`
   (`{role model-id}`, a role absent = unpriced)."
  [models usages]
  (reduce-kv (fn [acc role usage]
               (let [model (get models role)]
                 (merge-spend acc
                              (cond
                                ;; already a spend: each call at its own price
                                (and (map? usage) (contains? usage :by-model)) usage
                                (and (map? usage) (contains? usage :used)) (of-budget model usage)
                                (usage-map? usage) (of-usage model usage)
                                :else zero))))
             zero
             (or usages {})))

(defn of-calls
  "The spend of the model calls a charge scope recorded
   (`dvergr.resource/spending`'s `:calls`), each at the price it was
   charged at."
  [calls]
  (total (map (fn [{:keys [model usage priced]}] (of-usage model usage priced)) calls)))

(defn dollars [spend]
  (/ (double (:microdollars spend 0)) 1e6))
