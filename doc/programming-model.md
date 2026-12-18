# Programming model

A review starts with a function from a draft to an answer. To handle a
series of drafts, run a loop that waits for the next one. To let another
program choose the reviewer while that loop is running, read a signal.
To deliver a draft to a teammate, ask the host to send a message.

These are four separate choices. The [review tutorial](getting-started.md)
makes them one at a time.

## Computation over time

[Spindel](https://github.com/replikativ/spindel) supplies the execution model.

- A **task** runs once. Its body can be a long-lived `loop`. Inside the task,
  `sp/await` suspends it while other work proceeds. At the JVM REPL,
  `sp/value` waits for a result.
- A **stream** records events. Awaiting a position yields `[event tail]`
  or nil at the end. Recur with the tail to move forward.
- A **signal** holds a changing input. A **spin** derives a value from
  signals it tracks. Sample the reviewer when a draft arrives. Keep the
  chosen reviewer in the loop's state if you will need it again.
- A **world** owns computations. Select the room's world with `d/with-room`
  when constructing a computation like `d/ask`. Close the room when done.

A useful test is whether an intermediate change matters. Every draft must
reach the coordinator, so drafts belong on a stream. If the reviewer
changes twice between drafts, the next draft needs only the current choice.

## Choosing a participant

A participant gives behavior an address. The host decides how long that
behavior runs and which effects it can request.

| What do you want to write? | Start with |
|---|---|
| A Clojure function that replies to a message | A [participant handler](../README.md#repl-quickstart) returning a task or spin |
| Reviewed SCI code that starts fresh on each message | [Join a program](room-cookbook.md#communicating-on-the-room-bus) with `communication/join!` |
| A coordinator that remembers unfinished work | [Join with `:continuous? true`](room-cookbook.md#keeping-a-program-alive-across-messages) |
| An application that supplies inputs and validates results itself | [Open a resident](getting-started.md#keep-assignments-across-messages) without joining the bus |
| A deterministic answer from retained observations | A [query policy](local-participants.md), optionally [versioned](resident-programs.md) |
| A model that listens and uses tools | An [LLM participant](agent-harness.md) |
| A worker for one bounded assignment | [Hire an AgentDef](agent-programs.md) and follow its Run |

A **resident** keeps one task across deliveries. The program commits a
state and result for each input. With direct hosting, the application gets
the result from `step!` and decides what to publish. On the bus, the adapter
turns `{:reply text}` into a threaded reply and nil into silence.

A **grant** connects an operation name to a host implementation.
The program can ask to send a draft by route or request a model exchange.
The host supplies destinations, checks authority and controls spending.
A [checkpoint](room-cookbook.md#what-owns-a-speaking-turn) can expose a
decision for intervention. For restart guarantees, choose a
[recovery record](room-recovery.md#choose-the-recovery-record).

## Rooms and agents

A **room** owns a set of participants, a message bus, an execution context
and optionally a store. Participants can include a human using a frontend,
a Clojure program and an LLM. A **bus** routes messages to matching inboxes.
Posting and receiving a reply are separate events. A [Run](runs.md)
identifies one execution, which can involve several tool calls and end
without a visible reply.

The examples below use `dvergr.discourse` as `d`, `dvergr.runtime.ctx`
as `ctx` and `org.replikativ.spindel.core` as `sp`.

### Addressing: DM vs. broadcast

Every message carries a single `:to` value. Each participant subscribes to two
topics: `[:to <its-id>]` (directly addressed) and `[:to nil]` (broadcast). Since
a message has exactly one `:to`, nobody is delivered the same message twice, and
the chat-room semantic falls out naturally: a broadcast reaches everyone; a
targeted post reaches only the addressee.

For an explicitly selected group, `discourse/with-recipients` addresses ONE
message to several participant keywords:

```clojure
(d/post! room (d/with-recipients (d/message :you nil "Compare these options")
                                [:researcher :reviewer]))
```

The envelope retains `:to nil` and records `:metadata {:dvergr/recipients
#{:researcher :reviewer}}`. Its explicit recipients replace broadcast routing:
only those direct inboxes receive it; a type subscriber and the room history
see it once. Every observer receives the same immutable envelope, not an
address-rewritten copy. Do not post separate same-UUID copies to different
targets: durable message deduplication correctly suppresses the later copies.
Retry the one multicast envelope with its original id instead. Recipients are
typed `:message/recipients` cardinality-many keywords in Datahike, not EDN text;
they are independent of `:audience` (mentioned actors, not a delivery address).

Without an explicit recipient selection, frontends decide *who to address*
with `discourse/room-target`:

> A room with exactly **one** agent participant (reserved `:_…` ids ignored)
> addresses that agent — it's a **DM**. A room with **zero or several** agents
> returns `nil` — input **broadcasts**.

Every frontend (REPL, MCP, medium adapters) routes through this single rule,
so a room behaves identically no matter how it was entered. Deriving the target
from the room — not from UI state — is also what prevents echo loops, where
broadcast input would feed an agent that is itself subscribed to `[:to nil]`.

### How messages flow

1. Someone **posts** a message to the room (`discourse/post!`), from a human
   client, an adapter, or another agent's reply.
2. The **bus** fans it out to every matching subscription and logs it.
3. Each subscribed **participant** sees it, runs its `on-message`, and — if it
   has something to say — **posts a reply** back to the room, which flows the
   same way.

Use `d/join` to start a participant. On the host, `d/leave` removes it
from routing, closes its inbox, cancels its task and waits for the task
and owned work to exit. Use `d/close-room!` to shut down the room.

### Threads: topical projections inside a Room

A Room still owns one chronological message log, participant set, policy, and
substrate. A **Thread** is a lightweight topical projection over that log, not a
child Room or database. Every message carries two independent causal fields:

- `:in-reply-to` names its immediate parent;
- `:thread-root-id` names the stable root of the topic.

Top-level messages self-root. Use `reply` for nested replies so the root is
preserved automatically:

<!-- test:repl -->
```clojure
(require '[dvergr.discourse :as d]
         '[dvergr.runtime.ctx :as ctx])

(let [room (d/make-room {:id :planning :ctx (ctx/world)})
      root (d/message :you :researcher "Compare the pricing options")]
  (try
    (d/post! room root)
    (d/post! room (d/reply :you :researcher "Include self-hosting" root))
    (mapv :content (d/messages room {:thread-root-id (:id root)}))
    (finally (d/close-room! room))))
;; => ["Compare the pricing options" "Include self-hosting"]
```

Thread identity also informs the attention boundary for an LLM agent. The default
policy lets a direct same-thread message steer its active execution, while a
direct message rooted elsewhere queues a separate execution without cancellation
or topic mixing. `llm-agent` accepts an `:attention-policy` returning a validated
`dvergr.discourse.attention` decision with independent memory, activation,
control, boundary, and priority axes. The former `:steer`, `:queue`, and
`:observe` results remain accepted, so deployments can migrate while refining
human correction versus peer-agent chatter using authoritative identity and
addressing data.
Tool activity and telemetry remain non-waking observations.

When a topic needs separate participants, permissions, budget, or a branched
workspace, promote the work to a child **Workroom**. That is an actual Room; an
ordinary Thread deliberately is not.

### Forks: speculative work, then merge or discard

A fork can recreate participants that supply a factory. By default the
child shares the parent's execution context. With `:isolation :ctx` it
branches registered systems such as Datahike and Geschichte. Merge or
discard that branch when you finish. External effects, including provider
charges, can outlive a discarded fork. See [worlds and forks](worlds-and-forks.md).

## The five primitives

These operations describe how participants communicate and compose.
A conversational **message** carries `:from`, `:to` and `:content` with
identity and threading fields. A **tagged event** can use `:type` and
`:payload` to route a directive or escalation.

A **capability subscription**, `(d/subscribe! room participant [:type tag])`,
makes a participant receive *every* message carrying that tag, regardless of who
it was addressed to — the basis for escalation, monitoring, and fan-out.

**Reply correlation** is `(d/ask room target msg)`: it posts a message and returns
a spin of the reply. Use `sp/await` in a task or `sp/value` at the REPL.
Include a timeout if the recipient might stay silent.

A **substrate fork**, `(d/fork-room room {:isolation :ctx})`, branches
registered systems. Settle it with `d/merge-room` or `d/discard`.

A **GenerationHandle** — `{:token-source :tool-calls :done :cancel!}` — is the
decision-side (F) primitive: it lets you swap *deciders* (which LLM, or a scripted
policy) without touching the agent loop.

Nothing in the model is special-cased to LLMs; humans, scripts, monitors, and
future agent types all live as participants.

## Agent programs in the REPL

In the room SCI REPL, an AgentDef describes a worker and a Roster
collects definitions. Calling `hire!` starts a bounded Run and gives you
a RunHandle. Choose how to wait based on who owns the work.

- `result` observes completion. At the top level it returns a deferred.
  Inside a consuming Run it returns a task that also records the causal
  link. Cancelling the observer leaves the child running.
- `owned-result` returns a task that cancels the child if the task ends
  before receiving its result. Use this when the child should stop if
  it loses a race.

See [Agent programs in the room REPL](agent-programs.md) for the API, a
provider-free runnable example, and the state/fork contract. Besides the
deterministic `:echo` and `:scripted` programs, `hire!` runs pinned `:sci` source
entrypoints and the bounded `:llm` model/tool loop on the same boundary. Scoped
code may hire provider-free children, including `:sci` when its host explicitly
admits that kind, or fund native model-using children from its existing conserved
grant. The same delegated scope follows child experiments; no child funds itself
or widens its tools, sandbox, provider or program-kind policy.

A Run's world is a fork that its end settles, so on its own a Run keeps no
REPL state for the next one. A **workspace** is a fork an agent holds across
Runs: hire with `:workspace` and the Run continues the agent's session and stores
there, as a transaction. See [Runs in a workspace](runs.md#runs-in-a-workspace).

## The Room + Bus

A `Room` is a substrate where participants exchange messages. Under the
hood, `dvergr.runtime.bus.Bus` records an ordered session history. It routes
messages along two dimensions.

```
[:to   <participant-id>]   — direct routing to a participant
[:type <tag>]              — capability routing by message tag
```

Subscribers read filtered views of that history. A subscription starts at
the tail and advances independently of other readers. A successful post
means the message is recorded. It does not wait for a participant to read
or process it. A retry during a write shares the outcome of that write.

A room with a store persists conversation messages before making them
visible. A reopened transcript seeds from the store, then follows new
messages from a position taken with that read. Reopening a room does not
send old messages to agents again. Transient events such as ticks stay
local to the session.

## Reader policies

Direct subscriptions read every matching message in order. Type subscriptions
also read every match by default, with three exceptions. A tick reader sees
the newest tick. Source and telemetry readers see batches of up to the latest
8 and 32 messages respectively. To choose explicitly, pass `:policy` to
`dvergr.runtime.bus/subscribe!` with `:all`, `:latest`, or `[:take-latest n]`.
The bus coalesces wakeups when the world is busy. Each reader resumes from
its own offset. The session history and message IDs grow with the number
of posts, even in a room with no readers. The wakeup limit does not bound
the memory used by history or by concurrent posters.

## Dynamic subscriptions

A joined participant can add a topic. The inbox reads the union of its
topics, so a message matching two topics arrives once.

<!-- test:repl -->
```clojure
(require '[dvergr.discourse :as d]
         '[dvergr.runtime.ctx :as ctx]
         '[org.replikativ.spindel.core :as sp])

(let [room (d/make-room {:id :audit :ctx (ctx/world)})
      seen (promise)]
  (try
    (let [auditor (d/join room
                    (d/participant
                     {:id :auditor
                      :on-message (fn [_ msg]
                                    (sp/task (deliver seen (:from msg)) nil))}))]
      (d/subscribe! room auditor [:type :escalation/budget])
      (d/post! room {:from :coder :to :manager :type :escalation/budget
                     :payload {:requested 500}})
      (deref seen 5000 :timeout))
    (finally (d/close-room! room))))
;; => :coder
```

## The compositional kernel

Agents escalate by **posting a tagged message** — not by calling a
named manager:

```clojure
(d/post! room {:type :escalation/budget
               :from :coder
               :payload {:remaining 200 :requested 500}})
```

A policy-bot somewhere has subscribed to `[:type :escalation/budget]`.
It replies with a `:directive/raise-budget` addressed back to the
escalator:

```clojure
(d/post! room {:to :coder
               :type :directive/raise-budget
               :from :policy
               :payload {:amount 500}})
```

In the [escalation example](../examples/scenario_manager_escalation.clj),
a scripted worker reads `:amount` in its own units. The built-in LLM
listener reads `:dollars` instead. To raise its chat threshold by five
dollars, send `:payload {:dollars 5}`. Neither directive adds funds to a
Run wallet.

## The bialgebra

One way to read the [agent harness](agent-harness.md) is as a pair of
computations. One folds the past into working memory and accounting
state. The other decides how to respond to the next event. The
[GenerationHandle](../src/dvergr/discourse/generation.clj) connects them.

For example, the [listener](../src/dvergr/discourse/llm.clj) can wait
for either the next inbox event or the completion of an in-flight call.
That lets it handle a cancellation or steering message during generation.
It checks the budget before admitting another step.

| Handle field | Meaning |
|---|---|
| `:done` | Deferred carrying the final value or an error map |
| `:cancel!` | Zero-argument function requesting cancellation |
| `:token-source` | Optional position in a stream of partial output |
| `:tool-calls` | Optional source of tool activity |

The handle adapters differ in how a result arrives.

- `sync-handle` runs a short function inside a task. Its cancellation function is a no-op.
- `future-handle` runs blocking host work owned by a Spindel task. The
  listener wraps its `:run-turn-fn` this way.
- `external-handle` lets the caller deliver a result, for example after human input.
- `streaming-handle` accumulates deltas from a stream position until the stream ends.

`race-handles` takes the first result and requests cancellation of the
losers. `fallback-handle` starts a recovery handle if the primary returns
an error.

## Attention decisions and execution boundaries

An utterance is a durable Room fact; it is not ambient process-control
authority. Each participant may interpret the same fact differently through a
pure attention policy. Policies now return a validated product rather than
having to choose one overloaded action:

```clojure
{:memory     :remember       ; :ignore | :remember | :include
 :activation :enqueue        ; :none | :enqueue | :wake
 :control    :continue       ; :continue | :integrate | :restart | :suspend | :cancel
 :at         :quiescent
 :priority   0
 :reason     :conversation/different-thread}
```

The axes are independent: a fact can update awareness and enqueue later work
without interrupting the active computation. The standard boundary vocabulary
is `:now`, `:next-safe-boundary`, `:before-model`, `:token`, `:before-tool`,
`:after-tool`, `:after-model`, and `:quiescent`. An interpreter advertises and
honors only the boundaries it actually supports.

The native LLM participant negotiates each decision against an explicit
capability description. It honors memory (`ignore`, `remember`, and
safe-boundary `include`), activation (`none` and `enqueue`),
and `continue`, `restart`, `suspend`, or run-local `cancel` at boundaries it can
implement honestly. Provider-specific integration points and non-zero priority
remain unsupported and are retained as durable deferred attention; they do not
silently become ordinary queued Runs. `wake` is part of the provider-neutral
algebra but is not advertised by this interpreter because it has no durable LLM
continuation to wake.

Attention is stored as a typed participant projection in the Room store, not as
a hidden chat message. The shared transcript remains immutable speech. Provider
working context is reconstructed from the participant's Run triggers, its own
outputs, and monotone **applied** `include` admissions. Each decision has stable
identity; a separate append-only disposition proves when all supported axes
were applied. A ready decision without that disposition is recovery/audit input,
not a command that may be blindly replayed across external effects. The native
interpreter keeps live scheduling machinery process-local and exposes unapplied
facts for an explicit recovery policy.

`remember` stays durable awareness
without entering model input, while `ignore` excludes the fact from that input.
Thus live execution and restart/replay apply the same memory decision without
contaminating thread or message projections. The former `:steer`, `:queue`, and
`:observe` policy results remain accepted through normalization.

An agent's working context never contains a message addressed to another
participant, such as another agent's direct message or another Run's `:_runs`
trigger, unless an attention decision included it. A message is addressed to
the agent when it is from or to the agent, a broadcast (`:to nil`), or a
multicast whose recipients name it. A room whose store records no attention
rebuilds the context from the messages addressed to the agent. An agent that
has Runs in a room from before attention support, and no attention fact there,
gets a one-time deterministic applied baseline: an include admission for each
recent message addressed to it. A new agent gets no baseline.

A separate choice governs how accepted work overlaps. In the room SCI
REPL, `spindel.work` offers `latest`, `serial`, `busy` and bounded
`parallel`. The [host controller](../src/dvergr/sandbox/work.clj) belongs
to the room. Use `snapshot` for counters and `completion` for the end of
the controller. Event taps are unavailable on this implementation.

## Built-in directives

`llm-agent` already handles a small set of tagged messages:

| Tag | Effect |
|---|---|
| Conversational input | Start a turn when idle. During a call apply the participant's attention policy. |
| `:directive/raise-budget` | Raise the chat threshold by `:payload.dollars` (default 0.25). Wallet balances and grants stay unchanged. |
| `:directive/cancel` | Cancel and join a running call. Ignore when idle. |
| `:directive/switch-model` | Merge the new spec. In flight, settle the old call before retrying the same step. |
| `:directive/system-message` | Add a system note without restarting the provider. |
| `:probe/memory` | Post a typed `:probe/memory-response` to the sender. Ignore requests without a return address. |
| `:probe/memory-response` | An observation for the requester. A listening LLM consumes it without starting or steering a turn. |

The [listener](../src/dvergr/discourse/llm.clj) handles the same controls
at rest and during generation. When reading ahead it marks a control
consumed before applying it. A deferred conversational message keeps its
position and decision for the next execution. A probe is a room event.
Addressing selects a recipient but does not make the room log private.
Use probes only in trusted rooms whose readers may inspect working memory.

See [turn settlement](runs.md#how-a-turn-ends) for reply handling and
[programmable rooms](room-cookbook.md#what-owns-a-speaking-turn) for
the boundary between the listening participant and the exchange.

## Compaction as race-arm (optional)

The [harness](agent-harness.md) normally checks context pressure before
each exchange. To allow background summarization, pass
`{:compaction {:auto? true :strategy :race-with-turn}}` in the options
to `llm-agent` for a native listener.

A listener starts at most one background summary per turn. Before each
exchange it checks the current model window against the active history
and request overhead. If the history no longer fits after a tool result
or model switch, it waits for that summary and checks again. A remaining
overflow enables synchronous compaction. The budget check includes the
finished summary before another call can start.

## Substrate forks (yggdrasil)

`fork-room {:isolation :ctx}` branches every yggdrasil system in the
parent ctx — the room's Datahike stores, its Geschichte workspace, the KB, etc. The worker inside
the fork sees a forked DB; `merge-room` settles each registered system through
the canonical recoverable settlement boundary.

Try a hypothetical review with a local participant. The factory on
`d/echo` lets the fork recreate it. Here we always discard the branch.

<!-- test:repl -->
```clojure
(require '[dvergr.discourse :as d]
         '[dvergr.runtime.ctx :as ctx]
         '[org.replikativ.spindel.core :as sp])

(let [room (d/make-room {:id :drafts :ctx (ctx/world)})]
  (try
    (d/join room (d/echo :first))
    (let [fork (d/fork-room room {:isolation :ctx})]
      (try
        (d/with-room fork
          (:content (sp/value (d/ask fork :first {:content "Draft C"}))))
        (finally (d/discard fork))))
    (finally (d/close-room! room))))
;; => "echo: Draft C"
```

Bounded agent programs normally use the sandbox's `dvergr.agent/hire!` (on the
host: `dvergr.agent.program/hire!`): it opens the canonical
world, admits a durable Run and returns a RunHandle.
`spawn_agent` and `propose_change` are model-tool adapters over that exact
interpreter, selecting `:automatic` and `:review` settlement respectively. They
do not create Participants, lifecycle logs, or forks of their own.

For a conversational probe, [simulate a reply](#theory-of-mind-rsa-made-reactive).
It uses the default fork, which shares the execution context.

## When to reach for what

| Want to | Use |
|---|---|
| Send a message to one named participant | `(d/post! room (d/message :from :to "..."))` |
| Send to all subscribers of a capability | `(d/post! room {:type :escalation/budget :payload {...}})` |
| Listen for any escalation regardless of recipient | `(d/subscribe! room p [:type :escalation/budget])` |
| Wait for one reply | `(d/ask room target msg)` |
| Fork the room for a what-if probe | `(d/fork-room room)` (shared ctx, ToM-style) |
| Fork with full workspace+DB isolation | `(d/fork-room room {:isolation :ctx})` |
| Construct and compose delegated work | immutable `dvergr.agent` Rosters, `hire!` and `result` |
| Keep an agent's REPL session and stores across its Runs | a workspace (`dvergr.agent.workspace/open!`) and `hire!` with `:workspace`: each Run forks it, a completed one moves it forward, a failed one changes nothing |
| Delegate from a model tool call | `spawn_agent` or `propose_change`, thin adapters over `dvergr.agent/hire!` |
| Substitute one model step | Supply `:run-turn-fn` to `llm-agent` and return a step outcome |
| Observe cost / budget | `(dvergr.chat.context/get-budget chat-ctx)` |
| Classify conversational activity | return `dvergr.discourse.attention/decision` data from an attention policy |

## Why discourse

This section is short, optional theoretical context: *why it's shaped this way*.

dvergr calls its core abstraction a **discourse** rather than a "message bus" or
an "agent graph" on purpose: the design takes the *linguistic* case seriously.
Participants — humans, LLMs, scripts — are **speakers** exchanging **utterances**
in a shared room, and the framework's primitives line up with ideas from the
philosophy and the Bayesian modelling of language.

### Messages as speech acts

A message carries a `:type`, and that `:type` is its **illocutionary force** — in
the sense of speech-act theory (Austin, Searle): what the utterance *does*, not
just what it says. `:directive/raise-budget` directs; `:escalation/budget`
escalates; `:probe/memory` asks. Participants then **subscribe by the kinds of
speech act they answer** (capability routing), so a room is organised around *who
responds to what kind of move* — not by hardcoded sender→receiver wiring. Adding
a new kind of interaction is adding a new tag, not rewiring the graph.

An utterance may also name one primary application object through durable
metadata such as `{:object {:kind :proposal :id #uuid "…"}}`. The speech-act
type still says what the message *does*; the object says what it is *about*.
Dvergr validates and stores that reference as typed, indexed datoms while
remaining ignorant of the referenced domain model. Applications can therefore
render the same proposal, task, artifact or approval in chat and in their own
projections without encoding identity in prose.

### Theory of mind: RSA, made reactive

In the Rational Speech Acts model a speaker considers how a listener
might interpret an utterance. To try a hypothetical message in dvergr,
call `simulate-reply` on a participant that can be recreated in a fork.

<!-- test:repl -->
```clojure
(require '[dvergr.discourse :as d]
         '[dvergr.runtime.ctx :as ctx]
         '[org.replikativ.spindel.core :as sp])

(let [room (d/make-room {:id :preview :ctx (ctx/world)})]
  (try
    (d/join room (d/echo :first))
    (d/with-room room
      (let [reply (sp/value (d/simulate-reply room :first {:content "What if?"}))]
        [(:content reply) (count (d/messages room))]))
    (finally (d/close-room! room))))
;; => ["echo: What if?" 0]
```

The parent transcript has no hypothetical messages. The child shares
the parent's world, so choose the participant carefully. A real model
call can still incur charges and a tool can have external effects.
`imagine-conversation` runs a whole workflow in a similar fork.

### The inference reading (optional)

Pushed further, the substrate has a probabilistic reading: a participant is a
particle in a Sequential Monte Carlo process, a message is an observation, a fork
is "try another hypothesis," and an accepted artifact is a posterior that becomes
the next prior — *programming as and for inference*. dvergr does **not** require
this mode. [Foerster](room-cookbook.md#inference-and-review) supplies
inference over Spindel worlds for workflows that need it.

### Lineage

- **Rational Speech Acts (RSA)** — Goodman, Frank, Tessler et al.,
  <http://www.problang.org>. Pragmatic reasoning as recursive Bayesian inference
  over utterances; dvergr's theory-of-mind hook follows it.
- **Cohn-Gordon & Bärenz** — linguistic-convention convergence + reactive
  probabilistic inference; bridges RSA-style pragmatics with reactive multi-agent
  FRP (Rhine FRP, choreographic programming) — the bridge dvergr's substrate
  makes concrete.
- **rhine-bayes** — Bärenz et al. (Tweag, 2023), *online reactive Bayesian
  inference* (SMC on clock-safe FRP streams); the conceptual ancestor of
  Foerster's inference over Spindel worlds.
- **AI mediation / common ground** — Tessler et al., *Science* 2024; the
  `align-on` combinator is named for it.
- **Speech-act theory** — Austin, *How to Do Things with Words*; Searle — the
  reading of `:type` as illocutionary force.
- **Feynman–Kac** — Del Moral (2004); the math for the optional inference reading.

*The full internal design (the four-layer SMC ladder, the Feynman–Kac account,
LLaMPPL/ToT/RAP comparisons) is kept out of the public docs deliberately; this
section is the distilled version.*

## Further reading

- **[CLI](cli.md)** — `dvergr-cli` reference
- **[Examples](../examples/)** — runnable scenario programs
