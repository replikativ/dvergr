# Formal model of dvergr: Stage 0, the conserved-resource ledger

A machine-checked model of the resource ledger dvergr keeps through Kontor 0.1.40 (one governed
Datahike store per Room), written in [ansatz](https://github.com/replikativ/ansatz) (Lean 4's
kernel and tactics in Clojure syntax). Loading a namespace checks its proofs in the kernel; there
is no `sorry`, `admit` or axiom, and only Lean's `Init` is used. This directory is a separate
Clojure project; dvergr's own build and tests do not see it. The design is
`.internal/research/formal-model-design-final.md` (Stage 0). Stage 0a (below) is the ledger;
Stage 0b (its own section, plan in `notes/stage0b-plan.md`) is dispatch accounting and returns
above it.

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
| `led-receipt-once` | Each transfer id has at most one receipt. `led-dup` / `led-conflict-id` (transfer commands only; an allocation's replay first re-opens its wallet): a transfer whose receipt exists is a duplicate if it is the same command and a conflict otherwise, and writes nothing. `led-replay-dup`: on the ledger right after a commit, the transfer that commit carried, replayed with any clock, is a duplicate. "Any clock" is Kontor's own clock for the dates a request omits: a caller that stamps a fresh explicit date on each attempt (`forks/grant!`, `forks/return!`, the authority paths) sends another command, and its re-run is a conflict. `led-alloc-replay-dup`: on the ledger right after a committed allocation, the same allocation (`allocate-run!`'s retry) is a duplicate. |
| `led-replay-bal` | Every balance is what the receipts credited minus what they debited (for the source: its debits are what it minted). It is a sum, so the receipts' order does not matter. |
| `led-accounts` | `led-open-dup` / `led-open-conflict`: re-opening with the same purpose (and owner, if one is named) is a duplicate; another purpose or another named owner is a conflict. `led-open-new`: a committed opening adds exactly the new wallet. `led-alloc-together`: a committed Run allocation's grant has a new receipt id, carries its effective date and adds its receipt; its wallet is added with it, or already existed exactly as the allocation asserts it (and may then already hold funds from plain grants), and then no account changes. `led-alloc-live`: the allocation's grant goes into the wallet of its owner, a Run that is not terminal. It constrains the allocation command only: a plain grant or return into a terminal Run's wallet is a transfer (late credits are Stage 0b). |

Underneath them is one identity (`led-post-id`, `dvergr.formal.ledger.posting`): a committed
vector changes each balance by exactly what it credits and debits there.

Every reachable ledger also satisfies `led-inv2` (`led-reach-inv2`): an account is a wallet exactly
when it is neither the source nor the sink, which turns the sum over all accounts into wallets plus
sink. The replay identity covers the source too, which the design note's sketch leaves out.

## What is assumed (the trust boundary)

- **One ledger per route.** Every modelled write goes to one unbranched Datahike store. This is an
  assumption: the oracle checks only that each fixture's store is on the main branch (`:db`); a
  route that wrote two unbranched stores would give two fixtures and pass.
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
- **The fork route's replays are hand-built.** The `fork-route` scenario sends `grant!`'s and
  `return!`'s calls with fixed dates through `forks/ledger-store`; the real functions stamp a fresh
  `(java.util.Date.)` per call, so re-running one is a conflict (the scenario records that too).
- **Stage 0b premises** (`notes/stage0b-plan.md` §5): B1 payer authority (stage 2,
  resource.clj:303-331); the creation fence after a final return (`sys-fenced`, stage 2/3, B2);
  progress: the store eventually acknowledges and the reconcilers' retry loops keep running
  (resource.clj:506-535, 834-839), fair scheduling; fresh UUIDs for dispatch, reservation and
  admission ids; one process per wallet lock (resource.clj:220-228); a reservation wallet is
  touched only by its record's commands (`sys-resv-not-empty` shows why it is needed); the
  closure acknowledgement in the system DB (a zero-remainder return writes no receipt); provider
  cost outside B3. A charge's two transfers use one clock reading in the model (the code reads
  twice); its receipts' dates are not compared.
- **The recorder's redefinitions of dvergr.resource's private dispatch functions** (and of the
  two return functions) are test-only, as the store wrapper is.
- **Target premises**: one writer per home, taken at boot before recovery or any admission (only
  then may boot treat unclosed wallets as ownerless); P10's world join before the close (a charge
  after it is not posted: spend under-counts, a finding; conservation is unaffected). Credits
  into a sealed wallet need no premise: the seal guard refuses them.

