(ns dvergr.agent.experiment
  "Portable experiment definitions and pure scorecard projections.

   A DatasetDef contains exact EnvironmentDefs. An ExperimentDef pairs every
   environment with exact AgentDef identities and a repetition count. Running
   an experiment merely composes ordinary evaluation tasks (at most
   `:parallelism` at a time, every cell a child of the experiment's task);
   Runs, worlds, certified Attempts, and settlement retain their existing
   authority."
  (:require [dvergr.room.evidence :as evidence]
            [dvergr.agent.attempt :as attempt]
            [dvergr.agent.environment :as environment]
            [dvergr.discourse :as d]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.experiment.funding :as funding]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.spend :as spend]
            [dvergr.room.store :as store]
            [dvergr.scorecard.bounds :as read-bounds]
            [dvergr.sandbox.workspace :as workspace]
            [hasch.core :as hasch]
            [dvergr.runtime.host :as host]
            [org.replikativ.spindel.core :as spindel]
            [replikativ.logging :as log]))

(defn- invalid! [message type data]
  (throw (ex-info message (assoc data :type type))))

(defn- positive-int! [label value]
  (when-not (and (integer? value) (pos? value))
    (invalid! (str label " must be a positive integer")
              ::invalid-positive-integer {:label label :value value}))
  value)

(defn- portable-map! [label value]
  (when-not (and (map? value) (roster/data-value? value))
    (invalid! (str label " must be a portable map")
              ::invalid-portable-map {:label label :value value}))
  value)

(def ^:private dataset-spec-keys #{:id :version :environments :metadata})
(def ^:private dataset-keys
  #{:dataset/id :dataset/version :dataset/environments :dataset/metadata
    :dataset/content-id})
(def ^:private required-dataset-keys
  (disj dataset-keys :dataset/metadata))

(defn make-dataset
  "Construct a portable, content-addressed DatasetDef from a non-empty vector
   of exact EnvironmentDefs. Environment content identities must be unique."
  [{:keys [id version environments metadata]
    :or {version 1}
    :as opts}]
  (when-let [unknown (seq (remove dataset-spec-keys (keys opts)))]
    (invalid! "Dataset contains unknown keys" ::unknown-dataset-keys
              {:unknown (set unknown) :allowed dataset-spec-keys}))
  (when-not (keyword? id)
    (invalid! "Dataset :id must be a keyword" ::invalid-dataset-id {:id id}))
  (positive-int! "Dataset :version" version)
  (when-not (and (vector? environments) (seq environments))
    (invalid! "Dataset :environments must be a non-empty vector"
              ::invalid-environments {:environments environments}))
  (doseq [definition environments]
    (environment/validate-environment definition))
  (let [ids (mapv :environment/content-id environments)]
    (when-not (= (count ids) (count (set ids)))
      (invalid! "Dataset contains duplicate EnvironmentDefs"
                ::duplicate-environments {:content-ids ids})))
  (when (some? metadata) (portable-map! "Dataset :metadata" metadata))
  (let [definition (cond-> {:dataset/id id
                            :dataset/version version
                            :dataset/environments environments}
                     (some? metadata) (assoc :dataset/metadata metadata))]
    (assoc definition :dataset/content-id
           (hasch/uuid [:dvergr/dataset-definition definition]))))

(defn validate-dataset
  "Validate canonical DatasetDef data and its claimed content identity."
  [dataset]
  (when-not (map? dataset)
    (invalid! "DatasetDef must be a map" ::invalid-dataset {:value dataset}))
  (when-let [unknown (seq (remove dataset-keys (keys dataset)))]
    (invalid! "DatasetDef contains unknown canonical keys"
              ::unknown-dataset-keys {:unknown (set unknown)}))
  (when-let [missing (seq (remove #(contains? dataset %)
                                  required-dataset-keys))]
    (invalid! "DatasetDef is missing canonical keys"
              ::missing-dataset-keys {:missing (set missing)}))
  (let [spec (cond-> {:id (:dataset/id dataset)
                      :version (:dataset/version dataset)
                      :environments (:dataset/environments dataset)}
               (contains? dataset :dataset/metadata)
               (assoc :metadata (:dataset/metadata dataset)))]
    (when-not (= dataset (make-dataset spec))
      (invalid! "DatasetDef is not canonical or its content ID is stale"
                ::non-canonical-dataset {:dataset/id (:dataset/id dataset)})))
  dataset)

(defn dataset-ref
  "Return the stable logical/version/content reference for a DatasetDef."
  [dataset]
  (select-keys (validate-dataset dataset)
               [:dataset/id :dataset/version :dataset/content-id]))

(defn- candidate [agent]
  (when-not (and (map? agent)
                 (keyword? (:agent/id agent))
                 (integer? (:agent/version agent))
                 (pos? (:agent/version agent))
                 (roster/data-value? agent))
    (invalid! "Experiment candidates must be portable AgentDefs"
              ::invalid-candidate {:candidate agent}))
  {:candidate/id (:agent/id agent)
   :candidate/agent (roster/agent-ref agent)
   :candidate/agent-content-id (hasch/uuid agent)})

(def ^:private experiment-spec-keys
  #{:id :version :dataset :candidates :repetitions :metadata})
(def ^:private experiment-keys
  #{:experiment/id :experiment/version :experiment/dataset
    :experiment/candidates :experiment/repetitions :experiment/metadata
    :experiment/content-id})
(def ^:private required-experiment-keys
  (disj experiment-keys :experiment/metadata))

(defn make-experiment
  "Construct a content-addressed full-factorial ExperimentDef.

   `:candidates` is a non-empty vector of AgentDefs. Each stored candidate binds
   its lightweight AgentRef to the hash of the complete definition. Every
   candidate is evaluated in every DatasetDef environment `:repetitions` times.
   Concurrency and admission ceilings belong to host execution policy, not to
   this agent-authorable definition."
  [{:keys [id version dataset candidates repetitions metadata]
    :or {version 1 repetitions 1}
    :as opts}]
  (when-let [unknown (seq (remove experiment-spec-keys (keys opts)))]
    (invalid! "Experiment contains unknown keys" ::unknown-experiment-keys
              {:unknown (set unknown) :allowed experiment-spec-keys}))
  (when-not (keyword? id)
    (invalid! "Experiment :id must be a keyword"
              ::invalid-experiment-id {:id id}))
  (positive-int! "Experiment :version" version)
  (validate-dataset dataset)
  (when-not (and (vector? candidates) (seq candidates))
    (invalid! "Experiment :candidates must be a non-empty vector"
              ::invalid-candidates {:candidates candidates}))
  (let [candidates (mapv candidate candidates)
        ids (mapv :candidate/id candidates)]
    (when-not (= (count ids) (count (set ids)))
      (invalid! "Experiment candidate ids must be unique"
                ::duplicate-candidates {:candidate-ids ids}))
    (positive-int! "Experiment :repetitions" repetitions)
    (when (some? metadata) (portable-map! "Experiment :metadata" metadata))
    (let [definition
          (cond-> {:experiment/id id
                   :experiment/version version
                   :experiment/dataset dataset
                   :experiment/candidates candidates
                   :experiment/repetitions repetitions}
            (some? metadata) (assoc :experiment/metadata metadata))]
      (assoc definition :experiment/content-id
             (hasch/uuid [:dvergr/experiment-definition definition])))))

