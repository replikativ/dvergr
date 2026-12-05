# What does it mean to sample a coding trajectory?

Suppose a model edits a price calculation and runs its examples. The result is
plausible, but rounding fails at a boundary. We want to stop *there*, show that
result to two continuations, and let each try a repair. The first model call,
the edit, and the test happened once. Both continuations know their results.
Each new edit changes only the workspace belonging to its continuation.

Three libraries answer different questions about this example. Spindel owns
the running computation, suspension, scheduling and the lifetime of a world.
Dvergr gives a computation a workspace, tools, a budget and a durable record.
Foerster decides how to sample and weight possible continuations. Here is the
contract at their boundary, including which parts the current systems implement.

## An execution and a path

Write a prefix as $h=(x_0,a_1,o_1,\ldots,a_t,o_t)$. It contains an initial
task, actions (patches, test choices, model responses), and observations
(tool results or diagnostics). A working implementation may retain an
immutable reference to a large observation. Its contents have to stay
available for the lifetime of every continuation that can read it.

At a branch point the host captures enough state $s$ for the next step. A
workspace origin includes its committed tree, index and working files. Code
also needs the relevant conversation prefix, execution position and tool
configuration. A staged file can differ from both its committed and working
versions. A new shell session may need its working directory explicitly
established. A model call or file writer in flight has to exit or reach a
supported suspension point before its effects can become part of the capture.

The operational rules for the coding experiment are small.

| Operation | Observable behavior |
|---|---|
| Advance once | Read $s$, draw or choose an action, execute it in its owning world, and append the action and observation to $h$. |
| Branch | Children start with the captured observations and workspace. Each gets its own writable future. A read or diagnostic inspection before branching preserves the child-visible state. |
| Resample | Choose ancestors using particle weights. Two descendants may refer to the same prefix. Give each a distinct identity for future draws and effects. |
| Settle | Dvergr joins owned work and discards or publishes according to its settlement policy. Selecting an ancestor for inference alone grants no right to publish its edits. |

A path in this genealogy has one ancestor at each preceding decision. There
can be additional edges in the system graph: a store merge depends on two
histories, many paths can refer to one artifact, and a Room can own several
Runs. Keep those edge types distinct. In particular, merging a winning file
does not combine two particles' probabilities. Current Dvergr settlement
permits a journaled partial multi-store merge. Store origins captured at a
Run checkpoint are exact per store; Dvergr does not promise a simultaneous
snapshot of several independently changing stores. See the [v2 specification](spec-v2.md)
and [Run checkpoint contract](runs.md).

## The measure and its approximation

Fix a task $x_0$, a model and sampling configuration, a tool environment, and
a stopping rule. Write $K_t(d a_t,d o_t\mid h_{t-1})$ for one step. This is
a probability kernel: for the given past it tells us the law of the next action
and observation. The action might come from Gemma, a PRNG in a simulator,
a scripted enumeration with an explicitly chosen sampling probability, or a
mixture. A deterministic test contributes a point mass on its result. A
provider can supply samples even when it cannot supply token log probabilities.

For bounded runs (pad a finished run with absorbing steps), a trajectory has
base law $P(dh)=\prod_t K_t(d a_t,d o_t\mid h_{t-1})$. If the goal is to
sample successful repairs, a terminal potential $G(h)$ defines the target

$$
\gamma(dh)=G(h)P(dh),\qquad
Z=\int G(h)P(dh),\qquad
\pi(dh)=\gamma(dh)/Z \quad (0<Z<\infty).
$$

For $G=\mathbf{1}_{\mathrm{pass}}$, $Z$ is the success probability under the
base policy and $\pi$ is its conditional distribution given success. A cohort
with all zero weights cannot give a normalized estimate of that conditional.
For $G=\exp(\beta r)$, even a failure of score zero has positive mass.
Foerster's `steer/model` takes a **terminal log potential**. Passing a Boolean
reward as 0 or 1 there produces weights 1 and $e$. Hard filtering uses
log weights $-\infty$ and 0. Choosing the best verified candidate is a third
operation with its own output distribution.

