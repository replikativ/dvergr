# The daemon entry point

`clojure -M:cli` (`dvergr.cli.main`) starts **the daemon** (the system) and an
**nREPL server** on `:7888`, and with `--mcp` serves MCP. It has no user
interface: drive the rooms from the nREPL, from an MCP client, through Telegram, or
from [Simmis](https://github.com/replikativ/simmis), the application built on dvergr.
The process stays up until it is stopped (**Ctrl-C** or a signal); the shutdown
hook stops the daemon.

## Run

```bash
# From a dvergr checkout — daemon + nREPL(:7888)
clojure -M:cli

# Also serve MCP on the home's socket (clients connect through bin/dvergr-mcp)
clojure -M:cli --mcp
```

### Flags

| Flag | Default | Meaning |
|------|---------|---------|
| `-p`, `--port PORT` | `7888` | nREPL port (written to `.nrepl-port` for editor/`clj-nrepl-eval` auto-discovery); `0` picks a free one |
| `--nrepl-port-file PATH` | `.nrepl-port` | where to write the nREPL port (parent directories are created; a file that cannot be written stops the start with exit code 1) |
| `--mcp` | — | also serve MCP on the home's Unix domain socket (clients connect through `bin/dvergr-mcp`; [mcp.md](mcp.md)). The daemon names its state root in `server/discover`'s `_meta` (`dvergr/home`), and the relay refuses a daemon of another state root |
| `--mcp-tcp` | — | with `--mcp`, also on loopback TCP (off by default: a TCP client sends its token to whoever holds the port) |
| `--mcp-port PORT` | `17888` | MCP TCP port (with `--mcp-tcp`) |
| `-h`, `--help` | — | show usage |

**Provider, model, and agents are not CLI flags** — they come from
`config.local.edn` (with an env fallback). The shipped default leaves the provider
unpinned and auto-selects the best one you have a key or login for (Anthropic →
Fireworks → OpenAI → native Codex subscription → isolated Codex CLI → the local
`claude` CLI). See [provider-setup.md](provider-setup.md) and
[configuration.md](configuration.md).

## From the nREPL

`@dvergr.orchestration.daemon/current-daemon` is the running daemon. Every operation
of the MCP surface is reachable by name through `dvergr.ops/invoke`; in-process code
passes `dvergr.principal/local-principal`:

```clojure
(require '[dvergr.ops :as ops]
         '[dvergr.principal :as principal]
         '[dvergr.orchestration.daemon :as daemon])

(ops/invoke @daemon/current-daemon principal/local-principal :room/list {})
```

`dvergr.core` is the programming facade (rooms, discourse, personas, Runs): the
README's REPL quickstart and [getting-started.md](getting-started.md) use it.

## Persistence

Rooms, their message history, knowledge, and per-agent budget **persist
automatically** in Datahike under the state root (`$DVERGR_HOME`, default `./.dvergr`;
the daemon owns the stores). There
is no save/resume step — restart `clojure -M:cli` and your rooms rehydrate from the
registry + stores, the agent continuing with full conversational state. Forks made
with `:isolation :ctx` carry their own branched stores until merged or discarded.
Rooms that cannot be opened at the start are named on the console; the daemon runs
without them.

(Long conversations are kept in bounds by context compaction — summarize + prune
before a turn as the model's window fills; see [tools-and-sandbox.md](tools-and-sandbox.md).)

## Agents & tools

The **agents joined to each room** are configured in
`config.local.edn` / `resources/agents/*.md` — not a CLI flag. Each agent's tool set
is its capability boundary (a `:tools` allowlist or a role tag like `#{:coding}`);
the default secretary (`var`) routes and chats. See
[programming-model.md](programming-model.md#rooms-and-agents) and
[tools-and-sandbox.md](tools-and-sandbox.md).

## Troubleshooting

**Agent doesn't reply** — make sure a provider is configured (a key in env or
`config.local.edn`). The console shows only the nREPL port and start failures; the
daemon log is `dvergr.log` in the state root (`$DVERGR_HOME`, default `./.dvergr`).
List registered models with `(dvergr.model.registry/list-models)` over the nREPL.

## See also

- **[Getting Started](getting-started.md)** — REPL tutorial
- **[Configuration](configuration.md)** — config + the `.dvergr/` state layout
- **[MCP](mcp.md)** — the MCP server, its profiles and the relay
- **[Programming Model](programming-model.md)** — rooms, addressing and forks
