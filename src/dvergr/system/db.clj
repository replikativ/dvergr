(ns dvergr.system.db
  "The **system database** — dvergr's registry + identity backbone.

   A single Datahike DB (distinct from per-room message DBs and per-system
   stores) holding the durable answer to \"who exists, what systems exist, and
   what's attached to which room with which permission\":

   - `:party/*`   — unified identity for humans and agents.
   - `:system/*`  — the registry of attachable yggdrasil systems (KBs, repos, …),
                    each carrying its own store *scope*.
   - `:room/*`    — rooms as top-level projects (own message-DB scope + owner).
   - `:assignment/*` — actor roles and response policies within rooms.
   - `:grant/*`   — room↔system attachment edges, each with a permission.

   A room defaults to owning its own KB + repo (a `:grant` with `:owner`).
   Systems are attached/detached to *other* rooms at `:read` / `:read-write`
   on the fly — the durable record lives here; the live runtime attach/detach
   happens on the room's yggdrasil composite (spindel `register!` / `detach!`).
   Generalises simmis's `is.simm.model.system-db` from `:kb/*` to any `:system/*`."
  (:require [clojure.core.async :as async]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [datahike.api :as d]
            [dvergr.chat.schema :as cschema]
            [dvergr.portable :as portable]
            [dvergr.rooms.completion :as completion]
            [dvergr.runtime.threads :as threads]
            [dvergr.substrate.home-lock :as home-lock]
            [dvergr.substrate.paths :as paths]
            [dvergr.substrate.store-ids :as store-ids])
  (:import [java.nio.charset StandardCharsets]
           [java.util UUID]))

;; ---------------------------------------------------------------------------
;; Schema
;; ---------------------------------------------------------------------------

(def schema
  [;; --- Parties: humans and agents share one identity ---
   {:db/ident :party/id           :db/valueType :db.type/uuid    :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident :party/type         :db/valueType :db.type/keyword :db/cardinality :db.cardinality/one} ; :human | :agent
   {:db/ident :party/handle       :db/valueType :db.type/string  :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident :party/display-name :db/valueType :db.type/string  :db/cardinality :db.cardinality/one}
   {:db/ident :party/role         :db/valueType :db.type/keyword :db/cardinality :db.cardinality/one} ; :admin | :user
   {:db/ident :party/created      :db/valueType :db.type/instant :db/cardinality :db.cardinality/one}
   ;; agent fields
   {:db/ident :party/owner        :db/valueType :db.type/ref     :db/cardinality :db.cardinality/one} ; billing party
   {:db/ident :party/model        :db/valueType :db.type/string  :db/cardinality :db.cardinality/one}
   {:db/ident :party/provider     :db/valueType :db.type/keyword :db/cardinality :db.cardinality/one}
   {:db/ident :party/system-prompt :db/valueType :db.type/string :db/cardinality :db.cardinality/one}
   ;; human auth fields (minimal; extend per simmis later)
   {:db/ident :party/email        :db/valueType :db.type/string  :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident :party/password-hash :db/valueType :db.type/string :db/cardinality :db.cardinality/one}

   ;; --- Systems: attachable yggdrasil systems (KBs, repos, …) ---
   {:db/ident :system/id      :db/valueType :db.type/uuid    :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident :system/type    :db/valueType :db.type/keyword :db/cardinality :db.cardinality/one} ; :kb | :repo | …
   {:db/ident :system/name    :db/valueType :db.type/string  :db/cardinality :db.cardinality/one}
   {:db/ident :system/owner   :db/valueType :db.type/ref     :db/cardinality :db.cardinality/one} ; party
   {:db/ident :system/scope   :db/valueType :db.type/string  :db/cardinality :db.cardinality/one} ; db-scope uuid-str | repo path
   ;; Lifecycle intent only; executable policy is supplied by the trusted host
   ;; on create/open, never loaded from this registry or repository content.
   {:db/ident :system/repository-profile :db/valueType :db.type/keyword :db/cardinality :db.cardinality/one}
   {:db/ident :system/created :db/valueType :db.type/instant :db/cardinality :db.cardinality/one}

   ;; --- Rooms: top-level projects ---
   {:db/ident :room/id       :db/valueType :db.type/uuid    :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident :room/slug     :db/valueType :db.type/string  :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident :room/name     :db/valueType :db.type/string  :db/cardinality :db.cardinality/one}
   {:db/ident :room/type     :db/valueType :db.type/keyword :db/cardinality :db.cardinality/one}
   {:db/ident :room/owner    :db/valueType :db.type/ref     :db/cardinality :db.cardinality/one} ; party
   {:db/ident :room/db-scope :db/valueType :db.type/string  :db/cardinality :db.cardinality/one} ; own message DB
   {:db/ident :room/default-repository :db/valueType :db.type/ref :db/cardinality :db.cardinality/one
    :db/doc "Explicit default repository selected at provisioning; not inferred from grants or names."}
   {:db/ident :room/provisioning-state :db/valueType :db.type/keyword :db/cardinality :db.cardinality/one}
   {:db/ident :room/provisioning-version :db/valueType :db.type/long :db/cardinality :db.cardinality/one}
   {:db/ident :room/parties  :db/valueType :db.type/ref     :db/cardinality :db.cardinality/many} ; members
   {:db/ident :room/created  :db/valueType :db.type/instant :db/cardinality :db.cardinality/one}
   ;; a slug claimed by the principal (dvergr.principal) that creates a room over an op,
   ;; as pr-str of its id; claimed once (`claim-room!`) BEFORE the room is provisioned,
   ;; so a concurrent create of that slug loses before it touches the room
   {:db/ident :room-claim/slug    :db/valueType :db.type/string :db/cardinality :db.cardinality/one :db/unique :db.unique/value}
   {:db/ident :room-claim/creator :db/valueType :db.type/string :db/cardinality :db.cardinality/one}
   ;; the room the claim's create provisioned (set after it succeeded): only that room is the claimant's
   {:db/ident :room-claim/room    :db/valueType :db.type/uuid   :db/cardinality :db.cardinality/one}
   ;; RF5 S4: the room REGISTRY lives here (system-db) — these are the fields the
   ;; in-memory Room + UI need that aren't otherwise derivable. `parent-slug` keeps
   ;; the hierarchy as a plain slug (no chat-id impedance); telegram-chat-id keys
   ;; the channel lookup; agent-ids the default participants.
   {:db/ident :room/telegram-chat-id :db/valueType :db.type/long    :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident :room/agent-ids        :db/valueType :db.type/keyword :db/cardinality :db.cardinality/many}
   {:db/ident :room/parent-slug      :db/valueType :db.type/string  :db/cardinality :db.cardinality/one}
   ;; An archived room is no longer hydrated, listed or started; its row, grants
   ;; and stores are kept (history is kept, not deleted).
   {:db/ident :room/archived-at      :db/valueType :db.type/instant :db/cardinality :db.cardinality/one}

   ;; --- Grants: room↔system attachment with permission ---
   {:db/ident :grant/id         :db/valueType :db.type/uuid    :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident :grant/room       :db/valueType :db.type/ref     :db/cardinality :db.cardinality/one}
   {:db/ident :grant/system     :db/valueType :db.type/ref     :db/cardinality :db.cardinality/one}
   {:db/ident :grant/permission :db/valueType :db.type/keyword :db/cardinality :db.cardinality/one} ; :owner | :read | :read-write
   {:db/ident :grant/discarded? :db/valueType :db.type/boolean :db/cardinality :db.cardinality/one}
   {:db/ident :grant/staged?    :db/valueType :db.type/boolean :db/cardinality :db.cardinality/one}
   {:db/ident :grant/created    :db/valueType :db.type/instant :db/cardinality :db.cardinality/one}

   ;; --- Fork rows (spec F6a): one per `:ctx` fork, written through Spindel's
   ;; yggdrasil layer's journal, so boot cleanup after a crash reports an
   ;; interrupted settlement, deletes exactly the fork's branches and stores
   ;; and returns its wallet. Rooms and EDN values are stored as pr-str.
   {:db/ident :fork-row/id          :db/valueType :db.type/uuid    :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident :fork-row/room        :db/valueType :db.type/string  :db/cardinality :db.cardinality/one}
   {:db/ident :fork-row/parent-room :db/valueType :db.type/string  :db/cardinality :db.cardinality/one}
   {:db/ident :fork-row/origin-slug :db/valueType :db.type/string  :db/cardinality :db.cardinality/one}
   {:db/ident :fork-row/status      :db/valueType :db.type/keyword :db/cardinality :db.cardinality/one}
   {:db/ident :fork-row/operation   :db/valueType :db.type/keyword :db/cardinality :db.cardinality/one}
   {:db/ident :fork-row/locators    :db/valueType :db.type/string  :db/cardinality :db.cardinality/one}
   {:db/ident :fork-row/wallet      :db/valueType :db.type/string  :db/cardinality :db.cardinality/one}
   {:db/ident :fork-row/plan        :db/valueType :db.type/string  :db/cardinality :db.cardinality/one}
   {:db/ident :fork-row/done        :db/valueType :db.type/string  :db/cardinality :db.cardinality/one}
   {:db/ident :fork-row/updated     :db/valueType :db.type/instant :db/cardinality :db.cardinality/one}])

