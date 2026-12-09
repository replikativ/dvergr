(ns dvergr.formal.ledger.theorems
  "Stage 0a's theorems (formal/README.md states each in plain words).

    led-conserved      LReach l -> held l k = minted l k              (held: every account's balance)
    led-source-empty   LReach l -> bal l source k = 0
    led-conserved-wallets  LReach l -> wallets l k + bal l sink k = minted l k   (the note's form)
    led-guarded        a committed transfer from a wallet: every coordinate (k, a) had a <= bal src k,
                       and bal' src k + a = bal src k
    led-atomic         an outcome other than committed leaves the ledger unchanged
    led-frame-acct     a committed transfer changes balances only at its source and destination
    led-frame-com      ... and only in its vector's commodities (minted likewise)
    led-receipt-once   LReach l -> receipt ids are distinct
    led-dup            a transfer command whose receipt exists and matches is a duplicate, unchanged ledger
    led-conflict-id    ... and one that does not match is a conflict, unchanged ledger (transfers only)
    led-replay-dup     on the ledger right after a commit, the transfer it carried, replayed as a
                       transfer command with any clock, is a duplicate
    led-replay-bal     LReach l -> credits + (minted, for the source) = debits + balance,
                       per account and commodity, summed over the receipts
    led-open-dup       re-opening with the same purpose (and owner, if named) is a duplicate
    led-open-conflict  a different purpose, or a different named owner, is a conflict
    led-open-new       a committed opening adds exactly the new wallet
    led-alloc-together a committed Run allocation's grant has a new receipt id; its wallet is added
                       with it, or already the one the allocation asserts (no account changes)
    led-alloc-live     ... the allocation's grant goes into the wallet of a Run that is not terminal
    led-alloc-replay-dup  right after a committed allocation, the same allocation is a duplicate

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
      (And (= (:units (:led (led-commit l l1 x now g))) (:units l1))
           (= (:ents (:led (led-commit l l1 x now g))) (:ents l1))))))))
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
        (simp only [led-commit hro hp hg led-did led-add-rcpt fr fa fu fe])
        (exact (And.intro True.intro (And.intro g0 (And.intro (And.intro pb (And.intro pm True.intro))
                 (And.intro True.intro (And.intro True.intro True.intro))))))))))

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
        (obtain [o1 o2 o3 o4 o5 o6] := ok)
        (exact (And.intro rfl (And.intro rfl (And.intro rfl (And.intro o1 (And.intro o3 (And.intro o4 o5)))))))))))

(a/theorem led-alloc-g-zero [l :- Led, w :- LedWallet, x :- LedXfer, b :- Bool]
  (=> (= (led-alloc-g l w x b) 0) (= (led-alloc-guard l w x) 0))
  (simp only [led-alloc-g])
  (cases hg (Nat.beq (led-alloc-guard l w x) 0))
  (case true (intro h) (exact (Nat.eq_of_beq_eq_true hg)))
  (case false (intro h) (simp [hg] at h) (exact h)))

(a/theorem led-route-ok-eq [l1 :- Led, l2 :- Led, x :- LedXfer]
  (=> (= (:accts l1) (:accts l2)) (= (led-route-ok l1 x) (led-route-ok l2 x)))
  (intro h)
  (simp only [led-route-ok led-kind-of h]))

