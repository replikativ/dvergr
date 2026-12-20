(ns dvergr.room.operation
  "Operation ids (doc/runs.md, Operation ids): an operation that starts work
   (a job, an experiment, a Run hire) may be named by an id its caller
   chooses, so that repeating it is safe.

   The record of operation `id` lives in the control store of the room it
   was admitted in (`dvergr.room.evidence/control-room`), keyed by that room
   and the id (an id names one operation of its room): `{kind, args hash,
   status, the Run it starts}`. Admission is one write, \"absent →
   admitted\" (`dvergr.room.store/-admit-operation!`), carrying a token the
   writer drew, so that a write whose acknowledgement was lost is still
   decided:

   - the caller whose write admitted the id runs the operation;
   - a duplicate (same id, same kind and args) while the first runs joins
     it: it waits for the first caller's start and answers as a repeat does;
   - a duplicate after that is answered from the record: it never starts
     anything;
   - the same id with another kind or other args is refused
     (`::op-conflict`); the same id in another room is another operation.

   An operation that starts a Run records the Run's id at admission (drawn
   before anything starts) and takes its outcome from that Run: the Run's
   status (following its resume chain, `:run/resumed-by`) is the
   operation's, so a restart's reconciliation (a Run left running fails
   `:orphaned`, `dvergr.agent.run/reconcile-orphaned-runs!`) is the
   operation's outcome too. An operation without a Run (an experiment in a
   home, `dvergr.agent.experiment.runner/run!`) records its outcome when it
   ends. An admitted operation that no process runs any more and that
   started no Run (its process stopped between admission and the Run's
   start, or during a Run-less operation) reads `:failed`, reason
   `:orphaned`.

   Operations of one room are admitted by the process that writes its store
   (a home has one writer, its lock): an admitted operation runs in that
   process or nowhere. Within the process, its callers are ordered by a
   table of the operations it is admitting, keyed by what keeps the records
   (`dvergr.room.store/-operation-scope`: the connection, also across two
   stores over it), the room and the id; a record that is admitted, has
   neither a Run nor an outcome and is not in the table was left by a
   process that stopped: `:orphaned`.

   Each record carries who may read it (`:operation/authz`, the
   authorization request `op_status` decides), written at admission. A
   caller's function that changes what the operation does is part of its
   arguments by a stable name (`fn-identity`); an unnamed one is refused.
   Local callers may omit the id: the operation then runs without a
   record, as an operation no one else can name."
  (:require [dvergr.agent.run :as run]
            [dvergr.room.evidence :as evidence]
            [dvergr.room.registry :as rreg]
            [dvergr.room.store :as store]
            [dvergr.runtime.host :as host]
            [hasch.core :as hasch]))

(defn args-hash
  "The content hash of an operation's arguments (plain data)."
  [args]
  (hasch/uuid args))

(defn op-id
  "`x` (a uuid or its string) as an operation id; refuses anything else
   (`::invalid-op-id`)."
  [x]
  (cond
    (uuid? x) x
    (string? x) (or (parse-uuid x)
                    (throw (ex-info (str "An operation id is a UUID, not " (pr-str x))
                                    {:type ::invalid-op-id :op-id x})))
    :else (throw (ex-info (str "An operation id is a UUID, not " (pr-str x))
                          {:type ::invalid-op-id :op-id x}))))

;; The operations this process is admitting or running, by `table-key`:
;; the first caller's entry, which concurrent duplicates join.
(defonce ^:private admitting (atom {}))

(defn- table-key
  "An operation's key in this process: what keeps its record (the store's
   connection or state, the same for two stores over it), its room and id."
  [st room-id id]
  [(store/-operation-scope st) room-id id])

(defn fn-identity
  "The stable name of a caller's function `f` that is part of an
   operation's arguments: a var's symbol (`#'my.ns/f`), or the portable data
   `f` carries as `:op/ref` metadata (`named`); nil for an unnamed function."
  [f]
  (cond
    (var? f) (symbol f)
    (some? (:op/ref (meta f))) (:op/ref (meta f))
    :else nil))

(defn named
  "`f` named `ref` (portable data) for an operation's arguments
   (`fn-identity`)."
  [ref f]
  (with-meta f {:op/ref ref}))

(defn identify
  "`(fn-identity f)` for argument `label` of a named call, nil for nil;
   refuses an unnamed function (`::unidentified-fn`): two different
   functions must not read as the same arguments."
  [label f]
  (when (some? f)
    (or (fn-identity f)
        (throw (ex-info (str "A call with an operation id names its function " label
                             ": pass a var (#'ns/f) or (dvergr.room.operation/named ref f)")
                        {:type ::unidentified-fn :argument label})))))

(defn- room-str [id] (cond (keyword? id) (name id) (some? id) (str id) :else nil))

(defn job-authz
  "Who may read the record of an operation that starts Run `run` (owned by
   `owner`, recorded in room `room-id`): who may read that job."
  [run room-id owner]
  {:action :read :resource [:job (str run)] :resolved {:room (room-str room-id) :owner owner}})

