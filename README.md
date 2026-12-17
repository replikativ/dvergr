# ⚒️ dvergr

[![Clojars Project](https://img.shields.io/clojars/v/org.replikativ/dvergr.svg)](https://clojars.org/org.replikativ/dvergr)
[![CircleCI](https://circleci.com/gh/replikativ/dvergr.svg?style=shield)](https://circleci.com/gh/replikativ/dvergr)
[![Slack](https://img.shields.io/badge/slack-join_chat-brightgreen.svg)](https://clojurians.slack.com/archives/C09622F337D)
[![Docs](https://img.shields.io/badge/docs-clay_notebooks-blue.svg)](https://replikativ.github.io/dvergr/)

**Program agents in Clojure.** Give a function a message and have it
reply. Give a running program a stream of messages and it can coordinate a
team, remember unfinished work and change course while it runs.

A **room** connects participants by name. A reviewer can be a Clojure
function, a person at a terminal or a model with tools. The coordinator
sends the same message to each. Your application decides which participants
to install, where they can send messages and which operations they can request.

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

## Tools and applications

In a work room, an agent can edit files, run tests and use a restricted
shell. The [sandbox library](https://github.com/replikativ/dvergr-sandbox)
includes editable sources for feeds such as RSS and GitHub. Agents can
pull data into a Datahike knowledge graph. The host can supply
[credentials at the HTTP boundary](doc/effects.md#secrets-at-the-boundary).

The terminal, web dashboard, Telegram and nREPL can all connect to one
daemon. Rooms, history and knowledge persist in Datahike. See
[media](doc/media.md) for voice input, images and PDF extraction.

## See it

| Web dashboard | Terminal UI |
|:---:|:---:|
| [![web dashboard](doc/img/web.png)](doc/img/web.png) | [![terminal UI](doc/img/tui.png)](doc/img/tui.png) |

A room with its agents, live token cost, and collapsible thinking/tool activity —
the same rooms, in the browser or the terminal.

## Chat with a model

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
clojure -M:cli                 # daemon, nREPL on port 7888 and terminal chat
clojure -M:cli --no-tui --web  # alternative with a web dashboard
```

In the terminal, type a message and press **Enter**. **Ctrl-C** quits.
To pin a model or configure agents and channels, copy
[config.example.edn](config.example.edn) to `config.local.edn` and follow
the [configuration guide](doc/configuration.md).

**Standalone uberjar** — one file with daemon + nREPL + TUI + web + Telegram.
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
- **[Storage and migration](doc/room-recovery.md)** — choose a journal,
  restore a program and check the acceptance evidence
- **[Runs](doc/runs.md)** — durable agent-turn identity, activity/output
  correlation, lifecycle observation, and targeted cancellation
- **[Agent programs](doc/agent-programs.md)** — immutable specialized-agent
  rosters, Run-backed hiring, Spindel composition, and fork-safe state placement
- **[CLI Reference](doc/cli.md)** — `dvergr-cli` keys, persistence,
  provider config
- **[Architecture](doc/architecture.md)** — the formal model: rooms,
  the pub/sub bus, agents as reactive processes, ToM via substrate fork
- **[Tools & the SCI sandbox](doc/tools-and-sandbox.md)** — the toolset, the
  workspace agents run code in, and its safety boundaries (incl. credential injection)
- **[Media — voice, vision & files](doc/media.md)** — speech-to-text across
  frontends, image describe/extract, documents, the `/drive` mount
- **[Channels — Telegram](doc/channels.md)** · **[Scheduling](doc/scheduling.md)**
  — bridging a chat surface into Rooms; per-room recurring / `:code` tasks
- **[Doc index](doc/README.md)** — full table of contents

## Example notebooks

Literate, live-running [Clay](https://scicloj.github.io/clay/) notebooks — each
builds and runs a real room inline. Browse them rendered at
[replikativ.github.io/dvergr](https://replikativ.github.io/dvergr/), or open the
source in your editor. Build locally with `clj -M:clay -m notebooks.render`
(needs the `quarto` CLI).

| Notebook | What it shows |
|----------|---------------|
| [Getting started](notebooks/notebooks/getting_started.clj) | rooms, participants, `post!`, tagged routing — from zero |
| [Programming model](notebooks/notebooks/programming_model.clj) | the compositional kernel: capability subscriptions, escalation, per-consumer buffer/SLA policy |
| [Humans & agents](notebooks/notebooks/humans_and_agents.clj) | humans as participants, background tasks, propose → accept/reject (fork & merge) |
| [Agents & tools](notebooks/notebooks/agents_and_tools.clj) | a real LLM agent, `clojure_eval` as the SCI sandbox, budgets + context compaction |

The standalone, runnable scenarios these import live in [`examples/`](examples/)
(`clj -M:examples -m scenario-auditor`).

## Building blocks

| Namespace | What it provides |
|---|---|
| `dvergr.core` | Public facade — re-exports the most-used vars |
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
| `dvergr.cli.main` | `-main` of the TUI chat client |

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
| [spindel-tui](https://github.com/replikativ/spindel-tui) | Terminal UI built on JLine + Spindel signals |
| [hato](https://github.com/gnarroway/hato) | HTTP client for provider APIs |
| [Telemere](https://github.com/taoensso/telemere) | Structured logging + observability |

> **SCI fork note.** dvergr directly depends on the published replikativ SCI
> build for resource interruption and forkable interpreter worlds. Upstream SCI
> does not currently include forkable worlds. Maven and git consumers resolve
> the same replikativ implementation:
> ```clojure
> org.replikativ/sci {:mvn/version "0.15.59-replikativ.5"}
> ```

## License

Copyright © 2026 Christian Weilbach. Apache License 2.0 — see [LICENSE](LICENSE).
