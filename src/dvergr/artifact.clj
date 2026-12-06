(ns dvergr.artifact
  "Content-addressed storage for exact portable values.

   Durable domain projections keep typed, queryable attributes in Datahike and
   place exact immutable payloads behind GC-tracked UUID references in the
   database's own store. String references remain readable from the legacy CAS."
  (:require [clojure.edn :as edn]
            [datahike.blob :as blob]
            [datahike.gc-guard :as guard]
            [datahike.store :as ds]
            [konserve.core :as k]
            [dvergr.drive.blobs :as blobs])
  (:import [java.nio.charset StandardCharsets CodingErrorAction]
           [java.io InputStream PushbackReader StringReader]))

(defprotocol PArtifactStore
  (-put-value! [this value]
    "Store one EDN value in an unmanaged store. Managed stores require publish-value!.")
  (-get-value [this ref]
    "Load the value named by `ref`, or nil when the content is unavailable."))

(defn canonical-edn
  "`pr-str` of `value` under fixed printer settings: the EDN that content
   ids, hashes and stored bytes are made of, whatever printer vars the calling
   thread binds (a REPL's, or ones conveyed into host work). Unbound length
   and level (never truncated), no metadata, no print-dup, readable strings,
   no namespace-map syntax."
  ^String [value]
  (binding [*print-length* nil
            *print-level* nil
            *print-meta* false
            *print-dup* false
            *print-readably* true
            *print-namespace-maps* false]
    (pr-str value)))

(defn- bounded-writer
  "A Writer into `sb` that refuses (`::too-long`) to hold more than
   `max-chars` characters."
  ^java.io.Writer [^StringBuilder sb max-chars]
  (let [max-chars (long max-chars)
        room! (fn [^long n]
                (when (> (+ (.length sb) n) max-chars)
                  (throw (ex-info "Printed value exceeds its limit" {:type ::too-long}))))]
    (proxy [java.io.Writer] []
      (write
        ([x] (cond (string? x) (do (room! (.length ^String x)) (.append sb ^String x))
                   (integer? x) (do (room! 1) (.append sb (char (int x))))
                   :else (do (room! (alength ^chars x)) (.append sb ^chars x))))
        ([x off len]
         (room! len)
         (if (string? x)
           (.append sb ^String x (int off) (int (+ (int off) (int len))))
           (.append sb ^chars x (int off) (int len)))))
      (flush [])
      (close []))))

(defn canonical-edn-within
  "`canonical-edn` of `value` when it is at most `max-chars` characters,
   else nil: printing stops at the limit. Nil also when printing fails: a
   value whose printing throws, or recurses deeper than the stack allows
   (walk an untrusted value's depth first, `dvergr.cbor/within?`, rather
   than rely on this)."
  [value max-chars]
  (let [sb (StringBuilder.)]
    (try
      (binding [*print-length* nil
                *print-level* nil
                *print-meta* false
                *print-dup* false
                *print-readably* true
                *print-namespace-maps* false
                *out* (bounded-writer sb max-chars)]
        (pr value))
      (str sb)
      (catch Exception _ nil)
      (catch StackOverflowError _ nil))))

(defn- encode [value]
  (.getBytes (canonical-edn value) StandardCharsets/UTF_8))

(defn- decode [bytes]
  (edn/read-string (String. ^bytes bytes StandardCharsets/UTF_8)))

(defn prepare-value
  "Encode a value with the SAME codec and content identity used by publication.
   The bounded arity refuses rather than truncating. Prepared bytes are host-only."
  ([value] (prepare-value value Long/MAX_VALUE))
  ([value max-bytes]
   (let [bytes (encode value)]
     (when (> (alength ^bytes bytes) max-bytes)
       (throw (ex-info "Artifact exceeds encoded byte limit" {:type ::too-large})))
     {:value value :ref (blob/blob-id bytes) :bytes bytes
      :size (long (alength ^bytes bytes)) :codec :edn-v1})))

(defrecord BlobArtifactStore []
  PArtifactStore
  (-put-value! [_ value]
    (:blob/id (blobs/store! (encode value) "application/edn")))
  (-get-value [_ ref]
    (some-> (blobs/get-bytes ref) decode)))

(defn blob-store [] (->BlobArtifactStore))

(defprotocol PArtifactPublication
  (-publish-value! [this value publish]
    "Write immutable bytes and call publish with their reference while GC-protected.
     publish must synchronously finish the referencing transaction."))

(defrecord DatahikeArtifactStore [conn]
  PArtifactStore
  (-put-value! [_ _]
    (throw (ex-info "Datahike artifacts require publish-value!" {})))
  (-get-value [_ ref]
    (if (string? ref)
      ;; Historical string payloads remain in the legacy global blob store.
      (-get-value (blob-store) ref)
      (k/bget (:store @conn) ref
              (fn [{:keys [input-stream]}]
                (when input-stream
                  (decode (if (bytes? input-stream) input-stream
                              (.readAllBytes ^java.io.InputStream input-stream)))))
              {:sync? true})))
  PArtifactPublication
  (-publish-value! [_ value publish]
    (let [db @conn
          {:keys [bytes ref]} (prepare-value value)]
      (guard/with-unreferenced-writes (ds/canonical-store-id (:store db) (get-in db [:config :store]))
        ;; Rewrite even on dedup: refresh the timestamp under the guard so an
        ;; older unreferenced copy cannot race a concurrent sweep.
        (k/bassoc (:store db) ref bytes {:sync? true})
        (publish ref)))))

(defn datahike-store [conn] (->DatahikeArtifactStore conn))

(defrecord MemoryArtifactStore [values]
  PArtifactStore
  (-put-value! [_ value]
    (let [bytes (encode value)
          ref (blob/blob-id bytes)]
      (swap! values #(if (contains? % ref) % (assoc % ref value)))
      ref))
  (-get-value [_ ref]
    (get @values ref)))

(defn memory-store [] (->MemoryArtifactStore (atom {})))

(defn put-value! [store value]
  (-put-value! store value))

(defn get-value [store ref]
  (-get-value store ref))

(defn- check-edn-depth! [^String text]
  ;; Prepared conversation values exclude character literals and unreadable
  ;; objects. Bound delimiter depth BEFORE invoking the recursive EDN reader.
  (loop [i 0 depth 0 quoted? false escaped? false]
    (when (< i (.length text))
      (let [c (.charAt text i)]
        (cond
          escaped? (recur (inc i) depth quoted? false)
          (and quoted? (= c \\)) (recur (inc i) depth true true)
          (= c \") (recur (inc i) depth (not quoted?) false)
          quoted? (recur (inc i) depth true false)
          (or (= c \\) (= c \;))
          (throw (ex-info "Unsupported bounded artifact syntax" {:type ::invalid-value}))
          (#{\( \[ \{} c)
          (let [next-depth (inc depth)]
            (when (> next-depth 64)
              (throw (ex-info "Artifact nesting exceeds limit" {:type ::too-deep})))
            (recur (inc i) next-depth false false))
          (#{\) \] \}} c) (recur (inc i) (dec depth) false false)
          :else (recur (inc i) depth false false))))))

(def codecs
  "The codecs a prepared byte entry may name; the codec travels with the ref."
  #{:edn-v1 :utf8-v1 :json-v1})

(defn prepare-bytes
  "A prepared entry of raw `bytes` under `codec`: `{:ref :bytes :size :codec}`,
   its ref the content id of exactly these bytes. Prepared bytes are host-only."
  [codec bytes]
  (when-not (and (contains? codecs codec) (bytes? bytes))
    (throw (ex-info "Invalid prepared bytes" {:type ::invalid-request :codec codec})))
  {:ref (blob/blob-id bytes) :bytes bytes :size (long (alength ^bytes bytes)) :codec codec})

(defn publish-prepared!
  "Publish prepared entries (`prepare-bytes`, `prepare-value`) under ONE
   unreferenced-write guard, then call `(publish refs)` (the entries' refs, in
   order) inside it. `publish` must finish the referencing transaction before
   it returns. Every entry's ref is checked against its bytes before anything
   is written; each distinct ref is written once. An entry `{:ref r :skip?
   true}` is not written: `publish` must itself refuse unless `r` is rooted
   at its transaction (a pre-transaction lookup is not enough)."
  [store entries publish]
  (when-not (instance? DatahikeArtifactStore store)
    (throw (ex-info "Store has no guarded prepared publication" {:type ::unsupported-store})))
  (doseq [{:keys [ref bytes skip?]} entries]
    (when-not (uuid? ref)
      (throw (ex-info "Invalid prepared entry" {:type ::invalid-request})))
    (when-not (or skip? (and (bytes? bytes) (= ref (blob/blob-id bytes))))
      (throw (ex-info "Prepared bytes do not match their identity" {:type ::identity-mismatch :ref ref}))))
  (let [db @(:conn store)
        backend (:store db)]
    (guard/with-unreferenced-writes (ds/canonical-store-id backend (get-in db [:config :store]))
      ;; Written under the guard even when the object exists: the write
      ;; refreshes its timestamp, so an older unreferenced copy cannot race a
      ;; concurrent sweep.
      (reduce (fn [written {:keys [ref bytes skip?]}]
                (if (or skip? (contains? written ref))
                  written
                  (do (k/bassoc backend ref bytes {:sync? true})
                      (conj written ref))))
              #{} entries)
      (publish (mapv :ref entries)))))

(defn open-guard!
  "Open an unreferenced-write sequence on managed `store` for a publication
   whose referencing transaction may outlive its caller; returns its close
   fn (idempotent). Open it before the first write it protects."
  [store]
  (when-not (instance? DatahikeArtifactStore store)
    (throw (ex-info "Store has no guarded prepared publication" {:type ::unsupported-store})))
  (let [db @(:conn store)
        id (ds/canonical-store-id (:store db) (get-in db [:config :store]))
        token (guard/writing! id)
        closed (atom false)]
    (fn [] (when (compare-and-set! closed false true) (guard/done! id token)))))

(defn get-bounded-bytes
  "Read one managed UUID artifact's bytes, reading at most `max-bytes` + 1.
   Returns `{:ref :bytes :size}`, or nil when absent. Verifies the content id
   and, with `size`, the exact length. No legacy/unbounded fallback."
  ([store ref max-bytes] (get-bounded-bytes store ref max-bytes nil))
  ([store ref max-bytes size]
   (when-not (and (uuid? ref) (integer? max-bytes) (pos? max-bytes)
                  (< max-bytes Integer/MAX_VALUE)
                  (or (nil? size) (and (integer? size) (<= 0 size max-bytes))))
     (throw (ex-info "Invalid bounded artifact request" {:type ::invalid-request})))
   (when-not (instance? DatahikeArtifactStore store)
     (throw (ex-info "Store has no bounded managed artifact reader" {:type ::unsupported-store})))
   (k/bget (:store @(:conn store)) ref
           (fn [{:keys [input-stream blob]}]
             (when (or input-stream blob)
               (let [bytes (cond
                             (instance? InputStream input-stream)
                             (.readNBytes ^InputStream input-stream (int (inc max-bytes)))
                             ;; Konserve's memory backend lends already-stored
                             ;; bytes under :blob; it does not materialize IO.
                             (and (bytes? blob)
                                  (or (nil? input-stream) (identical? blob input-stream)))
                             (do (when (> (alength ^bytes blob) max-bytes)
                                   (throw (ex-info "Artifact exceeds read limit" {:type ::too-large})))
                                 blob)
                             :else (throw (ex-info "Artifact backend has no bounded streaming view"
                                                   {:type ::unsupported-stream})))
                     n (long (alength ^bytes bytes))]
                 (when (> n max-bytes)
                   (throw (ex-info "Artifact exceeds read limit" {:type ::too-large})))
                 (when (and size (not= size n))
                   (throw (ex-info "Artifact length does not match its declaration"
                                   {:type ::size-mismatch :expected size :actual n})))
                 (when-not (= ref (blob/blob-id bytes))
                   (throw (ex-info "Artifact identity mismatch" {:type ::identity-mismatch})))
                 {:ref ref :bytes bytes :size n})))
           {:sync? true :streaming? true})))

(defn- decode-utf8 ^String [^bytes bytes]
  (let [decoder (doto (.newDecoder StandardCharsets/UTF_8)
                  (.onMalformedInput CodingErrorAction/REPORT)
                  (.onUnmappableCharacter CodingErrorAction/REPORT))]
    (try (str (.decode decoder (java.nio.ByteBuffer/wrap bytes)))
         (catch java.nio.charset.CharacterCodingException e
           (throw (ex-info "Artifact is not valid UTF-8" {:type ::invalid-utf8} e))))))

(defn get-bounded-text
  "`get-bounded-bytes` plus a strict UTF-8 decode: `{:ref :size :text}`, or
   nil when absent."
  ([store ref max-bytes] (get-bounded-text store ref max-bytes nil))
  ([store ref max-bytes size]
   (when-let [{:keys [bytes] :as loaded} (get-bounded-bytes store ref max-bytes size)]
     (-> loaded (dissoc :bytes) (assoc :text (decode-utf8 bytes))))))

(defn get-bounded-value
  "Read one managed UUID artifact with an ACTUAL byte and parser-depth bound.
   No legacy/unbounded fallback. Returns nil when absent; verifies content ID."
  [store ref max-bytes]
  (when-let [{:keys [text size]} (get-bounded-text store ref max-bytes)]
    (check-edn-depth! text)
    (with-open [reader (PushbackReader. (StringReader. text))]
      (let [eof (Object.)
            value (edn/read {:eof eof} reader)]
        (when (or (identical? eof value)
                  (not (identical? eof (edn/read {:eof eof} reader))))
          (throw (ex-info "Artifact must contain one EDN value" {:type ::invalid-value})))
        {:value value :ref ref :size size :codec :edn-v1}))))

(defn publish-value!
  "Publish a payload reference, guarding managed bytes until publish returns.
   The callback must finish its transaction here, not return a future/Spin.
   Failure leaves an unreferenced object eligible for normal collection."
  [store value publish]
  (if (satisfies? PArtifactPublication store)
    (-publish-value! store value publish)
    (publish (-put-value! store value))))

(defn publish-values!
  "`publish-value!` of several values: on a managed store they are
   `publish-prepared!` under one guard, so each is written and guarded until
   `publish`, called with their references in order, returns; it must finish
   the one transaction that references them all."
  [store values publish]
  (cond
    (instance? DatahikeArtifactStore store)
    (publish-prepared! store (mapv prepare-value values) publish)
    ;; a guarded store must keep every write guarded until publish returns
    (satisfies? PArtifactPublication store)
    (throw (ex-info "Store has no guarded publication of several values" {:type ::unsupported-store}))
    :else (publish (mapv #(-put-value! store %) values))))
