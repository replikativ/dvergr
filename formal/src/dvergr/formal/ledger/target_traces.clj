(ns dvergr.formal.ledger.target-traces
  "TARGET traces (target.clj), computed by the kernel: tgt-traces (e, f, g: hold-strand,
  late-release, the nested case, a settlement refused for good through a reboot, a historical
  wallet, 7a) and tgt-g1-refused-settle (review G1, after the fix)."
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
            [dvergr.formal.ledger.target :refer :all]
            [dvergr.formal.ledger.target-theorems :refer :all]))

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
