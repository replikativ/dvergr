(ns dvergr.cbor
  "Boring CBOR for a recorded tool argument, exact or not claimed.

   - `exactly=`: the structural equality that proves a stored argument is
     the one its call was dispatched with, stricter than `=`.
   - `within?`, `encode-within` and `decode-one`: bounded work for a value
     of a stated size (`dvergr.chat.schema/argument-limits`): the bounds
     hold while the value is walked, encoded and decoded, not only for the
     result.
   - `unencodable?`: boring's refusal to encode a value, as an export file
     and an HTTP response report it."
  (:require [boring.core :as boring])
  (:import (java.io ByteArrayOutputStream)
           (org.replikativ.boring Reader)))

(defn- kind
  "The kind of value `x` is, as `exactly=` compares it: a record by its
   class; a map, a set, sorted or not; a vector; a seq; an integer of the
   ordinary boxes (Long, Integer, Short, Byte: boring reads each as a Long)
   or a big one (BigInt, BigInteger: read as a BigInt); any other value by
   its class."
  [x]
  (cond (record? x) (class x)
        (map? x) (if (sorted? x) :sorted-map :map)
        (set? x) (if (sorted? x) :sorted-set :set)
        (vector? x) :vector
        (seq? x) :seq
        (or (instance? Long x) (instance? Integer x) (instance? Short x) (instance? Byte x)) :integer
        (or (instance? clojure.lang.BigInt x) (instance? java.math.BigInteger x)) :big-integer
        :else (class x)))

(defn- default-order?
  "Whether sorted collection `x` orders by `compare` (what a decoder builds
   a sorted collection with), not by a comparator of its own."
  [x]
  (identical? clojure.lang.RT/DEFAULT_COMPARATOR (.comparator ^clojure.lang.Sorted x)))

(def default-depth
  "How deep `exactly=` compares when not told: as deep as boring decodes by
   default."
  1024)

