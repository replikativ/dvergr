# Testing

The suite is one kaocha suite, `:unit` (tests.edn), over `test/` (dvergr) and
`benchmarks/test/` (the benchmark providers). `^:integration` tests (real
provider calls), `^:security-open` tests (open sandbox cases) and `^:census`
retention runs are excluded by default.

The MCP relay (`bin/dvergr-mcp`) is a babashka script, and its tests in
`dvergr.mcp.smoke-test` skip (with a note) when `bb` is not on `PATH`; CI
installs babashka 1.12.200 so they run there. Install `bb` to run them locally.

## Running tests locally

```bash
clojure -M:test                                    # everything
clojure -M:test --focus dvergr.jobs-test           # one namespace
clojure -M:test --focus dvergr.jobs-test/cancelling-a-job-settles-its-run-cancelled
clojure -M:test --focus-meta :integration          # the provider-calling tests
clojure -M:test --seed 1713321041                  # repeat a run's test order
```

Every run prints how long loading (compiling) the test namespaces took and how
long the tests ran (`dvergr.test-phases`), and the profiling plugin lists the
40 slowest namespaces and tests. Note that `--focus` filters after loading:
kaocha still compiles every test namespace first.

To run only some namespaces, the way one CI container does, put them in a file
and point the split hook at it. Only those namespaces are loaded:

```bash
.circleci/test-namespaces.sh > /tmp/all.txt
printf 'dvergr.jobs-test\ndvergr.effects-test\n' > /tmp/mine.txt
DVERGR_TEST_ALL_NAMESPACES=/tmp/all.txt DVERGR_TEST_NAMESPACES=/tmp/mine.txt clojure -M:test
```

## How CI splits the suite

The CircleCI `test` job runs with `parallelism: 3`. Each container:

1. lists every test namespace (`.circleci/test-namespaces.sh`, from the file
   names under `test/` and `benchmarks/test/`);
2. takes its share with `circleci tests split --split-by=timings
   --timings-type=classname`, which balances the shares by the namespace
   timings of earlier runs (the JUnit results each container stores);
3. runs kaocha on that share: `dvergr.test-split`, a kaocha `pre-load` hook,
   narrows the suite's `:ns-patterns` to exactly those namespaces, so a
   container compiles only what it runs.

CircleCI numbers the executions 0, 1 and 2. These numbers identify
containers for this run. A namespace can move to another container on the
next run. The hook checks the full list against Kaocha discovery, rejects
duplicates within either file and checks that each assigned name exists.
CircleCI partitions the list across containers. The hook sees only its
own assignment.

All three executions report one GitHub check, `ci/circleci: test`. Open
the failed execution and search for `FAIL in` or `ERROR in`. To replay it
at the same commit, download that execution's `test-split/all.txt` and
`test-split/mine.txt` from the job artifacts. Put them in `/tmp` and run
the last command in the example above. This reproduces the namespace
selection. To replay the order as well, append `--seed` with the number
printed after `Kaocha seed` at the start of that execution. CI uses
`--reporter kaocha.report/documentation` to print the namespace and test
name as each begins. If the job times out before the summary, the last
name helps locate where progress stopped.

## Reading the dots

Locally, Kaocha prints `.` for a passing assertion, `F` for a failed assertion,
`E` for an error and `P` for a pending report. A single test can fail
more than one assertion. Pending reports do not fail the check. They
also give no evidence that the skipped behavior works.

The `[pending]` section prints the reasons supplied to
`dvergr.test-support/skip!`. The `PENDING` lines give the full test
names. Many benchmark cases require external datasets or checkouts.
Other tests depend on tools or host facilities, and some record missing
coverage. The default metadata exclusions above are separate and do
not produce a `P`.

The benchmark tests that need upstream sources or data (tau2-bench,
BFCL, BIRD, SpreadsheetBench) skip in the `test` job. The
`upstream-test` job runs them, beside `test`: it fetches those at their
pinned revisions (`.circleci/fetch-upstream.sh`, cached by that file)
and runs the namespaces whose skip message names one of them
(`.circleci/upstream-test-namespaces.sh`) with `DVERGR_TEST_NO_SKIP` set,
so a test that still skips there fails. To run them locally, run the
script from the repository, then the same namespaces:

```bash
.circleci/fetch-upstream.sh
DVERGR_TEST_NO_SKIP=1 clojure -M:test $(.circleci/upstream-test-namespaces.sh | sed 's/^/--focus /')
```

Both jobs clone the sandbox stdlib (`.circleci/fetch-sandbox.sh`, a full
clone: geschichte does not import a shallow one) and point
`DVERGR_SANDBOX_REPO` at it. Every new room imports it as its workspace
seed; without it each room clones it from GitHub. The tests that read
the stdlib's sources then run in `test` as well.