(defn validate-experiment
  "Validate canonical ExperimentDef data and all embedded definitions."
  [experiment]
  (when-not (map? experiment)
    (invalid! "ExperimentDef must be a map"
              ::invalid-experiment {:value experiment}))
  (when-let [unknown (seq (remove experiment-keys (keys experiment)))]
    (invalid! "ExperimentDef contains unknown canonical keys"
              ::unknown-experiment-keys {:unknown (set unknown)}))
  (when-let [missing (seq (remove #(contains? experiment %)
                                  required-experiment-keys))]
    (invalid! "ExperimentDef is missing canonical keys"
              ::missing-experiment-keys {:missing (set missing)}))
  (validate-dataset (:experiment/dataset experiment))
  (let [candidates (:experiment/candidates experiment)]
    (when-not (and (vector? candidates) (seq candidates))
      (invalid! "Experiment candidates must be a non-empty vector"
                ::invalid-candidates {:candidates candidates}))
    (doseq [c candidates]
      (when-not (and (= #{:candidate/id :candidate/agent
                          :candidate/agent-content-id}
                        (set (keys c)))
                     (keyword? (:candidate/id c))
                     (= (:candidate/id c) (get-in c [:candidate/agent :agent/id]))
                     (uuid? (:candidate/agent-content-id c))
                     (= #{:agent/id :agent/version}
                        (set (keys (:candidate/agent c))))
                     (integer? (get-in c [:candidate/agent :agent/version]))
                     (pos? (get-in c [:candidate/agent :agent/version])))
        (invalid! "Experiment contains an invalid canonical candidate"
                  ::invalid-candidate {:candidate c})))
    (when-not (= (count candidates) (count (set (map :candidate/id candidates))))
      (invalid! "Experiment candidate ids must be unique"
                ::duplicate-candidates
                {:candidate-ids (mapv :candidate/id candidates)})))
  (positive-int! "Experiment :version" (:experiment/version experiment))
  (positive-int! "Experiment :repetitions" (:experiment/repetitions experiment))
  (when (contains? experiment :experiment/metadata)
    (portable-map! "Experiment :metadata" (:experiment/metadata experiment)))
  (when-not (and (keyword? (:experiment/id experiment))
                 (roster/data-value? experiment))
    (invalid! "ExperimentDef must contain portable data"
              ::non-portable-experiment {:experiment experiment}))
  (let [claimed (:experiment/content-id experiment)
        actual (hasch/uuid [:dvergr/experiment-definition
                            (dissoc experiment :experiment/content-id)])]
    (when-not (= claimed actual)
      (invalid! "ExperimentDef content ID does not match its content"
                ::experiment-content-id-mismatch
                {:claimed claimed :actual actual})))
  experiment)

(defn experiment-ref
  "Return the stable logical/version/content reference for an ExperimentDef."
  [experiment]
  (select-keys (validate-experiment experiment)
               [:experiment/id :experiment/version :experiment/content-id]))

(defn- exact-agent! [team candidate]
  (let [ref (:candidate/agent candidate)
        agent (or (roster/agent team ref)
                  (invalid! "Experiment candidate is absent from the Roster"
                            ::unknown-candidate {:candidate candidate}))
        actual (hasch/uuid agent)]
    (when-not (= (:candidate/agent-content-id candidate) actual)
      (invalid! "Roster AgentDef does not match the ExperimentDef candidate"
                ::candidate-content-mismatch
                {:candidate/id (:candidate/id candidate)
                 :expected (:candidate/agent-content-id candidate)
                 :actual actual}))
    agent))

(defn- evaluator! [evaluators definition]
  (let [ref (:environment/verifier definition)
        evaluator (get evaluators ref)]
    (or evaluator
        (invalid! "Experiment has no exact host Evaluator for an environment"
                  ::missing-evaluator {:verifier ref
                                       :environment
                                       (environment/environment-ref definition)}))))

(defn- world-setup! [world-setups definition]
  (when-let [ref (get-in definition [:environment/world :setup])]
    (or (get world-setups ref)
        (invalid! "Experiment has no exact host WorldSetup for an environment"
                  ::missing-world-setup
                  {:setup ref
                   :environment (environment/environment-ref definition)}))))

(defn- protocol! [protocols definition]
  (when-let [ref (get-in definition [:environment/world :protocol])]
    (or (get protocols ref)
        (invalid! "Experiment has no exact host Protocol for an environment"
                  ::missing-protocol
                  {:protocol ref
                   :environment (environment/environment-ref definition)}))))

(defn- cell-evaluation-opts [{:keys [world-setups protocols]} opts definition]
  (let [setup (world-setup! world-setups definition)
        protocol (protocol! protocols definition)]
    (cond-> opts
      setup (assoc :world-setup setup)
      protocol (assoc :protocol protocol))))

(defn- cell-metrics
  "The cell's identity, recorded in the Attempt's receipt metrics so a later
   run of the same ExperimentDef can find it (resume) before any Scorecard
   exists."
  [experiment job]
  {:experiment-content-id (:experiment/content-id experiment)
   :experiment-candidate (get-in job [:candidate :candidate/id])
   :experiment-repetition (:repetition job)})

(defn- jobs [experiment]
  (for [candidate (:experiment/candidates experiment)
        definition (get-in experiment
                           [:experiment/dataset :dataset/environments])
        repetition (range (:experiment/repetitions experiment))]
    {:candidate candidate
     :environment definition
     :repetition repetition}))

(defn- experiment-job [job]
  (let [candidate (:candidate job)]
    {:candidate/id (:candidate/id candidate)
     :candidate/agent (:candidate/agent candidate)
     :candidate/agent-content-id (:candidate/agent-content-id candidate)
     :environment (environment/environment-ref (:environment job))
     :repetition (:repetition job)}))

(def candidate-failure-kinds
  "The `:failure :kind`s that originate in the candidate: `:model` (no answer
   after a corrective retry, a budget or step bound, a timeout where the
   environment counts one) and `:program` (its program's code threw, an
   operation it requested was denied, its result was malformed, its own
   handler failed)."
  #{:model :program})

