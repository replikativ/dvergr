(ns dvergr.formal.ledger.blocked
  "Stage 0b, decision 7: each blocker kind is live. For each, a trace from the installation
  (computed by the kernel, so its states are reachable: `sys-run-reach`) reaches a state with
  that blocker on w's subtree T; `return-all` on w then runs (it checks no blockers, as the code
  checks none) and puts w in `done`, and afterwards:

    sys-late-resv     a record paid from w, not yet planned: its release, planned and submitted
                      after the return, credits w                      (fixture late-release)
    sys-late-inbound  a planned release not yet acknowledged: submitted after the return, it
                      credits w
    sys-late-nested   a nested wallet with a balance returns it to w after w's return
    sys-late-hold     a hold of T keeps its balance after w's return; nothing returns a hold
                      (it is consumed or stranded)                     (fixture hold-strand)

  Accounts: 2 the Room's root wallet, 3 the wallet w (a world's), 4 a reservation, 5 a hold,
  6 a nested wallet; commodity 0."
  (:require [ansatz.core :as a]
            [dvergr.formal.ledger.state :refer :all]
            [dvergr.formal.ledger.step :refer :all]
            [dvergr.formal.ledger.sys :refer :all]
            [dvergr.formal.ledger.sys-theorems :refer :all]
            [dvergr.formal.ledger.final :refer :all]))

