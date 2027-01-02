<picture>
  <source media="(prefers-color-scheme: dark)" srcset="doc/logo/dvergr-wordmark-dark.svg">
  <img src="doc/logo/dvergr-wordmark-light.svg" alt="dvergr" width="360">
</picture>

[![Clojars Project](https://img.shields.io/clojars/v/org.replikativ/dvergr.svg)](https://clojars.org/org.replikativ/dvergr)
[![CircleCI](https://circleci.com/gh/replikativ/dvergr.svg?style=shield)](https://circleci.com/gh/replikativ/dvergr)
[![Slack](https://img.shields.io/badge/slack-join_chat-brightgreen.svg)](https://clojurians.slack.com/archives/C09622F337D)

> *In Norse mythology the [dvergar](https://en.wikipedia.org/wiki/Dwarf_%28folklore%29#Norse_mythology) live inside the stone, in a realm beside ours. They forged Gleipnir, the ribbon made of impossible things that held the wolf no chain could hold.*

**Program agents in Clojure.** Give a function a message and have it
reply. Give a running program a stream of messages and it can coordinate a
team, remember unfinished work and change course while it runs.

A **room** connects participants by name. A reviewer can be a Clojure
function, a person at a terminal or a model with tools. The coordinator
sends the same message to each. Your application decides which participants
to install, where they can send messages and which operations they can request.

dvergr is a library and a developer daemon. [Simmis](https://github.com/replikativ/simmis)
is the collaborative application built on it: dvergr has no user interface of
its own. You drive it from a REPL, over MCP or through Telegram.

## REPL quickstart

With JDK 22 or newer and the Clojure CLI, run `clojure -M` from a checkout.
Try two reviewers on the same draft. This example needs no model or API key.

<!-- test:repl -->
```clojure
(require '[dvergr.discourse :as d]
         '[dvergr.runtime.ctx :as ctx]
         '[org.replikativ.spindel.core :as sp])

(defn review [draft]
  (if (re-find #"TODO" draft) "Please finish the TODO" "Ready"))

(defn reviewer [id]
  (d/participant
   {:id id
    :on-message (fn [_ msg]
                  (sp/task {:to (:from msg)
                            :content (review (:content msg))}))}))

(let [room (d/make-room {:id :desk :ctx (ctx/world)})]
  (try
    (d/join room (reviewer :first))
    (d/join room (d/echo :second))
    (d/with-room room
      (mapv :content
            (sp/value (d/fan-out room [:first :second] {:content "Draft A"}))))
    (finally (d/close-room! room))))
;; => ["Ready" "echo: Draft A"]
```

Change `"Draft A"` to `"Draft A TODO"` and evaluate the `let` again.
You should get `["Please finish the TODO" "echo: Draft A TODO"]`. Each handler runs as a [Spindel](https://github.com/replikativ/spindel)
task. `fan-out` gives you one computation for both replies, in the order
you named the reviewers. `sp/value` waits at the REPL.

**[Build a review coordinator](doc/getting-started.md)** that remembers
who got each draft, even when replies arrive out of order. Run the finished
[example](examples/room_review.clj) with `clojure -M examples/room_review.clj`.

## What it gives you

- **[Reactive programs](doc/programming-model.md)** wait on streams, read
  changing inputs and request effects. Join a program to a room or drive it
  directly from your application.
- **[An agent harness](doc/agent-harness.md)** runs the model and tool loop,
  manages context, accounts for tokens and spend, and connects each Run to
  its room. Use an API, a subscription transport or a CLI.
- **[A Clojure sandbox with SCI](doc/tools-and-sandbox.md)** gives an agent a
  Clojure REPL through `clojure_eval`. It can define functions, run tests and
  reuse its work across calls in the same session.
- **[Forks](doc/worlds-and-forks.md)** let you try a change on branches of
  registered stores and workspaces, inspect the result and merge or discard it.

## Organisations that program themselves

A room can run a program, not only route messages: an ordinary Spindel task
over the room's inbox that decides who works on what, asks the host for named
effects and exposes checkpoints. An agent can write such a coordinator, or
propose a revised agent definition, a new role or a replacement for itself.
The host installs only reviewed code, pinned by commit and digest, and decides
which effects each program may cause.

Rooms and Runs execute in forkable worlds, so a supervisor can try candidate
programs on forks, score them with certified evaluations and keep, resample or
discard them, using [Foerster](https://github.com/replikativ/foerster) for
search and inference, before a reviewed activation. Budgets are conserved
across every fork and delegation.

- **[Programmable rooms](doc/room-programs.md)**: the contract (RP1–RP6, proposed
  requirements over APIs that are available today)
- **[Room cookbook](doc/room-cookbook.md#inference-and-review)**: runnable recipes,
  from a reviewed coordinator to inference over checkpoints
- **[Speculation and nested inference](doc/design/speculation.md)** and
  **[Runs as worlds of a search](doc/design/runs-as-worlds.md)**: the proposals for
  searches inside searches
- Simmis builds organisation search and team evolution on these.

## Tools and applications

In a work room, an agent can edit files, run tests and use a restricted
shell. The [sandbox library](https://github.com/replikativ/dvergr-sandbox)
includes editable sources for feeds such as RSS and GitHub. Agents can
pull data into a Datahike knowledge graph. The host can supply
[credentials at the HTTP boundary](doc/effects.md#secrets-at-the-boundary).

nREPL, MCP clients, Telegram and Simmis can all connect to one daemon.
Rooms, history and knowledge persist in Datahike. See
[media](doc/media.md) for voice transcription, images and PDF extraction.

## Run the daemon

```bash
git clone https://github.com/replikativ/dvergr.git
cd dvergr
```

[Configure a provider](doc/provider-setup.md) before starting the daemon.
For example, set `ANTHROPIC_API_KEY`, `OPENAI_API_KEY` or `FIREWORKS_API_KEY`,
or sign in with a supported subscription CLI. The
[agent harness guide](doc/agent-harness.md#who-runs-the-tool-loop) explains
which process runs the tools in each mode.

```bash
clojure -M:cli         # daemon and nREPL on port 7888
clojure -M:cli --mcp   # also serve MCP (see doc/mcp.md)
```

Connect an editor or `clj-nrepl-eval -p 7888` and drive the rooms from
there; **Ctrl-C** stops the daemon. To pin a model or configure agents and channels, copy
[config.example.edn](config.example.edn) to `config.local.edn` and follow
the [configuration guide](doc/configuration.md).

**Standalone uberjar** — one file with daemon + nREPL + MCP + Telegram.
CircleCI builds it on every push to `main` and attaches it to a GitHub release,
so you can grab the prebuilt jar from the
[latest release](https://github.com/replikativ/dvergr/releases/latest) — or build
it yourself:

```bash
clojure -T:build harness            # → target/dvergr-<ver>-harness.jar
java -jar dvergr-<ver>-harness.jar  # run it
```

## Benchmark models on your own cases

Prerequisites: a JDK (22 or newer, as CI uses), the [Clojure CLI](https://clojure.org/guides/install_clojure),
git, and [babashka](https://babashka.org) (`bb`, for the MCP relay `bin/dvergr-mcp`). For
subscription models, the `claude` CLI (Claude Code) and/or the `codex` CLI, logged in.

**Where state goes.** Everything dvergr writes lives under one state root, `DVERGR_HOME`
(default `<checkout>/.dvergr`): the stores, logs, the MCP relay's tool cache. `rm -rf` it to
reset. [doc/homes.md](doc/homes.md) has the layout, experiment homes, and moved vs copied homes.

**Claude Code models without your email in their prompts.** With the interactive login the
`claude` CLI adds the signed-in account's email to every prompt. Run `claude setup-token` once
and save the token to `~/.dvergr/secrets/claude-oauth-token` (per user, not under
`DVERGR_HOME`; `DVERGR_CLAUDE_TOKEN_FILE` names another file): `claude-code-*` candidates then
run on that token with an empty config directory and no account details
([details](benchmarks/doc/tau2.md#claude-code-as-the-model-backend)).

**From the shell**, a CSV of past cases (an id, the inputs, the outcome a person recorded)
becomes a case pack, which `room-run` certifies, benchmarks and reports on:

```bash
clojure -M -m dvergr.catalog.casepack-cli cases.csv \
  --id id --inputs description,supplier_country,net_amount \
  --outcome vat_code:exact --outcome vat_amount:number:0.01 --out packs/vat-codes
clojure -M -m dvergr.catalog.room-run packs/vat-codes \
  --models claude-code-haiku,codex-subscription-luna --cases 10
```

`certification.edn` in the pack says which cases can grade an answer and why the others
cannot. `room-run` keeps the experiment in its own home, `--home` (default
`$DVERGR_HOME/workflow-runs/<pack>`, or `workflow-runs/<pack>` without `DVERGR_HOME`);
running it again resumes. stdout has progress and the report; the log is `<home>/dvergr.log`.
The report gives each candidate's pass rate with a 95 % interval, cost, tokens and time, and
compares the candidates **paired**: on the cases both answered, how many each passed where the
other failed, the exact McNemar p and a verdict ("a better", or "no detectable difference at
these cases"); see [doc/running-benchmarks.md](doc/running-benchmarks.md#the-report).

**From an MCP client** (Claude Code, Codex, …), the `bench` profile has the same path as
tools (`room_write` the table, `catalog_cases`, `catalog_benchmark`, `job_status`,
`experiment_report`):

```json
{"mcpServers": {"dvergr": {"type": "stdio", "command": "/path/to/dvergr/bin/dvergr-mcp",
                           "args": ["--profile", "bench"]}}}
```

The relay starts the daemon on first use. The first boot takes about two minutes
(dependencies, then the stores); the tools appear only then. See [doc/mcp.md](doc/mcp.md),
[doc/room-workflows.md](doc/room-workflows.md#case-packs-a-benchmark-from-your-own-history)
and [doc/running-benchmarks.md](doc/running-benchmarks.md).

## Documentation

- **[Getting Started](doc/getting-started.md)** — from a function to a team of reviewers
- **[Programming Model](doc/programming-model.md)** — tasks, rooms, effects and ownership
- **[Agent harness](doc/agent-harness.md)** — follow one message through a tool call and back
- **[Room cookbook](doc/room-cookbook.md)** — run `clojure -M examples/room_review.clj`
  without credentials, then add effects, speakers or nested rooms
- **[Programmable rooms](doc/room-programs.md)** — proposed runtime contract
  for reactive workflows, effect authority, recovery and inference
- **[dvergr on Spindel 0.2](doc/spec-v2.md)** — the accepted, normative contracts
  (entities, ownership, Runs, forks, budgets); where an older page disagrees, this wins
- **[Storage and migration](doc/room-recovery.md)** — choose a journal,
  restore a program and check the acceptance evidence
- **[Runs](doc/runs.md)** — durable agent-turn identity, activity/output
  correlation, lifecycle observation, and targeted cancellation
- **[Agent programs](doc/agent-programs.md)** — immutable specialized-agent
  rosters, Run-backed hiring, Spindel composition, and fork-safe state placement
- **[CLI Reference](doc/cli.md)** — the daemon entry point: flags, persistence,
  logs
- **[Architecture](doc/architecture.md)** — the L0–L7 layer map and a
  per-namespace table, for contributors
- **[Evaluation model](doc/evaluation-model.md)** and
  **[trajectory semantics](doc/trajectory-semantics.md)** — Attempts, Experiments,
  Scorecards, and what sampling an agent's trajectory means
- **[Tools & the SCI sandbox](doc/tools-and-sandbox.md)** — the toolset, the
  workspace agents run code in, and its safety boundaries (incl. credential injection)
- **[Media — voice, vision & files](doc/media.md)** — speech-to-text across
  frontends, image describe/extract, documents, the `/drive` mount
- **[Channels — Telegram](doc/channels.md)** · **[Scheduling](doc/scheduling.md)**
  — bridging a chat surface into Rooms; per-room recurring / `:code` tasks
- **[Doc index](doc/README.md)** — full table of contents

## Examples

Runnable scenarios live in [`examples/`](examples/)
(`clj -M:examples -m scenario-auditor`); the [room cookbook](doc/room-cookbook.md)
walks through them.

For a host that needs to release its own lock before waiting for publication,
split `post!` into admission and completion. Inside a Spindel task use
`d/post` so waiting leaves the world free. For durable agent work see
[Runs and replay](doc/runs.md).

<!-- test:repl -->
```clojure
(require '[dvergr.discourse :as d] '[dvergr.runtime.ctx :as ctx])
(let [room (d/make-room {:id :notes :ctx (ctx/world)})]
  (try
    (let [posted (d/admit-post! room (d/message :me nil "Ready"))]
      @posted
      (mapv :content (d/messages room)))
    (finally (d/close-room! room))))
;; => ["Ready"]
```

## Building blocks

| Namespace | What it provides |
|---|---|
| `dvergr.core` | Compatibility aliases. Use the defining namespaces for new code and REPL reloads. |
| `dvergr.discourse` | Room, participant, post!, ask, fork-room, merge-room |
| `dvergr.room.communication` | Join reviewed SCI programs to a room |
| `dvergr.room.resident` | Drive a continuous program directly from the host |
| `dvergr.chat.agent` | One model exchange and its tool calls |
| `dvergr.runtime.bus` | Pub/sub routing kernel + opinionated buffer policy table |
| `dvergr.discourse.llm` | `llm-agent` — directive-aware participant |
| `dvergr.discourse.generation` | `GenerationHandle` + sync/future/external/streaming adapters |
| `dvergr.agent.roster` | immutable, versioned AgentDefs and Rosters |
| `dvergr.agent.program` | Run-backed interpreters and native Spindel result composition |
| `dvergr.participant.context` | `ParticipantContext` — uniform memory+budget across LLM/human/hybrid |
| `dvergr.discourse.personas` | `researcher`, `coder`, `reviewer` — pre-built agents |
| `dvergr.rooms.forks` | review and settlement of canonical Run worlds retained by `propose_change` |
| `dvergr.cli.main` | `-main` of the daemon: nREPL and, with `--mcp`, MCP |

## Provider setup

From a REPL, check what the current process can use before creating a
model participant.

```clojure
(require '[dvergr.model.providers :as providers])

(providers/ensure-initialized!)
(vec (providers/list-providers))
(providers/default-spec)
```

See [provider setup](doc/provider-setup.md) for custom endpoints,
[the reviewer example](doc/getting-started.md#ask-a-model-to-review) for
a listening participant and [agent programs](doc/agent-programs.md) for
a bounded assignment with its own tools and budget.

## Dependencies

| Library | Role |
|---|---|
| [Spindel](https://github.com/replikativ/spindel) | FRP reactive runtime, CoW context forking, pub/sub |
| [Datahike](https://github.com/replikativ/datahike) | Immutable Datalog database (conversation + knowledge) |
| [Yggdrasil](https://github.com/replikativ/yggdrasil) | Copy-on-write branching across git + Datahike |
| [SCI](https://github.com/babashka/sci) | Sandbox for `clojure_eval` and agent code |
| [babashka/http-client](https://github.com/babashka/http-client) | HTTP client for provider APIs |
| [replikativ/logging](https://github.com/replikativ/logging) | Structured logging (the replikativ facade over Trove) |

> **SCI fork.** Dvergr uses the [replikativ SCI build pinned in deps.edn](deps.edn)
> for resource interruption and forkable interpreter worlds.

## License

Copyright © 2026 Christian Weilbach. Apache License 2.0 — see [LICENSE](LICENSE).
