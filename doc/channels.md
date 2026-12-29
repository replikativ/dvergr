# Channels — Telegram

A **channel** bridges a remote messaging surface into dvergr Rooms: each remote
user gets an actor, each chat gets a per-chat Room, and agent replies flow back
out. Telegram is the reference channel; the same adapter shape
(`dvergr.adapters.core`) backs the others.

## Setup

```clojure
;; config.local.edn
{:telegram      {:token "123456:ABC-…"}   ; or env TELEGRAM_BOT_TOKEN
 :default-agent :var                       ; who answers a DM (default :var)
 :allowed-users [{:id 12345 :username "alice"}]}   ; access control (see below)
```

Create a bot with [@BotFather](https://t.me/BotFather), put its token here (or
in `TELEGRAM_BOT_TOKEN`), and start the daemon. On connect the bot registers its
slash-command menu (`setMyCommands`, derived from `dvergr.ops`).

> **One poller per token.** Telegram allows only a *single* `getUpdates` poller
> per bot token. Running two dvergr instances (or dvergr + another bot) on the
> same token produces `Conflict: terminated by other getUpdates request` and
> messages are split/lost between them. Use one instance, or a separate token
> per instance.

## Access control — the allowlist

Every inbound daemon message is gated by `:allowed-users` **before any side effect**:
an unauthorized sender gets a polite refusal and nothing else runs — no paid
transcription, no file writes, no agent turn. Match by Telegram numeric `:id`
(stable) or `:username`. Who a sender then *is* is the authenticator's
(`dvergr.principal`, doc/mcp.md): by default a sender listed in a non-empty
`:allowed-users` acts as `telegram/<id>`, and only a sender in `:telegram
{:owners [id …]}` (numeric ids only: a username can be changed and reused; the
daemon refuses to start with anything else) acts as the operator (the local principal). With an
empty `:allowed-users` the bot lets messages through the gate but identifies
nobody, so it answers every message with a refusal before any side effect: list
yourself (and as owner, for the operator's commands). Set
`:strict-allowlist? true` to make an empty list deny at the gate already.
The daemon installs both on every start, replacing the previous state, and
`start-from-config!` (what `clojure -M:cli` uses) re-reads the config file, so
removing a user from the config and restarting takes effect.

## What you can send

| Input | Behaviour |
|---|---|
| **Text** | posted into the chat's Room as your user-actor; the room's agent replies |
| **Voice note** | transcribed via [ASR](media.md#speech-to-text-asr) → posted as a `🎤 <transcript>` message, then handled like text; the transcript is echoed back so you see what was heard |
| **Document / photo** | stored in the room's drive at `/drive/telegram/…` and announced with a `📎` note; agents read it at `/drive` |

Voice transcription is wired by the daemon (`telegram-caps :transcribe-fn` →
`dvergr.audio.stt/transcribe`). Documents and photos go to the built-in drive
(`dvergr.drive.integration/store-upload!`; see [media.md](media.md#files-in--the-drive-mount)).

## Rooms & addressing

Each chat maps to a per-chat DM Room whose default participant is
`:default-agent`. A plain message addresses that agent, so it replies. You can
address others or run commands inline:

- `/agents` — list available agents
- `/<agent> do something` — route this message to a specific online agent
- **Ops commands** (`/stats`, `/fork`, `/system`, `/invite`, …) — run against
  *this* chat's room and reply directly (never posted or routed to an agent)
- The unified slash-command registry (`/plan`, `/build`, `/model`, `/skill`, …)
  — the same surface every frontend dispatches through

Executing **tool commands** from Telegram (e.g. `/clojure_eval <agent> …`) is
off by default — Telegram is a remote surface even with the allowlist. Opt in
per bot with `:telegram {:tool-commands? true}`.

## Receiving updates in a host application

An application that keeps its own conversation history can run
`dvergr.channels.telegram/receive-updates!` on a dedicated thread. Give it sole
ownership of that bot. It calls only `getUpdates`. It does not register tools,
run commands, check the daemon's allowlist, post to a Room or send replies.
The host must check the bot, chat, sender and audience before using the data.

```clojure
(require '[dvergr.channels.telegram :as tg])

(defn listen! [token running? store!]
  (tg/receive-updates!
    token {:allowed-updates ["message" "edited_message" "my_chat_member"]
           :running? running?
           :handle! (fn [update]
                      (case (store! update)
                        (:committed :duplicate :ignored) :ack
                        nil))}))
```

The handler sees each complete Bot API update as a map with keyword keys, in
order. Check even an unexpected type, since earlier subscriptions can leave
queued updates. Return `:ack` only after a durable commit or a deliberate
decision to ignore the update. A crash before the next poll can replay it.
Recognize duplicates by bot and update ID, and distinguish edits to the same
message. Keep slow work such as transcription out of the handler.

Surface a stopped receiver to the operator. Read `:reason` from the exception
data and resolve the cause before restarting.

| Reason | When the receiver stops |
|---|---|
| `:unacknowledged` | The handler threw or returned something other than `:ack` five times for the same update. No later update was dispatched. |
| `:missing-update` | A failed update disappeared before it could be retried. Mark coverage incomplete. |
| `:poll-failed` | Telegram reported a conflict or access refusal, or five consecutive polls failed. |

[Telegram keeps pending updates for up to 24 hours](https://core.telegram.org/bots/api#getting-updates).
Long outages can lose messages even across a clean restart. An ID gap alone
cannot prove loss. Telegram can choose a new ID after a quiet week.

Use `dvergr.channels.telegram/receive!` for the original normalized message and
callback stream. It skips a message after five handler failures. The daemon
continues to use that stream and runs its handlers asynchronously.

## Daemon internals

- **Polling** — one background long-poll loop (`getUpdates`); each update is
  dispatched **off the poll thread** so a slow message (a voice note blocking on
  download + transcription) can't stall delivery for other chats.
- **Egress** — an agent reply on a Telegram room's bus is mirrored back to the
  chat, labelled with the speaker's name (one bot, many actors), with a
  collapsed blockquote of the turn's tool activity.
- **Long messages** are chunked to Telegram's 4096-char limit at paragraph /
  line / word boundaries.

Slack, Zulip, GitHub, and mail plug in the same way — see
[configuration.md](configuration.md) for their config keys.
