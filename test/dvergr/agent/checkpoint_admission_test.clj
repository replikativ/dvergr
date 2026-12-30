(ns dvergr.agent.checkpoint-admission-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as db]
            [dvergr.agent.authority :as authority]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.agent.world :as world]
            [dvergr.discourse :as d]
            [dvergr.room.store.memory :as memory]
            [dvergr.test-world :as tw]
            [org.replikativ.spindel.stores :as stores]
            [dvergr.room.registry :as registry]
            [dvergr.substrate.geschichte :as gs]
            [geschichte.bytes :as bytes]
            [geschichte.query :as query]
            [geschichte.repo :as repo]
            [muschel.fs :as fs]
            [malli.core :as m]
            [dvergr.sandbox.ns.agent :as sci-agent]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.substrate.systems :as systems]
            [org.replikativ.spindel.core :as spindel]
            [yggdrasil.adapters.geschichte :as gy]))

(defn- origin []
  {:version 1 :kind :datahike :commit (random-uuid)
   :source {:store (random-uuid) :repository (random-uuid)}})
(defn- setup [basis checkpoints]
  (evaluation/make-world-setup {:id :checkpoint/fixture :basis basis :checkpoints checkpoints
                                :prepare (constantly nil)}))
(defn- definition [setup-ref]
  (environment/make-environment
   {:id :checkpoint/environment :task :read-workspace
    :verifier {:id :checkpoint/check :version 1}
    :limits {:timeout-ms 15000 :cancel-timeout-ms 3000}
    :world {:isolation :ctx :settlement :discard :setup setup-ref}}))
(def evaluator
  (evaluation/make-evaluator
   {:id :checkpoint/check :observe (fn [{:keys [default]}] default)
    :verify (fn [_ evidence]
              (let [ok? (= {:state "worktree" :prepared "Ready at C1"} (:result evidence))]
                {:checks {:exact? ok?} :reward (if ok? 1.0 0.0)}))}))

