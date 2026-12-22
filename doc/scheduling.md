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

## Code handoff and recovery

The due row remains pending until a child is ready to evaluate. The
[occurrence journal](../src/dvergr/scheduler/occurrence.clj) rechecks the
entire selected definition and its intended instant inside the writer.
Cancellation or replacement before claim invalidates that selection. One
transaction advances the cursor (or deactivates a one-shot) and records
the claim. A late tick uses the existing cadence calculation from that tick.

| Last durable state | Next tick |
| --- | --- |
| Due row only | Offer it again, including after reopen |
| `:claimed` | Hold this schedule. Execution may have produced side effects |
| `:ready` | Retry the saved activity message with its stable ID |
| `:published` | Allow a later slot. Never reevaluate this slot |

From the trusted host, inspect unresolved work.

```clojure
(require '[dvergr.scheduler.occurrence :as occurrence])
(occurrence/outstanding @conn :claimed)
```

Review the schedule ID, intended instant, agent, definition fingerprint
and claim together. The fingerprint excludes the moving cursor and last run.
Cancellation stops future admissions. It cannot undo work already admitted.
After an interrupted evaluation the host must establish physical return and
reconcile effects before calling
`(occurrence/save-result! conn claim activity-line)` with that exact receipt.
This authorizes publication of the supplied line on the next tick. There is
no automatic timeout for reclaiming uncertain work.
The journal stores the activity summary and
does not capture the agent's interpreter or the full workspace basis.
Prompt delivery still uses the room bus and its existing message identity.

## Optional room limit on scheduled work

On a provisioned control room the host can install a nonmonetary Kontor unit
before starting the clock. Give the grant a persistent command UUID.

```clojure
(require '[dvergr.resource :as resource])
(resource/install-unit! room {:symbol resource/schedule-admissions :precision 0})
(resource/mint! room {:id grant-id :resources {resource/schedule-admissions 10M}})
```

Every scheduled code or prompt admission in that room uses one unit, including
fresh timers created by other timers. Reusing a grant ID cannot replenish the
balance. Code claims debit atomically. A prompt consumes its unit before posting
and reuses that debit on retry, even after a lost acknowledgement. With no
units left the slot stays due. Fund a new grant to resume. Existing rooms
without this coordinate retain unmetered scheduling.

This is a room-wide bound on timer admissions. It does not limit direct agent
messages, prevent creation of schedule definitions, or transfer a causal
allowance between rooms. Model spend and Run settlement remain independent.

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

## Observing a room

`(dvergr.scheduler.core/activity room)` reads one database value without
starting a clock or installing schema. It returns active `:plans` in next-fire
order and `:outstanding` code deliveries in intended-time order. A claimed
delivery has no confirmed result yet. A ready delivery has a saved result
awaiting publication. Either can outlive cancellation of the plan.
The snapshot omits code, prompts, results and claim tokens. Authorize the
caller against the room before exposing it. A next-fire instant alone
does not establish that a process is running or that a Run was admitted.
