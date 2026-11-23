(ns dvergr.formal.ledger.inv
  "The invariant of every reachable ledger, `led-inv`, and `led-reach-inv` (LReach l -> led-inv l).

  Parts:
    1 account ids are distinct
    2 an id that is no account holds nothing
    3 conservation: per commodity, what all accounts hold is what was minted
    4 replay: per account and commodity, credits (+ minted, for the source) = debits + balance,
      summed over the receipts
    5 receipt ids are distinct
    6 account 0 is Kontor's source account
    7 the source holds nothing (it mints; Kontor's source balance is -minted)

  Each part survives the four effects a step can have (a refusal has none): a fresh account
  (`led-inv-add-acct`), a unit, the environment, and a committed transfer (`led-inv-commit`,
  from the posting identity of dvergr.formal.ledger.posting)."
  (:require [ansatz.core :as a]
            [dvergr.formal.ledger.state :refer :all]
            [dvergr.formal.ledger.step :refer :all]
            [dvergr.formal.ledger.posting :refer :all]))

;; ---------------------------------------------------------------------------
;; Sums

(a/defn led-sum [f :- (=> Nat Nat), as :- (List LedAcct)] Nat
  (match as nil 0 (cons h t) (+ (f (:id h)) (led-sum f t))))

;; what all accounts hold of commodity k
(a/defn led-held [l :- Led, k :- Nat] Nat (led-sum (fn [y :- Nat] ((:bal l) y k)) (:accts l)))

;; per account and commodity: what the receipts credited to it / debited from it
(a/defn led-credits [rs :- (List LedRcpt), y :- Nat, k :- Nat] Nat
  (match rs nil 0
         (cons r t) (+ (led-cr (:dst (:x r)) y (led-amount (:coords (:x r)) k)) (led-credits t y k))))
(a/defn led-debits [rs :- (List LedRcpt), y :- Nat, k :- Nat] Nat
  (match rs nil 0
         (cons r t) (+ (led-cr (:src (:x r)) y (led-amount (:coords (:x r)) k)) (led-debits t y k))))

;; the source's term: what it minted
(a/defn led-src-term [y :- Nat, m :- Nat] Nat (if (Nat.beq y led-source) m 0))

(a/defn led-inv [l :- Led] Prop
  (And (= (led-nat-nodup (led-acct-ids (:accts l))) true)
  (And (forall [y :- Nat, k :- Nat]
         (=> (= (led-nat-mem y (led-acct-ids (:accts l))) false) (= ((:bal l) y k) 0)))
  (And (forall [k :- Nat] (= (led-held l k) ((:minted l) k)))
  (And (forall [y :- Nat, k :- Nat]
         (= (+ (led-credits (:rcpts l) y k) (led-src-term y ((:minted l) k)))
            (+ (led-debits (:rcpts l) y k) ((:bal l) y k))))
  (And (= (led-nat-nodup (led-rcpt-ids (:rcpts l))) true)
  (And (= (led-kind-of l led-source) led-source-kind)
       (forall [k :- Nat] (= ((:bal l) led-source k) 0)))))))))
(a/theorem led-sum-shift [f2 :- (=> Nat Nat), d :- (=> Nat Nat), f :- (=> Nat Nat), c :- (=> Nat Nat), as :- (List LedAcct)]
  (=> (forall [y :- Nat] (= (+ (f2 y) (d y)) (+ (f y) (c y))))
      (= (+ (led-sum f2 as) (led-sum d as)) (+ (led-sum f as) (led-sum c as))))
  (intro hp)
  (induction as)
  (case nil (simp [led-sum]))
  (case (cons h t ih) (simp only [led-sum]) (have e := (hp (:id h))) (omega)))

(a/theorem led-sum-cr [x :- Nat, n :- Nat, as :- (List LedAcct)]
  (=> (= (led-nat-nodup (led-acct-ids as)) true)
      (= (led-sum (fn [y :- Nat] (led-cr x y n)) as)
         (if (led-nat-mem x (led-acct-ids as)) n 0)))
  (induction as)
  (case nil (intro hn) (simp [led-sum led-nat-mem led-acct-ids]))
  (case (cons h t ih)
    (intro hn)
    (simp only [led-acct-ids led-nat-nodup Bool.and_eq_true] at hn)
    (obtain [hm ht] := hn)
    (have r := (ih ht))
    (simp only [led-sum led-acct-ids led-nat-mem led-cr])
    (simp only [led-cr] at r)
    (rw [r])
    (cases e (Nat.beq (:id h) x))
    (case false (simp [e]))
    (case true
      (have ex := (Nat.eq_of_beq_eq_true e))
      (rw [ex] at hm)
      (cases em (led-nat-mem x (led-acct-ids t)))
      (case false (simp [em]))
      (case true (simp [em] at hm)))))

(a/defn led-nm [src :- Nat, n :- Nat] Nat (if (Nat.beq src led-source) 0 n))

(a/theorem led-dr-as-cr [src :- Nat, y :- Nat, n :- Nat]
  (= (led-dr src y n) (led-cr src y (led-nm src n)))
  (simp only [led-dr led-cr led-nm])
  (cases e1 (Nat.beq y src))
  (all_goals (cases e2 (Nat.beq src led-source)))
  (all_goals (simp [e1 e2])))

(a/theorem led-nm-mr [src :- Nat, n :- Nat] (= (+ (led-nm src n) (led-mr src n)) n)
  (simp only [led-nm led-mr])
  (cases e (Nat.beq src led-source))
  (all_goals (simp [e])))

(a/theorem led-split [src :- Nat, y :- Nat, n :- Nat]
  (= (+ (led-dr src y n) (led-src-term y (led-mr src n))) (led-cr src y n))
  (simp only [led-dr led-cr led-mr led-src-term])
  (cases e1 (Nat.beq y src))
  (all_goals (cases e2 (Nat.beq src led-source)))
  (all_goals (cases e3 (Nat.beq y led-source)))
  (all_goals (simp only [e1 e2 e3 Bool.and_true Bool.and_false Bool.true_and Bool.false_and Bool.not_true Bool.not_false]))
  (all_goals (first (have f1 := (Nat.eq_of_beq_eq_true e1)) (have f1 := (Nat.ne_of_beq_eq_false e1))))
  (all_goals (first (have f2 := (Nat.eq_of_beq_eq_true e2)) (have f2 := (Nat.ne_of_beq_eq_false e2))))
  (all_goals (first (have f3 := (Nat.eq_of_beq_eq_true e3)) (have f3 := (Nat.ne_of_beq_eq_false e3))))
  (all_goals (try (simp only [led-source] at f1)))
  (all_goals (try (simp only [led-source] at f2)))
  (all_goals (try (simp only [led-source] at f3)))
  (all_goals (omega)))

(a/theorem led-src-term-add [y :- Nat, a :- Nat, b :- Nat]
  (= (led-src-term y (+ a b)) (+ (led-src-term y a) (led-src-term y b)))
  (simp only [led-src-term])
  (cases e (Nat.beq y led-source))
  (all_goals (simp [e])))

(a/theorem led-find-acct-mem [as :- (List LedAcct), x :- Nat, r :- LedAcct]
  (=> (= (led-find-acct as x) (Option.some LedAcct r)) (= (led-nat-mem x (led-acct-ids as)) true))
  (induction as)
  (case nil (intro h) (simp [led-find-acct] at h))
  (case (cons h t ih)
    (intro hf)
    (simp only [led-acct-ids led-nat-mem])
    (cases e (Nat.beq (:id h) x))
    (case false (simp only [led-find-acct e] at hf) (simp [e (ih hf)]))
    (case true (simp [e]))))

(a/theorem led-find-acct-none [as :- (List LedAcct), x :- Nat]
  (=> (= (led-find-acct as x) (Option.none LedAcct)) (= (led-nat-mem x (led-acct-ids as)) false))
  (induction as)
  (case nil (intro h) (simp [led-acct-ids led-nat-mem]))
  (case (cons h t ih)
    (intro hf)
    (simp only [led-acct-ids led-nat-mem])
    (cases e (Nat.beq (:id h) x))
    (case false (simp only [led-find-acct e] at hf) (simp [e (ih hf)]))
    (case true (simp [led-find-acct e] at hf))))

(a/theorem led-kind-of-mem [l :- Led, x :- Nat]
  (=> (Not (= (led-kind-of l x) 3)) (= (led-nat-mem x (led-acct-ids (:accts l))) true))
  (intro hk)
  (cases hf (led-find-acct (:accts l) x))
  (case none (simp [led-kind-of hf] at hk))
  (case (some r) (exact (led-find-acct-mem _ _ _ hf))))

(a/theorem led-find-rcpt-none [rs :- (List LedRcpt), x :- Nat]
  (=> (= (led-find-rcpt rs x) (Option.none LedRcpt)) (= (led-nat-mem x (led-rcpt-ids rs)) false))
  (induction rs)
  (case nil (intro h) (simp [led-rcpt-ids led-nat-mem]))
  (case (cons h t ih)
    (intro hf)
    (simp only [led-rcpt-ids led-nat-mem])
    (cases e (Nat.beq (:id (:x h)) x))
    (case false (simp only [led-find-rcpt e] at hf) (simp [e (ih hf)]))
    (case true (simp [led-find-rcpt e] at hf))))

;; a routed transfer names two accounts, and its destination is not the source account
(a/theorem led-route-kinds [l :- Led, x :- LedXfer]
  (=> (= (led-route-ok l x) true)
      (And (Not (= (led-kind-of l (:src x)) 3))
           (And (Not (= (led-kind-of l (:dst x)) 3)) (Not (= (led-kind-of l (:dst x)) led-source-kind)))))
  (intro hr)
  (simp only [led-route-ok] at hr)
  (cases em (Nat.beq (:kind x) led-mint))
  (case false
    (simp only [em] at hr)
    (cases ec (Nat.beq (:kind x) led-consume))
    (all_goals (simp only [ec Bool.and_eq_true] at hr))
    (all_goals (obtain [h1 h2] := hr))
    (all_goals (have g1 := (Nat.eq_of_beq_eq_true h1)))
    (all_goals (have g2 := (Nat.eq_of_beq_eq_true h2)))
    (all_goals (simp only [led-wallet-kind led-sink-kind led-source-kind] at g1 g2))
    (all_goals (simp only [led-source-kind]))
    (all_goals (constructor))
    (all_goals (try (omega)))
    (all_goals (constructor))
    (all_goals (omega)))
  (case true
    (simp only [em Bool.and_eq_true] at hr)
    (obtain [h1 h2] := hr)
    (have g1 := (Nat.eq_of_beq_eq_true h1))
    (have g2 := (Nat.eq_of_beq_eq_true h2))
    (simp only [led-wallet-kind led-source-kind] at g1 g2)
    (simp only [led-source-kind])
    (constructor) (omega) (constructor) (omega) (omega)))

(a/theorem led-beq-ne [a :- Nat, b :- Nat] (=> (Not (= a b)) (= (Nat.beq a b) false))
  (intro hne)
  (cases hab (Nat.beq a b))
  (rfl)
  (exact (absurd (Nat.eq_of_beq_eq_true hab) hne)))

;; a mem-false id is not a mem-true id
(a/theorem led-mem-ne [y :- Nat, d :- Nat, xs :- (List Nat)]
  (=> (= (led-nat-mem y xs) false) (= (led-nat-mem d xs) true) (Not (= y d)))
  (intros hy hd e)
  (rw [e] at hy)
  (rw [hy] at hd)
  (exact (Bool.noConfusion hd)))

(a/theorem led-inv-add-acct [l :- Led, r :- LedAcct]
  (=> (led-inv l) (= (led-find-acct (:accts l) (:id r)) (Option.none LedAcct)) (led-inv (led-add-acct l r)))
  (intros hi hf)
  (have fresh := (led-find-acct-none _ _ hf))
  (simp only [led-inv] at hi)
  (obtain [i1 i2 i3 i4 i5 i6 i7] := hi)
  (have k3 (Not (= (led-kind-of l led-source) 3)))
  (rw [i6]) (simp [led-source-kind])
  (have m0 := (led-kind-of-mem l led-source k3))
  (have r0 := (led-mem-ne _ _ _ fresh m0))
  (simp only [led-inv led-add-acct])
  (constructor)
  (next (simp [led-acct-ids led-nat-nodup fresh i1]))
  (constructor)
  (next
    (intros y k hy)
    (simp only [led-acct-ids led-nat-mem Bool.or_eq_false_iff] at hy)
    (exact (i2 y k (And.right hy))))
  (constructor)
  (next
    (intro k)
    (have z := (i2 (:id r) k fresh))
    (have h3 := (i3 k))
    (simp only [led-held] at h3)
    (simp only [led-held led-sum])
    (omega))
  (constructor)
  (next (exact i4))
  (constructor)
  (next (exact i5))
  (constructor)
  (next
    (simp only [led-kind-of] at i6)
    (simp only [led-kind-of led-find-acct (led-beq-ne _ _ r0)])
    (exact i6))
  (next (exact i7)))

(a/theorem led-inv-post [l1 :- Led, l2 :- Led, x :- LedXfer, now :- Nat]
  (=> (led-inv l1) (= (led-find-rcpt (:rcpts l1) (:id x)) (Option.none LedRcpt))
      (= (led-route-ok l1 x) true)
      (= (led-post l1 (:src x) (:dst x) (:coords x)) (Option.some Led l2))
      (led-inv (led-add-rcpt l2 (led-rcpt-of x now))))
  (intros hi hr hro hp)
  (have pid := (led-post-id _ _ _ _ _ hp))
  (obtain [pb pm pf] := pid)
  (simp only [led-frame] at pf)
  (obtain [fa fr fu fe] := pf)
  (have rk := (led-route-kinds l1 x hro))
  (obtain [ks kd kd0] := rk)
  (have ms := (led-kind-of-mem _ _ ks))
  (have md := (led-kind-of-mem _ _ kd))
  (have fresh := (led-find-rcpt-none _ _ hr))
  (simp only [led-inv] at hi)
  (obtain [i1 i2 i3 i4 i5 i6 i7] := hi)
  (simp only [led-inv led-add-rcpt led-rcpt-of fa fr])
  (constructor)
  (next (exact i1))
  (constructor)
  (next
    (intros y k hy)
    (have ne := (led-mem-ne _ _ _ hy md))
    (have b1 := (pb y k))
    (have z := (i2 y k hy))
    (simp only [led-cr (led-beq-ne _ _ ne)] at b1)
    (omega))
  (constructor)
  (next
    (intro k)
    (have sh := (led-sum-shift (fn [y :- Nat] ((:bal l2) y k)) (fn [y :- Nat] (led-dr (:src x) y (led-amount (:coords x) k)))
                               (fn [y :- Nat] ((:bal l1) y k)) (fn [y :- Nat] (led-cr (:dst x) y (led-amount (:coords x) k)))
                               (:accts l1) (fn [y :- Nat] (pb y k))))
    (simp only [led-dr-as-cr (led-sum-cr _ _ _ i1) ms md] at sh)
    (have h3 := (i3 k))
    (have m3 := (pm k))
    (have nm := (led-nm-mr (:src x) (led-amount (:coords x) k)))
    (simp only [led-held] at h3)
    (simp only [led-held fa])
    (omega))
  (constructor)
  (next
    (intros y k)
    (have b1 := (pb y k))
    (have h4 := (i4 y k))
    (have sp := (led-split (:src x) y (led-amount (:coords x) k)))
    (simp only [led-credits led-debits pm led-src-term-add])
    (omega))
  (constructor)
  (next (simp [led-rcpt-ids led-nat-nodup fresh i5]))
  (constructor)
  (next (simp only [led-kind-of] at i6) (simp only [led-kind-of]) (exact i6))
  (next
    (intro k)
    (have b1 := (pb led-source k))
    (have z := (i7 k))
    (have nd (Not (= led-source (:dst x))))
    (intro e) (rw [(Eq.symm e)] at kd0) (exact (kd0 i6))
    (simp only [led-cr (led-beq-ne _ _ nd)] at b1)
    (omega)))

(a/theorem led-inv-commit [l :- Led, l1 :- Led, x :- LedXfer, now :- Nat, g :- Nat]
  (=> (led-inv l) (led-inv l1) (= (led-find-rcpt (:rcpts l1) (:id x)) (Option.none LedRcpt))
      (led-inv (:led (led-commit l l1 x now g))))
  (intros hl h1 hr)
  (cases hro (led-route-ok l1 x))
  (case false (simp only [led-commit hro]) (exact hl))
  (case true
    (cases hp (led-post l1 (:src x) (:dst x) (:coords x)))
    (case none (simp only [led-commit hro hp]) (exact hl))
    (case (some l2)
      (cases hg (Nat.beq g 0))
      (case false (simp only [led-commit hro hp hg]) (exact hl))
      (case true (simp only [led-commit hro hp hg]) (exact (led-inv-post l1 l2 x now h1 hr hro hp))))))

(a/theorem led-inv-add-unit [l :- Led, u :- Nat] (=> (led-inv l) (led-inv (led-add-unit l u)))
  (intro hi)
  (simp only [led-inv led-held led-kind-of] at hi)
  (simp only [led-inv led-held led-kind-of led-add-unit])
  (exact hi))

(a/theorem led-inv-set-udef [l :- Led, d :- (=> Nat Nat)] (=> (led-inv l) (led-inv (led-set-udef l d)))
  (intro hi)
  (simp only [led-inv led-held led-kind-of] at hi)
  (simp only [led-inv led-held led-kind-of led-set-udef])
  (exact hi))

(a/theorem led-inv-set-ents [l :- Led, es :- (List LedEnt)] (=> (led-inv l) (led-inv (led-set-ents l es)))
  (intro hi)
  (simp only [led-inv led-held led-kind-of] at hi)
  (simp only [led-inv led-held led-kind-of led-set-ents])
  (exact hi))

(a/theorem led-has-acct-none [l :- Led, x :- Nat]
  (=> (= (led-has-acct l x) false) (= (led-find-acct (:accts l) x) (Option.none LedAcct)))
  (intro h)
  (cases hf (led-find-acct (:accts l) x))
  (case none (rfl))
  (case (some r) (simp [led-has-acct hf] at h)))

(a/theorem led-inv-step [l :- Led, c :- LedCmd] (=> (led-inv l) (led-inv (:led (led-step l c))))
  (intro hl)
  (cases c)
  (case (xfer x now)
    (simp only [led-step led-xfer])
    (cases hr (led-find-rcpt (:rcpts l) (:id x)))
    (case (some r) (simp only [hr]) (exact hl))
    (case none
      (simp only [hr])
      (cases hs (led-shape-ok x))
      (case false (simp only [hs]) (exact hl))
      (case true (simp only [hs]) (exact (led-inv-commit l l x now _ hl hl hr)))))
  (case (open w)
    (simp only [led-step led-open])
    (cases hp (led-purpose-ok (:purpose w)))
    (case false (simp only [hp]) (exact hl))
    (case true
      (simp only [hp])
      (cases hf (led-find-acct (:accts l) (:id w)))
      (case (some r) (simp only [hf]) (exact hl))
      (case none
        (simp only [hf])
        (cases ho (Bool.and (Bool.not (Nat.beq (:owner w) 0)) (Bool.not (led-ent-exists l (:owner w)))))
        (case true (simp only [ho]) (exact hl))
        (case false
          (simp only [ho])
          (cases hb (led-run-bad l w))
          (case true (simp only [hb]) (exact hl))
          (case false (simp only [hb]) (exact (led-inv-add-acct l (led-wallet-acct w) hl hf)))))))
  (case (alloc w x)
    (simp only [led-step led-alloc])
    (cases hr (led-find-rcpt (:rcpts l) (:id x)))
    (case (some r)
      (simp only [hr])
      (cases hp (led-purpose-ok (:purpose w)))
      (case false (simp only [hp]) (exact hl))
      (case true
        (simp only [hp])
        (cases hf (led-find-acct (:accts l) (:id w)))
        (case none (simp only [hf]) (exact hl))
        (case (some a)
          (simp only [hf])
          (cases hd (Nat.beq (led-reopen l w a) led-duplicate))
          (case false (simp only [hd]) (exact hl))
          (case true (simp only [hd]) (exact hl)))))
    (case none
      (simp only [hr])
      (cases hs (Bool.and (led-purpose-ok (:purpose w)) (Bool.and (led-shape-ok x) (led-has-eff x))))
      (case false (simp only [hs]) (exact hl))
      (case true
        (simp only [hs])
        (cases ha (led-has-acct l (:id w)))
        (case false
          (simp only [ha])
          (exact (led-inv-commit l (led-add-acct l (led-wallet-acct w)) x _ _ hl
                                 (led-inv-add-acct l (led-wallet-acct w) hl (led-has-acct-none l (:id w) ha))
                                 hr)))
        (case true
          (simp only [ha])
          (cases hm (led-alloc-match l w))
          (case false (simp only [hm]) (exact hl))
          (case true (simp only [hm]) (exact (led-inv-commit l l x _ _ hl hl hr)))))))
  (case (unit u d)
    (simp only [led-step led-unit])
    (cases hm (led-nat-mem u (:units l)))
    (case true
      (simp only [hm])
      (cases hq (Nat.beq ((:udef l) u) d))
      (case true (simp only [hq]) (exact hl))
      (case false
        (simp only [hq])
        (cases hu (led-com-used (:rcpts l) u))
        (case true (simp only [hu]) (exact hl))
        (case false (simp only [hu]) (exact (led-inv-set-udef _ _ hl)))))
    (case false (simp only [hm]) (exact (led-inv-set-udef _ _ (led-inv-add-unit l u hl))))))

(a/theorem led-inv-env [l :- Led, e :- LedEnv] (=> (led-inv l) (led-inv (led-env-step l e)))
  (intro hl)
  (cases e)
  (case (born n)
    (simp only [led-env-step])
    (cases hx (led-ent-exists l (:id n)))
    (case true (simp only [hx]) (exact hl))
    (case false (simp only [hx]) (exact (led-inv-set-ents _ _ hl))))
  (case (ends r) (simp only [led-env-step]) (exact (led-inv-set-ents _ _ hl))))

(a/theorem led-inv-init [] (led-inv led-init)
  (simp only [led-inv])
  (constructor)
  (next (simp [led-init led-acct-ids led-nat-nodup led-nat-mem led-source led-sink]))
  (constructor)
  (next (intros y k h) (simp [led-init led-zero2]))
  (constructor)
  (next (intro k) (simp [led-held led-init led-sum led-zero2 led-zero1]))
  (constructor)
  (next (intros y k) (simp [led-init led-credits led-debits led-src-term led-zero2 led-zero1]))
  (constructor)
  (next (simp [led-init led-rcpt-ids led-nat-nodup]))
  (constructor)
  (next (simp [led-kind-of led-init led-find-acct led-source led-source-kind]))
  (next (intro k) (simp [led-init led-zero2])))

;; Theorem: every reachable ledger satisfies the invariant
(a/theorem led-reach-inv [l :- Led] (=> (LReach l) (led-inv l))
  (intro hr)
  (induction hr)
  (case (init l1 e) (rw [e]) (exact led-inv-init))
  (case (step l1 c r ih) (exact (led-inv-step l1 c ih)))
  (case (env l1 e r ih) (exact (led-inv-env l1 e ih))))
