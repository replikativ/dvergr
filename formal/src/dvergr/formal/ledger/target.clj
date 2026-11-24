(ns dvergr.formal.ledger.target
  "TARGET, not baseline: the fix for the two 0b findings (hold-strand, late-release), modelled
  beside the baseline (sys.clj, unchanged; its findings stand). Design:
  .internal/research/ledger-hold-return-fix-v4.md (final; § refers to it).

  A `Tgt` is the baseline `Sys` plus the fix's state:
  - process-local: the lease table (a finite multiset of leases per wallet: owner, funding, child
    refund edge, dispatch, scope, debit; §5) and each wallet's phase (open, closing, sealing; a
    wallet with no entry is open, or sealed if the ledger has its seal);
  - durable (the ledger): the seals (wallet, its members at the seal, refund destination) and the
    persisted refund edges (`refund-to`, child -> destination, §4). A reservation's refund-to is
    its payer (the baseline's `par`);
  - the ledger's lifecycle (`TgtLife`, ledger-lifecycle-owner.md §1): its state (recovering, open,
    stopping, stopped); the wallets in custody (an entry, installed by `fund`, gone with a crash
    or a stop); the admitted Room roots and each recovered wallet's admitting root; the debits
    whose capped outcome was zero (durable, 7b).

  `tgt-enabled` says which steps the process takes at all: a stopped ledger only boots; recovery
  runs only while recovering; while recovering a custody request (funding, a lease, a
  reservation or admission, a debit) waits for the barrier (OPEN-2), so it is not enabled.

  Every ledger write passes the writer-side seal predicate (§4 rules 2, 3): no posting names a
  sealed member, no account opens under one, no refund edge points into a sealed wallet.
  Commands:

    base c       a baseline command, with §5's lease rules: new liability (a reservation, an
                 admission) only while its payer is open, never paid by a Room root (a wallet with
                 no refund edge, §8); a debit (a charge for usage already incurred) also while
                 closing; a plain ledger credit into a closable wallet only under its funding
                 lease. Settlement consumes (S1): a plan holds nothing (no hold slot) and a charge
                 draws on no hold; `return-all` is gone (a close replaces it, §6). The lease table
                 changes only when the step commits: a committed reservation takes a dispatch
                 lease on its payer, a committed settlement releases it. A settlement the store
                 refuses for good is never settled and keeps its lease (item 3): the wallet stays
                 closing, blocked, until a crash clears the records
    fund w to    custody for a wallet w with refund-to `to`, written once (§4 rule 3): w in no
                 edge and not `to`; `to` an existing wallet account (not the
                 source or the sink), open and unsealed. Owner and funding leases on w, a child
                 lease on `to`
    release      a caller's lease ends: owner, funding, scope, debit, admission (a child lease ends
                 with the child's seal, a dispatch lease with its settlement); the last lease of a
                 closing wallet makes it sealing
    acquire      a scope, debit or admission lease around the caller's own commands (C4): a debit
                 while open or closing, the others while open; refused otherwise; none (and
                 `led-nothing`) on a wallet without custody (a Room root, a sealed wallet)
    close w      close-wallet!: open -> closing, or sealing with no lease left
    seal w       the close worker: ONE seal transaction (§4), once w is sealing, has no lease, its
                 children are sealed (leaves first, I3) and its destination is not: each positive
                 member reservation is consumed, w returns its positive part, every member is then
                 zero and the seal is written; the parent's child lease is released (the worker's
                 in-memory step). A transaction the ledger refuses commits nothing and w stays
                 sealing (the worker backs off; no stuck state, S5). A sealed w answers with a
                 duplicate (the seal id is unique-value)
    crash        the process dies: leases, phases, calls, records and custody go; the ledger is
                 stopped and only a boot continues
    recover w    recovery, only while recovering (one writer per home, a premise): a wallet with no
                 seal, no lease and no custody goes to sealing, refunding (without an edge) to the
                 root the boot admitted; its seal then forfeits each reservation's remainder (the
                 crash rule) and returns the rest. Which wallets, and their order (leaves first,
                 the skip set's ancestors), are not modelled
    ledger to r  stopped -> recovering (boot, admitting Room root r, no custody), recovering ->
                 open, open -> stopping (no new custody: such requests are refused), stopping ->
                 stopped once no writer is live (owner, scope, debit, admission leases)

  Custody: a lease, a reservation, an admission or a debit needs its wallet in custody, or a Room
  root (which takes no lease); on an open ledger a wallet that is neither, unsealed, is refused
  with `led-refused-custody` (7a). A capped debit that debits nothing writes a zero outcome under
  its id, so its replay is a duplicate (7b).

  Not modelled: Run publication after the seal, or `:pending` after a timeout (item 10); pricing
  (§9); the legacy pooled hold and the root hold (historical, §7); first-boot logging (item 7);
  archived ledgers (item 11); the CLI entry claim."
  (:require [ansatz.core :as a]
            [dvergr.formal.ledger.state :refer :all]
            [dvergr.formal.ledger.step :refer :all]
            [dvergr.formal.ledger.sys :refer :all]
            [dvergr.formal.ledger.final :refer :all]))

