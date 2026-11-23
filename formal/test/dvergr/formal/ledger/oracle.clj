(ns dvergr.formal.ledger.oracle
  "Replays a recorded ledger fixture (oracle/*.edn, written by formal/gen's recorder) through the
  compiled model step and lists every difference.

  Encoding (state.clj): ids and commodities are already trace-local Nats in the fixture; amounts
  are exact decimals and become coefficients at the trace's scale s (the most fraction digits
  of any amount in the fixture), so 1.0M and 1.00M are one coefficient and nothing is rounded;
  a request's non-positive amount becomes 0. Dates are epoch milliseconds; a request's date is
  present only if the caller supplied it. A transfer's clock `now` is the instant Datahike stamped
  on its commit (`:at`), recorded independently of the receipt; an allocation has no clock.

  Per event: the outcome class must be the model's, and Kontor's own status must have agreed
  with what the writer committed (`:status-mismatch`); after a commit, every account's balance
  in every commodity of the trace must be the model's (the source's is -minted), the model's
  account set must be the ledger's, and `read-view` must have agreed with Kontor's balance on
  the same database value; after a unit commit, the unit's definition must be the model's. A
  receipt's dates: a date the request supplied (or, for an allocation, its effective date as the
  posted date) must equal the model's exactly; a date Kontor generated is its clock read during
  the call, so it must lie between the call's start and the commit instant (the model's `now`),
  and the two generated dates of one transfer must be the same reading. After every event the
  model ledger is also checked against the invariant's executable parts (non-vacuity of
  `led-reach-inv`): conservation per commodity and the receipt-replay identity per account."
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

(defn- command [s {:keys [op] :as e}]
  (case op
    :unit [3 (:unit e) (:def e)]
    :open [1 (wallet (:wallet e))]
    ;; the writer's clock: the commit's transaction instant (unused unless the transfer commits)
    :xfer [0 (xfer s (:xfer e)) (or (:at e) 0)]
    :alloc [2 (wallet (:wallet e)) (xfer s (:xfer e))]))

(defn- generated?
  "Kontor generated date `k` of this transfer's receipt: a transfer through the store that
  omitted it (`transfer!` fills it from its clock; the allocation path has none)."
  [e k]
  (and (= :store (:via e)) (= :xfer (:op e)) (not (contains? (:xfer e) k))))

(defn- rcpt-diffs [e r]
  (let [rec (:rcpt e) mod {:eff (:eff r) :posted (:posted r)}]
    (concat
     (for [k [:eff :posted]
           :let [m (get mod k) d (get rec k)]
           :when (if (generated? e k)
                   (not (and (= m (:at e)) (integer? d) (<= (:called e) d (:at e))))
                   (not= m d))]
       {:rcpt {:date k :ledger d :model m :window (when (generated? e k) [(:called e) (:at e)])}})
     (when (and (generated? e :eff) (generated? e :posted) (not= (:eff rec) (:posted rec)))
       [{:rcpt {:one-clock rec}}]))))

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
                     (when (= :committed (:result e))
                       (concat
                        (bal-diffs s coms l' e)
                        (when-not (#{true} (:view-ok e)) [{:view-ok (:view-ok e)}])
                        ;; the definition the commit left in the database (not the request's)
                        (when (and (= :unit (:op e)) (not= ((:udef l') (:unit e)) (:def (:installed e))))
                          [{:unit {:ledger (:installed e) :model ((:udef l') (:unit e))}}])
                        (when (:rcpt e) (rcpt-diffs e (first (:rcpts l')))))))]
              (recur l' more (inc i) (inc n)
                     (into diffs (map #(merge {:event i :op (:op e)} %)) (concat d (inv-diffs coms l')))))
            (recur l more (inc i) n (bad {:unknown-event e}))))))))

(defn fixtures [dir]
  (sort-by #(.getName ^java.io.File %)
           (filter #(.endsWith (.getName ^java.io.File %) ".edn") (.listFiles (io/file dir)))))
