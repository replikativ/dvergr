(ns dvergr.formal.ledger.subtree
  "Stage 0b, conditional attenuation (B3), on 0a's ledger for any account set T.

    led-subtree-flow   LReach l -> T source = false ->
                         tbal l T k + tout (rcpts l) T k = tin (rcpts l) T k
    led-subtree-bound  ... and T sink = false, the only receipt crediting T from outside is g ->
                         tconsumed (rcpts l) T k <= amount of g at k

  tbal: what T's accounts hold; tin: what receipts moved into T from outside it (grants,
  returns, mints); tout: what they moved out of T (consumption, returns, grants elsewhere).
  Moves inside T cancel. A subtree is any T closed under ownership (a wallet's reservations,
  holds and nested wallets): the equation holds for every T, so it holds for those, and their
  members count whether or not they still hold anything."
  (:require [ansatz.core :as a]
            [dvergr.formal.ledger.state :refer :all]
            [dvergr.formal.ledger.step :refer :all]
            [dvergr.formal.ledger.posting :refer :all]
            [dvergr.formal.ledger.inv :refer :all]
            [dvergr.formal.ledger.theorems :refer :all]))

(a/defn led-tfilter [T :- (=> Nat Bool), as :- (List LedAcct)] (List LedAcct)
  (match as nil (List.nil LedAcct)
         (cons h t) (if (T (:id h)) (List.cons LedAcct h (led-tfilter T t)) (led-tfilter T t))))

(a/defn led-tbal [l :- Led, T :- (=> Nat Bool), k :- Nat] Nat
  (led-sum (fn [y :- Nat] ((:bal l) y k)) (led-tfilter T (:accts l))))

(a/defn led-rk [r :- LedRcpt, k :- Nat] Nat (led-amount (:coords (:x r)) k))

;; a receipt into T from outside it / out of T to outside it / from T into the sink
(a/defn led-in? [T :- (=> Nat Bool), r :- LedRcpt] Bool
  (Bool.and (T (:dst (:x r))) (Bool.not (T (:src (:x r))))))
(a/defn led-out? [T :- (=> Nat Bool), r :- LedRcpt] Bool
  (Bool.and (T (:src (:x r))) (Bool.not (T (:dst (:x r))))))
(a/defn led-consumed? [T :- (=> Nat Bool), r :- LedRcpt] Bool
  (Bool.and (T (:src (:x r))) (Nat.beq (:dst (:x r)) led-sink)))

(a/defn led-tin [rs :- (List LedRcpt), T :- (=> Nat Bool), k :- Nat] Nat
  (match rs nil 0 (cons r t) (+ (if (led-in? T r) (led-rk r k) 0) (led-tin t T k))))
(a/defn led-tout [rs :- (List LedRcpt), T :- (=> Nat Bool), k :- Nat] Nat
  (match rs nil 0 (cons r t) (+ (if (led-out? T r) (led-rk r k) 0) (led-tout t T k))))
(a/defn led-tconsumed [rs :- (List LedRcpt), T :- (=> Nat Bool), k :- Nat] Nat
  (match rs nil 0 (cons r t) (+ (if (led-consumed? T r) (led-rk r k) 0) (led-tconsumed t T k))))
(a/defn led-tin-rcpts [rs :- (List LedRcpt), T :- (=> Nat Bool)] (List LedRcpt)
  (match rs nil (List.nil LedRcpt)
         (cons r t) (if (led-in? T r) (List.cons LedRcpt r (led-tin-rcpts t T)) (led-tin-rcpts t T))))

(a/defn led-tflow [l :- Led, T :- (=> Nat Bool), k :- Nat] Prop
  (= (+ (led-tbal l T k) (led-tout (:rcpts l) T k)) (led-tin (:rcpts l) T k)))

;; ---------------------------------------------------------------------------
;; The filtered account list

(a/theorem led-tfilter-mem [T :- (=> Nat Bool), as :- (List LedAcct), y :- Nat]
  (= (led-nat-mem y (led-acct-ids (led-tfilter T as))) (Bool.and (led-nat-mem y (led-acct-ids as)) (T y)))
  (induction as)
  (case nil (simp [led-tfilter led-acct-ids led-nat-mem]))
  (case (cons h t ih)
    (cases ht (T (:id h)))
    (case true
      (simp only [led-tfilter ht led-acct-ids led-nat-mem ih])
      (cases e (Nat.beq (:id h) y))
      (case false (simp [e]))
      (case true (have ey := (Nat.eq_of_beq_eq_true e)) (rw [(Eq.symm ey)]) (simp [ht])))
    (case false
      (simp only [led-tfilter ht led-acct-ids led-nat-mem ih])
      (cases e (Nat.beq (:id h) y))
      (case false (simp [e]))
      (case true (have ey := (Nat.eq_of_beq_eq_true e)) (rw [(Eq.symm ey)]) (simp [ht])))))

