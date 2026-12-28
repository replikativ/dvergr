(ns dvergr.effects
  "The boundary between sandbox code and the world (doc/effects.md), as
   effects and handlers.

   An effect is data: an operation from a closed vocabulary (the signature
   below), the resource it acts on, and optionally extra classes for this
   request. A capability injected into a sandbox performs it with `perform!`,
   passing the function that does the real work (the executor).

   A handler is `(fn [effect next] value)`: it answers with a value (a
   recorded or injected result), refuses by throwing, or forwards to the rest
   of the stack with `next`, doing something around it. The executor is the
   innermost handler, the world. Handlers only resume once and at once (tail
   resumption), so no continuation is captured: SCI code is not CPS-transformed.
   Resuming later (an approval) parks the calling thread; resuming several ways
   (counterfactuals) re-executes against the receipt log.

   The stack is configured per world, as data in the world binding
   (`[[:admit #{:read :network}] [:read-only]]`), and built from `registry`.
   It forks with the world, and sandbox code cannot change it.

   The algebra (`normalize`, `compose`): a refusing handler is a filter `admit
   S`, the classes it lets through (`read-only` = `admit #{:read}`). Filters
   compose by intersection, so they commute, are idempotent, and `admit` of
   every class is the identity. A stack has one canonical order: receipts
   (observe everything, outermost), the filter, then answering handlers
   (replay, faults, in the order given), then the world. Composing two
   configurations concatenates and normalizes; a fork composes its own onto
   its parent's, so it can narrow authority and never widen it."
  (:require [clojure.set]
            [clojure.string :as str]
            [dvergr.authority :as authority]
            [malli.core :as m]
            [dvergr.substrate.systems :as systems]
            [org.replikativ.spindel.core :as spindel])
  (:import [java.security MessageDigest]))

;; ---------------------------------------------------------------------------
;; Signature
;; ---------------------------------------------------------------------------

