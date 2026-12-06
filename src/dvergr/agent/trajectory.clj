(ns dvergr.agent.trajectory
  "Certified Attempts as trajectories: training and analysis data
   (doc/evaluation-model.md, \"Trajectory export\").

   One trajectory per Attempt, schema `schema`, in one of two views:

   - `:narrow`, the default and what a room reader gets: who ran what (the
     candidate, its model, the environment's id, the experiment's opaque id
     and cell), the startup ids (content ids of what the model started with,
     never the values), the verdict (status, reward, the pass of each check
     its verifier declares public, verifier trust, the failure's type),
     timing, spend, settlement, effect counts and one skeleton per message:
     its role, size and the names of the tools it called, each one only when
     it was offered to the Run. Every label in it is one the harness or an
     author declared, never text a model, a verifier or a handler produced.
     No task, message text, reasoning, tool input or result, verifier
     measurement, failure text, effect receipt, or digest but the two
     startup ids.
   - `:full`, which needs room `:admin` (`dvergr.ops`): the narrow keys and
     the rest: the task, the experiment's and the workflow bundle's content
     ids, every check, each message's content, reasoning and tool calls
     (their inputs as the tools got them, and how that is known:
     `input-basis`), the verifier's measurements, the failure's cause, the
     effect receipts.

   Values the schema does not fix go through the value domain of
   `dvergr.agent.trajectory.json`. Nothing is inferred: every field is read
   from the Attempt, its Run, its Run's persisted chat and its effect log."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [datahike.api :as dh]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.episode :as episode]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.grounds :as grounds]
            [dvergr.agent.program :as program]
            [dvergr.agent.run :as run]
            [dvergr.agent.spend :as agent-spend]
            [dvergr.agent.trajectory.json :as json]
            [dvergr.agent.workflow :as workflow]
            [dvergr.artifact :as artifact]
            [dvergr.chat.outcome :as turn-outcome]
            [dvergr.model.provider-errors :as provider-errors]
            [dvergr.chat.context :as chat-context]
            [dvergr.chat.tool-schema :as tool-schema]
            [dvergr.effects :as effects]
            [dvergr.room.run-traces :as run-traces]
            [dvergr.tools :as tools])
  (:import (java.nio.charset CharacterCodingException)
           (java.nio.file CopyOption Files StandardCopyOption)
           (java.nio.file.attribute FileAttribute)))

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

(def task-environment-label
  "The narrow view's `environment.id` of a workflow task given without an id
   (`workflow/task-environment-id?`): its id is a digest of the task."
  "workflow/task")

(defn- millis [x]
  (cond (instance? java.util.Date x) (.getTime ^java.util.Date x)
        (integer? x) (long x)
        :else nil))

(defn- chars-of
  "The size of message content `c` in Unicode code points: of the string, or
   of its EDN when it is not one (content blocks; `artifact/canonical-edn`,
   whatever the caller's printer bindings); 0 for none."
  [c]
  (let [^String s (cond (nil? c) "" (string? c) c :else (artifact/canonical-edn c))]
    (.codePointCount s 0 (.length s))))

;; ---------------------------------------------------------------------------
;; Messages

(defn- call-records
  "The inputs the Run `run-id`'s tool calls were executed with, as its call
   records keep them (`:tool-call/input`, one record per executed call):
   `:exact`, `{[message-id tool-use-id] {position input-edn}}` for a record
   that names its assistant message and the call's index in it, and
   `:legacy`, `{[tool-use-id tool-name] [input-edn …]}` for one written
   before records did."
  [conn run-id]
  (if-not (and conn run-id)
    {}
    (let [db @conn
          rows (dh/q '[:find ?c ?tuid ?name ?input
                       :in $ ?rid
                       :where [?c :tool-call/run-id ?rid] [?c :tool-call/tool-use-id ?tuid]
                       [?c :tool-call/name ?name] [?c :tool-call/input ?input]]
                     db run-id)]
      (reduce (fn [m [c tuid tname input]]
                (let [{:tool-call/keys [message-id position]}
                      (dh/pull db '[:tool-call/message-id :tool-call/position] c)]
                  (if message-id
                    (assoc-in m [:exact [message-id tuid] position] input)
                    (update-in m [:legacy [tuid tname]] (fnil conj []) input))))
              {} rows))))

(defn- recorded-input
  "The call record of tool use `tu` of message `m`: with its index
   (`:tool-use/position`, the occurrence its record names too), the record
   of that message, tool-use id and index; without one (a message written
   before tool uses kept it), the record of that message and tool-use id
   when the message uses the id once (`in-message`, how often it does) and
   has one. A record of another place of the message is never taken. With
   no record of the message and id at all: a record from before records
   named their message, only when it is unambiguous (`uses`: how often the
   Run's messages use that tool-use id and name; one use, one record); else
   nil."
  [records uses in-message m tu]
  (let [k [(:tool-use/id tu) (:tool-use/name tu)]
        exact (get-in records [:exact [(:message/id m) (:tool-use/id tu)]])
        legacy (get-in records [:legacy k])
        position (:tool-use/position tu)]
    (cond
      (seq exact) (cond (some? position) (get exact position)
                        (and (= 1 (get in-message (:tool-use/id tu))) (= 1 (count exact))) (val (first exact)))
      (and (= 1 (get uses k)) (= 1 (count legacy))) (first legacy))))

(defn- tool-uses-of
  "The tool uses of message `m` in its order: by `:tool-use/position` when
   each has one."
  [m]
  (let [tus (:message/tool-uses m)]
    (if (every? :tool-use/position tus) (vec (sort-by :tool-use/position tus)) (vec tus))))

(defn- printed-map
  "The map EDN text `s` holds, or nil: unreadable, not a map, or holding a
   symbol. A tool input is read from JSON and holds no symbol; a text
   printed under a caller's `*print-length*` does (`...`), so it is not
   taken for the input."
  [s]
  (when (string? s)
    (let [v (try (edn/read-string s) (catch Exception _ nil))]
      (when (and (map? v) (not-any? symbol? (tree-seq coll? seq v)))
        v))))

(defn- tool-input
  "The input of tool use `tu` and how it is known (`input-basis`):
   - `call`: as the tool was called with it, read from the Run's call
     record of exactly that occurrence (`recorded`, its EDN);
   - `stored`: as stored, exactly (a tool not registered when it was stored
     keeps its input as EDN; a call without input has `{}`);
   - `schema`: rebuilt from its typed entity with the tool's registered
     schema (`tool-schema/stored-args`): parameter names as declared, nested
     objects included; values as coerced to their declared types, an array
     of scalars as a set, undeclared parameters dropped;
   - `guessed`: the tool is not registered now: names read from the stored
     attributes (`-` read as `_`);
   - `unreadable`: its stored EDN does not read back as an input
     (`printed-map`); the input is null.
   A call record that does not read back is not taken (`printed-map`)."
  [tu recorded]
  (let [entity (:tool-use/input tu)
        tool-name (:tool-use/name tu)
        call (printed-map recorded)]
    (cond
      call [(walk/keywordize-keys call) "call"]
      (nil? entity) [{} "stored"]
      (contains? entity :tool-input.raw/content) (if-let [v (printed-map (:tool-input.raw/content entity))]
                                                   [v "stored"]
                                                   [nil "unreadable"])
      :else (if-let [params (:parameters (get @tools/registry tool-name))]
              [(tool-schema/stored-args entity tool-name params) "schema"]
              [(walk/keywordize-keys (tool-schema/entity->input entity tool-name [])) "guessed"]))))

(defn- message
  "Message `m` of the Run's persisted chat, the `i`th in its durable order
   (`chat-context/read-messages`). Narrow: its skeleton, naming each tool it
   called only when that tool was `offered` to the Run (a name the model
   made up, or mangled, is null: it may be any text). Full: also its
   content, reasoning, turn, the tool calls (`{id, name, input,
   input-basis}`, `tool-input`; `records` the Run's call records, `uses`
   how often each tool-use id and name occurs in the Run), the call
   a tool result answers, its output tokens and when it was written.

   A compaction marks the messages it covered `compacted?` and adds a
   `system` summary, also `compacted?`, that lists them
   (`compacted-message-ids`): from then on the model saw the summary in
   their place."
  [full? offered records uses i m]
  (cond-> {:id (some-> (:message/id m) str)
           :seq i
           :role (text (:message/role m))
           :chars (chars-of (:message/content m))
           :tool-calls (mapv #(let [n (text (:tool-use/name %))] (when (contains? offered n) n))
                             (tool-uses-of m))
           :compacted? (boolean (:message/compacted? m))
           :compacted-message-ids (when-let [ids (seq (:message/compacted-message-ids m))]
                                    (mapv str ids))}
    full? (assoc :content (json/encode (:message/content m))
                 :reasoning (json/encode (:message/reasoning m))
                 :turn (:message/turn-number m)
                 :tool-uses (let [tus (tool-uses-of m)
                                  in-message (frequencies (map :tool-use/id tus))]
                              (mapv (fn [tu]
                                      (let [[input basis] (tool-input tu (recorded-input records uses in-message m tu))]
                                        {:id (text (:tool-use/id tu))
                                         :name (text (:tool-use/name tu))
                                         :input (json/encode input)
                                         :input-basis basis}))
                                    tus))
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
  "The verifier's per-criterion checks as name and pass, by name: those in
   `public` (the ids its verifier declares public), or all for nil."
  [cs public]
  (->> cs
       (keep (fn [[k v]] (when (or (nil? public) (contains? public k))
                           {:name (text k) :pass (true? v)})))
       (sort-by :name)
       vec))

(defn- public-denials
  "Denial counts by handler, as the narrow view names them: an id of
   `effects/public-handler-ids` by its name, any other id (which its handler
   chose, and may derive from what it saw) counted as `other`."
  [denials]
  (when (map? denials)
    (reduce-kv (fn [m by n]
                 (update m (if (contains? effects/public-handler-ids by) (name by) "other")
                         (fnil + 0) n))
               (sorted-map) denials)))

(def ^:private max-verification-chars
  "The most of a verifier's measurements a full trajectory carries, as EDN."
  16384)

(defn- verification
  "What the verifier measured beside its checks (its `:metrics`), in the
   value domain, when at most `max-verification-chars` as EDN
   (`artifact/canonical-edn`); else a `$omitted` marker with its size."
  [v]
  (when (some? v)
    (let [n (count (artifact/canonical-edn v))]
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
        counts {:count (:count totals)
                :denials (if full? (json/encode (:denials totals)) (public-denials (:denials totals)))
                :once (:once totals)}]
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
         conn (when run-id (run-traces/connection room))
         messages (when run-id
                    ;; strict: a failed read fails the trajectory, never
                    ;; passes for an empty chat
                    (chat-context/read-messages conn (program/run-chat-id run-id)))
         ;; the tools the Run was offered, as it recorded them at its start
         ;; (`program`'s `:offered-tools`); none recorded (an older Run,
         ;; a protocol), no name is shown
         offered (let [names (:offered-tools metrics)]
                   (if (and (vector? names) (every? string? names)) (set names) #{}))
         ;; an owned metric (`environment/owned-metric-types`) of its type,
         ;; else nil: an older receipt's may be anything
         owned (fn [k] (let [v (get metrics k)] (when ((get environment/owned-metric-types k) v) v)))
         records (if (and full? (seq messages)) (call-records conn run-id) {})
         uses (when full?
                (frequencies (for [m messages tu (:message/tool-uses m)]
                               [(:tool-use/id tu) (:tool-use/name tu)])))
         seed (get-in definition [:environment/world :effects :faults :seed])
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
       :environment (cond-> {:id (let [id (or (:environment/id env) (:environment/id definition))]
                                   ;; a workflow task's id is a digest of
                                   ;; the task: narrow names its kind only
                                   (if (and (not full?) (workflow/task-environment-id? id))
                                     task-environment-label
                                     (text id)))}
                      ;; the case's content id hashes its task; the task is
                      ;; the definition's (the receipt only names it)
                      full? (assoc :content-id (some-> (or (:environment/content-id env)
                                                           (:environment/content-id definition))
                                                       str)
                                   :task (json/encode (:environment/task definition))))
       ;; its experiment, by its opaque id in the room
       ;; (`dvergr.room.store/-experiment-key!`), and its cell
       :experiment (some-> (owned :experiment-key) str)
       :repetition (owned :experiment-repetition)
       ;; the seed of the environment's injected faults, when it injects
       ;; any: an integer a JSON reader reads exactly (the evaluation
       ;; refuses another), else null
       :seed (when (json/safe-integer? seed) (long seed))
       ;; what the model started with, by content id only: `context-id` names
       ;; the system prompt as sent, the tools offered and the task,
       ;; `inputs-id` what the Run resolved at its start
       ;; (`program/run-inputs`); `drift` when a model's registry entry
       ;; changed during the Run
       :startup {:context-id (some-> (owned :context-id) str)
                 :inputs-id (some-> (owned :inputs-id) str)
                 :drift (true? (:inputs-drifted? metrics))}
       :status (text (:attempt/status receipt*))
       :verdict? (boolean (experiment/verdict? attempt))
       ;; a JSON number: certified as a double (`environment/make-attempt-receipt`)
       :reward (some-> (:attempt/reward receipt*) double)
       :checks (checks (:attempt/checks receipt*)
                       (when-not full? (set (:public-checks metrics))))
       :verifier-trust (text (:verifier-trust metrics))
       :timed-out? (boolean (:timed-out? metrics))
       ;; why it did not complete: `model` (the candidate's own failure, a
       ;; verdict) or a fault of the path to the model
       :failure (when failure
                  ;; a kind of `failure-kinds`: an older receipt's
                  ;; other kind is `unclassified`
                  (cond-> {:type (let [k (:kind failure)]
                                   (if (contains? provider-errors/failure-kinds k) (name k) "unclassified"))}
                    ;; as the receipt retains it: an older receipt's raw
                    ;; text is `unclassified`
                    full? (assoc :cause (json/encode (:cause (provider-errors/retained-failure
                                                              failure turn-outcome/harness-causes))))))
       :started-at (millis (:attempt/started-at receipt*))
       :elapsed-ms (:attempt/elapsed-ms receipt*)
       :spend (spend (:spend metrics))
       ;; judging the Attempt: the experiment's cost, not the candidate's
       :judge-spend (spend (:judge-spend metrics))
       ;; live: what became of its world when this was read
       :settlement {:status (text (:run/settlement-status durable))
                    :observed-at (or observed-at (System/currentTimeMillis))}
       :effects (effects room attempt full?)
       :messages (into [] (map-indexed (partial message full? offered records uses)) messages)
       ;; request capture is a later, opt-in step: no Run records one yet
       :capture {:status "disabled"}}
       full? (assoc :verification (verification (:verification metrics))
                    ;; content ids: digests that confirm a guessed experiment
                    ;; definition (its dataset included) or workflow bundle
                    :experiment-content-id (some-> (owned :experiment-content-id) str)
                    :bundle (some-> (get-in definition [:environment/metadata :bundle]) str))))))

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

(defn- failure-reason
  "Why an export failed, as a word that names neither a path nor data."
  [^Throwable t]
  (cond (instance? CharacterCodingException t) "malformed-text"
        (instance? java.io.IOException t) "io"
        :else "error"))

(defn write-jsonl!
  "Write `header` and then `trajectories` (a seq, realized one at a time) to
   `path`, one JSON object per line in UTF-8. Returns how many trajectories
   it wrote. The file is published whole or not at all: the lines go to a
   temporary file beside `path` that replaces it only once complete, so a
   failure leaves an earlier export at `path` as it was. A failure throws
   `::export-failed`, whose message names neither the path nor the data
   (`:reason`: `malformed-text`, a string that is not well-formed UTF-16;
   `io`; `error`)."
  [path header trajectories]
  (let [target (.toAbsolutePath (.toPath (io/file path)))
        dir (.getParent target)
        _ (Files/createDirectories dir (make-array FileAttribute 0))
        tmp (Files/createTempFile dir ".export-" ".jsonl.tmp" (make-array FileAttribute 0))]
    (try
      (let [n (with-open [w (json/writer (.toFile tmp))]
                (json/write-line! w header)
                (reduce (fn [n t] (json/write-line! w t) (inc n)) 0 trajectories))]
        (Files/move tmp target (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE
                                                       StandardCopyOption/REPLACE_EXISTING]))
        n)
      (catch Throwable t
        (Files/deleteIfExists tmp)
        (when (instance? InterruptedException t) (throw t))
        (throw (ex-info "Trajectory export failed; no file was written"
                        {:type ::export-failed :reason (failure-reason t)}
                        t))))))

(defn export!
  "Export `room`'s certified Attempts selected by `opts` (as `attempts`) to
   `path`: a header line, then one trajectory per Attempt, streamed and
   published whole (`write-jsonl!`). `opts` also takes `:view`. Returns how
   many trajectories it wrote."
  [room path opts]
  (let [opts (assoc opts :observed-at (or (:observed-at opts) (System/currentTimeMillis)))
        selected (attempts room (dissoc opts :view :observed-at))]
    (write-jsonl! path (header selected opts)
                  (trajectories room selected (select-keys opts [:view :observed-at])))))

(defn read-lines
  "The lines of an export file at `path`, read back as the reference reader
   reads them (`dvergr.agent.trajectory.json/read-line`: string keys, a
   duplicate member or too deep a nesting refused); decode a value-domain
   field with `dvergr.agent.trajectory.json/decode`."
  [path]
  (with-open [r (io/reader path :encoding "UTF-8")]
    (into [] (comp (remove str/blank?) (map json/read-line)) (line-seq r))))
