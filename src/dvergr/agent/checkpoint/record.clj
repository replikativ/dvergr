(ns dvergr.agent.checkpoint.record
  "The durable checkpoint codec is independent of world and provider lifetimes."
  (:require [clojure.edn :as edn]
            [dvergr.agent.conversation-capture :as capture]
            [dvergr.portable :as portable]
            [hasch.core :as hasch]
            [yggdrasil.protocols :as yp]))

(def version 5)

(def record-keys
  #{:checkpoint/version :checkpoint/run :checkpoint/control-room :checkpoint/step
    :checkpoint/agent :checkpoint/task :checkpoint/limits :checkpoint/conversation
    :checkpoint/bases :checkpoint/id})

(defn- invalid! [message data]
  (throw (ex-info message (assoc data :type :dvergr.agent.checkpoint/invalid-checkpoint))))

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
   hashes; else throw `:dvergr.agent.checkpoint/invalid-checkpoint`."
  [record]
  (let [v (:checkpoint/version record)
        required (case v
                   1 record-keys
                   2 (conj record-keys :checkpoint/outputs-nudged?)
                   3 (conj record-keys :checkpoint/outputs-nudged? :checkpoint/delegation-policy)
                   4 (conj record-keys :checkpoint/outputs-nudged? :checkpoint/delegation-policy
                           :checkpoint/authority)
                   5 (conj record-keys :checkpoint/outputs-nudged? :checkpoint/delegation-policy
                           :checkpoint/authority :checkpoint/review-basis)
                   (invalid! "Unsupported checkpoint version" {:version v}))]
    (when-not (and (map? record) (= required (set (keys record))))
      (invalid! "Checkpoint record keys" {:keys (when (map? record) (set (keys record)))}))
    (when (and (#{3 4 5} v)
               (not (or (and (#{4 5} v) (nil? (:checkpoint/delegation-policy record)))
                        (and (map? (:checkpoint/delegation-policy record))
                             (portable/data-value? (:checkpoint/delegation-policy record))))))
      (invalid! "Invalid delegation policy" {}))
    (when (or (= v 4) (and (= v 5) (some? (:checkpoint/authority record))))
      (let [{:keys [capability-refs deadline-at] :as authority} (:checkpoint/authority record)]
        (when-not (and (map? authority) (seq authority)
                       (every? #{:capability-refs :deadline-at} (keys authority))
                       (or (not (contains? authority :capability-refs))
                           (and (map? capability-refs) (portable/data-value? capability-refs)))
                       (or (not (contains? authority :deadline-at)) (integer? deadline-at)))
          (invalid! "Invalid checkpoint authority" {}))))
    (when (or (and (= v 2) (not (true? (:checkpoint/outputs-nudged? record))))
              (and (#{3 4 5} v) (not (boolean? (:checkpoint/outputs-nudged? record)))))
      (invalid! "Invalid output reminder state" {})))
  (let [{:checkpoint/keys [run control-room step agent task limits conversation bases id]} record]
    (when-not (and (uuid? run) (keyword? control-room) (uuid? id))
      (invalid! "Checkpoint identity" {}))
    (when-not (and (integer? step) (not (neg? step)))
      (invalid! "Checkpoint step must be a non-negative integer" {:step step}))
    (when-not (and (map? agent) (portable/data-value? agent))
      (invalid! "Checkpoint AgentDef must be plain data" {}))
    (when-not (portable/data-value? task)
      (invalid! "Checkpoint task must be plain data" {}))
    (when-not (and (map? limits) (portable/data-value? limits))
      (invalid! "Checkpoint limits must be a plain map" {}))
    (try (capture/validate-manifest! conversation)
         (catch Throwable t (invalid! "Checkpoint conversation manifest" {:error (ex-message t)})))
    (when-not (and (map? bases) (every? (fn [[sid b]] (and (string? sid) (base? b))) bases))
      (invalid! "Checkpoint bases" {:bases bases}))
    (when (= 5 (:checkpoint/version record))
      (let [original (:checkpoint/review-basis record)]
        (when-not (and (map? original) (= (set (keys bases)) (set (keys original)))
                       (every? (fn [{:keys [identity version] :as entry}]
                                 (and (= #{:identity :version} (set (keys entry)))
                                      (some? identity) (portable/data-value? identity)
                                      (or (uuid? version) (and (string? version) (seq version)))))
                               (vals original)))
          (invalid! "Checkpoint review basis" {}))))
    (when-not (= id (record-id record))
      (invalid! "Checkpoint id does not hash" {:id id})))
  record)

(defn make-record
  "A validated checkpoint record of the gap after model step `step` (0-based)
   of Run `run`, recorded by `control-room`. `authority` bounds a successor
   (`dvergr.agent.program/resume!`): `:capability-refs`, the refs of the
   Run's host capability scope (`dvergr.agent.evaluators/offered`; absent
   when the Run had none), and `:deadline-at`, its deadline in epoch ms."
  [{:keys [run control-room step agent task limits conversation bases outputs-nudged? delegation-policy
           authority review-basis]}]
  (let [record {:checkpoint/version 1
                :checkpoint/run run
                :checkpoint/control-room control-room
                :checkpoint/step step
                :checkpoint/agent agent
                :checkpoint/task task
                :checkpoint/limits (or limits {})
                :checkpoint/conversation conversation
                :checkpoint/bases bases}
        ;; Preserve existing encodings for unrestricted runs. Older
        ;; readers must refuse a delegated resume they cannot constrain.
        record (cond
                 (some? review-basis) (assoc record :checkpoint/version 5
                                             :checkpoint/review-basis review-basis
                                             :checkpoint/authority (not-empty authority)
                                             :checkpoint/delegation-policy delegation-policy
                                             :checkpoint/outputs-nudged? (boolean outputs-nudged?))
                 (seq authority) (assoc record :checkpoint/version 4
                                        :checkpoint/authority authority
                                        :checkpoint/delegation-policy delegation-policy
                                        :checkpoint/outputs-nudged? (boolean outputs-nudged?))
                 delegation-policy (assoc record :checkpoint/version 3
                                          :checkpoint/delegation-policy delegation-policy
                                          :checkpoint/outputs-nudged? (boolean outputs-nudged?))
                 outputs-nudged? (assoc record :checkpoint/version 2 :checkpoint/outputs-nudged? true)
                 :else record)
        record (assoc record :checkpoint/id (record-id record))]
    (validate! record)
    (when-not (= record (edn/read-string (portable/canonical-edn record)))
      (invalid! "Checkpoint record does not round-trip through EDN" {}))
    record))

(defn encode
  "The durable form of `record` (`:run/checkpoint`): canonical EDN, the same
   whatever printer vars the calling thread binds."
  [record]
  (portable/canonical-edn record))

(defn decode
  "The record of durable `:run/checkpoint` string `s`, or nil."
  [s]
  (when s (edn/read-string s)))