## Stage 0b: dispatch accounting, returns, attenuation (baseline)

`dvergr.formal.ledger.sys` adds what dvergr keeps beside the ledger (resource.clj:384-797): the
records of governed model calls, each holding its ledger commands frozen in slots (reserve,
admission, hold, release, forfeit) with the caller's view of each (frozen, submitted,
acknowledged, refused); the calls their owners hold; sealed owners; the wallets dispatch
accounting opened for a payer; and the wallets whose return ran. Every ledger write is 0a's
`led-step` (a command lists the 0a commands it runs), so all of 0a holds of a 0b state
(`sys-led`). Commands: `call`, `reserve`, `admit`, `plan`, `submit` (acknowledged, lost after the
store, or failed before it), `settle`, `exit`, `seal`, `charge` (the hold first: one read,
`(min cost has)`, no retry; then the wallet at its balance at that step; `gaveup` is the eighth
retry), `return-all` (`forks/return!`, `reconcile-return!`: the positive part or nothing; it
checks no blockers, as the code checks none).

| Name | In plain words |
|---|---|
| `sys-led` | Every reachable 0b state's ledger is a reachable 0a ledger. |
| `sys-retained` | A record with a slot that is not final belongs to a call its owner still holds. |
| `sys-frozen` | A slot's command never changes once frozen; a retry resends it. |
| `sys-exit-keeps` | An exit drops a call only when every record of the call is settled. |
| `sys-charge-hold-first` | A committed fresh charge took `(min cost has)` from the hold, then `(if gaveup 0 (min (cost - drawn) wallet))` from the wallet, nothing else from either. |
| `led-subtree-flow` | B3, for any account set T without the source: what T holds plus what left it equals what entered it, per commodity (`led-subtree-bound`: with one grant as the only credit from outside, T consumed at most that grant). |
| `sys-final-stable` | Decision 7, safety: from a final state (w's return ran, no blocker, T empty), a segment that posts no credit into T from outside it leaves T empty (`sys-fenced`); `sys-submit-fenced`: with no inbound blocker, resubmitting a frozen command is fenced already. |
| `sys-late-resv`, `-inbound`, `-nested`, `-hold` | Each blocker is live: a computed trace from the installation reaches it, `return-all` runs, and afterwards w is credited (resv, inbound, nested) or the hold keeps value (hold). |
| `sys-resv-not-empty` | A settled record whose slots are all acknowledged can still leave its reservation non-empty if another command touched that wallet: the reservation's emptiness needs the premise that only its record's commands touch it. |

**Findings** (recorded from real code, `hold-strand`, `late-release`): a hold is never disposed,
what charges did not draw stays (700 of 1200 in the fixture); a fork's return is not fenced, a
release its owner's reconciler retries later lands in the returned fork wallet (3800 + 1200
stranded of 6000).

## Stage 0b target: the approved fix (`dvergr.formal.ledger.target`)

