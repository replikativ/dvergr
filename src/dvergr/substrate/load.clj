(ns dvergr.substrate.load
  "Runtime namespace loading under Clojure's require lock.

   An ns form records its namespace in loaded-libs before the file finishes
   evaluating. requiring-resolve can find an interned Var during that window,
   before its root is bound.")

(defonce ^:private ready
  ;; Only record libs after a require has returned under the lock.
  (atom #{}))

(defn require!
  "Require libs under Clojure's global require lock. Repeated plain requires
   skip the lock once their libs have finished loading through this function."
  [& args]
  (let [plain? (and (seq args) (every? symbol? args))]
    (when-not (and plain? (every? @ready args))
      (let [lock clojure.lang.RT/REQUIRE_LOCK
            nested? (Thread/holdsLock lock)]
        (locking lock
          ;; An option or libspec can request a reload, including of transitive
          ;; dependencies. Revalidate cached libs after such calls.
          (when-not plain? (reset! ready #{}))
          (apply require args)
          (when (and plain? (not nested?))
            (swap! ready into args))
          nil)))))

(defn resolve!
  "Return the Var for qualified sym after its namespace has finished loading."
  [sym]
  (when-not (qualified-symbol? sym)
    (throw (IllegalArgumentException. (str "Not a qualified symbol: " sym))))
  (require! (symbol (namespace sym)))
  (resolve sym))
