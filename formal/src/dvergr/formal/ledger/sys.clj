(ns dvergr.formal.ledger.sys
  "Stage 0b: dispatch accounting and returns, as a caller layer over 0a's ledger.

  dvergr keeps, beside the ledger, the records of the model calls that reserve a dispatch's cost
  (src/dvergr/resource.clj:384-797): each record holds its ledger commands frozen in slots
  (reserve, admission, hold, release, forfeit) and the caller's view of each (frozen, submitted,
  acknowledged, refused); a call stays with its owner until its records are settled. A `Sys` is
  0a's `Led` plus those records, the calls, the sealed owners, the wallets dispatch accounting
  opened for a payer (`par`) and the wallets whose return has run (`done`).

  Every ledger write is 0a's `led-step`: a command's effect lists the 0a commands it runs
  (`:cmds`), and the new ledger is `led-exec` of them, so every 0a theorem holds of `(:led s)`
  (`sys-led`). The checks follow the code:

  call      call-with-dispatch-accounting! registers a call (refused once its owner is sealed)
  reserve   reserve!: the record (reserve frozen) is published before any ledger write
  admit     admit-model-dispatch!: a fresh-id admission consume, frozen in the record
  plan      settlement-plan: hold/release/forfeit frozen once, before the record settles
  submit    submit-dispatch-command!: the frozen command, as 0a's transfer. Acknowledged: committed
            or duplicate; refused: Kontor's insufficient on a reserve or admission; any other
            outcome, or an acknowledgement lost after the store (`led-ack-lost`) or a failure
            before it (`led-ack-none`), leaves it submitted, to be retried
  settle    settle-record!: settled once every slot is final (a refused reserve finalizes the rest)
  exit      the call ends: its owner drops it if every record is settled, else keeps it (exited)
  seal      reconcile-dispatch-owner! closes admission
  charge    charge-spend!: the hold first (one read `has`, `(min cost has)`, no retry: a take
            from the hold since that read refuses the charge), then the wallet at its balance at
            this step (the code's re-read); `gaveup`: the code's eighth retry, a refusal after
            the draw
  return-all  forks/return!, reconcile-return!: read the wallet, return its positive part under
            a stable id, or write nothing; checks no blockers, as the code checks none"
  (:require [ansatz.core :as a]
            [dvergr.formal.ledger.state :refer :all]
            [dvergr.formal.ledger.step :refer :all]))

