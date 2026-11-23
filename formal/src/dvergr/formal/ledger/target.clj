(ns dvergr.formal.ledger.target
  "TARGET, not baseline: the fix for the two 0b findings (hold-strand, late-release), modelled
  beside the baseline (sys.clj, unchanged; its findings stand). Design:
  .internal/research/ledger-hold-return-fix-v3.md (its review -v2-review-sol.md). Where v3 leaves
  an item OPEN (§15), the model assumes v3's recommendation and says so with the item's id.

  A `Tgt` is the baseline `Sys` plus the fix's state:
  - process-local: the lease table (a finite multiset of leases per wallet: owner, funding,
    child refund edge, dispatch, scope, debit) and each wallet's phase (open, closing, sealing,
    sealed, stuck; a wallet with no entry is open, or sealed if the ledger has its seal);
  - durable (the ledger): the seals (wallet, members, refund destination), the persisted refund
    edges (child -> destination), the late-charge records and the stuck records.

  Every ledger write passes the writer-side guard: no posting names a sealed member, no account
  opens under a sealed member's id (§5.2 predicates b, c), and no refund edge points into a
  sealed wallet (predicate e). Commands:

    base c       a baseline command, guarded; new liability (a reservation or admission) only
                 while the payer is open; a charge (a debit for usage already incurred) also while
                 closing, drawing only on a reservation of its own payer (per-dispatch holds,
                 §10.3); after that it is refused with a late-charge record (OPEN-2); a plan holds
                 no pooled hold. A reservation takes a dispatch lease on its payer; its settlement
                 releases it
    fund w to    custody for a funded wallet w, refund destination `to` persisted (OPEN-1): owner
                 and funding leases on w, a child lease on `to`; refused into a sealed `to`
    release      a lease ends; the last one of a closing wallet makes it sealing
    give-up d    a settlement classified terminal (§9.1, OPEN-3): a durable stuck record first,
                 then its dispatch lease is released; the seal forfeits what its reservation holds
    close w      request-close!: open -> closing, or sealing with no lease left
    seal w       the close worker: ONE guarded ledger step, atomic with the seal, once w is
                 sealing, has no lease, all its refund children are sealed (leaves first, I5) and
                 its destination is not: every member but w (its reservations, a legacy hold)
                 gives its positive remainder to the sink, w returns its positive part, every
                 member is then zero, and the seal is written; the child lease on the destination
                 is released (the ack step). A plan the ledger refuses leaves w stuck (§9.2); a
                 sealed w answers with a duplicate
    crash        the process dies: leases, phases, calls and records go; the ledger stays
    recover w    cold start under the single-writer lock (OPEN-4, premise): a wallet with no live
                 lease and no seal goes to sealing (OPEN-9: zero wallets too)

  Not modelled: the acking phase (its steps run in the seal step), the persisted close plan for
  adapters that cannot compose the transaction, Run publication (OPEN-10), unpriced models
  (OPEN-5), first-boot migration (OPEN-7), LedgerAuthority (OPEN-8), archived ledgers (OPEN-11),
  ambiguous provenance (OPEN-12: a wallet without a refund edge returns to 0, the source, which
  the ledger refuses: stuck)."
  (:require [ansatz.core :as a]
            [dvergr.formal.ledger.state :refer :all]
            [dvergr.formal.ledger.step :refer :all]
            [dvergr.formal.ledger.sys :refer :all]
            [dvergr.formal.ledger.final :refer :all]))

