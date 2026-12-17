# How a model participates in a room

Suppose you ask a reviewer to check a draft for unfinished sections. It
searches the text with Clojure, reads the result and replies “Two TODOs
remain.” You see one reply. The model may have answered twice.

The **harness** is the code that turns a model response into the next
action. It builds the request, executes permitted tools, feeds results back
and decides when to stop. A provider connects that code to a model. Some
CLIs also supply a harness of their own.

## Follow one review

In the [review tutorial](getting-started.md), the coordinator knows the
reviewer by its address, `:first`. When you install an
[LLM participant](../src/dvergr/discourse/llm.clj) there, the usual
dvergr loop looks like this.

```text
room message to :first                       visible in the room
  agent-turn Run
    model request 1 → tool call #1           private working conversation
    clojure_eval #1 → 2
    model request 2 → "Two TODOs remain."
  reply to the coordinator                   visible in the room
```

1. **Admit the message.** The participant's Spindel task owns the work.
   One [Run](runs.md) identifies this activation across model requests,
   tool activity and any final reply. A second participant can keep working
   while the first waits on a provider.
2. **Prepare a request.** The harness selects the active chat history,
   system instructions and tool definitions for this step. The provider
   adapter translates them to its wire format.
3. **Interpret the answer.** For a tool call the model gives a name, input
   and call ID. The [tool dispatcher](../src/dvergr/tools.clj) checks the
   request in the actor's execution context. Dvergr runs a batch in order
   and pairs each result with its call ID. Cancellation between calls
   prevents dispatch of the remaining calls.
4. **Continue or finish.** The [step function](../src/dvergr/chat/agent.clj)
   `run-agent-turn!` handles **one exchange** and its tools. A normal tool
   result leads to `:continue`. The next request includes the result.
   On completion the participant can post a threaded reply. Silence,
   cancellation, budget exhaustion and failures also have
   [explicit outcomes](runs.md#how-a-turn-ends).

The room log tells you what participants said to one another. The chat
context tells you what the model can read next. Follow the Run ID when
diagnosing a missing reply or finding the tool activity behind one.
[Observe and cancel Runs from the REPL](runs.md#repl-use).

## Who runs the tool loop?

| Connection | What runs where |
|---|---|
| Anthropic API, OpenAI API, Fireworks or another OpenAI-compatible endpoint | Dvergr sends requests and interprets the returned tool calls. |
| Native Codex subscription (`:codex-subscription`) | Dvergr sends its history and tools directly to the Responses endpoint. A local login supplies credentials. |
| Codex CLI (`:codex-subscription-cli`) | Dvergr starts an isolated, ephemeral `codex exec` for a request and reads a structured answer. Dvergr keeps the conversation and dispatches the proposed tools. |
| Claude Code in text mode | `claude -p` returns text including any proposed tool calls. Dvergr parses them and drives the next step. |
| Claude Code with a work room, tools and an available MCP relay and server | Claude Code can run several steps inside one invocation. It calls the authorized dvergr tools over [MCP](mcp.md) and returns its final answer. |

In the last case the relay connects the CLI to a specific room. Dvergr
scopes the temporary authorization to the actor, room and tools and revokes
it when the invocation ends. A CLI invocation can therefore hide multiple
model requests. To keep control of each step, a Claude Code AgentDef can
[explicitly select text mode](runs.md#explicit-claude-text-execution).
See [provider setup](provider-setup.md) for login and model selection and
the [Claude Code](../src/dvergr/model/api/claude_code.clj) and
[Codex](../src/dvergr/model/api/codex_subscription.clj) adapters for details.

## Use dvergr from an existing coding agent

The connection can also run in the other direction. When you work in
Claude Code, Codex or Cursor, [connect that client to dvergr over MCP](mcp.md#connecting-a-client).
The client runs its own conversation and chooses when to call a dvergr
tool. The relay forwards each call to the daemon. For example, the client
can evaluate Clojure in a room or start work on a fork and inspect its
cost before merging. The room and its Runs live in dvergr. The client's
own model calls and context management remain with the client.

## Give the reviewer a Clojure REPL

When the host offers `clojure_eval`, the model can write a function in
one tool call and use it again in the same session. Try these as two
evaluations in the [SCI coding sandbox](tools-and-sandbox.md).

<!-- test:repl -->
```clojure
(defn unfinished [draft]
  (count (re-seq #"TODO" draft)))
```

<!-- test:repl -->
```clojure
(unfinished "TODO intro. TODO conclusion.")
;; => 2
```

The tool result goes into the working conversation. The agent can use
the result in a reply, test the function on another draft or save code to
an authorized workspace. A definition in the interpreter alone is session
state. Check the [available namespaces and limits](tools-and-sandbox.md#surface-agents-get)
before relying on a library or host facility.

SCI also evaluates **reviewed room programs**. These are distinct uses.
The host installs the coordinator with an inbox and granted operations.
Calling `clojure_eval` does not install a participant. The room program
runner expects trusted, reviewed source and interpreters. Do not use it
as a sandbox for arbitrary submissions.

## What fits and what costs money?

A long review can run out of context while money remains, or exhaust a
budget while the entire conversation still fits.

- **Context** is the space for the next request. The harness allows for
  instructions, tool schemas and requested output. With automatic
  [compaction](../src/dvergr/chat/compaction.clj) enabled, it first tries
  pruning older tool outputs. If pressure remains it can summarize eligible
  history, preserving recent and important material. A summary identifies
  the messages it covers. This changes the model's active history without
  rewriting the room conversation. If protected content alone is too
  large, the step can end at the context limit.
- **Usage** comes from provider responses. Appending a message or estimating
  its token count for compaction creates no bill. The
  [chat context](../src/dvergr/chat/context.clj) tracks input and output,
  accounts for cache pricing where reported and marks incomplete usage.
  A summary request has usage of its own.
- **Spend** uses model prices and an integer microdollar ledger. A request
  already paid through settlement is counted once. Subscription usage can
  have zero direct price while still consuming tokens and provider quota.
  A spending limit alone cannot bound the number of zero-price requests.
  Use a step limit when you need a finite number of exchanges.

For a concrete example, suppose the first response reports 500 input
tokens and 20 output tokens. The next reports 600 input and 10 output.
You have used 1,100 input tokens and 30 output tokens. The second prompt
can include much of the first one. Their sum measures traffic across
requests, while the next context check considers only what you send next.

With a chat context in hand, inspect `(dvergr.chat.context/get-budget chat-ctx)`.
Look at `:by-type` for resource counts, `:used` for microdollars and
`:unreported-types` for gaps. For a bounded hire, see
[how reservations and retries affect the wallet](room-cookbook.md#what-did-an-exchange-cost).

## Program the decision to continue

The default participant already drives the loop. To intervene between
steps, study the [reviewed speaker](../resources/dvergr/room/examples/speaker.sci).
It samples a preference at a checkpoint, requests one `:exchange` and,
on `:again`, asks for another step. The [host supervisor](../src/dvergr/room/sci_speaker.clj)
checks the trigger ID, step number, budget and limit before dispatch.
A coordinator can thus pause after a tool call while the host retains the
provider connection and spending authority.

Run the [scripted harness tests](../test/dvergr/chat/agent_test.clj)
without a provider. They exercise tool correlation, accounting and a
speaker that pauses after a tool call.

```sh
clojure -M:test --focus dvergr.chat.agent-test
```
