(ns dvergr.formal.ledger.target-seal
  "TARGET: what a seal transfers (target.clj; review G3, T3).

    tgt-seal-legs   G3: a seal's own transfers are consumes into the sink or W's return to its
                    refund destination, nothing else
    tgt-sweep-noop  T3: at a normal close (each member reservation's record, paid by W, is still
                    on record) and under the reservation premise (a settled record's plan sums to
                    its reserve; only its record's commands touch its reservation), a committed
                    seal's reservation sweep is empty"
  (:require [ansatz.core :as a]
            [dvergr.formal.ledger.state :refer :all]
            [dvergr.formal.ledger.step :refer :all]
            [dvergr.formal.ledger.theorems :refer :all]
            [dvergr.formal.ledger.sys :refer :all]
            [dvergr.formal.ledger.sys-theorems :refer :all]
            [dvergr.formal.ledger.final :refer :all]
            [dvergr.formal.ledger.target :refer :all]
            [dvergr.formal.ledger.target-theorems :refer :all]
            [dvergr.formal.ledger.target-invariants :refer :all]))

;; ---------------------------------------------------------------------------
;; G3: a seal's own legs

(a/defn led-leg-ok [w :- Nat, d :- Nat, c :- LedCmd] Bool
  (match c
    (xfer x now) (Bool.or (Bool.and (Nat.beq (:kind x) led-consume) (Nat.beq (:dst x) led-sink))
                          (Bool.and (Nat.beq (:kind x) led-return) (Bool.and (Nat.beq (:src x) w) (Nat.beq (:dst x) d))))
    (open a) false
    (alloc a x) false
    (unit u v) false))
(a/defn led-legs-ok [w :- Nat, d :- Nat, cs :- (List LedCmd)] Bool
  (match cs nil true (cons c t) (Bool.and (led-leg-ok w d c) (led-legs-ok w d t))))

(a/theorem led-legs-cat [w :- Nat, d :- Nat, xs :- (List LedCmd), ys :- (List LedCmd)]
  (= (led-legs-ok w d (led-cmds-cat xs ys)) (Bool.and (led-legs-ok w d xs) (led-legs-ok w d ys)))
  (induction xs)
  (case nil (simp [led-cmds-cat led-legs-ok]))
  (case (cons h t ih) (simp [led-cmds-cat led-legs-ok ih Bool.and_assoc])))

(a/theorem led-sweep-legs [w :- Nat, d :- Nat, l :- Led, now :- Nat, ms :- (List Nat)]
  (= (led-legs-ok w d (led-sweep-cmds l ms now)) true)
  (induction ms)
  (case nil (simp [led-sweep-cmds led-legs-ok]))
  (case (cons m t ih)
    (simp only [led-sweep-cmds])
    (rw [led-legs-cat])
    (cases p (led-pos-vec l m (:units l)))
    (case nil (simp [led-legs-ok ih]))
    (case (cons h r) (simp [led-legs-ok led-leg-ok Nat.beq_refl ih]))))

(a/theorem led-return-legs [l :- Led, w :- Nat, to :- Nat, now :- Nat]
  (= (led-legs-ok w to (led-return-cmds l w to now)) true)
  (simp only [led-return-cmds])
  (cases p (led-pos-vec l w (:units l)))
  (case nil (simp [led-legs-ok]))
  (case (cons h r) (simp [led-legs-ok led-leg-ok Nat.beq_refl])))

;; Theorem (G3): every transfer of a seal is a consume into the sink or W's return to its refund
;; destination
(a/theorem tgt-seal-legs [t :- Tgt, w :- Nat, now :- Nat]
  (= (led-legs-ok w (led-dest (:edges t) w) (tgt-seal-cmds t w now)) true)
  (simp only [tgt-seal-cmds])
  (rw [led-legs-cat])
  (simp [led-sweep-legs led-return-legs]))

;; ---------------------------------------------------------------------------
;; T3: at a normal close the sweep is empty

(a/defn led-pends-amt [ps :- (List LedPend), lo :- Nat, hi :- Nat, k :- Nat] Nat
  (match ps nil 0
         (cons p t) (+ (if (Bool.and (Nat.ble lo (:slot p)) (Nat.ble (:slot p) hi)) (led-amount (:coords (:x p)) k) 0)
                       (led-pends-amt t lo hi k))))
;; what the record's reserve puts into its reservation, and what its plan takes out
(a/defn led-resv-in [r :- LedDisp, k :- Nat] Nat (led-pends-amt (:cmds r) led-slot-reserve led-slot-reserve k))
(a/defn led-resv-out [r :- LedDisp, k :- Nat] Nat (led-pends-amt (:cmds r) led-slot-hold led-slot-forfeit k))

;; The reservation premise, for a settled record at unit k: (i) its plan sums to its reserve
;; (settlement-plan); (ii) only its record's commands touched the reservation, so its balance is
;; what they left: reserve minus plan
(a/defn led-t3-unit [l :- Led, r :- LedDisp, k :- Nat] Bool
  (Bool.and (Nat.beq (led-resv-out r k) (led-resv-in r k))
            (Nat.beq (+ ((:bal l) (:resv r) k) (led-resv-out r k)) (led-resv-in r k))))
(a/defn led-t3-units [l :- Led, r :- LedDisp, us :- (List Nat)] Bool
  (match us nil true (cons u t) (Bool.and (led-t3-unit l r u) (led-t3-units l r t))))
(a/defn led-resv-premise [l :- Led] (=> LedDisp Bool)
  (fn [r :- LedDisp] (Bool.or (Bool.not (:settled r)) (led-t3-units l r (:units l)))))

(a/defn led-find-resv [ds :- (List LedDisp), m :- Nat] (Option LedDisp)
  (match ds nil (Option.none LedDisp)
         (cons h t) (if (Nat.beq (:resv h) m) (Option.some LedDisp h) (led-find-resv t m))))
(a/defn led-resv-payer [ds :- (List LedDisp), m :- Nat, w :- Nat] Bool
  (match (led-find-resv ds m) none false (some r) (Nat.beq (:payer r) w)))
;; a normal close of w: each of its reservations has its record, paid by w, still on record (no crash)
(a/defn led-normal-close [ds :- (List LedDisp), w :- Nat, ms :- (List Nat)] Bool
  (match ms nil true (cons m t) (Bool.and (led-resv-payer ds m w) (led-normal-close ds w t))))

(a/theorem led-dall-find-resv [p :- (=> LedDisp Bool), ds :- (List LedDisp), m :- Nat, r :- LedDisp]
  (=> (= (led-dall p ds) true) (= (led-find-resv ds m) (Option.some LedDisp r)) (= (p r) true))
  (induction ds)
  (case nil (intros ha f) (simp [led-find-resv] at f))
  (case (cons h t ih)
    (intros ha f)
    (simp only [led-dall Bool.and_eq_true] at ha)
    (obtain [a1 a2] := ha)
    (cases e (Nat.beq (:resv h) m))
    (case true (simp only [led-find-resv e Option.some.injEq] at f) (rw [(Eq.symm f)]) (exact a1))
    (case false (simp only [led-find-resv e] at f) (exact (ih a2 f)))))

(a/theorem led-find-resv-m [ds :- (List LedDisp), m :- Nat, r :- LedDisp]
  (=> (= (led-find-resv ds m) (Option.some LedDisp r)) (= (:resv r) m))
  (induction ds)
  (case nil (intro f) (simp [led-find-resv] at f))
  (case (cons h t ih)
    (intro f)
    (cases e (Nat.beq (:resv h) m))
    (case true (simp only [led-find-resv e Option.some.injEq] at f) (rw [(Eq.symm f)]) (exact (Nat.eq_of_beq_eq_true e)))
    (case false (simp only [led-find-resv e] at f) (exact (ih f)))))

(a/theorem led-pos-nil [l :- Led, r :- LedDisp, m :- Nat, us :- (List Nat)]
  (=> (= (:resv r) m) (= (led-t3-units l r us) true) (= (led-pos-vec l m us) (List.nil LedCoord)))
  (intro hm)
  (induction us)
  (case nil (intro h) (rfl))
  (case (cons u t ih)
    (intro h)
    (simp only [led-t3-units led-t3-unit Bool.and_eq_true] at h)
    (obtain [[h1 h2] h3] := h)
    (have e1 := (Nat.eq_of_beq_eq_true h1))
    (have e2 := (Nat.eq_of_beq_eq_true h2))
    (have z (= ((:bal l) m u) 0))
    (rw [(Eq.symm hm)]) (omega)
    (simp [led-pos-vec z (ih h3)])))

(a/theorem led-sweep-noop-ms [ls :- (List LedLease), ds :- (List LedDisp), l :- Led, w :- Nat, now :- Nat, ms :- (List Nat)]
  (=> (= (led-dall (led-leased ls) ds) true) (= (led-has-lease ls w) false) (= (led-dall (led-resv-premise l) ds) true)
      (= (led-normal-close ds w ms) true) (= (led-sweep-cmds l ms now) (List.nil LedCmd)))
  (intros hl hw ht)
  (induction ms)
  (case nil (intro h) (rfl))
  (case (cons m t ih)
    (intro h)
    (simp only [led-normal-close Bool.and_eq_true] at h)
    (obtain [h1 h2] := h)
    (simp only [led-resv-payer] at h1)
    (cases f (led-find-resv ds m))
    (case none (rw [f] at h1) (simp at h1))
    (case (some r)
      (rw [f] at h1)
      (have hp (= (Nat.beq (:payer r) w) true)) (exact h1)
      (have pw := (Nat.eq_of_beq_eq_true hp))
      (have lr := (led-dall-find-resv (led-leased ls) ds m r hl f))
      (simp only [led-leased] at lr)
      (have sr (= (:settled r) true))
      (cases st (:settled r))
      (case true (rfl))
      (case false
        (rw [st] at lr)
        (simp only [Bool.false_or] at lr)
        (have hh := (led-mem-has ls (:payer r) led-lk-dispatch (:id r) lr))
        (rw [pw] at hh)
        (rw [hw] at hh)
        (exact (Bool.noConfusion hh)))
      (have tr := (led-dall-find-resv (led-resv-premise l) ds m r ht f))
      (simp only [led-resv-premise] at tr)
      (rw [sr] at tr)
      (simp only [Bool.not_true Bool.false_or] at tr)
      (have pn := (led-pos-nil l r m (:units l) (led-find-resv-m ds m r f) tr))
      (simp only [led-sweep-cmds pn led-cmds-cat])
      (exact (ih h2)))))

;; Theorem (T3): a committed seal of w at a normal close, under the reservation premise, sweeps
;; nothing: every reservation's record is settled (G1: the seal had no lease) and its plan
;; emptied it
(a/theorem tgt-sweep-noop [t :- Tgt, w :- Nat, now :- Nat]
  (=> (TgtReach t) (= (:res (tgt-step t (TgtCmd.seal w now))) led-committed)
      (= (led-normal-close (:disps (:sys t)) w (led-par-kids (:par (:sys t)) w)) true)
      (= (led-dall (led-resv-premise (:led (:sys t))) (:disps (:sys t))) true)
      (= (led-sweep-cmds (:led (:sys t)) (led-par-kids (:par (:sys t)) w) now) (List.nil LedCmd)))
  (intros hr hc hn ht)
  (exact (led-sweep-noop-ms (:leases t) (:disps (:sys t)) (:led (:sys t)) w now (led-par-kids (:par (:sys t)) w)
                            (tgt-li-reach t hr) (tgt-seal-no-lease t w now hc) ht hn)))
