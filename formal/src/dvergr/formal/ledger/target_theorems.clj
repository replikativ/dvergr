(ns dvergr.formal.ledger.target-theorems
  "TARGET theorems (v4; target.clj).

    tgt-led              every reachable target ledger is a reachable 0a ledger
    tgt-sealed-untouched (a) no posting into a sealed member: whatever a step does, a sealed member's
                         balance is unchanged and it stays sealed (the writer-side guard)
    tgt-seal-no-lease    (b) a seal commits only with no lease on the wallet
    tgt-seal-flow        (c) at the seal, everything that entered the subtree from outside has left
                         it (B3 with inside = 0, per installed unit)
    tgt-seal-replay      (d) a seal replayed on a sealed wallet is a duplicate and changes nothing
    tgt-fund-sealed      (f) a refund edge into a sealed wallet is refused; tgt-child-blocks: a
                         child's refund lease blocks its parent's seal
    tgt-recover-seals    (g) after a crash, a wallet with no live lease, its children sealed and its
                         destination open, is sealed by recover and a committing seal (leaves first)
    tgt-g1-refused-settle  review G1: a settle the caller layer refuses keeps the dispatch lease
    (target_traces.clj: tgt-traces, tgt-g1-refused-settle)
    tgt-traces           (e, f, g) hold-strand, late-release, the nested case, and a settlement
                         refused for good (blocked until a reboot), replayed as target traces,
                         strand nothing"
  (:require [ansatz.core :as a]
            [dvergr.formal.ledger.state :refer :all]
            [dvergr.formal.ledger.step :refer :all]
            [dvergr.formal.ledger.inv :refer :all]
            [dvergr.formal.ledger.theorems :refer :all]
            [dvergr.formal.ledger.subtree :refer :all]
            [dvergr.formal.ledger.sys :refer :all]
            [dvergr.formal.ledger.sys-theorems :refer :all]
            [dvergr.formal.ledger.final :refer :all]
            [dvergr.formal.ledger.blocked :refer :all]
            [dvergr.formal.ledger.target :refer :all]))

;; ---------------------------------------------------------------------------
;; The lease table touches no ledger

(a/theorem tgt-settle-phase-sys [t :- Tgt, w :- Nat]
  (And (= (:sys (tgt-settle-phase t w)) (:sys t)) (= (:seals (tgt-settle-phase t w)) (:seals t)))
  (simp only [tgt-settle-phase])
  (cases c (Bool.and (Nat.beq (tgt-phase t w) led-ph-closing) (Bool.not (led-has-lease (:leases t) w))))
  (all_goals (simp [c])))

(a/theorem tgt-release-sys [t :- Tgt, w :- Nat, k :- Nat, s :- Nat]
  (And (= (:sys (tgt-release t w k s)) (:sys t)) (= (:seals (tgt-release t w k s)) (:seals t)))
  (simp only [tgt-release])
  (have r := (tgt-settle-phase-sys (tgt-with-leases t (led-drop-lease (:leases t) w k s)) w))
  (obtain [r1 r2] := r)
  (rw [r1 r2])
  (simp [tgt-with-leases]))

(a/theorem tgt-base-leases-sys [t :- Tgt, c :- SysCmd]
  (And (= (:sys (tgt-base-leases t c)) (:sys t)) (= (:seals (tgt-base-leases t c)) (:seals t)))
  (cases c)
  (case (reserve d) (simp [tgt-base-leases tgt-with-leases]))
  (case (settle d) (simp only [tgt-base-leases]) (exact (tgt-release-sys _ _ _ _)))
  (all_goals (simp [tgt-base-leases])))

(a/theorem tgt-lease-commit-sys [t :- Tgt, c :- SysCmd, o :- SysOut]
  (And (= (:sys (tgt-lease-commit t c o)) (:sys o)) (= (:seals (tgt-lease-commit t c o)) (:seals t)))
  (simp only [tgt-lease-commit])
  (cases e (Nat.beq (:res o) led-committed))
  (case true
    (simp only [e])
    (have r := (tgt-base-leases-sys (tgt-with-sys t (:sys o)) c))
    (obtain [r1 r2] := r)
    (rw [r1 r2])
    (simp [tgt-with-sys]))
  (case false (simp [e tgt-with-sys])))

