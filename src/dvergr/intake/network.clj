(ns dvergr.intake.network
  "The way out for programs that have no network.

   A gate is a Unix socket with a proxy of this process behind it. A program that finds
   the socket in its sandbox reaches what the policy of the gate allows, and nothing else,
   since the sandbox has no other way out. A policy is a map, asked again at every
   connection and every few seconds of a long one:

     :packages?  packages of PyPI and npm, by plain requests to the proxy itself. It asks
                 the registries, so programs can only read, and keeps what it got for all
                 (`open-cache`)
     :hosts      names to connect to on port 443, `*.example.com` for all below one,
                 or :any. The proxy passes on what is encrypted, and does not see it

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
           [java.nio.file CopyOption Files StandardCopyOption]
           [java.nio.file.attribute PosixFilePermissions]
           [java.security MessageDigest]
           [java.time Duration]
           [java.util HexFormat]
           [java.util.concurrent.atomic AtomicLong]))

(def port 8899)

(def ^:private here (str "http://127.0.0.1:" port))

(def pypi-index (str here "/-/pypi/simple/"))
(def npm-registry (str here "/"))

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
   {:at "/" :from "https://registry.npmjs.org/" :kind :npm}])

(def ^:private index-ms (* 5 60 1000))
(def ^:private max-file-bytes (* 8 1024 1024 1024))
(def ^:private max-index-bytes (* 256 1024 1024))

(defn open-cache
  "What registries answered, in `:directory`, at most `:bytes` (10 GB). An index is asked for again after
   five minutes, a file never: its name stands for its content."
  [{:keys [directory bytes registries] :or {bytes (* 10 1024 1024 1024) registries registries}}]
  (let [directory (doto (io/file directory) .mkdirs)]
    (doseq [^File f (.listFiles directory) :when (str/ends-with? (.getName f) ".part")] (.delete f))
    {:directory directory :bytes bytes :registries registries :running (atom {})
     :client (-> (HttpClient/newBuilder) (.connectTimeout (Duration/ofSeconds 20)) (.followRedirects HttpClient$Redirect/NORMAL) .build)}))

(def ^:private shared-cache (delay (open-cache {:directory (paths/path "downloads")})))

