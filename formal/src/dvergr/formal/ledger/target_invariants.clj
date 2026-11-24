(ns dvergr.formal.ledger.target-invariants
  "TARGET invariants over reachable target states (target.clj; review G1-G3, T3).

    tgt-unsettled-leased  G1: every record that is not settled holds its dispatch lease on its
                          payer (`tgt-li`, an invariant of every reachable state): a settlement
                          the store refuses for good keeps its lease until a crash clears the
                          records (boot). tgt-unsettled-blocks: so the payer's seal cannot commit
    tgt-edges-ranked      G2: the refund edges stay fresh (each new edge's child is new to them
                          and not its own destination); led-edge-rank: along an edge the depth
                          drops by one, so refund edges have no cycle

  G3 and T3 (what a seal transfers) are in target_seal.clj."
  (:require [ansatz.core :as a]
            [dvergr.formal.ledger.state :refer :all]
            [dvergr.formal.ledger.step :refer :all]
            [dvergr.formal.ledger.theorems :refer :all]
            [dvergr.formal.ledger.sys :refer :all]
            [dvergr.formal.ledger.sys-theorems :refer :all]
            [dvergr.formal.ledger.frozen :refer :all]
            [dvergr.formal.ledger.final :refer :all]
            [dvergr.formal.ledger.target :refer :all]
            [dvergr.formal.ledger.target-theorems :refer :all]))

;; ---------------------------------------------------------------------------
;; Frames: what the lease-table steps keep

(a/theorem tgt-settle-phase-le [t :- Tgt, w :- Nat]
  (And (= (:leases (tgt-settle-phase t w)) (:leases t))
       (And (= (:edges (tgt-settle-phase t w)) (:edges t)) (= (:sys (tgt-settle-phase t w)) (:sys t))))
  (simp only [tgt-settle-phase])
  (cases c (Bool.and (Nat.beq (tgt-phase t w) led-ph-closing) (Bool.not (led-has-lease (:leases t) w))))
  (all_goals (simp [c])))

(a/theorem tgt-release-le [t :- Tgt, w :- Nat, k :- Nat, s :- Nat]
  (And (= (:leases (tgt-release t w k s)) (led-drop-lease (:leases t) w k s))
       (And (= (:edges (tgt-release t w k s)) (:edges t)) (= (:sys (tgt-release t w k s)) (:sys t))))
  (simp only [tgt-release])
  (have r := (tgt-settle-phase-le (tgt-with-leases t (led-drop-lease (:leases t) w k s)) w))
  (obtain [r1 [r2 r3]] := r)
  (rw [r1 r2 r3])
  (simp [tgt-with-leases]))

(a/theorem tgt-base-leases-edges [t :- Tgt, c :- SysCmd] (= (:edges (tgt-base-leases t c)) (:edges t))
  (cases c)
  (case (reserve d) (simp [tgt-base-leases tgt-with-leases]))
  (case (settle d) (simp only [tgt-base-leases]) (exact (And.left (And.right (tgt-release-le _ _ _ _)))))
  (all_goals (simp [tgt-base-leases])))

(a/theorem tgt-lease-commit-edges [t :- Tgt, c :- SysCmd, o :- SysOut] (= (:edges (tgt-lease-commit t c o)) (:edges t))
  (simp only [tgt-lease-commit])
  (cases e (Nat.beq (:res o) led-committed))
  (case true (simp only [e]) (rw [(tgt-base-leases-edges (tgt-with-sys t (:sys o)) c)]) (try (simp [tgt-with-sys])))
  (case false (simp [e tgt-with-sys])))

(a/theorem tgt-base-commit-edges [t :- Tgt, c :- SysCmd, o :- SysOut] (= (:edges (tgt-base-commit t c o)) (:edges t))
  (simp only [tgt-base-commit])
  (rw [(And.left (And.right (And.right (And.right (tgt-zero-mark-frame (tgt-lease-commit t c o) c o)))))])
  (exact (tgt-lease-commit-edges t c o)))

;; ---------------------------------------------------------------------------
;; Leases

(a/theorem led-lease-mem-cons [ls :- (List LedLease), l :- LedLease, w :- Nat, k :- Nat, s :- Nat]
  (=> (= (led-lease-mem ls w k s) true) (= (led-lease-mem (List.cons LedLease l ls) w k s) true))
  (intro h)
  (simp [led-lease-mem h]))

(a/theorem led-same-kind [l :- LedLease, w :- Nat, k :- Nat, s :- Nat]
  (=> (= (led-same-lease l w k s) true) (= (:kind l) k))
  (intro h)
  (simp only [led-same-lease Bool.and_eq_true] at h)
  (obtain [h1 [h2 h3]] := h)
  (exact (Nat.eq_of_beq_eq_true h2)))

