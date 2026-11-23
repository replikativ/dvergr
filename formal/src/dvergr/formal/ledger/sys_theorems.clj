(ns dvergr.formal.ledger.sys-theorems
  "Stage 0b's theorems about the caller layer (formal/README.md states each in plain words).

    sys-led          SysReach s -> LReach (led s): every 0a theorem holds of a 0b state
    sys-retained     SysReach s -> a record with a slot that is not final stays in a call of its owner
    sys-frozen       a frozen slot's command never changes (a retry resends it)
    sys-exit-keeps   an exit drops a call only when every record of the call is settled"
  (:require [ansatz.core :as a]
            [dvergr.formal.ledger.state :refer :all]
            [dvergr.formal.ledger.step :refer :all]
            [dvergr.formal.ledger.sys :refer :all]))

;; ---------------------------------------------------------------------------
;; sys-led

(a/theorem led-run-reach [cs :- (List LedCmd)]
  (forall [l :- Led] (=> (LReach l) (LReach (led-exec l cs))))
  (induction cs)
  (case nil (intros l h) (exact h))
  (case (cons c t ih) (intros l h) (exact (ih _ (LReach.step l c h)))))

;; Theorem: every reachable 0b state's ledger is a reachable 0a ledger
(a/theorem sys-led [s :- Sys] (=> (SysReach s) (LReach (:led s)))
  (intro hr)
  (induction hr)
  (case (init s1 e) (rw [e]) (exact (LReach.init led-init rfl)))
  (case (step s1 c r ih) (exact (led-run-reach (:cmds (sys-eff s1 c)) (:led s1) ih)))
  (case (env s1 e r ih) (exact (LReach.env (:led s1) e ih))))

;; ---------------------------------------------------------------------------
;; Calls

(a/theorem led-calls-exit-has [cs :- (List LedCall), o :- Nat, c :- Nat, a :- Nat, b :- Nat]
  (= (led-call-has (led-calls-exit cs o c) a b) (led-call-has cs a b))
  (induction cs)
  (case nil (simp [led-calls-exit led-call-has]))
  (case (cons h t ih)
    (cases e (led-same-call h o c))
    (case false (simp only [led-calls-exit led-call-has e ih]))
    (case true
      (simp only [led-calls-exit led-call-has e ih])
      (simp only [led-same-call Bool.and_eq_true] at e)
      (obtain [e1 e2] := e)
      (have f1 := (Nat.eq_of_beq_eq_true e1))
      (have f2 := (Nat.eq_of_beq_eq_true e2))
      (simp only [led-same-call f1 f2]))))

;; Theorem: an exit drops a call only when every record of the call is settled; otherwise the
;; owner keeps it (exited), for its reconciler
(a/theorem sys-exit-keeps [s :- Sys, o :- Nat, c :- Nat]
  (=> (= (led-call-has (:calls s) o c) true)
      (= (led-call-has (:calls (:sys (sys-step s (SysCmd.exit o c)))) o c) false)
      (= (led-call-settled (:disps s) o c) true))
  (intros hh hg)
  (cases hs (led-call-settled (:disps s) o c))
  (case true (rfl))
  (case false
    (simp only [sys-step sys-apply sys-eff sys-exit hh hs] at hg)
    (rw [(led-calls-exit-has (:calls s) o c o c)] at hg)
    (rw [hh] at hg)
    (exact (Bool.noConfusion hg))))

(a/theorem led-beq-comm [a :- Nat, b :- Nat] (= (Nat.beq a b) (Nat.beq b a))
  (cases h (Nat.beq a b))
  (case true (have e := (Nat.eq_of_beq_eq_true h)) (rw [e]) (simp))
  (case false
    (have ne := (Nat.ne_of_beq_eq_false h))
    (cases h2 (Nat.beq b a))
    (case false (rfl))
    (case true (have e2 := (Nat.eq_of_beq_eq_true h2)) (exact (absurd (Eq.symm e2) ne)))))

