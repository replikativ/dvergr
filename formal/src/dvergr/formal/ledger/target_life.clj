(ns dvergr.formal.ledger.target-life
  "TARGET: the ledger's lifecycle, custody and capped debits (target.clj; ledger-lifecycle-owner.md,
  the review's findings 4, 7a, 7b).

    tgt-fence-reach          every reachable state is fenced: while the ledger recovers or is
                             stopped, no wallet is in custody (a crash or a stop clears custody, a
                             boot starts with none, and no custody request is enabled while
                             recovering, OPEN-2)
    tgt-recovery-no-custody  so recovery (a seal while recovering) never seals a wallet in custody
    tgt-no-custody-refused   7a: on an open ledger, a lease on a wallet that is no root, unsealed
                             and without custody is refused (`led-refused-custody`), not granted
                             empty
    tgt-charge-replay        7b: once a capped debit has an outcome (a receipt, or a zero outcome
                             under its id), its replay moves no value
    tgt-charge-records       ... and a charge's commit that committed leaves its outcome"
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
;; The fence

(a/defn led-null [xs :- (List Nat)] Bool (match xs nil true (cons h t) false))
(a/defn tgt-fenced [t :- Tgt] Bool
  (Bool.or (Bool.not (Bool.or (Nat.beq (tgt-lst t) led-ls-recovering) (Nat.beq (tgt-lst t) led-ls-stopped)))
           (led-null (:custody (:life t)))))

(a/theorem tgt-fenced-life [x :- Tgt, y :- Tgt] (=> (= (:life x) (:life y)) (= (tgt-fenced x) (tgt-fenced y)))
  (intro h)
  (simp only [tgt-fenced tgt-lst])
  (rw [h]))

(a/theorem tgt-settle-phase-life [t :- Tgt, w :- Nat] (= (:life (tgt-settle-phase t w)) (:life t))
  (simp only [tgt-settle-phase])
  (cases c (Bool.and (Nat.beq (tgt-phase t w) led-ph-closing) (Bool.not (led-has-lease (:leases t) w))))
  (all_goals (simp [c])))

(a/theorem tgt-release-life [t :- Tgt, w :- Nat, k :- Nat, s :- Nat] (= (:life (tgt-release t w k s)) (:life t))
  (simp only [tgt-release])
  (rw [tgt-settle-phase-life])
  (try (simp [tgt-with-leases])))

(a/theorem tgt-base-leases-life [t :- Tgt, c :- SysCmd] (= (:life (tgt-base-leases t c)) (:life t))
  (cases c)
  (case (reserve d) (simp [tgt-base-leases tgt-with-leases]))
  (case (settle d) (simp only [tgt-base-leases]) (exact (tgt-release-life _ _ _ _)))
  (all_goals (simp [tgt-base-leases])))

(a/theorem tgt-lease-commit-life [t :- Tgt, c :- SysCmd, o :- SysOut] (= (:life (tgt-lease-commit t c o)) (:life t))
  (simp only [tgt-lease-commit])
  (cases e (Nat.beq (:res o) led-committed))
  (case true (simp only [e]) (rw [(tgt-base-leases-life (tgt-with-sys t (:sys o)) c)]) (try (simp [tgt-with-sys])))
  (case false (simp [e tgt-with-sys])))

(a/theorem tgt-fenced-release [x :- Tgt, w :- Nat, k :- Nat, s :- Nat] (= (tgt-fenced (tgt-release x w k s)) (tgt-fenced x))
  (exact (tgt-fenced-life _ _ (tgt-release-life x w k s))))
(a/theorem tgt-fenced-settle [x :- Tgt, w :- Nat] (= (tgt-fenced (tgt-settle-phase x w)) (tgt-fenced x))
  (exact (tgt-fenced-life _ _ (tgt-settle-phase-life x w))))

(a/theorem tgt-fence-step [t :- Tgt, c :- TgtCmd]
  (=> (= (tgt-enabled t c) true) (= (tgt-fenced t) true) (= (tgt-fenced (:tgt (tgt-step t c))) true))
  (intros en h)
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
          (show (= (tgt-fenced (tgt-base-commit t b (sys-step (:sys t) b))) true))
          (have l1 := (tgt-lease-commit-life t b (sys-step (:sys t) b)))
          (simp only [tgt-base-commit tgt-zero-mark])
          (cases e (tgt-zero-outcome b (sys-step (:sys t) b)))
          (case false (exact (Eq.trans (tgt-fenced-life _ t l1) h)))
          (case true
            (simp only [tgt-fenced tgt-lst tgt-with-life life-zero])
            (rw [l1])
            (simp only [tgt-fenced tgt-lst] at h)
            (exact h))))))
  (case (fund w to)
    (simp only [tgt-step tgt-fund])
    (cases c1 (tgt-fund-ok t w to))
    (case false (exact h))
    (case true
      (simp only [tgt-enabled tgt-enabled-other tgt-custody-request tgt-ledger-write tgt-lst Bool.and_true Bool.or_false Bool.and_eq_true] at en)
      (obtain [e1 e2] := en)
      (have s1 := (led-not-true _ e1))
      (have s2 := (led-not-true _ e2))
      (simp only [tgt-fenced tgt-lst life-custody s1 s2 Bool.or_false Bool.not_false Bool.true_or])))
  (case (release w k s)
    (simp only [tgt-step])
    (cases c1 (tgt-release-ok k))
    (case false (exact h))
    (case true
      (show (= (tgt-fenced (tgt-release t w k s)) true))
      (rw [tgt-fenced-release])
      (exact h)))
  (case (close w)
    (simp only [tgt-step tgt-close])
    (cases c1 (Nat.beq (tgt-phase t w) led-ph-open))
    (case false (exact h))
    (case true
      (show (= (tgt-fenced (tgt-settle-phase (Tgt.mk (:sys t) (:leases t) (led-set-phase (:phases t) w led-ph-closing)
                                                     (:seals t) (:edges t) (:life t)) w)) true))
      (rw [tgt-fenced-settle])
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
          (show (= (tgt-fenced (tgt-sealed-state t w now)) true))
          (simp only [tgt-sealed-state])
          (rw [tgt-fenced-release])
          (exact h)))))
  (case crash (rfl))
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
    (case true (cases c2 (led-live (:leases t))) (case true (exact h)) (case false (rfl)))
    (case false
      (cases c3 (Nat.beq to led-ls-recovering))
      (case true (simp [tgt-fenced tgt-lst tgt-with-life life-to c3 led-null]))
      (case false (simp [tgt-fenced tgt-lst tgt-with-life life-to c3 c1])))))