;; a zero outcome touches only the lifecycle's record of zeros
(a/theorem tgt-zero-mark-frame [x :- Tgt, c :- SysCmd, o :- SysOut]
  (And (= (:sys (tgt-zero-mark x c o)) (:sys x))
  (And (= (:seals (tgt-zero-mark x c o)) (:seals x))
  (And (= (:leases (tgt-zero-mark x c o)) (:leases x))
  (And (= (:edges (tgt-zero-mark x c o)) (:edges x)) (= (:phases (tgt-zero-mark x c o)) (:phases x))))))
  (simp only [tgt-zero-mark])
  (cases e (tgt-zero-outcome c o))
  (all_goals (simp [tgt-with-life])))

(a/theorem tgt-base-commit-sys [t :- Tgt, c :- SysCmd, o :- SysOut]
  (And (= (:sys (tgt-base-commit t c o)) (:sys o)) (= (:seals (tgt-base-commit t c o)) (:seals t)))
  (simp only [tgt-base-commit])
  (have z := (tgt-zero-mark-frame (tgt-lease-commit t c o) c o))
  (obtain [z1 [z2 z3]] := z)
  (rw [z1 z2])
  (exact (tgt-lease-commit-sys t c o)))

(a/theorem sys-step-reach-led [s :- Sys, c :- SysCmd] (=> (LReach (:led s)) (LReach (:led (:sys (sys-step s c)))))
  (intro h)
  (exact (led-run-reach (:cmds (sys-eff s c)) (:led s) h)))

(a/theorem tgt-step-led [t :- Tgt, c :- TgtCmd] (=> (LReach (:led (:sys t))) (LReach (:led (:sys (:tgt (tgt-step t c))))))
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
        (have e := (tgt-base-commit-sys t b (sys-step (:sys t) b)))
        (obtain [e1 e2] := e)
        (show (LReach (:led (:sys (tgt-base-commit t b (sys-step (:sys t) b))))))
        (rw [e1])
        (exact (sys-step-reach-led (:sys t) b h))))))
  (case (fund w to)
    (simp only [tgt-step tgt-fund])
    (cases c1 (tgt-fund-ok t w to))
    (all_goals (exact h)))
  (case (release w k s)
    (simp only [tgt-step])
    (cases c1 (tgt-release-ok k))
    (case false (exact h))
    (case true
      (show (LReach (:led (:sys (tgt-release t w k s)))))
      (have e := (tgt-release-sys t w k s)) (obtain [e1 e2] := e) (rw [e1]) (exact h)))
  (case (close w)
    (simp only [tgt-step tgt-close])
    (cases c1 (Nat.beq (tgt-phase t w) led-ph-open))
    (case false (exact h))
    (case true
      (have e := (tgt-settle-phase-sys (Tgt.mk (:sys t) (:leases t) (led-set-phase (:phases t) w led-ph-closing) (:seals t) (:edges t) (:life t)) w))
      (obtain [e1 e2] := e) (rw [e1]) (exact h)))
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
          (simp only [tgt-sealed-state])
          (have e := (tgt-release-sys (Tgt.mk (sys-set-led (:sys t) (led-exec (:led (:sys t)) (tgt-seal-cmds t w now)))
                                              (:leases t) (led-set-phase (:phases t) w led-ph-sealed)
                                              (List.cons LedSeal (LedSeal.mk w (tgt-members t w) (tgt-dest t w)) (:seals t))
                                              (:edges t) (:life t))
                                      (tgt-dest t w) led-lk-child w))
          (obtain [e1 e2] := e) (rw [e1])
          (exact (led-run-reach (tgt-seal-cmds t w now) (:led (:sys t)) h))))))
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

;; Theorem (target): every ledger of a reachable target state is a reachable 0a ledger
(a/theorem tgt-led [t :- Tgt] (=> (TgtReach t) (LReach (:led (:sys t))))
  (intro hr)
  (induction hr)
  (case (init t1 e) (rw [e]) (exact (LReach.init led-init rfl)))
  (case (step t1 c en r ih) (exact (tgt-step-led t1 c ih)))
  (case (env t1 e r ih) (exact (LReach.env _ e ih))))

;; ---------------------------------------------------------------------------
;; (a) No posting into a sealed member

(a/theorem led-bool-ne [f :- (=> Nat Bool), a :- Nat, b :- Nat]
  (=> (= (f a) true) (= (f b) false) (Not (= a b)))
  (intros ha hb e)
  (rw [e] at ha)
  (rw [ha] at hb)
  (exact (Bool.noConfusion hb)))

