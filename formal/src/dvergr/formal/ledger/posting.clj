(ns dvergr.formal.ledger.posting
  "What a committed posting does, as one identity per account and commodity.

  With dr = the amount debited from a stored balance (the source account mints instead) and
  cr = the amount credited:

    led-post-id   led-post l src dst v = some l2 ->
                    bal l2 y k + dr src y (amount v k) = bal l y k + cr dst y (amount v k)   (every y, k)
                    minted l2 k = minted l k + (amount v k if src is the source, else 0)
                    accounts, receipts, units and entities unchanged

  The identity is additive, so no theorem relies on Nat's truncating subtraction: `led-sub`
  returns `some b` only with b + y = x (`led-sub-some`)."
  (:require [ansatz.core :as a]
            [dvergr.formal.ledger.state :refer :all]
            [dvergr.formal.ledger.step :refer :all]))

;; the amount of one coordinate at commodity k
(a/defn led-at [h :- LedCoord, k :- Nat] Nat (if (Nat.beq (:com h) k) (:amt h) 0))

;; debited from y's stored balance / credited to y / minted, for a transfer src -> dst of amount a
(a/defn led-dr [src :- Nat, y :- Nat, a :- Nat] Nat
  (if (Bool.and (Nat.beq y src) (Bool.not (Nat.beq src led-source))) a 0))
(a/defn led-cr [dst :- Nat, y :- Nat, a :- Nat] Nat (if (Nat.beq y dst) a 0))
(a/defn led-mr [src :- Nat, a :- Nat] Nat (if (Nat.beq src led-source) a 0))

;; what a posting leaves alone
(a/defn led-frame [l2 :- Led, l :- Led] Prop
  (And (= (:accts l2) (:accts l)) (And (= (:rcpts l2) (:rcpts l)) (And (= (:units l2) (:units l)) (= (:ents l2) (:ents l))))))

(a/theorem led-sub-some [x :- Nat, y :- Nat, b :- Nat]
  (=> (= (led-sub x y) (Option.some Nat b)) (= (+ b y) x))
  (intro h)
  (cases hle (Nat.ble y x))
  (simp [led-sub hle] at h)
  (simp [led-sub hle] at h)
  (have hl (<= y x)) (exact (Nat.le_of_ble_eq_true hle))
  (omega))
(a/theorem led-credit-bal [l :- Led, dst :- Nat, h :- LedCoord, y :- Nat, k :- Nat]
  (= ((:bal (led-credit l dst h)) y k) (+ ((:bal l) y k) (led-cr dst y (led-at h k))))
  (simp only [led-credit led-set-bal led-upd2 led-cr led-at])
  (cases ey (Nat.beq y dst))
  (all_goals (cases ek (Nat.beq (:com h) k)))
  (all_goals (simp only [ey ek Bool.and_true Bool.and_false Bool.true_and Bool.false_and]))
  (have e1 := (Nat.eq_of_beq_eq_true ey))
  (have e2 := (Nat.eq_of_beq_eq_true ek))
  (rw [e1 e2]))

(a/theorem led-debit-id [l :- Led, src :- Nat, h :- LedCoord, l1 :- Led]
  (=> (= (led-debit l src h) (Option.some Led l1))
      (And (forall [y :- Nat, k :- Nat] (= (+ ((:bal l1) y k) (led-dr src y (led-at h k))) ((:bal l) y k)))
           (And (forall [k :- Nat] (= ((:minted l1) k) (+ ((:minted l) k) (led-mr src (led-at h k)))))
                (led-frame l1 l))))
  (intro hd)
  (cases hs (Nat.beq src led-source))
  (case false
    (cases hb (led-sub ((:bal l) src (:com h)) (:amt h)))
    (case none (simp [led-debit hs hb] at hd))
    (case (some b)
      (simp only [led-debit hs hb Option.some.injEq] at hd)
      (have hsub := (led-sub-some _ _ _ hb))
      (subst hd)
      (constructor)
      (next
        (intros y k)
        (simp only [led-set-bal led-upd2 led-dr led-at hs Bool.not_false Bool.and_true])
        (cases ey (Nat.beq y src))
        (all_goals (cases ek (Nat.beq (:com h) k)))
        (all_goals (simp only [ey ek Bool.and_true Bool.and_false Bool.true_and Bool.false_and]))
        (have e1 := (Nat.eq_of_beq_eq_true ey))
        (have e2 := (Nat.eq_of_beq_eq_true ek))
        (rw [e1 (Eq.symm e2)])
        (exact hsub))
      (next
        (constructor)
        (next (intro k) (simp [led-set-bal led-mr hs]))
        (next (simp [led-frame led-set-bal])))))
  (case true
    (simp only [led-debit hs Option.some.injEq] at hd)
    (subst hd)
    (constructor)
    (next (intros y k) (simp [led-set-minted led-dr hs]))
    (next
      (constructor)
      (next (intro k)
        (simp only [led-set-minted led-upd1 led-mr led-at hs])
        (cases ek (Nat.beq (:com h) k))
        (all_goals (simp only [ek]))
        (simp)
        (have e2 := (Nat.eq_of_beq_eq_true ek))
        (rw [e2]))
      (next (simp [led-frame led-set-minted])))))