(deftest checkpoint-definition-shape-is-portable-without-assuming-a-storage-backend
  (let [origins {"custom" {:kind :custom :revision "A"}}
        ref (evaluation/world-setup-ref (setup "v1" origins))]
    (is (= origins (:setup/checkpoints ref)))
    (is (m/validate @#'sci-agent/SetupRef ref))
    (doseq [native [(atom :native) (fn [] :native)]]
      (is (thrown? clojure.lang.ExceptionInfo (setup "v1" {"custom" native}))))))

(deftest setup-checkpoint-identity-is-distinct-from-arbitrary-caller-basis
  (let [selected {"workspace" (origin)} base {:setup/id :checkpoint/fixture :setup/version 1 :setup/basis "v1"}
        selected-setup (setup "v1" selected)
        changed (setup "v1" (assoc-in selected ["workspace" :commit] (random-uuid)))
        arbitrary (setup {:world/basis "v1" :world/checkpoints selected} nil)]
    (doseq [empty-policy [nil {}]]
      (is (= base (evaluation/world-setup-ref (setup "v1" empty-policy)))))
    (is (= selected (:setup/checkpoints (evaluation/world-setup-ref selected-setup))))
    (is (not= (evaluation/world-setup-ref arbitrary) (evaluation/world-setup-ref selected-setup)))
    (is (not= (:environment/content-id (definition (evaluation/world-setup-ref selected-setup)))
              (:environment/content-id (definition (evaluation/world-setup-ref changed)))))
    (is (not (contains? (set authority/host-option-keys) :checkpoints)))
    (doseq [bad [false [] {"workspace" nil} {nil (origin)}]]
      (is (thrown? clojure.lang.ExceptionInfo (setup "v1" bad))))))

(deftest tainted-setup-capability-refuses-before-native-world-or-run-admission
  (let [selected {"workspace" (origin)} capability (setup "v1" selected)
        env (definition (evaluation/world-setup-ref capability))
        altered (assoc capability :checkpoints (assoc-in selected ["workspace" :commit] (random-uuid)))
        allocations (atom 0)]
    (with-redefs [world/open! (fn [& _] (swap! allocations inc) (throw (ex-info "Must not allocate" {})))]
      (let [error (try (evaluation/evaluate nil nil :candidate env evaluator {:world-setup altered})
                       nil (catch Exception error error))]
        (is (= ::evaluation/setup-checkpoint-mismatch (:type (ex-data error))))
        (is (zero? @allocations))))))

(defn- with-room-workspace [f]
  (let [config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write
                :keep-history? true :commit-graph? true}
        id (keyword (str "checkpoint-" (random-uuid)))]
    (db/create-database config)
    (let [conn (db/connect config)]
      (try
        (repo/init! conn)
        (tw/with-room!
          {:id id :systems {"workspace" {:type :repo :system (gy/create conn {:system-name "workspace"})}}}
          (fn [room]
            (spindel/with-world (:ctx room)
              (registry/register! room)
              (gs/select-workspace! (:ctx room) "workspace")
              (f room conn))))
        (finally (db/release conn) (db/delete-database config))))))

(defn- commit! [conn text]
  (repo/write! conn "state.md" (bytes/utf8 text))
  (repo/stage-all! conn)
  (repo/commit! conn {:message text :author "checkpoint-test"}))

(deftest room-fork-captures-the-current-workspace
  (with-room-workspace
    (fn [room conn]
      (commit! conn "base")
      (repo/write! conn "state.md" (bytes/utf8 "staged"))
      (repo/stage-all! conn)
      (repo/write! conn "state.md" (bytes/utf8 "working"))
      (repo/write! conn "untracked" (bytes/utf8 "draft"))
      (let [expected (mapv #(repo/tree conn %) [:head :index :worktree])
            _ (stores/refresh! (:ctx room))
            child (d/fork-room room {:isolation :ctx :clone-participants? false})]
        (try
          (commit! conn "later parent edit")
          (stores/refresh! (:ctx room))
          (is (= expected
                 (gs/read-workspace! (gs/current-workspace (:ctx child))
                                     (fn [fork-conn]
                                       (mapv #(repo/tree fork-conn %) [:head :index :worktree])))))
          (finally (d/discard child)))))))

(deftest evaluation-selects-checkpoint-before-setup
  ;; The Run world's stores start at the selected checkpoint (layer :bases):
  ;; its setup reads the captured index and worktree after the room advances, and nothing it
  ;; writes reaches the room. (The SCI candidate reading the same files is
  ;; port step 6.)
  (with-room-workspace
    (fn [room conn]
      (commit! conn "C1")
      (repo/write! conn "state.md" (bytes/utf8 "staged"))
      (repo/stage-all! conn)
      (repo/write! conn "state.md" (bytes/utf8 "worktree"))
      (repo/write! conn "untracked" (bytes/utf8 "pending"))
      (let [observations (atom [])
            selected {"workspace" {:version 1 :kind :datahike :commit (db/commit-id @conn)
                                   :source {:store (get-in @conn [:config :store :id])
                                            :repository (:geschichte.repo/id (query/repository @conn))}}}
            capability
            (evaluation/make-world-setup
             {:id :checkpoint/fixture :basis "v1" :checkpoints selected
              :prepare (fn [{work-room :room}]
                         (let [filesystem (gs/filesystem (gs/current-workspace (:ctx work-room)))
                               workspace (gs/current-workspace (:ctx work-room))]
                           (swap! observations conj
                                  [(gs/read-workspace! workspace
                                                       (fn [branch]
                                                         (mapv #(bytes/decode-utf8 (repo/read-entry branch (get (repo/tree branch %) "state.md")))
                                                               [:head :index :worktree])))
                                   (fs/read-file filesystem "/untracked")])
                           (fs/write-string! filesystem "/prepared.md" "Ready at C1" false)
                           {:state (fs/read-file filesystem "/state.md")
                            :prepared (fs/read-file filesystem "/prepared.md")}))})
            env (definition (evaluation/world-setup-ref capability))
            setup-evaluator (evaluation/make-evaluator
                             {:id :checkpoint/check
                              :observe (fn [{:keys [default] setup :setup/evidence}] (assoc default :result setup))
                              :verify (:verify evaluator)})
            team (roster/make-agent (roster/make-roster)
                                    {:id :candidate :tools #{} :sandbox #{}
                                     :program {:kind :scripted :result :done}})]
        (commit! conn "C2")
        (stores/refresh! (:ctx room))
        (let [branches (db/branches conn)
              evaluate! #(spindel/value (evaluation/evaluate room team :candidate env setup-evaluator
                                                             {:world-setup capability}))
              results [(evaluate!) (evaluate!)]]
          (doseq [result results]
            (is (= {:exact? true} (get-in result [:attempt-receipt :attempt/checks])))
            (is (= :discarded (get-in result [:run/result :run/settlement-status]))))
          (is (= (repeat 2 [["C1" "staged" "worktree"] "pending"]) @observations))
          (is (= "C2" (bytes/decode-utf8 (repo/read conn "state.md"))))
          (is (nil? (repo/read conn "prepared.md")))
          (is (= branches (db/branches conn)))
          (is (empty? (run/active-runs (:id room)))))))))

