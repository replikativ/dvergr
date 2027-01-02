(ns dvergr.formal.ledger.oracle
  "Replays a recorded ledger fixture (oracle/*.edn, written by formal/gen's recorder) through the
  compiled model step and lists every difference.

  Encoding (state.clj): ids and commodities are already trace-local Nats in the fixture; amounts
  are exact decimals and become coefficients at the trace's scale s (the most fraction digits
  of any amount in the fixture), so 1.0M and 1.00M are one coefficient and nothing is rounded;
  a request's non-positive amount becomes 0. Dates are epoch milliseconds; a request's date is
  present only if the caller supplied it. An allocation has no clock. A transfer's clock `now` is
  Kontor's reading as the receipt records it, admitted only after the window check below.

  Per event (and per store call inside a dispatch-accounting event, `nested-diffs`): the outcome
  class must be the model's, and Kontor's own status must have agreed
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
            [dvergr.formal.ledger.inv :as inv]
            [dvergr.formal.ledger.sys :as sys]
            [dvergr.formal.ledger.target :as tgt]
            [dvergr.formal.ledger.target-seal :as tseal]))

(def kinds {:mint 0 :grant 1 :consume 2 :return 3})
(def purposes {:room 1 :run 2 :world 3 :escrow 4 :reservation 5 :hold 6})
(def results [:committed :duplicate :conflict :refused-shape :refused-route :refused-insufficient
              :refused-unknown :refused-exists :refused-run :refused-terminal])

;; 0b's outcome codes beyond 0a's (sys.clj)
(def sys-results (into results [:nothing :refused-caller :unreached :refused-sealed :refused-phase
                                 :refused-custody :refused-stopping]))
(def slots {:reserve 0 :admission 1 :hold 2 :release 3 :forfeit 4 :settle 5})
(def acks {:yes 0 :lost 1 :none 2})

(defn read-fixture [f] (edn/read-string {:readers {}} (slurp f)))

(defn- amounts [fx]
  (concat (for [e (:events fx), [_ a] (get-in e [:xfer :vec])] a)
          (for [e (:events fx), [_ m] (:bal e), [_ a] m] a)
          (for [e (:events fx), [_ x] (concat (:cmds e) (:pends e)), [_ a] (:vec x)] a)
          (for [e (:events fx), k [:cost :has] :when (get e k)] (get e k))))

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
  omitted it. Run allocations alone default the posting date to the effective date."
  [e k]
  (and (= :store (:via e))
       (or (= :xfer (:op e)) (and (= :alloc (:op e)) (= :reservation (get-in e [:wallet :purpose]))))
       (not (contains? (:xfer e) k))))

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
  "The receipt the commit wrote against the model's receipt r (on keys `ks`, all by default)."
  ([s e r] (rcpt-diffs s e r [:kind :src :dst :vec :actor :eff :posted]))
  ([s e r ks]
  (let [rec (:rcpt e) x (:x r)
        ledger {:kind (get kinds (:kind rec) 4) :src (:src rec) :dst (:dst rec)
                :vec (into {} (for [[c a] (:vec rec)] [c (coef s a)])) :actor (or (:actor rec) 0)
                :eff (:eff rec) :posted (:posted rec)}
        model {:kind (:kind x) :src (:src x) :dst (:dst x)
               :vec (into {} (for [h (:coords x)] [(:com h) (biginteger (:amt h))])) :actor (:actor x)
               :eff (:eff r) :posted (:posted r)}]
    (concat (window-diffs e)
            (for [k ks
                  :when (not= (get ledger k) (get model k))]
              {:rcpt {k {:ledger (get ledger k) :model (get model k)}}})))))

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

