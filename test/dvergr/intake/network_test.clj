(ns dvergr.intake.network-test
  "Gates against a registry of this test, without the internet."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.intake.network :as network])
  (:import [com.sun.net.httpserver HttpExchange HttpHandler HttpServer]
           [java.io ByteArrayOutputStream File InputStream]
           [java.net InetAddress InetSocketAddress NetworkInterface StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio.channels Channels SocketChannel]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.util.concurrent Executors]))

(defn- raw
  "All that the gate at `file` answers to `request`."
  [file request]
  (with-open [channel (SocketChannel/open StandardProtocolFamily/UNIX)]
    (.connect channel (UnixDomainSocketAddress/of (.toPath (io/file file))))
    (doto (Channels/newOutputStream channel) (.write (.getBytes ^String request "UTF-8")) .flush)
    (let [out (ByteArrayOutputStream.)]
      (io/copy (Channels/newInputStream channel) out)
      (.toString out "ISO-8859-1"))))

(defn- ask
  "[status line, body]"
  [file request]
  (let [[head body] (str/split (raw file request) #"\r\n\r\n" 2)]
    [(first (str/split-lines head)) body]))

(defn- get! [file path & [accept]]
  (ask file (str "GET " path " HTTP/1.1\r\nHost: x\r\n" (when accept (str "Accept: " accept "\r\n")) "\r\n")))

(defn- with-gate
  "Call `f` with the socket of a gate, an atom with its policy, one with the requests that its registry got, and one
   with what that answers, {path bytes-or-function}."
  [f]
  (let [directory (.toFile (Files/createTempDirectory "gate" (make-array FileAttribute 0)))
        asked (atom []) content (atom {}) policy (atom {})
        server (HttpServer/create (InetSocketAddress. (InetAddress/getLoopbackAddress) 0) 0)
        base (str "http://127.0.0.1:" (.getPort (.getAddress server)))
        threads (Executors/newCachedThreadPool)
        file (io/file directory "proxy")]
    (.setExecutor server threads)
    (.createContext server "/" (reify HttpHandler
                                 (handle [_ x]
                                   (let [path (.getPath (.getRequestURI ^HttpExchange x)) c (get @content path)]
                                     (swap! asked conj path)
                                     (with-open [x ^HttpExchange x]
                                       (cond (fn? c) (c x)
                                             c (let [bs (.getBytes ^String c "UTF-8")] (.sendResponseHeaders x 200 (alength bs)) (.write (.getResponseBody x) bs))
                                             :else (.sendResponseHeaders x 404 -1)))))))
    (.start server)
    (let [cache (network/open-cache {:directory (io/file directory "kept") :bytes 100000
                                     :registries [{:at "/-/pypi/simple/" :from (str base "/simple/") :kind :index}
                                                  {:at "/-/pypi/files/" :from (str base "/files/") :kind :file}
                                                  {:at "/-/maven/central/" :from (str base "/central/") :kind :maven}
                                                  {:at "/" :from (str base "/npm/") :kind :npm}]})
          close! (network/open! {:socket file :policy #(deref policy) :cache cache})]
      (try (f {:file file :policy policy :asked asked :content content :base base :kept (io/file directory "kept") :cache cache :close! close!})
           (finally (close!) (.stop server 0) (.shutdownNow threads)
                    (run! #(.delete ^File %) (reverse (file-seq directory))))))))

(deftest what-a-gate-refuses
  (with-gate
    (fn [{:keys [file policy asked]}]
      (testing "without a policy"
        (is (= "HTTP/1.1 403 Programs here may not connect to pypi.org" (first (ask file "CONNECT pypi.org:443 HTTP/1.1\r\n\r\n"))))
        (is (= "HTTP/1.1 403 Programs here may not get packages" (first (get! file "/-/pypi/simple/idna/")))))
      (testing "other names, ports and ways"
        (reset! policy {:packages? true :hosts #{"pypi.org" "*.example.org"}})
        (doseq [request ["CONNECT example.com:443" "CONNECT pypi.org:80" "CONNECT pypi.org.example.com:443" "CONNECT example.org:443"
                         "CONNECT badexample.org:443" "CONNECT [::1]:443" "GET http://pypi.org/" "POST http://pypi.org/"]]
          (is (str/starts-with? (first (ask file (str request " HTTP/1.1\r\nHost: pypi.org\r\n\r\n"))) "HTTP/1.1 403 ") request)))
      (testing "this computer and private networks, also when any name is allowed"
        (reset! policy {:hosts :any})
        (doseq [host ["localhost" "127.0.0.1" "2130706433" "169.254.169.254" "10.0.0.1" "192.168.1.1" "0.0.0.0" "100.100.100.200"]]
          (is (str/ends-with? (first (ask file (str "CONNECT " host ":443 HTTP/1.1\r\n\r\n"))) "is not on the public internet") host)))
      (testing "and packages are only read, below the registries"
        (reset! policy {:packages? true})
        (doseq [request ["PUT /left-pad" "POST /-/npm/v1/security/audits" "GET /-/pypi/files/../simple/" "GET /a?b=c" "GET /-/pypi/simple/" "GET /-/all"
                         "GET /" "GET /-/pypi/files/packages/%2e%2e/x" "GET /x/-/%2E%2E%2Fx.tgz"]]
          (is (= "HTTP/1.1 404 Not Found" (first (ask file (str request " HTTP/1.1\r\n\r\n")))) request))
        (is (= [] @asked))))))

(deftest public-addresses
  (doseq [a ["127.0.0.1" "10.1.2.3" "172.16.0.1" "192.168.0.1" "169.254.169.254" "168.63.129.16" "100.64.0.1" "0.1.2.3" "224.0.0.1" "255.255.255.255"
             "::1" "::" "fe80::1" "fc00::1" "fd00:ec2::254" "::ffff:127.0.0.1" "::ffff:10.0.0.1" "64:ff9b::7f00:1" "2002:7f00:1::" "2001::1" "ff02::1"]]
    (is (not (network/public? (InetAddress/getByName a))) a))
  (doseq [a ["1.1.1.1" "172.32.0.1" "100.63.0.1" "100.128.0.1" "2606:4700::1111"]]
    (is (network/public? (InetAddress/getByName a)) a))
  (doseq [i (enumeration-seq (NetworkInterface/getNetworkInterfaces)) a (enumeration-seq (.getInetAddresses ^NetworkInterface i))]
    (is (not (network/public? a)) (str a))))

(deftest packages-are-kept-once
  (with-gate
    (fn [{:keys [file policy asked content base kept]}]
      (reset! policy {:packages? true})
      (reset! content {"/simple/idna/" (str "<a href=\"" base "/files/packages/ab/idna.whl#sha256=1\">") "/files/packages/ab/idna.whl" "wheel" "/npm/x/-/x-1.tgz" "tar" "/npm/x" "{}"})
      (testing "an index names files that come from here too"
        (is (= ["HTTP/1.1 200 OK" "<a href=\"/-/pypi/files/packages/ab/idna.whl#sha256=1\">"] (get! file "/-/pypi/simple/idna/" "text/html"))))
      (dotimes [_ 3]
        (is (= "wheel" (second (get! file "/-/pypi/files/packages/ab/idna.whl"))))
        (is (= "tar" (second (get! file "/x/-/x-1.tgz"))))
        (is (= "{}" (second (get! file "/x")))))
      (is (= {"/simple/idna/" 1 "/files/packages/ab/idna.whl" 1 "/npm/x/-/x-1.tgz" 1 "/npm/x" 1} (frequencies @asked)))
      (testing "also for who asks a proxy for its own address"
        (is (= "{}" (second (get! file "http://127.0.0.1:8899/x")))))
      (testing "an index is asked for again later, a file is not"
        (doseq [^File f (.listFiles ^File kept)] (.setLastModified f 1000))
        (get! file "/x") (get! file "/x/-/x-1.tgz")
        (is (= {"/npm/x" 2 "/npm/x/-/x-1.tgz" 1} (select-keys (frequencies @asked) ["/npm/x" "/npm/x/-/x-1.tgz"]))))
      (testing "what is not there is not kept"
        (is (= "HTTP/1.1 404 Not Found" (first (get! file "/y"))))
        (swap! content assoc "/npm/y" "now")
        (is (= "now" (second (get! file "/y")))))
      (testing "and the oldest make room"
        (swap! content assoc "/npm/big/-/big.tgz" (apply str (repeat 99999 "b")))
        (get! file "/big/-/big.tgz")
        (Thread/sleep 100)
        (is (>= 100000 (reduce + (map #(.length ^File %) (.listFiles ^File kept)))))))))

(deftest one-download-serves-all-who-ask
  (with-gate
    (fn [{:keys [file policy asked content kept]}]
      (reset! policy {:packages? true})
      (let [go (promise) half (apply str (repeat 1000 "x"))]
        (swap! content assoc
               "/npm/a/-/a.tgz" (fn [^HttpExchange x]
                                  (.sendResponseHeaders x 200 2000)
                                  (doto (.getResponseBody x) (.write (.getBytes ^String half)) .flush)
                                  (deref go 10000 nil)
                                  (.write (.getResponseBody x) (.getBytes ^String half)))
               "/npm/b/-/b.tgz" (fn [^HttpExchange x]
                                  (.sendResponseHeaders x 200 2000)
                                  (.write (.getResponseBody x) (.getBytes ^String half))
                                  (throw (java.io.IOException. "gone"))))
        (testing "what is there goes out before all is"
          (with-open [channel (SocketChannel/open StandardProtocolFamily/UNIX)]
            (.connect channel (UnixDomainSocketAddress/of (.toPath ^File file)))
            (doto (Channels/newOutputStream channel) (.write (.getBytes "GET /a/-/a.tgz HTTP/1.1\r\n\r\n")) .flush)
            (let [in ^InputStream (Channels/newInputStream channel)
                  first-half (future (loop [text ""] (if (str/ends-with? text (str "\r\n\r\n" half)) :there (recur (str text (char (.read in)))))))]
              (is (= :there (deref first-half 5000 :late)))
              (let [others (doall (repeatedly 5 #(future (second (get! file "/a/-/a.tgz")))))]
                (deliver go true)
                (is (every? #(= (str half half) (deref % 5000 :late)) others)))))
          (is (= ["/npm/a/-/a.tgz"] @asked)))
        (testing "one that breaks off is not kept"
          (is (> 2000 (count (second (get! file "/b/-/b.tgz")))))
          (is (= 1 (count (.listFiles ^File kept)))))))))

(defn- soon? [f] (loop [n 0] (or (f) (and (< n 100) (do (Thread/sleep 50) (recur (inc n)))))))

(deftest a-download-that-fails-holds-nothing
  (with-gate
    (fn [{:keys [file policy content cache close! kept]}]
      (reset! policy {:packages? true})
      (let [go (promise)
            part (fn [length then] (fn [^HttpExchange x]
                                     (.sendResponseHeaders x 200 length)
                                     (doto (.getResponseBody x) (.write (.getBytes "some")) .flush)
                                     (then)))
            stalls #(deref go 20000 nil)
            nothing-left? #(and (zero? (.get ^java.util.concurrent.atomic.AtomicLong (:coming cache))) (empty? @(:running cache))
                                (= 32 (.availablePermits ^java.util.concurrent.Semaphore (:downloads cache)))
                                (= 4 (.availablePermits ^java.util.concurrent.Semaphore (:rewrites cache))) (empty? (.listFiles ^File kept)))
            timed (fn [f] (let [start (System/currentTimeMillis)] (f) (- (System/currentTimeMillis) start)))]
        (swap! content assoc
               "/npm/a/-/a.tgz" (part 2000 #(throw (java.io.IOException. "gone")))
               "/npm/s/-/s.tgz" (part 2000 stalls) "/npm/t" (part 0 stalls) "/simple/i/" (part 0 stalls))
        (testing "when it breaks off"
          (get! file "/a/-/a.tgz")
          (is (soon? nothing-left?)))
        (testing "when the registry stops sending, and who waits hears of it"
          (with-redefs [network/stalled-ms 500]
            (is (> 10000 (timed #(is (= "some" (second (get! file "/s/-/s.tgz")))))))
            (doseq [path ["/t" "/-/pypi/simple/i/"]]
              (is (= "HTTP/1.1 502 The registry did not give this" (first (get! file path)))))
            (is (soon? nothing-left?))))
        (testing "when nobody waits any more, as at a gate that closes"
          (with-redefs [network/abandoned-ms 500 network/look-again-ms 100]
            (let [waiting (mapv #(future (try (get! file %) (catch java.io.IOException _))) ["/s/-/s.tgz" "/t"])]
              (is (soon? #(= 2 (count @(:running cache)))))
              (Thread/sleep 300)
              (close!)
              (run! #(is (not= :late (deref % 5000 :late))) waiting)
              (is (soon? nothing-left?)))))
        (deliver go true)))))

(defn- open-request
  "A connection that asked for `path` and reads nothing."
  ^SocketChannel [^File file path]
  (let [channel (SocketChannel/open StandardProtocolFamily/UNIX)]
    (.connect channel (UnixDomainSocketAddress/of (.toPath file)))
    (doto (Channels/newOutputStream channel) (.write (.getBytes (str "GET " path " HTTP/1.1\r\n\r\n"))) .flush)
    channel))

(deftest files-that-are-read-count
  (with-gate
    (fn [{:keys [policy content base] :as gate}]
      (reset! policy {:packages? true})
      ;; more than the buffers of a socket hold, so that who does not read keeps the gate waiting
      (let [big 3000000 directory (.getParentFile ^File (:file gate)) kept (io/file directory "kept-2")
            cache (network/open-cache {:directory kept :bytes (+ big 1000) :registries [{:at "/" :from (str base "/npm/") :kind :npm}]})
            in-use #(.get ^java.util.concurrent.atomic.AtomicLong (:coming cache))
            files [(io/file directory "one") (io/file directory "two")]
            closes (mapv #(network/open! {:socket % :policy (fn [] @policy) :cache cache}) files)
            [one two] files]
        (doseq [n ["a" "b"]] (swap! content assoc (str "/npm/" n "/-/" n ".tgz") (apply str (repeat big n))))
        (try
          (is (= big (count (second (get! one "/a/-/a.tgz")))))
          (is (soon? #(zero? (in-use))))
          (let [readers [(open-request one "/a/-/a.tgz") (open-request two "/a/-/a.tgz")]]
            (is (soon? #(= {2 1} (frequencies (vals @(:uses cache))))))
            (is (= big (in-use)) "once for all who read it")
            (is (= "HTTP/1.1 503 Too much at a time" (first (get! one "/a/-/a.tgz"))) "one gate cannot take all")
            (testing "so nothing comes in that would not fit beside them"
              (is (> big (count (str (second (get! two "/b/-/b.tgz")))))))
            (run! #(.close ^SocketChannel %) readers)
            (is (soon? #(and (zero? (in-use)) (empty? @(:uses cache))))))
          (testing "and one who takes nothing is let go, also while it comes in"
            (with-redefs [network/stalled-ms 500]
              (with-open [_ (open-request one "/b/-/b.tgz") _ (open-request two "/a/-/a.tgz")]
                (is (soon? #(pos? (in-use))))
                (is (soon? #(and (zero? (in-use)) (empty? @(:uses cache))))))))
          (finally (run! #(%) closes)))))))

(deftest a-download-that-nobody-waits-for-does-not-begin
  (with-gate
    (fn [{:keys [file policy asked content cache]}]
      (reset! policy {:packages? true})
      (swap! content assoc "/npm/q/-/q.tgz" "q")
      (let [permits ^java.util.concurrent.Semaphore (:downloads cache)]
        (.acquire permits 32)
        (with-redefs [network/head-ms 300]
          (is (= "HTTP/1.1 504 The registry does not answer" (first (get! file "/q/-/q.tgz")))))
        (is (soon? #(empty? @(:running cache))))
        (.release permits 32)
        (Thread/sleep 300)
        (is (= [] @asked))
        (is (= 32 (.availablePermits permits)))
        (is (= "q" (second (get! file "/q/-/q.tgz"))) "and the next who asks gets it")))))

(deftest java-libraries
  (with-gate
    (fn [{:keys [file policy asked content ^File kept]}]
      (reset! policy {:packages? true})
      (reset! content {"/central/org/a/a/1.0+b/a-1.0+b.jar" "jar" "/central/org/a/a/maven-metadata.xml" "<metadata/>" "/central/a/a/1-SNAPSHOT/a-1-SNAPSHOT.jar" "soon"})
      (let [ask! #(get! file (str "/-/maven/central/" %))
            paths ["org/a/a/1.0+b/a-1.0+b.jar" "org/a/a/maven-metadata.xml" "a/a/1-SNAPSHOT/a-1-SNAPSHOT.jar"]]
        (is (= ["jar" "<metadata/>" "soon"] (map (comp second ask!) paths)))
        (doseq [^File f (.listFiles kept)] (.setLastModified f 1000))
        (run! ask! paths)
        (is (= [1 2 2] (map #(get (frequencies @asked) (str "/central/" %)) paths)) "only a release never changes")
        (doseq [path ["" "org/" "org/a/a/" "../npm/x" "org/a/%2e%2e/a.jar" "a.jar"]]
          (is (= "HTTP/1.1 404 Not Found" (first (ask! path))) path))
        (reset! policy {})
        (is (= "HTTP/1.1 403 Programs here may not get packages" (first (ask! (first paths)))))))))

(deftest what-passes-through-a-gate-is-limited
  (with-gate
    (fn [{:keys [file policy content base]}]
      (reset! policy {:packages? true})
      (swap! content assoc "/npm/x/-/x.tgz" (apply str (repeat 50000 "x"))
             "/npm/to" (fn [^HttpExchange x] (.set (.getResponseHeaders x) "Location" "/npm/x/-/x.tgz") (.sendResponseHeaders x 302 -1))
             "/npm/away" (fn [^HttpExchange x] (.set (.getResponseHeaders x) "Location" (str base "/private")) (.sendResponseHeaders x 302 -1))
             "/private" "secret"
             "/npm/parts" (fn [^HttpExchange x] (.sendResponseHeaders x 200 0) (.write (.getResponseBody x) (.getBytes "some"))))
      (testing "a registry leads elsewhere only within the registries"
        (is (= 50000 (count (second (get! file "/to")))))
        (is (= "HTTP/1.1 502 The registry did not give this" (first (get! file "/away")))))
      (testing "one that does not say how much comes is passed on with its length"
        (is (re-find #"(?s)Content-Length: 4\r\n.*some$" (raw file "GET /parts HTTP/1.1\r\n\r\n"))))
      (let [small (io/file (.getParentFile ^File file) "small")
            close! (network/open! {:socket small :policy #(deref policy) :limit 60000 :cache (network/open-cache {:directory (io/file (.getParentFile ^File file) "other") :registries [{:at "/" :from (str base "/npm/") :kind :npm}]})})]
        (is (= [50000 0] (repeatedly 2 #(count (second (get! small "/x/-/x.tgz"))))) "packages count for the limit, also those that are kept")
        (close!))))
  (testing "the policy is asked again, and only what is allowed passes"
    (let [allowed? (atom true) passes? (#'network/allowance (java.util.concurrent.atomic.AtomicLong. 100) #(deref allowed?))]
      (with-redefs [network/look-again-ms 0]
        (is (passes? 10))
        (reset! allowed? false)
        (is (not (passes? 10)))
        (reset! allowed? true)
        (is (not (passes? 100)))))))

(deftest what-passes-is-counted
  (let [passed (atom {}) count! (fn [direction n] (swap! passed update direction (fnil + 0) n))
        through (fn [direction limit text]
                  (let [out (java.io.ByteArrayOutputStream.)]
                    (#'network/pump (java.io.ByteArrayInputStream. (.getBytes ^String text)) out
                                    (#'network/counted (#'network/allowance (java.util.concurrent.atomic.AtomicLong. limit) (constantly true)) count! direction))
                    (str out)))]
    (is (= "hello" (through :sent 100 "hello")))
    (is (= "answer" (through :received 100 "answer")))
    (is (= "" (through :sent 3 "too much")))
    (is (= {:sent 5 :received 6} @passed) "not what was held back")))

(deftest a-closed-gate
  (with-gate
    (fn [{:keys [file close!]}]
      (with-open [channel (SocketChannel/open StandardProtocolFamily/UNIX)]
        (.connect channel (UnixDomainSocketAddress/of (.toPath ^File file)))
        (Thread/sleep 50)
        (close!)
        (is (= -1 (deref (future (.read ^InputStream (Channels/newInputStream channel))) 5000 :late)) "ends its connections"))
      (is (not (.exists ^File file))))))
