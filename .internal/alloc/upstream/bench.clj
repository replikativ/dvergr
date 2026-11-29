(ns bench
  (:require [clojure.pprint :as pprint]
            [datahike.api :as d]
            [datahike.datom :as datom]
            [datahike.db.utils :as dbu]
            [datahike.writing :as writing]
            [hasch.benc :as benc]
            [hasch.core :as hasch]
            [hasch.platform :as platform])
  (:import [com.sun.management ThreadMXBean]
           [datahike.datom Datom]
           [java.lang.management ManagementFactory]
           [java.security MessageDigest]
           [java.util Arrays]))

(def ^ThreadMXBean thread-bean (ManagementFactory/getThreadMXBean))
(def thread-id (.threadId (Thread/currentThread)))
(.setThreadAllocatedMemoryEnabled thread-bean true)

(defn- measure [operations f]
  (let [start-thread (.getThreadAllocatedBytes thread-bean thread-id)
        start-total (.getTotalThreadAllocatedBytes thread-bean)
        start (System/nanoTime)]
    (dotimes [_ operations] (f))
    {:thread-bytes/op (quot (- (.getThreadAllocatedBytes thread-bean thread-id) start-thread) operations)
     :jvm-bytes/op (quot (- (.getTotalThreadAllocatedBytes thread-bean) start-total) operations)
     :ns/op (quot (- (System/nanoTime) start) operations)}))

(defn- paired [fns warmup operations]
  (doseq [f (vals fns)] (dotimes [_ warmup] (f)))
  (mapv (fn [order]
          (into (array-map) (map (fn [arm] [arm (measure operations (fns arm))])) order))
        [[:a :b] [:b :a] [:a :b] [:b :a] [:a :b]]))

(defn- attrs [n]
  (mapv (fn [i]
          {:db/ident (keyword "bench" (str "attr-" i))
           :db/valueType :db.type/string
           :db/cardinality :db.cardinality/one
           :db/doc (str "Generated attribute " i)})
        (range n)))

(defn- with-store [f]
  (let [cfg {:store {:backend :memory :id (random-uuid)}
             :schema-flexibility :write :keep-history? true :commit-graph? true}]
    (d/create-database cfg)
    (let [conn (d/connect cfg)]
      (try (f conn)
           (finally (d/release conn) (d/delete-database cfg))))))

(defn- schema-meta [db]
  (select-keys db [:schema :rschema :system-entities :ident-ref-map :ref-ident-map]))

(defn- count-rebuilds [f]
  (let [n (volatile! 0)
        bytes (volatile! 0)
        original dbu/rschema]
    (with-redefs [dbu/rschema (fn [schema]
                                (let [start (.getThreadAllocatedBytes thread-bean thread-id)
                                      result (original schema)
                                      end (.getThreadAllocatedBytes thread-bean thread-id)]
                                  (vswap! n inc)
                                  (vswap! bytes + (- end start))
                                  result))]
      (f))
    {:calls @n :thread-bytes @bytes}))

(defn- encode-direct ^bytes [magic ^bytes bytes]
  (let [length (alength bytes)
        ^bytes result (byte-array (inc length))]
    (aset result 0 (byte magic))
    (System/arraycopy bytes 0 result 1 length)
    result))

(defn- escape-direct ^bytes [^bytes bytes]
  (let [length (alength bytes)
        ^bytes result (Arrays/copyOf bytes (unchecked-multiply-int 2 length))]
    (dotimes [i length]
      (let [b (aget bytes i)]
        (when (and (> b (byte 0)) (< b (byte 30)))
          (aset result (unchecked-add-int length i) (byte 1)))))
    result))

(defn- encoding []
  (let [magic (:keyword benc/magics)
        input (byte-array (range -30 65))
        e #(platform/encode magic input)
        e-direct #(encode-direct magic input)
        s #(benc/encode-safe input platform/sha512-message-digest)
        s-direct #(escape-direct input)]
    (assert (Arrays/equals ^bytes (e) ^bytes (e-direct)))
    (assert (Arrays/equals ^bytes (s) ^bytes (s-direct)))
    {:encode (paired {:a e :b e-direct} 10000 10000)
     :escape-short-input (paired {:a s :b s-direct} 10000 10000)}))

(defn- datom-vector [^Datom d]
  [(.-e d) (.-a d) (.-v d) (datom/datom-tx d) (datom/datom-added d)])

(defn- serialization-input []
  (let [datoms (mapv #(datom/datom % :bench/attr-0 "value" 536871000 (even? %))
                     (range 1000 1256))
        seq-then-vector #(mapv (comp vec seq) datoms)
        direct #(mapv datom-vector datoms)]
    (assert (= (seq-then-vector) (direct)))
    (paired {:a seq-then-vector :b direct} 300 2000)))

(defn- run-size [n]
  (with-store
    (fn [conn]
      (let [empty @conn
            declarations (attrs n)
            _ (d/transact conn declarations)
            db @conn
            metadata (schema-meta db)
            data [{:bench/attr-0 "ordinary data"}]
            data-only #(d/with db {:tx-data data})
            reassert #(d/with db {:tx-data declarations})
            fresh #(d/with empty {:tx-data declarations})
            before (d/commit-id db)
            projected-key (:schema-meta-key (second (writing/db->stored db false)))
            expected (hasch/uuid metadata)
            ^MessageDigest digest (platform/sha512-message-digest)
            clone-digest #(.clone digest)
            next-value (atom 0)
            transact #(d/transact conn [{:bench/attr-0 (str (swap! next-value inc))}])
            result
            {:attributes n
             :reverse-schema
             {:paired-data-vs-reassert (paired {:a data-only :b reassert} 15 10)
              :paired-data-vs-fresh (paired {:a data-only :b fresh} 15 10)
              :data-only (count-rebuilds data-only)
              :reassert (count-rebuilds reassert)
              :fresh (count-rebuilds fresh)}
             :content-key
             {:db-projection-vs-uuid
              (paired {:a #(writing/db->stored db false) :b #(hasch/uuid metadata)} 50 40)
              :uuid-vs-carried-key
              (paired {:a #(hasch/uuid metadata) :b (constantly expected)} 50 40)
              :normal-vs-cloned-digest
              (paired {:a #(hasch/edn-hash metadata)
                       :b #(hasch/edn-hash metadata clone-digest {})} 50 40)}
             :data-only-commits (do (dotimes [_ 30] (transact))
                                    (mapv (fn [_] (measure 30 transact)) (range 5)))}]
        (assert (= expected projected-key))
        (assert (Arrays/equals ^bytes (byte-array (hasch/edn-hash metadata))
                               ^bytes (byte-array (hasch/edn-hash metadata clone-digest {}))))
        (assert (= metadata (schema-meta @conn)))
        (assert (not= before (d/commit-id @conn)))
        (assoc result :stable-metadata-identities
               (into {}
                     (map (fn [[k v]] [k (identical? v (get @conn k))]))
                     metadata))))))

(defn -main [& args]
  (pprint/pprint {:schema-sizes (mapv (comp run-size parse-long) (or (seq args) ["32" "300"]))
                  :hasch-encoding (encoding)
                  :datom-serialization-input (serialization-input)})
  (shutdown-agents)
  (System/exit 0))
