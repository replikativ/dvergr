# Stage 0b plan: reservation, hold and dispatch closure; final return; attenuation

Design note §3 Stage 0, "Left to the follow-on". Builds on 0a at 0732027e. dvergr paths are under
`src/`, at 637a052a (= 0732027e's base). This is a plan only; nothing below is built yet.

## 1. Shape: a caller layer over 0a, no second ledger

The ledger stays 0a's `Led`; every ledger write is 0a's `led-step`, so every 0a theorem carries
over through `sys-led`. 0b adds what dvergr keeps beside the ledger: dispatch records holding
frozen commands, their owners, and which wallet owns which. New code goes in `sys.clj`, `sys_inv.clj`,
`subtree.clj` and `sys_theorems.clj`. 0a gets one new result code, `led-nothing 10` (a call that
writes nothing, as `return-all` with a zero balance does).

```clojure
;; one frozen ledger command: its slot in the record and the caller's view of it
(a/structure LedPend [] (slot Nat) (x LedXfer) (st Nat))
;;   slot: 0 reserve 1 admission 2 hold 3 release 4 forfeit
;;   st:   0 frozen 1 submitted 2 acknowledged 3 refused (Kontor's insufficient, reserve/admission only)
(a/structure LedDisp [] (id Nat) (payer Nat) (resv Nat) (hold Nat) (amt Nat)
                        (cmds (List LedPend)) (planned Bool) (settled Bool))
(a/structure LedCall [] (id Nat) (phase Nat) (disps (List LedDisp)))   ; 0 active 1 exited 2 reconciling
(a/structure LedOwner [] (id Nat) (sealed Bool) (calls (List LedCall)))
;; par: the wallet that owns a wallet (reservation and hold -> payer, Run -> parent or Room,
;; fork -> grantor), fixed when it opens; 0 = a root. done: wallets whose return-all has run.
(a/structure Sys [] (led Led) (owners (List LedOwner)) (par (=> Nat Nat)) (done (List Nat)))

(a/inductive SysCmd []
  (led [c LedCmd])                                       ; any 0a command: grants, allocation, host routes
  (call [o Nat] [c Nat])                                 ; call-with-dispatch-accounting! (refused once sealed)
  (reserve [o Nat] [c Nat] [d LedDisp])                  ; reserve!: the record (reserve frozen) is published first
  (admit [o Nat] [c Nat] [d Nat] [x LedXfer])            ; admission consume, fresh id, frozen in the record
  (plan [o Nat] [c Nat] [d Nat] [ps (List LedPend)])     ; settlement-plan: hold/release/forfeit, frozen once
  (submit [o Nat] [c Nat] [d Nat] [slot Nat] [now Nat] [ack Bool])  ; 0a xfer; ack false: lost acknowledgement
  (settle [o Nat] [c Nat] [d Nat])                       ; settled? only when every slot is final
  (exit [o Nat] [c Nat])                                 ; drop the call if all settled, else phase exited
  (seal [o Nat])                                         ; reconcile-dispatch-owner! closes admission
  (charge [w Nat] [id Nat] [draw Nat] [cost Nat] [now Nat])  ; hold first, then w at its balance at the step
  (return-all [w Nat] [to Nat] [id Nat] [eff Nat]))      ; read w; return its positive part, or write nothing
(a/inductive SysReach [] :in Prop :indices [s Sys] ...)  ; init, step, 0a's environment (born, ends)
(a/inductive Block [] (resv [d Nat]) (nested [w Nat]) (inbound [d Nat] [slot Nat]) (hold [h Nat]))
(a/defn sys-blockers [s :- Sys, w :- Nat] (List Block) ...)  ; computed over w's subtree (par*)
```

`charge` reads balances at its own step, so "another writer took meanwhile" is an interleaved
`led` step and the re-read is the step semantics (dvergr retries up to 8 times, resource.clj:898-917;
past that the charge throws, which the model gives as a refusal). `return-all` is what
`forks/return!` and `reconcile-return!` do; it checks no blockers, as the code checks none.

## 2. Headline theorems

```clojure
(a/theorem sys-led [s :- Sys] (=> (SysReach s) (LReach (:led s))))       ; all of 0a, for 0b states
;; retained ownership: a record with a slot that is not final stays in a call of its owner
(a/theorem sys-retained [s :- Sys, o :- Nat, d :- Nat]
  (=> (SysReach s) (= (sys-live s d) true) (= (sys-owned s o d) true)))
;; frozen intents: a slot's command never changes after it is frozen; a retry resends it
(a/theorem sys-frozen [s :- Sys, c :- SysCmd, d :- Nat, p :- LedPend]
  (=> (SysReach s) (= (sys-slot s d (:slot p)) (Option.some LedPend p))
      (= (Option.map LedPend LedXfer LedPend.x (sys-slot (:sys (sys-step s c)) d (:slot p)))
         (Option.some LedXfer (:x p)))))
;; caller exit vs acknowledgement: exit drops a call only when every record is settled
(a/theorem sys-exit-keeps [s :- Sys, o :- Nat, c :- Nat] ...)
;; a settled reservation is empty: reserve acked, then hold+release = amt or forfeit = amt
(a/theorem sys-resv-zero [s :- Sys, d :- LedDisp, k :- Nat]
  (=> (SysReach s) (= (sys-settled-acked s d) true) (= ((:bal (:led s)) (:resv d) k) 0)))
;; a charge consumes min(cost, hold) from the hold before anything from the wallet
(a/theorem sys-charge-hold-first [s :- Sys, w :- Nat, id :- Nat, dr :- Nat, cost :- Nat, now :- Nat] ...)
;; B3 for any account set T (no source, no sink): inside + out = in. Internal moves cancel;
;; consumption, outward returns and transfers to non-T wallets are "out", grants and mints "in".
(a/theorem led-subtree-flow [l :- Led, T :- (=> Nat Bool), k :- Nat]
  (=> (LReach l) (= (T led-source) false) (= (T led-sink) false)
      (= (+ (led-tbal l T k) (led-tout (:rcpts l) T k)) (led-tin (:rcpts l) T k))))
(a/theorem led-subtree-bound [l :- Led, T :- (=> Nat Bool), g :- LedRcpt, k :- Nat]
  (=> (LReach l) (= (T led-source) false) (= (T led-sink) false)
      (= (led-tin-rcpts (:rcpts l) T) (List.cons LedRcpt g (List.nil LedRcpt)))
      (<= (led-tconsumed (:rcpts l) T k) (led-amount (:coords (:x g)) k))))
;; decision 7, safety. Each blocker is a witness, not a measure: with one present, a credit to
;; w's subtree can still land after return-all (late credit, an explicit reachable state).
(a/theorem sys-late-credit [s :- Sys, w :- Nat, b :- Block] ...)   ; inbound/resv/nested: a credit after done
(a/theorem sys-final-stable [s :- Sys, s2 :- Sys, w :- Nat, k :- Nat]
  (=> (SysReach s) (= (sys-final s w) true) (SysFenced s s2 w) (= ((:bal (:led s2)) w k) 0)))
;; sys-final s w := w in done, its balance 0, sys-blockers s w = nil
```

`SysT` (T := par*-closure of a root) instantiates B3 with reservations, holds and nested wallets
counted while owned (par is fixed, and a returned child holds 0). Holds are drawn by `:consume`
(resource.clj:842-857), so they count as consumption. Provider cost stays outside, as the note says.
Conditional progress: for a fixed set of records, the number of non-final slots plus unsettled
records strictly drops on every successful `submit`/`settle`; eventual success is a premise.

## 3. Fixtures (recorded from real code paths)

The recorder adds caller events by redefining the private fns it observes: `append-dispatch!`,
`submit-dispatch-command!`, `settle-record!`, `complete-dispatch-call!`, `hold-dispatch-call!`,
`reconcile-dispatch-owner!`'s seal. It also logs `-resource-balance` reads, which is how a
zero-remainder `return!` becomes visible (it reads and writes nothing).
- reservation_test.clj: 94, 119, 140, 176, 201, 248, 267, 291, 365, 391, 402, 472, 502, 514,
  553, 637 (lost acks, sealed owner, refusal refund, nested calls, refused settlement, hold
  settle and draw, ambiguous outcome, replayed charge).
- authority_test.clj: 140 (grant lost ack), 234 (charge scope once), 280 (charge after another
  writer took); budget_test.clj:67 (reservations, holds, charges count once).
- fork_lifecycle_test.clj: 68 and 202 (already fixtures), now with balance reads.
- Written, through real calls; ordering is forced only by a barrier in the recorder's wrapper:
  (w1) a Run's model call in a funded fork world whose release acknowledgement is lost, the fork
  discarded (`forks/return!`), then the Run's `reconcile-dispatch-owner!`; (w2) two overlapping
  `forks/return!` (both read before either writes); (w3) a fork that spends everything, then
  returns (zero remainder); (w4) `forks/grant!` after a lost acknowledgement, re-run (conflict).

## 4. Where the code differs from the design note

1. A hold settlement is two frozen commands, not one: the cost into the hold and the rest
   released to the payer (resource.clj:653-658); only release and forfeit are single.
2. "Hold first, then re-read on a concurrent take": the re-read covers the wallet debit only
   (resource.clj:898-917). The hold draw reads once and takes `(min cost has)` without a retry
   (resource.clj:842-857). Charges to one wallet are serialized only by a process-local lock
   (resource.clj:220-228); another process taking from the hold makes the charge throw.
3. Admission ids are fresh (resource.clj:932-951), but inside a dispatch record the command is
   frozen and retried, so a retry is a duplicate, not a second admission. Outside a record it is a
   bare transfer, never retried.
4. A hold is never disposed: `reconcile-return!` returns only the Run wallet (resource.clj:506-535);
   the hold wallet keeps what charges did not draw, recorded as `:usage-consumption
   :not-established` (resource.clj:745-755). So the hold blocker is permanent in the code.
5. Late credits: a Run is fenced (await-family, seal and reconcile, then return:
   agent/program.clj:1392-1396). A fork return is not: it samples the balance
   (system/forks.clj:120-136), while a fork world's call whose settlement failed is retried by the
   owning Run's reconciler later (resource.clj:757-761, 815-839). Fixture w1 tests whether that
   order is reachable. If w1 cannot produce it, the guard goes in the README; else it is a premise
   for stage 2/3.
6. Zero remainder: `forks/return!` marks the wallet returned in process memory only
   (system/forks.clj:136); the durable closure is the system DB's fork row (`:cleaned`,
   system/forks.clj:226). No ledger fact closes it, so 0b states that gap and closes it only as
   `sys-final` over the model's `done`.

