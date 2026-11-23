(ns dvergr.formal.ledger.theorems
  "Stage 0a's theorems (formal/README.md states each in plain words).

    led-conserved      LReach l -> held l k = minted l k              (held: every account's balance)
    led-source-empty   LReach l -> bal l source k = 0                 (so held = wallets + sink)
    led-guarded        a committed transfer from a wallet: every coordinate (k, a) had a <= bal src k,
                       and bal' src k + a = bal src k
    led-atomic         an outcome other than committed leaves the ledger unchanged
    led-frame-acct     a committed transfer changes balances only at its source and destination
    led-frame-com      ... and only in its vector's commodities (minted likewise)
    led-receipt-once   LReach l -> receipt ids are distinct
    led-dup            a request whose receipt exists and matches is a duplicate, unchanged ledger
    led-conflict-id    ... and one that does not match is a conflict, unchanged ledger
    led-replay-dup     the command a commit carried, replayed with any clock, is a duplicate
    led-replay-bal     LReach l -> credits + (minted, for the source) = debits + balance,
                       per account and commodity, summed over the receipts
    led-open-dup       re-opening with the same purpose (and owner, if named) is a duplicate
    led-open-conflict  a different purpose, or a different named owner, is a conflict
    led-open-new       a committed opening adds exactly the new wallet
    led-alloc-together a Run allocation commits wallet and first grant together, neither existing before
    led-alloc-live     ... only for a Run owner that is not terminal, as a grant into its wallet

  The step-level theorems need no reachability: they hold for every ledger."
  (:require [ansatz.core :as a]
            [dvergr.formal.ledger.state :refer :all]
            [dvergr.formal.ledger.step :refer :all]
            [dvergr.formal.ledger.posting :refer :all]
            [dvergr.formal.ledger.inv :refer :all]))

;; what a committed transfer x did, from l to l2: the posting identity, minted, the new receipt
(a/defn led-did [l :- Led, x :- LedXfer, now :- Nat, l2 :- Led] Prop
  (And (forall [y :- Nat, k :- Nat]
         (= (+ ((:bal l2) y k) (led-dr (:src x) y (led-amount (:coords x) k)))
            (+ ((:bal l) y k) (led-cr (:dst x) y (led-amount (:coords x) k)))))
  (And (forall [k :- Nat] (= ((:minted l2) k) (+ ((:minted l) k) (led-mr (:src x) (led-amount (:coords x) k)))))
       (= (:rcpts l2) (List.cons LedRcpt (led-rcpt-of x now) (:rcpts l))))))

(a/theorem led-commit-ok [l :- Led, l1 :- Led, x :- LedXfer, now :- Nat, g :- Nat]
  (=> (= (:res (led-commit l l1 x now g)) led-committed)
      (And (= (led-route-ok l1 x) true)
      (And (= g 0)
      (And (led-did l1 x now (:led (led-commit l l1 x now g)))
      (And (= (:accts (:led (led-commit l l1 x now g))) (:accts l1))
           (= (:units (:led (led-commit l l1 x now g))) (:units l1)))))))
  (intro hc)
  (cases hro (led-route-ok l1 x))
  (case false (simp [led-commit hro led-refused-route led-committed] at hc))
  (case true
    (cases hp (led-post l1 (:src x) (:dst x) (:coords x)))
    (case none (simp [led-commit hro hp led-refused-insufficient led-committed] at hc))
    (case (some l2)
      (cases hg (Nat.beq g 0))
      (case false
        (simp only [led-commit hro hp hg] at hc)
        (have g0 := (Nat.ne_of_beq_eq_false hg))
        (simp only [led-committed] at hc)
        (exact (absurd hc g0)))
      (case true
        (have g0 := (Nat.eq_of_beq_eq_true hg))
        (have pid := (led-post-id _ _ _ _ _ hp))
        (obtain [pb pm pf] := pid)
        (simp only [led-frame] at pf)
        (obtain [fa fr fu fe] := pf)
        (simp only [led-commit hro hp hg led-did led-add-rcpt fr fa fu])
        (exact (And.intro True.intro (And.intro g0 (And.intro (And.intro pb (And.intro pm True.intro)) (And.intro True.intro True.intro)))))))))

(a/theorem led-commit-refused [l :- Led, l1 :- Led, x :- LedXfer, now :- Nat, g :- Nat]
  (=> (Not (= (:res (led-commit l l1 x now g)) led-committed)) (= (:led (led-commit l l1 x now g)) l))
  (intro hc)
  (cases hro (led-route-ok l1 x))
  (case false (simp [led-commit hro]))
  (case true
    (cases hp (led-post l1 (:src x) (:dst x) (:coords x)))
    (case none (simp [led-commit hro hp]))
    (case (some l2)
      (cases hg (Nat.beq g 0))
      (case false (simp [led-commit hro hp hg]))
      (case true (simp [led-commit hro hp hg] at hc)))))

(a/theorem led-replay-ne [l :- Led, x :- LedXfer, r :- LedRcpt]
  (Not (= (led-replay l x r) led-committed))
  (simp only [led-replay])
  (cases h1 (led-units-ok l (:coords x)))
  (all_goals (cases h2 (led-distinct (:coords x))))
  (all_goals (cases h3 (Bool.and (led-has-acct l (:src x)) (led-has-acct l (:dst x)))))
  (all_goals (cases h4 (led-same r x)))
  (all_goals (simp [h1 h2 h3 h4 led-committed led-duplicate led-conflict led-refused-shape led-refused-unknown])))

(a/theorem led-reopen-ne [l :- Led, w :- LedWallet, r :- LedAcct]
  (Not (= (led-reopen l w r) led-committed))
  (simp only [led-reopen])
  (cases h1 (Nat.beq (:purpose r) (:purpose w)))
  (all_goals (cases h2 (Nat.beq (:owner w) 0)))
  (all_goals (cases h3 (led-ent-exists l (:owner w))))
  (all_goals (cases h4 (Nat.beq (:owner w) (:owner r))))
  (all_goals (simp [h1 h2 h3 h4 led-committed led-duplicate led-conflict led-refused-unknown])))

(a/theorem led-xfer-ok [l :- Led, x :- LedXfer, now :- Nat]
  (=> (= (:res (led-step l (LedCmd.xfer x now))) led-committed)
      (And (= (led-find-rcpt (:rcpts l) (:id x)) (Option.none LedRcpt))
      (And (= (led-shape-ok x) true)
      (And (= (led-units-ok l (:coords x)) true)
      (And (= (led-route-ok l x) true)
      (And (led-did l x now (:led (led-step l (LedCmd.xfer x now))))
      (And (= (:accts (:led (led-step l (LedCmd.xfer x now)))) (:accts l))
           (= (:units (:led (led-step l (LedCmd.xfer x now)))) (:units l)))))))))
  (simp only [led-step led-xfer])
  (cases hr (led-find-rcpt (:rcpts l) (:id x)))
  (case (some r) (intro hc) (exact (absurd hc (led-replay-ne l x r))))
  (case none
    (cases hs (led-shape-ok x))
    (case false (intro hc) (simp [led-committed led-refused-shape] at hc))
    (case true
      (cases hu (led-units-ok l (:coords x)))
      (case false
        (intro hc)
        (have ok := (led-commit-ok _ _ _ _ _ hc))
        (simp [led-refused-unknown] at ok))
      (case true
        (intro hc)
        (have ok := (led-commit-ok _ _ _ _ _ hc))
        (obtain [o1 o2 o3 o4 o5] := ok)
        (exact (And.intro rfl (And.intro rfl (And.intro rfl (And.intro o1 (And.intro o3 (And.intro o4 o5)))))))))))

(a/theorem led-alloc-ok [l :- Led, w :- LedWallet, x :- LedXfer, now :- Nat]
  (=> (= (:res (led-step l (LedCmd.alloc w x now))) led-committed)
      (And (= (led-find-rcpt (:rcpts l) (:id x)) (Option.none LedRcpt))
      (And (= (led-purpose-ok (:purpose w)) true)
      (And (= (led-shape-ok x) true)
      (And (= (led-has-acct l (:id w)) false)
      (And (= (led-alloc-guard l w x) 0)
      (And (= (led-route-ok (led-add-acct l (led-wallet-acct w)) x) true)
      (And (led-did l x now (:led (led-step l (LedCmd.alloc w x now))))
      (And (= (:accts (:led (led-step l (LedCmd.alloc w x now)))) (List.cons LedAcct (led-wallet-acct w) (:accts l)))
           (= (:units (:led (led-step l (LedCmd.alloc w x now)))) (:units l)))))))))))
  (simp only [led-step led-alloc])
  (cases hr (led-find-rcpt (:rcpts l) (:id x)))
  (case (some r)
    (cases hp (led-purpose-ok (:purpose w)))
    (case false (intro hc) (simp [led-committed led-refused-shape] at hc))
    (case true
      (cases hf (led-find-acct (:accts l) (:id w)))
      (case none (intro hc) (simp [led-committed led-refused-route] at hc))
      (case (some a)
        (simp only [hr hp hf])
        (cases hd (Nat.beq (led-reopen l w a) led-duplicate))
        (case false (simp only [hd]) (intro hc) (exact (absurd hc (led-reopen-ne l w a))))
        (case true (simp only [hd]) (intro hc) (exact (absurd hc (led-replay-ne l x r)))))))
  (case none
    (cases hp (led-purpose-ok (:purpose w)))
    (case false (intro hc) (simp [led-committed led-refused-shape] at hc))
    (case true
      (cases hs (led-shape-ok x))
      (case false (intro hc) (simp [led-committed led-refused-shape] at hc))
      (case true
        (cases ha (led-has-acct l (:id w)))
        (case true (intro hc) (simp [led-committed led-refused-exists] at hc))
        (case false
          (intro hc)
          (have ok := (led-commit-ok _ _ _ _ _ hc))
          (obtain [o1 o2 o3 o4 o5] := ok)
          (simp only [led-did led-add-acct] at o3)
          (simp only [led-add-acct] at o4 o5)
          (exact (And.intro rfl (And.intro rfl (And.intro rfl (And.intro rfl (And.intro o2 (And.intro o1 (And.intro o3 (And.intro o4 o5))))))))))))))


(a/theorem led-guard-units [l :- Led, w :- LedWallet, x :- LedXfer]
  (=> (= (led-alloc-guard l w x) 0) (= (led-units-ok l (:coords x)) true))
  (simp only [led-alloc-guard])
  (cases h1 (Bool.and (led-ent-run l (:owner w)) (Bool.and (Nat.beq (:kind x) led-grant) (Nat.beq (:dst x) (:id w)))))
  (case false (simp [led-refused-run]))
  (case true
    (cases h2 (led-ent-terminal l (:owner w)))
    (case true (simp [led-refused-terminal]))
    (case false
      (cases h3 (led-units-ok l (:coords x)))
      (case false (simp [led-refused-unknown]))
      (case true (intro h) (rfl)))))

(a/theorem led-kind-has [l :- Led, y :- Nat]
  (=> (Not (= (led-kind-of l y) 3)) (= (led-has-acct l y) true))
  (intro hk)
  (cases hf (led-find-acct (:accts l) y))
  (case none (simp [led-kind-of hf] at hk))
  (case (some r) (simp [led-has-acct hf])))

(a/theorem led-units-ok-eq [l1 :- Led, l2 :- Led, v :- (List LedCoord)]
  (=> (= (:units l1) (:units l2)) (= (led-units-ok l1 v) (led-units-ok l2 v)))
  (intro h)
  (induction v)
  (case nil (simp [led-units-ok]))
  (case (cons c t ih) (simp only [led-units-ok h ih])))

(a/theorem led-has-acct-eq [l1 :- Led, l2 :- Led, y :- Nat]
  (=> (= (:accts l1) (:accts l2)) (= (led-has-acct l1 y) (led-has-acct l2 y)))
  (intro h)
  (simp only [led-has-acct h]))

;; what every committed command that carries a transfer did
(a/theorem led-step-did [l :- Led, c :- LedCmd, x :- LedXfer]
  (=> (= (:res (led-step l c)) led-committed) (= (led-cmd-xfer c) (Option.some LedXfer x))
      (And (led-did l x (led-cmd-now c) (:led (led-step l c)))
      (And (= (led-shape-ok x) true)
      (And (= (led-find-rcpt (:rcpts l) (:id x)) (Option.none LedRcpt))
      (And (= (led-units-ok (:led (led-step l c)) (:coords x)) true)
           (And (= (led-has-acct (:led (led-step l c)) (:src x)) true)
                (= (led-has-acct (:led (led-step l c)) (:dst x)) true)))))))
  (intros hc hx)
  (cases c)
  (case (xfer x2 now)
    (have e := (Option.some.inj hx))
    (subst e)
    (have ok := (led-xfer-ok _ _ _ hc))
    (obtain [o1 o2 o3 o4 o5 o6 o7] := ok)
    (have rk := (led-route-kinds _ _ o4))
    (obtain [ks kd kd0] := rk)
    (have hs := (led-kind-has _ _ ks))
    (have hd := (led-kind-has _ _ kd))
    (rw [(Eq.symm (led-has-acct-eq _ _ (:src x2) o6))] at hs)
    (rw [(Eq.symm (led-has-acct-eq _ _ (:dst x2) o6))] at hd)
    (rw [(Eq.symm (led-units-ok-eq _ _ (:coords x2) o7))] at o3)
    (exact (And.intro o5 (And.intro o2 (And.intro o1 (And.intro o3 (And.intro hs hd)))))))
  (case (open w) (cases hx))
  (case (alloc w x2 now)
    (have e := (Option.some.inj hx))
    (subst e)
    (have ok := (led-alloc-ok _ _ _ _ hc))
    (obtain [o1 o2 o3 o4 o5 o6 o7 o8 o9] := ok)
    (have rk := (led-route-kinds _ _ o6))
    (obtain [ks kd kd0] := rk)
    (have hs := (led-kind-has _ _ ks))
    (have hd := (led-kind-has _ _ kd))
    (have hu := (led-guard-units _ _ _ o5))
    (rw [(Eq.symm (led-has-acct-eq _ (led-add-acct l (led-wallet-acct w)) (:src x2) o8))] at hs)
    (rw [(Eq.symm (led-has-acct-eq _ (led-add-acct l (led-wallet-acct w)) (:dst x2) o8))] at hd)
    (rw [(Eq.symm (led-units-ok-eq _ _ (:coords x2) o9))] at hu)
    (exact (And.intro o7 (And.intro o3 (And.intro o1 (And.intro hu (And.intro hs hd)))))))
  (case (unit u) (cases hx)))

;; ---------------------------------------------------------------------------
;; Vectors

(a/theorem led-amount-absent [v :- (List LedCoord), k :- Nat]
  (=> (= (led-has-com v k) false) (= (led-amount v k) 0))
  (induction v)
  (case nil (intro h) (simp [led-amount]))
  (case (cons h t ih)
    (intro hc)
    (simp only [led-has-com Bool.or_eq_false_iff] at hc)
    (obtain [h1 h2] := hc)
    (simp [led-amount h1 (ih h2)])))

(a/theorem led-has-com-mem [v :- (List LedCoord), c :- LedCoord]
  (=> (List.Mem c v) (= (led-has-com v (:com c)) true))
  (intro hm)
  (induction hm)
  (case (head t) (simp [led-has-com]))
  (case (tail h t hm2 ih) (simp [led-has-com ih])))

(a/theorem led-not-true [b :- Bool] (=> (= (Bool.not b) true) (= b false))
  (cases b) (all_goals (simp)))

(a/theorem led-amount-mem [v :- (List LedCoord), c :- LedCoord]
  (=> (= (led-distinct v) true) (List.Mem c v) (= (led-amount v (:com c)) (:amt c)))
  (intros hd hm)
  (induction hm)
  (case (head t)
    (simp only [led-distinct Bool.and_eq_true] at hd)
    (obtain [h1 h2] := hd)
    (simp [led-amount (led-amount-absent _ _ (led-not-true _ h1))]))
  (case (tail h t hm2 ih)
    (simp only [led-distinct Bool.and_eq_true] at hd)
    (obtain [h1 h2] := hd)
    (have r := (ih h2))
    (have m := (led-has-com-mem _ _ hm2))
    (have f := (led-not-true _ h1))
    (have ne (Not (= (:com h) (:com c))))
    (intro e) (rw [e] at f) (rw [m] at f) (exact (Bool.noConfusion f))
    (simp [led-amount (led-beq-ne _ _ ne) r])))

(a/theorem led-shape-facts [x :- LedXfer]
  (=> (= (led-shape-ok x) true)
      (And (Not (= (:src x) (:dst x))) (= (led-distinct (:coords x)) true)))
  (intro hs)
  (simp only [led-shape-ok Bool.and_eq_true] at hs)
  (obtain [[k1 k2] [k3 [k4 k5]]] := hs)
  (constructor)
  (next (intro e) (rw [e] at k2) (simp at k2))
  (next (exact k5)))

;; ---------------------------------------------------------------------------
;; led-guarded

;; Theorem (led-guarded): a committed transfer from a wallet had, on every coordinate (k, a) of its
;; vector, at least a of k in its source, and leaves exactly that much less
(a/theorem led-guarded [l :- Led, c :- LedCmd, x :- LedXfer, h :- LedCoord]
  (=> (= (:res (led-step l c)) led-committed) (= (led-cmd-xfer c) (Option.some LedXfer x))
      (Not (= (:src x) led-source)) (List.Mem h (:coords x))
      (And (<= (:amt h) ((:bal l) (:src x) (:com h)))
           (= (+ ((:bal (:led (led-step l c))) (:src x) (:com h)) (:amt h)) ((:bal l) (:src x) (:com h)))))
  (intros hc hx hs hm)
  (have d := (led-step-did _ _ _ hc hx))
  (obtain [d1 d2 d3 d4 d5 d6] := d)
  (simp only [led-did] at d1)
  (obtain [di dm dr] := d1)
  (have sf := (led-shape-facts _ d2))
  (obtain [ne dist] := sf)
  (have am := (led-amount-mem _ _ dist hm))
  (have e := (di (:src x) (:com h)))
  (simp only [am led-dr led-cr Nat.beq_refl (led-beq-ne _ _ hs) (led-beq-ne _ _ ne) Bool.true_and Bool.not_false] at e)
  (constructor)
  (omega)
  (simp at e)
  (exact e))

;; ---------------------------------------------------------------------------
;; led-atomic

;; Theorem (led-atomic): any outcome other than committed leaves the ledger as it was
(a/theorem led-atomic [l :- Led, c :- LedCmd]
  (=> (Not (= (:res (led-step l c)) led-committed)) (= (:led (led-step l c)) l))
  (cases c)
  (case (xfer x now)
    (simp only [led-step led-xfer])
    (cases hr (led-find-rcpt (:rcpts l) (:id x)))
    (case (some r) (simp only [hr]) (intro hn) (trivial))
    (case none
      (simp only [hr])
      (cases hs (led-shape-ok x))
      (case false (simp only [hs]) (intro hn) (trivial))
      (case true (simp only [hs]) (exact (led-commit-refused _ _ _ _ _)))))
  (case (open w)
    (simp only [led-step led-open])
    (cases hp (led-purpose-ok (:purpose w)))
    (case false (simp only [hp]) (intro hn) (trivial))
    (case true
      (simp only [hp])
      (cases hf (led-find-acct (:accts l) (:id w)))
      (case (some r) (simp only [hf]) (intro hn) (trivial))
      (case none
        (simp only [hf])
        (cases ho (Bool.and (Bool.not (Nat.beq (:owner w) 0)) (Bool.not (led-ent-exists l (:owner w)))))
        (case true (simp only [ho]) (intro hn) (trivial))
        (case false
          (simp only [ho])
          (cases hb (led-run-bad l w))
          (case true (simp only [hb]) (intro hn) (trivial))
          (case false (simp only [hb]) (intro hn) (first (exact (absurd True.intro hn)) (exact (absurd rfl hn)) (exact (False.elim hn))))))))
  (case (alloc w x now)
    (simp only [led-step led-alloc])
    (cases hr (led-find-rcpt (:rcpts l) (:id x)))
    (case (some r)
      (simp only [hr])
      (cases hp (led-purpose-ok (:purpose w)))
      (case false (simp only [hp]) (intro hn) (trivial))
      (case true
        (simp only [hp])
        (cases hf (led-find-acct (:accts l) (:id w)))
        (case none (simp only [hf]) (intro hn) (trivial))
        (case (some a)
          (simp only [hf])
          (cases hd (Nat.beq (led-reopen l w a) led-duplicate))
          (case false (simp only [hd]) (intro hn) (trivial))
          (case true (simp only [hd]) (intro hn) (trivial)))))
    (case none
      (simp only [hr])
      (cases hs (Bool.and (led-purpose-ok (:purpose w)) (led-shape-ok x)))
      (case false (simp only [hs]) (intro hn) (trivial))
      (case true
        (simp only [hs])
        (cases ha (led-has-acct l (:id w)))
        (case true (simp only [ha]) (intro hn) (trivial))
        (case false (simp only [ha]) (exact (led-commit-refused _ _ _ _ _))))))
  (case (unit u)
    (simp only [led-step led-unit])
    (cases hm (led-nat-mem u (:units l)))
    (case true (simp only [hm]) (intro hn) (trivial))
    (case false (simp only [hm]) (intro hn) (first (exact (absurd True.intro hn)) (exact (absurd rfl hn)) (exact (False.elim hn))))))

;; Theorem (led-atomic, committed half): a committed transfer changes a balance only at its source
;; or destination, and only in a commodity of its vector
(a/theorem led-frame-acct [l :- Led, c :- LedCmd, x :- LedXfer, y :- Nat, k :- Nat]
  (=> (= (:res (led-step l c)) led-committed) (= (led-cmd-xfer c) (Option.some LedXfer x))
      (Not (= y (:src x))) (Not (= y (:dst x)))
      (= ((:bal (:led (led-step l c))) y k) ((:bal l) y k)))
  (intros hc hx hs hd)
  (have d := (led-step-did _ _ _ hc hx))
  (obtain [d1 d2 d3 d4 d5 d6] := d)
  (simp only [led-did] at d1)
  (obtain [di dm dr] := d1)
  (have e := (di y k))
  (simp only [led-dr led-cr (led-beq-ne _ _ hs) (led-beq-ne _ _ hd) Bool.false_and] at e)
  (simp at e)
  (exact e))

(a/theorem led-frame-com [l :- Led, c :- LedCmd, x :- LedXfer, y :- Nat, k :- Nat]
  (=> (= (:res (led-step l c)) led-committed) (= (led-cmd-xfer c) (Option.some LedXfer x))
      (= (led-has-com (:coords x) k) false)
      (And (= ((:bal (:led (led-step l c))) y k) ((:bal l) y k))
           (= ((:minted (:led (led-step l c))) k) ((:minted l) k))))
  (intros hc hx hk)
  (have d := (led-step-did _ _ _ hc hx))
  (obtain [d1 d2 d3 d4 d5 d6] := d)
  (simp only [led-did] at d1)
  (obtain [di dm dr] := d1)
  (have e := (di y k))
  (have m := (dm k))
  (have z := (led-amount-absent _ _ hk))
  (simp only [z led-dr led-cr led-mr] at e m)
  (simp at e m)
  (exact (And.intro e m)))

;; ---------------------------------------------------------------------------
;; led-receipt-once

;; Theorem (led-receipt-once): in every reachable ledger, each transfer id has at most one receipt
(a/theorem led-receipt-once [l :- Led]
  (=> (LReach l) (= (led-nat-nodup (led-rcpt-ids (:rcpts l))) true))
  (intro hr)
  (have i := (led-reach-inv l hr))
  (simp only [led-inv] at i)
  (obtain [i1 i2 i3 i4 i5 i6 i7] := i)
  (exact i5))

;; a request with a receipt: the same command is a duplicate, a different one a conflict; neither writes
(a/theorem led-dup [l :- Led, x :- LedXfer, now :- Nat, r :- LedRcpt]
  (=> (= (led-find-rcpt (:rcpts l) (:id x)) (Option.some LedRcpt r))
      (= (led-units-ok l (:coords x)) true) (= (led-distinct (:coords x)) true)
      (= (Bool.and (led-has-acct l (:src x)) (led-has-acct l (:dst x))) true)
      (= (led-same r x) true)
      (= (led-step l (LedCmd.xfer x now)) (LedOut.mk l led-duplicate)))
  (intros hr hu hd ha hs)
  (simp only [led-step led-xfer led-replay hr hu hd ha hs]))

(a/theorem led-conflict-id [l :- Led, x :- LedXfer, now :- Nat, r :- LedRcpt]
  (=> (= (led-find-rcpt (:rcpts l) (:id x)) (Option.some LedRcpt r))
      (= (led-units-ok l (:coords x)) true) (= (led-distinct (:coords x)) true)
      (= (Bool.and (led-has-acct l (:src x)) (led-has-acct l (:dst x))) true)
      (= (led-same r x) false)
      (= (led-step l (LedCmd.xfer x now)) (LedOut.mk l led-conflict)))
  (intros hr hu hd ha hs)
  (simp only [led-step led-xfer led-replay hr hu hd ha hs]))

(a/theorem led-within-of [v :- (List LedCoord), w :- (List LedCoord)]
  (=> (forall [c :- LedCoord] (=> (List.Mem c v)
         (And (= (led-has-com w (:com c)) true) (= (led-amount w (:com c)) (:amt c)))))
      (= (led-within v w) true))
  (induction v)
  (case nil (intro h) (simp [led-within]))
  (case (cons h t ih)
    (intro hall)
    (have hh := (hall h (List.Mem.head t)))
    (obtain [a1 a2] := hh)
    (have rest := (ih (fn [c :- LedCoord] (fn [m :- (List.Mem c t)] (hall c (List.Mem.tail h m))))))
    (simp [led-within a1 a2 rest])))

(a/theorem led-same-self [x :- LedXfer, now :- Nat]
  (=> (= (led-distinct (:coords x)) true) (= (led-same (led-rcpt-of x now) x) true))
  (intro hd)
  (have wi := (led-within-of (:coords x) (:coords x)
                (fn [c :- LedCoord] (fn [m :- (List.Mem c (:coords x))]
                  (And.intro (led-has-com-mem _ _ m) (led-amount-mem _ _ hd m))))))
  (simp only [led-same led-rcpt-of led-same-vec wi Nat.beq_refl Bool.and_true Bool.true_and])
  (cases he (:eff x))
  (all_goals (cases hp (:posted x)))
  (all_goals (simp [led-opt-ok led-or he hp])))

;; Theorem (led-receipt-once, exact replay): the command a commit carried, replayed (with any clock),
;; is a duplicate and writes nothing
(a/theorem led-replay-dup [l :- Led, c :- LedCmd, x :- LedXfer, now :- Nat]
  (=> (= (:res (led-step l c)) led-committed) (= (led-cmd-xfer c) (Option.some LedXfer x))
      (= (led-step (:led (led-step l c)) (LedCmd.xfer x now)) (LedOut.mk (:led (led-step l c)) led-duplicate)))
  (intros hc hx)
  (have d := (led-step-did _ _ _ hc hx))
  (obtain [d1 d2 d3 d4 d5 d6] := d)
  (simp only [led-did] at d1)
  (obtain [di dm dr] := d1)
  (have sf := (led-shape-facts _ d2))
  (obtain [ne dist] := sf)
  (have hr (= (led-find-rcpt (:rcpts (:led (led-step l c))) (:id x))
              (Option.some LedRcpt (led-rcpt-of x (led-cmd-now c)))))
  (rw [dr]) (simp [led-find-rcpt led-rcpt-of])
  (have ha (= (Bool.and (led-has-acct (:led (led-step l c)) (:src x)) (led-has-acct (:led (led-step l c)) (:dst x))) true))
  (simp [d5 d6])
  (exact (led-dup _ _ _ _ hr d4 dist ha (led-same-self _ _ dist))))

;; ---------------------------------------------------------------------------
;; led-conserved, led-replay

;; Theorem (led-conserved): per commodity, what all accounts hold (wallets and the sink; the source
;; holds nothing, led-source-empty) is exactly what was minted
(a/theorem led-conserved [l :- Led, k :- Nat]
  (=> (LReach l) (= (led-held l k) ((:minted l) k)))
  (intro hr)
  (have i := (led-reach-inv l hr))
  (simp only [led-inv] at i)
  (obtain [i1 i2 i3 i4 i5 i6 i7] := i)
  (exact (i3 k)))

(a/theorem led-source-empty [l :- Led, k :- Nat]
  (=> (LReach l) (= ((:bal l) led-source k) 0))
  (intro hr)
  (have i := (led-reach-inv l hr))
  (simp only [led-inv] at i)
  (obtain [i1 i2 i3 i4 i5 i6 i7] := i)
  (exact (i7 k)))

;; Theorem (led-replay): every balance is what the receipts credited minus what they debited (for
;; the source, what it minted is its debits); a sum, so the receipts' order does not matter
(a/theorem led-replay-bal [l :- Led, y :- Nat, k :- Nat]
  (=> (LReach l)
      (= (+ (led-credits (:rcpts l) y k) (led-src-term y ((:minted l) k)))
         (+ (led-debits (:rcpts l) y k) ((:bal l) y k))))
  (intro hr)
  (have i := (led-reach-inv l hr))
  (simp only [led-inv] at i)
  (obtain [i1 i2 i3 i4 i5 i6 i7] := i)
  (exact (i4 y k)))

;; ---------------------------------------------------------------------------
;; led-accounts

;; re-opening with the same purpose (and the same owner, when one is named) is a duplicate
(a/theorem led-open-dup [l :- Led, w :- LedWallet, r :- LedAcct]
  (=> (= (led-purpose-ok (:purpose w)) true)
      (= (led-find-acct (:accts l) (:id w)) (Option.some LedAcct r))
      (= (:purpose r) (:purpose w))
      (Or (= (:owner w) 0) (And (= (led-ent-exists l (:owner w)) true) (= (:owner w) (:owner r))))
      (= (led-step l (LedCmd.open w)) (LedOut.mk l led-duplicate)))
  (intros hp hf he ho)
  (simp only [led-step led-open led-reopen hp hf he Nat.beq_refl])
  (cases ho)
  (case (inl h0) (simp [h0]))
  (case (inr h1)
    (obtain [x1 x2] := h1)
    (cases h0 (Nat.beq (:owner w) 0))
    (all_goals (simp [h0 x1 x2]))))

;; ... a different purpose, or a different named (existing) owner, is a conflict
(a/theorem led-open-conflict [l :- Led, w :- LedWallet, r :- LedAcct]
  (=> (= (led-purpose-ok (:purpose w)) true)
      (= (led-find-acct (:accts l) (:id w)) (Option.some LedAcct r))
      (Or (Not (= (:purpose r) (:purpose w)))
          (And (Not (= (:owner w) 0)) (And (= (led-ent-exists l (:owner w)) true) (Not (= (:owner w) (:owner r))))))
      (= (led-step l (LedCmd.open w)) (LedOut.mk l led-conflict)))
  (intros hp hf ho)
  (simp only [led-step led-open led-reopen hp hf])
  (cases ho)
  (case (inl h0) (simp [(led-beq-ne _ _ h0)]))
  (case (inr h1)
    (obtain [x1 [x2 x3]] := h1)
    (cases hq (Nat.beq (:purpose r) (:purpose w)))
    (all_goals (simp [hq (led-beq-ne _ _ x1) x2 (led-beq-ne _ _ x3)]))))

;; a committed opening adds exactly the new wallet
(a/theorem led-open-new [l :- Led, w :- LedWallet]
  (=> (= (:res (led-step l (LedCmd.open w))) led-committed)
      (And (= (led-find-acct (:accts l) (:id w)) (Option.none LedAcct))
           (= (:led (led-step l (LedCmd.open w))) (led-add-acct l (led-wallet-acct w)))))
  (simp only [led-step led-open])
  (cases hp (led-purpose-ok (:purpose w)))
  (case false (simp [led-committed led-refused-shape]))
  (case true
    (simp only [hp])
    (cases hf (led-find-acct (:accts l) (:id w)))
    (case (some r) (simp only [hf]) (intro hc) (exact (absurd hc (led-reopen-ne l w r))))
    (case none
      (simp only [hf])
      (cases ho (Bool.and (Bool.not (Nat.beq (:owner w) 0)) (Bool.not (led-ent-exists l (:owner w)))))
      (case true (simp [ho led-committed led-refused-unknown]))
      (case false
        (simp only [ho])
        (cases hb (led-run-bad l w))
        (case true (simp [hb led-committed led-refused-shape]))
        (case false (simp [hb]))))))

;; Theorem (led-accounts, allocation): a Run allocation commits its wallet and its first grant
;; together: before it neither existed, after it both do
(a/theorem led-alloc-together [l :- Led, w :- LedWallet, x :- LedXfer, now :- Nat]
  (=> (= (:res (led-step l (LedCmd.alloc w x now))) led-committed)
      (And (= (led-find-acct (:accts l) (:id w)) (Option.none LedAcct))
      (And (= (led-find-rcpt (:rcpts l) (:id x)) (Option.none LedRcpt))
      (And (= (:accts (:led (led-step l (LedCmd.alloc w x now)))) (List.cons LedAcct (led-wallet-acct w) (:accts l)))
           (= (:rcpts (:led (led-step l (LedCmd.alloc w x now)))) (List.cons LedRcpt (led-rcpt-of x now) (:rcpts l)))))))
  (intro hc)
  (have ok := (led-alloc-ok _ _ _ _ hc))
  (obtain [o1 o2 o3 o4 o5 o6 o7 o8 o9] := ok)
  (simp only [led-did] at o7)
  (obtain [p1 p2 p3] := o7)
  (exact (And.intro (led-has-acct-none _ _ o4) (And.intro o1 (And.intro o8 p3)))))

;; ... and never a first grant to a terminal Run: the owner is a Run, live, and the grant goes into
;; its wallet
(a/theorem led-alloc-live [l :- Led, w :- LedWallet, x :- LedXfer, now :- Nat]
  (=> (= (:res (led-step l (LedCmd.alloc w x now))) led-committed)
      (And (= (led-ent-run l (:owner w)) true)
      (And (= (led-ent-terminal l (:owner w)) false)
      (And (= (:kind x) led-grant) (= (:dst x) (:id w))))))
  (intro hc)
  (have ok := (led-alloc-ok _ _ _ _ hc))
  (obtain [o1 o2 o3 o4 o5 o6 o7 o8 o9] := ok)
  (simp only [led-alloc-guard] at o5)
  (cases h1 (Bool.and (led-ent-run l (:owner w)) (Bool.and (Nat.beq (:kind x) led-grant) (Nat.beq (:dst x) (:id w)))))
  (case false (simp [h1 led-refused-run] at o5))
  (case true
    (simp only [Bool.and_eq_true] at h1)
    (obtain [r1 [r2 r3]] := h1)
    (cases h2 (led-ent-terminal l (:owner w)))
    (case true (simp [r1 r2 r3 h2 led-refused-terminal] at o5))
    (case false
      (exact (And.intro r1 (And.intro rfl (And.intro (Nat.eq_of_beq_eq_true r2) (Nat.eq_of_beq_eq_true r3))))))))
