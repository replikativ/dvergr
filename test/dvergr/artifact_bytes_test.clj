(ns dvergr.artifact-bytes-test
  "The prepared-byte publication API and its bounded, verified reads."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.core.async :as async]
            [clojure.set :as set]
            [datahike.api :as d]
            [datahike.blob :as blob]
            [datahike.gc :as gc]
            [datahike.gc-guard :as guard]
            [datahike.store :as ds]
            [dvergr.artifact :as artifact]
            [konserve.core :as k]
            [konserve.utils :as ku]))

(defn- sweep-after-write! [conn]
  ;; Konserve can give a write and an immediate sweep the same millisecond.
  ;; Sweep only older objects. Advance past that tick so the test depends
  ;; on the guard and the live references, even on a fast filesystem.
  (let [stamp (ku/monotonic-now-ms)
        start (System/nanoTime)]
    (while (<= (ku/monotonic-now-ms) stamp)
      (when (> (- (System/nanoTime) start) 5000000000)
        (throw (ex-info "Konserve write clock did not advance" {:stamp stamp})))
      (Thread/sleep 1)))
  (set (async/<!! (gc/gc-storage! @conn))))

(defn- config []
  {:store {:backend :file :id (random-uuid)
           :path (str (java.nio.file.Files/createTempDirectory
                       "artifact-bytes-" (make-array java.nio.file.attribute.FileAttribute 0)) "/db")}
   :schema-flexibility :write :keep-history? false :commit-graph? false
   :writer {:backend :self :writer-ownership :exclusive}})

(def ^:private schema
  [{:db/ident :test/id :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident :test/texts :db/valueType :db.type/store-ref
    :db/cardinality :db.cardinality/many}])

(defn- with-store [f]
  (let [cfg (config)
        _ (d/create-database cfg)
        conn (d/connect cfg)]
    (try (d/transact conn schema)
         (f conn (artifact/datahike-store conn))
         (finally (d/release conn) (d/delete-database cfg)))))

(defn- utf8 ^bytes [^String s] (.getBytes s java.nio.charset.StandardCharsets/UTF_8))