(a/theorem led-alloc-ok [l :- Led, w :- LedWallet, x :- LedXfer]
  (=> (= (:res (led-step l (LedCmd.alloc w x))) led-committed)
      (And (= (led-find-rcpt (:rcpts l) (:id x)) (Option.none LedRcpt))
      (And (= (led-purpose-ok (:purpose w)) true)
      (And (= (led-shape-ok x) true)
      (And (= (led-has-eff x) true)
      (And (= (led-alloc-guard l w x) 0)
      (And (= (led-route-ok (:led (led-step l (LedCmd.alloc w x))) x) true)
      (And (led-did l x (led-or (:eff x) 0) (:led (led-step l (LedCmd.alloc w x))))
      (And (Or (And (= (led-find-acct (:accts l) (:id w)) (Option.none LedAcct))
                    (= (:accts (:led (led-step l (LedCmd.alloc w x)))) (List.cons LedAcct (led-wallet-acct w) (:accts l))))
               (And (= (led-alloc-match l w) true)
                    (= (:accts (:led (led-step l (LedCmd.alloc w x)))) (:accts l))))
           (And (= (:units (:led (led-step l (LedCmd.alloc w x)))) (:units l))
                (= (:ents (:led (led-step l (LedCmd.alloc w x)))) (:ents l))))))))))))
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
        (cases he (led-has-eff x))
        (case false (intro hc) (simp [led-committed led-refused-shape] at hc))
        (case true
          (cases ha (led-has-acct l (:id w)))
          (case false
            (intro hc)
            (have ok := (led-commit-ok _ _ _ _ _ hc))
            (obtain [o1 o2 o3 o4 o5 o6] := ok)
            (have g := (led-alloc-g-zero _ _ _ _ o2))
            (have rt := (Eq.trans (led-route-ok-eq _ _ x o4) o1))
            (simp only [led-did led-add-acct] at o3)
            (simp only [led-add-acct] at o4 o5 o6)
            (exact (And.intro rfl (And.intro rfl (And.intro rfl (And.intro rfl (And.intro g (And.intro rt
                     (And.intro o3 (And.intro (Or.inl (And.intro (led-has-acct-none _ _ ha) o4)) (And.intro o5 o6)))))))))))
          (case true
            (cases hm (led-alloc-match l w))
            (case false (intro hc) (simp [led-committed led-refused-exists] at hc))
            (case true
              (intro hc)
              (have ok := (led-commit-ok _ _ _ _ _ hc))
              (obtain [o1 o2 o3 o4 o5 o6] := ok)
              (have g := (led-alloc-g-zero _ _ _ _ o2))
              (have rt := (Eq.trans (led-route-ok-eq _ _ x o4) o1))
              (exact (And.intro rfl (And.intro rfl (And.intro rfl (And.intro rfl (And.intro g (And.intro rt
                       (And.intro o3 (And.intro (Or.inr (And.intro rfl o4)) (And.intro o5 o6)))))))))))))))))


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
  (case (alloc w x2)
    (have e := (Option.some.inj hx))
    (subst e)
    (have ok := (led-alloc-ok _ _ _ hc))
    (obtain [o1 o2 o3 o4 o5 o6 o7 o8 o9 o10] := ok)
    (have rk := (led-route-kinds _ _ o6))
    (obtain [ks kd kd0] := rk)
    (have hs := (led-kind-has _ _ ks))
    (have hd := (led-kind-has _ _ kd))
    (have hu := (led-guard-units _ _ _ o5))
    (rw [(Eq.symm (led-units-ok-eq _ _ (:coords x2) o9))] at hu)
    (exact (And.intro o7 (And.intro o3 (And.intro o1 (And.intro hu (And.intro hs hd)))))))
  (case (unit u d) (cases hx)))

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
  (case (alloc w x)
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
      (cases hs (Bool.and (led-purpose-ok (:purpose w)) (Bool.and (led-shape-ok x) (led-has-eff x))))
      (case false (simp only [hs]) (intro hn) (trivial))
      (case true
        (simp only [hs])
        (cases ha (led-has-acct l (:id w)))
        (case false (simp only [ha]) (exact (led-commit-refused _ _ _ _ _)))
        (case true
          (simp only [ha])
          (cases hm (led-alloc-match l w))
          (case false (simp only [hm]) (intro hn) (trivial))
          (case true (simp only [hm]) (exact (led-commit-refused _ _ _ _ _)))))))
  (case (unit u d)
    (simp only [led-step led-unit])
    (cases hm (led-nat-mem u (:units l)))
    (case true
      (simp only [hm])
      (cases hq (Nat.beq ((:udef l) u) d))
      (case true (simp only [hq]) (intro hn) (trivial))
      (case false
        (simp only [hq])
        (cases hu (led-com-used (:rcpts l) u))
        (case true (simp only [hu]) (intro hn) (trivial))
        (case false (simp only [hu]) (intro hn) (first (exact (absurd True.intro hn)) (exact (absurd rfl hn)) (exact (False.elim hn))))))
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

;; a transfer command with a receipt: the same command is a duplicate, a different one a conflict;
;; neither writes (an allocation's replay re-opens its wallet first: led-alloc)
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

;; Theorem (led-receipt-once, exact replay): on the ledger right after a commit, the transfer that
;; commit carried, replayed as a transfer command (with any clock), is a duplicate and writes nothing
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

;; Theorem (led-accounts, allocation): a committed Run allocation's grant is a new receipt id, carries
;; its effective date, and its receipt is added (dated by the request: this path has no clock). The
;; wallet is added with it, or it already existed exactly as the allocation asserts it (Kontor
;; commits that re-allocation; Datahike re-asserts the wallet as a no-op) and the accounts do not
;; change. Such an existing wallet may already hold funds from plain grants: the allocation's grant
;; need not be the wallet's first.
(a/theorem led-alloc-together [l :- Led, w :- LedWallet, x :- LedXfer]
  (=> (= (:res (led-step l (LedCmd.alloc w x))) led-committed)
      (And (= (led-find-rcpt (:rcpts l) (:id x)) (Option.none LedRcpt))
      (And (= (led-has-eff x) true)
      (And (= (:rcpts (:led (led-step l (LedCmd.alloc w x)))) (List.cons LedRcpt (led-rcpt-of x (led-or (:eff x) 0)) (:rcpts l)))
           (Or (And (= (led-find-acct (:accts l) (:id w)) (Option.none LedAcct))
                    (= (:accts (:led (led-step l (LedCmd.alloc w x)))) (List.cons LedAcct (led-wallet-acct w) (:accts l))))
               (And (= (led-alloc-match l w) true)
                    (= (:accts (:led (led-step l (LedCmd.alloc w x)))) (:accts l))))))))
  (intro hc)
  (have ok := (led-alloc-ok _ _ _ hc))
  (obtain [o1 o2 o3 o4 o5 o6 o7 o8 o9 o10] := ok)
  (simp only [led-did] at o7)
  (obtain [p1 p2 p3] := o7)
  (exact (And.intro o1 (And.intro o4 (And.intro p3 o8)))))

;; ... and the allocation's grant goes to a live Run: the owner is a Run, not terminal, and the grant
;; goes into the allocated wallet. (This constrains the allocation command only; a plain grant or
;; return into a terminal Run's wallet is a transfer, which this does not cover.)
(a/theorem led-alloc-live [l :- Led, w :- LedWallet, x :- LedXfer]
  (=> (= (:res (led-step l (LedCmd.alloc w x))) led-committed)
      (And (= (led-ent-run l (:owner w)) true)
      (And (= (led-ent-terminal l (:owner w)) false)
      (And (= (:kind x) led-grant) (= (:dst x) (:id w))))))
  (intro hc)
  (have ok := (led-alloc-ok _ _ _ hc))
  (obtain [o1 o2 o3 o4 o5 o6 o7 o8 o9 o10] := ok)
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

;; an allocation whose receipt exists, whose wallet re-opens as a duplicate and whose transfer
;; replays as a duplicate, is a duplicate and writes nothing
(a/theorem led-alloc-dup [l :- Led, w :- LedWallet, x :- LedXfer, r :- LedRcpt, a :- LedAcct]
  (=> (= (led-find-rcpt (:rcpts l) (:id x)) (Option.some LedRcpt r))
      (= (led-purpose-ok (:purpose w)) true)
      (= (led-find-acct (:accts l) (:id w)) (Option.some LedAcct a))
      (= (led-reopen l w a) led-duplicate)
      (= (led-replay l x r) led-duplicate)
      (= (led-step l (LedCmd.alloc w x)) (LedOut.mk l led-duplicate)))
  (intros hr hp hf ho hy)
  (simp only [led-step led-alloc hr hp hf ho hy Nat.beq_refl]))

(a/theorem led-reopen-dup [l :- Led, w :- LedWallet, a :- LedAcct]
  (=> (= (:purpose a) (:purpose w))
      (Or (= (:owner w) 0) (And (= (led-ent-exists l (:owner w)) true) (= (:owner w) (:owner a))))
      (= (led-reopen l w a) led-duplicate))
  (intros he ho)
  (simp only [led-reopen he Nat.beq_refl])
  (cases ho)
  (case (inl h0) (simp [h0]))
  (case (inr h1)
    (obtain [x1 x2] := h1)
    (cases h0 (Nat.beq (:owner w) 0))
    (all_goals (simp [h0 x1 x2]))))

(a/theorem led-run-exists [l :- Led, y :- Nat]
  (=> (= (led-ent-run l y) true) (= (led-ent-exists l y) true))
  (intro h)
  (cases hf (led-find-ent (:ents l) y))
  (case none (simp [led-ent-run hf] at h))
  (case (some e) (simp [led-ent-exists hf])))

(a/theorem led-ent-exists-eq [l1 :- Led, l2 :- Led, y :- Nat]
  (=> (= (:ents l1) (:ents l2)) (= (led-ent-exists l1 y) (led-ent-exists l2 y)))
  (intro h)
  (simp only [led-ent-exists h]))

;; Theorem (led-receipt-once, allocation replay): on the ledger right after a committed allocation,
;; the same allocation (allocate-run!'s retry) is a duplicate and writes nothing
(a/theorem led-alloc-replay-dup [l :- Led, w :- LedWallet, x :- LedXfer]
  (=> (= (:res (led-step l (LedCmd.alloc w x))) led-committed)
      (= (led-step (:led (led-step l (LedCmd.alloc w x))) (LedCmd.alloc w x))
         (LedOut.mk (:led (led-step l (LedCmd.alloc w x))) led-duplicate)))
  (intro hc)
  (have ok := (led-alloc-ok _ _ _ hc))
  (obtain [o1 o2 o3 o4 o5 o6 o7 o8 o9 o10] := ok)
  (have lv := (led-alloc-live _ _ _ hc))
  (obtain [lv1 lv2 lv3 lv4] := lv)
  (have hx (= (led-cmd-xfer (LedCmd.alloc w x)) (Option.some LedXfer x)))
  (rfl)
  (have d := (led-step-did _ _ _ hc hx))
  (obtain [d1 d2 d3 d4 d5 d6] := d)
  (simp only [led-did] at d1)
  (obtain [di dm dr] := d1)
  (have sf := (led-shape-facts _ d2))
  (obtain [ne dist] := sf)
  (have hr (= (led-find-rcpt (:rcpts (:led (led-step l (LedCmd.alloc w x)))) (:id x))
              (Option.some LedRcpt (led-rcpt-of x (led-cmd-now (LedCmd.alloc w x))))))
  (rw [dr]) (simp [led-find-rcpt led-rcpt-of])
  (have ha (= (Bool.and (led-has-acct (:led (led-step l (LedCmd.alloc w x))) (:src x))
                        (led-has-acct (:led (led-step l (LedCmd.alloc w x))) (:dst x))) true))
  (simp [d5 d6])
  (have rd (= (led-replay (:led (led-step l (LedCmd.alloc w x))) x (led-rcpt-of x (led-cmd-now (LedCmd.alloc w x))))
              led-duplicate))
  (simp only [led-replay d4 dist ha (led-same-self x (led-cmd-now (LedCmd.alloc w x)) dist)])
  (have ex (= (led-ent-exists (:led (led-step l (LedCmd.alloc w x))) (:owner w)) true))
  (rw [(led-ent-exists-eq _ _ (:owner w) o10)])
  (exact (led-run-exists _ _ lv1))
  (cases o8)
  (case (inl hn)
    (obtain [f a] := hn)
    (have fa (= (led-find-acct (:accts (:led (led-step l (LedCmd.alloc w x)))) (:id w))
                (Option.some LedAcct (led-wallet-acct w))))
    (rw [a]) (simp [led-find-acct led-wallet-acct])
    (have ro := (led-reopen-dup _ w (led-wallet-acct w) rfl (Or.inr (And.intro ex rfl))))
    (exact (led-alloc-dup _ _ _ _ _ hr o2 fa ro rd)))
  (case (inr hm)
    (obtain [m a] := hm)
    (cases hf (led-find-acct (:accts l) (:id w)))
    (case none (simp [led-alloc-match hf] at m))
    (case (some a0)
      (have ms (= (led-acct-same a0 w) true))
      (simp only [led-alloc-match hf] at m) (exact m)
      (simp only [led-acct-same Bool.and_eq_true Bool.or_eq_true] at ms)
      (obtain [[k1 p1] [n1 ow]] := ms)
      (have fa (= (led-find-acct (:accts (:led (led-step l (LedCmd.alloc w x)))) (:id w)) (Option.some LedAcct a0)))
      (rw [a]) (exact hf)
      (have oo (Or (= (:owner w) 0)
                   (And (= (led-ent-exists (:led (led-step l (LedCmd.alloc w x))) (:owner w)) true) (= (:owner w) (:owner a0)))))
      (cases ow)
      (case (inl h0) (exact (Or.inl (Nat.eq_of_beq_eq_true h0))))
      (case (inr h1) (exact (Or.inr (And.intro ex (Eq.symm (Nat.eq_of_beq_eq_true h1))))))
      (have ro := (led-reopen-dup _ w a0 (Nat.eq_of_beq_eq_true p1) oo))
      (exact (led-alloc-dup _ _ _ _ _ hr o2 fa ro rd)))))

;; ---------------------------------------------------------------------------
;; Conservation as wallets + sink

;; an account is a wallet exactly when it is neither the source (0) nor the sink (1)
(a/defn led-row-ok [a :- LedAcct] Bool
  (if (Nat.blt led-sink (:id a)) (Nat.beq (:kind a) led-wallet-kind) (Bool.not (Nat.beq (:kind a) led-wallet-kind))))
(a/defn led-rows-ok [as :- (List LedAcct)] Bool
  (match as nil true (cons h t) (Bool.and (led-row-ok h) (led-rows-ok t))))

(a/defn led-wsum [f :- (=> Nat Nat), as :- (List LedAcct)] Nat
  (match as nil 0 (cons h t) (+ (if (Nat.beq (:kind h) led-wallet-kind) (f (:id h)) 0) (led-wsum f t))))

;; what the wallets hold of commodity k
(a/defn led-wallets [l :- Led, k :- Nat] Nat (led-wsum (fn [y :- Nat] ((:bal l) y k)) (:accts l)))

(a/defn led-inv2 [l :- Led] Prop
  (And (= (led-rows-ok (:accts l)) true) (= (led-kind-of l led-sink) led-sink-kind)))

(a/theorem led-sum-split [f :- (=> Nat Nat), as :- (List LedAcct)]
  (=> (= (led-nat-nodup (led-acct-ids as)) true) (= (led-rows-ok as) true)
      (= (led-sum f as)
         (+ (led-wsum f as)
            (+ (if (led-nat-mem led-source (led-acct-ids as)) (f led-source) 0)
               (if (led-nat-mem led-sink (led-acct-ids as)) (f led-sink) 0)))))
  (induction as)
  (case nil (intros h1 h2) (simp [led-sum led-wsum led-acct-ids led-nat-mem]))
  (case (cons h t ih)
    (intros hn hr)
    (simp only [led-acct-ids led-nat-nodup Bool.and_eq_true] at hn)
    (obtain [hm ht] := hn)
    (simp only [led-rows-ok Bool.and_eq_true] at hr)
    (obtain [ho hrt] := hr)
    (have r := (ih ht hrt))
    (simp only [led-sum led-wsum led-acct-ids led-nat-mem])
    (rw [r])
    (cases hb (Nat.blt led-sink (:id h)))
    (case true
      (simp only [led-row-ok hb] at ho)
      (simp only [Nat.blt_eq led-sink] at hb)
      (have n0 (Not (= (:id h) led-source))) (simp only [led-source]) (omega)
      (have n1 (Not (= (:id h) led-sink))) (simp only [led-sink]) (omega)
      (simp only [ho (led-beq-ne _ _ n0) (led-beq-ne _ _ n1) Bool.false_or])
      (try (simp))
      (omega))
    (case false
      (simp only [led-row-ok hb] at ho)
      (have hk := (led-not-true _ ho))
      (simp [Nat.blt_eq led-sink] at hb)
      (cases h0 (Nat.beq (:id h) led-source))
      (case true
        (have e0 := (Nat.eq_of_beq_eq_true h0))
        (rw [e0] at hm)
        (have m0 := (led-not-true _ hm))
        (have n1 (Not (= (:id h) led-sink))) (rw [e0]) (simp [led-source led-sink])
        (simp only [hk h0 m0 (led-beq-ne _ _ n1) Bool.false_or Bool.true_or])
        (rw [e0])
        (try (simp))
        (omega))
      (case false
        (have n0 := (Nat.ne_of_beq_eq_false h0))
        (have e1 (= (:id h) led-sink)) (simp only [led-source] at n0) (simp only [led-sink]) (omega)
        (have h1 := (Eq.trans (congrArg (fn [z :- Nat] (Nat.beq z led-sink)) e1) (Nat.beq_refl led-sink)))
        (rw [e1] at hm)
        (have m1 := (led-not-true _ hm))
        (simp only [hk h0 h1 m1 Bool.false_or Bool.true_or])
        (rw [e1])
        (try (simp))
        (omega)))))

(a/theorem led-inv2-accts [l1 :- Led, l2 :- Led]
  (=> (= (:accts l2) (:accts l1)) (led-inv2 l1) (led-inv2 l2))
  (intros h hi)
  (simp only [led-inv2 led-kind-of] at hi)
  (simp only [led-inv2 led-kind-of h])
  (exact hi))

(a/theorem led-inv2-add [l :- Led, l2 :- Led, w :- LedWallet]
  (=> (led-inv l) (led-inv2 l) (= (led-find-acct (:accts l) (:id w)) (Option.none LedAcct))
      (= (:accts l2) (List.cons LedAcct (led-wallet-acct w) (:accts l)))
      (led-inv2 l2))
  (intros hi h2 hf ha)
  (have fresh := (led-find-acct-none _ _ hf))
  (simp only [led-inv] at hi)
  (obtain [i1 i2 i3 i4 i5 i6 i7] := hi)
  (simp only [led-inv2] at h2)
  (obtain [r1 r2] := h2)
  (have k0 (Not (= (led-kind-of l led-source) 3))) (rw [i6]) (simp [led-source-kind])
  (have k1 (Not (= (led-kind-of l led-sink) 3))) (rw [r2]) (simp [led-sink-kind])
  (have n0 := (led-mem-ne _ _ _ fresh (led-kind-of-mem _ _ k0)))
  (have n1 := (led-mem-ne _ _ _ fresh (led-kind-of-mem _ _ k1)))
  (have gt (= (Nat.blt led-sink (:id w)) true))
  (simp only [led-source] at n0) (simp only [led-sink] at n1) (simp only [led-sink Nat.blt_eq]) (omega)
  (simp only [led-kind-of] at r2)
  (simp only [led-inv2 led-kind-of led-rows-ok led-row-ok led-wallet-acct ha gt r1 Nat.beq_refl Bool.and_true
              led-find-acct (led-beq-ne _ _ n1)])
  (exact (And.intro True.intro r2)))

(a/theorem led-unit-accts [l :- Led, u :- Nat, d :- Nat]
  (= (:accts (:led (led-step l (LedCmd.unit u d)))) (:accts l))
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

(a/theorem led-inv2-step [l :- Led, c :- LedCmd]
  (=> (led-inv l) (led-inv2 l) (led-inv2 (:led (led-step l c))))
  (intros hi h2)
  (cases hc (Nat.beq (:res (led-step l c)) led-committed))
  (case false (rw [(led-atomic l c (Nat.ne_of_beq_eq_false hc))]) (exact h2))
  (case true
    (have hc2 := (Nat.eq_of_beq_eq_true hc))
    (cases c)
    (case (xfer x now)
      (have ok := (led-xfer-ok _ _ _ hc2))
      (obtain [o1 o2 o3 o4 o5 o6 o7] := ok)
      (exact (led-inv2-accts _ _ o6 h2)))
    (case (open w)
      (have ok := (led-open-new _ _ hc2))
      (obtain [f e] := ok)
      (rw [e])
      (exact (led-inv2-add l (led-add-acct l (led-wallet-acct w)) w hi h2 f rfl)))
    (case (alloc w x)
      (have ok := (led-alloc-ok _ _ _ hc2))
      (obtain [o1 o2 o3 o4 o5 o6 o7 o8 o9 o10] := ok)
      (cases o8)
      (case (inl hn) (obtain [f a] := hn) (exact (led-inv2-add l _ w hi h2 f a)))
      (case (inr he) (obtain [m a] := he) (exact (led-inv2-accts _ _ a h2))))
    (case (unit u d) (exact (led-inv2-accts _ _ (led-unit-accts l u d) h2)))))

(a/theorem led-inv2-env [l :- Led, e :- LedEnv] (=> (led-inv2 l) (led-inv2 (led-env-step l e)))
  (intro h2)
  (have ea (= (:accts (led-env-step l e)) (:accts l)))
  (cases e)
  (case (born n) (simp only [led-env-step]) (cases hx (led-ent-exists l (:id n))) (all_goals (simp [hx led-set-ents])))
  (case (ends r) (simp [led-env-step led-set-ents]))
  (exact (led-inv2-accts _ _ ea h2)))

(a/theorem led-inv2-init [] (led-inv2 led-init)
  (simp [led-inv2 led-init led-rows-ok led-row-ok led-kind-of led-find-acct led-source led-sink
         led-source-kind led-sink-kind led-wallet-kind])
  (decide))

(a/theorem led-reach-inv2 [l :- Led] (=> (LReach l) (led-inv2 l))
  (intro hr)
  (induction hr)
  (case (init l1 e) (rw [e]) (exact led-inv2-init))
  (case (step l1 c r ih) (exact (led-inv2-step l1 c (led-reach-inv l1 r) ih)))
  (case (env l1 e r ih) (exact (led-inv2-env l1 e ih))))

;; Theorem (led-conserved, the design note's form): per commodity, the wallets plus the sink hold
;; exactly what was minted
(a/theorem led-conserved-wallets [l :- Led, k :- Nat]
  (=> (LReach l) (= (+ (led-wallets l k) ((:bal l) led-sink k)) ((:minted l) k)))
  (intro hr)
  (have hi := (led-reach-inv l hr))
  (have h2 := (led-reach-inv2 l hr))
  (simp only [led-inv] at hi)
  (obtain [i1 i2 i3 i4 i5 i6 i7] := hi)
  (simp only [led-inv2] at h2)
  (obtain [r1 r2] := h2)
  (have k0 (Not (= (led-kind-of l led-source) 3))) (rw [i6]) (simp [led-source-kind])
  (have k1 (Not (= (led-kind-of l led-sink) 3))) (rw [r2]) (simp [led-sink-kind])
  (have m0 := (led-kind-of-mem _ _ k0))
  (have m1 := (led-kind-of-mem _ _ k1))
  (have sp := (led-sum-split (fn [y :- Nat] ((:bal l) y k)) (:accts l) i1 r1))
  (have h3 := (i3 k))
  (have z := (i7 k))
  (simp only [led-held] at h3)
  (rw [sp] at h3)
  (simp only [m0 m1] at h3)
  (simp only [led-wallets])
  (omega))