(def vocabulary
  "Operations dvergr defines: the classes each touches (`:read :write :network
   :egress :spend :process :lifecycle :schedule :global`), and the shapes of
   its resource and result. Closed: an unknown operation is a programming error
   in the capability, not a denial. Events (`:class #{}`) are recorded inside
   an effect, not decided."
  (let [path [:map [:path :string]]
        pair [:map [:src :string] [:dst :string]]]
    {:http/request {:class #{:network}
                    :resource [:map [:method :keyword] [:url [:maybe :string]]
                               [:query {:optional true} :string]
                               [:body-digest {:optional true} :string]
                               [:as {:optional true} [:enum :bytes]]
                               [:max-bytes {:optional true} :int]]
                    :result [:map [:status [:maybe :int]] [:headers :map] [:body :any]]}
     :fs/read   {:class #{:read}
                 :resource [:map [:path :string] [:as {:optional true} [:enum :bytes]]]
                 :result [:or :string [:fn bytes?]]}
     :fs/list   {:class #{:read}  :resource [:map [:path :string] [:glob {:optional true} :string]]
                 :result [:vector :string]}
     :fs/stat   {:class #{:read}  :resource path :result :any}
     :fs/write  {:class #{:write}
                 :resource [:map [:path :string] [:as {:optional true} [:enum :bytes]]
                            [:append {:optional true} :boolean]]
                 :result :string}
     :fs/mkdir  {:class #{:write} :resource path :result [:maybe :string]}
     :fs/delete {:class #{:write} :resource path :result :any}
     :fs/move   {:class #{:write} :resource pair :result [:maybe :string]}
     :fs/copy   {:class #{:write} :resource pair :result [:maybe :string]}
     :git/read  {:class #{:read}  :resource [:map [:op :keyword]] :result :any}
     :git/add   {:class #{:write} :resource [:map [:paths [:vector :any]]] :result [:= :ok]}
     :git/commit {:class #{:write} :resource [:map [:message :string]] :result :string}
     ;; rooms: the op's room (its id or slug as given)
     :room/read    {:class #{:read} :resource :map :result :any}
     :room/post    {:class #{:write} :resource [:map [:room :string]] :result :any}
     :room/write   {:class #{:write} :resource :map :result :any}
     :room/join    {:class #{:write} :resource [:map [:room :string] [:who :string]] :result :any}
     :room/create  {:class #{:lifecycle} :resource [:map [:slug :string]] :result :any}
     :room/fork    {:class #{:lifecycle} :resource [:map [:room :string]] :result :any}
     :room/merge   {:class #{:write :lifecycle} :resource [:map [:room :string] [:fork :string]] :result :any}
     :room/discard {:class #{:lifecycle} :resource [:map [:room :string]] :result :any}
     :room/delete  {:class #{:lifecycle} :resource [:map [:room :string]] :result :any}
     :model/call        {:class #{:spend :network} :resource [:map [:model :string]] :result :any}
     :process/run       {:class #{:process} :resource [:map [:cmd :string]] :result :any}
     :process/directive {:class #{:process} :resource :map :result :any}
     :schedule/create   {:class #{:schedule} :resource :map :result :any}
     :schedule/cancel   {:class #{:schedule} :resource :map :result :any}
     :db/transact       {:class #{:write} :resource [:map [:datoms :int]] :result :any}
     :db/create         {:class #{:lifecycle} :resource [:map [:name :string]] :result :any}
     :db/delete         {:class #{:lifecycle} :resource [:map [:name :string]] :result :any}
     ;; the room's own storage reclaimed: orphan blobs, or history before a date
     :room/gc           {:class #{:write} :resource :map :result :any}
     ;; system-wide rows (the actor registry, a prompt, the task ledger): beyond
     ;; any one world, so also :global
     :actor/write       {:class #{:write :global} :resource [:map [:op :keyword]] :result :any}
     :task/write        {:class #{:write :global} :resource [:map [:op :keyword]] :result :any}
     ;; a child Run: a forked world, an agent's model calls
     :run/start         {:class #{:lifecycle :spend} :resource :map :result :any}
     :run/cancel        {:class #{:lifecycle} :resource :map :result :any}
     :run/message       {:class #{:write :lifecycle} :resource [:map [:to :string]] :result :uuid}
     ;; libraries resolved from Maven onto the host JVM's classpath
     :deps/add          {:class #{:network :global} :resource [:map [:libs [:vector :string]]] :result :any}
     ;; a local mail store opened: created when missing, its account row written
     :mail/open         {:class #{:write} :resource [:map [:account :string]] :result :any}
     ;; an IMAP account pulled into the local mail store
     :mail/sync         {:class #{:network :write} :resource :map :result :any}
     ;; a messaging channel's API (Telegram, …), on the channel's account
     :channel/call      {:class #{:network :egress} :resource [:map [:tool :string]] :result :any}
     ;; a tool that declares no effect: assumed to write and reach out
     :tool/call         {:class #{:write :network} :resource [:map [:tool :string]] :result :any}
     ;; host code evaluated outside the sandbox (`:isolation :native`): it can
     ;; do anything, so it carries every class (admitted only where all are)
     :eval/native       {:class #{:read :write :network :egress :spend :process :lifecycle :schedule :global}
                         :resource [:map [:code :string]] :result :any}
     :eval/run          {:class #{} :resource [:map [:cpu-ms :int] [:wall-ms :int]]}
     :http/secret-injected {:class #{} :resource :map}
     :http/secret-denied   {:class #{} :resource :map}}))

(def idempotency
  "Whether an operation may be performed again, e.g. when resuming a Run:
   `:idempotent` (again leaves the world as once: reads, writes of given
   content, a model call, which changes nothing), `:compensable` (a known
   inverse undoes it) or `:once` (never again without confirmation: a
   message posted, a commit, a shell command). HTTP by method, as HTTP
   defines it (`effect-idempotency`)."
  {:fs/read :idempotent :fs/list :idempotent :fs/stat :idempotent
   :fs/write :idempotent :fs/mkdir :idempotent :fs/delete :idempotent
   :fs/copy :idempotent :fs/move :compensable
   :git/read :idempotent :git/add :idempotent :git/commit :once
   :room/read :idempotent :room/join :idempotent :room/write :idempotent
   :room/post :once :room/create :once :room/fork :once :room/merge :once
   :room/discard :once :room/delete :once
   :db/transact :once :db/create :once :db/delete :once
   :model/call :idempotent
   :process/run :once :process/directive :once
   :schedule/create :once :schedule/cancel :idempotent
   :room/gc :idempotent :actor/write :once :task/write :once
   :run/start :once :run/message :once :run/cancel :idempotent :deps/add :idempotent
   :mail/sync :idempotent :mail/open :idempotent :channel/call :once :tool/call :once :eval/native :once})

(defn effect-idempotency
  "The idempotency class of `effect` (see `idempotency`); nil for events."
  [{kind :effect :as effect}]
  (if (= :http/request kind)
    (if (#{:post :patch} (get-in effect [:resource :method] :get)) :once :idempotent)
    (get idempotency kind)))

(defn operation [kind]
  (or (get vocabulary kind)
      (throw (ex-info (str "Unknown effect kind " kind) {:effect kind}))))

(defn effect-classes
  "The classes of `effect`: its operation's, plus any the capability adds for
   this request (an HTTP request that sends data is also `:egress`)."
  [{kind :effect extra :class}]
  (into (:class (operation kind)) extra))

(defn transact-effect
  "The effect of transacting `tx-data` into a database: its datom count, and
   its printed size, what a quota counts."
  [tx-data]
  {:effect :db/transact :resource {:datoms (count tx-data)}
   :bytes (count (pr-str tx-data))})

(defn valid-result?
  "Whether `value` has the shape `kind` returns: what a replayed, injected or
   stand-in answer must satisfy."
  [kind value]
  (m/validate (:result (operation kind) :any) value))

;; ---------------------------------------------------------------------------
;; Receipts
;; ---------------------------------------------------------------------------

(def ^:private receipt-cap
  "Maximum retained receipts per sink. Older receipts are dropped."
  2000)

(def ^:private empty-receipt-totals {:count 0 :denials {} :once 0})

(defn make-sink
  "An atom holding the latest receipts, with cumulative totals in metadata."
  []
  (atom (with-meta [] {::totals empty-receipt-totals})))

(defn receipt-totals
  "Cumulative counts for a snapshot of a receipt sink."
  [receipts]
  (::totals (meta receipts) empty-receipt-totals))

(defn- record!
  "Append `receipt` to `sink`, or to each of several sinks (a sandbox's own and
   its world's)."
  [sink {:keys [decision by idempotency] :as receipt}]
  (doseq [s (if (sequential? sink) sink [sink]) :when s]
    (swap! s (fn [rs]
               (let [totals (cond-> (update (receipt-totals rs) :count inc)
                              (and (= :denied decision) by) (update-in [:denials by] (fnil inc 0))
                              (= :once idempotency) (update :once inc))
                     appended (conj rs receipt)
                     retained (if (> (count appended) receipt-cap)
                                (subvec appended 1)
                                appended)
                     ;; A SubVector retains its backing vector. Periodically
                     ;; copy the live window to bound that storage too.
                     retained (if (and (> (:count totals) receipt-cap)
                                       (zero? (mod (:count totals) receipt-cap)))
                                (into [] retained)
                                retained)]
                 (with-meta retained {::totals totals})))))
  receipt)

(defn digest
  "A short content digest of an effect's result: reads are recorded by what
   they returned, without the body. An asynchronous/runtime handle has no
   content digest: printing IDeref invokes its computation and can block the
   very effect whose admission is being receipted."
  [x]
  (when (and (some? x) (not (instance? clojure.lang.IDeref x)))
    (let [bytes (if (bytes? x) x
                    (.getBytes ^String (if (string? x) x (pr-str x)) "UTF-8"))
          md (MessageDigest/getInstance "SHA-256")]
      (apply str (map #(format "%02x" %) (take 12 (.digest md bytes)))))))

(def ^:private ^:dynamic *answered-by*
  "Per `perform!`: which handler produced the value (`:world` unless one
   answered without forwarding)."
  nil)

(defn answer
  "For a handler that answers instead of forwarding: record who answered and
   return `value`."
  [by value]
  (some-> *answered-by* (vreset! by))
  value)

(defn deny!
  "For a handler that refuses: throw the denial `perform!` receipts."
  [effect by reason]
  (throw (ex-info (str "Effect denied (" (name (:effect effect)) "): " reason)
                  {:type :effect/denied :effect (:effect effect) :by by})))

(defn receipts
  "The outermost handler: records every effect with its decision, who decided
   or answered, timing and a digest of the result."
  [sink subject]
  (fn [effect next]
    (let [base (cond-> (assoc (select-keys effect [:effect :resource])
                              :class (effect-classes effect)
                              :idempotency (effect-idempotency effect)
                              :at (java.util.Date.))
                 subject (assoc :subject subject))
          t0 (System/nanoTime)
          ms #(quot (- (System/nanoTime) t0) 1000000)]
      (try
        (let [v (next effect)]
          (record! sink (assoc base :decision :allowed :by @*answered-by* :ms (ms)
                               :digest (digest ((or (:result-of effect) identity) v))))
          v)
        (catch clojure.lang.ExceptionInfo e
          (let [{:keys [type by]} (ex-data e)]
            (record! sink (if (= :effect/denied type)
                            (assoc base :decision :denied :by by)
                            (assoc base :decision :allowed :by @*answered-by* :ms (ms)
                                   :error (.getName (class e))))))
          (throw e))
        (catch Throwable t
          (record! sink (assoc base :decision :allowed :by @*answered-by* :ms (ms)
                               :error (.getName (class t))))
          (throw t))))))

;; ---------------------------------------------------------------------------
;; Handlers
;; ---------------------------------------------------------------------------

(def all-classes
  #{:read :write :network :egress :spend :process :lifecycle :schedule :global})

(defn admission
  "The filter: refuse effects with a class outside `admit`. `admit` of
   `#{:read}` is read-only."
  [admit]
  (let [admit (set admit)]
    (fn [effect next]
      (let [missing (remove admit (effect-classes effect))]
        (cond
          (empty? missing) (next effect)
          (= admit #{:read}) (deny! effect :read-only "read-only: this effect writes or reaches out")
          :else (deny! effect :admission (str "not granted: " (vec missing))))))))

(def ^:private sugar
  "Specs that are names for a filter."
  {:read-only #{:read}})

(defn- authority-handler
  "The filter asking `dvergr.authority/decide` for room effects: `ctx` holds
   the subject and a function returning the current relations."
  [{:keys [subject relations]}]
  (fn [effect next]
    (let [failed (authority/decide (if relations (relations) {}) subject effect)]
      (if (seq failed)
        (deny! effect :authority
               (str (some-> (:agent subject) name) " may not "
                    (str/join ", " (map (fn [[action ref]] (str (name action) " " ref)) failed))
                    " (its own room, rooms beneath it and rooms it takes part in; else a grant)"))
        (next effect)))))

(def speculative-refused-ops
  "Operations a speculative world refuses although their classes are
   admitted: they act outside the world's own forked substrates (another
   Room's messages or membership, a shared mail store and its account row),
   or reach out in ways discarding the world cannot undo (an undeclared tool,
   a mail sync)."
  #{:run/message :room/post :room/write :room/join :room/merge :room/gc :tool/call
    :mail/open :mail/sync})

(def speculative-http-methods
  "HTTP methods a speculative world may use: those that change nothing."
  #{:get :head :options})

(defn- speculative-handler
  "The filter of a speculative world (doc/design/speculation.md, Law 7; a
   search's members, `dvergr.agent.search`): refuses what discarding the
   world could not undo, beyond what its class filter refuses already
   (`speculative-refused-ops`, HTTP other than `speculative-http-methods`)."
  [_ctx]
  (fn [effect next]
    (let [op (:effect effect)]
      (cond
        (contains? speculative-refused-ops op)
        (deny! effect :speculative (str (name op) " acts outside this speculative world"))

        (and (= :http/request op)
             (not (contains? speculative-http-methods
                             (some-> (get-in effect [:resource :method]) name str/lower-case keyword))))
        (deny! effect :speculative "only requests that change nothing (GET, HEAD, OPTIONS) leave a speculative world")

        :else (next effect)))))

(def ^:private predicate-filters
  "Filters that are predicates over the subject and resource rather than
   class sets. Several of the same compose to one (idempotent)."
  {:authority authority-handler
   :speculative speculative-handler})

;; ---------------------------------------------------------------------------
;; Answering handlers: record, replay, faults
;;
;; Their configuration is data (`[:replay {:id …}]`); the state a run needs (a
;; recording, a replay cursor, fault counters) is host-side, keyed by that id,
;; and created by the host before the run (`recording!`, `replay!`, `faults!`).
;; Sandbox code can reach none of it.
;; ---------------------------------------------------------------------------

(defonce ^:private states (atom {}))

(defn- state [id]
  (or (get @states id)
      (throw (ex-info (str "No effect handler state " id) {:id id}))))

(defn release!
  "Drop the host-side state of a recording, replay or fault injection."
  [id]
  (swap! states dissoc id)
  nil)

(defn effect-key
  "What identifies an effect for replay and faults: its operation and
   resource, plus `:key` when the capability gives a finer one."
  [{kind :effect :keys [resource key]}]
  (cond-> [kind resource] key (conj key)))

(defn recording!
  "Start a recording; `[:record {:id id}]` appends every effect it sees (its
   key and result, or the error it raised). Returns the id."
  []
  (let [id (random-uuid)]
    (swap! states assoc id (atom []))
    id))

(defn recorded
  "The entries of a recording, in order: `{:key :value}` or `{:key :error}`."
  [id]
  @(state id))

(defn replay!
  "Start replaying `entries` (from `recorded`); `[:replay {:id id}]` answers
   each effect with the next entry for its key, in claim order, and never
   reaches the world. Concurrent callers share one cursor per key. Returns the id."
  [entries]
  (let [id (random-uuid)]
    (swap! states assoc id (atom (reduce (fn [qs e] (update qs (:key e) (fnil conj []) e))
                                         {} entries)))
    id))

(defn faults!
  "Start a seeded fault injection: `rate` (0..1) of the effects whose kind is in
   `only` (all when nil) fail, each with a fault drawn from `kinds` (`:error`,
   `:timeout`, and for HTTP `:rate-limit`, `:server-error`). The n-th occurrence
   of an effect key faults as a function of `(seed, key, n)` alone, so a faulty
   run is reproducible. `[:faults {:id id}]`. Returns the id."
  [{:keys [seed rate only kinds] :or {seed 0 rate 0.1 kinds [:error :timeout]}}]
  (let [id (random-uuid)]
    (swap! states assoc id {:seed seed :rate rate :only (some-> only set) :kinds (vec kinds)
                            :counts (atom {})})
    id))

(defn- copy-binary-result
  "Own mutable binary IO results in recordings and replay answers. These are
   the two binary result shapes: a file's bytes, or an HTTP response body."
  [value]
  (cond
    (bytes? value) (aclone ^bytes value)
    (and (map? value) (bytes? (:body value))) (update value :body #(aclone ^bytes %))
    :else value))

(defn- record-handler [_ctx {:keys [id]}]
  (fn [effect next]
    (let [log (state id)
          k (effect-key effect)]
      (try
        (let [v (next effect)]
          (swap! log conj {:key k :value (copy-binary-result v)})
          v)
        (catch clojure.lang.ExceptionInfo e
          ;; a refusal is the stack's own decision, not the world's answer
          (when-not (= :effect/denied (:type (ex-data e)))
            (swap! log conj {:key k :error (.getMessage e)}))
          (throw e))
        (catch Throwable t
          (swap! log conj {:key k :error (str (.getName (class t)) ": " (.getMessage t))})
          (throw t))))))

(defn- replay-handler [_ctx {:keys [id]}]
  (fn [effect _next]
    (let [queues (state id)
          k (effect-key effect)
          ;; A competing claim can retry the swap. Only the winning transition's
          ;; prior state identifies our answer, including a recorded error.
          [before _] (swap-vals! queues
                                 (fn [qs]
                                   (if-let [entries (get qs k)]
                                     (if (= 1 (count entries))
                                       (dissoc qs k)
                                       (assoc qs k (subvec entries 1)))
                                     qs)))
          [entry] (get before k)]
      (when-not entry
        (throw (ex-info (str "Replay diverged: nothing recorded for " (pr-str k))
                        {:type :effect/replay-divergence :key k})))
      (if (contains? entry :error)
        (do (answer :replay nil)
            (throw (ex-info (str "Replayed error: " (:error entry))
                            {:type :effect/replayed-error :key k})))
        (answer :replay (copy-binary-result (:value entry)))))))

(defn- fault-for
  "The fault the n-th occurrence of `k` gets under `cfg`, or nil."
  [{:keys [seed rate kinds]} k n]
  (let [rng (java.util.Random. (hash [seed k n]))]
    (when (< (.nextDouble rng) rate)
      (nth kinds (.nextInt rng (count kinds))))))

(defn- faults-handler [_ctx {:keys [id]}]
  (fn [effect next]
    (let [{:keys [only counts] :as cfg} (state id)
          kind (:effect effect)
          k (effect-key effect)]
      (if (and only (not (contains? only kind)))
        (next effect)
        (let [n (get (swap! counts update k (fnil inc -1)) k)
              fault (fault-for cfg k n)
              http? (= :http/request kind)]
          (case (if (and (#{:rate-limit :server-error} fault) (not http?)) :error fault)
            nil (next effect)
            :rate-limit (answer :faults {:status 429 :headers {"retry-after" "1"} :body "rate limited"})
            :server-error (answer :faults {:status 503 :headers {} :body "service unavailable"})
            :timeout (do (answer :faults nil)
                         (throw (ex-info (str "Injected fault: " (name kind) " timed out")
                                         {:type :effect/fault :fault :timeout})))
            (do (answer :faults nil)
                (throw (ex-info (str "Injected fault: " (name kind) " failed")
                                {:type :effect/fault :fault :error})))))))))

(defn quota!
  "Start a write quota of `bytes`: `[:quota {:id id}]` counts the `:bytes` of
   every write effect (files, database transactions) and refuses the one that
   would exceed it. Returns the id."
  [{:keys [bytes]}]
  (let [id (random-uuid)]
    (swap! states assoc id {:limit bytes :used (atom 0)})
    id))

(defn quota-used
  "Bytes written under quota `id` so far."
  [id]
  @(:used (state id)))

(defn- quota-handler [_ctx {:keys [id]}]
  (fn [effect next]
    (let [{:keys [limit used]} (state id)
          n (:bytes effect)]
      (if (and n (contains? (effect-classes effect) :write))
        (let [[before after] (swap-vals! used #(if (<= (+ % n) limit) (+ % n) %))]
          (if (= before after)
            (deny! effect :quota (str "the write quota of " limit " bytes is used up ("
                                      before " written, this write is " n ")"))
            (next effect)))
        (next effect)))))

(def registry
  "Answering handlers by spec key, each `(fn [ctx & args])`. Filters are not
   here: `normalize` folds class filters into one `:admit` and keeps each
   predicate filter once. Answering handlers do not commute: `[[:record r]
   [:faults f]]` records the injected faults, `[[:faults f] [:record r]]` only
   what reached the world."
  {:record record-handler
   :replay replay-handler
   :faults faults-handler
   :quota quota-handler})

(defn host-of
  "The host of `url`, lowercased, without `www.`; nil when it has none."
  [url]
  (some-> (re-find #"^[a-zA-Z][a-zA-Z0-9+.-]*://(?:[^@/]*@)?([^/:?#]+)" (str url)) second
          str/lower-case (str/replace #"^www\." "")))

(defn blocked-host?
  "Is `host` one of `hosts` or beneath one (`docs.simm.is` under `simm.is`)?"
  [hosts host]
  (boolean (and host (some #(or (= host %) (str/ends-with? host (str "." %))) hosts))))

(defn- deny-hosts-handler
  "The filter refusing requests to `hosts` (and their subdomains): a task's
   answer sources, which a candidate must not read the answer from."
  [hosts]
  (let [hosts (set (map str/lower-case hosts))]
    (fn [effect next]
      (if (and (= :http/request (:effect effect))
               (blocked-host? hosts (host-of (get-in effect [:resource :url]))))
        (deny! effect :blocked (str (host-of (get-in effect [:resource :url]))
                                    " is a blocked source for this task"))
        (next effect)))))

(defn- allow-hosts-handler
  "The filter admitting requests only to `hosts` (and their subdomains): the
   sources a task may read."
  [hosts]
  (let [hosts (set (map str/lower-case hosts))]
    (fn [effect next]
      (let [host (host-of (get-in effect [:resource :url]))]
        (if (and (= :http/request (:effect effect)) (not (blocked-host? hosts host)))
          (deny! effect :not-allowed (str host " is not among the sources this task may read"))
          (next effect))))))

(defn meet-hosts
  "Two allowlists composed: the hosts either names that the other covers, so
   a host is allowed by the result exactly when both allow it (`{x.com}` and
   `{docs.x.com}` meet in `{docs.x.com}`)."
  [a b]
  (let [both (into #{} (concat (filter #(blocked-host? b %) a)
                               (filter #(blocked-host? a %) b)))]
    ;; minimal: a host another one already covers says nothing more, and the
    ;; canonical form is what makes composition associative as an equality
    (into (sorted-set) (remove (fn [h] (some #(and (not= h %) (blocked-host? #{%} h)) both)) both))))

(defn normalize
  "The canonical form of a handler configuration: one `[:admit S]` (the
   intersection of every class filter; omitted when it admits every class),
   one `[:deny-hosts H]` (the union of every host filter: denying A and
   denying B is denying both), the predicate filters (each once, in a fixed
   order), then the answering handlers in the order given."
  [specs]
  (let [class-filter? #(or (= :admit (first %)) (contains? sugar (first %)))
        host-filter? #(= :deny-hosts (first %))
        allow-filter? #(= :allow-hosts (first %))
        allows (seq (map #(set (map str/lower-case (second %))) (filter allow-filter? specs)))
        predicate? #(contains? predicate-filters (first %))
        admit (reduce (fn [acc [k s]] (clojure.set/intersection acc (or (sugar k) (set s))))
                      all-classes (filter class-filter? specs))
        denied (reduce (fn [acc [_ hs]] (into acc (map str/lower-case) hs)) (sorted-set) (filter host-filter? specs))]
    (cond-> []
      (not= admit all-classes) (conj [:admit admit])
      (seq denied) (conj [:deny-hosts denied])
      allows (conj [:allow-hosts (reduce meet-hosts (meet-hosts (first allows) (first allows)) (rest allows))])
      :always (into (sort-by pr-str (distinct (filter predicate? specs))))
      :always (into (remove #(or (class-filter? %) (host-filter? %) (allow-filter? %) (predicate? %)) specs)))))

(defn compose
  "Compose configurations: `outer`'s handlers enclose `inner`'s (a fork's
   stack is `(compose parent own)`). Filters meet, so the result never admits
   what either refused."
  [outer inner]
  (normalize (concat outer inner)))

(defn handlers
  "Build the handler stack from a configuration, outermost first. `ctx` is
   what the runtime knows at the call (the subject, the relations)."
  ([specs] (handlers specs {}))
  ([specs ctx]
   (mapv (fn [[k & args]]
           (cond
             (= :admit k) (admission (first args))
             (= :deny-hosts k) (deny-hosts-handler (first args))
             (= :allow-hosts k) (allow-hosts-handler (first args))
             (contains? predicate-filters k) ((predicate-filters k) ctx)
             :else (apply (or (get registry k)
                              (throw (ex-info (str "Unknown effect handler " k) {:handler k})))
                          ctx args)))
         (normalize specs))))

;; ---------------------------------------------------------------------------
;; perform
;; ---------------------------------------------------------------------------

(defn perform!
  "Perform `effect` through the stack `boundary-fn` returns (`{:handlers
   [...]}`; nil ⇒ straight to the world, no receipts). `executor` is the
   world: a function of no arguments."
  [boundary-fn effect executor]
  (let [stack (:handlers (when boundary-fn (boundary-fn)))
        world (fn [_] (executor))
        run (reduce (fn [next h] (fn [e] (h e next))) world (reverse stack))]
    (effect-classes effect)                          ; the vocabulary is closed
    (binding [*answered-by* (volatile! :world)]
      (run effect))))

(defn note!
  "Record an event inside an effect (not a decision)."
  [boundary-fn kind resource]
  (let [{:keys [sink subject]} (when boundary-fn (boundary-fn))]
    (effect-classes {:effect kind})
    (record! sink (cond-> {:effect kind :class #{} :resource resource
                           :at (java.util.Date.) :decision :noted}
                    subject (assoc :subject subject)))))

(defn full-reach?
  "An MCP connection (the owner's, within its selection) and host code keep
   their reach; an agent's cross-room effects are decided by `can?`."
  [agent-id]
  (or (nil? agent-id) (= "mcp" (namespace agent-id))))

;; ---------------------------------------------------------------------------
;; World configuration: handlers every sandbox in a world runs under
;; ---------------------------------------------------------------------------

(def ^:private world-path
  "Where a world (a Room's) keeps its handler configuration. It is world
   state, so a fork inherits its parent's and may narrow it or add answering
   handlers of its own."
  [:dvergr/effects :handlers])

;; a closed (unsettled) room's handlers are still read (`world-handlers`)
(systems/retain-path! world-path)

(defn install-world!
  "Compose `specs` onto the handlers of world `w`: every sandbox that runs
   there, an agent's or an MCP connection's, performs under them."
  [w specs]
  (spindel/update-in-world! w world-path #(compose % specs)))

(defn world-handlers
  "The handler configuration of world `w` (of a closed room's world: as it
   was at its close, `dvergr.substrate.systems/get-in-world`)."
  [w]
  (systems/get-in-world w world-path))

(defn set-world-recording!
  "Name `id` as the recording of world `w`, for host code that reads what the
   world did (an evaluator's capture)."
  [w id]
  (spindel/assoc-in-world! w [:dvergr/effects :recording] id))

;; world -> receipt sink (an atom: a host object, so not world state, O2/H1).
;; Keyed by the exact world (worlds compare by identity): a fork has no sink
;; unless it is given one, so its receipts never reach its parent's. Weakly
;; held: an entry goes with its world.
(defonce ^:private ^java.util.Map world-sinks
  (java.util.Collections/synchronizedMap (java.util.WeakHashMap.)))

(defn set-world-sink!
  "Give world `w` a receipt sink every sandbox in it also writes to: what host
   code reads of what happened there, denials included. Only `w`: its forks
   do not inherit it."
  [w sink]
  (.put world-sinks w sink)
  nil)

(defn world-sink
  "World `w`'s receipt sink, or nil."
  [w]
  (when w (.get world-sinks w)))

(defn denials
  "How many effects in `receipts` were denied, by who denied them:
   `{:blocked n :authority n …}`."
  [receipts]
  (frequencies (keep #(when (= :denied (:decision %)) (:by %)) receipts)))

(defn world-recording
  "The entries recorded in world `w` (`recorded`), or nil."
  [w]
  (when-let [id (spindel/get-in-world w [:dvergr/effects :recording])]
    (try (recorded id) (catch clojure.lang.ExceptionInfo _ nil))))

(defn fetched-pages
  "The pages a recording shows fetched: `{url body}` of its successful GET
   requests with a text body."
  [entries]
  (into {} (for [{[kind resource] :key value :value} entries
                 :when (and (= :http/request kind) (= :get (:method resource))
                            (string? (:body value)) (< (or (:status value) 500) 400))]
             [(:url resource) (:body value)])))

(defn environment-handlers!
  "Host-side: the handler configuration an environment's `:world :effects`
   asks for, with the state it needs created. Portable data in, `{:specs
   [...] :release (fn [])}` out:

     {:faults {:seed 7 :rate 0.1 :only #{:http/request} :kinds [:rate-limit]}
      :record true           ; record every effect (`:recording` id returned)
      :read-only true
      :speculative true      ; refuse what discarding the world cannot undo
      :admit #{:read :network}
      :deny-hosts #{\"simm.is\"}  ; a task's answer sources
      :quota-bytes 50000000}      ; what the attempt may write"
  [{:keys [faults record read-only admit deny-hosts allow-hosts quota-bytes speculative]}]
  (let [f (when faults (faults! faults))
        r (when record (recording!))
        q (when quota-bytes (quota! {:bytes quota-bytes}))]
    {:specs (cond-> []
              admit (conj [:admit (set admit)])
              (seq deny-hosts) (conj [:deny-hosts (set deny-hosts)])
              allow-hosts (conj [:allow-hosts (set allow-hosts)])
              read-only (conj [:read-only])
              speculative (conj [:speculative])
              r (conj [:record {:id r}])
              q (conj [:quota {:id q}])
              f (conj [:faults {:id f}]))
     :recording r
     :release #(do (some-> f release!) (some-> r release!) (some-> q release!))}))

(defn boundary-resolver
  "The boundary for a sandbox. `binding-resolver` reads the capability's world
   binding, where the runtime set the acting identity and `:effects {:handlers
   specs}`; `sink` holds the receipts. Options: `:world`, a function returning
   the world's handler configuration (outside the binding's), `:world-sink`,
   returning the world's receipt sink (receipts go there too), and
   `:relations`, returning the room relations for the authority filter the
   runtime adds for every agent, and `:write-refusal`, a host function from
   effect to a refusal reason or nil. Any may be nil."
  ([binding-resolver sink] (boundary-resolver binding-resolver sink {}))
  ([binding-resolver sink {:keys [relations world world-sink write-refusal]}]
   (fn []
     (let [b (when binding-resolver (binding-resolver))
           agent-id (:agent-id b)
           subject (when agent-id {:agent agent-id :room (:room-runtime-id b)})
           specs (cond-> (compose (when world (world)) (get-in b [:effects :handlers]))
                   (not (full-reach? agent-id)) (conj [:authority]))]
       {:sink sink
        :subject subject
        :handlers (into [(receipts [sink (when world-sink (world-sink))] subject)]
                        (cond-> (handlers specs {:subject subject :relations relations})
                          write-refusal (conj (fn [effect next]
                                                (if-let [reason (write-refusal effect)]
                                                  (deny! effect :trunk-write-policy reason)
                                                  (next effect))))))}))))