(a/theorem led-dr-add [src :- Nat, y :- Nat, a :- Nat, b :- Nat]
  (= (led-dr src y (+ a b)) (+ (led-dr src y a) (led-dr src y b)))
  (simp only [led-dr])
  (cases e (Bool.and (Nat.beq y src) (Bool.not (Nat.beq src led-source))))
  (all_goals (simp [e])))
(a/theorem led-cr-add [dst :- Nat, y :- Nat, a :- Nat, b :- Nat]
  (= (led-cr dst y (+ a b)) (+ (led-cr dst y a) (led-cr dst y b)))
  (simp only [led-cr])
  (cases e (Nat.beq y dst))
  (all_goals (simp [e])))
(a/theorem led-mr-add [src :- Nat, a :- Nat, b :- Nat]
  (= (led-mr src (+ a b)) (+ (led-mr src a) (led-mr src b)))
  (simp only [led-mr])
  (cases e (Nat.beq src led-source))
  (all_goals (simp [e])))
(a/theorem led-amount-cons [h :- LedCoord, t :- (List LedCoord), k :- Nat]
  (= (led-amount (List.cons LedCoord h t) k) (+ (led-at h k) (led-amount t k)))
  (simp [led-amount led-at]))

(a/theorem led-post1-id [l :- Led, src :- Nat, dst :- Nat, h :- LedCoord, l2 :- Led]
  (=> (= (led-post1 l src dst h) (Option.some Led l2))
      (And (forall [y :- Nat, k :- Nat]
             (= (+ ((:bal l2) y k) (led-dr src y (led-at h k))) (+ ((:bal l) y k) (led-cr dst y (led-at h k)))))
           (And (forall [k :- Nat] (= ((:minted l2) k) (+ ((:minted l) k) (led-mr src (led-at h k)))))
                (led-frame l2 l))))
  (intro hp)
  (cases hd (led-debit l src h))
  (case none (simp [led-post1 hd] at hp))
  (case (some l1)
    (simp only [led-post1 hd Option.some.injEq] at hp)
    (subst hp)
    (have di := (led-debit-id l src h l1 hd))
    (constructor)
    (next
      (intros y k)
      (have d1 := ((And.left di) y k))
      (rw [led-credit-bal])
      (omega))
    (next
      (constructor)
      (next (intro k) (have d2 := ((And.left (And.right di)) k)) (simp only [led-credit led-set-bal]) (exact d2))
      (next
        (have d3 := (And.right (And.right di)))
        (simp only [led-frame] at d3)
        (simp only [led-frame led-credit led-set-bal])
        (exact d3)))))

(a/theorem led-post-id [v :- (List LedCoord), l :- Led, src :- Nat, dst :- Nat, l2 :- Led]
  (=> (= (led-post l src dst v) (Option.some Led l2))
      (And (forall [y :- Nat, k :- Nat]
             (= (+ ((:bal l2) y k) (led-dr src y (led-amount v k))) (+ ((:bal l) y k) (led-cr dst y (led-amount v k)))))
           (And (forall [k :- Nat] (= ((:minted l2) k) (+ ((:minted l) k) (led-mr src (led-amount v k)))))
                (led-frame l2 l))))
  (induction v generalizing l)
  (case nil
    (intro hp)
    (simp only [led-post Option.some.injEq] at hp)
    (subst hp)
    (simp [led-amount led-dr led-cr led-mr led-frame]))
  (case (cons h t ih)
    (intro hp)
    (cases h1 (led-post1 l src dst h))
    (case none (simp [led-post h1] at hp))
    (case (some l1)
      (simp only [led-post h1] at hp)
      (have a := (led-post1-id l src dst h l1 h1))
      (have b := (ih l1 hp))
      (constructor)
      (next
        (intros y k)
        (have a1 := ((And.left a) y k))
        (have b1 := ((And.left b) y k))
        (simp only [led-amount-cons led-dr-add led-cr-add])
        (omega))
      (next
        (constructor)
        (next (intro k)
          (have a2 := ((And.left (And.right a)) k))
          (have b2 := ((And.left (And.right b)) k))
          (simp only [led-amount-cons led-mr-add])
          (omega))
        (next
          (have a3 := (And.right (And.right a)))
          (have b3 := (And.right (And.right b)))
          (simp only [led-frame] at a3 b3)
          (simp only [led-frame])
          (obtain [x1 x2 x3 x4] := a3)
          (obtain [y1 y2 y3 y4] := b3)
          (exact (And.intro (Eq.trans y1 x1) (And.intro (Eq.trans y2 x2) (And.intro (Eq.trans y3 x3) (Eq.trans y4 x4))))))))))

