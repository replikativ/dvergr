(ns dvergr.intake.network
  "The way out for programs that have no network.

   A gate is a Unix socket with a proxy of this process behind it. A program that finds
   the socket in its sandbox reaches what the policy of the gate allows, and nothing else,
   since the sandbox has no other way out. A policy is a map, asked again at every
   connection, and when something passes a long one after a few seconds:

     :packages?  packages of PyPI, npm, Maven Central and Clojars, by plain requests to the proxy itself. It asks
                 the registries, so programs can only read, and keeps what it got for all
                 (`open-cache`)
     :hosts      names to connect to on port 443, `*.example.com` for all below one,
                 or :any. The proxy passes on whatever the program sends, and does not look at it

   Whatever the policy, a gate never leads to this computer, to private networks or to the
   services of a cloud for its machines: names are resolved here and the addresses checked.

   Programs know proxies by an address with a port, so a small program beside them passes
   on what arrives at `port` (`dvergr/packages/forward.py`), and `environment` tells them."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [dvergr.substrate.paths :as paths]
            [replikativ.logging :as log])
  (:import [java.io ByteArrayOutputStream Closeable File IOException InputStream OutputStream RandomAccessFile]
           [java.net Inet4Address InetAddress InetSocketAddress NetworkInterface Socket StandardProtocolFamily URI
            UnixDomainSocketAddress UnknownHostException]
           [java.net.http HttpClient HttpClient$Redirect HttpRequest HttpResponse HttpResponse$BodyHandlers]
           [java.nio.channels Channels ServerSocketChannel SocketChannel]
           [java.nio.file CopyOption Files LinkOption StandardCopyOption]
           [java.nio.file.attribute BasicFileAttributes PosixFilePermissions]
           [java.security MessageDigest]
           [java.time Duration]
           [java.util HexFormat]
           [java.util.concurrent Semaphore TimeUnit]
           [java.util.concurrent.atomic AtomicLong]))

(def port 8899)

(def ^:private here (str "http://127.0.0.1:" port))

(def pypi-index (str here "/-/pypi/simple/"))
(def npm-registry (str here "/"))
(def maven-repositories
  "Mirrors for the `settings.xml` of Maven, which Clojure reads too, by the id of what they stand for. Java does not
   look at the variables of `environment`, and Clojure needs CLOJURE_CLI_ALLOW_HTTP_REPO for them."
  {"central" (str here "/-/maven/central/") "clojars" (str here "/-/maven/clojars/")})

(def environment
  "Variables with which programs find the proxy, and package managers the registries."
  (let [direct "localhost,127.0.0.1,::1"]
    {"HTTPS_PROXY" here "https_proxy" here "HTTP_PROXY" here "http_proxy" here "NO_PROXY" direct "no_proxy" direct
     "NODE_USE_ENV_PROXY" "1"
     "PIP_INDEX_URL" pypi-index "PIP_DISABLE_PIP_VERSION_CHECK" "1" "PIP_ROOT_USER_ACTION" "ignore" "UV_DEFAULT_INDEX" pypi-index
     "npm_config_registry" npm-registry}))

;; ---------------------------------------------------------------------------
;; Addresses

(defn- within? [^bytes address [network bits]]
  (let [n (.getAddress (InetAddress/getByName network))]
    (and (= (alength n) (alength address))
         (every? (fn [i] (= (bit-test (aget address (quot i 8)) (- 7 (rem i 8)))
                            (bit-test (aget n (quot i 8)) (- 7 (rem i 8)))))
                 (range bits)))))

(def ^:private not-public
  "Besides what InetAddress knows: https://www.iana.org/assignments/iana-ipv4-special-registry and
   the same for IPv6, and 168.63.129.16, with which Azure talks to its machines."
  [["0.0.0.0" 8] ["100.64.0.0" 10] ["192.0.0.0" 24] ["192.0.2.0" 24] ["192.88.99.0" 24] ["198.18.0.0" 15] ["198.51.100.0" 24]
   ["203.0.113.0" 24] ["240.0.0.0" 4] ["168.63.129.16" 32]
   ["2001::" 23] ["2001:db8::" 32] ["2002::" 16] ["3fff::" 20]])

