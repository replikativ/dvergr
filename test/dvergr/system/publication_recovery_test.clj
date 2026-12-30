(ns dvergr.system.publication-recovery-test
  "Crash a real daemon after the guarded writer advances but before the
   room journal acknowledges the decision. The parent only opens the
   synthetic home after the writer process has physically exited."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [datahike.api :as dh]
            [dvergr.discourse :as d]
            [dvergr.ops :as ops]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.principal :as principal]
            [dvergr.room.registry :as registry]
            [dvergr.rooms.world :as world]
            [dvergr.rooms.world-publication :as journal]
            [dvergr.substrate.paths :as paths]
            [dvergr.substrate.systems :as systems]
            [dvergr.system.db :as sdb]))

(defn- kb [room]
  (some (fn [[sid m]] (when (= :kb (:type m)) sid)) (systems/metas (:ctx room))))

(defn halt-after-publication! [dir]
  (paths/set-home! dir)
  (let [dm (daemon/start! {:agents {} :headless? true})]
    (ops/invoke dm principal/local-principal :room/create {:slug "recover" :title "Recover"})
    (let [room (ops/resolve-room dm "recover")
          fork (d/fork-room room {:isolation :ctx})
          publish journal/publish!]
      (systems/edit! (:ctx fork) (kb fork) #(do (dh/transact % [{:entity/title "landed"}]) true))
      (with-redefs [journal/publish!
                    (fn [& args]
                      (let [result (apply publish args)]
                        (when (= :landed (:status result))
                          (.halt (Runtime/getRuntime) 23))
                        result))]
        (d/merge-room room fork)))))

(defn- crash! [dir]
  (let [cmd [(str (System/getProperty "java.home") "/bin/java") "-Xmx1024m"
             "-XX:ActiveProcessorCount=3"
             (str "-Djava.io.tmpdir=" (System/getProperty "java.io.tmpdir"))
             "-cp" (System/getProperty "java.class.path") "clojure.main" "-e"
             (str "(require 'dvergr.system.publication-recovery-test) "
                  "(dvergr.system.publication-recovery-test/halt-after-publication! " (pr-str dir) ")")]
        builder (doto (ProcessBuilder. ^java.util.List cmd) (.redirectErrorStream true))
        _ (.put (.environment builder) "DVERGR_HOME" dir)
        child (.start builder)
        output (future (slurp (.getInputStream child)))]
    (when-not (.waitFor child 240 java.util.concurrent.TimeUnit/SECONDS)
      (.destroyForcibly child)
      (.waitFor child))
    (when-not (= 23 (.exitValue child))
      (throw (ex-info "The writer did not reach the crash boundary" {:output @output})))
    true))

(defn- exercise! [dir]
  (let [old (paths/home)
        start #(daemon/start! {:agents {} :headless? true})]
    (paths/set-home! dir)
    (sdb/reset-conn!)
    (try
      (with-redefs [journal/publish! (fn [& _] (throw (AssertionError. "Redispatched an old decision")))]
        (let [dm (start)]
          (try
            (let [id (:room/id (sdb/room-by-slug "recover"))
                  pending (daemon/pending-publications dm)
                  decision (first (get pending id))
                  record (first (filter #(= decision (get-in % [:plan :decision])) (sdb/open-fork-rows)))
                  attempt #(daemon/reconcile-publication! dm id decision %)
                  proof (atom [])]
              (is (thrown? Exception (daemon/pending-publications (assoc dm :fixture :stale))))
              (is (uuid? decision))
              (is (= {id #{decision}} pending))
              (is (uuid? (:fork/id record)))
              (is (nil? (registry/lookup :recover)))
              (is (thrown? Exception (daemon/reconcile-publication! dm (random-uuid) decision (constantly true))))
              (is (thrown? Exception (attempt (constantly false))))
              (is (= pending (daemon/pending-publications dm)))
              (let [result (attempt (fn [{:keys [approval]} observations]
                                      (swap! proof conj (:id approval))
                                      (and (= decision (:id approval))
                                           (= id (second (:parent approval)))
                                           (= :merge (:operation record))
                                           (= (:fork/id record) (:fork approval))
                                           (nil? (:wallet record))
                                           (= (:writes approval) (set (for [[sid status] observations
                                                                            :when (= status :included)] sid))))))]
                (is (= :landed (get-in result [:receipt :status])))
                (is (:restart-required? result)))
              (is (= [decision] @proof))
              (is (empty? (daemon/pending-publications dm)))
              (is (thrown? Exception (attempt (constantly true))))
              (is (nil? (registry/lookup :recover))))
            (finally (is (= :stopped (daemon/stop! dm))))))
        (let [dm (start)]
          (try
            (let [room (ops/resolve-room dm "recover")]
              (is (empty? (daemon/pending-publications dm)))
              (is (world/active? (world/host (:ctx room))))
              (is (= 1 (systems/read! (:ctx room) (kb room)
                                      #(dh/q '[:find (count ?e) . :where [?e :entity/title "landed"]] %))))
              (is (empty? (sdb/open-fork-rows)))
              (is (= 1 (count (filter #(= :dvergr/fork-interrupted (get-in % [:metadata :kind]))
                                      (d/messages room))))))
            (finally (is (= :stopped (daemon/stop! dm)))))))
      (finally
        (sdb/reset-conn!)
        (paths/set-home! old)))))

(deftest a-withheld-room-requires-evidence-before-admission
  (let [dir (str (io/file (System/getProperty "java.io.tmpdir") (str "recovery-" (random-uuid))))]
    (crash! dir)
    (exercise! dir)))