(a/theorem led-active-has [cs :- (List LedCall), o :- Nat, c :- Nat]
  (=> (= (led-call-active cs o c) true) (= (led-call-has cs o c) true))
  (induction cs)
  (case nil (intro h) (simp [led-call-active] at h))
  (case (cons h t ih)
    (intro ha)
    (simp only [led-call-active Bool.or_eq_true Bool.and_eq_true] at ha)
    (cases ha)
    (case (inl x) (obtain [x1 x2] := x) (simp [led-call-has x1]))
    (case (inr y) (simp [led-call-has (ih y)]))))

(a/theorem led-calls-drop-has [cs :- (List LedCall), o :- Nat, c :- Nat, a :- Nat, b :- Nat]
  (=> (= (Bool.and (Nat.beq a o) (Nat.beq b c)) false)
      (= (led-call-has (led-calls-drop cs o c) a b) (led-call-has cs a b)))
  (intro hp)
  (induction cs)
  (case nil (simp [led-calls-drop led-call-has]))
  (case (cons h t ih)
    (cases e (led-same-call h o c))
    (case false (simp only [led-calls-drop e led-call-has ih]))
    (case true
      (simp only [led-calls-drop e led-call-has ih])
      (simp only [led-same-call Bool.and_eq_true] at e)
      (obtain [e1 e2] := e)
      (have f1 := (Nat.eq_of_beq_eq_true e1))
      (have f2 := (Nat.eq_of_beq_eq_true e2))
      (simp only [led-same-call f1 f2 (led-beq-comm o a) (led-beq-comm c b) hp Bool.false_or]))))

(a/theorem led-call-has-cons [cs :- (List LedCall), n :- LedCall, a :- Nat, b :- Nat]
  (=> (= (led-call-has cs a b) true) (= (led-call-has (List.cons LedCall n cs) a b) true))
  (intro h)
  (simp [led-call-has h]))

;; ---------------------------------------------------------------------------
;; Records: every record satisfies p

(a/theorem led-dall-find [p :- (=> LedDisp Bool), ds :- (List LedDisp), i :- Nat, r :- LedDisp]
  (=> (= (led-dall p ds) true) (= (led-find-disp ds i) (Option.some LedDisp r)) (= (p r) true))
  (induction ds)
  (case nil (intros ha f) (simp [led-find-disp] at f))
  (case (cons h t ih)
    (intros ha f)
    (simp only [led-dall Bool.and_eq_true] at ha)
    (obtain [a1 a2] := ha)
    (cases e (Nat.beq (:id h) i))
    (case true (simp only [led-find-disp e Option.some.injEq] at f) (rw [(Eq.symm f)]) (exact a1))
    (case false (simp only [led-find-disp e] at f) (exact (ih a2 f)))))

(a/theorem led-dall-put [p :- (=> LedDisp Bool), ds :- (List LedDisp), r :- LedDisp]
  (=> (= (led-dall p ds) true) (= (p r) true) (= (led-dall p (led-disps-put ds r)) true))
  (induction ds)
  (case nil (intros ha hr) (simp [led-disps-put led-dall]))
  (case (cons h t ih)
    (intros ha hr)
    (simp only [led-dall Bool.and_eq_true] at ha)
    (obtain [a1 a2] := ha)
    (have rest := (ih a2 hr))
    (cases e (Nat.beq (:id h) (:id r)))
    (all_goals (simp [led-disps-put led-dall e a1 hr rest]))))

(a/theorem led-dall-mono [p :- (=> LedDisp Bool), q :- (=> LedDisp Bool), ds :- (List LedDisp)]
  (=> (forall [d :- LedDisp] (=> (= (p d) true) (= (q d) true))) (= (led-dall p ds) true) (= (led-dall q ds) true))
  (intro hpq)
  (induction ds)
  (case nil (intro h) (simp [led-dall]))
  (case (cons h t ih)
    (intro ha)
    (simp only [led-dall Bool.and_eq_true] at ha)
    (obtain [a1 a2] := ha)
    (simp [led-dall (hpq h a1) (ih a2)])))

