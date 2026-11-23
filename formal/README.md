# Formal model of dvergr: Stage 0a, the conserved-resource ledger

A machine-checked model of the resource ledger dvergr keeps through Kontor 0.1.40 (one governed
Datahike store per Room), written in [ansatz](https://github.com/replikativ/ansatz) (Lean 4's
kernel and tactics in Clojure syntax). Loading a namespace checks its proofs in the kernel; there
is no `sorry`, `admit` or axiom, and only Lean's `Init` is used. This directory is a separate
Clojure project; dvergr's own build and tests do not see it. The design is
`.internal/research/formal-model-design-final.md` (Stage 0); this is its first half (0a).

## What is modelled

A ledger (`Led`, `dvergr.formal.ledger.state`) has accounts (Kontor's source and sink, and
wallets with dvergr's purpose and owner), balances, what the source has minted, transfer
receipts, installed commodities, and the chats and Runs that can own a wallet. Four commands
(`led-step`, `dvergr.formal.ledger.step`):

- **transfer**: a vector `{commodity amount}` from a source to a destination account, of kind mint,
  grant, consume or return (Kontor's `transfer!`, dvergr's `-transfer-resources!`);
- **open**: open or re-open a wallet (dvergr's `open-account!`);
- **alloc**: open a Run's wallet and grant into it in one transaction (`-allocate-resource-wallet!`);
- **unit**: install a commodity.

Each returns the new ledger and an outcome: committed, duplicate, conflict, or a refusal (shape,
route, insufficient, unknown, exists, run, terminal). The checks run in the order Kontor and dvergr
run them; `step.clj`'s docstring lists it. `LReach` is the set of ledgers reachable from Kontor's
installation by commands (committed or refused) and by the environment (a chat or Run appears, a
Run ends).

Numbers: amounts are exact natural coefficients at one decimal scale per trace (1.0M and 1.00M
are the same coefficient; nothing is rounded). No balance is ever negative: the source account
mints instead of being debited (Kontor's source balance is `-minted`), and the only subtraction
sits behind its guard (`led-sub`), which the proofs use only as `b + y = x`.

## What is proved

Every reachable ledger satisfies `led-inv` (`led-reach-inv`, `dvergr.formal.ledger.inv`). The
headline statements (`dvergr.formal.ledger.theorems`):

| Name | In plain words |
|---|---|
| `led-conserved` | Per commodity, what all accounts hold is exactly what was minted. With `led-source-empty` (the source holds nothing) that is the wallets plus the sink. |
| `led-guarded` | A committed transfer from a wallet had, on every coordinate `(k, a)` of its vector, at least `a` of `k`, and leaves exactly `a` less. |
| `led-atomic` | Any outcome other than committed leaves the ledger as it was. `led-frame-acct`, `led-frame-com`: a committed transfer changes balances only at its source and destination, and only in its vector's commodities. |
| `led-receipt-once` | Each transfer id has at most one receipt. `led-dup` / `led-conflict-id`: a request whose receipt exists is a duplicate if it is the same command and a conflict otherwise, and writes nothing. `led-replay-dup`: the command a commit carried, replayed later with any clock, is a duplicate. |
| `led-replay-bal` | Every balance is what the receipts credited minus what they debited (for the source: its debits are what it minted). It is a sum, so the receipts' order does not matter. |
| `led-accounts` | `led-open-dup` / `led-open-conflict`: re-opening with the same purpose (and owner, if one is named) is a duplicate; another purpose or another named owner is a conflict. `led-open-new`: a committed opening adds exactly the new wallet. `led-alloc-together`: a Run allocation commits wallet and first grant together, neither existing before. `led-alloc-live`: only for an owner that is a non-terminal Run, as a grant into its wallet. |

Underneath them is one identity (`led-post-id`, `dvergr.formal.ledger.posting`): a committed
vector changes each balance by exactly what it credits and debits there.

Two of the design note's sketches are stated differently: conservation sums every account, the
source included (which holds nothing), rather than "wallets + sink"; the step that the two sums
agree (only the source and the sink are not wallets) holds by construction but is not a theorem
here. The replay identity also covers the source.

## What is assumed (the trust boundary)

- **One ledger per route.** Every modelled write goes to one unbranched Datahike store. The oracle
  checks it per fixture (each records the store it wrote and its branch, `:db` everywhere).
- **Kontor and Datahike internals** are not modelled: the gate's transaction functions, lookup-ref
  resolution and the writer are summarized by the order of checks in `step.clj`, which the fixtures
  confirm. Requests the model cannot express (a double amount, a non-UUID id, an explicit nil date)
  are outside it.
- **The environment** (chats and Runs appearing, Runs ending) is an input, not a model of the Run
  lifecycle.
- **Encoding**: a request's non-positive amount is encoded 0, which every check treats as Kontor
  treats any non-positive amount (a shape refusal when fresh, a conflict on replay).
- Out of scope (Stage 0b): reservation, hold and dispatch closure; the fork return's zero
  remainder; late credits.

## How to run

```bash
cd formal
clojure -M:test        # loads the model (every proof is checked) and replays the fixtures
clojure -M:repl        # nREPL with the test path
```

## The oracle

`test/dvergr/formal/ledger/oracle/*.edn` are recorded fixtures; `oracle_test` replays each through
the compiled `led-step` and compares, per event, the outcome class and, after each commit, every
account's balance in every commodity, the account set, the receipt's dates, and that dvergr's
`read-view` agreed with Kontor's balance on the same database value. After every event it also
evaluates the invariant's conservation and replay parts on the model's ledger. Every outcome class
occurs in some fixture.

The recorder (`gen/dvergr/formal/ledger/record.clj`) runs on dvergr's test classpath and changes
no production code. A Datahike listener gives the commit order and each commit's balances from its
own `db-after`; a delegating `PResourceStore` wrapper, installed through the three accessors dvergr
reaches the store by (as `with-transfer-fault` in `reservation_test.clj` does), gives each call's
intent and outcome class. Writes without a store call (a Room's installation, tests that call Kontor
on a connection) are reconstructed from their transaction. Identities become trace-local Nats;
amounts stay exact decimals.

`gen/dvergr/formal/ledger/scenarios.clj` regenerates every fixture: six dvergr tests
(`ledger_test.clj:81`, `reservation_test.clj:93` and `:118`, `fork_lifecycle_test.clj:68`, `:97`
as a transfer prefix, `:202`) and four written scenarios (vectors, receipts, accounts, allocations:
overdraft of one coordinate in a two-commodity vector, zero, negative and empty vectors, duplicate
coordinates, topology, unknown commodities, exact and different replays, purpose and owner
conflicts, a terminal Run, an existing wallet). From the dvergr root:

```bash
clojure -Sdeps '{:aliases {:rec {:extra-paths ["formal/gen"]
                                  :main-opts ["-m" "dvergr.formal.ledger.scenarios"]}}}' \
        -M:test:rec formal/test/dvergr/formal/ledger/oracle
```

(about a minute). Regenerated fixtures differ from the committed ones only where a request's
explicit date and the writer's clock fall in the same millisecond or not; both replay.

At the pinned dvergr revision `reservation_test.clj`'s Room lacks the `:ctx` that `make-room`
requires; the generator supplies a fresh world there and changes nothing else.