(defn- env-cmd [[tag id run? terminal?]]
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

(defn- pend [s [slot x]] (sys/->LedPend (slots slot) (xfer s x) 0))

(defn- sys-command
  "A recorded dispatch-accounting event as the model's command; `nested` are its store calls."
  [s e nested]
  (let [commit (last (filter #(= :committed (:result %)) nested))
        now (or (some-> commit clock) 0)]
    (case (:cmd e)
      :call [1 (:owner e) (:call e)]
      ;; a record without a reservation (admission only, a zero bound) gets a name that is never an
      ;; account, so its refund entry names nothing the ledger holds
      :reserve [2 (sys/->LedDisp (:disp e) (:owner e) (:call e) (:payer e) (or (:resv e) (+ 1000000 (:disp e)))
                                 (mapv #(pend s %) (:cmds e)) false false)]
      :admit [3 (:disp e) (xfer s (:xfer e))]
      :plan [4 (:disp e) (or (:hold e) 0) (mapv #(pend s %) (:pends e))]
      :submit [5 (:disp e) (slots (:slot e)) now (acks (:ack e))]
      :settle [6 (:disp e)]
      :exit [7 (:owner e) (:call e)]
      :seal [8 (:owner e)]
      :charge [9 (:w e) (:hold e) (:u e) (:id e) (:did e) (request-amount s (:cost e)) (request-amount s (:has e))
               (boolean (:gaveup e)) now]
      :return-all [10 (:w e) (:to e) (:rid e) (some-> (first (filter #(= :xfer (:op %)) nested)) :xfer :eff) now])))

(defn- concurrent?
  "Another commit landed while store call c ran (after its start, before its return): its store
  can have changed for that reason alone."
  [evs c]
  (some #(and (:at %) (<= (:called c) (:at %))) (take (::ix c) evs)))

(defn- nested-diffs
  "0a's per-call checks for each store call inside a dispatch-accounting event: Kontor's status
  agreed with the writer; a call that committed nothing left the store as it was (unless another
  commit landed while it ran); a commit's receipt is the model's receipt of that id (kind, source,
  destination, vector, actor; and its dates, except a charge's draw, whose clock reading the
  model shares with the debit's) and `read-view` agreed with Kontor."
  [s evs e nested l']
  (let [last-commit (last (filter #(= :committed (:result %)) nested))]
    (mapcat
     (fn [n]
       (let [tag (fn [d] (assoc d :call (::ix n)))]
         (map tag
              (concat
               (when (:status-mismatch n) [{:status-mismatch true}])
               (when (and (not= :committed (:result n)) (not (true? (:unchanged n))) (not (concurrent? evs n)))
                 [{:stray-write (:result n)}])
               (when (= :committed (:result n))
                 (concat
                  (when-not (#{true} (:view-ok n)) [{:view-ok (:view-ok n)}])
                  (when (:rcpt n)
                    (if-let [r (first (filter #(= (:id (:xfer n)) (:id (:x %))) (:rcpts l')))]
                      (rcpt-diffs s n r (if (and (= :charge (:cmd e)) (not= n last-commit))
                                          [:kind :src :dst :vec :actor]
                                          [:kind :src :dst :vec :actor :eff :posted]))
                      [{:rcpt {:id (:id (:xfer n)) :model :absent}}]))))))))
     nested)))

(defn- sys-diffs
  "The model's step for event e against what its store calls recorded."
  [s coms evs e nested res l l']
  (let [stores (filter #(#{:xfer :alloc} (:op %)) nested)
        commits (filter #(and (= :committed (:result %)) (#{:xfer :alloc} (:op %))) nested)
        last-commit (last commits)]
    (concat
     ;; the caller layer's own steps happened in the code: the model must take them
     (when (and (#{:call :reserve :admit :plan :settle :exit :seal} (:cmd e)) (not= res :committed))
       [{:sys {:cmd (:cmd e) :model res}}])
     ;; a submission: the store's outcome is the model's (or it never reached the store)
     (when (= :submit (:cmd e))
       (if (= :none (:ack e))
         (when (not= res :unreached) [{:sys {:submit :unreached :model res}}])
         (let [r (:result (last stores))]
           (when (not= r res) [{:sys {:submit r :model res}}]))))
     ;; a return: what the store did, or nothing to write
     (when (= :return-all (:cmd e))
       (let [r (if (seq stores) (:result (last stores)) :nothing)]
         (when (not= r res) [{:sys {:return-all r :model res}}])))
     ;; a charge: refused when the code threw, else committed or a replay
     (when (= :charge (:cmd e))
       (when (not= (boolean (:gaveup e)) (not (#{:committed :duplicate} res)))
         [{:sys {:charge (:gaveup e) :model res}}]))
     ;; every store commit inside the event is a receipt of the model's step
     (when (not= (count commits) (- (count (:rcpts l')) (count (:rcpts l))))
       [{:sys {:commits (count commits) :model (- (count (:rcpts l')) (count (:rcpts l)))}}])
     (when last-commit (bal-diffs s coms l' last-commit))
     (nested-diffs s evs e nested l'))))

(defn- reorder
  "A dispatch-accounting event takes effect at its last store call: replay it there, after the
  writes other callers (or concurrent events) made while it ran."
  [evs]
  (let [v (vec evs)
        last-in (reduce (fn [m [i e]] (if (:in e) (assoc m (:in e) i) m)) {} (map-indexed vector v))
        moved (set (keep (fn [e] (when (and (= :sys (:op e)) (last-in (:n e))) (:n e))) v))
        sys-of (into {} (keep (fn [e] (when (= :sys (:op e)) [(:n e) e]))) v)]
    (vec (mapcat (fn [[i e]]
                   (cond
                     (and (= :sys (:op e)) (moved (:n e))) []
                     (and (:in e) (= i (last-in (:in e)))) [e (sys-of (:in e))]
                     :else [e]))
                 (map-indexed vector v)))))

;; ---------------------------------------------------------------------------
;; The models a fixture replays through: the baseline caller layer (`sys.clj`) or the TARGET
;; (`target.clj`, the fix). Both run the same ledger and dispatch steps (the target's `base`
;; command wraps the baseline's); only the target has the fix's own events (`:op :tgt`).

(def baseline
  {:name :baseline
   :init sys/sys-init
   :step (fn [y c] (let [o (sys/sys-step y c)] [(:sys o) (:res o)]))
   :led :led
   :env (fn [y e] (sys/sys-set-led y (st/led-env-step (:led y) e)))})

(def ledger-states {:recovering 0 :open 1 :stopping 2 :stopped 3})

(defn target-init
  "The target's state when a recording starts: its ledger admitted (booted with the Room root
  `root`, recovered, open)."
  [root]
  (reduce (fn [t c] (:tgt (tgt/tgt-step t c))) tgt/tgt-init [[8 0 root] [8 1 0]]))

(def target
  {:name :target
   :init (target-init 0)
   :step (fn [t c] (let [o (tgt/tgt-step t [0 c])] [(:tgt o) (:res o)]))
   :led #(:led (:sys %))
   :env (fn [t e] (tgt/tgt-with-sys t (sys/sys-set-led (:sys t) (st/led-env-step (:led (:sys t)) e))))})

;; The target's own events, as the recorder logs them (gen/.../record.clj):
;;   :fund {w to result}     open-wallet!: custody of a new wallet refunding to `to`
;;   :acquire {w kind subj result}, :release {w kind subj}   a lease around a caller's command
;;   :close {w owner}        close-wallet! (owner true: its owner lease ends) or request-close!
;;   :seal {w result now dest dtx legs}   one seal attempt of the close worker or of recovery
;;   :crash {}               the process's custody is gone (reset, a stopped ledger)
;;   :ledger {to root}       a lifecycle transition (boot admitting Room root `root`, recovered,
;;                           drain, stop)
;;   :recover {ws}           recovery's selection: the wallets it seals, leaves first
;; each with `:leases`, the process's lease table right after it: [[w state [[kind subj] …]] …].
(def lease-kinds {:owner 0 :funding 1 :child 2 :dispatch 3 :scope 4 :debit 5 :admission 6})
(def phases {:open 0 :closing 1 :sealing 2})

(defn- tgt-commands
  "The TargetCmd steps of a target event."
  [e]
  (case (:cmd e)
    :fund [[1 (:w e) (:to e)]]
    :acquire [[7 (:w e) (lease-kinds (:kind e)) (or (:subj e) 0)]]
    :release [[2 (:w e) (lease-kinds (:kind e)) (or (:subj e) 0)]]
    :close (if (:owner e) [[2 (:w e) 0 0] [3 (:w e)]] [[3 (:w e)]])
    :seal (cond (= :retry (:result e)) []
                (= :recovery (:exit e)) [[6 (:w e)] [4 (:w e) 0]]
                :else [[4 (:w e) 0]])
    :crash [[5]]
    :ledger [[8 (ledger-states (:to e)) (or (:root e) 0)]]
    :acquire-dispatch []
    :recover (vec (for [w (:ws e)] [6 w]))))

(defn- custody? [t w] (boolean (tgt/tgt-in-custody t w)))

(defn- lease-diffs
  "The process's lease table and phases after event e against the model's: every lease on a
  wallet in custody (a Room root has none), and each wallet's phase."
  [t e]
  (when-let [real (:leases e)]
    (let [r-leases (frequencies (for [[w _ ls] real, [k s] ls] [w (lease-kinds k) (or s 0)]))
          m-leases (frequencies (for [l (:leases t) :when (custody? t (:w l))] [(:w l) (:kind l) (:subj l)]))
          ;; a close request of a wallet sealed already makes a sealing entry; its worker finds the
          ;; seal (a duplicate): sealing in the process is the model's sealed
          r-phase (into {} (for [[w st _] real
                                 :let [p (phases st)]]
                             [w (if (and (= 2 p) (= 3 (tgt/tgt-phase t w))) 3 p)]))
          m-phase (fn [w] (tgt/tgt-phase t w))
          busy (for [l (concat (:phases t)) :let [w (:w l)]
                     :when (and (custody? t w) (#{1 2} (m-phase w)))] w)]
      (concat
       (when (not= r-leases m-leases) [{:leases {:process r-leases :model m-leases}}])
       (for [[w p] r-phase :when (not= p (m-phase w))] {:phase {:wallet w :process p :model (m-phase w)}})
       (for [w (distinct busy) :when (not (contains? r-phase w))]
         {:phase {:wallet w :process :none :model (m-phase w)}})))))

(defn- model-refund [t id]
  (let [d (tgt/led-dest (:edges t) id) p (tgt/led-dest (:par (:sys t)) id)]
    (cond (pos? d) d (pos? p) p :else nil)))

(defn- leg [x] {:kind (:kind x) :src (:src x) :dst (:dst x) :vec (:vec x)})

(defn- seal-diffs
  "A seal attempt: the outcome, the legs the ledger committed (the recorded transfers of its
  transaction) against the model's, that they are only consumes into the sink and the return to
  the wallet's refund destination (`led-legs-ok`), and that destination."
  [s t t' res e legs]
  (let [w (:w e) l (:led (:sys t)) l' (:led (:sys t'))
        new-rcpts (drop-last (count (:rcpts l)) (:rcpts l'))
        model-legs (frequencies (for [r new-rcpts :let [x (:x r)]]
                                  {:kind ({0 :mint 1 :grant 2 :consume 3 :return} (:kind x)) :src (:src x) :dst (:dst x)
                                   :vec (into {} (for [h (:coords x)] [(:com h) (biginteger (:amt h))]))}))
        real-legs (frequencies (for [x legs]
                                 (assoc (leg (:rcpt x)) :vec (into {} (for [[c a] (:vec (:rcpt x))] [c (coef s a)])))))
        expect ({:committed :committed :duplicate :duplicate :absent :committed} (:result e) :refused-sealed)]
    (concat
     (when (not= expect res) [{:seal {:wallet w :process (:result e) :model res}}])
     (when (= :committed res)
       (concat
        (when (not= real-legs model-legs) [{:seal-legs {:process real-legs :model model-legs}}])
        (when-not (tseal/led-legs-ok w (tgt/tgt-dest t w) (tgt/tgt-seal-cmds t w (or (:now e) 0)))
          [{:seal-legs :not-own}])
        (when (and (:dest e) (not= (:dest e) (tgt/tgt-dest t w)))
          [{:seal-dest {:process (:dest e) :model (tgt/tgt-dest t w)}}]))))))

(defn- dispatch-step
  "An atomic reservation is an open and a frozen submit at one serialization
  point. Keep the submit's acknowledgement state even on refusal, but discard
  the tentative account unless the transfer commits. Historical traces have
  a separate open. LedCmd.alloc remains specific to live Runs."
  [{:keys [step led name]} s y e cmd nested]
  (if-let [a (when (and (= :submit (:cmd e)) (= :reserve (:slot e)))
               (first (filter #(= :alloc (:op %)) nested)))]
    (let [w (:wallet a) x (:xfer a)
          state (if (= name :target) (:sys y) y)
          record (first (filter #(= (:disp e) (:id %)) (:disps state)))
          frozen (first (filter #(= (slots :reserve) (:slot %)) (:cmds record)))
          [opened o] (step y [0 [1 (wallet w)]])
          [submitted r] (step opened cmd)
          res (nth sys-results r)
          committed? (= :committed res)
          valid? (and (= 1 (count nested)) (= :reservation (:purpose w)) (nil? (:owner w))
                      (= (:x frozen) (xfer s x)) (= :grant (:kind x))
                      (= (:id w) (:dst x) (:resv record)) (= (:refund-to w) (:src x) (:payer record))
                      (= committed? (some? (:acct a)))
                      (or (not committed?) (= w (dissoc (:acct a) :kind)))
                      (= (if (= res :duplicate) :duplicate :committed) (nth sys-results o)))
          y' (cond
               committed? submitted
               (= name :target) (tgt/tgt-with-sys submitted (sys/sys-set-led (:sys submitted) (led y)))
               :else (sys/sys-set-led submitted (led y)))]
      [y' r (concat (when-not valid? [{:reservation {:wallet w :grant x :open (nth sys-results o)}}])
                    (when (:acct a) (acct-diffs (led y') a)))])
    (step y cmd)))

(defn replay
  "Replay fixture `fx` through `model` (`baseline` by default, or `target`); returns
  {:events n :compared n :scale s :diffs [...]}. A difference names the event index, its op
  and what differs. Store calls made inside a dispatch-accounting event (`:in`) are not
  replayed on their own: the event is, and they are checked against it. The baseline skips the
  target's own events (the fix's lease table is not its state); the ledger writes they cause
  are recorded as ledger events and replay as such. The target replays a seal's transfers as
  the seal (the recorded transfers of the seal's transaction, `:dtx`, are compared with it)."
  ([fx] (replay fx baseline))
  ([fx {:keys [step led env] :as model}]
  (let [s (scale fx) coms (commodities fx)
        ;; a recording on the fix carries its ledger's admission (`:ledger` events): the target starts
        ;; stopped; one without (before the fix) starts admitted and open
        boots? (some #(and (= :tgt (:op %)) (= :ledger (:cmd %))) (:events fx))
        model (cond-> model
                (and (= :target (:name model)) boots?) (assoc :init tgt/tgt-init)
                (and (= :target (:name model)) (not boots?) (:root fx)) (assoc :init (target-init (:root fx))))
        orig (vec (map-indexed (fn [i e] (assoc e ::ix i)) (:events fx)))
        evs (reorder orig)
        nested-of (group-by :in (filter :in evs))
        tgt? (= :target (:name model))
        seal-txs (if tgt? (set (keep #(when (and (= :tgt (:op %)) (= :seal (:cmd %))) (:dtx %)) evs)) #{})
        legs-of (group-by :dtx (filter #(and (= :conn (:via %)) (seal-txs (:dtx %))) evs))]
    (loop [y (:init model), [e & more] evs, i 0, n 0, diffs []]
      (if (nil? e)
        {:events i :compared n :scale s :diffs diffs :final y}
        (let [bad (fn [d] (conj diffs (merge {:event i :op (:op e)} d)))
              l (led y)]
          (cond
            (:in e) (recur y more (inc i) n diffs)
            (and (= :conn (:via e)) (seal-txs (:dtx e))) (recur y more (inc i) n diffs)
            (= :tgt (:op e))
            (if-not tgt?
              (recur y more (inc i) n diffs)
              (let [[y' ress off] (reduce (fn [[t rs off] c]
                                            (let [o (tgt/tgt-step t c)]
                                              [(:tgt o) (conj rs (nth sys-results (:res o)))
                                               (cond-> off (not (tgt/tgt-enabled t c)) (conj c))]))
                                          [y [] []] (tgt-commands e))
                    res (last ress)
                    d (concat
                       (for [c off] {:not-enabled c})
                       (when (and (= :seal (:cmd e)) (= :retry (:result e))
                                  (= 0 (:res (tgt/tgt-step y [4 (:w e) 0]))))
                         [{:seal {:wallet (:w e) :process :retry :model :committed}}])
                       (case (:cmd e)
                         (:fund :acquire) (when (not= (:result e) res) [{:result {:process (:result e) :model res}}])
                         :seal (seal-diffs s y y' res e (get legs-of (:dtx e)))
                         nil)
                       (when-let [lg (last (get legs-of (:dtx e)))] (when (= :seal (:cmd e)) (bal-diffs s coms (led y') lg)))
                       (lease-diffs y' e))]
                (recur y' more (inc i) (inc n)
                       (into diffs (map #(merge {:event i :op :tgt :cmd (:cmd e)} %)) (concat d (inv-diffs coms (led y')))))))
            (= :env (:op e))
            (if (#{:born :ends} (first (:env e)))
              (recur (env y (env-cmd (:env e))) more (inc i) n diffs)
              (recur y more (inc i) n (bad {:unsupported (:env e)})))
            (= :install (:op e))
            (recur y more (inc i) n
                   (if (= [(:account e) (:kind e)] (if (= 0 (:account e)) [0 :source] [1 :sink]))
                     diffs (bad {:install e})))
            (= :mark (:op e))
            ;; a marker outside a dispatch event (a settlement's excess debit that found nothing):
            ;; not a model step; Kontor's answer only
            (recur y more (inc i) n
                   (if (#{:committed :duplicate} (:result e)) diffs (bad {:mark (:result e)})))
            (= :sys (:op e))
            (let [nested (get nested-of (:n e))
                  cmd (sys-command s e nested)
                  [y' r grant-diffs] (dispatch-step model s y e cmd nested)
                  res (nth sys-results r)
                  d (concat
                     grant-diffs
                     (sys-diffs s coms orig e nested res l (led y'))
                     (when (and tgt? (not (tgt/tgt-enabled y [0 cmd]))) [{:not-enabled (:cmd e)}])
                     ;; a capped debit that found nothing: its zero outcome, as the ledger's marker
                     (when (and tgt? (= :charge (:cmd e)))
                       (let [marked (set (keep #(when (and (= :mark (:op %)) (= :committed (:result %))) (:mark %)) nested))
                             zeros (set (:zeros (:life y')))
                             new-zero (when (and (contains? zeros (:id e)) (not (contains? (set (:zeros (:life y))) (:id e)))) (:id e))]
                         (when (not= marked (if new-zero #{new-zero} #{}))
                           [{:zero-outcome {:ledger marked :model new-zero}}]))))]
              (recur y' more (inc i) (inc n)
                     (into diffs (map #(merge {:event i :op :sys :cmd (:cmd e)} %)) (concat d (inv-diffs coms (led y'))))))
            (#{:unit :open :xfer :alloc} (:op e))
            (let [[y' r] (step y [0 (command s e)])
                  l' (led y')
                  res (nth sys-results r)
                  d (concat
                     (when (and tgt? (not (tgt/tgt-enabled y [0 [0 (command s e)]]))) [{:not-enabled (:op e)}])
                     (when (not= res (:result e)) [{:result {:ledger (:result e) :model res}}])
                     (when (:status-mismatch e) [{:status-mismatch true}])
                     (when (and (= :store (:via e)) (not= :committed (:result e)) (not (true? (:unchanged e)))
                                (not (concurrent? orig e)))
                       [{:stray-write (:result e)}])
                     (when (= :committed (:result e))
                       (concat
                        (bal-diffs s coms l' e)
                        (when-not (#{true} (:view-ok e)) [{:view-ok (:view-ok e)}])
                        ;; the definition the commit left in the database (not the request's)
                        (when (and (= :unit (:op e)) (not= ((:udef l') (:unit e)) (:def (:installed e))))
                          [{:unit {:ledger (:installed e) :model ((:udef l') (:unit e))}}])
                        (when (:acct e) (acct-diffs l' e))
                        ;; the refund edge written with the account: a closable wallet's from its
                        ;; custody (`fund`), a reservation's its payer
                        (when (and tgt? (:acct e) (contains? (:acct e) :refund-to)
                                   (model-refund y' (get-in e [:acct :id]))
                                   (not= (:refund-to (:acct e)) (model-refund y' (get-in e [:acct :id]))))
                          [{:refund-to {:ledger (:refund-to (:acct e)) :model (model-refund y' (get-in e [:acct :id]))}}])
                        (when (:rcpt e) (rcpt-diffs s e (first (:rcpts l')))))))]
              (recur y' more (inc i) (inc n)
                     (into diffs (map #(merge {:event i :op (:op e)} %)) (concat d (inv-diffs coms l')))))
            :else (recur y more (inc i) n (bad {:unknown-event e})))))))))

(defn fixtures [dir]
  (sort-by #(.getName ^java.io.File %)
           (filter #(.endsWith (.getName ^java.io.File %) ".edn") (.listFiles (io/file dir)))))