(defn- error-type [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(deftest prepared-bytes-carry-their-codec-and-content-id
  (let [bytes (utf8 "exact text ü")
        prepared (artifact/prepare-bytes :utf8-v1 bytes)]
    (is (= (blob/blob-id bytes) (:ref prepared)))
    (is (= (alength bytes) (:size prepared)))
    (is (= :utf8-v1 (:codec prepared)))
    (is (= ::artifact/invalid-request (error-type #(artifact/prepare-bytes :unknown bytes))))))

(deftest publication-writes-each-distinct-ref-once-under-one-guard
  (with-store
    (fn [conn st]
      (let [sid (ds/canonical-store-id (:store @conn) (get-in @conn [:config :store]))
            a (artifact/prepare-bytes :utf8-v1 (utf8 "first text"))
            b (artifact/prepare-bytes :utf8-v1 (utf8 "second text"))
            skipped (artifact/prepare-bytes :utf8-v1 (utf8 "rooted elsewhere"))
            writes (atom [])
            bassoc k/bassoc]
        (with-redefs [k/bassoc (fn [store key value opts]
                                 (swap! writes conj key)
                                 (bassoc store key value opts))]
          (is (= [(:ref a) (:ref b) (:ref a) (:ref skipped)]
                 (artifact/publish-prepared!
                  st [a b a {:ref (:ref skipped) :skip? true}]
                  (fn [refs]
                    (is (guard/in-flight? sid))
                    (is (empty? (set/intersection #{(:ref a) (:ref b)}
                                                  (sweep-after-write! conn)))
                        "a sweep inside the guard spares the unreferenced writes")
                    (d/transact conn [{:test/id :holder :test/texts [(:ref a) (:ref b)]}])
                    refs)))))
        (is (= [(:ref a) (:ref b)] @writes) "each distinct ref once; a skipped entry is not written")
        (is (not (guard/in-flight? sid)))
        (is (= "first text" (:text (artifact/get-bounded-text st (:ref a) 64 (:size a)))))
        (is (nil? (artifact/get-bounded-bytes st (:ref skipped) 64)))
        (testing "a mismatched entry is refused before anything is written"
          (reset! writes [])
          (let [c (artifact/prepare-bytes :utf8-v1 (utf8 "third"))]
            (with-redefs [k/bassoc (fn [& args] (swap! writes conj (second args)) (apply bassoc args))]
              (is (= ::artifact/identity-mismatch
                     (error-type #(artifact/publish-prepared! st [c (assoc b :ref (:ref a))]
                                                              (fn [_] (is false "never published")))))))
            (is (empty? @writes))
            (is (not (guard/in-flight? sid)))))
        (testing "a failed publish releases the guard; its bytes are collectable"
          (let [orphan (artifact/prepare-bytes :utf8-v1 (utf8 "orphan"))]
            (is (thrown-with-msg? Exception #"fixture failure"
                                  (artifact/publish-prepared! st [orphan]
                                                              (fn [_] (throw (ex-info "fixture failure" {}))))))
            (is (not (guard/in-flight? sid)))
            (let [swept (sweep-after-write! conn)]
              (is (contains? swept (:ref orphan)))
              (is (not (contains? swept (:ref a))))
              (is (not (contains? swept (:ref b)))))))))))

(deftest bounded-reads-verify-hash-length-and-utf8
  (with-store
    (fn [conn st]
      (let [backend (:store @conn)
            text "bounded ü text"
            bytes (utf8 text)
            ref (blob/blob-id bytes)
            n (alength bytes)]
        (artifact/publish-prepared! st [(artifact/prepare-bytes :utf8-v1 bytes)] identity)
        (is (= {:ref ref :size n :text text} (artifact/get-bounded-text st ref n n)))
        (is (= n (:size (artifact/get-bounded-bytes st ref 1024))))
        (testing "absent"
          (is (nil? (artifact/get-bounded-bytes st (random-uuid) 64))))
        (testing "over the bound: refused after reading at most max + 1 bytes"
          (is (= ::artifact/too-large (error-type #(artifact/get-bounded-bytes st ref (dec n))))))
        (testing "a declared length that is not the actual one"
          (is (= ::artifact/size-mismatch (error-type #(artifact/get-bounded-text st ref (inc n) (inc n)))))
          (is (= ::artifact/too-large (error-type #(artifact/get-bounded-text st ref (dec n) (dec n))))))
        (testing "bytes that do not hash to their ref"
          (let [other (utf8 "another text!!")]
            (k/bassoc backend ref other {:sync? true})
            (is (= ::artifact/identity-mismatch
                   (error-type #(artifact/get-bounded-text st ref (alength other) (alength other)))))))
        (testing "bytes under their own id that are not UTF-8"
          (let [invalid (byte-array [(unchecked-byte 0x61) (unchecked-byte 0xC3) (unchecked-byte 0x28)])
                bad-ref (blob/blob-id invalid)]
            (k/bassoc backend bad-ref invalid {:sync? true})
            (is (= 3 (:size (artifact/get-bounded-bytes st bad-ref 3 3))))
            (is (= ::artifact/invalid-utf8 (error-type #(artifact/get-bounded-text st bad-ref 3 3))))
            (is (= ::artifact/invalid-utf8 (error-type #(artifact/get-bounded-value st bad-ref 3))))))
        (testing "the bounded EDN reader keeps its checks"
          (let [value (artifact/prepare-value {:answer [1 2 3]})]
            (artifact/publish-prepared! st [value] identity)
            (is (= {:answer [1 2 3]} (:value (artifact/get-bounded-value st (:ref value) 1024))))))))))

(deftest several-values-publish-under-one-guard-or-are-refused
  (with-store
    (fn [_conn st]
      (testing "a managed store: one guard, refs in order"
        (let [values [{:a 1} {:b 2} {:a 1}]
              refs (artifact/publish-values! st values identity)]
          (is (= (mapv (comp :ref artifact/prepare-value) values) refs))
          (is (= {:b 2} (:value (artifact/get-bounded-value st (second refs) 64))))))))
  (testing "an unmanaged store writes each value"
    (let [st (artifact/memory-store)
          refs (artifact/publish-values! st [{:a 1}] identity)]
      (is (= {:a 1} (artifact/get-value st (first refs))))))
  (testing "another guarded store is refused before anything is written"
    (let [writes (atom 0)
          st (reify
               artifact/PArtifactStore
               (-put-value! [_ _] (swap! writes inc))
               (-get-value [_ _] nil)
               artifact/PArtifactPublication
               (-publish-value! [_ _ publish] (swap! writes inc) (publish (random-uuid))))]
      (is (= ::artifact/unsupported-store
             (error-type #(artifact/publish-values! st [{:a 1}] identity))))
      (is (zero? @writes)))))