(a/theorem led-tfilter-nodup [T :- (=> Nat Bool), as :- (List LedAcct)]
  (=> (= (led-nat-nodup (led-acct-ids as)) true) (= (led-nat-nodup (led-acct-ids (led-tfilter T as))) true))
  (induction as)
  (case nil (intro h) (simp [led-tfilter led-acct-ids led-nat-nodup]))
  (case (cons h t ih)
    (intro hn)
    (simp only [led-acct-ids led-nat-nodup Bool.and_eq_true] at hn)
    (obtain [hm ht] := hn)
    (have r := (ih ht))
    (cases hT (T (:id h)))
    (case true
      (simp only [led-tfilter hT led-acct-ids led-nat-nodup led-tfilter-mem r])
      (have m := (led-not-true _ hm))
      (simp [m]))
    (case false (simp only [led-tfilter hT]) (exact r))))

;; a posting from l1 to l2 (bal l2 + dr = bal l1 + cr everywhere), summed over T's accounts
(a/theorem led-tpost [b1 :- (=> Nat Nat Nat), b2 :- (=> Nat Nat Nat), as :- (List LedAcct), T :- (=> Nat Bool),
                      src :- Nat, dst :- Nat, a :- Nat, k :- Nat]
  (=> (= (led-nat-nodup (led-acct-ids as)) true)
      (= (led-nat-mem src (led-acct-ids as)) true) (= (led-nat-mem dst (led-acct-ids as)) true)
      (= (T led-source) false)
      (forall [y :- Nat] (= (+ (b2 y k) (led-dr src y a)) (+ (b1 y k) (led-cr dst y a))))
      (= (+ (led-sum (fn [y :- Nat] (b2 y k)) (led-tfilter T as)) (if (T src) a 0))
         (+ (led-sum (fn [y :- Nat] (b1 y k)) (led-tfilter T as)) (if (T dst) a 0))))
  (intros hn ms md hs hp)
  (have nf := (led-tfilter-nodup T as hn))
  (have sh := (led-sum-shift (fn [y :- Nat] (b2 y k)) (fn [y :- Nat] (led-dr src y a))
                             (fn [y :- Nat] (b1 y k)) (fn [y :- Nat] (led-cr dst y a))
                             (led-tfilter T as) hp))
  (simp only [led-dr-as-cr (led-sum-cr _ _ _ nf) led-tfilter-mem ms md Bool.true_and] at sh)
  (cases ts (T src))
  (case false
    (cases td (T dst))
    (all_goals (simp only [ts td] at sh))
    (all_goals (simp only [ts td]))
    (all_goals (omega)))
  (case true
    (have nsrc (Not (= src led-source)))
    (intro e) (rw [e] at ts) (rw [hs] at ts) (exact (Bool.noConfusion ts))
    (simp only [led-nm (led-beq-ne _ _ nsrc)] at sh)
    (cases td (T dst))
    (all_goals (simp only [ts td] at sh))
    (all_goals (simp only [ts td]))
    (all_goals (omega))))

;; ---------------------------------------------------------------------------
;; One step

(a/theorem led-tflow-eq [l1 :- Led, l2 :- Led, T :- (=> Nat Bool), k :- Nat]
  (=> (= (:bal l2) (:bal l1)) (= (:accts l2) (:accts l1)) (= (:rcpts l2) (:rcpts l1))
      (led-tflow l1 T k) (led-tflow l2 T k))
  (intros hb ha hr h)
  (simp only [led-tflow led-tbal hb ha hr])
  (simp only [led-tflow led-tbal] at h)
  (exact h))

(a/theorem led-unit-frame [l :- Led, u :- Nat, d :- Nat]
  (And (= (:bal (:led (led-step l (LedCmd.unit u d)))) (:bal l))
  (And (= (:accts (:led (led-step l (LedCmd.unit u d)))) (:accts l))
       (= (:rcpts (:led (led-step l (LedCmd.unit u d)))) (:rcpts l))))
  (simp only [led-step led-unit])
  (cases hm (led-nat-mem u (:units l)))
  (case false (simp [hm led-add-unit led-set-udef]))
  (case true
    (simp only [hm])
    (cases hq (Nat.beq ((:udef l) u) d))
    (case true (simp [hq]))
    (case false
      (simp only [hq])
      (cases hu (led-com-used (:rcpts l) u))
      (all_goals (simp [hu led-set-udef])))))