(defmacro ^:private deflist
  "An ansatz constant: the list of `xs`, of element type `ty`."
  [name ty & xs]
  `(a/defn ~name [] (~'List ~ty)
     ~(reduce (fn [acc x] (list 'List.cons ty x acc)) (list 'List.nil ty) (reverse xs))))

(a/defn led-c1 [n :- Nat] (List LedCoord) (List.cons LedCoord (LedCoord.mk 0 n) (List.nil LedCoord)))
(a/defn led-xf [id :- Nat, kind :- Nat, src :- Nat, dst :- Nat, n :- Nat] LedXfer
  (LedXfer.mk id kind src dst (led-c1 n) 0 (Option.some Nat 1) (Option.none Nat)))
(a/defn led-pend [slot :- Nat, x :- LedXfer] LedPend (LedPend.mk slot x led-st-frozen))

;; a funded wallet 3 (60 of the Room's 100)
(deflist led-tr-base SysCmd
  (SysCmd.led (LedCmd.unit 0 0))
  (SysCmd.led (LedCmd.open (LedWallet.mk 2 led-room 0 1)))
  (SysCmd.led (LedCmd.xfer (led-xf 10 led-mint led-source 2 100) 1))
  (SysCmd.led (LedCmd.open (LedWallet.mk 3 led-world 0 2)))
  (SysCmd.led (LedCmd.xfer (led-xf 11 led-grant 2 3 60) 1)))

;; a model call reserves 50 from wallet 3 into reservation wallet 4
(a/defn led-disp1 [] LedDisp
  (LedDisp.mk 1 1 1 3 4 (List.cons LedPend (led-pend led-slot-reserve (led-xf 12 led-grant 3 4 50)) (List.nil LedPend))
              false false))
(deflist led-tr-reserve SysCmd
  (SysCmd.call 1 1)
  (SysCmd.reserve led-disp1)
  (SysCmd.led (LedCmd.open (LedWallet.mk 4 led-reservation 0 3)))
  (SysCmd.submit 1 led-slot-reserve 2 led-ack-yes))

(deflist led-ps-release LedPend (led-pend led-slot-release (led-xf 13 led-return 4 3 50)))
(deflist led-ps-hold LedPend
  (led-pend led-slot-hold (led-xf 14 led-grant 4 5 30))
  (led-pend led-slot-release (led-xf 13 led-return 4 3 20)))

(a/defn led-ret3 [] SysCmd (SysCmd.return-all 3 2 15 (Option.some Nat 2) 3))

(a/defn led-tr-app [xs :- (List SysCmd), ys :- (List SysCmd)] (List SysCmd)
  (match xs nil ys (cons h t) (List.cons SysCmd h (led-tr-app t ys))))

(a/defn led-has-block [k :- Nat, bs :- (List Block)] Bool
  (match bs nil false
         (cons b t) (Bool.or (match b (resv d) (Nat.beq k 0) (nested v) (Nat.beq k 1)
                                      (inbound d slot) (Nat.beq k 2) (hold h) (Nat.beq k 3))
                             (led-has-block k t))))

;; w is in done and y holds something of commodity 0
(a/defn sys-late [s :- Sys, w :- Nat, y :- Nat] Bool
  (Bool.and (led-nat-mem w (:done s)) (Nat.blt 0 ((:bal (:led s)) y 0))))

(a/theorem sys-run-reach [cs :- (List SysCmd)] (forall [s :- Sys] (=> (SysReach s) (SysReach (sys-run s cs))))
  (induction cs)
  (case nil (intros s h) (exact h))
  (case (cons c t ih) (intros s h) (exact (ih _ (SysReach.step s c h)))))

(a/theorem sys-init-reach [] (SysReach sys-init) (exact (SysReach.init sys-init rfl)))

;; the subtrees
(a/defn led-t3 [] (=> Nat Bool) (fn [y :- Nat] (Nat.beq y 3)))
(a/defn led-t36 [] (=> Nat Bool) (fn [y :- Nat] (Bool.or (Nat.beq y 3) (Nat.beq y 6))))
(a/defn led-t35 [] (=> Nat Bool) (fn [y :- Nat] (Bool.or (Nat.beq y 3) (Nat.beq y 5))))

;; ---------------------------------------------------------------------------
;; resv: reserved, not planned

(a/defn led-pre-resv [] (List SysCmd) (led-tr-app led-tr-base led-tr-reserve))
(deflist led-post-resv SysCmd
  led-ret3
  (SysCmd.plan 1 5 led-ps-release)
  (SysCmd.submit 1 led-slot-release 4 led-ack-yes))

(a/theorem sys-late-resv []
  (And (SysReach (sys-run sys-init led-pre-resv))
  (And (= (led-has-block 0 (sys-blockers (sys-run sys-init led-pre-resv) led-t3 3)) true)
       (= (sys-late (sys-run sys-init (led-tr-app led-pre-resv led-post-resv)) 3 3) true)))
  (exact (And.intro (sys-run-reach _ _ sys-init-reach) (And.intro rfl rfl))))

;; ---------------------------------------------------------------------------
;; inbound: the release is planned, not acknowledged

(deflist led-pre-in-tail SysCmd (SysCmd.plan 1 5 led-ps-release))
(a/defn led-pre-in [] (List SysCmd) (led-tr-app led-pre-resv led-pre-in-tail))
(deflist led-post-in SysCmd led-ret3 (SysCmd.submit 1 led-slot-release 4 led-ack-yes))

(a/theorem sys-late-inbound []
  (And (SysReach (sys-run sys-init led-pre-in))
  (And (= (led-has-block 2 (sys-blockers (sys-run sys-init led-pre-in) led-t3 3)) true)
       (= (sys-late (sys-run sys-init (led-tr-app led-pre-in led-post-in)) 3 3) true)))
  (exact (And.intro (sys-run-reach _ _ sys-init-reach) (And.intro rfl rfl))))

;; ---------------------------------------------------------------------------
;; nested: wallet 6, granted 20 by w

(deflist led-pre-nested-tail SysCmd
  (SysCmd.led (LedCmd.open (LedWallet.mk 6 led-world 0 3)))
  (SysCmd.led (LedCmd.xfer (led-xf 16 led-grant 3 6 20) 1)))
(a/defn led-pre-nested [] (List SysCmd) (led-tr-app led-tr-base led-pre-nested-tail))
(deflist led-post-nested SysCmd led-ret3 (SysCmd.led (LedCmd.xfer (led-xf 17 led-return 6 3 20) 4)))

(a/theorem sys-late-nested []
  (And (SysReach (sys-run sys-init led-pre-nested))
  (And (= (led-has-block 1 (sys-blockers (sys-run sys-init led-pre-nested) led-t36 3)) true)
       (= (sys-late (sys-run sys-init (led-tr-app led-pre-nested led-post-nested)) 3 3) true)))
  (exact (And.intro (sys-run-reach _ _ sys-init-reach) (And.intro rfl rfl))))

;; ---------------------------------------------------------------------------
;; hold: settled as a hold of 30 and a release of 20; the hold keeps its 30

(deflist led-pre-hold-tail SysCmd
  (SysCmd.led (LedCmd.open (LedWallet.mk 5 led-hold 0 4)))
  (SysCmd.plan 1 5 led-ps-hold)
  (SysCmd.submit 1 led-slot-hold 3 led-ack-yes)
  (SysCmd.submit 1 led-slot-release 3 led-ack-yes)
  (SysCmd.settle 1)
  (SysCmd.exit 1 1))
(a/defn led-pre-hold [] (List SysCmd) (led-tr-app led-pre-resv led-pre-hold-tail))
(deflist led-post-hold SysCmd led-ret3)

(a/theorem sys-late-hold []
  (And (SysReach (sys-run sys-init led-pre-hold))
  (And (= (led-has-block 3 (sys-blockers (sys-run sys-init led-pre-hold) led-t35 3)) true)
       (= (sys-late (sys-run sys-init (led-tr-app led-pre-hold led-post-hold)) 3 5) true)))
  (exact (And.intro (sys-run-reach _ _ sys-init-reach) (And.intro rfl rfl))))

;; ---------------------------------------------------------------------------
;; A settled record's reservation is not empty in general: only the record's own commands must
;; touch its reservation wallet (dvergr's code keeps to that, the model does not enforce it).
;; Here a host grant puts 5 into the reservation before it settles: settled, every slot
;; acknowledged, and the reservation still holds 5.

(deflist led-tr-resv-touched SysCmd
  (SysCmd.led (LedCmd.xfer (led-xf 18 led-grant 2 4 5) 2))
  (SysCmd.plan 1 5 led-ps-release)
  (SysCmd.submit 1 led-slot-release 3 led-ack-yes)
  (SysCmd.settle 1))

(a/defn led-settled1 [s :- Sys] Bool
  (match (led-find-disp (:disps s) 1) none false (some r) (Bool.and (:settled r) (led-disp-final r))))

(a/theorem sys-resv-not-empty []
  (And (SysReach (sys-run sys-init (led-tr-app led-pre-resv led-tr-resv-touched)))
       (= (Bool.and (led-settled1 (sys-run sys-init (led-tr-app led-pre-resv led-tr-resv-touched)))
                    (Nat.blt 0 ((:bal (:led (sys-run sys-init (led-tr-app led-pre-resv led-tr-resv-touched)))) 4 0)))
          true))
  (exact (And.intro (sys-run-reach _ _ sys-init-reach) rfl)))
