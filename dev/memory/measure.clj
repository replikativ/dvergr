(ns memory.measure
  "Shared, opt-in JVM memory measurements for the engine and agent harnesses."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.set :as set]
            [clojure.string :as str])
  (:import [com.sun.management HotSpotDiagnosticMXBean HotSpotDiagnosticMXBean$ThreadDumpFormat ThreadMXBean]
           [java.io ByteArrayOutputStream FileInputStream]
           [java.lang.management ManagementFactory ThreadInfo]
           [java.nio.charset StandardCharsets]
           [java.time Instant]
           [javax.management ObjectName]
           [jdk.jfr FlightRecorder Recording]
           [jdk.jfr.consumer RecordedClass RecordedEvent RecordedFrame RecordedObject RecordedThread RecordingFile]))

(defn check! [condition message data]
  (when-not condition
    (throw (ex-info message data))))

(defn- proc-text [^String file]
  ;; Read procfs to EOF without asking FileInputStream.available about offsets.
  (with-open [input (FileInputStream. file)
              output (ByteArrayOutputStream.)]
    (.transferTo input output)
    (.toString output StandardCharsets/UTF_8)))

(defn host []
  (let [mem (proc-text "/proc/meminfo")]
    {:loadavg (str/trim (proc-text "/proc/loadavg"))
     :mem-available-kib (parse-long (second (re-find #"(?m)^MemAvailable:\s+(\d+)" mem)))}))

(defn metadata []
  (let [rt (ManagementFactory/getRuntimeMXBean)]
    {:recorded-at (str (Instant/now))
     :product-commit (System/getenv "MEMORY_PRODUCT")
     :harness-commit (System/getenv "MEMORY_HARNESS")
     :measurement-commit (System/getenv "MEMORY_MEASURE_COMMIT")
     :jdk (System/getProperty "java.runtime.version")
     :jvm-admission-kib (some-> (System/getenv "MEMORY_ADMITTED_KIB") parse-long)
     :jvm-options (vec (.getInputArguments rt))
     :os (System/getProperty "os.version")
     :arch (System/getProperty "os.arch")
     :cpu (second (re-find #"(?m)^model name\s*:\s*(.+)$" (proc-text "/proc/cpuinfo")))
     :processors (.availableProcessors (Runtime/getRuntime))
     :host (host)}))

(def ^ThreadMXBean threads (ManagementFactory/getThreadMXBean))

(defn measure
  "Time and platform caller/JVM allocation totals for one settled batch."
  [f]
  (check! (.isThreadAllocatedMemorySupported threads) "Thread allocation unavailable" {})
  (when-not (.isThreadAllocatedMemoryEnabled threads)
    (.setThreadAllocatedMemoryEnabled threads true))
  (let [caller (.threadId (Thread/currentThread))
        ids (set (.getAllThreadIds threads))
        t-start (Instant/now)
        start-total (.getTotalThreadAllocatedBytes threads)
        start-caller (.getThreadAllocatedBytes threads caller)
        start-ns (System/nanoTime)
        value (f)
        ns (- (System/nanoTime) start-ns)
        end-caller (.getThreadAllocatedBytes threads caller)
        end-total (.getTotalThreadAllocatedBytes threads)
        t-end (Instant/now)
        end-ids (set (.getAllThreadIds threads))]
    (check! (and (<= 0 start-caller end-caller) (<= 0 start-total end-total))
            "Allocation counters unavailable or nonmonotonic" {})
    {:ns ns :caller-bytes (- end-caller start-caller) :jvm-bytes (- end-total start-total)
     :platform-threads-before (count ids) :platform-threads-after (count end-ids)
     :platform-ids-entered (count (set/difference end-ids ids))
     :platform-ids-left (count (set/difference ids end-ids))
     :window [(str t-start) (str t-end)] :value value}))

(def metrics [:ns :caller-bytes :jvm-bytes])

(defn per-unit [measurement units]
  (into {} (map (fn [key] [key (/ (double (measurement key)) units)])) metrics))

(defn spread [xs]
  (let [xs (vec (sort xs))
        n (count xs)]
    {:min (first xs) :median (/ (+ (xs (quot (dec n) 2)) (xs (quot n 2))) 2.0)
     :max (peek xs)}))

(defn summarize [samples]
  (into {} (map (fn [k] [k (spread (map k samples))])) metrics))

(defn rates
  "Fresh fixtures, equal warmup, alternating first arm. Each factory takes a
   function of the workload step and keeps its fixture open for that call."
  [factories pairs warmup operations]
  (let [trials
        (mapv (fn [pair]
                (mapv (fn [arm]
                        ((factories arm)
                         (fn [step]
                           (dotimes [_ warmup] (step))
                           (let [m (dissoc (measure #(dotimes [_ operations] (step))) :value)]
                             {:arm arm :measurement m :per-op (per-unit m operations)}))))
                      (if (even? pair) [:a :b] [:b :a])))
              (range pairs))
        by-arm (group-by :arm (mapcat identity trials))]
    {:pairs trials
     :spread (update-vals by-arm #(summarize (map :per-op %)))
     :paired-b-minus-a
     (summarize
      (for [pair trials :let [{:keys [a b]} (into {} (map (juxt :arm :per-op)) pair)]]
        (merge-with - b a)))}))

(defn collect! []
  (dotimes [_ 3]
    (System/gc)
    (Thread/sleep 30)))

(defn heap-bytes []
  (.getUsed (.getHeapMemoryUsage (ManagementFactory/getMemoryMXBean))))

(defn heap-gate [samples]
  (let [ys (mapv :heap-bytes samples)
        n (count ys)
        mean-x (/ (dec n) 2.0)
        mean-y (/ (reduce + ys) (double n))
        xs (map #(- % mean-x) (range n))
        slope (/ (reduce + (map #(* %1 (- %2 mean-y)) xs ys))
                 (reduce + (map #(* % %) xs)))
        growth (- (peek ys) (first ys))
        slack (max 1048576 (long (* 0.02 (first ys))))]
    {:pass? (not (and (> slope (* 256 1024)) (> growth slack)))
     :bytes-per-round slope :endpoint-bytes growth :endpoint-limit-bytes slack
     :slope-limit-bytes-per-round (* 256 1024)}))

(defn histogram! [stem boundary]
  (let [server (ManagementFactory/getPlatformMBeanServer)
        command (ObjectName. "com.sun.management:type=DiagnosticCommand")
        file (str stem "-" (name boundary) ".histo")]
    (spit file (.invoke server command "gcClassHistogram"
                        (object-array [(make-array String 0)])
                        (into-array String ["[Ljava.lang.String;"])))
    (.getName (io/file file))))

(defn- histogram-classes [file]
  (with-open [reader (io/reader file)]
    (reduce (fn [classes line]
              (if-let [[_ instances bytes class]
                       (re-matches #"\s*\d+:\s+(\d+)\s+(\d+)\s+(\S+).*" line)]
                (update classes class (fn [[n size]] [(+ (or n 0) (parse-long instances))
                                                     (+ (or size 0) (parse-long bytes))]))
                classes))
            {}
            (line-seq reader))))

(defn histogram-growth [stem files]
  (let [[before after] (mapv #(histogram-classes (io/file (.getParent (io/file stem)) %)) files)]
    (->> (set/union (set (keys before)) (set (keys after)))
         (keep (fn [class]
                 (let [[n0 b0] (get before class [0 0])
                       [n1 b1] (get after class [0 0])]
                   (when (> b1 b0)
                     {:class class :instances (- n1 n0) :bytes (- b1 b0)}))))
         (sort-by (comp - :bytes))
         (take 20)
         vec)))

(defn thread-census
  "Classify thread-container dump IDs against the platform MXBean census.
   Linux task directories include JVM native threads."
  [stem]
  (let [file (io/file (str stem "-threads.json"))
        ^HotSpotDiagnosticMXBean bean
        (ManagementFactory/getPlatformMXBean HotSpotDiagnosticMXBean)
        ids (.getAllThreadIds threads)
        platform (set ids)]
    (try
      (.dumpThreads bean (.getAbsolutePath file) HotSpotDiagnosticMXBean$ThreadDumpFormat/JSON)
      (let [dump (slurp file)
            dump-ids (into #{} (map (comp parse-long second)) (re-seq #"\"tid\"\s*:\s*\"?(\d+)" dump))]
        (check! (contains? dump-ids (.threadId (Thread/currentThread)))
                "HotSpot thread dump format changed" {})
        {:platform (count platform) :os (count (.list (io/file "/proc/self/task")))
         :dump-thread-count (count dump-ids)
         :platform-threads
         (into (sorted-map)
               (for [^ThreadInfo info (.getThreadInfo threads ^longs ids 3) :when info]
                 [(.getThreadId info) {:name (.getThreadName info)
                                      :state (str (.getThreadState info))
                                      :stack (mapv str (.getStackTrace info))}]))
         :virtual-estimate (count (set/difference dump-ids platform))
         :fd-count (count (.list (io/file "/proc/self/fd")))})
      (finally (.delete file)))))

(defn- frame-data [^RecordedFrame frame]
  (let [method (.getMethod frame)]
    [(.getName (.getType method)) (.getName method) (.getLineNumber frame)]))

(defn- stack [^RecordedEvent e]
  (when-let [trace (.getStackTrace e)]
    (mapv frame-data (take 32 (.getFrames trace)))))

(defn- describe
  "Read old-object path fields without JFR's context-dependent pretty printer."
  [value depth]
  (cond
    (nil? value) nil
    (instance? RecordedClass value) (.getName ^RecordedClass value)
    (instance? RecordedThread value) (.getJavaName ^RecordedThread value)
    (instance? RecordedObject value)
    (when (pos? depth)
      (let [^RecordedObject object value]
        (into {}
              (keep (fn [field]
                      (let [k (.getName field)]
                        (when-some [v (describe (.getValue object k) (dec depth))]
                          [(keyword k) v]))))
              (.getFields object))))
    (string? value) (subs value 0 (min 500 (count value)))
    (or (number? value) (boolean? value) (char? value)) value
    :else (str (class value))))

(defn- old-object [^RecordedEvent e]
  (let [^RecordedObject object (.getValue e "object")]
    {:class (some-> (.getClass object "type") .getName)
     :age (str (.getDuration e "objectAge"))
     :referrer (describe (.getValue object "referrer") 12)
     :root (describe (.getValue e "root") 3)
     :stack (stack e)}))

(defn- window-lookup [windows]
  (let [ranges (mapv (fn [[label [start end]]]
                       [label (Instant/parse start) (Instant/parse end)])
                     windows)]
    (fn [^Instant instant]
      (some (fn [[label ^Instant start ^Instant end]]
              (when (and (not (.isBefore instant start)) (not (.isAfter instant end))) label))
            ranges))))

(defn profile-summary [file windows]
  (let [label-at (window-lookup windows)]
    (with-open [reader (RecordingFile. (.toPath (io/file file)))]
      (loop [sites {} old [] old-count 0]
        (if (.hasMoreEvents reader)
          (let [e (.readEvent reader)]
            (case (.getName (.getEventType e))
              "jdk.ObjectAllocationSample"
              (if-let [label (label-at (.getStartTime e))]
                (let [k [(.getName (.getClass e "objectClass")) (stack e)]
                      weight (.getLong e "weight")]
                  (recur (update-in sites [label k]
                                    (fn [[bytes count]] [(+ (or bytes 0) weight) (inc (or count 0))]))
                         old old-count))
                (recur sites old old-count))
              "jdk.OldObjectSample"
              (let [^RecordedObject object (.getValue e "object")
                    class (some-> (.getClass object "type") .getName)
                    relevant? (and class (re-find #"^(dvergr|org.replikativ.spindel|datahike)\." class))]
                (recur sites
                       (if (or (< (count old) 100) (and relevant? (< (count old) 500)))
                         (conj old (old-object e))
                         old)
                       (inc old-count)))
              (recur sites old old-count)))
          {:allocation-sites
           (update-vals sites
                        (fn [entries]
                          (mapv (fn [[[class stack] [bytes count]]]
                                  {:class class :stack stack :weighted-bytes bytes :samples count})
                                (take 12 (sort-by (comp - first val) entries)))))
           :old-object-count old-count :old-objects old})))))

(defn finish-profile! [stem windows]
  (when-let [^Recording recording (some #(when (= "memory" (.getName ^Recording %)) %)
                                       (.getRecordings (FlightRecorder/getFlightRecorder)))]
    (let [file (str stem ".jfr")]
      (with-open [r recording]
        (.dump ^Recording r (.toPath (io/file file))))
      (assoc (try (profile-summary file windows)
                  (catch Exception error {:decode-error (ex-message error)}))
             :file (.getName (io/file file))))))

(defn args [options defaults]
  (let [provided (edn/read-string options)]
    (check! (and (map? provided) (every? #(contains? defaults %) (keys provided)))
            "Unknown harness options" {:options provided :supported (keys defaults)})
    (merge defaults provided)))

(defn write-result! [stem result]
  (spit (str stem ".edn") (with-out-str (pprint/pprint result)))
  (println (str stem ".edn"))
  (flush))