(defmacro ^:private defcodes [& pairs]
  `(do ~@(for [[n v] (partition 2 pairs)] `(a/defn ~n [] ~'Nat ~v))))

(defcodes
  ;; lease kinds (§5); all but a debit are liability leases
  led-lk-owner 0  led-lk-funding 1  led-lk-child 2  led-lk-dispatch 3  led-lk-scope 4  led-lk-debit 5
  led-lk-admission 6
  ;; wallet phases (§5); sealed is the ledger's seal
  led-ph-open 0  led-ph-closing 1  led-ph-sealing 2  led-ph-sealed 3
  ;; outcomes beyond the baseline's
  led-refused-sealed 13    ; the writer-side seal predicate: a sealed member, or a refund edge into a seal
  led-refused-phase 14     ; the lease table: no new liability unless open; a seal not ready
  led-refused-custody 15   ; a lease or a reservation on a wallet that is no root and has no custody (7a)
  led-refused-stopping 16  ; the ledger is stopping: no new custody
  ;; ledger states (the lifecycle owner, ledger-lifecycle-owner.md §1)
  led-ls-recovering 0  led-ls-open 1  led-ls-stopping 2  led-ls-stopped 3)

(a/structure LedLease [] (w Nat) (kind Nat) (subj Nat))
(a/structure LedPhase [] (w Nat) (ph Nat))
(a/structure LedSeal [] (w Nat) (members (List Nat)) (dest Nat))
;; the ledger's lifecycle: its state; the wallets in custody (an entry: installed by `fund`, gone
;; with a crash or a stop); the admitted Room roots, the one admitted by the last boot, and each
;; recovered wallet's admitting root; the debits whose capped outcome was zero (durable)
(a/structure TgtLife []
  (lst Nat) (custody (List Nat)) (roots (List Nat)) (root Nat) (adm (List LedPar)) (zeros (List Nat)))
(a/structure Tgt []
  (sys Sys) (leases (List LedLease)) (phases (List LedPhase)) (seals (List LedSeal)) (edges (List LedPar))
  (life TgtLife))
(a/structure TgtOut [] (tgt Tgt) (res Nat))

(a/inductive TgtCmd []
  (base [c SysCmd])
  (fund [w Nat] [to Nat])
  (release [w Nat] [kind Nat] [subj Nat])
  (close [w Nat])
  (seal [w Nat] [now Nat])
  (crash)
  (recover [w Nat])
  (acquire [w Nat] [kind Nat] [subj Nat])
  (ledger [to Nat] [r Nat]))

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

(a/defn led-same-lease [l :- LedLease, w :- Nat, k :- Nat, s :- Nat] Bool
  (Bool.and (Nat.beq (:w l) w) (Bool.and (Nat.beq (:kind l) k) (Nat.beq (:subj l) s))))
(a/defn led-lease-mem [ls :- (List LedLease), w :- Nat, k :- Nat, s :- Nat] Bool
  (match ls nil false (cons l t) (Bool.or (led-same-lease l w k s) (led-lease-mem t w k s))))
(a/defn led-has-lease [ls :- (List LedLease), w :- Nat] Bool
  (match ls nil false (cons l t) (Bool.or (Nat.beq (:w l) w) (led-has-lease t w))))
;; release one lease (by its handle: wallet, kind, subject)
(a/defn led-drop-lease [ls :- (List LedLease), w :- Nat, k :- Nat, s :- Nat] (List LedLease)
  (match ls nil (List.nil LedLease)
         (cons l t) (if (led-same-lease l w k s) t (List.cons LedLease l (led-drop-lease t w k s)))))

;; w has a refund edge (refund-to): a closable wallet. One without is a Room root (or historical)
(a/defn led-has-edge [es :- (List LedPar), w :- Nat] Bool
  (match es nil false (cons e t) (Bool.or (Nat.beq (:child e) w) (led-has-edge t w))))
;; w appears in an edge, as child or destination
(a/defn led-node-in [es :- (List LedPar), w :- Nat] Bool
  (match es nil false (cons e t) (Bool.or (Bool.or (Nat.beq (:child e) w) (Nat.beq (:parent e) w)) (led-node-in t w))))
;; a refund edge's destination (0, the source, when w has none)
(a/defn led-dest [es :- (List LedPar), w :- Nat] Nat
  (match es nil 0 (cons e t) (if (Nat.beq (:child e) w) (:parent e) (led-dest t w))))
(a/defn led-kids [es :- (List LedPar), w :- Nat] (List Nat)
  (match es nil (List.nil Nat) (cons e t) (if (Nat.beq (:parent e) w) (List.cons Nat (:child e) (led-kids t w)) (led-kids t w))))
(a/defn led-all-sealed [ss :- (List LedSeal), ws :- (List Nat)] Bool
  (match ws nil true (cons w t) (Bool.and (led-sealed-w ss w) (led-all-sealed ss t))))

;; where w refunds: its refund edge, else (a historical wallet) the root of the Room that admitted
;; it to recovery (S4, item 12); 0 when neither is known
(a/defn tgt-dest [t :- Tgt, w :- Nat] Nat
  (if (led-has-edge (:edges t) w) (led-dest (:edges t) w) (led-dest (:adm (:life t)) w)))
(a/defn tgt-in-custody [t :- Tgt, w :- Nat] Bool
  (Bool.and (led-nat-mem w (:custody (:life t))) (Bool.not (led-sealed-w (:seals t) w))))
(a/defn tgt-root [t :- Tgt, w :- Nat] Bool (led-nat-mem w (:roots (:life t))))
(a/defn tgt-lst [t :- Tgt] Nat (:lst (:life t)))

(a/defn tgt-with-life [t :- Tgt, f :- TgtLife] Tgt
  (Tgt.mk (:sys t) (:leases t) (:phases t) (:seals t) (:edges t) f))

(a/defn tgt-with-sys [t :- Tgt, s :- Sys] Tgt
  (Tgt.mk s (:leases t) (:phases t) (:seals t) (:edges t) (:life t)))
(a/defn tgt-with-leases [t :- Tgt, ls :- (List LedLease)] Tgt
  (Tgt.mk (:sys t) ls (:phases t) (:seals t) (:edges t) (:life t)))

;; the last lease of a closing wallet released: it is sealing
(a/defn tgt-settle-phase [t :- Tgt, w :- Nat] Tgt
  (if (Bool.and (Nat.beq (tgt-phase t w) led-ph-closing) (Bool.not (led-has-lease (:leases t) w)))
    (Tgt.mk (:sys t) (:leases t) (led-set-phase (:phases t) w led-ph-sealing) (:seals t) (:edges t) (:life t))
    t))
(a/defn tgt-release [t :- Tgt, w :- Nat, k :- Nat, s :- Nat] Tgt
  (tgt-settle-phase (tgt-with-leases t (led-drop-lease (:leases t) w k s)) w))

;; ---------------------------------------------------------------------------
;; The writer-side seal predicate (§4 rule 2): no posting names a sealed member, no account opens under one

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
;; Base commands: the lease table's rules (§5), settlement consumes (S1), no root payer (§8)

(a/defn led-par-kids [ps :- (List LedPar), w :- Nat] (List Nat)
  (match ps nil (List.nil Nat) (cons p t) (if (Nat.beq (:parent p) w) (List.cons Nat (:child p) (led-par-kids t w)) (led-par-kids t w))))

(a/defn led-payer-of [ds :- (List LedDisp), d :- Nat] Nat
  (match (led-find-disp ds d) none 0 (some r) (:payer r)))

;; a plain ledger credit into a closable wallet needs its funding lease (the funding call, §5)
(a/defn led-funded [t :- Tgt, w :- Nat] Bool
  (Bool.or (Bool.not (led-has-edge (:edges t) w)) (led-lease-mem (:leases t) w led-lk-funding 0)))
(a/defn led-cmd-funded [t :- Tgt, c :- LedCmd] Bool
  (match c
    (xfer x now) (Bool.or (led-funded t (:dst x)) (led-has-rcpt (:led (:sys t)) (:id x)))
    (open w) true
    (alloc w x) (Bool.or (led-funded t (:dst x)) (led-has-rcpt (:led (:sys t)) (:id x)))
    (unit u d) true))

;; a debit adds no liability: an open ledger, or a stopping one (its drain waits for it)
(a/defn tgt-debits [t :- Tgt] Bool
  (Bool.or (Nat.beq (tgt-lst t) led-ls-open) (Nat.beq (tgt-lst t) led-ls-stopping)))

;; new liability (a reservation, an admission): an open ledger, a payer in custody (never a Room
;; root, §8), open
(a/defn tgt-liability-ok [t :- Tgt, w :- Nat] Bool
  (Bool.and (Nat.beq (tgt-lst t) led-ls-open) (Bool.and (tgt-in-custody t w) (Nat.beq (tgt-phase t w) led-ph-open))))

;; why a custody request is refused: the ledger is stopping; the wallet is no root and has no
;; custody (7a: the rework asserts); else its phase
(a/defn tgt-custody-res [t :- Tgt, w :- Nat] Nat
  (if (Nat.beq (tgt-lst t) led-ls-stopping)
    led-refused-stopping
    (if (Bool.or (tgt-root t w) (Bool.or (tgt-in-custody t w) (led-sealed-w (:seals t) w))) led-refused-phase led-refused-custody)))
(a/defn tgt-debit-res [t :- Tgt, w :- Nat] Nat
  (if (tgt-debits t)
    (if (Bool.or (tgt-root t w) (Bool.or (tgt-in-custody t w) (led-sealed-w (:seals t) w))) led-refused-phase led-refused-custody)
    led-refused-stopping))
(a/defn tgt-base-res [t :- Tgt, c :- SysCmd] Nat
  (match c
    (led lc) led-refused-phase
    (call o k) led-refused-phase
    (reserve d) (tgt-custody-res t (:payer d))
    (admit d x) (tgt-custody-res t (led-payer-of (:disps (:sys t)) d))
    (plan d hold ps) led-refused-phase
    (submit d slot now ack) led-refused-phase
    (settle d) led-refused-phase
    (exit o k) led-refused-phase
    (seal o) led-refused-phase
    (charge w hold u id did cost has gaveup now) (tgt-debit-res t w)
    (return-all w to rid eff now) led-refused-phase))

(a/defn tgt-base-ok [t :- Tgt, c :- SysCmd] Bool
  (match c
    (led lc) (led-cmd-funded t lc)
    (call o k) true
    (reserve d) (tgt-liability-ok t (:payer d))
    (admit d x) (tgt-liability-ok t (led-payer-of (:disps (:sys t)) d))
    (plan d hold ps) (Bool.not (led-plan-hold ps))
    (submit d slot now ack) true
    (settle d) true
    (exit o k) true
    (seal o) true
    (charge w hold u id did cost has gaveup now)
    (Bool.and (Bool.and (Nat.beq has 0) (tgt-debits t))
              (Bool.or (tgt-root t w) (Bool.and (tgt-in-custody t w) (Nat.ble (tgt-phase t w) led-ph-closing))))
    ;; forks/return! and reconcile-return! are gone: a close request replaces them (§6)
    (return-all w to rid eff now) false))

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

;; the lease table changes only with a committed step
(a/defn tgt-lease-commit [t :- Tgt, c :- SysCmd, o :- SysOut] Tgt
  (if (Nat.beq (:res o) led-committed) (tgt-base-leases (tgt-with-sys t (:sys o)) c) (tgt-with-sys t (:sys o))))

;; 7b: a capped debit that found nothing writes a stable zero outcome under its id (a committed
;; charge that left no receipt), so its replay is a duplicate and never debits later
(a/defn tgt-charge-id [c :- SysCmd] Nat
  (match c (led lc) 0 (call o k) 0 (reserve d) 0 (admit d x) 0 (plan d hold ps) 0 (submit d slot now ack) 0
         (settle d) 0 (exit o k) 0 (seal o) 0 (charge w hold u id did cost has gaveup now) id (return-all w to rid eff now) 0))
(a/defn tgt-is-charge [c :- SysCmd] Bool
  (match c (led lc) false (call o k) false (reserve d) false (admit d x) false (plan d hold ps) false
         (submit d slot now ack) false (settle d) false (exit o k) false (seal o) false
         (charge w hold u id did cost has gaveup now) true (return-all w to rid eff now) false))
(a/defn tgt-zero-outcome [c :- SysCmd, o :- SysOut] Bool
  (Bool.and (Bool.and (tgt-is-charge c) (Nat.beq (:res o) led-committed))
            (Bool.not (led-has-rcpt (:led (:sys o)) (tgt-charge-id c)))))
(a/defn life-zero [f :- TgtLife, id :- Nat] TgtLife
  (TgtLife.mk (:lst f) (:custody f) (:roots f) (:root f) (:adm f) (List.cons Nat id (:zeros f))))
(a/defn tgt-zero-mark [t :- Tgt, c :- SysCmd, o :- SysOut] Tgt
  (if (tgt-zero-outcome c o) (tgt-with-life t (life-zero (:life t) (tgt-charge-id c))) t))
(a/defn tgt-base-commit [t :- Tgt, c :- SysCmd, o :- SysOut] Tgt
  (tgt-zero-mark (tgt-lease-commit t c o) c o))
(a/defn tgt-charge-replayed [t :- Tgt, c :- SysCmd] Bool
  (Bool.and (tgt-is-charge c) (led-nat-mem (tgt-charge-id c) (:zeros (:life t)))))

(a/defn tgt-base [t :- Tgt, c :- SysCmd] TgtOut
  (if (tgt-charge-replayed t c)
    (TgtOut.mk t led-duplicate)
    (if (tgt-base-ok t c)
      (if (led-cmds-clear (:seals t) (:cmds (sys-eff (:sys t) c)))
        (TgtOut.mk (tgt-base-commit t c (sys-step (:sys t) c)) (:res (sys-step (:sys t) c)))
        (TgtOut.mk t led-refused-sealed))
      ;; a charge after the seal is refused and logged, never rerouted (item 2)
      (TgtOut.mk t (tgt-base-res t c)))))

;; ---------------------------------------------------------------------------
;; The seal transaction (§4)

(a/defn led-leg-id [m :- Nat] Nat (+ 2000000 m))   ; [:dvergr/reservation-sweep R]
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
                                 w (tgt-dest t w) now)))

