(ns dvergr.agent.trajectory
  "Certified Attempts as trajectories: training and analysis data
   (doc/evaluation-model.md, \"Trajectory export\").

   One trajectory per Attempt, schema `schema`, in one of two views, each a
   malli schema (`narrow-schema`, `full-schema`):

   - `:narrow`, the default and what a room reader gets: who ran what (the
     candidate, its model, the environment's id, the experiment's opaque id
     and cell), the startup ids (content ids of what the model started with,
     never the values), the verdict (status, reward, the pass of each check
     its verifier declares public, verifier trust, the failure's type),
     timing, spend, settlement, effect counts and one skeleton per message:
     its role, size and the names of the tools it called, each one only when
     it was offered to the Run. Every label in it is one the harness or an
     author declared, never text a model, a verifier or a handler produced.
     No task, message text, reasoning, tool argument or result, verifier
     measurement, failure text, effect receipt, or digest but the two
     startup ids.
   - `:full`, which needs room `:admin` (`dvergr.ops`): the narrow keys and
     the rest: the task, the experiment's and the workflow bundle's content
     ids, every check, each message's content, reasoning and tool calls
     (their arguments as the tools got them, and whether exactly:
     `tool-use`), the verifier's measurements, the failure's cause, the
     effect receipts.

   A trajectory is Clojure data: ids are UUIDs, kinds keywords, values the
   values themselves. A file of them is a CBOR sequence (`write-export!`,
   boring): a header, then one trajectory per Attempt.

   The public fields (`environment/public-metric-types`) come from a
   receipt the certification boundary stamped (`environment/public-metric`);
   a receipt from before the stamp shows each of them as nil. Nothing is
   inferred: every field is read from the Attempt, its Run, its Run's
   persisted chat and its effect log."
  (:require [boring.core :as boring]
            [clojure.java.io :as io]
            [clojure.walk :as walk]
            [datahike.api :as dh]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.episode :as episode]
            [dvergr.agent.grounds :as grounds]
            [dvergr.agent.program :as program]
            [dvergr.agent.run :as run]
            [dvergr.agent.spend :as agent-spend]
            [dvergr.agent.workflow :as workflow]
            [dvergr.artifact :as artifact]
            [dvergr.chat.outcome :as turn-outcome]
            [dvergr.model.provider-errors :as provider-errors]
            [dvergr.chat.context :as chat-context]
            [dvergr.chat.tool-schema :as tool-schema]
            [dvergr.effects :as effects]
            [dvergr.room.run-traces :as run-traces]
            [dvergr.tools :as tools])
  (:import (java.io BufferedOutputStream)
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

(def task-environment-label
  "The narrow view's `environment.id` of a workflow task given without an id
   (`workflow/task-environment-id?`): its id is a digest of the task."
  :workflow/task)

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
;; Schemas

(def ^:private SpendPart
  [:map {:closed true}
   [:microdollars :int]
   [:tokens [:map-of :keyword [:maybe :int]]]
   [:priced? :boolean]
   [:notional-microdollars :int]])

(def ^:private Spend
  (into SpendPart [[:by-model [:map-of :string SpendPart]] [:basis [:= :receipt]]]))

(def ^:private narrow-message-keys
  [[:id [:maybe :uuid]]
   [:seq :int]
   [:role [:maybe :keyword]]
   [:chars :int]
   [:tool-calls [:vector [:maybe :string]]]
   [:compacted? :boolean]
   [:compacted-message-ids [:maybe [:vector :uuid]]]])

(def ^:private ToolUse
  [:map {:closed true}
   [:id [:maybe :string]]
   [:name [:maybe :string]]
   [:argument :any]
   [:exact? :boolean]
   [:basis [:enum :call :stored :schema :guessed]]
   [:text {:optional true} :string]])

(defn- trajectory-keys [full?]
  [[:type [:= :trajectory]]
   [:schema [:= schema]]
   [:view [:= (if full? :full :narrow)]]
   [:attempt :uuid]
   [:run [:maybe :uuid]]
   [:parent-run [:maybe :uuid]]
   [:candidate [:maybe :keyword]]
   [:model [:maybe :string]]
   [:environment (if full?
                   [:map {:closed true} [:id [:maybe :keyword]] [:content-id [:maybe :uuid]] [:task :any]]
                   [:map {:closed true} [:id [:maybe :keyword]]])]
   [:experiment [:maybe :uuid]]
   [:repetition [:maybe :int]]
   [:seed [:maybe :int]]
   [:startup [:map {:closed true}
              [:context-id [:maybe :uuid]]
              [:inputs-id [:maybe :uuid]]
              [:drift [:maybe :boolean]]]]
   [:status [:maybe :keyword]]
   [:verdict? [:maybe :boolean]]
   [:reward [:maybe :double]]
   [:checks [:vector [:map {:closed true} [:name :keyword] [:pass :boolean]]]]
   [:verifier-trust [:maybe :keyword]]
   [:timed-out? [:maybe :boolean]]
   [:failure [:maybe (if full?
                       [:map {:closed true} [:type :keyword] [:cause :any]]
                       [:map {:closed true} [:type :keyword]])]]
   [:started-at [:maybe :int]]
   [:elapsed-ms [:maybe :int]]
   [:spend [:maybe Spend]]
   [:judge-spend [:maybe Spend]]
   [:settlement [:map {:closed true} [:status [:maybe :keyword]] [:observed-at :int]]]
   [:effects [:maybe (if full?
                       [:map {:closed true}
                        [:count [:maybe :int]] [:denials :any] [:once [:maybe :int]]
                        [:status [:maybe :keyword]] [:retained [:maybe :int]] [:exact? :any]
                        [:receipts [:maybe [:vector :map]]]]
                       [:map {:closed true}
                        [:count [:maybe :int]] [:denials [:maybe [:map-of :keyword :int]]] [:once [:maybe :int]]])]]
   [:messages [:vector (if full?
                         (into [:map {:closed true}]
                               (concat narrow-message-keys
                                       [[:content :any]
                                        [:reasoning :any]
                                        [:turn [:maybe :int]]
                                        [:tool-uses [:vector ToolUse]]
                                        [:tool-use-id [:maybe :string]]
                                        [:output-tokens [:maybe :int]]
                                        [:created-at [:maybe inst?]]]))
                         (into [:map {:closed true}] narrow-message-keys))]]
   [:capture [:map {:closed true} [:status [:= :disabled]]]]])

(def narrow-schema
  "The malli schema of a narrow trajectory (`trajectory`): exactly these
   keys, each present (nil when the Attempt has no value)."
  (into [:map {:closed true}] (trajectory-keys false)))

(def full-schema
  "The malli schema of a full trajectory: the narrow keys, a full
   environment, effects and messages, and the full keys."
  (into [:map {:closed true}]
        (concat (trajectory-keys true)
                [[:verification :any]
                 [:experiment-content-id [:maybe :uuid]]
                 [:bundle :any]])))

(def header-schema
  "The malli schema of an export file's first item (`header`)."
  [:map {:closed true}
   [:type [:= :header]]
   [:schema [:= schema]]
   [:view [:enum :narrow :full]]
   [:basis [:map {:closed true} [:observed-at :int]]]
   [:attempts [:vector :uuid]]])

;; ---------------------------------------------------------------------------
;; Messages

(def ^:private argument-limits
  "How deep and how many items an exported argument's decoding may go."
  {:max-depth 64 :max-items 1000000})

(defn- call-records
  "The calls of Run `run-id` as its call records keep them (one record per
   dispatched call): `:exact`, `{[message-id tool-use-id position] [record
   …]}` for records that name their assistant message and the call's index
   in it, and `:legacy`, `{[tool-use-id tool-name] [record …]}` for those
   written before records did. A record is `{:argument bytes :exact?
   bool :text edn-text}`; `:argument` only for records written with it."
  [conn run-id]
  (if-not (and conn run-id)
    {}
    (let [db @conn
          ids (dh/q '[:find [?c ...] :in $ ?rid :where [?c :tool-call/run-id ?rid]] db run-id)]
      (reduce (fn [m c]
                (let [{:tool-call/keys [message-id position tool-use-id name input argument exact?]}
                      (dh/pull db [:tool-call/message-id :tool-call/position :tool-call/tool-use-id
                                   :tool-call/name :tool-call/input :tool-call/argument :tool-call/exact?]
                               c)
                      record {:argument argument :exact? (true? exact?) :text input}]
                  (cond
                    (nil? tool-use-id) m
                    message-id (update-in m [:exact [message-id tool-use-id position]] (fnil conj []) record)
                    :else (update-in m [:legacy [tool-use-id name]] (fnil conj []) record))))
              {} ids))))

(defn- recorded-call
  "The call record of tool use `tu` of message `m`, and whether it is that
   occurrence's for certain: `[record unique?]`, or nil.

   With the tool use's index (`:tool-use/position`), the record at exactly
   (message, tool-use id, index); it is certain when it is the only one
   there. Without an index (a message written before tool uses kept one),
   the record of that message and id when the message uses the id once
   (`in-message`) and has one record of it, never certain. With no record
   of the message at all, a record from before records named their message,
   when unambiguous (`uses`: how often the Run's messages use that tool-use
   id and name; one use, one record), never certain."
  [records uses in-message m tu]
  (let [id (:tool-use/id tu)
        position (:tool-use/position tu)
        of-message (filter (fn [[[mid tuid _] _]] (and (= mid (:message/id m)) (= tuid id)))
                           (:exact records))
        legacy (get-in records [:legacy [id (:tool-use/name tu)]])]
    (cond
      (some? position)
      (let [rs (get-in records [:exact [(:message/id m) id position]])]
        (cond (= 1 (count rs)) [(first rs) true]
              (seq rs) nil
              (empty? of-message) (when (and (= 1 (get uses [id (:tool-use/name tu)])) (= 1 (count legacy)))
                                    [(first legacy) false])))

      (seq of-message)
      (let [rs (mapcat val of-message)]
        (when (and (= 1 (get in-message id)) (= 1 (count rs)))
          [(first rs) false]))

      (and (= 1 (get uses [id (:tool-use/name tu)])) (= 1 (count legacy)))
      [(first legacy) false])))

(defn- tool-uses-of
  "The tool uses of message `m` in its order: by `:tool-use/position` when
   each has one."
  [m]
  (let [tus (:message/tool-uses m)]
    (if (every? :tool-use/position tus) (vec (sort-by :tool-use/position tus)) (vec tus))))

(defn- decoded-argument
  "The argument a call record's `bytes` encode, or ::none when they do not
   decode within `argument-limits`."
  [^bytes bs]
  (try (boring/decode bs argument-limits)
       (catch Exception _ ::none)))

(defn- tool-use
  "Tool use `tu` with its argument, as full shows it: `{id, name, argument,
   exact?, basis, text?}`. `basis` says where the argument comes from:
   - `:call`: the Run's call record of the occurrence (`recorded`, `[record
     unique?]`). A record written with the argument (`:tool-call/argument`)
     gives it decoded, `exact?` when its record was certain to be the
     occurrence's and its encoding was proven to be exactly what the call
     was dispatched with when it was written; bytes that do not decode
     within `argument-limits` give no argument. An older record gives its
     EDN text (`text`), never parsed, the argument nil;
   - `:stored`: as the message stored it: a tool not registered when it was
     stored keeps its input as EDN text (`text`, never parsed, the argument
     nil); a call without input has `{}`;
   - `:schema`: rebuilt from its typed entity with the tool's registered
     schema (`tool-schema/stored-args`): parameter names as declared, nested
     objects included; values as coerced to their declared types, an array
     of scalars as a set, undeclared parameters dropped;
   - `:guessed`: the tool is not registered now: names read from the stored
     attributes (`-` read as `_`).
   Only `:call` is ever `exact?`."
  [tu recorded]
  (let [[record unique?] recorded
        entity (:tool-use/input tu)
        tool-name (:tool-use/name tu)
        base {:id (some-> (:tool-use/id tu) str) :name (some-> tool-name str)}
        argument (some-> (:argument record) decoded-argument)]
    (cond
      (and record (some? (:argument record)))
      (if (= ::none argument)
        ;; bytes that do not decode within the limits: no argument
        (cond-> (assoc base :argument nil :exact? false :basis :call)
          (string? (:text record)) (assoc :text (:text record)))
        (assoc base :argument argument :exact? (boolean (and unique? (:exact? record))) :basis :call))

      (and record (string? (:text record)))
      (assoc base :argument nil :exact? false :basis :call :text (:text record))

      (nil? entity) (assoc base :argument {} :exact? false :basis :stored)

      (contains? entity :tool-input.raw/content)
      (cond-> (assoc base :argument nil :exact? false :basis :stored)
        (string? (:tool-input.raw/content entity)) (assoc :text (:tool-input.raw/content entity)))

      :else
      (if-let [params (:parameters (get @tools/registry tool-name))]
        (assoc base :argument (tool-schema/stored-args entity tool-name params) :exact? false :basis :schema)
        (assoc base :argument (walk/keywordize-keys (tool-schema/entity->input entity tool-name []))
               :exact? false :basis :guessed)))))

(defn- message
  "Message `m` of the Run's persisted chat, the `i`th in its durable order
   (`chat-context/read-messages`). Narrow: its skeleton, naming each tool it
   called only when that tool was `offered` to the Run (a name the model
   made up, or mangled, is nil: it may be any text). Full: also its
   content, reasoning, turn, the tool uses (`tool-use`; `records` the Run's
   call records, `uses` how often each tool-use id and name occurs in the
   Run), the call a tool result answers, its output tokens and when it was
   written.

   A compaction marks the messages it covered `compacted?` and adds a
   `system` summary, also `compacted?`, that lists them
   (`compacted-message-ids`): from then on the model saw the summary in
   their place."
  [full? offered records uses i m]
  (cond-> {:id (:message/id m)
           :seq i
           :role (:message/role m)
           :chars (chars-of (:message/content m))
           :tool-calls (mapv #(let [n (some-> (:tool-use/name %) str)] (when (contains? offered n) n))
                             (tool-uses-of m))
           :compacted? (boolean (:message/compacted? m))
           :compacted-message-ids (some-> (seq (:message/compacted-message-ids m)) vec)}
    full? (assoc :content (:message/content m)
                 :reasoning (:message/reasoning m)
                 :turn (:message/turn-number m)
                 :tool-uses (let [tus (tool-uses-of m)
                                  in-message (frequencies (map :tool-use/id tus))]
                              (mapv #(tool-use % (recorded-call records uses in-message m %)) tus))
                 :tool-use-id (some-> (:message/tool-use-id m) str)
                 :output-tokens (:message/tokens m)
                 :created-at (:message/created-at m))))

;; ---------------------------------------------------------------------------
;; Spend

(def ^:private token-keys
  "A spend's token dimensions; one not reported is nil, not 0."
  [:input :output :cache-read :cache-write :reasoning])

(def spend-basis
  "What a trajectory's `spend` is: the spend the Attempt's receipt recorded,
   priced with the registry at the time of the Attempt (`dvergr.agent.spend`)."
  :receipt)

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
  "Spend `s` as plain data, or nil: its parts per model by model id, labelled
   with its `basis`. Its model ids are the registry's (the certification
   boundary folds any other into `other`)."
  [s]
  (when s
    (assoc (spend-part s)
           :by-model (into (sorted-map) (map (fn [[model part]] [model (spend-part part)])) (:by-model s))
           :basis spend-basis)))

;; ---------------------------------------------------------------------------
;; Verdict and effects

(defn- checks
  "The verifier's per-criterion checks as name and pass, by name: those in
   `public` (the ids its verifier declares public), or all for nil."
  [cs public]
  (->> cs
       (keep (fn [[k v]] (when (or (nil? public) (contains? public k))
                           {:name k :pass (true? v)})))
       (sort-by :name)
       vec))

(defn- public-denials
  "Denial counts by handler, as the narrow view names them: an id of
   `effects/public-handler-ids` as it is, any other id (which its handler
   chose, and may derive from what it saw) counted as `:other`."
  [denials]
  (when (map? denials)
    (reduce-kv (fn [m by n]
                 (update m (if (contains? effects/public-handler-ids by) by :other) (fnil + 0) n))
               (sorted-map) denials)))

(defn- effects
  "The effect totals of an Attempt (`totals`, its stamped `:effects`: its
   receipts' count, denials by handler, idempotent-once count), or nil when
   it recorded none. Full: also how complete its log is
   (`grounds/attempt-effects`, read only for the stamped totals) and the
   receipts, no bodies."
  [room attempt totals full?]
  (when totals
    (let [counts {:count (:count totals)
                  :denials (if full? (:denials totals) (public-denials (:denials totals)))
                  :once (:once totals)}]
      (if-not full?
        counts
        (let [{:keys [status receipts] :as evidence} (grounds/attempt-effects room attempt)]
          (assoc counts
                 :status status
                 :retained (:retained totals)
                 :exact? (get-in evidence [:totals :exact?])
                 :receipts (some->> receipts
                                    (mapv (fn [r]
                                            {:effect (:effect r)
                                             :resource (:resource r)
                                             :decision (:decision r)
                                             :by (:by r)
                                             :idempotency (:idempotency r)
                                             :digest (:digest r)
                                             :ms (:ms r)
                                             :error (:error r)})))))))))

(defn- verdict
  "Whether the Attempt says something about its candidate (as
   `experiment/verdict?`, from its stamped failure): it completed, or ended
   through the candidate's own failure (kind `:model`). Nil when it failed
   or was cancelled and its failure is not known (a receipt from before the
   stamp)."
  [receipt failure]
  (let [status (:attempt/status receipt)]
    (cond (= :completed status) true
          (not (#{:failed :cancelled} status)) false
          (not (environment/stamped? receipt)) nil
          :else (= :model (:kind failure)))))

;; ---------------------------------------------------------------------------
;; One trajectory

(defn trajectory
  "The trajectory of certified `attempt` of `room` (its control room), of
   `narrow-schema` or `full-schema`. Options: `:view` (`:narrow`, the
   default, or `:full`) and `:observed-at` (when the live field, the
   settlement, was read, ms since the epoch; default now). Every key of its
   view is present, nil when the Attempt has no value for it."
  ([room attempt] (trajectory room attempt {}))
  ([room attempt {:keys [observed-at] :as opts}]
   (let [full? (= :full (view (:view opts)))
         receipt* (:attempt/receipt attempt)
         definition (:attempt/environment attempt)
         env (:attempt/environment receipt*)
         ;; the public metrics, from a stamped receipt only, each of its type
         ;; (`environment/public-metric`): one map every field below reads
         owned (into {} (keep (fn [k] (when-some [v (environment/public-metric receipt* k)] [k v])))
                     (keys environment/public-metric-types))
         run-id (:attempt/run-id attempt)
         durable (when run-id (run/run room run-id))
         conn (when run-id (run-traces/connection room))
         messages (when run-id
                    ;; strict: a failed read fails the trajectory, never
                    ;; passes for an empty chat
                    (chat-context/read-messages conn (program/run-chat-id run-id)))
         ;; the tools the Run was offered, as the runtime recorded them at
         ;; its start (`program`'s `:offered-tools`); none recorded (an older
         ;; Run, a protocol), no name is shown
         offered (set (:offered-tools owned))
         records (if (and full? (seq messages)) (call-records conn run-id) {})
         uses (when full?
                (frequencies (for [m messages tu (:message/tool-uses m)]
                               [(:tool-use/id tu) (:tool-use/name tu)])))
         seed (get-in definition [:environment/world :effects :faults :seed])
         failure (:failure owned)
         env-id (or (:environment/id env) (:environment/id definition))]
     (cond->
      {:type :trajectory
       :schema schema
       :view (if full? :full :narrow)
       :attempt (:attempt/id attempt)
       :run run-id
       :parent-run (:run/parent durable)
       :candidate (get-in attempt [:attempt/agent :agent/id])
       :model (:attempt/model receipt*)
       :environment (cond-> {:id (if (and (not full?) (workflow/task-environment-id? env-id))
                                   ;; a workflow task's id is a digest of
                                   ;; the task: narrow names its kind only
                                   task-environment-label
                                   env-id)}
                      ;; the case's content id hashes its task; the task is
                      ;; the definition's (the receipt only names it)
                      full? (assoc :content-id (or (:environment/content-id env)
                                                   (:environment/content-id definition))
                                   :task (:environment/task definition)))
       ;; its experiment, by its opaque id in the room
       ;; (`dvergr.room.store/-experiment-key!`), and its cell
       :experiment (:experiment-key owned)
       :repetition (:experiment-repetition owned)
       ;; the seed of the environment's injected faults, when it injects any
       :seed (when (int? seed) (long seed))
       ;; what the model started with, by content id only: `context-id` names
       ;; the system prompt as sent, the tools offered and the task,
       ;; `inputs-id` what the Run resolved at its start
       ;; (`program/run-inputs`); `drift` when a model's registry entry
       ;; changed during the Run
       :startup {:context-id (:context-id owned)
                 :inputs-id (:inputs-id owned)
                 :drift (:inputs-drifted? owned)}
       :status (:attempt/status receipt*)
       :verdict? (verdict receipt* failure)
       :reward (some-> (:attempt/reward receipt*) double)
       :checks (checks (:attempt/checks receipt*)
                       (when-not full? (set (:public-checks owned))))
       :verifier-trust (:verifier-trust owned)
       :timed-out? (:timed-out? owned)
       ;; why it did not complete: `model` (the candidate's own failure, a
       ;; verdict) or a fault of the path to the model
       :failure (when failure
                  (cond-> {:type (let [k (:kind failure)]
                                   (if (contains? provider-errors/failure-kinds k) k :unclassified))}
                    ;; as the receipt retains it
                    full? (assoc :cause (:cause (provider-errors/retained-failure
                                                 failure turn-outcome/harness-causes)))))
       :started-at (millis (:attempt/started-at receipt*))
       :elapsed-ms (:attempt/elapsed-ms receipt*)
       :spend (spend (:spend owned))
       ;; judging the Attempt: the experiment's cost, not the candidate's
       :judge-spend (spend (:judge-spend owned))
       ;; live: what became of its world when this was read
       :settlement {:status (:run/settlement-status durable)
                    :observed-at (or observed-at (System/currentTimeMillis))}
       :effects (effects room attempt (:effects owned) full?)
       :messages (into [] (map-indexed (partial message full? offered records uses)) messages)
       ;; request capture is a later, opt-in step: no Run records one yet
       :capture {:status :disabled}}
       full? (assoc :verification (:verification owned)
                    ;; content ids: digests that confirm a guessed experiment
                    ;; definition (its dataset included) or workflow bundle
                    :experiment-content-id (:experiment-content-id owned)
                    :bundle (get-in definition [:environment/metadata :bundle]))))))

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
  "The first item of an export file (`header-schema`): the schema, the
   view, when its live fields were read (`basis.observed-at`) and the
   Attempts whose trajectories follow, in order."
  [attempts {:keys [observed-at] :as opts}]
  {:type :header
   :schema schema
   :view (view (:view opts))
   :basis {:observed-at observed-at}
   :attempts (mapv :attempt/id attempts)})

(defn- failure-reason
  "Why an export failed, as a word that names neither a path nor data."
  [^Throwable t]
  (cond (= :boring/unsupported-type (:type (ex-data t))) "unencodable"
        (instance? java.io.IOException t) "io"
        :else "error"))

(defn write-export!
  "Write `header` and then `trajectories` (a seq, realized one at a time) to
   `path`, as a CBOR sequence (RFC 8742, boring's `write-seq!`: the default
   profile, no string references, an index so a reader can seek to the nth
   item). Returns how many trajectories it wrote. The file is published
   whole or not at all: the items go to a temporary file beside `path` that
   replaces it only once complete, so a failure leaves an earlier export at
   `path` as it was. A failure throws `::export-failed`, whose message names
   neither the path nor the data (`:reason`: `unencodable`, a value boring
   has no encoding for; `io`; `error`)."
  [path header trajectories]
  (let [target (.toAbsolutePath (.toPath (io/file path)))
        dir (.getParent target)
        _ (Files/createDirectories dir (make-array FileAttribute 0))
        tmp (Files/createTempFile dir ".export-" ".cbor.tmp" (make-array FileAttribute 0))
        n (volatile! 0)]
    (try
      (with-open [out (BufferedOutputStream. (Files/newOutputStream tmp (make-array java.nio.file.OpenOption 0)) 262144)]
        (boring/write-seq! (boring/writer 65536 {:stringref false})
                           (cons header (map #(do (vswap! n inc) %) trajectories))
                           out))
      (Files/move tmp target (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE
                                                     StandardCopyOption/REPLACE_EXISTING]))
      @n
      (catch Throwable t
        (Files/deleteIfExists tmp)
        (when (instance? InterruptedException t) (throw t))
        (throw (ex-info "Trajectory export failed; no file was written"
                        {:type ::export-failed :reason (failure-reason t)}
                        t))))))

(defn export!
  "Export `room`'s certified Attempts selected by `opts` (as `attempts`) to
   `path`: a header, then one trajectory per Attempt, streamed and published
   whole (`write-export!`). `opts` also takes `:view`. Returns how many
   trajectories it wrote."
  [room path opts]
  (let [opts (assoc opts :observed-at (or (:observed-at opts) (System/currentTimeMillis)))
        selected (attempts room (dissoc opts :view :observed-at))]
    (write-export! path (header selected opts)
                   (trajectories room selected (select-keys opts [:view :observed-at])))))

(defn read-export
  "The items of an export file at `path` (a header, then the trajectories),
   decoded with boring within `limits` (`:max-depth`, `:max-items`; boring
   refuses duplicate map keys). Python and Rust read the same file with
   boring's readers (doc/evaluation-model.md, \"Trajectory export\")."
  ([path] (read-export path {:max-depth 256 :max-items 100000000}))
  ([path limits]
   (with-open [in (io/input-stream path)]
     (vec (boring/decode-seq-from in limits)))))
