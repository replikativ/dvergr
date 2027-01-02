# Formal model of dvergr: Stage 0, the conserved-resource ledger

A machine-checked model of the resource ledger dvergr keeps through Kontor 0.1.40 (one governed
Datahike store per Room), written in [ansatz](https://github.com/replikativ/ansatz) (Lean 4's
kernel and tactics in Clojure syntax). Loading a namespace checks its proofs in the kernel.
The model has no project-local axioms or admitted proofs. It inherits `Classical.choice`,
`Quot.sound` and `propext` from Lean's `Init`.

The guarantees are safety properties of the model under the premises below. Reachable
ledgers conserve each commodity, and a wallet sealed under the target's preconditions
stays empty. The separate Clojure project checks those proofs and replays recorded fixtures.

### Not covered

- Authority to choose a payer or perform an effect.
- Exactly-once accounting for a provider dispatch, including charges above the reservation.
- Completion of the full boot recovery plan or eventual sealing of closing wallets.
- Oracle blind spots, including store identity, unrecorded writes and missing receipt or
  lifecycle evidence.

## What is modelled

A ledger (`Led`, `dvergr.formal.ledger.state`) has accounts (Kontor's source and sink, and
wallets with dvergr's purpose, owner and name), balances, what the source has minted, transfer
receipts, installed commodities with their definitions (name and precision), and the chats and
Runs that can own a wallet. Four commands
(`led-step`, `dvergr.formal.ledger.step`):

- **transfer**: a vector `{commodity amount}` from a source to a destination account, of kind mint,
  grant, consume or return (Kontor's `transfer!`, dvergr's `-transfer-resources!`);
- **open**: open or re-open a wallet (dvergr's `open-account!`);
- **alloc**: open a Run's wallet and grant into it in one transaction (`-allocate-resource-wallet!`).
  It builds the transfer with Kontor's pure `transfer-tx-data`, which has no clock: a request
  without an effective date is refused, and the posted date defaults to the effective date. A
  wallet that already exists exactly as the allocation asserts it (kind, purpose, name, and owner
  if one is named) does not stop it: Datahike re-asserts it as a no-op and the grant commits; any
  other existing wallet is immutable history (exists);
- **unit**: install a commodity (Kontor's `install-unit!`, an upsert of its name and precision):
  the same definition is a duplicate, another one is written while no receipt uses the commodity
  and refused (exists) once one does.

Each returns the new ledger and an outcome: committed, duplicate, conflict, or a refusal (shape,
route, insufficient, unknown, exists, run, terminal). The checks run in the order Kontor and dvergr
run them; `step.clj`'s docstring lists it. `LReach` is the set of ledgers reachable from Kontor's
installation by commands (committed or refused) and by the environment (a chat or Run appears, a
Run ends).

Numbers: amounts are exact natural coefficients at one decimal scale per trace (1.0M and 1.00M
are the same coefficient; nothing is rounded). No balance is ever negative: the source account
mints instead of being debited (Kontor's source balance is `-minted`), and the only subtraction
sits behind its guard (`led-sub`), which the proofs use only as `b + y = x`. Dates are Nats (epoch
milliseconds in the fixtures); a transfer's dates the request omits come from the writer's clock
`now`, an input of the transfer command.

## What is proved

Every reachable ledger satisfies `led-inv` (`led-reach-inv`, `dvergr.formal.ledger.inv`). The
headline statements (`dvergr.formal.ledger.theorems`):

| Name | In plain words |
|---|---|
| `led-conserved` | Per commodity, the wallets plus the sink hold exactly what was minted (`led-conserved-wallets`; `led-conserved` sums every account, and `led-source-empty`: the source holds nothing). |
| `led-guarded` | A committed transfer from a wallet had, on every coordinate `(k, a)` of its vector, at least `a` of `k`, and leaves exactly `a` less. |
| `led-atomic` | Any outcome other than committed leaves the ledger as it was. `led-frame-acct`, `led-frame-com`: a committed transfer changes balances only at its source and destination, and only in its vector's commodities. |
| `led-receipt-once` | Each transfer id has at most one receipt. `led-dup` / `led-conflict-id` (transfer commands only; an allocation's replay first re-opens its wallet): a transfer whose receipt exists is a duplicate if it is the same command and a conflict otherwise, and writes nothing. `led-replay-dup`: on the ledger right after a commit, the transfer that commit carried, replayed with any clock, is a duplicate. "Any clock" is Kontor's own clock for the dates a request omits: changing an explicit date on a retry sends another command and yields a conflict. `led-alloc-replay-dup`: on the ledger right after a committed allocation, the same allocation (`allocate-run!`'s retry) is a duplicate. |
| `led-replay-bal` | Every balance is what the receipts credited minus what they debited (for the source: its debits are what it minted). It is a sum, so the receipts' order does not matter. |
| `led-accounts` | `led-open-dup` / `led-open-conflict`: re-opening with the same purpose (and owner, if one is named) is a duplicate; another purpose or another named owner is a conflict. `led-open-new`: a committed opening adds exactly the new wallet. `led-alloc-together`: a committed Run allocation's grant has a new receipt id, carries its effective date and adds its receipt; its wallet is added with it, or already existed exactly as the allocation asserts it (and may then already hold funds from plain grants), and then no account changes. `led-alloc-live`: the allocation's grant goes into the wallet of its owner, a Run that is not terminal. It constrains the allocation command only: a plain grant or return into a terminal Run's wallet is a transfer (late credits are Stage 0b). |

Underneath them is one identity (`led-post-id`, `dvergr.formal.ledger.posting`): a committed
vector changes each balance by exactly what it credits and debits there.

Every reachable ledger also satisfies `led-inv2` (`led-reach-inv2`): an account is a wallet exactly
when it is neither the source nor the sink, which turns the sum over all accounts into wallets plus
sink. The replay identity also covers the source.

## What is assumed (the trust boundary)

- **One ledger per route.** Every modelled write goes to one unbranched Datahike store. This is an
  premise of the model. The pre-fix fixture test checks the main-branch tag (`:db`).
  Replay follows individual store traces and does not check route or store identity.
- **Kontor and Datahike internals** are not modelled: the gate's transaction functions, lookup-ref
  resolution and the writer are summarized by the order of checks in `step.clj`, which the fixtures
  confirm except where `step.clj` says a branch is read from the code only. Requests the model cannot express (a double amount, a non-UUID id, an explicit nil date)
  are outside it.
- **The environment** (chats and Runs appearing, Runs ending) is an input, not a model of the Run
  lifecycle.
- **The clock.** Kontor's `transfer!` reads its clock just before it writes; the model takes that
  reading as the input `now`. The oracle checks the recorded reading against independent bounds
  (it lies between the call's start and the commit's Datahike transaction instant, and a transfer's
  two generated dates are one reading) and then uses it as `now`, so every receipt date compares
  exactly. The reading is not the transaction instant itself (it is a few milliseconds earlier).
- **Identities and definitions** are trace-local Nats: an actor is the entity Kontor resolves it
  to (an actor that resolves to nothing is outside the model: a fresh transfer naming one is
  refused by Datahike); a wallet's name is Kontor's `(or name (str id))`; a unit's definition is
  its name and precision. Kontor's gate comparing an existing wallet with the one an allocation
  asserts is summarized by `led-acct-same`: a wallet's path and type follow from its id, and its
  active flag is assumed true (dvergr never deactivates a wallet; on a deactivated one Kontor would
  refuse what the model matches).
- **Writes on the connection** (the Room's installation, a test's direct Kontor calls) have no store
  call to classify: the oracle replays them as committed commands and checks only that the model
  commits them too.
- **Encoding**: a request's non-positive amount is encoded 0, which every check treats as Kontor
  treats any non-positive amount (a shape refusal when fresh, a conflict on replay).
- **The fork route's replays are hand-built.** The `fork-route` scenario sends grant and return
  payloads with two explicit dates through `forks/ledger-store` to exercise duplicates and
  conflicts. Fresh dates reflect the historical implementation. Current `grant!` deliberately
  omits the date, and current `return!` requests a wallet close.
- **Dispatch settlement.** The recording store exposes individual commands. Stage 0b therefore
  exercises the fallback with an acknowledgement per transfer. The Datahike store can commit a
  reservation's consume and return with its note in one transaction. That implementation exposes
  only the endpoints of these steps. The model does not prove the atomic grouping or note identity.
  The reservation tests check co-publication, lost acknowledgement, replay and conflicts against
  Datahike directly.
- **Stage 0b premises** include B1 payer authority (stage 2,
  resource.clj:303-331); the creation fence after a final return (`sys-fenced`, stage 2/3, B2);
  progress: the store eventually acknowledges and the reconcilers' retry loops keep running
  (resource.clj:506-535, 834-839), fair scheduling; fresh UUIDs for dispatch, reservation and
  admission ids; one process per wallet lock (resource.clj:220-228); reservation emptiness
  (T3): a settled record's plan sums to its reserve, as `settlement-plan` makes it (the model's
  `plan` does not constrain amounts), and only its record's commands touch its reservation wallet
  (`sys-resv-not-empty` shows the second is needed; `led-resv-premise` states both, as a balance equation
  for the second); the closure acknowledgement in the system DB (a zero-remainder return writes
  no receipt); provider cost outside B3. A charge's two transfers use one clock reading in the
  model (the code reads twice); the draw's receipt dates are not compared.
- **The recorder's redefinitions of dvergr.resource's private dispatch functions** (and of the
  two return functions) are test-only, as the store wrapper is.
- **Return-all is one step in the model.** The code samples the wallet, then transfers; two
  overlapping returns of one wallet (both sample before either writes) are not representable,
  and are absent from the fixtures. The second would conflict on its fresh date.

## Stage 0b: dispatch accounting, returns, attenuation (baseline)

`dvergr.formal.ledger.sys` adds what dvergr keeps beside the ledger (resource.clj:384-797): the
records of governed model calls, each holding its ledger commands frozen in slots (reserve,
admission, hold, release, forfeit) with the caller's view of each (frozen, submitted,
acknowledged, refused); the calls their owners hold; sealed owners; the wallets dispatch
accounting opened for a payer; and the wallets whose return ran. Every ledger write is 0a's
`led-step` (a command lists the 0a commands it runs), so all of 0a holds of a 0b state
(`sys-led`). Commands: `call`, `reserve`, `admit`, `plan`, `submit` (acknowledged, lost after the
store, or failed before it), `settle`, `exit`, `seal`, `charge` (the hold first: one read,
`(min cost has)`, no retry; then the wallet at its balance at that step; `gaveup`: the charge
threw after its draw, at the eighth retry or earlier when the wallet's balance did not shrink, as
on a store failure or a conflict), `return-all` (`forks/return!`, `reconcile-return!`: the positive part or nothing; it
checks no blockers, as the code checks none).

| Name | In plain words |
|---|---|
| `sys-led` | Every reachable 0b state's ledger is a reachable 0a ledger. |
| `sys-retained` | A record with a slot that is not final belongs to a call its owner still holds. |
| `sys-frozen` | A slot's command never changes once frozen; a retry resends it. |
| `sys-exit-keeps` | An exit drops a call only when every record of the call is settled. |
| `sys-charge-hold-first` | A committed fresh charge took `(min cost has)` from the hold, then `(if gaveup 0 (min (cost - drawn) wallet))` from the wallet, nothing else from either. |
| `led-subtree-flow` | B3, for any account set T without the source: what T holds plus what left it equals what entered it, per commodity (`led-subtree-bound`: T consumed at most what entered it, however many receipts brought it). |
| `sys-final-stable` | A frame: from a state where T is empty, a segment that posts no credit into T from outside it (`sys-fenced`, a fence on postings, not on creation) leaves T empty. Of a final state (w's return ran, no blocker, T empty) it uses only that T is empty. `sys-submit-fenced`: in one state with no inbound blocker, resubmitting a frozen command is fenced. That no inbound blocker persists, so that only new creations need fencing, is not proved. |
| `sys-late-resv`, `-inbound`, `-nested`, `-hold` | Each blocker is live: a computed trace from the installation reaches it, `return-all` runs, and afterwards w is credited (resv, inbound, nested) or the hold keeps value (hold). |
| `sys-resv-not-empty` | A settled record whose slots are all acknowledged can still leave its reservation non-empty if another command touched that wallet: reservation emptiness needs the premise that only its record's commands touch it. A plan whose amounts do not sum to the reserve does the same, so it needs that premise too (T3). |

**Findings** (recorded from real code, `hold-strand`, `late-release`): a hold is never disposed,
what charges did not draw stays (700 of 1200 in the fixture); a fork's return is not fenced, a
release its owner's reconciler retries later lands in the returned fork wallet (3800 + 1200
stranded of 6000).

Baseline limit (review B4): `admit` is refused after the owner's seal; the code
(`admit-model-dispatch!`) checks neither the seal nor the call, and an active call can admit
after its owner was sealed. No theorem depends on it; the model under-approximates there.

## Stage 0b target: the fix (design v4)

`dvergr.formal.ledger.target` models the fix for the two findings beside the baseline (which is
unchanged, findings included). The theorems are in `target_theorems`, `target_invariants` and
`target_seal`. A `Tgt` is a `Sys` plus
the process-local lease table and wallet phases (open, closing, sealing) and, in the ledger, the
seals and the refund edges (`refund-to`; a reservation's is its payer).

- Settlement consumes `min(bound, cost)` at once (S1): the target has no hold, plans hold
  nothing, charges draw on no hold. `return-all` is gone (a close replaces it, §6).
- Leases change only with a committed step: a committed reservation takes a dispatch lease on its
  payer, a committed settlement releases it. A caller releases only its owner or funding lease; a
  child lease ends with the child's seal. New liability goes only to an open payer in custody
  (not a Room root); a debit also while closing, and on a stopping ledger. A plain ledger credit
  into a closable wallet needs its funding lease, unless it replays a committed one. The last
  lease of a closing wallet makes it sealing.
- `fund` writes a refund edge once: the wallet is in no edge (its account may exist already: a
  wallet opened before its allocation) and not its own destination, which must be an existing
  wallet, a root or in custody, open and unsealed (§4 rule 3; finding 5).
- A seal is one transaction once the wallet is sealing, has no lease, its children are sealed and
  its destination is not: each positive member reservation is consumed, the wallet returns its
  positive part, every member then reads zero and the seal is written. A refused transaction
  commits nothing and the wallet stays sealing (no stuck state, S5). Every ledger write passes the
  writer-side seal predicate (no posting into a sealed member, no account under one, no refund
  edge into a sealed wallet).
- A settlement the store refuses for good is never settled, so it keeps its dispatch lease (item
  3) and its wallet stays closing (blocked, decision 7) until a crash clears the records;
  recovery then seals the wallet, forfeiting its reservations' remainder.
- The ledger's lifecycle (ledger-lifecycle-owner.md): stopped -> recovering (a boot admitting a
  Room root) -> open -> stopping -> stopped; a crash goes to stopped. A step is taken only when
  enabled (`tgt-enabled`, a premise of `TgtReach.step`): a stopped ledger only boots (plain
  ledger writes excepted, such as a Room's installation before its admission), recovery runs only
  while recovering, and a custody request waits while recovering (OPEN-2). Another Room admitted
  on an open ledger adds its root. A stopping ledger refuses new custody other than debits
  (`led-refused-stopping`) and continues releases, closes and seals.
- Custody is a per-wallet set, separate from refund edges: `fund` installs it, a crash or a
  stop clears it. A lease, reservation, admission or debit needs custody or a Room root; on an
  open ledger an unsealed wallet that has neither is refused (`led-refused-custody`, 7a).
- A capped debit that debits nothing writes a stable zero outcome under its id (7b).
- A historical wallet (no refund edge) refunds to the root of the Room that admitted its
  recovery (S4).

| Name | In plain words |
|---|---|
| `tgt-led` | Every reachable target ledger is a reachable 0a ledger. |
| `tgt-sealed-untouched` | (a) Whatever a step does, a sealed member's balance is unchanged and it stays sealed (the seal predicate plus the writer-side check). |
| `tgt-seal-no-lease` | (b) A seal commits only with no lease on the wallet. |
| `tgt-seal-flow` | (c) B3 at the seal, inside = 0: per installed unit, everything that entered the members from outside has left them. `tgt-seal-legs`: the seal's own transfers are consumes into the sink or the wallet's return to its destination (its refund edge, or the admitting root). That every earlier transfer out of the members was a return or a consume is not claimed (a grant to a child leaves them too). |
| `tgt-seal-replay` | (d) A seal of a sealed wallet is a duplicate and changes nothing (the seal id is unique-value). |
| `tgt-fund-sealed`, `tgt-child-blocks` | (f) A refund edge into a sealed wallet is refused; a child's refund lease blocks its parent's seal. |
| `tgt-recover-seals` | (g) A wallet recovery selects (no seal, no lease, no custody), its children sealed and its destination (its edge, or the admitting root) open, is sealed by one seal whose transaction commits (one wallet). |
| `tgt-fence-reach`, `tgt-recovery-no-custody`, `tgt-recovery-seals-no-custody` | Finding 4: every reachable state is fenced: while the ledger recovers or is stopped no wallet is in custody, so recovery never seals a wallet in custody. |
| `tgt-no-custody-refused` | 7a: on an open ledger a scope, debit or admission lease on an unsealed wallet that is no root and has no custody is refused with its own outcome. |
| `tgt-charge-replay`, `tgt-charge-records` | 7b: a charge's commit that committed leaves its outcome (a receipt, or a zero outcome under its id); once it has one, replaying the charge moves no value. |
| `tgt-unsettled-leased` | G1: in every reachable state, a record that is not settled holds its dispatch lease on its payer; `tgt-unsettled-blocks`: so the payer's seal cannot commit. |
| `tgt-edges-ranked`, `led-edge-rank` | G2: the refund edges of every reachable state are fresh; along an edge the depth drops by one, so they have no cycle. |
| `tgt-sweep-noop` | T3: a committed seal at a normal close (each member reservation's record, paid by the wallet, still on record) sweeps nothing, under the reservation premise. |
| `tgt-g1-refused-settle` | On the late-release trace, a settle the caller layer refuses keeps the lease: the seal is refused, the wallet is blocked, the reservation keeps its 50 and the frozen release still commits. Before the fix (commit 8376de2e, `tgt-g1-hole`) the seal committed and consumed the 50. |
| `tgt-traces` | (e, f, g) Computed traces, every step enabled (each starts by booting and opening the ledger): hold-strand and late-release end with the wallet sealed and it, its reservation and the nested wallet at zero; late-release's seal waits on the dispatch lease (the wallet is blocked); a settlement refused for good blocks it until a reboot, after which it is sealed and empty; a nested parent's seal waits on its child; after the seal a refund edge or a grant into the wallet is refused; a historical wallet recovered by a boot that admits root 2 is sealed and returns to 2; a lease or a reservation on a wallet without custody is refused (7a). |

Target premises: one writer per home (I5, the home lock); one close worker per ledger; progress
(the store eventually commits a seal whose predicate holds: `tgt-recover-seals` takes the commit
as a premise); fresh ids (a seal's legs use fixed ids, `led-leg-id` and `led-ret-id`, that no
other command takes).

Known limits (review G4–G8 and others), with no proof:
- I6 "paid once" and S1's capped excess debit (`[:dvergr/settle-excess id]`) are not modelled: a
  target charge can still charge usage a settlement paid.
- The target enables `recover` only in `:recovering`. It blocks custody requests in that
  phase and allows some other steps, including plain ledger writes. Recovery is per wallet and
  sweeps that wallet's reservations. The model also allows sealing an empty Room root.
- The recovery theorem assumes a successful eligible seal. Full recovery before admission
  and eventual sealing after the last lease ends are outside its guarantee.
- A record's dispatch lease is on its money payer only; v4 leases each distinct payer wallet of
  the record (an admission paid elsewhere).
- G7 (no target oracle) is covered: the 33 post-fix recordings replay through the target (the
  oracle, below).
- A historical wallet closed through a close request (not recovery) refunds, in the code, to the
  root of the Room that requested its close; the model knows only recovery's admitting root.
  After the recovery barrier no unsealed historical wallet remains, so the path is not reached;
  no recording has a historical wallet (recovery's destination was checked against the code:
  `recovery-plan` sends one to the admitting Room's root, as the model's `tgt-dest`).
- A replayed `allocate-run!` resumes custody without a funding call (`resume-wallet!`); the
  model's `fund` refuses an existing account, so that path diverges.
- Recovery is per wallet: which wallets recovery selects (its skip set, and the ancestors of a
  skipped wallet) and their order (leaves first) are not modelled; that a recovery seals every
  wallet is not proved.
- One admitting root per boot; a ledger shared by several admitted Rooms has them all in its
  roots, and a historical wallet refunds to the root that admitted the recovery that recovered it.
- The baseline's `charge` (pre-fix) has no zero outcome, as the code before the fix had none.
- Not modelled: Run publication after the seal, or with `:pending` after a timeout (item 10);
  pricing (§9); the legacy pooled and root holds (historical); first-boot logging and archived
  ledgers; the CLI entry claim.

## How to run

```bash
cd formal
clojure -M:test        # loads the model (every proof is checked) and replays the fixtures
clojure -M:repl        # nREPL with the test path
```

## The oracle

Fixtures live in two directories:

| Directory | Recorded on | Replays against |
|---|---|---|
| `oracle/pre-fix/` (33) | dvergr before the ledger fix (637a052a / 0732027e); history, kept as recorded, including the findings `hold-strand` and `late-release` | the baseline model |
| `oracle/post-fix/` (33) | `fix/ledger-hold-and-return` at f5369eb0 (harness head f1076db4; each fixture's `:recorded-on`) | the target model, and the baseline with the fix's own lease events skipped |

`oracle.clj` is one replay engine parameterised by the model step (`baseline`: `sys-step`;
`target`: `tgt-step`, whose `base` command wraps the baseline step). The target also replays the
fix's own events: custody (`open-wallet!` as `fund`), leases around a caller's commands
(`acquire`, `release`), close requests, seal attempts, a crash, recovery. After each it compares
the process's lease table and wallet phases with the model's; for a seal, the outcome, the
transfers of the seal's transaction against the model's legs, that they are only consumes into
the sink and the return to the refund destination (`led-legs-ok`), and that destination; for a
new account, its refund edge (where the model has one: wallets opened through the store directly,
outside custody, carry edges the target does not track). A recording on the fix carries its
ledger's admission (`:ledger` events: boot, recovery, open, drain, stop), so the target starts
stopped and each step must be enabled (`tgt-enabled`); a capped debit's zero outcome is checked
against the ledger marker the charge wrote. The 8 pre-fix fixtures without caller-layer events
replay through the target too (admitted and open from the start).

`the-fix-check` replays the five fix checks through the target and requires, in its final state,
every closable wallet sealed and nothing in it or its reservations, each by its path: hold-strand
consumes its cost with no hold account; late-release's seal waits on the dispatch lease until the
settlement; nested seals the child first, refunding to the parent; refused-for-good keeps the
lease until the crash, then recovery forfeits and seals; zero-remainder seals with nothing to
return. `refused-allocations-release-their-funding`: a definitively refused allocation is
attempted once and releases its funding lease (f5369eb0), and no post-fix fixture ends holding a
funding lease. The pre-fix fixtures still show both bugs (`stage0b-cases-recorded`).

Post-fix recordings (mapping from the pre-fix ones):

| Pre-fix | On the fix |
|---|---|
| ledger-view, reservation-settlement-lost-ack, reservation-reserve-lost-ack, rt-owner-unwind, rt-admission-ack-loss, rt-refusal-refund, rt-nested-calls, rt-refused-settlement, rt-ambiguous, rt-refused-dispatch, at-charge-scope, at-charge-race, fork-grant-return, fork-budgets, fork-daemon-stop, neg-vectors, neg-receipts, units, actors, refused-reserve | kept (re-recorded; the fork tests' returns are now seals) |
| neg-accounts, neg-allocations, fork-route | kept, with `:refund-to` (the Room root) on their :run/:world/:reservation wallets, which the fix requires; fork-route's return under a local stable id (`forks/return-transfer-id` is gone) |
| rt-answer-hold-draw, bt-reservations-holds | rewritten: the answer consumes its cost (`reservation_test` the-answer-settles-its-reservation-by-consuming-its-cost), budget_test actual-reservations-settlements-and-charges-count-once |
| hold-strand, late-release, zero-remainder | rewritten as `-fixed`: the Run (fork) closes; the seal returns what is left; late-release's seal waits on the dispatch lease |
| rt-draw-every-hold, rt-replayed-charge | retired: their subject, the pooled hold's draw, is gone (C1) |
| none | new: `nested-fixed` (a parent seals after its child refunded), `refused-for-good-fixed` (the lease is kept until a restart; recovery forfeits the reservation and seals) |

The recorder (test-only redefinitions, as for Stage 0b) logs the fix's own layer from
`dvergr.resource.lifecycle` (`open-wallet!`, `acquire-lease!`/`release-lease!` for scope, debit
and admission leases, `close-wallet!`/`request-close!`/`close-gen!`, `attempt-seal!` and
`drop-gen!`, `admit!`/`recovered!`/`drain!`), `dvergr.resource.seal` (`seal!`, `recover!`,
recovery's batched seals) and the test support's `restart!`, each with the lease table right
after it, all under one lock; a seal is logged before its waiters wake. Dispatch accounting is
hooked in `dvergr.resource.dispatch`. The store wrapper delegates the fix's markers (`-mark!`).

`oracle_test` replays the recorded ledger commands and compares their outcome classes. For
transfers and allocations it also checks whether the reported Kontor status agrees with the
observed commit. For a wrapped call that commits nothing, it checks the recorded before and
after resource snapshot unless a recorded commit overlaps the call.

For recognized ordinary commits it compares the recorded account set and balances by commodity,
the read-view check, unit definitions for installs, and any supplied wallet row and refund edge
when applicable. When a receipt is present, replay compares kind, source, destination, vector,
actor and dates subject to the clock premise above. Dispatch events take effect at the last
nested store call. Replay checks the committed receipt count, the applicable per-call status,
unchanged-store, read-view and receipt checks, and the balance snapshot at the final nested
transfer or allocation commit. The model shares the draw's clock with its debit, so the draw's
dates are excluded from that receipt comparison.

Dispatch reservations now use the same store method as Run grants. The oracle
interprets a reservation inside a frozen submit as an open followed immediately
by the submit at one serialization point. It discards the tentative open on
refusal, retains the acknowledgement state, and checks the wallet, refund edge
and receipt together. A retry reopens the same wallet as a duplicate. The
posting clock comes from submission, as for an ordinary transfer. Historical
traces with a separate open still replay. This is a refinement checked by
trace replay. The machine-checked `LedCmd.alloc` remains the Run command.

Target replay also checks enabledness, supplied custody-scoped lease and phase snapshots,
recorded seal legs by kind, endpoints and vector, supplied refund destinations, and zero
markers for modeled capped charges. Replay checks conservation and receipt-derived balances
on the resulting model ledger. `review-cases-recorded` specifies required fixture cases and
`checks-bite` exercises differences in perturbed evidence.

The recorder (`gen/dvergr/formal/ledger/record.clj`) runs on dvergr's test classpath and changes
no production code. A Datahike listener gives the commit order and each commit's balances from its
own `db-after`; a delegating `PResourceStore` wrapper, installed through the two accessors dvergr
reaches the store by (as `with-transfer-fault` in `reservation_test.clj` does), gives each call's
route (`:resource`, `:fork`), intent, start instant and outcome class. A call that
commits nothing is a duplicate only by evidence: Kontor's `:duplicate` status for a transfer or
allocation, and for an opening or unit install an unchanged wallet or commodity; anything else is
recorded as unexplained and fails the oracle. Writes without a store call (a Room's installation,
tests that call Kontor on a connection) are reconstructed from their transaction. Identities
become trace-local Nats (an actor through the entity Kontor resolves it to); amounts stay exact
decimals; dates stay epoch milliseconds.

`gen/dvergr/formal/ledger/scenarios.clj` now records the post-fix fixtures (17 dvergr tests on the
fix and 13 written scenarios: 33 fixtures, fork-budgets in four ledgers). Its earlier version
recorded the pre-fix fixtures (33): 19 dvergr tests
(`ledger_test.clj:81`; `reservation_test.clj:93`, `:118`, `:140`, `:176`, `:201`, `:248`,
`:267`, `:365`, `:391`, `:402`, `:502`, `:514`; `fork_lifecycle_test.clj:68`, `:97` as a transfer
prefix in four ledgers, `:202`; `authority_test.clj:234`, `:280`; `budget_test.clj:67`) and 11
written scenarios: vectors, receipts, accounts, allocations (overdraft of one coordinate in a
two-commodity vector, zero, negative and empty vectors, duplicate coordinates, topology, unknown
commodities, exact and different replays, purpose and owner conflicts, a new wallet with an
unknown owner, an allocation's exact replay and replays with another vector, a missing wallet,
another purpose and another owner, a terminal Run, an existing wallet with another name and one
identical to the allocation's, an allocation without a date), units (the same, another and a used
unit's definition), actors (an audited transfer, its replay under another spelling of the actor,
without it and with another actor), the fork route (`dvergr.system.forks`' own store accessor: a
fork wallet's grant and return, each replayed exactly and with another payload), and the Stage 0b
cases hold-strand, late-release, zero-remainder and refused-reserve (Kontor refuses a reservation
for insufficient balance; the recorder takes that refusal as an acknowledged answer).

Cases absent from the historical recordings include `reservation_test.clj:291`, `:472`, `:553`, `:637` and
`authority_test.clj:140`. So no charge failure is recorded (every `:charge` has `:gaveup false`;
`:637`'s first case, a failed draw before the store, has no outcome in the model's charge and
would need `has = 0, gaveup = true`), and no fixture goes through `model/chat.clj` (`:553`): the
streaming path's double settlement is representable but untested. Conditional progress is outside the model.

From the dvergr root:

```bash
clojure -Sdeps '{:aliases {:rec {:extra-paths ["formal/gen"]
                                  :main-opts ["-m" "dvergr.formal.ledger.scenarios"]}}}' \
        -M:test:rec formal/test/dvergr/formal/ledger/oracle/post-fix
```

(about a minute and a half). Regenerated fixtures differ from the committed ones in their dates and
instants (real epoch milliseconds); both replay.

## Room delivery

The [delivery model](src/dvergr/formal/room/delivery.clj) covers one logical
operation of the [programmable rooms proposal](../doc/room-programs.md).
The existing ledger proves conservation of actual model accounts per
commodity. This separate, smaller machine asks whether an operation can
consume its admission more than once across handoffs and statistical copies.

Start with a natural-number budget at the manager, an empty worker and no
claim, answer or publication. An authorized manager can transfer a funded
amount. The first permitted, matching request with sufficient funds costs
one unit and sets a durable claim. Only matching evidence after a claim can
set the answer flag. Only a current publication with an answer can set the
publication flag. Handoff returns the worker's remainder, retaining the
operation record. A successor needs a new transfer for fresh work.
Resampling changes no account. The successor label and number of copies
are arbitrary inputs that do not confer authority.

| Kernel statements | Guarantee |
|---|---|
| `room-step-accounts` | One step preserves manager + worker + spent and spent + unclaimed right. The latter starts at one. |
| `room-step-ordered` | Publication implies an answer, and an answer implies a claim. One step preserves this ordering. |
| `room-trace`, `room-safe` | Induction over every finite event list preserves these invariants. From any starting budget the total equals that budget and spent is at most one. |
| `room-replay`, `room-refusal`, `room-no-evidence` | A new request after a claim, a denied or conflicting request, stale publication and publication without evidence leave the state unchanged. |
| `room-no-overdraft`, `room-handoff-unfunded` | An excessive transfer has no effect. A successor cannot spend directly after handoff. |

The model assumes one serialized host record per immutable operation,
correct permission, matching and freshness inputs, and quiescence before
handoff. It abstracts away the store and provider. A publication flag
records evidence of publication, without counting physical sends. There
is no proof of pointer or digest identity, exactly-once external execution,
multi-writer fencing, eventual progress or refinement to Dvergr. A missing
answer can remain unresolved forever. The trajectory model below covers
the separate question of shared event history.

Run the [tests](test/dvergr/formal/room/delivery_test.clj) from `formal/`.
They check theorem registration and execute a trace with denied requests,
lost evidence, review, replacement, resampling and duplicate delivery.

~~~bash
clojure -M:test -n dvergr.formal.ledger.theorems-test \
  -n dvergr.formal.agent.trajectory-test -n dvergr.formal.room.delivery-test
~~~

## Trajectory observations and event accounting

`dvergr.formal.agent.trajectory` models a binary fork from one causal parent.
The parent contributes one shared prefix log and one immutable capture. The
capture maps keys to optional opaque observation values. Each child starts
with that capture and an empty local event log. A pure read returns a value
and the same branch. An extension adds one local event and supplies the
branch's next observation layer.

Events are trace-local natural numbers representing receipt or charge
identities. Accounting counts occurrences across the prefix and both local
logs, with one contribution from the prefix. It does not deduplicate logs.
The proofs are parametric in the capture, query key, and event histories.

| Theorem | Guarantee |
|---|---|
| `traj-children-see-capture` | For every key at the fork, each child's observation is the captured value, including an absent value. |
| `traj-read-preserves-branch` | A pure read returns the current observation and preserves the whole branch, including its local event log. |
| `traj-prefix-accounted`, `traj-prefix-once` | If an identity occurs zero times in both local logs, its accounted count is its prefix count. If the prefix contains that identity exactly once, the accounted count is one. |
| `traj-left-extension-frame`, `traj-right-extension-frame` | An extension preserves the shared prefix and the entire sibling branch. |
| `traj-sibling-extensions-commute` | Applying a left extension and a right extension with fixed inputs in either order gives the same fork. |
| `traj-fresh-left-event-once`, `traj-fresh-right-event-once` | An identity whose accounted count is zero before a local extension has count one afterward. |
| `traj-left-extension-preserves-other-count`, `traj-right-extension-preserves-other-count` | An extension with a different identity leaves the queried identity's count unchanged. |

The proofs assume the caller assigns event identities consistently across
the prefix and the children and meets the stated ownership and freshness
conditions. They treat the capture and later observation layers as inputs.
The model covers one binary fork. Runtime integration is tested separately,
including how persisted trajectories are selected, captured, and attributed.
The theorems make no claims about provider behavior or inference correctness.

Run `clojure -M:test -n dvergr.formal.agent.trajectory-test` from `formal/`
to check these proofs independently of the ledger fixtures.

To compare a coding benchmark enumeration with the executable model,
generate the report from the dvergr root and validate it from `formal/`.

```bash
clojure -M:repair-bench -e "(require '[dvergr.benchmarks.coding-foerster :as coding]) (spit \"/tmp/coding-enumeration.edn\" (pr-str (coding/run!))) (shutdown-agents)"
cd formal
clojure -M -m dvergr.formal.agent.trajectory-report /tmp/coding-enumeration.edn
```

The validator checks the two reported causal links against the durable Run
links and matches each branch's recorded input against the parent's capture
using the compiled read. It maps the three certified Attempt receipt IDs to
trace-local natural numbers and uses the compiled accounting function to
require one occurrence of each. This check uses the evidence in the report
and covers certified Attempt receipts.
