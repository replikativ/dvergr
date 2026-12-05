(ns dvergr.agent.conversation-capture
  "Bounded immutable working-conversation capture; no IO, authority or live fallback.

   Envelope v2 (written by every gap now): an EDN envelope whose message
   `:message/content` / `:message/reasoning` may be a typed text reference
   `{:text/ref uuid :text/bytes n}` instead of a string. A referenced text is
   its own blob, the exact UTF-8 bytes of the string (codec `:utf8-v1`), and
   `:texts` lists exactly the refs used, unique and sorted. Which strings are
   externalized is decided before the 6x pre-encoding charge and only from
   the conversation (`prepare`), so the same conversation always gives the
   same envelope. Envelope v1 (every string inline) is still read."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [dvergr.chat.tool-schema :as tool-schema]
            [dvergr.artifact :as artifact]
            [dvergr.runtime.byte-pool :as pool])
  (:import [java.lang.ref WeakReference]
           [java.nio.charset StandardCharsets]))

(def max-bytes
  "The envelope's encoded bound, and the budget of the 6x pre-encoding charge
   on what stays inline."
  (* 2 1024 1024))
(def max-messages 4096)
(def max-nodes 100000)
(def version 2)

;; §2.2 of the checkpoint fix: externalization thresholds and text bounds
;; (proposed values).
(def external-min-bytes
  "A content or reasoning string of at least this many UTF-8 bytes is always
   externalized."
  4096)
(def spill-min-bytes
  "While the inline remainder exceeds `max-bytes`, strings of at least this
   many UTF-8 bytes are externalized too, largest first."
  256)
(def max-text-bytes
  "Unique text bytes per checkpoint."
  (* 64 1024 1024))
(def max-single-text-bytes
  "Bytes of any single text."
  max-text-bytes)
(def max-text-refs
  "Text references per checkpoint, counting every occurrence."
  8192)
(def max-hydrated-bytes
  "Text bytes after substitution, counting every occurrence."
  (* 2 max-text-bytes))
(def restore-wait-ms
  "How long a restore waits for host pool budget before it is refused."
  30000)

(def ^:private text-fields [:message/content :message/reasoning])

(defn- invalid!
  ([message] (invalid! message nil))
  ([message reason]
   (throw (ex-info message (cond-> {:type ::invalid-conversation}
                             reason (assoc :reason reason))))))

(defn- too-large! [message] (invalid! message :too-large))

(defn too-large?
  "Whether `e` refused a conversation for its size: a gap skips it."
  [e]
  (let [{:keys [type reason]} (ex-data e)]
    (and (= ::invalid-conversation type) (= :too-large reason))))

