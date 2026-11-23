(ns dvergr.formal.ledger.oracle
  "Replays a recorded ledger fixture (oracle/*.edn, written by formal/gen's recorder) through the
  compiled model step and lists every difference.

  Encoding (state.clj): ids and commodities are already trace-local Nats in the fixture; amounts
  are exact decimals and become coefficients at the trace's scale s (the most fraction digits
  of any amount in the fixture), so 1.0M and 1.00M are one coefficient and nothing is rounded;
  a request's non-positive amount becomes 0. Dates are epoch milliseconds; a request's date is
  present only if the caller supplied it. An allocation has no clock. A transfer's clock `now` is
  Kontor's reading as the receipt records it, admitted only after the window check below.

  Per event: the outcome class must be the model's, and Kontor's own status must have agreed
  with what the writer committed (`:status-mismatch`). A store call that committed nothing must
  have left every resource fact of the store as it was (`:unchanged`). After a commit:
  - every account's balance in every commodity of the trace must be the model's (the source's
    is -minted), and the model's account set must be the ledger's;
  - the wallet row the commit wrote (kind, purpose, owner, name) must be the model's;
  - the receipt the commit wrote (kind, source, destination, vector, actor, dates) must be the
    model's. A date Kontor generated is its clock read during the call: it must lie between the
    call's start and the commit's transaction instant, and a transfer's two generated dates must
    be one reading. That reading is then the model's `now`, so every date compares exactly;
  - a unit's definition must be the one the commit left;
  - `read-view` must have agreed with Kontor's balance on the same database value.
  After every event the model ledger is also run through the invariant's executable parts
  (conservation per commodity, the receipt-replay identity per account): a consistency check of
  the compiled definitions, which cannot fail while `led-reach-inv` is proved."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [dvergr.formal.ledger.state :as s]
            [dvergr.formal.ledger.step :as st]
            [dvergr.formal.ledger.inv :as inv]))

(def kinds {:mint 0 :grant 1 :consume 2 :return 3})
(def purposes {:room 1 :run 2 :world 3 :escrow 4 :reservation 5 :hold 6})
(def results [:committed :duplicate :conflict :refused-shape :refused-route :refused-insufficient
              :refused-unknown :refused-exists :refused-run :refused-terminal])

(defn read-fixture [f] (edn/read-string {:readers {}} (slurp f)))

(defn- amounts [fx]
  (concat (for [e (:events fx), [_ a] (get-in e [:xfer :vec])] a)
          (for [e (:events fx), [_ m] (:bal e), [_ a] m] a)))

(defn scale
  "The trace's decimal scale: the most fraction digits of any amount."
  [fx]
  (reduce max 0 (for [a (amounts fx) :when (decimal? a)]
                  (max 0 (.scale (.stripTrailingZeros ^BigDecimal a))))))

(defn coef
  "An exact decimal as a coefficient at scale s (fails if it is not exact at s)."
  [s a]
  (.toBigIntegerExact (.movePointRight (bigdec a) (int s))))

(defn- request-amount [s a] (let [c (coef s a)] (if (pos? c) c 0)))

;; an (Option Nat) as the compiled model takes it: none is nil, some x is x (ansatz >= 0.2.654)
(defn- opt [m k] (get m k))

(defn- xfer [s x]
  (s/->LedXfer (:id x) (get kinds (:kind x) 4) (:src x) (:dst x)
               (mapv (fn [[c a]] (s/->LedCoord c (request-amount s a))) (:vec x))
               (or (:actor x) 0) (opt x :eff) (opt x :posted)))

(defn- wallet [w]
  (s/->LedWallet (:id w) (get purposes (:purpose w) (if (:purpose w) 7 0)) (or (:owner w) 0) (or (:name w) 0)))

(defn- generated?
  "Kontor generated date `k` of this transfer's receipt: a transfer through the store that
  omitted it (`transfer!` fills it from its clock; the allocation path has none)."
  [e k]
  (and (= :store (:via e)) (= :xfer (:op e)) (not (contains? (:xfer e) k))))

(defn- clock
  "The transfer's clock: Kontor's reading as its receipt records it (checked by `window-diffs`);
  unused unless the transfer commits."
  [e]
  (cond (and (:rcpt e) (generated? e :eff)) (:eff (:rcpt e))
        (and (:rcpt e) (generated? e :posted)) (:posted (:rcpt e))
        :else 0))

(defn- command [s {:keys [op] :as e}]
  (case op
    :unit [3 (:unit e) (:def e)]
    :open [1 (wallet (:wallet e))]
    :xfer [0 (xfer s (:xfer e)) (clock e)]
    :alloc [2 (wallet (:wallet e)) (xfer s (:xfer e))]))

(defn- window-diffs
  "Kontor's generated dates, independently of the model: read during the call (between its start
  and the commit's transaction instant), both from one reading."
  [e]
  (let [rec (:rcpt e)]
    (concat
     (for [k [:eff :posted]
           :let [d (get rec k)]
           :when (and (generated? e k) (not (and (integer? d) (<= (:called e) d (:at e)))))]
       {:rcpt {:date k :ledger d :window [(:called e) (:at e)]}})
     (when (and (generated? e :eff) (generated? e :posted) (not= (:eff rec) (:posted rec)))
       [{:rcpt {:one-clock rec}}]))))

