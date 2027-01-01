(ns dvergr.formal.ledger.oracle-test
  "The recorded fixtures replay through the model with no difference (formal/README.md, \"The
  oracle\"). Each fixture is one physical ledger (one Room store, the unbranched main branch)."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.formal.ledger.oracle :as o]
            [dvergr.formal.ledger.target :as tgt]))

(def dir
  "Recordings made before the ledger fix (dvergr 637a052a/0732027e): history, replayed against
  the baseline model."
  "test/dvergr/formal/ledger/oracle/pre-fix")
(def post-dir
  "Recordings made on the ledger fix: replayed against the TARGET model (and, its own lease events
  skipped, against the baseline)."
  "test/dvergr/formal/ledger/oracle/post-fix")

(deftest post-fix-fixtures-replay
  (is (= 33 (count (o/fixtures post-dir))) "every post-fix fixture is replayed")
  (doseq [f (o/fixtures post-dir)
          :let [fx (o/read-fixture f)]]
    (testing (.getName f)
      (let [r (o/replay fx o/target)]
        (is (pos? (:compared r)))
        (is (= [] (:diffs r)) "against the target"))
      (is (= [] (:diffs (o/replay fx o/baseline))) "against the baseline"))))

(deftest ledger-only-fixtures-replay-against-the-target
  (testing "a pre-fix fixture without caller-layer events replays through the target's base step too"
    (let [fs (for [f (o/fixtures dir) :let [fx (o/read-fixture f)]
                   :when (not-any? #(= :sys (:op %)) (:events fx))]
               [f fx])]
      (is (= 8 (count fs)))
      (doseq [[f fx] fs]
        (testing (.getName f)
          (is (= [] (:diffs (o/replay fx o/target)))))))))

(deftest fixtures-replay
  (let [fs (o/fixtures dir)]
    (is (= 33 (count fs)) "every pre-fix fixture is replayed")
    (doseq [f fs
            :let [fx (o/read-fixture f) r (o/replay fx)]]
      (testing (.getName f)
        (is (= :db (get-in fx [:ledger :branch])) "the route writes the unbranched ledger")
        (is (pos? (:compared r)))
        (is (= [] (:diffs r)))))))

(deftest refusals-occur
  (testing "the intended refusals are reachable: every outcome class appears in some fixture"
    (let [seen (set (for [f (o/fixtures dir), e (:events (o/read-fixture f)) :when (:result e)] (:result e)))]
      (is (= (set o/results) seen)))))

;; ---------------------------------------------------------------------------
;; The cases the review asked for are recorded, and the oracle's checks can fail

(defn- fixture [n] (o/read-fixture (str dir "/" n ".edn")))

(defn- opened-before?
  "In fixture fx, a committed allocation into a wallet a committed :open had already added."
  [fx]
  (loop [[e & more] (:events fx), opened #{}]
    (cond (nil? e) false
          (and (= :alloc (:op e)) (= :committed (:result e)) (opened (:id (:wallet e)))) true
          :else (recur more (cond-> opened (and (= :open (:op e)) (= :committed (:result e)))
                                  (conj (:id (:wallet e))))))))

(deftest review-cases-recorded
  (let [evs (for [f (o/fixtures dir), e (:events (o/read-fixture f))] e)
        has? (fn [pred] (boolean (some pred evs)))]
    (testing "the fork route's replays"
      (is (has? #(and (= :fork (:route %)) (= :xfer (:op %)) (= :duplicate (:result %)))))
      (is (has? #(and (= :fork (:route %)) (= :xfer (:op %)) (= :conflict (:result %))))))
    (testing "allocations: a conflicting replay, a missing date, an identical existing wallet"
      (is (has? #(and (= :alloc (:op %)) (= :conflict (:result %)))))
      (is (has? #(and (= :alloc (:op %)) (= :refused-shape (:result %)) (not (contains? (:xfer %) :eff)))))
      (is (opened-before? (fixture "neg-allocations"))))
    (testing "the allocation replay's wallet checks: missing, another purpose, another owner"
      (let [as (filter #(= :alloc (:op %)) (:events (fixture "neg-allocations")))]
        (is (some #(= :refused-route (:result %)) as))
        (is (some #(and (= :conflict (:result %)) (= :world (:purpose (:wallet %)))) as))
        (is (some #(and (= :conflict (:result %)) (not= (:id (:wallet %)) (:owner (:wallet %)))) as))))
    (testing "a new wallet whose owner is unknown"
      (let [os (filter #(= :open (:op %)) (:events (fixture "neg-accounts")))
            opened (set (keep #(when (= :committed (:result %)) (:id (:wallet %))) os))]
        (is (some #(and (= :refused-unknown (:result %)) (not (opened (:id (:wallet %))))) os))))
    (testing "a unit redefined while unused, refused once used"
      (let [us (filter #(and (= :unit (:op %)) (= :store (:via %))) (:events (fixture "units")))]
        (is (some #(and (= :committed (:result %)) (= 2 (:precision %))) us))
        (is (some #(= :refused-exists (:result %)) us))))
    (testing "audited transfers: an actor, committed and replayed"
      (is (has? #(and (= :xfer (:op %)) (= :committed (:result %)) (some? (:actor (:xfer %))))))
      (is (has? #(and (= :xfer (:op %)) (= :duplicate (:result %)) (some? (:actor (:xfer %)))))))
    (testing "a transfer whose dates Kontor's clock filled in"
      (is (has? #(and (= :store (:via %)) (= :xfer (:op %)) (= :committed (:result %))
                      (not (contains? (:xfer %) :eff)) (not (contains? (:xfer %) :posted))))))))

(defn- first-index [fx pred] (first (keep-indexed (fn [i e] (when (pred e) i)) (:events fx))))

(deftest checks-bite
  (let [fx (fixture "actors")
        gen (first-index fx #(and (= :store (:via %)) (= :xfer (:op %)) (= :committed (:result %))
                                  (not (contains? (:xfer %) :eff))))
        e (get-in fx [:events gen])]
    (testing "a generated date outside the call's window, or two generated dates that differ"
      (is (seq (:diffs (o/replay (assoc-in fx [:events gen :rcpt :eff] (dec (:called e)))))))
      (is (seq (:diffs (o/replay (assoc-in fx [:events gen :rcpt :posted] (inc (:at e)))))))
      (is (seq (:diffs (o/replay (update-in fx [:events gen :rcpt :posted] dec))))))
    (testing "Kontor's status disagreeing with the writer"
      (is (seq (:diffs (o/replay (assoc-in fx [:events gen :status-mismatch] true))))))
    (testing "the receipt's kind and actor as the commit wrote them"
      (is (seq (:diffs (o/replay (assoc-in fx [:events gen :rcpt :kind] :grant)))))
      (is (seq (:diffs (o/replay (update-in fx [:events gen :rcpt :actor] (fnil inc 0)))))))
    (testing "a call that committed nothing but changed the store"
      (let [j (first-index fx #(and (= :store (:via %)) (= :duplicate (:result %))))]
        (is (seq (:diffs (o/replay (assoc-in fx [:events j :unchanged] false))))))))
  (let [fx (fixture "neg-accounts")
        i (first-index fx #(and (= :store (:via %)) (= :open (:op %)) (= :committed (:result %))))]
    (testing "the wallet row as the commit wrote it"
      (is (seq (:diffs (o/replay (assoc-in fx [:events i :acct :owner] 99)))))
      (is (seq (:diffs (o/replay (update-in fx [:events i :acct :name] inc)))))))
  (let [fx (fixture "neg-allocations")
        i (first-index fx #(and (= :alloc (:op %)) (= :committed (:result %))))]
    (testing "an allocation's posted date is its effective date"
      (is (seq (:diffs (o/replay (update-in fx [:events i :rcpt :posted] inc)))))))
  (let [fx (fixture "units")
        i (first-index fx #(and (= :unit (:op %)) (= :store (:via %)) (= :committed (:result %))))]
    (testing "the unit definition the commit left"
      (is (seq (:diffs (o/replay (update-in fx [:events i :installed :def] inc)))))))
  (let [fx (fixture "hold-strand")
        i (first-index fx #(and (:in %) (= :committed (:result %)) (:rcpt %)))]
    (testing "a store call inside a dispatch-accounting event: its receipt, status and view"
      (is (empty? (:diffs (o/replay fx))))
      (is (seq (:diffs (o/replay (assoc-in fx [:events i :rcpt :kind] :mint)))))
      (is (seq (:diffs (o/replay (update-in fx [:events i :rcpt :actor] (fnil inc 0))))))
      (is (seq (:diffs (o/replay (assoc-in fx [:events i :status-mismatch] true)))))
      (is (seq (:diffs (o/replay (assoc-in fx [:events i :view-ok] false)))))))
  (let [[fx j] (first (for [f (o/fixtures dir)
                            :let [fx (o/read-fixture f)
                                  j (first-index fx #(and (:in %) (not= :committed (:result %)) (true? (:unchanged %))))]
                            :when j]
                        [fx j]))]
    (testing "a store call inside a dispatch-accounting event that committed nothing but changed the store"
      (is j)
      (is (seq (:diffs (o/replay (assoc-in fx [:events j :unchanged] false))))))))

;; ---------------------------------------------------------------------------
;; Stage 0b: the dispatch-accounting fixtures and the two findings

(defn- sys-events [n] (filter #(= :sys (:op %)) (:events (fixture n))))

(defn- final-bal
  "Each account's balance after the fixture's last commit (the store's own record)."
  [n]
  (:bal (last (filter :bal (:events (fixture n))))))

(deftest stage0b-cases-recorded
  (let [evs (for [f (o/fixtures dir), e (:events (o/read-fixture f)) :when (= :sys (:op e))] e)
        cmds (set (map :cmd evs))]
    (testing "every caller-layer step occurs in some fixture"
      (is (= #{:call :reserve :admit :plan :submit :settle :exit :seal :charge :return-all} cmds)))
    (testing "a submission acknowledged, lost after the store, and failing before it"
      (is (= #{:yes :lost :none} (set (keep :ack evs))))))
  (testing "refused-reserve: Kontor refuses the reservation for insufficient balance, an acknowledged answer"
    (let [evs (:events (fixture "refused-reserve"))
          sub (first (filter #(and (= :sys (:op %)) (= :submit (:cmd %))) evs))]
      (is (= :yes (:ack sub)))
      (is (some #(and (= (:n sub) (:in %)) (= :refused-insufficient (:result %))) evs))
      (is (some #(and (= :sys (:op %)) (= :settle (:cmd %))) evs))))
  (testing "hold-strand: after the Run's return its hold still holds what the charge did not draw"
    (let [sys (sys-events "hold-strand")
          hold (:hold (first (filter #(= :plan (:cmd %)) sys)))]
      (is (some #(= :return-all (:cmd %)) sys))
      (is (pos? (get-in (final-bal "hold-strand") [hold 0] 0M)))))
  (testing "late-release: a release lands in the fork wallet after the fork's return ran"
    (let [evs (:events (fixture "late-release"))
          ret (first (keep-indexed (fn [i e] (when (and (= :sys (:op e)) (= :return-all (:cmd e))) [i (:w e)])) evs))
          [i w] ret]
      (is ret)
      (is (some #(and (= :committed (:result %)) (= w (get-in % [:xfer :dst])) (= :return (get-in % [:xfer :kind])))
                (drop (inc i) evs)))
      (is (pos? (get-in (final-bal "late-release") [w 0] 0M))))))

;; ---------------------------------------------------------------------------
;; The fix check: the findings re-recorded on the fixed code end with every closable wallet
;; sealed and nothing stranded in it or its reservations (the target's final state), each by the
;; path it was written for

(defn- post-fixture [n] (o/read-fixture (str post-dir "/" n ".edn")))
(defn- tgt-events [fx cmd] (filter #(and (= :tgt (:op %)) (= cmd (:cmd %))) (:events fx)))

(deftest atomic-reservation-replay
  ;; Coalesce the historical open and submit. The lost ACK must replay as
  ;; a duplicate. A refused submit must leave no wallet for the final seal.
  (doseq [n ["reservation-reserve-lost-ack" "refused-reserve"]]
    (let [fx (post-fixture n)
          opens (filter #(= :reservation (get-in % [:wallet :purpose])) (:events fx))
          {:keys [wallet acct]} (first opens)
          events (vec (for [e (:events fx) :when (not (some #{e} opens))]
                        (if (= (:id wallet) (get-in e [:xfer :dst]))
                          (cond-> (assoc e :op :alloc :wallet wallet)
                            (= :committed (:result e)) (assoc :acct acct))
                          (cond-> e
                            (and (:bal e) (= n "refused-reserve")) (update :bal dissoc (:id wallet))))))
          trial (assoc fx :events events)
          i (first-index trial #(= :reservation (get-in % [:wallet :purpose])))]
      (is (some? i))
      (doseq [model [o/baseline o/target]]
        (is (= [] (:diffs (o/replay trial model))))
        (is (seq (:diffs (o/replay (update-in trial [:events i :wallet :refund-to] inc) model))))
        (is (seq (:diffs (o/replay (update-in trial [:events i :xfer :id] inc) model))))
        (is (seq (:diffs (o/replay (update-in trial [:events i :acct] (fn [a] (when-not a acct))) model))))))))

(defn- nothing-stranded
  "The target's final state of `fx`: the closable wallets (refund edges) and their reservations,
  each sealed (the wallets) and at zero in every commodity."
  [fx]
  (let [t (:final (o/replay fx o/target))
        l (:led (:sys t))
        ws (distinct (map :child (:edges t)))
        rs (for [w ws, p (:par (:sys t)) :when (= w (:parent p))] (:child p))]
    {:wallets (count ws)
     :unsealed (vec (remove #(tgt/led-sealed-w (:seals t) %) ws))
     :holding (vec (for [a (concat ws rs), k (:units l) :when (pos? (((:bal l) a) k))] [a k]))}))

(deftest the-fix-check
  (doseq [n ["hold-strand-fixed" "late-release-fixed" "zero-remainder-fixed" "nested-fixed" "refused-for-good-fixed"]]
    (testing n
      (let [r (nothing-stranded (post-fixture n))]
        (is (pos? (:wallets r)))
        (is (= [] (:unsealed r)) "every closable wallet sealed")
        (is (= [] (:holding r)) "nothing left in a wallet or its reservations"))))
  (testing "hold-strand-fixed: the settlement consumes its cost, no hold account exists"
    (let [fx (post-fixture "hold-strand-fixed")]
      (is (not-any? #(= :hold (get-in % [:acct :purpose])) (:events fx)))
      (is (some #(and (= :committed (:result %)) (= :close (:exit %))) (tgt-events fx :seal)))))
  (testing "late-release-fixed: the seal waits on the dispatch lease until the settlement"
    (let [fx (post-fixture "late-release-fixed")
          evs (vec (:events fx))
          close-i (first (keep-indexed (fn [i e] (when (and (= :tgt (:op e)) (= :close (:cmd e))
                                                            (some (fn [[_ st ls]] (and (= :closing st) (some #(= :dispatch (first %)) ls)))
                                                                  (:leases e))) i)) evs))
          settle-i (first (keep-indexed (fn [i e] (when (and (= :sys (:op e)) (= :settle (:cmd e))) i)) evs))
          seal-i (first (keep-indexed (fn [i e] (when (and (= :tgt (:op e)) (= :seal (:cmd e)) (= :committed (:result e))) i)) evs))]
      (is (and close-i settle-i seal-i (< close-i settle-i seal-i)))))
  (testing "nested-fixed: the child seals before its parent, refunding to it"
    (let [[c p] (filter #(= :committed (:result %)) (tgt-events (post-fixture "nested-fixed") :seal))]
      (is (and c p (= (:dest c) (:w p))))))
  (testing "refused-for-good-fixed: the lease is kept until the crash; recovery forfeits and seals"
    (let [fx (post-fixture "refused-for-good-fixed")
          evs (vec (:events fx))
          kept (first (keep-indexed (fn [i e] (when (and (= :tgt (:op e))
                                                         (some (fn [[_ st ls]] (and (= :closing st) (some #(= :dispatch (first %)) ls)))
                                                               (:leases e))) i)) evs))
          crash (first (keep-indexed (fn [i e] (when (and (= :tgt (:op e)) (= :crash (:cmd e))) i)) evs))
          sealed (first (keep-indexed (fn [i e] (when (and (= :tgt (:op e)) (= :seal (:cmd e)) (= :recovery (:exit e))
                                                           (= :committed (:result e))) i)) evs))]
      (is (and kept crash sealed (< kept crash sealed)))))
  (testing "zero-remainder-fixed: a seal with nothing to return"
    (let [fx (post-fixture "zero-remainder-fixed")
          s (first (filter #(= :committed (:result %)) (tgt-events fx :seal)))]
      (is s)
      (is (not-any? #(and (= :conn (:via %)) (= (:dtx s) (:dtx %))) (:events fx))))))

(deftest refused-allocations-release-their-funding
  (testing "neg-allocations (f5369eb0): an allocation Kontor refuses (immutable history) is attempted once
            and its funding lease is released at once; no replay"
    (let [evs (vec (:events (post-fixture "neg-allocations")))
          refused (filter #(and (= :alloc (:op %)) (= :refused-exists (:result %)) (not (:in %))) evs)
          id (get-in (first refused) [:xfer :id])
          w (get-in (first refused) [:xfer :dst])
          attempts (filter #(and (= :alloc (:op %)) (= id (get-in % [:xfer :id]))) evs)
          i (.indexOf evs (first attempts))]
      (is (= 1 (count attempts)) "one attempt")
      (is (= {:op :tgt :cmd :release :w w :kind :funding}
             (select-keys (get evs (inc i)) [:op :cmd :w :kind])) "its funding lease, released next")))
  (testing "every post-fix fixture ends with no funding lease held: each funding's outcome is known"
    (doseq [f (o/fixtures post-dir)
            :let [last-snap (:leases (last (filter #(= :tgt (:op %)) (:events (o/read-fixture f)))))]]
      (is (not-any? (fn [[_ _ ls]] (some #(= :funding (first %)) ls)) last-snap) (.getName f)))))
