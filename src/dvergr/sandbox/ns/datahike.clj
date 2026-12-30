(ns dvergr.sandbox.ns.datahike
  "A faithful mirror of the datahike API for the agent sandbox — mounted in SCI as
   `datahike.api`. Ordinary datahike code the agent already knows works verbatim
   once it aliases the namespace, `(require '[datahike.api :as d])`:

     (d/q '[:find ?t :where [?e :entity/title ?t]] @dvergr.room/*kb*)
     (d/transact dvergr.room/*kb* [{:entity/title \"Note\"}])
     (d/create-database {:store {:backend :file :id \"notes\"} :schema-flexibility :write})
     (d/connect          {:store {:backend :file :id \"notes\"}})

   DATA ops (q/pull/transact/…) are the REAL datahike fns, resolved from
   `datahike.api`, on whatever conn/db the agent hands them.

   The LIFECYCLE fns keep datahike's real signatures (a config map) but are
   GUARDED: we OWN the storage. The config's `:store :id` (or the basename of its
   `:path`) is the database's logical NAME; we ignore/relocate the path under the
   room's systems dir — so the agent literally cannot point datahike at system-db
   or anywhere outside its room. A `:file` database is registered into the room's
   yggdrasil composite + a system-db grant, so it forks/merges/discards with the
   room and survives restart; a `:mem`/`:memory` database is a real ephemeral
   datahike (scratch, gone at turn end), not composite-registered.

   (Discovery + by-name access to the room's MANAGED databases — KB, messages,
   created data DBs — is dvergr-specific and lives in `dvergr.room`, not here.)"
  (:refer-clojure :exclude [sorted?])
  (:require [clojure.edn :as edn]
            [datahike.api :as d]
            [datahike.datom]
            [datahike.db.utils :as dbu]
            [datahike.impl.entity]
            [datahike.query.resolve :as resolve]
            [dvergr.effects :as effects]
            [dvergr.search.secondary :as secondary]
            [dvergr.system.rooms :as srooms]
            [dvergr.substrate.datahike :as sdh]
            [dvergr.runtime.ctx :as runtime-ctx]
            [org.replikativ.spindel.core :as spindel]
            [clojure.string :as str]
            [sci.fork :as sci-fork]
            [sci.core :as sci]))

(deftype SandboxDb [db]
  ;; A database value as sandbox code holds it. The value itself carries its
  ;; store, writer and config, which no sandbox code may reach; the mirrored
  ;; Datahike fns take this back and use the value inside.
  Object
  (toString [_] (str "#sandbox/db " (pr-str {:max-tx (:max-tx db) :max-eid (:max-eid db)}))))

(defmethod print-method SandboxDb [x ^java.io.Writer w]
  (.write w (str x)))

(declare world-connection? callable? untrusted seal sealed-sequence)

(def ^:private absent
  "The not-found marker of an entity lookup: an object no stored value is."
  (Object.))

(deftype SandboxEntity [^datahike.impl.entity.Entity e]
  ;; An entity as sandbox code holds it. Datahike's entity hands out its
  ;; stored values as they are, and holds its database; this one reads like
  ;; the entity (lookups, `contains?`, `keys`, `seq`, equality) and seals
  ;; every value it hands out, a referenced entity included. The mirrored
  ;; Datahike fns take it back.
  clojure.lang.ILookup
  (valAt [_ k] (seal (.valAt e k)))
  (valAt [_ k not-found]
    (let [v (.valAt e k absent)]
      (if (identical? absent v) not-found (seal v))))
  clojure.lang.IFn
  (invoke [this k] (.valAt this k))
  (invoke [this k not-found] (.valAt this k not-found))
  clojure.lang.Associative
  (containsKey [_ k] (.containsKey e k))
  (entryAt [_ k] (when (.containsKey e k) (clojure.lang.MapEntry. k (seal (.valAt e k)))))
  (assoc [_ _ _] (throw (UnsupportedOperationException. "An entity is read-only")))
  clojure.lang.IPersistentCollection
  (count [_] (count e))
  (cons [_ _] (throw (UnsupportedOperationException. "An entity is read-only")))
  (empty [_] {})
  (equiv [_ o] (and (instance? SandboxEntity o) (= e (.-e ^SandboxEntity o))))
  clojure.lang.Seqable
  (seq [_] (seq (mapv (fn [[k v]] (clojure.lang.MapEntry. k (seal v))) e)))
  Object
  (equals [this o] (.equiv this o))
  (hashCode [_] (hash e))
  (toString [_] (str "#sandbox/entity " (pr-str {:db/id (:db/id e)}))))

(defmethod print-method SandboxEntity [x ^java.io.Writer w]
  (.write w (str x)))

(declare scoped-value)

(defn- with-entity [snapshot eid f]
  (sdh/with-db! snapshot (fn [db] (f (d/entity db eid)))))

(deftype ScopedEntity [snapshot eid]
  ;; Retain an identity and a checkpoint, never the entity's native DB.
  ;; Nested references must obey the same grant on every lookup.
  clojure.lang.ILookup
  (valAt [this k] (.valAt this k nil))
  (valAt [_ k not-found]
    (with-entity snapshot eid
      (fn [entity]
        (let [v (get entity k absent)]
          (if (identical? absent v) not-found (scoped-value snapshot v))))))
  clojure.lang.IFn
  (invoke [this k] (.valAt this k))
  (invoke [this k not-found] (.valAt this k not-found))
  clojure.lang.Associative
  (containsKey [_ k] (with-entity snapshot eid #(contains? % k)))
  (entryAt [this k]
    (let [v (.valAt this k absent)]
      (when-not (identical? absent v) (clojure.lang.MapEntry. k v))))
  (assoc [_ _ _] (throw (UnsupportedOperationException. "An entity is read-only")))
  clojure.lang.IPersistentCollection
  (count [_] (with-entity snapshot eid count))
  (cons [_ _] (throw (UnsupportedOperationException. "An entity is read-only")))
  (empty [_] {})
  (equiv [_ o] (and (instance? ScopedEntity o)
                    (identical? snapshot (.-snapshot ^ScopedEntity o))
                    (= eid (.-eid ^ScopedEntity o))))
  clojure.lang.Seqable
  (seq [_] (with-entity snapshot eid
             (fn [entity]
               (seq (mapv (fn [[k v]] (clojure.lang.MapEntry. k (scoped-value snapshot v))) entity)))))
  Object
  (equals [this o] (.equiv this o))
  (hashCode [_] (hash [snapshot eid]))
  (toString [_] (str "#sandbox/entity " (pr-str {:db/id eid}))))

(defmethod print-method ScopedEntity [x ^java.io.Writer w] (.write w (str x)))

(defn- scoped-value [source x]
  (cond
    (instance? datahike.impl.entity.Entity x) (ScopedEntity. source (:db/id x))
    (set? x) (into #{} (map #(scoped-value source %)) x)
    :else (seal x)))

(defn- unseal-entity
  "The Datahike entity of a SandboxEntity, else `x`."
  [x]
  (if (instance? SandboxEntity x) (.-e ^SandboxEntity x) x))

(defn- leak!
  "A Datahike result that would hand sandbox code a host object."
  [x]
  (throw (ex-info "A Datahike result held a host object; sandbox code gets databases as handles only"
                  {:type ::host-object :class (str (class x))})))

(def ^:private float-array-class (Class/forName "[F"))
(def ^:private double-array-class (Class/forName "[D"))

(defn- plain?
  "A scalar of the kinds Datahike stores: the leaves of a value that may cross
   the sandbox boundary (a symbol only without metadata). Byte, float and
   double arrays are values too (`:db.type/bytes`, `:db.type/float-array`,
   `:db.type/double-array`)."
  [x]
  (or (nil? x) (string? x) (number? x) (keyword? x) (boolean? x)
      (uuid? x) (char? x) (inst? x) (bytes? x)
      (instance? float-array-class x) (instance? double-array-class x)
      (and (symbol? x) (nil? (meta x)))))

(defn- sorted? [x] (instance? clojure.lang.Sorted x))

(defn- seal-coll
  "`x` with `f` applied to its elements, or `x` itself when no element changed
   (an ordinary query result is scanned once and not copied)."
  [x f rebuild]
  (let [x (if (meta x) (with-meta x nil) x)] ; metadata is not part of a result
    (if (every? #(identical? % (f %)) x)
      x
      (rebuild x))))

(defn- sequence-step [f]
  (try (f)
       (catch InterruptedException _
         (.interrupt (Thread/currentThread))
         (throw (InterruptedException. "Sandbox Datahike sequence interrupted")))
       (catch Throwable error
         ;; Lazy backend exceptions must not export raw DB/store values in
         ;; their ex-data or cause after the initial mirrored call returned.
         (throw (ex-info (str "Sandbox Datahike sequence failed: " (ex-message error))
                         {:type ::sequence-failed})))))

(deftype SealedSequence [source replay offset]
  ;; Only the trusted datoms/seek-datoms boundary supplies a replay factory
  ;; over an immutable database snapshot. Generic consuming results are usable
  ;; locally but explicitly refuse forks. Neither source nor factory is exposed.
  sci-fork/Forkable
  (fork-value [_]
    (when-not replay
      (throw (ex-info "This sealed sequence has no immutable replay source"
                      {:type ::nonreplayable-result})))
    (sealed-sequence (delay (drop offset (replay))) replay offset))
  clojure.lang.Sequential
  clojure.lang.ISeq
  (first [_] (seal (sequence-step #(first @source))))
  (next [_] (when-let [tail (sequence-step #(next @source))]
              (sealed-sequence (delay tail) replay (inc offset))))
  (more [this] (or (.next this) ()))
  (cons [this value] (clojure.lang.Cons. value this))
  (seq [this] (when (sequence-step #(seq @source)) this))
  (count [_] (sequence-step #(count @source)))
  (empty [_] ())
  (equiv [this other] (= (map identity this) other))
  clojure.lang.IHashEq
  (hasheq [this] (hash (map identity this)))
  java.lang.Iterable
  (iterator [this] (clojure.lang.SeqIterator. this))
  Object
  (equals [this other] (.equiv this other))
  (hashCode [this] (.hashCode ^Object (map identity this)))
  (toString [this] (pr-str (map identity this))))

(defn- sealed-sequence [source replay offset]
  (SealedSequence. source replay offset))

(defmethod print-method SealedSequence [x ^java.io.Writer w]
  (.write w (str x)))

(defn seal
  "What sandbox code gets for `x`, deeply. Only data crosses: scalars
   (`plain?`), and maps, vectors, sets and sequences of data, without their
   metadata; a database value becomes a SandboxDb, an entity a SandboxEntity
   (which seals the values it hands out), a transaction report a map, and
   handles and datoms whose every slot is data pass.
   Anything else (a connection, store, reference, function, sorted
   collection, exception, other object) fails closed. A collection that
   holds nothing to seal comes back as it is."
  [x]
  (cond
    (plain? x) x
    (symbol? x) (with-meta x nil)
    (instance? SandboxDb x) x
    (world-connection? x) x
    (instance? ScopedEntity x) x
    (instance? SandboxEntity x) x
    (instance? SealedSequence x) x
    (instance? datahike.impl.entity.Entity x) (SandboxEntity. x)
    (instance? datahike.datom.Datom x)
    (if (every? #(identical? % (seal %)) [(:e x) (:a x) (:v x) (:tx x) (:added x)]) x (leak! x))
    (or (dbu/db? x) (sdh/snapshot? x)) (SandboxDb. x)
    (sorted? x) (leak! x) ; its comparator is a function
    (record? x) (if (contains? x :db-after) (seal (into {} x)) (leak! x)) ; a transaction report
    (map? x) (let [x (if (meta x) (with-meta x nil) x)]
               (if (every? (fn [[k v]] (and (identical? k (seal k)) (identical? v (seal v)))) x)
                 x
                 (persistent! (reduce-kv (fn [m k v] (assoc! m (seal k) (seal v)))
                                         (transient (empty x)) x))))
    (vector? x) (seal-coll x seal #(mapv seal %))
    (set? x) (seal-coll x seal #(into (empty %) (map seal) %))
    (seq? x) (sealed-sequence (delay x) nil 0)
    ;; an index slice (`datoms`, `seek-datoms`): sealed as it is read
    (instance? clojure.lang.Seqable x) (sealed-sequence (delay (seq x)) nil 0)
    (instance? java.lang.Iterable x)
    (sealed-sequence (delay (iterator-seq (.iterator ^java.lang.Iterable x))) nil 0)
    :else (leak! x)))

(defn- data?
  "Whether `x` is data sandbox code may write: `plain?` scalars, and maps,
   vectors, sets and sequences of data, unsorted and without metadata that
   is not data itself."
  [x]
  (cond
    (plain? x) true
    (symbol? x) (data? (meta x))
    (or (sorted? x) (record? x)) false
    (or (map? x) (vector? x) (set? x) (seq? x))
    (and (or (nil? (meta x)) (data? (meta x)))
         (every? (if (map? x) (fn [[k v]] (and (data? k) (data? v))) data?) x))
    :else false))

(defn unseal
  "The database value of a SandboxDb, else `x`."
  [x]
  (if (instance? SandboxDb x) (.-db ^SandboxDb x) x))

(deftype WorldConnection [resolver write-refusal]
  ;; `write-refusal`: nil when the connection may be written, else a 0-arg fn
  ;; asked at each write, in the selected world, that answers nil (write) or
  ;; why the write is refused. Asked at each write, not once: a grant
  ;; downgraded or detached after the handle was handed out refuses from then on.
  clojure.lang.IDeref
  (deref [_]
    (let [binding (resolver)]
      (seal (if (sdh/bound-database? binding) (sdh/snapshot binding) @binding))))

  sci-fork/Forkable
  (fork-value [this]
    ;; The handle is immutable. Its resolver consults the dynamically selected
    ;; Spindel world, so sharing the handle selects a different Ygg connection
    ;; after a world fork rather than sharing the connection itself.
    this))

(defn- world-connection? [x] (instance? WorldConnection x))

(defn world-connection
  "Create an ambient Datahike connection handle. Deref returns the selected
   connection's DB, sealed; mirrored Datahike functions unwrap it to the
   connection. `write-refusal` (optional) makes the handle read-only where it
   answers: a 0-arg fn asked before every `transact`/`transact!` through the
   handle, nil to let it write, else the reason it may not (the write throws,
   nothing is written). Without it the handle writes."
  ([resolve-conn] (world-connection resolve-conn nil))
  ([resolve-conn write-refusal]
   (WorldConnection. resolve-conn write-refusal)))

(defn read-only-connection
  "A handle that reads like `(world-connection resolve-conn)` and refuses
   every write with `reason`."
  [resolve-conn reason]
  (world-connection resolve-conn (constantly reason)))

(deftype QuerySource [resolve-db attributes]
  Object
  (toString [_] "#sandbox/query-source")
  sci-fork/Forkable
  (fork-value [this] this))

(defn refuse-write!
  "Throws when `target` is a read-only handle (`world-connection`'s
   `write-refusal` answers a reason). Returns nil otherwise; what is not a
   handle Datahike itself refuses to transact (a database value), or the
   host handed the sandbox on purpose."
  [target]
  (when (instance? QuerySource target)
    (throw (ex-info "A query source is read-only. Transact against a writable connection."
                    {:type ::read-only})))
  (when (instance? WorldConnection target)
    (when-let [refusal (.-write-refusal ^WorldConnection target)]
      (when-let [reason (refusal)]
        (throw (ex-info (str "This database is read-only here: " reason)
                        {:type ::read-only}))))))

(defn room-database
  "The handle sandbox code gets for the database named `nm` attached to the
   room `room-id-fn` answers, resolved in the world `ctx-fn` selects at each
   use (`dvergr.system.rooms/room-database-by-name`). It writes only while the
   room's grant on the database permits `:write` and it is not the room's
   messages store; otherwise it reads and refuses every write."
  [room-id-fn ctx-fn nm]
  (let [lookup #(srooms/room-database-by-name (ctx-fn) (room-id-fn) nm)]
    (world-connection
     #(or (:conn (lookup))
          (throw (ex-info (str "No database named " (pr-str (name nm)) " in this room")
                          {:name nm})))
     #(let [{:keys [type permission writable? write-refusal] :as found} (lookup)]
        (cond
          (nil? found) (str "no database named " (pr-str (name nm)) " is attached to this room")
          writable? nil
          write-refusal write-refusal
          (= :msgs type) (str (pr-str (name nm)) " is a messages store; post messages with "
                              "dvergr.room/post!")
          :else (str (pr-str (name nm)) " is attached to this room with a "
                     (pr-str permission) " grant, which does not permit writes"))))))

(defn resolve-connection
  "Resolve a WorldConnection to its connection and a SandboxDb to its
   database value, otherwise return `value` unchanged."
  [value]
  (cond
    (instance? WorldConnection value)
    (or ((.-resolver ^WorldConnection value))
        (throw (ex-info "Ambient Datahike connection is unavailable in this world"
                        {:type ::connection-unavailable})))

    (instance? SandboxDb value) (unseal value)
    (instance? SandboxEntity value) (unseal-entity value)
    :else value))

(defn db-of
  "The database value behind a WorldConnection, for host code."
  [conn]
  @(resolve-connection conn))

(defn- callable?
  "Code Datahike would call: a function, a var, a multimethod, any other
   invokable that is not data (keywords, symbols and collections are data;
   they invoke as lookups)."
  [x]
  (and (ifn? x) (not (keyword? x)) (not (symbol? x)) (not (coll? x))))

(defn- sealing-fn
  "`f` (sandbox code Datahike calls back: a query function, an aggregate, a
   filter predicate) seeing sealed values; anything else as it is."
  [f]
  (if (callable? f)
    (fn [& args] (apply f (map seal args)))
    f))

(defn- sealing-input
  "A query input with every callable in it, at any depth of a tuple,
   collection or relation input, seeing sealed values."
  [x]
  ;; An entity stays a SandboxEntity here: a query computes on its
  ;; attributes (a function clause over it), so its values stay sealed.
  (cond
    (callable? x) (sealing-fn x)
    (map? x) (into (empty x) (map (fn [[k v]] [(sealing-input k) (sealing-input v)])) x)
    (vector? x) (mapv sealing-input x)
    (set? x) (into (empty x) (map sealing-input) x)
    (sequential? x) (map sealing-input x)
    :else x))

;; ---------------------------------------------------------------------------
;; Queries. A database is unsealed only where the query declares a source
;; (`$`, `$x` in :in, or the default source). A call, in the query or its
;; rules and in list or vector form, takes a source only as the first
;; argument of one of Datahike's own lookups. Otherwise [(identity $) ?db],
;; [(get $ :store) ?s], [(?f $) ?x], [[?f $] ?x] or a lookup's default
;; argument would bind the raw database, its store or a callback over it.

(def ^:private source-fns
  "Query functions that take a database source, as their first argument."
  '#{get-else get-some missing? pull})

(defn- source-sym? [x]
  (and (symbol? x) (str/starts-with? (name x) "$")))

(defn- query-form [query]
  (if (string? query) (edn/read-string query) query))

(defn- in-bindings
  "The :in of `query` (vector or map form); `[$]` when it declares none."
  [query]
  (let [in (if (map? query)
             (:in query)
             (->> query (drop-while #(not= :in %)) rest (take-while (complement keyword?))))]
    (if (seq in) (vec in) '[$])))

(defn- refuse-query! [why form]
  (throw (ex-info (str why ": " (pr-str form))
                  {:type ::source-in-function :clause (pr-str form)})))

(defn- check-bindings!
  "Every name an :in binds is a variable (`?x`), a source (`$`, `$x`), the
   rules (`%`) or `_`/`...`, so no input can stand in for a function name
   such as `pull`."
  [bindings]
  (doseq [x (tree-seq coll? seq bindings)
          :when (and (symbol? x)
                     (not (str/starts-with? (name x) "?"))
                     (not (source-sym? x))
                     (not (#{'% '_ '...} x)))]
    (refuse-query! "A query input binds a variable (?x), a source ($) or the rules (%)" x)))

(defn- check-source-use!
  "Throws when a call in `forms` (a query, its rules) takes a source other
   than as the first argument of an unqualified `source-fns` lookup. A form
   that starts with a source (a data pattern or rule call on that source)
   is not a call."
  [forms]
  (doseq [x (tree-seq coll? seq forms)
          :when (and (sequential? x) (symbol? (first x)) (not (source-sym? (first x))))]
    (let [[f & args] x
          lookup? (and (nil? (namespace f)) (contains? source-fns f))]
      (when (some source-sym? (if lookup? (rest args) args))
        (refuse-query! (str "A query function takes a database only as the first argument "
                            "of get-else, get-some, missing? or pull")
                       x)))))

(defn- in-variables
  "The variables (`?x`) an :in binds, at any depth of its bindings."
  [bindings]
  (into #{} (filter #(and (symbol? %) (str/starts-with? (name %) "?")))
        (tree-seq coll? seq bindings)))

(defn- check-call-heads!
  "Throws when a call in `forms` (a query, its rules) names its function by a
   variable that no :in binds. An input callable is wrapped to see sealed
   values; a variable bound by a data pattern would be a stored value, called
   as it is (`[?e :f ?f] [(?f) ?x]`). A call is a list anywhere, or the
   leading vector of a clause."
  [forms inputs]
  (let [var-head? #(and (symbol? %) (str/starts-with? (name %) "?") (not (contains? inputs %)))]
    (doseq [x (tree-seq coll? seq forms)
            :let [call (cond (and (seq? x) (seq x)) x
                             (and (vector? x) (sequential? (first x))) (first x))]
            :when (and call (var-head? (first call)))]
      (refuse-query! "A query calls a function only by name or through a query input" call))))

(defn- check-no-nested-query!
  "Throws when `forms` (a query, its rules) call `q`. A nested query is a
   query built-in, run without the checks and sealing of this boundary, and
   it may not take a database here (`check-source-use!`): it could only
   compute on values the outer query hands it, such as a stored value bound
   by a data pattern."
  [forms]
  (doseq [x (tree-seq coll? seq forms)
          :let [call (cond (and (seq? x) (seq x)) x
                           (and (vector? x) (sequential? (first x))) (first x))]
          :when (and call (symbol? (first call)) (= "q" (name (first call))))]
    (refuse-query! "A sandbox query does not nest queries" call)))

(defn query-source
  "A host-authorized read source for q, pull, pull-many, schema and commit-id. The resolver
   checks the current world and grant on every use. An attribute allowlist
   limits both schema discovery and query datoms."
  ([resolve-db] (query-source resolve-db nil))
  ([resolve-db attributes]
   (when-not (or (nil? attributes) (set? attributes))
     (throw (ex-info "Expected an attribute set" {})))
   (QuerySource. resolve-db attributes)))

(defn- source-db [^QuerySource source]
  (let [db ((.-resolve-db source))]
    (when-not (dbu/db? db)
      (throw (ex-info "Query source unavailable" {})))
    db))

(defn- search-source
  "Ranked [entity score] tuples for a d/q relation input. An attribute-filtered
   source cannot grant access to the underlying index or its scores."
  ([source ident text] (search-source source ident text {}))
  ([source ident text opts]
   (let [limit (get opts :limit 20)]
     (when-not (and (instance? QuerySource source) (nil? (.-attributes ^QuerySource source))
                    (keyword? ident) (string? text) (<= 1 (count text) 1024)
                    (map? opts) (every? #{:limit} (keys opts))
                    (integer? limit) (<= 1 limit 1000))
       (throw (ex-info "Expected a whole query source, index, text and optional limit (1–1000)" {})))
     (let [db (source-db source)]
       (when-not (and (= :scriptum (get-in db [:schema ident :db.secondary/type]))
                      (secondary/ready? db ident) (get-in db [:secondary-indices ident]))
         (throw (ex-info "Full-text index unavailable at this snapshot" {})))
       (try (seal (secondary/search db ident text {:limit limit}))
            (catch Exception _ (throw (ex-info "Full-text query failed" {}))))))))

(defn- source-input [value]
  (if (instance? QuerySource value)
    (let [db (source-db value)]
      (if-let [attrs (.-attributes ^QuerySource value)]
        (d/filter db (fn [_ datom] (contains? attrs (:a datom))))
        db))
    (unseal value)))

(defn- query-args
  "A query's inputs as Datahike takes them: databases unsealed in source
   positions, callables seeing sealed values, bindings and rules checked."
  [query inputs]
  (let [query (query-form query)
        bindings (in-bindings query)
        rules (keep-indexed (fn [i b] (when (= '% b) (query-form (nth inputs i nil)))) bindings)]
    (check-bindings! bindings)
    (check-source-use! (into [query] rules))
    ;; A rule's variables are its own (renamed when the rule expands), so an
    ;; outer input of the same name says nothing about them: a rule calls
    ;; functions by name only.
    (check-no-nested-query! (into [query] rules))
    (check-call-heads! [query] (in-variables bindings))
    (check-call-heads! (vec rules) #{})
    (into []
          (map-indexed (fn [i v]
                         (if (source-sym? (get bindings i)) (source-input v) (sealing-input v))))
          inputs)))

(defn- tx-forms
  "The transaction forms of `tx` (a collection, or a map with :tx-data)."
  [tx]
  (if (map? tx) (:tx-data tx) tx))

(defn- host-args
  "The arguments of a mirrored Datahike call as the real fn takes them: the
   database (or connection) argument unsealed, query inputs as `query-args`
   has them, a filter predicate seeing sealed databases. Any other handle
   stays sealed, so Datahike never computes on a raw value there."
  [sym args]
  (case sym
    (schema commit-id)
    (let [[target & more] args]
      (cons (if (instance? QuerySource target) (source-db target) (resolve-connection target)) more))
    (pull pull-many)
    (let [[target & more] args]
      (cons (if (instance? QuerySource target) (source-input target) (resolve-connection target)) more))
    q (if (and (map? (first args)) (contains? (first args) :query))
        (let [{:keys [query] :as m} (first args)]
          (into [(update m :args #(query-args query (vec %)))] (rest args)))
        (into [(first args)] (query-args (first args) (vec (rest args)))))
    (let [[target & more] args
          more (vec more)]
      (into [(resolve-connection target)]
            (case sym
              filter (if (fn? (first more))
                       (update more 0 sealing-fn)
                       (throw (ex-info "A filter predicate is a function" {:type ::filter-predicate})))
              more)))))

(declare sandbox-error)

(defn- sealed-result
  "A mirrored call's result as sandbox code gets it: sealed deeply, and a
   pending transaction sealed when it is dereferenced, its failure a fresh
   sandbox error (`sandbox-error`) like a synchronous one's."
  [sym x]
  (if (and (instance? clojure.lang.IDeref x) (instance? clojure.lang.IPending x)
           (not (world-connection? x)))
    (let [settled (fn [f] (try (f) (catch Throwable error (throw (sandbox-error sym [] error)))))]
      (reify
        clojure.lang.IDeref
        (deref [_] (settled #(seal @x)))
        clojure.lang.IBlockingDeref
        (deref [_ ms timeout] (settled #(let [v (deref x ms ::timeout)]
                                          (if (= ::timeout v) timeout (seal v)))))
        clojure.lang.IPending
        (isRealized [_] (realized? x))))
    (seal x)))

(defn- sandbox-error
  "A fresh error for sandbox code: the message, the operation and its
   argument types, and no cause (a cause's ex-data can hold the raw values
   Datahike was given)."
  [sym resolved ^Throwable error]
  (ex-info (str "Sandbox Datahike operation " sym " failed: " (ex-message error))
           {:operation sym
            :argument-types (mapv #(some-> % class str) resolved)}))

;; The safe DATA surface of datahike.api — resolved from the real namespace so the
;; mirror never drifts. Lifecycle (connect/create/delete/exists?) is GUARDED below.
(def ^:private data-ops
  '[q pull pull-many entity entity-db datoms seek-datoms
    schema commit-id reverse-schema metrics db history as-of since filter
    transact transact! with])

(defn- replayable-database? [db]
  ;; FilteredDB contains an arbitrary predicate. Its results can be consumed
  ;; locally, but must not silently carry that callback into another SCI world.
  (cond
    (instance? datahike.db.DB db) true
    (instance? datahike.db.HistoricalDB db) (recur (.-origin-db ^datahike.db.HistoricalDB db))
    (instance? datahike.db.AsOfDB db) (recur (.-origin-db ^datahike.db.AsOfDB db))
    (instance? datahike.db.SinceDB db) (recur (.-origin-db ^datahike.db.SinceDB db))
    :else false))

(defn- immutable-index-argument? [x]
  ;; A replay closure must not retain mutable/consuming arguments or callbacks.
  ;; Unknown arguments retain native local-call behavior, but cannot fork.
  (cond
    (or (nil? x) (string? x) (number? x) (keyword? x) (boolean? x)
        (uuid? x) (char? x)) true
    (symbol? x) (nil? (meta x))
    (and (nil? (meta x)) (not (record? x)) (not (sorted? x))
         (or (vector? x) (set? x) (map? x)
             (instance? clojure.lang.PersistentList x)
             (instance? clojure.lang.PersistentList$EmptyList x)))
    (every? immutable-index-argument? (if (map? x) (mapcat identity x) x))
    :else false))

(defn- certified-evaluation-attr? [x]
  (and (keyword? x)
       (contains? #{"attempt" "attempt.check"
                    "scorecard" "scorecard.summary"}
                  (namespace x))))

(defn- certified-evaluation-entity? [db eid]
  (try
    (let [entity (d/entity db eid)]
      (boolean (or (:attempt/id entity) (:attempt.check/id entity)
                   (:scorecard/id entity) (:scorecard.summary/id entity))))
    (catch Throwable _ false)))

(def ^:private code-attrs
  "Attributes whose values Datahike runs as code: a transaction function,
   and attribute or entity predicates (symbols a later write resolves, also
   a host write outside the sandbox's resolver)."
  #{:db/fn :db.attr/preds :db.entity/preds})

(def ^:private tx-ops
  "The transaction operations sandbox code may use: Datahike's own, as
   `datahike.db.transaction` dispatches them, without :db.fn/call (it runs a
   function on the raw database) and :db.ensure/preds (it runs predicates).
   Any other keyword is an ident Datahike would call as a transaction
   function."
  #{:db/add :db/retract :db/retractEntity :db.fn/retractEntity :db.fn/retractAttribute
    :db/cas :db.fn/cas :db/purge :db.purge/entity :db.purge/attribute
    :db.history.purge/before :db.ensure/attrs})

(defn- assert-no-certified-evaluation-write!
  "`tx-data` when sandbox code may transact it against `db`: no function
   calls (`:db.fn/call` would run sandbox code on the raw database) and no
   writes to certified evaluation projections."
  [db tx-data]
  (doseq [form tx-data]
    (when (instance? datahike.datom.Datom form)
      ;; neither a map nor a form: its entity and attribute slots would pass
      ;; every check below
      (throw (ex-info "A transaction lists maps and forms; datoms are not accepted in the sandbox"
                      {:type ::datom-entry})))
    (when (or (and (sequential? form) (not (contains? tx-ops (first form))))
              (some #(and (map? %) (some (partial contains? %) code-attrs))
                    (tree-seq coll? seq form))
              (and (sequential? form) (contains? code-attrs (nth form 2 nil))))
      (throw (ex-info (str "Transaction functions and predicates (:db.fn/call, :db/fn, :db.attr/preds, "
                           ":db.entity/preds, an ident as the operation) are not available in the sandbox: " (pr-str (if (map? form) (keys form) (first form))))
                      {:type ::tx-function})))
    (let [protected?
          (cond
            (map? form)
            (or (some certified-evaluation-attr? (keys form))
                (certified-evaluation-entity? db (:db/id form)))

            (sequential? form)
            (let [[op eid attr] form]
              (or (certified-evaluation-attr? attr)
                  (and (vector? eid)
                       (certified-evaluation-attr? (first eid)))
                  (and (#{:db/retractEntity :db.fn/retractEntity} op)
                       (certified-evaluation-entity? db eid))))

            :else false)]
      (when protected?
        (throw
         (ex-info "Certified evaluation projections are host-owned and read-only in SCI"
                  {:type ::protected-evaluation-write :tx-form (pr-str form)})))))
  (when-not (data? (vec tx-data))
    (throw (ex-info (str "A transaction is data: functions in it, and values that are not "
                         "plain data (objects, sorted collections), are not available in the sandbox")
                    {:type ::tx-function})))
  tx-data)

(defn- assert-no-code-attrs!
  "Throws when `tx` names a `code-attrs` attribute anywhere: a map key at
   any depth (nested entity maps, :tx-meta), or the attribute of a
   transaction form; a numeric attribute id (:attribute-refs?) is resolved
   against `db` first."
  [db tx]
  (let [ident (fn [a] (if (number? a)
                        (try (:db/ident (d/entity db a)) (catch Throwable _ nil))
                        a))
        code? #(contains? code-attrs (ident %))]
    (doseq [x (tree-seq coll? seq tx)]
      (when (or (and (map? x) (some code? (keys x)))
                (and (sequential? x) (keyword? (first x)) (code? (nth x 2 nil))))
        (throw (ex-info (str "Transaction functions and predicates (:db/fn, :db.attr/preds, "
                             ":db.entity/preds) are not available in the sandbox")
                        {:type ::tx-function}))))))

(defn- cfg-name
  "The logical database name from a datahike config: `:store :id`, else the
   basename of `:store :path`. We own placement, so this is the only handle."
  [cfg]
  (or (some-> (get-in cfg [:store :id]) str (str/replace #"^:" "") not-empty)
      (some-> (get-in cfg [:store :path]) str (str/split #"/") last not-empty)
      (throw (ex-info "datahike config needs a :store :id (the database name)" {:cfg cfg}))))

(defn- mem? [cfg] (boolean (#{:mem :memory} (get-in cfg [:store :backend]))))

(defn- entry-conn [entry]
  (if (map? entry) (:connection entry) entry))

(defn- world-memory-config
  "Translate an agent-visible logical memory config into a process-global
   Datahike config namespaced by the selected interpreter world."
  [cfg binding-resolver]
  (let [binding (when binding-resolver (binding-resolver))
        logical-name (cfg-name cfg)
        world-key (str (:capability-id binding) "|"
                       (:room-runtime-id binding) "|"
                       (:room-incarnation binding) "|"
                       logical-name)
        physical-id (if binding-resolver
                      (java.util.UUID/nameUUIDFromBytes
                       (.getBytes world-key java.nio.charset.StandardCharsets/UTF_8))
                      (random-uuid))]
    (when (and (contains? cfg :initial-tx) (not (sequential? (:initial-tx cfg))))
      ;; Datahike reads a string as a host file path
      (throw (ex-info "A scratch database's :initial-tx is a collection of transaction forms"
                      {:type ::initial-tx})))
    ;; only these keys: a writer, index or store override would hand
    ;; Datahike sandbox code to run on the raw database
    (merge (select-keys cfg [:schema-flexibility :keep-history? :attribute-refs? :initial-tx])
           {:store {:backend :memory :id physical-id}})))

(defn dispose-ephemeral-databases!
  "Release/delete selected scratch databases. Incomplete exact entries remain
   owned for retry; connection release and deletion have separate ACKs. The
   caller must fence work using this capability before starting cleanup."
  [binding-resolver binding-swap!]
  (when (and binding-resolver binding-swap!)
    (let [entries (or (:ephemeral-databases (binding-resolver)) {})
          update-entry!
          (fn [name expected f]
            (binding-swap!
             (fn [binding]
               ;; by value: world state read in a fork is a copy (never
               ;; identical? to what an earlier read returned)
               (when-not (= expected (get-in binding [:ephemeral-databases name]))
                 (throw (ex-info "Scratch cleanup no longer owns its exact database"
                                 {:type ::stale-cleanup :name name})))
               (update binding :ephemeral-databases f))))]
      (reduce-kv
       (fn [errors name entry]
         (try
           (let [conn (entry-conn entry)
                 cfg (:config entry)
                 released
                 (if (and conn (not (::connection-released? entry)))
                   (do
                     (d/release conn)
                     (get-in (update-entry! name entry
                                            #(assoc % name (assoc entry ::connection-released? true)))
                             [:ephemeral-databases name]))
                   entry)]
             (when (and cfg (d/database-exists? cfg))
               (d/delete-database cfg))
             (update-entry! name released #(dissoc % name))
             errors)
           (catch Throwable error (conj errors {:name name :error error}))))
       [] entries))))

(def ^:private sealing-safe-fns
  "Datahike's `safe-fns` (pure core, string and math functions), each seeing
   its arguments sealed: a stored host object that a query clause reaches
   (through a data pattern, `get-else`, a rule) fails closed instead of
   being called or passed on. Built once, so Datahike's plan cache, keyed by
   the resolver, keeps its entries."
  (into {} (map (fn [[sym f]] [sym (sealing-fn f)])) resolve/safe-fns))

(defn- sandbox-symbol-resolver
  "`safe-symbol-resolver` with the pure functions sealing their arguments;
   Datahike's own query functions (`pull`, `datoms`, ...), which take a
   database by design, and the registry as they are."
  [sym]
  (or (get sealing-safe-fns sym)
      (resolve/safe-symbol-resolver sym)))

(defn untrusted
  "Run `f` resolving query/predicate function symbols as Datahike's server
   does (`safe-symbol-resolver`: pure clojure.core, clojure.string,
   read-only Datahike fns, registered fns). Embedded Datahike resolves them
   permissively (any var, reflection), so a sandboxed query clause such as
   [(slurp ?p) ?x] or [(clojure.java.shell/sh ...) ?x] would run on the host
   past SCI."
  [f]
  (binding [resolve/*symbol-resolver* sandbox-symbol-resolver] (f)))

(defn- scoped-result [sym f resolved]
  ;; A scoped DB in SCI is an immutable checkpoint token. Query evaluation
  ;; and any index traversal must finish inside its authorized read.
  (let [opts? (and (= sym 'q) (map? (first resolved)) (contains? (first resolved) :query))
        inputs (if opts? (:args (first resolved)) resolved)
        snapshots (distinct (filter sdh/snapshot? inputs))
        source (first snapshots)]
    (cond
      (and (= sym 'db) (sdh/bound-database? (first inputs)))
      (seal (sdh/snapshot (first inputs)))

      (and (= sym 'entity-db) (instance? ScopedEntity (first inputs)))
      (let [snapshot (.-snapshot ^ScopedEntity (first inputs))]
        (sdh/with-db! snapshot (fn [_] (seal snapshot))))

      (not source)
      (throw (ex-info "Expected a database snapshot" {}))

      (= sym 'filter)
      (let [predicate (second inputs)]
        (seal (sdh/derived source #(untrusted (fn [] (f % (fn [_ datom] (predicate source datom))))))))

      (#{'history 'as-of 'since} sym)
      (seal (sdh/derived source #(untrusted (fn [] (apply f % (rest inputs))))))

      :else
      (let [replace-inputs (fn [values]
                             (let [args (mapv #(get values % %) inputs)]
                               (if opts? (cons (assoc (first resolved) :args args) (rest resolved)) args)))]
        (sdh/with-snapshots!
          snapshots
          (fn [values]
            (let [result (untrusted #(apply f (replace-inputs values)))]
              (case sym
                (datoms seek-datoms) (seal (vec result))
                entity (scoped-value source result)
                (sealed-result sym (if (seq? result) (vec result) result))))))))))

(defn- scoped-call? [sym args]
  (or (instance? ScopedEntity (first args))
      (sdh/bound-database? (first args))
      (some sdh/snapshot? args)
      (and (= sym 'q) (map? (first args)) (some sdh/snapshot? (:args (first args))))))

(defn add-datahike-ns!
  "Mount the faithful datahike API under `datahike.api`, with lifecycle fns
   guarded to room `room-id` (resolved fork-aware under `ctx`)."
  [sci-ctx room-id ctx & [binding-resolver binding-swap! effects]]
  (let [data      (into {} (keep (fn [sym]
                                   (when-let [v (ns-resolve 'datahike.api sym)]
                                     (let [f @v]
                                       [sym (fn [& args]
                                              (let [resolved (host-args sym args)]
                                                (try
                                                  (cond
                                                    (scoped-call? sym resolved)
                                                    (scoped-result sym f resolved)

                                                    (#{'datoms 'seek-datoms} sym)
                                                    ;; Keep the exact immutable DB value and arguments,
                                                    ;; not a consuming parent cursor or live connection.
                                                    (let [replay #(untrusted (fn [] (apply f resolved)))]
                                                      (when-not (dbu/db? (first resolved))
                                                        (throw (ex-info "Index reads require a database snapshot" {})))
                                                      (sealed-sequence (delay (replay))
                                                                       (when (and (replayable-database? (first resolved))
                                                                                  (every? immutable-index-argument? (rest resolved)))
                                                                         replay) 0))
                                                    :else
                                                    (let [result (untrusted #(apply f resolved))
                                                          attrs (when (and (= sym 'schema) (instance? QuerySource (first args)))
                                                                  (.-attributes ^QuerySource (first args)))]
                                                      (sealed-result sym (if attrs (select-keys result attrs) result))))
                                                  (catch Throwable error
                                                    (throw (sandbox-error sym resolved error))))))])))
                                 data-ops))
        ;; Writes: the forms are checked as Datahike reads them (a collection,
        ;; or a map's :tx-data), so the guard sees what is transacted.
        writing   (fn [sym f conn tx]
                    (let [target (resolve-connection conn)
                          checked (fn [db]
                                    (when (map? tx)
                                      (assert-no-certified-evaluation-write! nil [(dissoc tx :tx-data)]))
                                    (let [forms (assert-no-certified-evaluation-write! db (tx-forms tx))
                                          tx (if (map? tx) (assoc tx :tx-data forms) forms)]
                                      (assert-no-code-attrs! db tx)
                                      tx))]
                      (try
                        (cond
                          (and (= sym 'with) (sdh/bound-database? target))
                          (throw (ex-info "with requires a database value" {}))

                          (and (not= sym 'with) (sdh/snapshot? target))
                          (throw (ex-info "transact requires a connection" {}))

                          (sdh/bound-database? target)
                          (let [report (sdh/transact-room!
                                        target (fn [writer]
                                                 (let [forms (checked @writer)]
                                                   (untrusted #(d/transact writer forms)))))]
                            (if (= sym 'transact!)
                              (sealed-result sym (deliver (promise) report))
                              (seal report)))

                          (sdh/snapshot? target)
                          (sdh/with-db! target
                            (fn [db]
                              (let [forms (checked db)
                                    result (untrusted #(d/with db forms))
                                    ;; Preserve the transaction time across repeated
                                    ;; reads of a hypothetical version.
                                    replay (assoc (if (map? forms) forms {:tx-data forms})
                                                  :tx-meta (:tx-meta result))
                                    apply-tx #(untrusted (fn [] (d/with % replay)))]
                                (seal (assoc (into {} result)
                                             :db-before target
                                             :db-after (sdh/derived target #(-> % apply-tx :db-after)))))))

                          :else
                          (let [forms (checked (if (= 'with sym) target @target))]
                            (sealed-result sym (untrusted #(f target forms)))))
                        (catch Throwable error
                          (throw (sandbox-error sym [target tx] error))))))
        data      (assoc data
                         'transact  (fn [conn tx] (writing 'transact d/transact conn tx))
                         'transact! (fn [conn tx] (writing 'transact! d/transact! conn tx))
                         'with      (fn [db tx] (writing 'with d/with db tx)))
        ;; per-sandbox ephemeral (:mem) databases, keyed by logical name
        ephemeral (atom {})
        ephemeral-map #(if binding-resolver
                         (or (:ephemeral-databases (binding-resolver)) {})
                         @ephemeral)
        swap-ephemeral! (fn [f & args]
                          (if binding-swap!
                            (binding-swap!
                             #(update % :ephemeral-databases
                                      (fn [m]
                                        (apply f (or m {}) args))))
                            (apply swap! ephemeral f args)))
        selected-ctx #(runtime-ctx/selected-world ctx)
        current-room-id #(or (when binding-resolver
                               (:room-id (binding-resolver)))
                             room-id)
        in-ctx    (fn [f]
                    (spindel/with-world (selected-ctx) (f)))
        managed-connection #(room-database current-room-id selected-ctx %)
        no-room   (fn [op] (throw (ex-info (str op " needs a room — this sandbox isn't attached to one "
                                                "(only :mem databases are available here).") {})))
        guard
        {'create-database
         (fn [cfg]
           (in-ctx
            (fn [] (let [nm (cfg-name cfg)
                         room-id (current-room-id)]
                     (cond
                       (mem? cfg) (if (contains? (ephemeral-map) nm)
                                    cfg
                                    (let [c (world-memory-config cfg binding-resolver)]
                                      (when (d/database-exists? c)
                                        (throw (ex-info
                                                "Scratch database exists without a live world owner"
                                                {:name nm :physical-config c})))
                                      ;; created empty; its :initial-tx is then an ordinary
                                      ;; sandbox transaction, with the same checks
                                      (untrusted #(d/create-database (dissoc c :initial-tx)))
                                      (let [conn (d/connect (dissoc c :initial-tx))]
                                        (swap-ephemeral! assoc nm {:connection conn :config c})
                                        (when-let [itx (seq (:initial-tx c))]
                                          (let [itx (assert-no-certified-evaluation-write! @conn (vec itx))]
                                            (assert-no-code-attrs! @conn itx)
                                            (untrusted #(d/transact conn itx)))))
                                      cfg))
                       room-id    (do (srooms/create-room-db! (selected-ctx) room-id nm
                                                             ;; honour datahike's own default (:write) — don't
                                                             ;; silently downgrade to :read. Explicit :read in cfg
                                                             ;; still wins (schema-free append-only scratch).
                                                              :schema-flexibility (get cfg :schema-flexibility :write))
                                      cfg)
                       :else      (no-room "create-database"))))))
         'connect
         (fn [cfg]
           (in-ctx
            (fn [] (let [nm (cfg-name cfg)]
                     (or (when (contains? (ephemeral-map) nm)
                           ;; a handle, like a room database: the connection
                           ;; itself stays with the host
                           (world-connection #(some-> (get (ephemeral-map) nm) entry-conn)))
                         (when (current-room-id) (managed-connection nm))
                         (throw (ex-info (str "No database named " (pr-str nm)
                                              " in this room — create it with create-database, or see "
                                              "(dvergr.room/databases).")
                                         {:name nm})))))))
         'database-exists?
         (fn [cfg]
           (in-ctx
            (fn [] (let [nm (cfg-name cfg)]
                     (boolean (or (get (ephemeral-map) nm)
                                  (when-let [room-id (current-room-id)]
                                    (srooms/room-conn-by-name (selected-ctx) room-id nm))))))))
         'delete-database
         (fn [cfg]
           (in-ctx
            (fn [] (let [nm (cfg-name cfg)]
                     (if (contains? (ephemeral-map) nm)
                       (let [{:keys [connection config] :as entry}
                             (get (ephemeral-map) nm)]
                         (when-let [conn (entry-conn entry)]
                           (d/release conn))
                         (when (and config (d/database-exists? config))
                           (d/delete-database config))
                         (swap-ephemeral! dissoc nm)
                         true)
                       (boolean (when-let [room-id (current-room-id)]
                                  (srooms/delete-room-db! (selected-ctx) room-id nm))))))))}
        ;; writes and lifecycle are effects (dvergr.effects); queries read an
        ;; immutable value of a database and are not
        ;; a transaction's size, what a quota counts: its printed form
        tx-bytes (fn [[_ tx-data]] (count (pr-str tx-data)))
        fx (fn [kind resource-of f]
             (fn [& args]
               (effects/perform! effects (cond-> {:effect kind :resource (resource-of args)}
                                           (= :db/transact kind) (assoc :bytes (tx-bytes args)))
                                 #(apply f args))))
        tx-resource (fn [[_ tx]] {:datoms (count (tx-forms tx))})
        db-resource (fn [[cfg]] {:name (str (cfg-name cfg))})
        ;; a read-only handle refuses before the effect: nothing is
        ;; performed, receipted or counted against a quota
        writable (fn [f] (fn [conn tx] (refuse-write! conn) (f conn tx)))
        m (-> (merge data guard)
              (update 'transact #(writable (fx :db/transact tx-resource %)))
              (update 'transact! #(writable (fx :db/transact tx-resource %)))
              (update 'create-database #(fx :db/create db-resource %))
              (update 'delete-database #(fx :db/delete db-resource %)))]
    ;; The real datahike.api name (the model aliases it `:as d` itself, as everyone does).
    (sci/add-namespace! sci-ctx 'dvergr.search.secondary {'search search-source})
    (sci/add-namespace! sci-ctx 'datahike.api m)))