## 5. Premises (not proved here)

- B1 payer authority (stage 2): which wallet a world or host route may charge
  (resource.clj:303-331; the note's 260-288 predates the file's growth).
- The creation fence after a final return, `SysFenced` (stage 2/3, B2): no new reservation,
  allocation or grant into the subtree.
- Progress: the store eventually acknowledges and the reconcilers' retry loops keep running
  (resource.clj:506-535, 834-839); fair scheduling.
- Fresh UUIDs for dispatch, reservation and admission ids; one process per wallet lock.
- The closure acknowledgement in the system DB (fork row), and provider cost outside B3.
- Everything 0a assumes (one ledger per route, connection writes, the clock).

## 6. As built (changes from this plan)

- Slot, acknowledgement, phase and outcome codes are named constants (`sys.clj`); 0a is untouched
  (0b's extra outcomes live in `sys.clj`).
- B3 is stated for any account set T (`subtree.clj`); no `par*` is computed. `par` records only
  the wallets dispatch accounting opens for a payer.
- `sys-resv-zero` is not proved: it needs every command touching a reservation wallet to be its
  record's. `sys-resv-not-empty` is the kernel-computed counter-trace; the property is a premise.
- Decision 7: `sys-final` = return ran, no blocker, T empty. The fence (`sys-fenced`) is on the
  transfers a segment posts; `sys-submit-fenced` shows existing frozen commands meet it when no
  inbound blocker remains. Each blocker kind is shown live by a computed trace (`sys-late-*`); the
  hold witness strands value rather than receiving a credit.
- A charge's two transfers share one clock reading.
- Recorded: hold-strand, late-release (w1), 10 reservation_test cases, authority_test 234/280,
  budget_test 67, zero remainder (w3, `zero-remainder`). Not recorded: overlapping returns (w2:
  return-all is one step in the model); the grant re-run conflict (w4) is 0a's fork-route fixture.
- Also recorded: refused-reserve (Kontor's insufficient refusal of a reservation, the recorder
  taking it as an acknowledged answer). Not recorded from §3: reservation_test 291, 472, 553, 637
  and authority_test 140, so no charge failure and no `model/chat.clj` path is recorded. The
  conditional-progress measure (§2) was not built.
- `sys-final-stable` is a frame (T empty stays empty under a posting fence); the persistence of
  "no inbound blocker" under creation-fenced steps is not proved. `led-subtree-bound` bounds
  consumption by everything that entered T.
- Added on request: `target.clj` and `target_theorems.clj` / `target_invariants.clj` /
  `target_seal.clj`, the fix (design v4) as a TARGET beside the baseline, kernel-checked:
  theorems (a)-(g), and after review G1 (leases change only with a committed step; an unsettled
  record keeps its dispatch lease, an invariant), G2 (refund edges written once, ranked), G3 (a
  seal's own legs), T3 (an empty sweep at a normal close under the reservation premise).