(a/theorem led-tflow-step [l :- Led, c :- LedCmd, T :- (=> Nat Bool), k :- Nat]
  (=> (LReach l) (= (T led-source) false) (led-tflow l T k) (led-tflow (:led (led-step l c)) T k))
  (intros hr hs hf)
  (have iL := (led-reach-inv l hr))
  (simp only [led-inv] at iL)
  (obtain [i1 i2 i3 i4 i5 i6 i7] := iL)
  (have iM := (led-reach-inv _ (LReach.step l c hr)))
  (simp only [led-inv] at iM)
  (obtain [m1 m2 m3 m4 m5 m6 m7] := iM)
  (cases hc (Nat.beq (:res (led-step l c)) led-committed))
  (case false (rw [(led-atomic l c (Nat.ne_of_beq_eq_false hc))]) (exact hf))
  (case true
    (have hc2 := (Nat.eq_of_beq_eq_true hc))
    (simp only [led-tflow led-tbal] at hf)
    (cases c)
    (case (xfer x now)
      (have ok := (led-xfer-ok _ _ _ hc2))
      (obtain [o1 o2 o3 o4 o5 o6 o7] := ok)
      (simp only [led-did] at o5)
      (obtain [di dm dr] := o5)
      (have rk := (led-route-kinds _ _ o4))
      (obtain [ks kd kd0] := rk)
      (have ms := (led-kind-of-mem _ _ ks))
      (have md := (led-kind-of-mem _ _ kd))
      (have tp := (led-tpost (:bal l) _ (:accts l) T (:src x) (:dst x) (led-amount (:coords x) k) k
                             i1 ms md hs (fn [y :- Nat] (di y k))))
      (simp only [led-tflow led-tbal])
      (rw [o6 dr])
      (simp only [led-tin led-tout led-in? led-out? led-rk led-rcpt-of])
      (cases ts (T (:src x)))
      (all_goals (cases td (T (:dst x))))
      (all_goals (simp only [ts td] at tp))
      (all_goals (simp only [ts td Bool.not_true Bool.not_false Bool.and_true Bool.and_false]))
      (all_goals (omega)))
    (case (open w)
      (have ok := (led-open-new _ _ hc2))
      (obtain [f e] := ok)
      (have z := (i2 (:id w) k (led-find-acct-none _ _ f)))
      (simp only [led-tflow led-tbal])
      (rw [e])
      (cases tw (T (:id w)))
      (all_goals (simp only [led-add-acct led-tfilter led-wallet-acct tw led-sum z]))
      (all_goals (omega)))
    (case (alloc w x)
      (have ok := (led-alloc-ok _ _ _ hc2))
      (obtain [o1 o2 o3 o4 o5 o6 o7 o8 o9 o10] := ok)
      (simp only [led-did] at o7)
      (obtain [di dm dr] := o7)
      (have rk := (led-route-kinds _ _ o6))
      (obtain [ks kd kd0] := rk)
      (have ms := (led-kind-of-mem _ _ ks))
      (have md := (led-kind-of-mem _ _ kd))
      (have tp := (led-tpost (:bal l) _ (:accts (:led (led-step l (LedCmd.alloc w x)))) T (:src x) (:dst x)
                             (led-amount (:coords x) k) k m1 ms md hs (fn [y :- Nat] (di y k))))
      (have hz (= (led-sum (fn [y :- Nat] ((:bal l) y k)) (led-tfilter T (:accts (:led (led-step l (LedCmd.alloc w x))))))
                  (led-sum (fn [y :- Nat] ((:bal l) y k)) (led-tfilter T (:accts l)))))
      (cases o8)
      (case (inl hn)
        (obtain [f ea] := hn)
        (have z := (i2 (:id w) k (led-find-acct-none _ _ f)))
        (rw [ea])
        (cases tw (T (:id w)))
        (all_goals (simp only [led-tfilter led-wallet-acct tw led-sum z]))
        (all_goals (omega)))
      (case (inr he) (obtain [m ea] := he) (rw [ea]))
      (rw [hz] at tp)
      (simp only [led-tflow led-tbal])
      (rw [dr])
      (simp only [led-tin led-tout led-in? led-out? led-rk led-rcpt-of])
      (cases ts (T (:src x)))
      (all_goals (cases td (T (:dst x))))
      (all_goals (simp only [ts td] at tp))
      (all_goals (simp only [ts td Bool.not_true Bool.not_false Bool.and_true Bool.and_false]))
      (all_goals (omega)))
    (case (unit u d)
      (have fr := (led-unit-frame l u d))
      (obtain [b a r] := fr)
      (exact (led-tflow-eq _ _ T k b a r hf)))))