(defn- portable-cost
  "The pre-encoding charge of `value` (6 per string, keyword or symbol
   character, 64 per scalar), refusing nonportable data, more than `max-nodes`
   nodes, nesting deeper than 48, and a charge above `limit`."
  [value limit]
  (loop [pending [[value 0]] nodes 0 characters 0]
    (if (empty? pending)
      characters
      (do
        (when (>= nodes max-nodes)
          (too-large! "Conversation exceeds structural limit"))
        (let [[x depth] (peek pending)
              tail (pop pending)]
          (when (> depth 48) (invalid! "Conversation exceeds nesting limit"))
          (cond
            (record? x) (invalid! "Conversation contains a runtime record")
            (or (map? x) (vector? x) (list? x) (set? x))
            (let [children (if (map? x) (mapcat identity x) x)
                  bounded (vec (take (inc max-nodes) children))]
              (when (> (+ nodes (count tail) (count bounded)) max-nodes)
                (too-large! "Conversation exceeds structural limit"))
              (recur (into tail (map #(vector % (inc depth))) bounded)
                     (inc nodes) characters))
            (or (string? x) (keyword? x) (symbol? x))
            (let [length (if (string? x) (count x)
                             (+ (count (name x)) (count (namespace x)) 2))
                  cost (+ characters (* 6 length))]
              (when (> cost limit) (too-large! "Conversation exceeds pre-encoding limit"))
              (recur tail (inc nodes) cost))
            (or (nil? x) (boolean? x) (uuid? x) (inst? x)
                (and (integer? x) (<= Long/MIN_VALUE x Long/MAX_VALUE))
                (and (or (instance? Double x) (instance? Float x))
                     (Double/isFinite (double x))))
            (recur tail (inc nodes) (+ characters 64))
            :else (invalid! "Conversation contains unsupported nonportable data")))))))

(defn- portable! [value] (portable-cost value max-bytes))

(defn text-ref?
  "Whether `x` is a typed text reference `{:text/ref uuid :text/bytes n}`."
  [x]
  (and (map? x) (= 2 (count x)) (uuid? (:text/ref x))
       (integer? (:text/bytes x)) (<= 1 (:text/bytes x) max-single-text-bytes)))

(defn- utf8-length
  "The UTF-8 length of `s`, without allocating; refuses a string that is not
   valid Unicode (an unpaired surrogate has no exact UTF-8 bytes)."
  ^long [^String s]
  (let [n (.length s)]
    (loop [i 0 acc 0]
      (if (< i n)
        (let [c (.charAt s i)]
          (cond
            (< (int c) 0x80) (recur (inc i) (inc acc))
            (< (int c) 0x800) (recur (inc i) (+ acc 2))
            (Character/isHighSurrogate c)
            (if (and (< (inc i) n) (Character/isLowSurrogate (.charAt s (inc i))))
              (recur (+ i 2) (+ acc 4))
              (invalid! "Conversation text is not valid Unicode"))
            (Character/isLowSurrogate c) (invalid! "Conversation text is not valid Unicode")
            :else (recur (inc i) (+ acc 3))))
        acc))))

(def ^:private message-keys
  #{:message/id :message/chat :message/role :message/content :message/created-at
    :message/compacted? :message/reasoning :message/tokens :message/important?
    :message/summary :message/compacted-message-ids :message/tool-uses :message/tool-use-id :message/turn-number
    :message/pruned? :message/original-tokens :message/reply-to :db/doc})

(defn- stable-lookup? [attribute value]
  (and (vector? value) (= 2 (count value))
       (= attribute (first value)) (uuid? (second value))))

