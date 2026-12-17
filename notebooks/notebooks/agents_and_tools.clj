(ns notebooks.agents-and-tools
  "Clay notebook: a REAL LLM agent in a room, using the `clojure_eval` SCI
   sandbox as a tool (`dvergr.discourse.llm/llm-agent` + `dvergr.discourse/ask`).

   Unlike the other notebooks this one needs a model, so it does NOT execute live
   at render time (CI / GitHub Pages have no key). It shows the runnable code and
   a captured example reply, so the book builds anywhere. Paste the code into a
   dvergr REPL with a configured provider to run it yourself."
  (:require [scicloj.kindly.v4.kind :as kind]))

;; # Agents and tools

;; The previous notebooks built the kernel with scripted participants. The point
;; of dvergr is that an **LLM agent is a participant of the same shape** — you
;; swap the scripted `:on-message` for `dvergr.discourse.llm/llm-agent` and
;; nothing else about the room model changes. The agent runs a full turn (model
;; call + tool execution + budget accounting) and posts its reply back like any
;; participant.

;; ## The tool surface: `clojure_eval` *is* the SCI sandbox
;;
;; An agent's main programming surface is **`clojure_eval`** — it evaluates
;; Clojure in an isolated **SCI** context wired to the live dvergr world (rooms,
;; knowledge, intake). It's not a calculator bolted on; it's the same medium the
;; agent is built from, which is what lets an agent inspect and extend the running
;; system. Around it sit the rest of the registry — structured
;; `read_file`/`write_file`/`edit_file`, a test runner, and a **jailed `muschel`
;; shell** (parsed + filesystem-sandboxed, not raw `bash -c`). An agent opts into
;; tools by name via `:tools`.

;; ## Build a room with a coding agent
;;
;; `llm-agent` takes an `:id`, a `:spec` (provider + model + system prompt), and a
;; set of `:tools` (names from the `dvergr.tools` registry). Here the agent gets
;; `clojure_eval` so it can *compute* the answer in the sandbox rather than guess
;; it. `ask` posts a message and awaits exactly one reply (a computation of the
;; reply Message); `with-room` binds the room's world where the host creates it,
;; and `spindel/value` demands it.

(kind/code
 (pr-str
  '(do
     (require '[dvergr.discourse :as d :refer [with-room]]
              '[dvergr.discourse.llm :as llm]
              '[dvergr.model.providers :as providers]
              '[dvergr.runtime.ctx :as rctx]
              '[org.replikativ.spindel.combinators :as comb]
              '[org.replikativ.spindel.core :as spindel])
     (providers/ensure-initialized!)
     (let [spec (or (providers/default-spec)
                    (throw (ex-info "Configure a model provider first" {})))
           spec (assoc spec :system-prompt "You are a terse Clojure assistant. Use clojure_eval to compute.")
           room (d/make-room {:id :agent-demo :ctx (rctx/world)})]
       (try
         (d/join room (llm/llm-agent {:id :coder :spec spec :tools #{:clojure_eval}}))
         (with-room room
           (-> (comb/timeout (d/ask room :coder
                                  {:content "What is 17 * 23? Compute it with clojure_eval."})
                           90000 {:content "[timed out]"})
               spindel/value :content))
         (finally (d/close-room! room)))))))

;; ## Example reply
;;
;; The agent receives the question, calls `clojure_eval` to evaluate `(* 17 23)`
;; in the SCI sandbox, and replies with the computed result:

(kind/md "> **391** — computed with `clojure_eval`, not guessed.")

;; A full model-plus-tool turn, driven through the same `room` / `ask` primitives
;; as the scripted notebooks. (This block is a captured example — the notebook
;; doesn't call a model at render time; run the code above at a REPL to reproduce
;; it.)

;; ## Budgets and context, automatically
;;
;; Two things happen around that turn without any extra code:
;;
;; - **Budget accounting.** Dvergr tracks reported token usage and prices
;;   model requests in microdollars. At budget exhaustion the listener ends
;;   its turn and records a warning. Raise the budget and send another message
;;   to continue. The scripted policy in the previous example is optional.
;; - **Context management.** As the model's window fills, the harness can
;;   prune older tool outputs and summarize eligible messages. A summary
;;   request has its own cost. Protected content can still exceed the window.
;;   See [the agent harness](https://github.com/replikativ/dvergr/blob/main/doc/agent-harness.md).
;;
;; Everything composable about the kernel — tagged routing, forks, budgets,
;; streaming — applies unchanged to LLM agents. To give this agent a sandboxed
;; shell or file tools, add their names to `:tools` (e.g. `#{:clojure_eval :shell
;; :read_file}`); the turn loop dispatches them the same way.