(defn- wanted
  "What a request for `path` is in the registries: {:url :type :kept? :rewrite}, or nil."
  [{:keys [registries]} path accept]
  (when (and (re-matches #"/[A-Za-z0-9@%._~+!/-]*" path) (not-any? #{"." ".."} (str/split path #"/")))
    (when-let [{:keys [at from kind]} (first (filter #(str/starts-with? path (:at %)) registries))]
      (let [json? (fn [type] (when (str/includes? (str accept) type) type))
            url (str from (subs path (count at)))]
        (case kind
          :file {:url url :type "application/octet-stream" :kept? true}
          :index {:url url :type (or (json? "application/vnd.pypi.simple.v1+json") "text/html")
                  :rewrite (let [files (first (filter #(= :file (:kind %)) registries))]
                             #(str/replace % (:from files) (:at files)))}
          ;; npm knows that addresses of its registry mean the one that it has
          :npm (if (str/includes? path "/-/")
                 {:url url :type "application/octet-stream" :kept? (str/ends-with? path ".tgz")}
                 {:url url :type (or (json? "application/vnd.npm.install-v1+json") "application/json")}))))))

(defn- make-room! [{:keys [^File directory bytes]}]
  (let [files (sort-by second (for [^File f (.listFiles directory) :when (not (str/ends-with? (.getName f) ".part"))]
                                [f (.lastModified f) (.length f)]))]
    (loop [[[^File f _ size] & more] files total (reduce + (map peek files))]
      (when (and f (< bytes total))
        (.delete f)
        (recur more (- total size))))))

(defn- download!
  "Fetch `wanted` into `file`. `d` is what others see of it meanwhile: `:head`, a promise of
   the {:status :length}, the `:part` that grows, and `:end`, a promise of :done or :failed."
  [{:keys [^HttpClient client] :as cache} {:keys [url type rewrite]} ^File file {:keys [head ^File part end]}]
  (try
    (let [request (-> (HttpRequest/newBuilder (URI. url)) (.header "Accept" type) (.header "User-Agent" "dvergr") (.timeout (Duration/ofSeconds 60)) .build)
          ^HttpResponse response (.send client request (HttpResponse$BodyHandlers/ofInputStream))
          status (.statusCode response)
          length (.orElse (.firstValueAsLong (.headers response) "content-length") -1)
          limit (if rewrite max-index-bytes max-file-bytes)]
      (with-open [in ^InputStream (.body response)]
        (if (not= 200 status)
          (do (deliver head {:status (if (= 404 status) 404 502)}) (deliver end :failed))
          (do
            (with-open [out (io/output-stream part)]
              ;; whoever hears of it opens the part, which exists from here on
              (when-not rewrite (deliver head {:status 200 :length length}))
              (let [buffer (byte-array 65536) text (when rewrite (ByteArrayOutputStream.))
                    ^OutputStream to (or text out)]
                (loop [total 0]
                  (let [n (.read in buffer)]
                    (when (pos? n)
                      (when (< limit (+ total n)) (throw (IOException. "This is larger than anything that is kept")))
                      (.write to buffer 0 n)
                      (when-not text (.flush out))
                      (recur (+ total n)))))
                (when text (.write out (.getBytes ^String (rewrite (.toString ^ByteArrayOutputStream text "UTF-8")) "UTF-8")))))
            (when (and (not rewrite) (<= 0 length) (not= length (.length part)))
              (throw (IOException. "The registry did not send all of it")))
            (Files/move (.toPath part) (.toPath file) (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING]))
            (when rewrite (deliver head {:status 200 :length (.length file)}))
            (deliver end :done)
            (make-room! cache)))))
    (catch Exception e
      (log/warn ::registry {:url url :error (or (ex-message e) (str (class e)))})
      (deliver head {:status 502})
      (deliver end :failed))
    (finally (.delete part))))

(defn- find!
  "An open file of what is `wanted` and what is known of it, see `download!`. One download serves everybody who
   asks meanwhile."
  [{:keys [^File directory running] :as cache} {:keys [url type kept?] :as wanted}]
  (let [k (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") (.getBytes (str type " " url) "UTF-8")))
        file (io/file directory k)
        kept (fn [] (when (and (.exists file) (or kept? (< (- (System/currentTimeMillis) (.lastModified file)) (long index-ms))))
                      (try (let [open (RandomAccessFile. file "r")]
                             (when kept? (.setLastModified file (System/currentTimeMillis)))
                             {:open open :status 200 :length (.length open)})
                           (catch java.io.FileNotFoundException _))))]
    (or (kept)
        (let [mine {:head (promise) :end (promise) :part (io/file directory (str (random-uuid) ".part"))}
              found (get (swap! running #(if (get % k) % (assoc % k mine))) k)]
          (when (identical? mine found)
            (Thread/startVirtualThread #(try (download! cache wanted file mine) (finally (swap! running dissoc k)))))
          (let [{:keys [status] :as head} (deref (:head found) 90000 {:status 504})]
            (if (not= 200 status)
              head
              ;; it has the name `part` until it is complete
              (if-let [open (try (RandomAccessFile. ^File (:part found) "r") (catch java.io.FileNotFoundException _))]
                (assoc head :open open :end (:end found))
                (or (kept) {:status 502}))))))))

(defn- follow!
  "Write to `out` what is in the open file, and what still comes until `end`. Whether that was all."
  [^RandomAccessFile open end ^OutputStream out]
  (let [buffer (byte-array 65536)]
    (loop []
      (let [ended (if end (deref end 0 nil) :done) n (.read open buffer)]
        (cond (pos? n) (do (.write out buffer 0 n) (recur))
              ended (= :done ended)
              :else (do (Thread/sleep 20) (recur)))))))

;; ---------------------------------------------------------------------------
;; The proxy

(def ^:private max-connections 128)
(def ^:private look-again-ms 3000)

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
  "Pass on what `in` has to `out` while that is `allowed?`."
  [^InputStream in ^OutputStream out ^AtomicLong left allowed?]
  (let [buffer (byte-array 65536)]
    (loop [asked (System/currentTimeMillis)]
      (let [n (.read in buffer) now (System/currentTimeMillis) again? (< look-again-ms (- now asked))]
        (when (and (pos? n) (<= 0 (.addAndGet left (- n))) (or (not again?) (allowed?)))
          (.write out buffer 0 n)
          (.flush out)
          (recur (if again? now asked)))))))

(defn- tunnel! [{:keys [policy left]} ^InputStream in ^OutputStream out host]
  (let [allowed? #(names? (:hosts (policy)) host)
        addresses (when (allowed?) (resolve-host host))
        address (first (filter public? addresses))]
    (cond
      (nil? addresses) (refuse! out (str "Programs here may not connect to " host))
      (empty? addresses) (answer! out (str "502 There is no " host) {"Connection" "close" "Content-Length" 0} "")
      (nil? address) (refuse! out (str host " is not on the public internet"))
      :else
      (with-open [socket (Socket.)]
        ;; the address that was checked: the name may lead elsewhere the next time
        (if-not (try (.connect socket (InetSocketAddress. ^InetAddress address 443) 20000) true (catch IOException _ false))
          (answer! out (str "504 " host " does not answer") {"Connection" "close" "Content-Length" 0} "")
          (do
            (answer! out "200 Connection established" {} "")
            (let [up (Thread/startVirtualThread
                      #(try (pump in (.getOutputStream socket) left allowed?)
                            (.shutdownOutput socket)
                            (catch IOException _)))]
              (try (pump (.getInputStream socket) out left allowed?)
                   (finally (.close socket) (.interrupt up))))))))))

(defn- package! [{:keys [policy cache]} ^OutputStream out method path headers]
  (let [cache (if (delay? cache) @cache cache)
        wanted (when (#{"GET" "HEAD"} method) (wanted cache path (get headers "accept")))]
    (cond
      (not (:packages? (policy))) (refuse! out "Programs here may not get packages")
      (nil? wanted) (answer! out "404 Not Found" {"Connection" "close" "Content-Length" 0} "")
      :else
      (let [{:keys [status length ^RandomAccessFile open end]} (find! cache wanted)]
        (if (not= 200 status)
          (answer! out (case (int status) 404 "404 Not Found" 504 "504 The registry does not answer" "502 The registry did not give this")
                   {"Connection" "close" "Content-Length" 0} "")
          (with-open [open open]
            (answer! out "200 OK" (cond-> {"Connection" "close" "Content-Type" (:type wanted)} (<= 0 length) (assoc "Content-Length" length)) "")
            (when-not (= "HEAD" method) (follow! open end out))))))))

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
   `:limit` bounds the bytes that go through its connections, `:cache` is another than that of this process.
   Returns a function that closes it, with all connections."
  [{:keys [socket policy cache limit] :or {cache shared-cache limit Long/MAX_VALUE}}]
  (let [file (io/file socket) connections (atom #{}) server (ServerSocketChannel/open StandardProtocolFamily/UNIX)
        gate {:policy #(try (policy) (catch Exception e (log/warn ::policy {:error (ex-message e)}) nil)) :cache cache :left (AtomicLong. limit)}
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
               (if (<= max-connections (count (swap! connections conj channel)))
                 (do (close! channel) (swap! connections disj channel))
                 (Thread/startVirtualThread
                  (fn [] (try (serve! gate channel)
                              (catch IOException _)
                              (catch Exception e (log/warn ::connection {:error (or (ex-message e) (str (class e)))}))
                              (finally (close! channel) (swap! connections disj channel))))))))
           (catch IOException _)))
    (fn []
      (close! server)
      (run! close! @connections)
      (Files/deleteIfExists (.toPath file))
      nil)))