(defn verdict?
  "Whether `attempt` says something about its candidate: it completed, or it
   ended through the candidate's own failure (`candidate-failure-kinds`),
   which is scored like any other. A failure of the host, a store, world
   setup, the path to the model (transport, provider limits) or the
   environment's deadline is a fault to re-run. An Attempt keeps the
   classification it was certified with."
  [attempt]
  (let [r (:attempt/receipt attempt)]
    (or (= :completed (:attempt/status r))
        (and (#{:failed :cancelled} (:attempt/status r))
             (contains? candidate-failure-kinds (get-in r [:attempt/metrics :failure :kind]))))))

(defn inputs-id
  "The inputs id an Attempt recorded (`dvergr.agent.program/run-inputs`):
   what its candidate was presented beyond the ExperimentDef. Nil for an
   Attempt of a deterministic program, and for one certified before inputs
   ids were recorded."
  [attempt]
  (get-in attempt [:attempt/receipt :attempt/metrics :inputs-id]))

(defn charging-id
  "The charging id an Attempt recorded (`dvergr.agent.program/run-charging-id`):
   what its models were charged as when not at their own rates (a
   subscription model at its list price). Nil for an Attempt whose models
   bill their own rates, and for one certified before list prices were
   charged: such an Attempt says nothing about charging, and is compared by
   its inputs id alone."
  [attempt]
  (get-in attempt [:attempt/receipt :attempt/metrics :charging-id]))

(defn- same-charging?
  "Whether `attempt` was charged as `current` (a charging id, or nil) says:
   an Attempt that recorded no charging id says nothing about it."
  [attempt current]
  (or (nil? (charging-id attempt)) (= current (charging-id attempt))))

(defn inputs-drifted?
  "Whether `attempt`'s Run dropped its inputs id because its model's
   registry entry changed while it ran: its calls were not shaped alike, so
   it is current for no inputs, and no store view scores it."
  [attempt]
  (boolean (get-in attempt [:attempt/receipt :attempt/metrics :inputs-drifted?])))

(defn- cell-task
  "One cell, as a task (a child of the caller's run). With `contain?`
   (complete-only experiments) a cell whose evaluation fails to certify
   becomes an `:error` result, so the other cells run and the experiment
   reports it; otherwise the failure propagates and the experiment fails
   fast. `admit` (optional, `(fn [cell])` → nil or a refusal, `cell` as
   `experiment-job` describes it) is asked when the cell is about to start: a
   refused cell does not run and becomes a `:refused` result (a governor's
   decision, e.g. a subscription allowance; resuming runs it later)."
  [room team evaluators capabilities opts experiment job on-result contain? admit predicted]
  (let [definition (:environment job)
        candidate (:candidate job)]
    (spindel/task
     (if-let [refusal (when admit (host/blocking (admit (experiment-job job))))]
       {:experiment/job (experiment-job job) :refused refusal}
       ;; One cell's failure to certify is that cell's, not the experiment's.
       (let [result (try
                      (assoc (spindel/await
                              (evaluation/evaluate room team (:candidate/agent candidate)
                                                   definition (evaluator! evaluators definition)
                                                   (assoc (cell-evaluation-opts capabilities opts definition)
                                                          :metrics (cell-metrics experiment job))))
                             :experiment/job (experiment-job job))
                      (catch Throwable t
                        (if contain?
                          {:experiment/job (experiment-job job)
                           :error (or (ex-message t) (str t))}
                          (throw t))))
             ;; The Run records what it presented; a resume keeps a cell only
             ;; when that is what it predicts, and a Scorecard takes a cell
             ;; only then too, so kept and new cells never differ in their
             ;; inputs. A difference (a world setup that rewrites the
             ;; workspace's skills or AGENTS.md, which the prompt reads) leaves
             ;; the cell without a usable verdict.
             a (:attempt result)
             result (cond-> result
                      (and a (not= predicted (inputs-id a)))
                      (assoc :unpredicted? true))]
         (when (:unpredicted? result)
           (log/warn ::inputs-not-predicted "A cell's Run recorded other inputs than predicted: it enters no Scorecard" {:experiment (:experiment/content-id experiment)
                                                                                                                         :candidate (:candidate/id candidate)
                                                                                                                         :environment (:environment/content-id definition)
                                                                                                                         :predicted predicted :recorded (inputs-id a)}))
         (when on-result
           (host/blocking (try (on-result result) (catch Throwable _ nil))))
         result)))))

(defn- attempt-cell
  "`[candidate-id environment-content-id repetition]` of an experiment
   Attempt."
  [a]
  (let [r (:attempt/receipt a)
        m (:attempt/metrics r)]
    [(:experiment-candidate m)
     (get-in r [:attempt/environment :environment/content-id])
     (:experiment-repetition m)]))

(defn- experiment-attempts
  "The certified Attempts of ExperimentDef `content-id` in `room`, newest
   first."
  [room content-id]
  (let [room-store (evidence/store-of room)]
    (if-not (satisfies? store/PAttemptStore room-store)
      []
      (filterv #(= content-id (get-in % [:attempt/receipt :attempt/metrics :experiment-content-id]))
               (store/-list-attempts room-store (evidence/conversation-id room) {:limit 1000000})))))

(defn- current-inputs-ids
  "Inputs for each candidate/environment before dispatch. Checkpointed setups
   read the selected repository in a temporary owned native world; no preparer,
   Run, wallet or inference dispatch executes. Other cells read the Room that
   supplies their execution world. Cache per candidate, protocol and checkpoint policy."
  [room team experiment protocols world-setups host-options]
  (let [world-parent (or (:world-parent host-options) room)
        by (memoize
            (fn [candidate protocol checkpoints]
              (let [read-inputs #(program/inputs-id
                                  (program/run-inputs (exact-agent! team candidate) protocol host-options))]
                (if (seq checkpoints)
                  (do
                    (when (some? workspace/*workspace-dir*)
                      (invalid! "Checkpoint prediction cannot use a host workspace override"
                                ::checkpoint-workspace-override {}))
                    (evaluation/with-checkpoint-world! room world-parent checkpoints read-inputs))
                  (spindel/with-world (:ctx world-parent)
                    (read-inputs))))))]
    (into {}
          (for [candidate (:experiment/candidates experiment)
                definition (get-in experiment [:experiment/dataset :dataset/environments])
                :let [setup (world-setup! world-setups definition)
                      checkpoints (or (:checkpoints setup) {})]]
            [[(:candidate/id candidate) (:environment/content-id definition)]
             (by candidate (protocol! protocols definition) checkpoints)]))))

(defn- current-charging-ids
  "What each candidate/environment's models would be charged as now
   (`program/run-charging-id`), for the cells where that is not the models'
   own rates: `{[candidate-id environment-content-id] charging-id}`."
  [team experiment protocols]
  (into {}
        (for [candidate (:experiment/candidates experiment)
              definition (get-in experiment [:experiment/dataset :dataset/environments])
              :let [id (program/run-charging-id (exact-agent! team candidate) (protocol! protocols definition))]
              :when id]
          [[(:candidate/id candidate) (:environment/content-id definition)] id])))

(defn- completed-cells
  "What this exact ExperimentDef already has in `room`, for a resume:
   `:done`, `{[candidate-id environment-content-id repetition] Attempt}` of
   the Attempts with a verdict whose inputs id is the one their cell would
   get now (`current`, as `current-inputs-ids` gives it; the newest such
   Attempt of a cell), and `:stale`, the cells with a verdict made with other
   inputs only: they run again. An Attempt certified before inputs ids were
   recorded has none, so it is stale unless its cell's current inputs id is
   nil too (a deterministic program). An Attempt that recorded what its
   models were charged as (`charging-id`) is kept only while they would be
   charged the same now (`charging`, as `current-charging-ids` gives it): a
   subscription model's changed list price runs its cells again."
  [room experiment current charging]
  (let [verdicts (filter verdict? (experiment-attempts room (:experiment/content-id experiment)))
        valid? (fn [a] (let [[c e] (attempt-cell a)]
                         (and (= (get current [c e]) (inputs-id a))
                              (same-charging? a (get charging [c e])))))
        ;; newest first: the first Attempt of a cell is its newest
        done (reduce (fn [m a] (let [k (attempt-cell a)]
                                 (if (contains? m k) m (assoc m k a))))
                     {} (filter valid? verdicts))]
    {:done done
     :stale (into #{} (comp (remove valid?) (map attempt-cell) (remove done)) verdicts)}))

(defn current-attempts
  "The Attempts of `attempts` (of one ExperimentDef) made with the inputs
   their candidate has now, as the store alone can tell: a candidate's
   current inputs id (per environment protocol, which is part of it) is the
   one its most recently certified Attempt recorded. The runner certifies a
   cell only with the inputs it computes for it at the start, so once a
   resumed run has certified one of a candidate's cells this is exactly its
   current set; until then the previous inputs still count as current (a
   resume replaces them). An Attempt without an inputs id (one from before
   they were recorded, or a Run that faulted before it assembled its inputs)
   says nothing about the current inputs: the newest Attempt with one
   decides, and only a candidate none of whose Attempts has one (a
   deterministic program, or an experiment from before) has nil. An Attempt
   whose Run's inputs drifted (`inputs-drifted?`) is current for nothing.
   Among the Attempts with the current inputs id, those that recorded what
   their models were charged as (`charging-id`) are current only with the
   one the most recently certified of them recorded; one that recorded none
   says nothing about charging and stays current."
  [attempts]
  (let [attempts (remove inputs-drifted? attempts)
        k (fn [a] [(first (attempt-cell a)) (get-in a [:attempt/environment :environment/world :protocol])])
        newest (reduce (fn [m a]
                         (let [t (or (:attempt/certified-at a) 0)
                               ;; an Attempt with an inputs id outranks one without
                               rank [(if (inputs-id a) 1 0) t]]
                           (if (and (contains? m (k a)) (>= (compare (first (get m (k a))) rank) 0))
                             m
                             (assoc m (k a) [rank (inputs-id a)]))))
                       {} attempts)
        current? #(= (second (get newest (k %))) (inputs-id %))
        charging (reduce (fn [m a]
                           (let [t (or (:attempt/certified-at a) 0)]
                             (if (or (nil? (charging-id a)) (not (current? a))
                                     (and (contains? m (k a)) (>= (compare (first (get m (k a))) t) 0)))
                               m
                               (assoc m (k a) [t (charging-id a)]))))
                         {} attempts)]
    (filterv #(and (current? %) (same-charging? % (second (get charging (k %))))) attempts)))

(defn inputs-changes
  "How the inputs of one ExperimentDef's `attempts` changed over its runs:
   `:rerun`, the cells with a verdict made with the current inputs
   (`current-attempts`) that also have one made with other inputs (run again
   because what their candidate saw changed); `:awaiting`, the cells whose
   verdicts were all made with other inputs (a resume runs them again);
   `:superseded`, the Attempts with a verdict not made with the current
   inputs. Superseded Attempts stay in the store and count in no Scorecard."
  [attempts]
  (let [verdicts (filter verdict? attempts)
        ;; a fault made with new inputs makes them current too
        current (set (filter verdict? (current-attempts attempts)))
        current-cells (into #{} (map attempt-cell) current)
        stale (remove current verdicts)
        stale-cells (into #{} (map attempt-cell) stale)]
    {:rerun (count (filter current-cells stale-cells))
     :awaiting (count (remove current-cells stale-cells))
     :superseded (count stale)}))

(defn inputs-of
  "What the store says of the inputs of ExperimentDef `content-id` in
   `room`: `inputs-changes` of its Attempts, and `:current`, the ids of its
   Attempts made with their candidate's current inputs (`current-attempts`)."
  [room content-id]
  (let [xs (experiment-attempts room content-id)]
    (assoc (inputs-changes xs)
           :current (into #{} (map :attempt/id) (current-attempts xs)))))

(defn scorecard-current?
  "Whether every entry of `scorecard` is an Attempt made with its
   candidate's current inputs: one of the ids `current` (`inputs-of`'s, of
   its ExperimentDef). A Scorecard whose cells were since run again with
   other inputs is superseded."
  [scorecard current]
  (every? #(contains? current (:attempt/id %)) (:scorecard/entries scorecard)))

(defn run-batches
  "A task (a child of the caller's run) yielding, in order, the values of the
   tasks `task-fns` create (each a zero-arg fn, called when its task may
   start), at most `parallelism` running at a time."
  [task-fns parallelism]
  (let [task-fns (vec task-fns)]
    (spindel/task
     (loop [i 0 acc []]
       (if (< i (count task-fns))
         (let [batch (subvec task-fns i (min (count task-fns) (+ i parallelism)))
               values (spindel/await-all (mapv #(%) batch))]
           (recur (+ i parallelism) (into acc values)))
         acc)))))

(defn run-admitted
  "A task (a child of the caller's run) yielding, in order, the values of the
   cells `cell-fns` start (each a zero-arg fn returning a task, called when
   its cell is admitted), at most `parallelism` running at a time: a new cell
   starts as soon as one ends.

   `parallelism` worker tasks take the cells in order; every cell is a child
   of a worker, so cancelling this task cancels the running cells and starts
   no queued one (K2). The first cell that fails fails the whole and cancels
   the rest (fail-fast); cells that contain their failures (complete-only
   experiments) never fail. (Port step 5d, D4: replaces the `spindel.work`
   admission controller.)"
  [cell-fns parallelism]
  (let [cell-fns (vec cell-fns)
        n (count cell-fns)]
    (spindel/task
     (if (zero? n)
       []
       (let [taken (atom 0)
             values (atom (vec (repeat n nil)))
             worker (fn []
                      (spindel/task
                       (loop []
                         (let [i (dec (swap! taken inc))]
                           (when (< i n)
                             (let [v (spindel/await ((nth cell-fns i)))]
                               (swap! values assoc i v)
                               (recur)))))))]
         (spindel/await-all (mapv (fn [_] (worker)) (range (min n (max 1 parallelism)))))
         @values)))))

(defn passed?
  "The pass criterion of a cell: every check of its receipt held. A Scorecard
   entry's `:passed?`, whatever the reward: a partial reward is not a pass."
  [receipt]
  (every? true? (vals (:attempt/checks receipt))))

(defn- score-entry [{:keys [experiment/job attempt]}]
  (attempt/validate-attempt attempt)
  (let [receipt (:attempt/receipt attempt)]
    (when-not (= [(:candidate/agent-content-id job) (:environment job)]
                 [(:attempt/agent-def-hash attempt)
                  (:attempt/environment receipt)])
      (invalid! "Certified Attempt does not match its experiment cell"
                ::attempt-cell-mismatch {:job job :attempt/id (:attempt/id attempt)}))
    {:candidate/id (:candidate/id job)
     :candidate/agent (:candidate/agent job)
     :candidate/agent-content-id (:candidate/agent-content-id job)
     :environment (:environment job)
     :repetition (:repetition job)
     :attempt/id (:attempt/id attempt)
     :attempt/content-id (:attempt/content-id attempt)
     :reward (:attempt/reward receipt)
     :passed? (passed? receipt)
     :spend (get-in receipt [:attempt/metrics :spend])}))

(defn- summarize [entries]
  (->> entries
       (group-by :candidate/id)
       (map (fn [[candidate-id xs]]
              (let [rewards (map :reward xs)
                    n (count xs)
                    passed (count (filter :passed? xs))
                    spent (spend/total (map :spend xs))
                    md (:microdollars spent)]
                {:candidate/id candidate-id
                 :attempt-count n
                 :passed-count passed
                 :reward-sum (reduce + 0 rewards)
                 :reward-mean (double (/ (reduce + 0 rewards) n))
                 ;; the bill next to the reward: the leaderboard's other axis
                 :spend spent
                 :microdollars-per-attempt (long (quot md n))
                 :microdollars-per-pass (when (pos? passed) (long (quot md passed)))})))
       (sort-by (comp str :candidate/id))
       vec))

(defn- entry-sort-key [entry]
  [(str (:candidate/id entry))
   (str (get-in entry [:environment :environment/id]))
   (get-in entry [:environment :environment/version])
   (str (get-in entry [:environment :environment/content-id]))
   (:repetition entry)])

(declare validate-scorecard)

(defn make-scorecard
  "Create a content-addressed Scorecard from successful evaluation results.
   Every result must contain the certified Attempt produced for its exact cell."
  [experiment results]
  (validate-experiment experiment)
  (let [entries (->> results (map score-entry)
                     (sort-by entry-sort-key)
                     vec)
        expected (* (count (:experiment/candidates experiment))
                    (count (get-in experiment
                                   [:experiment/dataset :dataset/environments]))
                    (:experiment/repetitions experiment))]
    (when-not (= expected (count entries))
      (invalid! "Scorecard requires exactly one Attempt per experiment cell"
                ::incomplete-scorecard {:expected expected
                                        :actual (count entries)}))
    (when-not (= (count entries)
                 (count (set (map (juxt :candidate/agent-content-id
                                        (comp :environment/content-id
                                              :environment)
                                        :repetition)
                                  entries))))
      (invalid! "Scorecard contains duplicate experiment cells"
                ::duplicate-scorecard-cells {}))
    (when-not (= (count entries) (count (set (map :attempt/id entries))))
      (invalid! "Scorecard repetitions must name distinct Attempts"
                ::duplicate-scorecard-attempts {}))
    (let [scorecard {:scorecard/experiment experiment
                     :scorecard/entries entries
                     :scorecard/summary (summarize entries)}]
      (validate-scorecard
       (assoc scorecard :scorecard/content-id
              (hasch/uuid [:dvergr/experiment-scorecard scorecard]))))))

(defn validate-scorecard
  "Validate a canonical Scorecard, its experiment-cell matrix, deterministic
   aggregates, and claimed content identity."
  [scorecard]
  (when-not (and (map? scorecard)
                 (= #{:scorecard/experiment :scorecard/entries
                      :scorecard/summary :scorecard/content-id}
                    (set (keys scorecard)))
                 (roster/data-value? scorecard))
    (invalid! "Scorecard must be canonical portable data"
              ::invalid-scorecard {:scorecard scorecard}))
  (validate-experiment (:scorecard/experiment scorecard))
  (let [experiment (:scorecard/experiment scorecard)
        entries (:scorecard/entries scorecard)
        candidates (into {} (map (juxt :candidate/id identity)
                                 (:experiment/candidates experiment)))
        environments (into {}
                           (map (juxt :environment/content-id identity)
                                (get-in experiment
                                        [:experiment/dataset
                                         :dataset/environments])))
        expected (* (count candidates) (count environments)
                    (:experiment/repetitions experiment))]
    (when-not (and (vector? entries) (= expected (count entries)))
      (invalid! "Scorecard has an incomplete entry set"
                ::incomplete-scorecard {:expected expected
                                        :actual (count entries)}))
    (when-not (= entries (vec (sort-by entry-sort-key entries)))
      (invalid! "Scorecard entries are not in canonical cell order"
                ::non-canonical-scorecard-order {}))
    (doseq [entry entries]
      (let [candidate (get candidates (:candidate/id entry))
            environment-ref (:environment entry)
            definition (get environments (:environment/content-id
                                          environment-ref))]
        (when-not (and
                   (= #{:candidate/id :candidate/agent
                        :candidate/agent-content-id :environment :repetition
                        :attempt/id :attempt/content-id :reward :passed? :spend}
                      (set (keys entry)))
                   (let [sp (:spend entry)]
                     (or (nil? sp)
                         (and (map? sp) (integer? (:microdollars sp))
                              (boolean? (:priced? sp)))))
                   (= (select-keys candidate
                                   [:candidate/id :candidate/agent
                                    :candidate/agent-content-id])
                      (select-keys entry
                                   [:candidate/id :candidate/agent
                                    :candidate/agent-content-id]))
                   definition
                   (= environment-ref (environment/environment-ref definition))
                   (integer? (:repetition entry))
                   (<= 0 (:repetition entry))
                   (< (:repetition entry)
                      (:experiment/repetitions experiment))
                   (uuid? (:attempt/id entry))
                   (uuid? (:attempt/content-id entry))
                   (number? (:reward entry))
                   (Double/isFinite (double (:reward entry)))
                   (boolean? (:passed? entry)))
          (invalid! "Scorecard contains an invalid experiment-cell entry"
                    ::invalid-scorecard-entry {:entry entry}))))
    (when-not (= (count entries)
                 (count (set (map (juxt :candidate/agent-content-id
                                        (comp :environment/content-id
                                              :environment)
                                        :repetition)
                                  entries))))
      (invalid! "Scorecard contains duplicate experiment cells"
                ::duplicate-scorecard-cells {}))
    (when-not (= (count entries) (count (set (map :attempt/id entries))))
      (invalid! "Scorecard repetitions must name distinct Attempts"
                ::duplicate-scorecard-attempts {}))
    (when-not (= (:scorecard/summary scorecard) (summarize entries))
      (invalid! "Scorecard summary does not match its entries"
                ::scorecard-summary-mismatch {}))
    (doseq [summary (:scorecard/summary scorecard)
            key [:reward-sum :reward-mean]
            :let [value (get summary key)]]
      (when-not (and (number? value)
                     (Double/isFinite (double value)))
        (invalid! "Scorecard reward aggregates must be finite"
                  ::non-finite-scorecard-summary
                  {:candidate/id (:candidate/id summary)
                   :key key :value value}))))
  (let [claimed (:scorecard/content-id scorecard)
        actual (hasch/uuid [:dvergr/experiment-scorecard
                            (dissoc scorecard :scorecard/content-id)])]
    (when-not (= claimed actual)
      (invalid! "Scorecard content ID does not match its content"
                ::scorecard-content-id-mismatch
                {:claimed claimed :actual actual})))
  scorecard)

(defn validate-scorecard-attempts
  "Verify that every Scorecard entry is an exact projection of its certified
   Attempt, then return `scorecard` unchanged.

   `attempts` is a map keyed by Attempt UUID. Repetition is intentionally the
   Experiment cell coordinate: repeated Attempts for one exact candidate and
   environment are exchangeable, but their identities must remain distinct."
  [scorecard attempts]
  (validate-scorecard scorecard)
  (when-not (map? attempts)
    (invalid! "Scorecard Attempts must be keyed by UUID"
              ::invalid-scorecard-attempts {:attempts attempts}))
  (let [entries (:scorecard/entries scorecard)
        entry-ids (set (map :attempt/id entries))]
    (when-not (= entry-ids (set (keys attempts)))
      (invalid! "Scorecard Attempt set differs from its certifications"
                ::scorecard-attempt-set-mismatch
                {:expected entry-ids :actual (set (keys attempts))}))
    (doseq [entry entries]
      (let [certified
            (or (some-> (get attempts (:attempt/id entry))
                        attempt/validate-attempt)
                (invalid! "Scorecard references an uncertified Attempt"
                          ::uncertified-scorecard-attempt
                          {:scorecard/id (:scorecard/content-id scorecard)
                           :attempt/id (:attempt/id entry)}))
            receipt (:attempt/receipt certified)
            expected {:attempt/content-id (:attempt/content-id certified)
                      :candidate/agent (roster/agent-ref
                                        (:attempt/agent certified))
                      :candidate/agent-content-id
                      (:attempt/agent-def-hash certified)
                      :environment (:attempt/environment receipt)
                      :reward (:attempt/reward receipt)
                      :passed? (passed? receipt)
                      :spend (get-in receipt [:attempt/metrics :spend])}
            actual (select-keys entry (keys expected))]
        (when-not (= expected actual)
          (invalid! "Scorecard entry differs from its certified Attempt"
                    ::scorecard-attempt-mismatch
                    {:scorecard/id (:scorecard/content-id scorecard)
                     :attempt/id (:attempt/id entry)
                     :expected expected :actual actual})))))
  scorecard)

(defn persist-scorecard!
  "Persist a completed canonical Scorecard through its Room store.

   Rooms without a store intentionally return an ephemeral value. A configured
   store must support certified Scorecards; returning a leaderboard projection
   that cannot be reconstructed from the Room would violate the evaluation
   boundary."
  [room scorecard]
  (validate-scorecard scorecard)
  (if-let [room-store (evidence/store-of room)]
    (if (satisfies? store/PScorecardStore room-store)
      (or (store/-store-scorecard! room-store (evidence/conversation-id room) scorecard)
          (invalid! "Scorecard was not durable"
                    ::scorecard-not-durable
                    {:scorecard/id (:scorecard/content-id scorecard)}))
      (invalid! "Configured Room store does not support durable Scorecards"
                ::unsupported-scorecard-store {:store (class room-store)}))
    scorecard))

(defn scorecard
  "Load one completed certified Scorecard from `room` by content UUID."
  [room scorecard-id]
  (if-let [room-store (evidence/store-of room)]
    (if (satisfies? store/PScorecardStore room-store)
      (store/-load-scorecard room-store (evidence/conversation-id room) scorecard-id)
      (invalid! "Configured Room store does not support durable Scorecards"
                ::unsupported-scorecard-store {:store (class room-store)}))
    nil))

(defn scorecard-bounded
  "Read one managed Scorecard under independent byte, dimension and matrix
   ceilings. Options may lower those ceilings. No legacy/unbounded fallback."
  ([room scorecard-id] (scorecard-bounded room scorecard-id {}))
  ([room scorecard-id options]
   (let [budget (read-bounds/limits options)]
     (when-not (uuid? scorecard-id)
       (throw (ex-info "A Scorecard content UUID is required" {:type ::invalid-scorecard-id})))
     (if-let [room-store (evidence/store-of room)]
       (if (satisfies? store/PBoundedScorecardStore room-store)
         (store/-load-scorecard-bounded room-store (evidence/conversation-id room) scorecard-id budget)
         (throw (ex-info "Room store has no bounded Scorecard reader"
                         {:type ::unsupported-bounded-scorecards})))
       nil))))

(defn scorecards
  "List completed certified Scorecards in `room` using indexed exact filters."
  ([room] (scorecards room {}))
  ([room opts]
   (if-let [room-store (evidence/store-of room)]
     (if (satisfies? store/PScorecardStore room-store)
       (store/-list-scorecards room-store (evidence/conversation-id room) opts)
       (invalid! "Configured Room store does not support durable Scorecards"
                 ::unsupported-scorecard-store {:store (class room-store)}))
     [])))

(defn run
  "Return a task (a child of the caller's run, or on the host a task in the
   runtime of `:world-parent`, default `room`) for one complete ExperimentDef.

   `evaluators` is a host-owned map from exact verifier refs to Evaluator
   capabilities. All candidates, evaluators, environment policies, and host
   admission ceilings are preflighted before the task is created. Cells are
   started one at a time as `run-admitted` (at most `:parallelism` running)
   admits them. Options include ordinary evaluation
   `:from`/`:parent-run`/`:world-parent` plus host-owned `:funding` (a
   `dvergr.agent.experiment.funding/plan`: what each cell is granted, the
   funding source and the amount its caller grants from it; a plan that
   grants money and names no source or amount is refused here,
   `funding/require-source!`. The job Run `:parent-run` becomes the
   experiment's wallet before the first cell starts, `funding/open!`: what
   the cells it funds need moves into it from the source, and whoever
   started that Run closes it, `funding/close!`, which returns the rest;
   without one the grants are split from the Room's development account.
   Cells the amount or the source does not cover do not run: the result's
   `:unfunded` says how many and what they need, no Scorecard is persisted,
   and a later run funds them), `:parallelism`,
   `:max-parallelism`, `:max-attempts`, an exact `:world-setups` capability
   map for environments that name setup references, and `:protocols` likewise
   for protocol references. Every cell is the task's child: cancelling the
   task cancels them, and it has stopped once it joined (K3). A cancelled
   cell can still have committed its Attempt (a cancel that arrives after an
   evaluation's claim waits for its commit, `evaluation/evaluate`): what was
   certified is in the store, not in the task's outcome, and a resumed run
   keeps such a cell.
   Experiment batches initially require discard settlement; retained partial
   experiments need durable execution identity and recovery first.

   With `:resume? true`, cells that already have an Attempt with a verdict of
   this exact ExperimentDef in `room`, made with the inputs the cell's
   candidate would be presented with now, are not run again; their Attempts
   enter the Scorecard. Every Attempt records its cell and its inputs id
   (`dvergr.agent.program/run-inputs`: the assembled system prompt, the tools
   offered, the resolved model; a protocol's ref, model and `:inputs`) in its
   receipt metrics, so an interrupted experiment continues where it stopped,
   and a cell made with other inputs (a changed prompt text, tool schema or
   model alias; or an Attempt from before inputs ids were recorded) runs
   again, as a B-gate re-runs a spin whose captured environment changed. The
   old Attempts stay in the store and enter no Scorecard; the result's
   `:stale-cells` counts the cells that run again for this reason. Resumed
   or not, a cell whose Run records other inputs than computed for it
   before the cells start is `:unpredicted?` and no Scorecard is persisted
   (`:incomplete {:unpredicted n}`): every cell of a Scorecard was made with
   exactly the inputs computed for it.

   With `:complete-only? true` no Scorecard is persisted while any cell's
   Attempt has no verdict (`verdict?`: an infrastructure fault is not one, a
   model-caused failure is);
   the result carries `:incomplete {:cells n}` instead, and a resumed run
   re-runs exactly those cells.

   `:admit` (`(fn [cell])` → nil or a refusal) is asked before each cell starts;
   refused cells do not run, the result carries the first refusal as
   `:refused`, and no Scorecard is persisted until a resumed run completes
   them (e.g. a subscription allowance, `dvergr.model.subscription/governor`)."
  ([room team experiment evaluators]
   (run room team experiment evaluators {}))
  ([room team experiment evaluators
    {:keys [parallelism max-parallelism max-attempts world-setups protocols
            resume? complete-only? on-result admit]
     :or {parallelism 1 max-parallelism 16 max-attempts 256 world-setups {}
          protocols {}}
     :as opts}]
   (validate-experiment experiment)
   (when-not (map? evaluators)
     (invalid! "Experiment evaluators must be a host capability map"
               ::invalid-evaluators {:evaluators evaluators}))
   (when-not (map? world-setups)
     (invalid! "Experiment WorldSetups must be a host capability map"
               ::invalid-world-setups {:world-setups world-setups}))
   (doseq [candidate (:experiment/candidates experiment)]
     (exact-agent! team candidate))
   (doseq [definition (get-in experiment
                              [:experiment/dataset :dataset/environments])]
     (evaluator! evaluators definition)
     (when (and (seq (:checkpoints (world-setup! world-setups definition)))
                (some? workspace/*workspace-dir*))
       ;; the cells' inputs are predicted at the checkpoint, never at a
       ;; host workspace override
       (invalid! "Checkpoint prediction cannot use a host workspace override"
                 ::checkpoint-workspace-override {}))
     (protocol! protocols definition)
     (when-not (= :discard (get-in definition
                                   [:environment/world :settlement]))
       (invalid! "Experiment batches currently require :discard settlement"
                 ::retained-experiment-unsupported
                 {:environment (environment/environment-ref definition)
                  :settlement (get-in definition
                                      [:environment/world :settlement])})))
   (when-let [unknown (seq (remove #{:from :parent-run :world-parent :parallelism
                                     :max-parallelism :max-attempts
                                     :world-setups :protocols
                                     :resume? :complete-only? :on-result :admit :experiment-capabilities :delegation-policy
                                     :funding}
                                   (keys opts)))]
     (invalid! "Experiment contains unknown run options"
               ::unknown-run-options {:unknown (set unknown)}))
   (doseq [[label value] [["Experiment :parallelism" parallelism]
                          ["Experiment :max-parallelism" max-parallelism]
                          ["Experiment :max-attempts" max-attempts]]]
     (positive-int! label value))
   (when (> parallelism max-parallelism)
     (invalid! "Experiment parallelism exceeds the host admission ceiling"
               ::parallelism-exceeds-ceiling
               {:parallelism parallelism :max-parallelism max-parallelism}))
   (let [attempt-count (* (count (:experiment/candidates experiment))
                          (count (get-in experiment
                                         [:experiment/dataset
                                          :dataset/environments]))
                          (:experiment/repetitions experiment))
         _ (when (> attempt-count max-attempts)
             (invalid! "Experiment size exceeds the host admission ceiling"
                       ::attempts-exceed-ceiling
                       {:attempt-count attempt-count
                        :max-attempts max-attempts}))
         base-evaluation-opts (select-keys opts [:from :parent-run :world-parent :experiment-capabilities :delegation-policy])
         capabilities {:world-setups world-setups :protocols protocols}
         ;; what each cell is granted (`funding/plan`), given by the host:
         ;; money it grants comes from a source its caller named
         ;; (`require-source!`). Money an environment names is its cell's
         ;; grant too: a paid candidate's is refused the same way unless a
         ;; host's plan covers it or a job holds it (`:parent-run`: a child
         ;; experiment admitted with it from its parent's grant)
         funding-plan (:funding opts)
         _ (funding/require-source! (or funding-plan
                                        (when-not (:parent-run opts)
                                          (funding/environment-plan team experiment))))
         cell-funding (fn [candidate definition]
                        (when funding-plan
                          (funding/cell-funding funding-plan [(:candidate/id candidate)
                                                              (:environment/content-id definition)])))

         ;; Validate every distinct candidate/environment pairing once before
         ;; execution. Repetitions are constructed lazily per bounded batch.
         _ (doseq [candidate (:experiment/candidates experiment)
                   definition (get-in experiment
                                      [:experiment/dataset
                                       :dataset/environments])]
             (evaluation/validate-evaluation
              room team (:candidate/agent candidate)
              definition (evaluator! evaluators definition)
              (cell-evaluation-opts capabilities (merge base-evaluation-opts (cell-funding candidate definition))
                                    definition)))
         cell-key (fn [job] [(get-in job [:candidate :candidate/id])
                             (get-in job [:environment :environment/content-id])
                             (:repetition job)])
         all-jobs (jobs experiment)
         ;; host work before the cells: what each cell's candidate would be
         ;; presented with now (a kept cell must have been made with exactly
         ;; that, and so must a new one), and for a resume the cells done
         plan! (fn []
                 (let [current (current-inputs-ids room team experiment protocols world-setups opts)
                       {:keys [done stale]} (if resume?
                                              (completed-cells room experiment current
                                                               (current-charging-ids team experiment protocols))
                                              {:done {} :stale #{}})]
                   (when (seq stale)
                     (log/info ::inputs-changed "Cells made with other inputs run again" {:experiment (:experiment/content-id experiment) :cells (count stale)}))
                   ;; the experiment's wallet: its job Run's, holding what
                   ;; the cells that run are granted and may overdraw, and
                   ;; the judge's line
                   (let [to-run (vec (remove #(contains? done (cell-key %)) all-jobs))
                         ;; moved from the funding source into the job
                         ;; Run's wallet (`:parent-run`); without a job Run
                         ;; the grants are split from the development
                         ;; account. Cells it does not cover do not run.
                         funded (when funding-plan
                                  (funding/open! room (:parent-run opts) funding-plan
                                                 (mapv #(subvec (cell-key %) 0 2) to-run)))]
                     (when (seq (:unfunded funded))
                       (log/warn ::unfunded-cells "The funding source or the amount does not cover every cell: the others do not run"
                                 {:experiment (:experiment/content-id experiment)
                                  :cells (count (:unfunded funded))
                                  :short-dollars (funding/dollars (:short-microdollars funded))
                                  :available-dollars (funding/dollars (:available funded))}))
                     {:current current :done done :stale stale :funded funded
                      :unfunded (into #{} (map #(cell-key (nth to-run %))) (:unfunded funded))})))]
     ;; the cells' world-parent's runtime owns it on the host (F9)
     (d/owned-task
      (or (:world-parent opts) room)
      (fn [] (spindel/task
              (let [{:keys [current done stale funded unfunded]} (host/blocking (plan!))
                    resumed (keep (fn [job]
                                    (when-let [a (get done (cell-key job))]
                                      {:attempt a :experiment/job (experiment-job job)
                                       :resumed? true}))
                                  all-jobs)
            ;; constructors: a cell's task (and its Run) exists only once
            ;; `run-admitted` starts it
                    cell-fns (mapv (fn [job]
                                     #(cell-task room team evaluators capabilities
                                                 (merge base-evaluation-opts
                                                        (cell-funding (:candidate job) (:environment job)))
                                                 experiment job on-result
                                                 (boolean complete-only?) admit
                                                 (get current [(get-in job [:candidate :candidate/id])
                                                               (get-in job [:environment :environment/content-id])])))
                                   (remove #(or (contains? done (cell-key %)) (contains? unfunded (cell-key %)))
                                           all-jobs))
                    ;; cells the funding does not cover: not run, never on
                    ;; credit; a later run funds them
                    not-funded (keep (fn [job]
                                       (when (contains? unfunded (cell-key job))
                                         {:experiment/job (experiment-job job) :unfunded true}))
                                     all-jobs)
                    results (into (into (vec resumed) not-funded)
                          ;; complete-only cells contain their failures, so
                          ;; every cell runs; a fail-fast experiment stops at
                          ;; the first cell that fails, cancelling the rest
                                  (spindel/await (run-admitted cell-fns parallelism)))
                    errors (filterv :error results)
                    refused (filterv :refused results)]
                (when (and (seq errors) (not complete-only?))
                  (throw (ex-info (str "Experiment cell failed: " (:error (first errors)))
                                  {:type ::cell-failed :errors (mapv #(select-keys % [:experiment/job :error]) errors)})))
                (let [unfinished (count (remove #(and (:attempt %) (verdict? (:attempt %))) results))
              ;; Attempts made with other inputs than their cell's predicted
                      unpredicted (count (filter :unpredicted? results))
                      scorecard (if (or (and (or complete-only? (seq refused)) (pos? unfinished))
                                        (seq unfunded)
                                        (pos? unpredicted))
                                  {:incomplete {:cells (count (filter #(or (:unpredicted? %)
                                                                           (not (and (:attempt %) (verdict? (:attempt %)))))
                                                                      results))
                                                :unpredicted unpredicted
                                                :refused (count refused)
                                                :unfunded (count unfunded)
                                                :errors (mapv (fn [{:keys [error] job :experiment/job}]
                                                                {:candidate (get-in job [:candidate/id])
                                                                 :repetition (:repetition job)
                                                                 :error error})
                                                              errors)
                                                :faults (count (filter #(and (:attempt %) (not (verdict? (:attempt %))))
                                                                       results))}}
                          ;; a durable write: host work
                                  (host/blocking
                                   (->> results
                                        (make-scorecard experiment)
                                        (persist-scorecard! room))))]
                  {:experiment experiment
                   :execution {:parallelism parallelism
                               :attempt-count attempt-count}
           ;; cells whose verdicts were made with other inputs: run again
                   :stale-cells (count stale)
                   :results results
                   :refused (first (map :refused refused))
                   ;; cells the funding did not cover, and what they need
                   :unfunded (when (seq unfunded)
                               {:cells (count unfunded)
                                :short-microdollars (:short-microdollars funded)
                                :available-microdollars (:available funded)
                                :source (:source funded)})
                   ;; what was moved from the funding source for the cells
                   ;; that ran
                   :funded (when funded (select-keys funded [:source :microdollars :run]))
                   :attempts (mapv :attempt results)
                   :scorecard scorecard}))))))))

;; ============================================================================
;; Progress: derived from the Room's store
;; ============================================================================

(defn- candidate-progress [attempts]
  (let [verdicts (filter verdict? attempts)
        rewards (keep #(get-in % [:attempt/receipt :attempt/reward]) verdicts)
        metrics #(get-in % [:attempt/receipt :attempt/metrics])]
    {:done (count attempts)
     :verdicts (count verdicts)
     :faults (- (count attempts) (count verdicts))
     :reward-mean (when (seq rewards) (/ (reduce + rewards) (count rewards)))
     :microdollars (:microdollars (spend/measurements (map #(get-in (metrics %) [:spend]) attempts)))
     :failures (frequencies (keep #(get-in (metrics %) [:failure :cause]) attempts))}))

(defn progress
  "What the experiments in `room` have done so far, from its store alone:
   for each ExperimentDef (by content id) and candidate, the certified cells,
   verdicts (completed, or failed by the model itself), faults (failures of
   the path to the model, re-run on resume), mean reward over verdicts and
   failure causes, all of the Attempts made with the candidate's current
   inputs (`current-attempts`); spend, of every Attempt; `:inputs`, how its
   inputs changed (`inputs-changes`: cells re-run, cells awaiting a re-run,
   superseded Attempts); and the Room's Runs still running. The facts are
   the Attempts and Runs the experiment certified and started, so this is the
   same view while it runs, after it stops, and from any process holding the
   store."
  [room]
  (let [room-store (evidence/store-of room)
        attempts (if (satisfies? store/PAttemptStore room-store)
                   (store/-list-attempts room-store (evidence/conversation-id room) {:limit 1000000})
                   [])
        mine (filter #(get-in % [:attempt/receipt :attempt/metrics :experiment-content-id]) attempts)
        running (if (satisfies? store/PRoomStore room-store)
                  (try (store/-list-runs room-store (evidence/conversation-id room) {:status :running :limit 1000})
                       (catch Throwable _ []))
                  [])
        measured (spend/measurements (map #(get-in % [:attempt/receipt :attempt/metrics :spend]) mine))]
    {:experiments
     (->> mine
          (group-by #(get-in % [:attempt/receipt :attempt/metrics :experiment-content-id]))
          (mapv (fn [[content-id xs]]
                  (let [spent (into {} (map (fn [[c ys]]
                                              [c (spend/measurements (map #(get-in % [:attempt/receipt :attempt/metrics :spend]) ys))]))
                                    (group-by #(get-in % [:attempt/receipt :attempt/metrics :experiment-candidate]) xs))]
                    {:experiment/content-id content-id
                     :inputs (inputs-changes xs)
                     :candidates
                     (->> (current-attempts xs)
                          (group-by #(get-in % [:attempt/receipt :attempt/metrics :experiment-candidate]))
                          (mapv (fn [[c ys]] (merge (candidate-progress ys)
                                                    {:candidate/id c}
                                                    ;; what was spent, superseded Attempts too
                                                    (select-keys (get spent c) [:microdollars :priced? :unpriced-attempts
                                                                                :usage-reported? :unreported-attempts]))))
                          (sort-by (comp str :candidate/id))
                          vec)}))))
     :running (mapv #(select-keys % [:run/id :run/actor :run/started-at]) running)
     :microdollars (:microdollars measured)
     :priced? (:priced? measured)
     :unpriced-attempts (:unpriced-attempts measured)}))
