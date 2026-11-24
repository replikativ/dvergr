(ns dvergr.formal.ledger.frozen
  "Stage 0b: frozen intents.

    sys-frozen   a frozen slot's command never changes (a retry resends it)"
  (:require [ansatz.core :as a]
            [dvergr.formal.ledger.state :refer :all]
            [dvergr.formal.ledger.step :refer :all]
            [dvergr.formal.ledger.sys :refer :all]
            [dvergr.formal.ledger.sys-theorems :refer :all]))

;; ---------------------------------------------------------------------------
;; sys-frozen: a frozen command never changes

(a/defn led-dslot [ds :- (List LedDisp), d :- Nat, slot :- Nat] (Option LedPend)
  (match (led-find-disp ds d) none (Option.none LedPend) (some r) (led-find-pend (:cmds r) slot)))
(a/defn led-opt-x [o :- (Option LedPend)] (Option LedXfer)
  (match o none (Option.none LedXfer) (some p) (Option.some LedXfer (:x p))))

(a/theorem led-find-put-other [ds :- (List LedDisp), r :- LedDisp, d :- Nat]
  (=> (= (Nat.beq (:id r) d) false) (= (led-find-disp (led-disps-put ds r) d) (led-find-disp ds d)))
  (intro hn)
  (induction ds)
  (case nil (simp [led-disps-put led-find-disp]))
  (case (cons h t ih)
    (cases e (Nat.beq (:id h) (:id r)))
    (case false (simp only [led-disps-put e led-find-disp ih]))
    (case true
      (have er := (Nat.eq_of_beq_eq_true e))
      (have hd (= (Nat.beq (:id h) d) false)) (rw [er]) (exact hn)
      (simp only [led-disps-put e led-find-disp hn hd ih]))))

(a/theorem led-find-put-self [ds :- (List LedDisp), r :- LedDisp, r0 :- LedDisp]
  (=> (= (led-find-disp ds (:id r)) (Option.some LedDisp r0)) (= (led-find-disp (led-disps-put ds r) (:id r)) (Option.some LedDisp r)))
  (induction ds)
  (case nil (intro f) (simp [led-find-disp] at f))
  (case (cons h t ih)
    (intro f)
    (cases e (Nat.beq (:id h) (:id r)))
    (case true (simp [led-disps-put e led-find-disp Nat.beq_refl]))
    (case false
      (simp only [led-find-disp e] at f)
      (simp only [led-disps-put e led-find-disp (ih f)]))))

(a/theorem led-pend-upd [h :- LedPend, a :- Nat, st :- Nat]
  (And (= (:slot (if (Nat.beq (:slot h) a) (LedPend.mk (:slot h) (:x h) st) h)) (:slot h))
       (= (:x (if (Nat.beq (:slot h) a) (LedPend.mk (:slot h) (:x h) st) h)) (:x h)))
  (cases e (Nat.beq (:slot h) a))
  (all_goals (simp [e])))

(a/theorem led-pends-st-x [ps :- (List LedPend), a :- Nat, st :- Nat, b :- Nat]
  (= (led-opt-x (led-find-pend (led-pends-st ps a st) b)) (led-opt-x (led-find-pend ps b)))
  (induction ps)
  (case nil (simp [led-pends-st led-find-pend]))
  (case (cons h t ih)
    (have u := (led-pend-upd h a st))
    (obtain [u1 u2] := u)
    (simp only [led-pends-st led-find-pend u1])
    (cases f (Nat.beq (:slot h) b))
    (case true (simp only [led-opt-x u2]))
    (case false (exact ih))))

(a/theorem led-find-pend-cons-other [ps :- (List LedPend), q :- LedPend, slot :- Nat, p :- LedPend]
  (=> (= (led-slot-free ps (:slot q)) true) (= (led-find-pend ps slot) (Option.some LedPend p))
      (= (led-find-pend (List.cons LedPend q ps) slot) (Option.some LedPend p)))
  (intros hf hp)
  (cases e (Nat.beq (:slot q) slot))
  (case false (simp only [led-find-pend e hp]))
  (case true
    (have eq := (Nat.eq_of_beq_eq_true e))
    (rw [eq] at hf)
    (simp [led-slot-free hp] at hf)))

(a/theorem led-find-pend-app [qs :- (List LedPend), ps :- (List LedPend), slot :- Nat, p :- LedPend]
  (=> (= (led-plan-ok qs ps) true) (= (led-find-pend ps slot) (Option.some LedPend p))
      (= (led-find-pend (led-pends-app qs ps) slot) (Option.some LedPend p)))
  (induction qs)
  (case nil (intros h f) (simp only [led-pends-app]) (exact f))
  (case (cons q t ih)
    (intros h f)
    (simp only [led-plan-ok Bool.and_eq_true] at h)
    (obtain [[[a1 a2] [a3 a4]] a5] := h)
    (simp only [led-pends-app])
    (cases e (Nat.beq (:slot q) slot))
    (case false (simp only [led-find-pend e (ih a5 f)]))
    (case true
      (have eq := (Nat.eq_of_beq_eq_true e))
      (rw [eq] at a3)
      (simp [led-slot-free f] at a3))))

