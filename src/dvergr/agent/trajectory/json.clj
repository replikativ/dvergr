(ns dvergr.agent.trajectory.json
  "The value domain of an exported trajectory (doc/evaluation-model.md,
   \"Trajectory export\"): how a Clojure value that the schema does not fix
   (a task, a tool input, a verifier's measurements, an effect's resource)
   becomes strict JSON, reversibly.

   - **Strict** values are written as JSON: nil, booleans, well-formed
     strings, integers within ±(2^53−1), finite doubles, vectors, and maps
     whose keys are all simple keywords. A key that starts with `$` gets one
     more `$`.
   - **Other** values become `{\"$edn\": \"…\"}`: their EDN, when every part
     is nil, a boolean, a string, an integer, a BigInt, a finite double, a
     BigDecimal, a keyword, a symbol, a collection, a `#uuid` or an `#inst`,
     the nesting is at most 64 deep, the EDN at most 64 KiB of UTF-8, and it
     reads back `=`. Otherwise `{\"$omitted\": \"unrepresentable\", \"type\":
     …}`.

   An object whose key starts with one `$` is therefore always one of these
   markers, never data, and no object has two equal keys. Integer and
   floating-point lexemes stay distinct (`1` is a Long, `1.0` a Double).
   `decode` is the inverse of `encode` on everything but `$omitted`.

   `writer` and `write-line!` produce the file: UTF-8, one JSON object per
   line, refusing any string that is not well-formed UTF-16 instead of
   replacing it."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [jsonista.core :as j])
  (:import (java.nio.charset CodingErrorAction StandardCharsets)
           (java.io BufferedWriter OutputStreamWriter Writer)))

(def max-safe-integer
  "The largest integer a JSON reader holding numbers as doubles reads exactly."
  9007199254740991)

(def ^:private max-edn-depth 64)
(def ^:private max-edn-bytes 65536)

(defn well-formed?
  "Whether `s` is well-formed UTF-16: no lone surrogate, so it has a UTF-8
   encoding."
  [^String s]
  (let [n (.length s)]
    (loop [i 0]
      (if (>= i n)
        true
        (let [c (.charAt s i)]
          (cond
            (Character/isHighSurrogate c)
            (if (and (< (inc i) n) (Character/isLowSurrogate (.charAt s (inc i))))
              (recur (+ i 2))
              false)
            (Character/isLowSurrogate c) false
            :else (recur (inc i))))))))

(defn- strict-integer? [x]
  (and (or (instance? Long x) (instance? Integer x) (instance? Short x) (instance? Byte x))
       (<= (- max-safe-integer) (long x) max-safe-integer)))

(defn- finite-double? [x]
  (and (instance? Double x) (Double/isFinite (double x))))

(defn- strict-key?
  "A key written as a JSON member name and read back as itself: a simple
   keyword whose name names it."
  [k]
  (and (keyword? k)
       (nil? (namespace k))
       (well-formed? (name k))
       (identical? k (keyword (name k)))))

(defn- escape-key [^String s]
  (if (.startsWith s "$") (str "$" s) s))

(defn- unescape-key [^String s]
  (if (.startsWith s "$$") (subs s 1) s))

(defn- edn-part?
  "Whether `x` and everything in it is of the EDN subset, at most `depth`
   deep."
  [x depth]
  (and (<= depth max-edn-depth)
       (cond
         (or (nil? x) (boolean? x)) true
         (string? x) (well-formed? x)
         (or (keyword? x) (symbol? x)) (well-formed? (str x))
         (or (strict-integer? x) (instance? Long x) (instance? clojure.lang.BigInt x)
             (finite-double? x) (instance? BigDecimal x)
             (uuid? x) (instance? java.util.Date x)) true
         (record? x) false
         (map? x) (every? (fn [[k v]] (and (edn-part? k (inc depth)) (edn-part? v (inc depth)))) x)
         (or (vector? x) (set? x) (seq? x) (list? x)) (every? #(edn-part? % (inc depth)) x)
         :else false)))

(defn- type-name [x]
  (if (nil? x) "nil" (.getName (class x))))

(defn- omitted [reason x]
  {"$omitted" reason "type" (type-name x)})

(defn- read-edn [s]
  (edn/read-string {:readers {} :default (fn [tag _] (throw (ex-info "Unknown tag" {:tag tag})))} s))

(defn- as-edn
  "`{\"$edn\" s}` for `x`, when it is of the EDN subset and its EDN reads
   back `=`; else the `$omitted` marker."
  [x]
  (if-not (edn-part? x 1)
    (omitted "unrepresentable" x)
    (let [s (binding [*print-length* nil *print-level* nil *print-meta* false
                      *print-dup* false *print-namespace-maps* false *print-readably* true]
              (pr-str x))]
      (if (and (<= (alength (.getBytes ^String s StandardCharsets/UTF_8)) max-edn-bytes)
               (= x (try (read-edn s) (catch Exception _ ::unreadable))))
        {"$edn" s}
        (omitted "unrepresentable" x)))))

(defn encode
  "`x` in the value domain: JSON-ready data (string-keyed maps, vectors,
   strings, numbers, booleans, nil) that `decode` turns back into `x`."
  [x]
  (cond
    (or (nil? x) (boolean? x)) x
    (string? x) (if (well-formed? x) x (omitted "unrepresentable" x))
    (strict-integer? x) (long x)
    (finite-double? x) x
    (vector? x) (mapv encode x)
    (and (map? x) (not (record? x)) (every? strict-key? (keys x)))
    (persistent! (reduce-kv (fn [m k v] (assoc! m (escape-key (name k)) (encode v))) (transient {}) x))
    :else (as-edn x)))

(defn omitted?
  "Whether decoded `x` stands for a value the producer could not write."
  [x]
  (and (tagged-literal? x) (= 'dvergr/omitted (:tag x))))

(defn decode
  "The value `x` (as read from JSON, string keys) stands for: the inverse of
   `encode`. A `$omitted` marker decodes to a `dvergr/omitted` tagged
   literal (`omitted?`)."
  [x]
  (cond
    (map? x)
    (cond
      (contains? x "$edn")
      (if (and (= 1 (count x)) (string? (get x "$edn")))
        (read-edn (get x "$edn"))
        (throw (ex-info "Malformed $edn marker" {:value x})))

      (contains? x "$omitted")
      (tagged-literal 'dvergr/omitted (into {} (map (fn [[k v]] [(keyword k) v])) x))

      :else
      (persistent!
       (reduce-kv (fn [m ^String k v]
                    (when (and (.startsWith k "$") (not (.startsWith k "$$")))
                      (throw (ex-info "Unknown $ marker" {:key k})))
                    (assoc! m (keyword (unescape-key k)) (decode v)))
                  (transient {}) x)))
    (sequential? x) (mapv decode x)
    :else x))

(defn writer
  "A writer of `path` that encodes UTF-8 and refuses a malformed string
   instead of replacing it."
  ^Writer [path]
  (io/make-parents (io/file path))
  (BufferedWriter.
   (OutputStreamWriter. (io/output-stream (io/file path))
                        (-> (.newEncoder StandardCharsets/UTF_8)
                            (.onMalformedInput CodingErrorAction/REPORT)
                            (.onUnmappableCharacter CodingErrorAction/REPORT)))))

(defn write-line!
  "Write `line` (JSON-ready data with keyword or string keys) to `w` as one
   JSON object and a newline."
  [^Writer w line]
  (.write w ^String (j/write-value-as-string line))
  (.write w "\n"))
