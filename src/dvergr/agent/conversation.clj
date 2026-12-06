(ns dvergr.agent.conversation
  "Certified conversational episodes: multi-turn environments with a simulated
   counterpart, run inside Rooms and certified as Attempts.

   An episode is an explicit `:episode` Run in an experiment Room. Its dialogue
   happens in a child episode Room of the same durable store: the candidate
   and the environment's counterpart are ordinary Participants, so every
   message, candidate `:agent-turn` Run and tool activity is recorded by the
   Room itself. The environment additionally posts one non-triggering effect
   row per tool effect (the exact result, which `:_activity` rows deliberately
   omit). Certification reuses the trusted evaluation types unchanged:
   `environment/certify-receipt` (the certification boundary, with no
   public metric measured: `certify!`) -> `attempt/make-attempt` ->
   `attempt/persist!`, and Scorecards via `experiment/make-scorecard`.

   Evidence names only rows of the experiment Room (the store requires
   evidence Runs/messages to share the Attempt's Room); the episode Room is
   referenced as plain data and re-verified by inspection. Blocking work
   (model calls, grading, certification, Room teardown) belongs on host
   threads, never on the Spindel drain. See doc/design/conversation-evaluation.md."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [datahike.api :as dh]
            [dvergr.agent.attempt :as attempt]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.run :as run]
            [dvergr.agent.turn :as turn]
            [dvergr.chat.schema :as schema]
            [dvergr.discourse :as d]
            [dvergr.room.store :as store]
            [dvergr.room.store.datahike :as dhs]
            [dvergr.substrate.datahike :as sdh]
            [dvergr.substrate.store-ids :as store-ids]
            [hasch.core :as hasch]))

(def interpreter-version
  "Version of the conversational episode interpreter recorded on episode Runs
   and Attempt receipts."
  1)

;; ---------------------------------------------------------------------------
;; Experiment-local storage

(defn- store-config [dir]
  (let [path (.getAbsolutePath (io/file dir "store"))]
    {:store {:backend :file :path path
             ;; the id the store was created with: an experiment directory can move
             :id (store-ids/store-id path (partial store-ids/path-derived "dvergr-experiment:"))}
     :keep-history? true
     :schema-flexibility :write}))

(defn open-store!
  "Open (creating on first use) a standalone durable episode store under
   `dir` (`store/`): a file-backed Datahike database with the chat schema,
   whose exact payloads are blobs in that database's own store, as in a
   daemon room's. For tests and labs; `dvergr.agent.experiment.runner/run!`
   keeps an experiment in a room of its home instead. Returns `{:dir :cfg
   :conn :store}`."
  [dir]
  (let [base (store-config dir)
        fresh? (not (dh/database-exists? base))
        ;; Every Attempt is its own small commit, so an experiment store is the
        ;; write pattern diff buffering is for (`substrate.datahike/
        ;; diff-buf-size`; without it a 2000-commit store is several hundred MB).
        ;; Create-time-fixed: an existing store keeps what it was created with,
        ;; and datahike raises on a conflicting value at connect.
        cfg (cond-> base
              fresh? (assoc :index-config {:diff-buf-size sdh/diff-buf-size}))]
    ;; Datahike creates the directory itself; it must not pre-exist.
    (when fresh?
      (dh/create-database cfg))
    (let [conn (sdh/connect cfg)]
      (schema/ensure-full-schema! conn)
      {:dir (str dir) :cfg cfg :conn conn
       :store (dhs/make conn)})))

(defn close-store! [{:keys [conn]}]
  (when conn (dh/release conn)))

;; ---------------------------------------------------------------------------
;; Episode Runs

(defn agent-provenance
  "Run provenance and receipt metrics identifying the candidate AgentDef."
  [agent]
  {:agent-def-hash (hasch/uuid agent)
   :program-kind (get-in agent [:agent/program :kind])
   :agent-version (:agent/version agent)
   :interpreter-version interpreter-version})

(defn open-episode!
  "Durably admit an `:episode` Run in `experiment-room`, triggered by a
   non-triggering \"episode opened\" row. Returns `{:run :opened}`."
  [experiment-room agent environment-ref episode-room-id]
  (let [opened (d/post! experiment-room
                        (d/message :environment turn/activity-id
                                   (pr-str {:episode/opened episode-room-id
                                            :environment environment-ref
                                            :agent-def-hash (hasch/uuid agent)})
                                   nil {:kind :environment/episode :role :tool}))
        {:keys [agent-def-hash program-kind agent-version]} (agent-provenance agent)
        run (run/start! experiment-room :environment opened nil
                        {:kind :episode
                         :provenance (cond-> {:run/agent-def-hash agent-def-hash
                                              :run/program-kind program-kind
                                              :run/interpreter-version interpreter-version}
                                       agent-version (assoc :run/agent-version agent-version))})]
    {:run run :opened opened}))

(defn finish-episode!
  "Finish the episode Run: :completed when graded, :failed for an
   infrastructure fault (`reason` records it)."
  [run-id status reason]
  (run/finish-durably! run-id status (cond-> {} reason (assoc :reason reason))))

;; ---------------------------------------------------------------------------
;; Effect rows

(defn post-effect!
  "Record one environment effect as a non-triggering row in `room`. The
   payload is EDN in `:content` and carries an explicit `:seq` (store order is
   millisecond-granular)."
  [room effect]
  (d/post! room (d/message :environment turn/activity-id
                           (binding [*print-length* nil *print-level* nil] (pr-str effect))
                           nil {:kind :environment/effect :role :tool})))

(defn room-messages
  "Every stored message of `room-id`, oldest first (explicit large limit)."
  [room-store room-id]
  (->> (store/-list-messages room-store room-id {:limit 100000})
       (sort-by (juxt #(or (:ts %) (some-> ^java.util.Date (:created-at %) .getTime) 0)
                      #(str (:id %))))
       vec))

(defn effect-row? [message]
  (= :environment/effect (get-in message [:metadata :kind])))

(defn effects
  "Parsed effect payloads of `room-id` in `:seq` order."
  [room-store room-id]
  (->> (room-messages room-store room-id)
       (filter effect-row?)
       (map #(edn/read-string (:content %)))
       (sort-by :seq)
       vec))

;; ---------------------------------------------------------------------------
;; Certification

(defn certify!
  "Build, validate and persist the certified Attempt for a finished episode.

   `evidence` is portable data; its `:result`/`:trace` are copied into the
   receipt as required. The trace must name only experiment-Room rows."
  [experiment-room definition agent
   {:keys [run-id status started-at elapsed-ms checks reward metrics evidence]}]
  (let [{:keys [provider model]} (:agent/model-policy agent)
        ;; the certification boundary: a conversation records no public
        ;; metric in this version (no evaluator, no Run start record, no
        ;; judging recorder), and `metrics` names none
        ;; (`environment/public-metric-types`)
        receipt (environment/certify-receipt
                 definition
                 (cond-> {:run-id run-id
                          :provider (or provider :dvergr)
                          :model (or model "unspecified")
                          :status status
                          :started-at started-at
                          :elapsed-ms elapsed-ms
                          :metrics (merge metrics (agent-provenance agent))
                          :checks checks
                          :reward reward}
                   (contains? evidence :result) (assoc :result (:result evidence))
                   (contains? evidence :trace) (assoc :trace (:trace evidence)))
                 {})]
    (attempt/persist! experiment-room
                      (attempt/make-attempt definition agent receipt evidence :discard))))