(a/theorem led-step-untouched [l :- Led, c :- LedCmd, S :- (List LedSeal), y :- Nat, k :- Nat]
  (=> (= (led-cmd-clear S c) true) (= (led-sealed-member S y) true)
      (= ((:bal (:led (led-step l c))) y k) ((:bal l) y k)))
  (intros hg hy)
  (cases hc (Nat.beq (:res (led-step l c)) led-committed))
  (case false (rw [(led-atomic l c (Nat.ne_of_beq_eq_false hc))]))
  (case true
    (have hc2 := (Nat.eq_of_beq_eq_true hc))
    (cases c)
    (case (xfer x now)
      (simp only [led-cmd-clear led-xfer-clear Bool.and_eq_true] at hg)
      (obtain [g1 g2] := hg)
      (have ns := (led-bool-ne (led-sealed-member S) _ _ hy (led-not-true _ g1)))
      (have nd := (led-bool-ne (led-sealed-member S) _ _ hy (led-not-true _ g2)))
      (exact (led-frame-acct l (LedCmd.xfer x now) x y k hc2 rfl ns nd)))
    (case (open w)
      (have ok := (led-open-new _ _ hc2))
      (obtain [f e] := ok)
      (rw [e])
      (try (simp only [led-add-acct])))
    (case (alloc w x)
      (simp only [led-cmd-clear led-xfer-clear Bool.and_eq_true] at hg)
      (obtain [g0 [g1 g2]] := hg)
      (have ns := (led-bool-ne (led-sealed-member S) _ _ hy (led-not-true _ g1)))
      (have nd := (led-bool-ne (led-sealed-member S) _ _ hy (led-not-true _ g2)))
      (exact (led-frame-acct l (LedCmd.alloc w x) x y k hc2 rfl ns nd)))
    (case (unit u d)
      (have fr := (led-unit-frame l u d))
      (obtain [b a r] := fr)
      (rw [b]))))

(a/theorem led-exec-untouched [cs :- (List LedCmd), S :- (List LedSeal), y :- Nat, k :- Nat]
  (forall [l :- Led] (=> (= (led-cmds-clear S cs) true) (= (led-sealed-member S y) true)
                         (= ((:bal (led-exec l cs)) y k) ((:bal l) y k))))
  (induction cs)
  (case nil (intros l hg hy) (rfl))
  (case (cons c t ih)
    (intros l hg hy)
    (simp only [led-cmds-clear Bool.and_eq_true] at hg)
    (obtain [g1 g2] := hg)
    (simp only [led-exec])
    (rw [(ih (:led (led-step l c)) g2 hy)])
    (exact (led-step-untouched l c S y k g1 hy))))

(a/theorem led-sealed-member-cons [ss :- (List LedSeal), s :- LedSeal, y :- Nat]
  (=> (= (led-sealed-member ss y) true) (= (led-sealed-member (List.cons LedSeal s ss) y) true))
  (intro h)
  (simp [led-sealed-member h]))

