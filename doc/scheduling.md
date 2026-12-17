# Scheduling

Each scheduled room has its own clock and scheduler task. They run in
the room's world and end when the room closes. Schedules live in the
room's Datahike store (`:schedule/*`) and fork and merge with it. Inherited
schedules stay inert in forks and Run worlds, even if `fire-due!` is
called directly.

Two kinds of scheduled task:

- **Prompt schedule** — posts a message to an agent as a normal turn. The agent
  runs it (with its tools and, usually, an LLM call). Use for "every morning,
  summarize my inbox".
- **`:code` schedule** — evals a Clojure form in the agent's sandbox on each
  fire (deterministic, no LLM turn) and posts the result as a room activity
  message. The **durable-pipeline primitive**: put functions in a namespace in
  your workspace repo, then schedule a call to them. The scheduler starts
  a child task for each due code schedule. Evaluation runs on a host worker
  with a five-minute deadline.

On each tick, the [scheduler](../src/dvergr/rooms/scheduler.clj) calls
`fire-due!` as blocking host work. It queries the store, posts prompt
messages and updates the fired rows off the world thread. A slow store
can delay the scheduler's next tick while other room tasks continue.
A prompt replay uses the same message ID for the same scheduled slot.
For code schedules, the row advances before the evaluation starts.
Account for that gap when planning recovery.

## From an agent's sandbox

```clojure
(require '[dvergr.scheduler :as scheduler])

;; prompt schedules
(scheduler/every :day  "09:00" :huginn  "Run the morning intake sweep")
(scheduler/every :week :monday "14:00" :analyst "Weekly market review")
(scheduler/at "2026-08-01T09:00" :var "One-shot reminder")
(scheduler/interval 900000 :ops "Check the queue")   ; every 15 minutes (ms)

;; code schedule — deterministic, no LLM
(scheduler/create
  {:agent-id :me
   :schedule {:every :day :at "07:00"}
   :code     "(require 'intake.news)(intake.news/scan!)"
   :description "morning news scan"})

(scheduler/list)              ; the room's schedules
(scheduler/cancel schedule-id)
```

## Cadence forms

| Form | Meaning |
|---|---|
| `{:every :day :at "07:00"}` | daily at a wall-clock time |
| `{:every :week :on :monday}` | calendar cadence (day-of-week) |
| `{:every :hour :at "00:15"}` | every hour at a minute past it (the hour of `:at` is ignored); a second, `"00:15:30"`, is kept but fires at the next minute's tick |
| `{:every :hour :n 4}` | every 4 hours — `:n` multiplies a fixed unit |
| `{:interval-ms N}` / `{:every-ms N}` | raw fixed interval |
| `{:at "2026-08-01T09:00" :once true}` | one-shot at an instant (a local datetime is read in `:tz`, default the system zone; `"…Z"` or `"…+02:00"` keeps its own) |

`:n` is a **positive integer** with `:every :minute\|:hour\|:day\|:week` and
means "every N of that unit". It's for fixed intervals, so it can't combine with
a wall-clock `:at` or a calendar `:on`/`:on-day`.

Validation is strict — an **unknown spec key**, a non-positive `:n` or
`:interval-ms`, or an incompatible combination is **rejected loudly** rather
than silently producing the wrong cadence (a silent drop is how `{:every :hour
:n 4}` could once have become an unintended hourly schedule).

## Minute ticks

The [room clock](../src/dvergr/runtime/clock.clj) sleeps until the next
minute boundary and appends the current time truncated to the minute.
The scheduler reads ticks in order. A schedule is due if its
`:schedule/next-fire` is at or before the tick. A schedule set for
09:00:30 first becomes eligible at 09:01. Intervals shorter than one
minute still use this minute-resolution clock.

## From tools and MCP

- **Registry tools.** `schedule_create` (`agent_id`, `task`, `interval_minutes`, at
  least 1; an optional `description`), `schedule_list` and `schedule_cancel` act on
  the current room's schedules (`dvergr.scheduler.tools`, required at daemon start).
  They make prompt schedules at a fixed interval only. An agent has them when its
  `:tools` lists them; over MCP they are in the `code` toolset.
- **`catalog_deploy`** (MCP `bench` toolset). Deploys a room's workflow bundle: it
  creates a prompt schedule in that room (`every` `hour`, `day` or `week`, with an
  optional `at` `HH:MM` and `on` weekday) whose task is the bundle's task with
  `params` filled in, given to `agent`, a participant of the room. The room's REPL
  lists and cancels it like any other (`dvergr.scheduler/list`, `cancel`).

## Programmatic API

Outside the sandbox, `dvergr.scheduler.core` exposes `create-schedule!`,
`cancel-schedule!`, and `list-schedules` on a Room value — the same functions
the sandbox namespace wraps.