(a/theorem led-dall-and [p :- (=> LedDisp Bool), q :- (=> LedDisp Bool), ds :- (List LedDisp)]
  (=> (= (led-dall p ds) true) (= (led-dall q ds) true)
      (= (led-dall (fn [d :- LedDisp] (Bool.and (p d) (q d))) ds) true))
  (induction ds)
  (case nil (intros a b) (simp [led-dall]))
  (case (cons h t ih)
    (intros ha hb)
    (simp only [led-dall Bool.and_eq_true] at ha hb)
    (obtain [a1 a2] := ha)
    (obtain [b1 b2] := hb)
    (simp [led-dall a1 b1 (ih a2 b2)])))

;; ---------------------------------------------------------------------------
;; sys-retained: settled records are planned and final; a record not final has its call

(a/defn led-ri [cs :- (List LedCall)] (=> LedDisp Bool)
  (fn [d :- LedDisp]
    (Bool.and (Bool.or (Bool.not (:settled d)) (Bool.and (:planned d) (led-disp-final d)))
              (Bool.or (led-disp-final d) (led-call-has cs (:owner d) (:call d))))))

(a/defn sys-ri [s :- Sys] Bool (led-dall (led-ri (:calls s)) (:disps s)))

(a/theorem led-ri-calls [cs :- (List LedCall), cs2 :- (List LedCall), d :- LedDisp]
  (=> (=> (= (led-call-has cs (:owner d) (:call d)) true) (= (led-call-has cs2 (:owner d) (:call d)) true))
      (= ((led-ri cs) d) true) (= ((led-ri cs2) d) true))
  (intros hm hd)
  (simp only [led-ri Bool.and_eq_true] at hd)
  (obtain [h1 h2] := hd)
  (simp only [led-ri Bool.and_eq_true])
  (constructor)
  (exact h1)
  (cases hc (led-call-has cs (:owner d) (:call d)))
  (case true (simp [(hm hc)]))
  (case false (simp only [hc Bool.or_false] at h2) (simp [h2])))

;; a settled record keeps its invariant whatever the calls
(a/theorem led-ri-settled [cs :- (List LedCall), cs2 :- (List LedCall), d :- LedDisp]
  (=> (= ((led-ri cs) d) true) (= (:settled d) true) (= ((led-ri cs2) d) true))
  (intros hd hs)
  (cases hf (led-disp-final d))
  (case false (simp [led-ri hs hf] at hd))
  (case true
    (cases hp (:planned d))
    (case false (simp [led-ri hs hf hp] at hd))
    (case true (simp [led-ri hs hf hp]))))

;; a record with its call present, not settled
(a/theorem led-ri-new [cs :- (List LedCall), d :- LedDisp]
  (=> (= (:settled d) false) (= (led-call-has cs (:owner d) (:call d)) true) (= ((led-ri cs) d) true))
  (intros hs hc)
  (simp [led-ri hs hc]))

;; a record that is not settled, before an update that keeps it unsettled
(a/theorem led-ri-unsettled [cs :- (List LedCall), r :- LedDisp]
  (=> (= ((led-ri cs) r) true) (= (:planned r) false) (= (:settled r) false))
  (intros hr hp)
  (cases hs (:settled r))
  (case false (rfl))
  (case true (simp [led-ri hs hp] at hr)))

(a/theorem led-ri-put [cs :- (List LedCall), ds :- (List LedDisp), r :- LedDisp]
  (=> (= (led-dall (led-ri cs) ds) true) (= (:settled r) false) (= (led-call-has cs (:owner r) (:call r)) true)
      (= (led-dall (led-ri cs) (led-disps-put ds r)) true))
  (intros h hs hc)
  (exact (led-dall-put _ _ _ h (led-ri-new cs r hs hc))))