;; a record updated with its slots kept
(a/theorem led-dslot-put [ds :- (List LedDisp), r :- LedDisp, r2 :- LedDisp, d :- Nat, slot :- Nat, p :- LedPend]
  (=> (= (:id r2) (:id r)) (= (led-find-disp ds (:id r)) (Option.some LedDisp r))
      (=> (= (led-find-pend (:cmds r) slot) (Option.some LedPend p))
          (= (led-opt-x (led-find-pend (:cmds r2) slot)) (Option.some LedXfer (:x p))))
      (= (led-dslot ds d slot) (Option.some LedPend p))
      (= (led-opt-x (led-dslot (led-disps-put ds r2) d slot)) (Option.some LedXfer (:x p))))
  (intros hi hf hk hs)
  (cases e (Nat.beq (:id r2) d))
  (case true
    (have ed := (Nat.eq_of_beq_eq_true e))
    (rw [(Eq.symm ed)] at hs)
    (rw [(Eq.symm ed)])
    (rw [hi] at hs)
    (simp only [led-dslot hf] at hs)
    (have f2 := (led-find-put-self ds r2 r (Eq.trans (congrArg (led-find-disp ds) hi) hf)))
    (simp only [led-dslot f2])
    (exact (hk hs)))
  (case false
    (simp only [led-dslot (led-find-put-other ds r2 d e)])
    (simp only [led-dslot] at hs)
    (cases g (led-find-disp ds d))
    (case none (simp [g] at hs))
    (case (some r3) (simp only [g] at hs) (simp [g led-opt-x hs]))))

(a/theorem led-find-disp-id [ds :- (List LedDisp), d :- Nat, r :- LedDisp]
  (=> (= (led-find-disp ds d) (Option.some LedDisp r)) (= (:id r) d))
  (induction ds)
  (case nil (intro f) (simp [led-find-disp] at f))
  (case (cons h t ih)
    (intro f)
    (cases e (Nat.beq (:id h) d))
    (case true (simp only [led-find-disp e Option.some.injEq] at f) (rw [(Eq.symm f)]) (exact (Nat.eq_of_beq_eq_true e)))
    (case false (simp only [led-find-disp e] at f) (exact (ih f)))))

(a/theorem led-find-self [ds :- (List LedDisp), d :- Nat, r :- LedDisp]
  (=> (= (led-find-disp ds d) (Option.some LedDisp r)) (= (led-find-disp ds (:id r)) (Option.some LedDisp r)))
  (intro f)
  (rw [(led-find-disp-id _ _ _ f)])
  (exact f))

