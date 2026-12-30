(ns dvergr.system.rooms
  "Durable registry and provisioning for rooms. The canonical host owns
   native leases. Applications access each KB, data store and repository
   through the versions in the selected world. The control ledger stays
   on the host and cannot be merged back from a workspace."
  (:require [datahike.api :as d]
            [clojure.java.io :as io]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.system.db :as sdb]
            [dvergr.system.room-preparation :as preparation]
            [dvergr.system.room-intent :as room-intent]
            [dvergr.kb.schema :as kbs]
            [dvergr.chat.schema :as cschema]
            [dvergr.resource :as resource]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.room.evidence.attributes :as evidence-attributes]
            [dvergr.room.registry :as room-registry]
            [dvergr.room.store :as room-store]
            [dvergr.search.secondary :as search-secondary]
            [dvergr.scheduler.schema :as sched-schema]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.substrate.geschichte :as geschichte]
            [dvergr.substrate.repository-profile :as repository-profile]
            [geschichte.workspace :as gworkspace]
            [dvergr.substrate.paths :as paths]
            [dvergr.substrate.store-ids :as store-ids]
            [dvergr.substrate.datahike :as sdh]
            [dvergr.substrate.kontor-book :as kontor-book]
            [yggdrasil.adapters.datahike :as dh-adapter]
            [dvergr.substrate.systems :as systems]
            [dvergr.system.forks :as forks]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.rooms.settlement :as settlement]
            [dvergr.rooms.world :as world]
            [dvergr.rooms.world-publication :as journal]
            [dvergr.substrate.home-lock :as home-lock]
            [replikativ.logging :as log]
            [yggdrasil.gc :as ygg-gc]
            [yggdrasil.protocols :as ygg-protocols]
            [dvergr.substrate.load :as load]))

;; room-id → the room's OWN world (RF5 S2): an independent world holding
;; ONLY this room's systems (msgs/kb/repo), so forking the room branches just
;; those — not the whole daemon. A daemon-global host atom (it must NOT itself
;; fork). The room RUNS in this world; its identity is in the host registry.
(defonce ^:private room-ctxs (atom {}))
(defonce ^:private room-hydration-errors (atom {}))
;; Native HOST bootstrap coordination, not forkable semantic state. Engine/
;; child callers are refused before acquiring this process-local monitor.
(defonce ^:private profiled-creation-lock (Object.))

(defn- canonical-world?
  "Whether `ctx` is a room world dvergr made (`dvergr.runtime.ctx/world`): a
   room's own world, never a foreign or bare one."
  [ctx]
  (some? (rctx/world-token ctx)))

(defn- assert-host!
  "Refuse inside a body: room lifecycle runs on host threads."
  [msg]
  (when (spindel/in-run?)
    (throw (ex-info msg {:type ::requires-host}))))

(defn- cache-context! [id ctx owner]
  (let [row (d/entity @(sdb/get-conn) [:room/id id])]
    (swap! room-ctxs assoc id {:ctx ctx :owner owner
                               :slug (:room/slug row)
                               :profile (:system/repository-profile (:room/default-repository row))})))

(defn- assert-readable-entry! [id entry]
  (when-let [error (:retirement-error entry)]
    (throw (ex-info "Room store release needs reconciliation"
                    {:type ::room-runtime-held :room/id id} error)))
  (when (and (:owner entry) (not= :published (preparation/published-phase (:owner entry))))
    (throw (ex-info "Room native ownership is not available for hydration or reads"
                    {:type ::room-runtime-held :room/id id})))
  entry)

(defn withheld?
  "Whether the Room `room-id` failed to hydrate and is withheld."
  [room-id]
  (contains? @room-hydration-errors room-id))

(defn- causes [^Throwable t]
  (take-while some? (iterate ex-cause t)))

(defn hydration-failure
  "Why a Room failed to hydrate, from its error's cause chain:
   `{:reason \"…\" :stale? bool}`. `:stale?` marks a store an older dvergr
   wrote that this one does not read (no migration)."
  [^Throwable error]
  (let [by-type (into {} (keep (fn [t] (when-let [type (:type (ex-data t))] [type t]))) (reverse (causes error)))]
    (cond
      (by-type :config-does-not-match-stored-db)
      {:stale? true
       :reason (str "its store was written with another Datahike configuration"
                    (when-let [[current stored] (:diff (ex-data (by-type :config-does-not-match-stored-db)))]
                      (str " (now " (pr-str current) ", stored " (pr-str stored) ")")))}

      (by-type :secondary/invalid-scriptum-generation)
      {:stale? true :reason "its fulltext index is in an older Scriptum format"}

      :else
      {:stale? false :reason (ex-message (last (causes error)))})))

