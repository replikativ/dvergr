# Build a review coordinator

Start a REPL with `clojure -M` in a dvergr checkout (JDK 22 or newer).
The first three sections use local Clojure code. You can try them without
a provider, a database server or a running daemon.

## Write a reviewer

Try the [README example](../README.md#repl-quickstart). Start with the
function on its own.

<!-- test:repl -->
```clojure
(defn review [draft]
  (if (re-find #"TODO" draft) "Please finish the TODO" "Ready"))

(mapv review ["Draft A" "Draft B TODO"])
;; => ["Ready" "Please finish the TODO"]
```

The README wraps this function in a participant. Its handler takes the
sender from the message and returns a task whose value tells the room
where to send the answer. The second participant just echoes its input.
`fan-out` asks them both. That works when you already know whom to ask.

Now suppose the lead reviewer changes between drafts. What should happen
to an answer from the previous reviewer?

## Keep assignments across messages

First, decide who gets each draft. Run the next two blocks in order. The
first defines a string of Clojure source for the host to evaluate in SCI.
The host supplies `inbox`, `initial`, `preference` and `latest` to that code.

<!-- test:repl -->
```clojure
(require '[dvergr.room.resident :as resident])

(def source
  "(require '[org.replikativ.spindel.core :as sp] '[room :as room])
   (def reviewer (sp/spin (latest (sp/track preference))))
   (sp/task
     (loop [cursor inbox assignments initial]
       (when-let [[draft tail] (sp/await cursor)]
         (let [id (:id draft)
               who (sp/await reviewer)
               next-state (assoc assignments id who)
               result (room/perform :assign [who (:content draft)])]
           (room/commit id next-state result)
           (recur tail next-state)))))")
```

Read the loop like a `reduce` over a stream, with a place to wait for
the next input.

- `sp/await` on the cursor yields the draft and the rest of the stream.
  When the inbox closes it yields nil and the loop ends.
- The spin tracks a signal. The task reads the current reviewer once per
  draft. Changing the signal never resends an earlier assignment.
- `room/perform` asks the host to interpret `:assign`. For this first
  experiment, use `identity` to see exactly what the program requested.
- `room/commit` finishes one input with its ID, next state and result.
  `recur` carries that state to the next iteration.

A **resident** keeps this task alive across calls. Drive it from the REPL
and inspect the state after the second call.

<!-- test:repl -->
```clojure
(let [lead (resident/open!
            {:source source :initial {} :preference :first
             :grant {:room :desk :actor :coordinator
                     :operations {:assign {:invoke identity}}}})]
  (try
    (let [a (resident/step! lead {:id :a :content "Draft A"})]
      (resident/prefer! lead :second)
      [a (resident/step! lead {:id :b :content "Draft B"})
       (:state (resident/observe lead))])
    (finally (resident/close! lead))))
;; => [[:first "Draft A"] [:second "Draft B"] {:a :first, :b :second}]
```

Move the `prefer!` call below the second `step!` and both assignments go
to `:first`. Each call to `step!` waits for the matching commit. This is a
host API, so call it outside a Spindel task.

## Send real messages

Run the [complete example](../examples/room_review.clj) from the checkout.

```sh
clojure -M examples/room_review.clj
```

```text
Review requested
Review: echo: Draft A
Review requested
Review: echo: Draft B
Assignments [[:first Draft A] [:second Draft B]]
```

This time the host joins the [coordinator](../resources/dvergr/room/examples/resident.sci)
with `communication/join!` and `:continuous? true`. The room delivers
messages and closes the resident when it leaves. Two echo participants
make the routing visible. Follow draft A through the loop.

1. The host posts A. The coordinator samples `:first` and calls
   `room/send` using a route the host granted. The return value is the
   outgoing message ID.
2. The coordinator records that ID and reviewer in `pending`, commits
   “Review requested” and goes back to the inbox. It can accept B now.
3. A review arrives as a **new event**. Its `:in-reply-to` identifies
   the assignment. The coordinator checks the sender against the stored
   reviewer, reports the answer to the host and removes that entry.

This answers the question about a late review. The current preference
chooses future assignments. The map remembers past ones. The script
waits for A before posting B. The [communication tests](../test/dvergr/room/communication_test.clj)
also deliver the reviews in reverse order.

## Ask a model to review

Try the same request with a predictable participant first. This block
is self-contained and makes no provider call.

<!-- test:repl -->
```clojure
(require '[dvergr.discourse :as d]
         '[dvergr.discourse.personas :as personas]
         '[dvergr.model.providers :as providers]
         '[dvergr.runtime.ctx :as ctx]
         '[org.replikativ.spindel.core :as sp])

(defn ask-reviewer [participant]
  (let [room (d/make-room {:id :review :ctx (ctx/world)})]
    (try
      (d/join room participant)
      (d/with-room room
        (let [reply (sp/value (d/ask room :first
                                     {:content "Count TODOs in 'TODO intro. TODO conclusion.'"})
                              60000 ::timeout)]
          (if (= ::timeout reply) :timed-out (:content reply))))
      (finally (d/close-room! room)))))

(ask-reviewer (d/echo :first))
;; => "echo: Count TODOs in 'TODO intro. TODO conclusion.'"
```

With a [provider configured](provider-setup.md), the following makes a
real request and may incur charges. Keep tools disabled for this first
review. The model chooses its own wording.

```clojure
(providers/ensure-initialized!)
(providers/default-spec)
(ask-reviewer (personas/reviewer {:id :first :tools #{}}))
```

A participant can stay silent. The example bounds the wait for a reply
and closes the room in `finally`. A timeout limits the wait for the answer.
Room cleanup can take longer.

To see how to give a reviewer a Clojure REPL, follow a tool call, or
choose between the dvergr loop and a CLI harness, read
[How a model participates in a room](agent-harness.md).

## Keep work across restarts

The resident above keeps a map in memory. For recovery, pass a revision
and storage when opening the resident. Reopen the same workflow with the
reviewed source and fresh grants. A saved result can answer a duplicate
input. If a crash followed an external effect but preceded its commit,
check what happened before repeating it. See [room recovery](room-recovery.md)
and [resuming bounded Runs](runs.md#resuming-a-run).

For competing drafts, [fork a world](worlds-and-forks.md) to try changes
on branches of registered stores. Inspect the result and merge or discard
the fork. Discarding a branch cannot undo an external API call or its cost.

## Use dvergr in your application

Add dvergr to your `deps.edn`:

```clojure
{:deps {org.clojure/clojure  {:mvn/version "1.12.0"}
        org.replikativ/dvergr {:mvn/version "<version>"}}}
```

The current version is on [Clojars](https://clojars.org/org.replikativ/dvergr).
dvergr pulls in spindel, datahike, yggdrasil, SCI, and a small set of
provider libraries automatically.

See [provider setup](provider-setup.md) for API keys and subscription
logins. To use the bundled chat interface, run the CLI from a checkout.

## Try the CLI

```bash
clojure -M:cli
```

You'll see the tree of rooms, agents and forks. Select a room and press
**Enter** to open it, type a message and press **Enter** to send it. The
room's header shows the budget used, the last turn's elapsed time + token
counts, and the current generation status.

Try:

- **n** (in the tree) — create a room (it asks for a slug)
- **Esc** — cancel a running turn, or go back to the tree
- **Tab** — switch between the tree and the process list
- **Ctrl-C** — quit

Rooms, their history, and knowledge **persist automatically** in Datahike under
the state root (`$DVERGR_HOME`, default `./.dvergr/`; what is in it: [homes.md](homes.md)). There is no save/resume flag — restart `clojure -M:cli` and your
rooms rehydrate from the store.

See [cli.md](cli.md) for the full reference.

## Next steps

- [Room cookbook](room-cookbook.md) for routing, effects, speakers and inference
- [Programming model](programming-model.md) for addressing, subscriptions and forks
- [Examples](../examples/) for streaming, escalation and collaboration

## Troubleshooting

**"Could not locate dvergr.core__init.class..."** — make sure dvergr
is on the classpath. From a checkout: `clojure -M:cli` (uses the
`:cli` alias) or `clojure -M:dev:repl`. The `:repl` alias only sets the nREPL
main; nREPL and cider-nrepl come from `:dev` or `:cli`.

**No web dashboard / "running headless"** — the web layer's deps are
opt-in. `:cli` and `:dev` bundle them; a bare `:local` boot is headless.
Add the `:web` alias for the dashboard there, e.g. `clojure -M:local:web`.
The dashboard then serves on
`http://127.0.0.1:17880` (when `:http` is set in config); open it with the
login URL the CLI prints (`/?token=…`, the token of `$DVERGR_HOME/local-token`),
see [web.md](web.md).

**Agent doesn't reply** — make sure the provider is configured.
`(providers/ensure-initialized!)` must run before the first
`llm-agent` is constructed. The `claude-code` provider needs the
`claude` CLI on PATH. The native `codex-subscription` provider needs a
file-backed ChatGPT login from `codex login`. Keyring-only Codex logins use the
registered `:codex-subscription-cli` compatibility provider instead.

**"namespace 'dvergr.X' not found"** — check `(:provider config)`
matches a registered provider. List models with
`(dvergr.model.registry/list-models)`.
