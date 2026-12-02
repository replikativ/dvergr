(ns dvergr.agent.trajectory
  "Certified Attempts as trajectories: training and analysis data
   (doc/evaluation-model.md, \"export successful trajectories\").

   One trajectory per Attempt, plain data (JSON-ready): what was asked (the
   environment and its task), who answered (the candidate and its model), the
   model turns with their tool calls and results, the effects those had on the
   Attempt's world (its receipts: kind, resource, decision, idempotency, a digest
   of each result, no bodies) and the verdict (reward, checks, the verifier's
   trust tier, spend, the judge's spend). Nothing is inferred: every field is
   read from the Attempt, its Run's persisted chat, and its effect log. The
   shape is versioned (`schema`, doc/evaluation-model.md)."
  (:require [clojure.java.io :as io]
            [jsonista.core :as j]
            [dvergr.agent.episode :as episode]
            [dvergr.agent.grounds :as grounds]
            [dvergr.agent.run :as run]
            [dvergr.agent.spend :as agent-spend]
            [dvergr.chat.tool-schema :as tool-schema]
            [dvergr.room.run-traces :as run-traces]
            [dvergr.agent.program :as program]
            [dvergr.chat.context :as chat-context]))

(def schema
  "The version of a trajectory's shape. A trajectory names it (`:schema`); a
   change to its keys or their types is a new version (doc/evaluation-model.md,
   \"Trajectory export\")."
  1)

(defn- text
  "A keyword as the export spells it (`:fs/write` → \"fs/write\"); a string
   as it is; anything else by `str`; nil stays nil."
  [x]
  (cond (nil? x) nil
        (keyword? x) (subs (str x) 1)
        (string? x) x
        :else (str x)))

(defn- millis [x]
  (cond (instance? java.util.Date x) (.getTime ^java.util.Date x)
        (integer? x) (long x)
        :else nil))

(defn- tool-use
  "A stored tool call as the model made it: its id, the tool's name and the
   arguments (`tool-schema/input-entity->args`)."
  [tu]
  {:id (:tool-use/id tu)
   :name (:tool-use/name tu)
   :input (tool-schema/input-entity->args (:tool-use/input tu))})

(defn- message
  "One message of the Run's persisted chat, every one of them in order,
   compacted ones included. Per turn the chat keeps the output tokens of a
   model turn and when it was written; it keeps no per-turn cost, latency,
   input tokens or model (the Attempt's `model` and `spend` are the whole
   Run's). A compaction marks the messages it covered `compacted?` and adds a
   `system` summary, also `compacted?`, that lists them
   (`compacted-message-ids`): what the model saw from then on is the summary
   in their place."
  [m]
  {:id (some-> (:message/id m) str)
   :role (text (:message/role m))
   :content (:message/content m)
   :turn (:message/turn-number m)
   :tool-uses (mapv tool-use (:message/tool-uses m))
   :tool-use-id (:message/tool-use-id m)
   :output-tokens (:message/tokens m)
   :created-at (millis (:message/created-at m))
   :compacted? (boolean (:message/compacted? m))
   :compacted-message-ids (when-let [ids (seq (:message/compacted-message-ids m))]
                            (mapv str ids))})

(defn- receipt [r]
  {:effect (text (:effect r))
   :resource (:resource r)
   :decision (text (:decision r))
   :by (text (:by r))
   :idempotency (text (:idempotency r))
   :digest (some-> (:digest r) text)
   :ms (:ms r)
   :error (some-> (:error r) text)})

(def ^:private token-keys
  "A spend's token dimensions; one not reported is null, not 0."
  [:input :output :cache-read :cache-write :reasoning])

(defn- spend-part
  "A spend or one model's part of it: microdollars, tokens, `priced?`, and
   `notional-microdollars` (what the tokens are worth at list price; the
   cost when no list price applies)."
  [s]
  {:microdollars (:microdollars s 0)
   :tokens (into {} (map (fn [k] [k (get-in s [:tokens k])])) token-keys)
   :priced? (boolean (:priced? s))
   :notional-microdollars (agent-spend/notional-microdollars s)})

(defn- spend
  "A spend (`dvergr.agent.spend`) as plain data, or nil: its parts per model
   by model id."
  [s]
  (when s
    (assoc (spend-part s)
           :by-model (into {} (map (fn [[model part]] [(text model) (spend-part part)]))
                           (:by-model s)))))

(def ^:private max-verification-chars
  "The most of a verifier's measurements a trajectory carries, as EDN."
  16384)

(defn- verification
  "What the verifier measured beside its checks (its `:metrics`), as it is
   when at most `max-verification-chars` as EDN, else `{:truncated true
   :chars n}`."
  [v]
  (when (some? v)
    (let [n (count (pr-str v))]
      (if (<= n max-verification-chars) v {:truncated true :chars n}))))

(defn run-inputs
  "The `run-inputs` of the Run of certified `attempt` (whose content id is its
   `inputs-id`), as the Run stored it in `room` (its control room): the tools
   offered with their schemas, the model's registry entry, the interpreter
   version, the system prompt's id, sandbox extensions; for a protocol Run its
   ref and `:inputs`. Nil when the Run stored none."
  [room attempt]
  (when-let [ref (get-in attempt [:attempt/receipt :attempt/metrics :inputs-ref])]
    (:dvergr/run-inputs (grounds/artifact-value room ref))))

(defn run-context
  "The context the Run of certified `attempt` started its model with, as the
   Run stored it in `room` (its control room, `program/publish-start!`):
   `{:system-prompt :tools :task}` for an LLM Run, `{:protocol
   :protocol-inputs :task}` for a protocol Run; nil when the Run stored none
   (a deterministic or SCI program, an Attempt from before contexts were
   stored, a room without a store)."
  [room attempt]
  (when-let [ref (get-in attempt [:attempt/receipt :attempt/metrics :context-ref])]
    (:dvergr/run-context (grounds/artifact-value room ref))))

(defn trajectory
  "The trajectory of certified `attempt` of `room` (its control room), schema
   `schema`: every key is present, nil when the Attempt has no value for it."
  [room attempt]
  (let [receipt* (:attempt/receipt attempt)
        env (:attempt/environment receipt*)
        metrics (:attempt/metrics receipt*)
        run-id (:attempt/run-id attempt)
        durable (when run-id (run/run room run-id))
        messages (when run-id
                   (chat-context/load-messages (run-traces/connection room) (program/run-chat-id run-id)))]
    {:schema schema
     :attempt (str (:attempt/id attempt))
     ;; the receipt names the environment (id, version, content id); its
     ;; task is the definition's
     :environment {:id (some-> (:environment/id env) str (subs 1))
                   :content-id (some-> (:environment/content-id env) str)
                   :task (get-in attempt [:attempt/environment :environment/task])}
     ;; the workflow bundle the environment was made from (a catalog room
     ;; workflow's content id), when it was
     :bundle (some-> (get-in attempt [:attempt/environment :environment/metadata :bundle]) str)
     :candidate (some-> (get-in attempt [:attempt/agent :agent/id]) str (subs 1))
     :model (:attempt/model receipt*)
     ;; what the Run presented to the candidate (`program/run-inputs`); nil for
     ;; a deterministic program
     :inputs-id (some-> (:inputs-id metrics) str)
     ;; the artifact holding those inputs whole (`attempt_detail`'s `inputs`)
     :inputs-ref (some-> (:inputs-ref metrics) str)
     ;; its cell in an experiment (what a resume keys on, with the candidate
     ;; and the environment's content id), and the Run it ran under (a
     ;; benchmark job's)
     :experiment (some-> (:experiment-content-id metrics) str)
     :repetition (:experiment-repetition metrics)
     :parent-run (some-> (:run/parent durable) str)
     ;; the seed of the environment's injected faults, when it injects any
     :seed (get-in attempt [:attempt/environment :environment/world :effects :faults :seed])
     ;; what the model started with (system prompt, tools offered, task
     ;; prompt): its content id, and the artifact that holds it
     ;; (`attempt_detail`'s `context`); nil for a program with no model
     :context (when-let [id (:context-id metrics)]
                {:id (str id) :ref (some-> (:context-ref metrics) str)})
     :status (some-> (:attempt/status receipt*) name)
     ;; the verdict itself: the verifier's scalar reward and its per-criterion
     ;; checks, always whole (only `verification` is bounded)
     :reward (:attempt/reward receipt*)
     :checks (:attempt/checks receipt*)
     :verification (verification (:verification metrics))
     ;; why it did not complete: :model (the candidate's; a verdict) or a
     ;; fault of the path to the model (re-run), `experiment/verdict?`
     :failure (when-let [{:keys [kind cause]} (:failure metrics)]
                {:kind (text kind) :cause (text cause)})
     :timed-out? (boolean (:timed-out? metrics))
     :verifier-trust (some-> (:verifier-trust metrics) name)
     :started-at (millis (:attempt/started-at receipt*))
     :elapsed-ms (:attempt/elapsed-ms receipt*)
     ;; what became of its world: discarded, review, merged, ...
     :settlement (text (:run/settlement-status durable))
     :spend-microdollars (get-in metrics [:spend :microdollars])
     :spend (spend (:spend metrics))
     ;; judging the Attempt: the experiment's cost, not the candidate's
     :judge-spend (spend (:judge-spend metrics))
     :messages (mapv message messages)
     :effects (mapv receipt (grounds/effect-log room (get-in metrics [:effects :log])))}))

(defn trajectories
  "The trajectories of `room`'s certified Attempts, newest first; `opts` as
   `episode/attempts` (:environment-id, :model, :status, :limit), and
   `:min-reward` to keep only those scoring at least that."
  [room {:keys [min-reward] :as opts}]
  (->> (episode/attempts room (dissoc opts :min-reward))
       (filter #(or (nil? min-reward)
                    (<= min-reward (or (get-in % [:attempt/receipt :attempt/reward]) 0))))
       (mapv #(trajectory room %))))

(defn write-jsonl!
  "Write `trajectories` to `path`, one JSON object per line. Returns the count."
  [path trajectories]
  (io/make-parents (io/file path))
  (with-open [w (io/writer path)]
    (doseq [t trajectories]
      (.write w ^String (j/write-value-as-string t))
      (.write w "\n")))
  (count trajectories))