;; every command committed or replayed
(a/defn led-all-ok [l :- Led, cs :- (List LedCmd)] Bool
  (match cs nil true
         (cons c t) (Bool.and (led-ok? (:res (led-step l c))) (led-all-ok (:led (led-step l c)) t))))
;; §4 rule 1: every member at zero in every installed unit
(a/defn led-zero-at [l :- Led, y :- Nat, us :- (List Nat)] Bool
  (match us nil true (cons u t) (Bool.and (Nat.beq ((:bal l) y u) 0) (led-zero-at l y t))))
(a/defn led-all-zero [l :- Led, ms :- (List Nat)] Bool
  (match ms nil true (cons m t) (Bool.and (led-zero-at l m (:units l)) (led-all-zero l t))))

;; ready: sealing, no lease, leaves first, an unsealed destination
(a/defn tgt-seal-ready [t :- Tgt, w :- Nat] Bool
  (Bool.and (Bool.and (Nat.beq (tgt-phase t w) led-ph-sealing) (Bool.not (led-has-lease (:leases t) w)))
            (Bool.and (led-all-sealed (:seals t) (led-kids (:edges t) w))
                      (Bool.not (led-sealed-member (:seals t) (tgt-dest t w))))))
;; the plan commits: the guard passes, every leg commits, every member ends at zero
(a/defn tgt-seal-commits [t :- Tgt, w :- Nat, now :- Nat] Bool
  (Bool.and (Bool.and (led-cmds-clear (:seals t) (tgt-seal-cmds t w now))
                      (led-all-ok (:led (:sys t)) (tgt-seal-cmds t w now)))
            (led-all-zero (led-exec (:led (:sys t)) (tgt-seal-cmds t w now)) (tgt-members t w))))

