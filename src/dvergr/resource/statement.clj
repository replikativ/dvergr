(ns dvergr.resource.statement
  "A Run's statement: what its wallet was granted, what it drew on an
   overdraft, and each model call it paid, read from the ledger.

   The amounts are the ledger's transfers: a call reserves its bound from the
   Run's wallet into a reservation wallet, and its settlement consumes what
   the answer cost and returns the rest, returns it whole (a refused call) or
   consumes it whole (a call whose outcome is unknown forfeits it). What the
   transfers do not say (the model, the tokens, which of the two a consume
   was) is the dispatch's note (`dvergr.room.store/PDispatchNotes`, written
   when the dispatch settles). A reservation without a note is listed with
   its amounts and outcome `:unknown`.

   `statement` is one Run's; `subtree` adds the Runs under it. `reconcile`
   puts the ledger's amounts on an Attempt's spend and says when the usage a
   Run reported cost more than its wallet paid."
  (:require [dvergr.agent.budget :as budget]
            [dvergr.agent.run :as run]
            [dvergr.model.pricing :as pricing]
            [dvergr.resource :as resource]
            [dvergr.room.evidence :as evidence]
            [dvergr.room.store :as store]))

(def ^:private unit resource/microdollars)

(defn- amount [transfers]
  (reduce + 0M (map #(get-in % [:resources unit] 0M) transfers)))

(defn- tokens
  "A note's usage as the statement shows it: input including cached tokens,
   output, and the cached parts."
  [usage]
  (when usage
    (let [{:keys [input cache-read cache-write cache-write-1h output]} (pricing/components usage)
          n #(or % 0)
          written (+ (n cache-write) (n cache-write-1h))]
      (cond-> {:input (+ (n input) (n cache-read) written) :output (n output)}
        (pos? (n cache-read)) (assoc :cache-read cache-read)
        (pos? written) (assoc :cache-write written)))))

(defn- view
  "The ledger of `room` at one point in time, or nil when its store keeps
   none."
  [room]
  (let [st (evidence/store-of room)]
    (when (satisfies? store/PResourceReadView st)
      (store/-resource-read-view st))))

(defn- statement*
  [room {:keys [accounts transfers]} run-id]
  (let [wallet (resource/run-wallet-id run-id)]
    (when (= :run (:purpose (accounts wallet)))
      (let [st (evidence/store-of room)
            notes (if (satisfies? store/PDispatchNotes st)
                    (into {} (map (juxt :reservation identity)) (store/-dispatch-notes st wallet))
                    {})
            in (filter #(= wallet (:destination %)) transfers)
            out (filter #(= wallet (:source %)) transfers)
            reservation? #(= :reservation (:purpose (accounts %)))
            reservations (distinct (filter reservation? (map :destination out)))
            calls (->> reservations
                       (map (fn [r]
                              (let [note (notes r)
                                    moved (filter #(= r (:source %)) transfers)
                                    consumed (amount (filter #(= :consume (:kind %)) moved))
                                    released (amount (filter #(= :return (:kind %)) moved))
                                    outcome (or (:outcome note) :unknown)]
                                (cond-> {:dispatch (:dispatch note)
                                         :at (:at note)
                                         :model (:model note)
                                         :charged-model (:charged-model note)
                                         :basis (:basis note)
                                         :outcome outcome
                                         :tokens (tokens (:usage note))
                                         :reserved (amount (filter #(= r (:destination %)) transfers))
                                         :settled (if (= :forfeit outcome) 0M consumed)
                                         :released released
                                         :forfeited (if (= :forfeit outcome) consumed 0M)
                                         :outstanding (get-in accounts [r :balance unit] 0M)}
                                  (:excess note) (assoc :excess (:excess note))))))
                       (sort-by (juxt #(or (some-> ^java.util.Date (:at %) .getTime) Long/MAX_VALUE)
                                      #(str (:dispatch %))))
                       (map-indexed (fn [i call] (assoc call :ordinal (inc i))))
                       vec)
            draws (filter :draw? in)
            ;; consumed straight from the wallet: a cost beyond a call's
            ;; reservation, a charge that reserved nothing
            direct (amount (filter #(= :consume (:kind %)) out))
            total (fn [k] (reduce + 0M (map k calls)))
            limit (when (satisfies? store/PFundingChain st) (store/-funding-limit st wallet unit))]
        {:run run-id
         :granted (amount (filter #(and (= :grant (:kind %)) (not (:draw? %))) in))
         :overdraft (when (or limit (seq draws))
                      {:limit (:limit limit)
                       :drawn (amount draws)
                       :draws (mapv (fn [d] {:from (:source d) :microdollars (get-in d [:resources unit] 0M)}) draws)})
         :calls calls
         :totals {:calls (count calls)
                  :reserved (total :reserved)
                  :settled (total :settled)
                  :released (total :released)
                  :forfeited (total :forfeited)
                  :outstanding (total :outstanding)
                  :direct direct
                  ;; what the Run cost: settled and forfeited reservations,
                  ;; what was consumed straight from its wallet, and, as
                  ;; `budget/spend-of` counts, reservations still outstanding
                  :charged (+ (total :settled) (total :forfeited) direct (total :outstanding))
                  :tokens (apply merge-with + {:input 0 :output 0}
                                 (map #(select-keys (:tokens %) [:input :output]) calls))}
         :returned (amount (filter #(= :return (:kind %)) out))
         :left (get-in accounts [wallet :balance unit] 0M)}))))

(defn statement
  "Run `run-id`'s statement in `room`, in microdollars, or nil when it has
   no wallet on the ledger:
     :granted    what its wallet was granted (draws apart)
     :overdraft  `{:limit n :drawn n :draws [{:from wallet :microdollars n}]}`
                 when it may draw or drew on a funding chain
     :calls      one entry per reserved model call, in the order they
                 reserved: `:ordinal :model :charged-model :basis` (`:billed`
                 the model's own prices, `:list` a subscription's list
                 price) `:tokens` (`:input` including cached, `:output`)
                 `:outcome` (`:settle :release :forfeit`, `:unknown` without
                 a note) `:reserved :settled :released :forfeited`
     :totals     their sums, `:direct` (consumed straight from the wallet)
                 and `:charged` (settled + forfeited + direct + outstanding)
     :returned   what its wallet returned to where its grant came from
     :left       what its wallet holds"
  [room run-id]
  (when-let [book (view room)]
    (statement* room book run-id)))

(defn subtree
  "`statement` of `run-id` with the Runs under it: `:children` (each child
   Run's `:run :role :status`, its statement's `:granted :totals :left` and
   its own `:children`), `:by-role` (`budget/spend-by-role`: the spend of
   the whole subtree by the role each Run plays; `:by-role-error` when the
   ledger's funding does not attribute) and `:subtree-charged`, what the
   Run and every Run under it cost."
  [room run-id]
  (when-let [book (view room)]
    (let [runs (run/runs room {:root-run-id run-id :limit Integer/MAX_VALUE})
          by-parent (group-by :run/parent runs)
          child (fn child [r]
                  (let [id (:run/id r)
                        s (statement* room book id)
                        children (mapv child (by-parent id))]
                    (cond-> {:run id :role (:run/role r) :status (:run/status r)
                             :granted (:granted s) :totals (:totals s) :left (:left s)
                             :charged (+ (get-in s [:totals :charged] 0M)
                                         (reduce + 0M (map :charged children)))}
                      (seq children) (assoc :children children))))
          own (statement* room book run-id)
          children (mapv child (by-parent run-id))]
      (when (or own (seq children))
        (merge own
               {:run run-id
                :children children
                :subtree-charged (+ (get-in own [:totals :charged] 0M)
                                    (reduce + 0M (map :charged children)))}
               (try {:by-role (budget/spend-by-role room run-id)}
                    (catch clojure.lang.ExceptionInfo e
                      {:by-role-error (ex-message e)})))))))

(defn account
  "The statement of a funding source of `room` (`source`: `:development` or
   a pool's uuid, `resource/source-wallet`), in microdollars: the side of
   the books a caller that funds work from it reads. Nil when the Room's
   store keeps no ledger.
     :account   its wallet
     :source    `:development` or `:pool`
     :paid-in   what was paid into it from outside (its mints)
     :top-ups   those payments: `{:id :who :why :at :microdollars}`
     :runs      one entry per Run funded from it: `{:run id :granted n
                :returned n}`, what the Run's wallet took and gave back
                (`statement` of that Run says what it did with the rest)
     :granted   what its Runs took, `:returned` what they gave back
     :other     `{:in n :out n}`: what else moved (a pool funded from the
                development account and emptied into it)
     :balance   what it holds: paid-in + returned + other in - granted -
                other out"
  [room source]
  (when-let [{:keys [accounts transfers]} (view room)]
    (let [wallet (resource/source-wallet room source)
          money #(get-in % [:resources unit] 0M)
          in (filter #(and (= wallet (:destination %)) (pos? (money %))) transfers)
          out (filter #(and (= wallet (:source %)) (pos? (money %))) transfers)
          mint? #(= :mint (:kind %))
          run-of #(get-in accounts [% :run-id])
          to-run (filter #(run-of (:destination %)) out)
          from-run (filter #(run-of (:source %)) in)
          runs (->> (concat (map (fn [t] [(run-of (:destination t)) :granted (money t)]) to-run)
                            (map (fn [t] [(run-of (:source t)) :returned (money t)]) from-run))
                    (reduce (fn [m [run k n]] (update-in m [run k] (fnil + 0M) n)) {})
                    (map (fn [[run m]] (merge {:run run :granted 0M :returned 0M} m)))
                    (sort-by (comp str :run))
                    vec)]
      {:account wallet
       :source (if (= wallet (resource/development-account room)) :development :pool)
       :paid-in (amount (filter mint? in))
       :top-ups (->> (resource/top-ups room)
                     (filter #(= wallet (:account %)))
                     (mapv (fn [t] {:id (:id t) :who (:who t) :why (:why t) :at (:at t)
                                    :microdollars (get-in t [:resources unit] 0M)})))
       :runs runs
       :granted (amount to-run)
       :returned (amount from-run)
       :other {:in (amount (remove #(or (mint? %) (run-of (:source %))) in))
               :out (amount (remove #(run-of (:destination %)) out))}
       :balance (get-in accounts [wallet :balance unit] 0M)})))

(defn plain
  "Statement amounts as portable numbers: a whole amount a long, else a
   double; maps and vectors walked."
  [x]
  (cond
    (map? x) (update-vals x plain)
    (sequential? x) (mapv plain x)
    (decimal? x) (if (zero? (.signum (.remainder ^java.math.BigDecimal x 1M))) (.longValue ^java.math.BigDecimal x) (double x))
    :else x))

(defn reconcile
  "An Attempt's `spend` (`dvergr.agent.spend`, from the usage its Run
   reported) beside the statement `s` of its Run (`subtree`, nil for a Run
   without a wallet): `{:spend spend' :mismatch m}`.

   With a statement the spend's cost is the ledger's: `:microdollars` is
   what the Run and the Runs under it were charged (`:subtree-charged`:
   settled answers, forfeited reservations), `:notional-microdollars` too
   when every call was charged at list price, and `:ledger` keeps the Run's
   own totals. The tokens stay the usage's.

   `m` is non-nil when the usage the Run reported costs more than its wallet
   was charged although the wallet had money left: a model call that did not
   go through the ledger. `{:reported n :charged n}`, in microdollars at the
   prices the calls were charged at; an unpriced spend is not compared. The
   reverse is no mismatch (a forfeited reservation costs more than the usage
   it reported, none). Nor is usage beyond an exhausted wallet: a charge
   made after its call (usage that reserved nothing) is capped at what the
   wallet holds, and the spend says what stayed unpaid
   (`:unpaid-microdollars`)."
  [spend s]
  (if-not (and s (pos? (+ (or (:granted s) 0M) (or (get-in s [:overdraft :drawn]) 0M))))
    ;; no microdollars on the ledger: the spend is what the usage says
    {:spend spend}
    (let [charged (:subtree-charged s)
          bases (set (keep :basis (:calls s)))
          list? (= #{:list} bases)
          reported (when (:priced? spend)
                     (if (contains? bases :list)
                       (or (:notional-microdollars spend) (:microdollars spend))
                       (:microdollars spend)))
          ;; each call's cost is rounded once, a sum of usage once
          tolerance (inc (get-in s [:totals :calls] 0))
          over (when reported (- (bigdec reported) charged))
          over? (and over (> over tolerance))
          ;; what the wallet was given and did not spend
          unspent (- (+ (or (:granted s) 0M) (or (get-in s [:overdraft :drawn]) 0M)) charged)
          spend' (cond-> (assoc spend
                                :microdollars (plain charged)
                                :ledger (plain (select-keys (:totals s) [:calls :reserved :settled :released :forfeited :direct])))
                   (or list? (contains? spend :notional-microdollars))
                   (assoc :notional-microdollars (if list? (plain charged) (:notional-microdollars spend)))
                   over? (assoc :unpaid-microdollars (plain over)))]
      {:spend spend'
       :mismatch (when (and over? (> unspent tolerance))
                   {:reported (plain (bigdec reported)) :charged (plain charged) :unspent (plain unspent)})})))