;; Theorem: every reachable target state is fenced
(a/theorem tgt-fence-reach [t :- Tgt] (=> (TgtReach t) (= (tgt-fenced t) true))
  (intro hr)
  (induction hr)
  (case (init t1 e) (rw [e]) (try (rfl)))
  (case (step t1 c en r ih) (exact (tgt-fence-step t1 c en ih)))
  (case (env t1 e r ih) (exact ih)))

(a/theorem led-null-mem [xs :- (List Nat), w :- Nat] (=> (= (led-null xs) true) (= (led-nat-mem w xs) false))
  (cases xs)
  (case nil (intro h) (rfl))
  (case (cons a r) (intro h) (simp [led-null] at h)))

;; Theorem: while the ledger recovers, no wallet is in custody; in particular recovery never seals
;; a wallet that has custody (finding 4: no custody between recovery's selection and its commit)
(a/theorem tgt-recovery-no-custody [t :- Tgt, w :- Nat]
  (=> (TgtReach t) (= (tgt-lst t) led-ls-recovering) (= (led-nat-mem w (:custody (:life t))) false))
  (intros hr hl)
  (have f := (tgt-fence-reach t hr))
  (simp only [tgt-fenced hl Nat.beq_refl Bool.true_or Bool.not_true Bool.false_or] at f)
  (exact (led-null-mem _ w f)))

(a/theorem tgt-recovery-seals-no-custody [t :- Tgt, w :- Nat, now :- Nat]
  (=> (TgtReach t) (= (tgt-lst t) led-ls-recovering) (= (:res (tgt-step t (TgtCmd.seal w now))) led-committed)
      (= (led-nat-mem w (:custody (:life t))) false))
  (intros hr hl hc)
  (exact (tgt-recovery-no-custody t w hr hl)))

;; ---------------------------------------------------------------------------
;; 7a: no lease without custody

;; Theorem (7a): on an open ledger, a scope, debit or admission lease on a wallet that is no root,
;; unsealed and without custody is refused with its own outcome
(a/theorem tgt-no-custody-refused [t :- Tgt, w :- Nat, k :- Nat, s :- Nat]
  (=> (= (tgt-lst t) led-ls-open) (= (tgt-acquire-kind k) true) (= (tgt-root t w) false)
      (= (led-sealed-w (:seals t) w) false) (= (led-nat-mem w (:custody (:life t))) false)
      (= (:res (tgt-step t (TgtCmd.acquire w k s))) led-refused-custody))
  (intros h1 h2 h3 h4 h5)
  (have c0 (= (tgt-in-custody t w) false))
  (simp [tgt-in-custody h5])
  (have ok (= (tgt-acquire-ok t w k) false))
  (simp [tgt-acquire-ok c0])
  (have ne (= (Nat.beq led-ls-open led-ls-stopping) false))
  (rfl)
  (have ll (= (tgt-lease-lst t k) true))
  (simp [tgt-lease-lst tgt-debits h1])
  (simp [tgt-step tgt-acquire ok tgt-acquire-res tgt-custody-res h1 h2 h3 h4 c0 ne ll]))

;; ---------------------------------------------------------------------------
;; 7b: a capped debit's outcome is stable

(a/theorem led-charge-done [l :- Led, w :- Nat, hold :- Nat, u :- Nat, id :- Nat, did :- Nat, cost :- Nat, has :- Nat,
                            gaveup :- Bool, now :- Nat]
  (=> (= (led-has-rcpt l id) true) (= (:cmds (led-charge l w hold u id did cost has gaveup now)) (List.nil LedCmd)))
  (intro h)
  (have dn (= (led-draw-n l id did cost has) 0))
  (simp only [led-draw-n])
  (cases f (led-find-rcpt (:rcpts l) did))
  (case none (simp [h]))
  (case (some r) (rfl))
  (simp [led-charge led-draw-ok led-draw-cmds led-debit-cmds led-debit-n led-one led-cmds-cat led-exec dn h]))

;; Theorem (7b): once a capped debit has its outcome (a receipt under its id, or a zero outcome),
;; replaying it moves no value
(a/theorem tgt-charge-replay [t :- Tgt, w :- Nat, hold :- Nat, u :- Nat, id :- Nat, did :- Nat, cost :- Nat, has :- Nat,
                              gaveup :- Bool, now :- Nat]
  (=> (= (Bool.or (led-has-rcpt (:led (:sys t)) id) (led-nat-mem id (:zeros (:life t)))) true)
      (= (:led (:sys (:tgt (tgt-step t (TgtCmd.base (SysCmd.charge w hold u id did cost has gaveup now))))))
         (:led (:sys t))))
  (intro h)
  (simp only [tgt-step tgt-base])
  (cases c0 (tgt-charge-replayed t (SysCmd.charge w hold u id did cost has gaveup now)))
  (case true (rfl))
  (case false
    (simp only [tgt-charge-replayed tgt-is-charge tgt-charge-id Bool.true_and] at c0)
    (rw [c0] at h)
    (simp only [Bool.or_false] at h)
    (cases c1 (tgt-base-ok t (SysCmd.charge w hold u id did cost has gaveup now)))
    (case false (rfl))
    (case true
      (cases c2 (led-cmds-clear (:seals t) (:cmds (sys-eff (:sys t) (SysCmd.charge w hold u id did cost has gaveup now)))))
      (case false (rfl))
      (case true
        (show (= (:led (:sys (tgt-base-commit t (SysCmd.charge w hold u id did cost has gaveup now)
                                               (sys-step (:sys t) (SysCmd.charge w hold u id did cost has gaveup now)))))
                 (:led (:sys t))))
        (rw [(And.left (tgt-base-commit-sys _ _ _))])
        (simp only [sys-step sys-apply sys-eff sys-ledger])
        (rw [(led-charge-done (:led (:sys t)) w hold u id did cost has gaveup now h)])
        (try (simp only [led-exec]))))))

;; Theorem (7b): a charge's commit that committed leaves its outcome: a receipt, or (nothing was
;; debited) a zero outcome under its id
(a/theorem tgt-charge-records [t :- Tgt, c :- SysCmd, o :- SysOut]
  (=> (= (:res o) led-committed) (= (tgt-is-charge c) true)
      (= (Bool.or (led-has-rcpt (:led (:sys (tgt-base-commit t c o))) (tgt-charge-id c))
                  (led-nat-mem (tgt-charge-id c) (:zeros (:life (tgt-base-commit t c o)))))
         true))
  (intros hc hi)
  (simp only [tgt-base-commit tgt-zero-mark])
  (cases e (tgt-zero-outcome c o))
  (case true (simp [tgt-with-life life-zero led-nat-mem]))
  (case false
    (simp only [tgt-zero-outcome hi hc Nat.beq_refl Bool.true_and] at e)
    (show (= (Bool.or (led-has-rcpt (:led (:sys (tgt-lease-commit t c o))) (tgt-charge-id c))
                      (led-nat-mem (tgt-charge-id c) (:zeros (:life (tgt-lease-commit t c o)))))
             true))
    (rw [(And.left (tgt-lease-commit-sys t c o))])
    (cases hr (led-has-rcpt (:led (:sys o)) (tgt-charge-id c)))
    (case true (simp))
    (case false (rw [hr] at e) (simp at e))))