(a/theorem led-same-subj [l :- LedLease, w :- Nat, k :- Nat, s :- Nat]
  (=> (= (led-same-lease l w k s) true) (= (:subj l) s))
  (intro h)
  (simp only [led-same-lease Bool.and_eq_true] at h)
  (obtain [h1 [h2 h3]] := h)
  (exact (Nat.eq_of_beq_eq_true h3)))

;; dropping one lease keeps every lease no handle of it matches
(a/theorem led-drop-keep [w :- Nat, k :- Nat, s :- Nat, w2 :- Nat, k2 :- Nat, s2 :- Nat, ls :- (List LedLease)]
  (=> (forall [l :- LedLease] (=> (= (led-same-lease l w k s) true) (= (led-same-lease l w2 k2 s2) true) False))
      (= (led-lease-mem ls w2 k2 s2) true) (= (led-lease-mem (led-drop-lease ls w k s) w2 k2 s2) true))
  (intro hd)
  (induction ls)
  (case nil (intro h) (simp [led-lease-mem] at h))
  (case (cons l t ih)
    (intro h)
    (simp only [led-lease-mem] at h)
    (simp only [led-drop-lease])
    (cases e (led-same-lease l w k s))
    (case true
      (try (simp only []))
      (cases e2 (led-same-lease l w2 k2 s2))
      (case true (exact (False.elim (hd l e e2))))
      (case false (rw [e2] at h) (simp only [Bool.false_or] at h) (exact h)))
    (case false
      (simp only [led-lease-mem])
      (cases e2 (led-same-lease l w2 k2 s2))
      (case true (simp))
      (case false (rw [e2] at h) (simp only [Bool.false_or] at h) (simp [(ih h)])))))

(a/theorem led-drop-kind [ls :- (List LedLease), w :- Nat, k :- Nat, s :- Nat, w2 :- Nat, k2 :- Nat, s2 :- Nat]
  (=> (= (Nat.beq k k2) false) (= (led-lease-mem ls w2 k2 s2) true) (= (led-lease-mem (led-drop-lease ls w k s) w2 k2 s2) true))
  (intros hk h)
  (have hd (forall [l :- LedLease] (=> (= (led-same-lease l w k s) true) (= (led-same-lease l w2 k2 s2) true) False)))
  (intros l e1 e2)
  (have a1 := (led-same-kind l w k s e1))
  (have a2 := (led-same-kind l w2 k2 s2 e2))
  (rw [a1] at a2)
  (rw [a2] at hk)
  (simp at hk)
  (exact (led-drop-keep w k s w2 k2 s2 ls hd h)))

(a/theorem led-drop-subj [ls :- (List LedLease), w :- Nat, k :- Nat, s :- Nat, w2 :- Nat, k2 :- Nat, s2 :- Nat]
  (=> (= (Nat.beq s s2) false) (= (led-lease-mem ls w2 k2 s2) true) (= (led-lease-mem (led-drop-lease ls w k s) w2 k2 s2) true))
  (intros hs h)
  (have hd (forall [l :- LedLease] (=> (= (led-same-lease l w k s) true) (= (led-same-lease l w2 k2 s2) true) False)))
  (intros l e1 e2)
  (have a1 := (led-same-subj l w k s e1))
  (have a2 := (led-same-subj l w2 k2 s2 e2))
  (rw [a1] at a2)
  (rw [a2] at hs)
  (simp at hs)
  (exact (led-drop-keep w k s w2 k2 s2 ls hd h)))

(a/theorem led-mem-has [ls :- (List LedLease), w :- Nat, k :- Nat, s :- Nat]
  (=> (= (led-lease-mem ls w k s) true) (= (led-has-lease ls w) true))
  (induction ls)
  (case nil (intro h) (simp [led-lease-mem] at h))
  (case (cons l t ih)
    (intro h)
    (simp only [led-lease-mem] at h)
    (simp only [led-has-lease])
    (cases e (led-same-lease l w k s))
    (case true
      (have e0 := e)
      (simp only [led-same-lease Bool.and_eq_true] at e0)
      (obtain [e1 e2] := e0)
      (rw [e1])
      (try (rfl)))
    (case false (rw [e] at h) (simp only [Bool.false_or] at h) (rw [(ih h) Bool.or_true]))))

