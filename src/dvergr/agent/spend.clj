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
   paid run; the bill (`:microdollars`) stays what was paid.

   For a Run that ran on a grant both are read from the ledger
   (`dvergr.resource.statement/reconcile`): `:microdollars` the charges at
   the calls' own prices, `:notional-microdollars` all its charges when one
   was at list price. Such a spend also carries `:ledger` (the wallet's
   totals), `:unpaid-microdollars` (cost reported beyond what the wallet
   held: nothing paid it) and `:provisional-microdollars` (reservations not
   settled yet, counted at their bound) when there are any."
  (:require [dvergr.agent.measurements :as measurements]
            [dvergr.model.pricing :as pricing]
            [dvergr.model.registry :as registry]))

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

(defn- list-price-model
  "The model whose list price `model`'s tokens are worth: its `:list-price-of`
   (a subscription model), else itself."
  [model]
  (or (some-> model registry/get-model :list-price-of) model))

(defn- notional
  "Microdollars `usage` would cost at list price, or nil when `model` has no
   list price model (then the notional cost is the cost)."
  [model usage]
  (let [reference (list-price-model model)]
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

(defn total
  "Fold spends."
  [spends]
  (reduce merge-spend zero (remove nil? spends)))

(defn- budget-spend
  "The spend of one model's part of a chat budget (`of-budget`)."
  [model {:keys [used by-type unreported-types unpriced? list-microdollars]}]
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
        worth (when-not (seq unreported-types)
                (or list-microdollars (notional model by-type)))
        one (cond-> {:microdollars (long (or used 0)) :tokens tokens
                     :priced? (and (not (seq unreported-types)) (not unpriced?))}
              worth (assoc :notional-microdollars worth))]
    (assoc one :by-model (if model {model one} {}))))

(defn of-budget
  "The spend a chat budget already accounted (`:used` microdollars, `:by-type`
   natural units). A budget that kept it per model (`:by-model`,
   `chat.context/account-usage!`) is each model's; what no model accounted
   (a tool's charge, usage restored without its model) and a budget without
   `:by-model` are `model`'s."
  [model {:keys [by-model] :as budget}]
  (if (empty? by-model)
    (budget-spend model budget)
    (let [shared (select-keys budget [:unreported-types])
          parts (vals by-model)
          used (- (:used budget 0) (reduce + 0 (map #(:used % 0) parts)))
          by-type (into {}
                        (remove (comp zero? val))
                        (reduce (fn [acc [k v]] (update acc k (fnil - 0) v))
                                (or (:by-type budget) {})
                                (mapcat :by-type parts)))]
      (total (cond-> (mapv (fn [[m part]] (budget-spend m (merge part shared))) by-model)
               (or (not (zero? used)) (seq by-type))
               (conj (budget-spend model (assoc shared :used used :by-type by-type
                                                :unpriced? (and (:unpriced? budget)
                                                                (not-any? :unpriced? parts))))))))))

(defn of-metrics
  "The spend of a Run's `:run/metrics`, as an LLM program leaves them:
   `{:model m :usage {:used μ$ :by-type {...}}}`."
  [{:keys [model usage]}]
  (if (map? usage) (of-budget model usage) zero))

(defn of-roles
  "The spend of per-role usage as a protocol reports it,
   `{role usage-or-budget}` with the model per role in `models`
   (`{role model-id}`, a role absent = unpriced)."
  [models usages]
  (reduce-kv (fn [acc role usage]
               (let [model (get models role)]
                 (merge-spend acc
                              (cond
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
  (let [spend (total (map (fn [{:keys [model usage priced]}]
                            (if usage (of-usage model usage priced) zero)) calls))
        missing (into #{} (keep #(when (:usage-incomplete? %) (:model %))) calls)
        incomplete #(-> % (assoc :priced? false :tokens {}) (dissoc :notional-microdollars))]
    ;; Keep known charges. A later measured answer cannot fill a gap
    ;; in the aggregate, or in the affected model's report.
    (if (seq missing)
      (reduce #(update-in %1 [:by-model %2] (fn [v] (incomplete (or v {:microdollars 0}))))
              (incomplete spend) missing)
      spend)))

(defn dollars [spend]
  (/ (double (:microdollars spend 0)) 1e6))
