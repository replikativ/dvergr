(ns dvergr.agent.checks
  "Checks written as data: what an EnvironmentDef's `:expect` says the Run's
   value must be, interpreted by the trusted `:checks/expect` verifier
   (`dvergr.agent.evaluators`). A check is a map with one operator:

     {:equals v}             the value is v (`=`)
     {:in #{v …}}            the value is one of them (a set or a vector)
     {:matches \"regex\"}      the value is a string the regex matches whole
                             (Java syntax; `(?s).*word.*` finds a word anywhere)
     {:keys {k check …}}     the value is a map; each key's value passes its check
     {:all [check …]}        every check passes
     {:any [check …]}        at least one check passes
     {:not check}            the check fails

   The check is data, so it has no power of its own: it can only compare the
   value it is given. `validate!` refuses a malformed one before any Run
   starts; `evaluate` names every clause's outcome. Matching is bounded: a
   pattern of at most `max-pattern-length` characters, a string of at most
   `max-input-length`, and at most `max-match-steps` character reads per
   match: a pattern that backtracks catastrophically, or recurses too deep,
   fails its clause rather than holding the verifier."
  (:require [clojure.string :as str]
            [dvergr.portable :as portable]))

(def verifier-id
  "The verifier that applies an EnvironmentDef's `:expect`."
  :checks/expect)

(def operators #{:equals :in :matches :keys :all :any :not})

(def max-depth 16)
(def max-clauses 256)
(def max-pattern-length 512)
(def max-input-length 10000)
(def max-match-steps 2000000)

(defn- refuse! [path message data]
  (throw (ex-info (str "Invalid :expect check"
                       (when (seq path) (str " at " (pr-str (vec path))))
                       ": " message)
                  (assoc data :type ::invalid-check :path (vec path)))))

(defn- compile-pattern [path pattern]
  (when-not (string? pattern)
    (refuse! path ":matches takes a regex string" {:pattern pattern}))
  (when (> (count pattern) max-pattern-length)
    (refuse! path (str ":matches pattern is longer than " max-pattern-length " characters")
             {:length (count pattern)}))
  (try (re-pattern pattern)
       (catch java.util.regex.PatternSyntaxException e
         (refuse! path (str ":matches pattern does not compile: " (.getDescription e))
                  {:pattern pattern}))))

(defn- validate-node! [check path depth clauses]
  (when (> depth max-depth)
    (refuse! path (str "checks nest deeper than " max-depth) {}))
  (when (> (vswap! clauses inc) max-clauses)
    (refuse! path (str "more than " max-clauses " clauses") {}))
  (when-not (and (map? check) (= 1 (count check)))
    (refuse! path (str "a check is a map with one operator, one of " (str/join " " (sort operators)))
             {:check check}))
  (let [[op arg] (first check)
        sub (fn [child seg] (validate-node! child (conj path op seg) (inc depth) clauses))]
    (case op
      :equals (when-not (portable/data-value? arg)
                (refuse! path ":equals takes portable data" {}))
      :in (when-not (and (or (set? arg) (vector? arg)) (portable/data-value? arg))
            (refuse! path ":in takes a set or a vector of portable values" {:in arg}))
      :matches (compile-pattern (conj path op) arg)
      :keys (do (when-not (and (map? arg) (seq arg) (every? portable/data-value? (keys arg)))
                  (refuse! path ":keys takes a non-empty map of key to check" {}))
                (doseq [[k child] arg] (sub child k)))
      (:all :any) (do (when-not (and (vector? arg) (seq arg))
                        (refuse! path (str op " takes a non-empty vector of checks") {}))
                      (doseq [[i child] (map-indexed vector arg)] (sub child i)))
      :not (validate-node! arg (conj path op) (inc depth) clauses)
      (refuse! path (str "unknown operator " (pr-str op) "; operators are "
                         (str/join " " (sort operators)))
               {:operator op}))))

(defn validate!
  "`check` when it is a well-formed check (see the namespace doc); throws
   `::invalid-check`, naming the path of the first malformed clause and why."
  [check]
  (validate-node! check [] 0 (volatile! 0))
  check)

(defn- bounded-chars
  "`s` as a CharSequence that throws once `budget` reads are spent: a
   backtracking regex over it ends instead of running away."
  ^CharSequence [^String s budget]
  (let [steps (volatile! 0)]
    (letfn [(view [^long start ^long end]
              (reify CharSequence
                (length [_] (- end start))
                (charAt [_ i]
                  (when (> (vswap! steps inc) budget)
                    (throw (ex-info "match budget exhausted" {:type ::match-budget})))
                  (.charAt s (+ start i)))
                (subSequence [_ a b] (view (+ start a) (+ start b)))
                (toString [_] (subs s start end))))]
      (view 0 (count s)))))

(defn- matches? [pattern value]
  (and (string? value)
       (<= (count value) max-input-length)
       (try (.matches (re-matcher (re-pattern pattern) (bounded-chars value max-match-steps)))
            (catch clojure.lang.ExceptionInfo e
              (if (= ::match-budget (:type (ex-data e))) false (throw e)))
            ;; Java's matcher recurses per repetition: a deep one fails the clause
            (catch StackOverflowError _ false))))

(defn- seg-name [seg]
  (cond (keyword? seg) (str/replace (subs (str seg) 1) "/" "_")
        :else (str/replace (str seg) #"[\s/]" "_")))

(defn- clause-key
  "The `:checks` key of the clause at `path` (ending in its operator):
   `:expect/all.0.keys.route.equals`."
  [path]
  (keyword "expect" (str/join "." (map seg-name path))))

(defn- eval-node [check value path out]
  (let [[op arg] (first check)
        here (conj path op)
        holds?
        (case op
          :equals (= arg value)
          :in (contains? (set arg) value)
          :matches (matches? arg value)
          :keys (let [m? (map? value)
                      results (mapv (fn [[k child]]
                                      (eval-node child (when m? (get value k)) (conj here k) out))
                                    arg)]
                  (and m? (every? true? results)))
          :all (every? true? (mapv (fn [[i c]] (eval-node c value (conj here i) out))
                                   (map-indexed vector arg)))
          :any (boolean (some true? (mapv (fn [[i c]] (eval-node c value (conj here i) out))
                                          (map-indexed vector arg))))
          :not (not (eval-node arg value here out)))]
    (vswap! out assoc (clause-key here) holds?)
    holds?))

(defn evaluate
  "Apply `check` (validated) to `value`: `{:holds? bool :checks {key bool}}`,
   where `:checks` has `:expect` (the whole check) and one key per clause,
   named by its path (`:expect/keys.route.equals`). Every clause is
   evaluated, so the key set depends only on the check."
  [check value]
  (validate! check)
  (let [out (volatile! {})
        holds? (eval-node check value [] out)]
    {:holds? holds? :checks (assoc @out :expect holds?)}))

(defn verify
  "The `:checks/expect` verdict on default evidence (`:result`, the Run's
   value; `:trace`, its status): reward 1.0 when the Run completed and its
   value passes `check`, else 0.0. A Run that did not complete has only
   `{:completed? false :expect false}`."
  [check evidence]
  (let [done? (= :completed (get-in evidence [:trace :runs 0 :run/status]))]
    (if-not done?
      {:checks {:completed? false :expect false} :reward 0.0}
      (let [{:keys [holds? checks]} (evaluate check (:result evidence))]
        {:checks (assoc checks :completed? true)
         :reward (if holds? 1.0 0.0)}))))
