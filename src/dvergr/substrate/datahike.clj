(ns dvergr.substrate.datahike
  "ONE idempotent helper to provision a dvergr-shaped datahike DB:
   create-if-missing → connect → install dvergr's schema → register as a
   forkable yggdrasil system in a world (`dvergr.substrate.systems`).

   This is the seam shared with product layers (simmis): every per-room /
   per-KB / system store is opened through the same call, so schema +
   branching stay uniform across all of them. dvergr's own
   call sites (`dvergr.system.rooms`, `dvergr.system.mail`) route through
   it too — the helper IS the documented provisioning idiom, not a wrapper
   beside it."
  (:require [datahike.api :as d]
            [yggdrasil.adapters.datahike :as dh-adapter]
            [dvergr.chat.schema :as cschema]
            [dvergr.runtime.threads :as threads]
            [dvergr.substrate.home-lock :as home-lock]
            [dvergr.substrate.systems :as systems]
            [dvergr.substrate.store-ids :as store-ids]))

(def diff-buf-size
  "Content-only child diffs buffered into the ancestor, cutting stored-object
   growth. Create-time-fixed and irreversible, so it applies to NEW stores only.
   Lives here rather than next to a store config because EVERY dvergr store uses
   the same value and `system.rooms` <-> `substrate.geschichte` cannot require
   each other.

   128, not the 256 the datahike-saas-starter uses: measured on a room-shaped
   store over 2000 message transactions, 256 is past the knee — MORE disk than
   128 (78 vs 57 MB) and slower (p50 13.4 vs 10.9 ms, p99 31.7 vs 17.1 ms). The
   budget counts ENTRIES, not bytes, so datom-sized elements want a smaller
   buffer than a blob-shaped workload.

     diff-buf   disk     objects   p50      p99
     0          320 MB   35355     25.1 ms  40.2 ms
     32          57 MB   14210     10.8 ms  18.4 ms
     128         57 MB   12697     10.9 ms  17.1 ms   <- knee
     256         78 MB   12436     13.4 ms  31.7 ms"
  128)

(defn delete-database!
  "Delete the database `cfg` names and the id recorded beside it, so a store
   created again at the same path gets its own."
  [cfg]
  (d/delete-database cfg)
  ;; only once the store is gone (the file backend can fail to delete without
  ;; saying so): a store that is left still needs its id
  (when-let [path (get-in cfg [:store :path])]
    (when-not (store-ids/store-exists? path)
      (store-ids/forget! path))))

(defn- hold-home!
  "A store on disk is the home's: its single writer is this process, or its
   open (or creation) is refused. A memory store belongs to no home."
  [cfg]
  (when (= :file (get-in cfg [:store :backend]))
    (home-lock/hold!)))

(defn connect
  "`d/connect` for a dvergr store: a store that refuses the id recorded beside
   it gets that explained, and a derived id it refused dropped
   (`store-ids/identity-mismatch-hint`). Connects without the caller's
   bindings: the connection (cached by store id) outlives the caller, and
   its writer would keep them (`threads/call-unbound`)."
  [cfg]
  (hold-home! cfg)
  (try (threads/call-unbound #(d/connect cfg))
       (catch clojure.lang.ExceptionInfo e
         (throw (if-let [path (get-in cfg [:store :path])]
                  (store-ids/identity-mismatch-hint path e)
                  e)))))

(defn connect!
  "Connect to `cfg`, creating the database first when it doesn't exist.
   Plain create+connect — no schema, no registration. Returns the conn."
  [cfg]
  (hold-home! cfg)
  (when-not (d/database-exists? cfg) (d/create-database cfg))
  (connect cfg))

(defn provision!
  "Provision a dvergr-shaped datahike DB. Idempotent — safe to call on every
   boot/open. Returns the conn.

   `world` is the world the system is registered in (the first argument,
   P6); the one-argument arity is `(provision! nil opts)`, which only
   provisions (`:register? false`).

   Opts (one of :conn / :cfg is required):
     :cfg          datahike config map — create-if-missing + connect
     :conn         an already-connected conn (e.g. briefkasten mail) — used as-is
     :schema?      install dvergr's full chat schema via `ensure-full-schema!`
                   (default true; guarded once-per-conn, cheap on re-call)
     :extra-schema extra schema tx (vector) transacted after the dvergr schema —
                   the product layer's OWN attributes (e.g. simmis categorical
                   attrs, the per-room scheduler schema). Re-transacting schema
                   is an idempotent upsert in datahike.
     :seed-tx      data tx (vector) transacted after schema — for seed rows
                   (e.g. a room's `:chat/*` row). Caller owns idempotency
                   (use upserting identity attrs).
     :system-name  yggdrasil system id (required when registering)
     :system-type  dvergr's system type for the registration's metadata
                   (`dvergr.substrate.systems`; default `:data`)
     :meta         more registration metadata (plain data, e.g. a grant)
     :policy       the layer's settlement hooks for it (e.g. a fork-created
                   store's `:cleanup`)
     :register?    register as a forkable yggdrasil DatahikeSystem in `world`
                   (default true; requires `:system-name` and a world)."
  ([opts] (provision! nil opts))
  ([world {:keys [cfg conn schema? extra-schema seed-tx system-name system-type meta policy register?]
           :or   {schema? true register? true system-type :data}}]
   {:pre [(or conn cfg)]}
   (when register?
     (systems/require-world! world "provision!")
     (assert system-name "provision!: :register? true requires :system-name"))
   (let [conn (or conn (connect! cfg))]
     (when schema?
       (cschema/ensure-full-schema! conn))
     (when (seq extra-schema)
       (d/transact conn (vec extra-schema)))
     (when (seq seed-tx)
       (d/transact conn (vec seed-tx)))
     (when register?
       (systems/register! world (dh-adapter/create conn {:system-name system-name}) system-type
                          (cond-> {:meta meta} policy (assoc :policy policy))))
     conn)))