TARGET, not baseline: the `close-wallet!` design (`.internal/research/ledger-hold-return-fix.md`,
its review, and the user's decisions: one writer per home, the ledger as the seal authority, one
priced-usage function, boot forfeiting each reservation's remainder). A `Tgt` is the baseline
`Sys` plus the fence (wallets closing; process-local), the sealed wallets (recorded by the close's
own ledger transaction) and the stuck ones. Every ledger write passes the seal guard: a transfer
into a sealed wallet is refused. The base commands are the baseline's, except that a reservation
or admission against a closing or sealed wallet is refused. `close` is one guarded ledger step,
atomic with the seal: once no unsettled record pays the wallet, its hold's and reservations'
remainders go to the sink, the wallet returns its positive part (stable ids, no dates), and all
of them are sealed; a close of a sealed wallet writes nothing. `deadline` marks a close that
cannot drain stuck, records kept; `crash` drops the process-local state (boot is fence + close).
Not modelled: the frozen persisted close plan for adapters that cannot compose the transaction.
With one priced-usage function the reported spend equals the consumption legs (a code-level
decision; not modelled).

| Name | In plain words |
|---|---|
| `tgt-led` | Every reachable target ledger is a reachable 0a ledger. |
| `tgt-close-drained` | A close seals a wallet only once no unsettled record pays it. |
| `tgt-stuck-custody` | A stuck close keeps every record. |
| `tgt-sealed-no-credit` | Whatever a step does, a sealed wallet stays sealed and what it holds does not grow (the guard); `tgt-sealed-stays-empty`: a sealed wallet that held nothing holds nothing after any run. |
| `tgt-closed-flow` | B3 at closure: with the subtree empty, everything that entered it has left it (in = out). |
| `tgt-close-sealed-noop` | A close re-run on a sealed wallet writes nothing and changes nothing. |
| `tgt-findings-clean` | hold-strand and late-release replayed under the target, and a crash through boot, end with the wallet sealed and nothing in it, its reservation or its hold; the close requested while the release is pending is refused until the record settles; after the seal a grant into the wallet is refused. |

## How to run

```bash
cd formal
clojure -M:test        # loads the model (every proof is checked) and replays the fixtures
clojure -M:repl        # nREPL with the test path
```

## The oracle

`test/dvergr/formal/ledger/oracle/*.edn` are recorded fixtures; `oracle_test` replays each through
the compiled `led-step` and compares, per event, the outcome class, that Kontor's status agreed
with what the writer committed, and that a store call which committed nothing left every resource
fact of the store as it was. After each commit it compares every account's balance in every
commodity, the account set, the wallet row the commit wrote (kind, purpose, owner, name), the
receipt it wrote (kind, source, destination, vector, actor and dates; see the trust boundary for
the clock), a unit's definition as the commit left it, and that dvergr's `read-view` agreed with
Kontor's balance on the same database value. After every event it also runs the invariant's
conservation and replay parts on the model's ledger: a consistency check of the compiled
definitions, which cannot fail while `led-reach-inv` is proved. Every outcome class occurs in some
fixture; `review-cases-recorded` names the cases the fixtures must contain, `checks-bite` shows
the date, status, receipt, wallet, unit and unchanged-store checks fail on a perturbed fixture,
and `outcome_test` checks how the recorder classifies a call and computes its status flag.

The recorder (`gen/dvergr/formal/ledger/record.clj`) runs on dvergr's test classpath and changes
no production code. A Datahike listener gives the commit order and each commit's balances from its
own `db-after`; a delegating `PResourceStore` wrapper, installed through the three accessors dvergr
reaches the store by (as `with-transfer-fault` in `reservation_test.clj` does), gives each call's
route (`:resource`, `:fork`, `:authority`), intent, start instant and outcome class. A call that
commits nothing is a duplicate only by evidence: Kontor's `:duplicate` status for a transfer or
allocation, and for an opening or unit install an unchanged wallet or commodity; anything else is
recorded as unexplained and fails the oracle. Writes without a store call (a Room's installation,
tests that call Kontor on a connection) are reconstructed from their transaction. Identities
become trace-local Nats (an actor through the entity Kontor resolves it to); amounts stay exact
decimals; dates stay epoch milliseconds.

`gen/dvergr/formal/ledger/scenarios.clj` regenerates every fixture (16): six dvergr tests
(`ledger_test.clj:81`, `reservation_test.clj:93` and `:118`, `fork_lifecycle_test.clj:68`, `:97`
as a transfer prefix in four ledgers, `:202`) and seven written scenarios: vectors, receipts,
accounts, allocations (overdraft of one coordinate in a two-commodity vector, zero, negative and
empty vectors, duplicate coordinates, topology, unknown commodities, exact and different replays,
purpose and owner conflicts, a new wallet with an unknown owner, an allocation's exact replay and
replays with another vector, a missing wallet, another purpose and another owner, a terminal Run,
an existing wallet with another name and one identical to the allocation's, an allocation without
a date),
units (the same, another and a used unit's definition), actors (an audited transfer, its replay
under another spelling of the actor, without it and with another actor) and the fork route
(`dvergr.system.forks`' own store accessor: a fork wallet's grant and return, each replayed
exactly and with another payload). From the dvergr root:

```bash
clojure -Sdeps '{:aliases {:rec {:extra-paths ["formal/gen"]
                                  :main-opts ["-m" "dvergr.formal.ledger.scenarios"]}}}' \
        -M:test:rec formal/test/dvergr/formal/ledger/oracle
```

(about a minute and a half). Regenerated fixtures differ from the committed ones in their dates and
instants (real epoch milliseconds); both replay.
