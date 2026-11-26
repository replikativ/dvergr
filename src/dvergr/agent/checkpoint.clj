(ns dvergr.agent.checkpoint
  "Run checkpoints (port step 7, D10 option B): a dvergr record on the Run row
   that holds it, written at each gap between an LLM Run's model steps.

   The record names the step, the AgentDef the loop runs, the task, the
   captured conversation (`dvergr.agent.conversation-capture`) and one exact
   base per store. Its id is the content hash of the record without the id.
   `:checkpoint/run` is the Run that produced it and never changes; the row
   that holds it changes only through a resume's claim, so a holder's record
   was produced by the holder or by one of its `:run/resumes` ancestors
   (the producer contract the store's loader checks).

   The record is plain EDN on the row (`:run/checkpoint`); its conversation
   bytes are the GC-tracked artifact under `:run/conversation-ref`."
  (:require [clojure.edn :as edn]
            [dvergr.agent.conversation-capture :as capture]
            [hasch.core :as hasch]
            [yggdrasil.protocols :as yp]))

(def version 1)

(def record-keys
  #{:checkpoint/version :checkpoint/run :checkpoint/control-room :checkpoint/step
    :checkpoint/agent :checkpoint/task :checkpoint/conversation :checkpoint/bases
    :checkpoint/id})

(defn- invalid! [message data]
  (throw (ex-info message (assoc data :type ::invalid-checkpoint))))

(defn- data-value?
  "Portable plain data, as `dvergr.agent.roster/data-value?` (kept here so the
   store's writer does not load the roster)."
  [x]
  (cond
    (or (nil? x) (boolean? x) (string? x) (number? x) (keyword? x) (symbol? x) (uuid? x)) true
    (map? x) (every? (fn [[k v]] (and (data-value? k) (data-value? v))) x)
    (or (vector? x) (set? x) (list? x)) (every? data-value? x)
    :else false))

(defn record-id
  "The checkpoint id of `record`: the content hash of the record without it."
  [record]
  (hasch/uuid (dissoc record :checkpoint/id)))

(defn base?
  "A base in the layer's form: `{:snapshot id}` (a Datahike physical commit, a
   Git head, a Geschichte logical commit the fork recorded) or
   `{:checkpoint origin}` (a Geschichte workspace origin)."
  [b]
  (and (map? b) (= 1 (count b))
       (if (contains? b :checkpoint)
         (yp/checkpoint-origin? (:checkpoint b))
         (let [s (:snapshot b)] (and (string? s) (seq s))))))

(defn validate!
  "Return `record` when it is a well-formed checkpoint record whose id
   hashes; else throw `::invalid-checkpoint`."
  [record]
  (when-not (and (map? record) (= record-keys (set (keys record))))
    (invalid! "Checkpoint record keys" {:keys (when (map? record) (set (keys record)))}))
  (let [{:checkpoint/keys [run control-room step agent task conversation bases id]} record]
    (when-not (= version (:checkpoint/version record))
      (invalid! "Unsupported checkpoint version" {:version (:checkpoint/version record)}))
    (when-not (and (uuid? run) (keyword? control-room) (uuid? id))
      (invalid! "Checkpoint identity" {}))
    (when-not (and (integer? step) (not (neg? step)))
      (invalid! "Checkpoint step must be a non-negative integer" {:step step}))
    (when-not (and (map? agent) (data-value? agent))
      (invalid! "Checkpoint AgentDef must be plain data" {}))
    (when-not (data-value? task)
      (invalid! "Checkpoint task must be plain data" {}))
    (try (capture/validate-manifest! conversation)
         (catch Throwable t (invalid! "Checkpoint conversation manifest" {:error (ex-message t)})))
    (when-not (and (map? bases) (every? (fn [[sid b]] (and (string? sid) (base? b))) bases))
      (invalid! "Checkpoint bases" {:bases bases}))
    (when-not (= id (record-id record))
      (invalid! "Checkpoint id does not hash" {:id id})))
  record)

(defn make-record
  "A validated checkpoint record of the gap after model step `step` (0-based)
   of Run `run`, recorded by `control-room`."
  [{:keys [run control-room step agent task conversation bases]}]
  (let [record {:checkpoint/version version
                :checkpoint/run run
                :checkpoint/control-room control-room
                :checkpoint/step step
                :checkpoint/agent agent
                :checkpoint/task task
                :checkpoint/conversation conversation
                :checkpoint/bases bases}
        record (assoc record :checkpoint/id (record-id record))]
    (validate! record)
    (when-not (= record (edn/read-string (pr-str record)))
      (invalid! "Checkpoint record does not round-trip through EDN" {}))
    record))

(defn encode
  "The durable form of `record` (`:run/checkpoint`): EDN."
  [record]
  (pr-str record))

(defn decode
  "The record of durable `:run/checkpoint` string `s`, or nil."
  [s]
  (when s (edn/read-string s)))

(defn run-record
  "The checkpoint record durable `run` holds, or nil."
  [run]
  (decode (:run/checkpoint run)))