(defmacro ^:private defcodes [& pairs]
  `(do ~@(for [[n v] (partition 2 pairs)] `(a/defn ~n [] ~'Nat ~v))))

(defcodes
  ;; lease kinds (§4.1); all but a debit are liability leases
  led-lk-owner 0  led-lk-funding 1  led-lk-child 2  led-lk-dispatch 3  led-lk-scope 4  led-lk-debit 5
  ;; wallet phases (§4.2)
  led-ph-open 0  led-ph-closing 1  led-ph-sealing 2  led-ph-sealed 3  led-ph-stuck 4
  ;; outcomes beyond the baseline's
  led-refused-sealed 13    ; the writer-side guard: a sealed member, or a refund edge into a seal
  led-refused-phase 14     ; the lease table: no new liability unless open
  led-stuck 15)            ; the seal's plan was refused: the wallet is stuck

(a/structure LedLease [] (w Nat) (kind Nat) (subj Nat))
(a/structure LedPhase [] (w Nat) (ph Nat))
(a/structure LedSeal [] (w Nat) (members (List Nat)) (dest Nat))
(a/structure Tgt []
  (sys Sys) (leases (List LedLease)) (phases (List LedPhase))
  (seals (List LedSeal)) (edges (List LedPar)) (late (List Nat)) (stuck (List Nat)))
(a/structure TgtOut [] (tgt Tgt) (res Nat))

(a/inductive TgtCmd []
  (base [c SysCmd])
  (fund [w Nat] [to Nat])
  (release [w Nat] [kind Nat] [subj Nat])
  (give-up [d Nat])
  (close [w Nat])
  (seal [w Nat] [now Nat])
  (crash)
  (recover [w Nat]))

;; ---------------------------------------------------------------------------
;; State

(a/defn led-sealed-w [ss :- (List LedSeal), w :- Nat] Bool
  (match ss nil false (cons s t) (Bool.or (Nat.beq (:w s) w) (led-sealed-w t w))))
(a/defn led-sealed-member [ss :- (List LedSeal), y :- Nat] Bool
  (match ss nil false (cons s t) (Bool.or (led-nat-mem y (:members s)) (led-sealed-member t y))))

(a/defn led-phase-find [ps :- (List LedPhase), w :- Nat] (Option Nat)
  (match ps nil (Option.none Nat) (cons p t) (if (Nat.beq (:w p) w) (Option.some Nat (:ph p)) (led-phase-find t w))))
(a/defn tgt-phase [t :- Tgt, w :- Nat] Nat
  (if (led-sealed-w (:seals t) w)
    led-ph-sealed
    (match (led-phase-find (:phases t) w) none led-ph-open (some p) p)))
(a/defn led-set-phase [ps :- (List LedPhase), w :- Nat, ph :- Nat] (List LedPhase)
  (List.cons LedPhase (LedPhase.mk w ph) ps))

(a/defn led-has-lease [ls :- (List LedLease), w :- Nat] Bool
  (match ls nil false (cons l t) (Bool.or (Nat.beq (:w l) w) (led-has-lease t w))))
(a/defn led-same-lease [l :- LedLease, w :- Nat, k :- Nat, s :- Nat] Bool
  (Bool.and (Nat.beq (:w l) w) (Bool.and (Nat.beq (:kind l) k) (Nat.beq (:subj l) s))))
;; release one lease (by its handle: wallet, kind, subject)
(a/defn led-drop-lease [ls :- (List LedLease), w :- Nat, k :- Nat, s :- Nat] (List LedLease)
  (match ls nil (List.nil LedLease)
         (cons l t) (if (led-same-lease l w k s) t (List.cons LedLease l (led-drop-lease t w k s)))))

;; a refund edge's destination (0, the source, when w has none: OPEN-12)
(a/defn led-dest [es :- (List LedPar), w :- Nat] Nat
  (match es nil 0 (cons e t) (if (Nat.beq (:child e) w) (:parent e) (led-dest t w))))
(a/defn led-kids [es :- (List LedPar), w :- Nat] (List Nat)
  (match es nil (List.nil Nat) (cons e t) (if (Nat.beq (:parent e) w) (List.cons Nat (:child e) (led-kids t w)) (led-kids t w))))
(a/defn led-all-sealed [ss :- (List LedSeal), ws :- (List Nat)] Bool
  (match ws nil true (cons w t) (Bool.and (led-sealed-w ss w) (led-all-sealed ss t))))

(a/defn tgt-with-sys [t :- Tgt, s :- Sys] Tgt
  (Tgt.mk s (:leases t) (:phases t) (:seals t) (:edges t) (:late t) (:stuck t)))
(a/defn tgt-with-leases [t :- Tgt, ls :- (List LedLease)] Tgt
  (Tgt.mk (:sys t) ls (:phases t) (:seals t) (:edges t) (:late t) (:stuck t)))

;; the last lease of a closing wallet released: it is sealing
(a/defn tgt-settle-phase [t :- Tgt, w :- Nat] Tgt
  (if (Bool.and (Nat.beq (tgt-phase t w) led-ph-closing) (Bool.not (led-has-lease (:leases t) w)))
    (Tgt.mk (:sys t) (:leases t) (led-set-phase (:phases t) w led-ph-sealing) (:seals t) (:edges t) (:late t) (:stuck t))
    t))
(a/defn tgt-release [t :- Tgt, w :- Nat, k :- Nat, s :- Nat] Tgt
  (tgt-settle-phase (tgt-with-leases t (led-drop-lease (:leases t) w k s)) w))

;; ---------------------------------------------------------------------------
;; The writer-side guard (§5.2 b, c): no posting names a sealed member, no account opens under one

(a/defn led-xfer-clear [ss :- (List LedSeal), x :- LedXfer] Bool
  (Bool.and (Bool.not (led-sealed-member ss (:src x))) (Bool.not (led-sealed-member ss (:dst x)))))
(a/defn led-cmd-clear [ss :- (List LedSeal), c :- LedCmd] Bool
  (match c
    (xfer x now) (led-xfer-clear ss x)
    (open w) (Bool.not (led-sealed-member ss (:id w)))
    (alloc w x) (Bool.and (Bool.not (led-sealed-member ss (:id w))) (led-xfer-clear ss x))
    (unit u d) true))
(a/defn led-cmds-clear [ss :- (List LedSeal), cs :- (List LedCmd)] Bool
  (match cs nil true (cons c t) (Bool.and (led-cmd-clear ss c) (led-cmds-clear ss t))))

;; ---------------------------------------------------------------------------
;; Base commands: the lease table's rules (§4.1, §10.3)

(a/defn led-par-kids [ps :- (List LedPar), w :- Nat] (List Nat)
  (match ps nil (List.nil Nat) (cons p t) (if (Nat.beq (:parent p) w) (List.cons Nat (:child p) (led-par-kids t w)) (led-par-kids t w))))

(a/defn led-payer-of [ds :- (List LedDisp), d :- Nat] Nat
  (match (led-find-disp ds d) none 0 (some r) (:payer r)))

(a/defn tgt-base-ok [t :- Tgt, c :- SysCmd] Bool
  (match c
    (led lc) true
    (call o k) true
    (reserve d) (Nat.beq (tgt-phase t (:payer d)) led-ph-open)
    (admit d x) (Nat.beq (tgt-phase t (led-payer-of (:disps (:sys t)) d)) led-ph-open)
    (plan d hold ps) (Bool.not (led-plan-hold ps))
    (submit d slot now ack) true
    (settle d) true
    (exit o k) true
    (seal o) true
    (charge w hold u id did cost has gaveup now)
    (Bool.and (Nat.ble (tgt-phase t w) led-ph-closing) (led-nat-mem hold (led-par-kids (:par (:sys t)) w)))
    (return-all w to rid eff now) true))

;; the lease a committed base command takes or ends
(a/defn tgt-base-leases [t :- Tgt, c :- SysCmd] Tgt
  (match c
    (led lc) t
    (call o k) t
    (reserve d) (tgt-with-leases t (List.cons LedLease (LedLease.mk (:payer d) led-lk-dispatch (:id d)) (:leases t)))
    (admit d x) t
    (plan d hold ps) t
    (submit d slot now ack) t
    (settle d) (tgt-release t (led-payer-of (:disps (:sys t)) d) led-lk-dispatch d)
    (exit o k) t
    (seal o) t
    (charge w hold u id did cost has gaveup now) t
    (return-all w to rid eff now) t))

(a/defn led-charge-id [c :- SysCmd] Nat
  (match c (led lc) 0 (call o k) 0 (reserve d) 0 (admit d x) 0 (plan d hold ps) 0 (submit d slot now ack) 0
         (settle d) 0 (exit o k) 0 (seal o) 0 (charge w hold u id did cost has gaveup now) id (return-all w to rid eff now) 0))

(a/defn tgt-base [t :- Tgt, c :- SysCmd] TgtOut
  (if (tgt-base-ok t c)
    (if (led-cmds-clear (:seals t) (:cmds (sys-eff (:sys t) c)))
      (TgtOut.mk (tgt-base-leases (tgt-with-sys t (:sys (sys-step (:sys t) c))) c) (:res (sys-step (:sys t) c)))
      (TgtOut.mk t led-refused-sealed))
    ;; a charge after the seal: refused, with a durable late-charge record (OPEN-2)
    (if (Nat.beq (led-charge-id c) 0)
      (TgtOut.mk t led-refused-phase)
      (TgtOut.mk (Tgt.mk (:sys t) (:leases t) (:phases t) (:seals t) (:edges t) (List.cons Nat (led-charge-id c) (:late t)) (:stuck t))
                 led-refused-phase))))

;; ---------------------------------------------------------------------------
;; The seal (§5): one guarded ledger step

(a/defn led-leg-id [m :- Nat] Nat (+ 2000000 m))   ; [:dvergr/reservation-sweep R], [:dvergr/hold-close W]
(a/defn led-ret-id [w :- Nat] Nat (+ 3000000 w))   ; [:dvergr/wallet-close-return W]

(a/defn led-sweep-cmds [l :- Led, ms :- (List Nat), now :- Nat] (List LedCmd)
  (match ms nil (List.nil LedCmd)
         (cons m t) (led-cmds-cat
                     (match (led-pos-vec l m (:units l))
                       nil (List.nil LedCmd)
                       (cons h r) (List.cons LedCmd (LedCmd.xfer (LedXfer.mk (led-leg-id m) led-consume m led-sink (List.cons LedCoord h r)
                                                                             0 (Option.none Nat) (Option.none Nat)) now)
                                             (List.nil LedCmd)))
                     (led-sweep-cmds l t now))))
(a/defn led-return-cmds [l :- Led, w :- Nat, to :- Nat, now :- Nat] (List LedCmd)
  (match (led-pos-vec l w (:units l))
    nil (List.nil LedCmd)
    (cons h t) (List.cons LedCmd (LedCmd.xfer (LedXfer.mk (led-ret-id w) led-return w to (List.cons LedCoord h t) 0
                                                          (Option.none Nat) (Option.none Nat)) now)
                          (List.nil LedCmd))))

(a/defn tgt-members [t :- Tgt, w :- Nat] (List Nat) (List.cons Nat w (led-par-kids (:par (:sys t)) w)))
(a/defn tgt-seal-cmds [t :- Tgt, w :- Nat, now :- Nat] (List LedCmd)
  (led-cmds-cat (led-sweep-cmds (:led (:sys t)) (led-par-kids (:par (:sys t)) w) now)
                (led-return-cmds (led-exec (:led (:sys t)) (led-sweep-cmds (:led (:sys t)) (led-par-kids (:par (:sys t)) w) now))
                                 w (led-dest (:edges t) w) now)))

;; every command committed or replayed
(a/defn led-all-ok [l :- Led, cs :- (List LedCmd)] Bool
  (match cs nil true
         (cons c t) (Bool.and (led-ok? (:res (led-step l c))) (led-all-ok (:led (led-step l c)) t))))
;; predicate (a): every member at zero in every installed unit
(a/defn led-zero-at [l :- Led, y :- Nat, us :- (List Nat)] Bool
  (match us nil true (cons u t) (Bool.and (Nat.beq ((:bal l) y u) 0) (led-zero-at l y t))))
(a/defn led-all-zero [l :- Led, ms :- (List Nat)] Bool
  (match ms nil true (cons m t) (Bool.and (led-zero-at l m (:units l)) (led-all-zero l t))))

;; ready: sealing, no lease, leaves first, an unsealed destination
(a/defn tgt-seal-ready [t :- Tgt, w :- Nat] Bool
  (Bool.and (Bool.and (Nat.beq (tgt-phase t w) led-ph-sealing) (Bool.not (led-has-lease (:leases t) w)))
            (Bool.and (led-all-sealed (:seals t) (led-kids (:edges t) w))
                      (Bool.not (led-sealed-member (:seals t) (led-dest (:edges t) w))))))
;; the plan commits: the guard passes, every leg commits, every member ends at zero
(a/defn tgt-seal-commits [t :- Tgt, w :- Nat, now :- Nat] Bool
  (Bool.and (Bool.and (led-cmds-clear (:seals t) (tgt-seal-cmds t w now))
                      (led-all-ok (:led (:sys t)) (tgt-seal-cmds t w now)))
            (led-all-zero (led-exec (:led (:sys t)) (tgt-seal-cmds t w now)) (tgt-members t w))))

(a/defn tgt-sealed-state [t :- Tgt, w :- Nat, now :- Nat] Tgt
  (tgt-release
   (Tgt.mk (sys-set-led (:sys t) (led-exec (:led (:sys t)) (tgt-seal-cmds t w now)))
           (:leases t) (led-set-phase (:phases t) w led-ph-sealed)
           (List.cons LedSeal (LedSeal.mk w (tgt-members t w) (led-dest (:edges t) w)) (:seals t))
           (:edges t) (:late t) (:stuck t))
   (led-dest (:edges t) w) led-lk-child w))

(a/defn tgt-seal [t :- Tgt, w :- Nat, now :- Nat] TgtOut
  (if (led-sealed-w (:seals t) w)
    (TgtOut.mk t led-duplicate)
    (if (tgt-seal-ready t w)
      (if (tgt-seal-commits t w now)
        (TgtOut.mk (tgt-sealed-state t w now) led-committed)
        (TgtOut.mk (Tgt.mk (:sys t) (:leases t) (led-set-phase (:phases t) w led-ph-stuck) (:seals t) (:edges t) (:late t)
                           (List.cons Nat w (:stuck t)))
                   led-stuck))
      (TgtOut.mk t led-refused-phase))))

;; ---------------------------------------------------------------------------
;; The other commands

(a/defn tgt-fund [t :- Tgt, w :- Nat, to :- Nat] TgtOut
  (if (Bool.and (Nat.beq (tgt-phase t to) led-ph-open) (Bool.not (led-sealed-member (:seals t) to)))
    (TgtOut.mk (Tgt.mk (:sys t)
                       (List.cons LedLease (LedLease.mk w led-lk-owner 0)
                         (List.cons LedLease (LedLease.mk w led-lk-funding 0)
                           (List.cons LedLease (LedLease.mk to led-lk-child w) (:leases t))))
                       (:phases t) (:seals t) (List.cons LedPar (LedPar.mk w to) (:edges t)) (:late t) (:stuck t))
               led-committed)
    (TgtOut.mk t led-refused-sealed)))

(a/defn tgt-give-up [t :- Tgt, d :- Nat] TgtOut
  (TgtOut.mk (tgt-release (Tgt.mk (:sys t) (:leases t) (:phases t) (:seals t) (:edges t) (:late t) (List.cons Nat d (:stuck t)))
                          (led-payer-of (:disps (:sys t)) d) led-lk-dispatch d)
             led-committed))

(a/defn tgt-close [t :- Tgt, w :- Nat] TgtOut
  (if (Nat.beq (tgt-phase t w) led-ph-open)
    (TgtOut.mk (tgt-settle-phase (Tgt.mk (:sys t) (:leases t) (led-set-phase (:phases t) w led-ph-closing) (:seals t) (:edges t) (:late t) (:stuck t)) w)
               led-committed)
    (TgtOut.mk t led-duplicate)))

(a/defn tgt-crash [t :- Tgt] Tgt
  (Tgt.mk (Sys.mk (:led (:sys t)) (List.nil Nat) (List.nil LedCall) (List.nil LedDisp) (:par (:sys t)) (:done (:sys t)))
          (List.nil LedLease) (List.nil LedPhase) (:seals t) (:edges t) (:late t) (:stuck t)))

(a/defn tgt-recover [t :- Tgt, w :- Nat] TgtOut
  (if (Bool.and (Bool.not (led-sealed-w (:seals t) w)) (Bool.not (led-has-lease (:leases t) w)))
    (TgtOut.mk (Tgt.mk (:sys t) (:leases t) (led-set-phase (:phases t) w led-ph-sealing) (:seals t) (:edges t) (:late t) (:stuck t))
               led-committed)
    (TgtOut.mk t led-refused-phase)))

(a/defn tgt-step [t :- Tgt, c :- TgtCmd] TgtOut
  (match c
    (base b) (tgt-base t b)
    (fund w to) (tgt-fund t w to)
    (release w k s) (TgtOut.mk (tgt-release t w k s) led-committed)
    (give-up d) (tgt-give-up t d)
    (close w) (tgt-close t w)
    (seal w now) (tgt-seal t w now)
    crash (TgtOut.mk (tgt-crash t) led-committed)
    (recover w) (tgt-recover t w)))

;; a parent waiting on a stuck child reports :blocked (§9.2)
(a/defn led-any-stuck [t :- Tgt, cs :- (List Nat)] Bool
  (match cs nil false (cons c r) (Bool.or (led-nat-mem c (:stuck t)) (led-any-stuck t r))))
(a/defn tgt-blocked [t :- Tgt, w :- Nat] Bool
  (Bool.and (Bool.not (led-sealed-w (:seals t) w)) (led-any-stuck t (led-kids (:edges t) w))))

(a/defn tgt-init [] Tgt
  (Tgt.mk sys-init (List.nil LedLease) (List.nil LedPhase) (List.nil LedSeal) (List.nil LedPar) (List.nil Nat) (List.nil Nat)))

(a/defn tgt-run [t :- Tgt, cs :- (List TgtCmd)] Tgt
  (match cs nil t (cons c r) (tgt-run (:tgt (tgt-step t c)) r)))

(a/inductive TgtReach [] :in Prop :indices [t Tgt]
  (init [t Tgt] [e (= t tgt-init)] :where [t])
  (step [t Tgt] [c TgtCmd] [r (TgtReach t)] :where [(:tgt (tgt-step t c))])
  (env [t Tgt] [e LedEnv] [r (TgtReach t)] :where [(tgt-with-sys t (sys-set-led (:sys t) (led-env-step (:led (:sys t)) e)))]))