;; Theorem (frozen intents): the command a slot holds never changes once frozen; every retry
;; submits that command
(a/theorem sys-frozen [s :- Sys, c :- SysCmd, d :- Nat, slot :- Nat, p :- LedPend]
  (=> (= (led-dslot (:disps s) d slot) (Option.some LedPend p))
      (= (led-opt-x (led-dslot (:disps (:sys (sys-step s c))) d slot)) (Option.some LedXfer (:x p))))
  (intro hs)
  (cases c)
  (case (reserve d0)
    (simp only [sys-step sys-apply sys-eff sys-reserve])
    (cases hc (Bool.and (Bool.and (led-call-active (:calls s) (:owner d0) (:call d0)) (Bool.not (led-nat-mem (:owner d0) (:sealed s))))
                        (Bool.and (led-disp-new (:disps s) (:id d0))
                                  (Bool.and (led-reserve-ok d0) (Bool.and (Bool.not (:planned d0)) (Bool.not (:settled d0)))))))
    (case false (simp [hc sys-keep led-opt-x hs]))
    (case true
      (have hc2 := hc)
      (simp only [Bool.and_eq_true] at hc2)
      (obtain [[a1 a2] [a3 a4]] := hc2)
      (simp only [hc])
      (cases e (Nat.beq (:id d0) d))
      (case true
        (have ed := (Nat.eq_of_beq_eq_true e))
        (rw [ed] at a3)
        (simp only [led-disp-new] at a3)
        (cases g (led-find-disp (:disps s) d))
        (case none (simp [led-dslot g] at hs))
        (case (some r) (simp [g] at a3)))
      (case false (simp [led-dslot led-find-disp e led-opt-x] at hs) (simp [led-dslot led-find-disp e led-opt-x hs]))))
  (case (admit d0 x)
    (simp only [sys-step sys-apply sys-eff sys-admit])
    (cases hf (led-find-disp (:disps s) d0))
    (case none (simp [sys-keep led-opt-x hs]))
    (case (some r)
      (cases hc (Bool.and (Bool.and (led-call-active (:calls s) (:owner r) (:call r))
                                    (Bool.not (led-nat-mem (:owner r) (:sealed s))))
                          (Bool.and (Bool.not (:planned r)) (led-slot-free (:cmds r) led-slot-admission))))
      (case false (simp [hc sys-keep led-opt-x hs]))
      (case true
        (have hc2 := hc)
        (simp only [Bool.and_eq_true] at hc2)
        (obtain [[a1 a2] [a3 a4]] := hc2)
        (simp only [hc sys-disps])
        (exact (led-dslot-put (:disps s) r
                              (led-disp-cmds r (List.cons LedPend (LedPend.mk led-slot-admission x led-st-frozen) (:cmds r)))
                              d slot p rfl (led-find-self _ _ _ hf)
                              (fn [hp :- (= (led-find-pend (:cmds r) slot) (Option.some LedPend p))]
                                (congrArg led-opt-x (led-find-pend-cons-other _ (LedPend.mk led-slot-admission x led-st-frozen) _ _ a4 hp)))
                              hs)))))
  (case (plan d0 hold ps)
    (simp only [sys-step sys-apply sys-eff sys-plan])
    (cases hf (led-find-disp (:disps s) d0))
    (case none (simp [sys-keep led-opt-x hs]))
    (case (some r)
      (cases hc (Bool.and (led-call-has (:calls s) (:owner r) (:call r))
                          (Bool.and (Bool.not (:planned r)) (led-plan-ok ps (:cmds r)))))
      (case false (simp [hc sys-keep led-opt-x hs]))
      (case true
        (have hc2 := hc)
        (simp only [Bool.and_eq_true] at hc2)
        (obtain [a1 [a3 a4]] := hc2)
        (simp only [hc])
        (exact (led-dslot-put (:disps s) r (led-disp-planned r (led-pends-app ps (:cmds r)))
                              d slot p rfl (led-find-self _ _ _ hf)
                              (fn [hp :- (= (led-find-pend (:cmds r) slot) (Option.some LedPend p))]
                                (congrArg led-opt-x (led-find-pend-app _ _ _ _ a4 hp)))
                              hs)))))
  (case (submit d0 slot0 now ack)
    (simp only [sys-step sys-apply sys-eff sys-submit])
    (cases hf (led-find-disp (:disps s) d0))
    (case none (simp [sys-keep led-opt-x hs]))
    (case (some r)
      (simp only [])
      (cases hp0 (led-find-pend (:cmds r) slot0))
      (case none (simp [sys-keep led-opt-x hs]))
      (case (some p0)
        (simp only [])
        (cases hc (Bool.and (led-call-has (:calls s) (:owner r) (:call r)) (Bool.not (led-pend-final (led-rr r) p0))))
        (case false (simp [hc sys-keep led-opt-x hs]))
        (case true
          (simp only [hc sys-submit-go])
          (cases ha (Nat.beq ack led-ack-none))
          (case true
            (simp only [ha sys-disps])
            (exact (led-dslot-put (:disps s) r (led-disp-cmds r (led-pends-st (:cmds r) (:slot p0) led-st-submitted))
                                  d slot p rfl (led-find-self _ _ _ hf)
                                  (fn [hp :- (= (led-find-pend (:cmds r) slot) (Option.some LedPend p))]
                                    (Eq.trans (led-pends-st-x (:cmds r) (:slot p0) led-st-submitted slot) (congrArg led-opt-x hp)))
                                  hs)))
          (case false
            (simp only [ha])
            (exact (led-dslot-put (:disps s) r
                                  (led-disp-cmds r (led-pends-st (:cmds r) (:slot p0)
                                                                 (led-ack-st (:slot p0) ack (:res (led-step (:led s) (LedCmd.xfer (:x p0) now))))))
                                  d slot p rfl (led-find-self _ _ _ hf)
                                  (fn [hp :- (= (led-find-pend (:cmds r) slot) (Option.some LedPend p))]
                                    (Eq.trans (led-pends-st-x (:cmds r) (:slot p0)
                                                              (led-ack-st (:slot p0) ack (:res (led-step (:led s) (LedCmd.xfer (:x p0) now)))) slot)
                                              (congrArg led-opt-x hp)))
                                  hs)))))))
  (case (settle d0)
    (simp only [sys-step sys-apply sys-eff sys-settle])
    (cases hf (led-find-disp (:disps s) d0))
    (case none (simp [sys-keep led-opt-x hs]))
    (case (some r)
      (cases hc (Bool.and (led-call-has (:calls s) (:owner r) (:call r)) (Bool.and (:planned r) (led-disp-final r))))
      (case false (simp [hc sys-keep led-opt-x hs]))
      (case true
        (simp only [hc sys-disps])
        (exact (led-dslot-put (:disps s) r (led-disp-settle r) d slot p rfl (led-find-self _ _ _ hf)
                              (fn [hp :- (= (led-find-pend (:cmds r) slot) (Option.some LedPend p))] (congrArg led-opt-x hp))
                              hs)))))
  (all_goals (simp only [sys-step sys-apply sys-eff sys-ledger sys-call sys-exit]))
  (all_goals (repeat (split)))
  (all_goals (simp [sys-keep led-opt-x hs])))
