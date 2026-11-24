(ns dvergr.formal.ledger.charge
  "Stage 0b: a charge draws on the hold first.

    sys-charge-hold-first   a committed fresh charge took (min cost has) from the hold, where has
                            is what its one read of the hold saw, then
                            (if gaveup 0 (min (cost - drawn) bal-now)) from the wallet, and nothing
                            else from either

  The hold draw is read once and never retried: a take from the hold since that read makes the
  draw's transfer fail, and the charge with it (`led-draw-ok`). Only the wallet debit uses the
  balance at its own step (the code's re-read); `gaveup` is the code's eighth retry."
  (:require [ansatz.core :as a]
            [dvergr.formal.ledger.state :refer :all]
            [dvergr.formal.ledger.step :refer :all]
            [dvergr.formal.ledger.inv :refer :all]
            [dvergr.formal.ledger.theorems :refer :all]
            [dvergr.formal.ledger.sys :refer :all]))

(a/theorem led-exec-cat [xs :- (List LedCmd), ys :- (List LedCmd)]
  (forall [l :- Led] (= (led-exec l (led-cmds-cat xs ys)) (led-exec (led-exec l xs) ys)))
  (induction xs)
  (case nil (intro l) (rfl))
  (case (cons h t ih) (intro l) (exact (ih _))))

;; a transfer whose id has no receipt is never a duplicate
(a/theorem led-fresh-nodup [l :- Led, x :- LedXfer, now :- Nat]
  (=> (= (led-find-rcpt (:rcpts l) (:id x)) (Option.none LedRcpt))
      (Not (= (:res (led-step l (LedCmd.xfer x now))) led-duplicate)))
  (intros hf he)
  (simp only [led-step led-xfer hf] at he)
  (cases hs (led-shape-ok x))
  (case false (simp [hs led-refused-shape led-duplicate] at he))
  (case true
    (simp only [hs led-commit] at he)
    (cases hr (led-route-ok l x))
    (case false (simp [hr led-refused-route led-duplicate] at he))
    (case true
      (cases hp (led-post l (:src x) (:dst x) (:coords x)))
      (case none (simp [hr hp led-refused-insufficient led-duplicate] at he))
      (case (some l2)
        (cases hu (led-units-ok l (:coords x)))
        (all_goals (simp [hr hp hu led-committed led-duplicate led-refused-unknown] at he))))))

;; a transfer with another id leaves a missing receipt missing
(a/theorem led-step-find-other [l :- Led, x :- LedXfer, now :- Nat, i :- Nat]
  (=> (= (led-find-rcpt (:rcpts l) i) (Option.none LedRcpt)) (Not (= (:id x) i))
      (= (led-find-rcpt (:rcpts (:led (led-step l (LedCmd.xfer x now)))) i) (Option.none LedRcpt)))
  (intros hf ne)
  (cases hc (Nat.beq (:res (led-step l (LedCmd.xfer x now))) led-committed))
  (case false (rw [(led-atomic l (LedCmd.xfer x now) (Nat.ne_of_beq_eq_false hc))]) (exact hf))
  (case true
    (have ok := (led-xfer-ok _ _ _ (Nat.eq_of_beq_eq_true hc)))
    (obtain [o1 o2 o3 o4 o5 o6 o7] := ok)
    (simp only [led-did] at o5)
    (obtain [di dm dr] := o5)
    (rw [dr])
    (simp [led-find-rcpt led-rcpt-of (led-beq-ne _ _ ne) hf])))

;; one committed consume of n of u from src: src pays n, any other wallet but the sink is untouched
(a/theorem led-consume-did [l :- Led, id :- Nat, src :- Nat, u :- Nat, n :- Nat, now :- Nat, y :- Nat]
  (=> (= (led-find-rcpt (:rcpts l) id) (Option.none LedRcpt))
      (= (led-ok? (:res (led-step l (LedCmd.xfer (led-consume1 id src u n) now)))) true)
      (Not (= src led-source)) (Not (= y src)) (Not (= y led-sink))
      (And (= (+ ((:bal (:led (led-step l (LedCmd.xfer (led-consume1 id src u n) now)))) src u) n) ((:bal l) src u))
           (= ((:bal (:led (led-step l (LedCmd.xfer (led-consume1 id src u n) now)))) y u) ((:bal l) y u))))
  (intros hf ho hs hy hk)
  (have nd := (led-fresh-nodup l (led-consume1 id src u n) now hf))
  (have hc (= (:res (led-step l (LedCmd.xfer (led-consume1 id src u n) now))) led-committed))
  (simp only [led-ok? Bool.or_eq_true] at ho)
  (cases ho)
  (case (inl x) (exact (Nat.eq_of_beq_eq_true x)))
  (case (inr x) (exact (absurd (Nat.eq_of_beq_eq_true x) nd)))
  (have g := (led-guarded l (LedCmd.xfer (led-consume1 id src u n) now) (led-consume1 id src u n) (LedCoord.mk u n)
                          hc rfl hs (List.Mem.head _)))
  (obtain [g1 g2] := g)
  (have fr := (led-frame-acct l (LedCmd.xfer (led-consume1 id src u n) now) (led-consume1 id src u n) y u hc rfl hy hk))
  (exact (And.intro g2 fr)))

;; the draw: the hold pays (min cost has), the wallet nothing
(a/theorem led-draw-did [l :- Led, w :- Nat, hold :- Nat, u :- Nat, id :- Nat, did :- Nat, cost :- Nat, has :- Nat, now :- Nat]
  (=> (= (led-find-rcpt (:rcpts l) did) (Option.none LedRcpt)) (= (led-has-rcpt l id) false)
      (Not (= w hold)) (Not (= w led-sink)) (Not (= hold led-source))
      (= (led-draw-ok l hold u id did cost has now) true)
      (And (= (+ ((:bal (led-exec l (led-draw-cmds l hold u id did cost has now))) hold u) (led-min cost has)) ((:bal l) hold u))
           (= ((:bal (led-exec l (led-draw-cmds l hold u id did cost has now))) w u) ((:bal l) w u))))
  (intros hd hi n1 n3 n4 ok)
  (have dn (= (led-draw-n l id did cost has) (led-min cost has))) (simp [led-draw-n hd hi])
  (simp only [led-draw-ok dn] at ok)
  (simp only [led-draw-cmds dn])
  (cases bz (Nat.beq (led-min cost has) 0))
  (case true
    (have z := (Nat.eq_of_beq_eq_true bz))
    (simp [led-one led-exec z]))
  (case false
    (simp only [bz] at ok)
    (simp only [led-one led-exec])
    (exact (led-consume-did l did hold u (led-min cost has) now w hd ok n4 n1 n3))))

;; the debit: the wallet pays debit-n, the hold nothing
(a/theorem led-debit-did [l1 :- Led, w :- Nat, hold :- Nat, u :- Nat, id :- Nat, rest :- Nat, gaveup :- Bool, now :- Nat]
  (=> (= (led-find-rcpt (:rcpts l1) id) (Option.none LedRcpt))
      (Not (= hold w)) (Not (= hold led-sink)) (Not (= w led-source))
      (= (led-charge-res l1 false gaveup w u id rest now) led-committed)
      (And (= (+ ((:bal (led-exec l1 (led-debit-cmds l1 false gaveup w u id rest now))) w u) (led-debit-n l1 false gaveup w u rest))
              ((:bal l1) w u))
           (= ((:bal (led-exec l1 (led-debit-cmds l1 false gaveup w u id rest now))) hold u) ((:bal l1) hold u))))
  (intros hf n1 n2 n5 hc)
  (simp only [led-debit-cmds])
  (cases bz (Nat.beq (led-debit-n l1 false gaveup w u rest) 0))
  (case true
    (have z := (Nat.eq_of_beq_eq_true bz))
    (simp [led-one led-exec z]))
  (case false
    (simp only [led-one led-exec])
    (simp only [led-charge-res bz Bool.false_or] at hc)
    (cases gr (Bool.and gaveup (Nat.blt 0 rest)))
    (case true (simp [gr led-refused-insufficient led-committed] at hc))
    (case false
      (simp only [gr] at hc)
      (have ok (= (led-ok? (:res (led-step l1 (LedCmd.xfer (led-consume1 id w u (led-debit-n l1 false gaveup w u rest)) now)))) true))
      (simp [led-ok? hc])
      (exact (led-consume-did l1 id w u (led-debit-n l1 false gaveup w u rest) now hold hf ok n5 n1 n2)))))

;; Theorem (hold first): a committed fresh charge took (min cost has) from the hold, then
;; (if gaveup 0 (min (cost - drawn) what the wallet had)) from the wallet
(a/theorem sys-charge-hold-first [s :- Sys, w :- Nat, hold :- Nat, u :- Nat, id :- Nat, did :- Nat, cost :- Nat,
                                  has :- Nat, gaveup :- Bool, now :- Nat]
  (=> (= (led-find-rcpt (:rcpts (:led s)) did) (Option.none LedRcpt))
      (= (led-find-rcpt (:rcpts (:led s)) id) (Option.none LedRcpt))
      (Not (= did id)) (Not (= w hold)) (Not (= hold led-sink)) (Not (= w led-sink))
      (Not (= hold led-source)) (Not (= w led-source))
      (= (:res (sys-step s (SysCmd.charge w hold u id did cost has gaveup now))) led-committed)
      (And (= (+ ((:bal (:led (:sys (sys-step s (SysCmd.charge w hold u id did cost has gaveup now))))) hold u)
                 (led-min cost has))
              ((:bal (:led s)) hold u))
           (= (+ ((:bal (:led (:sys (sys-step s (SysCmd.charge w hold u id did cost has gaveup now))))) w u)
                 (led-debit-n (:led s) false gaveup w u (Nat.sub cost (led-min cost has))))
              ((:bal (:led s)) w u))))
  (intros hd hi nid n1 n2 n3 n4 n5 hc)
  (have hi2 (= (led-has-rcpt (:led s) id) false)) (simp [led-has-rcpt hi])
  (have dw (= (led-drawn (:led s) u id did cost has) (led-min cost has))) (simp [led-drawn hd hi2])
  (simp only [sys-step sys-apply sys-eff sys-ledger led-charge] at hc)
  (simp only [sys-step sys-apply sys-eff sys-ledger led-charge])
  (cases ok (led-draw-ok (:led s) hold u id did cost has now))
  (case false
    (simp only [ok] at hc)
    (have dn (= (led-draw-n (:led s) id did cost has) (led-min cost has))) (simp [led-draw-n hd hi2])
    (simp only [led-draw-ok dn] at ok)
    (cases bz (Nat.beq (led-min cost has) 0))
    (case true (simp [bz] at ok))
    (case false (simp only [bz] at ok) (simp only [dn] at hc) (simp [led-ok? hc] at ok)))
  (case true
    (simp only [ok hi2 dw] at hc)
    (simp only [ok hi2 dw])
    (rw [(led-exec-cat _ _ (:led s))])
    (have da := (led-draw-did (:led s) w hold u id did cost has now hd hi2 n1 n3 n4 ok))
    (obtain [a1 a2] := da)
    ;; the debit's id has no receipt after the draw (the draw's id is another)
    (have hf1 (= (led-find-rcpt (:rcpts (led-exec (:led s) (led-draw-cmds (:led s) hold u id did cost has now))) id) (Option.none LedRcpt)))
    (simp only [led-draw-cmds])
    (cases b (Nat.beq (led-draw-n (:led s) id did cost has) 0))
    (case true (simp [led-one led-exec hi]))
    (case false (simp only [led-one led-exec]) (exact (led-step-find-other (:led s) (led-consume1 did hold u (led-draw-n (:led s) id did cost has)) now id hi nid)))
    (have db := (led-debit-did _ w hold u id _ gaveup now hf1 (fn [e :- (= hold w)] (n1 (Eq.symm e))) n2 n5 hc))
    (obtain [b1 b2] := db)
    (simp only [led-debit-n] at b1)
    (simp only [led-debit-n])
    (rw [a2] at b1)
    (constructor)
    (rw [b2])
    (exact a1)
    (exact b1)))