(defn- rcpt-diffs
  "The receipt the commit wrote against the model's receipt r."
  [s e r]
  (let [rec (:rcpt e) x (:x r)
        ledger {:kind (get kinds (:kind rec) 4) :src (:src rec) :dst (:dst rec)
                :vec (into {} (for [[c a] (:vec rec)] [c (coef s a)])) :actor (or (:actor rec) 0)
                :eff (:eff rec) :posted (:posted rec)}
        model {:kind (:kind x) :src (:src x) :dst (:dst x)
               :vec (into {} (for [h (:coords x)] [(:com h) (biginteger (:amt h))])) :actor (:actor x)
               :eff (:eff r) :posted (:posted r)}]
    (concat (window-diffs e)
            (for [k [:kind :src :dst :vec :actor :eff :posted]
                  :when (not= (get ledger k) (get model k))]
              {:rcpt {k {:ledger (get ledger k) :model (get model k)}}}))))

(def ^:private acct-kinds {:source 0 :sink 1 :wallet 2})

(defn- acct-diffs
  "The wallet row the commit wrote against the model's account with that id."
  [l e]
  (let [w (:acct e)
        m (first (filter #(= (:id w) (:id %)) (:accts l)))
        ledger {:kind (get acct-kinds (:kind w) 3) :purpose (get purposes (:purpose w) 0)
                :owner (or (:owner w) 0) :name (:name w)}
        model (when m {:kind (:kind m) :purpose (:purpose m) :owner (:owner m) :name (:name m)})]
    (when (not= ledger model) [{:acct {:id (:id w) :ledger ledger :model model}}])))

(defn- env [[tag id run? terminal?]]
  (case tag :born [0 (s/->LedEnt id run? terminal?)] :ends [1 id]))

(defn- model-bal [l a c]
  (if (= a 0) (- ((:minted l) c)) (((:bal l) a) c)))

(defn- commodities [fx]
  (set (concat (for [e (:events fx), [c _] (get-in e [:xfer :vec])] c)
               (for [e (:events fx), [_ m] (:bal e), [c _] m] c)
               (keep :unit (:events fx)))))

(defn- bal-diffs [s coms l e]
  (let [accts (set (map :id (:accts l)))]
    (concat
     (when (not= accts (set (keys (:bal e))))
       [{:accounts {:ledger (set (keys (:bal e))) :model accts}}])
     (for [a (keys (:bal e)) c coms
           :let [rec (coef s (get-in e [:bal a c] 0M)) mod (model-bal l a c)]
           :when (not= rec mod)]
       {:account a :commodity c :ledger rec :model mod}))))

(defn- inv-diffs
  "The invariant's executable parts on model ledger l, over the trace's commodities."
  [coms l]
  (concat
   (for [k coms :when (not= (inv/led-held l k) ((:minted l) k))]
     {:invariant :conserved :commodity k})
   (for [a (map :id (:accts l)) k coms
         :when (not= (+ ((inv/led-credits (:rcpts l) a) k) ((inv/led-src-term a) ((:minted l) k)))
                     (+ ((inv/led-debits (:rcpts l) a) k) (((:bal l) a) k)))]
     {:invariant :replay :account a :commodity k})))

(defn replay
  "Replay fixture `fx`; returns {:events n :compared n :scale s :diffs [...]}. A difference
  names the event index, its op and what differs."
  [fx]
  (let [s (scale fx) coms (commodities fx)]
    (loop [l s/led-init, [e & more] (:events fx), i 0, n 0, diffs []]
      (if (nil? e)
        {:events i :compared n :scale s :diffs diffs}
        (let [bad (fn [d] (conj diffs (merge {:event i :op (:op e)} d)))]
          (case (:op e)
            :env (if (#{:born :ends} (first (:env e)))
                   (recur (st/led-env-step l (env (:env e))) more (inc i) n diffs)
                   (recur l more (inc i) n (bad {:unsupported (:env e)})))
            :install (recur l more (inc i) n
                            (if (= [(:account e) (:kind e)] (if (= 0 (:account e)) [0 :source] [1 :sink]))
                              diffs (bad {:install e})))
            (:unit :open :xfer :alloc)
            (let [o (st/led-step l (command s e))
                  l' (:led o)
                  res (nth results (:res o))
                  d (concat
                     (when (not= res (:result e)) [{:result {:ledger (:result e) :model res}}])
                     (when (:status-mismatch e) [{:status-mismatch true}])
                     (when (and (= :store (:via e)) (not= :committed (:result e)) (not (true? (:unchanged e))))
                       [{:stray-write (:result e)}])
                     (when (= :committed (:result e))
                       (concat
                        (bal-diffs s coms l' e)
                        (when-not (#{true} (:view-ok e)) [{:view-ok (:view-ok e)}])
                        ;; the definition the commit left in the database (not the request's)
                        (when (and (= :unit (:op e)) (not= ((:udef l') (:unit e)) (:def (:installed e))))
                          [{:unit {:ledger (:installed e) :model ((:udef l') (:unit e))}}])
                        (when (:acct e) (acct-diffs l' e))
                        (when (:rcpt e) (rcpt-diffs s e (first (:rcpts l')))))))]
              (recur l' more (inc i) (inc n)
                     (into diffs (map #(merge {:event i :op (:op e)} %)) (concat d (inv-diffs coms l')))))
            (recur l more (inc i) n (bad {:unknown-event e}))))))))

(defn fixtures [dir]
  (sort-by #(.getName ^java.io.File %)
           (filter #(.endsWith (.getName ^java.io.File %) ".edn") (.listFiles (io/file dir)))))
