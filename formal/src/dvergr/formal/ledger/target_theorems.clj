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

;; ---------------------------------------------------------------------------
;; (e, f, g) Traces (blocked.clj's accounts: 2 the Room's root, 3 the wallet w, 4 its reservation,
;; 6 a nested wallet; commodity 0)

(defmacro ^:private deftl
  "An ansatz constant: the list of target commands `xs`."
  [name & xs]
  `(a/defn ~name [] (~'List ~'TgtCmd)
     ~(reduce (fn [acc x] (list 'List.cons 'TgtCmd x acc)) '(List.nil TgtCmd) (reverse xs))))

(a/defn tgt-app [xs :- (List TgtCmd), ys :- (List TgtCmd)] (List TgtCmd)
  (match xs nil ys (cons h r) (List.cons TgtCmd h (tgt-app r ys))))

;; a funded wallet 3 (60 of the Room's 100), refund-to the Room
(deftl tgt-p0
  (TgtCmd.ledger led-ls-recovering 2)
  (TgtCmd.ledger led-ls-open 0)
  (TgtCmd.base (SysCmd.led (LedCmd.unit 0 0)))
  (TgtCmd.base (SysCmd.led (LedCmd.open (LedWallet.mk 2 led-room 0 1))))
  (TgtCmd.base (SysCmd.led (LedCmd.xfer (led-xf 10 led-mint led-source 2 100) 1)))
  (TgtCmd.fund 3 2)
  (TgtCmd.base (SysCmd.led (LedCmd.open (LedWallet.mk 3 led-world 0 2))))
  (TgtCmd.base (SysCmd.led (LedCmd.xfer (led-xf 11 led-grant 2 3 60) 1)))
  (TgtCmd.release 3 led-lk-funding 0))
;; a model call reserves 50 from wallet 3 into reservation 4
(deftl tgt-d
  (TgtCmd.base (SysCmd.call 1 1))
  (TgtCmd.base (SysCmd.reserve led-disp1))
  (TgtCmd.base (SysCmd.led (LedCmd.open (LedWallet.mk 4 led-reservation 0 3))))
  (TgtCmd.base (SysCmd.submit 1 led-slot-reserve 2 led-ack-yes)))

(a/defn tgt-seal3 [] TgtCmd (TgtCmd.seal 3 7))

;; w, its reservation and the nested wallet hold nothing, and w is sealed
(a/defn tgt-clean [t :- Tgt] Bool
  (Bool.and (led-sealed-w (:seals t) 3)
            (Bool.and (Nat.beq ((:bal (:led (:sys t))) 3 0) 0)
                      (Bool.and (Nat.beq ((:bal (:led (:sys t))) 4 0) 0) (Nat.beq ((:bal (:led (:sys t))) 6 0) 0)))))

;; hold-strand: settlement consumes the cost (30) and releases the rest (20); the Run's finish
;; closes w; the seal returns it; nothing is held anywhere
(a/defn tgt-ps-settle [] (List LedPend)
  (List.cons LedPend (led-pend led-slot-forfeit (led-xf 14 led-consume 4 led-sink 30))
    (List.cons LedPend (led-pend led-slot-release (led-xf 13 led-return 4 3 20)) (List.nil LedPend))))
(deftl tgt-hold-tail
  (TgtCmd.base (SysCmd.plan 1 5 tgt-ps-settle))
  (TgtCmd.base (SysCmd.submit 1 led-slot-forfeit 3 led-ack-yes))
  (TgtCmd.base (SysCmd.submit 1 led-slot-release 3 led-ack-yes))
  (TgtCmd.base (SysCmd.settle 1))
  (TgtCmd.base (SysCmd.exit 1 1))
  (TgtCmd.release 3 led-lk-owner 0)
  (TgtCmd.close 3)
  tgt-seal3)
(a/defn tgt-tr-hold [] (List TgtCmd) (tgt-app tgt-p0 (tgt-app tgt-d tgt-hold-tail)))

;; late-release: the release is pending when the fork's world completes and its close is
;; requested; the dispatch lease keeps w closing (the seal waits); the settlement releases it
(deftl tgt-late-mid
  (TgtCmd.base (SysCmd.plan 1 5 led-ps-release))
  (TgtCmd.release 3 led-lk-owner 0)
  (TgtCmd.close 3))
(deftl tgt-late-tail
  (TgtCmd.base (SysCmd.submit 1 led-slot-release 5 led-ack-yes))
  (TgtCmd.base (SysCmd.settle 1))
  (TgtCmd.base (SysCmd.exit 1 1))
  tgt-seal3)
(a/defn tgt-pre-late [] (List TgtCmd) (tgt-app tgt-p0 (tgt-app tgt-d tgt-late-mid)))
(a/defn tgt-tr-late [] (List TgtCmd) (tgt-app tgt-pre-late tgt-late-tail))

;; a settlement refused for good keeps its lease: w is blocked until a reboot, whose recovery
;; forfeits the reservation's remainder and seals w
(deftl tgt-refused-tail (TgtCmd.base (SysCmd.submit 1 led-slot-release 5 led-ack-none)))
(deftl tgt-reboot-tail TgtCmd.crash (TgtCmd.ledger led-ls-recovering 2) (TgtCmd.recover 3) tgt-seal3)
(a/defn tgt-pre-blocked [] (List TgtCmd) (tgt-app tgt-pre-late tgt-refused-tail))
(a/defn tgt-tr-reboot [] (List TgtCmd) (tgt-app tgt-pre-blocked tgt-reboot-tail))

;; nested: a child 6 funded from w holds a refund lease on w; w's seal waits until 6 is sealed;
;; afterwards a refund edge or a grant into w is refused
(deftl tgt-nested-mid
  (TgtCmd.fund 6 3)
  (TgtCmd.base (SysCmd.led (LedCmd.open (LedWallet.mk 6 led-world 0 3))))
  (TgtCmd.base (SysCmd.led (LedCmd.xfer (led-xf 16 led-grant 3 6 20) 2)))
  (TgtCmd.release 6 led-lk-funding 0)
  (TgtCmd.release 3 led-lk-owner 0)
  (TgtCmd.close 3))
(deftl tgt-nested-tail
  (TgtCmd.release 6 led-lk-owner 0)
  (TgtCmd.close 6)
  (TgtCmd.seal 6 7)
  tgt-seal3)
(a/defn tgt-pre-nested [] (List TgtCmd) (tgt-app tgt-p0 tgt-nested-mid))
(a/defn tgt-tr-nested [] (List TgtCmd) (tgt-app tgt-pre-nested tgt-nested-tail))
(a/defn tgt-late-grant [] TgtCmd (TgtCmd.base (SysCmd.led (LedCmd.xfer (led-xf 17 led-grant 2 3 5) 8))))

(a/theorem tgt-init-reach [] (TgtReach tgt-init) (exact (TgtReach.init tgt-init rfl)))

(a/defn tgt-run-ok [t :- Tgt, cs :- (List TgtCmd)] Bool
  (match cs nil true (cons c r) (Bool.and (tgt-enabled t c) (tgt-run-ok (:tgt (tgt-step t c)) r))))

(a/theorem tgt-run-reach [cs :- (List TgtCmd)]
  (forall [t :- Tgt] (=> (= (tgt-run-ok t cs) true) (TgtReach t) (TgtReach (tgt-run t cs))))
  (induction cs)
  (case nil (intros t ok h) (exact h))
  (case (cons c r ih)
    (intros t ok h)
    (simp only [tgt-run-ok Bool.and_eq_true] at ok)
    (obtain [o1 o2] := ok)
    (exact (ih _ o2 (TgtReach.step t c o1 h)))))

;; a historical wallet 5 (no refund edge, no custody) funded from the root 2; after a crash, the
;; boot that admits Room root 2 recovers it, and its seal returns what it has to that root
(deftl tgt-hist-pre
  (TgtCmd.ledger led-ls-recovering 2)
  (TgtCmd.ledger led-ls-open 0)
  (TgtCmd.base (SysCmd.led (LedCmd.unit 0 0)))
  (TgtCmd.base (SysCmd.led (LedCmd.open (LedWallet.mk 2 led-room 0 1))))
  (TgtCmd.base (SysCmd.led (LedCmd.xfer (led-xf 10 led-mint led-source 2 100) 1)))
  (TgtCmd.base (SysCmd.led (LedCmd.open (LedWallet.mk 5 led-world 0 5))))
  (TgtCmd.base (SysCmd.led (LedCmd.xfer (led-xf 19 led-grant 2 5 30) 1))))
(deftl tgt-hist-tail TgtCmd.crash (TgtCmd.ledger led-ls-recovering 2) (TgtCmd.recover 5) (TgtCmd.seal 5 7))
(a/defn tgt-tr-hist [] (List TgtCmd) (tgt-app tgt-hist-pre tgt-hist-tail))
;; 7a: a lease or a reservation on wallet 5 (no root, no custody) is refused
(a/defn tgt-disp5 [] LedDisp (LedDisp.mk 2 1 1 5 8 (List.nil LedPend) false false))

;; Theorem (target e, f, g): replayed under the target (each step enabled: the reboot goes
;; through a recovering ledger), hold-strand, late-release, the nested case and a settlement
;; refused for good (through a reboot) end with w sealed and nothing in w,
;; its reservation or the nested wallet. Late-release's seal waits on the dispatch lease (refused
;; while closing, w blocked); the nested parent's seal waits on its child; after the seal a
;; refund edge or a grant into w is refused. A historical wallet (no refund edge) recovered
;; by a boot that admits root 2 is sealed and returns to 2 (S4). 7a: a lease or a reservation on
;; a wallet that is no root and has no custody is refused.
(a/theorem tgt-traces []
  (And (TgtReach (tgt-run tgt-init tgt-tr-hold))
  (And (= (tgt-clean (tgt-run tgt-init tgt-tr-hold)) true)
  (And (= (:res (tgt-step (tgt-run tgt-init tgt-pre-late) tgt-seal3)) led-refused-phase)
  (And (= (tgt-blocked (tgt-run tgt-init tgt-pre-late) 3) true)
  (And (= (tgt-clean (tgt-run tgt-init tgt-tr-late)) true)
  (And (= (tgt-blocked (tgt-run tgt-init tgt-pre-blocked) 3) true)
  (And (= (tgt-clean (tgt-run tgt-init tgt-tr-reboot)) true)
  (And (= (:res (tgt-step (tgt-run tgt-init tgt-pre-nested) tgt-seal3)) led-refused-phase)
  (And (= (tgt-clean (tgt-run tgt-init tgt-tr-nested)) true)
  (And (= (led-sealed-w (:seals (tgt-run tgt-init tgt-tr-nested)) 6) true)
  (And (= (:res (tgt-step (tgt-run tgt-init tgt-tr-nested) (TgtCmd.fund 7 3))) led-refused-sealed)
  (And (= (:res (tgt-step (tgt-run tgt-init tgt-tr-nested) tgt-late-grant)) led-refused-phase)
  (And (= (tgt-run-ok tgt-init tgt-tr-reboot) true)
  (And (= (tgt-run-ok tgt-init tgt-tr-hist) true)
  (And (= (led-sealed-w (:seals (tgt-run tgt-init tgt-tr-hist)) 5) true)
  (And (= ((:bal (:led (:sys (tgt-run tgt-init tgt-tr-hist)))) 5 0) 0)
  (And (= ((:bal (:led (:sys (tgt-run tgt-init tgt-tr-hist)))) 2 0) 100)
  (And (= (:res (tgt-step (tgt-run tgt-init tgt-hist-pre) (TgtCmd.acquire 5 led-lk-debit 9))) led-refused-custody)
       (= (:res (tgt-step (tgt-run tgt-init tgt-hist-pre) (TgtCmd.base (SysCmd.reserve tgt-disp5)))) led-refused-custody)))))))))))))))))))
  (exact (And.intro (tgt-run-reach tgt-tr-hold tgt-init rfl tgt-init-reach)
           (And.intro rfl (And.intro rfl (And.intro rfl (And.intro rfl (And.intro rfl (And.intro rfl
             (And.intro rfl (And.intro rfl (And.intro rfl (And.intro rfl (And.intro rfl
             (And.intro rfl (And.intro rfl (And.intro rfl (And.intro rfl (And.intro rfl (And.intro rfl rfl))))))))))))))))))))

;; ---------------------------------------------------------------------------
;; Review G1: a settle the caller layer refuses, on the late-release trace (the release is frozen,
;; not submitted)

(deftl tgt-g1-tail (TgtCmd.base (SysCmd.settle 1)))
(a/defn tgt-pre-g1 [] (List TgtCmd) (tgt-app tgt-pre-late tgt-g1-tail))
(a/defn tgt-g1-after [] Tgt (:tgt (tgt-step (tgt-run tgt-init tgt-pre-g1) tgt-seal3)))

;; Review G1, after the fix (the confirmation before it is commit 8376de2e, `tgt-g1-hole`: the
;; seal committed and consumed the reservation's 50). The refused settle keeps the dispatch lease:
;; the seal is refused, w stays closing (blocked), the reservation keeps its 50, the sink has
;; nothing, and the frozen release can still commit
(a/theorem tgt-g1-refused-settle []
  (And (= (:res (tgt-step (tgt-run tgt-init tgt-pre-late) (TgtCmd.base (SysCmd.settle 1)))) led-refused-caller)
  (And (= (:res (tgt-step (tgt-run tgt-init tgt-pre-g1) tgt-seal3)) led-refused-phase)
  (And (= (tgt-blocked (tgt-run tgt-init tgt-pre-g1) 3) true)
  (And (= ((:bal (:led (:sys tgt-g1-after))) 4 0) 50)
  (And (= ((:bal (:led (:sys tgt-g1-after))) led-sink 0) 0)
       (= (:res (tgt-step tgt-g1-after (TgtCmd.base (SysCmd.submit 1 led-slot-release 6 led-ack-yes)))) led-committed))))))
  (exact (And.intro rfl (And.intro rfl (And.intro rfl (And.intro rfl (And.intro rfl rfl)))))))