(a/theorem tgt-release-ok-kind [k :- Nat] (=> (= (tgt-release-ok k) true) (= (Nat.beq k led-lk-dispatch) false))
  (intro h)
  (cases e (Nat.beq k led-lk-dispatch))
  (case false (rfl))
  (case true (simp only [tgt-release-ok e Bool.or_true Bool.not_true] at h) (exact (Bool.noConfusion h))))

;; ---------------------------------------------------------------------------
;; G1: an unsettled record holds its dispatch lease

(a/defn led-leased [ls :- (List LedLease)] (=> LedDisp Bool)
  (fn [r :- LedDisp] (Bool.or (:settled r) (led-lease-mem ls (:payer r) led-lk-dispatch (:id r)))))
(a/defn tgt-li [t :- Tgt] Bool (led-dall (led-leased (:leases t)) (:disps (:sys t))))

(a/theorem led-li-cons [ls :- (List LedLease), l :- LedLease, ds :- (List LedDisp)]
  (=> (= (led-dall (led-leased ls) ds) true) (= (led-dall (led-leased (List.cons LedLease l ls)) ds) true))
  (intro h)
  (have m (forall [d :- LedDisp] (=> (= ((led-leased ls) d) true) (= ((led-leased (List.cons LedLease l ls)) d) true))))
  (intros d hd)
  (simp only [led-leased] at hd)
  (simp only [led-leased])
  (cases st (:settled d))
  (case true (simp))
  (case false (rw [st] at hd) (simp only [Bool.false_or] at hd) (simp [(led-lease-mem-cons _ l _ _ _ hd)]))
  (exact (led-dall-mono _ _ _ m h)))

(a/theorem led-li-kind [ls :- (List LedLease), w :- Nat, k :- Nat, s :- Nat, ds :- (List LedDisp)]
  (=> (= (Nat.beq k led-lk-dispatch) false) (= (led-dall (led-leased ls) ds) true)
      (= (led-dall (led-leased (led-drop-lease ls w k s)) ds) true))
  (intros hk h)
  (have m (forall [d :- LedDisp] (=> (= ((led-leased ls) d) true) (= ((led-leased (led-drop-lease ls w k s)) d) true))))
  (intros d hd)
  (simp only [led-leased] at hd)
  (simp only [led-leased])
  (cases st (:settled d))
  (case true (simp))
  (case false
    (rw [st] at hd) (simp only [Bool.false_or] at hd)
    (simp [(led-drop-kind ls w k s (:payer d) led-lk-dispatch (:id d) hk hd)]))
  (exact (led-dall-mono _ _ _ m h)))

;; a committed settlement: the settled record's own lease goes, every other one stays
(a/theorem led-li-settle [ls :- (List LedLease), w :- Nat, d :- Nat, r :- LedDisp, ds :- (List LedDisp)]
  (=> (= (:id r) d) (= (:settled r) true) (= (led-dall (led-leased ls) ds) true)
      (= (led-dall (led-leased (led-drop-lease ls w led-lk-dispatch d)) (led-disps-put ds r)) true))
  (intros hi hs)
  (induction ds)
  (case nil (intro ha) (simp [led-disps-put led-dall]))
  (case (cons h t ih)
    (intro ha)
    (simp only [led-dall Bool.and_eq_true] at ha)
    (obtain [a1 a2] := ha)
    (simp only [led-disps-put led-dall])
    (cases e (Nat.beq (:id h) (:id r)))
    (case true (simp [led-leased hs (ih a2)]))
    (case false
      (have k1 (= ((led-leased (led-drop-lease ls w led-lk-dispatch d)) h) true))
      (simp only [led-leased] at a1)
      (simp only [led-leased])
      (cases st (:settled h))
      (case true (simp))
      (case false
        (rw [st] at a1) (simp only [Bool.false_or] at a1)
        (have ne (= (Nat.beq d (:id h)) false))
        (rw [(Eq.symm hi)]) (rw [led-beq-comm]) (exact e)
        (simp [(led-drop-subj ls w led-lk-dispatch d (:payer h) led-lk-dispatch (:id h) ne a1)]))
      (simp [k1 (ih a2)]))))

(a/theorem led-li-new [ls :- (List LedLease), ds :- (List LedDisp), d :- LedDisp]
  (=> (= (led-dall (led-leased ls) ds) true)
      (= (led-dall (led-leased (List.cons LedLease (LedLease.mk (:payer d) led-lk-dispatch (:id d)) ls)) (List.cons LedDisp d ds)) true))
  (intro h)
  (have rest := (led-li-cons ls (LedLease.mk (:payer d) led-lk-dispatch (:id d)) ds h))
  (simp only [led-dall rest Bool.and_true])
  (simp [led-leased led-lease-mem led-same-lease]))

