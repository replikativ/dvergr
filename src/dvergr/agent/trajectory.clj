(ns dvergr.agent.trajectory
  "Certified Attempts as trajectories: training and analysis data
   (doc/evaluation-model.md, \"Trajectory export\").

   One trajectory per Attempt, schema `schema`, in one of two views:

   - `:narrow`, the default and what a room reader gets: who ran what (the
     candidate, its model, the environment's id, the experiment cell), the
     startup ids (content ids of what the model started with, never the
     values), the verdict (status, reward, per-check pass, verifier trust,
     the failure's type), timing, spend, settlement, effect counts and one
     skeleton per message: its role, size and the names of the tools it
     called. No task, message text, reasoning, tool input or result,
     verifier measurement, failure text or effect receipt.
   - `:full`, which needs room `:admin` (`dvergr.ops`): the narrow keys and
     the rest: the task, each message's content, reasoning and tool calls as
     the model made them, the verifier's measurements, the failure's cause,
     the effect receipts.

   Values the schema does not fix go through the value domain of
   `dvergr.agent.trajectory.json`. Nothing is inferred: every field is read
   from the Attempt, its Run, its Run's persisted chat and its effect log."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [dvergr.agent.episode :as episode]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.grounds :as grounds]
            [dvergr.agent.program :as program]
            [dvergr.agent.run :as run]
            [dvergr.agent.spend :as agent-spend]
            [dvergr.agent.trajectory.json :as json]
            [dvergr.chat.context :as chat-context]
            [dvergr.chat.tool-schema :as tool-schema]
            [dvergr.room.run-traces :as run-traces]
            [jsonista.core :as j]))

(def schema
  "The version of a trajectory's shape. A trajectory names it (`schema`); a
   change to its keys or their types is a new version (doc/evaluation-model.md,
   \"Trajectory export\")."
  1)

(def views #{:narrow :full})

(defn view
  "The view `v` names (a keyword or a string), `:narrow` for nil; throws for
   anything else."
  [v]
  (let [k (some-> v name keyword)]
    (cond (nil? k) :narrow
          (views k) k
          :else (throw (ex-info (str "Unknown trajectory view: " v) {:type ::unknown-view :view v})))))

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

(defn- chars-of
  "The size of message content `c` in Unicode code points: of the string, or
   of its EDN when it is not one (content blocks); 0 for none."
  [c]
  (let [^String s (cond (nil? c) "" (string? c) c :else (pr-str c))]
    (.codePointCount s 0 (.length s))))

;; ---------------------------------------------------------------------------
;; Messages

(defn- message
  "Message `m` of the Run's persisted chat, the `i`th. Narrow: its skeleton.
   Full: also its content, reasoning, turn, the tool calls as the model made
   them (`{id, name, input}`), the call a tool result answers, its output
   tokens and when it was written.

   A compaction marks the messages it covered `compacted?` and adds a
   `system` summary, also `compacted?`, that lists them
   (`compacted-message-ids`): from then on the model saw the summary in
   their place."
  [full? i m]
  (cond-> {:id (some-> (:message/id m) str)
           :seq i
           :role (text (:message/role m))
           :chars (chars-of (:message/content m))
           :tool-calls (mapv #(text (:tool-use/name %)) (:message/tool-uses m))
           :compacted? (boolean (:message/compacted? m))
           :compacted-message-ids (when-let [ids (seq (:message/compacted-message-ids m))]
                                    (mapv str ids))}
    full? (assoc :content (json/encode (:message/content m))
                 :reasoning (json/encode (:message/reasoning m))
                 :turn (:message/turn-number m)
                 :tool-uses (mapv (fn [tu]
                                    {:id (text (:tool-use/id tu))
                                     :name (text (:tool-use/name tu))
                                     :input (json/encode (tool-schema/input-entity->args (:tool-use/input tu)))})
                                  (:message/tool-uses m))
                 :tool-use-id (text (:message/tool-use-id m))
                 :output-tokens (:message/tokens m)
                 :created-at (millis (:message/created-at m)))))

;; ---------------------------------------------------------------------------
;; Spend

(def ^:private token-keys
  "A spend's token dimensions; one not reported is null, not 0."
  [:input :output :cache-read :cache-write :reasoning])

(def spend-basis
  "What a trajectory's `spend` is: the spend the Attempt's receipt recorded,
   priced with the registry at the time of the Attempt (`dvergr.agent.spend`)."
  "receipt")

(defn- spend-part
  "A spend or one model's part of it: microdollars, tokens, `priced?`, and
   `notional-microdollars` (what the tokens are worth at list price; the
   cost when no list price applies)."
  [s]
  {:microdollars (long (:microdollars s 0))
   :tokens (into {} (map (fn [k] [k (some-> (get-in s [:tokens k]) long)])) token-keys)
   :priced? (boolean (:priced? s))
   :notional-microdollars (long (agent-spend/notional-microdollars s))})

(defn- spend
  "Spend `s` as plain data, or nil: its parts per model by model id (two ids
   spelt alike are one part, folded), labelled with its `basis`."
  [s]
  (when s
    (assoc (spend-part s)
           :by-model (into (sorted-map)
                           (map (fn [[model parts]]
                                  [model (spend-part (if (next parts)
                                                       (agent-spend/total (map #(dissoc (val %) :by-model) parts))
                                                       (val (first parts))))]))
                           (group-by #(text (key %)) (:by-model s)))
           :basis spend-basis)))

;; ---------------------------------------------------------------------------
;; Verdict and effects

(defn- checks
  "The verifier's per-criterion checks as name and pass, by name."
  [cs]
  (->> cs
       (map (fn [[k v]] {:name (text k) :pass (true? v)}))
       (sort-by :name)
       vec))

(def ^:private max-verification-chars
  "The most of a verifier's measurements a full trajectory carries, as EDN."
  16384)

(defn- verification
  "What the verifier measured beside its checks (its `:metrics`), in the
   value domain, when at most `max-verification-chars` as EDN; else a
   `$omitted` marker with its size."
  [v]
  (when (some? v)
    (let [n (count (pr-str v))]
      (if (<= n max-verification-chars)
        (json/encode v)
        {"$omitted" "too-large" "type" "verification" "chars" n}))))

(defn- effects
  "The effect totals of an Attempt (its receipts' count, denials by handler,
   idempotent-once count), or nil when it recorded none. Full: also how
   complete its log is (`grounds/attempt-effects`) and the receipts, no
   bodies."
  [room attempt full?]
  (let [totals (get-in attempt [:attempt/receipt :attempt/metrics :effects])
        counts {:count (:count totals) :denials (json/encode (:denials totals)) :once (:once totals)}]
    (if-not full?
      (when totals counts)
      (let [{:keys [status receipts] :as evidence} (grounds/attempt-effects room attempt)]
        (assoc counts
               :status (name status)
               :retained (:retained totals)
               :exact? (get-in evidence [:totals :exact?])
               :receipts (some->> receipts
                                  (mapv (fn [r]
                                          {:effect (text (:effect r))
                                           :resource (json/encode (:resource r))
                                           :decision (text (:decision r))
                                           :by (text (:by r))
                                           :idempotency (text (:idempotency r))
                                           :digest (some-> (:digest r) text)
                                           :ms (:ms r)
                                           :error (some-> (:error r) text)}))))))))

;; ---------------------------------------------------------------------------
;; One trajectory

(defn trajectory
  "The trajectory of certified `attempt` of `room` (its control room).
   Options: `:view` (`:narrow`, the default, or `:full`) and `:observed-at`
   (when the live field, the settlement, was read, ms since the epoch;
   default now). Every key of its view is present, nil when the Attempt has
   no value for it."
  ([room attempt] (trajectory room attempt {}))
  ([room attempt {:keys [observed-at] :as opts}]
   (let [full? (= :full (view (:view opts)))
         receipt* (:attempt/receipt attempt)
         definition (:attempt/environment attempt)
         env (:attempt/environment receipt*)
         metrics (:attempt/metrics receipt*)
         run-id (:attempt/run-id attempt)
         durable (when run-id (run/run room run-id))
         messages (when run-id
                    (chat-context/load-messages (run-traces/connection room) (program/run-chat-id run-id)))
         failure (:failure metrics)]
     (cond->
      {:type "trajectory"
       :schema schema
       :view (if full? "full" "narrow")
       :attempt (str (:attempt/id attempt))
       :run (some-> run-id str)
       :parent-run (some-> (:run/parent durable) str)
       :candidate (text (get-in attempt [:attempt/agent :agent/id]))
       :model (text (:attempt/model receipt*))
       :environment (cond-> {:id (text (or (:environment/id env) (:environment/id definition)))}
                      ;; the case's content id hashes its task; the task is
                      ;; the definition's (the receipt only names it)
                      full? (assoc :content-id (some-> (or (:environment/content-id env)
                                                           (:environment/content-id definition))
                                                       str)
                                   :task (json/encode (:environment/task definition))))
       ;; its cell in an experiment, what a resume keys on
       :experiment (some-> (:experiment-content-id metrics) str)
       :repetition (:experiment-repetition metrics)
       ;; the seed of the environment's injected faults, when it injects any
       :seed (json/encode (get-in definition [:environment/world :effects :faults :seed]))
       ;; the workflow bundle the environment was made from
       :bundle (some-> (get-in definition [:environment/metadata :bundle]) str)
       ;; what the model started with, by content id only: `context-id` names
       ;; the system prompt as sent, the tools offered and the task,
       ;; `inputs-id` what the Run resolved at its start
       ;; (`program/run-inputs`); `drift` when a model's registry entry
       ;; changed during the Run
       :startup {:context-id (some-> (:context-id metrics) str)
                 :inputs-id (some-> (:inputs-id metrics) str)
                 :drift (boolean (:inputs-drifted? metrics))}
       :status (text (:attempt/status receipt*))
       :verdict? (boolean (experiment/verdict? attempt))
       :reward (json/encode (:attempt/reward receipt*))
       :checks (checks (:attempt/checks receipt*))
       :verifier-trust (text (:verifier-trust metrics))
       :timed-out? (boolean (:timed-out? metrics))
       ;; why it did not complete: `model` (the candidate's own failure, a
       ;; verdict) or a fault of the path to the model
       :failure (when failure
                  (cond-> {:type (text (:kind failure))}
                    full? (assoc :cause (json/encode (:cause failure)))))
       :started-at (millis (:attempt/started-at receipt*))
       :elapsed-ms (:attempt/elapsed-ms receipt*)
       :spend (spend (:spend metrics))
       ;; judging the Attempt: the experiment's cost, not the candidate's
       :judge-spend (spend (:judge-spend metrics))
       ;; live: what became of its world when this was read
       :settlement {:status (text (:run/settlement-status durable))
                    :observed-at (or observed-at (System/currentTimeMillis))}
       :effects (effects room attempt full?)
       :messages (into [] (map-indexed (partial message full?)) messages)
       ;; request capture is a later, opt-in step: no Run records one yet
       :capture {:status "disabled"}}
       full? (assoc :verification (verification (:verification metrics)))))))

;; ---------------------------------------------------------------------------
;; Export

(defn attempts
  "`room`'s certified Attempts, newest first; `opts` as `episode/attempts`
   (:environment-id, :model, :status, :limit), and `:min-reward` to keep
   only those scoring at least that."
  [room {:keys [min-reward] :as opts}]
  (->> (episode/attempts room (dissoc opts :min-reward))
       (filterv #(or (nil? min-reward)
                     (<= min-reward (or (get-in % [:attempt/receipt :attempt/reward]) 0))))))

(defn trajectories
  "The trajectories of `attempts` of `room`, lazily, one at a time; `opts`
   as `trajectory`."
  [room attempts opts]
  (map #(trajectory room % opts) attempts))

(defn header
  "The first line of an export file: the schema, the view, when its live
   fields were read (`basis.observed-at`) and the Attempts whose
   trajectories follow, in order."
  [attempts {:keys [observed-at] :as opts}]
  {:type "header"
   :schema schema
   :view (name (view (:view opts)))
   :basis {:observed-at observed-at}
   :attempts (mapv #(str (:attempt/id %)) attempts)})

(defn write-jsonl!
  "Write `header` and then `trajectories` (a seq, realized one at a time) to
   `path`, one JSON object per line in UTF-8. Returns how many trajectories
   it wrote."
  [path header trajectories]
  (with-open [w (json/writer path)]
    (json/write-line! w header)
    (reduce (fn [n t] (json/write-line! w t) (inc n)) 0 trajectories)))

(defn export!
  "Export `room`'s certified Attempts selected by `opts` (as `attempts`) to
   `path`: a header line, then one trajectory per Attempt, streamed. `opts`
   also takes `:view`. Returns how many trajectories it wrote."
  [room path opts]
  (let [opts (assoc opts :observed-at (or (:observed-at opts) (System/currentTimeMillis)))
        selected (attempts room (dissoc opts :view :observed-at))]
    (write-jsonl! path (header selected opts)
                  (trajectories room selected (select-keys opts [:view :observed-at])))))

(defn read-lines
  "The lines of an export file at `path`, read back as JSON has them: maps
   with string keys (decode a value-domain field with
   `dvergr.agent.trajectory.json/decode`)."
  [path]
  (with-open [r (io/reader path :encoding "UTF-8")]
    (into [] (comp (remove str/blank?) (map j/read-value)) (line-seq r))))
