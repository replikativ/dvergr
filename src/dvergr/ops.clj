(ns dvergr.ops
  "Central operations specification — ONE data map of dvergr's surface operations
   (rooms and their files, forks, agents, Runs and Attempts, workflows, the
   catalog, experiments and Scorecards, jobs, models), from which the bindings
   are DERIVED rather than hand-rolled. Modeled on `datahike.api.specification`:
   the spec is data, and projections render it onto a binding: the MCP tools
   (`dvergr.mcp.surface`), the Telegram commands
   (`dvergr.channels.telegram-commands`) and the MCP REPL's `dvergr.ops`
   namespace (`dvergr.mcp.repl`).

   Each entry is `{:doc :kind :schema :impl}`:
     :kind   — :read (a resource — what a UI renders) or :write (a mutation/tool)
     :schema — MALLI schema for the args (a `[:map …]`). The single source: MCP
               projects it to a JSON-Schema inputSchema via `malli.json-schema`
               (`input-schema`).
     :impl   — `(fn [daemon args] -> data)`. It binds the daemon execution
               context, resolves handles (room id/slug → Room), calls the
               ALREADY-shared op (`dvergr.agent.ops` / `dvergr.rooms` /
               `dvergr.rooms.forks` / `dvergr.discourse`), and returns plain data.
               The shared fns stay the logic; this is the normalized adapter every
               surface shares — so a new op is added once and appears, named
               identically, everywhere.

   Coding tools (`clojure_eval`, `knowledge_*`, file tools, …) are NOT specified
   here — they are the `dvergr.tools` registry, re-served by their own names.

   Op key → binding name: `:room/post` → `room_post` (MCP tool), etc."
  (:require [clojure.string :as str]
            [malli.json-schema :as mjs]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.agent.episode :as attempts]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.ops :as aops]
            [dvergr.agent.run :as run]
            [dvergr.agent.program :as program]
            [dvergr.agent.review :as review]
            [dvergr.agent.workflow :as workflow]
            [dvergr.agent.grounds :as grounds]
            [dvergr.catalog :as catalog]
            [dvergr.catalog.immutable :as immutable-catalog]
            [dvergr.catalog.casepack :as casepack]
            [dvergr.catalog.report :as report]
            [dvergr.catalog.room :as room-wf]
            [dvergr.catalog.workspace :as catalog-ws]
            [dvergr.agent.trajectory :as trajectory]
            [dvergr.substrate.paths :as paths]
            [dvergr.agent.experiment.funding :as funding]
            [dvergr.agent.experiment.runner :as runner]
            [dvergr.agent.experiment.stats :as xstats]
            [dvergr.agent.spend :as spend]
            [dvergr.jobs :as jobs]
            [dvergr.room.operation :as operation]
            [dvergr.resource :as resource]
            [dvergr.resource.statement :as statement]
            [dvergr.agent.fields :as fields]
            [dvergr.rooms :as rooms]
            [dvergr.system.db :as sdb]
            [dvergr.rooms.files :as room-files]
            [dvergr.rooms.forks :as forks]
            [dvergr.rooms.repo :as room-repo]
            [dvergr.rooms.stats :as stats]
            [dvergr.room.registry :as rreg]
            [dvergr.room.store :as rstore]
            [dvergr.discourse :as d]
            [dvergr.model.registry :as reg]
            [dvergr.principal :as principal]
            [dvergr.runtime.host-lifetime :as host-lifetime]
            [org.replikativ.spindel.core :as spindel]
            [replikativ.logging :as log]
            [dvergr.scheduler.core :as scheduler]
            [dvergr.substrate.load :as load]))

;; ============================================================================
;; Context + handle resolution
;; ============================================================================

