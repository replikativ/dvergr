(ns dvergr.rooms
  "Room CRUD and queries — unified with discourse Rooms.

   RF5 S4: the room REGISTRY (which rooms exist + their title/type/parent/
   telegram-chat-id/agent-ids) lives in the GLOBAL system-db (`dvergr.system.db`);
   each room's CONVERSATION lives in its OWN per-room messages store. There is no
   shared chat-db. `create-room!` provisions the room (system-db row + its own
   msgs/KB/repo systems on its own ctx) AND constructs the `dvergr.discourse.Room`
   with that per-room store, registering it for the TUI tree + sandbox + the rest.

   Usage:
     (hydrate-registry!)                 ; one-shot at daemon startup
     (create-room! {:title \"General\" :slug \"general\" :type :internal})
     ;; then post through the Room: (dvergr.discourse/post! room msg)"
  (:require [datahike.api :as dh]
            [clojure.string :as str]
            [dvergr.chat.schema :as schema]
            [dvergr.substrate.config :as config]
            [dvergr.substrate.repository-profile :as repository-profile]
            [dvergr.discourse :as d]
            [dvergr.room.store :as rstore]
            [dvergr.system.rooms :as srooms]
            [dvergr.system.db :as sdb]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.room.registry :as rreg]
            [dvergr.runtime.ctx :as rctx]
            [org.replikativ.spindel.v2.core :as v2]
            [dvergr.agent.run :as agent-run]
            [dvergr.chat.schema :as chat-schema]
            [taoensso.telemere :as tel]
            [dvergr.resource.recovery :as recovery]))

;; create-room! / join-agent! both call into discourse-join!, defined
;; further down. Declare it here so create-room! can resolve it at
;; compile time.
(declare discourse-join!)

(defn room-store
  "A DatahikeStore for `slug`'s OWN per-room messages store — wrapping the
   `room-msgs-*` yggdrasil conn of world `w` (fork-aware), so the room's
   conversation forks/merges with it (RF5). nil if the room isn't provisioned
   with a `:msgs` system."
  [w slug]
  (some-> (srooms/msgs-conn-for-slug w slug) (datahike-store/make)))

;; ============================================================================
;; Room CRUD
;; ============================================================================

(defn- register-live-room!
  [{:keys [title slug type telegram-chat-id agent-ids parent-id]} room-ctx]
  (let [store (when room-ctx (room-store room-ctx slug))]
    (when-not store
      (throw (ex-info (str "Room " slug " has no "
                           (if room-ctx "messages store" "execution context") " after provisioning")
                      {:slug slug :room-ctx? (some? room-ctx)})))
    (tel/log! {:id :rooms/created :data {:slug slug}} "Room created")
    (let [room (d/make-room {:id (rstore/slug->room-id slug) :slug slug :title (or title slug)
                             :parent-id parent-id :ctx room-ctx :store store
                             :meta (cond-> {:type (or type :internal) :chat-id (srooms/msgs-chat-id slug)
                                            :agent-ids (set agent-ids)}
                                     telegram-chat-id (assoc :telegram-chat-id telegram-chat-id))})]
      (doseq [aid (seq agent-ids)]
        (discourse-join! room aid))
      room)))

;; Process-native constructor coordination, never forkable application state.
(defonce ^:private prepared-registration-lock (Object.))

(defn registration-ready?
  "HOST-only readiness observation, not authorization or a lease. A trusted
   profile may attest a legacy nil/nil Room against immutable control and actual
   prepared repository snapshots. Its synchronous predicate must be read-only;
   only literal true admits. Ordinary legacy and ready/v1 semantics are retained.
   Caller excludes root teardown/hydration. No authored-file parse is required."
  [control room-id {:keys [repository-profiles]}]
  (when (v2/active-run)
    (throw (ex-info "Room readiness is read on a host thread" {:type ::requires-host})))
  (let [row (when (uuid? room-id)
              (dh/pull control '[:room/id :room/slug :room/archived-at
                                 :room/provisioning-state :room/provisioning-version
                                 {:room/default-repository [:system/repository-profile]}] [:room/id room-id]))
        state (:room/provisioning-state row) version (:room/provisioning-version row)
        profile (get-in row [:room/default-repository :system/repository-profile])]
    (boolean
     (and (:room/id row) (string? (:room/slug row)) (not (str/blank? (:room/slug row)))
          (nil? (:room/archived-at row))
          (or (and (= 1 version) (= :ready state))
              (and (nil? state) (nil? version)
                   (or (nil? profile)
                       (when (get-in repository-profiles [profile :legacy-room-ready?])
                         (let [hooks (repository-profile/resolve! repository-profiles profile)
                               ctx (srooms/room-ctx-for room-id)
                               _ (when-not (and ctx (rctx/world-token ctx))
                                   (throw (ex-info "Canonical prepared Room context required"
                                                   {:type ::not-prepared :room/id room-id})))
                               workspace (srooms/default-workspace control room-id)
                               conn (:conn workspace)
                               repository @conn
                               ready? ((:legacy-room-ready? hooks) control room-id repository)
                               current-repository @conn
                               current @(sdb/get-conn)]
                           (and (true? ready?)
                                (= (dh/commit-id control) (dh/commit-id current))
                                (= (:max-tx control) (:max-tx current))
                                (= (dh/commit-id repository) (dh/commit-id current-repository))
                                (= (:max-tx repository) (:max-tx current-repository))
                                (identical? ctx (srooms/room-ctx-for room-id))
                                (identical? conn (:conn (srooms/default-workspace current room-id)))))))))))))

