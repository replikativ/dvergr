(ns dvergr.formal.ledger.oracle
  "Replays a recorded ledger fixture (oracle/*.edn, written by formal/gen's recorder) through the
  compiled model step and lists every difference.

  Encoding (state.clj): ids and commodities are already trace-local Nats in the fixture; amounts
  are exact decimals and become coefficients at the trace's scale s (the most fraction digits
  of any amount in the fixture), so 1.0M and 1.00M are one coefficient and nothing is rounded;
  a request's non-positive amount becomes 0. A request's date is present only if the caller
  supplied it; the writer's clock `now` is the receipt's generated date.

  Per event: the outcome class must be the model's; after a commit, every account's balance in
  every commodity of the trace must be the model's (the source's is -minted), the model's
  account set must be the ledger's, and `read-view` must have agreed with Kontor's balance on
  the same database value. A receipt's dates must be the model's receipt's. After every event the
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

(defn- wallet [w] (s/->LedWallet (:id w) (get purposes (:purpose w) (if (:purpose w) 7 0)) (or (:owner w) 0)))

(defn- now
  "The writer's clock for a committed transfer: the receipt's date the request omitted."
  [{:keys [xfer rcpt]}]
  (cond (not (contains? xfer :eff)) (:eff rcpt)
        (not (contains? xfer :posted)) (:posted rcpt)
        :else 0))

(defn- command [s {:keys [op] :as e}]
  (case op
    :unit [3 (:unit e)]
    :open [1 (wallet (:wallet e))]
    :xfer [0 (xfer s (:xfer e)) (or (now e) 0)]
    :alloc [2 (wallet (:wallet e)) (xfer s (:xfer e)) (or (now e) 0)]))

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
                     (when (= :committed (:result e))
                       (concat
                        (bal-diffs s coms l' e)
                        (when-not (#{true} (:view-ok e)) [{:view-ok (:view-ok e)}])
                        (when (:rcpt e)
                          (let [r (first (:rcpts l'))]
                            (when (not= [(:eff r) (:posted r)] [(:eff (:rcpt e)) (:posted (:rcpt e))])
                              [{:rcpt {:ledger (:rcpt e) :model [(:eff r) (:posted r)]}}]))))))]
              (recur l' more (inc i) (inc n)
                     (into diffs (map #(merge {:event i :op (:op e)} %)) (concat d (inv-diffs coms l')))))
            (recur l more (inc i) n (bad {:unknown-event e}))))))))

(defn fixtures [dir]
  (sort-by #(.getName ^java.io.File %)
           (filter #(.endsWith (.getName ^java.io.File %) ".edn") (.listFiles (io/file dir)))))