Foerster approximates the target by a population. With the process itself as
proposal, each intermediate value estimate $v_t=\log\psi_t$ adds
$v_t-v_{t-1}$ at its barrier ($v_0=0$). The terminal step adds
$\log G-v_{t-1}$. The increments telescope along each path. This lets a
visible test steer the population without counting that test again as
independent evidence at every descendant. Use positive intermediate
potentials on every prefix that could still succeed. If proposals are drawn
from $Q_t$ while the declared target uses $K_t$, account for the density
ratio $dK_t/dQ_t$ and require proposal support wherever the target has
mass. For a small-model showcase the simplest choice is to make that
model's own action policy part of $K_t$. This avoids an unavailable
large-model likelihood ratio. See [Foerster's step implementation](https://github.com/replikativ/foerster/blob/7b18c2fb38bd9a32e0b013dcb80aec83f52d76c7/src/org/replikativ/foerster/inference/steer.cljc)
and [Whiteley and Lee on twisted particle filters](https://arxiv.org/abs/1210.0220).

For a concrete scale, suppose a frozen proposer solves one task with
probability $1/4$. Two independent draws contain a solution with probability
$1-(3/4)^2=7/16$. If instead they inherit a stochastic first edit, let
$p(h)$ be their conditional chance of success at that edit. With conditionally
independent continuations the chance is $E[1-(1-p(h))^2]$. A prefix that is
already doomed can doom both siblings. Counting all siblings as independent
full trajectories can therefore overstate what extra samples buy. Replicate
whole searches per task when comparing policies.

## The same experiment as a distributed system

Suppose the shared model call used 100 generated tokens, and the children
used 20 and 30 more. Their path lengths are 120 and 130 tokens. The provider
performed **150 tokens** of generation. A training record may show the first
100 on both paths. The experiment's bill is the sum over distinct execution
events, including failed branches and retries that actually incurred new
costs. Resampling itself does not multiply a prefix's historical spend.
Shared computation, shared content and shared *billing events* have different
identities: two real calls returning identical tokens can both cost money.

Dvergr owns effect admission, payer identity and the join before release.
A parent can pass a retained checkpoint reference to two children and grant
them separate budgets. A lost acknowledgement calls for reconciliation of
the same receipt. A new provider call can be a new billable event.
The [ledger model](../formal/README.md) formalizes conservation and receipt
rules under its assumptions. Provider billing, cross-store atomicity and a
kernel-checked proof of the SMC algorithm have separate assurance boundaries.

## A benchmark is an outer program

A Run executes a program. An evaluation surrounds that execution with an
environment, an evidence collector and a verifier. Its certified Attempt
gives a verdict or records an infrastructure fault. A benchmark chooses a
task set, budgets, methods, repetitions and reporting rules. Thus a benchmark
can evaluate the **policy that runs an entire search**. One particle, one
certified Attempt and one statistically independent repetition need not
coincide. Record the population and the selected output for each repetition.

For a small model compare sequential repair with feedback, independent
best-of-N, and branching after feedback on the same held-out tasks. Give each
policy the same total generated-token ceiling, specify the context and tool
limits, and count unsuccessful proposals. Score the selected repair and also
whether *any* candidate solved the task. Their difference diagnoses selection
errors. Reserve held-out tests for scoring once the selection is fixed;
report a selector that sees those tests separately as an oracle. Record
prompt and generated tokens, time to first verified repair, time through
cleanup, and live resources remaining. Distinguish candidate failure, invalid
model output and infrastructure fault in the denominator. The frozen policy
experiment measures inference-time improvement. Training on the retained
traces calls for another evaluation on disjoint tasks.

A REPL, an MCP caller and a program running inside SCI can all be clients of
the same host. Their capabilities and outputs differ. `attempt_export` reads
persisted Attempt data in one of two views. The default, `narrow`, is what a
room reader gets: the candidate and model, the cell, the content ids of what
the model started with, the verdict, spend, settlement, effect counts and a
skeleton per message (role, size, the tools it called), with no task, message
text, tool input or result. `full` needs the room's `:admin` and adds those,
which is what training on the trace itself needs. `attempt_detail` takes the
same `view`; its full view is the Attempt with its evidence. Training on
rewards should select `verdict?` and, in the full view, check
`effects.status` before using a trace for effect comparisons (see
[the export schema](evaluation-model.md#trajectory-export)). The SCI
`dvergr.agent/run-experiment!` runs a child experiment with host-offered setups
and verifiers and an owned budget. A nested call in a Room is ordinary
composition when the outer program consumes its returned report. As a
finite stochastic inner algorithm, that call simply induces another transition
kernel on reports. Claiming that it exactly samples a mathematical inner
posterior, or substituting its estimated evidence into a nonlinear outer
weight, requires an additional statistical argument. Record the inner
configuration, seeds where available, and the reference to its result. Charge
the inner work once to the outer execution. See [Dvergr's evaluation contract](evaluation-model.md)
and [Rainforth on nested probabilistic programs](https://proceedings.mlr.press/r16/rainforth18a.html).

### Trying edits inside another agent's experiment

A nested search has two lifetimes. Foerster owns the inference that produces
candidate values. Dvergr owns each Run that tries an edit. For example, a
driver starts an experiment and waits for its scorecard. A cell in that
experiment writes `undecided` to its managed workspace and enumerates two
choices, `:rate` and `:zero`. After inference returns, the cell hires one
SCI worker per choice with discard settlement. Each worker reads
`undecided`, applies its edit and returns what it read back. The cell can
compare those results while its own file still contains `undecided`. The
outer driver resumes after the experiment. Its completion status tells us
the experiment finished; the cell's verdict tells us how the edits scored.

Use a managed workspace for this pattern. In the pinned runtime, a Foerster
savepoint captures computation and world state. To edit a Geschichte file
independently a branch also needs an owned fork of the external store,
rooted at the exact workspace basis. The coding benchmark supplies that
ownership through Dvergr Runs. Calling `spit` directly in an enumerated
particle does not acquire that store fork. Crossing this boundary during
replay would additionally require retaining the basis until every
continuation that can resume from it has finished.

## Run the coding trajectory

The fixture repairs a small Clojure expression for an order total. A Dvergr
Run creates the failing source and records an observed example. Each child
starts from that same captured workspace. A host proposer sees the task,
strategy, stage and observation. SCI writes the proposed expression in the
child workspace, and a host verifier interprets its restricted arithmetic
grammar and checks the result. The model receives no workspace handle.

From the repository root, run the scripted two-branch experiment with
`clojure -M:repair-bench -m dvergr.benchmarks.coding-foerster enumerate`.
The two strategies have equal prior weight. In the fixture one fails and one
passes. Giving a pass twice the weight of a failure produces normalized
weights of 1/3 and 2/3. Choosing the passing repair would be a separate
decision. The [formal report check](../formal/README.md#trajectory-observations-and-event-accounting)
replays the shared prefix and child receipts from an enumeration report.

To replace the scripted proposer with an installed local model, run
`clojure -M:repair-bench -m dvergr.benchmarks.local-repair phi3:mini 11434 enumerate`.
With a stochastic proposer this enumerates the two *strategy choices* and
draws one completion per strategy. It cannot enumerate the model's possible
completions. Choose `independent` or `smc` for four two-stage particles.
Both request eight completions. SMC uses visible feedback when choosing
ancestors before the second stage. The final weight corrects for that
intermediate preference. Attempts discarded during selection still consume
resources and count toward measured usage.

The adapter uses Ollama's loopback chat endpoint and reports its prompt and
output token counts. Zero API charges mean the inference runs locally.
The trajectory clock starts with the fixture ready and stops after inference,
execution, fork settlement and the cleanup checks. Creating the fixture and
closing its root room and database sit outside that interval.
Concurrent benchmark JVMs need distinct `DVERGR_HOME` directories for
their Run journals. This fixture measures frozen-model inference on one
task. Comparing policies requires repeated trials on held-out tasks and
reporting unsuccessful completions as well as successes.