;; --- Actors: the global cast (humans + agents) ---
;; RF5 S3: identity is global (an actor spans rooms), so `:actor/*` lives in
;; system-db, NOT a room store. We reuse the canonical `actor-schema` (single
;; source of truth) rather than redeclaring the 11 attrs. `:party/*` above is
;; kept for now (human-auth fields email/password-hash that `:actor/*` lacks);
;; S5 reconciles the two.
(def actor-schema cschema/actor-schema)

;; --- Assignments: room-specific actor role + response policy ---
;; This is the canonical participation relation. `:room/agent-ids` remains as a
;; compatibility projection for existing room hydration and clients while they
;; move to assignments.
(def assignment-schema cschema/assignment-schema)

;; --- Pricing: the global model price list ---
;; RF5 S3: pricing is truly-global, read-mostly config (a model's price is the
;; same in every room), so it belongs in system-db. The live price source today
;; is the in-code model registry (`dvergr.model.registry/pricing-of`); this
;; durable `:pricing/*` family is the DB-backed override path (future use).
(def pricing-schema cschema/pricing-schema)

;; --- Tasks: the actor dispatch ledger ---
;; RF5 S3 (deviation from the per-room plan): a task is keyed by `:task/actor-id`
;; — it's the ASSIGNEE's inbox item (a human/external dispatched a skill), not a
;; room project artifact (the room-id is just provenance). Assignees are global
;; `:actor/*` rows here, so tasks live next to them: the inbox is one query (not
;; a fan-out), and `skills/dispatch!` reads the actor AND writes the task on ONE
;; conn (system-db) — resolving the S3a actor/task split. Low-volume, so no
;; meaningful write pressure on the thin glue.
(def task-schema cschema/task-dispatch-schema)

;; ---------------------------------------------------------------------------
;; Lifecycle — a plain (un-forked) Datahike at .dvergr/system-db
;; ---------------------------------------------------------------------------

(defn- cfg []
  (let [path (paths/system-db-dir)]
    {:store {:backend :file :path path
             :id (store-ids/store-id path store-ids/path-derived-default-charset)}
     :writer {:backend :self :writer-ownership :exclusive}
     :schema-flexibility :write}))

(defonce ^:private conn-atom (atom nil))