(a/theorem tgt-li-rel [t :- Tgt, w :- Nat, k :- Nat, s :- Nat]
  (=> (= (led-dall (led-leased (led-drop-lease (:leases t) w k s)) (:disps (:sys t))) true) (= (tgt-li (tgt-release t w k s)) true))
  (intro h)
  (simp only [tgt-li])
  (have e := (tgt-release-le t w k s))
  (obtain [e1 [e2 e3]] := e)
  (rw [e1 e3])
  (exact h))

;; a record update that keeps its id, payer and settled flag keeps its lease fact
(a/theorem led-leased-same [ls :- (List LedLease), r :- LedDisp, r2 :- LedDisp]
  (=> (= (:settled r2) (:settled r)) (= (:payer r2) (:payer r)) (= (:id r2) (:id r))
      (= ((led-leased ls) r) true) (= ((led-leased ls) r2) true))
  (intros a b c h)
  (simp only [led-leased] at h)
  (simp only [led-leased])
  (rw [a b c])
  (exact h))

;; the commands whose committed step changes the lease table
(a/defn tgt-takes-lease [c :- SysCmd] Bool
  (match c
    (led lc) false (call o k) false (reserve d) true (admit d x) false (plan d hold ps) false
    (submit d slot now ack) false (settle d) true (exit o k) false (seal o) false
    (charge w hold u id did cost has gaveup now) false (return-all w to rid eff now) false))

(a/theorem tgt-leases-none [c :- SysCmd, x :- Tgt] (=> (= (tgt-takes-lease c) false) (= (tgt-base-leases x c) x))
  (intro h)
  (cases c)
  (case (reserve d) (simp [tgt-takes-lease] at h))
  (case (settle d) (simp [tgt-takes-lease] at h))
  (all_goals (rfl)))

;; a command whose committed step takes no lease
(a/theorem tgt-commit-id [t :- Tgt, c :- SysCmd, o :- SysOut]
  (=> (= (tgt-takes-lease c) false) (= (tgt-li (tgt-with-sys t (:sys o))) true)
      (= (tgt-li (tgt-lease-commit t c o)) true))
  (intros hx h)
  (simp only [tgt-lease-commit])
  (cases e (Nat.beq (:res o) led-committed))
  (case true (try (simp only [])) (rw [(tgt-leases-none c (tgt-with-sys t (:sys o)) hx)]) (exact h))
  (case false (try (simp only [])) (exact h)))