;; Theorem (target a): a sealed member is never posted to: whatever a step does, its balance is
;; unchanged, and it stays sealed
(a/theorem tgt-sealed-untouched [t :- Tgt, c :- TgtCmd, y :- Nat, k :- Nat]
  (=> (= (led-sealed-member (:seals t) y) true)
      (And (= ((:bal (:led (:sys (:tgt (tgt-step t c))))) y k) ((:bal (:led (:sys t))) y k))
           (= (led-sealed-member (:seals (:tgt (tgt-step t c))) y) true)))
  (intro hy)
  (cases c)
  (case (base b)
    (simp only [tgt-step tgt-base])
    (cases c0 (tgt-charge-replayed t b))
    (case true (exact (And.intro rfl hy)))
    (case false
    (cases c1 (tgt-base-ok t b))
    (case false (exact (And.intro rfl hy)))
    (case true
      (cases c2 (led-cmds-clear (:seals t) (:cmds (sys-eff (:sys t) b))))
      (case false (exact (And.intro rfl hy)))
      (case true
        (have e := (tgt-base-commit-sys t b (sys-step (:sys t) b)))
        (obtain [e1 e2] := e)
        (show (And (= ((:bal (:led (:sys (tgt-base-commit t b (sys-step (:sys t) b))))) y k) ((:bal (:led (:sys t))) y k))
                   (= (led-sealed-member (:seals (tgt-base-commit t b (sys-step (:sys t) b))) y) true)))
        (rw [e1 e2])
        (exact (And.intro (led-exec-untouched (:cmds (sys-eff (:sys t) b)) (:seals t) y k (:led (:sys t)) c2 hy) hy))))))
  (case (fund w to)
    (simp only [tgt-step tgt-fund])
    (cases c1 (tgt-fund-ok t w to))
    (all_goals (exact (And.intro rfl hy))))
  (case (release w k2 s)
    (simp only [tgt-step])
    (cases c1 (tgt-release-ok k2))
    (case false (exact (And.intro rfl hy)))
    (case true
      (show (And (= ((:bal (:led (:sys (tgt-release t w k2 s)))) y k) ((:bal (:led (:sys t))) y k))
                 (= (led-sealed-member (:seals (tgt-release t w k2 s)) y) true)))
      (have e := (tgt-release-sys t w k2 s)) (obtain [e1 e2] := e) (rw [e1 e2]) (exact (And.intro rfl hy))))
  (case (close w)
    (simp only [tgt-step tgt-close])
    (cases c1 (Nat.beq (tgt-phase t w) led-ph-open))
    (case false (exact (And.intro rfl hy)))
    (case true
      (have e := (tgt-settle-phase-sys (Tgt.mk (:sys t) (:leases t) (led-set-phase (:phases t) w led-ph-closing) (:seals t) (:edges t) (:life t)) w))
      (obtain [e1 e2] := e) (rw [e1 e2]) (exact (And.intro rfl hy))))
  (case (seal w now)
    (simp only [tgt-step tgt-seal])
    (cases c0 (led-sealed-w (:seals t) w))
    (case true (exact (And.intro rfl hy)))
    (case false
      (cases c1 (tgt-seal-ready t w))
      (case false (exact (And.intro rfl hy)))
      (case true
        (cases c2 (tgt-seal-commits t w now))
        (case false (exact (And.intro rfl hy)))
        (case true
          (have hc2 := c2)
          (simp only [tgt-seal-commits Bool.and_eq_true] at hc2)
          (obtain [[g1 g2] g3] := hc2)
          (simp only [tgt-sealed-state])
          (have e := (tgt-release-sys (Tgt.mk (sys-set-led (:sys t) (led-exec (:led (:sys t)) (tgt-seal-cmds t w now)))
                                              (:leases t) (led-set-phase (:phases t) w led-ph-sealed)
                                              (List.cons LedSeal (LedSeal.mk w (tgt-members t w) (tgt-dest t w)) (:seals t))
                                              (:edges t) (:life t))
                                      (tgt-dest t w) led-lk-child w))
          (obtain [e1 e2] := e) (rw [e1 e2])
          (exact (And.intro (led-exec-untouched (tgt-seal-cmds t w now) (:seals t) y k (:led (:sys t)) g1 hy)
                            (led-sealed-member-cons _ _ _ hy)))))))
  (case crash (exact (And.intro rfl hy)))
  (case (recover w)
    (simp only [tgt-step tgt-recover])
    (cases c1 (tgt-recover-ok t w))
    (all_goals (exact (And.intro rfl hy))))
  (case (acquire w k2 s)
    (simp only [tgt-step tgt-acquire])
    (cases c1 (tgt-acquire-ok t w k2))
    (all_goals (exact (And.intro rfl hy))))
  (case (ledger to r)
    (simp only [tgt-step tgt-ledger])
    (cases c1 (Nat.beq to led-ls-stopped))
    (case false (exact (And.intro rfl hy)))
    (case true (cases c2 (led-live (:leases t))) (all_goals (exact (And.intro rfl hy))))))

;; ---------------------------------------------------------------------------
;; (b), (d), (f)

;; Theorem (target b): a seal commits only with no lease on the wallet
(a/theorem tgt-seal-no-lease [t :- Tgt, w :- Nat, now :- Nat]
  (=> (= (:res (tgt-step t (TgtCmd.seal w now))) led-committed) (= (led-has-lease (:leases t) w) false))
  (intro hc)
  (cases hl (led-has-lease (:leases t) w))
  (case false (rfl))
  (case true
    (simp only [tgt-step tgt-seal] at hc)
    (cases c0 (led-sealed-w (:seals t) w))
    (case true (simp [c0 led-duplicate led-committed] at hc))
    (case false
      (have nr (= (tgt-seal-ready t w) false))
      (simp [tgt-seal-ready hl])
      (simp [c0 nr led-refused-phase led-committed] at hc))))