(defn register-prepared-room!
  "HOST ONLY: register ONE already-prepared persistent Room, without provisioning
   or rewriting control metadata. Returns its live Room. Reuses only an exact
   canonical incarnation. Must not overlap root teardown/hydration.

   A started constructor can already own bus pumps even if it throws. Preserve
   that failure in the existing preparation-owner gate and attempt to close new
   Run admission. A failed fence remains explicitly uncertain; no automatic
   retry, drain or compensating teardown. Not a
   transport/authorization or migration API."
  ([room-id] (register-prepared-room! room-id {}))
  ([room-id options]
   (when-not (and (map? options) (every? #{:repository-profiles} (keys options)))
     (throw (ex-info "Invalid host registration options" {:type ::invalid-registration-options})))
   (when (v2/active-run)
     (throw (ex-info "Prepared Room registration runs on a host thread" {:type ::requires-host})))
   (when-not (uuid? room-id) (throw (ex-info "Persistent Room UUID required" {:type ::invalid-room-id})))
   (locking prepared-registration-lock
     (let [control @(sdb/get-conn)
           eid (dh/q '[:find ?room . :in $ ?id :where [?room :room/id ?id]] control room-id)
           agents (when eid (vec (take 257 (dh/datoms control :eavt eid :room/agent-ids))))
           _ (when (> (count agents) 256)
               (throw (ex-info "Prepared Room has too many configured agents" {:type ::too-many-agents :room/id room-id})))
           row (when eid (assoc (dh/pull control
                                         '[:room/id :room/slug :room/name :room/type :room/archived-at
                                           :room/provisioning-state :room/provisioning-version
                                           :room/parent-slug :room/telegram-chat-id
                                           {:room/default-repository [:system/repository-profile]}] eid)
                                :room/agent-ids (mapv :v agents)))
           slug (:room/slug row)
           _ (when-not (registration-ready? control room-id options)
               (throw (ex-info "Persistent Room is not ready for registration" {:type ::not-ready :room/id room-id})))
           ctx (srooms/room-ctx-for room-id)
           _ (when-not (and ctx (rctx/world-token ctx))
               (throw (ex-info "Canonical prepared Room context required" {:type ::not-prepared :room/id room-id})))
           conn (srooms/room-msgs-conn ctx room-id)
          ;; Independently verify seeded durable identity: make-room's store
          ;; metadata writer currently logs/swallow failures, not an ACK proof.
           snapshot (when conn @conn)
           _ (when-not (and snapshot (srooms/canonical-messages-identity? snapshot slug))
               (throw (ex-info "Prepared messages identity is unavailable" {:type ::invalid-messages :room/id room-id})))
           id (rstore/slug->room-id slug)
           same? (fn [room]
                   (and (= id (:id room)) (= slug (:slug room)) (identical? ctx (:ctx room))
                        (identical? conn (get-in room [:store :conn]))
                        (instance? clojure.lang.IDeref (:meta room))
                        (= (srooms/msgs-chat-id slug) (:chat-id @(:meta room)))))]
       (if-let [existing (rreg/lookup id)]
         (if (same? existing) (srooms/bind-runtime-room! room-id existing)
             (throw (ex-info "Another Room incarnation is already registered" {:type ::foreign-registration :room/id room-id})))
         (try
           (let [room (register-live-room!
                       {:slug slug :title (:room/name row) :type (:room/type row)
                        :parent-id (some-> (:room/parent-slug row) rstore/slug->room-id)
                        :telegram-chat-id (:room/telegram-chat-id row) :agent-ids (:room/agent-ids row)} ctx)]
             (when-not (and (same? room) (identical? room (rreg/lookup id))
                            (identical? ctx (srooms/room-ctx-for room-id)))
               (throw (ex-info "Room registration did not preserve its canonical owner" {:type ::registration-mismatch})))
             (srooms/bind-runtime-room! room-id room))
           (catch Throwable error
             (let [held (srooms/retain-room-registration-failure! room-id ctx error)]
               (try (agent-run/close-room-admission! {:id id :ctx ctx})
                    (catch Throwable fence-error (.addSuppressed held fence-error)))
               (throw held)))))))))

(defn create-room!
  "Create a new room: Datahike entity AND discourse.Room registration.

   The discourse Room is built with a DatahikeStore so every message
   posted via `discourse/post!` (or this ns's `post-message!`) is
   persisted to the same `:message/*` schema that's been the store
   format all along.

   Opts:
     :title            - Display title
     :slug             - URL-friendly identifier (unique)
     :type             - :telegram-mirror or :internal
     :telegram-chat-id - Telegram chat ID (for mirrors, long)
     :agent-ids        - Set of agent keywords participating
     :parent-id        - Parent room id (keyword) or slug (string) for
                          nesting. Defaults to the global room (boardroom)
                          unless the room being created IS the global room.
                          Pass false to opt out.
     :ctx              - ignored: the room gets a world of its own at
                          provisioning (rooms are independent worlds)
     :repo-source      - Local checkout or Git URL the room's repository is
                          cloned from (default: the sandbox stdlib);
                          :repo-branch picks a local checkout's branch

   Returns the room-id (slug keyword) of the created room. Callers who need the
   discourse Room can look it up via `(dvergr.room.registry/lookup room-id)`.

   Throws when provisioning fails (e.g. the repository cannot be cloned), or when the
   provisioned room has no execution context or messages store: a room that
   cannot be provisioned is never returned half made."
  [{:keys [title slug type telegram-chat-id agent-ids parent-id repo-source repo-branch]
    :or   {parent-id :default}}]
  (when (v2/active-run)
    (throw (ex-info "create-room! provisions on a host thread" {:type ::requires-host :slug slug})))
  (let [global-slug (or (:global-room-slug (config/config)) "boardroom")
        ;; Resolve parent-id:
        ;;   :default → global room (unless THIS room is the global room)
        ;;   false     → no parent (opt-out)
        ;;   string    → treat as slug
        ;;   keyword   → treat as room-id
        parent-kw (cond
                    (= parent-id :default)
                    (when (not= slug global-slug)
                      (rstore/slug->room-id global-slug))
                    (false? parent-id) nil
                    (string? parent-id) (rstore/slug->room-id parent-id)
                    (keyword? parent-id) parent-id
                    :else nil)
        parent-slug (some-> parent-kw rstore/room-id->slug)]
    ;; Provision the room as a project in the system DB — its own messages store +
    ;; KB + repo as yggdrasil systems on the room's OWN execution context (RF5 S2).
    ;; The system-db room row IS the registry (RF5 S4), carrying the registry
    ;; fields. Returns the room's ctx; forking it branches only the room's systems.
    ;; A room that cannot be provisioned fails loudly: returning its id with
    ;; nothing (or half of it) provisioned leaves the caller a room that
    ;; looks created, but does not register, persist or run.
    (let [prov     (try (srooms/provision-room!
                         (cond-> {:slug slug :name (or title slug)
                                  :type (or type :internal)}
                           telegram-chat-id (assoc :telegram-chat-id telegram-chat-id)
                           (seq agent-ids)  (assoc :agent-ids (set agent-ids))
                           parent-slug      (assoc :parent-slug parent-slug)
                           repo-source      (assoc :repo-source repo-source)
                           repo-branch      (assoc :repo-branch repo-branch)))
                        (catch Throwable t
                          (tel/log! {:level :error :id :rooms/provisioning-failed
                                     :data {:slug slug :error (ex-message t)}}
                                    "Room provisioning failed")
                          (throw (ex-info (str "Room " slug " could not be provisioned: " (ex-message t))
                                          {:slug slug :repo-source repo-source} t))))
          room-ctx (:room-ctx prov)]
      (register-live-room! {:slug slug :title title :type type :parent-id parent-kw
                            :telegram-chat-id telegram-chat-id :agent-ids agent-ids} room-ctx))
    (rstore/slug->room-id slug)))

(defn- discard-forks!
  "Discard every unsettled `:ctx` fork of `room` (F11). Returns nil, or the
   refusal of the first one that did not discard."
  [room]
  (some (fn [fork]
          (let [{:keys [outcome] :as r} (d/discard-outcome fork)]
            (when-not (= :discarded outcome)
              {:ok? false :error (str "Fork " (name (:id fork)) " of " (:slug room) " did not discard: "
                                      (or (some-> r :settlement :op name) (name outcome)))
               :forks [(:id fork)]})))
        (d/unsettled-forks room)))

(defn archive-room!
  "Retire `room`: close its live runtime and mark it archived in the registry, so
   it is not hydrated again at the next boot. Its conversation, records, ledger
   and stores are kept: history is kept, not deleted. What deleting a room does
   (the TUI's `d`, the web's delete, `room_delete`, the sandbox's `delete!`);
   `unarchive-room!` brings it back and `purge-room!` removes it for good.

   A room with unsettled `:ctx` forks (closed ones included: they stay
   reviewable, F11) is refused unless `:discard-forks?` asks to discard them
   first: `{:ok? false :error … :forks [fork-id …]}` (D3).
   Returns {:ok? true} or {:ok? false :error …}."
  ([room] (archive-room! room {}))
  ([room {:keys [discard-forks?]}]
   (try
     (let [forks (when room (d/unsettled-forks room))]
       (cond
         (and (seq forks) (not discard-forks?))
         {:ok? false
          :error (str "Room " (:slug room) " has " (count forks) " unsettled fork(s); merge or discard "
                      "them, or delete it with its forks discarded")
          :forks (mapv :id forks)}

         :else
         (or (when (seq forks) (discard-forks! room))
             (if-let [stuck (when room (d/close-room! room))]
               ;; the room's close missed its deadline: it stays live and unarchived
               {:ok? false :error (str "Room " (:slug room) " did not stop in time; retry")
                :open (:open stuck)}
               (do (locking prepared-registration-lock
                     (when-let [row (some->> room :slug sdb/room-by-slug)]
                       (when (rreg/lookup (:id room))
                         (throw (ex-info "Room was replaced during archive" {:slug (:slug room)})))
                       (sdb/archive-room! (:room/id row))
                       (srooms/release-archived-room! (:room/id row) room d/default-close-deadline-ms)))
                   {:ok? true})))))
     (catch Throwable t {:ok? false :error (.getMessage t)}))))

(defn recover-ledgers!
  "Boot, after `srooms/hydrate-rooms!` and before `hydrate-registry!`: the
   cold-start recovery barrier (`dvergr.resource.recovery/ensure-ledger-recovered!`)
   of every hydrated Room's ledger, so every one completes before any Room
   admits work again. A Room whose recovery fails is not admitted; its
   construction in `hydrate-registry!` tries again and, failing, leaves it
   unloaded. Returns the boot report, also logged: `:recovered` and
   `:failed` slugs, and the `:archived` ones, whose ledgers recover when they
   are admitted again."
  []
  (let [report (reduce
                (fn [report {:room/keys [slug]}]
                  (if-let [store (some-> (sdb/room-by-slug slug) :room/id srooms/room-ctx-for (room-store slug))]
                    (try (recovery/ensure-ledger-recovered!
                          {:id (rstore/slug->room-id slug) :store store})
                         (update report :recovered conj slug)
                         (catch Throwable _ (update report :failed conj slug)))
                    report))
                {:recovered [] :failed []
                 :archived (into {} (map (fn [slug] [slug :recovers-on-re-admission])) (sdb/archived-room-slugs))}
                (sdb/all-rooms))]
    (tel/log! {:level (if (seq (:failed report)) :warn :info) :id :rooms/ledgers-recovered :data report}
              "Boot: the hydrated Rooms' ledgers recovered before any admits work")
    report))

(defn released-ledgers
  "The ledgers of the Room stores `srooms/release-room-stores!` releases:
   each held Room context's own messages store. What a shutdown drains
   (`dvergr.orchestration.daemon/release-rooms!`)."
  []
  (into #{}
        (keep (fn [[id ctx]] (some-> (srooms/room-msgs-conn ctx id) datahike-store/make rstore/-ledger-id)))
        (srooms/room-contexts)))

(defn hydrate-registry!
  "For each room in the system-db registry (RF5 S4), build a discourse.Room
   backed by its OWN per-room messages store and register it. Idempotent —
   re-running just refreshes registry entries. Call once at daemon startup,
   AFTER `srooms/hydrate-rooms!` has rebuilt each room's world + systems.
   Host only."
  ([] (hydrate-registry! {}))
  ([options]
   (when-not (and (map? options) (every? #{:repository-profiles} (keys options)))
     (throw (ex-info "Invalid host registration options" {:type ::invalid-registration-options})))
   (when (v2/active-run)
     (throw (ex-info "Room hydration runs on a host thread" {:type ::requires-host})))
   (do
     (let [rooms (sdb/all-rooms)]
       (doseq [{:room/keys [slug name type telegram-chat-id agent-ids parent-slug]} rooms]
         (let [id (rstore/slug->room-id slug)]
           (when-not (rreg/lookup id)
            ;; Ensure the room's systems (msgs/KB/repo) exist on its OWN ctx
            ;; (idempotent — returns the existing room-ctx for hydrated rooms).
            ;; A room whose hydration failed stays unloaded: a stand-in on the
            ;; daemon ctx without its messages store would register, run and
            ;; lose everything it was told.
             (let [[prov error] (try
                                  (let [prepared (srooms/provision-room! {:slug slug :name name})
                                        room-id (:room/id (sdb/room-by-slug slug))
                                        prepared-ctx (:room-ctx prepared)
                                        canonical (srooms/room-ctx-for room-id)]
                                    (when-not (and prepared-ctx (identical? prepared-ctx canonical)
                                                   (rctx/world-token prepared-ctx))
                                      (throw (ex-info "Canonical prepared Room context required"
                                                      {:type ::not-prepared :room/id room-id})))
                                    (when-not (registration-ready? @(sdb/get-conn) room-id options)
                                      (throw (ex-info "Persistent Room is not ready for registration"
                                                      {:type ::not-ready :room/id room-id})))
                                    [prepared nil])
                                  (catch Throwable t [nil t]))
                   room-ctx (:room-ctx prov)
                   store    (when room-ctx
                              (room-store room-ctx slug))]
               (if-not store
                 (tel/log! {:level :error :id :rooms/not-loaded
                            :data {:slug slug :error (some-> error ex-message)
                                   :room-ctx? (some? room-ctx)}}
                           "Room not loaded: its context or messages store is unavailable")
                 ;; what the previous daemon left running has no owner now:
                 ;; mark it before the Room is built and admits new work
                 (let [_ (try (some-> (srooms/msgs-conn-for-slug room-ctx slug)
                                      (chat-schema/close-orphaned-tool-calls!))
                              (catch Throwable t
                                (tel/log! {:level :warn :id :rooms/reconcile-tool-calls-failed
                                           :data {:slug slug :error (ex-message t)}}
                                          "Could not close orphaned tool calls")))
                       orphans (try (agent-run/reconcile-orphaned-runs! {:id id :store store})
                                    (catch Throwable t
                                      (tel/log! {:level :warn :id :rooms/reconcile-failed
                                                 :data {:slug slug :error (ex-message t)}}
                                                "Could not reconcile orphaned Runs")
                                      []))]
                   (when (seq orphans)
                     (tel/log! {:level :info :id :rooms/orphaned-runs
                                :data {:slug slug :runs (count orphans)}}
                               "Failed Runs the previous process left running"))
                   (try
                                 (d/make-room {:id        id
                                               :slug      slug
                                               :title     (or name slug)
                                               :parent-id (some-> parent-slug rstore/slug->room-id)
                                               :ctx       room-ctx
                                               :store     store
                                               :meta      (cond-> {:chat-id (srooms/msgs-chat-id slug)}
                                                            type             (assoc :type type)
                                                            (seq agent-ids)  (assoc :agent-ids (set agent-ids))
                                                            telegram-chat-id (assoc :telegram-chat-id telegram-chat-id))})
                                 (catch Throwable t
                                   ;; its ledger did not recover: not admitted
                                   (tel/log! {:level :error :id :rooms/not-loaded
                                              :data {:slug slug :error (ex-message t)}}
                                             "Room not loaded: its ledger did not recover")))
                   nil))))))
       (tel/log! {:id :rooms/registry-hydrated :data {:count (count rooms)}}
                 "Hydrated room registry")))))

(defn get-room-by-slug
  "Registry row for `slug` from system-db (RF5 S4), or nil."
  [slug]
  (sdb/room-by-slug slug))

(defn get-room-by-telegram-id
  "Registry row for a Telegram chat-id from system-db (RF5 S4), or nil."
  [telegram-chat-id]
  (sdb/room-by-telegram-id telegram-chat-id))

(defn list-rooms
  "All registry rows from system-db (RF5 S4), optionally filtered by `:type`."
  [& {:keys [type]}]
  (cond->> (sdb/all-rooms)
    type (filter #(= type (:room/type %)))))

;; ============================================================================
;; Messages
;; ============================================================================

(defn post-to-slug!
  "Post a message directly into room `slug`'s OWN messages store (RF5 S4) — the
   per-room conn (in world `w`) + conversation chat-id are resolved here.
   No-op (nil) if the room isn't provisioned.

   New code should prefer `(dvergr.discourse/post! room …)` (bus-routed: it
   appends durably AND agents react). This direct path writes only the room
   log, and nothing in dvergr calls it.

   Opts: :content :role(:user) :source-user :source-username :source-user-id."
  [w slug {:keys [content role source-user source-username source-user-id]}]
  (when-let [conn (srooms/msgs-conn-for-slug w slug)]
    (let [cid (srooms/msgs-chat-id slug)
          msg (cond-> (schema/create-message-entity
                       {:chat-id cid :role (or role :user) :content content})
                source-user     (assoc :message/source-user source-user)
                source-username (assoc :message/source-username source-username)
                source-user-id  (assoc :message/source-user-id (long source-user-id)))]
      (dh/transact conn [msg {:db/id [:chat/id cid] :chat/updated-at (java.util.Date.)}]))))

;; ============================================================================
;; Agent membership — Datahike metadata + actual discourse join
;; ============================================================================

(defn- find-live-participant
  "Find a live Participant for `agent-id` in any registered room — used to
   clone it via its :factory into another room. Presence == room
   membership; nil if the agent isn't currently running anywhere."
  [agent-id]
  (some (fn [room] (get @(:participants room) agent-id))
        (rreg/list-rooms)))

(defn- discourse-join!
  "Find the running agent's Participant, clone it via :factory into the
   target Room's ctx, and join. No-op if the agent isn't running. Returns
   true if joined, false otherwise."
  [room agent-id]
  (when room
    (let [p   (find-live-participant agent-id)
          fac (some-> p :factory)]
      (cond
        (nil? p)
        (do (tel/log! {:level :warn :id :rooms/join-agent-not-running
                       :data  {:room-id (:id room) :agent-id agent-id}})
            false)

        (nil? fac)
        (do (tel/log! {:level :warn :id :rooms/join-agent-no-factory
                       :data  {:room-id (:id room) :agent-id agent-id}})
            false)

        ;; Already present — don't double-join
        (contains? @(:participants room) agent-id)
        true

        :else
        (do (d/join room (fac (:ctx room)))
            true)))))

(defn- ->slug
  "Coerce a room ref (Room / room-id keyword / slug string) to its slug string."
  [room-ref]
  (cond
    (and (map? room-ref) (:slug room-ref)) (:slug room-ref)
    (keyword? room-ref) (rstore/room-id->slug room-ref)
    (string? room-ref)  room-ref))

(defn join-agent!
  "Join `agent-id` to `room-ref` (a Room, room-id keyword, or slug):
   - Persists a first-class room assignment in the system-db and maintains
     `:room/agent-ids` as a compatibility projection.
   - If the agent is running AND the discourse Room is registered, clones its
     Participant via `:factory` and joins it so it actually receives messages.

   Optional assignment opts are `:role`, `:response-policy` and `:config`.
   Returns the durable assignment alongside the runtime join result."
  ([room-ref agent-id]
   (join-agent! room-ref agent-id {}))
  ([room-ref agent-id assignment-opts]
   (let [slug (->slug room-ref)
         agent-id (if (keyword? agent-id) agent-id (keyword agent-id))
         assignment (when slug
                      (try
                        (sdb/assign-room-actor! slug agent-id assignment-opts)
                        (catch clojure.lang.ExceptionInfo e
                          ;; Historical callers could record a not-yet-running
                          ;; agent id before its actor row existed. Preserve that
                          ;; boot ordering as a compatibility membership; it is
                          ;; exposed as `:assignment/legacy?` until materialized.
                          (if (= "Cannot assign an unknown actor" (.getMessage e))
                            (do (sdb/add-room-agent! slug agent-id)
                                (sdb/assignment-for slug agent-id))
                            (throw e)))))
         room (when slug (rreg/lookup (rstore/slug->room-id slug)))
         d-joined? (discourse-join! room agent-id)]
     {:joined? true :discourse-joined? d-joined? :agent-id agent-id
      :assignment assignment :room (:id room)})))

(defn leave-agent!
  "Remove `agent-id` from `room-ref`'s assignment and compatibility membership.
   (Discourse-level leave is not automatic — the Participant stays joined until
   the daemon restarts.)"
  [room-ref agent-id]
  (when-let [slug (->slug room-ref)]
    (sdb/unassign-room-actor!
     slug (if (keyword? agent-id) agent-id (keyword agent-id)))))

(defn set-parent!
  "Set the parent of `child-ref` to `parent-ref` (Rooms, room-ids, or slugs) in
   the system-db registry."
  [child-ref parent-ref]
  (let [c (->slug child-ref) p (->slug parent-ref)]
    (when (and c p) (sdb/set-room-parent! c p))))

(defn unarchive-room!
  "Hydrate `slug` on its own world and readmit it with its durable history.
   Host options supply repository profiles as for boot hydration."
  ([slug] (unarchive-room! slug {}))
  ([slug options]
   (try
     (when (v2/active-run)
       (throw (ex-info "Room hydration runs on a host thread" {:type ::requires-host})))
     (locking prepared-registration-lock
       (if-let [{:room/keys [id archived-at] :as row} (sdb/room-by-slug slug)]
         (do (when (or archived-at (nil? (rreg/lookup (rstore/slug->room-id slug))))
               (when archived-at
                 (srooms/release-archived-room! id nil d/default-close-deadline-ms))
               (let [ctx (srooms/hydrate-room! row options)]
                 (when (v2/complete? ctx)
                   (throw (ex-info "Room hydration still holds a closed world" {:type ::not-prepared :room/id id})))
                 (sdb/unarchive-room! id)
                 (try
                   (register-prepared-room! id options)
                   (catch Throwable error
                     (when archived-at (sdb/archive-room! id))
                     (throw error)))))
             {:ok? true})
         {:ok? false :error (str "No room " slug)}))
     (catch Throwable t {:ok? false :error (ex-message t)}))))

(defn purge-room!
  "Remove the archived room `slug` for good: its registry entry, its grants and
   the systems it owns (messages, knowledge base, repository), stores
   included; attached systems it does not own are only detached. Refuses a room
   that is not archived: archiving first is what makes a purge deliberate.
   Irreversible. Returns {:ok? true :owned-systems-removed n} or {:ok? false
   :error …}."
  [slug]
  (let [row (sdb/room-by-slug slug)]
    (cond
      (nil? row) {:ok? false :error (str "No room " slug)}
      (not (:room/archived-at row))
      {:ok? false :error (str "Room " slug " is not archived: archive it first (room_delete)")}
      :else
      (try
        (let [id (rstore/slug->room-id slug)
              live (rreg/lookup id)]
          ;; If the archived row still has a live room, join it first.
          (when live
            (when-let [refused (discard-forks! live)]
              (throw (ex-info (:error refused) refused)))
            (when-let [stuck (d/close-room! live)]
              (throw (ex-info (str "Room " slug " did not stop in time; retry") stuck))))
          (locking prepared-registration-lock
            (let [current (sdb/room-by-slug slug)]
              (when-not (and (= (:room/id row) (:room/id current))
                             (= (:room/archived-at row) (:room/archived-at current))
                             (nil? (rreg/lookup id)))
                (throw (ex-info "Room changed during purge; retry" {:slug slug})))
              (srooms/release-archived-room! (:room/id current) live d/default-close-deadline-ms)
              (let [{:keys [owned-systems-removed]} (srooms/delete-room! (:room/id current))]
                {:ok? true :owned-systems-removed owned-systems-removed}))))
        (catch Throwable t {:ok? false :error (.getMessage t)})))))