(defmacro ^:private defcodes [& pairs]
  `(do ~@(for [[n v] (partition 2 pairs)] `(a/defn ~n [] ~'Nat ~v))))

(defcodes
  ;; the slots of a dispatch record
  led-slot-reserve 0  led-slot-admission 1  led-slot-hold 2  led-slot-release 3  led-slot-forfeit 4
  ;; the fix (design v4, S1): settlement consumes min(bound, cost) from the reservation
  led-slot-settle 5
  ;; the caller's view of a frozen command
  led-st-frozen 0  led-st-submitted 1  led-st-acked 2  led-st-refused 3
  ;; how a submission's call returned: acknowledged, lost after the store, failed before it
  led-ack-yes 0  led-ack-lost 1  led-ack-none 2
  ;; a call's phase
  led-phase-active 0  led-phase-exited 1
  ;; outcomes beyond 0a's
  led-nothing 10           ; nothing to write (a return with a zero balance)
  led-refused-caller 11    ; the caller's own precondition failed (no live call, a sealed owner, …)
  led-unreached 12)        ; the submission failed before it reached the store

(a/structure LedPend [] (slot Nat) (x LedXfer) (st Nat))
(a/structure LedDisp [] (id Nat) (owner Nat) (call Nat) (payer Nat) (resv Nat)
                        (cmds (List LedPend)) (planned Bool) (settled Bool))
(a/structure LedCall [] (owner Nat) (id Nat) (phase Nat))
;; a wallet dispatch accounting opened for a payer (reservation, hold)
(a/structure LedPar [] (child Nat) (parent Nat))
(a/structure Sys []
  (led Led) (sealed (List Nat)) (calls (List LedCall)) (disps (List LedDisp))
  (par (List LedPar)) (done (List Nat)))
(a/structure SysOut [] (sys Sys) (res Nat))

(a/inductive SysCmd []
  (led [c LedCmd])
  (call [o Nat] [c Nat])
  (reserve [d LedDisp])
  (admit [d Nat] [x LedXfer])
  (plan [d Nat] [hold Nat] [ps (List LedPend)])
  (submit [d Nat] [slot Nat] [now Nat] [ack Nat])
  (settle [d Nat])
  (exit [o Nat] [c Nat])
  (seal [o Nat])
  (charge [w Nat] [hold Nat] [u Nat] [id Nat] [did Nat] [cost Nat] [has Nat] [gaveup Bool] [now Nat])
  (return-all [w Nat] [to Nat] [rid Nat] [eff (Option Nat)] [now Nat]))

;; ---------------------------------------------------------------------------
;; Lists

(a/defn led-exec [l :- Led, cs :- (List LedCmd)] Led
  (match cs nil l (cons c t) (led-exec (:led (led-step l c)) t)))

(a/defn led-same-call [h :- LedCall, o :- Nat, c :- Nat] Bool
  (Bool.and (Nat.beq (:owner h) o) (Nat.beq (:id h) c)))
(a/defn led-call-has [cs :- (List LedCall), o :- Nat, c :- Nat] Bool
  (match cs nil false (cons h t) (Bool.or (led-same-call h o c) (led-call-has t o c))))
(a/defn led-call-active [cs :- (List LedCall), o :- Nat, c :- Nat] Bool
  (match cs nil false
         (cons h t) (Bool.or (Bool.and (led-same-call h o c) (Nat.beq (:phase h) led-phase-active))
                             (led-call-active t o c))))
(a/defn led-calls-drop [cs :- (List LedCall), o :- Nat, c :- Nat] (List LedCall)
  (match cs nil (List.nil LedCall)
         (cons h t) (if (led-same-call h o c) (led-calls-drop t o c) (List.cons LedCall h (led-calls-drop t o c)))))
(a/defn led-calls-exit [cs :- (List LedCall), o :- Nat, c :- Nat] (List LedCall)
  (match cs nil (List.nil LedCall)
         (cons h t) (List.cons LedCall (if (led-same-call h o c) (LedCall.mk o c led-phase-exited) h)
                               (led-calls-exit t o c))))

(a/defn led-find-disp [ds :- (List LedDisp), d :- Nat] (Option LedDisp)
  (match ds nil (Option.none LedDisp)
         (cons h t) (if (Nat.beq (:id h) d) (Option.some LedDisp h) (led-find-disp t d))))
(a/defn led-disps-put [ds :- (List LedDisp), r :- LedDisp] (List LedDisp)
  (match ds nil (List.nil LedDisp)
         (cons h t) (List.cons LedDisp (if (Nat.beq (:id h) (:id r)) r h) (led-disps-put t r))))

(a/defn led-find-pend [ps :- (List LedPend), s :- Nat] (Option LedPend)
  (match ps nil (Option.none LedPend)
         (cons h t) (if (Nat.beq (:slot h) s) (Option.some LedPend h) (led-find-pend t s))))
(a/defn led-pends-st [ps :- (List LedPend), s :- Nat, st :- Nat] (List LedPend)
  (match ps nil (List.nil LedPend)
         (cons h t) (List.cons LedPend (if (Nat.beq (:slot h) s) (LedPend.mk (:slot h) (:x h) st) h)
                               (led-pends-st t s st))))
(a/defn led-pends-app [ps :- (List LedPend), qs :- (List LedPend)] (List LedPend)
  (match ps nil qs (cons h t) (List.cons LedPend h (led-pends-app t qs))))

(a/defn led-has-rcpt [l :- Led, id :- Nat] Bool
  (match (led-find-rcpt (:rcpts l) id) none false (some r) true))
(a/defn led-slot-free [ps :- (List LedPend), slot :- Nat] Bool
  (match (led-find-pend ps slot) none true (some p) false))
(a/defn led-disp-new [ds :- (List LedDisp), d :- Nat] Bool
  (match (led-find-disp ds d) none true (some r) false))


;; ---------------------------------------------------------------------------
;; Records

(a/defn led-is-st [o :- (Option LedPend), st :- Nat] Bool
  (match o none false (some p) (Nat.beq (:st p) st)))

;; a refused reserve: the settlement commands are never submitted (settle-record!)
(a/defn led-rr [d :- LedDisp] Bool (led-is-st (led-find-pend (:cmds d) led-slot-reserve) led-st-refused))

(a/defn led-pend-final [rr :- Bool, p :- LedPend] Bool
  (Bool.or (Bool.or (Nat.beq (:st p) led-st-acked) (Nat.beq (:st p) led-st-refused))
           (Bool.and rr (Nat.ble led-slot-hold (:slot p)))))
(a/defn led-pends-final [rr :- Bool, ps :- (List LedPend)] Bool
  (match ps nil true (cons h t) (Bool.and (led-pend-final rr h) (led-pends-final rr t))))
(a/defn led-disp-final [d :- LedDisp] Bool (led-pends-final (led-rr d) (:cmds d)))

;; every record satisfies p
(a/defn led-dall [p :- (=> LedDisp Bool), ds :- (List LedDisp)] Bool
  (match ds nil true (cons h t) (Bool.and (p h) (led-dall p t))))

(a/defn led-of-call [d :- LedDisp, o :- Nat, c :- Nat] Bool (Bool.and (Nat.beq (:owner d) o) (Nat.beq (:call d) c)))

;; every record of call (o, c) is settled
(a/defn led-call-settled [ds :- (List LedDisp), o :- Nat, c :- Nat] Bool
  (led-dall (fn [d :- LedDisp] (Bool.or (Bool.not (led-of-call d o c)) (:settled d))) ds))

(a/defn led-disp-cmds [d :- LedDisp, ps :- (List LedPend)] LedDisp
  (LedDisp.mk (:id d) (:owner d) (:call d) (:payer d) (:resv d) ps (:planned d) (:settled d)))
(a/defn led-disp-planned [d :- LedDisp, ps :- (List LedPend)] LedDisp
  (LedDisp.mk (:id d) (:owner d) (:call d) (:payer d) (:resv d) ps true (:settled d)))
(a/defn led-disp-settle [d :- LedDisp] LedDisp
  (LedDisp.mk (:id d) (:owner d) (:call d) (:payer d) (:resv d) (:cmds d) (:planned d) true))

;; a fresh record: one frozen reserve from the payer into the reservation wallet, or none (a
;; zero bound: the record carries only an admission)
(a/defn led-reserve-ok [d :- LedDisp] Bool
  (match (:cmds d) nil true
         (cons p t) (match t nil (Bool.and (Bool.and (Nat.beq (:slot p) led-slot-reserve) (Nat.beq (:st p) led-st-frozen))
                                           (Bool.and (Nat.beq (:src (:x p)) (:payer d)) (Nat.beq (:dst (:x p)) (:resv d))))
                         (cons q u) false)))

;; a plan: settlement slots, frozen, none already in the record (qs) nor twice
(a/defn led-plan-ok [ps :- (List LedPend), qs :- (List LedPend)] Bool
  (match ps nil true
         (cons p t) (Bool.and (Bool.and (Bool.and (Nat.ble led-slot-hold (:slot p)) (Nat.beq (:st p) led-st-frozen))
                                        (Bool.and (led-slot-free qs (:slot p)) (led-slot-free t (:slot p))))
                              (led-plan-ok t qs))))
(a/defn led-plan-hold [ps :- (List LedPend)] Bool
  (match ps nil false (cons p t) (Bool.or (Nat.beq (:slot p) led-slot-hold) (led-plan-hold t))))

;; the state a submission leaves a slot in
(a/defn led-ack-st [slot :- Nat, ack :- Nat, res :- Nat] Nat
  (if (Nat.beq ack led-ack-yes)
    (if (Bool.or (Nat.beq res led-committed) (Nat.beq res led-duplicate))
      led-st-acked
      (if (Bool.and (Nat.beq res led-refused-insufficient) (Nat.ble slot led-slot-admission))
        led-st-refused
        led-st-submitted))
    led-st-submitted))

;; ---------------------------------------------------------------------------
;; The step: what a command runs on the ledger and leaves beside it

(a/structure SysEff []
  (cmds (List LedCmd)) (sealed (List Nat)) (calls (List LedCall)) (disps (List LedDisp))
  (par (List LedPar)) (done (List Nat)) (res Nat))

(a/defn sys-keep [s :- Sys, r :- Nat] SysEff
  (SysEff.mk (List.nil LedCmd) (:sealed s) (:calls s) (:disps s) (:par s) (:done s) r))
(a/defn sys-disps [s :- Sys, ds :- (List LedDisp), r :- Nat] SysEff
  (SysEff.mk (List.nil LedCmd) (:sealed s) (:calls s) ds (:par s) (:done s) r))

(a/defn led-min [a :- Nat, b :- Nat] Nat (if (Nat.ble a b) a b))
(a/defn led-ok? [r :- Nat] Bool (Bool.or (Nat.beq r led-committed) (Nat.beq r led-duplicate)))

(a/structure LedEff [] (cmds (List LedCmd)) (res Nat))

;; the wallet's positive coordinates over the installed units
(a/defn led-pos-vec [l :- Led, w :- Nat, us :- (List Nat)] (List LedCoord)
  (match us nil (List.nil LedCoord)
         (cons u t) (if (Nat.blt 0 ((:bal l) w u))
                      (List.cons LedCoord (LedCoord.mk u ((:bal l) w u)) (led-pos-vec l w t))
                      (led-pos-vec l w t))))

(a/defn led-consume1 [id :- Nat, src :- Nat, u :- Nat, n :- Nat] LedXfer
  (LedXfer.mk id led-consume src led-sink (List.cons LedCoord (LedCoord.mk u n) (List.nil LedCoord)) 0
              (Option.none Nat) (Option.none Nat)))


;; charge-spend!: `did` the hold draw's id, `id` the wallet debit's; `has` what the draw read.
;; What this step draws from the hold: nothing if the draw or the debit exists (a replay), else
;; (min cost has), read once, never re-read
(a/defn led-draw-n [l :- Led, id :- Nat, did :- Nat, cost :- Nat, has :- Nat] Nat
  (match (led-find-rcpt (:rcpts l) did)
    (some r) 0
    none (if (led-has-rcpt l id) 0 (led-min cost has))))
;; what the hold gave this charge, drawn now or before
(a/defn led-drawn [l :- Led, u :- Nat, id :- Nat, did :- Nat, cost :- Nat, has :- Nat] Nat
  (match (led-find-rcpt (:rcpts l) did)
    (some r) (led-amount (:coords (:x r)) u)
    none (if (led-has-rcpt l id) 0 (led-min cost has))))
(a/defn led-one [b :- Bool, c :- LedCmd] (List LedCmd)
  (if b (List.nil LedCmd) (List.cons LedCmd c (List.nil LedCmd))))
(a/defn led-draw-cmds [l :- Led, hold :- Nat, u :- Nat, id :- Nat, did :- Nat, cost :- Nat, has :- Nat, now :- Nat] (List LedCmd)
  (led-one (Nat.beq (led-draw-n l id did cost has) 0)
           (LedCmd.xfer (led-consume1 did hold u (led-draw-n l id did cost has)) now)))
;; the draw committed (or there was nothing to draw)
(a/defn led-draw-ok [l :- Led, hold :- Nat, u :- Nat, id :- Nat, did :- Nat, cost :- Nat, has :- Nat, now :- Nat] Bool
  (if (Nat.beq (led-draw-n l id did cost has) 0)
    true
    (led-ok? (:res (led-step l (LedCmd.xfer (led-consume1 did hold u (led-draw-n l id did cost has)) now))))))
;; what the wallet pays now, at its balance after the draw (the code's re-read); nothing for a
;; replay or a charge that gave up (the eighth retry)
(a/defn led-debit-n [l1 :- Led, done :- Bool, gaveup :- Bool, w :- Nat, u :- Nat, rest :- Nat] Nat
  (if (Bool.or done gaveup) 0 (led-min rest ((:bal l1) w u))))
(a/defn led-debit-cmds [l1 :- Led, done :- Bool, gaveup :- Bool, w :- Nat, u :- Nat, id :- Nat, rest :- Nat, now :- Nat] (List LedCmd)
  (led-one (Nat.beq (led-debit-n l1 done gaveup w u rest) 0)
           (LedCmd.xfer (led-consume1 id w u (led-debit-n l1 done gaveup w u rest)) now)))
(a/defn led-charge-res [l1 :- Led, done :- Bool, gaveup :- Bool, w :- Nat, u :- Nat, id :- Nat, rest :- Nat, now :- Nat] Nat
  (if done
    led-duplicate
    (if (Bool.and gaveup (Nat.blt 0 rest))
      led-refused-insufficient
      (if (Nat.beq (led-debit-n l1 done gaveup w u rest) 0)
        led-committed
        (:res (led-step l1 (LedCmd.xfer (led-consume1 id w u (led-debit-n l1 done gaveup w u rest)) now)))))))

(a/defn led-cmds-cat [xs :- (List LedCmd), ys :- (List LedCmd)] (List LedCmd)
  (match xs nil ys (cons h t) (List.cons LedCmd h (led-cmds-cat t ys))))

(a/defn led-charge [l :- Led, w :- Nat, hold :- Nat, u :- Nat, id :- Nat, did :- Nat, cost :- Nat, has :- Nat,
                    gaveup :- Bool, now :- Nat] LedEff
  (if (led-draw-ok l hold u id did cost has now)
    (LedEff.mk (led-cmds-cat (led-draw-cmds l hold u id did cost has now)
                             (led-debit-cmds (led-exec l (led-draw-cmds l hold u id did cost has now)) (led-has-rcpt l id) gaveup
                                             w u id (Nat.sub cost (led-drawn l u id did cost has)) now))
               (led-charge-res (led-exec l (led-draw-cmds l hold u id did cost has now)) (led-has-rcpt l id) gaveup
                               w u id (Nat.sub cost (led-drawn l u id did cost has)) now))
    (LedEff.mk (List.nil LedCmd)
               (:res (led-step l (LedCmd.xfer (led-consume1 did hold u (led-draw-n l id did cost has)) now))))))

;; forks/return!, reconcile-return!: the positive part under a stable id, or nothing
(a/defn led-return-all [l :- Led, w :- Nat, to :- Nat, rid :- Nat, eff :- (Option Nat), now :- Nat] LedEff
  (match (led-pos-vec l w (:units l))
    nil (LedEff.mk (List.nil LedCmd) led-nothing)
    (cons h t) (LedEff.mk (List.cons LedCmd (LedCmd.xfer (LedXfer.mk rid led-return w to (List.cons LedCoord h t) 0 eff (Option.none Nat)) now) (List.nil LedCmd))
                          (:res (led-step l (LedCmd.xfer (LedXfer.mk rid led-return w to (List.cons LedCoord h t) 0 eff (Option.none Nat)) now))))))

;; a ledger-only command: the records, calls and owners stay; `done` grows for a return that ran
(a/defn sys-ledger [s :- Sys, e :- LedEff, done :- (List Nat)] SysEff
  (SysEff.mk (:cmds e) (:sealed s) (:calls s) (:disps s) (:par s) done (:res e)))
(a/defn led-returned? [r :- Nat] Bool (Bool.or (led-ok? r) (Nat.beq r led-nothing)))

(a/defn sys-call [s :- Sys, o :- Nat, c :- Nat] SysEff
  (if (Bool.or (led-nat-mem o (:sealed s)) (led-call-has (:calls s) o c))
    (sys-keep s led-refused-caller)
    (SysEff.mk (List.nil LedCmd) (:sealed s) (List.cons LedCall (LedCall.mk o c led-phase-active) (:calls s))
               (:disps s) (:par s) (:done s) led-committed)))

(a/defn sys-reserve [s :- Sys, d :- LedDisp] SysEff
  (if (Bool.and (Bool.and (led-call-active (:calls s) (:owner d) (:call d)) (Bool.not (led-nat-mem (:owner d) (:sealed s))))
                (Bool.and (led-disp-new (:disps s) (:id d))
                          (Bool.and (led-reserve-ok d) (Bool.and (Bool.not (:planned d)) (Bool.not (:settled d))))))
    (SysEff.mk (List.nil LedCmd) (:sealed s) (:calls s) (List.cons LedDisp d (:disps s))
               (List.cons LedPar (LedPar.mk (:resv d) (:payer d)) (:par s)) (:done s) led-committed)
    (sys-keep s led-refused-caller)))

(a/defn sys-admit [s :- Sys, d :- Nat, x :- LedXfer] SysEff
  (match (led-find-disp (:disps s) d)
    none (sys-keep s led-refused-caller)
    (some r) (if (Bool.and (Bool.and (led-call-active (:calls s) (:owner r) (:call r))
                                     (Bool.not (led-nat-mem (:owner r) (:sealed s))))
                           (Bool.and (Bool.not (:planned r)) (led-slot-free (:cmds r) led-slot-admission)))
               (sys-disps s (led-disps-put (:disps s)
                                           (led-disp-cmds r (List.cons LedPend (LedPend.mk led-slot-admission x led-st-frozen) (:cmds r))))
                          led-committed)
               (sys-keep s led-refused-caller))))

(a/defn sys-plan [s :- Sys, d :- Nat, hold :- Nat, ps :- (List LedPend)] SysEff
  (match (led-find-disp (:disps s) d)
    none (sys-keep s led-refused-caller)
    (some r) (if (Bool.and (led-call-has (:calls s) (:owner r) (:call r))
                           (Bool.and (Bool.not (:planned r)) (led-plan-ok ps (:cmds r))))
               (SysEff.mk (List.nil LedCmd) (:sealed s) (:calls s)
                          (led-disps-put (:disps s) (led-disp-planned r (led-pends-app ps (:cmds r))))
                          (if (led-plan-hold ps) (List.cons LedPar (LedPar.mk hold (:payer r)) (:par s)) (:par s))
                          (:done s) led-committed)
               (sys-keep s led-refused-caller))))

(a/defn sys-submit-go [s :- Sys, r :- LedDisp, p :- LedPend, now :- Nat, ack :- Nat] SysEff
  (if (Nat.beq ack led-ack-none)
    (sys-disps s (led-disps-put (:disps s) (led-disp-cmds r (led-pends-st (:cmds r) (:slot p) led-st-submitted)))
               led-unreached)
    (SysEff.mk (List.cons LedCmd (LedCmd.xfer (:x p) now) (List.nil LedCmd)) (:sealed s) (:calls s)
               (led-disps-put (:disps s)
                              (led-disp-cmds r (led-pends-st (:cmds r) (:slot p)
                                                             (led-ack-st (:slot p) ack (:res (led-step (:led s) (LedCmd.xfer (:x p) now)))))))
               (:par s) (:done s) (:res (led-step (:led s) (LedCmd.xfer (:x p) now))))))

(a/defn sys-submit [s :- Sys, d :- Nat, slot :- Nat, now :- Nat, ack :- Nat] SysEff
  (match (led-find-disp (:disps s) d)
    none (sys-keep s led-refused-caller)
    (some r) (match (led-find-pend (:cmds r) slot)
               none (sys-keep s led-refused-caller)
               (some p) (if (Bool.and (led-call-has (:calls s) (:owner r) (:call r))
                                      (Bool.not (led-pend-final (led-rr r) p)))
                          (sys-submit-go s r p now ack)
                          (sys-keep s led-refused-caller)))))

(a/defn sys-settle [s :- Sys, d :- Nat] SysEff
  (match (led-find-disp (:disps s) d)
    none (sys-keep s led-refused-caller)
    (some r) (if (Bool.and (led-call-has (:calls s) (:owner r) (:call r)) (Bool.and (:planned r) (led-disp-final r)))
               (sys-disps s (led-disps-put (:disps s) (led-disp-settle r)) led-committed)
               (sys-keep s led-refused-caller))))

(a/defn sys-exit [s :- Sys, o :- Nat, c :- Nat] SysEff
  (if (led-call-has (:calls s) o c)
    (SysEff.mk (List.nil LedCmd) (:sealed s)
               (if (led-call-settled (:disps s) o c) (led-calls-drop (:calls s) o c) (led-calls-exit (:calls s) o c))
               (:disps s) (:par s) (:done s) led-committed)
    (sys-keep s led-refused-caller)))

(a/defn sys-eff [s :- Sys, c :- SysCmd] SysEff
  (match c
    (led lc) (sys-ledger s (LedEff.mk (List.cons LedCmd lc (List.nil LedCmd)) (:res (led-step (:led s) lc))) (:done s))
    (call o k) (sys-call s o k)
    (reserve d) (sys-reserve s d)
    (admit d x) (sys-admit s d x)
    (plan d hold ps) (sys-plan s d hold ps)
    (submit d slot now ack) (sys-submit s d slot now ack)
    (settle d) (sys-settle s d)
    (exit o k) (sys-exit s o k)
    (seal o) (SysEff.mk (List.nil LedCmd) (List.cons Nat o (:sealed s)) (:calls s) (:disps s) (:par s) (:done s) led-committed)
    (charge w hold u id did cost has gaveup now)
    (sys-ledger s (led-charge (:led s) w hold u id did cost has gaveup now) (:done s))
    (return-all w to rid eff now)
    (sys-ledger s (led-return-all (:led s) w to rid eff now)
                (if (led-returned? (:res (led-return-all (:led s) w to rid eff now))) (List.cons Nat w (:done s)) (:done s)))))

(a/defn sys-apply [s :- Sys, e :- SysEff] SysOut
  (SysOut.mk (Sys.mk (led-exec (:led s) (:cmds e)) (:sealed e) (:calls e) (:disps e) (:par e) (:done e)) (:res e)))

(a/defn sys-step [s :- Sys, c :- SysCmd] SysOut (sys-apply s (sys-eff s c)))

(a/defn sys-set-led [s :- Sys, l :- Led] Sys (Sys.mk l (:sealed s) (:calls s) (:disps s) (:par s) (:done s)))

(a/defn sys-init [] Sys
  (Sys.mk led-init (List.nil Nat) (List.nil LedCall) (List.nil LedDisp) (List.nil LedPar) (List.nil Nat)))

(a/defn sys-run [s :- Sys, cs :- (List SysCmd)] Sys
  (match cs nil s (cons c t) (sys-run (:sys (sys-step s c)) t)))

;; the states reachable from the installation by commands and by the environment
(a/inductive SysReach [] :in Prop :indices [s Sys]
  (init [s Sys] [e (= s sys-init)] :where [s])
  (step [s Sys] [c SysCmd] [r (SysReach s)] :where [(:sys (sys-step s c))])
  (env [s Sys] [e LedEnv] [r (SysReach s)] :where [(sys-set-led s (led-env-step (:led s) e))]))