(a/theorem tgt-li-commit [t :- Tgt, b :- SysCmd]
  (=> (= (tgt-li t) true) (= (tgt-li (tgt-lease-commit t b (sys-step (:sys t) b))) true))
  (intro h)
  (simp only [tgt-li] at h)
  (have ne (= (Nat.beq led-refused-caller led-committed) false)) (rfl)
  (cases b)
  (case (led lc)
    (apply (tgt-commit-id t (SysCmd.led lc) (sys-step (:sys t) (SysCmd.led lc)) rfl))
    (simp only [tgt-li tgt-with-sys sys-step sys-apply sys-eff sys-ledger]) (exact h))
  (case (call o k)
    (apply (tgt-commit-id t (SysCmd.call o k) (sys-step (:sys t) (SysCmd.call o k)) rfl))
    (simp only [tgt-li tgt-with-sys sys-step sys-apply sys-eff sys-call])
    (cases hc (Bool.or (led-nat-mem o (:sealed (:sys t))) (led-call-has (:calls (:sys t)) o k)))
    (case true (simp only [hc sys-keep]) (exact h))
    (case false (simp only [hc]) (exact h)))
  (case (reserve d)
    (simp only [tgt-lease-commit sys-step sys-apply sys-eff sys-reserve])
    (cases hc (Bool.and (Bool.and (led-call-active (:calls (:sys t)) (:owner d) (:call d)) (Bool.not (led-nat-mem (:owner d) (:sealed (:sys t)))))
                        (Bool.and (led-disp-new (:disps (:sys t)) (:id d))
                                  (Bool.and (led-reserve-ok d) (Bool.and (Bool.not (:planned d)) (Bool.not (:settled d)))))))
    (case true
      (simp only [hc Nat.beq_refl tgt-base-leases tgt-with-leases tgt-with-sys tgt-li])
      (exact (led-li-new _ _ d h)))
    (case false (simp only [hc sys-keep ne tgt-with-sys tgt-li]) (exact h)))
  (case (admit d x)
    (apply (tgt-commit-id t (SysCmd.admit d x) (sys-step (:sys t) (SysCmd.admit d x)) rfl))
    (simp only [tgt-li tgt-with-sys sys-step sys-apply sys-eff sys-admit])
    (cases hf (led-find-disp (:disps (:sys t)) d))
    (case none (simp only [sys-keep]) (exact h))
    (case (some r)
      (cases hc (Bool.and (Bool.and (led-call-active (:calls (:sys t)) (:owner r) (:call r))
                                    (Bool.not (led-nat-mem (:owner r) (:sealed (:sys t)))))
                          (Bool.and (Bool.not (:planned r)) (led-slot-free (:cmds r) led-slot-admission))))
      (case false (simp only [hc sys-keep]) (exact h))
      (case true (simp only [hc sys-disps]) (apply led-dall-put) (exact h) (exact (led-leased-same _ r _ rfl rfl rfl (led-dall-find _ _ _ _ h hf))))))
  (case (plan d hold ps)
    (apply (tgt-commit-id t (SysCmd.plan d hold ps) (sys-step (:sys t) (SysCmd.plan d hold ps)) rfl))
    (simp only [tgt-li tgt-with-sys sys-step sys-apply sys-eff sys-plan])
    (cases hf (led-find-disp (:disps (:sys t)) d))
    (case none (simp only [sys-keep]) (exact h))
    (case (some r)
      (cases hc (Bool.and (led-call-has (:calls (:sys t)) (:owner r) (:call r))
                          (Bool.and (Bool.not (:planned r)) (led-plan-ok ps (:cmds r)))))
      (case false (simp only [hc sys-keep]) (exact h))
      (case true (simp only [hc]) (apply led-dall-put) (exact h) (exact (led-leased-same _ r _ rfl rfl rfl (led-dall-find _ _ _ _ h hf))))))
  (case (submit d slot now ack)
    (apply (tgt-commit-id t (SysCmd.submit d slot now ack) (sys-step (:sys t) (SysCmd.submit d slot now ack)) rfl))
    (simp only [tgt-li tgt-with-sys sys-step sys-apply sys-eff sys-submit])
    (cases hf (led-find-disp (:disps (:sys t)) d))
    (case none (simp only [sys-keep]) (exact h))
    (case (some r)
      (simp only [])
      (cases hp (led-find-pend (:cmds r) slot))
      (case none (simp only [sys-keep]) (exact h))
      (case (some p)
        (simp only [])
        (cases hc (Bool.and (led-call-has (:calls (:sys t)) (:owner r) (:call r)) (Bool.not (led-pend-final (led-rr r) p))))
        (case false (simp only [hc sys-keep]) (exact h))
        (case true
          (simp only [hc sys-submit-go])
          (cases ha (Nat.beq ack led-ack-none))
          (case true (simp only [ha sys-disps]) (apply led-dall-put) (exact h) (exact (led-leased-same _ r _ rfl rfl rfl (led-dall-find _ _ _ _ h hf))))
          (case false (simp only [ha]) (apply led-dall-put) (exact h) (exact (led-leased-same _ r _ rfl rfl rfl (led-dall-find _ _ _ _ h hf))))))))
  (case (settle d)
    (simp only [tgt-lease-commit sys-step sys-apply sys-eff sys-settle])
    (cases hf (led-find-disp (:disps (:sys t)) d))
    (case none (simp only [sys-keep ne tgt-with-sys tgt-li]) (exact h))
    (case (some r)
      (cases hc (Bool.and (led-call-has (:calls (:sys t)) (:owner r) (:call r)) (Bool.and (:planned r) (led-disp-final r))))
      (case false (simp only [hc sys-keep ne tgt-with-sys tgt-li]) (exact h))
      (case true
        (simp only [hc sys-disps Nat.beq_refl tgt-base-leases])
        (apply tgt-li-rel)
        (simp only [tgt-with-sys])
        (exact (led-li-settle (:leases t) _ d (led-disp-settle r) (:disps (:sys t)) (led-find-disp-id _ _ _ hf) rfl h)))))
  (case (exit o k)
    (apply (tgt-commit-id t (SysCmd.exit o k) (sys-step (:sys t) (SysCmd.exit o k)) rfl))
    (simp only [tgt-li tgt-with-sys sys-step sys-apply sys-eff sys-exit])
    (cases hh (led-call-has (:calls (:sys t)) o k))
    (case false (simp only [hh sys-keep]) (exact h))
    (case true (simp only [hh]) (exact h)))
  (case (seal o)
    (apply (tgt-commit-id t (SysCmd.seal o) (sys-step (:sys t) (SysCmd.seal o)) rfl))
    (simp only [tgt-li tgt-with-sys sys-step sys-apply sys-eff]) (exact h))
  (case (charge w hold u id did cost has gaveup now)
    (apply (tgt-commit-id t (SysCmd.charge w hold u id did cost has gaveup now) (sys-step (:sys t) (SysCmd.charge w hold u id did cost has gaveup now)) rfl))
    (simp only [tgt-li tgt-with-sys sys-step sys-apply sys-eff sys-ledger]) (exact h))
  (case (return-all w to rid eff now)
    (apply (tgt-commit-id t (SysCmd.return-all w to rid eff now) (sys-step (:sys t) (SysCmd.return-all w to rid eff now)) rfl))
    (simp only [tgt-li tgt-with-sys sys-step sys-apply sys-eff sys-ledger]) (exact h)))