(defn- slugify [s]
  (-> (str s) str/lower-case (str/replace #"[^a-z0-9]+" "-") (str/replace #"(^-+|-+$)" "")))

(def ^:dynamic *principal*
  "The principal the current op runs for, bound by `invoke` (nil outside it).
   An op whose effect depends on who calls it reads it: `:room/post` posts as
   it, a job records it as its owner."
  nil)

(def ^:dynamic *operation*
  "The operation record (`dvergr.room.operation`) the current op runs under
   when its caller named it by `op-id`, bound by `invoke`: the op starts its
   one job as the record's Run (`job-opts`), and a new room it creates for
   the job is named `:fixture-slug`."
  nil)

(defn- job-opts
  "`jobs/start!` options `m`, owned by the calling principal unless it is the
   local one (whose jobs stay the process's, `:dvergr`); under an operation
   id, the job is the operation's Run."
  [m]
  (let [p *principal*]
    (cond-> m
      (and p (not (principal/local? p))) (assoc :actor (principal/actor p))
      (:operation/run *operation*) (assoc :id (:operation/run *operation*)))))

(declare op-error!)

(defn- created!
  "Tell the host that the calling principal created `resource` (`:on-created`,
   `dvergr.principal`), so it can grant its creator. Returns `resource`. Not
   for the local principal, which needs no grant. When the grant fails,
   `undo` (if given) removes what was created, and the op fails; without
   `undo` the creation stays and a retry of the same op by the same
   principal grants again (`creation`)."
  ([daemon resource] (created! daemon resource nil))
  ([daemon resource undo]
   (let [p *principal*]
     (when (and p (not (principal/local? p)))
       (when-let [f (principal/on-created (:config daemon))]
         (try (f p resource)
              (catch Exception e
                (when undo
                  (try (undo)
                       (catch Exception u
                         (log/error ::undo-failed {:resource resource :error (ex-message u)}))))
                (op-error! (str (if undo "Not created: " (str "Created " (pr-str resource) ", but "))
                                "the host could not grant " (pr-str resource) " to its creator: " (ex-message e)
                                (when-not undo "; the same call again grants it"))
                           ::created-ungranted 500 {:resource resource})))))
     resource)))

(defn- creator-of [p] (pr-str (:principal/id p)))

(defn- creation
  "How the calling principal's create of room `slug` goes, decided BEFORE
   anything is provisioned: `:new` (the slug is now claimed for it and no
   room exists), `:retry` (its create provisioned the room that has the
   slug now: grant it again and return it), else a 409: the slug is someone
   else's claim, a room its claim did not provision has it, or a concurrent
   create claimed it first. The local principal keeps the old idempotent
   create and takes the slug over: any claim on it is dropped."
  [slug]
  (let [p *principal*]
    (if (or (nil? p) (principal/local? p))
      (do (sdb/release-claim! slug) :new)
      (let [me (creator-of p)
            claim (sdb/room-claim slug)
            row (sdb/room-by-slug slug)
            taken #(op-error! (str "Room " slug " exists") ::room-exists 409 {:room slug})]
        (cond
          (= me (:creator claim)) (cond (nil? row) :new
                                        (= (:room claim) (:room/id row)) :retry
                                        :else (taken))
          claim (taken)
          row (taken)
          (= me (sdb/claim-room! slug me)) :new
          :else (taken))))))

(defn- provisioned!
  "Run `create` (provisions room `slug`) for the claim `creation` made: on
   success record the room on the claim, on failure release the claim, so a
   slug is never held by a create that did not make its room."
  [slug create]
  (let [p *principal*
        claimed? (and p (not (principal/local? p)))]
    (try
      (let [r (create)]
        (when claimed?
          ;; the process took the slug over meanwhile: the room is not this create's
          (when-not (= (creator-of p) (:creator (sdb/room-claim slug)))
            (op-error! (str "Room " slug " was taken over while it was being created") ::room-exists 409
                       {:room slug}))
          (when-let [rid (:room/id (sdb/room-by-slug slug))] (sdb/claim-provisioned! slug rid)))
        r)
      (catch Throwable t
        (when claimed? (try (sdb/release-claim! slug) (catch Exception _ nil)))
        (throw t)))))

(defn- id->str
  "Room/actor ids are keywords (built-ins) OR UUIDs (created rooms) — both → string."
  [id]
  (cond (keyword? id) (name id) (some? id) (str id) :else nil))

(defn resolve-room
  "`room` arg → a live Room. Accepts a Room, a room-id (keyword/UUID/string), or a slug.
   Public so bindings (e.g. the MCP resource-subscription layer) can resolve handles."
  [daemon room]
  (cond
    (or (nil? room) (record? room)) room
    :else
    (or (rreg/lookup room)                         ; the value as-is (keyword/UUID)
        (when (string? room)
          (or (rreg/lookup (keyword room))
              (try (rreg/lookup (java.util.UUID/fromString room)) (catch Throwable _ nil))
              (some-> (rstore/slug->room-id room) rreg/lookup))))))

;; ---- errors: an op that fails throws, so every binding reports a failure ----

(defn op-error!
  "Throw the failure of an op: `msg` for the caller, `type` for code, and the
   HTTP `status` (4xx when the caller can fix the request) that the JSON API
   answers with; MCP reports it as a tool error, the REPL as an exception."
  ([msg type status] (op-error! msg type status nil))
  ([msg type status data]
   (throw (ex-info msg (merge data {:type type ::status status})))))

(defn error-status
  "The HTTP status for the exception `e` an op threw: its `::status`, else 500."
  [e]
  (let [s (::status (ex-data e))]
    (if (and (int? s) (<= 400 s 599)) s 500)))

(def ^:private file-error-status
  "The HTTP status of a room file op's failure, by its `:type`."
  {:dvergr.rooms.files/invalid 400 :dvergr.rooms.files/directory 400
   :dvergr.rooms.files/not-a-directory 400 :dvergr.rooms.files/not-found 404
   :dvergr.rooms.files/no-workspace 404 :dvergr.rooms.files/staged-changes 409
   :dvergr.rooms.forks/staged-changes 409 :dvergr.rooms.forks/concurrent-change 409
   :dvergr.tools/changed-underneath 409 :effect/denied 403})

(defn- files-op
  "Run `f` on the room `room` names, for the room file ops: an unknown room
   and the failures of `dvergr.rooms.files` as op errors with their status."
  [daemon room f]
  (let [r (or (resolve-room daemon room)
              (op-error! (str "No room " room) ::no-room 404 {:room room}))]
    (try (f r)
         (catch clojure.lang.ExceptionInfo e
           (if-let [status (file-error-status (:type (ex-data e)))]
             (throw (ex-info (ex-message e) (assoc (ex-data e) ::status status) e))
             (throw e))))))

(defn- file-read-error! [reason cause]
  (throw (ex-info (case reason
                    :target-changed "Workspace changed; discover the current target before continuing"
                    :not-found "Workspace file or directory not found"
                    :refused "Workspace read refused"
                    "Workspace read unavailable")
                  {:type ::file-read-refused :reason reason
                   ::status (case reason :target-changed 409 :not-found 404 :refused 400 503)
                   :json-rpc/code (if (= :not-found reason) -32002 -32602)}
                  cause)))

(defn- target-stamp? [stamp]
  (and (string? stamp) (<= 1 (count stamp) 256) (not (str/blank? stamp))
       (not (re-find #"[\p{Cntrl}]" stamp))))

(defn- host-read-request? [operation args]
  (let [allowed (case operation
                  :list #{:room :path :offset :expected-target-stamp}
                  :read #{:room :path :offset :length :expected-target-stamp}
                  :resource #{:room :path :expected-target-stamp}
                  nil)]
    (and allowed (map? args) (every? allowed (keys args))
         (string? (:room args)) (<= 1 (count (:room args)) 1024)
         (if (= :list operation)
           (or (not (contains? args :path)) (and (string? (:path args)) (<= (count (:path args)) 4096)))
           (and (string? (:path args)) (<= 1 (count (:path args)) 4096)))
         (or (not (contains? args :offset))
             (and (integer? (:offset args)) (<= 0 (:offset args) room-files/max-file-bytes)))
         (or (not (contains? args :length))
             (and (integer? (:length args)) (<= 1 (:length args) room-files/max-read-bytes)))
         (or (not (contains? args :expected-target-stamp)) (target-stamp? (:expected-target-stamp args))))))

(defn- configured-room-file-binding
  "Already-authorized HOST binding acquisition. nil means ONLY absent hook.
   No RPC/SCI export or reusable authority; all configured errors fail closed."
  [daemon authenticated-principal operation args]
  (let [config (:config daemon)
        files-config (:room-files config)]
    (when (and (contains? config :room-files)
               (or (not (map? files-config)) (contains? files-config :resolve-read)))
      (let [resolver (:resolve-read files-config)]
        (when (or (spindel/in-run?) (not (fn? resolver)))
          (file-read-error! :unavailable nil))
        (when-not (and (map? authenticated-principal) (:principal/id authenticated-principal)
                       (host-read-request? operation args))
          (file-read-error! :refused nil))
        (let [binding (try (resolver authenticated-principal (assoc args :operation operation))
                           (catch InterruptedException error
                             (.interrupt (Thread/currentThread))
                             (file-read-error! :unavailable error))
                           (catch Throwable error (file-read-error! :unavailable error)))]
          (when-not (and (map? binding) (= #{:db :target-stamp} (set (keys binding)))
                         (room-files/immutable-workspace-db? (:db binding))
                         (target-stamp? (:target-stamp binding)))
            (file-read-error! :unavailable nil))
          (when (and (contains? args :expected-target-stamp)
                     (not= (:expected-target-stamp args) (:target-stamp binding)))
            (file-read-error! :target-changed nil))
          binding)))))

(defn room-file-read
  "INTERNAL, already-authorized adapter gateway, NOT an authorization endpoint.
   invoke authorizes tools before calling this; MCP resources retain their own
   room/read gate. Pass the EXPLICIT authenticated principal, never derive one.

   Optional trusted host config [:room-files :resolve-read] receives principal
   and a CLOSED request with :operation (:list/:read/:resource), original :room,
   path/bounds and expected-target-stamp. It must authorize and resolve current
   canonical ownership before hydration, returning ONLY {:db immutable-db
   :target-stamp bounded-string}. The gateway never hydrates, exports handles,
   caches authority, accepts callbacks from RPC, or falls back on hook failure.
   Directory resource fallback projects the SAME returned DB exactly once.

   Without a configured hook, existing selected MountFS behavior is unchanged.
   An unsupported stamp is refused, not silently ignored. New flat helpers are
   not generic replacements for nested MountFS/selected sandbox access."
  [daemon authenticated-principal operation args]
  (if-let [binding (configured-room-file-binding daemon authenticated-principal operation args)]
    (let [db (:db binding) stamp (:target-stamp binding)
          result (try
                   (case operation
                     :list (room-files/list-dir-in db (:path args) (select-keys args [:offset]))
                     :read (room-files/read-file-in db (:path args) (select-keys args [:offset :length]))
                     :resource
                     (try {:kind :file :data (room-files/read-file-in db (:path args)
                                                                      {:max room-files/max-resource-bytes :whole? true})}
                          (catch clojure.lang.ExceptionInfo error
                            (if (= ::room-files/directory (:type (ex-data error)))
                              {:kind :directory :data (room-files/list-dir-in db (:path args))}
                              (throw error)))))
                   (catch InterruptedException error
                     (.interrupt (Thread/currentThread))
                     (file-read-error! :unavailable error))
                   (catch clojure.lang.ExceptionInfo error
                     (file-read-error! (case (:type (ex-data error))
                                         ::room-files/not-found :not-found
                                         (::room-files/invalid ::room-files/not-a-directory ::room-files/directory) :refused
                                         :unavailable) error))
                   (catch Throwable error (file-read-error! :unavailable error)))]
      (assoc result :target-stamp stamp))
    (do
      (when (contains? args :expected-target-stamp) (file-read-error! :refused nil))
      (files-op daemon (:room args)
                (fn [room]
                  (case operation
                    :list (room-files/list-dir room (:path args) (select-keys args [:offset]))
                    :read (room-files/read-file room (:path args) (select-keys args [:offset :length]))
                    :resource
                    (try {:kind :file :data (room-files/read-file room (:path args) {:max room-files/max-resource-bytes})}
                         (catch clojure.lang.ExceptionInfo error
                           (if (= ::room-files/directory (:type (ex-data error)))
                             {:kind :directory :data (room-files/list-dir room (:path args))}
                             (throw error))))))))))

;; ---- plain-data projections (serializable for any binding) ----

(defn- room-data [r]
  (when r
    {:id           (id->str (:id r))
     :title        (or (:title r) (some-> r :meta deref :title) (id->str (:id r)))
     :parent       (id->str (some-> r :meta deref :conversation-id))
     :participants (try (mapv name (keys @(:participants r))) (catch Throwable _ []))}))

(defn- room-result
  "Project a Room OR a room-id (what create-room!/fork! return) to room-data."
  [daemon x]
  (room-data (if (record? x) x (rreg/lookup x))))

(defn- kw->str
  "A namespaced keyword in full (`:bfcl.simple_python/task-3`), a bare one by name."
  [k]
  (cond (keyword? k) (if (namespace k) (str (namespace k) "/" (name k)) (name k))
        (some? k) (str k)
        :else nil))

(defn- uuid-arg [x]
  (cond (uuid? x) x
        (string? x) (try (java.util.UUID/fromString x) (catch Throwable _ nil))
        :else nil))

;; ---- the evaluation read model: what the MCP tool and the web view share ----

(defn- measured-money [measured]
  (assoc measured
         :dollars (some-> (:microdollars measured) double (/ 1e6))
         :notional-dollars (some-> (:notional-microdollars measured) double (/ 1e6))))

(defn- spend-data
  "A spend as plain data: what was paid (`:dollars`) and, for subscription
   models, what the same tokens are worth at list price (`:notional-dollars`;
   equal to `:dollars` otherwise)."
  ([recorded] (spend-data recorded [recorded]))
  ([recorded contributions]
   (when recorded
     (let [measured (spend/measurements contributions)
           attributed? (and (:priced? measured) (:usage-reported? measured)
                            (every? (comp seq :by-model) contributions))
           models (group-by key (mapcat :by-model contributions))]
       (assoc (measured-money measured)
              :model-attribution-complete? (boolean attributed?)
              :by-model (if attributed?
                          (into {} (map (fn [[model parts]]
                                          [(str model) (measured-money (spend/measurements (map val parts)))])) models)
                          {}))))))

(defn- run-data [r]
  (when r
    {:id             (some-> (:run/id r) str)
     :parent         (some-> (:run/parent r) str)
     :actor          (id->str (:run/actor r))
     :kind           (some-> (:run/kind r) name)
     :status         (some-> (:run/status r) name)
     :reason         (some-> (:run/reason r) name)
     :error          (:run/error r)
     :settlement     (some-> (:run/settlement-status r) name)
     :world          (some-> (:run/world r) str)
     :program-kind   (some-> (:run/program-kind r) name)
     :created-at     (:run/created-at r)
     :started-at     (:run/started-at r)
     :ended-at       (:run/ended-at r)
     ;; resuming (dvergr.agent.checkpoint): the step the checkpoint it holds
     ;; follows, the Run that continued it, and the Run it continues
     :resumable-from-step (:checkpoint/step (checkpoint/run-record r))
     :resumed-by     (some-> (:run/resumed-by r) str)
     :resumes        (some-> (:run/resumes r) str)}))

(defn- attempt-data
  "One certified Attempt as a leaderboard row: who, on what, reward, checks,
   the bill. With `:full?`, also the evidence (transcripts, calls, traces)."
  [a & [{:keys [full?]}]]
  (when a
    (let [receipt (:attempt/receipt a)
          env (:attempt/environment a)
          metrics (:attempt/metrics receipt)]
      (cond-> {:id           (some-> (:attempt/id a) str)
               :content-id   (some-> (:attempt/content-id a) str)
               :run-id       (some-> (:attempt/run-id a) str)
               :agent        (kw->str (get-in a [:attempt/agent :agent/id]))
               :agent-hash   (some-> (:attempt/agent-def-hash a) str)
               :environment  {:id (kw->str (:environment/id env))
                              :content-id (some-> (:environment/content-id env) str)
                              :task (:environment/task env)}
               :provider     (id->str (:attempt/provider receipt))
               :model        (:attempt/model receipt)
               :status       (some-> (:attempt/status receipt) name)
               :verdict?     (boolean (experiment/verdict? a))
               :started-at   (:attempt/started-at receipt)
               :elapsed-ms   (:attempt/elapsed-ms receipt)
               :reward       (:attempt/reward receipt)
               :checks       (:attempt/checks receipt)
               :verifier-trust (some-> (:verifier-trust metrics) name)
               :spend        (spend-data (:spend metrics))
               ;; judging the Attempt: the experiment's cost, not in :spend
               :judge-spend  (spend-data (:judge-spend metrics))
               :metrics      (dissoc metrics :spend :judge-spend)
               :certified-at (:attempt/certified-at a)}
        full? (assoc :evidence (:attempt/evidence a)
                     :result (:attempt/result receipt))))))

(defn- judge-spends
  "`rows` (leaderboard rows) with `:judge-spend`, what judging each
   candidate's Attempts among `entries` cost, where a judge recorded any."
  [entries load-attempt rows]
  (let [by-candidate (update-vals (group-by (comp kw->str :candidate/id) entries)
                                  (fn [es] (keep #(some-> (load-attempt (:attempt/id %))
                                                          :attempt/receipt :attempt/metrics :judge-spend)
                                                 es)))]
    (mapv (fn [row]
            (if-let [spends (seq (get by-candidate (:candidate row)))]
              (assoc row :judge-spend (spend-data (spend/total spends) spends))
              row))
          rows)))

(defn- check-rates
  "Per candidate, the share of its Attempts that passed each check:
   `{candidate {check rate}}`, from the certified Attempts of `entries`."
  [entries load-attempt]
  (into {}
        (for [[candidate es] (group-by :candidate/id entries)
              :let [checks (keep #(some-> (load-attempt (:attempt/id %)) :attempt/receipt :attempt/checks) es)]
              :when (seq checks)]
          [(kw->str candidate)
           (into (sorted-map)
                 (for [k (distinct (mapcat keys checks))
                       ;; only Attempts that have the check: environments differ
                       ;; in their checks (one real corpus's facts are not another's)
                       :let [with-k (filter #(contains? % k) checks)]]
                   [(kw->str k) (/ (double (count (filter #(true? (get % k)) with-k))) (count with-k))]))])))

(defn- comparison
  "Every other candidate of a Scorecard against `baseline` (a candidate id;
   default the leaderboard's top row): the probability that its pass rate is
   higher, and that it is no worse by more than 5 points; its reward minus the
   baseline's, paired by world (the same environments, repetitions averaged)
   with a 95% interval; and what a pass costs next to the baseline's."
  [entries rows baseline]
  (let [by (into {} (map (juxt :candidate identity)) rows)
        base (or baseline (:candidate (first rows)))
        per-world (into {}
                        (for [[c es] (group-by (comp kw->str :candidate/id) entries)]
                          [c (update-vals (group-by #(get-in % [:environment :environment/content-id]) es)
                                          #(/ (reduce + 0.0 (map :reward %)) (count %)))]))]
    (when-let [b (by base)]
      {:baseline base
       :margin 0.05
       :candidates
       (vec (for [{:keys [candidate] :as r} rows
                  :when (not= candidate base)
                  :let [rate [(:passed r) (:attempts r)]
                        base-rate [(:passed b) (:attempts b)]
                        worlds (per-world candidate)
                        base-worlds (per-world base)
                        diff (xstats/paired-difference (for [[env x] worlds :let [y (get base-worlds env)] :when y] [x y]))
                        cost (:microdollars-per-pass r)
                        base-cost (:microdollars-per-pass b)]]
              {:candidate candidate
               :p-pass-rate-higher (xstats/prob-rate-above rate base-rate 0.0)
               :p-pass-rate-no-worse (xstats/prob-rate-above rate base-rate 0.05)
               :reward-difference (:mean diff)
               :reward-difference-interval (:interval diff)
               ;; every Attempt, unpaired: informative when worlds are few but
               ;; repetitions many (two corpora x three runs)
               :reward-difference-unpaired (let [w (xstats/welch-difference
                                                    (map :reward (filter #(= candidate (kw->str (:candidate/id %))) entries))
                                                    (map :reward (filter #(= base (kw->str (:candidate/id %))) entries)))]
                                             (select-keys w [:mean :interval :n]))
               :paired-worlds (:n diff 0)
               :microdollars-per-pass-saved (when (and cost base-cost) (- base-cost cost))
               :cost-per-pass-ratio (when (and cost base-cost (pos? base-cost)) (/ (double cost) base-cost))
               ;; at list price and per attempt: defined when nothing passed,
               ;; and comparable across a subscription, a customer's key and a paid run
               :notional-cost-ratio (let [c (:notional-microdollars-per-attempt r)
                                          bc (:notional-microdollars-per-attempt b)]
                                      (when (and c bc (pos? bc)) (/ (double c) bc)))}))})))

(defn- scorecard-data
  "A Scorecard as a leaderboard: one row per candidate, ranked by reward mean
   then by cost per pass, with 95% intervals for the pass rate (Jeffreys) and
   the mean reward (`dvergr.agent.experiment.stats`). With `:full?`, also
   every cell, and with `:load-attempt` (id → certified Attempt) the pass rate
   of every check per candidate and, where a judge model graded, what judging
   its Attempts cost (`:judge-spend` on its row, apart from its `:spend`);
   with `:compare?`, every candidate against
   `:baseline` (`comparison`) and the paired comparisons
   (`dvergr.catalog.report/paired`: exact McNemar per pair)."
  [sc & [{:keys [full? load-attempt compare? baseline]}]]
  (when sc
    (let [exp (:scorecard/experiment sc)
          contributions (update-vals (group-by :candidate/id (:scorecard/entries sc)) #(mapv :spend %))
          measured (update-vals contributions spend/measurements)
          rewards (update-vals (group-by :candidate/id (:scorecard/entries sc)) #(mapv :reward %))
          rows (->> (:scorecard/summary sc)
                    (map (fn [s]
                           (let [m (get measured (:candidate/id s))]
                             {:candidate       (kw->str (:candidate/id s))
                              :attempts        (:attempt-count s)
                              :passed          (:passed-count s)
                              :pass-rate       (when (pos? (:attempt-count s 0))
                                                 (/ (double (:passed-count s)) (:attempt-count s)))
                              :pass-rate-interval (xstats/pass-rate-interval (:passed-count s 0) (:attempt-count s 0))
                              :reward-mean     (:reward-mean s)
                              :reward-interval (xstats/mean-interval (get rewards (:candidate/id s)))
                              :spend           (spend-data (:spend s) (get contributions (:candidate/id s)))
                              :microdollars-per-attempt (when (and (:priced? m) (pos? (:attempt-count s 0)))
                                                          (quot (:microdollars m) (:attempt-count s)))
                              :microdollars-per-pass (when (and (:priced? m) (pos? (:passed-count s 0)))
                                                       (quot (:microdollars m) (:passed-count s)))
                            ;; at list price, so a subscription run compares with a paid one
                              :notional-microdollars-per-attempt
                              (when (and (:notional-priced? m) (pos? (:attempt-count s 0)))
                                (quot (:notional-microdollars m) (:attempt-count s)))
                              :notional-microdollars-per-pass
                              (when (and (:notional-priced? m) (pos? (:passed-count s 0)))
                                (quot (:notional-microdollars m) (:passed-count s)))})))
                    (sort-by (juxt #(- (or (:reward-mean %) 0))
                                   #(or (:microdollars-per-pass %) Long/MAX_VALUE)))
                    vec)]
      (cond-> {:id             (some-> (:scorecard/content-id sc) str)
               :experiment     {:id (kw->str (:experiment/id exp))
                                :version (:experiment/version exp)
                                :content-id (some-> (:experiment/content-id exp) str)
                                :candidates (mapv #(kw->str (:candidate/id %)) (:experiment/candidates exp))
                                :environments (count (get-in exp [:experiment/dataset :dataset/environments]))
                                :repetitions (:experiment/repetitions exp)}
               :leaderboard    rows
               :cells          (count (:scorecard/entries sc))}
        ;; what judging each candidate's Attempts cost, beside (never in) its
        ;; :spend and cost per pass: the experiment's cost
        load-attempt (update :leaderboard (partial judge-spends (:scorecard/entries sc) load-attempt))
        load-attempt (assoc :check-rates (check-rates (:scorecard/entries sc) load-attempt)
                            ;; who vouches for the rewards: every tier among its Attempts
                            :verifier-trust (vec (distinct (keep #(some-> (load-attempt (:attempt/id %))
                                                                          :attempt/receipt :attempt/metrics
                                                                          :verifier-trust name)
                                                                 (:scorecard/entries sc)))))
        compare? (assoc :comparison (comparison (:scorecard/entries sc) rows baseline)
                        ;; McNemar on the cases where two candidates disagree
                        ;; (every pair, or each against `baseline`); faults
                        ;; left out when the Attempts are at hand
                        :paired (report/paired
                                 {:scorecard sc
                                  :receipts (when load-attempt
                                              (keep #(some-> (load-attempt (:attempt/id %)) :attempt/receipt
                                                             (assoc :attempt/id (:attempt/id %)))
                                                    (:scorecard/entries sc)))}
                                 {:baseline baseline}))
        full? (assoc :entries (mapv (fn [e]
                                      {:candidate (kw->str (:candidate/id e))
                                       :environment (some-> (get-in e [:environment :environment/content-id]) str)
                                       :repetition (:repetition e)
                                       :attempt-id (some-> (:attempt/id e) str)
                                       :reward (:reward e)
                                       :passed? (:passed? e)
                                       :spend (spend-data (:spend e))})
                                    (:scorecard/entries sc)))))))

(defn scorecard-summary
  "Pure fixed presentation of a validated Scorecard, using the same candidate,
   interval and spend calculations as scorecard/detail. No Attempt loader,
   cell expansion or pairwise comparisons. Bound the input before calling."
  [scorecard]
  (scorecard-data scorecard))

(defn- msg-data [m]
  {:id             (some-> (:id m) str)
   :from           (some-> (:from m) name)
   :to             (some-> (:to m) name)
   :role           (:role m)
   :ts             (:ts m)
   :in-reply-to    (some-> (:in-reply-to m) str)
   :thread-root-id (some-> (d/thread-root-id m) str)
   :content        (:content m)})

;; ============================================================================
;; Reusable malli arg fragments — referenced from the specification below.
;; ============================================================================

(def ^:private Room    [:string {:description "room id or slug"}])
(def ^:private OpId
  [:string {:description (str "an operation id (a UUID) you choose: the same call again with the same id "
                              "and arguments returns the job the first call started, never a second one "
                              "(op_status {room, op-id} reads it)")}])
(def ^:private Fork    [:string {:description "fork room id/slug"}])

(defn- positive-dollars?
  "A budget in USD as an LLM program's `:budget-dollars` must be: a positive,
   finite number."
  [v]
  (and (number? v) (pos? (double v)) (Double/isFinite (double v))))

(defn- budget-dollars
  "A budget in USD (`positive-dollars?`), refused here rather than when a
   candidate is hired."
  [description]
  [:and {:description description
         ;; one schema for strict clients, which refuse allOf
         :json-schema {:type "number" :exclusiveMinimum 0 :description description}}
   :double [:fn {:error/message "must be positive and finite"} positive-dollars?]])

(def ^:private retired-arguments
  "Arguments no op takes any longer, each with where its replacement lives:
   a caller still sending one is told, not silently ignored."
  {:score-on-timeout "a room workflow's workflow.edn :score-on-limit"
   :on-timeout "an EnvironmentDef's :limits :on-limit"})

(defn- refuse-invalid-arguments!
  "Refuse `args` of op `op` that name a retired argument (in either
   spelling, `score-on-timeout` or `score_on_timeout`) or a budget that is
   not positive and finite, before the op is authorized or does anything."
  [op args]
  (doseq [k (keys args)
          :let [k* (keyword (str/replace (name k) "_" "-"))]
          :when (contains? retired-arguments k*)]
    (op-error! (str "The argument " k* " is retired: use " (retired-arguments k*))
               ::retired-argument 400 {:op op :argument k*}))
  (when (and (contains? args :budget-dollars) (not (positive-dollars? (:budget-dollars args))))
    (op-error! (str "budget-dollars must be a positive, finite number of USD, not "
                    (pr-str (:budget-dollars args)))
               ::invalid-budget 400 {:op op :budget-dollars (:budget-dollars args)})))

(def ^:private Source
  [:string {:description (str "where the money of attempts that are granted some comes from: \"development\" (the "
                              "development account of the room that keeps the job, see room_wallet), or the id of a "
                              "pool of that room's ledger. dvergr creates no money: an account holds what "
                              "wallet_topup paid into it")}])

(defn- inline-top-up []
  [:map {:description (str "first pay this into the development account of the room that keeps the job (as "
                           "wallet_topup does, with host-wide admin rights): for a job whose room this call creates")}
   [:dollars (budget-dollars "how much to pay in, in USD")]
   [:who [:string {:min 1 :description "who pays it in"}]]
   [:why [:string {:min 1 :description "what it is for"}]]
   [:id {:optional true} [:string {:description "a uuid that names this top-up: the same id pays in once"}]]])

(def ^:private top-up-needs-admin
  "An `:also`: an inline `top-up` creates money, the host's operator's act."
  (fn [_ args] (when (:top-up args) [[:admin [:global]]])))

(defn- amount-dollars []
  (budget-dollars (str "how much the job may take from `source` in all, in USD: what its attempts are granted is "
                       "moved from the source when it starts, and what it does not spend returns there when it ends. "
                       "Required, with `source`, when attempts are granted money")))

(defn- funding-error!
  "A funding refusal (`dvergr.agent.experiment.funding`) as an op error, or
   `e` rethrown."
  [e]
  (case (:type (ex-data e))
    :dvergr.agent.experiment.funding/over-total
    (op-error! (ex-message e) ::over-total 400 (dissoc (ex-data e) :type))
    :dvergr.agent.experiment.funding/no-source
    (op-error! (ex-message e) ::no-source 400 (dissoc (ex-data e) :type))
    :dvergr.agent.experiment.funding/invalid-amount
    (op-error! (ex-message e) ::invalid-amount 400 (dissoc (ex-data e) :type))
    :dvergr.agent.experiment.funding/unboundable
    (op-error! (ex-message e) ::unboundable 400
               {:candidates (into {} (map (fn [[c why]] [(name c) (update-vals why name)])) (:candidates (ex-data e)))})
    :dvergr.resource/invalid-source
    (op-error! (ex-message e) ::invalid-source 400 {:source (str (:source (ex-data e)))})
    (throw e)))

(def ^:private WorkflowArgs
  [:map [:room Room]
   [:task [:string {:description "what the agent should do"}]]
   [:attempts {:optional true} [:int {:min 1 :max 8 :description "attempts per model (default 1)"}]]
   [:models {:optional true} [:vector {:description "model ids or aliases (default: the configured default)"} :string]]
   [:budget-dollars {:optional true} (budget-dollars "budget per attempt in USD: its grant, which it cannot exceed (default: sized to the work, its bound on model calls times one worst-case call, at least 2.00)")]
   [:source {:optional true} Source]
   [:amount-dollars {:optional true} (amount-dollars)]
   [:profile {:optional true} [:enum {:description "developer = may edit files; worker = read-only (default)"} "developer" "worker"]]
   [:timeout-ms {:optional true} [:int {:description "per attempt (default 10 minutes)"}]]
   [:parallelism {:optional true} [:int {:min 1 :max 8 :description "attempts running at once (default 4)"}]]])

(defn- wallet-data
  "A room's (or one Run's) conserved resources as plain data."
  [room run-id]
  (let [bal (try (if run-id
                   (resource/run-balance room run-id)
                   (resource/balance room))
                 (catch Throwable e {::unavailable (ex-message e)}))]
    (if-let [why (::unavailable bal)]
      {:available false :reason why}
      {:available true
       :resources (into (sorted-map)
                        (map (fn [[k v]] [(str k) (if (number? v) (double v) v)]))
                        bal)})))

(defn- source-account-data
  "A funding source of `room` (`statement/account`: `:development`, or a
   pool's id) as plain data, amounts in dollars: what it holds, the top-ups
   that paid into it, and what each Run funded from it took and gave back."
  [room source]
  (let [usd #(double (/ % 1000000M))]
    (if-let [s (statement/account room source)]
      {:available true
       :account (str (:account s))
       :source (name (:source s))
       :dollars (usd (:balance s))
       :paid-in (usd (:paid-in s))
       :granted (usd (:granted s))
       :returned (usd (:returned s))
       :other (update-vals (:other s) usd)
       :top-ups (mapv (fn [t] {:id (str (:id t)) :who (:who t) :why (:why t) :at (:at t)
                               :dollars (usd (:microdollars t))})
                      (:top-ups s))
       :runs (mapv (fn [r] {:run (str (:run r)) :granted (usd (:granted r)) :returned (usd (:returned r))})
                   (:runs s))}
      {:available false :reason "The room's store keeps no ledger"})))

(defn- development-account-data
  "A room's development account (`source-account-data`)."
  [room]
  (try (source-account-data room :development)
       (catch Throwable e {:available false :reason (ex-message e)})))

(defn- top-up!
  "Pay `top-up` (`{:dollars :who :why :id?}`) into room `r`'s development
   account (`resource/pay-in!`): the one way money enters a room's ledger.
   The top-up and the account as plain data."
  [r {:keys [dollars who why id]}]
  (let [tid (when id
              (or (uuid-arg id)
                  (op-error! "A top-up's `id` is a uuid" ::invalid-top-up 400 {:id id})))
        receipt (try (resource/pay-in! r (cond-> {:microdollars (funding/microdollars dollars)
                                                  :who who :why why}
                                           tid (assoc :id tid)))
                     (catch clojure.lang.ExceptionInfo e
                       (case (:type (ex-data e))
                         (:dvergr.resource/invalid-top-up :dvergr.resource/top-ups-unsupported
                                                          :dvergr.resource/resource-store-unavailable)
                         (op-error! (ex-message e) ::invalid-top-up 400 {})
                         :kontor.resource/idempotency-conflict
                         (op-error! "This `id` names another top-up" ::top-up-conflict 409 {:id id})
                         (throw e))))]
    (log/info ::top-up "Money was paid into a room's development account"
              {:room (id->str (:id r)) :dollars dollars :who who :why why
               :id (str (:id receipt)) :status (:status receipt)
               :principal (some-> *principal* :principal/id str)})
    {:room (id->str (:id r))
     :top-up {:id (str (:id receipt)) :dollars dollars :who who :why why
              ;; a replay of the same id paid in nothing new
              :status (name (:status receipt))}
     :development (development-account-data r)}))

(defn- run-spend-data
  "Run `run-id`'s statement (`statement/subtree`) as plain data, amounts in
   dollars."
  [room run-id]
  (let [usd #(some-> % (/ 1000000M) double)
        totals (fn [t] (when t
                         (-> (into {} (map (fn [[k v]] [k (if (#{:calls :refused :tokens} k) v (usd v))])) t))))
        child (fn child [c]
                (cond-> {:run (str (:run c)) :role (some-> (:role c) name) :status (some-> (:status c) name)
                         :granted (usd (:granted c)) :charged (usd (:charged c)) :left (usd (:left c))
                         :totals (totals (:totals c))}
                  (pos? (or (:unpaid c) 0M)) (assoc :unpaid (usd (:unpaid c)))
                  (seq (:children c)) (assoc :children (mapv child (:children c)))))
        s (try (statement/subtree room run-id)
               (catch Throwable e {::unavailable (ex-message e)}))]
    (cond
      ;; `:no-wallet`: read, and there is none (the Run took no money); an
      ;; unavailable statement without it could not be read
      (nil? s) {:available false :no-wallet true
                :reason "the Run has no wallet on this room's ledger, and no Run under it has one"}
      (::unavailable s) {:available false :reason (::unavailable s)}
      :else
      (cond-> {:available true
               :run (str run-id)
               :granted (usd (:granted s))
               :left (usd (:left s))
               :returned (usd (:returned s))
               :calls (mapv (fn [c]
                              (cond-> {:ordinal (:ordinal c)
                                       :model (:model c)
                                       :tokens (:tokens c)
                                       :basis (some-> (:basis c) name)
                                       :outcome (name (:outcome c))
                                       :reserved (usd (:reserved c))
                                       :settled (usd (:settled c))
                                       :released (usd (:released c))
                                       :forfeited (usd (:forfeited c))}
                                (and (:charged-model c) (not= (:charged-model c) (:model c)))
                                (assoc :priced-as (:charged-model c))
                                (pos? (or (:outstanding c) 0M)) (assoc :outstanding (usd (:outstanding c)))
                                (:excess c) (assoc :excess (usd (:excess c)))
                                (pos? (or (:unpaid c) 0M)) (assoc :unpaid (usd (:unpaid c)))))
                            (:calls s))
               ;; the calls its wallet did not cover: refused before they
               ;; were sent
               :refused (mapv (fn [c] (cond-> {:model (:model c)}
                                        (:bound c) (assoc :bound (usd (:bound c)))
                                        (:at c) (assoc :at (str (.toInstant ^java.util.Date (:at c))))))
                              (:refused s))
               :totals (totals (:totals s))
               :charged (usd (:subtree-charged s))
               ;; the part of it at a subscription's list price: not billed
               :charged-list (usd (:subtree-charged-list s))
               :children (mapv child (:children s))}
        ;; cost reported beyond what the wallets held: nothing paid it
        (pos? (or (:subtree-unpaid s) 0M)) (assoc :unpaid (usd (:subtree-unpaid s)))
        (seq (:draws s)) (assoc :drawn (usd (:drawn s))
                                :draws (mapv (fn [d] {:from (str (:from d)) :dollars (usd (:microdollars d))})
                                             (:draws s)))
        (:by-role s) (assoc :by-role (into {} (map (fn [[role v]]
                                                     [(name role) (usd (get v resource/microdollars 0M))]))
                                           (:by-role s)))
        (:by-role-error s) (assoc :by-role-error (:by-role-error s))))))

(declare workflow-result)

(defn- workflow-rows
  "The attempts of the workflow job `job-id` as `workflow-result` rows, from
   the store: the job Run's children, each with its certified Attempt, its
   world and, while the world is open, its review."
  [room job-id]
  (let [children (->> (run/runs room {:root-run-id job-id :limit 1000})
                      (filter #(= job-id (:run/parent %)))
                      (sort-by #(some-> ^java.util.Date (:run/started-at %) .getTime)))]
    (vec (for [c children
               :let [a (attempts/attempt room (:run/id c))]
               :when a
               :let [world (:run/world c)]]
           {:attempt a
            :world world
            :review (when (and world (rreg/lookup world))
                      (workflow/review world))}))))

(def ^:private job-plan-cap
  "How many benchmark jobs' plans this process keeps (`job-plans`)."
  256)

(defonce ^:private job-plans
  ;; job id -> {:experiment :cells} of a `catalog/benchmark` job: the
  ;; ExperimentDef content id it runs, what names its Scorecard when every
  ;; cell resumed (no child Run to read it from), and how many cells it has
  ;; (candidates × cases × repetitions), the total its progress counts
  ;; towards. Process-local, read after the job is over too (its last poll),
  ;; so kept for the latest `job-plan-cap` jobs: an older job reads as after
  ;; a restart (its child Runs name the experiment, its progress has no
  ;; total).
  (atom {:plans {} :order clojure.lang.PersistentQueue/EMPTY}))

(defn- remember-job-plan! [id plan]
  (swap! job-plans (fn [{:keys [plans order]}]
                     (let [order (conj order id)]
                       (if (> (count order) job-plan-cap)
                         {:plans (assoc (dissoc plans (peek order)) id plan) :order (pop order)}
                         {:plans (assoc plans id plan) :order order}))))
  nil)

(defn- job-plan [id]
  (get-in @job-plans [:plans id]))

(defn- job-progress
  "How far an experiment job is, for a poll to show: cells with a verdict of
   the total, faults so far, and the phase (`running`, or
   `settling` while its worlds are archived after the last cell, `done`)."
  [daemon {:keys [id kind room-value status settled?]}]
  (when-let [exp (and (= :experiment kind) room-value (:experiment (job-plan id)))]
    (let [p (experiment/progress room-value)
          cands (:candidates (some #(when (= exp (:experiment/content-id %)) %) (:experiments p)))
          total (:cells (job-plan id))
          verdicts (reduce + 0 (map :verdicts cands))]
      (cond-> {:cells-done (cond-> verdicts total (min total))
               :faults (reduce + 0 (map :faults cands))
               :phase (cond (= :running status) "running"
                            (false? settled?) "settling"
                            :else "done")}
        total (assoc :cells-total total)))))

(defn- job-result
  "What a finished job produced, read from its room's store."
  [daemon {:keys [id kind room-value status]}]
  (when (and room-value (= :completed status))
    (case kind
      :workflow
      (let [rows (workflow-rows room-value id)]
        (workflow-result daemon room-value
                         (get-in (first rows) [:attempt :attempt/environment :environment/task])
                         rows))
      :experiment
                ;; The Scorecard of this job's experiment: a room may keep several.
      (let [cells (->> (run/runs room-value {:root-run-id id :limit 1000})
                       (filter #(= id (:run/parent %))))
            exps (or (some-> (:experiment (job-plan id)) hash-set)
                     (->> cells
                          (keep #(attempts/attempt room-value (:run/id %)))
                          (keep #(get-in % [:attempt/receipt :attempt/metrics :experiment-content-id]))
                          set))
                      ;; A cell whose world setup failed has a failed Run and
                      ;; no Attempt, so no progress row: without these the
                      ;; job reads as completed with nothing to show.
            failed (->> cells
                        (filter #(= :failed (:run/status %)))
                        (remove #(attempts/attempt room-value (:run/id %)))
                        (mapv (fn [r] (cond-> {:run (id->str (:run/id r)) :error (:run/error r)}
                                        (:run/reason r) (assoc :reason (name (:run/reason r)))))))
            outcome (some-> (job-plan id) :outcome deref)
            sc (if outcome
                 (when-let [sc-id (:scorecard outcome)]
                   (experiment/scorecard room-value sc-id))
                 (some #(first (experiment/scorecards room-value {:experiment-content-id % :limit 1}))
                       exps))]
        (cond-> {:room (id->str (:id room-value))}
                    ;; its ExperimentDef (one per job) and Scorecard: what
                    ;; experiment_report and scorecard_detail take
          outcome (assoc :failed-cells (:failed-cells outcome))
          ;; cells its funding did not cover: they did not run; a later
          ;; benchmark with the same name runs them once the source holds
          ;; enough (wallet_topup) or the amount is larger
          (:unfunded outcome) (assoc :unfunded (:unfunded outcome))
          (= 1 (count exps)) (assoc :experiment (str (first exps)))
          sc (assoc :summary (:scorecard/summary sc)
                    :scorecard (str (:scorecard/content-id sc)))
          (nil? sc) (assoc :incomplete (experiment/progress room-value))
          (seq failed) (assoc :failed-runs failed)))
      nil)))

(defn- refused-reason
  "The reason an experiment job records when cells did not run: not admitted
   (`:refused`), or not covered by its funding (`:unfunded`)."
  [result]
  (cond (:refused result) :refused
        (:unfunded result) :unfunded))

(defn- job-data
  "A job as plain data; `result?` adds what it produced once completed."
  ([daemon job] (job-data daemon job false))
  ([daemon job result?]
   (cond-> {:id (str (:id job))
            :kind (some-> (:kind job) name)
            :room (id->str (:room job))
            :status (some-> (:status job) name)
            :started-at (:started-at job)
            :finished-at (:finished-at job)}
     (:error job) (assoc :error (:error job))
     (:reason job) (assoc :reason (name (:reason job)))
     (contains? job :settled?) (assoc :settled (:settled? job))
     result? (assoc :result (job-result daemon job)))))

(defn- start-workflow-job
  "Start `opts` (a `workflow/start` option map) on room `r` as a job, a Run
   whose children are the attempts; the job data a client polls. Attempts
   that are granted money need a funding source and an amount: without them
   no job starts."
  [daemon r op opts]
  (let [principal *principal*
        finish (promise)
        funding (promise)]
    ;; validated before the job Run exists: the same call the job makes
    (try (workflow/start r (assoc opts :daemon daemon :principal principal :validate-only? true :job? true))
         (catch clojure.lang.ExceptionInfo e (funding-error! e)))
    (-> (jobs/start! r (job-opts {:kind :workflow})
                     (fn [job-id]
                       (let [{:keys [task] :as started}
                             (try (workflow/start r (assoc opts :parent-run job-id
                                                           :daemon daemon :principal principal))
                                  (catch Throwable t (deliver funding nil) (throw t)))]
                         (deliver finish (:finish started))
                         (deliver funding (:funding started))
                         task))
                     ;; the job Run is the attempts' wallet: it closes when
                     ;; the job ends, and what is left returns to the Room
                     :before-finish (fn [id _ _] (funding/close! r id))
                             ;; The attempts' files, committed in their worlds.
                     :finish #(@finish %))
        (->> (job-data daemon))
        (assoc :op op :task (:task opts) :poll-after-ms 10000)
        ;; what the attempts may cost at most (their grants), in dollars;
        ;; run_spend {room, run: <job>} is the statement
        (as-> started (if-let [f (deref funding 5000 nil)] (assoc started :funding f) started)))))

;; ---- operation ids: an op that starts a job, named by its caller ----

(defn- global-room
  "The home's own room: it keeps the operations that create their room."
  [daemon]
  (resolve-room daemon (or (:global-room-slug (:config daemon)) "boardroom")))

(defn- fixture-operation
  "Where an op that creates the room its job runs in records its operation:
   the home's room, the job in the new room, named after the job's Run
   `run-id` so that the record names it before it exists."
  [daemon workflow run-id]
  (let [slug (str "bench-" (slugify workflow) "-" (subs (str run-id) 0 8))]
    {:room (global-room daemon) :run-room (keyword slug) :fixture-slug slug}))

(def ^:private operation-error-status
  {::operation/op-conflict 409 ::operation/op-failed 409 ::operation/invalid-op-id 400
   ::operation/operations-unsupported 400})

(defn- run-operation
  "Op `op` under its caller's operation id (`dvergr.room.operation`): its
   impl runs once per id, in the room `operation-of` names (`{:room
   :run-room :fixture-slug}`, given the args and the job's Run id); a repeat
   answers with the job the first call started (`:repeated true`), as
   job_status does."
  [daemon op operation-of args impl]
  (let [run-id (random-uuid)
        id (:op-id args)
        args (dissoc args :op-id)
        {:keys [room run-room fixture-slug]} (operation-of daemon args run-id)]
    (when-not room
      (op-error! "No room keeps this operation's record" ::no-room 404 {:op op}))
    (try
      (operation/admit!
       room {:id (operation/op-id id) :kind op :run? true :run run-id :run-room run-room
             :args {:args args :principal (some-> *principal* :principal/id pr-str)}
             ;; who may read the record: who may read its job, owned as
             ;; `job-opts` owns it
             :authz (operation/job-authz run-id (or run-room (:id room))
                                         (let [p *principal*]
                                           (if (and p (not (principal/local? p))) (principal/actor p) :dvergr)))}
       (fn [record]
         (binding [*operation* (assoc record :fixture-slug fixture-slug)]
           (assoc (impl daemon args) :op-id (str (:operation/id record)))))
       ;; the job at the end of its resume chain, as op_status reads it
       :observe (fn [{:keys [id run resumed-as status]}]
                  (let [job-id (or resumed-as run)]
                    (assoc (or (some->> (jobs/status job-id) (job-data daemon))
                               {:id (str job-id) :status (name status)})
                           :op (subs (str op) 1) :op-id (str id) :op-status (name status)
                           :repeated true))))
      (catch clojure.lang.ExceptionInfo e
        (if-let [status (operation-error-status (:type (ex-data e)))]
          (throw (ex-info (ex-message e) (assoc (ex-data e) ::status status) e))
          (throw e))))))

(defn- readable-operation
  "Operation view `v` when the calling principal may read it, as its record
   says at admission (`:authz`, `dvergr.room.operation`): an operation that
   started a job is read as the job is, by its recorded owner and room, also
   before or without the job; a host operation without one by who may
   administer the home. nil otherwise, and for a record that says nothing."
  [daemon v]
  (let [p *principal*
        {:keys [resolved] :as authz} (:authz v)]
    (cond
      (or (nil? p) (principal/local? p)) v
      (nil? authz) nil
      :else
      (let [room (when-let [x (:room resolved)]
                   (some-> (try (resolve-room daemon x) (catch Exception _ nil)) :id id->str))]
        (when (:allow? (principal/decide daemon p
                                         (cond-> (assoc authz :op :op/status)
                                           room (assoc-in [:resolved :room] room))))
          v)))))

(defn- workflow-result
  "A workflow's rows as the data every binding shows: the attempts with their
   worlds, reviews and grounds, the pairs that read the same external sources
   (`:shared-sources`, indexing `:attempts`), the per-model table, and the room's wallet after."
  [daemon room task rows]
  (let [effect-evidence (mapv #(grounds/attempt-effects room (:attempt %)) rows)
        gs (mapv (fn [{:keys [status receipts]}]
                   (when (= :complete status) (grounds/grounds receipts)))
                 effect-evidence)
        attempts (mapv (fn [{:keys [attempt world review]} g {:keys [status]}]
                         (assoc (attempt-data attempt)
                                :world (id->str world)
                                :review review
                                :grounds-status (name status)
                                :grounds (some-> g grounds/summary)))
                       rows gs effect-evidence)
        shared (grounds/shared-sources gs)]
    {:task task
     :attempts attempts
     ;; Attempts that read the same external sources: their agreement is one
     ;; source counted twice, not independent confirmation.
     :shared-sources shared
     :by-model
     (->> attempts
          (group-by :model)
          (mapv (fn [[model xs]]
                  (let [measured (spend/measurements (map :spend xs))
                        md (:microdollars measured)
                        verdicts (filter :verdict? xs)
                        ok (count (filter #(= 1.0 (:reward %)) verdicts))
                        rewards (keep :reward verdicts)]
                    {:model model :attempts (count xs) :completed ok
                     :verdicts (count verdicts) :faults (- (count xs) (count verdicts))
                     :mean-reward (when (seq rewards)
                                    (/ (Math/round (* 1000 (/ (reduce + rewards) (count rewards)))) 1000.0))
                     :microdollars md
                     :priced? (:priced? measured)
                     :unpriced-attempts (:unpriced-attempts measured)
                     :microdollars-per-completion (when (and (some? md) (pos? ok)) (quot md ok))})))
          (sort-by (juxt #(- (or (:mean-reward %) 0)) #(- (:completed %)) #(or (:microdollars %) Long/MAX_VALUE)))
          vec)
     :wallet (wallet-data room nil)
     :adopt (str "room_merge {room: <world>, expect-state: <review.state>} adopts one attempt; "
                 "room_discard {room: <world>} drops one")}))
(def ^:private AgentId [:string {:description "agent id"}])

;; ============================================================================
;; Authorization: what each op acts on
;; ============================================================================
;;
;; Every op declares what it acts on, `:authz {:action :resource}`, so a host's
;; authorizer (`dvergr.principal`) can decide per call without knowing the op:
;;   :action   — :read | :write | :merge | :admin, or a fn of the args to one
;;   :resource — (fn [args] -> [:room room] | [:agent id] | [:job id] | [:global])
;;   :also     — optional (fn [daemon args] -> [[action resource] …]): further
;;               checks (a merge writes the fork's parent too)
;;   :filter   — optional (fn [visible? result] -> result): drop what the caller
;;               may not read from a listing; `visible?` takes a resource
;; An op whose schema has `:room` may leave it out: it acts on that room
;; (`[:global]` when the room is optional and absent), as its `:kind` says
;; (`authz-decl`). Every other op declares it; `dvergr.principal-test` checks both.

(defn- on-room [{:keys [room]}] [:room room])
(defn- on-global [_] [:global])
(defn- on-agent [{:keys [id]}] [:agent id])
(defn- on-job [{:keys [job]}] [:job job])

(defn- by-profile
  "A Run with the developer profile edits files and runs a shell: the room's
   whole capability, so `:admin`; a worker's is a `:write`."
  [{:keys [profile]}]
  (if (= "developer" profile) :admin :write))

(defn- using-agent
  "An `:also`: the agent `k` names is put to work (its budget, its tools)."
  [k]
  (fn [_ args] (when-let [a (get args k)] [[:write [:agent a]]])))

(defn- visible
  "A `:filter`: the rows of a listing the caller may read, each the resource
   `(kind (get row k))`."
  [kind k]
  (fn [visible? rows] (filterv #(visible? [kind (get % k)]) rows)))

;; ============================================================================
;; The specification
;; ============================================================================

(def specification
  {;; ---- reads (resources) ----
   :room/list
   {:doc "List all rooms (id, title, participants)."
    :authz {:action :read :resource on-global :filter (visible :room :id)}
    :kind :read
    :schema [:map]
    :impl (fn [daemon _] (mapv room-data (rreg/list-rooms)))}

   :room/messages
   {:doc "Recent messages in a room — the conversation history."
    :kind :read
    :schema [:map [:room Room]
             [:limit {:optional true} [:int {:description "max messages (default 50)"}]]]
    :impl (fn [daemon {:keys [room limit]}]
            (when-let [r (resolve-room daemon room)]
              (mapv msg-data (d/messages r {:limit (or limit 50)}))))}

   ;; ---- the evaluation read model ----
   :run/list
   {:doc "Durable Runs of a room, newest first: status, settlement, actor, lineage."
    :kind :read
    :schema [:map [:room Room]
             [:limit {:optional true} [:int {:description "max runs (default 50)"}]]
             [:status {:optional true} [:string {:description "running | completed | failed | cancelled"}]]
             [:root {:optional true} [:string {:description "a root run id: that Run and its descendants"}]]]
    :impl (fn [daemon {:keys [room limit status root]}]
            (when-let [r (resolve-room daemon room)]
              (mapv run-data
                    (run/runs r (cond-> {:limit (or limit 50)}
                                  status (assoc :status (keyword status))
                                  root (assoc :root-run-id (uuid-arg root)))))))}

   :run/detail
   {:doc "One durable Run: status, settlement, error, world, timestamps."
    :authz {:action :read} ; `id` is looked up in `room` only
    :kind :read
    :schema [:map [:room Room] [:id [:string {:description "run id"}]]]
    :impl (fn [daemon {:keys [room id]}]
            (when-let [r (resolve-room daemon room)]
              (run-data (run/run r (uuid-arg id)))))}

   :run/resume
   {:doc (str "Continue a stopped Run (failed, also when its process stopped, or cancelled) from "
              "the checkpoint of its last turn gap (run_detail's resumable-from-step): a new Run, "
              "caused by it, whose stores start at the states the checkpoint recorded and whose "
              "conversation starts where the old one was. A Run that was resumed before is "
              "followed to its last successor, which is resumed. Funding: the old Run's wallet "
              "returned what was left to its source when it ended; the new Run is granted that "
              "amount from the same source again, if the source still has it. A Run is resumed "
              "once. The step it stopped in is redone: if that step had posted, committed or run "
              "a shell command, check its effects first.")
    :authz {:action :admin}
    :kind :write
    :schema [:map [:room Room] [:run [:string {:description "the stopped Run's id"}]]]
    :impl (fn [daemon {:keys [room run]}]
            (when-let [r (resolve-room daemon room)]
              (let [id (program/run-id (program/resume! r r (uuid-arg run)))]
                ;; the Run it continues: the last of the chain
                {:run (str id) :resumes (some-> (run/run r id) :run/resumes str)})))}

   :room/wallet
   {:doc (str "Conserved resources of a room's wallet, or of one Run's wallet: what is left to spend. For a "
              "room also its `development` account, the statement of the funding source \"development\": "
              "what it holds in dollars, the top-ups that paid money into the room's ledger (each with who "
              "paid it in and why), and per Run funded from it what the Run took (`granted`) and gave back "
              "(`returned`); run_spend of that Run says what it did with the rest. `source` (a pool's id) "
              "adds the same statement of that pool as `source-account`.")
    :kind :read
    :authz {:action :read} ; `source` is an account of `room`'s ledger only
    :schema [:map [:room Room]
             [:run {:optional true} [:string {:description "a run id: that Run's wallet"}]]
             [:source {:optional true} [:string {:description "a funding source: \"development\" or a pool's id"}]]]
    :impl (fn [daemon {:keys [room run source]}]
            (when-let [r (resolve-room daemon room)]
              (cond-> (wallet-data r (some-> run uuid-arg))
                (nil? run) (assoc :development (development-account-data r))
                source (assoc :source-account
                              (try (source-account-data r source)
                                   (catch clojure.lang.ExceptionInfo e (funding-error! e)))))))}

   :wallet/topup
   {:doc (str "Pay money into a room's development account: the one way money enters a room's ledger. "
              "dvergr creates none by itself: a job (catalog_benchmark, workflow_start) names a `source` "
              "and an amount, and what it does not spend returns to the source. A top-up is a ledger "
              "entry naming who paid it in (`who`) and why (`why`); room_wallet lists them. With `id` "
              "(a uuid the caller keeps, e.g. of the posting in its own books) a repeated call pays in "
              "once. An operator's act: it needs host-wide admin rights.")
    ;; it acts on the room, and it creates money: the host's operator only
    :authz {:action :admin :also (fn [_ _] [[:admin [:global]]])}
    :kind :write
    :schema [:map [:room Room]
             [:dollars (budget-dollars "how much to pay in, in USD")]
             [:who [:string {:min 1 :description "who pays it in: a person, or the account in the caller's own books"}]]
             [:why [:string {:min 1 :description "what it is for"}]]
             [:id {:optional true} [:string {:description "a uuid that names this top-up: the same id pays in once"}]]]
    :impl (fn [daemon {:keys [room] :as args}]
            (when-let [r (resolve-room daemon room)]
              (top-up! r args)))}

   :run/spend
   {:doc (str "A Run's statement, from the room's ledger, in dollars: what its wallet was granted, "
              "its funding chain draws, and one entry per model call it "
              "paid, in order: model, tokens (input including cached, output), price basis (`billed`: the "
              "model's own prices; `list`: a subscription's list price), and what the call reserved, "
              "settled (the answer's cost), released (returned unused) and forfeited (a call whose outcome "
              "is unknown keeps its whole reservation). `refused` lists the calls the wallet did not cover: "
              "refused before they were sent, they cost nothing. `totals` sums them; `charged` is what the "
              "Run cost, `charged_list` the part of it at a subscription's list price (not billed), and "
              "`unpaid` (when there is any) the cost a call reported beyond the grant it had reserved. "
              "`children` are the Runs under it with their totals (an experiment job's cells), `by_role` "
              "the spend of the whole subtree by role. An experiment's job Run shows the experiment: its "
              "wallet, its judge's Runs, its cells. `available: false` with `no_wallet: true` says the Run "
              "has no wallet (it took no money); without it the statement could not be read.")
    :kind :read
    :schema [:map [:room Room] [:run [:string {:description "a run id (a cell's Run, or an experiment job)"}]]]
    :impl (fn [daemon {:keys [room run]}]
            (when-let [r (resolve-room daemon room)]
              (run-spend-data r (uuid-arg run))))}

   :experiment/progress
   {:doc (str "What the experiments in a room have done so far, from its store: per experiment and "
              "candidate the certified cells, verdicts, faults, mean reward, spend and failure causes, "
              "and the Runs still running. The same while it runs and after. Cells count with the "
              "inputs their candidate has now (system prompt, tools, resolved model): `inputs` says "
              "how many cells ran again because they changed, how many await a re-run, and how many "
              "earlier Attempts are superseded.")
    :kind :read
    :schema [:map [:room Room]]
    :impl (fn [daemon {:keys [room]}]
            (when-let [r (resolve-room daemon room)]
              (experiment/progress r)))}

   :experiment/report
   {:doc (str "The report of an experiment kept in a room, as Markdown: per candidate how often it "
              "passed (95% interval), mean reward, cost per attempt and per pass at list price, tokens "
              "and time; which checks fail; for a case pack, which cases could not grade an answer. "
              "From the room's store: the Scorecard `scorecard`, else the newest of the ExperimentDef "
              "`experiment`, else the room's newest made with the candidates' current inputs (a "
              "Scorecard whose cells ran again because their system prompt, tools or resolved model "
              "changed is superseded); without one, what it has certified so far, and `inputs`: how "
              "many cells ran again or await a re-run for that reason. "
              "Paired comparisons: every pair of candidates (or each against `baseline`; beyond five "
              "candidates each against the best) on the cases both have a verdict for, with the exact "
              "McNemar p (Holm-adjusted) and a verdict; also as data in `paired`.")
    :authz {:action :read} ; `experiment`/`scorecard` are looked up in `room` only
    :kind :read
    :schema [:map [:room Room]
             [:scorecard {:optional true} [:string {:description "scorecard content id"}]]
             [:experiment {:optional true} [:string {:description "ExperimentDef content id"}]]
             [:baseline {:optional true} [:string {:description "candidate to compare every other one against (default: every pair, beyond five candidates each against the best)"}]]
             [:title {:optional true} :string]]
    :impl (fn [daemon {:keys [room scorecard experiment title baseline]}]
            (let [r (or (resolve-room daemon room)
                        (op-error! (str "No room " room) ::no-room 404 {:room room}))]
              (report/room-report r {:scorecard (some-> scorecard uuid-arg)
                                     :experiment (some-> experiment uuid-arg)
                                     :baseline baseline
                                     :title title})))}

   :catalog/list
   {:doc (str "Workflows that come with their own checker and benchmark set; run one with catalog_start. "
              "With `room`, also the workflows defined in that room (workflows/<name>/ in its "
              "repository; benchmark one as \"<room>/<name>\").")
    :kind :read
    :schema [:map [:room {:optional true} Room]]
    :impl (fn [daemon {:keys [room]}]
            (into (mapv catalog/describe (vals catalog/workflows))
                  (when room
                    (if-let [{:keys [db target-stamp]}
                             (configured-room-file-binding daemon *principal* :list
                                                           {:room room :path "/workflows"})]
                      (try (immutable-catalog/list-in db room target-stamp)
                           (catch InterruptedException error
                             (.interrupt (Thread/currentThread))
                             (file-read-error! :unavailable error))
                           (catch Throwable error (file-read-error! :unavailable error)))
                      (when-let [r (resolve-room daemon room)]
                        (for [n (room-wf/list-bundles r)
                              :let [b (try (room-wf/read-bundle r n) (catch Exception _ nil))]]
                          (cond-> {:id (str (:slug r) "/" n) :room (:slug r)}
                            b (merge (select-keys (:definition b) [:title :doc :params :profile])
                                     {:bundle (str (:id b)) :verifier (name (room-wf/tier b))})
                            (nil? b) (assoc :problems ["not well formed; see catalog_check"]))))))))}

   :catalog/calibrate
   {:doc (str "Calibrate a workflow bundle's checker (calibration.edn: a reference answer and "
              "damaged variants, each naming the checks it damages): the reference must pass every "
              "check and score highest, each variant must lose what it damaged. What catalog_promote "
              "requires.")
    :kind :read
    :schema [:map [:room Room] [:name :string]]
    :impl (fn [daemon {:keys [room name]}]
            (when-let [r (resolve-room daemon room)]
              (room-wf/calibrate (room-wf/read-bundle r name))))}

   :catalog/promote
   {:doc (str "Promote a room's workflow bundle on this host: it is calibrated now and, when "
              "calibration holds, its verifier is trusted as :room (not :ad-hoc) on every Attempt "
              "and Scorecard from then on. A changed bundle is new and must be promoted again.")
    :authz {:action :admin :resource on-global} ; a verifier trusted host-wide
    :kind :write
    :schema [:map [:room Room] [:name :string]]
    :impl (fn [daemon {:keys [room name]}]
            (when-let [r (resolve-room daemon room)]
              (room-wf/promote! (room-wf/read-bundle r name) (:slug r))))}

   :catalog/export
   {:doc (str "A room's workflow bundle to take elsewhere: {manifest, files}, the files by path "
              "and a manifest with the bundle's content id, the dvergr version and its calibration "
              "here. Install it with catalog_import on another dvergr, or run it from a directory "
              "with `clojure -M -m dvergr.catalog.room-run <dir> --models …`. Trust does not "
              "travel: the receiving host promotes it itself.")
    :kind :read
    :schema [:map [:room Room] [:name :string]]
    :impl (fn [daemon {:keys [room name]}]
            (when-let [r (resolve-room daemon room)]
              (room-wf/export r name)))}

   :catalog/import
   {:doc (str "Install a workflow export ({manifest, files}, from catalog_export) in a room as "
              "workflows/<as or its name>/, committed; refused when the files are not the bundle the "
              "manifest names. Its verifier is ad hoc here until promoted.")
    :authz {:action :write}
    :kind :write
    :schema [:map [:room Room]
             [:export [:map [:manifest :map] [:files [:map-of :string :string]]]]
             [:as {:optional true} :string]]
    :impl (fn [daemon {:keys [room export as]}]
            (when-let [r (resolve-room daemon room)]
              (let [export (update export :manifest #(update-keys % keyword))
                    b (room-wf/import! r export as)]
                {:imported (str (:slug r) "/" (:name b)) :bundle (str (:id b))
                 :verifier (name (room-wf/tier b))})))}

   :catalog/cases
   {:doc (str "Turn a table of historical cases in a room's workspace (CSV with , or ;, JSON lines, "
              "or EDN; e.g. /data/cases.csv) into a workflow bundle that benchmarks agents against "
              "the outcomes those cases had: workflows/<name>/, one case per certified row. `spec` "
              "names the columns: id (the case's), inputs (into the case's /docs/case.edn), "
              "attachments (text files beside the table), expected {column {rule exact|ci|number|set|"
              "date, tolerance, doc}} (what the answer must get right), and optionally title and "
              "task (else one describing the inputs is written). Either way the task ends with the "
              "answer contract: write /out/answer.edn, an EDN map from each expected column to its "
              "value; a supplied task need not say it. Certification keeps only the cases that can grade an answer and says why the "
              "others cannot (no or duplicate id, an outcome left empty, the same inputs with "
              "different outcomes, an outcome its rule cannot read); the result counts them. "
              "Then catalog_calibrate and catalog_benchmark the bundle as any other.")
    :authz {:action :write}
    :kind :write
    :schema [:map [:room Room] [:name :string]
             [:table [:string {:description "path of the table in the room's workspace"}]]
             [:spec [:map
                     [:id :string]
                     [:inputs [:vector :string]]
                     [:expected [:map-of :any :map]]
                     [:attachments {:optional true} [:vector :string]]
                     [:title {:optional true} :string]
                     [:task {:optional true} [:string {:description "what to do with a case; the answer contract (/out/answer.edn, the expected fields) is appended"}]]
                     [:doc {:optional true} :string]]]
             [:delimiter {:optional true} :string]]
    :impl (fn [daemon {:keys [room name table spec delimiter]}]
            (when-not (re-matches #"[a-z0-9][a-z0-9-]*" (str name))
              (throw (ex-info (str "A workflow name is lowercase letters, digits and dashes: " name) {:name name})))
            (when-let [r (resolve-room daemon room)]
              (let [table (if (str/starts-with? table "/") table (str "/" table))
                    dir (subs table 0 (str/last-index-of table "/"))
                    tree (catalog-ws/read-tree r (if (str/blank? dir) "/" dir))
                    text (or (get tree table)
                             (throw (ex-info (str "No table " table " in the room's workspace") {:table table})))
                    spec (-> spec
                             (assoc :name name)
                             (update :expected
                                     (fn [m] (into {} (for [[f rule] m]
                                                        [(clojure.core/name f)
                                                         (cond-> (update-keys rule keyword)
                                                           (:rule rule) (update :rule keyword)
                                                           (get rule "rule") (assoc :rule (keyword (get rule "rule"))))])))))
                    rows (casepack/table-rows text table {:delimiter (some-> delimiter first)})
                    {:keys [files certification]} (casepack/case-pack spec rows #(get tree (str dir "/" %)))]
                (when files
                  (catalog-ws/ensure-workspace! r)
                  (catalog-ws/seed! r (into {} (map (fn [[p t]] [(str "/workflows/" name "/" p) t])) files)))
                {:workflow (when files (str (:slug r) "/" name))
                 :cases (:cases certification)
                 :certified (:certified certification)
                 :by-reason (:by-reason certification)
                 :excluded (vec (take 25 (filter #(= :excluded (:status %)) (:verdicts certification))))})))}

   :catalog/deploy
   {:doc (str "Deploy a room's workflow: a schedule in the room gives the bundle's task (its "
              "params filled from `params`) to `agent`, a participant, on each fire, e.g. {every: "
              "\"week\", on: \"monday\", at: \"09:00\"}. Pick the agent from the workflow's "
              "Scorecard. The room's REPL lists and cancels it (dvergr.scheduler/list, cancel).")
    :authz {:action :write :also (using-agent :agent)}
    :kind :write
    :schema [:map [:room Room] [:name :string]
             [:agent [:string {:description "the agent (a participant of the room) that runs it"}]]
             [:every [:enum {:description "cadence"} "hour" "day" "week"]]
             [:at {:optional true} [:string {:description "wall-clock time, HH:MM"}]]
             [:on {:optional true} [:string {:description "day of the week, with every: week"}]]
             [:params {:optional true} [:map-of :keyword :any]]]
    :impl (fn [daemon {:keys [room name agent every at on params]}]
            (when-let [r (resolve-room daemon room)]
              (let [b (room-wf/read-bundle r name)
                    create! scheduler/create-schedule!
                    id (create! r {:agent-id (keyword agent)
                                   :task (room-wf/task b params)
                                   :schedule (cond-> {:every (keyword every)}
                                               at (assoc :at at)
                                               on (assoc :on (keyword on)))
                                   :description (str "workflow " name " (" (subs (str (:id b)) 0 8) ")")})]
                {:schedule (str id) :workflow (str (:slug r) "/" name) :bundle (str (:id b))
                 :agent agent})))}

   :catalog/freeze
   {:doc (str "Freeze a room's workflow into a stable benchmark: a new bundle (default "
              "<name>-frozen) whose web is the pages its live Attempts in this room fetched "
              "(web.edn), so every later attempt meets the same web and scores are comparable "
              "over time. Search is lexical over those pages. Calibrate and promote it like any "
              "bundle.")
    :authz {:action :write}
    :kind :write
    :schema [:map [:room Room] [:name :string]
             [:as {:optional true} [:string {:description "the frozen bundle's name (default <name>-frozen)"}]]]
    :impl (fn [daemon {:keys [room name as]}]
            (when-let [r (resolve-room daemon room)]
              (let [files (room-wf/bundle-files r name)
                    b (room-wf/bundle name files)
                    as (or as (str name "-frozen"))
                    atts (attempts/attempts r {:environment-id (keyword "room-workflow" name) :limit 200})
                    fetched (keep #(get-in % [:attempt/evidence :fetched]) atts)
                    pages (room-wf/frozen-pages fetched)
                    frozen (room-wf/freeze b files pages)]
                (catalog/seed! r (into {} (map (fn [[p t]] [(str "/workflows/" as "/" p) t])) frozen))
                (let [fb (room-wf/bundle as frozen)]
                  {:frozen (str (:slug r) "/" as) :bundle (str (:id fb))
                   :pages (count pages) :from-attempts (count fetched)}))))}

   :catalog/check
   {:doc (str "Check a workflow bundle in a room (workflows/<name>/: workflow.edn, checker.clj, "
              "gold.edn, fixtures/): its problems, or its content id, task and fixtures when it is "
              "well formed. With `answer` ({path text}, as an attempt would leave them under its "
              "captured directories), also the checker's verdict on it: how to test a checker "
              "before benchmarking with it.")
    :kind :read
    :schema [:map [:room Room] [:name :string]
             [:answer {:optional true} [:map-of :string :string]]]
    :impl (fn [daemon {:keys [room name answer]}]
            (when-let [r (resolve-room daemon room)]
              (let [files (room-wf/bundle-files r name)
                    problems (room-wf/check-files files)]
                (if (seq problems)
                  {:ok false :problems problems}
                  (let [b (room-wf/bundle name files)]
                    (cond-> {:ok true :bundle (str (:id b)) :title (get-in b [:definition :title])
                             :task (room-wf/task b {}) :fixtures (vec (keys (:fixtures b)))
                             :capture (get-in b [:definition :capture] ["/out"])}
                      answer (assoc :verdict
                                    (try (room-wf/run-checker (:checker b)
                                                              {:files answer :gold (:gold b)
                                                               :params (get-in b [:definition :params])})
                                         (catch Exception e {:error (ex-message e)})))))))))}

   :job/status
   {:doc (str "A job's status, and its result once completed. `wait-ms` (at most 25000, below "
              "common client call timeouts) waits that long for it to finish before answering. "
              "A benchmark job's status has `progress`: cells with a verdict of the total, faults, "
              "the phase.")
    :authz {:action :read :resource on-job}
    :kind :read
    :schema [:map [:job [:string {:description "job id"}]]
             [:wait-ms {:optional true} [:int {:min 0 :max 25000 :description "wait up to this long (default 0)"}]]]
    :impl (fn [daemon {:keys [job wait-ms]}]
            (or (some-> (jobs/status (uuid-arg job) (or wait-ms 0))
                        (#(let [p (job-progress daemon %)]
                            (cond-> (job-data daemon % true) p (assoc :progress p)))))
                (throw (ex-info (str "No job " job) {:type ::no-job}))))}

   :op/status
   {:doc (str "An operation you started with an `op-id` (catalog_benchmark, catalog_start): its "
              "status (running, waiting, completed, failed or cancelled; failed with reason orphaned when "
              "the process stopped before it ended) and the job it started. Ask after a call whose "
              "answer you did not get, before calling again. `room` is the room the call named; "
              "without one, the home's room that keeps the operations creating their room. Shown "
              "only to who may read its job.")
    :kind :read
    :schema [:map [:room {:optional true} Room]
             [:op-id [:string {:description "the operation id the call carried"}]]]
    :impl (fn [daemon {:keys [room op-id]}]
            (let [r (if room
                      (or (resolve-room daemon room) (op-error! (str "No room " room) ::no-room 404 {:room room}))
                      (global-room daemon))
                  id (try (operation/op-id op-id)
                          (catch clojure.lang.ExceptionInfo e
                            (op-error! (ex-message e) ::operation/invalid-op-id 400 {:op-id op-id})))]
              (if-let [{:keys [run run-room resumed-as] :as v} (some->> (operation/status r id)
                                                                        (readable-operation daemon))]
                (cond-> (-> v
                            (assoc :id (str id) :kind (subs (str (:kind v)) 1) :status (name (:status v))
                                   :room (id->str (:room v)))
                            (dissoc :run :run-room :resumed-as :authz))
                  run (assoc :job (str run))
                  run-room (assoc :job-room (id->str run-room))
                  resumed-as (assoc :resumed-as (str resumed-as))
                  (:reason v) (assoc :reason (name (:reason v))))
                (op-error! (str "No operation " op-id " in this room") ::no-operation 404 {:op-id op-id}))))}

   :job/list
   {:doc "Jobs, newest first (running and recently finished), optionally of one room; results omitted."
    :authz {:action :read :filter (visible :job :id)}
    :kind :read
    :schema [:map [:room {:optional true} Room]]
    :impl (fn [daemon {:keys [room]}]
            (let [r (when room (resolve-room daemon room))]
              (mapv #(job-data daemon %) (if r (jobs/jobs r) (jobs/jobs)))))}

   :attempt/list
   {:doc "Certified Attempts of a room, newest first — each a leaderboard row: agent, environment, reward, checks, the bill."
    :kind :read
    :schema [:map [:room Room]
             [:limit {:optional true} [:int {:description "max attempts (default 50)"}]]
             [:environment {:optional true} [:string {:description "environment id"}]]
             [:model {:optional true} [:string {:description "model id"}]]
             [:status {:optional true} [:string {:description "completed | failed | cancelled"}]]]
    :impl (fn [daemon {:keys [room limit environment model status]}]
            (when-let [r (resolve-room daemon room)]
              (mapv attempt-data
                    (attempts/attempts r (cond-> {:limit (or limit 50)}
                                           environment (assoc :environment-id (keyword environment))
                                           model (assoc :model model)
                                           status (assoc :status (keyword status)))))))}

   :review/list
   {:doc (str "Reviews of a room's retained worlds, newest first: the world, its checks (each passed "
              "or not, with evidence), the reviewer's verdict, and the decision: merged, escalated "
              "to a person, or discarded. `decision: escalated` lists what waits for a person; "
              "adopt such a world with room_merge {room: world, expect-state: state_token}.")
    :kind :read
    :schema [:map [:room Room]
             [:decision {:optional true} [:enum {:description "merged | escalated | discarded"} "merged" "escalated" "discarded"]]
             [:run {:optional true} [:string {:description "the work Run's id"}]]
             [:limit {:optional true} [:int {:description "max reviews (default 50)"}]]]
    :impl (fn [daemon {:keys [room decision run limit]}]
            (when-let [r (resolve-room daemon room)]
              (mapv (fn [rv]
                      (cond-> {:id (str (:review/id rv))
                               :world (:review/world rv)
                               :state_token (:review/state-token rv)
                               :decision (name (:review/decision rv))
                               :reasons (vec (:review/reasons rv))
                               :checks (mapv (fn [c] {:check (pr-str (:check c)) :passed (boolean (:pass? c))
                                                      :evidence (pr-str (:evidence c))})
                                             (:review/checks rv))
                               :reviewed_at (str (.toInstant ^java.util.Date (:review/reviewed-at rv)))}
                        (:review/effective-policy rv) (assoc :effective_policy (:review/effective-policy rv))
                        (:review/run-id rv) (assoc :run (str (:review/run-id rv)))
                        (:review/verdict rv) (assoc :verdict (update (:review/verdict rv) :review/verdict name))
                        (:review/spot-check? rv) (assoc :spot_check true)))
                    (review/reviews r (cond-> {:limit (or limit 50)}
                                        decision (assoc :decision (keyword decision))
                                        run (assoc :run-id (or (parse-uuid run) (throw (ex-info (str "Not a Run id: " run) {:run run})))))))))}

   :attempt/export
   {:doc (str "A room's certified Attempts as trajectories, training and analysis data: the task, "
              "the candidate and model, every model turn with its tool calls and results, the "
              "effects on the Attempt's world (receipts: kind, resource, decision, idempotency, "
              "digest) and the verdict (reward, checks, verifier trust, spend). Inline (at most "
              "`limit`, default 20), or with `file` written as JSON lines under the state root's "
              "exports/ directory. `min-reward` keeps only Attempts scoring at least that.")
    ;; A write: with `file` it creates or overwrites a file, so it must not be a
    ;; GET (the HTTP API routes reads as GETs, which a cross-site page can issue).
    :authz {:action :read
            ;; `file` writes under the host's state root
            :also (fn [_ args] (when (:file args) [[:admin [:global]]]))}
    :kind :write
    :schema [:map [:room Room]
             [:limit {:optional true} [:int {:min 1 :max 1000 :description "max attempts (default 20)"}]]
             [:environment {:optional true} [:string {:description "environment id"}]]
             [:min-reward {:optional true} [:double {:description "keep Attempts scoring at least this"}]]
             [:file {:optional true} [:re {:description "a file name under exports/, e.g. competitors.jsonl"}
                                      #"^[A-Za-z0-9][A-Za-z0-9._-]*\.jsonl$"]]]
    :impl (fn [daemon {:keys [room limit environment min-reward file]}]
            (when-let [r (resolve-room daemon room)]
              (let [ts (trajectory/trajectories
                        r (cond-> {:limit (or limit (if file 1000 20))}
                            environment (assoc :environment-id (keyword environment))
                            min-reward (assoc :min-reward min-reward)))]
                (if file
                  (let [path (paths/path (str "exports/" file))]
                    {:file path :count (trajectory/write-jsonl! path ts)})
                  ts))))}

   :attempt/detail
   {:doc "One certified Attempt with its evidence: transcript, calls, traces, result."
    :authz {:action :read} ; `id` is looked up in `room` only
    :kind :read
    :schema [:map [:room Room] [:id [:string {:description "attempt id"}]]]
    :impl (fn [daemon {:keys [room id]}]
            (when-let [r (resolve-room daemon room)]
              (attempt-data (some-> (:store r)
                                    (rstore/-load-attempt (rstore/conversation-id r) (uuid-arg id)))
                            {:full? true})))}

   :scorecard/list
   {:doc "Completed Scorecards of a room, newest first, each with its leaderboard (candidates ranked by reward, then cost per pass)."
    :authz {:action :read} ; `experiment`/`scorecard` are looked up in `room` only
    :kind :read
    :schema [:map [:room Room]
             [:limit {:optional true} [:int {:description "max scorecards (default 20)"}]]
             [:experiment {:optional true} [:string {:description "experiment id"}]]]
    :impl (fn [daemon {:keys [room limit experiment]}]
            (when-let [r (resolve-room daemon room)]
              (mapv scorecard-data
                    (experiment/scorecards r (cond-> {:limit (or limit 20)}
                                               experiment (assoc :experiment-id (keyword experiment)))))))}

   :scorecard/detail
   {:doc (str "One Scorecard with every cell (candidate x environment x repetition: reward, pass, spend), each "
              "candidate's pass rate per check, and every candidate against a baseline: probability of a "
              "higher / no-worse pass rate, paired reward difference, cost per pass saved. Where a judge model "
              "graded, each leaderboard row's `judge-spend` is what judging that candidate cost: the experiment's "
              "cost, in none of its `spend` or cost per pass. `paired`: the "
              "paired comparisons (each against `baseline`, else every pair, beyond five candidates each against the best): on the cases both have a verdict "
              "for, both passed / A only / B only / both failed, the exact McNemar p, Holm-adjusted, and a verdict.")
    :authz {:action :read} ; `id` is looked up in `room` only
    :kind :read
    :schema [:map [:room Room] [:id [:string {:description "scorecard content id"}]]
             [:baseline {:optional true} [:string {:description "candidate to compare the others against (default: the top of the leaderboard for `comparison`; for `paired` every pair, beyond five candidates each against the best)"}]]]
    :impl (fn [daemon {:keys [room id baseline]}]
            (when-let [r (resolve-room daemon room)]
              (scorecard-data (experiment/scorecard r (uuid-arg id))
                              {:full? true :compare? true :baseline baseline
                               :load-attempt (when-let [st (:store r)]
                                               #(rstore/-load-attempt st (rstore/conversation-id r) %))})))}

   :agent/list
   {:doc "List all agents (durable — includes offline), with model/provider/status."
    :authz {:action :read :resource on-global}
    :kind :read
    :schema [:map]
    :impl (fn [daemon _] (vec (aops/list-agents)))}

   :agent/config
   {:doc "An agent's full configuration (model, provider, tags, prompt source)."
    :authz {:action :read :resource on-agent}
    :kind :read
    :schema [:map [:id AgentId]]
    :impl (fn [daemon {:keys [id]}] (aops/get-agent (keyword id)))}

   :room/stats
   {:doc "A room's stats — message count, cost, agents, fork count, last-active."
    :kind :read
    :schema [:map [:room Room]]
    :impl (fn [daemon {:keys [room]}]
            (when-let [r (resolve-room daemon room)]
              (stats/room-stats r)))}

   :room/detail
   {:doc "A room's identity + lineage — title, parent, fork status, participants."
    :kind :read
    :schema [:map [:room Room]]
    :impl (fn [daemon {:keys [room]}]
            (when-let [r (resolve-room daemon room)]
              {:id           (id->str (:id r))
               :slug         (:slug r)
               :title        (or (:title r) (name (:id r)))
               :parent-id    (some-> (:parent-id r) id->str)
               :fork?        (forks/fork? r)
               :forked-from  (some-> (:meta r) deref :forked-from id->str)
               :participants (->> (some-> (:participants r) deref keys)
                                  (remove #(str/starts-with? (name %) "_"))
                                  (mapv id->str))}))}

   ;; ---- a room's workspace files (dvergr.rooms.files) ----
   :room/files
   {:doc (str "List a directory of a room's workspace (its Git repository; default the root): each "
              "entry's name, path, kind (file or dir) and, for a file, its size and content id (a hash "
              "of its bytes). At most " room-files/max-list-entries " entries (fewer for long names) from `offset`; "
              "`next-offset` when more follow, `total` counts them. room_read reads a file, room_write "
              "writes files.")
    :kind :read
    :schema [:map [:room Room]
             [:path {:optional true} [:string {:description "directory, e.g. /data (default /)"}]]
             [:offset {:optional true} [:int {:min 0 :description "entry to start at (default 0)"}]]
             [:expected-target-stamp {:optional true} [:string {:min 1 :max 256
                                                                :description "Opaque target precondition from a configured host read; unsupported hosts refuse it"}]]]
    :impl (fn [daemon args] (room-file-read daemon *principal* :list args))}

   :room/read
   {:doc (str "Read a file of a room's workspace: {text} for UTF-8 text, {base64, media-type} for "
              "anything else (.xlsx, PDF, images, text with control characters), with its size and content "
              "id. One call returns at most " room-files/max-read-bytes " bytes from `offset`, whole "
              "characters for text; when the file goes on, `next-offset` says where to continue. The "
              "resource room://{room}/files/{path} returns a file up to 4 MiB whole.")
    :kind :read
    :schema [:map [:room Room]
             [:path [:string {:description "file path in the workspace, e.g. /data/cases.csv"}]]
             [:offset {:optional true} [:int {:min 0 :description "byte to start at (default 0)"}]]
             [:length {:optional true} [:int {:min 1 :max room-files/max-read-bytes
                                              :description (str "bytes to read (default and at most "
                                                                room-files/max-read-bytes ")")}]]
             [:expected-target-stamp {:optional true} [:string {:min 1 :max 256
                                                                :description "Opaque target precondition, not file-content or chunk identity; unsupported hosts refuse it"}]]]
    :impl (fn [daemon args] (room-file-read daemon *principal* :read args))}

   :room/diff
   {:doc "The diff of a fork against its parent (what reconcile-merge would apply)."
    :kind :read
    :schema [:map [:room Fork]]
    :impl (fn [daemon {:keys [room]}]
            (when-let [r (resolve-room daemon room)]
              (forks/fork-diff r)))}

   :models/list
   {:doc "Available LLM models (for agent configuration): id, name, provider, context."
    :authz {:action :read :resource on-global}
    :kind :read
    :schema [:map]
    :impl (fn [daemon _]
            (mapv #(select-keys % [:id :name :provider :context]) (reg/list-models)))}

   :system/stats
   {:doc "Whole-system rollup — room count, message count, agents online, total cost."
    :authz {:action :read :resource on-global}
    :kind :read
    :schema [:map]
    :impl (fn [daemon _]
            (stats/system-stats))}

   ;; ---- writes (tools) ----
   :room/post
   {:doc "Post a message into a room — participate in the chat. The room's agents react."
    :authz {:action :write}
    :kind :write
    :schema [:map [:room Room]
             [:text [:string {:description "message text"}]]
             [:as {:optional true}
              [:string {:description "poster actor, for local callers only (:local, the tg-user, :mcp …); default :mcp"}]]]
    ;; Who posts is the caller: an authenticated principal posts as itself
    ;; (`principal/actor`) and may not name another; only the local principal
    ;; (the process, its own tools) chooses, with `as`.
    :impl (fn [daemon {:keys [room text as]}]
            (let [p *principal*
                  poster (cond (nil? p) (op-error! "room_post runs through invoke, for a principal"
                                                   ::principal/denied 403 {})
                               (principal/local? p) (or (some-> as keyword) :mcp)
                               (some? as) (op-error! "`as` is for local callers only: a principal posts as itself"
                                                     ::principal/denied 403 {:as as})
                               :else (principal/actor p))]
              (when-let [r (resolve-room daemon room)]
                (do (d/post! r (d/message poster (d/room-target r) text nil {:role :user}))
                    {:posted true :room (id->str (:id r))}))))}

   :room/create
   {:doc (str "Create a new room. An existing slug is refused (409), except that the principal "
              "that created it may call again (its creator grant is made again).")
    :authz {:action :write :resource on-global
            ;; the agents it joins are put to work
            :also (fn [_ {:keys [agents]}] (mapv (fn [a] [:write [:agent a]]) agents))}
    :kind :write
    :schema [:map [:title :string]
             [:slug {:optional true} :string]
             [:agents {:optional true} [:vector {:description "agent ids to join"} :string]]]
    :impl (fn [daemon {:keys [title slug agents]}]
            (let [sl (or slug (slugify title))]
              (when (= :new (creation sl))
                        ;; create-room! returns the room-id keyword; look the live Room up.
                (provisioned! sl #(rooms/create-room! (cond-> {:title title :slug sl}
                                                        agents (assoc :agent-ids (mapv keyword agents))))))
              (let [rd (room-data (rreg/lookup (keyword sl)))]
                (created! daemon [:room (or (:id rd) sl)])
                rd)))}

   :room/delete
   {:doc (str "Delete a room: close it and archive it, so it is neither listed nor started again. "
              "Its conversation, records and stores are kept (history is kept): room_unarchive brings "
              "it back, room_purge removes it for good.")
    :authz {:action :admin} ;; archives the room (dvergr.authority: deleting is :admin)
    :kind :write
    :schema [:map [:room Room]
             [:discard-forks {:optional true}
              [:boolean {:description "discard the room's unsettled forks first (a room with unsettled forks is refused otherwise)"}]]]
    :impl (fn [daemon {:keys [room discard-forks]}]
            (when-let [r (resolve-room daemon room)]
              (let [{:keys [ok? error forks]} (rooms/archive-room! r {:discard-forks? (boolean discard-forks)})]
                (when-not ok?
                  (throw (ex-info (str "Could not archive " room ": " error)
                                  (cond-> {:type ::archive-failed :room room}
                                    forks (assoc :forks (mapv id->str forks))))))
                {:deleted (id->str (:id r)) :archived true})))}

   :room/unarchive
   {:doc "Bring an archived room back, with its conversation, records and stores as they were."
    :authz {:action :admin}
    :kind :write
    :schema [:map [:room [:string {:description "slug of the archived room"}]]]
    :impl (fn [daemon {:keys [room]}]
            (let [{:keys [ok? error]} (rooms/unarchive-room! room)]
              (when-not ok?
                (throw (ex-info (str "Could not unarchive " room ": " error) {:type ::unarchive-failed :room room})))
              (room-data (rreg/lookup (rstore/slug->room-id room)))))}

   :room/purge
   {:doc (str "Remove an archived room for good: its registry entry and the stores it owns "
              "(messages, knowledge base, repository). Irreversible. Only an archived room "
              "(room_delete first), and `confirm` must repeat its slug.")
    :authz {:action :admin}
    :kind :write
    :schema [:map
             [:room [:string {:description "slug of the archived room"}]]
             [:confirm [:string {:description "the room's slug again, to confirm"}]]]
    :impl (fn [daemon {:keys [room confirm]}]
            (when-not (= room confirm)
              (throw (ex-info "confirm must repeat the room's slug" {:type ::purge-unconfirmed :room room})))
            (let [{:keys [ok? error owned-systems-removed]} (rooms/purge-room! room)]
              (when-not ok?
                (throw (ex-info (str "Could not purge " room ": " error) {:type ::purge-failed :room room})))
              ;; the slug is free again: no claim outlives its room
              (sdb/release-claim! room)
              {:purged room :owned-systems-removed owned-systems-removed}))}

   :workflow/attempt
   {:doc (str "Run a task several times per model, each attempt on its own copy-on-write "
              "fork of the room (data, files, REPL), each with its own budget. Returns "
              "every attempt's outcome, score, bill and diff, which attempts read the same external "
              "sources (their agreement is not independent confirmation), with the world to adopt: "
              "room_merge one world, room_discard the others.")
    :authz {:action by-profile}
    :kind :write
    :schema WorkflowArgs
    :impl (fn [daemon {:keys [room] :as args}]
            (when-let [r (resolve-room daemon room)]
              (workflow-result daemon r (:task args)
                               (try (workflow/attempt! r (select-keys args [:task :attempts :models :budget-dollars
                                                                            :source :amount-dollars
                                                                            :profile :timeout-ms :parallelism]))
                                    (catch clojure.lang.ExceptionInfo e (funding-error! e))))))}

   :workflow/start
   {:doc (str "Start workflow_attempt as a job and return at once: run a task several times "
              "per model, each attempt on its own fork of the room, each with its own budget. "
              "Poll job_status {job, wait-ms} until it is completed; its result lists every "
              "attempt's outcome, bill and review, the per-model table and the room's wallet. "
              "Adopt one world with room_merge {room: world, expect-state: review.state}, "
              "room_discard the others. job_cancel stops it.")
    :authz {:action by-profile}
    :kind :write
    :schema WorkflowArgs
    :impl (fn [daemon {:keys [room] :as args}]
            (when-let [r (resolve-room daemon room)]
              (start-workflow-job daemon r "workflow/start"
                                  (select-keys args [:task :attempts :models :budget-dollars
                                                     :source :amount-dollars
                                                     :profile :timeout-ms :parallelism]))))}

   :catalog/start
   {:doc (str "Run a catalog workflow (catalog_list) as a job, scored by its own checker. "
              "Without `room`: on its benchmark set, in a new room seeded with the fixtures, "
              "scored against known answers: compare models and prompts. With `room`: on "
              "your room's own files, scored by what can be checked without answers. "
              "Poll job_status; adopt a world with room_merge.")
    :authz {:action #(if (:room %) :admin :write)
            :also (fn [daemon {:keys [workflow] :as args}]
                    (into (vec (top-up-needs-admin daemon args))
                          (when-not (get catalog/workflows (keyword workflow))
                            (when-let [[_ source] (re-find #"^([^/]+)/([^/]+)$" workflow)]
                              [[:admin [:room source]]]))))}
    :kind :write
    :schema [:map
             [:workflow [:string {:description "catalog workflow id, e.g. wiki/v1"}]]
             [:room {:optional true} Room]
             [:attempts {:optional true} [:int {:min 1 :max 8 :description "attempts per model (default 1)"}]]
             [:models {:optional true} [:vector {:description "model ids or aliases (default: the configured default)"} :string]]
             [:budget-dollars {:optional true} (budget-dollars "budget per attempt in USD: its grant, which it cannot exceed (default a room workflow's workflow.edn :budget-dollars, else sized to the work: its bound on model calls times one worst-case call, at least 2.00)")]
             [:source {:optional true} Source]
             [:amount-dollars {:optional true} (amount-dollars)]
             [:top-up {:optional true} (inline-top-up)]
             [:timeout-ms {:optional true} [:int {:description "per attempt (default 10 minutes)"}]]
             [:parallelism {:optional true} [:int {:min 1 :max 8 :description "attempts running at once (default 4)"}]]
             [:op-id {:optional true} OpId]]
    :operation (fn [daemon {:keys [workflow room]} run-id]
                 (let [[_ source] (when-not (get catalog/workflows (keyword workflow))
                                    (re-find #"^([^/]+)/([^/]+)$" workflow))]
                   (cond room {:room (resolve-room daemon room)}
                         ;; a room workflow's job runs in the room that defines it
                         source {:room (global-room daemon) :run-room (:id (resolve-room daemon source))}
                         :else (fixture-operation daemon workflow run-id))))
    :impl (fn [daemon {:keys [workflow room] :as args}]
            (let [wf (get catalog/workflows (keyword workflow))
                  [_ source name] (when-not wf (re-find #"^([^/]+)/([^/]+)$" workflow))
                  source-room (when source (resolve-room daemon source))
                  bundle (when source-room (room-wf/read-bundle source-room name))
                  wf (or wf (when bundle {:id (keyword source name) :title (get-in bundle [:definition :title])})
                         (catalog/lookup workflow))
                  benchmark? (and (nil? room) (nil? bundle))
                  r (if (or room bundle)
                      (if room (resolve-room daemon room) source-room)
                      (let [slug (or (:fixture-slug *operation*)
                                     (str "bench-" (slugify (subs (str (:id wf)) 1)) "-"
                                          (subs (str (random-uuid)) 0 8)))]
                        (do (rooms/create-room! {:title (str (:title wf) " (benchmark)") :slug slug})
                            (let [r (rreg/lookup (keyword slug))]
                              (created! daemon [:room (id->str (:id r))])
                              (catalog/seed! r ((get-in wf [:benchmark :fixtures])))
                              r))))
                  plan (if bundle (room-wf/plan bundle (select-keys args [:models])) (catalog/plan wf {:benchmark? benchmark?}))]
              (when r
                ;; an explicit top-up of the room that keeps the job (a new
                ;; benchmark room holds nothing)
                (when-let [t (:top-up args)] (top-up! r t))
                (-> (start-workflow-job daemon r "catalog/start"
                                        (merge plan
                                               (select-keys args [:attempts :models :budget-dollars :timeout-ms :parallelism
                                                                  :source :amount-dollars])))
                    (assoc :workflow (subs (str (:id wf)) 1)
                           :mode (if benchmark? "benchmark" "room"))))))}

   :catalog/benchmark
   {:doc (str "Benchmark models on a catalog workflow's benchmark set, as an experiment in a new "
              "room: each attempt in a discarded world with the fixtures, scored by the workflow's "
              "checker, folded into a Scorecard with the bill. With `room`, the job, its Attempts "
              "and the Scorecard are kept in that room (its dashboards show them) while the "
              "attempts still fork the new fixture room. Returns a job; experiment_progress "
              "{room} shows every certified cell while it runs. `name` names the experiment so a "
              "later call resumes it (`experiment` is its deprecated alias). Attempts that are granted "
              "money take it from `source`, an account of the room that keeps the job, up to "
              "`amount-dollars`: without them no job starts, attempts they do not cover do not run "
              "(the job's reason is `unfunded`, its result says how many), and benchmarking again "
              "with the same name after a wallet_topup runs them. What is not spent returns to the "
              "source.")
    :authz {:action :write
            ;; always a new fixture room; a room workflow (\"<room>/<name>\") reads that room's bundle
            :also (fn [daemon {:keys [workflow] :as args}]
                    (let [[_ rref] (when-not (get catalog/workflows (keyword workflow))
                                     (re-find #"^([^/]+)/([^/]+)$" (str workflow)))]
                      (cond-> (into [[:write [:global]]] (top-up-needs-admin daemon args))
                        rref (conj [:read [:room rref]]))))}
    :kind :write
    :schema [:map
             [:workflow [:string {:description "catalog workflow id, e.g. wiki/v2"}]]
             [:models [:vector {:description "model ids or aliases"} :string]]
             [:candidates {:optional true} [:vector {:description "a room workflow's program candidates, by name (its workflow.edn :candidates): programs that run beside the models as candidates of their own; with `models` empty they run alone"} :string]]
             [:room {:optional true} [:string {:description "room id or slug that keeps the results (default: the new fixture room, so nothing resumes)"}]]
             [:environments {:optional true} [:int {:min 1 :max 50 :description "generated worlds, for workflows that generate them (wiki/v3; default 6)"}]]
             [:scale {:optional true} [:int {:min 1 :max 10 :description "documents per generated world, as a multiple (wiki/v3; default 1 = twelve documents)"}]]
             [:prose {:optional true} [:int {:min 0 :max 20 :description "paragraphs of routine text per generated document (wiki/v3; default 0)"}]]
             [:noise {:optional true} [:int {:min 0 :max 4 :description "kinds of noise in generated documents: 1 scan artefacts, 2 and an erratum, 3 and short names, 4 and retyped documents (wiki/v3; default 0)"}]]
             [:split {:optional true} [:enum {:description "Room manifest: development, validation or held-out. Built-in wiki: dev, test or real."} "dev" "test" "real" "development" "validation" "held-out"]]
             [:repetitions {:optional true} [:int {:min 1 :max 10 :description "attempts per model (default 1)"}]]
             [:name {:optional true} [:string {:description "a name for the experiment, kept: benchmarking again with the same name, workflow and models into the same room resumes it (cells with a verdict made with the current inputs are kept, the others run again); default a new one. The job returns the ExperimentDef content id as `experiment`: that id, not this name, is what experiment_report takes"}]]
             [:experiment {:optional true} [:string {:description "deprecated: the old key for `name`, still accepted"}]]
             [:cases {:optional true} [:int {:min 1 :description "a dataset workflow's first N cases of a fixed shuffle (default all)"}]]
             [:case-ids {:optional true} [:vector {:description "instead of cases: the ids of the cases to run"} :string]]
             [:parallelism {:optional true} [:int {:min 1 :max 16 :description "attempts at a time (default 1)"}]]
             [:params {:optional true} [:map-of {:description "a room workflow's task parameters, over its workflow.edn :params"} :keyword :any]]
             [:prompt {:optional true} [:string {:description "the candidates' system prompt (default the workflow's)"}]]
             [:budget-dollars {:optional true} (budget-dollars "budget per attempt in USD: the attempt's grant, a hard ceiling (default a room workflow's workflow.edn :budget-dollars, else sized to the work: the candidate's bound on model calls times one worst-case call at its model's prices, at least $2)")]
             [:max-total-dollars {:optional true} (budget-dollars "refuse to start when the experiment could cost more than this in USD (the attempts' grants and the judge's calls; the result's `funding` says how much)")]
             [:source {:optional true} Source]
             [:amount-dollars {:optional true} (amount-dollars)]
             [:top-up {:optional true} (inline-top-up)]
             [:timeout-ms {:optional true} [:int {:description "per attempt (default 10 minutes)"}]]
             [:max-model-steps {:optional true} [:int {:min 1 :max 256 :description "model steps per attempt, the candidates' bound (default a room workflow's workflow.edn :max-model-steps, else 128)"}]]
             [:op-id {:optional true} OpId]]
    :operation (fn [daemon {:keys [workflow room]} run-id]
                 (if room
                   {:room (or (resolve-room daemon room)
                              (throw (ex-info (str "No room " room) {:type ::no-room :room room})))}
                   (fixture-operation daemon workflow run-id)))
    :impl (fn [daemon {:keys [workflow models repetitions room] :as args}]
            (let [wf (or (get catalog/workflows (keyword workflow))
                         ;; a workflow defined in a room: "<room>/<name>"
                         (let [[_ rref n] (re-find #"^([^/]+)/([^/]+)$" workflow)
                               r (or (some->> rref (resolve-room daemon))
                                     (catalog/lookup workflow))
                               b (room-wf/read-bundle r n)]
                           {:id (keyword (:slug r) n)
                            :title (get-in b [:definition :title])
                            :experiment-plan #(room-wf/experiment-plan b %)}))
                  _ (when (and (:split args) (get catalog/workflows (keyword workflow))
                               (not (#{"dev" "test" "real"} (:split args))))
                      (op-error! "Invalid built-in workflow split" ::invalid-split 400 {}))
                  _ (when (and (:cases args) (:case-ids args))
                      (op-error! "Specify either cases or case-ids" ::invalid-cases 400 {}))
                  plan-fn (or (:experiment-plan wf)
                              (throw (ex-info (str workflow " has no benchmark set") {:type ::no-benchmark})))
                  ;; program candidates are a bundle's (`room-wf/candidate-program`)
                  _ (when (and (seq (:candidates args)) (get catalog/workflows (keyword workflow)))
                      (op-error! (str workflow " has no program candidates: `candidates` names those of a room workflow")
                                 ::no-candidates 400 {:workflow workflow}))
                  control (when room
                            (or (resolve-room daemon room)
                                (throw (ex-info (str "No room " room) {:type ::no-room :room room}))))
                  ;; `experiment` is the deprecated key for `name`
                  _ (when (and (:name args) (:experiment args) (not= (:name args) (:experiment args)))
                      (op-error! "Give the experiment's name once, as `name` (`experiment` is its deprecated alias)"
                                 ::invalid-experiment 400 {:name (:name args) :experiment (:experiment args)}))
                  exp-name (or (:name args) (:experiment args))
                  _ (when (and exp-name (not (re-matches #"[a-z0-9][a-z0-9-]{0,63}" exp-name)))
                      (op-error! (str "An experiment name is lowercase letters, digits and dashes: " exp-name)
                                 ::invalid-experiment 400 {:name exp-name}))
                  plan (plan-fn (cond-> (cond-> (select-keys args [:models :budget-dollars :timeout-ms :max-model-steps
                                                                   :cases :params :prompt])
                                          (seq (:candidates args)) (assoc :candidates (vec (:candidates args)))
                                          (:case-ids args) (assoc :cases (vec (:case-ids args))))
                                  (:environments args) (assoc :n (:environments args))
                                  (:split args) (assoc :split (keyword (:split args)))
                                  (:scale args) (assoc :scale (:scale args))
                                  (:prose args) (assoc :prose (:prose args))
                                  (:noise args) (assoc :noise (:noise args))))
                  ;; the models a cell may call: the caller's, and the ones the
                  ;; program candidates declare
                  models (into (vec models) (map :model) (some-> (:team plan) runner/granted-models))
                  slug (or (:fixture-slug *operation*)
                           (str "bench-" (slugify (subs (str (:id wf)) 1)) "-" (subs (str (random-uuid)) 0 8)))
                  exp (runner/experiment-def (assoc plan :id (keyword (or exp-name slug))
                                                    :repetitions (or repetitions 1)
                                                    ;; the host's versions: a resume never mixes two
                                                    :metadata (merge (:metadata plan) (runner/runtime-identity models))))
                  ;; Retries can leave several receipts for one cell. Keep this
                  ;; invocation's count alongside its bounded job plan.
                  outcome (volatile! nil)
                  record-outcome! (fn [{:keys [scorecard unfunded]}]
                                    (vreset! outcome (cond-> {:scorecard (:scorecard/content-id scorecard)
                                                              :failed-cells (get-in scorecard [:incomplete :cells] 0)}
                                                       unfunded
                                                       (assoc :unfunded
                                                              {:cells (:cells unfunded)
                                                               :short-dollars (funding/dollars (:short-microdollars unfunded))
                                                               :available-dollars (funding/dollars (:available-microdollars unfunded))}))))
                  ;; no new cell once the run has taken its share of a
                  ;; subscription window (the user's own quota)
                  ;; what the experiment may cost at most: every cell's
                  ;; grant and the judge's line, known before
                  ;; anything starts; above `max-total-dollars` nothing does
                  ;; dvergr creates no money: cells that are granted some
                  ;; take it from the `source` the caller names, an account
                  ;; of the ledger of the room that keeps the job, up to
                  ;; `amount-dollars`; without them no job starts
                  funding (try (funding/require-source!
                                (runner/funding-plan (:team plan) exp
                                                     (assoc (select-keys args [:max-total-dollars
                                                                               :source :amount-dollars])
                                                            :judge (:judge plan))))
                               (catch clojure.lang.ExceptionInfo e (funding-error! e)))
                  _ (when (pos? (:total funding))
                      (if control
                        (try (resource/source-wallet control (:source funding))
                             (catch clojure.lang.ExceptionInfo e (funding-error! e)))
                        ;; the job is kept in the new fixture room, whose
                        ;; ledger holds what this call pays into it
                        (when-not (and (:top-up args) (= "development" (:source args)))
                          (op-error! (str "The experiment's cells are granted money, and its funding source is an account of "
                                          "the room that keeps it: name `room`, or pay into the new room with `top-up` and "
                                          "name the source \"development\" (a new room's ledger holds nothing)")
                                     ::no-source 400 {:total-dollars (funding/dollars (:total funding))}))))
                  ;; the fixture room, once nothing above refused the call
                  r (do (rooms/create-room! {:title (str (:title wf) " (benchmark)") :slug slug})
                        (doto (rreg/lookup (keyword slug))
                          (#(created! daemon [:room (id->str (:id %))]))))
                  plan (cond-> (assoc plan :admit (runner/admit-for models) :funding funding)
                         (:parallelism args) (assoc :parallelism (:parallelism args)))
                  ;; the job Run is the experiment's wallet: it closes when
                  ;; the job ends, and what is left returns to the Room
                  close-wallet! (fn [room] (fn [id _ _] (funding/close! room id)))
                  ;; an explicit top-up of the room that keeps the job
                  _ (when-let [t (:top-up args)] (top-up! (or control r) t))]
              (-> (doto
                   (if control
                            ;; The records in `control`, the worlds forked from `r`.
                     (jobs/start! control (job-opts {:kind :experiment :ctx (:ctx r)})
                                  #(runner/run-in control (assoc plan :experiment exp :parent-run %
                                                                 :world-parent r))
                                  :finish record-outcome!
                                  :before-finish (close-wallet! control)
                                         ;; an allowance stopped it: running again resumes
                                  :reason-of refused-reason
                                         ;; The fixture room's work is done once the job is
                                         ;; over (every cell's world settled, every record in
                                         ;; `control`): retire it, keeping its history.
                                  :settled (fn [_ _]
                                             (let [{:keys [ok? error]} (rooms/archive-room! r)]
                                               (when-not ok?
                                                 (log/warn ::fixture-room-not-archived "A benchmark's fixture room could not be archived" {:room (id->str (:id r)) :error error})
                                                 (throw (ex-info "Benchmark fixture retirement was not acknowledged"
                                                                 {:type ::fixture-retirement-unconfirmed
                                                                  :room (:id r) :error error}))))))
                     (jobs/start! r (job-opts {:kind :experiment})
                                  #(runner/run-in r (assoc plan :experiment exp :parent-run %))
                                  :finish record-outcome!
                                  :before-finish (close-wallet! r)
                                  :reason-of refused-reason))
                    (#(remember-job-plan! (:id %)
                                          {:experiment (:experiment/content-id exp)
                                           :outcome outcome
                                           :cells (* (count (:experiment/candidates exp))
                                                     (count (get-in exp [:experiment/dataset :dataset/environments]))
                                                     (:experiment/repetitions exp))})))
                  (->> (job-data daemon))
                  (assoc :op "catalog/benchmark" :task workflow :models models
                         ;; its ExperimentDef: experiment_report {room, experiment}
                         :experiment (str (:experiment/content-id exp))
                         ;; a room workflow: the content id of the bundle it read
                         :bundle (get-in plan [:dataset :metadata :bundle])
                         :room (if control (id->str (:id control)) slug)
                         ;; what it may cost at most (cells' grants,
                         ;; the judge's line), in dollars;
                         ;; run_spend {room, run: <job>} is the statement
                         :funding (funding/summary funding)
                         :poll-after-ms 30000)
                  (cond-> control (assoc :fixture-room slug)))))}

   :job/cancel
   {:doc "Cancel a running job (e.g. a workflow_start): its attempts are stopped."
    :authz {:action :write :resource on-job}
    :kind :write
    :schema [:map [:job [:string {:description "job id"}]]]
    :impl (fn [daemon {:keys [job]}]
            (or (some->> (jobs/cancel! (uuid-arg job)) (job-data daemon))
                (throw (ex-info (str "No job " job) {:type ::no-job}))))}

   :room/fork
   {:doc "Fork a room for speculative work (O(1) copy-on-write); merge or discard later."
    :authz {:action :write}
    :kind :write
    :schema [:map [:room Room]]
    :impl (fn [daemon {:keys [room]}]
            (when-let [r (resolve-room daemon room)]
              (let [f (room-result daemon (forks/fork! r))]
                ;; a fork whose grant failed is discarded: a retry forks anew
                (created! daemon [:room (:id f)]
                          #(some-> (resolve-room daemon (:id f)) forks/discard!))
                f)))}

   :room/merge
   {:doc "Reconcile-merge a fork back into its parent. Pass `expect-state` (from room_review or a workflow attempt's review) to merge only the state that was reviewed: a fork that changed since is refused."
    :authz {:action :read
            ;; the merge lands on the fork's parent: a merge there; no parent, no merge
            :also (fn [daemon {:keys [room]}]
                    (let [parent (some-> (resolve-room daemon room) :parent-id)]
                      (when-not parent
                        (throw (ex-info (str "No fork " room " with a parent to merge into") {:room room})))
                      [[:merge [:room (id->str parent)]]]))}
    :kind :write
    :schema [:map [:room Fork]
             [:expect-state {:optional true}
              [:string {:description "the fork state token the merge was decided on"}]]]
    :impl (fn [daemon {:keys [room expect-state]}]
            (when-let [r (resolve-room daemon room)]
              (do (when (and expect-state (not (forks/merge-recovery? r)))
                    (let [now (forks/state-token r)]
                      (when (not= expect-state now)
                        (throw (ex-info (str "Fork " (id->str (:id r)) " changed since it was reviewed"
                                             " (reviewed " expect-state ", now " now "); review it again")
                                        {:type ::fork-changed :expected expect-state :actual now})))))
                  (let [{:keys [ok? error settlement] :as res} (forks/reconcile-merge! r :expect-state expect-state)]
                    (when-not ok?
                      (if (= :merged (:decision settlement))
                        (op-error! (str "Merge of " (id->str (:id r)) " requires teardown recovery")
                                   ::merge-recovery-required 409 {:room (id->str (:id r)) :settlement settlement})
                        (throw (ex-info (str "Merge of " (id->str (:id r)) " failed: " error)
                                        {:type ::merge-failed :error error}))))
                    (cond-> {:merged (id->str (:id r))}
                      (:parent-slug res) (assoc :into (:parent-slug res))
                      (:reconciled res) (assoc :reconciled (:reconciled res)))))))}

   :room/review
   {:doc "What a reviewer decides a merge on: the fork's tier (trivial, reviewable, conflict), a per-system summary of its changes, the conflict count, and its state token for room_merge's expect-state."
    :kind :read
    :schema [:map [:room Fork]]
    :impl (fn [daemon {:keys [room]}]
            (when-let [r (resolve-room daemon room)]
              (workflow/review (:id r))))}

   :room/write
   {:doc (str "Write files into a room's workspace as ONE commit of its repository: `files` maps a path "
              "(e.g. data/cases.csv) to {text} (UTF-8) or {base64} (binary, e.g. .xlsx), or to null to "
              "remove the file. Only these paths are committed; writing what is already there commits "
              "nothing (commit null). Paths stay in the workspace: no '..', nothing under .git, no "
              "sensitive file (the sandbox's sensitive-path policy). At most "
              room-files/max-batch-files " paths and " (quot room-files/max-batch-bytes (* 1024 1024)) " MiB per call, "
              (quot room-files/max-file-bytes (* 1024 1024)) " MiB per file. It is all or nothing: a "
              "refused or failed write undoes the batch's changes and commits nothing; a path another "
              "writer changed since the batch wrote it is left as they made it and named in the error "
              "(conflicted). Refused while the workspace has staged "
              "changes, and for a path that is a symbolic link. A read-only world refuses it. "
              "History is the room's: room_fork to try changes, room_diff/room_merge to adopt them.")
    :authz {:action :write}
    :kind :write
    :schema [:map [:room Room]
             [:files [:map-of {:description "path -> {text} | {base64} | null (remove)"
                               :json-schema {:type "object"
                                             :description "path -> {text} | {base64} | null (remove)"
                                             :additionalProperties
                                             {:type ["object" "null"]
                                              :properties {:text {:type "string" :description "UTF-8 content"}
                                                           :base64 {:type "string" :description "binary content, base64"}}
                                              :additionalProperties false}}}
                      :string
                      [:maybe [:map {:closed true}
                               [:text {:optional true} :string]
                               [:base64 {:optional true} :string]]]]]
             [:message {:optional true} [:string {:description "commit message (default: Write <path>)"}]]]
    :impl (fn [daemon {:keys [room files message]}]
            (files-op daemon room
                      (fn [r]
                        (assoc (room-files/write! r files {:message message})
                               :room (id->str (:id r))))))}

   :room/import
   {:doc (str "Create a room from a Git repository: its workspace is a clone of a local checkout "
              "(path; its committed state) or a remote URL (https, ssh), with history. Its agents then "
              "work on it in forks (workflow_start), reviewed and merged as usual; room_export returns "
              "the changes as a patch.")
    :authz {:action :admin :resource on-global} ; reads a host path or the network
    :kind :write
    :schema [:map [:room [:string {:description "slug of the NEW room"}]]
             [:source [:string {:description "local checkout path, or https/ssh Git URL"}]]
             [:title {:optional true} :string]
             [:branch {:optional true} [:string {:description "branch of a local checkout (default: its current one)"}]]]
    :impl (fn [daemon {:keys [room source title branch]}]
            (let [grant! #(created! daemon [:room (or (some-> (resolve-room daemon room) :id id->str) room)])]
              (if (= :retry (creation room))
                (do (grant!) {:room room :retried true})
                (doto (provisioned! room #(room-repo/import-room! {:slug room :title title :source source :branch branch}))
                  ((fn [_] (grant!)))))))}

   :room/export
   {:doc (str "The room's changes since room_import, as a patch for `git apply` in the source checkout "
              "(after adopting an attempt with room_merge). Commits the room's pending work first.")
    :authz {:action :write}
    :kind :write
    :schema [:map [:room Room]]
    :impl (fn [daemon {:keys [room]}]
            (when-let [r (resolve-room daemon room)]
              (room-repo/export r)))}

   :room/discard
   {:doc "Discard a fork without merging."
    :authz {:action :admin} ;; drops the fork for good (dvergr.authority: discarding is :admin)
    :kind :write
    :schema [:map [:room Fork]]
    :impl (fn [daemon {:keys [room]}]
            (when-let [r (resolve-room daemon room)]
              (let [{:keys [ok? error settlement]} (forks/discard! r)]
                (when-not ok?
                  (if (= :discarded (:decision settlement))
                    (op-error! (str "Discard of " (id->str (:id r)) " requires teardown recovery")
                               ::discard-recovery-required 409 {:room (id->str (:id r)) :settlement settlement})
                    (op-error! (str "Discard of " (id->str (:id r)) " refused: " error)
                               ::discard-refused 409 {:error error})))
                {:discarded (id->str (:id r))})))}

   :agent/create
   {:doc (str "Create an agent (provision a durable row + bring it online). `tools`: the agent's tool "
              "names ([] for none); without it, its tags choose. Errors: a blank id or a bad field "
              "value (400), an id already taken (409).")
    :authz {:action :admin :resource on-agent}
    :kind :write
    :schema (fields/create-schema)
    :impl (fn [daemon {:keys [id] :as args}]
            ;; a keyword id keeps its namespace: :team/reviewer is "team/reviewer"
            (let [id (some-> id (#(if (keyword? %) (subs (str %) 1) (str %))) str/trim not-empty)]
              (when-not id
                (op-error! "id required: a non-blank agent id" ::invalid-args 400))
              (let [kid (keyword id)
                    ;; the typed shape, whatever surface sent it; refused before any write
                    fields (fields/normalize (dissoc args :id))]
                (do (when (aops/get-agent kid)
                      (op-error! (str "Agent " id " already exists") ::agent-exists 409 {:id id}))
                    (when-not ((load/resolve! 'dvergr.orchestration.daemon/provision-agent!)
                               daemon (assoc fields :id kid))
                      (op-error! (str "Could not create agent " id ": no system database")
                                 ::create-failed 500 {:id id}))
                    (created! daemon [:agent id]
                                  ;; an agent whose grant failed is removed: a retry creates it anew
                              #(aops/delete-agent! kid))
                    {:created id}))))}

   :agent/update
   {:doc (str "Update an agent's config (partial patch: model/provider/tags/prompt/…, and `tools`: "
              "the agent's tool names, [] for none). Errors: a bad field value (400), an unknown "
              "agent (404).")
    :authz {:action :admin :resource on-agent}
    :kind :write
    :schema [:map [:id AgentId] [:patch (fields/update-schema)]]
    :impl (fn [daemon {:keys [id patch]}]
            (let [patch (fields/normalize patch)]
              (do (when-not (aops/update-agent! (keyword id) patch)
                    (op-error! (str "Unknown agent: " id) ::no-agent 404 {:id id}))
                  {:updated id})))}

   :agent/open
   {:doc "Open (ensure) a direct-message room with an agent; returns the room."
    :authz {:action :write :resource on-agent}
    :kind :write
    :schema [:map [:id AgentId]]
    :impl (fn [daemon {:keys [id]}]
            ;; the local user shares the agent's DM room `dm-<agent>`; any other
            ;; principal gets one of its own, so nobody reads another's transcript
            (let [p *principal*
                  own? (and p (not (principal/local? p)))
                  slug (when own?
                         (str "dm-" (name (keyword id)) "-"
                              (subs (str (java.util.UUID/nameUUIDFromBytes (.getBytes (creator-of p) "UTF-8"))) 0 8)))
                  ;; claimed before the room exists: nobody else's room by that name
                  _ (when own? (creation slug))
                  open! #((load/resolve! 'dvergr.orchestration.daemon/ensure-agent-room!)
                          daemon (keyword id) (when own? {:slug slug}))
                  r (room-result daemon (if own? (provisioned! slug open!) (open!)))]
              (when (and r own?)
                ;; its own room by construction: granted on every open (idempotent)
                (created! daemon [:room (:id r)]))
              r))}

   :room/invite
   {:doc "Invite (join) an agent into a room."
    :authz {:action :write :also (using-agent :agent)}
    :kind :write
    :schema [:map [:room Room] [:agent AgentId]]
    :impl (fn [daemon {:keys [room agent]}]
            (let [r (or (resolve-room daemon room)
                        (op-error! (str "No room " room) ::no-room 404 {:room room}))]
              (let [aid (keyword agent)
                    cfg (or ((load/resolve! 'dvergr.orchestration.daemon/agent-join-config) daemon aid)
                            (op-error! (str "Unknown agent: " agent) ::no-agent 404 {:agent agent}))
                    safe ((load/resolve! 'dvergr.orchestration.daemon/resolve-safe-config) cfg)]
                ((load/resolve! 'dvergr.orchestration.daemon/join-agent-to-room!) daemon safe r)
                {:invited agent :room (id->str (:id r))})))}

   :agent/delete
   {:doc (str "Delete an agent — stop the live participant, then retract its row + persona. "
              "Idempotent: an unknown id answers {deleted id} too.")
    :authz {:action :admin :resource on-agent}
    :kind :write
    :schema [:map [:id AgentId]]
    :impl (fn [daemon {:keys [id]}]
            (do (try ((load/resolve! 'dvergr.orchestration.daemon/stop-agent!) daemon (keyword id))
                     (catch Throwable _ nil))
                (aops/delete-agent! (keyword id))
                {:deleted id}))}})

;; ============================================================================
;; Derivation helpers
;; ============================================================================

(defonce ^:private registered
  ;; op key -> spec: the ops a host adds (`register-op!`)
  (atom {}))

(defn operations
  "Every op: `specification` and those registered (`register-op!`). The
   bindings (MCP tools and resources, the JSON API, the MCP REPL) project this."
  []
  (merge specification @registered))

(declare decl-of)

(defn register-op!
  "Add op `op` (a qualified keyword) to `operations`, with a spec as in
   `specification` (`:doc :kind :schema :impl`, and `:authz` unless its schema
   has a `:room`), so every binding serves it and every call of it is
   authorized like dvergr's own. Refuses an op without an authz declaration and
   one that would replace a dvergr op. Returns `op`."
  [op spec]
  (when (contains? specification op)
    (throw (ex-info (str "Op " op " is dvergr's own") {:type ::taken :op op})))
  (when-not (and (qualified-keyword? op) (#{:read :write} (:kind spec)) (ifn? (:impl spec)))
    (throw (ex-info (str "Op " op " needs a qualified key, :kind :read or :write and an :impl")
                    {:type ::invalid-op :op op})))
  (when-not (decl-of spec)
    (throw (ex-info (str "Op " op " declares no :authz and has no :room to derive it from")
                    {:type ::no-authz :op op})))
  (swap! registered assoc op spec)
  op)

(defn unregister-op!
  "Remove a registered op."
  [op]
  (swap! registered dissoc op)
  nil)

(defn watch-operations!
  "Call `(f)` under `k` whenever the registered ops change (a binding that
   projects them re-derives)."
  [k f]
  (add-watch registered k (fn [_ _ old new] (when-not (identical? old new) (f)))))

(defn op->name
  "Op key → flat binding name: `:room/post` → \"room_post\"."
  [op]
  (str (namespace op) "_" (name op)))

(defn malli-schema
  "The malli args schema for op `op` (a `[:map …]`) — the source the HTTP/JSON
   API coerces against directly."
  [op]
  (:schema (get (operations) op)))

(defn input-schema
  "JSON Schema for op `op`'s args — the malli `:schema` projected via
   `malli.json-schema`, for the MCP inputSchema / OpenAPI."
  [op]
  (mjs/transform (malli-schema op)))

(defn reads  [] (into {} (filter (comp #(= :read  (:kind %)) val) (operations))))
(defn writes [] (into {} (filter (comp #(= :write (:kind %)) val) (operations))))

(defn- room-entry
  "The `:room` entry of a `[:map …]` schema, or nil."
  [sch]
  (when (and (vector? sch) (= :map (first sch)))
    (some #(when (and (vector? %) (= :room (first %))) %) (rest sch))))

(defn- decl-of
  "What the op of spec entry `spec` acts on (see `authz-decl`), or nil."
  [{:keys [kind authz schema]}]
  (let [entry (room-entry schema)
        derived (when entry
                  {:action (if (= :read kind) :read :write)
                   :resource (if (and (map? (second entry)) (:optional (second entry)))
                               (fn [{:keys [room]}] (if room [:room room] [:global]))
                               on-room)})
        decl (merge derived authz)]
    (when (and (:action decl) (:resource decl))
      decl)))

(defn authz-decl
  "What op `op` acts on: its `:authz`, over the declaration its schema and
   `:kind` imply (an op with a `room` acts on that room, a read reads it, a
   write writes it; `[:global]` when the room is optional and absent). nil
   when neither says: such an op must declare it."
  [op]
  (decl-of (get (operations) op)))

(defn resolve-resource
  "What dvergr knows of `resource`: a room (`[:room id-or-slug]`) as its id,
   a job (`[:job id]`) as its room's id and its owner (the actor that started
   it), else nil (a handle that resolves to nothing, an agent, `[:global]`).
   The authorizer gets both; it decides what an unresolved handle means."
  [daemon [kind x]]
  (case kind
    :room (when (some? x)
            (when-let [r (resolve-room daemon x)] {:room (id->str (:id r))}))
    :job (when-let [{:keys [room owner]} (some-> (uuid-arg x) jobs/owner)]
           {:room (id->str (:id room)) :owner owner})
    nil))

(defn authz-request
  "The authorizer's view of a call of `op` with `args`: `{:op :action
   :resource :resolved :args}` (`resolve-resource`)."
  [daemon op args]
  (let [{:keys [action resource]} (authz-decl op)
        r (resource args)]
    {:op op
     :action (if (fn? action) (action args) action)
     :resource r
     :resolved (resolve-resource daemon r)
     :args args}))

(defn check!
  "Throw a 403 op error unless the authorizer allows `request` for `principal`."
  [daemon principal request]
  (let [{:keys [allow? reason]} (principal/decide daemon principal request)]
    (when-not allow?
      (op-error! reason ::principal/denied 403
                 (select-keys request [:op :action :resource])))))

(defn- fail-closed
  "`(f)`, or a 403 when it throws: an authorization whose resource cannot be
   resolved is denied, never skipped."
  [op f]
  (try (f)
       (catch clojure.lang.ExceptionInfo e
         (if (= ::principal/denied (:type (ex-data e)))
           (throw e)
           (op-error! (str "Not authorized: " (op->name op) " (" (ex-message e) ")")
                      ::principal/denied 403 {:op op})))
       (catch Exception e
         (op-error! (str "Not authorized: " (op->name op) " (" (ex-message e) ")")
                    ::principal/denied 403 {:op op}))))

(defn authorize!
  "Throw unless `principal` may call `op` with `args` on `daemon`: the op's own
   declaration, then its `:also` checks. Anything that throws on the way denies."
  [daemon principal op args]
  (when-not (principal/local? principal)
    (fail-closed
     op
     #(let [request (authz-request daemon op args)]
        (check! daemon principal request)
        (when-let [also (:also (authz-decl op))]
          (doseq [[action resource] (also daemon args)]
            (check! daemon principal
                    {:op op :action action :resource resource
                       ;; A fork-pinned reviewer merges through its fork; the
                       ;; host still checks :merge on the actual parent.
                     :resolved (cond-> (resolve-resource daemon resource)
                                 (and (principal/pinned? principal)
                                      (= :room/merge op) (= :merge action))
                                 (assoc :via-room (get-in request [:resolved :room])))
                     :args args})))))))

(def unnamed-start-warning
  "What an MCP start without an `op-id` answers with (`warn-unnamed-start`)."
  (str "no op-id: a retry after a lost answer may start this work again; pass an op-id "
       "(a UUID you choose) to make a retry safe"))

(defn warn-unnamed-start
  "`result` of op `op` called over MCP with `args`: an op that starts work
   and takes an `op-id` (its spec has `:operation`) called without one
   answers with `unnamed-start-warning` in `:warnings`. Local calls do not
   come here: they stay silent."
  [op args result]
  (if (and (map? result) (:operation (get (operations) op)) (nil? (:op-id args)))
    (update result :warnings (fnil conj []) unnamed-start-warning)
    result))

(defn visible?
  "Whether `principal` may read `resource` (a listing's row) for `op`. A
   resolution that throws hides it."
  [daemon principal op resource]
  (or (principal/local? principal)
      (try (:allow? (principal/decide daemon principal
                                      {:op op :action :read :resource resource
                                       :resolved (resolve-resource daemon resource)}))
           (catch Exception _ false))))

(defn invoke
  "Run op `op` (a key of `operations`) with `args` (a keyword map) against
   `daemon` for `principal`: authorized first (`authorize!`; a 403 op error
   when denied), a listing filtered to what the principal may read. Returns
   the op's data result, or throws. The single call-path every binding uses.

   There is no default principal. A surface passes the one it authenticated
   (`dvergr.principal`); in-process code that holds the daemon (the REPL,
   room-run, the experiment runner) passes `principal/local-principal`.
   `daemon` is the running daemon or any host map; the seams read its
   `:config` `:auth`: a host without a dvergr daemon passes `{}` (or its
   config) and configures the seams with `principal/configure!`."
  [daemon principal op args]
  (host-lifetime/call daemon
                      (fn []
                        (when-not (map? principal)
                          (throw (ex-info "invoke needs a principal (dvergr.principal)" {:type ::no-principal :op op})))
                        (when (principal/forged-local? principal)
                          (op-error! "A principal of kind :local that is not the process's is refused"
                                     ::principal/denied 403 {:op op}))
                        (if-let [{:keys [impl]} (get (operations) op)]
                          (let [args (or args {})]
                            (refuse-invalid-arguments! op args)
                            (authorize! daemon principal op args)
                            (let [result (binding [*principal* principal]
                                           (if-let [operation-of (and (some? (:op-id args)) (:operation (get (operations) op)))]
                                             (run-operation daemon op operation-of args impl)
                                             (impl daemon args)))
                                  filt (:filter (authz-decl op))]
                              (if (and filt (not (principal/local? principal)))
                                (filt #(visible? daemon principal op %) result)
                                result)))
                          (throw (ex-info (str "Unknown op: " op) {:op op}))))))
