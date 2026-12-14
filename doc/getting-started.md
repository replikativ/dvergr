# Getting Started

This guide walks you through your first dvergr session: a room with one
LLM agent, then a multi-room scenario, then a substrate-isolated
proposal. No prior dvergr experience assumed.

## Try a room without provider access

With JDK 22 and the Clojure CLI, run `clojure -M examples/room_review.clj`
from the checkout. It creates an in-memory room, steers a coordinator and
checks its replies. The [cookbook](room-cookbook.md) explains the loop.
The following walkthrough adds a real model.

## Prerequisites

- A JDK, 22 or newer (CI builds on `cimg/openjdk:22.0`).
- The [Clojure CLI](https://clojure.org/guides/install_clojure) and git.
- A model: an API key (Anthropic, OpenAI, Fireworks) or a logged-in subscription CLI
  (`claude` for Claude Code, `codex` for a ChatGPT subscription); see
  [provider-setup.md](provider-setup.md).
- Optional: [babashka](https://babashka.org) (`bb`) for the MCP relay `bin/dvergr-mcp`
  ([mcp.md](mcp.md)); bubblewrap for real programs in the room shell
  ([tools-and-sandbox.md](tools-and-sandbox.md)).

## Dependencies

Add dvergr to your `deps.edn`:

```clojure
{:deps {org.clojure/clojure  {:mvn/version "1.12.0"}
        org.replikativ/dvergr {:mvn/version "<version>"}}}
```

The current version is on [Clojars](https://clojars.org/org.replikativ/dvergr).
dvergr pulls in spindel, datahike, yggdrasil, SCI, and a small set of
provider libraries automatically.

## Provider setup

dvergr supports API, OpenAI-compatible, and subscription providers out of the
box:

```clojure
(require '[dvergr.model.providers :as providers])

;; Reads ANTHROPIC_API_KEY, OPENAI_API_KEY, FIREWORKS_API_KEY from env
;; and auto-detects Claude Code plus a logged-in Codex subscription.
(providers/ensure-initialized!)
```

If you have a Claude Code subscription, the `claude-code` provider is
the easiest way to get started — no API key needed. It uses `claude -p`
under the hood.

For an OpenAI Codex subscription, install Codex and run `codex login` with
**Sign in with ChatGPT** once. Dvergr then reads the file-backed login through its trusted
credential gateway and talks directly to the Codex Responses endpoint; the
Codex agent harness is not involved. Select provider `:codex-subscription` and
model `"codex-subscription"` (Sol by default).

Verify the active provider from the REPL before constructing an agent:

```clojure
(require '[dvergr.model.chat :as chat])

(vec (providers/list-providers))
;; A file-backed ChatGPT login includes :codex-subscription.

(providers/default-spec)
;; => {:provider :codex-subscription, :model "codex-subscription"}

(chat/quick-chat "Reply with DVERGR_OK" "codex")
;; => "DVERGR_OK"
```

If only `:codex-subscription-cli` appears, use model
`"codex-subscription-cli"`. This runs a locked-down, ephemeral `codex exec`
process for each model turn while dvergr still owns history, tools, sandboxing,
and persistence. See [Provider & model setup](provider-setup.md) for all provider
paths and troubleshooting.

## Path A — try the CLI

The fastest way to feel dvergr is the TUI chat client:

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

## Path B — the REPL

For a hands-on feel of the programming model, the REPL is better.
Start a Clojure REPL with dvergr on the classpath and follow along:

### Step 1 — make a room

A `Room` is a discourse substrate: participants exchange tagged
messages on a small pub/sub bus. Every Room has its own Spindel
world, so reactivity, state, and signals stay isolated.

```clojure
(require '[dvergr.core :as d])

(def room (d/room :scratch))
```

### Step 2 — join an agent

A participant is just a value with `:id` and `:on-message`. The
`d/coder` persona is a pre-built LLM agent with a coder-shaped system
prompt and a sandboxed SCI context for `clojure_eval`/`write_file`/etc:

```clojure
(d/with-room room
  (d/join room (d/coder {:id :coder})))
```

### Step 3 — post a message, observe the reply

`(d/post! room msg)` enqueues onto the bus. Subscribers (the agent's
inbox, the audit log, anyone else listening) wake up:

```clojure
(d/post! room (d/message :you :coder "What is 2 + 2?"))

;; The reply lands asynchronously; the room's log has it once it is there:
(mapv (juxt :from :content) (d/log room))
```

To wait for the reply instead, `d/ask` posts a message and returns a task of
the answer; deref it at the REPL:

```clojure
(d/with-room room
  (:content @(d/ask room :coder {:content "What is 2 + 2?"})))
;; => "4."
```

### Step 4 — subscribe by capability tag

The agent's inbox is one subscription (`[:to :coder]`). You can also
subscribe by message **type** for cross-cutting concerns. An
"auditor" can log every escalation regardless of who it's addressed to:

```clojure
(require '[dvergr.runtime.bus :as bus])

(def escalations (atom []))
(def sub (bus/subscribe! (:bus room) [:type :escalation/budget]))

;; Read it in a room-owned task (see `examples/scenario_auditor.clj` for the
;; full pattern).
```

The bus's `:partial/*`, `:directive/*`, `:escalation/*`,
`:notification/*` namespaces each have an opinionated default buffer
policy. See [programming-model.md](programming-model.md) for the
table.

### Step 5 — the streaming primitive

The bus can carry token/chunk streams as `:partial/token` messages, with a
**per-reader policy**: `:all` by default (tokens are discrete data — nothing is
dropped), or override to read only the latest token:

```clojure
(bus/subscribe! (:bus room) [:type :partial/token] {:policy :latest})  ; latest-only
```

This is a bus primitive — see [`examples/scenario_streaming_partial.clj`](../examples/scenario_streaming_partial.clj)
for a runnable producer/consumer demo. (The shipped TUI/web render completed
room messages, not live tokens.)

### Step 6 — a substrate-isolated fork

The killer feature: **fork** a room with `:isolation :ctx`, let a worker do
something inside it (write files, change state in a branched datahike, etc.),
inspect the result, then **merge** or **discard** through its affine handle.

```clojure
;; Fork the room. :ctx creates one Spindel fork handle over the room's world +
;; registered Geschichte/datahike systems, so the worker's side effects are
;; held in isolation until you decide.
(def fork (d/fork-room room {:isolation :ctx}))

;; Portable identity/ownership/status, without the live settlement capability
;; (dvergr.core does not re-export it; it lives in dvergr.discourse):
(require '[dvergr.discourse :as discourse])
(discourse/fork-descriptor fork)

(d/with-room fork
  (d/join fork (d/coder {:id :coder}))
  (d/post! fork (d/message :you :coder "Add input validation to src/app.clj")))

;; The worker ran in the branched Geschichte workspace + datahike. Inspect the
;; fork's log, its workspace files, its tests…

;; Accept — settle the fork's Geschichte + datahike world into the parent:
(d/merge-room room fork)

;; …or discard — drop the branches, nothing leaks into the parent:
(d/discard fork)
```

Agents reach the same lifecycle through two equivalent surfaces. SCI programs
construct immutable Rosters and compose the sandbox's `dvergr.agent/hire!`
(on the host: `dvergr.agent.program/hire!`) result Spins;
models may use the thinner `spawn_agent` (automatic settlement) and
`propose_change` (retain for review) tool adapters. Both adapters create the same
durable Run and isolated Spindel world—there is no separate sub-agent runtime.

The fork uses **yggdrasil** — a copy-on-write protocol across git, datahike,
btrfs, ZFS, and IPFS. The worker's writes go onto branched copies; on
accept, the registered systems settle through the canonical fork handle.

## Next steps

- **[Programming Model](programming-model.md)** — the compositional
  kernel: tagged messages, capability routing, GenerationHandle, the
  distributive law λ
- **[CLI Reference](cli.md)** — `dvergr-cli` full keys + persistence +
  provider config
- **[Examples](../examples/)** — runnable scenarios: manager
  escalation, streaming SLAs, auditor, humans + agents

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
