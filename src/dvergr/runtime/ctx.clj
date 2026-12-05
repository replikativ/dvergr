(ns dvergr.runtime.ctx
  "dvergr's worlds on Spindel: a room is a world, a fork of a
   room is a fork of it.

   Host code takes the world as an explicit argument; a body acts in
   `spindel/current-world`; `spindel/with-world` selects it only at entry points (daemon
   start, request handlers, test fixtures). World state (`spindel/get-in-world`,
   `spindel/swap-world!`) holds plain data and world-neutral refs only, and forks
   by value; host objects live in host registries keyed by room id.

   Lineage. Spindel's `spindel/descendant?` tests engine ancestry. Dvergr stamps
   worlds separately to track resource ownership and SCI boundaries. Every
   world dvergr makes (`world`, `fork-world!`) gets a fresh token appended
   to `[:dvergr/lineage]` in its state. A fork dvergr did
   not make (an inference particle's canonical fork) inherits its parent's
   lineage, so it is a descendant too, but has no token of its own: it owns
   nothing it inherited (`world-token` is nil).

   Loading this namespace installs the runtime's half of two engine-free
   seams: the charging world `dvergr.resource` reads
   (`dvergr.resource.world`), and the engine fallback of
   `dvergr.runtime.host-scope/on-cancel!`. Every Dvergr world is made here,
   so a world that carries a wallet exists only once they are installed."
  (:require [dvergr.resource.world :as resource-world]
            [dvergr.runtime.host-scope :as host-scope]
            [org.replikativ.spindel.core :as spindel])
  (:import [java.util Collections Map WeakHashMap]))

(defn- wallet-state [w]
  (try (spindel/get-in-world w [:dvergr/wallet])
       (catch clojure.lang.ExceptionInfo _ nil)))

(defn- next-debit! [w]
  (let [n (volatile! nil)]
    (spindel/swap-world! w update-in [:dvergr/wallet :debits] #(vreset! n (inc (or % 0))))
    @n))

(resource-world/install!
 {;; the running body's world, else the host's bound one
  :charging-world (fn [] (or (spindel/current-world) (spindel/current-world)))
  :wallet-state wallet-state
  :world-id spindel/world-id
  :next-debit! next-debit!})

(host-scope/install-engine-hook!
 (fn [f] (when (spindel/can-register-cancel-hook?) (spindel/on-cancel! f))))

(def ^:private lineage-path [:dvergr/lineage])

;; world -> [token ...] of the worlds dvergr made, oldest first; weakly held.
;; Worlds are compared by identity (they are arrays).
(defonce ^:private ^Map lineages (Collections/synchronizedMap (WeakHashMap.)))

(defn- stamp!
  "Give `w` a fresh token: its lineage is its parent's plus the token."
  [w]
  (let [token (random-uuid)
        state (spindel/swap-world! w update-in lineage-path (fnil conj []) token)]
    (.put lineages w (get-in state lineage-path))
    w))

(defn world
  "A new dvergr world: a world (`opts` as for `spindel/world`) with a token of
   its own."
  ([] (world {}))
  ([opts] (stamp! (spindel/world opts))))

(defn fork-world!
  "A fork of `w` (`opts` as for `spindel/fork!`) with a token of its own."
  ([w] (fork-world! w nil))
  ([w opts] (stamp! (spindel/fork! w opts))))

(defn stamp-fork!
  "Give `w`, a fork another layer made of a dvergr world (Spindel's yggdrasil
   layer's `fork!`, for a `:ctx` fork room), a token of its own, as
   `fork-world!` does. Returns `w`."
  [w]
  (stamp! w))

(def ^:private birth-path [:dvergr/birth])

(defn birth-init
  "The `:init-state` of a managed fork (port step 6d slice 1; engine
   `(f state {:world-id id})`): appends token `t` to the lineage, makes it an
   SCI boundary (the child's own entries, copies and share pointers decide;
   a missing key refuses), records the birth identity `{:token t :world-id
   id}` and merges `extra` (e.g. a Run's id). Pure."
  ([t] (birth-init t nil))
  ([t extra]
   (fn [state {:keys [world-id]}]
     (-> state
         (update-in lineage-path (fnil conj []) t)
         (update :dvergr/sci-boundaries (fnil conj #{}) t)
         (assoc-in birth-path {:token t :world-id world-id})
         (merge extra)))))

(defn- birth-of
  "The token in birth record `b` when `w` is exactly the world born with it
   (its engine id is the birth's): a raw descendant copies the record but
   not the id."
  [w b]
  (when (and b (= (:world-id b) (spindel/world-id w))) (:token b)))

(defn stamp-born!
  "Record the token `w` was born with (`birth-init`) as its dvergr token,
   without appending another. Host code, off every gate: it reads `w`'s state
   in a host item of `w` (throws when `w` was released). Returns `w`."
  [w]
  (let [state (spindel/world-state w)]
    (when-not (birth-of w (get-in state birth-path))
      (throw (ex-info "Not a world born from a managed fork" {:type ::not-born})))
    (.put lineages w (get-in state lineage-path)))
  w)

(defn world-token
  "The token of `w` when dvergr made it, else nil: its host stamp, or for a
   managed fork before the stamp its exact birth token, read only inside
   `w` (its slice or item, where the read runs at once). It never waits for a
   world: from anywhere else an unstamped world has none (a released one
   too). What a world owns (a wallet, a grant) names this token; a fork has
   another one, so it never owns what it inherited."
  [w]
  (when w
    (or (peek (.get lineages w))
        (when (identical? w (spindel/processing-world))
          (birth-of w (spindel/get-in-world w birth-path))))))

(defn- lineage-state
  "`w`'s state for a lineage read: inside `w` (its slice or item) at once;
   from a thread that processes no world through a host item of `w` (a
   wait, as any host call); else `::unknown`: another world's item may not
   wait for `w` (B7), and a released `w` answers no host item."
  [w]
  (cond
    (identical? w (spindel/processing-world)) (spindel/world-state w)
    (nil? (spindel/processing-world)) (try (spindel/world-state w)
                                           (catch clojure.lang.ExceptionInfo e
                                             (if (:spindel/released (ex-data e)) ::unknown (throw e))))
    :else ::unknown))

(defn- lineage
  "`w`'s lineage: dvergr's record for the worlds it made, else `w`'s state
   (an unmanaged fork's, inherited; `[]` for none), else `::unknown`."
  [w]
  (or (.get lineages w)
      (let [state (lineage-state w)]
        (if (= ::unknown state) ::unknown (or (get-in state lineage-path) [])))))

(defn- unknown-lineage [w]
  (ex-info "The lineage of this world cannot be read here (another world's item, or a released world)"
           {:type ::lineage-unknown :world-id (spindel/world-id w)}))

(defn lineage-tokens
  "The tokens of the dvergr worlds `w` descends from, oldest first, its own
   last when dvergr made it (an unmanaged fork has its parent's). Refuses
   (`::lineage-unknown`) where `w`'s lineage cannot be read: an unmanaged
   world from another world's item, or released."
  [w]
  (let [l (lineage w)]
    (if (= ::unknown l) (throw (unknown-lineage w)) l)))

(def ^:private sci-boundaries-path [:dvergr/sci-boundaries])

(defn mark-sci-boundary!
  "Mark `w` (a world dvergr made) as an SCI boundary: agent code of an
   ancestor's interpreter does not run in `w` or its forks (port step 6c,
   Q-6c-1). A Run or attempt world, which gets an interpreter of its own:
   copies of the parent's agent tasks that `w` inherited fail at their next
   slice instead of acting on the parent's heap. Returns `w`."
  [w]
  (let [token (or (world-token w)
                  (throw (ex-info "Only a world dvergr made can be an SCI boundary"
                                  {:type ::unmanaged-world})))]
    (spindel/swap-world! w update-in sci-boundaries-path (fnil conj #{}) token)
    w))

(defn sci-boundaries
  "The tokens of `w`'s lineage marked as SCI boundaries. Refuses
   (`::lineage-unknown`) where `w`'s state cannot be read (as
   `lineage-tokens`)."
  [w]
  (let [state (lineage-state w)]
    (if (= ::unknown state)
      (throw (unknown-lineage w))
      (or (get-in state sci-boundaries-path) #{}))))

(defn lineage-view
  "`{:tokens :boundaries}` of `w` (as `lineage-tokens`, `sci-boundaries`), or
   nil where they cannot be read: a caller treats nil as unknown and
   refuses, never as an empty lineage."
  [w]
  (let [state (lineage-state w)]
    (when-not (= ::unknown state)
      {:tokens (or (.get lineages w) (get-in state lineage-path) [])
       :boundaries (or (get-in state sci-boundaries-path) #{})})))

(defn descendant-world?
  "True when `candidate` is `ancestor` or one of its forks. Refuses
   (`::lineage-unknown`) when `candidate`'s lineage cannot be read here: no
   caller may take an unknown lineage for an unrelated world."
  [candidate ancestor]
  (boolean
   (when (and candidate ancestor)
     (or (identical? candidate ancestor)
         (when-let [token (world-token ancestor)]
           (some #{token} (lineage-tokens candidate)))))))

(defn selected-world
  "The world a stable handle owned by `owner` acts in: the current world when
   it descends from `owner` (a fork refines its owner), else `owner` (an
   ancestor never pulls a child-owned value out of its world).

   A body running in a world outside `owner`'s lineage (a model in a fresh
   inference world: foerster's `:world-policy :fresh`, every Markov chain) is
   refused: a speculative particle must not act on the real room. A model
   that needs room state runs with `:world-policy :fork`, whose particles are
   forks of the room."
  [owner]
  (let [current (spindel/current-world)]
    (cond
      (nil? current) owner
      (descendant-world? current owner) current
      (descendant-world? owner current) owner
      (spindel/in-run?)
      (throw (ex-info (str "A model in a fresh inference world cannot reach room state; "
                           "run it with {:world-policy :fork}")
                      {:type ::isolated-inference-world}))
      :else owner)))

(def ^:private sandbox-bindings-path
  "Fork-local bindings used by stable SCI host capabilities. The binding key
   is stable for the lifetime of one interpreter; a fork copies the map and
   replaces only its data."
  [:dvergr/sandbox-bindings])

(defn install-sandbox-binding!
  "Install serializable world data for `binding-id` in world `w`.

   World/IO host functions injected into SCI capture only `owner` + `binding-id`,
   never a Room, connection, filesystem or workspace. That makes functions
   defined before a fork select the child's binding when invoked there.
   Native Run-family control is deliberately separate: its supervisor retains
   the original control Room for records, wallets and child ownership. That
   ephemeral capability must never enter this serializable binding or select
   the work world's filesystem/database."
  [w binding-id data]
  (spindel/update-in-world! w (conj sandbox-bindings-path binding-id) #(merge (or % {}) data))
  data)

(defn update-sandbox-binding!
  "Update a capability binding in the selected world of `owner`. Returns the
   updated binding (not the world's whole state)."
  [owner binding-id f & args]
  (let [path (conj sandbox-bindings-path binding-id)]
    (get-in (spindel/update-in-world! (selected-world owner) path #(apply f (or % {}) args))
            path)))

(defn sandbox-binding
  "Read `binding-id` in the selected world of `owner`."
  [owner binding-id]
  (spindel/get-in-world (selected-world owner) (conj sandbox-bindings-path binding-id)))

(defn sandbox-binding-resolver
  "Return a stable zero-argument resolver suitable for an SCI host closure."
  [owner binding-id]
  #(or (sandbox-binding owner binding-id)
       (throw (ex-info "SCI capability has no world binding"
                       {:binding-id binding-id
                        :owner-token (world-token owner)}))))
