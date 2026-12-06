(ns dvergr.agent.trajectory.json
  "The value domain of an exported trajectory (doc/evaluation-model.md,
   \"Trajectory export\"): how a Clojure value that the schema does not fix
   (a task, a tool input, a verifier's measurements, an effect's resource)
   becomes strict JSON, reversibly, and the reference reader of the lines.

   - **Strict** values are written as JSON: nil, booleans, well-formed
     strings, integers within ±(2^53−1), finite doubles, vectors, and maps
     whose keys are all simple keywords. A key that starts with `$` gets one
     more `$`.
   - **Other** values become `{\"$edn\": \"…\"}`: their EDN, when every part
     is nil, a boolean, a string, an integer, a BigInt, a finite double, a
     BigDecimal, a keyword, a symbol, a collection, a `#uuid` or an `#inst`,
     the EDN is at most 64 KiB of UTF-8, and it reads back `=`.
   - A value nested more than `max-depth` collections deep, strict or EDN,
     and anything else becomes `{\"$omitted\": reason, \"type\": …}`.

   An object whose key starts with one `$` is therefore always one of these
   markers, never data, and no object has two equal keys. Integer and
   floating-point lexemes stay distinct (`1` reads back as a Long, `1.0` as a
   Double). `decode` is the inverse of `encode` on everything but
   `$omitted`, and refuses what `encode` never writes.

   `writer` and `write-line!` produce the file: UTF-8, one JSON object per
   line, refusing any string that is not well-formed UTF-16 instead of
   replacing it. `read-line` parses one line, refusing duplicate members and
   nesting deeper than `max-line-depth`."
  (:refer-clojure :exclude [read-line])
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [jsonista.core :as j])
  (:import (com.fasterxml.jackson.core JsonParser$Feature StreamReadConstraints)
           (com.fasterxml.jackson.databind DeserializationFeature ObjectMapper)
           (java.io BufferedWriter OutputStreamWriter PushbackReader StringReader Writer)
           (java.nio.charset CodingErrorAction StandardCharsets)))

(def max-safe-integer
  "The largest integer a JSON reader holding numbers as doubles reads exactly."
  9007199254740991)

(def max-depth
  "How many collections deep a value of the domain nests at most, strict or
   EDN: the writer omits a deeper one, the reader refuses it."
  64)

(def max-edn-bytes
  "The most UTF-8 bytes of one `$edn` text."
  65536)

(def max-line-depth
  "How deep one exported line nests at most: a value of the domain
   (`max-depth`) inside the schema's own objects and arrays."
  96)

