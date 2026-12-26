(ns dvergr.runtime.memory
  "HOST: the heap memory that agent code keeps, counted for its room.

   Memory is a capacity and not money: a room holds some of it, gives it back
   when a value is dropped, and may never hold more than its limit. All
   sessions of a room, its forks and its hired Runs share one account, because
   their worlds descend from the room's world.

   The counts are estimates of a native sampler (native/memory/meter.c). It
   sees allocations on virtual threads, where agent code runs and which Java
   does not count, and it sees the collector free them. A value stays charged
   to the session that made it, also while only a fork still uses it. Amounts
   under a megabyte are not reliable. Until a collection the counts include
   garbage, so nobody is stopped before a collection has settled them.

   Not counted: what other threads allocate for agent code (a database's
   writer), and memory outside the heap."
  (:require [clojure.java.io :as io]
            [dvergr.runtime.ctx :as ctx]
            [dvergr.runtime.host-scope :as host-scope]
            [replikativ.logging :as log]
            [sci.core :as sci])
  (:import [java.lang.foreign Arena FunctionDescriptor Linker Linker$Option MemoryLayout MemorySegment SymbolLookup ValueLayout]
           [java.lang.invoke MethodHandle MethodHandleProxies]
           [java.lang.management ManagementFactory MemoryType]
           [java.lang.ref Cleaner]
           [java.nio ByteOrder LongBuffer]
           [java.util WeakHashMap]
           [java.util.function IntUnaryOperator]
           [javax.management NotificationEmitter NotificationListener]
           [sci.impl.world DenseWorld]))

(def ^:private owners 65536)
(def ^:private probe "The owner of what `collect!` drops to see the collector report it." (dec owners))
(def ^:private megabyte 1048576)

(defn- library []
  (let [os (System/getProperty "os.name") arch (System/getProperty "os.arch")
        arch ({"amd64" "x86_64" "x86_64" "x86_64" "aarch64" "aarch64"} arch arch)]
    (when (= "Linux" os) (io/resource (str "dvergr/native/libdvergr-memory-linux-" arch ".so")))))

(defn- load-meter! []
  (let [resource (or (library) (throw (ex-info "There is no memory meter for this system" {})))
        ;; `java.io.tmpdir` may be relative, and a library is loaded by its absolute path
        file (.getAbsoluteFile (java.io.File/createTempFile "dvergr-memory" ".so"))]
    (try
      (with-open [in (io/input-stream resource)] (io/copy in file))
      (System/load (str file))
      (let [names (SymbolLookup/libraryLookup (.toPath file) (Arena/global))
            symbol! (fn ^MemorySegment [n] (.orElseThrow (.find names n)))
            layouts (fn [n] (into-array MemoryLayout (repeat n ValueLayout/JAVA_INT)))
            function (fn ^MethodHandle [n args]
                       (.downcallHandle (Linker/nativeLinker) (symbol! n)
                                        (FunctionDescriptor/of ValueLayout/JAVA_INT (layouts args))
                                        (make-array Linker$Option 0)))
            counts (fn ^LongBuffer [n]
                     (-> (.reinterpret (symbol! n) (* 8 owners)) .asByteBuffer (.order (ByteOrder/nativeOrder)) .asLongBuffer))
            error (.invokeWithArguments ^MethodHandle (function "meter_start" 0) (object-array 0))]
        (when-not (zero? (long error))
          (throw (ex-info "The JVM refused the memory meter. A profiler may hold its allocation sampler." {:jvmti-error error})))
        {;; as an interface: twice for every slice of a task, and a handle called from Clojure is slow
         :charge (MethodHandleProxies/asInterfaceInstance IntUnaryOperator (function "meter_charge" 1))
         :flush (function "meter_flush" 0)
         :live (counts "meter_live") :total (counts "meter_total") :samples (counts "meter_samples")
         :source (.getString (.reinterpret (symbol! "meter_source") 65) 0)})
      (finally (.delete file)))))

