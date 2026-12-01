(ns dvergr.substrate.systems-test
  "A world's stores over Spindel's yggdrasil layer: the world is the first argument and
   nil is refused (P6), registrations carry their type and merge rank, and a
   closed room's stores stay reachable for their release (L6)."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.substrate.systems :as systems]
            [dvergr.system.rooms :as rooms]
            [org.replikativ.spindel.core :as spindel]
            [yggdrasil.adapters.datahike :as dh-adapter]))

(defn- with-store [f]
  (let [cfg {:store {:backend :memory :id (random-uuid)} :keep-history? true
             :commit-graph? true :schema-flexibility :read}]
    (d/create-database cfg)
    (let [conn (d/connect cfg)]
      (try (f conn)
           (finally (d/release conn) (d/delete-database cfg))))))

(defn- refusal [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(deftest a-nil-world-is-refused-never-an-ambient-one
  (with-store
    (fn [conn]
      (let [w (rctx/world)
            sys (dh-adapter/create conn {:system-name "room-kb-x"})]
        (try
          (systems/register! w sys :kb)
          (binding [spindel/*world* w]
            (doseq [f [#(systems/register! nil sys :kb) #(systems/unregister! nil "room-kb-x")
                       #(systems/metas nil) #(systems/system nil "room-kb-x")
                       #(systems/registered nil) #(rooms/room-kb-conn nil (random-uuid))
                       #(rooms/room-msgs-conn nil (random-uuid)) #(rooms/room-system {} "room-kb-x")]]
              (is (= ::systems/no-world (refusal f)))))
          (finally (spindel/release-world! w)))))))

(deftest registration-records-type-and-merge-rank
  (with-store
    (fn [conn]
      (let [w (rctx/world)]
        (try
          (systems/register! w (dh-adapter/create conn {:system-name "room-kb-x"}) :kb {:meta {:grant {:x 1}}})
          (is (= {"room-kb-x" {:type :kb :merge-rank 2 :grant {:x 1}}} (systems/metas w)))
          (is (identical? conn (:conn (systems/system w "room-kb-x"))))
          (is (identical? conn (:conn (rooms/room-system {:ctx w} "room-kb-x"))))
          (is (nil? (systems/system w "room-kb-absent")) "an unknown system is nil, as before")
          (is (= [0 1 2] (mapv systems/merge-rank [:repo :book :msgs])))
          (finally (spindel/release-world! w)))))))

(deftest a-closed-worlds-stores-stay-reachable-for-their-release
  (with-store
    (fn [conn]
      (let [w (rctx/world)]
        (systems/register! w (dh-adapter/create conn {:system-name "room-msgs-x"}) :msgs)
        (spindel/release-world! w)
        (is (true? (spindel/await-complete w 10000 false)))
        (testing "the layer dropped the world; dvergr's record still names the store"
          (is (= #{"room-msgs-x"} (set (keys (systems/metas w)))))
          (is (identical? conn (:conn (get (systems/registered w) "room-msgs-x")))))
        (is (true? (systems/unregister! w "room-msgs-x")))
        (is (empty? (systems/metas w)))))))

(def ^:private probe-deadline-ms 300000)

(defn- run-layer-probe
  "Run `dvergr.substrate.systems-layer-probe` in a JVM of its own on this
   classpath and return what it printed, or ::timeout. Its scenarios hold
   the layer's lifecycle work, and the layer's executor is process-wide
   configuration: holding it in the suite's process would delay every other
   world's cleanup."
  []
  (let [java (str (System/getProperty "java.home") "/bin/java")
        pb (doto (ProcessBuilder. ^java.util.List
                  [java "-Xmx512m" "-Dspindel.missing-state=throw"
                   (str "-Djava.io.tmpdir=" (System/getProperty "java.io.tmpdir"))
                   "-cp" (System/getProperty "java.class.path")
                   "clojure.main" "-m" "dvergr.substrate.systems-layer-probe"])
             (.redirectErrorStream true))
        p (.start pb)
        out (future (slurp (.getInputStream p)))]
    (if (.waitFor p probe-deadline-ms java.util.concurrent.TimeUnit/MILLISECONDS)
      (let [text (deref out 10000 "")]
        (or (some->> (str/split-lines text)
                     (some #(when (str/starts-with? % "PROBE-RESULT ") (subs % 13)))
                     edn/read-string)
            {::no-result (str/join "\n" (take-last 40 (str/split-lines text)))}))
      (do (.destroyForcibly p) ::timeout))))

(deftest unregistering-while-the-layer-still-holds-a-complete-world
  (let [{:keys [unregistered-before-the-layer-drops stale-snapshots] :as result} (run-layer-probe)]
    (is (and (map? result) (not (contains? result ::no-result))) (pr-str result))
    (testing "a system unregistered from a complete world is gone before the layer drops the world"
      ;; The layer drops a complete world's entry later, on its executor (the
      ;; world's on-complete hands it over): held in the probe, so the window
      ;; a closed room's retirement unregisters in stays open.
      (let [r unregistered-before-the-layer-drops]
        (is (true? (:complete? r)))
        (is (true? (:layer-held? r)) "the layer still holds the complete world")
        (is (true? (:unregistered? r)))
        (is (false? (:has? r)))
        (is (empty? (:metas r)))
        (is (false? (:system? r)))
        (is (false? (:second-unregister r)) "a second unregister finds nothing registered")
        (is (false? (:absent-unregister r)) "nor one of an id never registered")
        (is (= #{"room-msgs-x"} (:remembered r)) "only what the layer still lists is remembered")
        (is (empty? (:metas-after r)) "nor once the layer handled the completion")
        (is (nil? (:remembered-after r)) "and nothing is remembered once the layer dropped the world")))
    (testing "a stale layer snapshot never shows an unregistered system"
      (let [{:keys [metas unregister]} stale-snapshots]
        (is (= [true true true] ((juxt :complete? :unregistered? :paused?) metas)))
        (is (not (contains? (set (:a-result metas)) "room-msgs-x"))
            "metas: what A read of the layer is masked by what was unregistered")
        (is (= [true true true] ((juxt :complete? :unregistered? :paused?) unregister)))
        (is (false? (:a-result unregister)) "unregister!: a second unregister finds nothing registered")))))