;; Theorem (target d): a seal replayed on a sealed wallet is a duplicate and changes nothing
(a/theorem tgt-seal-replay [t :- Tgt, w :- Nat, now :- Nat]
  (=> (= (led-sealed-w (:seals t) w) true) (= (tgt-step t (TgtCmd.seal w now)) (TgtOut.mk t led-duplicate)))
  (intro h)
  (simp only [tgt-step tgt-seal h]))

;; Theorem (target f): a refund edge into a sealed wallet is refused ...
(a/theorem tgt-fund-sealed [t :- Tgt, w :- Nat, to :- Nat]
  (=> (= (led-sealed-member (:seals t) to) true) (= (tgt-step t (TgtCmd.fund w to)) (TgtOut.mk t led-refused-sealed)))
  (intro h)
  (simp only [tgt-step tgt-fund tgt-fund-ok tgt-fund-to-ok tgt-fund-res h Bool.not_true Bool.and_false Bool.false_and]))

;; ... and a child's refund lease on its destination blocks the destination's seal
(a/theorem tgt-child-blocks [t :- Tgt, to :- Nat, w :- Nat, now :- Nat]
  (=> (= (led-has-lease (:leases t) to) true) (Not (= (:res (tgt-step t (TgtCmd.seal to now))) led-committed)))
  (intros h hc)
  (have nl := (tgt-seal-no-lease t to now hc))
  (rw [h] at nl)
  (exact (Bool.noConfusion nl)))

;; ---------------------------------------------------------------------------
;; (c) B3 at the seal

(a/theorem led-zero-at-mem [l :- Led, y :- Nat, us :- (List Nat), k :- Nat]
  (=> (= (led-zero-at l y us) true) (= (led-nat-mem k us) true) (= ((:bal l) y k) 0))
  (induction us)
  (case nil (intros h m) (simp [led-nat-mem] at m))
  (case (cons u t ih)
    (intros h m)
    (simp only [led-zero-at Bool.and_eq_true] at h)
    (obtain [h1 h2] := h)
    (cases e (Nat.beq u k))
    (case true (rw [(Eq.symm (Nat.eq_of_beq_eq_true e))]) (exact (Nat.eq_of_beq_eq_true h1)))
    (case false (simp only [led-nat-mem e Bool.false_or] at m) (exact (ih h2 m)))))

(a/theorem led-all-zero-mem [l :- Led, ms :- (List Nat), y :- Nat, k :- Nat]
  (=> (= (led-all-zero l ms) true) (= (led-nat-mem y ms) true) (= (led-nat-mem k (:units l)) true) (= ((:bal l) y k) 0))
  (induction ms)
  (case nil (intros h m u) (simp [led-nat-mem] at m))
  (case (cons a t ih)
    (intros h m u)
    (simp only [led-all-zero Bool.and_eq_true] at h)
    (obtain [h1 h2] := h)
    (cases e (Nat.beq a y))
    (case true (rw [(Eq.symm (Nat.eq_of_beq_eq_true e))]) (exact (led-zero-at-mem l a _ k h1 u)))
    (case false (simp only [led-nat-mem e Bool.false_or] at m) (exact (ih h2 m u)))))

(a/theorem led-sum-tfilter-zero [f :- (=> Nat Nat), T :- (=> Nat Bool), as :- (List LedAcct)]
  (=> (forall [y :- Nat] (=> (= (T y) true) (= (f y) 0))) (= (led-sum f (led-tfilter T as)) 0))
  (intro hz)
  (induction as)
  (case nil (simp [led-tfilter led-sum]))
  (case (cons h t ih)
    (cases ht (T (:id h)))
    (case true (simp [led-tfilter ht led-sum (hz (:id h) ht) ih]))
    (case false (simp only [led-tfilter ht]) (exact ih))))

;; B3 with T empty at commodity k: everything that entered T from outside left it
(a/theorem led-flow-empty [l :- Led, T :- (=> Nat Bool), k :- Nat]
  (=> (LReach l) (= (T led-source) false) (forall [y :- Nat] (=> (= (T y) true) (= ((:bal l) y k) 0)))
      (= (led-tin (:rcpts l) T k) (led-tout (:rcpts l) T k)))
  (intros hr hs hz)
  (have fl := (led-subtree-flow l T k hr hs))
  (simp only [led-tflow led-tbal] at fl)
  (have z := (led-sum-tfilter-zero (fn [y :- Nat] ((:bal l) y k)) T (:accts l) hz))
  (rw [z] at fl)
  (omega))