(a/theorem tgt-li-step [t :- Tgt, c :- TgtCmd] (=> (= (tgt-li t) true) (= (tgt-li (:tgt (tgt-step t c))) true))
  (intro h)
  (cases c)
  (case (base b)
    (simp only [tgt-step tgt-base])
    (cases c0 (tgt-charge-replayed t b))
    (case true (exact h))
    (case false
    (cases c1 (tgt-base-ok t b))
    (case false (exact h))
    (case true
      (cases c2 (led-cmds-clear (:seals t) (:cmds (sys-eff (:sys t) b))))
      (case false (exact h))
      (case true
        (show (= (tgt-li (tgt-base-commit t b (sys-step (:sys t) b))) true))
        (have fr := (tgt-zero-mark-frame (tgt-lease-commit t b (sys-step (:sys t) b)) b (sys-step (:sys t) b)))
        (obtain [f1 [f2 [f3 f4]]] := fr)
        (simp only [tgt-li tgt-base-commit])
        (rw [f3 f1])
        (exact (tgt-li-commit t b h))))))
  (case (fund w to)
    (simp only [tgt-step tgt-fund])
    (cases c1 (tgt-fund-ok t w to))
    (case false (exact h))
    (case true
      (exact (led-li-cons (List.cons LedLease (LedLease.mk w led-lk-funding 0) (List.cons LedLease (LedLease.mk to led-lk-child w) (:leases t)))
                          (LedLease.mk w led-lk-owner 0) (:disps (:sys t))
               (led-li-cons (List.cons LedLease (LedLease.mk to led-lk-child w) (:leases t)) (LedLease.mk w led-lk-funding 0) (:disps (:sys t))
                 (led-li-cons (:leases t) (LedLease.mk to led-lk-child w) (:disps (:sys t)) h))))))
  (case (release w k s)
    (simp only [tgt-step])
    (cases c1 (tgt-release-ok k))
    (case false (exact h))
    (case true
      (show (= (tgt-li (tgt-release t w k s)) true))
      (apply tgt-li-rel)
      (exact (led-li-kind (:leases t) w k s (:disps (:sys t)) (tgt-release-ok-kind k c1) h))))
  (case (close w)
    (simp only [tgt-step tgt-close])
    (cases c1 (Nat.beq (tgt-phase t w) led-ph-open))
    (case false (exact h))
    (case true
      (show (= (tgt-li (tgt-settle-phase (Tgt.mk (:sys t) (:leases t) (led-set-phase (:phases t) w led-ph-closing) (:seals t) (:edges t) (:life t)) w)) true))
      (have e := (tgt-settle-phase-le (Tgt.mk (:sys t) (:leases t) (led-set-phase (:phases t) w led-ph-closing) (:seals t) (:edges t) (:life t)) w))
      (obtain [e1 [e2 e3]] := e)
      (simp only [tgt-li])
      (rw [e1 e3])
      (exact h)))
  (case (seal w now)
    (simp only [tgt-step tgt-seal])
    (cases c0 (led-sealed-w (:seals t) w))
    (case true (exact h))
    (case false
      (cases c1 (tgt-seal-ready t w))
      (case false (exact h))
      (case true
        (cases c2 (tgt-seal-commits t w now))
        (case false (exact h))
        (case true
          (show (= (tgt-li (tgt-sealed-state t w now)) true))
          (simp only [tgt-sealed-state])
          (apply tgt-li-rel)
          (exact (led-li-kind (:leases t) (tgt-dest t w) led-lk-child w (:disps (:sys t)) rfl h))))))
  (case crash (rfl))
  (case (recover w)
    (simp only [tgt-step tgt-recover])
    (cases c1 (tgt-recover-ok t w))
    (all_goals (exact h)))
  (case (acquire w k s)
    (simp only [tgt-step tgt-acquire])
    (cases c1 (tgt-acquire-ok t w k))
    (case false (exact h))
    (case true (exact (led-li-cons (:leases t) (LedLease.mk w k s) (:disps (:sys t)) h))))
  (case (ledger to r)
    (simp only [tgt-step tgt-ledger])
    (cases c1 (Nat.beq to led-ls-stopped))
    (case false (exact h))
    (case true (cases c2 (led-live (:leases t))) (case true (exact h)) (case false (rfl)))))