;; One first use at a time: concurrent first uses each created the store
;; ("Database already exists") or connected a writer of their own, whose
;; schema transactions then conflicted on the one store
;; (`:datahike/head-conflict` once the retries ran out).
(defonce ^:private conn-lock (Object.))

;; One writer process owns a home. A publication must observe the same
;; authorization and canonical inputs through dispatch. Room-local locks
;; would not exclude changes to a Memory shared by two rooms.
(defonce ^:private publication-lock (Object.))

(defn with-publication-fence! [f]
  (completion/call! #(locking publication-lock (f))))

(defn- transact!
  "`d/transact` on the system DB without the caller's bindings: a Datahike
   writer keeps the binding frame of the last transaction made through it
   until the next one (`threads/call-unbound`), and this connection lives as
   long as the process, so a Run writing its fork row kept its continuation,
   world and room reachable after its room closed."
  [conn tx]
  (with-publication-fence!
    (fn []
      (threads/call-unbound
       (fn []
         ;; Datahike can wrap an interrupted deref as a writer exception.
         ;; Wait on a plain completion signal, then consume the already
         ;; realized native result to preserve the exact failure semantics.
         (let [completed (promise)
               result (d/transact! conn tx)]
           (async/take! result (fn [_] (deliver completed true)))
           (completion/wait! completed)
           @result))))))

(defn- close-system! [conn]
  ;; This home owns the system store, including any other leases. A
  ;; plain release can return while accepted transactions still commit.
  ;; Retain a failed close for retry, even after a failed schema install.
  ;; No reader may acquire this connection again.
  (reset! conn-atom {:closing conn})
  (d/release conn {:release-all? true :sync? true})
  (reset! conn-atom nil))

(defn- open-system! []
  (when-let [closing (:closing @conn-atom)]
    (close-system! closing))
  ;; Even resolving the store id can create a file in this home.
  (home-lock/hold!)
  (let [c (cfg)]
    (when-not (d/database-exists? c) (d/create-database c))
    ;; The process-wide writer must not keep the first caller's bindings.
    (let [conn (try (threads/call-unbound #(d/connect c))
                    (catch clojure.lang.ExceptionInfo e
                      (throw (store-ids/identity-mismatch-hint (get-in c [:store :path]) e))))]
      (try
        (transact! conn (vec (concat schema actor-schema assignment-schema
                                     pricing-schema task-schema)))
        (catch Throwable t
          (try (close-system! conn)
               (catch Throwable close-error
                 (.addSuppressed close-error t)
                 (throw close-error)))
          (throw t)))
      (reset! conn-atom {:ready conn})
      conn)))

(defn get-conn
  "The system-DB connection, creating + migrating the store on first use."
  []
  (or (:ready @conn-atom)
      (locking conn-lock
        (or (:ready @conn-atom) (open-system!)))))

(defn reset-conn!
  "Drop the cached system-DB connection so the next `get-conn` reconnects at the
   *current* `paths/system-db-dir`, and claims the home's lock again. A stop
   calls it before it releases the home (`daemon/release-home!`); tests that
   re-root `dvergr.substrate.paths` to an isolated temp dir call it after
   `paths/set-home!`, so they neither read nor pollute the real `.dvergr`.

   Releases the connection: Datahike caches connections by store id, so an
   unreleased one would be handed out again for the same id, also after the
   home was moved."
  []
  (locking conn-lock
    (when-let [{:keys [ready closing]} @conn-atom]
      (close-system! (or ready closing)))))

(defn release-home!
  "After all other home users have joined, close the system writer and
   relinquish the home without a first open slipping between the two.
   A failed close keeps the lock for a retry."
  []
  (locking conn-lock
    (reset-conn!)
    (home-lock/release!)))

(defn- now [] (java.util.Date.))

;; ---------------------------------------------------------------------------
;; Parties
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Systems registry
;; ---------------------------------------------------------------------------

(defn register-system!
  "Register an attachable system (a KB, repo, …). `type` is `:kb`/`:repo`,
   `scope` is its store locator (a db-scope uuid string or a repo path),
   `owner-id` the owning party uuid. A repository may carry a keyword
   :repository-profile lifecycle intent; this does not install or run policy.
   Returns the system uuid."
  [{:keys [type name scope owner-id repository-profile] :as options}]
  (when (and (contains? options :repository-profile)
             (not (and (= :repo type) (keyword? repository-profile))))
    (throw (ex-info "Repository profile intent requires a repository and keyword"
                    {:type ::invalid-repository-profile})))
  (let [conn (get-conn)
        id   (java.util.UUID/randomUUID)
        owner (when owner-id [:party/id owner-id])]
    (transact! conn [(cond-> {:system/id id :system/type type :system/name name
                              :system/scope scope :system/created (now)}
                       owner (assoc :system/owner owner)
                       repository-profile (assoc :system/repository-profile repository-profile))])
    id))

(defn system-by-id [id]
  (d/q '[:find (pull ?e [*]) . :in $ ?id :where [?e :system/id ?id]] @(get-conn) id))

(defn all-systems
  "Every registered system `{:system/type :system/scope …}` — used to re-register
   them as yggdrasil systems on daemon boot (the composite is in-memory)."
  ([] (all-systems @(get-conn)))
  ([db]
   (d/q '[:find [(pull ?e [:system/id :system/type :system/scope :system/name :system/repository-profile]) ...]
          :where [?e :system/id]] db)))

(defn- foreign-scope
  "When `scope` is a store of another home's `systems/` directory: that store's
   counterpart under `systems-dir`, else nil."
  [scope systems-dir]
  (when (string? scope)
    (let [f (io/file scope)
          parent (.getParentFile f)]
      (when (and (.isAbsolute f) parent (= "systems" (.getName parent))
                 (not= (.getCanonicalFile parent) (.getCanonicalFile (io/file systems-dir))))
        (io/file systems-dir (.getName f))))))

(defn- legacy-ids
  "The store paths under `here` of a system of `type`, with the ids versions
   before store id files derived for them from the system's original `scope`."
  [type scope ^java.io.File here]
  (if (= :repo type)
    {(.getCanonicalPath (io/file here "datahike"))
     (store-ids/path-derived "dvergr-geschichte:" (.getCanonicalPath (io/file scope)))}
    {(str here) (store-ids/path-derived-default-charset scope)}))

(defn rehome-scopes!
  "Point every registered system whose scope is a store of another home's
   `systems/` directory at the same store under this home: the home was moved.
   Run before any room store is opened. A store that predates store id files
   gets the id that was derived from its original path recorded first, so it
   opens with the id it was created with.

   Throws when such a store is missing here while it still exists at its
   original place: opening it there would write into another home. One
   missing in both places is a stale entry and is left alone. Scopes outside a
   `systems/` directory (a drive's filesystem path) are not touched.
   Idempotent; returns the number of scopes rewritten."
  []
  (let [conn (get-conn)
        dir (paths/systems-dir)
        moved (for [{:system/keys [id scope type]} (all-systems)
                    :let [here (foreign-scope scope dir)]
                    :when here]
                {:id id :scope scope :type type :here here})
        elsewhere (filter #(and (not (.exists ^java.io.File (:here %))) (.exists (io/file (:scope %)))) moved)]
    (when (seq elsewhere)
      (throw (ex-info (str "This home's registry names stores of another home that are not here: "
                           (str/join ", " (map :scope elsewhere)))
                      {:type ::foreign-stores :scopes (mapv :scope elsewhere)})))
    (let [present (filter #(.exists ^java.io.File (:here %)) moved)]
      (doseq [{:keys [type scope here]} present
              [path id] (legacy-ids type scope here)]
        (store-ids/record! path id))
      (when (seq present)
        (transact! conn (vec (for [{:keys [id here]} present]
                               [:db/add [:system/id id] :system/scope (str here)]))))
      (count present))))

;; ---------------------------------------------------------------------------
;; Rooms (projects)
;; ---------------------------------------------------------------------------

(defn- create-room-tx [db entity supplied? repository-id]
  (let [existing (d/entity db [:room/slug (:room/slug entity)])
        repository (when (and supplied? (uuid? repository-id))
                     (d/entity db [:system/id repository-id]))]
    (when (and supplied? (not= :repo (:system/type repository)))
      (throw (ex-info "Default repository must identify an existing repository"
                      {:type ::invalid-default-repository})))
    (when (and existing supplied?
               (not= repository-id (get-in existing [:room/default-repository :system/id])))
      (throw (ex-info "Room refresh cannot configure or replace its default repository"
                      {:type ::default-repository-conflict})))
    [(cond-> entity
       existing (assoc :room/id (:room/id existing))
       supplied? (assoc :room/default-repository [:system/id repository-id]))]))

(defn create-room!
  "Create-or-update a room/project. `slug` is the natural key (upsert), so this
   is idempotent on re-provision. `db-scope` is its own message-DB locator;
   `owner-id` the owning party. RF5 S4: the registry fields (`type`,
   `telegram-chat-id`, `agent-ids`, `parent-slug`) live here too — the UI reads
   them straight off system-db, no chat-db. Returns the room uuid."
  [{:keys [slug name type db-scope owner-id telegram-chat-id agent-ids parent-slug default-repository-id]
    :as options}]
  (when-not (and (string? slug) (not (str/blank? slug)))
    (throw (ex-info "Room slug is required" {:type ::invalid-room})))
  (let [conn  (get-conn)
        ;; Upsert by slug: reuse the existing room-id if present so re-provision
        ;; (hydrate) doesn't mint a duplicate identity.
        id    (or (d/q '[:find ?id . :in $ ?s :where [?e :room/slug ?s] [?e :room/id ?id]]
                       @conn slug)
                  (java.util.UUID/randomUUID))
        owner (when owner-id [:party/id owner-id])]
    (let [entity (cond-> {:room/id id :room/slug slug :room/name (or name slug)
                          :room/type (or type :project) :room/created (now)}
                   db-scope         (assoc :room/db-scope db-scope)
                   owner            (assoc :room/owner owner)
                   telegram-chat-id (assoc :room/telegram-chat-id (long telegram-chat-id))
                   (seq agent-ids)  (assoc :room/agent-ids (set agent-ids))
                   parent-slug      (assoc :room/parent-slug parent-slug))
          report (transact! conn [[:db.fn/call create-room-tx entity
                                   (contains? options :default-repository-id) default-repository-id]])]
      (:room/id (d/entity (:db-after report) [:room/slug slug])))))

(defn default-repository
  "Explicit room-owned repository metadata, or nil. Never infer a default from
   grant ordering/name similarity. Missing links, wrong types, detached or weaker
   grants and ambiguous registry paths fail closed. Runtime binding is separate."
  ([room-id] (default-repository @(get-conn) room-id))
  ([db room-id]
   (when (uuid? room-id)
     (let [system (d/q '[:find (pull ?system [:system/id :system/type :system/name :system/scope :system/repository-profile]) .
                         :in $ ?id
                         :where [?room :room/id ?id]
                         [?room :room/default-repository ?system]
                         [?system :system/type :repo]
                         [?grant :grant/room ?room] [?grant :grant/system ?system]
                         [?grant :grant/permission :owner]] db room-id)
           path (:system/scope system)]
       (when (and (uuid? (:system/id system)) (string? path) (not (str/blank? path))
                  (= 1 (d/q '[:find (count ?system) . :in $ ?path
                              :where [?system :system/type :repo] [?system :system/scope ?path]] db path)))
         system)))))

;; The full registry projection — everything the in-memory Room/UI needs.
(def ^:private room-pull
  [:room/id :room/slug :room/name :room/type :room/db-scope
   :room/provisioning-state :room/provisioning-version
   :room/telegram-chat-id :room/agent-ids :room/parent-slug])

(defn room-by-slug [slug]
  (d/q '[:find (pull ?e [*]) . :in $ ?s :where [?e :room/slug ?s]] @(get-conn) slug))

(defn room-claim
  "The claim on slug `slug` (`claim-room!`): `{:creator :room}` (`:room` the
   uuid of the room its create provisioned, once it did), or nil."
  [slug]
  (when-let [e (d/q '[:find ?e . :in $ ?s :where [?e :room-claim/slug ?s]] @(get-conn) slug)]
    (let [{:room-claim/keys [creator room]} (d/pull @(get-conn) [:room-claim/creator :room-claim/room] e)]
      {:creator creator :room room})))

(defn claim-room!
  "Claim slug `slug` for `creator` (a string), unless it is claimed already
   (the slug is unique: a second claim fails in the transaction). Returns
   the claimant now recorded: `creator` when this claim won."
  [slug creator]
  (try (transact! (get-conn) [{:room-claim/slug slug :room-claim/creator creator}])
       (catch Exception _ nil))
  (:creator (room-claim slug)))

(defn claim-provisioned!
  "Record on the claim of `slug` the room its create provisioned (`room-id`)."
  [slug room-id]
  (when-let [e (d/q '[:find ?e . :in $ ?s :where [?e :room-claim/slug ?s]] @(get-conn) slug)]
    (transact! (get-conn) [{:db/id e :room-claim/room room-id}])))

(defn release-claim!
  "Drop the claim on `slug` (its create failed, the room was purged, or the
   process takes the slug over)."
  [slug]
  (when-let [e (d/q '[:find ?e . :in $ ?s :where [?e :room-claim/slug ?s]] @(get-conn) slug)]
    (transact! (get-conn) [[:db/retractEntity e]])))

(defn room-by-telegram-id
  "Registry row for a Telegram chat-id, or nil."
  [telegram-chat-id]
  (d/q '[:find (pull ?e [*]) . :in $ ?t :where [?e :room/telegram-chat-id ?t]]
       @(get-conn) (long telegram-chat-id)))

(defn add-room-agent!
  "Add `agent-id` to the legacy `:room/agent-ids` compatibility projection.
   New code should call `assign-room-actor!`, which writes both models."
  [slug agent-id]
  (transact! (get-conn) [{:room/slug slug :room/agent-ids agent-id}]))

;; ---------------------------------------------------------------------------
;; Room assignments
;; ---------------------------------------------------------------------------

(def assignment-roles
  "Roles understood by the generic room assignment contract."
  #{:lead :specialist :reviewer :observer})

(def response-policies
  "Automatic response policies. `:manual` actors remain addressable but are
   never awakened merely because a message was posted."
  #{:always :mention :manual})

(defn- assignment-id
  [room-id actor-id]
  (UUID/nameUUIDFromBytes
   (.getBytes (str "dvergr/assignment:" room-id ":" actor-id)
              StandardCharsets/UTF_8)))

(defn- read-config [config]
  (cond
    (map? config) config
    (string? config) (let [parsed (edn/read-string config)]
                       (if (map? parsed)
                         parsed
                         (throw (ex-info "Assignment config EDN must decode to a map"
                                         {:config config :decoded parsed}))))
    (nil? config) {}
    :else (throw (ex-info "Assignment config must be a map or EDN map string"
                          {:config config}))))

(defn- normalize-assignment [assignment]
  (when assignment
    {:assignment/id (:assignment/id assignment)
     :assignment/room-id (get-in assignment [:assignment/room :room/id])
     :assignment/room-slug (get-in assignment [:assignment/room :room/slug])
     :assignment/actor-id (get-in assignment [:assignment/actor :actor/id])
     :assignment/actor-name (get-in assignment [:assignment/actor :actor/name])
     :assignment/actor-kind (get-in assignment [:assignment/actor :actor/kind])
     :assignment/role (:assignment/role assignment)
     :assignment/response-policy (:assignment/response-policy assignment)
     :assignment/config (read-config (:assignment/config assignment))
     :assignment/created-at (:assignment/created-at assignment)
     :assignment/updated-at (:assignment/updated-at assignment)}))

(def ^:private assignment-pull
  [:assignment/id :assignment/role :assignment/response-policy
   :assignment/config :assignment/created-at :assignment/updated-at
   {:assignment/room [:room/id :room/slug]}
   {:assignment/actor [:actor/id :actor/name :actor/kind]}])

(defn- persisted-room-assignments [conn slug]
  (->> (d/q '[:find [(pull ?assignment ?pull) ...]
              :in $ ?slug ?pull
              :where
              [?room :room/slug ?slug]
              [?assignment :assignment/room ?room]]
            @conn slug assignment-pull)
       (map normalize-assignment)))

(defn room-assignments
  "Return every actor assignment for room `slug`, sorted by actor id.

   A pre-assignment `:room/agent-ids` member is returned as a read-only
   `:assignment/legacy? true` default (`:specialist`/`:always`). This keeps
   existing rooms dispatch-compatible without an eager migration. The first
   assignment edit materializes the canonical row."
  [slug]
  (let [conn (get-conn)
        room (room-by-slug slug)
        persisted (persisted-room-assignments conn slug)
        by-actor (into {} (map (juxt :assignment/actor-id identity)) persisted)
        legacy (for [actor-id (:room/agent-ids room)
                     :when (not (contains? by-actor actor-id))
                     :let [actor (d/q '[:find (pull ?actor [:actor/id :actor/name :actor/kind]) .
                                        :in $ ?id
                                        :where [?actor :actor/id ?id]]
                                      @conn actor-id)]]
                 {:assignment/id (assignment-id (:room/id room) actor-id)
                  :assignment/room-id (:room/id room)
                  :assignment/room-slug slug
                  :assignment/actor-id actor-id
                  :assignment/actor-name (:actor/name actor)
                  :assignment/actor-kind (:actor/kind actor)
                  :assignment/role :specialist
                  :assignment/response-policy :always
                  :assignment/config {}
                  :assignment/legacy? true})]
    (->> (concat persisted legacy)
         (sort-by (comp str :assignment/actor-id))
         vec)))

(defn assignment-for
  "The canonical or compatibility assignment for `[room-slug actor-id]`."
  [slug actor-id]
  (some #(when (= actor-id (:assignment/actor-id %)) %)
        (room-assignments slug)))

(defn assign-room-actor!
  "Create or update one room assignment and maintain `:room/agent-ids` as a
   compatibility projection. `opts` may contain `:role`, `:response-policy`
   and `:config`; omitted values preserve an existing canonical assignment or
   default to `:specialist`, `:always` and `{}`.

   The room and actor must already exist. Returns the normalized assignment."
  [slug actor-id {:keys [role response-policy config] :as opts}]
  (let [conn (get-conn)
        room (room-by-slug slug)
        actor (d/q '[:find (pull ?actor [:actor/id]) .
                     :in $ ?id
                     :where [?actor :actor/id ?id]]
                   @conn actor-id)]
    (when-not room
      (throw (ex-info "Cannot assign an actor to an unknown room"
                      {:room-slug slug :actor-id actor-id})))
    (when-not actor
      (throw (ex-info "Cannot assign an unknown actor"
                      {:room-slug slug :actor-id actor-id})))
    (let [existing (some #(when (and (= actor-id (:assignment/actor-id %))
                                     (not (:assignment/legacy? %))) %)
                         (persisted-room-assignments conn slug))
          role (or role (:assignment/role existing) :specialist)
          response-policy (or response-policy
                              (:assignment/response-policy existing)
                              :always)
          config (if (contains? opts :config)
                   (read-config config)
                   (or (:assignment/config existing) {}))
          timestamp (now)
          id (assignment-id (:room/id room) actor-id)]
      (when-not (contains? assignment-roles role)
        (throw (ex-info "Unknown room assignment role"
                        {:role role :allowed assignment-roles})))
      (when-not (contains? response-policies response-policy)
        (throw (ex-info "Unknown room response policy"
                        {:response-policy response-policy
                         :allowed response-policies})))
      (transact! conn
                 [(cond-> {:assignment/id id
                           :assignment/room [:room/id (:room/id room)]
                           :assignment/actor [:actor/id actor-id]
                           :assignment/role role
                           :assignment/response-policy response-policy
                           :assignment/config (pr-str config)
                           :assignment/updated-at timestamp}
                    (nil? existing) (assoc :assignment/created-at timestamp))
                  {:room/slug slug :room/agent-ids actor-id}])
      (assignment-for slug actor-id))))

(defn unassign-room-actor!
  "Remove the canonical assignment and its legacy room membership projection.
   Idempotent; returns true when either representation existed."
  [slug actor-id]
  (let [conn (get-conn)
        room (room-by-slug slug)
        assignment (assignment-for slug actor-id)
        room-eid (when room
                   (d/q '[:find ?room . :in $ ?id :where [?room :room/id ?id]]
                        @conn (:room/id room)))
        actor-eid (d/q '[:find ?actor . :in $ ?id :where [?actor :actor/id ?id]]
                       @conn actor-id)
        assignment-eid (when (and room-eid actor-eid)
                         (d/q '[:find ?assignment .
                                :in $ ?room ?actor
                                :where
                                [?assignment :assignment/room ?room]
                                [?assignment :assignment/actor ?actor]]
                              @conn room-eid actor-eid))
        tx (cond-> []
             assignment-eid (conj [:db/retractEntity assignment-eid])
             (and room-eid assignment)
             (conj [:db/retract room-eid :room/agent-ids actor-id]))]
    (when (seq tx) (transact! conn tx))
    (boolean assignment)))

(defn set-room-parent!
  "Set a room's parent (by slugs)."
  [child-slug parent-slug]
  (transact! (get-conn) [{:room/slug child-slug :room/parent-slug parent-slug}]))

(defn all-rooms
  "Every registered room that is not archived, fully projected (`room-pull`) —
   the authoritative registry the daemon hydrates from (RF5 S4) and recreates
   per-room ctxs for."
  []
  (d/q '[:find [(pull ?e ?pull) ...] :in $ ?pull
         :where [?e :room/id] (not [?e :room/archived-at _])] @(get-conn) room-pull))

(defn archived-room-slugs
  "The slugs of the archived rooms (not hydrated: their ledgers recover when
   they are admitted again)."
  []
  (d/q '[:find [?slug ...] :where [?e :room/archived-at _] [?e :room/slug ?slug]] @(get-conn)))

(defn archive-room!
  "Mark the room `room-id` archived: from now on it is neither hydrated nor
   listed. Nothing is retracted; its row, grants and stores stay. Idempotent."
  [room-id]
  (let [conn (get-conn)]
    (when (and (d/q '[:find ?e . :in $ ?id :where [?e :room/id ?id]] @conn room-id)
               (not (d/q '[:find ?t . :in $ ?id :where [?e :room/id ?id] [?e :room/archived-at ?t]]
                         @conn room-id)))
      (transact! conn [{:room/id room-id :room/archived-at (java.util.Date.)}]))
    true))

(defn unarchive-room!
  "Clear the archive mark of `room-id`: it is hydrated and listed again.
   Idempotent."
  [room-id]
  (let [conn (get-conn)]
    (when-let [[e t] (d/q '[:find [?e ?t] :in $ ?id :where [?e :room/id ?id] [?e :room/archived-at ?t]]
                          @conn room-id)]
      (transact! conn [[:db/retract e :room/archived-at t]]))
    true))

;; ---------------------------------------------------------------------------
;; Grants — attach / detach a system to a room with a permission
;; ---------------------------------------------------------------------------

(defn attach!
  "Attach `system-id` to `room-id` with `permission` (:owner/:read/:read-write).
   Idempotent on the [room system] pair (re-attaching updates the permission).
   Returns the grant uuid."
  [room-id system-id permission]
  (with-publication-fence!
    (fn []
      (let [conn     (get-conn)
            _ (when (d/q '[:find ?g . :in $ ?s
                           :where [?se :system/id ?s] [?g :grant/system ?se]
                           [?g :grant/staged? true]] @conn system-id)
                (throw (ex-info "A provisional store cannot be shared" {:type ::staged})))
            existing (d/q '[:find ?g . :in $ ?r ?s
                            :where [?g :grant/room ?re] [?re :room/id ?r]
                            [?g :grant/system ?se] [?se :system/id ?s]]
                          @conn room-id system-id)
            id       (java.util.UUID/randomUUID)]
        (if existing
          (do (transact! conn [{:db/id existing :grant/permission permission}])
              (d/q '[:find ?gid . :in $ ?g :where [?g :grant/id ?gid]] @conn existing))
          (do (transact! conn [{:grant/id id :grant/room [:room/id room-id]
                                :grant/system [:system/id system-id]
                                :grant/permission permission :grant/created (now)}])
              id))))))

(defn detach!
  "Remove the attachment of `system-id` from `room-id`. Returns true if a grant
   was removed."
  [room-id system-id]
  (let [conn (get-conn)
        g    (d/q '[:find ?g . :in $ ?r ?s
                    :where [?g :grant/room ?re] [?re :room/id ?r]
                    [?g :grant/system ?se] [?se :system/id ?s]]
                  @conn room-id system-id)]
    (when g (transact! conn [[:db/retractEntity g]]) true)))

(defn scope-registered?
  "Is a system with store locator `scope` registered (a granted store)?"
  [scope]
  (some? (d/q '[:find ?e . :in $ ?sc :where [?e :system/scope ?sc]] @(get-conn) scope)))

(defn delete-system-by-scope!
  "Detach the system whose `:system/scope` is `scope` from `room-id` and retract its
   system entity. Used to remove an agent-created room data DB. Returns true if a
   system was removed."
  [room-id scope]
  (let [conn (get-conn)
        sid  (d/q '[:find ?id . :in $ ?sc :where [?e :system/scope ?sc] [?e :system/id ?id]]
                  @conn scope)]
    (when sid
      (detach! room-id sid)
      (transact! conn [[:db/retractEntity [:system/id sid]]])
      true)))

(defn mounts-for-room
  "Host inventory. Staged owner grants are private until durable activation."
  ([room-id] (mounts-for-room @(get-conn) room-id))
  ([db room-id]
   (mapv (fn [[sys grant]]
           (cond-> {:system sys :permission (:grant/permission grant)}
             (:grant/discarded? grant) (assoc :discarded? true)
             (:grant/staged? grant) (assoc :staged? true)))
         (d/q '[:find (pull ?se [*]) (pull ?g [:grant/permission :grant/staged? :grant/discarded?])
                :in $ ?r
                :where [?g :grant/room ?re] [?re :room/id ?r]
                [?g :grant/system ?se] [?g :grant/permission _]]
              db room-id))))

(defn systems-for-room
  "Discover committed attachments only."
  ([room-id] (systems-for-room @(get-conn) room-id))
  ([db room-id] (filterv (complement :staged?) (mounts-for-room db room-id))))

(defn register-mail!
  "Called by the daemon under the publication fence on first explicit
   configuration. A removed grant must never be recreated on restart."
  [room-id name scope]
  (with-publication-fence!
    (fn []
      (let [conn (get-conn)
            id (random-uuid)]
        (when (or (some #(or (= scope (:system/scope %)) (= name (:system/name %))) (all-systems @conn))
                  (some #(= :mail (get-in % [:system :system/type])) (mounts-for-room @conn room-id)))
          (throw (ex-info "Mailbox identity is already in use" {:type ::conflicting-mailbox})))
        (transact! conn [{:db/id -1 :system/id id :system/type :mail
                          :system/name name :system/scope scope :system/created (now)}
                         {:grant/id (random-uuid) :grant/room [:room/id room-id] :grant/system -1
                          :grant/permission :read-write :grant/created (now)}])
        id))))

(defn stage-data!
  "Reserve a private database and its authority together. Called under the
   publication fence with an initialized store and an unguessable fresh id."
  [room-id {:keys [system-id name scope owner-id]}]
  (transact! (get-conn)
             [(cond-> {:db/id -1 :system/id system-id :system/type :data
                       :system/name name :system/scope scope :system/created (now)}
                owner-id (assoc :system/owner [:party/id owner-id]))
              {:grant/id (random-uuid) :grant/room [:room/id room-id] :grant/system -1
               :grant/permission :owner :grant/staged? true :grant/created (now)}]))

(defn mark-discarded! [room-id ids]
  (when (seq ids)
    (with-publication-fence!
      (fn []
        (let [conn (get-conn)
              grants (d/q '[:find [?g ...] :in $ ?room [?sid ...]
                            :where [?r :room/id ?room] [?s :system/id ?sid]
                            [?g :grant/system ?s] [?g :grant/room ?r]
                            [?g :grant/staged? true] [?g :grant/permission :owner]]
                          @conn room-id (vec ids))]
          (when (seq grants)
            (transact! conn (mapv #(vector :db/add % :grant/discarded? true) grants))))))))

(defn forget-discarded!
  "Only after positive physical deletion, under the same registry fence."
  [room-id system-id]
  (let [conn (get-conn)
        grant (d/q '[:find ?g . :in $ ?room ?sid
                     :where [?r :room/id ?room] [?s :system/id ?sid]
                     [?g :grant/system ?s] [?g :grant/room ?r] [?g :grant/permission :owner]
                     [?g :grant/staged? true] [?g :grant/discarded? true]]
                   @conn room-id system-id)]
    (when grant
      (transact! conn [[:db/retractEntity grant] [:db/retractEntity [:system/id system-id]]]))))

(defn check-data-names!
  "Two private stores can independently choose the same display name.
   No committed room may acquire both."
  [room-id ids]
  (let [ids (set ids)
        names (for [{:keys [system staged?]} (mounts-for-room @(get-conn) room-id)
                    :when (and (= :data (:system/type system))
                               (or (not staged?) (ids (:system/id system))))]
                (:system/name system))]
    (when-not (= (count names) (count (set names)))
      (throw (ex-info "Database name already in use" {:type ::name-conflict})))))

(defn activate-grants!
  "Make exactly the approved staged databases discoverable in one transaction.
   Existing grants need no update. A replay after a lost reply is a no-op."
  [room-id ids]
  (let [conn (get-conn)
        db @conn
        staged (d/q '[:find [?g ...] :in $ ?room [?sid ...]
                      :where [?r :room/id ?room] [?s :system/id ?sid]
                      [?g :grant/system ?s] [?g :grant/room ?r]
                      [?g :grant/staged? true] [?g :grant/permission :owner]]
                    db room-id (vec ids))]
    (when (seq staged)
      (check-data-names! room-id ids)
      (transact! conn (vec (mapcat #(cond-> [[:db/retract % :grant/staged? true]]
                                      (:grant/discarded? (d/entity db %))
                                      (conj [:db/retract % :grant/discarded? true]))
                                   staged))))))

(defn systems-for-room-of-type
  "Attached systems of a given `:system/type` (e.g. :kb or :repo) for a room."
  [room-id type]
  (filterv #(= type (get-in % [:system :system/type])) (systems-for-room room-id)))

(defn delete-room!
  "Retract a room, all its grants, and the given owned system entities (by uuid)
   from the registry. Attached (non-owned) systems are left intact; only the
   grants linking them to this room are removed. Returns the count retracted."
  [room-id owned-system-ids]
  (let [conn       (get-conn)
        room-eid   (d/q '[:find ?e . :in $ ?id :where [?e :room/id ?id]] @conn room-id)
        grant-eids (d/q '[:find [?g ...] :in $ ?id
                          :where [?g :grant/room ?re] [?re :room/id ?id]] @conn room-id)
        sys-eids   (when (seq owned-system-ids)
                     (d/q '[:find [?s ...] :in $ [?sid ...]
                            :where [?s :system/id ?sid]] @conn owned-system-ids))
        eids       (concat (when room-eid [room-eid]) grant-eids sys-eids)]
    (when (seq eids)
      (transact! conn (mapv (fn [e] [:db/retractEntity e]) eids)))
    (count eids)))

;; ---------------------------------------------------------------------------
;; Fork rows (F6a)

(def fork-row-terminal
  "Statuses after which a fork row needs no boot cleanup."
  #{:merged :discarded :cleaned})

(defn- edn-str [x] (portable/canonical-edn x))
(defn- read-edn [s] (when s (edn/read-string {:default tagged-literal} s)))

(defn- fork-row-out [e]
  (when e
    {:fork/id (:fork-row/id e)
     :room (read-edn (:fork-row/room e))
     :parent-room (read-edn (:fork-row/parent-room e))
     :origin-slug (:fork-row/origin-slug e)
     :status (:fork-row/status e)
     :operation (:fork-row/operation e)
     :locators (read-edn (:fork-row/locators e))
     :wallet (read-edn (:fork-row/wallet e))
     :plan (read-edn (:fork-row/plan e))
     :done (read-edn (:fork-row/done e))
     :updated (:fork-row/updated e)}))

(defn write-fork-row!
  "Upsert the durable row of fork `id`: `row` names any of `:room`,
   `:parent-room`, `:origin-slug`, `:status`, `:operation`, `:locators`,
   `:wallet`, `:plan`, `:done` (absent keys keep their value)."
  [id row]
  (transact! (get-conn)
             [(cond-> {:fork-row/id id :fork-row/updated (now)}
                (contains? row :room) (assoc :fork-row/room (edn-str (:room row)))
                (contains? row :parent-room) (assoc :fork-row/parent-room (edn-str (:parent-room row)))
                (:origin-slug row) (assoc :fork-row/origin-slug (:origin-slug row))
                (:status row) (assoc :fork-row/status (:status row))
                (:operation row) (assoc :fork-row/operation (:operation row))
                (contains? row :locators) (assoc :fork-row/locators (edn-str (:locators row)))
                (contains? row :wallet) (assoc :fork-row/wallet (edn-str (:wallet row)))
                (contains? row :plan) (assoc :fork-row/plan (edn-str (:plan row)))
                (contains? row :done) (assoc :fork-row/done (edn-str (:done row))))])
  nil)

(defn fork-row
  "The durable row of fork `id`, or nil."
  [id]
  (let [db @(get-conn)]
    (when-let [e (d/q '[:find ?e . :in $ ?id :where [?e :fork-row/id ?id]] db id)]
      (fork-row-out (d/pull db '[*] e)))))

(defn open-fork-rows
  "The fork rows that did not reach a terminal status (`fork-row-terminal`):
   what boot cleanup has to settle after a crash or a stop."
  []
  (let [db @(get-conn)]
    (->> (d/q '[:find [?e ...] :where [?e :fork-row/id _]] db)
         (map #(d/pull db '[*] %))
         (remove #(contains? fork-row-terminal (:fork-row/status %)))
         (mapv fork-row-out))))