(def host-authz
  "Who may read the record of a host operation without a Run (an experiment
   run in a home): who may administer the home."
  {:action :admin :resource [:global]})

(defn- operation-store [control]
  (let [st (evidence/store control)]
    (when-not (satisfies? store/POperationStore st)
      (throw (ex-info "This room's store keeps no operation records"
                      {:type ::operations-unsupported :room-id (:id control)})))
    st))

(defn- load-record [control id]
  (store/-load-operation (operation-store control) (store/conversation-id control) id))

(defn- run-of
  "The Run operation `record` started, at the end of its resume chain, or
   nil while (or when) there is none."
  [record control]
  (when-let [id (:operation/run record)]
    (when-let [room (if-let [rid (:operation/run-room record)] (rreg/lookup rid) control)]
      (loop [r (run/run room id) seen #{}]
        (if-let [next-id (and r (not (seen (:run/id r))) (:run/resumed-by r))]
          (recur (or (run/run room next-id) r) (conj seen (:run/id r)))
          r)))))

(defn- view
  "Operation `record` of `control` as plain data: its status is the one it
   recorded, else its Run's (`:waiting` with its reason, too), else
   `:running` while this process runs it,
   else `:failed` (`:orphaned`)."
  [control record]
  (when record
    (let [id (:operation/id record)
          ;; A retry also enters the table. Only the original token owns the start.
          active? (and (= :admitted (:operation/status record))
                       (some? (:operation/admission record))
                       (= (:operation/admission record)
                          (:admission (get @admitting (table-key (operation-store control)
                                                                 (:operation/room record) id)))))
          r (run-of record control)
          ;; The caller may have settled without a Run between our read and
          ;; leaving the table. Confirm the outcome before declaring an orphan.
          record (if (and (= :admitted (:operation/status record)) (not active?) (nil? r))
                   (or (load-record control id) record)
                   record)
          recorded (:operation/status record)
          base (cond-> {:id id
                        :kind (:operation/kind record)
                        :room (:operation/room record)
                        :admitted-at (:operation/admitted-at record)}
                 (:operation/authz record) (assoc :authz (:operation/authz record))
                 (:operation/run record) (assoc :run (:operation/run record))
                 (:operation/run-room record) (assoc :run-room (:operation/run-room record))
                 (and r (not= (:run/id r) (:operation/run record))) (assoc :resumed-as (:run/id r)))]
      (cond
        (not= :admitted recorded)
        (cond-> (assoc base :status recorded)
          (:operation/settled-at record) (assoc :settled-at (:operation/settled-at record))
          (contains? record :operation/result) (assoc :result (:operation/result record))
          (:operation/error record) (assoc :error (:operation/error record)))

        r
        (if (contains? store/terminal-run-statuses (:run/status r))
          (cond-> (assoc base :status (:run/status r))
            (:run/ended-at r) (assoc :settled-at (:run/ended-at r))
            (:run/reason r) (assoc :reason (:run/reason r))
            (:run/error r) (assoc :error (:run/error r)))
          ;; `:running`, or `:waiting` at a resumable boundary, with its reason
          (cond-> (assoc base :status (if (= :waiting (:run/status r)) :waiting :running))
            (and (= :waiting (:run/status r)) (:run/reason r)) (assoc :reason (:run/reason r))))

        active?
        (assoc base :status :running)

        :else
        (assoc base :status :failed :reason run/orphaned-reason
               :error (if (:operation/run record)
                        "The process stopped before the operation's Run started"
                        "The process stopped while the operation ran"))))))

(defn status
  "Operation `id` of `room` (recorded in its control room) as plain data:
   `{:id :kind :room :status :admitted-at :authz}` with `:run` (the Run or job it
   started), `:resumed-as` (the Run its resume chain ends in), `:settled-at`,
   `:reason`, `:error` and `:result` where they apply; `:status` is
   `:running`, `:waiting` (its Run stopped at a resumable boundary,
   `:reason` says which), `:completed`, `:failed` or `:cancelled`. nil for an unknown
   id."
  [room id]
  (let [control (evidence/control-room room)]
    (view control (load-record control id))))

(defn terminal?
  "Has operation view `v` ended?"
  [v]
  (contains? store/terminal-run-statuses (:status v)))

(defn- conflict! [id existing kind hash room-id]
  (throw (ex-info (str "Operation " id " was admitted with other arguments: an operation id names one operation")
                  {:type ::op-conflict :op-id id
                   :admitted {:kind (:operation/kind existing) :room (:operation/room existing)}
                   :requested {:kind kind :room room-id}
                   :args-differ? (not= hash (:operation/args-hash existing))})))

(defn- check-same! [id existing kind hash room-id]
  (when-not (and (= kind (:operation/kind existing))
                 (= hash (:operation/args-hash existing))
                 (= room-id (:operation/room existing)))
    (conflict! id existing kind hash room-id)))

(defn failed!
  "Throw the failure of operation view `v` (`::op-failed`), for a repeat of
   an operation that ended without a result to answer with."
  [v]
  (throw (ex-info (str "Operation " (:id v) " " (name (:status v))
                       (when-let [e (:error v)] (str ": " e)))
                  {:type ::op-failed :operation v})))

(defn- repeat-answer
  "A repeat's answer: `(observe view)`, or `failed!` when the operation
   ended `:failed` or `:cancelled` without a Run to show."
  [control id observe]
  (let [v (view control (load-record control id))]
    (if (and (#{:failed :cancelled} (:status v))
             (or (nil? (:run v)) (nil? (run-of (load-record control id) control))))
      (failed! v)
      (observe v))))

(defn- start-failed!
  "Record that operation `record`'s start threw `t`, unless the Run it
   started records that already."
  [control record t]
  (when-not (run-of record control)
    (try
      (store/-settle-operation! (operation-store control) (store/conversation-id control)
                                (:operation/id record)
                                {:operation/status :failed
                                 :operation/error (let [m (or (ex-message t) (.getName (class t)))]
                                                    (subs m 0 (min 4096 (count m))))})
      (catch Throwable e (.addSuppressed ^Throwable t e)))))

(defn admit!
  "Run operation `op` of `room` once. `op` is `{:id :kind :args}` with the
   optional `:run? true` (the operation starts one Run, whose id is drawn
   now, or is `:run`, and recorded) and `:run-room` (the room whose control store records
   that Run, when not `room`'s control room). `start!` is called with the
   admitted record (`:operation/run` the Run id) by the caller that admitted
   the id, and its value returned. Every other caller with the id is
   answered by `observe`, called with the operation's view (`status`), once
   the first caller's `start!` returned; with `:share? true`, a caller that
   joins the first one in this process gets its value (or its exception)
   instead. A repeat of an operation that failed or was cancelled without a
   Run to show throws `::op-failed`.

   `:authz` is who may read the record (`op_status`): an authorization
   request `{:action :resource :resolved}`, default `job-authz` of its Run
   (owner `:dvergr`), or `host-authz` without one.

   Options: `:observe` (default identity), `:share?`, `:settle` (a fn of
   `start!`'s value → the result recorded: for an operation without a Run,
   whose record says how it ended). Without an id, `start!` runs with a
   fresh one and nothing is recorded. Host only: a duplicate waits."
  [room {:keys [id kind args run? run run-room authz]} start! & {:keys [observe share? settle]
                                                                 :or {observe identity}}]
  (host/refuse-in-body! "operation/admit!" {:op-id id})
  (if (nil? id)
    (start! (cond-> {:operation/id (random-uuid) :operation/kind kind}
              run? (assoc :operation/run (or run (random-uuid)))))
    (let [id (op-id id)
          control (evidence/control-room room)
          st (operation-store control)
          room-id (store/conversation-id control)
          hash (args-hash args)
          k (table-key st room-id id)
          mine {:admission (random-uuid) :room room-id :kind kind :hash hash :done (promise)}
          [before _] (swap-vals! admitting (fn [m] (if (contains? m k) m (assoc m k mine))))
          first-caller (get before k)]
      (if first-caller
        ;; a concurrent duplicate in this process: join the first caller
        (do (when-not (and (= room-id (:room first-caller)) (= kind (:kind first-caller))
                           (= hash (:hash first-caller)))
              (conflict! id {:operation/kind (:kind first-caller) :operation/room (:room first-caller)
                             :operation/args-hash (:hash first-caller)}
                         kind hash room-id))
            (let [{:keys [value error]} @(:done first-caller)
                  existing (load-record control id)]
              (cond
                ;; the first caller failed before its admission was written
                (nil? existing) (throw (or error (ex-info "The operation was not admitted"
                                                          {:type ::not-admitted :op-id id})))
                :else (do (check-same! id existing kind hash room-id)
                          (if share?
                            (if error (throw error) value)
                            (repeat-answer control id observe))))))
        (try
          (let [record (cond-> {:operation/id id :operation/room room-id :operation/kind kind
                                :operation/admission (:admission mine)
                                :operation/args-hash hash :operation/status :admitted
                                :operation/admitted-at (java.util.Date.)}
                         run? (assoc :operation/run (or run (random-uuid)))
                         (and run? run-room) (assoc :operation/run-room run-room))
                record (assoc record :operation/authz
                              (or authz
                                  (if-let [r (:operation/run record)]
                                    (job-authz r (or run-room room-id) :dvergr)
                                    host-authz)))
                {:keys [admitted existing]} (store/-admit-operation! st room-id record)]
            (if existing
              (do (check-same! id existing kind hash room-id)
                  (let [answer (repeat-answer control id observe)]
                    (deliver (:done mine) {:value answer})
                    answer))
              (let [value (try
                            (let [value (start! admitted)]
                              (when settle
                                (store/-settle-operation! st room-id id {:operation/status :completed
                                                                         :operation/result (settle value)}))
                              value)
                            (catch Throwable t
                              (start-failed! control admitted t)
                              (throw t)))]
                (deliver (:done mine) {:value value})
                value)))
          (catch Throwable t
            (deliver (:done mine) {:error t})
            (throw t))
          (finally
            (swap! admitting (fn [m] (if (identical? mine (get m k)) (dissoc m k) m)))))))))