(declare watch-collections!)

(def ^:private meter
  (delay
    (if (= "off" (System/getProperty "dvergr.memory"))
      (log/warn ::off "The memory that agent code keeps is not limited: -Ddvergr.memory=off")
      (try (let [m (load-meter!)] (watch-collections!) m)
           (catch Throwable t
             (log/warn ::unavailable "The memory that agent code keeps is not limited here" {:error (ex-message t) :data (ex-data t)}))))))

(defn available? [] (some? @meter))
(defn ^:no-doc source-hash [] (:source @meter))

;; An account is a room's. `slots` are the owner numbers charged to it: one for each
;; interpreter that is in use or whose values are. `limit` nil is the default. `settled` is
;; what was held after the last collection, garbage in it included unless it was a full one.
;; `next-forced` is when a full one may be forced for it again. `full` is whether the last left too
;; much; it stays until the next, or until the room holds clearly less than its limit.
(defrecord ^:private Account [key slots limit settled next-forced full level running measuring])

(defn- account [key] (->Account key (atom #{}) (atom nil) (atom 0) (atom 0) (atom false) (atom :ok) (atom 0) (atom false)))
(defonce ^:private accounts (atom {}))            ; {root world token account}
(defonce ^:private free-slots (atom (into (sorted-set) (range 1 probe))))
(defonce ^:private retired (atom #{}))            ; [account slot]: interpreter gone, values perhaps not
(defonce ^:private ^WeakHashMap slots (WeakHashMap.)) ; {heap [account slot]}
(defonce ^:private ^Cleaner cleaner (Cleaner/create))
(defonce ^:private listeners (atom {}))

(defn- count-of ^long [which slot] (.get ^LongBuffer (which @meter) (int slot)))
(defn- max-heap ^long [] (.maxMemory (Runtime/getRuntime)))

(def default-share "The part of the heap that one room may hold unless it has a limit of its own." 1/4)

(defn- limit-of ^long [account] (long (or @(:limit account) (* default-share (max-heap)))))
(defn- held-by ^long [account] (max 0 (long (reduce (fn [n slot] (+ (long n) (count-of :live slot))) 0 @(:slots account)))))

(defn room-key
  "The token of the room's world that `world` descends from, which names the accounts of the room; nil for
   a world that dvergr did not make."
  [world]
  (when world
    (try (first (ctx/lineage-tokens world))
         (catch clojure.lang.ExceptionInfo e
           (when-not (= ::ctx/lineage-unknown (:type (ex-data e))) (throw e))))))

(defn- account-of
  "The account of the room that `world` belongs to; nil for a world that dvergr did not make."
  [world]
  (when-let [key (room-key world)]
    (get (swap! accounts #(if (% key) % (assoc % key (account key)))) key)))

(defn own-account?
  "Whether `world` is a room's own, and not that of a fork, whose account is its room's."
  [world]
  (when-let [key (room-key world)] (= key (ctx/world-token world))))

(defn close-account!
  "Forget the account of a room that closes, and its limit (spec-v2 CP6). `world` is the room's own."
  [world]
  (swap! accounts dissoc (room-key world))
  nil)

(defn- take-slot! []
  (let [[old _] (swap-vals! free-slots #(disj % (first %)))]
    (or (first old) (throw (ex-info "Too many interpreters hold memory" {:type ::owners})))))

(defn- recycle!
  "Owner numbers whose interpreter and values are all gone can be used again."
  []
  ;; two collections can be settled at a time, and a number that is freed twice may get two owners
  (locking retired
    (doseq [[account slot :as entry] @retired :when (zero? (count-of :samples slot))]
      (swap! (:slots account) disj slot)
      (swap! retired disj entry)
      (swap! free-slots conj slot)))
  (swap! accounts (fn [m] (into {} (remove (fn [[_ a]] (and (empty? @(:slots a)) (nil? @(:limit a)) (zero? (long @(:running a)))))) m))))

(defn- slot-of!
  "The [account owner-number] of an interpreter's heap, an object that lives as long as the interpreter."
  [heap world]
  (locking slots
    (or (.get slots heap)
        (let [account (or (account-of world) (account (Object.)))
              entry [account (take-slot!)]]
          (swap! (:slots account) conj (peek entry))
          (swap! accounts assoc (:key account) account)
          (.put slots heap entry)
          (.register cleaner heap (fn [] (swap! retired conj entry)))
          entry))))

;; ---------------------------------------------------------------------------
;; Status

(defn- in-mb [n] (str (Math/round (/ (double n) megabyte)) " MB"))

(defn- status-of [account]
  {:held (held-by account) :limit (limit-of account) :level @(:level account)})

(defn status
  "What the room of `world` holds: `{:heap {:held bytes :limit bytes :level}}`. The level is `:ok`,
   `:low` from 80 % of the limit on, or `:full`; it follows collections. nil where nothing is counted."
  [world]
  (when (available?) (some-> (account-of world) status-of (->> (hash-map :heap)))))

(defn set-limit!
  "Let the room of `world` hold at most `bytes` of heap; nil for the default, a quarter of the heap.
   Code in a room that already holds more can go on and free memory, but not take more."
  [world bytes]
  (when-not (or (nil? bytes) (pos-int? bytes))
    (throw (ex-info "A memory limit is a positive number of bytes, or nil" {:type ::limit :bytes bytes})))
  (some-> (account-of world) :limit (reset! bytes))
  nil)

(defn summary
  "One line on the memory of the room of `world`, or nil where nothing is counted."
  [world]
  (when-let [{:keys [held limit]} (:heap (status world))]
    (str "Memory held by this room: " (in-mb held) " of " (in-mb limit))))

(defn notice
  "What to tell an agent of the room of `world` while it holds much of its limit, else nil."
  [world]
  (when-let [{:keys [held limit level]} (:heap (status world))]
    (when-not (= :ok level)
      (str "Memory: this room holds " (in-mb held) " of " (in-mb limit) ". At the limit, code that needs more is stopped. "
           "Let go of values you no longer need, for example (def big nil)."))))

(defn on-level!
  "Call `(f {:world-token :held :limit :level :was})` when a room's level changes, on a host thread, and
   when a room was measured again after its code ended near the limit; then `:was` may be the level.
   `key` names the listener; `f` nil removes it."
  [key f]
  (swap! listeners #(if f (assoc % key f) (dissoc % key)))
  nil)

(defn- level [was held limit]
  (let [part (/ (double held) (double limit))]
    (cond (>= part 1.0) :full
          (>= part 0.8) :low
          (and (= :low was) (>= part 0.7)) :low
          (and (= :full was) (>= part 0.7)) :low
          :else :ok)))

(defn- tell! [{:keys [key] :as account} was]
  (doseq [[id f] @listeners]
    (try (f (assoc (status-of account) :world-token key :was was))
         (catch Throwable t (log/warn ::listener "A memory listener failed" {:listener id :error (ex-message t)})))))

(defn- settle!
  "After a collection: what is counted then is really kept."
  []
  (.invokeWithArguments ^MethodHandle (:flush @meter) (object-array 0))
  (recycle!)
  (doseq [{:keys [settled full] :as account} (vals @accounts)
          :let [held (held-by account) limit (limit-of account)
                [was now] (swap-vals! (:level account) level held limit)]]
    (reset! settled held)
    ;; Stopped code leaves garbage, so a full room is just below its limit a moment later. Were it
    ;; not full then, code could take more until the JVM collects.
    (when (< held (* 0.7 limit)) (reset! full false))
    (when-not (= was now) (tell! account was))))

;; ---------------------------------------------------------------------------
;; Collections

(defonce ^:private short-of-heap (volatile! false))

(defn- heap-share
  "The part of the heap in use after the last collection."
  []
  (/ (double (reduce + 0 (for [^java.lang.management.MemoryPoolMXBean pool (ManagementFactory/getMemoryPoolMXBeans)
                               :when (= MemoryType/HEAP (.getType pool))
                               :let [usage (.getCollectionUsage pool)] :when usage]
                           (.getUsed usage))))
     (max-heap)))

(defn- heap-short?
  "A quarter stays free for what is not charged to a room (see above)."
  []
  (< 0.75 (double (heap-share))))

(defn- watch-collections! []
  (let [listener (reify NotificationListener
                   (handleNotification [_ _ _]
                     (vreset! short-of-heap (heap-short?))
                     (host-scope/settle! settle!)))]
    (doseq [collector (ManagementFactory/getGarbageCollectorMXBeans) :when (instance? NotificationEmitter collector)]
      (.addNotificationListener ^NotificationEmitter collector listener nil nil))))

;; ---------------------------------------------------------------------------
;; Evaluations

(def ^:private ^ThreadLocal current (ThreadLocal.)) ; [account slot next start calls]: HOST, never conveyed

(defn- charge! [slot]
  (.applyAsInt ^IntUnaryOperator (:charge @meter) (int slot)))

(defn- stop! [type message account]
  (let [{:keys [held limit]} (status-of account)]
    (throw (ex-info (str message " This room holds " (in-mb held) " of " (in-mb limit)
                         ". Let go of large values, for example (def big nil), or keep them in files or a database.")
                    {:type type :held-bytes held :limit-bytes limit}))))

(defonce ^:private collecting (Object.))

(defn- pause!
  "Wait a moment. False when the thread was interrupted: it stays so, for whoever the interrupt is meant for."
  []
  (try (Thread/sleep 10) true
       (catch InterruptedException _ (.interrupt (Thread/currentThread)) false)))

(defn- drop-probe!
  "An object of its own frame, so that nothing on the stack keeps it."
  [slot]
  (charge! probe)
  (try (alength (byte-array (* 4 megabyte))) (finally (charge! slot))))

(defn- collect-now!
  "Force a collection from an evaluation charged to `slot`, and count what it freed."
  [slot]
  (drop-probe! slot)
  (System/gc)
  (settle!))

(defn- release-dropped!
  "The value of an atom lives in its interpreter, which lets go of it only after a collection found the
   atom unreachable. Do that for the interpreters of `account`: the next collection frees the values."
  [account]
  (doseq [heap (locking slots
                 (into [] (keep (fn [[heap [owner]]] (when (and (identical? owner account) (instance? DenseWorld heap)) heap)))
                       slots))]
    (sci/release-dropped! {:sci.impl/world heap})))

(defn- collect!
  "Force a collection from an evaluation charged to `slot`, and a second one when the first leaves
   more than `enough`, for the values of dropped atoms. Only a counted one can find the room full.
   Nothing is forced while another evaluation's collection has already brought it down to `enough`."
  [account slot enough]
  (locking collecting
    (let [start (System/nanoTime)]
      (when (< (long enough) (held-by account))
        (collect-now! slot)
        (when (< (long enough) (held-by account))
          (release-dropped! account)
          (collect-now! slot)))
      (let [now (System/nanoTime)]
        ;; at most a fifth of the time goes into forced collections, unless one takes over a second;
        ;; code may have to wait for the next, and an agent task's code within its slice budget
        (reset! (:next-forced account) (+ now (min 5000000000 (max 1000000000 (* 4 (- now start)))))))
      (reset! (:full account) (and (zero? (count-of :samples probe))
                                   (< (limit-of account) (held-by account)))))))

(defn- due? [account] (pos? (- (System/nanoTime) (long @(:next-forced account)))))

(defn- wait-until-due!
  "Hold the evaluation until a collection may be forced for `account`, or its room holds less than its limit."
  [account]
  (while (and (not (due? account)) (< (limit-of account) (held-by account)) (pause!))))

(defn- recheck!
  "Stop the evaluation of `scope` when it needs memory and its room is confirmed to hold more than
   it may. A sixteenth of the limit is always there for an evaluation, so code can run to free memory."
  [^objects scope]
  (let [account (aget scope 0) slot (aget scope 1)
        limit (limit-of account)
        room-to-act (max megabyte (quot limit 16))
        adds? #(< (+ (long (aget scope 3)) room-to-act) (count-of :live slot))
        held (held-by account)]
    ;; What is held may be garbage. The JVM collects by itself before half of the heap is new,
    ;; so a collection is forced only to confirm what the last one left, or when there was none.
    ;; Until the next one is due, code in a room that may be full waits, once: then the room has
    ;; room again, or the code is stopped, also when it only makes garbage.
    (when (and (< limit held) (adds?))
      (let [far-over? (< (+ limit (quot (max-heap) 2)) held)]
        (when (or far-over? @(:full account) (< limit (long @(:settled account))))
          (when-not far-over? (wait-until-due! account))
          (collect! account slot limit)))
      (when @(:full account)
        (stop! ::limit "Memory limit reached." account)))
    (when (and @short-of-heap (due? account) (< (* 0.05 (max-heap)) held) (adds?)
               (= held (long (reduce max 0 (map held-by (filter #(pos? (long @(:running %))) (vals @accounts)))))))
      (collect! account slot 0)
      (when (and (heap-short?) (adds?))
        (stop! ::heap "The server is short of memory." account)))
    (aset scope 2 (num (+ (count-of :live slot) megabyte)))))

(defn- near-limit? [{:keys [level] :as account}]
  (or (not= :ok @level) (<= (* 0.8 (limit-of account)) (held-by account))))

(defn- measure-again!
  "Code that ends near the limit of its room may have let go of something. Without new allocations the
   JVM may not collect for hours, and the room would be called full, or shown with garbage, all that
   time. So collect once when the next collection is due, unless other code runs then, which comes by
   here too, or the room has closed. The meter's own work, not the room's (spec-v2 O1a)."
  [{:keys [key level running measuring next-forced] :as account}]
  (when (and (near-limit? account) (compare-and-set! measuring false true))
    (host-scope/settle!
     (fn []
       (Thread/sleep (long (max 100 (quot (- (long @next-forced) (System/nanoTime)) 1000000))))
       (reset! measuring false)
       (when (and (identical? account (@accounts key)) (near-limit? account) (zero? (long @running)))
         (let [was @level]
           (collect! account 0 (long (* 0.7 (limit-of account))))
           (when (= was @level) (tell! account was))))))))

(defn check!
  "Called at every entry of interpreted code: stops an evaluation whose room keeps too much."
  []
  (when-let [^objects scope (.get current)]
    (let [calls (inc (long (aget scope 4)))]
      (aset scope 4 (num calls))
      (when (or (< (long (aget scope 2)) (count-of :live (aget scope 1)))
                (and @short-of-heap (zero? (rem calls 1000))))
        (recheck! scope)))))

(defn call-charged
  "Run `f` on this thread and charge what it allocates to the room of `world`. `heap` is the
   object that stands for the interpreter's heap (its SCI world). Scopes nest. Without a world
   the heap has an account of its own."
  [heap world f]
  (if-let [[account slot] (and heap (available?) (slot-of! heap world))]
    (let [previous (.get current)]
      (swap! (:running account) inc)
      (try
        (let [start (count-of :live slot)]
          (.set current (object-array [account slot (+ start megabyte) start 0])))
        (charge! slot)
        (f)
        (finally
          (charge! (if previous (aget ^objects previous 1) 0))
          (if previous (.set current previous) (.remove current))
          (swap! (:running account) dec)
          (measure-again! account))))
    (f)))

(defn allocated
  "Estimated bytes that the current scope's heap ever allocated, garbage included; nil outside a scope."
  []
  (when-let [^objects scope (.get current)] (count-of :total (aget scope 1))))