(a/theorem led-final-find [rr :- Bool, ps :- (List LedPend), slot :- Nat, p :- LedPend]
  (=> (= (led-pends-final rr ps) true) (= (led-find-pend ps slot) (Option.some LedPend p)) (= (led-pend-final rr p) true))
  (induction ps)
  (case nil (intros ha f) (simp [led-find-pend] at f))
  (case (cons h t ih)
    (intros ha f)
    (simp only [led-pends-final Bool.and_eq_true] at ha)
    (obtain [a1 a2] := ha)
    (cases e (Nat.beq (:slot h) slot))
    (case true (simp only [led-find-pend e Option.some.injEq] at f) (rw [(Eq.symm f)]) (exact a1))
    (case false (simp only [led-find-pend e] at f) (exact (ih a2 f)))))

(a/theorem led-ri-settle [cs :- (List LedCall), r :- LedDisp]
  (=> (= (:planned r) true) (= (led-disp-final r) true) (= ((led-ri cs) (led-disp-settle r)) true))
  (intros hp hf)
  (simp only [led-disp-final led-rr] at hf)
  (simp only [led-ri led-disp-settle led-disp-final led-rr])
  (simp [hf hp]))

(a/theorem sys-ri-step [s :- Sys, c :- SysCmd] (=> (= (sys-ri s) true) (= (sys-ri (:sys (sys-step s c))) true))
  (intro h)
  (simp only [sys-ri] at h)
  (cases c)
  (case (led lc) (simp only [sys-ri sys-step sys-apply sys-eff sys-ledger]) (exact h))
  (case (call o k)
    (simp only [sys-ri sys-step sys-apply sys-eff sys-call])
    (cases hc (Bool.or (led-nat-mem o (:sealed s)) (led-call-has (:calls s) o k)))
    (case true (simp only [hc sys-keep]) (exact h))
    (case false
      (simp only [hc])
      (have m (forall [d :- LedDisp]
                (=> (= ((led-ri (:calls s)) d) true)
                    (= ((led-ri (List.cons LedCall (LedCall.mk o k led-phase-active) (:calls s))) d) true))))
      (intros d hd)
      (exact (led-ri-calls _ _ d (fn [x :- (= (led-call-has (:calls s) (:owner d) (:call d)) true)] (led-call-has-cons _ (LedCall.mk o k led-phase-active) _ _ x)) hd))
      (exact (led-dall-mono _ _ _ m h))))
  (case (reserve d)
    (simp only [sys-ri sys-step sys-apply sys-eff sys-reserve])
    (cases hc (Bool.and (Bool.and (led-call-active (:calls s) (:owner d) (:call d)) (Bool.not (led-nat-mem (:owner d) (:sealed s))))
                        (Bool.and (led-disp-new (:disps s) (:id d))
                                  (Bool.and (led-reserve-ok d) (Bool.and (Bool.not (:planned d)) (Bool.not (:settled d)))))))
    (case false (simp only [hc sys-keep]) (exact h))
    (case true
      (have hc2 := hc)
      (simp only [Bool.and_eq_true] at hc2)
      (obtain [[a1 a2] [a3 [a4 [a5 a6]]]] := hc2)
      (have ns (= (:settled d) false)) (simp at a6) (exact a6)
      (simp only [hc])
      (simp [led-dall (led-ri-new _ d ns (led-active-has _ _ _ a1)) h])))
  (case (admit d x)
    (simp only [sys-ri sys-step sys-apply sys-eff sys-admit])
    (cases hf (led-find-disp (:disps s) d))
    (case none (simp only [sys-keep]) (exact h))
    (case (some r)
      (cases hc (Bool.and (Bool.and (led-call-active (:calls s) (:owner r) (:call r))
                                    (Bool.not (led-nat-mem (:owner r) (:sealed s))))
                          (Bool.and (Bool.not (:planned r)) (led-slot-free (:cmds r) led-slot-admission))))
      (case false (simp only [hc sys-keep]) (exact h))
      (case true
        (have hc2 := hc)
        (simp only [Bool.and_eq_true] at hc2)
        (obtain [[a1 a2] [a3 a4]] := hc2)
        (have np (= (:planned r) false)) (simp at a3) (exact a3)
        (have ns := (led-ri-unsettled _ _ (led-dall-find _ _ _ _ h hf) np))
        (simp only [hc sys-disps])
        (apply led-ri-put)
        (exact h) (exact ns) (exact (led-active-has _ _ _ a1)))))
  (case (plan d hold ps)
    (simp only [sys-ri sys-step sys-apply sys-eff sys-plan])
    (cases hf (led-find-disp (:disps s) d))
    (case none (simp only [sys-keep]) (exact h))
    (case (some r)
      (cases hc (Bool.and (led-call-has (:calls s) (:owner r) (:call r))
                          (Bool.and (Bool.not (:planned r)) (led-plan-ok ps (:cmds r)))))
      (case false (simp only [hc sys-keep]) (exact h))
      (case true
        (have hc2 := hc)
        (simp only [Bool.and_eq_true] at hc2)
        (obtain [a1 [a3 a4]] := hc2)
        (have np (= (:planned r) false)) (simp at a3) (exact a3)
        (have ns := (led-ri-unsettled _ _ (led-dall-find _ _ _ _ h hf) np))
        (simp only [hc])
        (apply led-ri-put)
        (exact h) (exact ns) (exact a1))))
  (case (submit d slot now ack)
    (simp only [sys-ri sys-step sys-apply sys-eff sys-submit])
    (cases hf (led-find-disp (:disps s) d))
    (case none (simp only [sys-keep]) (exact h))
    (case (some r)
      (simp only [])
      (cases hp (led-find-pend (:cmds r) slot))
      (case none (simp only [sys-keep]) (exact h))
      (case (some p)
        (simp only [])
        (cases hc (Bool.and (led-call-has (:calls s) (:owner r) (:call r)) (Bool.not (led-pend-final (led-rr r) p))))
        (case false (simp only [hc sys-keep]) (exact h))
        (case true
          (have hc2 := hc)
          (simp only [Bool.and_eq_true] at hc2)
          (obtain [a1 a2] := hc2)
          (have nf (= (led-pend-final (led-rr r) p) false)) (simp at a2) (exact a2)
          (have ri := (led-dall-find _ _ _ _ h hf))
          (have ns (= (:settled r) false))
          (cases hs (:settled r))
          (case false (rfl))
          (case true
            (cases hd (led-disp-final r))
            (case false (simp [led-ri hs hd] at ri))
            (case true
              (simp only [led-disp-final] at hd)
              (have pf := (led-final-find _ _ _ _ hd hp))
              (rw [nf] at pf)
              (exact (Bool.noConfusion pf))))
          (simp only [hc sys-submit-go])
          (cases ha (Nat.beq ack led-ack-none))
          (case true (simp only [ha sys-disps]) (apply led-ri-put) (exact h) (exact ns) (exact a1))
          (case false (simp only [ha]) (apply led-ri-put) (exact h) (exact ns) (exact a1))))))
  (case (settle d)
    (simp only [sys-ri sys-step sys-apply sys-eff sys-settle])
    (cases hf (led-find-disp (:disps s) d))
    (case none (simp only [sys-keep]) (exact h))
    (case (some r)
      (cases hc (Bool.and (led-call-has (:calls s) (:owner r) (:call r)) (Bool.and (:planned r) (led-disp-final r))))
      (case false (simp only [hc sys-keep]) (exact h))
      (case true
        (have hc2 := hc)
        (simp only [Bool.and_eq_true] at hc2)
        (obtain [a1 [a2 a3]] := hc2)
        (simp only [hc sys-disps])
        (exact (led-dall-put _ _ _ h (led-ri-settle _ r a2 a3))))))
  (case (exit o k)
    (simp only [sys-ri sys-step sys-apply sys-eff sys-exit])
    (cases hh (led-call-has (:calls s) o k))
    (case false (simp only [hh sys-keep]) (exact h))
    (case true
      (simp only [hh])
      (cases hs (led-call-settled (:disps s) o k))
      (case true
        (simp only [hs])
        (have hs2 := hs)
        (simp only [led-call-settled] at hs2)
        (have both := (led-dall-and _ _ _ h hs2))
        (have m (forall [d :- LedDisp]
                  (=> (= (Bool.and ((led-ri (:calls s)) d) (Bool.or (Bool.not (led-of-call d o k)) (:settled d))) true)
                      (= ((led-ri (led-calls-drop (:calls s) o k)) d) true))))
        (intros d hd)
        (simp only [Bool.and_eq_true] at hd)
        (obtain [h1 h2] := hd)
        (cases st (:settled d))
        (case true (exact (led-ri-settled _ _ d h1 st)))
        (case false
          (simp only [st Bool.or_false] at h2)
          (have nof (= (led-of-call d o k) false)) (simp at h2) (exact h2)
          (simp only [led-of-call] at nof)
          (exact (led-ri-calls _ _ d (fn [x :- (= (led-call-has (:calls s) (:owner d) (:call d)) true)]
                                       (Eq.trans (led-calls-drop-has (:calls s) o k (:owner d) (:call d) nof) x)) h1)))
        (exact (led-dall-mono _ _ _ m both)))
      (case false
        (simp only [hs])
        (have m (forall [d :- LedDisp]
                  (=> (= ((led-ri (:calls s)) d) true) (= ((led-ri (led-calls-exit (:calls s) o k)) d) true))))
        (intros d hd)
        (exact (led-ri-calls _ _ d (fn [x :- (= (led-call-has (:calls s) (:owner d) (:call d)) true)]
                                     (Eq.trans (led-calls-exit-has (:calls s) o k (:owner d) (:call d)) x)) hd))
        (exact (led-dall-mono _ _ _ m h)))))
  (case (seal o) (simp only [sys-ri sys-step sys-apply sys-eff]) (exact h))
  (case (charge w hold u id did cost has gaveup now) (simp only [sys-ri sys-step sys-apply sys-eff sys-ledger]) (exact h))
  (case (return-all w to rid eff now) (simp only [sys-ri sys-step sys-apply sys-eff sys-ledger]) (exact h)))

(a/theorem sys-ri-reach [s :- Sys] (=> (SysReach s) (= (sys-ri s) true))
  (intro hr)
  (induction hr)
  (case (init s1 e) (rw [e]) (try (simp [sys-ri sys-init led-dall])))
  (case (step s1 c r ih) (exact (sys-ri-step s1 c ih)))
  (case (env s1 e r ih) (simp only [sys-ri sys-set-led]) (simp only [sys-ri] at ih) (exact ih)))

;; Theorem (retained ownership): in every reachable state, a record with a slot that is not final
;; belongs to a call its owner still holds (active, or exited and awaiting its reconciler)
(a/theorem sys-retained [s :- Sys, d :- Nat, r :- LedDisp]
  (=> (SysReach s) (= (led-find-disp (:disps s) d) (Option.some LedDisp r)) (= (led-disp-final r) false)
      (= (led-call-has (:calls s) (:owner r) (:call r)) true))
  (intros hr hf hn)
  (have i := (sys-ri-reach s hr))
  (simp only [sys-ri] at i)
  (have ri := (led-dall-find _ _ _ _ i hf))
  (cases hc (led-call-has (:calls s) (:owner r) (:call r)))
  (case true (rfl))
  (case false (simp [led-ri hn hc] at ri)))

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
