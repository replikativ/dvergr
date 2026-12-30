(ns dvergr.room.store.datahike
  "Datahike PRoomStore — wraps the existing :chat/* :room/* :message/*
   schema. Same backing data the old `dvergr.rooms` namespace read
   from; this just exposes it behind the unified protocol so Rooms
   can be persistence-agnostic.

   The store maps a Room's keyword id ↔ a Datahike :chat/id UUID via
   the :room/slug attribute (`slug->room-id`/`room-id->slug` in
   `dvergr.room.store`)."
  (:require [clojure.edn :as edn]
            [datahike.api :as dh]
            [dvergr.agent.attempt :as attempt]
            [dvergr.agent.attempt.governance :as attempt-governance]
            [dvergr.agent.checkpoint.record :as checkpoint]
            [dvergr.agent.spend :as spend]
            [dvergr.agent.conversation-capture :as conversation]
            [dvergr.artifact :as artifact]
            [dvergr.attempt.bounds :as attempt-bounds]
            [dvergr.chat.schema :as schema]
            [dvergr.chat.persist :as persist]
            [dvergr.room.store :as store]
            [dvergr.room.store.operations :as operations]
            [dvergr.scorecard.bounds :as read-bounds]
            [dvergr.resource.ledger :as resource-ledger]
            [dvergr.resource.seal :as wallet-seal]
            [kontor.gate :as kontor-gate]
            [kontor.resource :as resource]
            [hasch.core :as hasch]
            [replikativ.logging :as log]
            [dvergr.substrate.load :as load]))

