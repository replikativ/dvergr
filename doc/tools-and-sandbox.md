# Tools & the SCI sandbox

A model requests a tool by name. The [agent harness](agent-harness.md)
dispatches the call and returns its result to the conversation.
One tool, `clojure_eval`, gives the model a persistent Clojure session
in [SCI](https://github.com/babashka/sci). Try the
[two-call example](agent-harness.md#give-the-reviewer-a-clojure-repl).
For a host installing reviewed code as a participant, use the
[room cookbook](room-cookbook.md) instead.

## The tool registry

`dvergr.tools/registry` is an atom of `name → tool-def`. A tool-def is plain data:

```clojure
{:name "read_file"
 :description "..."          ; shown to the LLM
 :parameters  {:type "object" ...}   ; JSON schema (served as :input_schema + :parameters)
 :execute (fn [input ctx] ...)}      ; or :handler (fn [input]) for ctx-free tools
```

`execute` resolves `(:execute tool)`, falling back to `(:handler tool)`, then truncates
the result (~15K tokens, middle-preserving) to protect the context window. Every tool
returns `{:type :success/:error :content "..." :metadata {...}}`.

### Built-in tools (all `register!`ed in `dvergr.tools`)

- **Files & code edits** — `read_file`, `write_file`, `edit_file` (exact-string, must be
  unique), `glob`, `grep`, `clojure_edit` (structural form replace/insert), `code_query`
  (queries a katzen ACSet index built from the Clojure you write this session),
  `clj_kondo` (lint), `run_tests` (clojure.test over the namespaces defined or loaded in
  the agent's SCI session; not Kaocha: it runs no test file from disk until the agent
  loads it).
- **Code eval / shell** — `clojure_eval` (the main one — see below) and `shell` (a
  muschel-jailed bash via `dvergr.intake.bash/run`; read-only commands auto-allowed,
  destructive ones like `sudo`/`rm -rf` auto-denied, output capped at 30000 chars per
  stream; `dvergr.intake.bash/run`'s own default is 8000).
- **Knowledge graph** — `knowledge_search` (fulltext over the room's native Datahike
  `:scriptum` secondary index) and `knowledge_add` (the `[[Entity]]` graph).
- **Tasks** — `task_create`, `task_list`, `task_update` (Datahike-backed `:task/*`).
- **Agent / orchestration** — `spawn_agent` (Run-backed delegation with automatic
  settlement), `propose_change` (the same interpreter with its world retained for
  review), `update_agent_profile` (rewrites an agent's system prompt → actor row),
  `budget` (remaining μ$ / cost estimate).
- **Registered beside `dvergr.tools`** — `llm_call` (a cheap one-shot LLM call,
  `dvergr.tools.llm-call`); `schedule_create`, `schedule_list`, `schedule_cancel` (the
  current room's schedules, `dvergr.scheduler.tools`, which the daemon requires at start;
  see [scheduling.md](scheduling.md)); and `mail_inbox`, `mail_search`, `mail_read`,
  `mail_sync` (`dvergr.intake.mail`, which the daemon requires at start when clojure-mail
  is on the classpath). An agent gets them by listing them in its `:tools`. Registry tools
  are also served over MCP: `clojure_eval` in the `repl` toolset, these and most others in
  `code` ([mcp.md](mcp.md)).
- **Data sources (intake)** — the `dvergr.intake.*` modules: HN, Lobsters, Bluesky,
  Mastodon, dev.to, web fetch/search, YouTube transcripts, Twitter, GitHub, RSS, Zulip,
  plus company/market intel (SEC EDGAR, Companies House, Finnhub, GLEIF, Wikidata,
  crt.sh, Wayback, LinkedIn, Adzuna jobs, arXiv), and mail (`dvergr.mail`,
  `intake.mail`). They are surfaced **inside the sandbox** as namespaces rather than as
  discrete tools.

### Role-scoping = the `:tools` allowlist

There is **no separate role lattice**. An agent's tool set *is* its capability boundary.
`make-context` takes a `:tools` map (name→tool-def); `tool-definitions` offers exactly
that set to the LLM, and `execute` runs **only** that set — no fallback to the global
registry. A hallucinated, forced, or injected call to a tool the agent wasn't handed
returns `"Tool not available to this agent"`. When `:tools` is absent the global
registry is used unrestricted (e.g. an unscoped REPL). A "role" is just a reusable,
named tool set in agent config — plain data.

## The SCI sandbox (`clojure_eval`)

`clojure_eval` runs Clojure in a per-session [SCI](https://github.com/babashka/sci)
context (`dvergr.sandbox`). `(def x 1)` and `(defn …)` persist across evals within the
session; other sessions are isolated. Each call gets a **60s caller deadline** and is
cancellable.

### Surface agents get

- A safe subset of `clojure.core` + `clojure.string/set/walk/edn` and `clojure.test`
  (write + `run-tests` tests fully inside the sandbox).
- A curated set of Java classes (`Math`, `String`, numeric wrappers, exception types,
  `java.time.*`, `UUID`, `Date`). **`System` is deliberately not exposed** (no
  `System/exit`, no `System/getenv` secret leaks).
- **Injected integrated namespaces** (via `setup-agent-namespaces!`), called
  fully-qualified or required and aliased as in babashka. The borrowed surfaces carry
  their real names, so the model's training transfers:
  - `babashka.fs` (path-clamped to the workspace; text I/O is `slurp`/`spit`,
    binary I/O is `read-all-bytes`/`write-bytes`). Every public of the library is
    there, and `fs_parity_test` runs the same code through both. The differences:
    paths and file times are strings; `**/` in a glob also matches the top folder;
    `copy` takes whole folders; `walk-file-tree` passes `{:type …}` as attributes;
    temporary files go to `tmp/` in the workspace; ZIP and GZIP are size-bounded.
    What has no honest meaning in a workspace (`which`, `owner`, permissions, links,
    `home`, and `last-modified-time` where files live in Git) throws and says what
    to do instead,
    `babashka.http-client` (domain-gated), `babashka.process` (`shell`/`sh`, muschel-backed
    and jailed). A command string can use pipes and redirects. A vector and any extra
    arguments are literal words. An options map first or last can set `:dir` and
    `:extra-env` for this command and supply text with `:in`. Both calls return
    `{:exit … :out … :err …}` even on failure. They accept `:continue` and
    `:out :string` or `:err :string` for compatibility. Unsupported options raise
    an error. Other namespaces include `cheshire.core`, `clojure.data.xml` (XXE-safe), `datahike.api` (the real
    API on any conn, e.g. `dvergr.room/*kb*`; the agent aliases it `d` itself),
    `dvergr.codec` (base64, url, html helpers).
  - `dvergr.intake.*` — read-only external SOURCE files in the room repo (cloned from
    the [dvergr-sandbox](https://github.com/replikativ/dvergr-sandbox) stdlib);
    `require` + extend them. e.g. `dvergr.intake.hn`,
    `dvergr.intake.web-fetch` (`fetch-page`), `dvergr.intake.web-search` (`search`),
    `dvergr.intake.github`, `dvergr.intake.youtube` (`get-transcript`), … —
    `(sandbox/overview)` lists the live set.
  - `dvergr.room` — your room: its `*kb*`/`*room*` conns, databases, `fork!`/`merge!`,
    posting to other rooms, `kb-search`. `*room*` (the messages store) is read-only, and
    a database attached on a grant that does not permit writes reads but does not
    transact (Safety boundaries).
  - `dvergr.agent` — rosters, environments and `hire!` (a durable Run
    with an explicit [result handle](agent-programs.md#construct-and-compose),
    available on the host via `dvergr.agent.program/hire!`), `dvergr.tasks` (the task ledger),
    `dvergr.agents` (read-only directory), `dvergr.actors` (register/retire participants,
    assign skills), `dvergr.skills` (find, author, lift, promote), `dvergr.mail` (the room's
    mailbox, when attached).
  - `llm` — cheap one-shot LLM calls (`summarize`/`call`).
  - `doc`, `vision` — media extraction: `doc/extract-text` (PDF/text → string),
    `vision/describe` (image → OCR + description), `vision/extract` (image →
    schema-constrained JSON with per-field verification). Read through the
    chat-ctx's muschel FS, so `/drive` files work; see [media.md](media.md).
  - `dvergr.scheduler` — per-room recurring / one-shot tasks, incl. `:code` schedules
    (see [scheduling.md](scheduling.md)); there is no separate calendar namespace.
  - `code` — what the agent's own files define, use and do, with what it has edited and not
    committed: `uses`, `definitions` and `impact` of a name, `changed` and `affected` by its
    edits, `check`, and `ask` with a question or a Datalog query (see
    [Questions about code](#questions-about-code)).
  - `git` (structured git for the workspace), `dvergr.shell` (the shell's
    `check`/`builtins`/`allowlist`), `env` (env vars, secrets as placeholders),
    `processes` (list and steer your own long-running work).
  - `spindel.comb` / `spindel.sig` / `spindel.work` / `sync` — reactive primitives:

    | Namespace | Exports |
    |---|---|
    | `spindel.comb` | `parallel`, `race`, `timeout`, `timer`, `attempt`, `absolve` |
    | `spindel.sig` | `signal`, `value`, `write!`, `swap!` |
    | `spindel.work` | `latest`, `serial`, `busy`, `parallel`, `controller`, `task`, `submit!`, `snapshot`, `completion`, `close!`, `cancel!` |
    | `sync` | `deferred`, `deliver!`, `mailbox`, `post!`, `semaphore`, `release!`, `permits`, `stream`, `append!`, `close!` |

    Bodies come from `org.replikativ.spindel.core`: `(require
    '[org.replikativ.spindel.core :refer [task spin await track sleep]])`. `task`
    is one-shot work, `spin` a cached computation that may re-run; `await`,
    `track` and `sleep` act inside them. `spindel.comb/timer` is a computation
    that settles after ms; `sleep` suspends the body itself.

    **Retired spellings** fail before any form of the program runs, with an
    error naming the current spelling (`dvergr.sandbox.retired`):
    `org.replikativ.spindel.spin.cps/spin` (use `org.replikativ.spindel.core/task`,
    or `spin` for a reactive computation),
    `org.replikativ.spindel.effects.await/await`
    (`org.replikativ.spindel.core/await`), and
    `spindel.comb/sleep` (`spindel.comb/timer`). This covers submitted code,
    stored SCI programs and workspace files the sandbox loads: stored source
    with a retired spelling fails on its next run, and its author supplies a new
    revision.
  - `sandbox` — runtime self-reflection: `(sandbox/overview)` lists every injected
    namespace with purpose + example + fns; `(sandbox/doc 'datahike.api)` zooms into one.

### Downloading binary files and extracting ZIPs

The workspace is a filesystem, not a Markdown-only store. The same functions
work with Geschichte-backed Memory and the transitional physical adapter:

```clojure
(require '[babashka.http-client :as http] '[babashka.fs :as fs])
(let [response (http/get "https://example.org/dataset.zip"
                         {:as :bytes :max-bytes (* 96 1024 1024)})]
  (when-not (= 200 (:status response))
    (throw (ex-info "Dataset download failed" {:status (:status response)})))
  (fs/write-bytes "data/dataset.zip" (:body response)))
(fs/unzip "data/dataset.zip" "data/dataset")
```

Use `:as :bytes` or `:byte-array` for exact binary data. Default `:as :string`
is text; it cannot round-trip arbitrary binary data. Unsupported response modes
are refused. Streams remain inside the HTTP effect and close on success or
failure. The binary response limit defaults to 128 MiB and may be lowered, not
raised. Domain/SSRF checks, secret egress rules and acquisition correlation
remain in force. Configured secrets directly reflected as raw UTF-8 bytes make
a binary response fail rather than corrupt it by text replacement; this is
not detection of encoded or compressed secrets. Optional acquisition body
capture remains text-only; binary effects have content-based receipt digests,
and saved files have their normal repository content identities.

`fs/read-all-bytes` returns exact bytes (at most 128 MiB); `fs/write-bytes` accepts
bytes and creates missing parents, with only `{:append boolean}` as an optional
write setting. Keep byte arrays inside a local `let`, and return counts or paths
from a tool call, not the dataset itself. Do not base64-decode a text-decoded ZIP.

`fs/unzip` reads one private bounded copy of its input. The JDK ZIP reader uses
a private temporary file, closed and deleted on return or failure, to validate
the central directory without exposing any host path or handle to SCI. It fully preflights
entry paths, file/directory collisions, actual expanded lengths and entry CRCs
before writing anything. Absolute paths, `..`, Windows path spellings and
sensitive paths are refused. Archive modes are not applied: entries become
ordinary data files/directories, never symlinks or executable programs.
Defaults are 64 MiB per entry, 512 MiB total expansion and 10,000 entries.
`:max-entry-bytes` (ceiling 128 MiB), `:max-total-bytes` (ceiling 512 MiB) and
`:max-entries` (ceiling 10,000) control those bounds. Existing files are refused
unless `:replace-existing true` is supplied. This is rechecked at each write,
but is not an atomic no-overwrite guarantee against other concurrent writers.
Unsupported options are refused.

For a deliberately selected subset, `:extract-fn` receives `{:name string
:size integer}` for each file and includes it when the callback returns truthy.
Unlike the unrestricted babashka adapter, it does not expose a host `ZipEntry`.
Directories are included; excluded files still count toward expansion limits
and have their lengths and CRCs verified. Report deliberate exclusions to the
user. Selection does not silently rename non-portable archive filenames.

Every destination uses the current world's filesystem and ordinary effect
permissions and write-byte quotas. Extraction is not one atomic repository
transaction: an I/O, permission or concurrent-change failure during writing can
leave partial output. Use the room's proposal workflow for discardable changes.
No host archive command, arbitrary Java access or VM is required.

### Memory

A room may hold a limited part of the server's heap. Memory is not spent like money: a value
counts while something keeps it and is given back when nothing does. The sessions of a room, its
forks and the Runs hired in it share one account. The contracts are in
[the specification](spec-v2.md#7a-capacities-added-2026-12-25).

- The default limit is a quarter of the heap (`-Xmx`). A host sets another with
  `(dvergr.room.capacity/set-limits! room {:heap bytes})` whenever it opens the room.
- From 80 % of the limit on, every `clojure_eval` answer tells the agent what the room holds, and
  `(dvergr.room.capacity/on-level! key f)` tells the host, which can tell people.
  `(dvergr.room.capacity/status room)` and the `budget` tool answer at any time.
- In a full room, code that takes more is stopped with an error that says so. Code that frees memory,
  such as `(def big nil)`, still runs. Only a collection can confirm that a room is full, and
  collections are rationed, so code that seems to go over the limit may wait some seconds for one.
  A sixteenth of the limit is always there for an evaluation, to free memory with.
- When the whole heap is still 75 % full after a collection, the running room that holds most is
  stopped if it takes more. The last quarter is for what no room's account shows.

The figures are estimates: a few percent off for tens of megabytes, unreliable below one. A value
counts for the room whose code made it. What a dropped atom, delay, promise or lazy sequence held is given back a
little later than other values, but before code is stopped for it. An atom whose own value refers
back to it counts until its interpreter goes away. A few things are not counted: what
a database's own threads allocate, and memory outside the heap. One call that asks for more than the
heap has left still fails with Java's `OutOfMemoryError`. Work that needs a hard limit belongs in a
process of its own.

A host can provide further capacities, for example what the programs of a room hold in processes of
their own: `(dvergr.room.capacity/provide! :programs {:usage … :set-limit! … :close! … :name … :advice …})`.
They get their limits through `set-limits!`, and `status`, `on-level!`, the `budget` tool and the warnings
to agents show them beside `:heap`. The provider enforces the limit.

Counting needs Linux on x86_64 or aarch64 and costs a few percent on code that allocates a lot. It uses the
JVM's allocation sampler, which one agent at a time can hold: start with `-Ddvergr.memory=off` to
profile allocations with another tool. Without it a warning is logged and nothing is limited.

### Questions about code

`code` answers from the files of the agent's world, read as its file tools read them. `:in` names a
path in another repository than that of the working directory, such as a mounted one.

```clojure
(code/uses "shop.price/total")            ; before a change: who refers to it
(code/impact "shop.price/total")          ; … and to those
(code/changed)                            ; the definitions that you changed
(code/affected {:tests? true})            ; the tests to run
(code/check)                              ; findings that your changes brought
(code/ask :callers "shop.price/total")    ; (code/questions) lists what there is
(code/ask '[:find ?code :in $ % ?name     ; a query of your own, (code/facts "src/shop.clj") shows
            :where [?l :name ?name]       ; what there is to ask for
                   [?site :names ?l]
                   [?site :in ?code]]
          ["clojure.core/slurp"])
```

- An answer is a map with `:rows`, at most 200 unless `:limit` says otherwise, and `:more?` if there
  were more. Their paths begin at `:root`. `:unread` has what could not be read.
- `changed`, `affected` and `check` compare with the files that the agent's world began with, also
  after a commit. `{:since "HEAD"}` compares with a revision, and `(code/check {:all? true})` with
  nothing. Without `:in`, if nothing changed in the repository of the working directory but in
  another one, they are about that one.
- `ask`, `check` and `facts` are about Clojure, `{:python? true}` makes the first two about Python.
  The others know all languages that [lesart](https://github.com/replikativ/lesart) reads, and
  Markdown and Office files if the host has the libraries for these.
- They read and run nothing. No uses found is a hint, not a proof: a macro or a name that is made
  when the program runs can hide one.
- For 25,000 lines of Clojure the first question by name takes 3 seconds, and one about what the code
  does 15, or twice that for `check`, which reads two versions. After that it is a tenth of a second
  until a file changes. There is one long question at a time for all rooms. After 45 seconds an answer
  says to ask again, and meanwhile the work goes on, for 5 minutes at most.
- The work is done on threads of the host and does not count for the [memory](#memory) of a room. To
  check a change of 12,500 lines, a heap of 900 MB was enough. More than 16 MB of code are refused, and so
  is a question that finds more than 60 million values on its way.
- The host needs `org.replikativ/geschichte` only. Indexes are in memory, for the last eight that were
  used (`dvergr.sandbox.ns.code/close-projects!` frees them), and nothing is written to a repository.

### Safety boundaries

- **Denied**: `eval` and `load-file` (and their `clojure.core/*` forms). `load-string`
  and `require` are allowed: they evaluate in the sandbox, `require` resolves source from
  the session's workspace only, and loaded code still sees only the curated classes.
- **No raw file/shell/network.** I/O only goes through the gated namespaces:
  `babashka.fs`/`git` are path-safe (clamped to the workspace); `babashka.process` is the
  muschel jail (workspace rooted at `/`, relative paths only, destructive ops blocked);
  `babashka.http-client` is domain-gated; `env` returns a *placeholder* for any configured
  API key, which the HTTP client substitutes only at the key's bound domain + slot and scrubs from the
  response — so the agent uses keys it never sees (see
  [effects.md, Secrets at the boundary](effects.md#secrets-at-the-boundary)).
- **Resource limits**: an `interrupt-fn` fires at every fn-body entry to honour
  `Thread.interrupt()` (Esc / watchdog) and the room's memory limit (see [Memory](#memory)). A shell command's output is bounded as it is written (four times `:max-out` bytes kept, the rest counted and dropped), and an environment can bound what an attempt writes (`:world :effects {:quota-bytes n}`, doc/effects.md).
  Timeout is enforced by a watchdog thread plus a `future`/deref outer fence, so even a
  non-interruptible blocking syscall unblocks the caller.
- **Databases follow the room's grants.** Sandbox code holds databases as handles
  (`dvergr.room/*kb*`, `*room*`, `db`, `kb`, the guarded `datahike.api/connect`); the
  connection stays with the host. A handle transacts (`d/transact`, `d/transact!`, schema
  included) only while the room's grant on the database permits `:write`
  (`dvergr.system.rooms/grant-permits?`: `:owner` and `:read-write`, or what the host's
  hook answers); otherwise the write throws before it is performed, and the handle is
  asked again at every write, so a grant downgraded or detached later holds at once. A KB
  attached `:read` from another room therefore reads but never writes. Hosts may set
  `(dvergr.system.rooms/set-trunk-write-policy! (fn [room-id system-id] ...))`,
  with registry room and system IDs. Returning `:fork-only` makes that system's trunk
  handles read-only: writes fail with "this room's workflow writes through forks".
  `nil` allows the usual grant checks; passing `nil` to the setter removes the hook.
  There is no default policy. The check applies to held database handles, database
  discovery, `room_write` file batches and sandbox/tool effect gates. Fork Rooms
  (`dvergr.rooms.forks/fork?`) still write and merge under the room's grants. The room's messages
  store is never written through a handle, whatever its grant: messages go through
  `dvergr.room/post!`, which records the author. `(dvergr.room/databases)` says which is
  which (`:writable?`). `d/delete-database` deletes only a data DB the room holds as
  `:owner`, and `dvergr.room/gc!` collects only the systems the room may write (it starts
  the collections and returns `{system-id :started}`; while storage GC is off, the default,
  only `{:dry-run? true}`, doc/homes.md); a store attached `:read`, or one
  detached since, is its owner's to delete and collect. A fork does not carry a write
  past a grant either: merging a fork that changed a database the room may no longer
  write (`dvergr.system.rooms/assert-merge-permitted!`, in `dvergr.discourse/merge-room`;
  datoms added or retracted) is refused, and the fork can be discarded. The grants that
  decide are those of the durable room the fork descends from, recorded on the fork
  when it is made, and a fork merges only into the room it was forked from. The handle offers nothing else:
  no `swap!`/`reset!`, no `:store`, no field access, no `load-entities` (not mirrored).
  `dvergr.sandbox.grant-write-test` runs each of these attacks against a provisioned room.
- **Gated deps**: `clojure.repl.deps/add-libs` is available (`dvergr.sandbox.deps`) but
  every request waits for an operator's decision (nothing auto-approves; a `:local/root`
  source is refused, since it stays writable after approval). After a successful load the
  agent may require exactly the namespaces the new jars provide, bound to the loaded
  source; a hard denylist (host eval, REPL servers, raw HTTP, the real XML parser)
  applies on top. Libraries the daemon already ships are requirable only through the
  namespace allowlist.

### Real programs in the shell: the jail (bubblewrap)

The room shell runs muschel builtins over the virtual worktree; it has no network (`curl` and
`wget` are not its builtins) and no external binaries by default. A daemon may give it real
programs, jailed:

```clojure
:shell {:jail {:commands ["python3" "pytest"] :mem-max "2G" :tasks-max 256 :cpu-quota "200%"
               :timeout-ms 600000 :packages {}}}
```

A host can decide per room instead, with `dvergr.intake.jail/register!`. It is asked at
every command, so that a change holds from the next one on, and can have a function called
after each program (`:on-exit`), with the exit code and the files that the program left.

A listed command runs under bubblewrap: no network, no other processes, no capabilities,
only `/usr` and `/etc` read-only, cgroup limits through `systemd-run --user`, and at most
`:timeout-ms` (ten minutes). It gets variables that the agent exported in the shell and none
of the daemon's, which has keys in its environment. Without bubblewrap on the host, the
setting is ignored and the commands stay unavailable. The program runs inside the shell's
`:process/run` effect, and with no network cannot reach past the sandbox's HTTP boundary.
Bubblewrap shares the kernel with the host. It is for rooms whose members you trust.

A host that has something stronger, such as a virtual machine per room, names it with `:run`
in what it registers. That function gets the arguments of `dvergr.intake.jail/run!`, the
project's directory among them, and returns the exit code. Everything around it stays: which
commands there are, the files that go in and come back, `:timeout-ms` and `:on-exit`. It
works without bubblewrap, and keeping the program from the host is then its own job.
`:installed` tells it where the packages of the project are, `{path directory}`, to be read
only, and `:background?` says that the shell does not wait for the program (`server &`), so
that a machine that stays can leave it running. Installing packages is a step of its own
(below), for a program that sees nothing of the room. It runs in bubblewrap, or in what the
host registers as `:once`; a host without either installs none.

#### A way out for programs

A sandbox without a network can have one all the same: a Unix socket with a proxy of the
daemon behind it, a gate (`dvergr.intake.network`). Dvergr installs packages through one, and
a host can give one to the programs that it runs itself. What a gate allows is a policy,
asked again at every connection, and before something passes one that is older than a few seconds
(a connection that allows nothing any more may stay open, but nothing passes):

- `:packages?` lets programs read packages of PyPI, npm, Maven Central and Clojars. They ask the proxy and it asks
  the registries, so programs send nothing but the names of packages. What it got is kept for
  all under the state root (`downloads/`, 10 GB and as much again of what is coming in or being read, the
  least recently used goes first). One gate can read half of that at a time.
- `:hosts` are names that programs connect to on port 443, `*.example.com` for all below one,
  or `:any`. The proxy checks the name and its address and passes on every byte unseen. It does
  not check that this is HTTPS, nor which service answers behind a shared address. A program can
  send what it knows to any such name, so allow those that may have the content of the room.

A host that wants to know how much programs exchange with these names gives the gate a function `:passed`.

A gate never leads to the daemon's own computer, to private networks or to the metadata
services of clouds, whatever the policy says. It resolves names itself and checks the
addresses. These connections are not effects of the room: they pass the sandbox's HTTP
boundary by, and nothing records or replays them.

A program sees one project: the mounted repository that it is started in, at the path it has
in the shell, or else the room's worktree, at `/home/agent`. The project stays virtual
(Geschichte, forked with the room). Each spawn first writes the files that changed into a
disk mirror under the state root (`jail/`, one per workspace), runs, and then brings back
what the program wrote, created or deleted (`dvergr.intake.jail`). A fork's shell has its own
mirrors, and mirrors that nobody used for a day are deleted. One program runs at a time per
project and workspace.

These stay in the mirror, where the next program finds them, and do not come back:

- what a build makes: untracked files that a `.gitignore` names, and directories such as
  `node_modules`, `target` and `__pycache__`;
- symbolic links that a program makes. The syncs run outside the jail and do not follow them.

Files over 10 MB, and more than 5,000 files or 64 MB from one program, do not come back
either, nor does anything where the mount can only be read. The shell says which.

#### Packages

With `:packages {}` (which may name other `:hosts`), `pip install -r requirements.txt` and
`npm install`, `npm install <name>` and `npm ci` work in that shell, as a step of their own
(`dvergr.intake.packages`):

- It sees the files that name the packages (`requirements*.txt`, `pyproject.toml`,
  `package.json` and its lock file) and no others. It has no network either, only a gate
  (above) that leads to `pypi.org`, `files.pythonhosted.org` and `registry.npmjs.org`.
- No code of a package runs in it: Python packages have to come as wheels, and npm does not
  run their scripts. So packages that compile something when they are installed do not work.
- For `pyproject.toml` it installs the dependencies and those of the extras and groups named
  `dev` or `test`. The project itself needs no installation: its directory and its `src` are
  on the path.
- What is installed is kept under the state root (`packages/`) by a digest of what was asked
  for. Every project that asks for the same can read it, and nobody can write to it. It is
  deleted when nothing used it for a month.

## Room-scoping & fork isolation

Tool I/O is anchored to the surrounding room's workspace, not the daemon root. When no
`:cwd` is given, a tool context takes the **Geschichte workspace of the bound execution
context** (`dvergr.substrate.geschichte/current-workspace`) and serves it as the tools'
filesystem, rooted at `/`. A forked room (`:isolation :ctx`) has its own workspace branch,
so `read_file`/`write_file`/`shell` see the fork's files automatically. Likewise
`dvergr.room/*room*` and `*kb*` are the **fork's** Datahike handles: nothing reaches the
parent until the fork is merged. `spawn_agent` and `propose_change` construct ordinary
AgentDefs and call the same Run-backed `hire!` exposed in SCI. Their tool I/O therefore
resolves in the child world automatically. See `doc/worlds-and-forks.md` for the full
value-semantics picture.

Clients outside the room reach the same workspace through the same gates. The MCP and
JSON API ops `room_files`, `room_read` and `room_write` (`dvergr.rooms.files`, see
[mcp.md](mcp.md)) read the room's Geschichte repository, and a `room_write` batch is a
`:git/commit` effect whose writes and removals pass `workspace-write!` and
`workspace-delete!` under the room world's handlers (`files/host-boundary`), so the
world's read-only mode, quota and receipts decide them as they decide an agent's
`write_file` ([effects.md](effects.md)).

Host editors can pass `files/write!` an `:expected-worktree` map covering every
absolute batch path with its opened `{:content uuid :size n :mode n}` entry,
or nil for an absent file. The canonical batch checks it against its own before
snapshot, before effects or writes; a stale editor cannot adopt a newer edit as
its base. This host option is not an additional MCP argument. Its response has
`:applied?` and immutable `:written` entry receipts from the staged index, not a
later worktree read. A handler answering without forwarding does not certify a
save. Existing executable modes survive edits; `:file-modes` permits explicit
regular-file mode preservation when moving a file.

For schema-sensitive edits, the host can additionally pass `:validated-basis`
from `dvergr.rooms.file-tx/capture-basis` on the **fresh Save-time** immutable DB
used for validation. This is a closed backend/store/physical-branch/repository/
Git-ref/commit-id/max-tx DTO, not a predicate or permission. Only one existing
regular-file replacement with `:expected-worktree` is supported; creation,
deletion, multiple files and combination with publication/subtree options refuse
before effects. No parent directories are created. A fixed transaction guard
checks that basis in the same transaction that publishes content/worktree rows,
including identical-content replacements. It does not itself validate a schema
or guarantee that schemas remain unchanged after publication.
Inner forwarding is synchronous, on the calling thread, and closed when the
file effect returns. Repeated forwarding memoizes one native result/error;
skipping that native write cannot certify even an identical-content save.
For this option, `write!`/`write-to!` also reuse the native completion gate to
close outer forwarding before returning. Saved callbacks cannot start a later
batch. Existing writes without this option retain their prior contracts.

The guard compares commit-id and pre-transaction max-tx, not hash/eid/op-count:
transaction clocks and content rows may precede its execution. A private native
refusal witness prevents an unnecessary index reset from undoing another writer's
intervening staging. Handler-thrown lookalikes cannot supply that witness. No
compensation runs for this restricted contract: before native dispatch there
are no owned mutations; after dispatch an exception is conservatively uncertain,
even if the native write returned before a handler failed. Another writer may
have staged changes, or an acknowledgement may have been lost after committing.
Inspect the actual worktree/index before retrying; do not automatically retry.
Failed guards may leave unreferenced content-addressed payloads for normal GC.

Host proposal adopters may also supply `:publication`: a scoped `:identity`,
a synchronous `:authorize!` callback returning literal `true`, and a synchronous
`:before-dispatch!` callback that durably journals the candidate before dispatch.
This is not exposed as an MCP argument or sandbox capability. Identity binds the
operation/intent/actor/manifest UUIDs and repository, store UUID/backend, physical
branch and Git ref; optional proposal and certified Attempt UUIDs bind attribution.
The host must authorize recovery reads too. Receipts confer evidence, not authority.

`dvergr.rooms.publication` stores typed receipt entries and the Geschichte commit/ref
in one guarded transaction. Deletion-directory cleanup is part of that same native
operation. Preparation is validated against the exact transaction basis, and the
prepared index must equal the batch's validated index. Repeated effect forwarding
within the invocation memoizes the physical result or error; it cannot execute a
second batch. An interrupted host joins the one dispatched operation before its
interrupt flag is restored.

On an uncertain dispatched result, retain the application journal and recover the
exact scoped receipt. Never restore files or automatically replay/replan because a
receipt is absent. A duplicate receipt recovers the original winning commit before
stale-editor checks or file mutations, preserving later edits. Post-forward handler
errors retain recovery evidence; skipped forwarding produces no publication receipt.
The workspace monitor serializes participating writers, not every filesystem writer;
the writer-side basis guard is the atomic protection against intervening changes.

## Tools and an Attempt's inputs

What a model is offered is part of what an experiment compares. An LLM Run records an
inputs id (`:attempt/inputs-id`, the content id of `dvergr.agent.program/run-inputs`) that
covers the assembled system prompt and each offered tool's name, description and input
schema, as well as the resolved model. On resume an experiment keeps a cell only while
its candidate's inputs id is the same, so editing the `:description` or `:parameters` of
a tool a candidate is offered, or the sandbox prompt, re-runs that candidate's cells (see
"Resume and inputs ids" in [benchmarks.md](benchmarks.md)).

## Mounts and the `/drive` mount

Beyond the worktree, a host can **union-mount** extra filesystems at absolute
sandbox paths (`muschel.fs.mount`). An agent sees one filesystem: the file tools
(`read_file`, `write_file`, `edit_file`), its SCI session's file functions (`slurp`,
`spit`, `babashka.fs`), its shell and the media fns (`doc/extract-text`, `vision/*`)
all resolve the world's Geschichte workspace at `/` with the same mounts over it.

A mount is a path where something durable appears, and what it names decides what a
write there means:

| A mount names | Built from | A fork's write | Trunk policy |
|---|---|---|---|
| a room system (its Yggdrasil id): a drive-format tree, Datahike file nodes and content-addressed blobs | the asking world's handle of the system, taken on the first operation under the mount | lands on the fork's branch; a merge carries it over, a discard drops it | applies to writes: the effect names the system (`:system-id`) |
| a repository (`mounts/repository` of its Yggdrasil id): a Geschichte repository the world holds, other than its workspace | the asking world's handle of the repository, taken on the first operation under the mount | lands in the fork's branch, uncommitted; a merge carries it over only when the system's merge policy commits it first, a discard drops it | applies to writes, as for a room system |
| a shared filesystem (`mounts/shared`) | a host object outside the world, the same in every world | reaches the host filesystem at once; a discard does not undo it | none: the filesystem enforces its own access |

The room's drive and a host's attached Memories are room systems; mount them as such,
so an Attempt that is discarded leaves them as they were. A shared mount is for what
is read-only or does not belong to a world, and is declared as one. A fork branches a
mounted system only when its agent touches the mount.

A merge carries commits only, and settlement commits the world's own workspace, not a
mounted repository. A host that mounts one therefore registers the system with a merge
policy that commits what a fork wrote before merging it down (`systems/register!`
`:policy` `:merge`), and says so by naming it with `mounts/repository`. A plain system
id naming a repository mounts nothing and logs a warning.

A host registers a mount provider with `dvergr.sandbox.mounts/register!`: a function
of `{:world :room-id}` answering a map of absolute path to mount (a system id,
`(mounts/repository id)` or `(mounts/shared fs)`), or nil when it has nothing yet. A non-empty answer is kept in
the world as plain data (a shared filesystem in a host registry, the world holding a
token), so a room's mounts resolve once per world; a fork inherits the answer and
resolves each system in its own world. A provider registered with `{:per :chat}` is
asked with `:chat-ctx` too, only where a chat is known (the file tools and the shell;
the SCI session has no chat and sees only per-room mounts), and on every composition,
so what one chat may see is never kept for another. A provider that answered nil,
failed or answered malformed (with a warning) is asked again at the next composition.
A system the world does not hold, or a repository not declared as one, is left out with
a warning.

A host can select one repository as the initial directory with
`(mounts/repository id {:working-directory? true})`. File tools, SCI and
fresh shell sessions start there. An explicit shell `cd` persists in that
session only. Absolute paths still address the whole virtual filesystem.
Without a selection the workspace root remains the default. Conflicting
selections fail during composition. Selecting a directory grants no rights.

A provider registered with `:admit` decides every operation under its system and
repository mounts. Before each read (content, metadata, listings) and each write, the
function is called with `{:world :room-id :mount :system :action :path}`, where
`:action` is `:read` or `:write` and `:path` is the path under the mount; the operation
proceeds only when it answers truthy, and it may throw its own refusal. A host uses it
where what an agent may see can change while its world lives (a grant withdrawn during
a Run): the file tools, SCI and the shell all pass it. A shared filesystem enforces its
own access and is not asked.

The file tools and SCI compose their filesystem on each use; the shell (and the media fns,
which read through it) keeps one host per chat and brings its mounts up to date on
each command. A write under a mount is an effect with `:mount` in its resource, and
`:system` and `:system-id` for a system mount; the trunk policy checks such a write
against that system, and none for a shared mount or a system the registry does not
know (one a fork created, where the policy does not apply). A compare-and-write
(`tools/workspace-write!` with `:expect`) refuses a mounted path, since it transacts the
workspace's own repository. `dvergr.sandbox.mounts-test` checks these.

The intended use is a **drive** at `/drive` — a place for files that aren't source
code (channel uploads, generated artifacts, a content-addressed blob store): agents
reach them with the same `ls`/`cat`/`grep`/redirect idioms as any other path.
`dvergr.intake.bash/make-host` still takes explicit `:mounts`. The daemon installs the
built-in drive (`dvergr.drive.*`, `dvergr.drive.integration/install!`) as a per-room
provider: every room's file tools, SCI session and shell see its own drive at
`/drive` once the room has one (a channel upload or `dvergr.drive.core/ensure-room-drive!`
makes it; composing a filesystem never does). A host drive (`:drive-conn-fn`, a
connection outside the world) mounts as a shared filesystem. File contents are
content-addressed blobs in a konserve store, a filestore under `.dvergr/blobs` unless
`:blob-store` in the config names another (e.g. `{:backend :s3 :bucket … :region …}`).
Other hosts (simmis) call the same `install!` — see
[media.md](media.md#files-in--the-drive-mount).