(defn exactly=
  "Whether `b` is `a` exactly, more strictly than `=`, through at most
   `depth` levels of collections and metadata (default `default-depth`; a
   value nested deeper is not exactly anything): of the same kind at every
   level (`kind`: a list is not a vector, a sorted map not an unsorted one,
   a symbol not a keyword, a Float not a Double, an Integer is a Long); a
   sorted collection ordered by `compare`; with metadata that is itself
   exactly the same (nil is not `{}`); a floating-point number with the
   same bits (-0.0 is not 0.0; a NaN is exactly a NaN of the same bits); a BigDecimal with the same scale; a byte array with the same
   bytes."
  ([a b] (exactly= a b default-depth))
  ([a b depth]
   (let [inner (dec depth)]
     (and (= (kind a) (kind b))
          (let [ma (meta a) mb (meta b)]
            (or (and (nil? ma) (nil? mb))
                (and (pos? depth) (exactly= ma mb inner))))
          (cond
            (map? a) (and (pos? depth)
                          (= (count a) (count b))
                          (or (not (sorted? a)) (and (default-order? a) (default-order? b)))
                          (every? (fn [[k v]] (when-let [e (find b k)]
                                                (and (exactly= k (key e) inner)
                                                     (exactly= v (val e) inner))))
                                  a))
            (set? a) (and (pos? depth)
                          (= (count a) (count b))
                          (or (not (sorted? a)) (and (default-order? a) (default-order? b)))
                          (every? #(and (contains? b %) (exactly= % (get b %) inner)) a))
            (sequential? a) (and (pos? depth)
                                 (= (count a) (count b))
                                 (every? true? (map #(exactly= %1 %2 inner) a b)))
            (instance? Double a) (= (Double/doubleToRawLongBits a) (Double/doubleToRawLongBits b))
            (instance? Float a) (= (Float/floatToRawIntBits a) (Float/floatToRawIntBits b))
            (instance? java.math.BigDecimal a) (.equals ^java.math.BigDecimal a b)
            (bytes? a) (java.util.Arrays/equals ^bytes a ^bytes b)
            :else (= a b))))))

;; ---------------------------------------------------------------------------
;; Refused

(defn unencodable?
  "Whether `t`, or a cause of it, is boring's refusal to encode a value (an
   ex-info of a `:boring/…` type, such as `:boring/unsupported-type`): the
   one failure an export file or an HTTP response reports as `unencodable`,
   naming no data."
  [^Throwable t]
  (boolean (some #(= "boring" (some-> (:type (ex-data %)) namespace))
                 (take-while some? (iterate ex-cause t)))))

;; ---------------------------------------------------------------------------
;; Bounded

(defn- weight
  "A lower bound of how many bytes `x`'s own encoding takes (its children
   apart): a string, keyword or symbol at least its characters, a byte array
   its bytes, anything else at least one."
  ^long [x]
  (cond (string? x) (max 1 (.length ^String x))
        (keyword? x) (+ (count (name x)) (count (namespace x)))
        (symbol? x) (+ (count (name x)) (count (namespace x)))
        (bytes? x) (max 1 (alength ^bytes x))
        :else 1))

(defn within?
  "Whether `x` fits `limits` (`:max-depth` levels of nesting, metadata
   counted as a level; `:max-items` values, metadata included; and at least
   `:max-bytes` of encoding by `weight`'s lower bound). The walk stops at
   the first bound it crosses: a value deeper, longer (an infinite lazy
   seq) or larger than the limits costs no more than the limits to refuse."
  [x {:keys [max-depth max-items max-bytes]}]
  (let [items (volatile! 0)
        size (volatile! 0)]
    (letfn [(visit [x depth]
              (and (<= (vswap! items inc) max-items)
                   (<= (vswap! size + (weight x)) max-bytes)
                   (or (nil? (meta x)) (and (< depth max-depth) (visit (meta x) (inc depth))))
                   (cond (map? x) (and (< depth max-depth)
                                       (every? (fn [e] (and (visit (key e) (inc depth))
                                                            (visit (val e) (inc depth))))
                                               x))
                         (coll? x) (and (< depth max-depth)
                                        (every? #(visit % (inc depth)) x))
                         :else true)))]
      (boolean (visit x 0)))))

(defn- bounded-output
  "A byte sink that refuses (`::too-large`) to hold more than `max-bytes`."
  ^ByteArrayOutputStream [max-bytes]
  (let [max-bytes (long max-bytes)]
    (proxy [ByteArrayOutputStream] [4096]
      (write
        ([b]
         (if (bytes? b)
           (.write ^ByteArrayOutputStream this ^bytes b 0 (alength ^bytes b))
           (do (when (>= (.size ^ByteArrayOutputStream this) max-bytes)
                 (throw (ex-info "Encoding exceeds its limit" {:type ::too-large})))
               (proxy-super write (int b)))))
        ([bs off len]
         (when (> (+ (.size ^ByteArrayOutputStream this) (long len)) max-bytes)
           (throw (ex-info "Encoding exceeds its limit" {:type ::too-large})))
         (proxy-super write ^bytes bs (int off) (int len)))))))

(defn encode-within
  "`x`'s boring encoding under `opts`, written in chunks and abandoned as
   soon as it exceeds `max-bytes`; nil when it does, or when boring cannot
   encode `x`. Walk `x` with `within?` first: that bounds what encoding it
   can cost before the first chunk is written."
  [x opts max-bytes]
  (let [out (bounded-output max-bytes)]
    (try
      (boring/write-to! (boring/writer 65536 opts) x out)
      (.toByteArray out)
      (catch Exception _ nil))))

(defn decode-one
  "The one CBOR item `bs` is, within `limits`: `[:ok value]`, or
   `[:refused reason]` (`:too-large`, more than `:max-bytes` bytes, checked
   before any decoding; `:invalid`, not one item boring decodes within
   `:max-depth` and `:max-items`; `:trailing-bytes`, an item followed by
   more)."
  [^bytes bs {:keys [max-bytes max-depth max-items]}]
  (if (> (alength bs) (long max-bytes))
    [:refused :too-large]
    (let [r (boring/reader (byte-array 0))]
      (try
        (let [v (boring/decode-with r bs {:max-depth max-depth :max-items max-items})]
          (if (= (.position ^Reader r) (alength bs))
            [:ok v]
            [:refused :trailing-bytes]))
        (catch Exception _ [:refused :invalid])))))
