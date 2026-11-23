(ns dvergr.formal.ledger.target
  "TARGET, not baseline: the approved fix for the two 0b findings (hold-strand, late-release),
  modelled beside the baseline (sys.clj, unchanged; its findings stand). Design:
  .internal/research/ledger-hold-return-fix.md (§2A + §2D, 1A), its review
  (ledger-hold-return-fix-review-sol.md) and the user's four decisions (v2 pending): a single
  writer per home, the ledger as the seal authority, one priced-usage function, and boot forfeiting
  each reservation's remainder under a stable id.

  A `Tgt` is the baseline `Sys` plus the fence (wallets whose close was requested; process-local),
  the sealed wallets (in the ledger: recorded by the close's own transaction) and the stuck ones.
  Every ledger write of the target passes the seal guard: a transfer into a sealed wallet is
  refused (with the whole command). Commands:

    base c       a baseline command; refused if it reserves or admits against a wallet that is
                 closing or sealed (the fence), or if one of its transfers credits a sealed wallet
    fence w      close-wallet! requests the close (never blocks)
    close w ...  ONE guarded ledger step, atomic with the seal: once no unsettled record pays w,
                 every wallet dispatch accounting opened for w (its hold, its reservations) gives
                 its positive remainder to the sink, w returns its positive part, and w and those
                 wallets are sealed; any leg refused refuses the whole step. A close of a sealed
                 wallet writes nothing (the retry is answered by the seal)
    deadline w   the close cannot drain (a settlement the store keeps refusing): stuck, records kept
    crash        the process dies: calls, records, sealed owners and the fence go; the ledger
                 (with its seals), `par` and `done` stay. Boot is fence + close again: with no
                 records the close is enabled and forfeits each reservation's actual remainder.

  Not modelled: the frozen persisted close plan for adapters that cannot compose one transaction.
  Premises (README): one writer per home, taken at boot before recovery or admission; P10's world
  join before the close (a charge after it is not posted: spend under-counts, a finding)."
  (:require [ansatz.core :as a]
            [dvergr.formal.ledger.state :refer :all]
            [dvergr.formal.ledger.step :refer :all]
            [dvergr.formal.ledger.inv :refer :all]
            [dvergr.formal.ledger.theorems :refer :all]
            [dvergr.formal.ledger.subtree :refer :all]
            [dvergr.formal.ledger.sys :refer :all]
            [dvergr.formal.ledger.sys-theorems :refer :all]
            [dvergr.formal.ledger.final :refer :all]
            [dvergr.formal.ledger.blocked :refer :all]))

(a/structure Tgt [] (sys Sys) (closing (List Nat)) (sealed (List Nat)) (stuck (List Nat)))
(a/structure TgtOut [] (tgt Tgt) (res Nat))

(a/defn led-refused-sealed [] Nat 13)   ; the seal guard refused a transfer into a sealed wallet

(a/inductive TgtCmd []
  (base [c SysCmd])
  (fence [w Nat])
  (close [w Nat] [to Nat] [rid Nat] [legs (List LedPar)] [now Nat])
  (deadline [w Nat])
  (crash))

(a/defn tgt-shut [t :- Tgt, w :- Nat] Bool
  (Bool.or (led-nat-mem w (:closing t)) (led-nat-mem w (:sealed t))))

;; an unsettled record pays w
(a/defn led-live-pays [ds :- (List LedDisp), w :- Nat] Bool
  (match ds nil false (cons d t) (Bool.or (Bool.and (Nat.beq (:payer d) w) (Bool.not (:settled d))) (led-live-pays t w))))
(a/defn tgt-drained [s :- Sys, w :- Nat] Bool (Bool.not (led-live-pays (:disps s) w)))

(a/defn led-payer-of [ds :- (List LedDisp), d :- Nat] Nat
  (match (led-find-disp ds d) none 0 (some r) (:payer r)))

;; the seal guard: no transfer of cs credits a sealed wallet
(a/defn led-cmd-guard [S :- (List Nat), c :- LedCmd] Bool
  (match (led-cmd-xfer c) none true (some x) (Bool.not (led-nat-mem (:dst x) S))))
(a/defn led-guard-ok [S :- (List Nat), cs :- (List LedCmd)] Bool
  (match cs nil true (cons c t) (Bool.and (led-cmd-guard S c) (led-guard-ok S t))))

;; the fence: no new reservation or admission against a wallet closing or sealed
(a/defn tgt-fence-ok [t :- Tgt, c :- SysCmd] Bool
  (match c
    (led lc) true
    (call o k) true
    (reserve d) (Bool.not (tgt-shut t (:payer d)))
    (admit d x) (Bool.not (tgt-shut t (led-payer-of (:disps (:sys t)) d)))
    (plan d hold ps) true
    (submit d slot now ack) true
    (settle d) true
    (exit o k) true
    (seal o) true
    (charge w hold u id did cost has gaveup now) true
    (return-all w to rid eff now) true))

(a/defn tgt-with [t :- Tgt, s :- Sys] Tgt (Tgt.mk s (:closing t) (:sealed t) (:stuck t)))

(a/defn tgt-base [t :- Tgt, c :- SysCmd] TgtOut
  (if (Bool.and (tgt-fence-ok t c) (led-guard-ok (:sealed t) (:cmds (sys-eff (:sys t) c))))
    (TgtOut.mk (tgt-with t (:sys (sys-step (:sys t) c))) (:res (sys-step (:sys t) c)))
    (TgtOut.mk t (if (tgt-fence-ok t c) led-refused-sealed led-refused-caller))))

;; the wallets dispatch accounting opened for w (its reservations and hold)
(a/defn led-children [ps :- (List LedPar), w :- Nat] (List Nat)
  (match ps nil (List.nil Nat)
         (cons p t) (if (Nat.beq (:parent p) w) (List.cons Nat (:child p) (led-children t w)) (led-children t w))))
(a/defn led-leg-for [legs :- (List LedPar), c :- Nat] Bool
  (match legs nil false (cons p t) (Bool.or (Nat.beq (:child p) c) (led-leg-for t c))))
(a/defn led-covers [cs :- (List Nat), legs :- (List LedPar)] Bool
  (match cs nil true (cons c t) (Bool.and (led-leg-for legs c) (led-covers t legs))))
(a/defn led-leg-wallets [legs :- (List LedPar)] (List Nat)
  (match legs nil (List.nil Nat) (cons p t) (List.cons Nat (:child p) (led-leg-wallets t))))
(a/defn led-nats-app [xs :- (List Nat), ys :- (List Nat)] (List Nat)
  (match xs nil ys (cons h t) (List.cons Nat h (led-nats-app t ys))))

;; a leg: the wallet's positive remainder to the sink (stable id, no date)
(a/defn led-leg-cmds [l :- Led, legs :- (List LedPar), now :- Nat] (List LedCmd)
  (match legs nil (List.nil LedCmd)
         (cons p t) (led-cmds-cat
                     (match (led-pos-vec l (:child p) (:units l))
                       nil (List.nil LedCmd)
                       (cons h r) (List.cons LedCmd (LedCmd.xfer (LedXfer.mk (:parent p) led-consume (:child p) led-sink
                                                                             (List.cons LedCoord h r) 0
                                                                             (Option.none Nat) (Option.none Nat)) now)
                                             (List.nil LedCmd)))
                     (led-leg-cmds l t now))))
;; the return: w's positive part (stable id, no date)
(a/defn tgt-ret-cmds [l :- Led, w :- Nat, to :- Nat, rid :- Nat, now :- Nat] (List LedCmd)
  (match (led-pos-vec l w (:units l))
    nil (List.nil LedCmd)
    (cons h t) (List.cons LedCmd (LedCmd.xfer (LedXfer.mk rid led-return w to (List.cons LedCoord h t) 0
                                                          (Option.none Nat) (Option.none Nat)) now)
                          (List.nil LedCmd))))

(a/defn tgt-close-cmds [l :- Led, w :- Nat, to :- Nat, rid :- Nat, legs :- (List LedPar), now :- Nat] (List LedCmd)
  (led-cmds-cat (led-leg-cmds l legs now) (tgt-ret-cmds (led-exec l (led-leg-cmds l legs now)) w to rid now)))

;; every command committed or replayed
(a/defn led-all-ok [l :- Led, cs :- (List LedCmd)] Bool
  (match cs nil true
         (cons c t) (Bool.and (led-ok? (:res (led-step l c))) (led-all-ok (:led (led-step l c)) t))))

(a/defn tgt-close [t :- Tgt, w :- Nat, to :- Nat, rid :- Nat, legs :- (List LedPar), now :- Nat] TgtOut
  (if (led-nat-mem w (:sealed t))
    (TgtOut.mk t led-nothing)
    (if (Bool.and (Bool.and (led-nat-mem w (:closing t)) (tgt-drained (:sys t) w))
                  (Bool.and (Bool.and (led-covers (led-children (:par (:sys t)) w) legs)
                                      (led-guard-ok (:sealed t) (tgt-close-cmds (:led (:sys t)) w to rid legs now)))
                            (led-all-ok (:led (:sys t)) (tgt-close-cmds (:led (:sys t)) w to rid legs now))))
      (TgtOut.mk (Tgt.mk (sys-set-led (:sys t) (led-exec (:led (:sys t)) (tgt-close-cmds (:led (:sys t)) w to rid legs now)))
                         (:closing t)
                         (List.cons Nat w (led-nats-app (led-leg-wallets legs) (:sealed t)))
                         (:stuck t))
                 led-committed)
      (TgtOut.mk t led-refused-caller))))

(a/defn tgt-deadline [t :- Tgt, w :- Nat] TgtOut
  (if (Bool.and (Bool.and (led-nat-mem w (:closing t)) (Bool.not (led-nat-mem w (:sealed t)))) (Bool.not (tgt-drained (:sys t) w)))
    (TgtOut.mk (Tgt.mk (:sys t) (:closing t) (:sealed t) (List.cons Nat w (:stuck t))) led-committed)
    (TgtOut.mk t led-refused-caller)))

;; the process dies: its calls, records, sealed owners and fence go; the ledger with its seals,
;; par and done stay
(a/defn tgt-crash [t :- Tgt] Tgt
  (Tgt.mk (Sys.mk (:led (:sys t)) (List.nil Nat) (List.nil LedCall) (List.nil LedDisp) (:par (:sys t)) (:done (:sys t)))
          (List.nil Nat) (:sealed t) (List.nil Nat)))

(a/defn tgt-step [t :- Tgt, c :- TgtCmd] TgtOut
  (match c
    (base b) (tgt-base t b)
    (fence w) (TgtOut.mk (Tgt.mk (:sys t) (List.cons Nat w (:closing t)) (:sealed t) (:stuck t)) led-committed)
    (close w to rid legs now) (tgt-close t w to rid legs now)
    (deadline w) (tgt-deadline t w)
    crash (TgtOut.mk (tgt-crash t) led-committed)))

(a/defn tgt-init [] Tgt (Tgt.mk sys-init (List.nil Nat) (List.nil Nat) (List.nil Nat)))

(a/defn tgt-run [t :- Tgt, cs :- (List TgtCmd)] Tgt
  (match cs nil t (cons c r) (tgt-run (:tgt (tgt-step t c)) r)))

(a/inductive TgtReach [] :in Prop :indices [t Tgt]
  (init [t Tgt] [e (= t tgt-init)] :where [t])
  (step [t Tgt] [c TgtCmd] [r (TgtReach t)] :where [(:tgt (tgt-step t c))])
  (env [t Tgt] [e LedEnv] [r (TgtReach t)] :where [(tgt-with t (sys-set-led (:sys t) (led-env-step (:led (:sys t)) e)))]))

;; ---------------------------------------------------------------------------
;; Target theorems

(a/theorem sys-step-reach-led [s :- Sys, c :- SysCmd] (=> (LReach (:led s)) (LReach (:led (:sys (sys-step s c)))))
  (intro h)
  (exact (led-run-reach (:cmds (sys-eff s c)) (:led s) h)))

(a/theorem tgt-step-led [t :- Tgt, c :- TgtCmd] (=> (LReach (:led (:sys t))) (LReach (:led (:sys (:tgt (tgt-step t c))))))
  (intro h)
  (cases c)
  (case (base b)
    (simp only [tgt-step tgt-base])
    (cases hc (Bool.and (tgt-fence-ok t b) (led-guard-ok (:sealed t) (:cmds (sys-eff (:sys t) b)))))
    (case false (exact h))
    (case true (exact (sys-step-reach-led (:sys t) b h))))
  (case (fence w) (exact h))
  (case (close w to rid legs now)
    (simp only [tgt-step tgt-close])
    (cases c0 (led-nat-mem w (:sealed t)))
    (case true (exact h))
    (case false
      (cases c1 (Bool.and (Bool.and (led-nat-mem w (:closing t)) (tgt-drained (:sys t) w))
                          (Bool.and (Bool.and (led-covers (led-children (:par (:sys t)) w) legs)
                                              (led-guard-ok (:sealed t) (tgt-close-cmds (:led (:sys t)) w to rid legs now)))
                                    (led-all-ok (:led (:sys t)) (tgt-close-cmds (:led (:sys t)) w to rid legs now)))))
      (case false (exact h))
      (case true (exact (led-run-reach (tgt-close-cmds (:led (:sys t)) w to rid legs now) (:led (:sys t)) h)))))
  (case (deadline w)
    (simp only [tgt-step tgt-deadline])
    (cases c1 (Bool.and (Bool.and (led-nat-mem w (:closing t)) (Bool.not (led-nat-mem w (:sealed t)))) (Bool.not (tgt-drained (:sys t) w))))
    (all_goals (exact h)))
  (case crash (exact h)))

;; Theorem (target): every ledger of a reachable target state is a reachable 0a ledger
(a/theorem tgt-led [t :- Tgt] (=> (TgtReach t) (LReach (:led (:sys t))))
  (intro hr)
  (induction hr)
  (case (init t1 e) (rw [e]) (exact (LReach.init led-init rfl)))
  (case (step t1 c r ih) (exact (tgt-step-led t1 c ih)))
  (case (env t1 e r ih) (exact (LReach.env _ e ih))))

;; Theorem (target b): a close seals a wallet only once no unsettled record pays it
(a/theorem tgt-close-drained [t :- Tgt, w :- Nat, to :- Nat, rid :- Nat, legs :- (List LedPar), now :- Nat]
  (=> (= (:res (tgt-step t (TgtCmd.close w to rid legs now))) led-committed)
      (= (tgt-drained (:sys t) w) true))
  (intro hc)
  (cases hd (tgt-drained (:sys t) w))
  (case true (rfl))
  (case false
    (simp only [tgt-step tgt-close] at hc)
    (cases c0 (led-nat-mem w (:sealed t)))
    (case true (simp [c0 led-nothing led-committed] at hc))
    (case false (simp [c0 hd led-refused-caller led-committed] at hc))))

;; Theorem (target, stuck): a close that cannot drain is marked stuck only with an unsettled
;; record paying the wallet, and the caller layer keeps every record (custody)
(a/theorem tgt-stuck-custody [t :- Tgt, w :- Nat]
  (=> (= (:res (tgt-step t (TgtCmd.deadline w))) led-committed)
      (And (= (tgt-drained (:sys t) w) false)
           (= (:sys (:tgt (tgt-step t (TgtCmd.deadline w)))) (:sys t))))
  (intro hc)
  (cases hd (Bool.and (Bool.and (led-nat-mem w (:closing t)) (Bool.not (led-nat-mem w (:sealed t)))) (Bool.not (tgt-drained (:sys t) w))))
  (case false (simp [tgt-step tgt-deadline hd led-refused-caller led-committed] at hc))
  (case true
    (have hd2 := hd)
    (simp only [Bool.and_eq_true] at hd2)
    (obtain [[h1 h2] h3] := hd2)
    (constructor)
    (simp at h3)
    (exact h3)
    (simp only [tgt-step tgt-deadline hd])))

;; Theorem (target d): a close of a sealed wallet writes nothing and changes nothing
(a/theorem tgt-close-sealed-noop [t :- Tgt, w :- Nat, to :- Nat, rid :- Nat, legs :- (List LedPar), now :- Nat]
  (=> (= (led-nat-mem w (:sealed t)) true)
      (= (tgt-step t (TgtCmd.close w to rid legs now)) (TgtOut.mk t led-nothing)))
  (intro h)
  (simp only [tgt-step tgt-close h]))

;; what T holds is nothing when every account of T holds nothing
(a/theorem led-sum-tfilter-zero [f :- (=> Nat Nat), T :- (=> Nat Bool), as :- (List LedAcct)]
  (=> (forall [y :- Nat] (=> (= (T y) true) (= (f y) 0))) (= (led-sum f (led-tfilter T as)) 0))
  (intro hz)
  (induction as)
  (case nil (simp [led-tfilter led-sum]))
  (case (cons h t ih)
    (cases ht (T (:id h)))
    (case true (simp [led-tfilter ht led-sum (hz (:id h) ht) ih]))
    (case false (simp only [led-tfilter ht]) (exact ih))))

;; Theorem (target c): once a closed subtree holds nothing, everything that entered it from
;; outside has left it (returned or consumed): B3 with inside = 0
(a/theorem tgt-closed-flow [l :- Led, T :- (=> Nat Bool), k :- Nat]
  (=> (LReach l) (= (T led-source) false) (led-tzero l T)
      (= (led-tin (:rcpts l) T k) (led-tout (:rcpts l) T k)))
  (intros hr hs hz)
  (have fl := (led-subtree-flow l T k hr hs))
  (simp only [led-tflow led-tbal] at fl)
  (have z := (led-sum-tfilter-zero (fn [y :- Nat] ((:bal l) y k)) T (:accts l) (fn [y :- Nat] (fn [ty :- (= (T y) true)] (hz y k ty)))))
  (rw [z] at fl)
  (omega))

;; ---------------------------------------------------------------------------
;; Target a: a sealed wallet is never credited (the seal guard), so what it holds never grows

(a/theorem led-step-noinc [l :- Led, c :- LedCmd, S :- (List Nat), y :- Nat, k :- Nat]
  (=> (= (led-cmd-guard S c) true) (= (led-nat-mem y S) true)
      (<= ((:bal (:led (led-step l c))) y k) ((:bal l) y k)))
  (intros hg hy)
  (cases hc (Nat.beq (:res (led-step l c)) led-committed))
  (case false (rw [(led-atomic l c (Nat.ne_of_beq_eq_false hc))]) (omega))
  (case true
    (have hc2 := (Nat.eq_of_beq_eq_true hc))
    (cases hx (led-cmd-xfer c))
    (case none
      (cases c)
      (case (xfer x now) (simp [led-cmd-xfer] at hx))
      (case (open w)
        (have ok := (led-open-new _ _ hc2))
        (obtain [f e] := ok)
        (rw [e])
        (simp only [led-add-acct])
        (omega))
      (case (alloc w x) (simp [led-cmd-xfer] at hx))
      (case (unit u d)
        (have fr := (led-unit-frame l u d))
        (obtain [b a r] := fr)
        (rw [b])
        (omega)))
    (case (some x)
      (simp only [led-cmd-guard hx] at hg)
      (have nd := (led-not-true _ hg))
      (have ne := (led-mem-ne _ _ _ nd hy))
      (have dd := (led-step-did _ _ _ hc2 hx))
      (obtain [d1 d2 d3 d4 d5 d6] := dd)
      (simp only [led-did] at d1)
      (obtain [di dm dr] := d1)
      (have ey := (di y k))
      (have ne2 (Not (= y (:dst x))))
      (intro e) (exact (ne (Eq.symm e)))
      (simp only [led-cr (led-beq-ne _ _ ne2)] at ey)
      (omega))))

(a/theorem led-exec-noinc [cs :- (List LedCmd), S :- (List Nat), y :- Nat, k :- Nat]
  (forall [l :- Led] (=> (= (led-guard-ok S cs) true) (= (led-nat-mem y S) true)
                         (<= ((:bal (led-exec l cs)) y k) ((:bal l) y k))))
  (induction cs)
  (case nil (intros l hg hy) (omega))
  (case (cons c t ih)
    (intros l hg hy)
    (simp only [led-guard-ok Bool.and_eq_true] at hg)
    (obtain [g1 g2] := hg)
    (have a1 := (led-step-noinc l c S y k g1 hy))
    (have a2 := (ih (:led (led-step l c)) g2 hy))
    (simp only [led-exec])
    (omega)))

(a/theorem led-nats-app-mem [xs :- (List Nat), ys :- (List Nat), y :- Nat]
  (=> (= (led-nat-mem y ys) true) (= (led-nat-mem y (led-nats-app xs ys)) true))
  (intro h)
  (induction xs)
  (case nil (exact h))
  (case (cons a t ih) (simp [led-nats-app led-nat-mem ih])))

;; Theorem (target a): a sealed wallet is never credited: whatever a step does, what it holds does
;; not grow, and it stays sealed
(a/theorem tgt-sealed-no-credit [t :- Tgt, c :- TgtCmd, y :- Nat, k :- Nat]
  (=> (= (led-nat-mem y (:sealed t)) true)
      (And (<= ((:bal (:led (:sys (:tgt (tgt-step t c))))) y k) ((:bal (:led (:sys t))) y k))
           (= (led-nat-mem y (:sealed (:tgt (tgt-step t c)))) true)))
  (intro hy)
  (cases c)
  (case (base b)
    (simp only [tgt-step tgt-base])
    (cases hc (Bool.and (tgt-fence-ok t b) (led-guard-ok (:sealed t) (:cmds (sys-eff (:sys t) b)))))
    (case false (exact (And.intro (Nat.le_refl _) hy)))
    (case true
      (have hc2 := hc)
      (simp only [Bool.and_eq_true] at hc2)
      (obtain [f1 f2] := hc2)
      (exact (And.intro (led-exec-noinc (:cmds (sys-eff (:sys t) b)) (:sealed t) y k (:led (:sys t)) f2 hy) hy))))
  (case (fence w) (exact (And.intro (Nat.le_refl _) hy)))
  (case (close w to rid legs now)
    (simp only [tgt-step tgt-close])
    (cases c0 (led-nat-mem w (:sealed t)))
    (case true (exact (And.intro (Nat.le_refl _) hy)))
    (case false
      (cases c1 (Bool.and (Bool.and (led-nat-mem w (:closing t)) (tgt-drained (:sys t) w))
                          (Bool.and (Bool.and (led-covers (led-children (:par (:sys t)) w) legs)
                                              (led-guard-ok (:sealed t) (tgt-close-cmds (:led (:sys t)) w to rid legs now)))
                                    (led-all-ok (:led (:sys t)) (tgt-close-cmds (:led (:sys t)) w to rid legs now)))))
      (case false (exact (And.intro (Nat.le_refl _) hy)))
      (case true
        (have hc2 := c1)
        (simp only [Bool.and_eq_true] at hc2)
        (obtain [[a1 a2] [[a3 a4] a5]] := hc2)
        (have m (= (led-nat-mem y (List.cons Nat w (led-nats-app (led-leg-wallets legs) (:sealed t)))) true))
        (simp [led-nat-mem (led-nats-app-mem _ _ _ hy)])
        (exact (And.intro (led-exec-noinc (tgt-close-cmds (:led (:sys t)) w to rid legs now) (:sealed t) y k (:led (:sys t)) a4 hy) m)))))
  (case (deadline w)
    (simp only [tgt-step tgt-deadline])
    (cases c1 (Bool.and (Bool.and (led-nat-mem w (:closing t)) (Bool.not (led-nat-mem w (:sealed t)))) (Bool.not (tgt-drained (:sys t) w))))
    (all_goals (exact (And.intro (Nat.le_refl _) hy))))
  (case crash (exact (And.intro (Nat.le_refl _) hy))))

;; ... and over any run: a sealed wallet that held nothing holds nothing
(a/theorem tgt-sealed-stays-empty [cs :- (List TgtCmd), y :- Nat, k :- Nat]
  (forall [t :- Tgt] (=> (= (led-nat-mem y (:sealed t)) true) (= ((:bal (:led (:sys t))) y k) 0)
                         (= ((:bal (:led (:sys (tgt-run t cs)))) y k) 0)))
  (induction cs)
  (case nil (intros t hy hz) (exact hz))
  (case (cons c r ih)
    (intros t hy hz)
    (have n := (tgt-sealed-no-credit t c y k hy))
    (obtain [n1 n2] := n)
    (have z1 (= ((:bal (:led (:sys (:tgt (tgt-step t c))))) y k) 0)) (omega)
    (exact (ih _ n2 z1))))

;; ---------------------------------------------------------------------------
;; Target e: the two findings and the crash path, replayed as target traces (blocked.clj's
;; accounts: 2 the Room's root, 3 the wallet w, 4 its reservation, 5 its hold; commodity 0)

(a/defn tgt-lift [cs :- (List SysCmd)] (List TgtCmd)
  (match cs nil (List.nil TgtCmd) (cons c r) (List.cons TgtCmd (TgtCmd.base c) (tgt-lift r))))
(a/defn tgt-app [xs :- (List TgtCmd), ys :- (List TgtCmd)] (List TgtCmd)
  (match xs nil ys (cons h r) (List.cons TgtCmd h (tgt-app r ys))))

;; w, its reservation and its hold hold nothing, and w is sealed
(a/defn tgt-clean [t :- Tgt] Bool
  (Bool.and (led-nat-mem 3 (:sealed t))
            (Bool.and (Nat.beq ((:bal (:led (:sys t))) 3 0) 0)
                      (Bool.and (Nat.beq ((:bal (:led (:sys t))) 4 0) 0) (Nat.beq ((:bal (:led (:sys t))) 5 0) 0)))))

;; the close plan: the reservation (leg id 21) and the hold (leg id 20), then the return (15)
(a/defn tgt-legs [] (List LedPar)
  (List.cons LedPar (LedPar.mk 4 21) (List.cons LedPar (LedPar.mk 5 20) (List.nil LedPar))))
(a/defn tgt-close3 [] TgtCmd (TgtCmd.close 3 2 15 tgt-legs 4))

(a/theorem tgt-init-reach [] (TgtReach tgt-init) (exact (TgtReach.init tgt-init rfl)))

(a/theorem tgt-run-reach [cs :- (List TgtCmd)] (forall [t :- Tgt] (=> (TgtReach t) (TgtReach (tgt-run t cs))))
  (induction cs)
  (case nil (intros t h) (exact h))
  (case (cons c r ih) (intros t h) (exact (ih _ (TgtReach.step t c h)))))

;; hold-strand: the settled hold of 30 is consumed by the close, w returns
(a/defn tgt-tr-hold [] (List TgtCmd)
  (tgt-app (tgt-lift led-pre-hold)
           (List.cons TgtCmd (TgtCmd.fence 3) (List.cons TgtCmd tgt-close3 (List.nil TgtCmd)))))

;; late-release: the close is requested while the release is pending; refused until the record
;; settles; the last settler's close then leaves nothing
(a/defn tgt-pre-late [] (List TgtCmd)
  (tgt-app (tgt-lift (led-tr-app led-pre-resv
                                 (List.cons SysCmd (SysCmd.led (LedCmd.open (LedWallet.mk 5 led-hold 0 4)))
                                   (List.cons SysCmd (SysCmd.plan 1 5 led-ps-hold)
                                     (List.cons SysCmd (SysCmd.submit 1 led-slot-hold 3 led-ack-yes) (List.nil SysCmd))))))
           (List.cons TgtCmd (TgtCmd.fence 3) (List.nil TgtCmd))))
(a/defn tgt-tr-late [] (List TgtCmd)
  (tgt-app tgt-pre-late
           (List.cons TgtCmd (TgtCmd.base (SysCmd.submit 1 led-slot-release 5 led-ack-yes))
             (List.cons TgtCmd (TgtCmd.base (SysCmd.settle 1))
               (List.cons TgtCmd (TgtCmd.base (SysCmd.exit 1 1))
                 (List.cons TgtCmd tgt-close3 (List.nil TgtCmd)))))))

;; boot: reserved, the process dies; fence and close (no record pays w now) forfeit the
;; reservation's actual remainder and return w
(a/defn tgt-tr-crash [] (List TgtCmd)
  (tgt-app (tgt-lift led-pre-resv)
           (List.cons TgtCmd TgtCmd.crash
             (List.cons TgtCmd (TgtCmd.fence 3) (List.cons TgtCmd tgt-close3 (List.nil TgtCmd))))))

;; after the seal, a grant into w is refused by the guard
(a/defn tgt-late-grant [] TgtCmd (TgtCmd.base (SysCmd.led (LedCmd.xfer (led-xf 30 led-grant 2 3 5) 6))))

;; Theorem (target e): both findings, replayed under the target, and the crash path through boot,
;; end with w sealed and nothing in w, its reservation or its hold; the close requested while the
;; release is pending is refused; after the seal a grant into w is refused
(a/theorem tgt-findings-clean []
  (And (TgtReach (tgt-run tgt-init tgt-tr-hold))
  (And (= (tgt-clean (tgt-run tgt-init tgt-tr-hold)) true)
  (And (= (:res (tgt-step (tgt-run tgt-init tgt-pre-late) tgt-close3)) led-refused-caller)
  (And (= (tgt-clean (tgt-run tgt-init tgt-tr-late)) true)
  (And (= (tgt-clean (tgt-run tgt-init tgt-tr-crash)) true)
       (= (:res (tgt-step (tgt-run tgt-init tgt-tr-late) tgt-late-grant)) led-refused-sealed))))))
  (exact (And.intro (tgt-run-reach _ _ tgt-init-reach)
                    (And.intro rfl (And.intro rfl (And.intro rfl (And.intro rfl rfl)))))))
