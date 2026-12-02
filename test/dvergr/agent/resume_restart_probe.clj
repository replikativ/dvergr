(ns dvergr.agent.resume-restart-probe
  "Opt-in TWO-PROCESS resume probe (port step 7, C3): a Run checkpointed in
   one JVM is resumed in a fresh JVM against the same dvergr home. Never
   auto-spawns a JVM and is not in the default suite; run `write`, let the
   JVM exit, then `resume` with the same explicitly supplied fresh directory.

   `write`: a daemon Room whose Run writes its KB and an uncommitted workspace
   file at step 0, is checkpointed at that gap and fails at step 1. `resume`:
   the next process boots the same home (hydration, fork-row cleanup, orphan
   branch cleanup), collects storage at zero grace, and resumes the Run; its
   successor sees the step-0 writes and completes."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [datahike.api :as dh]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.chat.context :as chat-context]
            [dvergr.model.providers :as providers]
            [dvergr.ops :as ops]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.principal :as principal]
            [dvergr.substrate.geschichte :as gs]
            [dvergr.substrate.paths :as paths]
            [dvergr.substrate.systems :as systems]
            [dvergr.system.db :as sdb]
            [dvergr.system.rooms :as rooms]
            [geschichte.bytes :as bytes]
            [geschichte.query :as gquery]
            [geschichte.repo :as repo]
            [org.replikativ.spindel.core :as spindel]))

(def ^:private slug "resume-restart")

(def ^:private team
  (-> (roster/make-roster {:id :resume-restart-team})
      (roster/make-agent {:id :worker :tools #{} :model-policy {:provider :test :model "resume-restart"}
                          :program {:kind :llm :max-model-steps 8 :auto-compact? false}})))

(def ^:private kb-schema
  [{:db/ident :ck/key :db/valueType :db.type/string :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident :ck/value :db/valueType :db.type/long :db/cardinality :db.cardinality/one}])

(defn- git! [dir & args]
  (let [r (apply shell/sh "git" "-C" dir "-c" "user.email=t@t" "-c" "user.name=resume-restart" args)]
    (assert (zero? (:exit r)) (:err r))
    r))

(defn- sids [rid]
  {:kb (rooms/kb-system-name (:system/scope (:system (first (sdb/systems-for-room-of-type rid :kb)))))
   :repo (rooms/repo-system-name (:path (first (rooms/room-repos rid))))})

(defn- with-daemon [base f]
  (paths/set-home! (str base "/home"))
  (sdb/reset-conn!)
  (with-redefs [gs/sandbox-repo (constantly (str base "/seed"))
                providers/ensure-initialized! (constantly nil)]
    (let [dmn (daemon/start! {:agents {}})]
      (try (f dmn)
           (finally (daemon/stop! dmn) (sdb/reset-conn!))))))

(defn- kb-value [w sid k]
  (dh/q '[:find ?v . :in $ ?k :where [?e :ck/key ?k] [?e :ck/value ?v]] @(:conn (systems/system w sid)) k))

(defn -main [mode base]
  (let [state (io/file base "probe.edn")]
    (case mode
      "write"
      (do
        (assert (not (.exists (io/file base))) "Refusing an existing probe directory")
        (.mkdirs (io/file base "seed"))
        (let [seed (str base "/seed")]
          (git! seed "init" "-q" "-b" "main")
          (spit (io/file seed "README.md") "# resume restart probe\n")
          (git! seed "add" ".")
          (git! seed "commit" "-qm" "seed"))
        (with-daemon base
          (fn [dmn]
            (let [room (ops/resolve-room dmn (:id (ops/invoke dmn principal/local-principal :room/create
                                                              {:title slug :slug slug})))
                  {:keys [kb repo]} (sids (:room/id (sdb/room-by-slug slug)))]
              (with-redefs [chat-agent/run-agent-turn!
                            (fn [c opts]
                              (if (zero? (:turn-number opts))
                                (let [w (get-in opts [:tool-ctx :execution-ctx])
                                      conn (:conn (systems/system w kb))]
                                  (dh/transact conn kb-schema)
                                  (dh/transact conn [{:ck/key "k" :ck/value 0}])
                                  (repo/write! (gs/gy-connection (systems/system w repo)) "uncommitted.txt"
                                               (bytes/utf8 "uncommitted\n"))
                                  (chat-context/add-message! c {:role :assistant :content "step 0"})
                                  :continue)
                                (throw (ex-info "the process stops after its checkpoint" {}))))]
                (let [h (binding [spindel/*world* (:ctx room)]
                          (program/hire! room team :worker {:task "restart" :settlement :discard}))
                      result (binding [spindel/*world* (:ctx room)] (deref h 120000 ::timeout))
                      id (program/run-id h)
                      record (checkpoint/run-record (run/run room id))]
                  (assert (= :failed (:run/status result)) (pr-str result))
                  (assert (= 0 (:checkpoint/step record)))
                  (spit state (pr-str {:run id :checkpoint (:checkpoint/id record)}))
                  (println :written id :checkpoint (:checkpoint/id record))))))))

      "resume"
      (let [{:keys [run checkpoint]} (edn/read-string (slurp state))]
        (with-daemon base
          (fn [dmn]
            (let [room (ops/resolve-room dmn slug)
                  {:keys [kb repo]} (sids (:room/id (sdb/room-by-slug slug)))
                  gc-storage dh/gc-storage
                  seen (promise)]
              (assert (= checkpoint (:checkpoint/id (checkpoint/run-record (run/run room run))))
                      "the fresh process reads the checkpoint the first one wrote")
              ;; the old world's branches went at boot; collect at zero grace
              (rooms/enable-storage-gc! true)
              (with-redefs [dh/gc-storage (fn
                                            ([conn] (gc-storage conn (java.util.Date. 0) {:min-age-ms 0}))
                                            ([conn rb] (gc-storage conn rb {:min-age-ms 0}))
                                            ([conn rb opts] (gc-storage conn rb (assoc opts :min-age-ms 0))))]
                (rooms/gc-stores!))
              (with-redefs [chat-agent/run-agent-turn!
                            (fn [c opts]
                              (let [w (get-in opts [:tool-ctx :execution-ctx])]
                                (deliver seen {:step (:turn-number opts)
                                               :kb (kb-value w kb "k")
                                               :files (set (keys (gquery/worktree
                                                                  @(gs/gy-connection (systems/system w repo)))))}))
                              (chat-context/add-message! c {:role :assistant :content "resumed"})
                              :complete)]
                (let [h (binding [spindel/*world* (:ctx room)] (program/resume! room room run))
                      result (binding [spindel/*world* (:ctx room)] (deref h 120000 ::timeout))
                      s (program/run-id h)]
                  (assert (= :completed (:run/status result)) (pr-str result))
                  (assert (= {:step 1 :kb 0} (select-keys (deref seen 1000 nil) [:step :kb])) (pr-str (deref seen 1000 nil)))
                  (assert (contains? (:files (deref seen 1000 nil)) "uncommitted.txt"))
                  (assert (= run (:run/resumes (run/run room s))))
                  (assert (= s (:run/resumed-by (run/run room run))))
                  (println :resumed-in-a-fresh-process run :by s)))))))
      (throw (ex-info "Expected write or resume mode" {})))))