(a/defn tgt-sealed-state [t :- Tgt, w :- Nat, now :- Nat] Tgt
  (tgt-release
   (Tgt.mk (sys-set-led (:sys t) (led-exec (:led (:sys t)) (tgt-seal-cmds t w now)))
           (:leases t) (led-set-phase (:phases t) w led-ph-sealed)
           (List.cons LedSeal (LedSeal.mk w (tgt-members t w) (tgt-dest t w)) (:seals t))
           (:edges t) (:life t))
   (tgt-dest t w) led-lk-child w))

(a/defn tgt-seal [t :- Tgt, w :- Nat, now :- Nat] TgtOut
  (if (led-sealed-w (:seals t) w)
    (TgtOut.mk t led-duplicate)
    (if (tgt-seal-ready t w)
      (if (tgt-seal-commits t w now)
        (TgtOut.mk (tgt-sealed-state t w now) led-committed)
        ;; the ledger refuses the transaction: nothing commits, w stays sealing (S5)
        (TgtOut.mk t led-refused-sealed))
      (TgtOut.mk t led-refused-phase))))

;; ---------------------------------------------------------------------------
;; The other commands

;; refund-to is written with a new account, once (§4 rule 3), to a wallet that exists before it
;; (the lifecycle rework's decision on finding 5), open and unsealed: an account that is not the
;; source or the sink
(a/defn tgt-fund-to-ok [t :- Tgt, to :- Nat] Bool
  (Bool.and (Bool.and (Bool.and (Nat.beq (tgt-phase t to) led-ph-open) (Bool.not (led-sealed-member (:seals t) to)))
                      (Bool.and (led-has-acct (:led (:sys t)) to) (Nat.blt led-sink to)))
            ;; an open ledger; the destination a root or a wallet in custody (7a)
            (Bool.and (Nat.beq (tgt-lst t) led-ls-open) (Bool.or (tgt-root t to) (tgt-in-custody t to)))))
;; ... and w is in no edge (so its refund edge is written once) and not its own destination; its
;; account may exist already (a wallet opened before its allocation: `open!` takes its custody)
(a/defn tgt-fund-ok [t :- Tgt, w :- Nat, to :- Nat] Bool
  (Bool.and (tgt-fund-to-ok t to)
            (Bool.and (Bool.not (Nat.beq w to)) (Bool.not (led-node-in (:edges t) w)))))

(a/defn life-custody [f :- TgtLife, w :- Nat] TgtLife
  (TgtLife.mk (:lst f) (List.cons Nat w (:custody f)) (:roots f) (:root f) (:adm f) (:zeros f)))
(a/defn tgt-fund-res [t :- Tgt, to :- Nat] Nat
  (if (led-sealed-member (:seals t) to) led-refused-sealed (tgt-custody-res t to)))

(a/defn tgt-fund [t :- Tgt, w :- Nat, to :- Nat] TgtOut
  (if (tgt-fund-ok t w to)
    (TgtOut.mk (Tgt.mk (:sys t)
                       (List.cons LedLease (LedLease.mk w led-lk-owner 0)
                         (List.cons LedLease (LedLease.mk w led-lk-funding 0)
                           (List.cons LedLease (LedLease.mk to led-lk-child w) (:leases t))))
                       (:phases t) (:seals t) (List.cons LedPar (LedPar.mk w to) (:edges t))
                       (life-custody (:life t) w))
               led-committed)
    (TgtOut.mk t (tgt-fund-res t to))))

(a/defn tgt-close [t :- Tgt, w :- Nat] TgtOut
  (if (Nat.beq (tgt-phase t w) led-ph-open)
    (TgtOut.mk (tgt-settle-phase (Tgt.mk (:sys t) (:leases t) (led-set-phase (:phases t) w led-ph-closing) (:seals t) (:edges t) (:life t)) w)
               led-committed)
    (TgtOut.mk t led-duplicate)))

(a/defn life-stopped [f :- TgtLife] TgtLife
  (TgtLife.mk led-ls-stopped (List.nil Nat) (:roots f) (:root f) (:adm f) (:zeros f)))
;; the process's custody is gone (a crash, or a stopped ledger): records, calls, leases, phases and
;; custody; the ledger stays, and only a boot continues
(a/defn tgt-crash [t :- Tgt] Tgt
  (Tgt.mk (Sys.mk (:led (:sys t)) (List.nil Nat) (List.nil LedCall) (List.nil LedDisp) (:par (:sys t)) (:done (:sys t)))
          (List.nil LedLease) (List.nil LedPhase) (:seals t) (:edges t) (life-stopped (:life t))))

;; recovery (only while :recovering): a wallet with no seal, no lease and no custody is selected;
;; it refunds, when it has no edge, to the root of the Room that admitted this recovery
(a/defn tgt-recover-ok [t :- Tgt, w :- Nat] Bool
  (Bool.and (Bool.and (Bool.not (led-sealed-w (:seals t) w)) (Bool.not (led-has-lease (:leases t) w)))
            (Bool.not (led-nat-mem w (:custody (:life t))))))
(a/defn life-adm [f :- TgtLife, w :- Nat] TgtLife
  (TgtLife.mk (:lst f) (:custody f) (:roots f) (:root f) (List.cons LedPar (LedPar.mk w (:root f)) (:adm f)) (:zeros f)))
(a/defn tgt-recovered [t :- Tgt, w :- Nat] Tgt
  (Tgt.mk (:sys t) (:leases t) (led-set-phase (:phases t) w led-ph-sealing) (:seals t) (:edges t) (life-adm (:life t) w)))
(a/defn tgt-recover [t :- Tgt, w :- Nat] TgtOut
  (if (tgt-recover-ok t w) (TgtOut.mk (tgt-recovered t w) led-committed) (TgtOut.mk t led-refused-phase)))

;; the ledger's transitions: boot (stopped -> recovering, admitting Room root r), recovery done
;; (-> open), drain (-> stopping), stop (-> stopped, once no writer is live: an owner, scope,
;; debit or admission lease; the dispatch settlement and funding replayers are stoppable, OPEN-1)
(a/defn led-live [ls :- (List LedLease)] Bool
  (match ls nil false
         (cons l t) (Bool.or (Bool.or (Bool.or (Nat.beq (:kind l) led-lk-owner) (Nat.beq (:kind l) led-lk-scope))
                                      (Bool.or (Nat.beq (:kind l) led-lk-debit) (Nat.beq (:kind l) led-lk-admission)))
                             (led-live t))))
(a/defn life-to [f :- TgtLife, to :- Nat, r :- Nat] TgtLife
  (if (Nat.beq to led-ls-recovering)
    (TgtLife.mk to (List.nil Nat) (List.cons Nat r (:roots f)) r (:adm f) (:zeros f))
    (TgtLife.mk to (:custody f) (if (Nat.beq to led-ls-open) (List.cons Nat r (:roots f)) (:roots f)) (:root f) (:adm f) (:zeros f))))
(a/defn tgt-ledger [t :- Tgt, to :- Nat, r :- Nat] TgtOut
  (if (Nat.beq to led-ls-stopped)
    (if (led-live (:leases t)) (TgtOut.mk t led-refused-phase) (TgtOut.mk (tgt-crash t) led-committed))
    (TgtOut.mk (tgt-with-life t (life-to (:life t) to r)) led-committed)))

;; a caller releases only its owner or funding lease; a child lease ends with the child's seal, a
;; dispatch lease with its record's committed settlement
;; (owner, funding, scope, debit, admission: every kind but a child's and a dispatch's)
(a/defn tgt-release-ok [k :- Nat] Bool (Bool.not (Bool.or (Nat.beq k led-lk-child) (Nat.beq k led-lk-dispatch))))

;; a lease a caller takes around its own commands (§5, C4): a scope, a debit, an admission. A
;; debit is granted while open or closing, the others while open; a wallet without custody (no
;; refund edge: a Room root) or sealed takes no lease, and its command goes on without one
(a/defn tgt-acquire-kind [k :- Nat] Bool
  (Bool.or (Nat.beq k led-lk-scope) (Bool.or (Nat.beq k led-lk-debit) (Nat.beq k led-lk-admission))))
(a/defn tgt-granted [t :- Tgt, w :- Nat, k :- Nat] Bool
  (if (Nat.beq k led-lk-debit) (Nat.ble (tgt-phase t w) led-ph-closing) (Nat.beq (tgt-phase t w) led-ph-open)))
(a/defn tgt-lease-lst [t :- Tgt, k :- Nat] Bool
  (if (Nat.beq k led-lk-debit) (tgt-debits t) (Nat.beq (tgt-lst t) led-ls-open)))
(a/defn tgt-acquire-ok [t :- Tgt, w :- Nat, k :- Nat] Bool
  (Bool.and (Bool.and (tgt-acquire-kind k) (tgt-lease-lst t k))
            (Bool.and (tgt-in-custody t w) (tgt-granted t w k))))
;; a root takes no lease (its command goes on); a sealed wallet refuses; 7a: an unsealed wallet that
;; is no root and has no custody is refused (the rework asserts); a stopping ledger takes no custody
(a/defn tgt-acquire-res [t :- Tgt, w :- Nat, k :- Nat] Nat
  (if (Bool.not (tgt-acquire-kind k))
    led-refused-phase
    (if (Bool.not (tgt-lease-lst t k))
      led-refused-stopping
      (if (tgt-root t w)
        led-nothing
        (if (led-sealed-w (:seals t) w) led-refused-sealed (tgt-custody-res t w))))))
(a/defn tgt-acquire [t :- Tgt, w :- Nat, k :- Nat, s :- Nat] TgtOut
  (if (tgt-acquire-ok t w k)
    (TgtOut.mk (tgt-with-leases t (List.cons LedLease (LedLease.mk w k s) (:leases t))) led-committed)
    (TgtOut.mk t (tgt-acquire-res t w k))))

(a/defn tgt-step [t :- Tgt, c :- TgtCmd] TgtOut
  (match c
    (base b) (tgt-base t b)
    (fund w to) (tgt-fund t w to)
    (release w k s) (if (tgt-release-ok k) (TgtOut.mk (tgt-release t w k s) led-committed) (TgtOut.mk t led-refused-phase))
    (close w) (tgt-close t w)
    (seal w now) (tgt-seal t w now)
    crash (TgtOut.mk (tgt-crash t) led-committed)
    (recover w) (tgt-recover t w)
    (acquire w k s) (tgt-acquire t w k s)
    (ledger to r) (tgt-ledger t to r)))

;; which steps the process takes at all (the rest of the model refuses what it takes and refuses):
;; a stopped ledger only boots; recovery runs only while recovering; while recovering a custody
;; request (an allocation or funding, a lease, a reservation or admission, a debit) waits for the
;; barrier (OPEN-2): it is not enabled; the ledger moves stopped -> recovering -> open ->
;; stopping -> stopped, and a crash goes to stopped from anywhere
(a/defn tgt-custody-request [c :- TgtCmd] Bool
  (match c
    (base b) (match b (led lc) false (call o k) false (reserve d) true (admit d x) true (plan d hold ps) false
                    (submit d slot now ack) false (settle d) false (exit o k) false (seal o) false
                    (charge w hold u id did cost has gaveup now) true (return-all w to rid eff now) false)
    (fund w to) true
    (release w k s) false
    (close w) false
    (seal w now) false
    crash false
    (recover w) false
    (acquire w k s) true
    (ledger to r) false))
(a/defn tgt-transition-ok [from :- Nat, to :- Nat] Bool
  (Bool.or (Bool.or (Bool.and (Nat.beq from led-ls-stopped) (Nat.beq to led-ls-recovering))
                    (Bool.and (Nat.beq from led-ls-recovering) (Nat.beq to led-ls-open)))
           (Bool.or (Bool.or (Bool.and (Nat.beq from led-ls-open) (Nat.beq to led-ls-stopping))
                             ;; another Room admitted on an open ledger: its root
                             (Bool.and (Nat.beq from led-ls-open) (Nat.beq to led-ls-open)))
                    (Bool.and (Nat.beq from led-ls-stopping) (Nat.beq to led-ls-stopped)))))
(a/defn tgt-ledger-write [c :- TgtCmd] Bool
  (match c
    (base b) (match b (led lc) true (call o k) false (reserve d) false (admit d x) false (plan d hold ps) false
                    (submit d slot now ack) false (settle d) false (exit o k) false (seal o) false
                    (charge w hold u id did cost has gaveup now) false (return-all w to rid eff now) false)
    (fund w to) false (release w k s) false (close w) false (seal w now) false crash false
    (recover w) false (acquire w k s) false (ledger to r) false))
;; every other command: not on a stopped ledger (a plain ledger write, which needs no custody,
;; excepted: a Room's installation before its admission), and no custody request while recovering
(a/defn tgt-enabled-other [t :- Tgt, c :- TgtCmd] Bool
  (Bool.and (Bool.or (Bool.not (Nat.beq (tgt-lst t) led-ls-stopped)) (tgt-ledger-write c))
            (Bool.not (Bool.and (Nat.beq (tgt-lst t) led-ls-recovering) (tgt-custody-request c)))))

(a/defn tgt-enabled [t :- Tgt, c :- TgtCmd] Bool
  (match c
    (base b) (tgt-enabled-other t c)
    (fund w to) (tgt-enabled-other t c)
    (release w k s) (tgt-enabled-other t c)
    (close w) (tgt-enabled-other t c)
    (seal w now) (tgt-enabled-other t c)
    crash true
    (recover w) (Nat.beq (tgt-lst t) led-ls-recovering)
    (acquire w k s) (tgt-enabled-other t c)
    (ledger to r) (tgt-transition-ok (tgt-lst t) to)))

;; decision 7: a closing wallet waits on its leases; the dispatch lease of a settlement the store
;; refuses for good (item 3) keeps it there until a reboot
(a/defn tgt-blocked [t :- Tgt, w :- Nat] Bool
  (Bool.and (Nat.beq (tgt-phase t w) led-ph-closing) (led-has-lease (:leases t) w)))

;; a ledger not yet admitted: stopped, so a boot comes first
(a/defn tgt-init [] Tgt
  (Tgt.mk sys-init (List.nil LedLease) (List.nil LedPhase) (List.nil LedSeal) (List.nil LedPar)
          (TgtLife.mk led-ls-stopped (List.nil Nat) (List.nil Nat) 0 (List.nil LedPar) (List.nil Nat))))

(a/defn tgt-run [t :- Tgt, cs :- (List TgtCmd)] Tgt
  (match cs nil t (cons c r) (tgt-run (:tgt (tgt-step t c)) r)))

(a/inductive TgtReach [] :in Prop :indices [t Tgt]
  (init [t Tgt] [e (= t tgt-init)] :where [t])
  (step [t Tgt] [c TgtCmd] [en (= (tgt-enabled t c) true)] [r (TgtReach t)] :where [(:tgt (tgt-step t c))])
  (env [t Tgt] [e LedEnv] [r (TgtReach t)] :where [(tgt-with-sys t (sys-set-led (:sys t) (led-env-step (:led (:sys t)) e)))]))