(defn withheld-rooms
  "The Rooms that failed to hydrate, each `{:room/id :room/slug :reason
   :stale?}` (see `hydration-failure`)."
  []
  (vec (for [[id error] @room-hydration-errors]
         (merge {:room/id id
                 :room/slug (:room/slug (d/entity @(sdb/get-conn) [:room/id id]))}
                (hydration-failure error)))))

(defn room-ctx-for
  "The room's own execution context (created by provision/hydrate), or nil.
   A known hydration failure is not allowed to fall back to the daemon root."
  [room-id]
  (if-let [error (get @room-hydration-errors room-id)]
    (throw (ex-info "Room is unavailable because hydration failed"
                    {:type ::room-hydration-failed :room/id room-id}
                    error))
    (:ctx (assert-readable-entry! room-id (get @room-ctxs room-id)))))

(defn room-contexts
  "Room id → its own execution context, for every Room whose native stores
   this process holds: what `release-room-stores!` releases."
  []
  (into {} (map (fn [[id entry]] [id (:ctx entry)])) @room-ctxs))

(defn- replace-entry! [id expected replacement]
  (loop []
    (let [before @room-ctxs]
      (when-not (identical? expected (get before id))
        (throw (ex-info "Room context owner changed" {:type ::room-runtime-held :room/id id})))
      (if (compare-and-set! room-ctxs before
                            (if replacement (assoc before id replacement) (dissoc before id)))
        replacement
        (recur)))))

(defn bind-runtime-room!
  "INTERNAL HOST registration acknowledgement. Bind this cache acquisition to
   the exact registered Room once; never attach a later replacement to it."
  [id room]
  (let [entry (assert-readable-entry! id (get @room-ctxs id))]
    (when-not (and (uuid? id) entry (not (spindel/in-run?))
                   (canonical-world? (:ctx entry))
                   (identical? (:ctx entry) (:ctx room))
                   (= (:slug entry) (:slug room))
                   (identical? room (room-registry/lookup (:id room)))
                   (or (nil? (:room entry)) (identical? room (:room entry))))
      (throw (ex-info "Room registration cannot acquire this native cache owner"
                      {:type ::room-runtime-held :room/id id})))
    (when-not (:room entry)
      (replace-entry! id entry (assoc entry :room room)))
    (when-not (identical? room (:room (get @room-ctxs id)))
      (throw (ex-info "Room binding has no positive acknowledgement" {:type ::room-runtime-held :room/id id})))
    room))

(def ^:private retirement-token (Object.))
(def ^:private retirement-key ::runtime-retirement)

(defn retire-room-runtime!
  "HOST ONLY: release and evict one exact closed, archived profiled Room's
   native acquisition owner. Owns its empty registry-slot extent. Repository
   files, commits, control rows and permanent checkpoint pins are preserved.
   Missing ownership or uncertain release is a hold, never guessed success."
  [id room]
  (when-not (and (uuid? id) room (not (spindel/in-run?)) (canonical-world? (:ctx room)))
    (throw (ex-info "Room retirement requires a host thread and the room's own world"
                    {:type ::requires-host})))
  (room-registry/with-close-reservation!
    room :removed
    (fn [_]
      (let [entry (get @room-ctxs id)
            identity! (fn []
                        (let [row (d/entity @(sdb/get-conn) [:room/id id])]
                          (when-not (and (= id (:room/id row))
                                         (= (:slug room) (:room/slug row))
                                         (inst? (:room/archived-at row))
                                         (:system/repository-profile (:room/default-repository row))
                                         ((load/resolve! 'dvergr.discourse/room-closed?) room)
                                         (nil? (room-registry/lookup (:id room))))
                            (throw (ex-info "Room retirement lacks closed archived identity"
                                            {:type ::room-runtime-held :room/id id})))
                          row))
            current! (fn []
                       (let [row (identity!)]
                         (when-not (and (identical? entry (get @room-ctxs id))
                                        (:owner entry) (identical? room (:room entry))
                                        (identical? (:ctx room) (:ctx entry))
                                        (= (:slug entry) (:room/slug row))
                                        (= (:profile entry)
                                           (:system/repository-profile (:room/default-repository row))))
                           (throw (ex-info "Room retirement lost its exact native owner"
                                           {:type ::room-runtime-held :room/id id})))))]
        (identity!)
        (if entry
          (do
            (when (get @room-hydration-errors id)
              (throw (ex-info "Room preparation still requires reconciliation"
                              {:type ::pending-room-preparation :room/id id})))
            (systems/unload! (:ctx entry))
            (preparation/retire-published! (:ctx entry) (:owner entry) current!)
            (current!)
            ;; Record a native acknowledgement before eviction; a lost eviction
            ;; ACK can then be observed without replaying any lease release.
            (swap! (:meta room) assoc retirement-key
                   {:token retirement-token :room/id id :incarnation (:incarnation room)})
            (replace-entry! id entry nil))
          (let [receipt (get @(:meta room) retirement-key)]
            (when-not (and (identical? retirement-token (:token receipt))
                           (= id (:room/id receipt)) (= (:incarnation room) (:incarnation receipt)))
              (throw (ex-info "Missing Room acquisition owner is not a retirement acknowledgement"
                              {:type ::room-runtime-held :room/id id})))))
        true))))

(defn- drain-archived-ledger! [id entry room deadline-ms]
  (if (:ledger-drained? entry)
    entry
    (let [entry (if (:room entry) entry (replace-entry! id entry (assoc entry :room room)))]
      (when-let [ledger (lifecycle/ledger-of room)]
        (when-let [stuck (lifecycle/drain! #{ledger} deadline-ms)]
          (throw (ex-info "Archived Room's ledger did not stop in time"
                          {:type ::room-runtime-held :room/id id :ledgers stuck}))))
      (replace-entry! id entry (assoc entry :ledger-drained? true)))))

(defn release-archived-room!
  "Release an archived Room's store acquisitions after its world and ledger
   have joined. A nil `room` retries the exact cached retirement. The caller
   serializes archive, readmission and purge."
  [id room deadline-ms]
  (assert-host! "Room retirement runs on a host thread")
  (when-let [{:keys [ctx owner] :as entry} (get @room-ctxs id)]
    (when-not owner (assert-readable-entry! id entry))
    (when (or room (spindel/complete? ctx))
      (let [room (or room (:room entry))
            row (some-> room :slug sdb/room-by-slug)]
        (when-not (and (= id (:room/id row)) (:room/archived-at row)
                       (identical? ctx (:ctx room)) (spindel/complete? ctx)
                       (or (nil? (:room entry)) (identical? room (:room entry)))
                       (nil? (room-registry/lookup (:id room))))
          (throw (ex-info "Room release requires its exact archived world"
                          {:type ::room-runtime-held :room/id id})))
        (let [entry (drain-archived-ledger! id entry room deadline-ms)]
          (if owner
            (retire-room-runtime! id room)
            (room-registry/with-close-reservation!
              room :removed
              (fn [_]
                (when-not (identical? entry (get @room-ctxs id))
                  (throw (ex-info "Room context owner changed" {:type ::room-runtime-held :room/id id})))
                (try
                  (systems/unload! ctx)
                  (doseq [[sid system] (systems/registered ctx)]
                    (systems/unregister! ctx sid)
                    ;; The same connection can have leases in several rooms.
                    (when-let [conn (:conn system)] (d/release conn)))
                  (catch Throwable error
                    (replace-entry! id entry (assoc entry :retirement-error error))
                    (throw error)))
                (replace-entry! id entry nil)))))))))

(declare clear-room-ctxs!)

(defn- retained-preparation? [error]
  (or (preparation/recovery-required? error) (geschichte/initialization-recovery-required? error)))

(defn retain-room-registration-failure!
  "INTERNAL HOST failure sink, not a retry or authorization API. Preserve the
   exact context and original constructor error in the existing ownership gate.
   A live constructor may already have started pumps before it throws."
  [room-id ctx error]
  (let [held (preparation/retain-registration-failure room-id ctx error)
        [before _] (swap-vals! room-hydration-errors assoc room-id held)
        previous (get before room-id)]
    ;; Never drop a predecessor owner if another lifecycle operation was also
    ;; uncertain. No compensating teardown or attempt to reinterpret its cause.
    (when (and previous (not (identical? previous error))) (.addSuppressed held previous))
    held))

(defn- assert-no-retained-preparation! []
  (when (some retained-preparation? (vals @room-hydration-errors))
    (throw (ex-info "Room bootstrap ownership must be reconciled before reset or release"
                    {:type ::pending-room-preparation}))))

(defn recover-room-preparation!
  "HOST ONLY: finish positively safe cleanup of one withheld Room attempt.
   Success permits a fresh hydration; uncertain dispatch/publication still
   requires explicit reconciliation and cannot be bypassed by clearing state."
  [room-id]
  (let [error (get @room-hydration-errors room-id)]
    (if (geschichte/initialization-recovery-required? error)
      (geschichte/recover-initialization! error)
      (preparation/recover! error))
    (swap! room-hydration-errors dissoc room-id)
    true))

(defn- release-published-entry! [id entry]
  (let [ctx (:ctx entry)
        room (:room entry)
        current! (fn []
                   (when-not (and (identical? entry (get @room-ctxs id))
                                  (nil? (room-registry/lookup (room-store/slug->room-id (:slug entry))))
                                  (not-any? #(rctx/descendant-world? (:ctx %) ctx)
                                            (room-registry/list-rooms))
                                  (or (nil? room)
                                      ((load/resolve! 'dvergr.discourse/room-closed?) room)))
                     (throw (ex-info "Room native shutdown has no quiescent exact owner"
                                     {:type ::room-runtime-held :room/id id}))))
        release! (fn []
                   (systems/unload! ctx)
                   (preparation/retire-published! ctx (:owner entry) current!)
                   (current!)
                   (replace-entry! id entry nil))]
    (current!)
    (if room
      (room-registry/with-close-reservation! room :removed (fn [_] (release!)))
      ;; An unpublished runtime has no Room to reserve. The caller's stopped
      ;; ingress contract excludes constructors; phase fencing and the exact
      ;; context registration checks remain active throughout native cleanup.
      (release!))))

(declare reclaim-discarded!)

(defn release-room-stores!
  "HOST shutdown after ingress and writers have stopped. Tracked profile
   owners use their exact acquisition journal; failures preserve their entry
   and progress. Normal shutdown preserves active control rows and files.
   Legacy untracked contexts retain their existing best-effort release policy."
  []
  (assert-no-retained-preparation!)
  (doseq [[id entry] @room-ctxs :when (:retirement-error entry)]
    (assert-readable-entry! id entry))
  (when (some :owner (vals @room-ctxs))
    (assert-host! "Tracked Room shutdown runs on a host thread"))
  (doseq [[id {:keys [ctx owner] :as entry}] @room-ctxs]
    (if owner
      (release-published-entry! id entry)
      (do
        (systems/unload! ctx)
        (doseq [[_ system] (try (systems/registered ctx) (catch Throwable _ {}))
                :let [conn (:conn system)] :when conn]
          (try (d/release conn true) (catch Throwable _ nil)))
        (replace-entry! id entry nil)))
    (reclaim-discarded! id))
  (clear-room-ctxs!))

(defn clear-room-ctxs!
  "Drop all per-room execution contexts. Call on daemon stop! so a same-process
   restart doesn't reuse stale forked ctxs pointing at the previous daemon root."
  []
  (assert-no-retained-preparation!)
  (swap! room-ctxs
         (fn [entries]
           (when (some :owner (vals entries))
             (throw (ex-info "Release published Room acquisitions before clearing their ownership"
                             {:type ::room-runtime-held})))
           {}))
  (swap! room-hydration-errors
         (fn [errors]
           (when (some retained-preparation? (vals errors))
             (throw (ex-info "Room bootstrap ownership appeared during reset"
                             {:type ::pending-room-preparation})))
           {})))

(defn- scope-path [scope] (str (io/file (paths/systems-dir) scope)))

(defn legacy-store-id
  "The id versions before store id files derived from a room store's `path`."
  [path]
  (store-ids/path-derived-default-charset path))

(defn store-id
  "Konserve store id for a room store `path`: the id recorded beside the store
   (`dvergr.substrate.store-ids`), so it is stable across restarts and survives
   moving the home. Not derivable from the path: a store created by an older
   version has a path-derived id, a new one a random id.

   Public because it is the konserve-sync SCOPE: a consumer that collapses its
   own per-room database onto the room store (simmis binds
   `:room/content-db-scope` to it) must name the same store the writer uses, and
   must not re-derive the formula on its own."
  [path]
  (store-ids/store-id path legacy-store-id))

(defn- store-cfg
  "ONE config for every datom store a room owns — messages, KB, agent `:data`.
   Uniform on purpose: any of them may grow to hold any combination of a room's
   content, so none of them may be missing a create-time-fixed flag that a later
   use would need.

   `:crypto-hash? true` makes every index-node address a content hash and every
   commit-id a UUID-5 over the merkle roots, so `datahike.audit/verify-chain`
   can verify the store end to end. That is what makes a room's books — and its
   wiki, chat and code — tamper-evident under one mechanism.

   datahike REQUIRES `:commit-graph? true` alongside it (the audit chain verifies
   the persisted commit chain), and the commit graph is also what
   `datahike.versioning/branch-history` walks, so fork/merge ancestry comes from
   here. (There is no `:branch-history?` option in datahike — a config carrying
   one is silently ignoring it.)

   `:keep-history? true` is for the PRODUCT's history: wiki edits, chat, ledger
   rows. It is NOT needed for branching, contrary to what this comment used to
   claim — `d/branch!` needs commit records, not temporal indices.

   All of these are fixed at CREATION: `ensure-stored-config-consistency`
   consistency-checks the STORED config on connect, so an existing store can
   never adopt one. Changing anything here means re-creating rooms."
  [path]
  {:store {:backend :file :path path :id (store-id path)}
   :keep-history? true
   :crypto-hash? true
   :commit-graph? true
   :index-config {:diff-buf-size sdh/diff-buf-size}
   :schema-flexibility :write})

(def ^:private kb-cfg store-cfg)

(def ^:private msgs-cfg
  "The room's messages store. Was the only store carrying `:crypto-hash?` +
   `:commit-graph?`, back when it alone was expected to hold the kontor book;
   those flags are now in `store-cfg` for every datom store, so this is a plain
   alias kept for call-site readability."
  store-cfg)

(def ^:private data-cfg store-cfg)

(defn- connect-data-store
  "Connect an agent-created :data store, tolerant of its stored schema-flexibility.
   New stores are :write (datahike's default); an agent may opt a store into :read.
   We don't record which per store, and datahike requires the connect config to
   match the stored one — so try :write first and fall back to :read on the specific
   config-mismatch, loading each store with the flexibility it was created with.
   (`:allow-unsafe-config` is NOT used: it loads the store but forces the passed
   flexibility, silently turning a :read store into :write.)"
  [scope]
  (let [cfg (store-cfg scope)]
    (try (sdh/connect cfg)
         (catch clojure.lang.ExceptionInfo e
           (if (= :config-does-not-match-stored-db (:type (ex-data e)))
             (sdh/connect (assoc cfg :schema-flexibility :read))
             (throw e))))))

(defn book-system-name
  "Yggdrasil system id for a room's kontor book at `path`."
  [path] (str "room-book-" (.getName (io/file path))))

(defn kb-system-name   "Yggdrasil system id for a KB store path."  [path]
  (str "room-kb-" (.getName (io/file path))))
(defn repo-system-name "Yggdrasil system id for a repo path."      [path]
  (str "room-repo-" (.getName (io/file path))))
(defn msgs-system-name "Yggdrasil system id for a messages store path." [path]
  (str "room-msgs-" (.getName (io/file path))))
(defn data-system-name "Yggdrasil system id for an agent-created data DB path." [path]
  (str "room-data-" (.getName (io/file path))))

(defn room-view
  "Read realized data from an authorized immutable version."
  [room sid f]
  (systems/read! (:ctx room) sid f))

(defn edit-room-store!
  "Use a private writer during a retryable workspace edit."
  [room sid f]
  (systems/edit! (:ctx room) sid f))

(defn msgs-chat-id
  "Deterministic `:chat/id` for a room's own messages store, so the room↔chat
   row is stable across restarts (the store impl scopes messages by it)."
  [slug]
  (java.util.UUID/nameUUIDFromBytes (.getBytes (str "dvergr-room-msgs|" slug))))

(defn- ensure-msgs-resources!
  "Install/re-register the conserved-resource kernel for one messages store."
  [conn]
  (when-let [[slug chat-id]
             (d/q '[:find [?slug ?chat-id]
                    :where
                    [?room :room/slug ?slug]
                    [?room :chat/id ?chat-id]]
                  @conn)]
    (resource/install-connection! conn (room-store/slug->room-id slug) chat-id))
  conn)

(defn- seed-msgs-store!
  "Create the per-room messages store (if absent), install the chat schema, and
   seed its single `:chat/*`+`:room/*` row so the DatahikeStore can scope messages
   by `:room/slug`→`:chat/id`. Idempotent."
  [path slug name]
  ;; RF5: schedules are a per-room project artifact — the (transparent)
  ;; :schedule/* schema rides along as :extra-schema so the room's reactive
  ;; scheduler (dvergr.rooms.scheduler) can store + fire them from this store.
  (-> (sdh/provision! {:cfg (msgs-cfg path)
                       :extra-schema sched-schema/schema
                       :seed-tx [(merge (cschema/create-chat-entity
                                         {:id (msgs-chat-id slug) :title (or name slug)})
                                        {:room/slug slug :room/type :internal})]
                       :register? false})
      ensure-msgs-resources!)
  ;; Declare the messages fulltext (scriptum) secondary index once, after the
  ;; chat schema is installed. It's schema data in the store, so it forks with
  ;; the room; datahike maintains it on every message transact. Best-effort.
  (search-secondary/declare-message-fulltext! (sdh/connect (msgs-cfg path)) path))

(defn register-room-systems!
  "Register a room's messages store + KB (DatahikeSystems) + repo (Geschichte)
   as yggdrasil systems in world `w`, so they fork/merge with it and resolve
   fork-aware (`dvergr.substrate.systems`). Used by `provision-room!`."
  [w msgs-path kb-path repo-path]
  (systems/require-world! w "register-room-systems!")
  ;; Schema was installed at creation (seed-msgs-store! / provision-room!) —
  ;; registration is a boot concern, so :schema? false keeps it connect+register.
  (-> (sdh/provision! w {:cfg (msgs-cfg msgs-path) :schema? false
                         :system-name (msgs-system-name msgs-path) :system-type :msgs})
      ensure-msgs-resources!)
  (sdh/provision! w {:cfg (kb-cfg kb-path) :schema? false
                     :system-name (kb-system-name kb-path) :system-type :kb})
  (systems/register! w (geschichte/create-system :scope repo-path
                                                 :system-name (repo-system-name repo-path))
                     :repo))

(defn- mail-cfg [sid scope]
  ;; Briefkasten's file store id is stable across moves. Keep no account
  ;; credentials, writer or network client in the room inventory.
  (let [id (some->> sid (re-matches #"room-mail-([a-f0-9-]{36})") second parse-uuid)]
    (when-not (and id (= sid (str "room-mail-" id)) (.isAbsolute (io/file scope)))
      (throw (ex-info "Malformed mailbox identity" {:type ::invalid-mailbox})))
    {:store {:backend :file :path scope :id id} :schema-flexibility :write :keep-history? true}))

(defn- connect-mail [sid scope]
  (let [cfg (mail-cfg sid scope)]
    (when-not (d/database-exists? cfg)
      (throw (ex-info "Granted mailbox is missing" {:type ::missing-mailbox})))
    (sdh/connect cfg)))

(defn- register-system-into!
  "Register one registry system (`{:system/type :system/scope}`) into world
   `w`. Optional systems remain best-effort; a messages-store
   resource-governance failure is fatal because publishing that Room would
   silently remove its mandatory accounting boundary."
  [w {:system/keys [type scope name]}]
  (try
    (case type
      :mail (let [conn (connect-mail name scope)]
              (try (systems/register! w (dh-adapter/create conn {:system-name name}) :mail)
                   (catch Throwable error (d/release conn) (throw error))))
      :msgs (let [conn (sdh/provision! {:cfg (msgs-cfg scope)
                                        :schema? false
                                        :register? false})]
              (try
                ;; Establish mandatory accounting governance before publishing
                ;; this connection as a fork-visible Yggdrasil system. A failed
                ;; install therefore cannot leave a partially registered Room
                ;; context behind.
                (ensure-msgs-resources! conn)
                (sdh/provision! w {:conn conn :schema? false
                                   :system-name (msgs-system-name scope) :system-type :msgs})
                (catch Throwable error
                  ;; Governance is store-global and idempotent, not owned by
                  ;; this connection attempt. It may protect another live Room
                  ;; sharing the store, so release only this connection.
                  (d/release conn)
                  (throw error))))
      :kb   (sdh/provision! w {:cfg (kb-cfg scope) :schema? false
                               :system-name (kb-system-name scope) :system-type :kb})
      :repo (systems/register! w (geschichte/create-system :scope scope
                                                           :system-name (repo-system-name scope))
                               :repo)
      ;; agent-created data DBs (see create-room-db!) — re-register so they survive
      ;; restart, same as the room's own KB/msgs. Custom connect (schema-flexibility
      ;; fallback), so pass the conn; never impose dvergr schema on agent stores.
      ;; the room's business book settles by replay (kontor ADR-172), so it is
      ;; registered with its settlement hooks, never as a plain datom store
      :book (kontor-book/register-book!
             w (sdh/provision! {:cfg (store-cfg scope) :schema? false :register? false})
             (book-system-name scope))
      :data (sdh/provision! w {:conn (connect-data-store scope) :schema? false
                               :system-name (data-system-name scope) :system-type :data})
      nil)
    (catch Throwable error
      (when (= :msgs type)
        (throw (ex-info "Messages resource kernel failed to hydrate"
                        {:type ::resource-hydration-failed
                         :system/type type
                         :system/scope scope}
                        error)))
      nil)))

(defn- fork-room-ctx
  "A new room's own world: an independent world (`dvergr.runtime.ctx/world`).
   It inherits nothing from the daemon; the room registers its own systems
   into it afterwards."
  []
  (rctx/world))

(defn- needs-hydration? [room-id]
  (when-let [error (get @room-hydration-errors room-id)]
    (when (retained-preparation? error)
      (throw (ex-info "Reconcile retained room bootstrap ownership before retrying hydration"
                      {:type ::pending-room-preparation :room/id room-id} error))))
  (if-let [entry (get @room-ctxs room-id)]
    (do
      (assert-readable-entry! room-id entry)
      ;; A transport-only restart keeps the room runtime alive. Replacing its
      ;; world would strand the existing registry Room/bus. A daemon stop
      ;; releases every entry (`release-room-stores!`), so a new daemon finds
      ;; none of its predecessor's.
      (boolean (get @room-hydration-errors room-id)))
    true))

(defn canonical-messages-identity?
  "Pure bounded identity check for a prepared messages snapshot. Exactly one
   room marker must own its expected chat ID. Other agent working ChatContexts
   legitimately have chat IDs in this same store, but no room marker."
  [snapshot slug]
  (let [expected (msgs-chat-id slug)
        identities (into [] (comp (map :e) (distinct) (take 2))
                         (concat (take 2 (d/datoms snapshot :aevt :room/slug))
                                 (take 2 (d/datoms snapshot :avet :chat/id expected))))]
    (= [{:room/slug slug :chat/id expected}]
       (mapv #(d/pull snapshot [:room/slug :chat/id] %) identities))))

(defn- mandatory-system-spec
  [{:system/keys [type scope name repository-profile]} repository-profiles slug]
  (case type
    :mail {:id name :type :mail
           :acquire! #(connect-mail name scope)
           :prepare! #(dh-adapter/create % {:system-name name})}
    :msgs {:id (msgs-system-name scope) :type :msgs
           :acquire! #(sdh/connect (msgs-cfg scope))
           :prepare! (fn [conn]
                       (let [snapshot @conn]
                         (when-not (canonical-messages-identity? snapshot slug)
                           (throw (ex-info "Mandatory messages store has a missing, foreign or ambiguous room/chat identity"
                                           {:type ::missing-message-identity :scope scope}))))
                       (ensure-msgs-resources! conn)
                       (dh-adapter/create conn {:system-name (msgs-system-name scope)}))}
    :kb (let [cfg (kb-cfg scope)]
          {:id (kb-system-name scope) :type :kb
           :acquire! (fn []
                       (when-not (d/database-exists? cfg)
                         (throw (ex-info "Owned profiled knowledge store is missing"
                                         {:type ::missing-profiled-kb :scope scope})))
                       (sdh/connect cfg))
           :prepare! #(dh-adapter/create % {:system-name (kb-system-name scope)})})
    :repo (let [cfg (geschichte/repository-config scope)]
            {:id (repo-system-name scope) :type :repo
             :acquire! (fn []
                         (when-not (d/database-exists? cfg)
                           (throw (ex-info "Profiled repository is missing; hydration cannot initialize it"
                                           {:type ::missing-profiled-repository :scope scope})))
                         (sdh/connect cfg))
             :prepare! #(geschichte/prepare-system! % {:scope scope :system-name (repo-system-name scope)
                                                       :repository-profile repository-profile
                                                       :repository-profiles repository-profiles})})))

(defn- hydrate-profiled-room! [id room-ctx systems repository-profiles slug owned-system-ids]
  (let [;; Attachment permissions produce several rows for one registry system.
        ;; Collapse registry identity, NOT acquired connection identity/leases.
        systems (vals (reduce (fn [by-id system]
                                (let [id (:system/id system)]
                                  (when (and (contains? by-id id) (not= system (get by-id id)))
                                    (throw (ex-info "Conflicting registry rows for one system"
                                                    {:type ::conflicting-system-rows :system/id id})))
                                  (assoc by-id id system))) {} systems))
        mandatory? #(or (#{:msgs :mail} (:system/type %)) (contains? % :system/repository-profile)
                        (and (= :kb (:system/type %)) (contains? owned-system-ids (:system/id %))))
        mandatory (vec (sort-by #(if (= :msgs (:system/type %)) 0 1) (filter mandatory? systems)))
        optional (remove mandatory? systems)]
    (when-not (= 1 (count (filter #(= :msgs (:system/type %)) mandatory)))
      (throw (ex-info "A profiled Room requires exactly one mandatory messages system"
                      {:type ::missing-mandatory-messages :room/id id})))
    (preparation/with-prepared-owner!
      room-ctx (mapv #(mandatory-system-spec % repository-profiles slug) mandatory)
      (fn [owner]
        (cache-context! id room-ctx owner)
        (swap! room-hydration-errors dissoc id)))
    ;; Existing optional best-effort adapters are not part of mandatory
    ;; readiness. Keep their native I/O outside the publication callback.
    (doseq [system optional] (register-system-into! room-ctx system))))

(defn- reclaim-discarded!
  "Run only after unload or before cold hydration. Retain a discarded
   provisional store while any other branch, checkpoint or publication
   could still reach it. A durable removal intent covers either lost reply."
  [room-id]
  (let [directory (io/file (paths/home) "world-journals" (str room-id))]
    (when (and (home-lock/held?) (.isDirectory directory) (nil? (get @room-ctxs room-id)))
      (sdb/with-publication-fence!
        (fn []
          (let [state (journal/room-state directory)]
            (when (and (= :unloaded (:phase state)) (empty? (:pending state))
                       (= room-id (second (:room state))))
              (doseq [{:keys [system permission staged? discarded?]}
                      (sdb/mounts-for-room @(sdb/get-conn) room-id)
                      :when (and staged? discarded? (= permission :owner) (= :data (:system/type system)))
                      :let [id (:system/id system)
                            path (:system/scope system)
                            sid (data-system-name path)
                            prior (journal/room-state directory)
                            row (or (get-in prior [:reclaim sid]) (get-in prior [:catalog sid]))
                            physical (second (:identity row))
                            intent? (contains? (:reclaim prior) sid)]
                      :when (and (= id (:system-id row)) (= path (scope-path (str id)))
                                 (= (.getAbsolutePath (io/file path)) (.getCanonicalPath (io/file path)))
                                 (= [:datahike physical :db] (:identity row))
                                 (not (contains? (:members prior) sid)))]
                (let [exists? (store-ids/store-exists? path)
                      held? (and exists? (= physical (store-id path)))
                      unused? (and held?
                                   (let [conn (connect-data-store path)]
                                     (try (= #{:db} (set (ygg-protocols/branches (dh-adapter/create conn))))
                                          (finally (d/release conn)))))]
                  (when (or unused? (and intent? (not exists?)))
                    (when-not intent?
                      (journal/save-room! directory prior
                                          (-> prior (update :catalog dissoc sid)
                                              (assoc-in [:reclaim sid] row))))
                    (when unused? (sdh/delete-database! (data-cfg path)))
                    (when (store-ids/store-exists? path)
                      (throw (ex-info "Provisional database removal remains pending"
                                      {:type ::pending-removal :system/id id})))
                    (sdb/forget-discarded! room-id id)
                    (let [current (journal/room-state directory)]
                      (journal/save-room! directory current (update current :reclaim dissoc sid)))))))))))))

(defn hydrate-room!
  "Hydrate the native systems of one persistent Room on the host. Its world
   can be prepared before an archived Room is admitted to the registry."
  [{:room/keys [id slug] :as room-intent} {:keys [repository-profiles]}]
  (assert-host! "Room hydration runs on a host thread")
  (when (needs-hydration? id)
    (reclaim-discarded! id)
    (let [room-ctx (fork-room-ctx)]
      (try
        (when (and (or (contains? room-intent :room/provisioning-state)
                       (contains? room-intent :room/provisioning-version))
                   (not (and (= 1 (:room/provisioning-version room-intent))
                             (= :ready (:room/provisioning-state room-intent)))))
          (throw (ex-info "Room creation intent is not ready for ordinary hydration"
                          {:type ::unready-room-intent :room/id id})))
        (let [attachments (sdb/mounts-for-room id)
              systems (mapv :system attachments)
              owned-system-ids (into #{} (comp (filter #(= :owner (:permission %)))
                                               (map #(get-in % [:system :system/id]))) attachments)]
          (if (some #(contains? % :system/repository-profile) systems)
            (hydrate-profiled-room! id room-ctx systems repository-profiles slug owned-system-ids)
            (do
              ;; Mandatory messages governance must exist before any optional
              ;; systems are registered in this fresh world.
              (doseq [system (sort-by #(if (= :msgs (:system/type %)) 0 1) systems)]
                (register-system-into! room-ctx system))
              (cache-context! id room-ctx nil)
              (swap! room-hydration-errors dissoc id))))
        (catch Throwable error
          (swap! room-hydration-errors assoc id error)
          (when-not (retained-preparation? error)
            (spindel/release-world! room-ctx))
          (throw error)))))
  (room-ctx-for id))

(defn hydrate-rooms!
  "Recreate each room's OWN execution context (RF5 S2) on daemon boot and
   register that room's systems INTO it — so per-room msgs/KB/repo survive a
   restart with the same per-room-composite isolation `provision-room!` set up.
   The `room-ctxs` map + composites are in-memory, so this runs at boot after the
   system DB is up. Host only; each room gets a world of its own.
   Repeating hydration on the SAME daemon root preserves existing room
   contexts/handles (e.g. an embedder's web-only restart). Failed/missing rooms
   may retry. A new daemon root requires release-room-stores! first; hydration
   refuses to silently replace its predecessor's live contexts. Best-effort
   per newly hydrated room."
  ([] (hydrate-rooms! {}))
  ([options]
   (doseq [{:room/keys [id slug] :as room} (sdb/all-rooms)
           :when (needs-hydration? id)]
     (try
       (hydrate-room! room options)
       (catch Throwable error
         (log/error :rooms/hydrate-failed "Room hydration failed — context was withheld"
                    {:room id :slug slug :reason (:reason (hydration-failure error)) :error error}))))))

(defn provision-profiled-room!
  "HOST ONLY explicit creation, not a transport/authorization API. Options are
   the closed room-intent/create! input; trusted policies are a separate host
   argument. Requires a host thread (not a body).
   :type defaults to :project; :personal-ai requires :owner-id. The requested
   type is recorded before native initialization and retained at publication.

   Records complete pending control-store intent first, prepares all owned
   native adapters, CASes readiness, then publishes the context. Failure keeps
   intent/data and the original recovery owner under its known room ID. An
   existing slug is NEVER success or automatic retry. Fulltext is deliberately
   not started here: async builds need separately owned lifecycle handling."
  [options trusted-profiles]
  (assert-host! "Profiled Room creation requires a host thread")
  (when-not (keyword? (:repository-profile options))
    (throw (ex-info "Explicit repository profile is required" {:type ::invalid-repository-profile})))
  ;; Validate the host policy BEFORE creating even control-store intent.
  (repository-profile/resolve! trusted-profiles (:repository-profile options))
  (locking profiled-creation-lock
    (let [{:keys [room systems basis]} (room-intent/create! options)
          id (:room/id room) slug (:room/slug room)
          by-type (into {} (map (juxt :system/type identity)) systems)
          repo-path (get-in by-type [:repo :system/scope])
          msgs-path (get-in by-type [:msgs :system/scope])
          kb-path (get-in by-type [:kb :system/scope])
          profile (:repository-profile options)]
      (try
        ;; Initialization has its OWN reviewed opaque recovery owner. Its
        ;; failure must also stay under this already durable Room identity.
        (geschichte/ensure-repository! repo-path {:repository-profile profile :repository-profiles trusted-profiles})
        (let [ctx (fork-room-ctx)
              acquire-new! (fn [cfg]
                             (when (d/database-exists? cfg)
                               (throw (ex-info "New Room store scope is already populated"
                                               {:type ::creation-scope-populated})))
                             (sdh/connect! cfg))
              specs [{:id (msgs-system-name msgs-path) :type :msgs
                      :acquire! #(acquire-new! (msgs-cfg msgs-path))
                      :prepare! (fn [conn]
                                  (sdh/provision! {:conn conn :register? false :extra-schema sched-schema/schema
                                                   :seed-tx [(merge (cschema/create-chat-entity
                                                                     {:id (msgs-chat-id slug) :title (:room/name room)})
                                                                    {:room/slug slug :room/type :internal})]})
                                  (ensure-msgs-resources! conn)
                                  (dh-adapter/create conn {:system-name (msgs-system-name msgs-path)}))}
                     (mandatory-system-spec (get by-type :repo) trusted-profiles slug)
                     {:id (kb-system-name kb-path) :type :kb
                      :acquire! #(acquire-new! (kb-cfg kb-path))
                      :prepare! (fn [conn]
                                  (sdh/provision! {:conn conn :register? false :schema? false
                                                   :extra-schema (kbs/knowledge-datahike-schema)})
                                  (dh-adapter/create conn {:system-name (kb-system-name kb-path)}))}]]
          (preparation/with-prepared-owner!
            ctx specs
            (fn [owner]
              (room-intent/mark-ready! basis)
              (cache-context! id ctx owner)
              (swap! room-hydration-errors dissoc id)
              {:room-id id :room-ctx ctx
               :repo-id (get-in by-type [:repo :system/id]) :repo-path repo-path
               :msgs-id (get-in by-type [:msgs :system/id]) :msgs-path msgs-path
               :kb-id (get-in by-type [:kb :system/id]) :kb-path kb-path})))
        (catch Throwable error
          (swap! room-hydration-errors assoc id error)
          (throw error))))))

(defn provision-room!
  "Create a room/project with its OWN world (RF5 S2) holding its own
   messages store + KB + repo as yggdrasil systems, recorded in the system DB and
   attached `:owner`. The room runs on this ctx (its bus/turn/composite), so a
   later fork of `(:ctx room)` branches ONLY these systems. Idempotent on
   `slug`. Host only; the room gets a world of its own.
   Returns `{:room-id … :room-ctx …}` (`:existing? true` if already provisioned).

   `:repo-source` (a local checkout or Git URL, with `:repo-branch`) makes the
   room's repository a clone of it rather than of the sandbox stdlib.

   RF5 S4: the registry fields (`type`/`telegram-chat-id`/`agent-ids`/`parent-slug`)
   are stored on the system-db room row — the sole registry. On an already-provisioned
   room they're upserted (so re-create refreshes participants/parent)."
  [{:keys [slug name owner-id type telegram-chat-id agent-ids parent-slug repo-source repo-branch] :as opts}]
  (let [reg (select-keys opts [:type :telegram-chat-id :agent-ids :parent-slug])]
    (if-let [existing (sdb/room-by-slug slug)]
      (do (when (seq (filter val reg))
            (sdb/create-room! (merge {:slug slug :name (or name (:room/name existing))
                                      :owner-id owner-id} reg)))
          {:room-id (:room/id existing) :existing? true
           :room-ctx (room-ctx-for (:room/id existing))})
      (let [repo-path (scope-path (str (random-uuid)))
            kb-path   (scope-path (str (random-uuid)))
            msgs-path (scope-path (str (random-uuid)))
            ;; A room imported from a repository (`:repo-source`) starts as a
            ;; clone of it instead of the sandbox stdlib, and fails loudly.
            _         (geschichte/ensure-repository!
                       repo-path
                       (if repo-source
                         (cond-> {:source repo-source :fallback? false}
                           repo-branch (assoc :branch repo-branch))
                         {}))
            ;; KB store carries ONLY the knowledge schema (not the chat schema).
            _         (sdh/provision! {:cfg (kb-cfg kb-path) :schema? false
                                       :extra-schema (kbs/knowledge-datahike-schema)
                                       :register? false})
            ;; Declare the KB fulltext (scriptum) secondary index over entity
            ;; title/summary/contexts — forks with the KB store, maintained on
            ;; every knowledge_add. Best-effort.
            _         (search-secondary/declare-kb-fulltext! (sdh/connect (kb-cfg kb-path)) kb-path)
            _         (seed-msgs-store! msgs-path slug name)
            repo-id   (sdb/register-system! {:type :repo :name (str slug "-repo")
                                             :scope repo-path :owner-id owner-id})
            kb-id     (sdb/register-system! {:type :kb :name (str slug "-kb")
                                             :scope kb-path :owner-id owner-id})
            msgs-id   (sdb/register-system! {:type :msgs :name (str slug "-msgs")
                                             :scope msgs-path :owner-id owner-id})
            room-id   (sdb/create-room! (merge {:slug slug :name name :owner-id owner-id
                                                :db-scope (str (random-uuid))
                                                :default-repository-id repo-id} reg))
          ;; The room's OWN world. Register its systems INTO it so its
          ;; composite holds only them (scoped forks).
            room-ctx  (fork-room-ctx)]
        (register-room-systems! room-ctx msgs-path kb-path repo-path)
        (cache-context! room-id room-ctx nil)
        (swap! room-hydration-errors dissoc room-id)
        (sdb/attach! room-id repo-id :owner)
        (sdb/attach! room-id kb-id   :owner)
        (sdb/attach! room-id msgs-id :owner)
        {:room-id room-id :kb-id kb-id :repo-id repo-id :msgs-id msgs-id :room-ctx room-ctx
         :repo-path repo-path :kb-path kb-path :msgs-path msgs-path}))))

;; ---------------------------------------------------------------------------
;; Resolvers — registry grants → fork-aware ygg systems, owner-first ordering
;; ---------------------------------------------------------------------------

(def ^:private perm-rank {:owner 0 :read-write 1 :read 2})

;; What a grant's permission lets the room do with the system. dvergr's own
;; vocabulary is :owner, :read-write and :read; a host that records grants in
;; the same system DB may use more words (simmis adds :merge), so the host
;; answers for its vocabulary through `set-grant-permits!`.

(def default-write-permissions
  "The permissions that let a room write a system, when no host hook is set."
  #{:owner :read-write})

(defonce ^:private grant-permits-hook (atom nil))

(defn set-grant-permits!
  "Host hook: `f` is `(fn [permission action] -> boolean)`, asked whether a
   grant with `permission` (the `:grant/permission` keyword) lets the room do
   `action` to the attached system. dvergr asks `:write` (transact a database
   from the sandbox, the default KB `knowledge_add` targets, GC of the
   system's storage). The hook answers for every permission, dvergr's own
   included; an unknown one should answer false. nil restores the default,
   `default-write-permissions`."
  [f]
  (reset! grant-permits-hook f))

(defonce ^:private trunk-write-policy-hook (atom nil))

(defn set-trunk-write-policy!
  "Host hook: `f` is `(fn [room-id system-id] -> :fork-only | nil)`.
   Both ids are registry ids. :fork-only makes trunk handles read-only;
   forks still write and merge, subject to grants. nil removes the policy."
  [f]
  (reset! trunk-write-policy-hook f))

(defn trunk-write-refusal
  "The refusal for writing registry system `system-id` in world `w`, or nil.
   A world of an isolated Room marked by `forks/fork?` (or a fork of one) is
   unaffected. `w` nil is no world: the trunk policy applies."
  [w room-id system-id]
  (when-let [policy @trunk-write-policy-hook]
    (when (and (= :fork-only (policy room-id system-id))
               (not (and w
                         (some (fn [room]
                                 (and ((load/resolve! 'dvergr.rooms.forks/fork?) room)
                                      (not (identical? (:ctx room)
                                                       (:ctx (room-registry/lookup
                                                              (:parent-id room)))))
                                      (rctx/descendant-world? w (:ctx room))))
                               (room-registry/list-rooms)))))
      "this room's workflow writes through forks")))

(defn effect-write-refusal
  "The trunk policy refusal at an effect gate, for an effect performed in
   world `w` (nil: the trunk). File effects target repos; database effects
   target databases; a file write under a mount (`:mount`) targets the room
   system it names (`dvergr.sandbox.mounts`), and none for a shared mount or
   a system the registry does not know (one a fork created: the policy does
   not apply in a fork); a read under a mount targets none.
   Opaque tools and native/process code may write any attached system.
   Merge and conversation posting stay available."
  [w room-id {:keys [effect resource]}]
  (when (and room-id @trunk-write-policy-hook)
    (let [types (cond
                  ;; a mount: the room system it names, whatever its type; a
                  ;; shared mount (no system) is not the room's to refuse
                  (and (contains? resource :mount)
                       (contains? #{:fs/write :fs/delete :fs/mkdir :fs/move :fs/copy} effect))
                  (if (:system-id resource) #{:kb :data :repo :book :mail} #{})
                  (contains? resource :mount) #{}
                  (contains? #{:fs/write :fs/delete :fs/mkdir :fs/move :fs/copy
                               :git/add :git/commit :room/write} effect) #{:repo}
                  (= :db/transact effect) #{:kb :data :mail}
                  (contains? #{:tool/call :eval/native :process/run :room/gc
                               :db/create :db/delete} effect) #{:kb :data :repo :book :mail}
                  :else #{})]
      (some (fn [{:keys [system]}]
              (when (and (contains? types (:system/type system))
                         (or (nil? (:system-id resource))
                             (= (:system-id resource) (:system/id system))))
                (trunk-write-refusal w room-id (:system/id system))))
            (sdb/systems-for-room room-id)))))

(defn room-effect-write-refusal
  "The policy refusal for an effect acting on a Room, performed in world `w`
   (nil: the trunk). No policy means no registry access, preserving host
   calls on rooms without provisioned stores."
  [w room effect]
  (when (and room @trunk-write-policy-hook)
    (effect-write-refusal w (:room/id (sdb/room-by-slug
                                       (or (some-> room :meta deref :origin-slug) (:slug room))))
                          effect)))

(defn grant-permits?
  "Whether a grant with `permission` lets the room do `action` (`:write`) to
   the attached system: the host hook's answer (`set-grant-permits!`), else
   membership in `default-write-permissions`."
  [permission action]
  (boolean
   (if-let [f @grant-permits-hook]
     (f permission action)
     (case action
       :write (contains? default-write-permissions permission)
       false))))

(defn- resolve-type [room-id type]
  (->> (sdb/systems-for-room-of-type room-id type)
       (sort-by #(perm-rank (:permission %) 9))
       (mapv (fn [{:keys [system permission]}]
               {:slug (:system/name system)
                :path (:system/scope system)
                :system-id (:system/id system)
                :permission permission}))))

(defn room-repos
  "Ordered repos attached to a room (own/`:owner` first), each `{:slug :path :permission}`."
  [room-id]
  (resolve-type room-id :repo))

(defn default-workspace
  "Host-only canonical default workspace, never current-system's attachment
   fallback. Requires an explicit owned registry link and exactly one matching
   Geschichte runtime in the room's OWN context. Returns live handles; retain
   only registry-system/runtime-system and exact DB target metadata as evidence.
   Currently supports the provisioner's file-backed default repositories.

   The explicit registry-db arity uses only that immutable registry snapshot
   for ownership and physical-alias checks, including in a serialized writer.
   Runtime checks still inspect the live room context; this is not a lease."
  ([room-id]
   ;; Preserve invalid-input refusal before touching an ambient connection.
   (default-workspace (when (uuid? room-id) @(sdb/get-conn)) room-id))
  ([registry-db room-id]
   (when-not (uuid? room-id)
     (throw (ex-info "Exact room UUID required" {:type ::invalid-room})))
   (let [registered (sdb/default-repository registry-db room-id)
         ctx (room-ctx-for room-id)]
     (when-not registered
       (throw (ex-info "Room default repository is not configured or no longer owned"
                       {:type ::default-repository-unconfigured :room/id room-id})))
     (when-not ctx
       (throw (ex-info "Room default workspace is not hydrated"
                       {:type ::default-workspace-unavailable :room/id room-id})))
    ;; Raw locators are not physical identities: dot segments and symlinks may
    ;; give two registry entries the same directory. Use the SAME registry
    ;; snapshot as the ownership check, and refuse ambiguous physical owners.
     (let [canonical (.getCanonicalPath (io/file (:system/scope registered) "datahike"))
           owners (filterv
                   (fn [{:system/keys [type scope]}]
                     (and (= :repo type) (string? scope)
                          (= canonical (.getCanonicalPath (io/file scope "datahike")))))
                   (sdb/all-systems registry-db))]
       (when-not (and (= 1 (count owners))
                      (= (:system/id registered) (:system/id (first owners))))
         (throw (ex-info "Default repository physical ownership is ambiguous"
                         {:type ::default-workspace-mismatch :room/id room-id}))))
     (let [expected (repo-system-name (:system/scope registered))
           matches (filterv #(= expected (str (ygg-protocols/system-id %)))
                            (vals (systems/registered ctx #{:repo})))]
       (when-not (and (= 1 (count matches))
                      (= :geschichte (ygg-protocols/system-type (first matches))))
         (throw (ex-info "Default repository runtime identity is missing or ambiguous"
                         {:type ::default-workspace-unavailable :room/id room-id})))
       (let [system (first matches) conn (geschichte/gy-connection system)
             config (when conn (:config @conn))
             path (get-in config [:store :path])
             expected-path (.getCanonicalPath (io/file (:system/scope registered) "datahike"))]
         (when-not (and (= :file (get-in config [:store :backend]))
                        (uuid? (get-in config [:store :id]))
                        (keyword? (:branch config)) (string? path)
                        (= expected-path (.getCanonicalPath (io/file path))))
           (throw (ex-info "Default workspace does not match its registered repository"
                           {:type ::default-workspace-mismatch :room/id room-id})))
         {:registry-system (:system/id registered) :runtime-system expected
          :system system :conn conn :id (geschichte/gy-workspace-id system)
          :repository {:conn conn :config config :workspace-branch (:branch config)}})))))

(defn room-kbs
  "Ordered KBs attached to a room (own first), each `{:slug :path :permission}`."
  [room-id]
  (resolve-type room-id :kb))

(defn room-msgs
  "Ordered messages stores attached to a room (own first), each `{:slug :path :permission}`."
  [room-id]
  (resolve-type room-id :msgs))

(defn room-msgs-path
  "Filesystem path of a room's OWN (writable) messages store, or nil."
  [room-id]
  (some->> (room-msgs room-id)
           (filter #(#{:owner :read-write} (:permission %)))
           first :path))

(defn room-msgs-store-id
  "Konserve store id of a room's OWN messages store — the sync scope a consumer
   binds to when it collapses its per-room database onto the room store. nil if
   the room isn't provisioned."
  [room-id]
  (some-> (room-msgs-path room-id) store-id))

(defn- conn-of
  "The conn of system `sid` in world `w` (fork-aware), or nil when `w` holds
   no such system."
  [w sid]
  (if (and (systems/versioned? w)
           (#{:kb :data :book :mail} (get-in (systems/metas w) [sid :type])))
    (sdh/room-database w sid)
    (:conn (or (systems/system w sid)
             ;; The canonical control-plane services retain their own leases.
             ;; Application handles are never resolved on a versioned world.
               (get (systems/registered w #{:msgs}) sid)))))

(defn room-msgs-conn
  "Host connection for the canonical control room. Private worlds have no messages lease."
  [w room-id]
  (systems/require-world! w "room-msgs-conn")
  (some->> (room-msgs-path room-id) msgs-system-name (conn-of w)))

(defn msgs-system-for-slug
  "The Yggdrasil system id of the OWN messages store of the system-DB room
   with `slug`, or nil if it isn't provisioned."
  [slug]
  (when-let [r (sdb/room-by-slug slug)]
    (some-> (room-msgs-path (:room/id r)) msgs-system-name)))

(defn msgs-conn-for-slug
  "The canonical messages connection, unavailable in private workspaces."
  [w slug]
  (systems/require-world! w "msgs-conn-for-slug")
  (some->> (msgs-system-for-slug slug) (conn-of w)))

(defn holds-msgs-store?
  "Whether this host owns the canonical messages lease."
  [w slug]
  (boolean (msgs-conn-for-slug w slug)))

(defn writable-kbs
  "The room's writable KBs, `:owner` first — every one `knowledge_add` MAY
   target, not just the one it does by default."
  [room-id]
  (filterv #(grant-permits? (:permission %) :write) (room-kbs room-id)))

(defn room-kb-conn
  "Fork-aware conn, in world `w`, to a room's writable KB — where
   `knowledge_add` writes.

   With no `slug`, the default is the highest-precedence writable KB, which is
   the room's own. That default is the reason a room's wiki could be invisible
   to its agent: a room whose knowledge actually lives in an ATTACHED KB still
   wrote into its own empty one, and nothing said so. Passing a slug names the
   target explicitly; `writable-kbs` lists what is nameable."
  ([w room-id] (room-kb-conn w room-id nil))
  ([w room-id slug]
   (systems/require-world! w "room-kb-conn")
   (let [kbs (writable-kbs room-id)]
     (some->> (if slug
                (first (filter #(= slug (:slug %)) kbs))
                (first kbs))
              :path kb-system-name (conn-of w)))))

(defn room-kb-conns
  "All KB conns a room may READ (own + attached) in world `w`, each
   `{:conn :permission :slug}` — `knowledge_search` unions these. Fork-aware."
  [w room-id]
  (systems/require-world! w "room-kb-conns")
  (vec (keep (fn [{:keys [path permission slug]}]
               (when-let [conn (conn-of w (kb-system-name path))]
                 {:conn conn :permission permission :slug slug}))
             (room-kbs room-id))))

;; ---------------------------------------------------------------------------
;; Agent-created room data DBs — a room OWNS its KB + msgs; the sandbox can also
;; create additional datahike databases (`:type :data`) that register into the
;; room's world (so they fork/merge/discard with the room) + a system-db grant
;; (so they survive restart + hydrate). Resolved fork-aware by their logical name.
;; ---------------------------------------------------------------------------

(defn room-data-dbs
  "The room's OWN created data DBs, each `{:slug :path :permission}` (`:slug` is the
   logical name the agent created it with)."
  ([room-id] (resolve-type room-id :data))
  ([w room-id]
   (if (systems/versioned? w)
     (let [visible (systems/metas w)]
       (into [] (for [{:keys [system permission]} (sdb/mounts-for-room @(sdb/get-conn) room-id)
                      :let [{:system/keys [name scope type id]} system]
                      :when (and (= :data type)
                                 (= id (get-in visible [(data-system-name scope) :system-id])))]
                  {:slug name :path scope :permission permission :system-id id})))
     (room-data-dbs room-id))))

(defn room-db-conn
  "Fork-aware conn, in world `w`, to the room's data DB named `db-name` (a
   `:type :data` system), or nil. (KB/msgs have their own resolvers; this is
   for agent-created DBs.)"
  [w room-id db-name]
  (systems/require-world! w "room-db-conn")
  (some->> (room-data-dbs w room-id)
           (filter #(= (name db-name) (:slug %)))
           first :path data-system-name (conn-of w)))

(defn room-book-conn
  "Fork-aware conn, in world `w`, to the room's kontor book, or nil when it
   has none."
  [w room-id]
  (systems/require-world! w "room-book-conn")
  (some->> (resolve-type room-id :book) first :path book-system-name (conn-of w)))

(defn- grant-system!
  "Record the system-db grant of a store created in world `w`. A fork the
   layer made (F8) writes none: the grant is the system's registration
   metadata, committed when the fork merges (port step 5c), so a discarded
   fork never leaves a grant that `hydrate-rooms!` would resurrect."
  [w room-id grant]
  (when-not (systems/parent-world? w)
    (sdb/attach! room-id (sdb/register-system! grant) :owner)))

(defn- stage-room-db!
  "Allocate one provisional data store. Only the creating workspace can
   resolve the name. Admission to the root goes through reviewed publication."
  [w room-id nm schema flexibility owner-id]
  (let [h (world/host w)
        root (:room h)]
    (when-not (and h (not (:authorize h)) (= room-id (:incarnation root))
                   (not (identical? w (:ctx root)))
                   (identical? (:registry h) (sdb/get-conn))
                   (not (spindel/in-run?)))
      (throw (ex-info "Create a database in a managed private workspace" {:type ::requires-workspace})))
    (world/with-room!
      h root
      (fn []
        ((:with-fence! h)
         (fn []
           (or (room-db-conn w room-id nm)
               (let [id (random-uuid)
                     path (scope-path (str id))
                     sid (data-system-name path)
                     grant {:type :data :system-id id :name nm :room-id room-id
                            :scope path :owner-id owner-id}
                     cfg (assoc (data-cfg path) :schema-flexibility flexibility)]
                 (when (some #(= nm (:slug %)) (room-data-dbs room-id))
                   (throw (ex-info "Database already exists outside this cut" {:type ::name-conflict})))
                 (let [conn (sdh/connect! cfg)
                       release! (fn [_] (d/release conn))]
                   (try
                     (when (seq schema) (d/transact conn (vec schema)))
                     (sdb/stage-data! room-id grant)
                     (let [adapter (dh-adapter/create conn {:system-name sid})]
                       (systems/stage! (:ctx root) sid adapter :data
                                       {:system-id id :owned? false :native adapter
                                        :release! release! :meta {:grant grant}}))
                     (systems/attach! w sid)
                     (sdh/room-database w sid)
                     (catch Throwable error
                      ;; Never tear down a provider already accepted by the
                      ;; host. Durable staging survives an uncertain reply.
                       (when-not (contains? @(:registrations h) sid)
                         (release! nil)
                         (when-not (sdb/system-by-id id)
                           (sdh/delete-database! cfg)))
                       (throw error))))))))))))

(defn create-room-db!
  "Create a room-OWNED datahike DB `db-name`, register it into world `w` (the
   room's: it forks/merges/discards with the room) + record its system-db
   grant (survives restart). Returns the fork-aware conn. Idempotent on
   (room, name). `schema` (optional) is transacted once; `schema-flexibility`
   defaults to :write — datahike's own default (schema-on-write): attrs must be
   declared, which gives typed values, refs, and `:db.unique/identity` so the
   store MERGES soundly with the room on fork (identity-keyed, not
   blind-union). Pass :read explicitly for a schema-free append-only scratch
   db (no conflict detection — divergent forks duplicate rather than merge)."
  [w room-id db-name & {:keys [schema schema-flexibility owner-id] :or {schema-flexibility :write}}]
  (or (room-db-conn w room-id db-name)
      (when (systems/versioned? w)
        (stage-room-db! w room-id (name db-name) schema schema-flexibility owner-id))
      (let [path (scope-path (str (random-uuid)))
            cfg  (assoc (data-cfg path) :schema-flexibility schema-flexibility)
            grant {:type :data :name (name db-name) :scope path :owner-id owner-id}
            conn (sdh/provision! w (cond-> {:cfg cfg :schema? false :extra-schema schema
                                            :system-name (data-system-name path) :system-type :data
                                            :meta {:grant (assoc grant :room-id room-id)}}
                                     ;; F8: discarding the fork deletes it
                                     (systems/parent-world? w) (assoc :policy {:cleanup forks/child-only-cleanup})))]
        (grant-system! w room-id grant)
        conn)))

(defn gc-orphan-fork-branches!
  "Boot-time GC for abandoned virtual Geschichte workspace branches. Room forks
  are in-memory and do not survive restart, so every non-canonical Datahike
  workspace branch of a repository database is orphaned after hydration, except
  a Run checkpoint's pin (`dvergr.agent.checkpoint/pin-branch?`), which keeps a
  checkpoint's workspace for its resume. Each room's repositories are resolved
  in the room's own world; a room without one (not hydrated) is skipped.
  Returns the number of successful removals; a failed branch is listed again
  on a later sweep if it remains."
  []
  (reduce
   (fn [n {:room/keys [id]}]
     (if-let [w (room-ctx-for id)]
       (+ n
          (reduce
           (fn [m {:keys [path]}]
             (if-let [system (when-not (systems/versioned? w) (systems/system w (repo-system-name path)))]
               (let [conn (geschichte/gy-connection system)]
                 (reduce (fn [removed branch]
                           (try
                             (gworkspace/remove! conn branch)
                             (inc removed)
                             (catch Throwable t
                               (log/warn :rooms/orphan-fork-removal-failed "Could not remove an orphan fork workspace" {:room id :repo path :branch branch :error (ex-message t)})
                               removed)))
                         m (remove checkpoint/pin-branch? (gworkspace/list conn))))
               m))
           0 (room-repos id)))
       n))
   0 (sdb/all-rooms)))

(defonce ^:private storage-gc-homes
  ;; the homes (state roots) whose daemon enabled deleting GC
  (atom #{}))

(defonce ^:private storage-gc-admission
  ;; Process-owned HOST configuration, never copied into a Room/world. The
  ;; atom is also the admission monitor. No stop/reload/uninstall clears it.
  (atom {:ever-admitted? false :prohibited-by nil}))

(defn prohibit-storage-gc!
  "Permanently prohibit managed collection in this HOST process. Install at
   boot, before exposing operations that depend on retained storage snapshots.
   Every home must have deleting GC disabled and no collection (including dry
   runs) may have been admitted. Repeated installation by the same namespaced
   reason is idempotent; there is no hot removal or replacement operation.

   This protects only Dvergr's managed collector entrances. Raw operator or
   external-process collectors are outside this operational profile. It does
   not itself retain or identify a snapshot: adapters still need durable roots."
  [reason]
  (when-not (qualified-keyword? reason)
    (throw (ex-info "Storage GC prohibition needs a namespaced reason"
                    {:type ::invalid-gc-prohibition})))
  (locking storage-gc-admission
    (let [{:keys [prohibited-by ever-admitted?]} @storage-gc-admission]
      (cond
        (= reason prohibited-by) true
        prohibited-by (throw (ex-info "A different storage GC prohibition is already installed"
                                      {:type ::storage-gc-prohibited :reason prohibited-by}))
        (seq @storage-gc-homes) (throw (ex-info "Disable deleting GC before installing the boot prohibition"
                                                {:type ::storage-gc-already-enabled}))
        ever-admitted? (throw (ex-info "Collection was already admitted; install the prohibition in a fresh HOST process"
                                       {:type ::storage-gc-already-admitted}))
        :else (do (swap! storage-gc-admission assoc :prohibited-by reason) true)))))

(defn enable-storage-gc!
  "Allow storage GC that deletes (`gc-stores!`, `gc-room!` without
   `:dry-run?`). Off by default: datahike's `gc-storage` fails open (an
   incomplete mark, e.g. a branch walk dying on an Error, made its keep-set
   `#{:branches}`, and the sweep deleted every other key of a system DB:
   dev.simm.is, 2026-09-29). Turn it on only with a datahike that fails closed
   (datahike#1117) and a backup. The daemon turns it on for `:gc {:enabled?
   true}`, for its home only, and revokes it when it stops."
  [on?]
  (locking storage-gc-admission
    (when-let [reason (and on? (:prohibited-by @storage-gc-admission))]
      (throw (ex-info "Storage GC is prohibited for this HOST process"
                      {:type ::storage-gc-prohibited :reason reason})))
    (let [home (str (paths/home))]
      (swap! storage-gc-homes (if on? #(conj % home) #(disj % home)))
      (boolean on?))))

(defn storage-gc-enabled?
  "Whether deleting GC is enabled for the current home."
  []
  (contains? @storage-gc-homes (str (paths/home))))

(defn- refuse-gc-unless-enabled! [opts]
  (locking storage-gc-admission
    (when-let [reason (:prohibited-by @storage-gc-admission)]
      (throw (ex-info "Storage GC is prohibited for this HOST process, including dry runs"
                      {:type ::storage-gc-prohibited :reason reason})))
    (when-not (or (:dry-run? opts) (storage-gc-enabled?))
      (throw (ex-info (str "Storage GC is off: datahike's gc-storage can delete a whole store when its "
                           "mark is incomplete (datahike#1117). A dry run ({:dry-run? true}) is allowed; "
                           "enable deleting GC with the daemon's :gc {:enabled? true}.")
                      {:type ::storage-gc-disabled})))
    ;; Record before constructing/invoking any collector. Even an empty,
    ;; failed, timed-out or still-running admission prevents later installation.
    (swap! storage-gc-admission assoc :ever-admitted? true)))

(defn- gc-report
  "A system DB GC result as a report: a dead or empty result is a failure,
   never `:reclaimed 0`."
  [r]
  (cond
    (= r ::timeout) {:error "timed out"}
    (nil? r) {:error "the GC returned nothing (it may have died)"}
    (number? r) {:reclaimed r}
    (counted? r) {:reclaimed (count r)}
    (seqable? r) {:reclaimed (count (seq r))}
    :else {:error (str "unexpected GC result " (pr-str r))}))

(declare system-write-check)

(defn- await-system-gc
  "Run one system's collection and wait for it up to `timeout-ms`.
   `gc-system!` answers a partial-cps computation that runs only when called
   (datahike), or, for an adapter in synchronous mode (geschichte on the
   JVM), the report itself, the collection already done. Returns the
   adapter's report, or `{:error msg}` for a failure, a timeout (the
   collection may still finish later) or an empty result; a failure is
   logged."
  [room-id sid gc timeout-ms]
  (let [p (promise)
        _ (if (map? gc)
            (deliver p {:report gc})
            (try (gc #(deliver p {:report %}) #(deliver p {:error %}))
                 (catch Throwable e (deliver p {:error e}))))
        r (deref p timeout-ms ::timeout)
        report (cond
                 (= ::timeout r) {:error "timed out"}
                 (contains? r :error) {:error (let [e (:error r)]
                                                (if (instance? Throwable e) (or (ex-message e) (str e)) (str e)))}
                 (nil? (:report r)) {:error "the GC returned nothing (it may have died)"}
                 :else (:report r))]
    (when (and (map? report) (contains? report :error))
      (log/warn :rooms/gc-failed "Room storage GC failed" {:room room-id :system sid :error (:error report)}))
    report))

(defn gc-stores!
  "Reclaim unreachable storage across EVERY persistent store: the system-db plus
   each room's whole workspace (kb + msgs datahike, repo git, agent-created data).
   Datahike's index is immutable — every transaction writes new index-node blobs
   and leaves the superseded ones orphaned, freed ONLY by an explicit, offline GC
   (never automatic) — so without this the stores grow without bound (a young
   `.dvergr` is a few MB; a long-lived one reached tens of GB of orphaned `.ksv`
   blobs). Safe to run live: datahike keeps every branch head + its history, and
   git prunes only unreachable objects past its grace.
     `opts` — `:remove-before <java.util.Date>` collapses the SYSTEM DB's
       snapshots before it (default epoch = keep ALL history);
       `:release-before <java.util.Date>` releases the checkpoints of failed
       and cancelled Runs that ended before it (`checkpoint/sweep-pins!`,
       which runs first and deletes the pins no checkpoint names); `:dry-run?`
       reports without deleting; `:timeout-ms` bounds each collection (default
       600 s).
   Room stores are collected for orphan garbage only: their collection always
   keeps all history (`:remove-before` epoch), whatever `opts` says, until
   history collapse is reconciled with retained Run-checkpoint snapshots (port
   step 7, D11). Each room system's collection runs here and is awaited, one
   after the other, only for the systems the room may write by its grants
   (`system-write-check`; a KB attached `:read` from another room is its
   owner's storage). A failure or timeout is reported for its system and
   does not stop the sweep.
   Returns `{:rooms n :system-db <report> :systems {room-id {system-id <report>}}}`
   (a room that could not be read reports `{:error msg}` in place of its systems)."
  ([] (gc-stores! {}))
  ([opts]
   (refuse-gc-unless-enabled! opts)
   (let [;; before any collection: the Run checkpoint pins no checkpoint
         ;; names go, and with a retention the expired checkpoints first
         ;; (port step 7, §4.4); a dry run deletes nothing
         pins (when-not (:dry-run? opts)
                (try (checkpoint/sweep-pins! (select-keys opts [:release-before]))
                     (catch Throwable e
                       (log/warn :rooms/checkpoint-pin-sweep-failed "Run checkpoint pin sweep failed; the collection goes on" {:error (ex-message e)})
                       {:error (ex-message e)})))
         rb (or (:remove-before opts) (java.util.Date. 0))
         timeout-ms (or (:timeout-ms opts) 600000)
         room-opts (-> (select-keys opts [:dry-run? :grace-period-ms])
                       (assoc :remove-before (java.util.Date. 0)))
         _ (log/info :rooms/gc-sweep-start "Storage GC sweep: room stores keep all history (orphan garbage only); retention applies to the system DB only" {:system-db-remove-before rb :room-stores :orphans-only})
         ;; system-db is a plain root datahike (the registry itself), not in any
         ;; ctx workspace — GC it directly. BOUNDARY deref with timeout (the api
         ;; returns datahike's async throwable-promise), mirroring the ygg adapter.
         ;; datahike's gc-storage has no dry run: a dry run leaves the system DB
         sysdb (if (:dry-run? opts)
                 {:dry-run true :skipped "the system DB's GC has no dry run"}
                 (try (gc-report (deref (d/gc-storage (sdb/get-conn) rb) timeout-ms ::timeout))
                      (catch Throwable e {:error (.getMessage e)})))
         _ (when (:error sysdb)
             (log/warn :rooms/gc-failed "System DB storage GC failed" {:system :system-db :error (:error sysdb)}))
         rooms (atom 0)
         systems
         (into {}
               (map (fn [{:room/keys [id]}]
                      [id (try (let [w (room-ctx-for id)
                                     ;; grants only: the trunk policy is about
                                     ;; a workflow's writes, not storage upkeep
                                     may-write? (system-write-check id false)
                                     reports (into {}
                                                   (keep (fn [[sid sys]]
                                                           (when (and (may-write? sid)
                                                                      (satisfies? ygg-protocols/GarbageCollectable sys))
                                                             [sid (await-system-gc id sid (try (ygg-gc/gc-system! sys room-opts)
                                                                                               (catch Throwable e
                                                                                                 (fn [_ reject] (reject e))))
                                                                                   timeout-ms)])))
                                                   (systems/registered w))]
                                 (swap! rooms inc)
                                 reports)
                               (catch Throwable e
                                 (log/warn :rooms/gc-failed "Room storage GC failed" {:room id :error (ex-message e)})
                                 {:error (or (ex-message e) (str e))}))]))
               (sdb/all-rooms))]
     (cond-> {:rooms @rooms :system-db sysdb :systems systems}
       pins (assoc :checkpoint-pins (select-keys pins [:released :deleted :error]))))))

(defn commit-fork-grants!
  "Replay a discarded-or-merged fork's PENDING data-DB grants into the GLOBAL
   system-db. Called from the `:on-merge` callback (run under the PARENT ctx) with
   the fork's pending-grant list — so a fork's agent-created DBs become durable room
   systems only once the fork is accepted (P2). Idempotent per (room, scope)."
  [pending-grants]
  (doseq [{:keys [room-id name scope owner-id type]} pending-grants]
    (try
      (sdb/attach! room-id
                   (sdb/register-system! {:type (or type :data) :name name :scope scope :owner-id owner-id})
                   :owner)
      (catch Throwable e
        (log/warn :rooms/fork-grant-commit-failed "Failed to commit a fork's deferred data-DB grant on merge" {:room room-id :scope scope :error (.getMessage e)})))))

(defn drop-fork-grant!
  "Delete one uncommitted fork store, acknowledging only confirmed removal.
   Failures propagate so a retained rollback owner can retry this exact scope."
  [{:keys [scope]}]
  (when-not scope
    (throw (ex-info "A pending fork grant must name its scope" {:type ::invalid-pending-grant})))
  (let [cfg (data-cfg scope)]
    (sdh/delete-database! cfg)
    (when (or (d/database-exists? cfg)
              (when-let [path (get-in cfg [:store :path])] (store-ids/store-exists? path)))
      (throw (ex-info "Pending fork store deletion is incomplete"
                      {:type ::fork-grant-cleanup-pending :scope scope}))))
  nil)

(defn delete-room-db!
  "Remove an agent-created data DB `db-name` from the room: detach + retract the
   grant + drop it from world `w` (the room's) + delete the store. KB/msgs are
   NOT deletable here, and neither is a data DB the room holds on any grant but
   `:owner` (one attached from another room): deleting it would delete the
   owner's store. Returns true if a DB was removed."
  [w room-id db-name]
  (systems/require-world! w "delete-room-db!")
  (when (systems/versioned? w)
    (throw (ex-info "Retire a mounted database through its host" {:type ::requires-retirement})))
  (when-let [{:keys [path]} (first (filter #(and (= (name db-name) (:slug %))
                                                 (= :owner (:permission %)))
                                           (room-data-dbs room-id)))]
    (try (systems/unregister! w (data-system-name path)) (catch Throwable _))
    (sdb/delete-system-by-scope! room-id path)
    (try (sdh/delete-database! (data-cfg path)) (catch Throwable _))
    true))

(defn- sandbox-writable?
  "Whether sandbox code in world `w` may transact a database of `type` the
   room holds on a grant with `permission`. A messages store never: messages
   are posted through the posting API, which records who posted them."
  [w room-id type permission system-id]
  (and (not= :msgs type) (grant-permits? permission :write)
       (nil? (trunk-write-refusal w room-id system-id))))

(defn room-databases
  "Every datahike database attached to `room-id` as `{:name :type :permission
   :writable?}` — the room's own KB + messages store + any agent-created data
   DBs, and the KBs attached from other rooms. `:writable?` is whether sandbox
   code may transact it (`sandbox-writable?`). This is the
   `dvergr.room/databases` discovery surface, for sandbox code in world `w`."
  [w room-id]
  (vec (for [[type dbs] [[:kb (room-kbs room-id)] [:msgs (room-msgs room-id)] [:data (room-data-dbs w room-id)]]
             {:keys [slug permission system-id]} dbs]
         {:name slug :type type :permission permission
          :writable? (sandbox-writable? w room-id type permission system-id)})))

(defn room-database-by-name
  "The datahike database attached to `room-id` named `db-name` — a data DB,
   KB or messages store, in that order — as `{:conn :type :permission
   :writable?}`, the conn resolved in world `w` (fork-aware); nil if no
   match. `:writable?` is whether sandbox code may transact it
   (`room-databases`)."
  [w room-id db-name]
  (systems/require-world! w "room-database-by-name")
  (let [nm (name db-name)]
    (some (fn [[type dbs system-name]]
            (some (fn [{:keys [slug path permission system-id]}]
                    (when (= nm slug)
                      (when-let [conn (conn-of w (system-name path))]
                        {:conn conn :type type :permission permission
                         :writable? (sandbox-writable? w room-id type permission system-id)
                         :write-refusal (trunk-write-refusal w room-id system-id)})))
                  dbs))
          [[:data (room-data-dbs w room-id) data-system-name]
           [:kb (room-kbs room-id) kb-system-name]
           [:msgs (room-msgs room-id) msgs-system-name]])))

(defn room-conn-by-name
  "Fork-aware conn, in world `w`, to ANY datahike database attached to
   `room-id` resolved by its name — KB, messages store, or an agent-created
   data DB. nil if no match. Host code only: it ignores the grant's
   permission (`room-database-by-name` says what it allows)."
  [w room-id db-name]
  (:conn (room-database-by-name w room-id db-name)))

(declare registry-system-for)

(defn- granted-kb-basis! [snapshot room-id system-id]
  (let [room (d/pull snapshot [:room/id :room/archived-at :room/provisioning-state :room/provisioning-version]
                     [:room/id room-id])
        system (d/pull snapshot [:system/id :system/type :system/name :system/scope]
                       [:system/id system-id])
        permissions (d/q '[:find [?permission ...] :in $ ?room ?system
                           :where [?r :room/id ?room] [?s :system/id ?system]
                           [?g :grant/room ?r] [?g :grant/system ?s]
                           [?g :grant/permission ?permission]] snapshot room-id system-id)]
    (when-not (and (= room-id (:room/id room)) (nil? (:room/archived-at room))
                   (or (and (nil? (:room/provisioning-state room)) (nil? (:room/provisioning-version room)))
                       (and (= :ready (:room/provisioning-state room)) (= 1 (:room/provisioning-version room))))
                   (= system-id (:system/id system)) (= :kb (:system/type system))
                   (string? (:system/name system)) (string? (:system/scope system))
                   (.isAbsolute (io/file (:system/scope system)))
                   (some #(or (= :read %) (grant-permits? % :write) (grant-permits? % :read)) permissions))
      (throw (ex-info "A current readable grant to an existing KB is required"
                      {:type ::invalid-kb-attachment :room/id room-id :system/id system-id})))
    (dissoc system :db/id)))

(defn- enroll-granted! [ctx room-id system-id sid type cfg current! verify!]
  (let [h (world/host ctx)]
    (when-not (and h (= room-id (get-in h [:room :incarnation]))
                   (identical? ctx (get-in h [:room :ctx])) (not (:authorize h)))
      (throw (ex-info "No canonical host for grant" {:type ::invalid-attachment})))
    ((:with-fence! h)
     (fn []
       (current!)
       (let [existing (systems/registration ctx sid)
             mounted? (systems/has? ctx sid)]
         (if existing
           (do
             (when-not (= system-id (:system-id existing))
               (throw (ex-info "Runtime name has another owner" {:type ::conflicting-kb-adapter})))
             (verify! (or (:native existing) (get (systems/registered ctx) sid))))
           (do
             (when-not (d/database-exists? cfg)
               (throw (ex-info "Missing granted store" {:type ::missing-kb :system/id system-id})))
             (let [conn (if (= type :data) (connect-data-store (get-in cfg [:store :path])) (sdh/connect cfg))]
               (try
                 (let [system (verify! (dh-adapter/create conn {:system-name sid}))]
                   (current!)
                   (systems/stage! ctx sid system type
                                   {:system-id system-id :owned? false :native system
                                    :release! (fn [_] (d/release conn))}))
                 (catch Throwable error
                   (when-not (systems/registration ctx sid) (d/release conn))
                   (throw error))))))
         (world/enroll! h sid)
         {:room/id room-id :system/id system-id
          :status (if mounted? :already-attached :attached)})))))

(defn- granted-mail-id [room-id sid scope]
  (let [db @(sdb/get-conn)
        matches (filter #(or (= scope (:system/scope %)) (= sid (:system/name %)))
                        (sdb/all-systems db))
        grants (filter #(= :mail (get-in % [:system :system/type]))
                       (sdb/systems-for-room db room-id))
        system (first matches)]
    (when (or (seq matches) (seq grants))
      (when-not (and (= 1 (count matches) (count grants))
                     (= :mail (:system/type system))
                     (= sid (:system/name system)) (= scope (:system/scope system))
                     (= (:system/id system) (get-in (first grants) [:system :system/id]))
                     (grant-permits? (:permission (first grants)) :write))
        (throw (ex-info "Mailbox needs an explicit current grant" {:type ::invalid-mailbox})))
      (:system/id system))))

(defn mount-mail!
  "Explicit daemon configuration authorizes one fresh mailbox. A restart
   requires a matching existing write grant. The host acquires its own
   Datahike lease. Briefkasten alone owns the account and its writer."
  [ctx physical-id path open!]
  (let [h (world/host ctx)
        room-id (get-in h [:room :incarnation])
        sid (str "room-mail-" physical-id)
        scope (.getCanonicalPath (io/file path))
        cfg (mail-cfg sid scope)
        verify! (fn [handle]
                  (let [actual (get-in @(:conn handle) [:config :store])]
                    (when-not (and (= :file (:backend actual)) (= physical-id (:id actual))
                                   (= scope (.getCanonicalPath (io/file (:path actual)))))
                      (throw (ex-info "Wrong mailbox provider" {:type ::wrong-provider}))))
                  handle)]
    (when-not (and h (not (:authorize h)) (identical? ctx (get-in h [:room :ctx]))
                   (not (spindel/in-run?))
                   (or (nil? (spindel/current-world)) (identical? ctx (spindel/current-world))))
      (throw (ex-info "Mailbox attachment requires a canonical room" {:type ::invalid-attachment})))
    (world/with-room!
      h (:room h)
      #((:with-fence! h)
        (fn []
          (let [previous (granted-mail-id room-id sid scope)]
            (when (and previous (not (d/database-exists? cfg)))
              (throw (ex-info "Cannot recreate a missing mailbox" {:type ::missing-mailbox})))
            (verify! (open!))
            (let [id (or previous (sdb/register-mail! room-id sid scope))]
              (enroll-granted! ctx room-id id sid :mail cfg
                               (fn []
                                 (when-not (= id (granted-mail-id room-id sid scope))
                                   (throw (ex-info "Mailbox grant changed" {:type ::invalid-mailbox}))))
                               verify!)
              ;; Reopening an account can install its local schema or metadata.
              (systems/refresh! ctx)
              sid)))))))

(defn ensure-granted-data!
  "Host activation of an existing, committed data store on a live room.
   Staged grants are invisible here and require reviewed publication."
  [room-id system-id]
  (assert-host! "Live data attachment requires a host thread")
  (locking profiled-creation-lock
    (let [ctx (room-ctx-for room-id)
          lookup (fn []
                   (let [db @(sdb/get-conn)
                         matches (filter #(= system-id (get-in % [:system :system/id]))
                                         (sdb/systems-for-room db room-id))
                         system (:system (first matches))]
                     (when-not (and (uuid? room-id) (uuid? system-id)
                                    (= 1 (count matches)) (= :data (:system/type system))
                                    (string? (:system/scope system))
                                    (.isAbsolute (io/file (:system/scope system)))
                                    (= system-id (:system/id (registry-system-for db (data-system-name (:system/scope system))))))
                       (throw (ex-info "Missing or ambiguous committed data grant" {:type ::invalid-attachment})))
                     system))
          expected (lookup)
          scope (:system/scope expected)
          sid (data-system-name scope)
          cfg (data-cfg scope)
          current! #(when-not (and (identical? ctx (room-ctx-for room-id)) (= expected (lookup)))
                      (throw (ex-info "Data attachment basis changed" {:type ::attachment-changed})))
          verify! (fn [system]
                    (when-not (and (= sid (ygg-protocols/system-id system))
                                   (= :datahike (ygg-protocols/system-type system))
                                   (= (select-keys (:store cfg) [:backend :path :id])
                                      (select-keys (get-in @(:conn system) [:config :store]) [:backend :path :id])))
                      (throw (ex-info "Data store identity changed" {:type ::invalid-attachment})))
                    system)]
      (enroll-granted! ctx room-id system-id sid :data cfg current! verify!))))

(defn ensure-granted-kb!
  "HOST ONLY: activate ONE existing granted KB in its canonical Room context.
   No supplied path/connection/permission, store creation, schema installation
   or fulltext worker. Preserves all existing adapters and Room/context identity.
   Serialize caller lifecycle: must not overlap root teardown/hydration, like
   prepared Room registration. Never call from an engine or speculative world.

   Metadata grant is not enough to attach a live native adapter. Conversely,
   adapter presence does not grant permission: sandbox use still checks current
   grants. An uncertain native acquisition/registration retains its exact owner
   in the existing preparation gate; no automatic compensation or retry."
  [room-id system-id]
  (assert-host! "Live KB attachment requires a host thread")
  (when-not (and (uuid? room-id) (uuid? system-id))
    (throw (ex-info "Room and KB registry UUIDs required" {:type ::invalid-kb-attachment})))
  (locking profiled-creation-lock
    (let [ctx (room-ctx-for room-id)
          _ (when-not (and ctx (canonical-world? ctx))
              (throw (ex-info "Canonical live Room context required" {:type ::not-prepared :room/id room-id})))
          control (sdb/get-conn)
          initial @control
          expected (granted-kb-basis! initial room-id system-id)
          cfg (assoc (kb-cfg (:system/scope expected)) :branch :db)
          id (kb-system-name (:system/scope expected))
          _ (when-not (= system-id (:system/id (registry-system-for initial id)))
              (throw (ex-info "KB runtime identity has no unique registry owner" {:type ::conflicting-kb-adapter})))
          current! (fn []
                     (let [snapshot @control]
                       (when-not (and (identical? control (sdb/get-conn))
                                      (identical? ctx (room-ctx-for room-id))
                                      (= expected (granted-kb-basis! snapshot room-id system-id))
                                      (= system-id (:system/id (registry-system-for snapshot id))))
                         (throw (ex-info "KB attachment basis changed" {:type ::attachment-changed})))))
          verify! (fn [system]
                    (when-not (and (= id (ygg-protocols/system-id system))
                                   (= :datahike (ygg-protocols/system-type system))
                                   (:conn system)
                                   ;; the physical store; a connection's stored config
                                   ;; also records defaults (its encoding)
                                   (= (select-keys (:store cfg) [:backend :path :id])
                                      (select-keys (get-in @(:conn system) [:config :store]) [:backend :path :id]))
                                   (= (:branch cfg) (get-in @(:conn system) [:config :branch])))
                      (throw (ex-info "KB runtime adapter has a conflicting physical identity"
                                      {:type ::conflicting-kb-adapter :system/id system-id})))
                    system)]
      (do
        (when (some (fn [[key adapter]]
                      (and (not= key id) (:conn adapter)
                           (= (get-in cfg [:store :id]) (get-in @(:conn adapter) [:config :store :id]))))
                    (systems/registered ctx))
          (throw (ex-info "KB physical store is already registered under another runtime key"
                          {:type ::conflicting-kb-adapter :system/id system-id})))
        (if (systems/versioned? ctx)
          (enroll-granted! ctx room-id system-id id :kb cfg current! verify!)
          (if-let [existing (systems/system ctx id)]
            (do (verify! existing) (current!)
                {:room/id room-id :system/id system-id :status :already-attached})
            (do
              (when-not (d/database-exists? cfg)
                (throw (ex-info "Granted KB store is missing; live attachment cannot initialize it"
                                {:type ::missing-kb :system/id system-id})))
              (try
                (preparation/with-addition!
                  ctx {:id id :type :kb :acquire! #(sdh/connect cfg)
                       :prepare! #(verify! (dh-adapter/create % {:system-name id}))}
                  current!)
                {:room/id room-id :system/id system-id :status :attached}
                (catch Throwable error
                  (when (preparation/recovery-required? error)
                    (let [[before _] (swap-vals! room-hydration-errors assoc room-id error)
                          previous (get before room-id)]
                      (when (and previous (not (identical? previous error))) (.addSuppressed error previous))))
                  (throw error))))))))))

(defn- system-name
  "The Yggdrasil system id a registry system of `type` at `scope` registers
   under in a room's composite, or nil for a type that registers none."
  [type scope name]
  (case type
    :mail name
    :kb (kb-system-name scope)
    :msgs (msgs-system-name scope)
    :repo (repo-system-name scope)
    :data (data-system-name scope)
    :book (book-system-name scope)
    nil))

(defn- registry-system-index [db]
  (let [systems (filter #(#{:kb :msgs :repo :data :book :mail} (:system/type %))
                        (sdb/all-systems db))]
    (doseq [system systems]
      (when-not (and (string? (:system/scope system)) (seq (:system/scope system)))
        (throw (ex-info "Registry-backed system has no valid scope locator"
                        {:type ::invalid-system-scope :system/id (:system/id system)}))))
    (group-by #(system-name (:system/type %) (:system/scope %) (:system/name %)) systems)))

(defn- unambiguous-system [index runtime-id]
  (let [matches (get index runtime-id)]
    (when (> (count matches) 1)
      (throw (ex-info "Runtime system has ambiguous registry identity"
                      {:type ::ambiguous-system :system runtime-id})))
    (first matches)))

(defn registry-system-for
  "Resolve an exact runtime system id through the canonical registry naming
   rules. Nil means unregistered; ambiguous identities refuse rather than
   selecting a grant by query order. The db arity is pure and lets a host
   authorize several proposal components against ONE registry snapshot."
  ([runtime-id] (registry-system-for @(sdb/get-conn) runtime-id))
  ([db runtime-id]
   (when runtime-id
     (unambiguous-system (registry-system-index db) runtime-id))))

(defn world-spec
  "Resolve canonical membership from a single registry snapshot. The native
   preparation owner lends its connections to this host. Only that owner
   releases them after unload. No application provider owns the physical
   database, including when the room has an owner grant."
  [ctx slug]
  (let [registry (sdb/get-conn)
        db @registry
        room-id (d/q '[:find ?id . :in $ ?slug :where [?r :room/slug ?slug] [?r :room/id ?id]]
                     db slug)
        index (registry-system-index db)
        directory (io/file (paths/dir "world-journals" (str room-id)))
        prior (journal/room-state directory)
        attachments (sdb/mounts-for-room db room-id)
        staged (into #{} (for [{:keys [system staged?]} attachments :when staged?]
                           (data-system-name (:system/scope system))))
        expected (into #{} (keep (fn [{{:system/keys [type scope name]} :system}]
                                   (when (systems/application-types type) (system-name type scope name))))
                       attachments)
        handles (systems/registered ctx systems/application-types)
        home (home-lock/hold!)
        current? #(and (home-lock/held?) (= home (.getCanonicalPath (io/file (paths/home)))))
        leases (atom (set (keys handles)))]
    (when-not (and (uuid? room-id) (= expected (set (keys handles))))
      (throw (ex-info "Room inventory does not match its durable grants"
                      {:type ::invalid-inventory :room/id room-id})))
    {:registry registry :incarnation room-id
     :staged (into staged (for [{:keys [system]} (when prior attachments)
                                :when (#{:kb :data :mail} (:system/type system))
                                :let [sid (system-name (:system/type system) (:system/scope system) (:system/name system))]
                                :when (not (contains? (:catalog prior) sid))]
                            sid))
     :check-enroll! (fn [id]
                      ;; An owner grant also exists during staging. Only a
                      ;; published grant can bypass proposal review.
                      (when-not (some #(= id (get-in % [:system :system/id]))
                                      (sdb/systems-for-room @registry room-id))
                        (throw (ex-info "A provisional database requires review"
                                        {:type ::unpublished-grant}))))
     :check-additions! #(sdb/check-data-names! room-id %)
     :activate-grants! #(sdb/activate-grants! room-id %)
     :discard-staged!
     (fn [locators]
       (let [mounts (systems/registrations ctx)]
         (sdb/mark-discarded! room-id
                              (for [[sid {:keys [base identity]}] locators
                                    :when (and (nil? base)
                                               (= identity (get-in @(:state (world/host ctx)) [:catalog sid :identity])))]
                                (get-in mounts [sid :system-id])))))
     :permits? (fn [permission action]
                 (if (= :read action)
                   (or (contains? #{:owner :read-write :read} permission)
                       (grant-permits? permission :read) (grant-permits? permission :write))
                   (grant-permits? permission action)))
     :directory directory
     :quiescent? (fn [_] (and (current?) (nil? (room-registry/lookup (room-store/slug->room-id slug)))))
     :with-fence! (fn [f]
                    (sdb/with-publication-fence!
                      (fn []
                        (when-not (current?)
                          (throw (ex-info "Lost exclusive home ownership" {:type ::home-unavailable})))
                        (f))))
     :registrations
     (into {}
           (for [[sid handle] handles
                 :let [{:system/keys [id type scope]} (unambiguous-system index sid)
                       actual (get-in @(:conn handle) [:config :store])
                       path (if (= :repo type) (io/file scope "datahike") (io/file scope))]]
             (do
               (when-not (and (uuid? id) (= type (get-in (systems/metas ctx) [sid :type]))
                              (= :file (:backend actual))
                              (= (.getCanonicalPath path) (.getCanonicalPath (io/file (:path actual))))
                              (= (:id actual)
                                 (if (= :mail type)
                                   (get-in (mail-cfg sid scope) [:store :id])
                                   (store-ids/store-id (.getCanonicalPath path)
                                                       (if (= :repo type) geschichte/legacy-store-id legacy-store-id)))))
                 (throw (ex-info "Room provider does not match its registry system"
                                 {:type ::wrong-provider :system/id id :sid sid})))
               [sid {:system-id id :owned? false
                     :release! (fn [_] (swap! leases disj sid))}])))
     :leases leases}))

(defn room-db-system-id
  "The Yggdrasil id of room `room-id`'s data DB named `db-name` (granted to
   the room), without resolving it in any world, or nil."
  [room-id db-name]
  (some->> (room-data-dbs room-id)
           (filter #(= (name db-name) (:slug %)))
           first :path data-system-name))

(defn room-uuid
  "The registry id of discourse Room `room` (a fork's is its origin's), or nil."
  [room]
  (when room
    (:room/id (sdb/room-by-slug (or (some-> room :meta deref :origin-slug) (:slug room))))))

(defn runtime-system-id
  "The registry id of the system whose Yggdrasil id is `sid`, when a trunk
   policy is set (as `connection-system-id`); nil otherwise or when the
   registry does not know it (a store a fork created, not granted yet)."
  [sid]
  (when (and sid @trunk-write-policy-hook)
    (:system/id (registry-system-for sid))))

(defn connection-system-id
  "The registry id of `conn` in world `w`, when a trunk policy is set. Tool
   transaction effects carry this so an unrelated protected KB does not
   refuse a write to this connection. nil without a world (no system of it
   can be identified)."
  [w conn]
  (if (sdh/bound-database? conn)
    (sdh/system-id conn)
    (when (and w conn @trunk-write-policy-hook)
      (some (fn [{:system/keys [id type scope name]}]
              (when-let [sid (system-name type scope name)]
                (when (identical? conn (let [system (systems/system w sid)]
                                         (if (= :repo type)
                                           (when system (geschichte/gy-connection system))
                                           (:conn system)))) id)))
            (sdb/all-systems)))))

(defn system-write-check
  "A predicate over Yggdrasil system ids: whether the room `room-id` may
   write the system (transact it, collect its storage, merge a fork's changes
   into it). A system the registry knows (KB, messages store, repo, data DB,
   book or mailbox) only on a grant of this room that permits `:write`; a detached one,
   still registered in the room's composite, not at all. A system the
   registry does not know is the room's own. Read once: call it
   again after the grants change. The trunk policy is checked on each call
   of the predicate. Ambiguous runtime identities refuse; registry identities
   and room grants are read from one DB snapshot. The second arity disables
   only that policy for merge settlement, which still checks grants. The
   third names the world the write happens in (`trunk-write-refusal`; nil,
   the default, is the trunk)."
  ([room-id] (system-write-check room-id true nil))
  ([room-id trunk-policy?] (system-write-check room-id trunk-policy? nil))
  ([room-id trunk-policy? w]
   (let [db @(sdb/get-conn)
         index (registry-system-index db)
         writable (into #{}
                        (keep (fn [{:keys [system permission]}]
                                (when (grant-permits? permission :write)
                                  (:system/id system))))
                        (when room-id
                          (if trunk-policy?
                            (sdb/systems-for-room db room-id)
                            (sdb/mounts-for-room db room-id))))]
     (fn [sid]
       (let [system (unambiguous-system index sid)
             id (:system/id system)]
         (and (or (nil? system) (contains? writable id))
              (or (not trunk-policy?) (nil? (trunk-write-refusal w room-id (or id sid))))))))))

(defn- merge-room-id [slug]
  (some-> slug sdb/room-by-slug :room/id))

(defn- evidence-values [db]
  ;; Schema-free stores may contain undeclared attributes. For schema-on-
  ;; write stores inspect only the relevant slices of the attribute index.
  (let [evidence? evidence-attributes/attribute?
        attrs (filter evidence? (keys (d/schema db)))
        datoms (if (= :read (get-in db [:config :schema-flexibility]))
                 (filter #(evidence? (:a %)) (d/datoms db :eavt))
                 (mapcat #(d/datoms db :aevt %) attrs))]
    (into #{} (map (juxt :e :a :v :tx)) datoms)))

(defn- merge-changes
  "Inspect only the exact changed sides selected for settlement, including
   newly attached stores. Unchanged read guards require no write grant."
  [fork]
  (let [entries (settlement/entries fork)]
    (when-not (and (map? entries)
                   (or (nil? (:systems fork))
                       (and (every? #(contains? entries %) (:systems fork))
                            (every? (fn [[sid {:keys [before after]}]]
                                      (or (contains? (:systems fork) sid) (= before after)))
                                    entries)))
                   (every? (fn [[_ {:keys [after]}]] (some? (:version after))) entries))
      (throw (ex-info "Incomplete retained decision" {:type ::unreadable-decision})))
    (into {}
          (for [[sid {:keys [before after]}] entries
                :when (not= before after)]
            (let [read-side (fn [side]
                              (or (settlement/view! (:world fork) sid side evidence-values)
                                  (throw (ex-info "Missing version in retained decision"
                                                  {:type ::unreadable-decision :sid sid}))))
                  previous (if before (read-side :before) #{})
                  current (read-side :after)]
              (when-not (= previous current)
                (throw (ex-info "A workspace cannot modify control evidence"
                                {:type :dvergr.room.evidence/evidence-in-settlement :sid sid})))
              [sid (if before :changed ::introduced)])))))

(defn- refused-systems [room-id changes]
  (let [may-write? (system-write-check room-id false)]
    (filterv #(or (nil? room-id) (not (may-write? %))) (sort-by str (keys changes)))))

(defn- merge-not-permitted [room-id systems]
  (ex-info (str "The fork changed databases this room may not write (its grant does "
                "not permit writes, or they were detached): " (pr-str systems)
                "; discard the fork")
           {:type ::merge-not-permitted :room/id room-id :systems systems}))

(defn- external-host [fork]
  (when-let [h (world/host (:world fork))]
    (when (and (:authorize h) (identical? h (world/host (:parent-world fork))))
      h)))

(defn assert-merge-permitted!
  "Check exact retained versions and current write permission before settlement."
  [slug fork]
  (let [changes (merge-changes fork)]
    (if-let [h (external-host fork)]
      (world/check-authority! h (settlement/entries fork))
      (let [room-id (merge-room-id slug)]
        (when-let [refused (seq (refused-systems room-id changes))]
          (throw (merge-not-permitted room-id (vec refused))))))))

(defn assert-system-merge-permitted!
  "`assert-merge-permitted!` for system `sid` alone, against the grants as
   they are now: the guard immediately before its durable merge (F8, the
   recheck at the substrate frontier). Returns true when permitted."
  [slug fork sid]
  (if-let [h (external-host fork)]
    (world/check-authority! h (select-keys (settlement/entries fork) [sid]))
    (let [room-id (merge-room-id slug)
          may-write? (system-write-check room-id false)]
      (or (may-write? sid)
          (let [changes (merge-changes fork)]
            (when (seq (refused-systems room-id (select-keys changes [sid])))
              (throw (merge-not-permitted room-id [sid])))
            true)))))

(defn assert-fork-merge-permitted!
  "Fresh room-grant preflight for an adopted settlement leaf (a layer `Fork`
   from a partition, port step 5c-3), against the durable origin room
   `slug` the trusted adopter supplies (not ancestry copied from an
   external descriptor). Only the leaf's own systems are checked, never its
   siblings', and only fixed partition leaves are accepted. Missing/error
   deltas for blocked systems fail closed; unchanged blocked systems do not
   prevent a no-op merge. Discard and persistence-only retries need no
   write grant. A fresh preflight, not a transaction with a grant writer."
  [slug fork]
  (when-not (and (:world fork) (uuid? (:id fork)) (:state fork))
    (throw (ex-info "Merge permission check requires a layer Fork"
                    {:type ::invalid-fork-handle})))
  (let [h (external-host fork)
        room-id (if h
                  (when (= slug (get-in h [:room :slug])) (get-in h [:room :incarnation]))
                  (:room/id (sdb/room-by-slug slug)))]
    (when-not room-id
      (throw (ex-info "Cannot resolve the adopted world's origin room"
                      {:type ::merge-not-permitted :room/slug slug})))
    (let [descriptor (settlement/describe fork)
          _ (when-not (:partition-of descriptor)
              (throw (ex-info "Merge permission check requires a fixed partition leaf"
                              {:type ::merge-scope-not-fixed})))
          changes (try (merge-changes fork)
                       (catch Throwable error
                         (throw (ex-info "Cannot inspect the selected world's merge delta"
                                         {:type ::merge-not-permitted :room/id room-id} error))))
          changes (select-keys changes (:systems descriptor))]
      (if h
        (world/check-authority! h (settlement/entries fork))
        (when-let [refused (seq (refused-systems room-id changes))]
          (throw (ex-info "The selected world changed systems its origin room may no longer write"
                          {:type ::merge-not-permitted :room/id room-id :systems (vec refused)})))))))

(defn- start-gc!
  "Start one system's GC: `gc-system!` answers a partial-cps computation,
   which runs only when it is called, and completes later (datahike's and the
   repository's sweeps are async-only). It is called here, with callbacks
   that log the outcome, so no caller is left holding a computation it could
   run later, after the room's grant changed."
  [sid cps]
  (cps (fn [report]
         (if (nil? report)
           (log/warn :rooms/gc-failed "Room storage GC failed" {:system sid :error "the GC returned nothing"})
           (log/info :rooms/gc-done "Room storage GC finished" {:system sid :report (pr-str report)})))
       (fn [error]
         (log/warn :rooms/gc-failed "Room storage GC failed" {:system sid :error (str error)})))
  :started)

(defn gc-room!
  "Reclaim unreachable storage of the room's systems in world `w` (the
   room's, or a fork of it), every GC-able system, but only of the systems the
   room may write (`system-write-check`): one attached on a grant that does
   not permit `:write` (a KB attached `:read` from another room), or no
   longer attached, is its owner's storage, and its GC (`:remove-before`
   collapses history) is the owner's to run. Each collection is started here
   and completes in the background (logged as `:rooms/gc-done` or
   `:rooms/gc-failed`). Returns {system-id -> :started}, or nil if no system
   may be collected."
  ([w room-id] (gc-room! w room-id {}))
  ([w room-id opts]
   (refuse-gc-unless-enabled! opts)
   (systems/require-world! w "gc-room!")
   (let [may-write? (system-write-check room-id true w)
         reports (into {}
                       (keep (fn [[sid sys]]
                               (when (and (may-write? sid)
                                          (satisfies? ygg-protocols/GarbageCollectable sys))
                                 [sid (start-gc! sid (ygg-gc/gc-system! sys opts))])))
                       (systems/registered w))]
     (when (seq reports) reports))))

(defn room-load-roots
  "Ordered virtual Geschichte roots for the SCI load-fn — own first, attached
  after — resolved in world `w`. The descriptors each hold a Muschel FS
  and may only be used by that world."
  [w room-id]
  (systems/require-world! w "room-load-roots")
  (->> (room-repos room-id)
       (keep (fn [{:keys [path]}]
               (let [sid (repo-system-name path)]
                 (when (systems/has? w sid)
                   (let [ws (geschichte/workspace-by-id! w sid)]
                     {:id (:id ws) :world w :root "/" :fs (geschichte/filesystem ws)})))))
       vec))

(defn roots-for-slug
  "Load-roots, in world `w`, for the system-DB room with `slug`, or nil if it
   isn't provisioned."
  [w slug]
  (systems/require-world! w "roots-for-slug")
  (when-let [r (sdb/room-by-slug slug)]
    (room-load-roots w (:room/id r))))

(defn kb-conn-for-slug
  "Fork-aware conn, in world `w`, to the OWN (writable) KB of the system-DB
   room with `slug`, or nil if it isn't provisioned. The `:kb-conn` the
   knowledge tools write to."
  [w slug]
  (systems/require-world! w "kb-conn-for-slug")
  (when-let [r (sdb/room-by-slug slug)]
    (room-kb-conn w (:room/id r))))

(defn room-mount-spec
  "Virtual Geschichte mount data for attached room repositories, resolved in
   world `w`."
  [w room-id]
  (systems/require-world! w "room-mount-spec")
  (->> (room-repos room-id)
       (keep (fn [{:keys [slug path permission]}]
               (let [sid (repo-system-name path)]
                 (when (systems/has? w sid)
                   [(str "/" slug)
                    (geschichte/filesystem (geschichte/workspace-by-id! w sid))
                    (= permission :read)]))))
       vec))

(defn- delete-tree! [path]
  (let [f (io/file path)]
    (when (.exists f)
      (doseq [c (reverse (file-seq f))] (.delete c)))))

(defn delete-room!
  "Remove a room: unregister + delete its OWN KB+repo systems (ygg `unregister!`
   + store deletion), retract the room + grants + owned systems from the registry.
   Attached (non-owned) systems are only detached, never deleted. Returns
   `{:deleted-room? :owned-systems-removed}`."
  [room-id]
  (let [owned (->> (sdb/systems-for-room room-id)
                   (filter #(= :owner (:permission %)))
                   (map :system))]
    ;; The systems live in the room's OWN world (RF5 S2), so unregister there;
    ;; a room without one (not hydrated) only has its stores deleted.
    (let [w (room-ctx-for room-id)
          unregister! #(when w (systems/unregister! w %))]
      (doseq [{:system/keys [type scope]} owned]
        (case type
          :repo (do (unregister! (repo-system-name scope))
                    (geschichte/delete-repository! scope)
                    (delete-tree! scope))
          :kb   (do (unregister! (kb-system-name scope))
                    (try (when (d/database-exists? (kb-cfg scope))
                           (sdh/delete-database! (kb-cfg scope)))
                         (catch Throwable _ nil))
                    (delete-tree! scope))
          :msgs (do (unregister! (msgs-system-name scope))
                    (try (when (d/database-exists? (msgs-cfg scope))
                           (sdh/delete-database! (msgs-cfg scope)))
                         (catch Throwable _ nil))
                    (delete-tree! scope))
          nil)))
    (swap! room-ctxs dissoc room-id)
    (sdb/delete-room! room-id (mapv :system/id owned))
    {:deleted-room? true :owned-systems-removed (count owned)}))
