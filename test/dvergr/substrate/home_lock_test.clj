(ns dvergr.substrate.home-lock-test
  "One writer per home: the first writable open takes the home's exclusive
   lock, and a second claimant is refused with the holder's pid."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.substrate.datahike :as sdh]
            [dvergr.substrate.home-lock :as home-lock]
            [dvergr.substrate.paths :as paths]
            [dvergr.substrate.store-ids :as store-ids]
            [dvergr.system.db :as sdb])
  (:import [java.nio ByteBuffer]
           [java.util.concurrent CountDownLatch TimeUnit]
           [java.nio.channels FileChannel]
           [java.nio.charset StandardCharsets]
           [java.nio.file OpenOption StandardOpenOption]))

(defn- with-home [f]
  (let [previous (paths/home)
        home (str (System/getProperty "java.io.tmpdir") "/dvergr-home-lock-" (random-uuid))]
    (paths/set-home! home)
    (sdb/reset-conn!)
    (try (f home)
         (finally
           (daemon/release-home!)
           (paths/set-home! previous)))))

(defn- other-holder!
  "Lock `home` as another process would, recording pid `pid`. Only a second
   FileChannel of this JVM: a second process is not started here (one JVM
   at a time on this machine); the JVM refuses an overlapping lock the same
   way the OS refuses another process's."
  [home pid]
  (let [ch (FileChannel/open (.toPath (home-lock/lock-file home))
                             (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE]))
        lk (.tryLock ch)]
    (.write ch (ByteBuffer/wrap (.getBytes (str pid) StandardCharsets/UTF_8)) 0)
    [ch lk]))

(deftest a-second-claimant-is-refused-with-the-holders-pid
  (with-home
    (fn [home]
      (let [[ch lk] (other-holder! (.getCanonicalPath (java.io.File. (paths/home))) 4242)]
        (try
          (let [e (try (home-lock/hold!) nil (catch clojure.lang.ExceptionInfo e e))]
            (is (= ::home-lock/home-locked (:type (ex-data e))))
            (is (= "4242" (:pid (ex-data e))))
            (is (re-find #"process 4242" (ex-message e))))
          (testing "a writable open is refused the same way"
            (is (= ::home-lock/home-locked
                   (:type (ex-data (try (sdb/get-conn) nil (catch clojure.lang.ExceptionInfo e e)))))))
          (is (not (.exists (store-ids/id-file (paths/system-db-dir)))))
          (is (not (home-lock/held?)))
          (finally (.release lk) (.close ch))))
      (testing "once free, the first writable open takes it, for the process"
        (sdb/get-conn)
        (is (home-lock/held?))
        (is (= (str (.pid (java.lang.ProcessHandle/current)))
               (clojure.string/trim (slurp (home-lock/lock-file (.getCanonicalPath (java.io.File. home)))))))
        (home-lock/hold!)
        (is (home-lock/held?) "taking it again is idempotent")
        (daemon/release-home!)
        (is (not (home-lock/held?)))))))

(deftest a-released-home-keeps-no-writer-and-a-second-claimant-takes-it
  ;; the stop's release: the system DB's cached connection goes before the
  ;; lock, so this process cannot write the home once another claims it
  (with-home
    (fn [home]
      (sdb/get-conn)
      (is (home-lock/held?))
      (daemon/release-home!)
      (is (not (home-lock/held?)))
      (let [[ch lk] (other-holder! (.getCanonicalPath (java.io.File. home)) 4242)]
        (try
          (is (some? lk) "a second claimant takes the home")
          (is (= ::home-lock/home-locked
                 (:type (ex-data (try (sdb/register-system! {:type :kb :scope (str (random-uuid))
                                                             :owner-id (random-uuid)})
                                      nil
                                      (catch clojure.lang.ExceptionInfo e e)))))
              "a system DB write of the old holder is refused: it has no cached writer left")
          (finally (.release lk) (.close ch)))))))

(deftest a-store-is-created-only-under-the-home-lock
  (with-home
    (fn [home]
      (.mkdirs (java.io.File. home))
      (let [[ch lk] (other-holder! (.getCanonicalPath (java.io.File. home)) 4242)
            path (str home "/stores/created-" (random-uuid))
            cfg {:store {:backend :file :path path :id (random-uuid)} :schema-flexibility :write}]
        (try
          (is (= ::home-lock/home-locked
                 (:type (ex-data (try (sdh/connect! cfg) nil (catch clojure.lang.ExceptionInfo e e))))))
          (is (not (.exists (java.io.File. path))) "nothing was created")
          (finally (.release lk) (.close ch)))))))

(deftest concurrent-first-opens-share-one-connection
  ;; Every first open created the store ("Database already exists") or
  ;; connected a writer of its own, whose schema transactions conflicted.
  ;; The gate holds each opener at the home's lock until all 8 are past the
  ;; connection cache (or 2 s pass, when the opens are serialized).
  (doseq [existing? [false true]]
    (with-home
      (fn [_]
        (when existing? (sdb/get-conn) (sdb/reset-conn!))
        (let [arrived (CountDownLatch. 8)
              hold! home-lock/hold!
              conns (with-redefs [home-lock/hold! (fn []
                                                    (.countDown arrived)
                                                    (.await arrived 2 TimeUnit/SECONDS)
                                                    (hold!))]
                      (let [opens (vec (repeatedly 8 #(future (try (sdb/get-conn) (catch Throwable t t)))))]
                        (mapv #(deref % 60000 ::timeout) opens)))]
          (testing (if existing? "an existing store" "a new store")
            (is (not-any? #(or (= ::timeout %) (instance? Throwable %)) conns)
                (pr-str (filter #(instance? Throwable %) conns)))
            (is (= 1 (count (set (map #(System/identityHashCode %) conns)))))))))))