(defn- validate-message-fields! [message refs?]
  ;; These are semantic values, never Datahike-local entity IDs or pulled
  ;; component facades. Keep the actual message factory's stable lookup form.
  (doseq [[field predicate]
          {:db/doc string?
           :message/chat #(stable-lookup? :chat/id %)
           :message/reply-to #(stable-lookup? :message/id %)
           :message/created-at inst?
           :message/reasoning (if refs? #(or (string? %) (text-ref? %)) string?)
           :message/summary string?
           :message/compacted-message-ids #(and (or (vector? %) (set? %)) (seq %)
                                                (every? uuid? %) (= (count %) (count (set %))))
           :message/tool-use-id string?
           :message/compacted? boolean?
           :message/important? boolean?
           :message/pruned? boolean?
           :message/tokens #(and (integer? %) (<= 0 % Long/MAX_VALUE))
           :message/original-tokens #(and (integer? %) (<= 0 % Long/MAX_VALUE))
           :message/turn-number #(and (integer? %) (<= 0 % Long/MAX_VALUE))}]
    (when (and (contains? message field) (not (predicate (get message field))))
      (invalid! "Unsupported conversation message field value"))))

(defn- check-messages!
  "The shape, field allowlist and tool boundaries of `messages`, without the
   pre-encoding charge. With `refs?`, content and reasoning may be typed text
   references (the envelope's form)."
  [messages schemas refs?]
  (when-not (and (vector? messages) (<= 1 (count messages) max-messages))
    (invalid! "Conversation must be a bounded nonempty vector"))
  (when-not (and (map? schemas)
                 (every? (fn [[name definition]]
                           (and (string? name) (map? definition)
                                (= #{:name :parameters} (set (keys definition)))
                                (= name (:name definition))
                                (map? (:parameters definition))))
                         schemas))
    (invalid! "Invalid captured tool definitions"))
  (doseq [message messages]
    (when-not (and (map? message) (uuid? (:message/id message))
                   (contains? #{:system :user :assistant :tool-result} (:message/role message))
                   (let [content (:message/content message)]
                     (or (nil? content) (string? content) (and refs? (text-ref? content)))))
      (invalid! "Invalid conversation message"))
    (when (some #(and (keyword? %) (str/starts-with? (name %) "attachment-")) (keys message))
      (invalid! "Attachment retention is not supported by conversation capture"))
    (when-not (every? message-keys (keys message))
      (invalid! "Unknown message fields are not supported by conversation capture"))
    (validate-message-fields! message refs?)
    (when (and (contains? message :message/tool-uses)
               (not (and (vector? (:message/tool-uses message))
                         (every? #(and (map? %) (string? (:tool-use/id %))
                                       (string? (:tool-use/name %))
                                       (or (nil? (:tool-use/input %)) (map? (:tool-use/input %))))
                                 (:message/tool-uses message)))))
      (invalid! "Conversation contains unresolved structured tool data"))
    (doseq [use (:message/tool-uses message)]
      (when-not (every? #{:tool-use/id :tool-use/name :tool-use/input} (keys use))
        (invalid! "Unknown tool-use fields are not portable"))
      (when-let [input (:tool-use/input use)]
        (let [definition (get schemas (:tool-use/name use))]
          (when-not (and definition
                         (= input (tool-schema/tool-input->entity
                                   definition
                                   (tool-schema/entity->input input (:tool-use/name use) []))))
            (invalid! "Tool input is not a complete typed semantic value"))))))
  (when-not (= (count messages) (count (set (map :message/id messages))))
    (invalid! "Conversation message identities must be unique"))
  (let [calls (vec (map :tool-use/id (mapcat :message/tool-uses messages)))
        results (mapv :message/tool-use-id (filter #(= :tool-result (:message/role %)) messages))]
    (when-not (and (every? string? results)
                   (= (count calls) (count (set calls)))
                   (= (count results) (count (set results)))
                   (= (set calls) (set results)))
      (invalid! "Only complete, unambiguous tool/result boundaries may be captured")))
  messages)

(defn validate-messages!
  "An all-inline conversation (envelope v1's form): the pre-encoding charge
   on every string, then `check-messages!`."
  [messages schemas]
  (when-not (and (vector? messages) (<= 1 (count messages) max-messages))
    (invalid! "Conversation must be a bounded nonempty vector"))
  (portable! [messages schemas])
  (check-messages! messages schemas false))

;; ---------------------------------------------------------------------------
;; Externalization (§2.2)

(defn text-cache
  "A per-Run identity cache for `prepare`'s `:cache`: the content id of each
   string the last capture externalized, by object identity, so an unchanged
   string is not hashed again at the next gap. Bounded: each capture replaces
   it with exactly the strings it externalized (at most `max-text-refs`). It
   holds them weakly, so a string the conversation dropped (compaction) is
   not kept alive by the cache."
  []
  (atom {}))

(defn- cached-id
  "The id `cache` (a `text-cache` value) holds for string object `s`, or nil."
  [cache s]
  (some (fn [[^WeakReference r id]] (when (identical? s (.get r)) id))
        (get cache (System/identityHashCode s))))

(defn- cache-id
  "`cache` with the id of string object `s`."
  [cache s id]
  (cond-> cache
    (not (cached-id cache s))
    (update (System/identityHashCode s) (fnil conj []) [(WeakReference. s) id])))

(defn- envelope [messages schemas texts]
  {:version version :messages messages :tool-schemas schemas :texts texts})

(defn- with-refs
  "`messages` with the string at each chosen slot replaced by `(ref-of slot)`."
  [messages chosen ref-of]
  (reduce (fn [ms [[i f] slot]] (assoc-in ms [i f] (ref-of slot))) messages chosen))

(def ^:private placeholder #uuid "00000000-0000-0000-0000-000000000000")

(defn- placeholder-ref [{:keys [bytes]}] {:text/ref placeholder :text/bytes bytes})

(def ^:private ref-cost
  "The pre-encoding charge of one typed reference (a uuid and an integer
   charge the same whatever their value)."
  (portable-cost {:text/ref placeholder :text/bytes 1} Long/MAX_VALUE))

(defn- choose
  "The slots (`{[i field] slot}`) to externalize: every string of at least
   `external-min-bytes`; then, while the inline charge of the envelope still
   exceeds `max-bytes`, the remaining strings of at least `spill-min-bytes`,
   largest first, ties by message order (content before reasoning).
   Deterministic in the conversation."
  [messages schemas slots]
  (let [chosen (into (sorted-map) (keep (fn [{:keys [at bytes] :as slot}]
                                          (when (>= bytes external-min-bytes) [at slot])))
                     slots)
        strings (into #{} (map :text) (vals chosen))
        cost (portable-cost (envelope (with-refs messages chosen placeholder-ref) schemas
                                      (vec (repeat (count strings) (placeholder-ref {:bytes 1}))))
                            Long/MAX_VALUE)]
    (if (<= cost max-bytes)
      chosen
      (loop [chosen chosen strings strings cost cost
             candidates (->> slots
                             (remove #(contains? chosen (:at %)))
                             (filter #(>= (:bytes %) spill-min-bytes))
                             (sort-by (fn [{:keys [bytes order]}] [(- bytes) order])))]
        (if (or (<= cost max-bytes) (empty? candidates))
          chosen
          (let [{:keys [at text] :as slot} (first candidates)
                new? (not (contains? strings text))]
            (recur (assoc chosen at slot) (conj strings text)
                   (+ (- cost (* 6 (count text))) ref-cost (if new? ref-cost 0))
                   (rest candidates))))))))

(defn- text-slots
  "Every content or reasoning string of `messages`, in order, with its UTF-8
   length."
  [messages]
  (into [] (comp (map-indexed vector)
                 (filter (fn [[_ m]] (map? m)))
                 (mapcat (fn [[i m]]
                           (keep-indexed (fn [k f]
                                           (let [s (get m f)]
                                             (when (string? s)
                                               {:at [i f] :order [i k] :text s
                                                :bytes (utf8-length s)})))
                                         text-fields))))
        messages))

(defn- check-text-bounds!
  "The §2.2 bounds of the chosen slots, before any text is encoded."
  [chosen]
  (let [slots (vals chosen)
        unique (vals (into {} (map (juxt :text :bytes)) slots))]
    (when (some #(> % max-single-text-bytes) unique)
      (too-large! "A conversation text exceeds the single-text limit"))
    (when (> (reduce + 0 unique) max-text-bytes)
      (too-large! "Conversation text exceeds the unique-text limit"))
    (when (> (count slots) max-text-refs)
      (too-large! "Conversation exceeds the text reference limit"))
    (when (> (reduce + 0 (map :bytes slots)) max-hydrated-bytes)
      (too-large! "Conversation exceeds the hydrated text limit"))))

(defn- text-id
  "`{:ref :size}` of string `s` of `n` UTF-8 bytes: cached by identity, or
   encoded and hashed now."
  [previous ^String s n]
  (or (when previous (cached-id previous s))
      (let [{:keys [ref size]} (artifact/prepare-bytes :utf8-v1 (.getBytes s StandardCharsets/UTF_8))]
        (when-not (= n size) (invalid! "Conversation text has no exact UTF-8 encoding"))
        {:ref ref :size size})))

(defn manifest [prepared]
  {:version version :codec :edn-v1 :ref (:ref prepared)
   :bytes (:size prepared) :messages (count (get-in prepared [:value :messages]))})

(defn text-refs
  "The text refs a prepared capture roots (its envelope's `:texts`)."
  [prepared]
  (into #{} (map :ref) (:texts prepared)))

(defn encode-budget
  "The bytes a capture of `messages` reserves from the host pool before it
   encodes: an upper bound of its text bytes (3 per UTF-16 unit, at most
   `max-text-bytes`) and twice the envelope bound."
  [messages]
  (+ (* 2 max-bytes)
     (min max-text-bytes
          (reduce (fn [acc m]
                    (if (map? m)
                      (reduce (fn [acc f]
                                (let [s (get m f)]
                                  (if (string? s) (+ acc (* 3 (count s))) acc)))
                              acc text-fields)
                      acc))
                  0 (take (inc max-messages) messages)))))

(defn prepare
  "Capture `messages` (with the definitions of the `tools` they call) as an
   envelope v2. Returns the envelope's prepared bytes (`artifact/prepare-value`)
   with, host-only: `:messages` and `:tool-schemas` as captured, `:texts` (one
   `{:ref :size :codec :utf8-v1 :text s}` per unique externalized text, in the
   envelope's order) and `:cache`. Refuses (`too-large?`) a conversation over
   any bound; nothing is encoded before the structure, the inline charge and
   the text bounds are checked. `:cache` is a `text-cache`."
  ([messages] (prepare messages {}))
  ([messages tools] (prepare messages tools nil))
  ([messages tools {:keys [cache]}]
   (let [messages (vec (take (inc max-messages) messages))
         _ (when (> (count messages) max-messages) (too-large! "Too many conversation messages"))
         ;; the structural cap bounds the tool uses before anything is built from them
         uses (into [] (comp (filter map?) (mapcat :message/tool-uses) (take (inc max-nodes))) messages)
         _ (when (> (count uses) max-nodes) (too-large! "Conversation exceeds structural limit"))
         names (into #{} (map #(when (map? %) (:tool-use/name %))) uses)
         schemas (into {} (keep (fn [name]
                                  (when-let [definition (get tools name)]
                                    [name (select-keys definition [:name :parameters])]))) names)
         chosen (choose messages schemas (text-slots messages))
         _ (check-text-bounds! chosen)
         unique (into {} (map (juxt :text :bytes)) (vals chosen))
         ;; the charge and the checks on the envelope's own form: a typed
         ;; reference costs the same whatever its id
         placeholder-envelope (envelope (with-refs messages chosen placeholder-ref) schemas
                                        (vec (repeat (count unique) (placeholder-ref {:bytes 1}))))
         _ (portable! placeholder-envelope)
         _ (check-messages! (:messages placeholder-envelope) schemas true)
         previous (some-> cache deref)
         ids (into {} (map (fn [[s n]] [s (text-id previous s n)])) unique)
         next-cache (reduce (fn [c {:keys [text]}] (cache-id c text (ids text))) {} (vals chosen))
         texts (vec (sort-by (comp str :text/ref)
                             (map (fn [{:keys [ref size]}] {:text/ref ref :text/bytes size}) (vals ids))))
         value (envelope (with-refs messages chosen (fn [{:keys [text]}]
                                                      (let [{:keys [ref size]} (ids text)]
                                                        {:text/ref ref :text/bytes size})))
                         schemas texts)
         prepared (try (artifact/prepare-value value max-bytes)
                       (catch clojure.lang.ExceptionInfo e
                         (if (= ::artifact/too-large (:type (ex-data e)))
                           (too-large! "Conversation envelope exceeds its encoded byte limit")
                           (throw e))))]
     ;; Reject unreadable symbols, unsupported numbers and lossy/custom values
     ;; before publishing any promise of resumability.
     (when-not (= value (edn/read-string (String. ^bytes (:bytes prepared) "UTF-8")))
       (invalid! "Conversation does not round-trip through the artifact codec"))
     (when cache (reset! cache next-cache))
     (let [by-ref (into {} (map (fn [[s {:keys [ref]}]] [ref s])) ids)]
       (assoc prepared
              :messages messages :tool-schemas schemas :cache cache
              :texts (mapv (fn [{:text/keys [ref bytes]}]
                             {:ref ref :size bytes :codec :utf8-v1 :text (by-ref ref)})
                           texts))))))

;; ---------------------------------------------------------------------------
;; Restore

(defn validate-manifest! [m]
  (when-not (and (= #{:version :codec :ref :bytes :messages} (set (keys m)))
                 (contains? #{1 2} (:version m)) (= :edn-v1 (:codec m))
                 (uuid? (:ref m)) (integer? (:bytes m)) (<= 1 (:bytes m) max-bytes)
                 (integer? (:messages m)) (<= 1 (:messages m) max-messages))
    (invalid! "Unsupported or invalid conversation manifest"))
  m)

(defn- load-envelope [artifacts m fields]
  (let [loaded (artifact/get-bounded-value artifacts (:ref m) (:bytes m))
        value (:value loaded)]
    (when-not (and loaded (= (:bytes m) (:size loaded)) (map? value)
                   (= fields (set (keys value)))
                   (= (:version m) (:version value)))
      (invalid! "Conversation artifact is missing or mismatched"))
    (when-not (= (:messages m) (count (:messages value)))
      (invalid! "Conversation count does not match its manifest"))
    value))

(defn- restore-v1 [artifacts m held]
  (when (seq held) (invalid! "A v1 conversation roots no texts"))
  (let [value (load-envelope artifacts m #{:version :messages :tool-schemas})]
    (validate-messages! (:messages value) (:tool-schemas value))))

(defn- check-texts!
  "Envelope `texts` against the bounds: a vector of typed references, unique
   and sorted. Returns them by ref."
  [texts]
  (when-not (and (vector? texts) (<= (count texts) max-text-refs) (every? text-ref? texts))
    (invalid! "Invalid conversation text list"))
  (let [ids (mapv (comp str :text/ref) texts)]
    (when-not (= ids (vec (sort (distinct ids))))
      (invalid! "Conversation texts must be unique and sorted")))
  (when (> (reduce + 0 (map :text/bytes texts)) max-text-bytes)
    (invalid! "Conversation text exceeds the unique-text limit"))
  (into {} (map (juxt :text/ref identity)) texts))

(defn- restore-v2 [artifacts m held]
  (let [{:keys [messages tool-schemas texts] :as value}
        (load-envelope artifacts m #{:version :messages :tool-schemas :texts})
        _ (portable! value)
        by-ref (check-texts! texts)
        _ (check-messages! messages tool-schemas true)
        uses (for [message messages f text-fields
                   :let [x (get message f)] :when (map? x)]
               x)]
    (when-not (every? #(= % (by-ref (:text/ref %))) uses)
      (invalid! "A conversation text reference is not in its text list"))
    (when (> (count uses) max-text-refs)
      (invalid! "Conversation exceeds the text reference limit"))
    (when (> (reduce + 0 (map :text/bytes uses)) max-hydrated-bytes)
      (invalid! "Conversation exceeds the hydrated text limit"))
    (when-not (= (set (keys by-ref)) (set (map :text/ref uses)))
      (invalid! "The conversation's text list is not exactly the texts it uses"))
    (when (and held (not= held (set (keys by-ref))))
      (invalid! "The held text roots are not the conversation's texts"))
    ;; reserve the hydration: each text's bytes and its decoded string
    (let [reservation (or (pool/try-reserve! (* 3 (reduce + 0 (map :text/bytes texts))) restore-wait-ms)
                          (invalid! "No host byte budget to restore the conversation" :memory-budget))]
      (try
        (let [strings (into {} (map (fn [{:text/keys [ref bytes]}]
                                      [ref (or (:text (artifact/get-bounded-text artifacts ref bytes bytes))
                                               (invalid! "A conversation text is missing"))]))
                            texts)
              hydrated (mapv (fn [message]
                               (reduce (fn [message f]
                                         (let [x (get message f)]
                                           (if (map? x) (assoc message f (strings (:text/ref x))) message)))
                                       message text-fields))
                             messages)]
          (check-messages! hydrated tool-schemas false))
        (finally (pool/release! reservation))))))

(defn restore
  "The messages of the conversation `m` names (a v1 or v2 manifest), read
   with bounds and verified: the envelope's bytes, every text's hash, exact
   length and UTF-8, the text bounds, and the messages' shape and tool
   boundaries. With `:text-refs` (the set the holder roots), the envelope's
   texts must be exactly that set."
  ([artifacts m] (restore artifacts m nil))
  ([artifacts m {:keys [text-refs]}]
   (validate-manifest! m)
   (case (:version m)
     1 (restore-v1 artifacts m text-refs)
     2 (restore-v2 artifacts m text-refs))))