(a/theorem tgt-li-reach [t :- Tgt] (=> (TgtReach t) (= (tgt-li t) true))
  (intro hr)
  (induction hr)
  (case (init t1 e) (rw [e]) (try (rfl)))
  (case (step t1 c en r ih) (exact (tgt-li-step t1 c ih)))
  (case (env t1 e r ih) (exact ih)))

;; Theorem (G1): in every reachable target state, a record that is not settled holds its dispatch
;; lease on its payer. A settlement the store refuses for good is never settled, so its lease
;; stays until a crash clears the records
(a/theorem tgt-unsettled-leased [t :- Tgt, d :- Nat, r :- LedDisp]
  (=> (TgtReach t) (= (led-find-disp (:disps (:sys t)) d) (Option.some LedDisp r)) (= (:settled r) false)
      (= (led-lease-mem (:leases t) (:payer r) led-lk-dispatch (:id r)) true))
  (intros hr hf hs)
  (have a := (led-dall-find (led-leased (:leases t)) (:disps (:sys t)) d r (tgt-li-reach t hr) hf))
  (simp only [led-leased] at a)
  (rw [hs] at a)
  (simp only [Bool.false_or] at a)
  (exact a))

;; ... so the payer's seal cannot commit while the record is unsettled
(a/theorem tgt-unsettled-blocks [t :- Tgt, d :- Nat, r :- LedDisp, now :- Nat]
  (=> (TgtReach t) (= (led-find-disp (:disps (:sys t)) d) (Option.some LedDisp r)) (= (:settled r) false)
      (Not (= (:res (tgt-step t (TgtCmd.seal (:payer r) now))) led-committed)))
  (intros hr hf hs)
  (exact (tgt-child-blocks t (:payer r) 0 now
           (led-mem-has (:leases t) (:payer r) led-lk-dispatch (:id r) (tgt-unsettled-leased t d r hr hf hs)))))

;; ---------------------------------------------------------------------------
;; G2: refund edges are fresh, hence ranked (no cycle)

(a/defn led-edges-fresh [es :- (List LedPar)] Bool
  (match es nil true
         (cons e t) (Bool.and (Bool.and (Bool.not (Nat.beq (:child e) (:parent e))) (Bool.not (led-node-in t (:child e))))
                              (led-edges-fresh t))))

(a/theorem tgt-edges-step [t :- Tgt, c :- TgtCmd]
  (=> (= (led-edges-fresh (:edges t)) true) (= (led-edges-fresh (:edges (:tgt (tgt-step t c)))) true))
  (intro h)
  (cases c)
  (case (base b)
    (simp only [tgt-step tgt-base])
    (cases c0 (tgt-charge-replayed t b))
    (case true (exact h))
    (case false
    (cases c1 (tgt-base-ok t b))
    (case false (exact h))
    (case true
      (cases c2 (led-cmds-clear (:seals t) (:cmds (sys-eff (:sys t) b))))
      (case false (exact h))
      (case true
        (show (= (led-edges-fresh (:edges (tgt-base-commit t b (sys-step (:sys t) b)))) true))
        (rw [(tgt-base-commit-edges t b (sys-step (:sys t) b))])
        (exact h)))))
  (case (fund w to)
    (simp only [tgt-step tgt-fund])
    (cases c1 (tgt-fund-ok t w to))
    (case false (exact h))
    (case true
      (show (= (led-edges-fresh (List.cons LedPar (LedPar.mk w to) (:edges t))) true))
      (have f := c1)
      (simp only [tgt-fund-ok Bool.and_eq_true] at f)
      (obtain [a [[b1 b2] b3]] := f)
      (simp only [led-edges-fresh b1 b2 h Bool.and_self])))
  (case (release w k s)
    (simp only [tgt-step])
    (cases c1 (tgt-release-ok k))
    (case false (exact h))
    (case true
      (show (= (led-edges-fresh (:edges (tgt-release t w k s))) true))
      (rw [(And.left (And.right (tgt-release-le t w k s)))])
      (exact h)))
  (case (close w)
    (simp only [tgt-step tgt-close])
    (cases c1 (Nat.beq (tgt-phase t w) led-ph-open))
    (case false (exact h))
    (case true
      (show (= (led-edges-fresh (:edges (tgt-settle-phase (Tgt.mk (:sys t) (:leases t) (led-set-phase (:phases t) w led-ph-closing) (:seals t) (:edges t) (:life t)) w))) true))
      (rw [(And.left (And.right (tgt-settle-phase-le (Tgt.mk (:sys t) (:leases t) (led-set-phase (:phases t) w led-ph-closing) (:seals t) (:edges t) (:life t)) w)))])
      (exact h)))
  (case (seal w now)
    (simp only [tgt-step tgt-seal])
    (cases c0 (led-sealed-w (:seals t) w))
    (case true (exact h))
    (case false
      (cases c1 (tgt-seal-ready t w))
      (case false (exact h))
      (case true
        (cases c2 (tgt-seal-commits t w now))
        (case false (exact h))
        (case true
          (show (= (led-edges-fresh (:edges (tgt-sealed-state t w now))) true))
          (simp only [tgt-sealed-state])
          (rw [(And.left (And.right (tgt-release-le _ _ _ _)))])
          (exact h)))))
  (case crash (exact h))
  (case (recover w)
    (simp only [tgt-step tgt-recover])
    (cases c1 (tgt-recover-ok t w))
    (all_goals (exact h)))
  (case (acquire w k s)
    (simp only [tgt-step tgt-acquire])
    (cases c1 (tgt-acquire-ok t w k))
    (all_goals (exact h)))
  (case (ledger to r)
    (simp only [tgt-step tgt-ledger])
    (cases c1 (Nat.beq to led-ls-stopped))
    (case false (exact h))
    (case true (cases c2 (led-live (:leases t))) (all_goals (exact h)))))