;; ---------------------------------------------------------------------------
;; The theorems

(a/theorem led-tflow-env [l :- Led, e :- LedEnv, T :- (=> Nat Bool), k :- Nat]
  (=> (led-tflow l T k) (led-tflow (led-env-step l e) T k))
  (intro h)
  (have eb (= (:bal (led-env-step l e)) (:bal l)))
  (cases e)
  (case (born n) (simp only [led-env-step]) (cases hx (led-ent-exists l (:id n))) (all_goals (simp [hx led-set-ents])))
  (case (ends r) (simp [led-env-step led-set-ents]))
  (have ea (= (:accts (led-env-step l e)) (:accts l)))
  (cases e)
  (case (born n) (simp only [led-env-step]) (cases hx (led-ent-exists l (:id n))) (all_goals (simp [hx led-set-ents])))
  (case (ends r) (simp [led-env-step led-set-ents]))
  (have er (= (:rcpts (led-env-step l e)) (:rcpts l)))
  (cases e)
  (case (born n) (simp only [led-env-step]) (cases hx (led-ent-exists l (:id n))) (all_goals (simp [hx led-set-ents])))
  (case (ends r) (simp [led-env-step led-set-ents]))
  (exact (led-tflow-eq _ _ T k eb ea er h)))

;; Theorem (B3): for any account set T without the source, what T holds plus what left it equals
;; what entered it, per commodity
(a/theorem led-subtree-flow [l :- Led, T :- (=> Nat Bool), k :- Nat]
  (=> (LReach l) (= (T led-source) false) (led-tflow l T k))
  (intros hr hs)
  (induction hr)
  (case (init l1 e)
    (rw [e])
    (cases tk (T led-sink))
    (all_goals (simp [led-tflow led-tbal led-init led-tfilter led-sum led-tin led-tout led-zero2 hs tk])))
  (case (step l1 c r ih) (exact (led-tflow-step l1 c T k r hs ih)))
  (case (env l1 e r ih) (exact (led-tflow-env l1 e T k ih))))

(a/defn led-rsum [rs :- (List LedRcpt), k :- Nat] Nat
  (match rs nil 0 (cons r t) (+ (led-rk r k) (led-rsum t k))))

(a/theorem led-tin-is [rs :- (List LedRcpt), T :- (=> Nat Bool), k :- Nat]
  (= (led-tin rs T k) (led-rsum (led-tin-rcpts rs T) k))
  (induction rs)
  (case nil (simp [led-tin led-tin-rcpts led-rsum]))
  (case (cons r t ih)
    (cases hi (led-in? T r))
    (all_goals (simp [led-tin led-tin-rcpts led-rsum hi ih]))))

(a/theorem led-consumed-le [rs :- (List LedRcpt), T :- (=> Nat Bool), k :- Nat]
  (=> (= (T led-sink) false) (<= (led-tconsumed rs T k) (led-tout rs T k)))
  (intro hk)
  (induction rs)
  (case nil (simp [led-tconsumed led-tout]))
  (case (cons r t ih)
    (simp only [led-tconsumed led-tout])
    (cases hc (led-consumed? T r))
    (case false
      (cases ho (led-out? T r))
      (all_goals (simp only [hc ho]))
      (all_goals (omega)))
    (case true
      (have ho (= (led-out? T r) true))
      (simp only [led-consumed? Bool.and_eq_true] at hc)
      (obtain [c1 c2] := hc)
      (have e := (Nat.eq_of_beq_eq_true c2))
      (simp [led-out? c1 e hk])
      (simp only [hc ho])
      (omega))))

;; Theorem (B3, corollary): if the only receipt that moved anything into T from outside is g,
;; T consumed at most what g brought
(a/theorem led-subtree-bound [l :- Led, T :- (=> Nat Bool), g :- LedRcpt, k :- Nat]
  (=> (LReach l) (= (T led-source) false) (= (T led-sink) false)
      (= (led-tin-rcpts (:rcpts l) T) (List.cons LedRcpt g (List.nil LedRcpt)))
      (<= (led-tconsumed (:rcpts l) T k) (led-rk g k)))
  (intros hr hs hk hg)
  (have fl := (led-subtree-flow l T k hr hs))
  (simp only [led-tflow] at fl)
  (have ti := (led-tin-is (:rcpts l) T k))
  (rw [hg] at ti)
  (simp only [led-rsum] at ti)
  (have le := (led-consumed-le (:rcpts l) T k hk))
  (omega))
