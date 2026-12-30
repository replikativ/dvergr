(ns dvergr.rooms.world-publication-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [dvergr.rooms.world-publication :as pub]
            [dvergr.rooms.world-review :as review]
            [org.replikativ.spindel.core :as sp :refer [task]]
            [org.replikativ.spindel.stores :as stores]
            [org.replikativ.spindel.stores.yggdrasil :as y]
            [yggdrasil.adapters.datahike :as dh])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.util.concurrent TimeUnit]))

(defn- with-dir [f]
  (let [dir (.toFile (Files/createTempDirectory "room-journal" (make-array FileAttribute 0)))]
    (try (f dir)
         (finally (run! io/delete-file (reverse (file-seq dir)))))))

(defn- close! [x]
  (is (= :deleted (:status (stores/await-closed (stores/close! x) 10000)))))

(defn- refusal [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(defn- configs [dir]
  (into {} (for [sid [:code :room :grants]]
             [sid {:store {:backend :file :id (random-uuid) :path (str (io/file dir (name sid)))}
                   :schema-flexibility :read :commit-graph? true}])))

(defn- connect [configs] (update-vals configs d/connect))

(defn- room [incarnation conns]
  (let [root {:id :root :incarnation incarnation :ctx (sp/world)}]
    (doseq [[sid conn] conns]
      (stores/register! (:ctx root) sid (y/world-store (dh/create conn))))
    root))

(defn- prepare [root]
  (let [fork (review/fork! root :fork)]
    (try
      (doseq [sid [:code :room]]
        (is (= :ok (sp/value
                    (sp/with-world (:ctx fork)
                      (task (stores/write sid (fn [c] (d/transact c [{:n 1}]) :ok))))
                    10000 :timeout))))
      (let [review (review/retain! root fork #{:code :room} #{:grants})]
        (is (= :retained (:status @(:retention review))))
        review)
      (finally (close! (:ctx fork))))))

(defn- exercise [f]
  (with-dir
    (fn [dir]
      (let [cfg (configs dir)
            _ (run! d/create-database (vals cfg))
            conns (connect cfg)
            root (room (random-uuid) conns)
            review (prepare root)
            proposal (pub/proposal (random-uuid) root review [:code :room])]
        (try
          (f dir root conns proposal (:state proposal))
          (finally
            (close! (:holder @(:retention review)))
            (close! (:ctx root))
            (run! #(d/release % true) (vals conns))))))))

(deftest approval-and-dependency-checks
  (exercise
   (fn [dir root conns review approved]
     (let [send! (fn [decision] (pub/publish! dir root review decision))
           id (:id approved)
           initial (d/commit-id @(:code conns))]
       (is (= ::pub/unapproved (refusal #(send! (assoc-in approved [:plan :order] [:room :code])))))
       (is (= ::pub/unapproved (refusal #(send! (dissoc approved :reads)))))
       (is (empty? (pub/records dir)))
       (d/transact (:grants conns) [{:grant :changed}])
       (is (= :conflict (:status (send! approved))))
       (is (= ::pub/duplicate (refusal #(send! approved))))
       (is (= {:code :outstanding :room :outstanding :grants :guard}
              (:outcomes (first (pub/records dir)))))
       (is (= ::pub/unsettled (refusal #(pub/recover! dir root id (constantly false)))))
       (is (= ::pub/wrong-room (refusal #(pub/recover! dir (assoc root :incarnation (random-uuid))
                                                      id (constantly true)))))
       (is (= ::pub/busy (refusal #(pub/recover! dir root id (fn [_] (pub/records dir))))))
       (is (= initial (d/commit-id @(:code conns))))))))

(def ^:private writer (ns-resolve 'datahike.api 'compare-and-fast-forward!))

(deftest resolved-writer-contract
  (let [version (System/getProperty "dvergr.test.datahike")
        guarded? (Boolean/getBoolean "dvergr.test.guarded-writer")
        sources (enumeration-seq (.getResources (clojure.lang.RT/baseLoader) "datahike/api.cljc"))]
    (is (some? version))
    (is (= 1 (count sources)))
    (is (.contains (str (first sources)) (str "/datahike-" version ".jar!")))
    (is (= guarded? (boolean writer)))))

(defn- dispatch [mode dir root review approved]
  (let [calls (atom [])
        original @writer
        send (fn [conn expected prepared]
               (swap! calls conj prepared)
               (when (= 2 (count @calls))
                 (case mode
                   :stale (d/transact conn [{:n 99}])
                   :interrupted (throw (ex-info "Connection lost before commit" {}))
                   :lost nil))
               (let [report (original conn expected prepared)]
                 (when (and (= mode :lost) (= 2 (count @calls)))
                   (throw (ex-info "Reply lost after commit" {})))
                 report))]
    (with-redefs-fn {writer send}
      #(pub/publish! dir root review approved))))

(deftest partial-and-lost-replies
  (if-not writer
    (exercise (fn [dir root _ review approved]
                (is (= :failed (:status (pub/publish! dir root review approved))))))
    (doseq [[mode status observation] [[:stale :incomplete :diverged] [:lost :unknown :included]
                                       [:interrupted :unknown :pending]]]
      (testing (name mode)
        (exercise
         (fn [dir root conns review approved]
           (let [id (:id approved)
                 result (dispatch mode dir root review approved)
                 row (first (pub/records dir))
                 head (d/commit-id @(:room conns))]
             (is (= status (:status row) (:status result)))
             (is (= [:code] (:published result)))
             (is (= approved (:approval row)))
             (is (= (if (= mode :stale) :outstanding :unknown) (get-in row [:outcomes :room])))
             (let [recovered (pub/recover! dir root id (constantly true))]
               (is (= :recovered (:status recovered)))
               (try
                 (is (= {:room observation :code :included :grants :unchanged} (:observations recovered)))
                 (is (= (:roots recovered) (get-in (first (pub/records dir)) [:recoveries 0 :roots])))
                 (is (= head (d/commit-id @(:room conns))))
                 (finally (when-let [k (:holder recovered)] (close! k))))))))))))

(defn -main
  "Child JVM only. Exit as soon as the first canonical commit is durable,
   before Spindel receives its acknowledgment or the journal sees an outcome."
  [directory config-text]
  (when-not (Boolean/getBoolean "dvergr.test.publication-child")
    (throw (ex-info "This entry point is only for the crash-test child" {})))
  (let [cfg (edn/read-string config-text)
        _ (run! d/create-database (vals cfg))
        root (room (random-uuid) (connect cfg))
        proposal (pub/proposal (random-uuid) root (prepare root) [:code :room])
        original @writer]
    (with-redefs-fn {writer (fn [conn expected prepared]
                              (original conn expected prepared)
                              (System/exit 17))}
      #(pub/publish! directory root proposal (:state proposal)))
    (throw (ex-info "The crash boundary was not reached" {}))))

(defn- crash-after-first-commit! [dir cfg]
  (let [log (io/file dir "child.log")
        child (.start (doto (ProcessBuilder.
                             ^java.util.List
                             [(str (io/file (System/getProperty "java.home") "bin" "java"))
                              "-Ddvergr.test.publication-child=true" "-Xmx850m" "-XX:TieredStopAtLevel=1"
                              "-cp" (System/getProperty "java.class.path") "clojure.main"
                              "-m" "dvergr.rooms.world-publication-test" (str dir) (pr-str cfg)])
                        (.redirectErrorStream true)
                        (.redirectOutput log)))]
    (try
      (when-not (and (.waitFor child 180 TimeUnit/SECONDS) (= 17 (.exitValue child)))
        (throw (ex-info "Crash-test child did not stop after the first commit" {:log (slurp log)})))
      (finally
        (when (.isAlive child)
          (.destroyForcibly child)
          (.waitFor child))))))

(deftest recover-a-dead-process
  (when writer
    (with-dir
      (fn [dir]
        (let [cfg (configs dir)
              _ (crash-after-first-commit! dir cfg)
              {:keys [status outcomes approval]} (first (pub/records dir))
              {:keys [plan id parent]} approval
              conns (connect cfg)
              root (room (second parent) conns)]
          (try
            (is (= :dispatching status))
            (is (= {:code :unknown :room :unknown :grants :guard} outcomes))
            (is (not= (:session plan) stores/session))
            (let [result (pub/recover! dir root id #(= approval (:approval %)))]
              (is (= :recovered (:status result)) (pr-str (:error result)))
              (when-let [k (:holder result)]
                (try
                  (is (= {:code :included :room :pending :grants :unchanged} (:observations result)))
                  (is (= (get-in plan [:entries :room :before :version]) (d/commit-id @(:room conns))))
                  ;; This process created exactly one child, which has exited.
                  ;; All its decisions now have independent live protections.
                  (doseq [conn (vals conns)]
                    (stores/remove-session! (y/world-store (dh/create conn)) (:session plan)))
                  (is (= #{1} (stores/view-change (:changes result) :room :after
                                                 #(set (d/q '[:find [?n ...] :where [_ :n ?n]] %)))))
                  (let [again (pub/recover! dir root id (constantly true))]
                    (is (= (:observations result) (:observations again)))
                    (is (= 2 (count (:recoveries (first (pub/records dir))))))
                    (when-let [fresh (:holder again)] (close! fresh)))
                  (finally (close! k)))))
            (finally
              (close! (:ctx root))
              (run! #(d/release % true) (vals conns)))))))))
