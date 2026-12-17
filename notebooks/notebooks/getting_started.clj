(ns notebooks.getting-started
  "Live Clay notebook: a from-zero tour of the dvergr.discourse kernel —
   rooms, participants, tagged messages, and capability subscriptions. Runs inline; no API keys, no network."
  (:require [notebooks.support :refer [settle]]
            [dvergr.discourse :as d]
            [dvergr.runtime.ctx :as rctx]
            [org.replikativ.spindel.core :as spindel]
            [scicloj.kindly.v4.kind :as kind]))

;; # Getting started with dvergr

;; authors: Christian Weilbach

;; **dvergr** is a Clojure framework for *continuous-time collaborative
;; multi-agent rooms*. Agents are reactive processes; humans, LLMs, and scripts
;; are participants of the **same shape**; everything composes through tagged
;; messages on a small pub/sub kernel.
;;
;; This notebook builds that kernel up from nothing — no LLM required. Each form
;; runs live; the outputs you see are produced by evaluating the code.

;; ## A room
;;
;; A **Room** is a continuous-time message namespace that owns a world (`:ctx` —
;; a forkable spindel world, `dvergr.runtime.ctx/world`). Room operations take the
;; room explicitly (host code that creates tasks or computations in the room's
;; world binds it with `d/with-room`; the `dvergr.clients.client` surface does this
;; for you — here we work with the raw algebra to see the kernel directly). Closing
;; the room releases its world and joins everything it ran.

(def room (d/make-room {:id :hello :ctx (rctx/world)}))

;; ## A participant
;;
;; A **Participant** has an `:id` (its routing endpoint) and an `:on-message`
;; that returns a task (`spindel/task`) whose value is a reply-spec `{:to … :content …}`
;; (or `nil` to stay silent). The task runs in the room's world, inside the
;; participant's own task. This one just echoes — swap it for
;; `dvergr.discourse.llm/llm-agent` and the shape is identical.

(defn echo-agent [id]
  (d/participant
   {:id id
    :on-message (fn [_p msg]
                  (spindel/task {:to (:from msg) :content (str "you said: " (:content msg))}))}))

(kind/hidden
 (do (d/join room (echo-agent :sage))
     nil))

;; ## Post a message
;;
;; `d/message` builds a message from a sender, recipient and text; `d/post!` routes it. The agent's task
;; runs asynchronously, so we let the engine `settle` before reading the log.

(d/post! room (d/message :you :sage "hello, dvergr"))

(settle "the reply to :you" #(some (fn [m] (= :you (:to m))) (d/log room)))

;; ## Read the log
;;
;; Every post is recorded. The agent's reply is addressed back to `:you`.

(kind/table
 (mapv #(select-keys % [:from :to :content]) (d/log room)))

;; ## Tagged routing — address a *capability*, not a name
;;
;; Messages carry a `:type`. A participant can subscribe to a **tag** in addition
;; to its inbox, so it receives messages it was never directly addressed in. This
;; is how cross-cutting concerns (auditors, budget policies) compose without the
;; sender knowing who handles them.

(def audit-log (atom []))

(kind/hidden
 (let [auditor (d/join room (d/participant
                             {:id :auditor
                              :on-message (fn [_p msg]
                                            (spindel/task (swap! audit-log conj
                                                            (select-keys msg [:type :from :to]))
                                                     nil))}))]
   ;; subscribe the auditor to ALL :metric/cost messages, regardless of :to
   (d/subscribe! room auditor [:type :metric/cost])
   nil))

;; A message tagged `:metric/cost`, addressed to someone else (`:billing`), still
;; reaches the auditor via its tag subscription. (A message with no `:to` at all
;; is a broadcast, which every participant's inbox receives anyway.)

(d/post! room {:type :metric/cost :from :sage :to :billing :payload {:usd 0.02}})

(settle "the auditor to record the cost" #(seq @audit-log))

(kind/table @audit-log)

;; The auditor saw a message addressed to `:billing` — pure tag routing.

;; ## Where to go next
;;
;; - **Humans + agents, fork & merge** — humans as participants, background
;;   tasks, and the propose → accept/reject pattern (`humans_and_agents`).
;; - **Programming model** — capability subscriptions beyond the inbox,
;;   budget escalation via tagged messages + a bus-level policy handler, and
;;   per-consumer buffer/SLA policy on a token stream (`programming_model`).
;; - **Agents and tools** — drive a *real* model with tools
;;   (`agents_and_tools`).

(kind/hidden (d/close-room! room) nil)
