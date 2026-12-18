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
selection. Use the logged seed if you also need the same test order.

## Reading the dots

Kaocha prints `.` for a passing assertion, `F` for a failed assertion,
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
child slug. This retains the child for inspection through the REPL, TUI, or web
UI:

```clojure
(require '[dvergr.repl-meta-harness-test :as contract])
(require '[dvergr.orchestration.daemon :as daemon])

(contract/run-against-daemon!
 @daemon/current-daemon
 {:parent-slug "boardroom"
  :child-slug "my-meta-harness-probe"})
```