;; Theorem (G2): every reachable target state's refund edges are fresh
(a/theorem tgt-edges-ranked [t :- Tgt] (=> (TgtReach t) (= (led-edges-fresh (:edges t)) true))
  (intro hr)
  (induction hr)
  (case (init t1 e) (rw [e]) (try (rfl)))
  (case (step t1 c en r ih) (exact (tgt-edges-step t1 c ih)))
  (case (env t1 e r ih) (exact ih)))

;; the depth of w: the number of refund edges from w to a wallet without one
(a/defn led-depth [es :- (List LedPar), w :- Nat] Nat
  (match es nil 0 (cons e t) (if (Nat.beq (:child e) w) (+ 1 (led-depth t (:parent e))) (led-depth t w))))

(a/theorem led-dest-node [es :- (List LedPar), w :- Nat]
  (=> (= (led-has-edge es w) true) (= (led-node-in es (led-dest es w)) true))
  (induction es)
  (case nil (intro h) (simp [led-has-edge] at h))
  (case (cons e t ih)
    (intro h)
    (cases c (Nat.beq (:child e) w))
    (case true (simp [led-dest c led-node-in]))
    (case false (simp only [led-has-edge c Bool.false_or] at h) (simp [led-dest c led-node-in (ih h)]))))

(a/theorem led-node-ne [t :- (List LedPar), x :- Nat, c :- Nat]
  (=> (= (led-node-in t x) true) (= (led-node-in t c) false) (= (Nat.beq c x) false))
  (intros h1 h2)
  (cases e (Nat.beq c x))
  (case false (rfl))
  (case true (rw [(Nat.eq_of_beq_eq_true e)] at h2) (rw [h1] at h2) (exact (Bool.noConfusion h2))))

;; Theorem (G2): along a refund edge the depth drops by one, so no wallet reaches itself
(a/theorem led-edge-rank [es :- (List LedPar), w :- Nat]
  (=> (= (led-edges-fresh es) true) (= (led-has-edge es w) true)
      (= (led-depth es w) (+ (led-depth es (led-dest es w)) 1)))
  (induction es)
  (case nil (intros f h) (simp [led-has-edge] at h))
  (case (cons e t ih)
    (intros f h)
    (simp only [led-edges-fresh Bool.and_eq_true] at f)
    (obtain [[f1 f2] f3] := f)
    (have g1 := (led-not-true _ f1))
    (have g2 := (led-not-true _ f2))
    (cases c (Nat.beq (:child e) w))
    (case true (simp only [led-depth led-dest c g1]) (try (omega)))
    (case false
      (simp only [led-has-edge c Bool.false_or] at h)
      (have ne := (led-node-ne t (led-dest t w) (:child e) (led-dest-node t w h) g2))
      (simp only [led-depth led-dest c ne])
      (exact (ih f3 h)))))