;; Theorem (target c): at the seal, per installed unit, everything that entered the subtree (the
;; seal's members) from outside it has left it, returned or consumed
(a/theorem tgt-seal-flow [t :- Tgt, w :- Nat, now :- Nat, k :- Nat]
  (=> (TgtReach t) (= (:res (tgt-step t (TgtCmd.seal w now))) led-committed)
      (= (led-nat-mem led-source (tgt-members t w)) false)
      (= (led-nat-mem k (:units (led-exec (:led (:sys t)) (tgt-seal-cmds t w now)))) true)
      (= (led-tin (:rcpts (led-exec (:led (:sys t)) (tgt-seal-cmds t w now))) (fn [y :- Nat] (led-nat-mem y (tgt-members t w))) k)
         (led-tout (:rcpts (led-exec (:led (:sys t)) (tgt-seal-cmds t w now))) (fn [y :- Nat] (led-nat-mem y (tgt-members t w))) k)))
  (intros hr hc hs hk)
  (simp only [tgt-step tgt-seal] at hc)
  (cases c0 (led-sealed-w (:seals t) w))
  (case true (simp [c0 led-duplicate led-committed] at hc))
  (case false
    (cases c1 (tgt-seal-ready t w))
    (case false (simp [c0 c1 led-refused-phase led-committed] at hc))
    (case true
      (cases c2 (tgt-seal-commits t w now))
      (case false (simp [c0 c1 c2 led-refused-sealed led-committed] at hc))
      (case true
        (have hc2 := c2)
        (simp only [tgt-seal-commits Bool.and_eq_true] at hc2)
        (obtain [[g1 g2] g3] := hc2)
        (have lr := (led-run-reach (tgt-seal-cmds t w now) (:led (:sys t)) (tgt-led t hr)))
        (exact (led-flow-empty (led-exec (:led (:sys t)) (tgt-seal-cmds t w now)) (fn [y :- Nat] (led-nat-mem y (tgt-members t w))) k lr hs
                               (fn [y :- Nat] (fn [ty :- (= (led-nat-mem y (tgt-members t w)) true)]
                                 (led-all-zero-mem _ _ y k g3 ty hk)))))))))

;; ---------------------------------------------------------------------------
;; (g) Recovery: boot seals a wallet with no live lease once its children are sealed

;; what recovering a wallet keeps
(a/theorem tgt-recovered-proj [t :- Tgt, w :- Nat]
  (And (= (:leases (tgt-recovered t w)) (:leases t))
  (And (= (:seals (tgt-recovered t w)) (:seals t)) (= (:edges (tgt-recovered t w)) (:edges t))))
  (simp [tgt-recovered]))

;; Theorem (target g): recovery selects a wallet with no seal, no lease and no custody; once its
;; children are sealed and its destination is open, one seal attempt whose transaction commits
;; (the progress premise: the store commits the seal) seals it. Per wallet: that recovery seals
;; every wallet, leaves first, is not proved
(a/theorem tgt-recover-seals [t :- Tgt, w :- Nat, now :- Nat]
  (=> (= (tgt-recover-ok t w) true)
      (= (led-all-sealed (:seals t) (led-kids (:edges t) w)) true)
      (= (led-sealed-member (:seals t) (tgt-dest (tgt-recovered t w) w)) false)
      (= (tgt-seal-commits (tgt-recovered t w) w now) true)
      (= (led-sealed-w (:seals (:tgt (tgt-step (:tgt (tgt-step t (TgtCmd.recover w))) (TgtCmd.seal w now)))) w) true))
  (intros ho hk hd hc)
  (have ho2 := ho)
  (simp only [tgt-recover-ok Bool.and_eq_true] at ho2)
  (obtain [[a1 a2] a3] := ho2)
  (have hs := (led-not-true _ a1))
  (have hl := (led-not-true _ a2))
  (have pr := (tgt-recovered-proj t w))
  (obtain [p1 [p2 p3]] := pr)
  (have ph (= (tgt-phase (tgt-recovered t w) w) led-ph-sealing))
  (simp [tgt-phase tgt-recovered led-set-phase led-phase-find hs])
  (have rd (= (tgt-seal-ready (tgt-recovered t w) w) true))
  (simp only [tgt-seal-ready])
  (rw [ph])
  (simp only [hl hk hd Nat.beq_refl Bool.not_false Bool.and_self])
  (simp only [tgt-step tgt-recover ho tgt-seal])
  (try (rw [p2]))
  (simp only [hs rd hc tgt-sealed-state])
  (rw [(And.right (tgt-release-sys _ _ _ _))])
  (simp [led-sealed-w]))