(defn- validate-scorecard [value]
  ;; DatahikeStore is loaded below discourse, which the Experiment interpreter
  ;; itself uses. Resolve the pure validator at the store call boundary rather
  ;; than introducing that namespace cycle at load time.
  ((load/resolve! 'dvergr.agent.experiment/validate-scorecard) value))

(defn- validate-scorecard-attempts [value attempts]
  ((load/resolve! 'dvergr.agent.experiment/validate-scorecard-attempts)
   value attempts))

;; =============================================================================
;; Helpers
;; =============================================================================

(defn- room-by-slug
  [conn slug]
  (dh/q '[:find (pull ?e [:chat/id :chat/title :chat/updated-at
                          :room/slug :room/type :room/parent-id
                          :room/telegram-chat-id :room/agent-ids]) .
          :in $ ?slug
          :where [?e :room/slug ?slug]]
        @conn slug))

(def ^:private run-write-locks
  "Locks of Run and Attempt writes, striped by id."
  (vec (repeatedly 256 #(Object.))))

(defn- run-write-lock [id]
  (nth run-write-locks (mod (hash id) (count run-write-locks))))

(defn- room->metadata
  "Convert a Datahike room entity to the PRoomStore metadata shape."
  [ent]
  (when ent
    (cond-> {:id              (store/slug->room-id (:room/slug ent))
             :slug            (:room/slug ent)
             :title           (:chat/title ent)
             :chat-id         (:chat/id ent)
             :type            (or (:room/type ent) :internal)
             :updated-at      (:chat/updated-at ent)
             :agent-ids       (set (:room/agent-ids ent))}
      (:room/parent-id ent)        (assoc :parent-id (store/slug->room-id
                                                      (some-> (dh/q '[:find (pull ?p [:room/slug]) .
                                                                      :in $ ?pid
                                                                      :where [?p :chat/id ?pid]]
                                                                    @(:conn ent) (:room/parent-id ent))
                                                              :room/slug)))
      (:room/telegram-chat-id ent) (assoc :telegram-chat-id (:room/telegram-chat-id ent)))))

(defn- metadata->room-tx
  "Build a Datahike tx for a room metadata map."
  [conn {:keys [slug title chat-id type parent-id agent-ids telegram-chat-id]}]
  (let [chat-id (or chat-id
                    (some-> (room-by-slug conn slug) :chat/id)
                    (random-uuid))
        ;; Resolve the parent's chat-id IN THIS store. Per-room stores (RF5) hold
        ;; only their own room row, so a cross-room parent often isn't present —
        ;; only set :room/parent-id when it actually resolves (else datahike
        ;; rejects a nil value + spams the boot log).
        parent-chat-id (when parent-id
                         (some-> (room-by-slug conn (store/room-id->slug parent-id))
                                 :chat/id))
        base    (schema/create-chat-entity {:id chat-id :title (or title slug)})
        room    (cond-> (merge base
                               {:room/slug slug
                                :room/type (or type :internal)})
                  (seq agent-ids)
                  (assoc :room/agent-ids (set agent-ids))

                  telegram-chat-id
                  (assoc :room/telegram-chat-id (long telegram-chat-id))

                  parent-chat-id
                  (assoc :room/parent-id parent-chat-id))]
    [chat-id room]))

(defn- message->entity
  "Convert a discourse.Message (or message-shaped map) to a Datahike
   message entity tied to the given chat-id."
  [chat-id msg write-id]
  (let [msg          (store/normalize-message-thread msg)
        content      (str (:content msg))
        msg-id       (:id msg)
        ts           (some-> (:ts msg) (java.util.Date.))
        metadata     (store/validate-message-metadata! (:metadata msg))
        attachment   (:attachment metadata)
        provenance   (:provenance metadata)
        object       (:object metadata)
        failure      (:failure metadata)
        blob-id      (:blob-id attachment)
        role         (store/infer-role msg)
        source-user  (or (:source-user metadata)
                         (some-> (:from msg) name)
                         "unknown")]
    (cond-> {:message/id         msg-id
             :message/write-id   write-id
             :message/chat       [:chat/id chat-id]
             :message/role       role
             :message/content    content
             :message/created-at (or ts (java.util.Date.))
             :message/source-user source-user}
      (keyword? (:from msg)) (assoc :message/from (:from msg))
      (keyword? (:to msg)) (assoc :message/to (:to msg))
      (uuid? (:in-reply-to msg)) (assoc :message/in-reply-to (:in-reply-to msg))
      (uuid? (:thread-root-id msg)) (assoc :message/thread-root-id (:thread-root-id msg))
      (uuid? (:run-id metadata)) (assoc :message/run-id (:run-id metadata))
      (:source-username metadata) (assoc :message/source-username (:source-username metadata))
      (:source-user-id  metadata) (assoc :message/source-user-id  (long (:source-user-id metadata)))
      (seq (:audience metadata)) (assoc :message/audience (set (:audience metadata)))
      (seq (:dvergr/recipients metadata)) (assoc :message/recipients (:dvergr/recipients metadata))
      (seq (:mentions metadata)) (assoc :message/mention-handles
                                        (set (map str (:mentions metadata))))
      (:kind metadata) (assoc :message/metadata-kind (:kind metadata))
      (:from metadata) (assoc :message/context-from (:from metadata))
      (:source metadata) (assoc :message/source (:source metadata))
      (:schedule-id metadata) (assoc :message/schedule-id (:schedule-id metadata))
      (true? (:plain? metadata)) (assoc :message/plain? true)
      (uuid? blob-id) (assoc :message/attachment-store-ref blob-id)
      (and blob-id (not (uuid? blob-id)))
      (assoc :message/attachment-blob-id (str blob-id))
      (:node-id attachment) (assoc :message/attachment-node-id
                                   (str (:node-id attachment)))
      (:mime attachment) (assoc :message/attachment-mime (:mime attachment))
      (:name attachment) (assoc :message/attachment-name (:name attachment))
      (:size attachment) (assoc :message/attachment-size (long (:size attachment)))
      (:mode provenance) (assoc :message/provenance-mode (:mode provenance))
      (:source provenance) (assoc :message/provenance-source (:source provenance))
      (:kind object) (assoc :message/object-kind (:kind object))
      (:id object) (assoc :message/object-id (:id object))
      (:kind failure) (assoc :message/failure-kind (:kind failure))
      (:participant failure) (assoc :message/failure-participant (:participant failure))
      (:input failure) (assoc :message/failure-input (:input failure))
      (:message failure) (assoc :message/failure-message (:message failure))
      (:class failure) (assoc :message/failure-class (:class failure))
      (some? (:data failure)) (assoc :message/failure-data
                                     (binding [*print-length* nil *print-level* nil]
                                       (pr-str (:data failure))))
      (:notification/type metadata)
      (assoc :message/notification-type (:notification/type metadata))
      (:notification/agent metadata)
      (assoc :message/notification-agent (:notification/agent metadata))
      (:notification/task metadata)
      (assoc :message/notification-task (:notification/task metadata))
      (:notification/elapsed metadata)
      (assoc :message/notification-elapsed (long (:notification/elapsed metadata)))
      ;; Structured tool-uses (already serialized component maps from the
      ;; chat-ctx in-memory signal — :tool-use/id is plain string, not
      ;; unique, so re-transacting creates fresh components). This is how a
      ;; room captures an agent's tool activity at full fidelity, closing the
      ;; gap where the room-store path used to drop tool-uses the chat-ctx
      ;; path kept.
      (seq (:tool-uses metadata)) (assoc :message/tool-uses (vec (:tool-uses metadata)))
      (seq (:activities metadata)) (assoc :message/activities (vec (:activities metadata)))
      ;; Interleaved-thinking trace from a reasoning-model reply, so it survives
      ;; rehydration and is fed back to the model (see room-context seeding).
      (seq (:reasoning metadata))  (assoc :message/reasoning (:reasoning metadata)))))

(defn- write-status
  "Each logical store call chooses a new write ID. The transaction retry
   reuses it. An older envelope without a write ID is always a duplicate."
  [db write-id id]
  (if-let [entity (dh/entity db [:message/id id])]
    (if (= write-id (:message/write-id entity)) :inserted :duplicate)
    :failed))

(defn- store-message-if-absent
  "Transaction function implementing PRoomStore first-write-wins atomically.

   Datahike invokes this with the serialized transaction snapshot. A concurrent
   retry therefore either creates the message or observes the winner and emits
   no datoms; it can never upsert over an immutable envelope after an unlocked
   pre-read. The room timestamp belongs to the same decision.

   Run-correlated activity must name a Run of the same conversation: a Run of
   this database, or, for a store whose Runs are recorded in another
   (`with-run-store`, a fork's branch), `run-chat`: `{:found? :chat}` of the
   Run as that store holds it, read before the transaction (a Run record is
   never removed)."
  ([db entity room-touch] (store-message-if-absent db entity room-touch nil))
  ([db entity room-touch run-chat]
   (if (dh/entity db [:message/id (:message/id entity)])
     []
     (do
       (when (some :activity/run-id (:message/activities entity))
         (let [message-run-id (:message/run-id entity)
               run            (if run-chat
                                (when (:found? run-chat) {:run/chat {:chat/id (:chat run-chat)}})
                                (and message-run-id
                                     (dh/entity db [:run/id message-run-id])))
               chat-id        (second (:message/chat entity))]
           (when-not run
             (throw (ex-info "Run-correlated activity references a missing Run"
                             {:type :room-store/orphan-message-activity
                              :message-id (:message/id entity)
                              :run-id message-run-id})))
           (when-not (= chat-id (:chat/id (:run/chat run)))
             (throw (ex-info "Run-correlated activity crosses Room stores"
                             {:type :room-store/activity-room-mismatch
                              :message-id (:message/id entity)
                              :run-id message-run-id
                              :message-chat chat-id
                              :run-chat (:chat/id (:run/chat run))})))))
       [entity room-touch]))))

(defn with-run-store
  "`store` whose Runs are recorded in `run-store` (another DatahikeStore): a
   fork's branch, whose Runs its control room records
   (`dvergr.room.evidence`). Its Run-correlated activity is checked against
   `run-store`."
  [store run-store]
  (assoc store ::run-store run-store))

(defn- external-run
  "For a store with a `with-run-store`, the Run that message `entity`'s
   activity names, as that store records it; nil otherwise."
  [store entity]
  (when-let [run-store (::run-store store)]
    (when (some :activity/run-id (:message/activities entity))
      (let [run (some->> (:message/run-id entity) (vector :run/id) (dh/entity @(:conn run-store)))]
        {:found? (some? run) :chat (some-> run :run/chat :chat/id)}))))

(defn- store-attention-if-absent
  "Transaction function preserving immutable attention identity under races."
  [db entity]
  (if (dh/entity db [:attention/id (:attention/id entity)])
    []
    (do
      (when (= :applied (:attention/status entity))
        (let [decision (dh/entity db [:attention/id (:attention/decision-id entity)])
              semantic-attrs [:attention/participant :attention/message-id
                              :attention/run-id :attention/memory
                              :attention/activation :attention/control
                              :attention/at :attention/priority
                              :attention/reason :attention/metadata-edn]]
          (when-not decision
            (throw (ex-info "Applied attention references a missing decision"
                            {:type :room-store/orphan-attention-disposition
                             :entity entity})))
          (when-not (= :ready (:attention/status decision))
            (throw (ex-info "Only ready attention can be applied"
                            {:type :room-store/invalid-attention-disposition
                             :entity entity})))
          (when-not (= (second (:attention/chat entity))
                       (:chat/id (:attention/chat decision)))
            (throw (ex-info "Attention disposition crosses Room stores"
                            {:type :room-store/attention-room-mismatch
                             :entity entity})))
          (when-not (every? #(= (get decision %) (get entity %)) semantic-attrs)
            (throw (ex-info "Applied attention axes differ from its decision"
                            {:type :room-store/attention-disposition-mismatch
                             :entity entity})))
          (if (= :enqueue (:attention/activation entity))
            (let [result-run-id (:attention/result-run-id entity)
                  result-run (and result-run-id
                                  (dh/entity db [:run/id result-run-id]))]
              (when-not result-run-id
                (throw (ex-info "Applied enqueue attention requires a successor Run"
                                {:type :room-store/missing-attention-result-run
                                 :entity entity})))
              (when-not result-run
                (throw (ex-info "Applied enqueue attention references a missing successor Run"
                                {:type :room-store/missing-attention-result-run
                                 :entity entity})))
              (when-not (and (= (second (:attention/chat entity))
                                (:chat/id (:run/chat result-run)))
                             (= (:attention/participant entity) (:run/actor result-run))
                             (= (:attention/message-id entity) (:run/trigger result-run)))
                (throw (ex-info "Applied enqueue attention references an unrelated successor Run"
                                {:type :room-store/invalid-attention-result-run
                                 :entity entity}))))
            (when (:attention/result-run-id entity)
              (throw (ex-info "Only applied enqueue attention may reference a successor Run"
                              {:type :room-store/unexpected-attention-result-run
                               :entity entity}))))))
      [entity])))

(defn- store-attempt-if-absent
  "Transaction function for immutable first-write-wins Attempt certification."
  [db entity]
  (if (dh/entity db [:attempt/id (:attempt/id entity)])
    []
    (let [chat-id (second (:attempt/chat entity))
          run-id (second (:attempt/run entity))
          run (dh/entity db [:run/id run-id])
          terminal? #{:completed :failed :cancelled}]
      (when-not run
        (throw (ex-info "Attempt references a missing Run"
                        {:type :room-store/invalid-attempt-run
                         :attempt/id (:attempt/id entity) :run/id run-id})))
      (when-not (= chat-id (:chat/id (:run/chat run)))
        (throw (ex-info "Attempt Run crosses Room stores"
                        {:type :room-store/attempt-room-mismatch
                         :attempt/id (:attempt/id entity) :run/id run-id})))
      (when-not (contains? terminal? (:run/status run))
        (throw (ex-info "Attempt Run is not terminal"
                        {:type :room-store/non-terminal-attempt-run
                         :attempt/id (:attempt/id entity)
                         :run/status (:run/status run)})))
      (when-not (= (:run/status run) (:attempt/status entity))
        (throw (ex-info "Attempt status differs from its Run"
                        {:type :room-store/attempt-run-status-mismatch
                         :run/status (:run/status run)
                         :attempt/status (:attempt/status entity)})))
      (doseq [[attempt-key run-key]
              [[:attempt/agent-def-hash :run/agent-def-hash]
               [:attempt/program-kind :run/program-kind]
               [:attempt/interpreter-version :run/interpreter-version]]]
        (when-not (= (get entity attempt-key) (get run run-key))
          (throw (ex-info "Attempt provenance differs from its Run"
                          {:type :room-store/attempt-run-provenance-mismatch
                           :attempt/key attempt-key
                           :attempt/value (get entity attempt-key)
                           :run/value (get run run-key)}))))
      (doseq [ref (:attempt/evidence-runs entity)]
        (let [evidence-run (dh/entity db ref)]
          (when-not (and evidence-run
                         (= chat-id (:chat/id (:run/chat evidence-run))))
            (throw (ex-info "Attempt evidence Run is missing or cross-Room"
                            {:type :room-store/invalid-attempt-evidence-run
                             :attempt/id (:attempt/id entity)
                             :run/ref ref})))))
      (doseq [ref (:attempt/evidence-messages entity)]
        (let [message (dh/entity db ref)]
          (when-not (and message
                         (= chat-id (:chat/id (:message/chat message))))
            (throw (ex-info "Attempt evidence message is missing or cross-Room"
                            {:type :room-store/invalid-attempt-evidence-message
                             :attempt/id (:attempt/id entity)
                             :message/ref ref})))))
      [entity])))

(defn- store-scorecard-if-absent
  "Transaction function for one immutable Scorecard over same-Room Attempts."
  [db entity]
  (if-let [existing (dh/entity db [:scorecard/id (:scorecard/id entity)])]
    (if (= (second (:scorecard/chat entity))
           (:chat/id (:scorecard/chat existing)))
      []
      (throw (ex-info "Scorecard identity belongs to another Room"
                      {:type :room-store/scorecard-room-mismatch
                       :scorecard/id (:scorecard/id entity)})))
    (let [chat-id (second (:scorecard/chat entity))]
      (doseq [ref (:scorecard/attempts entity)]
        (let [attempt-entity (dh/entity db ref)]
          (when-not attempt-entity
            (throw (ex-info "Scorecard references an uncertified Attempt"
                            {:type :room-store/invalid-scorecard-attempt
                             :scorecard/id (:scorecard/id entity)
                             :attempt/ref ref})))
          (when-not (= chat-id (:chat/id (:attempt/chat attempt-entity)))
            (throw (ex-info "Scorecard Attempt crosses Room stores"
                            {:type :room-store/scorecard-room-mismatch
                             :scorecard/id (:scorecard/id entity)
                             :attempt/id (:attempt/id attempt-entity)})))))
      [entity])))

(defn- assert-run-allocation-live
  "Transaction guard coupling a Run's first grant to its durable lifecycle.

   A receipt which appeared after the caller's optimistic read deliberately
   aborts this transaction. The adapter then re-enters Kontor's complete
   replay check, so a colliding command can never masquerade as a duplicate.
   Existing receipts take that replay path before this function is invoked and
   therefore remain replayable after the Run has terminated. The account and
   transfer datoms remain adjacent top-level operations, so Kontor's complete
   validation machinery still sees them before this guard and those operations
   commit as one transaction.

   This establishes the terminal-first boundary: a first grant cannot serialize
   after terminal state. If the grant commits first, ordinary Run lifecycle code
   remains responsible for returning or consuming it before finishing."
  [db wallet-spec transfer-spec]
  (let [transfer-id (:id transfer-spec)
        owner       (:owner wallet-spec)
        run-id      (when (and (vector? owner)
                               (= :run/id (first owner)))
                      (second owner))
        run         (and run-id (dh/entity db owner))]
    (when (dh/entity db [:kontor.resource-transfer/id transfer-id])
      (throw (ex-info "Run allocation receipt appeared concurrently"
                      {:type :room-store/concurrent-resource-allocation
                       :run/id run-id
                       :transfer/id transfer-id})))
    (when-not (and run
                   (= :grant (:kind transfer-spec))
                   (= [:kontor.resource-account/id (:id wallet-spec)]
                      (:destination transfer-spec)))
      (throw (ex-info "Run allocation does not identify its durable Run"
                      {:type :room-store/invalid-run-resource-allocation
                       :run/id run-id
                       :transfer/id transfer-id})))
    (when (contains? store/terminal-run-statuses (:run/status run))
      (throw (ex-info "A terminal Run cannot receive its first resource grant"
                      {:type :room-store/terminal-run-resource-allocation
                       :run/id run-id
                       :run/status (:run/status run)
                       :transfer/id transfer-id})))
    []))

(def ^:private message-pull-pattern
  '[:db/id :message/id :message/role :message/content
    :message/created-at :message/source-user
    :message/source-username :message/source-user-id
    :message/from :message/to :message/in-reply-to
    :message/thread-root-id :message/run-id
    :message/reasoning
    :message/audience :message/recipients :message/mention-handles
    :message/metadata-kind :message/context-from
    :message/source :message/schedule-id :message/plain?
    :message/attachment-store-ref
    :message/attachment-blob-id
    :message/attachment-node-id
    :message/attachment-mime
    :message/attachment-name
    :message/attachment-size
    :message/provenance-mode
    :message/provenance-source
    :message/object-kind :message/object-id
    :message/failure-kind :message/failure-participant :message/failure-input
    :message/failure-message :message/failure-class :message/failure-data
    :message/notification-type
    :message/notification-agent
    :message/notification-task
    :message/notification-elapsed
    {:message/tool-uses
     [:tool-use/id :tool-use/name
      {:tool-use/input [*]}]}
    {:message/activities
     [:activity/id :activity/run-id :activity/kind :activity/verb
      :activity/status :activity/tool-name :activity/tool-use-id
      :activity/outcome :activity/critical? :activity/at]}])

(def ^:private run-pull-pattern
  '[:run/id :run/kind :run/room :run/actor :run/trigger :run/parent :run/caused-by
    :run/roster :run/agent-version :run/program-kind :run/interpreter-version
    :run/agent-def-hash :run/chat-id
    :run/world :run/isolation :run/settlement-policy
    :run/settlement-status :run/settlement-reason :run/settlement-error
    :run/job-core-cleanup-ack :run/job-adapter-cleanup-ack :run/family-return-ack
    :run/job-offer :run/job-experiment :run/job-scorecard :run/job-result-state
    :run/status :run/created-at :run/started-at :run/updated-at :run/ended-at
    :run/reason :run/error :run/checkpoint :run/conversation-ref :run/resumed-by :run/resumes
    :run/search :run/role :run/access])

(def ^:private attempt-pull-pattern
  '[:attempt/id :attempt/content-id :attempt/payload-ref :attempt/payload-blob
    :attempt/payload-codec :attempt/environment-id
    :attempt/environment-version :attempt/environment-content-id
    :attempt/verifier-id :attempt/verifier-version
    :attempt/provider :attempt/model :attempt/status
    :attempt/started-at :attempt/elapsed-ms :attempt/certified-at
    :attempt/reward :attempt/agent-def-hash :attempt/program-kind
    :attempt/interpreter-version :attempt/prompt-id
    :attempt/model-resolution :attempt/model-steps
    :attempt/evidence-content-id :attempt/settlement-intent
    :attempt/microdollars :attempt/notional-microdollars
    :attempt/spend-priced? :attempt/notional-priced? :attempt/usage-reported?
    :attempt/experiment-content-id :attempt/experiment-candidate
    :attempt/inputs-id
    {:attempt/run [:run/id]}
    {(limit :attempt/evidence-runs nil) [:run/id]}
    {(limit :attempt/evidence-messages nil) [:message/id]}
    {(limit :attempt/checks nil) [:attempt.check/id :attempt.check/key
                                  :attempt.check/passed?]}])

;; Cardinality-many references are pulled with (limit attr nil): Datahike's
;; pull takes the first 1000 values by default, and a Scorecard over more
;; than 1000 Attempts then fails its own projection check.
(def ^:private scorecard-header-pull-pattern
  '[:scorecard/id :scorecard/payload-ref :scorecard/payload-blob :scorecard/payload-codec
    :scorecard/experiment-id :scorecard/experiment-version
    :scorecard/experiment-content-id :scorecard/dataset-id
    :scorecard/dataset-version :scorecard/dataset-content-id :scorecard/stored-at])

(def ^:private scorecard-attempt-pull-pattern [:attempt/id :attempt/content-id])

(def ^:private scorecard-summary-pull-pattern
  '[:scorecard.summary/id :scorecard.summary/candidate-id
    :scorecard.summary/candidate-content-id
    :scorecard.summary/attempt-count :scorecard.summary/passed-count
    :scorecard.summary/reward-sum :scorecard.summary/reward-mean])

(def ^:private scorecard-pull-pattern
  (into scorecard-header-pull-pattern
        [{(list 'limit :scorecard/attempts nil) scorecard-attempt-pull-pattern}
         {(list 'limit :scorecard/summaries nil) scorecard-summary-pull-pattern}]))

(def ^:private attention-pull-pattern
  '[:attention/id :attention/participant :attention/message-id
    :attention/decision-id :attention/run-id :attention/result-run-id
    :attention/memory :attention/activation
    :attention/control :attention/at :attention/priority
    :attention/status :attention/reason :attention/metadata-edn
    :attention/created-at])

(defn- run->entity [chat-id run]
  (cond-> {:run/id         (:run/id run)
           :run/chat       [:chat/id chat-id]
           :run/kind       (:run/kind run)
           :run/room       (:run/room run)
           :run/actor      (:run/actor run)
           :run/trigger    (:run/trigger run)
           :run/status     (:run/status run)
           :run/created-at (:run/created-at run)
           :run/started-at (:run/started-at run)
           :run/updated-at (:run/updated-at run)}
    (:run/parent run)   (assoc :run/parent (:run/parent run))
    (seq (:run/caused-by run)) (assoc :run/caused-by (:run/caused-by run))
    (:run/roster run) (assoc :run/roster (:run/roster run))
    (:run/agent-version run) (assoc :run/agent-version (:run/agent-version run))
    (:run/program-kind run) (assoc :run/program-kind (:run/program-kind run))
    (:run/interpreter-version run)
    (assoc :run/interpreter-version (:run/interpreter-version run))
    (:run/agent-def-hash run) (assoc :run/agent-def-hash (:run/agent-def-hash run))
    (:run/chat-id run) (assoc :run/chat-id (:run/chat-id run))
    (:run/world run) (assoc :run/world (:run/world run))
    (:run/isolation run) (assoc :run/isolation (:run/isolation run))
    (:run/settlement-policy run)
    (assoc :run/settlement-policy (:run/settlement-policy run))
    (:run/settlement-status run)
    (assoc :run/settlement-status (:run/settlement-status run))
    (:run/settlement-reason run)
    (assoc :run/settlement-reason (:run/settlement-reason run))
    (:run/settlement-error run)
    (assoc :run/settlement-error (:run/settlement-error run))
    (:run/family-return-ack run) (assoc :run/family-return-ack (:run/family-return-ack run))
    (:run/job-core-cleanup-ack run) (assoc :run/job-core-cleanup-ack (:run/job-core-cleanup-ack run))
    (:run/job-adapter-cleanup-ack run) (assoc :run/job-adapter-cleanup-ack (:run/job-adapter-cleanup-ack run))
    (:run/job-offer run) (assoc :run/job-offer (:run/job-offer run))
    (:run/job-experiment run) (assoc :run/job-experiment (:run/job-experiment run))
    (:run/job-scorecard run) (assoc :run/job-scorecard (:run/job-scorecard run))
    (:run/job-result-state run) (assoc :run/job-result-state (:run/job-result-state run))
    (:run/ended-at run) (assoc :run/ended-at (:run/ended-at run))
    (:run/checkpoint run) (assoc :run/checkpoint (:run/checkpoint run))
    (:run/conversation-ref run) (assoc :run/conversation-ref (:run/conversation-ref run))
    (:run/resumed-by run) (assoc :run/resumed-by (:run/resumed-by run))
    (:run/resumes run) (assoc :run/resumes (:run/resumes run))
    (:run/search run) (assoc :run/search (:run/search run))
    (:run/role run) (assoc :run/role (:run/role run))
    (:run/access run) (assoc :run/access (:run/access run))
    (:run/reason run)   (assoc :run/reason (:run/reason run))
    (:run/error run)    (assoc :run/error (str (:run/error run)))))

(defn- entity->run [entity]
  (cond-> entity
    (:run/caused-by entity) (update :run/caused-by set)))

(defn- check-id [attempt-id check-key]
  (hasch/uuid [:dvergr/attempt-check attempt-id check-key]))

(defn- attempt->entity [chat-id value payload-ref]
  (let [receipt (:attempt/receipt value)
        definition (:attempt/environment value)
        verifier (:environment/verifier definition)
        metrics (:attempt/metrics receipt)
        measurements (spend/measurements [(:spend metrics)])]
    (cond-> {:attempt/id (:attempt/id value)
             :attempt/chat [:chat/id chat-id]
             :attempt/run [:run/id (:attempt/run-id value)]
             :attempt/content-id (:attempt/content-id value)
             (if (uuid? payload-ref) :attempt/payload-ref :attempt/payload-blob) payload-ref
             :attempt/payload-codec :edn-v1
             :attempt/environment-id (:environment/id definition)
             :attempt/environment-version (:environment/version definition)
             :attempt/environment-content-id (:environment/content-id definition)
             :attempt/verifier-id (:verifier/id verifier)
             :attempt/verifier-version (:verifier/version verifier)
             :attempt/provider (:attempt/provider receipt)
             :attempt/model (:attempt/model receipt)
             :attempt/status (:attempt/status receipt)
             :attempt/started-at (java.util.Date. ^long (:attempt/started-at receipt))
             :attempt/elapsed-ms (long (:attempt/elapsed-ms receipt))
             :attempt/certified-at (java.util.Date. ^long (:attempt/certified-at value))
             :attempt/reward (double (:attempt/reward receipt))
             :attempt/spend-priced? (:priced? measurements)
             :attempt/notional-priced? (:notional-priced? measurements)
             :attempt/usage-reported? (:usage-reported? measurements)
             :attempt/agent-def-hash (:attempt/agent-def-hash value)
             :attempt/program-kind (:program-kind metrics)
             :attempt/interpreter-version (long (:interpreter-version metrics))
             :attempt/evidence-content-id (:attempt/evidence-content-id value)
             :attempt/evidence-runs
             (mapv (fn [id] [:run/id id]) (:attempt/evidence-run-ids value))
             :attempt/settlement-intent (:attempt/settlement-intent value)
             :attempt/checks
             (mapv (fn [[k passed?]]
                     {:attempt.check/id (check-id (:attempt/id value) k)
                      :attempt.check/key k
                      :attempt.check/passed? passed?})
                   (:attempt/checks receipt))}
      (:prompt-id metrics) (assoc :attempt/prompt-id (:prompt-id metrics))
      (:inputs-id metrics) (assoc :attempt/inputs-id (:inputs-id metrics))
      (:model-resolution metrics)
      (assoc :attempt/model-resolution (:model-resolution metrics))
      (:model-steps metrics) (assoc :attempt/model-steps (long (:model-steps metrics)))
      (get-in metrics [:spend :microdollars])
      (assoc :attempt/microdollars (long (get-in metrics [:spend :microdollars])))
      (get-in metrics [:spend :notional-microdollars])
      (assoc :attempt/notional-microdollars (long (get-in metrics [:spend :notional-microdollars])))
      (:experiment-content-id metrics)
      (assoc :attempt/experiment-content-id (:experiment-content-id metrics))
      (:experiment-candidate metrics)
      (assoc :attempt/experiment-candidate (:experiment-candidate metrics))
      (seq (:attempt/evidence-message-ids value))
      (assoc :attempt/evidence-messages
             (mapv (fn [id] [:message/id id])
                   (:attempt/evidence-message-ids value))))))

(defn- validate-attempt-projection [entity value]
  (attempt/validate-attempt value)
  (let [receipt (:attempt/receipt value)
        definition (:attempt/environment value)
        verifier (:environment/verifier definition)
        metrics (:attempt/metrics receipt)
        checks (into {}
                     (map (juxt :attempt.check/key
                                :attempt.check/passed?))
                     (:attempt/checks entity))
        projected {:attempt/id (:attempt/id value)
                   :attempt/content-id (:attempt/content-id value)
                   :attempt/environment-id (:environment/id definition)
                   :attempt/environment-version (:environment/version definition)
                   :attempt/environment-content-id
                   (:environment/content-id definition)
                   :attempt/verifier-id (:verifier/id verifier)
                   :attempt/verifier-version (:verifier/version verifier)
                   :attempt/provider (:attempt/provider receipt)
                   :attempt/model (:attempt/model receipt)
                   :attempt/status (:attempt/status receipt)
                   :attempt/started-at
                   (java.util.Date. ^long (:attempt/started-at receipt))
                   :attempt/elapsed-ms (:attempt/elapsed-ms receipt)
                   :attempt/certified-at
                   (java.util.Date. ^long (:attempt/certified-at value))
                   :attempt/reward (double (:attempt/reward receipt))
                   :attempt/agent-def-hash (:attempt/agent-def-hash value)
                   :attempt/program-kind (:program-kind metrics)
                   :attempt/interpreter-version (:interpreter-version metrics)
                   :attempt/prompt-id (:prompt-id metrics)
                   :attempt/model-resolution (:model-resolution metrics)
                   :attempt/model-steps (:model-steps metrics)
                   :attempt/evidence-content-id
                   (:attempt/evidence-content-id value)
                   :attempt/settlement-intent
                   (:attempt/settlement-intent value)
                   :attempt/check-map (:attempt/checks receipt)
                   :attempt/evidence-run-ids
                   (:attempt/evidence-run-ids value)
                   :attempt/evidence-message-ids
                   (or (:attempt/evidence-message-ids value) #{})}
        actual (assoc entity
                      :attempt/check-map checks
                      :attempt/evidence-run-ids
                      (into #{} (map :run/id)
                            (:attempt/evidence-runs entity))
                      :attempt/evidence-message-ids
                      (into #{} (map :message/id)
                            (:attempt/evidence-messages entity)))]
    (doseq [[k expected] (merge projected
                                ;; Projected since these attributes exist;
                                ;; checked where an Attempt has them.
                                (select-keys
                                 {:attempt/microdollars (get-in metrics [:spend :microdollars])
                                  :attempt/notional-microdollars (get-in metrics [:spend :notional-microdollars])
                                  :attempt/spend-priced? (:priced? (spend/measurements [(:spend metrics)]))
                                  :attempt/notional-priced? (:notional-priced? (spend/measurements [(:spend metrics)]))
                                  :attempt/usage-reported? (:usage-reported? (spend/measurements [(:spend metrics)]))
                                  :attempt/experiment-content-id (:experiment-content-id metrics)
                                  :attempt/experiment-candidate (:experiment-candidate metrics)
                                  :attempt/inputs-id (:inputs-id metrics)}
                                 (keys entity)))]
      (when-not (= expected (get actual k))
        (throw (ex-info "Attempt typed projection differs from exact payload"
                        {:type :room-store/corrupt-attempt-projection
                         :attempt/id (:attempt/id value)
                         :key k :expected expected :actual (get actual k)}))))
    value))

(defn- entity->attempt [entity artifacts]
  (when entity
    (when-not (= :edn-v1 (:attempt/payload-codec entity))
      (throw (ex-info "Unsupported Attempt payload codec"
                      {:type :room-store/unsupported-attempt-payload
                       :codec (:attempt/payload-codec entity)})))
    (let [value (artifact/get-value artifacts (or (:attempt/payload-ref entity) (:attempt/payload-blob entity)))]
      (when-not value
        (throw (ex-info "Attempt payload artifact is unavailable"
                        {:type :room-store/missing-attempt-payload
                         :attempt/id (:attempt/id entity)
                         :artifact/ref (or (:attempt/payload-ref entity) (:attempt/payload-blob entity))})))
      (validate-attempt-projection entity value))))

(def ^:private attempt-header-pull-pattern
  ;; No component/relation expansion, including Datahike's default pull limit.
  (vec (remove #{:attempt/payload-blob} (filter keyword? attempt-pull-pattern))))

(defn- bounded-attempt-relations [db entity attribute maximum]
  (let [references (into [] (take (inc maximum)) (dh/datoms db :eavt entity attribute))]
    (when (> (count references) maximum)
      (throw (ex-info "Attempt relation exceeds read limit"
                      {:type :room-store/attempt-read-limit :relation attribute})))
    references))

(defn- attempt-owned-reference [db reference pattern owner-attribute chat-id]
  (let [child (dh/pull db (conj pattern {owner-attribute [:chat/id]}) (:v reference))]
    (when-not (and child (uuid? (get child (first pattern)))
                   (= chat-id (get-in child [owner-attribute :chat/id])))
      (throw (ex-info "Attempt evidence is missing or outside its Room"
                      {:type :room-store/foreign-attempt-evidence :relation owner-attribute})))
    child))

(defn- load-bounded-attempt [conn artifacts room-id attempt-id options]
  (let [budget (attempt-bounds/limits options)]
    (when-not (and (some? room-id) (uuid? attempt-id))
      (throw (ex-info "An exact Room and Attempt UUID are required"
                      {:type :room-store/invalid-attempt-id})))
    (let [db @conn slug (store/room-id->slug room-id)]
      (when-let [[entity chat-id]
                 (dh/q '[:find [?a ?chat-id]
                         :in $ ?slug ?id
                         :where [?c :room/slug ?slug] [?c :chat/id ?chat-id]
                         [?a :attempt/chat ?c] [?a :attempt/id ?id]]
                       db slug attempt-id)]
        (let [header (dh/pull db attempt-header-pull-pattern entity)
              ;; Check every relation prefix before any child pull/blob read.
              roots (bounded-attempt-relations db entity :attempt/run 1)
              runs (bounded-attempt-relations db entity :attempt/evidence-runs (:max-evidence-runs budget))
              messages (bounded-attempt-relations db entity :attempt/evidence-messages (:max-evidence-messages budget))
              checks (bounded-attempt-relations db entity :attempt/checks (:max-checks budget))
              ref (:attempt/payload-ref header)]
          (when-not (= :edn-v1 (:attempt/payload-codec header))
            (throw (ex-info "Unsupported Attempt payload codec"
                            {:type :room-store/unsupported-attempt-payload})))
          (when-not (uuid? ref)
            (throw (ex-info "Bounded Attempts require managed UUID payloads"
                            {:type :room-store/unsupported-bounded-attempt-payload})))
          (when-not (= 1 (count roots))
            (throw (ex-info "Attempt requires its exact root Run"
                            {:type :room-store/corrupt-attempt-root})))
          (let [root (attempt-owned-reference db (first roots)
                                              [:run/id :run/status :run/agent-def-hash
                                               :run/program-kind :run/interpreter-version]
                                              :run/chat chat-id)
                _ (when-not (and (= attempt-id (:run/id root))
                                 (contains? #{:completed :failed :cancelled} (:run/status root))
                                 (every? (fn [[attempt-key run-key]]
                                           (= (get header attempt-key) (get root run-key)))
                                         [[:attempt/status :run/status]
                                          [:attempt/agent-def-hash :run/agent-def-hash]
                                          [:attempt/program-kind :run/program-kind]
                                          [:attempt/interpreter-version :run/interpreter-version]]))
                    (throw (ex-info "Attempt root Run differs from its identity"
                                    {:type :room-store/corrupt-attempt-root})))
                children (mapv #(attempt-owned-reference db % [:run/id] :run/chat chat-id) runs)
                message-children (mapv #(attempt-owned-reference db % [:message/id] :message/chat chat-id) messages)
                check-children (mapv #(dh/pull db [:attempt.check/id :attempt.check/key :attempt.check/passed?] (:v %)) checks)]
            (when-not (and (= (count check-children) (count (set (map :attempt.check/key check-children))))
                           (every? #(= (check-id attempt-id (:attempt.check/key %)) (:attempt.check/id %)) check-children))
              (throw (ex-info "Attempt check relation is corrupt"
                              {:type :room-store/corrupt-attempt-checks})))
            (let [loaded (artifact/get-bounded-value artifacts ref (:max-bytes budget))]
              (when-not loaded
                (throw (ex-info "Attempt payload artifact is unavailable"
                                {:type :room-store/missing-attempt-payload :attempt/id attempt-id})))
              (let [value (attempt-bounds/check-value! (:value loaded) budget)
                    projection (assoc header :attempt/run root :attempt/evidence-runs children
                                      :attempt/evidence-messages message-children :attempt/checks check-children)]
                (try (validate-attempt-projection projection value)
                     (catch clojure.lang.ExceptionInfo error
                       ;; Existing ordinary readers retain their diagnostics.
                       ;; A restricted reader must not reflect large/corrupt
                       ;; native fields or payloads through ex-data or cause.
                       (let [key (:key (ex-data error))]
                         (throw (ex-info "Attempt certification or typed projection differs from canonical data"
                                         (cond-> {:type :room-store/invalid-bounded-attempt
                                                  :reason :invalid-certification-or-projection
                                                  :attempt/id attempt-id}
                                           (contains? (set attempt-header-pull-pattern) key)
                                           (assoc :key key)))))))))))))))

(defn- scorecard-summary-id [scorecard-id candidate-id]
  (hasch/uuid [:dvergr/scorecard-summary scorecard-id candidate-id]))

(defn- scorecard->entity [chat-id value payload-ref stored-at]
  (let [definition (:scorecard/experiment value)
        dataset (:experiment/dataset definition)
        candidates (into {} (map (juxt :candidate/id identity)
                                 (:experiment/candidates definition)))
        scorecard-id (:scorecard/content-id value)]
    {:scorecard/id scorecard-id
     :scorecard/chat [:chat/id chat-id]
     (if (uuid? payload-ref) :scorecard/payload-ref :scorecard/payload-blob) payload-ref
     :scorecard/payload-codec :edn-v1
     :scorecard/experiment-id (:experiment/id definition)
     :scorecard/experiment-version (long (:experiment/version definition))
     :scorecard/experiment-content-id (:experiment/content-id definition)
     :scorecard/dataset-id (:dataset/id dataset)
     :scorecard/dataset-version (long (:dataset/version dataset))
     :scorecard/dataset-content-id (:dataset/content-id dataset)
     :scorecard/stored-at stored-at
     :scorecard/attempts
     (mapv (fn [entry] [:attempt/id (:attempt/id entry)])
           (:scorecard/entries value))
     :scorecard/summaries
     (mapv
      (fn [summary]
        (let [candidate (get candidates (:candidate/id summary))]
          {:scorecard.summary/id
           (scorecard-summary-id scorecard-id (:candidate/id summary))
           :scorecard.summary/candidate-id (:candidate/id summary)
           :scorecard.summary/candidate-content-id
           (:candidate/agent-content-id candidate)
           :scorecard.summary/attempt-count (long (:attempt-count summary))
           :scorecard.summary/passed-count (long (:passed-count summary))
           :scorecard.summary/reward-sum (double (:reward-sum summary))
           :scorecard.summary/reward-mean (double (:reward-mean summary))}))
      (:scorecard/summary value))}))

(defn- validate-scorecard-projection [entity value]
  (validate-scorecard value)
  (let [definition (:scorecard/experiment value)
        dataset (:experiment/dataset definition)
        candidates (into {} (map (juxt :candidate/id identity)
                                 (:experiment/candidates definition)))
        expected-summaries
        (set
         (map
          (fn [summary]
            (let [candidate (get candidates (:candidate/id summary))]
              {:scorecard.summary/id
               (scorecard-summary-id (:scorecard/content-id value)
                                     (:candidate/id summary))
               :scorecard.summary/candidate-id (:candidate/id summary)
               :scorecard.summary/candidate-content-id
               (:candidate/agent-content-id candidate)
               :scorecard.summary/attempt-count (:attempt-count summary)
               :scorecard.summary/passed-count (:passed-count summary)
               :scorecard.summary/reward-sum (double (:reward-sum summary))
               :scorecard.summary/reward-mean
               (double (:reward-mean summary))}))
          (:scorecard/summary value)))
        expected {:scorecard/id (:scorecard/content-id value)
                  :scorecard/experiment-id (:experiment/id definition)
                  :scorecard/experiment-version (:experiment/version definition)
                  :scorecard/experiment-content-id
                  (:experiment/content-id definition)
                  :scorecard/dataset-id (:dataset/id dataset)
                  :scorecard/dataset-version (:dataset/version dataset)
                  :scorecard/dataset-content-id (:dataset/content-id dataset)
                  :scorecard/attempts
                  (set (map (juxt :attempt/id :attempt/content-id)
                            (:scorecard/entries value)))
                  :scorecard/summaries expected-summaries}
        actual (assoc entity
                      :scorecard/attempts
                      (set (map (juxt :attempt/id :attempt/content-id)
                                (:scorecard/attempts entity)))
                      :scorecard/summaries
                      (set (:scorecard/summaries entity)))]
    (doseq [[k expected-value] expected]
      (when-not (= expected-value (get actual k))
        (throw
         (ex-info "Scorecard typed projection differs from exact payload"
                  {:type :room-store/corrupt-scorecard-projection
                   :scorecard/id (:scorecard/content-id value)
                   :key k :expected expected-value :actual (get actual k)}))))
    value))

(defn- entity->scorecard [entity artifacts]
  (when entity
    (when-not (= :edn-v1 (:scorecard/payload-codec entity))
      (throw (ex-info "Unsupported Scorecard payload codec"
                      {:type :room-store/unsupported-scorecard-payload
                       :codec (:scorecard/payload-codec entity)})))
    (let [value (artifact/get-value artifacts (or (:scorecard/payload-ref entity) (:scorecard/payload-blob entity)))]
      (when-not value
        (throw (ex-info "Scorecard payload artifact is unavailable"
                        {:type :room-store/missing-scorecard-payload
                         :scorecard/id (:scorecard/id entity)
                         :artifact/ref (or (:scorecard/payload-ref entity) (:scorecard/payload-blob entity))})))
      (validate-scorecard-projection entity value))))

(defn- bounded-scorecard-relations [db entity attribute maximum]
  (let [references (into [] (take (inc maximum)) (dh/datoms db :eavt entity attribute))]
    (when (> (count references) maximum)
      (throw (ex-info "Scorecard relation exceeds read limit"
                      {:type :room-store/scorecard-read-limit :relation attribute})))
    references))

(defn- load-bounded-scorecard [conn artifacts room-id scorecard-id options]
  (let [budget (read-bounds/limits options)]
    (when-not (uuid? scorecard-id)
      (throw (ex-info "A Scorecard content UUID is required" {:type :room-store/invalid-scorecard-id})))
    (let [db @conn slug (store/room-id->slug room-id)]
      (when-let [[entity chat-id]
                 (dh/q '[:find [?s ?chat-id]
                         :in $ ?slug ?id
                         :where [?c :room/slug ?slug] [?c :chat/id ?chat-id]
                         [?s :scorecard/chat ?c] [?s :scorecard/id ?id]]
                       db slug scorecard-id)]
        (let [header (dh/pull db scorecard-header-pull-pattern entity)
              ;; Check BOTH relation budgets before expanding either relation
              ;; or reading bytes. Each prefix stops at its own cap + 1.
              attempts (bounded-scorecard-relations db entity :scorecard/attempts (:max-cells budget))
              summaries (bounded-scorecard-relations db entity :scorecard/summaries (:max-candidates budget))
              ref (:scorecard/payload-ref header)]
          (when-not (= :edn-v1 (:scorecard/payload-codec header))
            (throw (ex-info "Unsupported Scorecard payload codec"
                            {:type :room-store/unsupported-scorecard-payload})))
          (when-not (uuid? ref)
            (throw (ex-info "Bounded Scorecards require managed UUID payloads"
                            {:type :room-store/unsupported-bounded-scorecard-payload})))
          (let [loaded (artifact/get-bounded-value artifacts ref (:max-bytes budget))]
            (when-not loaded
              (throw (ex-info "Scorecard payload artifact is unavailable"
                              {:type :room-store/missing-scorecard-payload :scorecard/id scorecard-id})))
            (let [value (read-bounds/check-value! (:value loaded) budget)
                  children (mapv (fn [reference]
                                   (let [child (dh/pull db (conj scorecard-attempt-pull-pattern
                                                                 {:attempt/chat [:chat/id]}) (:v reference))]
                                     (when-not (= chat-id (get-in child [:attempt/chat :chat/id]))
                                       (throw (ex-info "Scorecard Attempt is outside its Room"
                                                       {:type :room-store/foreign-scorecard-attempt})))
                                     child)) attempts)
                  projection (assoc header
                                    :scorecard/attempts children
                                    :scorecard/summaries
                                    (mapv #(dh/pull db scorecard-summary-pull-pattern (:v %)) summaries))]
              (validate-scorecard-projection projection value))))))))

(defn- attention->entity [chat-id fact]
  (cond-> (-> fact
              (dissoc :attention/metadata)
              (assoc :attention/chat [:chat/id chat-id]))
    (:attention/metadata fact)
    (assoc :attention/metadata-edn (pr-str (:attention/metadata fact)))

    (some? (:attention/priority fact))
    (update :attention/priority double)))

(defn- entity->attention [entity]
  (cond-> (dissoc entity :attention/metadata-edn)
    (:attention/metadata-edn entity)
    (assoc :attention/metadata (edn/read-string (:attention/metadata-edn entity)))))

;; =============================================================================
;; Store impl
;; =============================================================================

(defn- checkpoint-entity [db chat-id run-id]
  (when-let [entity (dh/pull db (into [:db/id] run-pull-pattern) [:run/id run-id])]
    (when (= (:db/id (dh/entity db [:chat/id chat-id]))
             (:db/id (:run/chat (dh/entity db [:run/id run-id]))))
      entity)))

(defn- text-refs-of
  "The text refs (`:run/conversation-text-refs`) the row `eid` roots in `db`,
   a set (empty for none or no row)."
  [db eid]
  (if (dh/entity db eid)
    (into #{} (map :v) (dh/datoms db :eavt eid :run/conversation-text-refs))
    #{}))

(defn- store-run-tx
  "Validate lifecycle updates against the serialized writer snapshot. In
   particular, a delayed admission must never reopen an acknowledged terminal
   fence. Local striped locks cannot establish this across lost write ACKs."
  [db chat-id run touched-at]
  (when-let [global (dh/entity db [:run/id (:run/id run)])]
    (when-not (= chat-id (:chat/id (:run/chat global)))
      (throw (ex-info "Run identity belongs to another conversation"
                      {:type :room-store/run-room-mismatch :run-id (:run/id run)}))))
  (let [load-run (fn [id]
                   (when (dh/entity db [:run/id id])
                     (some-> (checkpoint-entity db chat-id id) (dissoc :db/id) entity->run)))
        existing (load-run (:run/id run))
        ;; a plain write never writes the checkpoint attributes: it keeps them
        ;; from this db value (`:run/resumed-by` is the claim's: a change of
        ;; it is refused by `validate-run-update!`)
        held [:run/checkpoint :run/conversation-ref :run/conversation-text-refs :run/resumed-by]
        run (merge (dissoc run :run/checkpoint :run/conversation-ref :run/conversation-text-refs)
                   (select-keys existing [:run/checkpoint :run/conversation-ref]))
        run (->> (store/validate-run! run)
                 (store/validate-run-update! existing)
                 (store/validate-run-causes! existing load-run))
        ;; D-7a, D-7w: the write that moves a Run to :completed or :waiting
        ;; releases its checkpoint, in this same transaction
        release? (contains? #{:completed :waiting} (:run/status run))]
    (cond-> [(apply dissoc (run->entity chat-id run) held)
             {:db/id [:chat/id chat-id] :chat/updated-at touched-at}]
      (and release? (:run/checkpoint existing))
      (conj [:db/retract [:run/id (:run/id run)] :run/checkpoint (:run/checkpoint existing)])
      ;; the last settlement's word stands: one that landed clears the refusal
      (and (:run/settlement-error existing) (nil? (:run/settlement-error run)))
      (conj [:db/retract [:run/id (:run/id run)] :run/settlement-error (:run/settlement-error existing)])
      (and release? (:run/conversation-ref existing))
      (conj [:db/retract [:run/id (:run/id run)] :run/conversation-ref (:run/conversation-ref existing)])
      release?
      (into (map (fn [r] [:db/retract [:run/id (:run/id run)] :run/conversation-text-refs r]))
            (text-refs-of db [:run/id (:run/id run)])))))

(defn- refuse-checkpoint! [message run-id & [data]]
  (throw (ex-info message (merge {:type ::checkpoint-refused :run/id run-id} data))))

(defn- held-record
  "The checkpoint record `entity` holds, or nil."
  [entity]
  (some-> (:run/checkpoint entity) checkpoint/decode))

(defn record-run-checkpoint-tx
  "The writer's decision on a checkpoint record (§2.4): the row is this Room's
   and `:running`; its current id is `expected-id`; the record is the row's
   own (the producer records) for its Room; its step is above the current
   one's; its id hashes; its conversation is `ref`. The row's text roots
   become exactly `text-refs` (assert the new, retract the gone), and every
   ref in `skipped` (published without a rewrite) must be one of the row's
   roots at this transaction, else the write is refused (`:skip-not-held`)."
  [db chat-id store-room-id run-id expected-id encoded ref text-refs skipped]
  (let [current (checkpoint-entity db chat-id run-id)
        record (try (checkpoint/validate! (checkpoint/decode encoded))
                    (catch Throwable t
                      (refuse-checkpoint! "The checkpoint record is invalid" run-id {:error (ex-message t)})))
        prior (held-record current)]
    (when-not (and current (= :running (:run/status current))
                   (= (store/room-id->slug store-room-id)
                      (:room/slug (dh/entity db [:chat/id chat-id])))
                   (= expected-id (:checkpoint/id prior))
                   (= run-id (:checkpoint/run record))
                   (= (:run/room current) (:checkpoint/control-room record))
                   (or (nil? prior) (> (:checkpoint/step record) (:checkpoint/step prior)))
                   (= ref (get-in record [:checkpoint/conversation :ref])))
      (refuse-checkpoint! "Run checkpoint ownership or latest revision changed" run-id
                          {:expected expected-id :current (:checkpoint/id prior)}))
    (when-not (and (set? text-refs) (every? uuid? text-refs)
                   (<= (count text-refs) conversation/max-text-refs)
                   (set? skipped) (every? text-refs skipped))
      (refuse-checkpoint! "Invalid checkpoint text roots" run-id))
    (let [eid (:db/id current)
          held (text-refs-of db eid)]
      (when-not (every? held skipped)
        (refuse-checkpoint! "A text published without a rewrite is not rooted by the row" run-id
                            {:reason :skip-not-held}))
      (-> [{:db/id eid :run/checkpoint encoded
            :run/conversation-ref ref :run/updated-at (java.util.Date.)}]
          (into (comp (remove held) (map (fn [r] [:db/add eid :run/conversation-text-refs r])))
                (sort-by str text-refs))
          (into (comp (remove text-refs) (map (fn [r] [:db/retract eid :run/conversation-text-refs r])))
                (sort-by str held))))))

(defn admit-resumed-run-tx
  "The writer's decision on a resume's claim (§3.3): predecessor `pred-id` is
   this Room's, `:failed` or `:cancelled`, not resumed, and holds
   `checkpoint-id`; the successor `run` is new, valid, `:running`, caused by
   it and resumes it. One transaction admits the successor with the
   predecessor's checkpoint attributes from this db value, records the
   successor on the predecessor, and retracts them there."
  [db chat-id run pred-id checkpoint-id touched-at]
  (let [pred (checkpoint-entity db chat-id pred-id)
        record (held-record pred)
        run-id (:run/id run)]
    (when-not (and pred (contains? #{:failed :cancelled} (:run/status pred)))
      (refuse-checkpoint! "Only a failed or cancelled Run is resumed" pred-id
                          {:type ::run-not-stopped :run/status (:run/status pred)}))
    (when (:run/resumed-by pred)
      (refuse-checkpoint! "The Run was resumed before" pred-id
                          {:type ::already-resumed :run/resumed-by (:run/resumed-by pred)}))
    (when-not (and record (= checkpoint-id (:checkpoint/id record)))
      (refuse-checkpoint! "The Run does not hold that checkpoint" pred-id
                          {:checkpoint/id checkpoint-id :held (:checkpoint/id record)}))
    (when (dh/entity db [:run/id run-id])
      (refuse-checkpoint! "The successor exists already" run-id))
    (when-not (and (= :running (:run/status run))
                   (contains? (:run/caused-by run) pred-id)
                   (= pred-id (:run/resumes run))
                   (not (contains? run :run/resumed-by)))
      (refuse-checkpoint! "A successor is running, caused by and resuming its predecessor" run-id))
    (let [load-run (fn [id] (some-> (checkpoint-entity db chat-id id) (dissoc :db/id) entity->run))
          run (try (->> (store/validate-run! (apply dissoc run [:run/checkpoint :run/conversation-ref]))
                        (store/validate-run-update! nil)
                        (store/validate-run-causes! nil load-run))
                   (catch clojure.lang.ExceptionInfo e
                     (refuse-checkpoint! (ex-message e) run-id {:error (ex-data e)})))
          eid [:run/id pred-id]
          texts (sort-by str (text-refs-of db eid))]
      (-> [(cond-> (assoc (run->entity chat-id run)
                          :run/checkpoint (:run/checkpoint pred)
                          :run/conversation-ref (:run/conversation-ref pred))
             ;; the whole text root set moves with the record
             (seq texts) (assoc :run/conversation-text-refs (vec texts)))
           [:db/add eid :run/resumed-by run-id]
           [:db/retract eid :run/checkpoint (:run/checkpoint pred)]
           [:db/retract eid :run/conversation-ref (:run/conversation-ref pred)]
           [:db/add eid :run/updated-at touched-at]
           {:db/id [:chat/id chat-id] :chat/updated-at touched-at}]
          (into (map (fn [r] [:db/retract eid :run/conversation-text-refs r])) texts)))))

(defn release-run-checkpoint-tx
  "The writer's decision on a release (§2.4): the row is this Room's,
   `:failed` or `:cancelled`, and holds `checkpoint-id`."
  [db chat-id run-id checkpoint-id touched-at]
  (let [current (checkpoint-entity db chat-id run-id)]
    (when-not (and current (contains? #{:failed :cancelled} (:run/status current))
                   (= checkpoint-id (:checkpoint/id (held-record current))))
      (refuse-checkpoint! "Only a stopped Run's held checkpoint is released" run-id
                          {:checkpoint/id checkpoint-id}))
    (into [[:db/retract (:db/id current) :run/checkpoint (:run/checkpoint current)]
           [:db/retract (:db/id current) :run/conversation-ref (:run/conversation-ref current)]
           {:db/id (:db/id current) :run/updated-at touched-at}]
          (map (fn [r] [:db/retract (:db/id current) :run/conversation-text-refs r]))
          (sort-by str (text-refs-of db (:db/id current))))))

(defn- refusal-of
  "The writer's refusal `error` (a failed transaction) carries, or nil."
  [error]
  (loop [cause error seen #{}]
    (when (and cause (not (contains? seen cause)))
      (if (and (instance? clojure.lang.ExceptionInfo cause)
               (contains? #{::checkpoint-refused ::run-not-stopped ::already-resumed}
                          (:type (ex-data cause))))
        cause
        (recur (ex-cause cause) (conj seen cause))))))

(defn- interrupted-cause?
  "Whether `error` or a cause of it is an `InterruptedException`."
  [error]
  (loop [cause error seen #{}]
    (and cause (not (contains? seen cause))
         (or (instance? InterruptedException cause)
             (recur (ex-cause cause) (conj seen cause))))))

(defn- transact-checkpoint!
  "Submit `tx` and return its report; a refusal by the writer rethrows that
   refusal, any other failure is an unknown outcome (`unknown-type`). The
   interrupt of an interrupted caller is kept. With `close!`, the transaction
   is submitted off the caller's thread and `close!` runs once the writer has
   decided, even when the caller stopped waiting (it was interrupted): a
   publication guard closed by it outlives its caller."
  ([conn tx run-id unknown-type] (transact-checkpoint! conn tx run-id unknown-type nil))
  ([conn tx run-id unknown-type close!]
   (try
     (if close!
       (deref (try (future (try (dh/transact conn tx) (finally (close!))))
                   (catch Throwable t (close!) (throw t))))
       (dh/transact conn tx))
     (catch Throwable error
       (when (interrupted-cause? error)
         (.interrupt (Thread/currentThread)))
       (if-let [refusal (refusal-of error)]
         (throw refusal)
         (throw (ex-info "A Run checkpoint write was not acknowledged"
                         {:type unknown-type :run/id run-id} error)))))))

(defn- run-chain-reaches?
  "Whether the walk over `:run/resumes` from `holder` (an entity of `db`)
   reaches `producer-id`, each link in chat `chat-id` with the predecessor's
   `:run/resumed-by` naming its successor."
  [db chat-id holder producer-id]
  (loop [current holder seen #{}]
    (let [pred-id (:run/resumes current)]
      (cond
        (or (nil? pred-id) (contains? seen pred-id)) false
        :else
        (let [pred (checkpoint-entity db chat-id pred-id)]
          (cond
            (not (and pred (= (:run/id current) (:run/resumed-by pred))
                      (= (:run/room pred) (:run/room holder))))
            false
            (= producer-id pred-id) true
            :else (recur pred (conj seen pred-id))))))))

(defrecord DatahikeStore [conn artifacts]
  store/PMessageSnapshot
  (-message-id-snapshot [_ _]
    ;; The same global unique key used by -store-messages!.
    (let [db @conn]
      (fn [id] (dh/entity db [:message/id id]))))

  store/PRoomStore

  (-store-room! [_ room-id metadata]
    (let [slug    (or (:slug metadata) (store/room-id->slug room-id))
          [_ tx] (metadata->room-tx conn (assoc metadata :slug slug))]
      (try
        (dh/transact conn [tx
                           {:db/id [:chat/id (:chat/id tx)]
                            :chat/updated-at (java.util.Date.)}])
        (catch Throwable t
          (log/warn :room-store/datahike-store-room-failed {:room-id room-id :error (.getMessage t)})))))

  (-load-room [_ id-or-slug]
    (let [slug (cond
                 (keyword? id-or-slug) (store/room-id->slug id-or-slug)
                 :else                 (str id-or-slug))
          ent  (room-by-slug conn slug)]
      (when ent (assoc (room->metadata (assoc ent :conn conn))
                       :conn nil))))

  (-delete-room! [_ room-id]
    (let [slug (store/room-id->slug room-id)]
      (when-let [ent (room-by-slug conn slug)]
        (let [chat-id (:chat/id ent)
              msg-ids (dh/q '[:find [?mid ...]
                              :in $ ?cid
                              :where [?c :chat/id ?cid]
                              [?m :message/chat ?c]
                              [?m :message/id ?mid]]
                            @conn chat-id)
              run-ids (dh/q '[:find [?rid ...]
                              :in $ ?cid
                              :where
                              [?c :chat/id ?cid]
                              [?r :run/chat ?c]
                              [?r :run/id ?rid]]
                            @conn chat-id)
              acquisition-ids (dh/q '[:find [?id ...] :in $ ?room
                                      :where [?e :acquisition/room-id ?room]
                                      [?e :acquisition/id ?id]] @conn room-id)
              attempt-ids (dh/q '[:find [?aid ...]
                                  :in $ ?cid
                                  :where
                                  [?c :chat/id ?cid]
                                  [?a :attempt/chat ?c]
                                  [?a :attempt/id ?aid]]
                                @conn chat-id)
              scorecard-ids (dh/q '[:find [?sid ...]
                                    :in $ ?cid
                                    :where
                                    [?c :chat/id ?cid]
                                    [?s :scorecard/chat ?c]
                                    [?s :scorecard/id ?sid]]
                                  @conn chat-id)
              attention-ids (dh/q '[:find [?aid ...]
                                    :in $ ?cid
                                    :where
                                    [?c :chat/id ?cid]
                                    [?a :attention/chat ?c]
                                    [?a :attention/id ?aid]]
                                  @conn chat-id)]
          (dh/transact conn (-> (mapv (fn [sid]
                                        [:db/retractEntity [:scorecard/id sid]])
                                      scorecard-ids)
                                (into (map (fn [aid]
                                             [:db/retractEntity [:attempt/id aid]])
                                           attempt-ids))
                                (into (map (fn [mid] [:db/retractEntity [:message/id mid]]) msg-ids))
                                (into (map (fn [rid] [:db/retractEntity [:run/id rid]]) run-ids))
                                (into (map (fn [id] [:db/retractEntity [:acquisition/id id]]) acquisition-ids))
                                (into (map (fn [aid]
                                             [:db/retractEntity [:attention/id aid]])
                                           attention-ids))
                                (into (map (fn [id] [:db/retractEntity [:review/id id]]))
                                      (dh/q '[:find [?id ...] :in $ ?cid
                                              :where [?c :chat/id ?cid] [?r :review/chat ?c] [?r :review/id ?id]]
                                            @conn chat-id))
                                (conj [:db/retractEntity [:chat/id chat-id]])))))))

  (-list-rooms [_]
    (->> (dh/q '[:find [(pull ?e [:chat/id :chat/title :chat/updated-at
                                  :room/slug :room/type :room/parent-id
                                  :room/telegram-chat-id :room/agent-ids]) ...]
                 :where [?e :room/slug _]]
               @conn)
         (mapv (fn [ent] (assoc (room->metadata (assoc ent :conn conn))
                                :conn nil)))
         (sort-by #(- (.getTime (or (:updated-at %) (java.util.Date. 0)))))
         vec))

  (-store-message! [this room-id msg]
    (let [slug (store/room-id->slug room-id)]
      (if-let [ent (room-by-slug conn slug)]
        ;; An exact retry cannot need schema work: its durable entity already
        ;; exists. Decide this first so registry drift cannot turn an otherwise
        ;; idempotent retry into an unrelated schema failure. The transaction
        ;; function below remains the authority for concurrent first writers.
        (if (dh/entity @conn [:message/id (:id msg)])
          :duplicate
          (let [_ (schema/ensure-tool-use-schemas!
                   conn (get-in msg [:metadata :tool-uses]))
                chat-id (:chat/id ent)
                write-id (random-uuid)
                entity  (message->entity chat-id msg write-id)]
          ;; One durability policy (surface + retry-once + dead-letter) instead
          ;; of the old catch-and-silently-drop — a lost message is now visible
          ;; and recoverable, not swallowed at :warn. The transaction function
          ;; makes the idempotence decision inside Datahike's write serialization.
            (let [report
                  (persist/persist-tx-result!
                   conn
                   [[:db.fn/call store-message-if-absent
                     entity
                     {:db/id [:chat/id chat-id]
                      :chat/updated-at (java.util.Date.)}
                     (external-run this entity)]]
                   {:op :store-message :room-id room-id :msg-id (:id msg)})]
              (write-status (or (:db-after report) @conn) write-id (:id msg)))))
        (do
          (log/error :room-store/datahike-missing-room "message for unknown room — not persisted (dropped)" {:room-id room-id :msg-id (:id msg)})
          :failed))))

  (-message-thread-root [_ room-id message-id]
    (let [slug (store/room-id->slug room-id)]
      (when-let [room (room-by-slug conn slug)]
        (let [message (dh/q '[:find (pull ?m [:message/id :message/in-reply-to
                                              :message/thread-root-id]) .
                              :in $ ?cid ?mid
                              :where
                              [?c :chat/id ?cid]
                              [?m :message/chat ?c]
                              [?m :message/id ?mid]]
                            @conn (:chat/id room) message-id)]
          ;; Legacy rows predate the typed root. Immediate parent is the best
          ;; bounded compatibility root; new nested replies always have the
          ;; explicit ancestor root.
          (or (:message/thread-root-id message)
              (:message/in-reply-to message)
              (:message/id message))))))

  (-list-messages [_ room-id {:keys [limit since thread-root-id
                                     run-ids message-ids]}]
    (when (and thread-root-id (or (some? run-ids) (some? message-ids)))
      (throw (ex-info "Thread and execution message filters cannot be combined"
                      {:type :room-store/incompatible-message-filters})))
    (let [slug (store/room-id->slug room-id)]
      (when-let [ent (room-by-slug conn slug)]
        (let [chat-id (:chat/id ent)
              n (or limit 100)
              ;; Resolve matching entity ids in Datalog before pulling message
              ;; bodies. In particular, the indexed thread root now bounds the
              ;; amount of data crossing the store boundary instead of loading
              ;; the whole Room and filtering it in Clojure. The two legacy
              ;; branches retain compatibility only for rows written before the
              ;; typed root existed.
              thread-message-eids
              (cond
                thread-root-id
                (dh/q '[:find [?m ...]
                        :in $ ?cid ?root
                        :where
                        [?c :chat/id ?cid]
                        [?m :message/chat ?c]
                        (or-join [?m ?root]
                                 [?m :message/thread-root-id ?root]
                                 (and [?m :message/id ?root]
                                      (not [?m :message/thread-root-id _]))
                                 (and [?m :message/in-reply-to ?root]
                                      (not [?m :message/thread-root-id _])))]
                      @conn chat-id thread-root-id)

                (or (some? run-ids) (some? message-ids))
                nil

                :else
                (dh/q '[:find [?m ...]
                        :in $ ?cid
                        :where
                        [?c :chat/id ?cid]
                        [?m :message/chat ?c]]
                      @conn chat-id))
              execution-message-eids
              (when (or (some? run-ids) (some? message-ids))
                (let [run-rows
                      (when (seq run-ids)
                        (dh/q
                         {:query
                          '[:find ?m ?created ?id
                            :in $ ?cid [?rid ...]
                            :where
                            [?c :chat/id ?cid]
                            [?m :message/chat ?c]
                            [?m :message/run-id ?rid]
                            [?m :message/created-at ?created]
                            [?m :message/id ?id]]
                          :args [@conn chat-id (vec run-ids)]
                          :order-by '[?created :desc ?id :asc]
                          :limit n}))
                      exact-rows
                      (when (seq message-ids)
                        (dh/q
                         {:query
                          '[:find ?m ?created ?id
                            :in $ ?cid [?id ...]
                            :where
                            [?c :chat/id ?cid]
                            [?m :message/chat ?c]
                            [?m :message/id ?id]
                            [?m :message/created-at ?created]]
                          :args [@conn chat-id (vec message-ids)]
                          :order-by '[?created :desc ?id :asc]
                          :limit n}))]
                  (->> (concat run-rows exact-rows)
                       distinct
                       (sort (fn [[_ left-time left-id]
                                  [_ right-time right-id]]
                               (let [time-order (compare right-time left-time)]
                                 (if (zero? time-order)
                                   (compare (str left-id) (str right-id))
                                   time-order))))
                       (take n)
                       (mapv first))))
              selected-message-eids
              (cond
                (nil? thread-message-eids) execution-message-eids
                (some? execution-message-eids)
                (filterv (set execution-message-eids) thread-message-eids)
                :else thread-message-eids)
              base    (dh/pull-many @conn message-pull-pattern
                                    selected-message-eids)
              ;; The room writer creates entities in append order. Break
              ;; millisecond ties by local entity id, never query iteration
              ;; order. Execution queries already apply their own UUID ties.
              by-time #(some-> ^java.util.Date (:message/created-at %) .getTime)
              sorted (sort-by (if (some? execution-message-eids)
                                by-time
                                (juxt by-time :db/id)) base)
              filtered (if since
                         (filter #(when-let [t (:message/created-at %)]
                                    (> (.getTime ^java.util.Date t)
                                       (.getTime ^java.util.Date since)))
                                 sorted)
                         sorted)]
          ;; Normalize to unified Message shape — consumers (sandbox, ops)
          ;; see {:id :from :to :content :ts :role :metadata} regardless of
          ;; which store backs the room.
          (mapv (fn [m]
                  (let [attachment (cond-> {}
                                     (or (:message/attachment-store-ref m)
                                         (:message/attachment-blob-id m))
                                     (assoc :blob-id
                                            (or (:message/attachment-store-ref m)
                                                (:message/attachment-blob-id m)))
                                     (:message/attachment-node-id m)
                                     (assoc :node-id (:message/attachment-node-id m))
                                     (:message/attachment-mime m)
                                     (assoc :mime (:message/attachment-mime m))
                                     (:message/attachment-name m)
                                     (assoc :name (:message/attachment-name m))
                                     (:message/attachment-size m)
                                     (assoc :size (:message/attachment-size m)))
                        provenance (cond-> {}
                                     (:message/provenance-mode m)
                                     (assoc :mode (:message/provenance-mode m))
                                     (:message/provenance-source m)
                                     (assoc :source (:message/provenance-source m)))
                        object (cond-> {}
                                 (:message/object-kind m)
                                 (assoc :kind (:message/object-kind m))
                                 (:message/object-id m)
                                 (assoc :id (:message/object-id m)))
                        failure (cond-> {}
                                  (:message/failure-kind m)
                                  (assoc :kind (:message/failure-kind m))
                                  (:message/failure-participant m)
                                  (assoc :participant (:message/failure-participant m))
                                  (:message/failure-input m)
                                  (assoc :input (:message/failure-input m))
                                  (:message/failure-message m)
                                  (assoc :message (:message/failure-message m))
                                  (:message/failure-class m)
                                  (assoc :class (:message/failure-class m))
                                  (:message/failure-data m)
                                  (assoc :data (edn/read-string (:message/failure-data m))))
                        metadata (cond-> {:role (:message/role m)}
                                   (:message/source-user m)
                                   (assoc :source-user (:message/source-user m))
                                   (:message/source-username m)
                                   (assoc :source-username (:message/source-username m))
                                   (:message/source-user-id m)
                                   (assoc :source-user-id (:message/source-user-id m))
                                   (seq (:message/audience m))
                                   (assoc :audience (set (:message/audience m)))
                                   (seq (:message/recipients m))
                                   (assoc :dvergr/recipients (set (:message/recipients m)))
                                   (seq (:message/mention-handles m))
                                   (assoc :mentions (set (:message/mention-handles m)))
                                   (seq attachment) (assoc :attachment attachment)
                                   (seq provenance) (assoc :provenance provenance)
                                   (seq object) (assoc :object object)
                                   (seq failure) (assoc :failure failure)
                                   (:message/metadata-kind m)
                                   (assoc :kind (:message/metadata-kind m))
                                   (:message/context-from m)
                                   (assoc :from (:message/context-from m))
                                   (:message/source m)
                                   (assoc :source (:message/source m))
                                   (:message/schedule-id m)
                                   (assoc :schedule-id (:message/schedule-id m))
                                   (:message/plain? m)
                                   (assoc :plain? true)
                                   (:message/notification-type m)
                                   (assoc :notification/type
                                          (:message/notification-type m))
                                   (:message/notification-agent m)
                                   (assoc :notification/agent
                                          (:message/notification-agent m))
                                   (:message/notification-task m)
                                   (assoc :notification/task
                                          (:message/notification-task m))
                                   (:message/notification-elapsed m)
                                   (assoc :notification/elapsed
                                          (:message/notification-elapsed m))
                                   (seq (:message/tool-uses m))
                                   (assoc :tool-uses (:message/tool-uses m))
                                   (seq (:message/activities m))
                                   (assoc :activities (:message/activities m))
                                   (seq (:message/reasoning m))
                                   (assoc :reasoning (:message/reasoning m)))]
                    (store/normalize-message-thread
                     (cond-> {:id        (:message/id m)
                              :from      (or (:message/from m)
                                             (some-> (:message/source-user m) keyword))
                              :to        (:message/to m)
                              :content   (:message/content m)
                              :ts        (some-> (:message/created-at m) .getTime)
                              :role      (:message/role m)
                              :metadata  metadata}
                       (:message/in-reply-to m)
                       (assoc :in-reply-to (:message/in-reply-to m))
                       (:message/thread-root-id m)
                       (assoc :thread-root-id (:message/thread-root-id m))
                    ;; Surface structured tool-uses so rich frontends render an
                    ;; agent's tool activity inline (same as the chat-ctx view).
                       (seq (:message/tool-uses m))
                       (assoc :tool-uses (:message/tool-uses m))
                    ;; Surface the interleaved-thinking trace so seeding can feed
                    ;; it back to reasoning models (MiniMax M2 / Kimi / DeepSeek).
                       (seq (:message/reasoning m))
                       (assoc :reasoning (:message/reasoning m))
                       (:message/run-id m)
                       (assoc-in [:metadata :run-id] (:message/run-id m))))))
                (vec (take-last (or limit 100) filtered)))))))

  (-store-run! [this room-id run]
    (let [slug (store/room-id->slug room-id)]
      (when-let [ent (room-by-slug conn slug)]
        (locking (run-write-lock (:run/id (store/validate-run! run)))
          ;; Preserve synchronous caller validation errors. The transaction
          ;; repeats these checks against its own snapshot, which is the actual
          ;; authority if a lost-ACK or remote writer commits between them.
          (let [existing (store/-load-run this room-id (:run/id run))
                checked (merge (dissoc run :run/checkpoint :run/conversation-ref)
                               (select-keys existing [:run/checkpoint :run/conversation-ref]))
                checked (->> checked (store/validate-run-update! existing)
                             (store/validate-run-causes! existing #(store/-load-run this room-id %)))]
            (when (persist/persist-tx!
                   conn [[:db.fn/call store-run-tx (:chat/id ent) checked (java.util.Date.)]]
                   {:op :store-run :room-id room-id :run-id (:run/id run)})
              (store/-load-run this room-id (:run/id run))))))))

  (-load-run [_ room-id run-id]
    (let [slug (store/room-id->slug room-id)]
      (when-let [ent (room-by-slug conn slug)]
        (some-> (dh/q '[:find (pull ?r pattern) .
                        :in $ ?chat-id ?run-id pattern
                        :where
                        [?c :chat/id ?chat-id]
                        [?r :run/chat ?c]
                        [?r :run/id ?run-id]]
                      @conn (:chat/id ent) run-id run-pull-pattern)
                entity->run))))

  (-list-runs [_ room-id {:keys [limit status actor root-run-id parent-run-id offset] :as opts}]
    (store/validate-run-query! opts)
    (when (and root-run-id (or status actor))
      (throw (ex-info "Structural Run queries do not combine with status/actor"
                      {:type :room-store/incompatible-run-filters
                       :root-run-id root-run-id :status status :actor actor})))
    (let [slug (store/room-id->slug room-id)]
      (if-let [ent (room-by-slug conn slug)]
        (->> (cond
               parent-run-id
               (mapv first
                     (dh/q {:query '[:find (pull ?r pattern) ?started ?id-key
                                     :in $ ?chat-id ?parent pattern
                                     :where [?c :chat/id ?chat-id] [?r :run/chat ?c]
                                     [?r :run/parent ?parent] [?r :run/started-at ?started]
                                     [?r :run/id ?id] [(str ?id) ?id-key]]
                            :args [@conn (:chat/id ent) parent-run-id run-pull-pattern]
                            :order-by '[?started :desc ?id-key :desc]
                            :offset (or offset 0) :limit (or limit 100)}))
               root-run-id
               (let [db @conn
                     chat-id (:chat/id ent)
                     n (or limit 100)
                     root (dh/q '[:find (pull ?r pattern) .
                                  :in $ ?chat-id ?root-id pattern
                                  :where
                                  [?c :chat/id ?chat-id]
                                  [?r :run/chat ?c]
                                  [?r :run/id ?root-id]]
                                db chat-id root-run-id run-pull-pattern)]
                 (if-not root
                   []
                   (loop [selected [root]
                          frontier [root-run-id]]
                     (let [remaining (- n (count selected))]
                       (if (or (zero? remaining) (empty? frontier))
                         selected
                         (let [rows
                               (dh/q
                                {:query
                                 '[:find (pull ?r pattern) ?started ?id
                                   :in $ ?chat-id [?parent-id ...] pattern
                                   :where
                                   [?c :chat/id ?chat-id]
                                   [?r :run/chat ?c]
                                   [?r :run/parent ?parent-id]
                                   [?r :run/started-at ?started]
                                   [?r :run/id ?id]]
                                 :args [db chat-id frontier run-pull-pattern]
                                 :order-by '[?started :desc ?id :asc]
                                 :limit remaining})
                               children (mapv first rows)]
                           (recur (into selected children)
                                  (mapv :run/id children))))))))
               :else
               (dh/q '[:find [(pull ?r pattern) ...]
                       :in $ ?chat-id pattern
                       :where
                       [?c :chat/id ?chat-id]
                       [?r :run/chat ?c]]
                     @conn (:chat/id ent) run-pull-pattern))
             (map entity->run)
             (filter #(if status (= status (:run/status %)) true))
             (filter #(if actor (= actor (:run/actor %)) true))
             (sort-by (juxt #(some-> ^java.util.Date (:run/started-at %) .getTime)
                            #(str (:run/id %)))
                      #(compare %2 %1))
             (take (or limit 100))
             vec)
        [])))

  store/PRunCheckpointStore
  (-record-run-checkpoint! [_ room-id run-id expected-id record prepared]
    (let [validated (conversation/prepare (:messages prepared) (:tool-schemas prepared)
                                          {:cache (:cache prepared)})
          manifest (conversation/manifest validated)
          text-refs (conversation/text-refs validated)
          ent (room-by-slug conn (store/room-id->slug room-id))
          record (try (checkpoint/validate! record)
                      (catch Throwable t (refuse-checkpoint! (ex-message t) run-id)))
          encoded (checkpoint/encode record)]
      (when-not (and ent (= manifest (:checkpoint/conversation record))
                     (= text-refs (conversation/text-refs prepared)))
        (refuse-checkpoint! "The checkpoint's conversation is not the one captured" run-id))
      (locking (run-write-lock run-id)
        (let [publish!
              (fn [skipped]
                ;; The publication's guard is closed by its transaction, not by
                ;; this caller: an interrupted (cancelled) caller stops waiting,
                ;; and the writes stay guarded until the writer has decided.
                (let [close! (artifact/open-guard! artifacts)
                      submitted? (volatile! false)]
                  (try
                    (artifact/publish-prepared!
                     artifacts
                     (into [(select-keys validated [:ref :bytes :size :codec])]
                           (map (fn [{:keys [ref text]}]
                                  (if (contains? skipped ref)
                                    {:ref ref :skip? true}
                                    ;; publish-prepared! verifies the ref against these bytes
                                    {:ref ref :codec :utf8-v1
                                     :bytes (.getBytes ^String text java.nio.charset.StandardCharsets/UTF_8)})))
                           (:texts validated))
                     (fn [_]
                       (let [report (transact-checkpoint!
                                     conn [[:db.fn/call record-run-checkpoint-tx
                                            (:chat/id ent) room-id run-id expected-id encoded (:ref manifest)
                                            text-refs skipped]]
                                     run-id ::checkpoint-unacknowledged
                                     (do (vreset! submitted? true) close!))
                             before (:db-before report)
                             after (:db-after report)
                             prior (when before (checkpoint-entity before (:chat/id ent) run-id))
                             stored (when after (checkpoint-entity after (:chat/id ent) run-id))]
                         ;; Only ORIGINAL immutable report facts acknowledge publication.
                         ;; Missing/lost reports never use @conn to fabricate this ACK.
                         (when-not (and before after prior stored
                                        (= expected-id (:checkpoint/id (held-record prior)))
                                        (= :running (:run/status prior))
                                        (= encoded (:run/checkpoint stored))
                                        (= (:ref manifest) (:run/conversation-ref stored))
                                        (= text-refs (text-refs-of after (:db/id stored))))
                           (throw (ex-info "Run checkpoint publication was not acknowledged"
                                           {:type ::checkpoint-unacknowledged :run/id run-id})))
                         (select-keys stored [:run/checkpoint :run/conversation-ref]))))
                    (finally (when-not @submitted? (close!))))))
              ;; Texts the row roots now need no rewrite, but this lookup is
              ;; only a guess: the transaction refuses a skip of a text the row
              ;; does not root then, and the write is published again in full.
              skipped (into #{} (filter text-refs) (text-refs-of @conn [:run/id run-id]))]
          (try (publish! skipped)
               (catch clojure.lang.ExceptionInfo e
                 (if (and (seq skipped) (= :skip-not-held (:reason (ex-data e))))
                   (publish! #{})
                   (throw e))))))))

  (-load-run-checkpoint [_ room-id run-id]
    (let [db @conn
          chat-id (dh/q '[:find ?id . :in $ ?slug
                          :where [?c :room/slug ?slug] [?c :chat/id ?id]]
                        db (store/room-id->slug room-id))
          stored (when chat-id (checkpoint-entity db chat-id run-id))]
      (when (:run/checkpoint stored)
        (let [invalid! #(throw (ex-info % {:type :dvergr.agent.checkpoint/invalid-checkpoint :run/id run-id}))
              record (try (checkpoint/validate! (checkpoint/decode (:run/checkpoint stored)))
                          (catch Throwable _ (invalid! "The held checkpoint is invalid")))
              manifest (:checkpoint/conversation record)
              producer (:checkpoint/run record)]
          (when-not (and (= (:run/room stored) (:checkpoint/control-room record))
                         (= (:run/conversation-ref stored) (:ref manifest)))
            (invalid! "The held checkpoint is not this Room's or not its conversation's"))
          ;; producer versus holder: the holder produced it, or a resume claim
          ;; moved it here along :run/resumes, in this one db value
          (when-not (or (= run-id producer) (run-chain-reaches? db chat-id stored producer))
            (invalid! "The held checkpoint's producer is not the holder or its resume ancestor"))
          {:record record
           :messages (conversation/restore artifacts manifest
                                           {:text-refs (text-refs-of db (:db/id stored))})}))))

  (-admit-resumed-run! [_ room-id run predecessor-id checkpoint-id]
    (let [ent (room-by-slug conn (store/room-id->slug room-id))
          run (store/validate-run! run)
          run-id (:run/id run)]
      (when-not ent
        (refuse-checkpoint! "The Room has no durable conversation" run-id))
      (let [report (transact-checkpoint!
                    conn [[:db.fn/call admit-resumed-run-tx (:chat/id ent) run predecessor-id checkpoint-id
                           (java.util.Date.)]]
                    run-id ::claim-unacknowledged)
            before (:db-before report)
            after (:db-after report)
            stored (when after (checkpoint-entity after (:chat/id ent) run-id))
            pred (when after (checkpoint-entity after (:chat/id ent) predecessor-id))]
        (when-not (and before stored pred
                       (= checkpoint-id (:checkpoint/id (held-record stored)))
                       (= run-id (:run/resumed-by pred))
                       (nil? (:run/checkpoint pred))
                       (= (text-refs-of before (:db/id pred)) (text-refs-of after (:db/id stored)))
                       (empty? (text-refs-of after (:db/id pred))))
          (throw (ex-info "A resume claim was not acknowledged"
                          {:type ::claim-unacknowledged :run/id run-id})))
        (-> stored (dissoc :db/id) entity->run))))

  (-checkpoint-inventory [_ room-id]
    (let [db @conn
          chat-id (dh/q '[:find ?id . :in $ ?slug
                          :where [?c :room/slug ?slug] [?c :chat/id ?id]]
                        db (store/room-id->slug room-id))]
      {:basis-t (:max-tx db)
       :held (into {}
                   (map (fn [[r run-id encoded status]]
                          (let [ended-at (:run/ended-at (dh/entity db r))]
                            [(:checkpoint/id (checkpoint/decode encoded))
                             (cond-> {:run run-id :status status}
                               ended-at (assoc :ended-at ended-at))])))
                   (when chat-id
                     (dh/q '[:find ?r ?id ?cp ?status
                             :in $ ?chat
                             :where [?c :chat/id ?chat] [?r :run/chat ?c] [?r :run/id ?id]
                             [?r :run/checkpoint ?cp] [?r :run/status ?status]]
                           db chat-id)))}))

  (-release-run-checkpoint! [_ room-id run-id checkpoint-id]
    (let [ent (room-by-slug conn (store/room-id->slug room-id))]
      (when-not ent
        (refuse-checkpoint! "The Room has no durable conversation" run-id))
      (let [report (transact-checkpoint!
                    conn [[:db.fn/call release-run-checkpoint-tx (:chat/id ent) run-id checkpoint-id
                           (java.util.Date.)]]
                    run-id ::release-unacknowledged)
            before (:db-before report)
            after (:db-after report)
            prior (when before (checkpoint-entity before (:chat/id ent) run-id))
            stored (when after (checkpoint-entity after (:chat/id ent) run-id))]
        (when-not (and prior stored
                       (= checkpoint-id (:checkpoint/id (held-record prior)))
                       (nil? (:run/checkpoint stored))
                       (empty? (text-refs-of after (:db/id stored))))
          (throw (ex-info "A checkpoint release was not acknowledged"
                          {:type ::release-unacknowledged :run/id run-id})))
        true)))

  store/PMessageBatchStore
  (-store-messages! [this room-id msgs]
    (let [slug (store/room-id->slug room-id)]
      (if-let [ent (room-by-slug conn slug)]
        ;; As -store-message!, for several messages in ONE transaction: each
        ;; first-write-wins in the writer, in order. Concurrent posts to a Room
        ;; share a commit instead of queueing one commit apiece.
        (let [db @conn
              chat-id (:chat/id ent)
              ;; a repeated id in one batch is written once (its first)
              fresh (->> msgs (remove #(dh/entity db [:message/id (:id %)]))
                         (reduce (fn [[seen out] m] (if (seen (:id m)) [seen out] [(conj seen (:id m)) (conj out m)]))
                                 [#{} []])
                         second)]
          (if (empty? fresh)
            (mapv (constantly :duplicate) msgs)
            (do
              (doseq [m fresh]
                (schema/ensure-tool-use-schemas! conn (get-in m [:metadata :tool-uses])))
              (let [touch {:db/id [:chat/id chat-id] :chat/updated-at (java.util.Date.)}
                    write-id (random-uuid)
                    report (persist/persist-tx-result!
                            conn
                            (vec (for [m fresh]
                                   (let [entity (message->entity chat-id m write-id)]
                                     [:db.fn/call store-message-if-absent entity touch (external-run this entity)])))
                            {:op :store-messages :room-id room-id :msg-id (mapv :id fresh)})]
                (let [after (or (:db-after report) @conn)
                      statuses (into {} (map (fn [{:keys [id]}]
                                               [id (write-status after write-id id)])) fresh)]
                  ;; A repeated ID claims its insert at its first position.
                  (first (reduce (fn [[out remaining] {:keys [id]}]
                                   (let [s (get remaining id :duplicate)]
                                     [(conj out s) (if (= :inserted s) (dissoc remaining id) remaining)]))
                                 [[] statuses] msgs)))))))
        (do
          (log/error :room-store/datahike-missing-room "messages for unknown room — not persisted (dropped)" {:room-id room-id :msg-ids (mapv :id msgs)})
          (mapv (constantly :failed) msgs)))))

  store/PAttemptStore

  (-store-attempt! [this room-id value]
    (store/-store-attempt! this room-id value []))

  (-store-attempt! [this room-id value named]
    (let [value (attempt/validate-attempt value)
          slug (store/room-id->slug room-id)]
      (when-let [ent (room-by-slug conn slug)]
        ;; Publication holds the Datahike write guard across bytes and commit,
        ;; for the payload and the artifacts it names alike. A failed
        ;; publication leaves collectable orphans, never a live root.
        (artifact/publish-values!
         artifacts (cons value (map :value named))
         (fn [[payload-ref & named-refs]]
           (when-not (= (mapv :ref named) (vec named-refs))
             (throw (ex-info "An Attempt artifact's content address differs from its prepared one"
                             {:type :room-store/attempt-artifact-mismatch
                              :attempt/id (:attempt/id value)})))
           (let [entity (cond-> (attempt->entity (:chat/id ent) value payload-ref)
                          (seq named-refs) (assoc :attempt/artifact-refs (vec named-refs)))]
             ;; the identity check is per Attempt: different Attempts commit together
             (locking (run-write-lock (:attempt/id value))
               (if-let [existing (store/-load-attempt this room-id
                                                      (:attempt/id value))]
                 (if (= existing value)
                   existing
                   (throw (ex-info "Attempt identity is immutable"
                                   {:type :room-store/attempt-identity-collision
                                    :existing existing :attempt value})))
                 (let [report
                       (attempt-governance/with-authorized-write
                         conn (:attempt/id value)
                         (fn [tx-meta]
                           (persist/persist-tx-result!
                            conn
                            [[:db.fn/call store-attempt-if-absent entity]]
                            {:op :store-attempt :room-id room-id
                             :attempt-id (:attempt/id value)
                             :tx-meta tx-meta})))]
                   (when report
                  ;; A concurrent identical writer may have won. Always compare
                  ;; the exact payload after the serialized first-write decision.
                     (let [stored (store/-load-attempt this room-id
                                                       (:attempt/id value))]
                       (when-not (= stored value)
                         (throw (ex-info "Concurrent Attempt identity collision"
                                         {:type :room-store/attempt-identity-collision
                                          :stored stored :attempt value})))
                       stored)))))))))))

  (-load-attempt [_ room-id attempt-id]
    (let [slug (store/room-id->slug room-id)]
      (when-let [ent (room-by-slug conn slug)]
        (some-> (dh/q '[:find (pull ?a pattern) .
                        :in $ ?chat-id ?attempt-id pattern
                        :where
                        [?c :chat/id ?chat-id]
                        [?a :attempt/chat ?c]
                        [?a :attempt/id ?attempt-id]]
                      @conn (:chat/id ent) attempt-id attempt-pull-pattern)
                (entity->attempt artifacts)))))

  (-list-attempts [_ room-id {:keys [limit environment-id
                                     environment-content-id provider model
                                     status]}]
    (let [slug (store/room-id->slug room-id)]
      (if-let [ent (room-by-slug conn slug)]
        (let [where (cond-> '[[?c :chat/id ?chat-id]
                              [?a :attempt/chat ?c]]
                      environment-id
                      (conj '[?a :attempt/environment-id ?environment-id])
                      environment-content-id
                      (conj '[?a :attempt/environment-content-id
                              ?environment-content-id])
                      provider (conj '[?a :attempt/provider ?provider])
                      model (conj '[?a :attempt/model ?model])
                      status (conj '[?a :attempt/status ?status]))
              inputs (cond-> '[$ ?chat-id pattern]
                       environment-id (conj '?environment-id)
                       environment-content-id (conj '?environment-content-id)
                       provider (conj '?provider)
                       model (conj '?model)
                       status (conj '?status))
              args (cond-> [@conn (:chat/id ent) attempt-pull-pattern]
                     environment-id (conj environment-id)
                     environment-content-id (conj environment-content-id)
                     provider (conj provider)
                     model (conj model)
                     status (conj status))
              query {:find '[(pull ?a pattern)]
                     :in inputs
                     :where where}]
          (->> (apply dh/q query args)
               (map first)
               (sort-by (juxt #(some-> ^java.util.Date
                                (:attempt/certified-at %) .getTime)
                              #(str (:attempt/id %)))
                        #(compare %2 %1))
               (take (or limit 100))
               (mapv #(entity->attempt % artifacts))))
        [])))

  store/PBoundedAttemptStore

  (-load-attempt-bounded [_ room-id attempt-id limits]
    (load-bounded-attempt conn artifacts room-id attempt-id limits))

  store/PScorecardStore

  (-store-scorecard! [this room-id value]
    (let [value (validate-scorecard value)
          scorecard-id (:scorecard/content-id value)
          slug (store/room-id->slug room-id)]
      (when-let [ent (room-by-slug conn slug)]
        (artifact/publish-value!
         artifacts value
         (fn [payload-ref]
           (let [entity (scorecard->entity (:chat/id ent) value payload-ref
                                           (java.util.Date.))]
             (locking conn
               (if-let [existing (store/-load-scorecard this room-id scorecard-id)]
                 (if (= existing value)
                   existing
                   (throw (ex-info "Scorecard identity is immutable"
                                   {:type :room-store/scorecard-identity-collision
                                    :existing existing :scorecard value})))
                 (let [existing-chat-id
                       (dh/q '[:find ?chat-id .
                               :in $ ?scorecard-id
                               :where
                               [?s :scorecard/id ?scorecard-id]
                               [?s :scorecard/chat ?c]
                               [?c :chat/id ?chat-id]]
                             @conn scorecard-id)
                       _ (when (and existing-chat-id
                                    (not= existing-chat-id (:chat/id ent)))
                           (throw
                            (ex-info "Scorecard identity belongs to another Room"
                                     {:type :room-store/scorecard-room-mismatch
                                      :scorecard/id scorecard-id})))
                       _ (validate-scorecard-attempts
                          value
                          (into {}
                                (keep
                                 (fn [entry]
                                   (when-let [stored
                                              (store/-load-attempt
                                               this room-id (:attempt/id entry))]
                                     [(:attempt/id entry) stored])))
                                (:scorecard/entries value)))
                       report
                       (attempt-governance/with-authorized-scorecard-write
                         conn scorecard-id
                         (fn [tx-meta]
                           (persist/persist-tx-result!
                            conn
                            [[:db.fn/call store-scorecard-if-absent entity]]
                            {:op :store-scorecard :room-id room-id
                             :scorecard-id scorecard-id :tx-meta tx-meta})))]
                   (when report
                     (let [stored (store/-load-scorecard this room-id scorecard-id)]
                       (when-not (= stored value)
                         (throw
                          (ex-info "Concurrent Scorecard identity collision"
                                   {:type :room-store/scorecard-identity-collision
                                    :stored stored :scorecard value})))
                       stored)))))))))))

  (-load-scorecard [_ room-id scorecard-id]
    (let [slug (store/room-id->slug room-id)]
      (when-let [ent (room-by-slug conn slug)]
        (some-> (dh/q '[:find (pull ?s pattern) .
                        :in $ ?chat-id ?scorecard-id pattern
                        :where
                        [?c :chat/id ?chat-id]
                        [?s :scorecard/chat ?c]
                        [?s :scorecard/id ?scorecard-id]]
                      @conn (:chat/id ent) scorecard-id
                      scorecard-pull-pattern)
                (entity->scorecard artifacts)))))

  (-list-scorecards [_ room-id {:keys [limit experiment-id
                                       experiment-content-id dataset-id
                                       dataset-content-id candidate-id
                                       candidate-content-id]}]
    (let [slug (store/room-id->slug room-id)]
      (if-let [ent (room-by-slug conn slug)]
        (let [where
              (cond-> '[[?c :chat/id ?chat-id]
                        [?s :scorecard/chat ?c]]
                experiment-id
                (conj '[?s :scorecard/experiment-id ?experiment-id])
                experiment-content-id
                (conj '[?s :scorecard/experiment-content-id
                        ?experiment-content-id])
                dataset-id (conj '[?s :scorecard/dataset-id ?dataset-id])
                dataset-content-id
                (conj '[?s :scorecard/dataset-content-id ?dataset-content-id])
                candidate-id
                (into '[[?s :scorecard/summaries ?summary]
                        [?summary :scorecard.summary/candidate-id ?candidate-id]])
                candidate-content-id
                (into '[[?s :scorecard/summaries ?summary]
                        [?summary :scorecard.summary/candidate-content-id
                         ?candidate-content-id]]))
              inputs (cond-> '[$ ?chat-id pattern]
                       experiment-id (conj '?experiment-id)
                       experiment-content-id (conj '?experiment-content-id)
                       dataset-id (conj '?dataset-id)
                       dataset-content-id (conj '?dataset-content-id)
                       candidate-id (conj '?candidate-id)
                       candidate-content-id (conj '?candidate-content-id))
              args (cond-> [@conn (:chat/id ent) scorecard-pull-pattern]
                     experiment-id (conj experiment-id)
                     experiment-content-id (conj experiment-content-id)
                     dataset-id (conj dataset-id)
                     dataset-content-id (conj dataset-content-id)
                     candidate-id (conj candidate-id)
                     candidate-content-id (conj candidate-content-id))
              query {:find '[(pull ?s pattern)] :in inputs :where where}]
          (->> (apply dh/q query args)
               (map first)
               distinct
               (sort-by (juxt #(some-> ^java.util.Date
                                (:scorecard/stored-at %) .getTime)
                              #(str (:scorecard/id %)))
                        #(compare %2 %1))
               (take (or limit 100))
               (mapv #(entity->scorecard % artifacts))))
        [])))

  store/PBoundedScorecardStore

  (-load-scorecard-bounded [_ room-id scorecard-id limits]
    (load-bounded-scorecard conn artifacts room-id scorecard-id limits))

  store/PAttentionStore

  (-store-attention! [_ room-id fact]
    (let [slug (store/room-id->slug room-id)
          fact (store/validate-attention! fact)]
      (if-let [ent (room-by-slug conn slug)]
        (let [_ (when (= :applied (:attention/status fact))
                  (let [decision
                        (some-> (dh/q '[:find (pull ?a pattern) .
                                        :in $ ?id pattern
                                        :where [?a :attention/id ?id]]
                                      @conn (:attention/decision-id fact)
                                      attention-pull-pattern)
                                entity->attention)
                        decision-chat-id
                        (dh/q '[:find ?chat-id .
                                :in $ ?id
                                :where
                                [?a :attention/id ?id]
                                [?a :attention/chat ?c]
                                [?c :chat/id ?chat-id]]
                              @conn (:attention/decision-id fact))
                        result-run
                        (when-let [result-run-id (:attention/result-run-id fact)]
                          (dh/q '[:find (pull ?r pattern) .
                                  :in $ ?chat-id ?run-id pattern
                                  :where
                                  [?c :chat/id ?chat-id]
                                  [?r :run/chat ?c]
                                  [?r :run/id ?run-id]]
                                @conn (:chat/id ent) result-run-id
                                run-pull-pattern))]
                    (when (and decision (not= (:chat/id ent) decision-chat-id))
                      (throw (ex-info "Attention disposition crosses Room stores"
                                      {:type :room-store/attention-room-mismatch
                                       :decision decision :fact fact})))
                    (-> (store/validate-attention-disposition! decision fact)
                        (store/validate-attention-result-run! result-run))))
              report (persist/persist-tx-result!
                      conn
                      [[:db.fn/call store-attention-if-absent
                        (attention->entity (:chat/id ent) fact)]]
                      {:op :store-attention
                       :room-id room-id
                       :attention-id (:attention/id fact)})]
          (when (false? report)
            (throw (ex-info "Attention persistence failed"
                            {:type :room-store/attention-persistence-failed
                             :room-id room-id :fact fact})))
          (let [stored (some-> (dh/q '[:find (pull ?a pattern) .
                                       :in $ ?id pattern
                                       :where [?a :attention/id ?id]]
                                     @conn (:attention/id fact) attention-pull-pattern)
                               entity->attention)
                stored-chat-id
                (dh/q '[:find ?chat-id .
                        :in $ ?id
                        :where
                        [?a :attention/id ?id]
                        [?a :attention/chat ?c]
                        [?c :chat/id ?chat-id]]
                      @conn (:attention/id fact))]
            (when-not (and (= (:chat/id ent) stored-chat-id)
                           (= fact stored))
              (throw (ex-info "Attention identity is immutable"
                              {:type :room-store/attention-identity-collision
                               :existing stored :existing-chat-id stored-chat-id
                               :room-chat-id (:chat/id ent) :fact fact})))
            fact))
        (throw (ex-info "Cannot persist attention for unknown room"
                        {:type :room-store/missing-room :room-id room-id})))))

  (-list-attention [_ room-id {:keys [id participant limit]}]
    (let [slug (store/room-id->slug room-id)]
      (if-let [ent (room-by-slug conn slug)]
        (if id
          (some-> (dh/q '[:find (pull ?a pattern) .
                          :in $ ?chat-id ?id pattern
                          :where
                          [?c :chat/id ?chat-id]
                          [?a :attention/chat ?c]
                          [?a :attention/id ?id]]
                        @conn (:chat/id ent) id attention-pull-pattern)
                  entity->attention
                  vector)
          (->> (dh/q '[:find [(pull ?a pattern) ...]
                       :in $ ?chat-id pattern
                       :where
                       [?c :chat/id ?chat-id]
                       [?a :attention/chat ?c]]
                     @conn (:chat/id ent) attention-pull-pattern)
               (map entity->attention)
               (filter #(if participant
                          (= participant (:attention/participant %))
                          true))
               (sort-by (juxt #(some-> ^java.util.Date (:attention/created-at %) .getTime)
                              #(str (:attention/id %))))
               (take-last (or limit 1000))
               vec))
        [])))

  store/PResourceStore

  (-open-resource-wallet! [_ spec]
    (resource-ledger/open-account! conn spec))

  (-install-resource-unit! [_ spec]
    (resource/install-unit! conn spec))

  (-allocate-resource-wallet! [_ wallet-spec transfer-spec]
    (if-let [existing (resource/receipt conn (:id transfer-spec))]
      ;; Let Kontor compare the complete semantic command so an id collision is
      ;; never mistaken for a successful replay.
      (do (resource-ledger/assert-wallet! conn wallet-spec)
          (resource/transfer! conn transfer-spec))
      (try
        (let [guard [[:db.fn/call assert-run-allocation-live
                      wallet-spec transfer-spec]]
              tx-data (into guard
                            (concat
                             (resource-ledger/account-tx-data wallet-spec)
                             (resource/transfer-tx-data transfer-spec)))]
          (kontor-gate/transact-with-validation conn tx-data))
        (assoc (resource/receipt conn (:id transfer-spec)) :status :committed)
        (catch Throwable error
          ;; Resolve the only benign race: another identical allocator may
          ;; have committed between the optimistic receipt read and this write.
          (if (resource/receipt conn (:id transfer-spec))
            (do (resource-ledger/assert-wallet! conn wallet-spec)
                (resource/transfer! conn transfer-spec))
            (throw error))))))

  (-resource-balance [_ account]
    (resource/balance conn account))

  (-transfer-resources! [_ spec]
    (resource/transfer! conn spec))

  (-mark! [_ id]
    (resource-ledger/mark! conn id))

  (-marked? [_ id]
    (resource-ledger/marked? @conn id))

  (-resource-receipt [_ transfer-id]
    (resource/receipt conn transfer-id)))

(extend-type DatahikeStore
  store/PResourceReadView
  (-resource-read-view [{:keys [conn]}] (resource-ledger/read-view conn))

  store/PDispatchNotes
  (-note-dispatch! [{:keys [conn]} note] (resource-ledger/note-dispatch! conn note))
  (-dispatch-notes [{:keys [conn]} payer] (resource-ledger/dispatch-notes @conn payer))

  store/PTopUps
  (-top-up! [{:keys [conn]} spec] (resource-ledger/top-up! conn spec))
  (-top-ups [{:keys [conn]}] (resource-ledger/top-ups @conn))

  store/PFundingChain
  (-draw-resources! [{:keys [conn]} spec] (resource-ledger/draw! conn spec))
  (-funding-chain [{:keys [conn]} wallet] (resource-ledger/funding-chain @conn wallet))

  store/PWalletSeal
  (-seal-wallet! [{:keys [conn]} spec] (wallet-seal/seal! conn spec))
  (-wallet-seal [{:keys [conn]} wallet] (wallet-seal/wallet-seal @conn wallet))
  (-ledger-id [{:keys [conn]}] (get-in @conn [:config :store :id]))
  (-recover-ledger! [{:keys [conn]} opts] (wallet-seal/recover! conn opts)))

(extend-type DatahikeStore
  store/POperationStore
  (-operation-scope [{:keys [conn]}] conn)
  (-admit-operation! [{:keys [conn]} room-id record]
    (operations/admit! conn (assoc record :operation/room room-id)))
  (-load-operation [{:keys [conn]} room-id op-id] (operations/load-record @conn room-id op-id))
  (-settle-operation! [{:keys [conn]} room-id op-id outcome] (operations/settle! conn room-id op-id outcome)))

(extend-protocol store/PFactFeed
  DatahikeStore
  (-listen! [this key f]
    (dh/listen (:conn this) key (fn [_tx-report] (f)))
    nil)
  (-unlisten! [this key]
    (dh/unlisten (:conn this) key)
    nil))

(defn- entity->review [entity]
  (some-> (:review/payload-edn entity) edn/read-string))

(extend-type DatahikeStore
  store/PReviewStore

  (-store-review! [{:keys [conn]} room-id review]
    (let [review (store/validate-review! review)
          id (:review/id review)
          payload (pr-str review)
          ent (room-by-slug conn (store/room-id->slug room-id))
          _ (when-not ent
              (throw (ex-info "No room to store a Review in" {:type :room-store/unknown-room :room-id room-id})))
          existing (fn [db] (dh/q '[:find [?cid ?p] :in $ ?id
                                    :where [?r :review/id ?id] [?r :review/payload-edn ?p]
                                    [?r :review/chat ?c] [?c :chat/id ?cid]]
                                  db id))
          same? (fn [[cid p]] (and (= cid (:chat/id ent)) (= p payload)))
          collision #(ex-info "A Review is immutable" {:type :room-store/review-identity-collision :review/id id})
          entity (cond-> {:review/id id
                          :review/chat [:chat/id (:chat/id ent)]
                          :review/world (:review/world review)
                          :review/decision (:review/decision review)
                          :review/reviewed-at (:review/reviewed-at review)
                          :review/payload-edn payload}
                   (:review/run-id review) (assoc :review/run-id (:review/run-id review)))]
      (if-let [e (existing @conn)]
        (if (same? e) review (throw (collision)))
        ;; decided inside the transaction (the writer runs it against the
        ;; current db): absent → insert; this room's identical record → nothing;
        ;; anything else → refused before any datom is written. An identity
        ;; would otherwise upsert over another writer's Review, or move it to
        ;; another room.
        (do (dh/transact conn [[:db.fn/call
                                (fn [db]
                                  (if-let [e (existing db)]
                                    (if (same? e) [] (throw (collision)))
                                    [entity]))]])
            review))))

  (-load-review [{:keys [conn]} room-id review-id]
    (when-let [ent (room-by-slug conn (store/room-id->slug room-id))]
      (some-> (dh/q '[:find ?p . :in $ ?cid ?id
                      :where [?c :chat/id ?cid] [?r :review/chat ?c] [?r :review/id ?id] [?r :review/payload-edn ?p]]
                    @conn (:chat/id ent) review-id)
              edn/read-string)))

  (-list-reviews [{:keys [conn]} room-id {:keys [decision run-id limit]}]
    (if-let [ent (room-by-slug conn (store/room-id->slug room-id))]
      (->> (dh/q '[:find [(pull ?r [:review/payload-edn]) ...] :in $ ?cid
                   :where [?c :chat/id ?cid] [?r :review/chat ?c]]
                 @conn (:chat/id ent))
           (map entity->review)
           (filter #(or (nil? decision) (= decision (:review/decision %))))
           (filter #(or (nil? run-id) (= run-id (:review/run-id %))))
           (sort-by (juxt #(- (.getTime ^java.util.Date (:review/reviewed-at %))) #(str (:review/id %))))
           (take (or limit 100))
           vec)
      [])))

(defn make
  "Create a DatahikeStore over an existing Datahike connection. An optional
   artifact store can be injected for tests; by default payloads live in this
   database's Konserve store and participate in its store-ref GC lifecycle.

   The dvergr chat schema is ensured here (once per connection per process):
   a room created by an older dvergr lacks attributes added since, and a pull
   naming one (e.g. :attempt/notional-microdollars) fails on it."
  ([conn]
   (make conn (artifact/datahike-store conn)))
  ([conn artifacts]
   (schema/ensure-full-schema! conn)
   (resource-ledger/ensure-schema! conn)
   (operations/ensure-schema! conn)
   (attempt-governance/govern! conn)
   (resource-ledger/govern! conn)
   (->DatahikeStore conn artifacts)))

(def ^:private store-protocols
  "Every protocol a DatahikeStore implements, so a `lazy` store satisfies the
   same ones."
  '[store/PMessageSnapshot store/PRoomStore store/PRunCheckpointStore store/PMessageBatchStore
    store/PAttemptStore store/PBoundedAttemptStore store/PScorecardStore store/PBoundedScorecardStore
    store/PAttentionStore store/PResourceStore store/PResourceReadView store/PFundingChain
    store/PWalletSeal store/PReviewStore store/POperationStore])

(defmacro ^:private deflazy-store [type-name]
  `(deftype ~type-name [~'resolved ~'run-store ~'listeners]
     store/PFactFeed
     ;; an unresolved store records no changes: its listeners attach when it
     ;; resolves (`lazy`)
     (~'-listen! [_# k# f#]
       (when-not (locking ~'listeners
                   (when (map? @~'listeners) (swap! ~'listeners assoc k# f#) true))
         (store/-listen! (force ~'resolved) k# f#))
       nil)
     (~'-unlisten! [_# k#]
       (when-not (locking ~'listeners
                   (when (map? @~'listeners) (swap! ~'listeners dissoc k#) true))
         (store/-unlisten! (force ~'resolved) k#))
       nil)
     clojure.lang.ILookup
     (valAt [this# k#] (.valAt this# k# nil))
     (valAt [_# k# not-found#]
       (if (= k# ::run-store)
         (or ~'run-store not-found#)
         (get (force ~'resolved) k# not-found#)))
     ~@(mapcat
        (fn [p]
          (let [proto @(resolve p)]
            (cons p
                  (for [[_ {:keys [name arglists]}] (:sigs proto)
                        arglist arglists
                        :let [args (vec (repeatedly (dec (count arglist)) gensym))]]
                    `(~name [_# ~@args]
                            (~(symbol (namespace p) (str name)) (force ~'resolved) ~@args))))))
        store-protocols)))

(deflazy-store LazyDatahikeStore)

(defn lazy
  "A store that behaves as `(make-store)` and calls it on its first use: a
   fork's own store whose connection branches the parent's database only when
   the fork first reads or writes it. `run-store` as `with-run-store`; it is
   read without resolving the store."
  [make-store run-store]
  (let [listeners (atom {})]
    (->LazyDatahikeStore (delay (let [st (cond-> (make-store) run-store (with-run-store run-store))]
                                  (locking listeners
                                    (doseq [[k f] @listeners] (store/-listen! st k f))
                                    (reset! listeners ::attached))
                                  st))
                         run-store
                         listeners)))

(defn resolved?
  "Whether `store`'s connection exists: always for a DatahikeStore, for a
   `lazy` store once something used it."
  [store]
  (if (instance? LazyDatahikeStore store)
    (realized? (.-resolved ^LazyDatahikeStore store))
    (some? store)))

(defn datahike-store?
  "Whether `store` is a Datahike room store (`make` or `lazy`)."
  [store]
  (or (instance? DatahikeStore store) (instance? LazyDatahikeStore store)))