(def omission-reasons
  "Why a value was omitted (`{\"$omitted\": reason}`): outside the EDN subset
   or not reading back `=` (`unrepresentable`), nested deeper than
   `max-depth` (`too-deep`), or larger than its bound (`too-large`)."
  #{"unrepresentable" "too-deep" "too-large"})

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

(defn safe-integer?
  "Whether `x` is a fixed-width integer a JSON reader reads exactly
   (±`max-safe-integer`)."
  [x]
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

(defn- coll-value? [x]
  (or (map? x) (vector? x) (set? x) (seq? x)))

(defn- within-depth?
  "Whether `x` nests at most `n` collections deep."
  [x n]
  (cond
    (map? x) (and (pos? n) (every? (fn [[k v]] (and (within-depth? k (dec n)) (within-depth? v (dec n)))) x))
    (coll-value? x) (and (pos? n) (every? #(within-depth? % (dec n)) x))
    :else true))

(defn- edn-part?
  "Whether `x` and everything in it is of the EDN subset."
  [x]
  (cond
    (or (nil? x) (boolean? x)) true
    (string? x) (well-formed? x)
    (or (keyword? x) (symbol? x)) (well-formed? (str x))
    (or (instance? Long x) (instance? Integer x) (instance? Short x) (instance? Byte x)
        (instance? clojure.lang.BigInt x) (finite-double? x) (instance? BigDecimal x)
        (uuid? x) (instance? java.util.Date x)) true
    (record? x) false
    (map? x) (every? (fn [[k v]] (and (edn-part? k) (edn-part? v))) x)
    (coll-value? x) (every? edn-part? x)
    :else false))

(defn- type-name [x]
  (if (nil? x) "nil" (.getName (class x))))

(defn- omitted [reason x]
  {"$omitted" reason "type" (type-name x)})

(defn- utf8-bytes
  "How many UTF-8 bytes char `c` takes (a surrogate half: 2, so a pair
   takes 4)."
  ^long [c]
  (let [c (int c)]
    (cond (< c 0x80) 1 (< c 0x800) 2 (Character/isSurrogate (char c)) 2 :else 3)))

(defn- bounded-edn
  "The EDN of `x`, or nil when it is more than `max-edn-bytes` of UTF-8:
   printed into a writer that stops at the bound, so a large value is never
   printed whole."
  [x]
  (let [sb (StringBuilder.)
        n (long-array 1)
        add! (fn [^CharSequence s ^long off ^long len]
               (dotimes [i len]
                 (let [c (.charAt s (+ off i))]
                   (aset n 0 (+ (aget n 0) (utf8-bytes c)))
                   (when (> (aget n 0) max-edn-bytes) (throw (ex-info "too large" {::too-large true})))
                   (.append sb c))))
        w (proxy [Writer] []
            (write
              ([x] (cond (string? x) (add! x 0 (count x))
                         (integer? x) (add! (str (char x)) 0 1)
                         :else (let [^chars cs x] (add! (String. cs) 0 (alength cs)))))
              ([x off len] (if (string? x)
                             (add! x off len)
                             (add! (String. ^chars x) off len))))
            (flush [])
            (close []))]
    (try
      (binding [*print-length* nil *print-level* nil *print-meta* false
                *print-dup* false *print-namespace-maps* false *print-readably* true]
        (binding [*out* w] (pr x)))
      (str sb)
      (catch clojure.lang.ExceptionInfo e
        (if (::too-large (ex-data e)) nil (throw e))))))

(defn- read-edn
  "The one value of EDN text `s`: `#uuid` and `#inst` its only tags, nothing
   after it."
  [^String s]
  (let [eof (Object.)
        r (PushbackReader. (StringReader. s))
        opts {:eof eof :readers {}
              :default (fn [tag _] (throw (ex-info "Unknown tag" {:type ::malformed :tag tag})))}
        v (edn/read opts r)]
    (when (identical? eof v)
      (throw (ex-info "Empty $edn" {:type ::malformed})))
    (when-not (identical? eof (edn/read opts r))
      (throw (ex-info "$edn holds more than one form" {:type ::malformed})))
    v))

(defn- as-edn
  "`{\"$edn\" s}` for `x`, when it is of the EDN subset, at most
   `max-edn-bytes` and its EDN reads back `=`; else an `$omitted` marker."
  [x]
  (if-not (edn-part? x)
    (omitted "unrepresentable" x)
    (if-let [s (bounded-edn x)]
      (if (= x (try (read-edn s) (catch Exception _ ::unreadable)))
        {"$edn" s}
        (omitted "unrepresentable" x))
      (omitted "too-large" x))))

(defn- encode* [x]
  (cond
    (or (nil? x) (boolean? x)) x
    (string? x) (if (well-formed? x) x (omitted "unrepresentable" x))
    (safe-integer? x) (long x)
    (finite-double? x) x
    (vector? x) (mapv encode* x)
    (and (map? x) (not (record? x)) (every? strict-key? (keys x)))
    (persistent! (reduce-kv (fn [m k v] (assoc! m (escape-key (name k)) (encode* v))) (transient {}) x))
    :else (as-edn x)))

(defn encode
  "`x` in the value domain: JSON-ready data (string-keyed maps, vectors,
   strings, numbers, booleans, nil) that `decode` turns back into `x`."
  [x]
  (if (within-depth? x max-depth)
    (encode* x)
    (omitted "too-deep" x)))

(defn omitted?
  "Whether decoded `x` stands for a value the producer could not write."
  [x]
  (and (tagged-literal? x) (= 'dvergr/omitted (:tag x))))

(defn- malformed! [msg data]
  (throw (ex-info msg (assoc data :type ::malformed))))

(defn- token-start?
  "Whether char `i` of `s` starts a token: the first, or after whitespace, a
   comma, a bracket or a string's closing quote."
  [^String s i]
  (or (zero? i)
      (let [c (.charAt s (dec i))]
        (or (Character/isWhitespace c) (contains? #{\, \( \) \[ \] \{ \} \"} c)))))

(defn- edn-syntax-within?
  "Whether EDN text `s` is in the syntax `as-edn` writes and opens at most
   `n` collections deep, read lexically before any of it is parsed: strings,
   numbers, keywords, symbols, lists, vectors, maps, sets (`#{`) and the
   tags `#uuid` and `#inst`. Nothing else the reader would recurse into
   (another dispatch, `#_` among them, metadata, a character literal, a
   comment) is in it: `as-edn` prints none of them."
  [^String s n]
  (let [len (.length s)]
    (loop [i 0 depth 0]
      (if (>= i len)
        true
        (let [c (.charAt s i)]
          (case c
            \" (let [j (loop [j (inc i)]
                         (cond (>= j len) j
                               (= \\ (.charAt s j)) (recur (+ j 2))
                               (= \" (.charAt s j)) (inc j)
                               :else (recur (inc j))))]
                 (recur j depth))
            (\\ \; \^) false
            \# (if-not (token-start? s i)
                 (recur (inc i) depth)
                 (cond (.startsWith s "{" (inc i)) (if (>= depth n) false (recur (+ i 2) (inc depth)))
                       (.startsWith s "uuid \"" (inc i)) (recur (+ i 5) depth)
                       (.startsWith s "inst \"" (inc i)) (recur (+ i 5) depth)
                       :else false))
            (\( \[ \{) (if (>= depth n) false (recur (inc i) (inc depth)))
            (\) \] \}) (recur (inc i) (max 0 (dec depth)))
            (recur (inc i) depth)))))))

(defn- decode-edn
  "The value of `$edn` marker `x` at nesting level `depth`: its value may
   nest the rest of `max-depth`."
  [x depth]
  (let [s (get x "$edn")
        budget (inc (- max-depth depth))]
    (when-not (and (= 1 (count x)) (string? s))
      (malformed! "Malformed $edn marker" {:keys (vec (keys x))}))
    ;; the bound before anything is read: a char is at least one byte
    (when (or (> (.length ^String s) max-edn-bytes)
              (> (reduce + 0 (map utf8-bytes s)) max-edn-bytes))
      (malformed! "$edn text exceeds its bound" {:max-bytes max-edn-bytes}))
    (when-not (edn-syntax-within? s budget)
      (malformed! "$edn is outside the written syntax or nests deeper than the domain allows"
                  {:max-depth max-depth}))
    (let [v (try (read-edn s)
                 (catch clojure.lang.ExceptionInfo e (throw e))
                 (catch Exception e (malformed! "Unreadable $edn" {:error (.getName (class e))})))]
      (when-not (and (edn-part? v) (within-depth? v budget))
        (malformed! "$edn holds a value outside the domain" {:type-name (type-name v)}))
      v)))

(defn- decode-omitted [x]
  (let [extra (remove #{"$omitted" "type" "chars"} (keys x))]
    (when-not (and (empty? extra)
                   (omission-reasons (get x "$omitted"))
                   (string? (get x "type"))
                   (or (not (contains? x "chars")) (safe-integer? (get x "chars"))))
      (malformed! "Malformed $omitted marker" {:keys (vec (keys x))}))
    (tagged-literal 'dvergr/omitted (into {} (map (fn [[k v]] [(keyword k) (if (integer? v) (long v) v)])) x))))

(defn- decode*
  "`x` decoded at nesting level `depth` (1 for the field itself). A marker
   stands for its value, so it is no level of its own."
  [x depth]
  (cond
    (and (map? x) (contains? x "$edn")) (decode-edn x depth)
    (and (map? x) (contains? x "$omitted")) (decode-omitted x)

    (or (map? x) (sequential? x))
    (do
      (when (> depth max-depth)
        (malformed! "Value nests deeper than the domain allows" {:max-depth max-depth}))
      (if (map? x)
        (persistent!
         (reduce-kv (fn [m k v]
                      (when-not (string? k)
                        (malformed! "Object member name is not a string" {}))
                      (when (and (.startsWith ^String k "$") (not (.startsWith ^String k "$$")))
                        (malformed! "Unknown $ marker" {:key k}))
                      (let [kw (keyword (unescape-key k))]
                        ;; what the writer writes as a member: a simple keyword
                        (when-not (strict-key? kw)
                          (malformed! "Member name is no simple keyword" {}))
                        (assoc! m kw (decode* v (inc depth)))))
                    (transient {}) x))
        (mapv #(decode* % (inc depth)) x)))

    (or (nil? x) (boolean? x) (string? x)) x
    ;; a JSON integer is a Long, within the safe range
    (integer? x) (if (safe-integer? x)
                   (long x)
                   (malformed! "Integer outside the safe range" {}))
    (finite-double? x) x
    :else (malformed! "Not a JSON value of the domain" {:type-name (type-name x)})))

(defn decode
  "The value `x` (as `read-line` reads it: string keys) stands for: the
   inverse of `encode`. A `$omitted` marker decodes to a `dvergr/omitted`
   tagged literal (`omitted?`). Throws (`::malformed`) on what `encode` never
   writes: an unknown `$` key, a member name that is no simple keyword, a
   marker with other keys, `$edn` text over `max-edn-bytes`, holding more
   than one form or a value outside the EDN subset (a ratio, say), an
   integer outside the safe range, or a value nesting deeper than
   `max-depth` (counted as the writer counts it: a marker is no level; an
   `$edn` text's nesting is bounded before it is parsed)."
  [x]
  (decode* x 1))

(def ^:private ^ObjectMapper line-mapper
  ;; string keys; a duplicate member refused while parsing; nothing after
  ;; the object; nesting bounded
  (let [^ObjectMapper m (j/object-mapper {})]
    (.configure m JsonParser$Feature/STRICT_DUPLICATE_DETECTION true)
    (.configure m DeserializationFeature/FAIL_ON_TRAILING_TOKENS true)
    (.setStreamReadConstraints (.getFactory m)
                               (-> (StreamReadConstraints/builder)
                                   (.maxNestingDepth max-line-depth)
                                   (.build)))
    m))

(defn read-line
  "One exported line (a JSON object) as data with string keys: refuses a
   duplicate member, anything after the object and nesting deeper than
   `max-line-depth`. Decode a
   value-domain field with `decode`."
  [^String s]
  (let [v (j/read-value s line-mapper)]
    (when-not (map? v)
      (malformed! "A line is one JSON object" {}))
    v))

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