These tests run the same on any machine. A test whose model answers are
scripted (it redefines `dvergr.model.chat/chat`) names
`dvergr.test-model/scripted-model` under the
`dvergr.test-model/with-scripted-model` fixture, not a `claude-code-*`
model: those need the `claude` CLI (the agent formats messages through
the model's provider, and the experiment runner checks the CLI runs).

CI sets `DVERGR_TEST_JUNIT=test-results/kaocha/results.xml`. The
`dvergr.test-report` hook uses Kaocha's JUnit formatter and adds a
`<skipped>` element with the reason for each pending case. Without it,
CircleCI counts these cases as successes. A failure or error in the same
case takes precedence. Set the variable locally to inspect the XML.

For a slow execution, compare the `[test-phases]` loading and running
times before reading the two profiling tables. Namespace totals include
the individual tests in the second table. Look for deliberately blocked
operations waiting out production deadlines. Bound just the expected
timeout and allow the normal completion path its full deadline.

## Writing tests that stay green

- Wait on the condition, not on a fixed time. A wait for something that must
  happen (a turn starting, a reply, a Run settling) gets a generous bound
  (llm-test's `wait-ms` is 30 s), since a passing test never waits it out
  and a cold CI JVM can be slow. A check that something does *not* happen
  watches a short window that starts after the event that would have caused
  it has settled.
- A stochastic assertion needs a stated error bound: fix the seed, or size the
  sample so the tolerance is many standard deviations (see
  `dvergr.sandbox.steer-test`).
- Process-wide registries (tools, MCP tools, channels) are shared by every
  test in the JVM. Undo only what the test changed (`dvergr.test-registries`):
  restoring a whole snapshot drops what namespaces loaded during the test
  registered, and a later test then fails depending on order.

## Laws over generated programs

Most tests check examples. `dvergr.laws.programs-test` checks laws of the
programming model over programs that test.check generates. A program is
plain data over the model's operations. `dvergr.laws.programs` generates such
programs, runs each one against a real room, and checks the laws once the
program has quiesced. When a law breaks, test.check shrinks the program to
the smallest one that still breaks it. The failure prints that program, the
violations and the seed.

| Law | What it checks |
|---|---|
| L-terminal | A Run whose result arrived is terminal (`:completed`, `:failed` or `:cancelled`). After a sibling write lands, a stale automatic addition can remain in review with reason `:parent-moved`. The trial checks its retained file, explicitly rejects it and verifies the durable rejection. At the barrier every Run and child must be merged or discarded. A merge never moves a terminal Run back. |
| L-answer (R1) | Every hire, await, cancel, ask, fan-out, race, quorum and resident step answers within 30 s. The answer is the value its program implies, or the error of the handler that threw. A request fails only when a handler it reached threw. |
| L-alive | A participant whose handler threw still replies to the next message. A resident whose step failed still answers the next step. |
| L-conserve | On a room with a ledger, every funded Run's wallet closes and the root wallet then holds what was minted. A daemon trial's fork returns its grant to the base room. A funded hire that the room can afford is admitted. |
| A2 | Once a fork settled (merged or discarded) and the wallets of its funded Runs and its grant closed, the parent's funding wallet holds what it held before the fork. |
| A3 | A settled fork's Runs stay in its parent's view, terminal. |
| A4 | A daemon fork that wrote a Run record into its own store is refused the merge (`:dvergr.room.evidence/evidence-in-settlement`) and is discarded instead. |
| A5 | A funded hire in a fork without a grant of its own inside a granted fork is refused; the program goes on unfunded there. |
| L-isolation | A discarded `:ctx` fork leaves its parent's work plane as it was: its messages other than Run facts. The evidence plane grew only by Runs whose world is the fork or a fork below it, and their Run facts ([worlds-and-forks.md](worlds-and-forks.md#two-planes-work-and-evidence)). On a daemon room, a merged fork's message and Runs reach the parent. A Run that writes a workspace file changes the room's workspace only if it merged. When two sibling forks overlap and settle one after the other, the parent's writes made between them survive: an updated value is not reverted, a retracted entity is not resurrected, and each fork's own write lands only if it merged. |
| W1–W3, W5 | Runs in a workspace ([runs.md](runs.md#runs-in-a-workspace)). A failed Run leaves its workspace as it was (W1). A completed Run fast-forwards it, and the next Run finds the session var and the file it left (W2). A hire into a workspace whose Run is active is refused (W3). Nothing of the workspace reaches its room before adoption; adoption brings its file and never its session (W5). |
| L-successor (R2) | `replace!` and `fork!` keep a resident's preference, timeout and result check unless the opts name them. The resident's configuration and its answers both follow that model. |
| C1 | A continuous resident answers every message: a reply, or a failure reply when its step threw. Checked after every step, since a continuous resident never quiesces. |
| C2 | `replace!` (also while messages are in flight) and `fork!` hand over without loss or duplication. The committed state is exactly the messages handled, each once, in order. A fork continues from its parent's state. |
| C3 | A stored resident that leaves and joins again continues from its journal and handles no message twice. |
| L-scorecard | A child experiment completes with one Scorecard entry per cell. Each entry is a verdict. A crashing candidate's verdict has `{:kind :program}` and reward 0. |
| L-quiet | After the program no Run of the room is active. Nothing was logged at `:error` except the failures the program provoked (their messages contain `law-boom`). The room's world completes once the room is closed. |

There are six properties, one per kind of program:

- **Run programs** run on three kinds of room, a fresh memory room, a fresh
  room on an in-memory Datahike store with a funded ledger, or a `:ctx` fork
  of a provisioned daemon room. A trial hires Runs from the host or through
  `clojure_eval`, one to three in one evaluation. The kinds are `:echo`,
  `:scripted`, a slow `:scripted`, a `:sci` program that returns a value,
  one that throws, one that hires children and one that writes a workspace
  file. Each Run settles `:automatic` or `:discard`, and some are funded.
  The trial cancels Runs, awaits them in a generated order, and forks the
  room, with or without a grant, to run steps in the fork before merging or
  discarding it. It also hires one to three Runs, some failing and some
  funded, one after another into an agent's default workspace, sometimes a
  second one while a slow Run is active, and then adopts or discards the
  workspace.
- **Ask programs** send asks, fan-outs, races and quorums, several at once.
  Some participants throw in `on-message` or in its task.
- **Sibling forks** are Run programs on a daemon room. Fork A, the parent
  writes, fork B, and each fork writes. The forks settle in either order,
  and the parent updates and retracts either before both settlements or
  between them.
- **Resident programs** step a resident (answering, throwing, failing its
  result check, hanging past its timeout) and call `prefer!`, `replace!` and
  `fork!` with and without overrides.
- **Continuous residents** join a continuous resident to a room, in memory
  or on a journal. A trial sends messages one at a time and in bursts, makes
  a step throw, and calls `replace!` (also amid a burst) and `fork!`. A
  stored resident also leaves and joins again. The laws are checked after
  every step.
- **Experiment programs** run a child experiment from the room's REPL. A
  candidate that crashes is among them.

The trial counts are small by default, so the namespace takes under a
minute. `DVERGR_LAW_TRIALS` scales them: the ask property runs that many
trials, and the others keep their proportion to it. `DVERGR_LAW_SEED`
replays a reported seed. Focus on the test that reported it:

```bash
clojure -M:test --focus dvergr.laws.programs-test
DVERGR_LAW_TRIALS=200 clojure -M:test --focus dvergr.laws.programs-test
DVERGR_LAW_SEED=1797589352658 clojure -M:test --focus dvergr.laws.programs-test/runs-keep-the-laws
```

At the REPL, `(gen/sample (lp/gen-run-program [:memory]))` shows programs.
`(lp/run-program! env program)` runs one and returns its observation (`env`
is `{}` unless the program is a `:daemon` one).

A law that dvergr does not keep yet is a known failure. Each one is listed
in the test namespace with its reason and a predicate over the violations
it explains. The property still runs every trial. A trial that breaks only
known failures passes. The test then reports each known failure it met as
pending, with the reason and an example program. A violation that no known
failure explains fails the test. When a fix lands, remove its entry. The
violations it explained then fail again if the fix is incomplete.

To add an operation, extend a generator and its interpreter in
`dvergr.laws.programs`. Record what the operation answered in the
observation. Check it against a law once the program has quiesced. Waits
follow the rules above: an answer gets 30 s, and a Run's record must be
settled once its result arrived (the result is published only after the
end is durable).

## The REPL meta-harness contract

Before asking an LLM to invent an agentic workflow, dvergr verifies that the
programming surface it will use can construct and observe one without a model.

The contract executes the real `clojure_eval` tool against a room-bound SCI
context and ChatContext. Sandboxed Clojure creates a persistent child room through
`dvergr.room/create!`; a second evaluation proves that the REPL definition and
room view persisted; the host then checks the shared room registry and Datahike
registry row.

Run the test directly:

```bash
clojure -M:test --focus dvergr.repl-meta-harness-test
```

Or invoke the same test fixture interactively:

```clojure
;; Start with: clojure -M:dev
(require '[dvergr.repl-meta-harness-test :as contract])

(def result (contract/run-contract!))
(:passed? result)
;; => true

(:checks result)
```

`run-contract!` uses a fresh state root under the JVM temporary directory,
disables file-driven agent autostart, stops its daemon, and restores the prior
dvergr state root. It refuses to run if a daemon is already active in the JVM.
No model provider is resolved or invoked.

To exercise an already running development daemon deliberately, use a unique
child slug. This retains the child for inspection through the REPL or MCP:

```clojure
(require '[dvergr.repl-meta-harness-test :as contract])
(require '[dvergr.orchestration.daemon :as daemon])

(contract/run-against-daemon!
 @daemon/current-daemon
 {:parent-slug "boardroom"
  :child-slug "my-meta-harness-probe"})
```