(defn public?
  "Whether `address` is one of the internet, and not this computer's own."
  [^InetAddress address]
  (let [bs (.getAddress address)]
    (not (or (.isAnyLocalAddress address) (.isLoopbackAddress address) (.isLinkLocalAddress address)
             (.isSiteLocalAddress address) (.isMulticastAddress address)
             ;; all others of IPv6 are private, or lead to an address of IPv4
             (not (or (instance? Inet4Address address) (within? bs ["2000::" 3])))
             (some #(within? bs %) not-public)
             (some? (NetworkInterface/getByInetAddress address))))))

(defn- resolve-host [^String host] (try (vec (InetAddress/getAllByName host)) (catch UnknownHostException _ [])))

(defn- names? [hosts ^String host]
  (or (= :any hosts)
      (some (fn [h] (if (str/starts-with? h "*.") (str/ends-with? host (subs h 1)) (= h host))) hosts)))

;; ---------------------------------------------------------------------------
;; Packages, kept once for everybody. Only this process writes them, with what the registries
;; answered to it.

(def ^:private registries
  [{:at "/-/pypi/simple/" :from "https://pypi.org/simple/" :kind :index}
   {:at "/-/pypi/files/" :from "https://files.pythonhosted.org/" :kind :file}
   {:at "/-/maven/central/" :from "https://repo1.maven.org/maven2/" :kind :maven}
   {:at "/-/maven/clojars/" :from "https://repo.clojars.org/" :kind :maven}
   {:at "/" :from "https://registry.npmjs.org/" :kind :npm}])

(def ^:private look-again-ms 3000)
(def ^:private index-ms (* 5 60 1000))
(def ^:private max-file-bytes (* 4 1024 1024 1024))
(def ^:private max-rewrite-bytes (* 32 1024 1024))
(def ^:private abandoned-ms 10000)
(def ^:private stalled-ms 60000)
(def ^:private head-ms 90000)

(defn open-cache
  "What registries answered, in `:directory`, at most `:bytes` (10 GB) and as much again of what comes in or is read. An
   index is asked for again after five minutes, a file never: its name stands for its content."
  [{:keys [directory bytes registries] :or {bytes (* 10 1024 1024 1024) registries registries}}]
  (let [directory (doto (io/file directory) .mkdirs)]
    (doseq [^File f (.listFiles directory) :when (str/ends-with? (.getName f) ".part")] (.delete f))
    {:directory directory :bytes bytes :registries registries :running (atom {})
     ;; bytes that come in now or are read, readers of kept files, and how many come in at once: those
     ;; that are rewritten are in memory
     :coming (AtomicLong.) :uses (atom {}) :downloads (Semaphore. 32 true) :rewrites (Semaphore. 4 true)
     :client (-> (HttpClient/newBuilder) (.connectTimeout (Duration/ofSeconds 20)) (.followRedirects HttpClient$Redirect/NEVER) .build)}))

(def ^:private shared-cache (delay (open-cache {:directory (paths/path "downloads")})))

(def ^:private package-paths
  "What programs may ask a registry for, below its place: no lists of everything, and nothing but packages."
  {:index #"[A-Za-z0-9._-]+/?"
   :file #"packages/[A-Za-z0-9%._~+!/-]+"
   :maven #"([A-Za-z0-9_][A-Za-z0-9._+-]*/){2,}[A-Za-z0-9_][A-Za-z0-9._+-]*\.[A-Za-z0-9.]+"
   :npm #"(@[A-Za-z0-9._~-]+(/|%2[fF]))?[A-Za-z0-9_~][A-Za-z0-9._~-]*(/-/[A-Za-z0-9%._~+-]+\.tgz|/[A-Za-z0-9._~+-]+)?"})

(defn- wanted
  "What a request for `path` is in the registries: {:url :type :kept? :rewrite}, or nil."
  [{:keys [registries]} path accept]
  (when-let [{:keys [at from kind]} (first (filter #(str/starts-with? path (:at %)) registries))]
    (let [below (subs path (count at)) url (str from below)
          json? (fn [type] (when (str/includes? (str accept) type) type))]
      (when (and (re-matches (package-paths kind) below)
                 (not-any? #{"." ".."} (str/split (str/replace below #"(?i)%2e" ".") #"/|%2[fF]")))
        (case kind
          :file {:url url :type "application/octet-stream" :kept? true}
          :index {:url url :type (or (json? "application/vnd.pypi.simple.v1+json") "text/html")
                  :rewrite (let [files (first (filter #(= :file (:kind %)) registries))]
                             #(str/replace % (:from files) (:at files)))}
          ;; a release never changes, what lists or replaces releases does
          :maven {:url url :type "application/octet-stream" :kept? (not (re-find #"maven-metadata|-SNAPSHOT" below))}
          ;; npm knows that addresses of its registry mean the one that it has
          :npm (if (str/includes? below "/-/")
                 {:url url :type "application/octet-stream" :kept? true}
                 {:url url :type (or (json? "application/vnd.npm.install-v1+json") "application/json")}))))))

(defn- make-room! [{:keys [^File directory bytes]}]
  (locking directory
    (let [files (sort-by second (for [^File f (.listFiles directory) :when (not (str/ends-with? (.getName f) ".part"))]
                                  [f (.lastModified f) (.length f)]))]
      (loop [[[^File f _ size] & more] files total (reduce + (map peek files))]
        (when (and f (< bytes total))
          (recur more (if (.delete f) (- total size) total)))))))

(defn- get!
  "The answer to a request for `url`. It is led elsewhere only within the registries."
  ^HttpResponse [{:keys [^HttpClient client registries]} url type]
  (loop [url url n 0]
    (let [request (-> (HttpRequest/newBuilder (URI. url)) (.header "Accept" type) (.header "User-Agent" "dvergr") (.timeout (Duration/ofSeconds 60)) .build)
          ^HttpResponse response (.send client request (HttpResponse$BodyHandlers/ofInputStream))
          to (when (#{301 302 303 307 308} (.statusCode response))
               (when-let [^String location (.orElse (.firstValue (.headers response) "location") nil)] (str (.resolve (URI. url) location))))]
      (if-not to
        response
        (do (.close ^InputStream (.body response))
            (when-not (and (< n 3) (some #(str/starts-with? to (:from %)) registries))
              (throw (IOException. (str "The registry leads to " to))))
            (recur to (inc n)))))))

(defn- watch!
  "Close `c` when nothing passed for a minute since `heard`, or it was not `wanted?` for a while: reading and
   writing have no end of their own. Returns a function that ends the watch and answers why it closed `c`, or nil."
  [^Closeable c ^AtomicLong heard wanted?]
  (let [over (promise) why (promise)]
    (Thread/startVirtualThread
     #(loop [wanted (System/currentTimeMillis)]
        (when (= :watch (deref over 200 :watch))
          (let [now (System/currentTimeMillis) wanted (if (wanted?) now wanted)]
            (if-let [reason (cond (< stalled-ms (- now (.get heard))) "Nothing came for too long"
                                  (< abandoned-ms (- now wanted)) "Nobody waits for this any more")]
              (do (deliver why reason) (try (.close c) (catch IOException _)))
              (recur wanted))))))
    (fn [] (deliver over true) (deref why 0 nil))))

(defn- receive!
  "Write `in` to `out`, up to `limit` bytes, as long as there is room. What it takes of that is added to `taken`
   too, for the caller to give back."
  [{:keys [^AtomicLong coming bytes]} ^InputStream in ^OutputStream out limit ^AtomicLong taken readers]
  (let [buffer (byte-array 65536) heard (AtomicLong. (System/currentTimeMillis)) unwatch! (watch! in heard #(pos? @readers))]
    (try
      (loop [total 0]
        (let [n (.read in buffer)]
          (if-not (pos? n)
            total
            (let [total (+ total n)]
              (.set heard (System/currentTimeMillis))
              (.addAndGet taken n)
              (when (< bytes (.addAndGet coming n)) (throw (IOException. "Too much is coming in")))
              (when (< limit total) (throw (IOException. "This is larger than anything that is kept")))
              (.write out buffer 0 n)
              (recur total)))))
      ;; a body that was closed may look like one that ended
      (finally (when-let [why (unwatch!)] (throw (IOException. ^String why)))))))

(defn- download!
  "Fetch `wanted` into `file`. `d` is what others see of it meanwhile: `:head`, a promise of
   the {:status :length}, the `:part` that grows, `:end`, a promise of :done or :failed, and how many `:readers`
   there are. Both promises are kept whatever happens. `:taken` is what it counts for, until `:release!` was
   called by the download and by everybody who has the part open."
  [cache {:keys [url type rewrite]} ^File file {:keys [head ^File part end readers taken]}]
  (try
    (let [response (get! cache url type)
          status (.statusCode response)
          length (.orElse (.firstValueAsLong (.headers response) "content-length") -1)]
      (with-open [in ^InputStream (.body response)]
        (if (not= 200 status)
          (deliver head {:status (if (= 404 status) 404 502)})
          (do
            (with-open [out (java.io.FileOutputStream. part)]
                ;; whoever hears of it opens the part, which exists from here on. Without a length nobody
                ;; could tell the end from a failure, so they hear of it when it is there
              (when (and (not rewrite) (<= 0 length)) (deliver head {:status 200 :length length}))
              (let [text (when rewrite (ByteArrayOutputStream.))
                    size (receive! cache in (or text out) (if rewrite max-rewrite-bytes max-file-bytes) taken readers)]
                (when (and (<= 0 length) (not= length size))
                  (throw (IOException. "The registry did not send all of it")))
                (when text (.write out (.getBytes ^String (rewrite (.toString ^ByteArrayOutputStream text "UTF-8")) "UTF-8")))))
            (locking (:directory cache)
              (Files/move (.toPath part) (.toPath file) (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING])))
            (deliver head {:status 200 :length (.length file)})
            (deliver end :done)
            (make-room! cache)))))
    (catch Exception e
      (log/warn ::registry {:url url :error (or (ex-message e) (str (class e)))}))
    (finally
      (deliver head {:status 502})
      (deliver end :failed)
      (.delete part))))

(defn- limited
  "Call `f` with a permit once there is one, unless nobody is `wanted?` by then."
  [^Semaphore permits wanted? f]
  (loop []
    (when (wanted?)
      (if (.tryAcquire permits 200 TimeUnit/MILLISECONDS)
        (try (when (wanted?) (f)) (finally (.release permits)))
        (recur)))))

(defn- use-file!
  "Open what is kept as `file`. While somebody reads it, it counts as in use, once for all: a file that is
   deleted meanwhile takes its room until the last one has closed it."
  [{:keys [^File directory ^AtomicLong coming uses]} ^File file]
  (locking directory
    (let [open (RandomAccessFile. file "r") size (.length open)
          id (.fileKey (Files/readAttributes (.toPath file) BasicFileAttributes ^"[Ljava.nio.file.LinkOption;" (make-array LinkOption 0)))]
      (when (= 1 (get (swap! uses update id (fnil inc 0)) id)) (.addAndGet coming size))
      {:open open :status 200 :length size
       :done! #(locking directory
                 (when (zero? (get (swap! uses update id dec) id))
                   (swap! uses dissoc id)
                   (.addAndGet coming (- size))))})))

(defn- find!
  "An open file of what is `wanted` and what is known of it, see `download!`. One download serves everybody who
   asks meanwhile, while it is `allowed?`. `:done!` says that the caller waits for no more of it."
  [{:keys [^File directory running downloads rewrites ^AtomicLong coming] :as cache} {:keys [url type kept? rewrite] :as wanted} allowed?]
  (let [k (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") (.getBytes (str type " " url) "UTF-8")))
        file (io/file directory k)
        there? (fn [] (and (.exists file) (or kept? (< (- (System/currentTimeMillis) (.lastModified file)) (long index-ms)))))
        kept (fn [] (when (there?)
                      (try (let [found (use-file! cache file)]
                             (when kept? (.setLastModified file (System/currentTimeMillis)))
                             found)
                           (catch java.io.FileNotFoundException _) (catch java.nio.file.NoSuchFileException _))))]
    (or (kept)
        (let [holders (atom 1) taken (AtomicLong.)
              mine {:head (promise) :end (promise) :readers (atom 1) :part (io/file directory (str (random-uuid) ".part"))
                    :taken taken :holders holders
                    :release! #(when (zero? (swap! holders dec)) (.addAndGet coming (- (.get taken))))}
              {:keys [readers release!] :as found} (get (swap! running #(if (get % k) % (assoc % k mine))) k)
              done! #(swap! readers dec)]
          (when-not (identical? mine found) (swap! readers inc))
          (when (identical? mine found)
            (Thread/startVirtualThread
             #(try
                ;; another may have ended between the look at the files and here
                (if (there?)
                  (do (deliver (:head mine) {:status 200 :length (.length file)}) (deliver (:end mine) :done))
                  (limited (if rewrite rewrites downloads) (fn [] (pos? @readers)) (fn [] (download! cache wanted file mine))))
                (finally (swap! running dissoc k)
                         ;; for one that never began
                         (deliver (:head mine) {:status 504}) (deliver (:end mine) :failed)
                         ((:release! mine))))))
          (let [{:keys [status] :as head} (let [until (+ (System/currentTimeMillis) (long head-ms))]
                                            (loop []
                                              (or (deref (:head found) 500 nil)
                                                  (if (and (< (System/currentTimeMillis) until) (allowed?)) (recur) {:status 504}))))
                ;; it has the name `part` until it is complete
                held? (and (= 200 status) (pos? (first (swap-vals! (:holders found) #(if (pos? %) (inc %) %)))))
                open (when held? (try (RandomAccessFile. ^File (:part found) "r") (catch java.io.FileNotFoundException _ (release!) nil)))]
            (if open
              (assoc head :open open :end (:end found) :done! #(do (done!) (release!)))
              (do (done!)
                  (if (= 200 status) (or (kept) {:status 502}) head))))))))

(defn- allowance
  "A function that takes `n` bytes from `left` and says whether they may pass, asking `allowed?` every few seconds."
  [^AtomicLong left allowed?]
  (let [asked (volatile! (System/currentTimeMillis))]
    (fn [n]
      (and (<= 0 (.addAndGet left (- (long n))))
           (let [now (System/currentTimeMillis)]
             (or (< (- now (long @asked)) (long look-again-ms))
                 (when (allowed?) (vreset! asked now) true)))))))

(defn- follow!
  "Write to `out` what is in the open file, and what still comes until `end`, while it `passes?`. Closes `out` when its
   reader takes nothing for a minute."
  [^RandomAccessFile open end ^OutputStream out passes?]
  (let [buffer (byte-array 65536) heard (AtomicLong.) unwatch! (do (.set heard (System/currentTimeMillis)) (watch! out heard (constantly true)))]
    (try
      (loop []
        (.set heard (System/currentTimeMillis))
        (let [ended (if end (deref end 0 nil) :done) n (.read open buffer)]
          (cond (pos? n) (when (passes? n) (.write out buffer 0 n) (recur))
                (nil? ended) (when (passes? 0) (Thread/sleep 20) (recur)))))
      (finally (unwatch!)))))

(defn- share!
  "Call `f` when the gate may have `length` more bytes of the cache open, else `full`. One file it may always
   have, and of more at most half of the cache, so that it cannot keep others from it."
  [^AtomicLong holding cache length f full]
  (try
    (let [all (.addAndGet holding (long length))]
      (if (or (= all length) (<= all (quot (long (:bytes cache)) 2))) (f) (full)))
    (finally (.addAndGet holding (- (long length))))))

;; ---------------------------------------------------------------------------
;; The proxy

(def ^:private max-connections 128)
(def ^:private silent-ms (* 10 60 1000))

(defn- request
  "[method target headers] of an HTTP request, read up to the empty line after its headers."
  [^InputStream in]
  (loop [text (StringBuilder.)]
    (let [c (.read in)]
      (when-not (or (neg? c) (< 16384 (.length text)))
        (.append text (char c))
        (if-not (and (= 10 c) (str/ends-with? (.substring text (max 0 (- (.length text) 4))) "\r\n\r\n"))
          (recur text)
          (let [[line & more] (str/split-lines (str text))]
            (when-let [[_ method target] (re-matches #"([A-Z]+) (\S+) HTTP/1\.[01]" line)]
              [method target (into {} (keep #(let [[k v] (str/split % #":\s*" 2)] (when v [(str/lower-case k) v]))) more)])))))))

(defn- answer! [^OutputStream out status headers ^String text]
  (.write out (.getBytes (str "HTTP/1.1 " status "\r\n" (apply str (map (fn [[k v]] (str k ": " v "\r\n")) headers)) "\r\n" text) "UTF-8"))
  (.flush out))

(defn- refuse! [out reason]
  (answer! out (str "403 " reason) {"Connection" "close" "Content-Type" "text/plain" "Content-Length" (inc (count reason))} (str reason "\n")))

(defn- pump
  "Pass on what `in` has to `out` while it `passes?`."
  [^InputStream in ^OutputStream out passes?]
  (let [buffer (byte-array 65536)]
    (loop []
      (let [n (.read in buffer)]
        (if (neg? n)
          :end
          (when (passes? n)
            (.write out buffer 0 n)
            (.flush out)
            (recur)))))))

(defn- counted
  "`passes?`, which tells `passed` how many bytes go in this `direction`."
  [passes? passed direction]
  (fn [n] (when (passes? n) (when passed (passed direction n)) true)))

(defn- tunnel! [{:keys [policy left passed track! forget!]} ^InputStream in ^OutputStream out host]
  (let [allowed? #(names? (:hosts (policy)) host)
        addresses (when (allowed?) (resolve-host host))
        address (first (filter public? addresses))]
    (cond
      (nil? addresses) (refuse! out (str "Programs here may not connect to " host))
      (empty? addresses) (answer! out (str "502 There is no " host) {"Connection" "close" "Content-Length" 0} "")
      (nil? address) (refuse! out (str host " is not on the public internet"))
      :else
      (with-open [socket (Socket.)]
        (when (track! socket)
          (try
            (.setSoTimeout socket silent-ms)
            ;; the address that was checked: the name may lead elsewhere the next time
            (if-not (try (.connect socket (InetSocketAddress. ^InetAddress address 443) 20000) true (catch IOException _ false))
              (answer! out (str "504 " host " does not answer") {"Connection" "close" "Content-Length" 0} "")
              (do
                (answer! out "200 Connection established" {} "")
                (Thread/startVirtualThread
                 ;; the end of what the program says is passed on, anything else ends the connection
                 #(if (= :end (try (pump in (.getOutputStream socket) (counted (allowance left allowed?) passed :sent)) (catch IOException _)))
                    (try (.shutdownOutput socket) (catch IOException _))
                    (.close socket)))
                (pump (.getInputStream socket) out (counted (allowance left allowed?) passed :received))))
            (finally (forget! socket))))))))

(defn- package! [{:keys [policy cache left holding]} ^OutputStream out method path headers]
  (let [cache (if (delay? cache) @cache cache)
        wanted (when (#{"GET" "HEAD"} method) (wanted cache path (get headers "accept")))]
    (cond
      (not (:packages? (policy))) (refuse! out "Programs here may not get packages")
      (nil? wanted) (answer! out "404 Not Found" {"Connection" "close" "Content-Length" 0} "")
      :else
      (let [{:keys [status length ^RandomAccessFile open end done!]} (find! cache wanted #(:packages? (policy)))]
        (if (not= 200 status)
          (answer! out (case (int status) 404 "404 Not Found" 504 "504 The registry does not answer" "502 The registry did not give this")
                   {"Connection" "close" "Content-Length" 0} "")
          (try
            (with-open [open open]
              ;; that may have taken a while
              (if-not (:packages? (policy))
                (refuse! out "Programs here may not get packages")
                (share! holding cache length
                        (fn [] (answer! out "200 OK" {"Connection" "close" "Content-Type" (:type wanted) "Content-Length" length} "")
                          (when-not (= "HEAD" method) (follow! open end out (allowance left #(:packages? (policy))))))
                        (fn [] (answer! out "503 Too much at a time" {"Connection" "close" "Retry-After" 5 "Content-Length" 0} "")))))
            (finally (done!))))))))

(defn- serve! [gate ^SocketChannel channel]
  (let [in (Channels/newInputStream channel) out (Channels/newOutputStream channel)
        [method target headers] (request in)
        ;; some ask a proxy for the proxy's own address
        target (cond-> target (some-> target (str/starts-with? npm-registry)) (subs (count here)))
        [_ host] (when (= "CONNECT" method) (re-matches #"([A-Za-z0-9.-]{1,253}):443" target))]
    (cond
      (nil? method) nil
      host (tunnel! gate in out (str/replace (str/lower-case host) #"\.$" ""))
      (= "CONNECT" method) (refuse! out "Programs here connect to names and port 443 only")
      (str/starts-with? target "/") (package! gate out method target headers)
      :else (refuse! out "Programs here use https only"))
    (.flush out)))

(defn open!
  "Open a gate at the Unix socket `:socket`, whose directory exists. `:policy` is a function of no arguments.
   `:limit` bounds the bytes that go through it, `:cache` is another than that of this process.
   `:passed` is called with :sent or :received and a number of bytes when a program exchanges them with one
   of the `:hosts`, from any thread. Packages are not told: one download serves all.
   Returns a function that closes it, with all connections."
  [{:keys [socket policy cache limit passed] :or {cache shared-cache limit Long/MAX_VALUE}}]
  (let [file (io/file socket) connections (atom #{}) server (ServerSocketChannel/open StandardProtocolFamily/UNIX)
        closed? (atom false)
        ;; whichever comes second, this or the end of the gate, closes it
        track! (fn [c] (swap! connections conj c) (if @closed? (do (.close ^Closeable c) nil) c))
        forget! #(swap! connections disj %)
        gate {:track! track! :forget! forget! :passed passed
              :policy #(try (when-not @closed? (policy)) (catch Exception e (log/warn ::policy {:error (ex-message e)}) nil)) :cache cache :left (AtomicLong. limit) :holding (AtomicLong.)}
        close! (fn [^Closeable c] (try (.close c) (catch IOException _)))]
    (try
      (Files/deleteIfExists (.toPath file))
      (.bind server (UnixDomainSocketAddress/of (.toPath file)))
      ;; who may use it is a matter of who sees its directory
      (Files/setPosixFilePermissions (.toPath file) (PosixFilePermissions/fromString "rw-rw-rw-"))
      (catch Throwable t (close! server) (throw t)))
    (Thread/startVirtualThread
     #(try (while true
             (let [channel (.accept server)]
               (if (or (<= max-connections (count @connections)) (nil? (track! channel)))
                 (close! channel)
                 (Thread/startVirtualThread
                  (fn [] (try (serve! gate channel)
                              (catch IOException _)
                              (catch Exception e (log/warn ::connection {:error (or (ex-message e) (str (class e)))}))
                              (finally (close! channel) (forget! channel))))))))
           (catch IOException _)))
    (fn []
      (reset! closed? true)
      (close! server)
      (run! close! @connections)
      (Files/deleteIfExists (.toPath file))
      nil)))
