(ns dvergr.sandbox.interpreters
  "Which SCI interpreter a world runs an agent's code in (port step 6b,
   option A).

   An interpreter's key is its SCI lineage (`:sci.impl/lineage`), shared by
   the interpreter and its `sci/fork`s; every interpreter dvergr makes is a
   fresh `sci/init`, so a key names one working context's heap. The registry
   maps a key to at most one interpreter per world (the world's dvergr token,
   or the world itself when dvergr did not stamp it). It is host state: an
   entry is owned by its world and by the working context holding the key,
   never by a task (R2, F9), so restarting a room's runtime keeps it.

   `own` is the exact lookup host management uses. `resolve` is the lookup of
   the v2.sci resolver (`resolver`): the world's own interpreter, else the
   nearest ancestor's along the lineage tokens (an unmanaged fork reads
   through, D7), else, for a world in no lineage of the key, the interpreter
   the code was captured in while it is registered.

   `release!` retires and removes an entry; `register!` also releases it when
   its world completes, so no entry outlives its world."
  (:refer-clojure :exclude [resolve])
  (:require [dvergr.runtime.ctx :as runtime-ctx]
            [org.replikativ.spindel.v2.core :as v2]
            [sci.core :as sci]
            [taoensso.telemere :as tel]))

;; key -> {world-key [interpreter world withdraw]}; withdraw removes the
;; world-completion release (`register!`)
(defonce ^:private registry (atom {}))

(defn key-of
  "The registry key of `interpreter`: its SCI lineage."
  [interpreter]
  (or (:sci.impl/lineage interpreter)
      (throw (ex-info "Not a forkable SCI interpreter" {:type ::not-forkable}))))

(defn- world-key [w]
  (or (runtime-ctx/world-token w) w))

(defn own
  "The interpreter registered for `key` in exactly world `w`, else nil."
  [key w]
  (when (and key w)
    (first (get-in @registry [key (world-key w)]))))

(defn in-world
  "The interpreters registered for exactly world `w` (any lineage)."
  [w]
  (let [wk (world-key w)]
    (vec (keep #(first (get % wk)) (vals @registry)))))

(defn world-of
  "The world `interpreter` is registered in, else nil."
  [interpreter]
  (when-let [key (:sci.impl/lineage interpreter)]
    (some (fn [[i w]] (when (identical? i interpreter) w)) (vals (get @registry key)))))

(defn release!
  "Retire and remove the interpreter registered for `key` in `w`, if any.
   Returns it."
  [key w]
  (let [wk (world-key w)
        [old _] (swap-vals! registry (fn [m]
                                       (let [m (update m key dissoc wk)]
                                         (if (empty? (get m key)) (dissoc m key) m))))]
    (when-let [[interpreter _ withdraw] (get-in old [key wk])]
      (when withdraw (withdraw))
      (sci/retire! interpreter)
      interpreter)))

(defn register!
  "Register `interpreter` for world `w` (an interpreter is registered in one
   world). It is released when `w` completes. Returns `interpreter`."
  [interpreter w]
  (let [key (key-of interpreter)
        wk (world-key w)]
    (swap! registry (fn [m]
                      (when-let [[other] (get-in m [key wk])]
                        (when-not (identical? other interpreter)
                          (throw (ex-info "This world already has an interpreter of this lineage"
                                          {:type ::registered}))))
                      (assoc-in m [key wk] [interpreter w nil])))
    (let [withdraw (v2/on-complete w (fn []
                                       (try
                                         ;; whatever is registered then: a replacement
                                         ;; (`replace!`) inherits this release
                                         (when (own key w) (release! key w))
                                         (catch Throwable t
                                           (tel/log! {:level :warn :id ::release-on-complete-failed
                                                      :data {:error (ex-message t)}}
                                                     "An interpreter could not be retired with its world")))))]
      ;; kept with the entry, so an explicit release withdraws it (unless the
      ;; world completed meanwhile and released it already)
      (swap! registry (fn [m] (if (identical? interpreter (first (get-in m [key wk])))
                                (assoc-in m [key wk 2] withdraw)
                                m))))
    interpreter))

(defn replace!
  "Replace `old`, registered for world `w`, by `new` (an `sci/fork` of it:
   the same lineage) and retire `old`: the world's agent code runs in `new`
   from now on, code parked in `old` resumes there (the resolver finds the
   world's entry). For a staged extension install (`room-context/stage-ctx!`
   forks the interpreter, installs into the fork, then publishes it).
   Refused when `old` is no longer `w`'s interpreter. Returns `new`."
  [old new w]
  (let [key (key-of old)
        wk (world-key w)]
    (when-not (= key (key-of new))
      (throw (ex-info "A replacement interpreter is a fork of the one it replaces"
                      {:type ::other-lineage})))
    (let [[before _] (swap-vals! registry (fn [m]
                                            (if (identical? old (first (get-in m [key wk])))
                                              (assoc-in m [key wk 0] new)
                                              m)))]
      (when-not (identical? old (first (get-in before [key wk])))
        (throw (ex-info "The interpreter to replace is no longer this world's"
                        {:type ::stale-interpreter})))
      (sci/retire! old)
      new)))

(defn- registered
  "The registered interpreter `interpreter` is, or derives from: SCI binds
   an `assoc`ed context map while it evaluates, which keeps the
   interpreter's `:env` (a fork has its own)."
  [key interpreter]
  (some (fn [[i]] (when (identical? (:env i) (:env interpreter)) i))
        (vals (get @registry key))))

(defn resolve
  "The interpreter code of `key` captured in `captured` runs in, in world `w`:
   `w`'s own, else the nearest ancestor's (lineage tokens, newest first) up
   to the nearest SCI boundary (`runtime-ctx/mark-sci-boundary!`: a Run or
   attempt world, where code of an ancestor's interpreter is refused), else
   `captured` while it is registered (a world outside the lineage, e.g. a
   fresh inference world); nil refuses."
  [key w captured]
  (let [entries (get @registry key)
        tokens (runtime-ctx/lineage-tokens w)
        found (or (first (get entries w))
                  (let [boundaries (if (seq tokens) (runtime-ctx/sci-boundaries w) #{})]
                    (loop [ts (rseq (vec tokens))]
                      (when-let [t (first ts)]
                        (if-let [e (get entries t)]
                          (first e)
                          (if (contains? boundaries t) ::refused (recur (next ts))))))))]
    (cond
      (= ::refused found) nil
      found found
      captured (registered key captured))))

(defn resolver
  "The v2.sci resolver of the interpreters of `key`."
  [key]
  (fn [w captured] (resolve key w captured)))
