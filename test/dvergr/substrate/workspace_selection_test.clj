(ns dvergr.substrate.workspace-selection-test
  (:require [babashka.fs :as file]
            [clojure.core.async :as async]
            [clojure.test :refer [deftest is]]
            [datahike.api :as d]
            [datahike.gc :as gc]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.episode :as episode]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.prompt :as prompt]
            [dvergr.agent.roster :as roster]
            [dvergr.intake.bash :as bash]
            [dvergr.principal :as principal]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.deps :as deps]
            [dvergr.sandbox.workspace :as sandbox-workspace]
            [dvergr.substrate.geschichte :as g]
            [dvergr.tools :as tools]
            [geschichte.query :as query]
            [geschichte.repo :as repo]
            [muschel.fs :as fs]
            [dvergr.substrate.systems :as systems]
            [dvergr.system.rooms :as system-rooms]
            [dvergr.test-support :as test-support]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.test-world :as tw]
            [dvergr.rooms.settlement :as settlement]
            [org.replikativ.spindel.stores :as stores]
            [yggdrasil.adapters.geschichte :as gy]
            [yggdrasil.protocols :as protocols]))

(defn- register-repository! [w id marker]
  (let [cfg (assoc g/repository-options :store {:backend :memory :id (random-uuid)})]
    (d/create-database cfg)
    (let [conn (d/connect cfg)]
      (try
        (repo/init! conn {:name id})
        (repo/write! conn "identity.txt" (.getBytes marker "UTF-8"))
        (repo/write! conn "out/selected.txt" (.getBytes "unchanged parent" "UTF-8"))
        (repo/stage-all! conn)
        (repo/commit! conn {:message "Seed workspace identity"})
        (systems/register! w (gy/create conn {:system-name id}) :repo)
        conn
        (catch Throwable e (d/release conn) (throw e))))))

(defn- with-workspaces [ids f]
  (test-support/with-room-world [w]
    (let [opened (atom [])]
      (try
        (doseq [id ids]
          (swap! opened conj [id (register-repository! w id id)]))
        (f w (into {} @opened))
        (finally
          (doseq [[id _] @opened] (systems/unregister! w id))
          (doseq [[_ conn] @opened] (d/release conn)))))))

(deftest tools-use-an-explicit-geschichte-workspace-descriptor
  (with-workspaces ["room-repo-explicit"]
    (fn [w _]
      (let [workspace (g/current-workspace w)
            principal principal/local-principal
            context (tools/make-context {:workspace workspace :principal principal})
            filesystem (:filesystem context)]
        (is (= "/" (:cwd context)))
        (is (= :success (:type (tools/execute "write_file"
                                              {:path "explicit.txt" :content "explicit"}
                                              context))))
        (is (= "explicit" (fs/read-file (g/filesystem workspace) "/explicit.txt")))
        (is (identical? filesystem (:filesystem (tools/make-context {:workspace workspace
                                                                     :filesystem filesystem
                                                                     :principal principal}))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Expected a host workspace descriptor"
                              (tools/make-context {:workspace {} :cwd "." :principal principal})))))))

(defn- current-id [w] (some-> (g/current-system w) protocols/system-id str))

(defn- corrupt-selection! [w value]
  ;; Corrupt the containing map, so even nil is genuinely present and cannot
  ;; enable fallback.
  (spindel/update-in-world! w (pop @#'g/selection-path) #(assoc % (peek @#'g/selection-path) value))
  (is (contains? (spindel/get-in-world w (pop @#'g/selection-path)) (peek @#'g/selection-path))))

(deftest every-resolution-refuses-a-missing-world
  ;; P6: the world is the first argument; nil is refused, never replaced by
  ;; an ambient world
  (with-workspaces ["room-repo-owned"]
    (fn [w _]
      (spindel/with-world w
        (doseq [f [#(g/current-system nil) #(g/current-workspace nil) #(g/selected-system-id nil)
                   #(g/workspace-selected? nil) #(g/select-workspace! nil "room-repo-owned")]]
          (is (= ::systems/no-world (:type (ex-data (try (f) nil (catch Throwable t t)))))))
        (is (nil? (g/selected-system-id w)) "nothing was selected through the ambient world")))))

(deftest exact-selection-is-independent-of-registration-order-or-hashmap-order
  (doseq [ids [["room-repo-attached" "room-repo-owned"]
               ["room-repo-owned" "room-repo-attached"]
               (mapv #(str "room-repo-" %) (range 12))]]
    (with-workspaces ids
      (fn [w _]
        (is (nil? (g/selected-system-id w)))
        (is (some? (g/current-system w)) "unselected callers retain legacy resolution")
        (let [selected (last ids)]
          (g/select-workspace! w selected)
          (is (= selected (g/selected-system-id w) (current-id w)))
          (is (= selected (fs/read-file (g/filesystem (g/current-workspace w)) "/identity.txt"))))))))

(deftest invalid-or-missing-selection-never-replaces-a-valid-one
  (with-workspaces ["room-repo-attached" "room-repo-owned"]
    (fn [w _]
      (g/select-workspace! w "room-repo-owned")
      (doseq [id [nil :room-repo-owned "" " " (apply str (repeat 4097 "x")) "absent"]]
        (is (thrown? clojure.lang.ExceptionInfo (g/select-workspace! w id)))
        (is (= "room-repo-owned" (current-id w)))))))

(deftest removal-of-selected-system-fails-closed-instead-of-falling-back
  (with-workspaces ["room-repo-attached" "room-repo-owned"]
    (fn [w _]
      (g/select-workspace! w "room-repo-owned")
      (systems/unregister! w "room-repo-owned")
      (is (= "room-repo-owned" (g/selected-system-id w)))
      (is (thrown? clojure.lang.ExceptionInfo (g/current-system w)))
      (is (thrown? clojure.lang.ExceptionInfo (g/current-workspace w))))))

(deftest a-non-geschichte-selection-is-not-a-fallback-case
  (with-workspaces ["room-repo-owned"]
    (fn [w _]
      (with-redefs [systems/system (fn [_ _] (reify protocols/SystemIdentity
                                               (system-id [_] "room-repo-owned")
                                               (system-type [_] :not-geschichte)
                                               (capabilities [_] {})))]
        (is (thrown? clojure.lang.ExceptionInfo (g/select-workspace! w "room-repo-owned"))))
      (is (nil? (g/selected-system-id w))))))

(deftest a-corrupt-explicit-marker-is-not-an-unselected-workspace
  (with-workspaces ["room-repo-attached" "room-repo-owned"]
    (fn [w _]
      (doseq [value [nil false {} ""]]
        (corrupt-selection! w value)
        (is (true? (g/workspace-selected? w)))
        (is (thrown? clojure.lang.ExceptionInfo (g/current-system w)))))))

(deftest selected-errors-cannot-become-native-fallbacks-in-tool-or-sandbox-consumers
  (with-workspaces ["room-repo-attached" "room-repo-owned"]
    (fn [w _]
      (let [sci (sandbox/create-base-ctx)]
        (doseq [value [nil "missing"]]
          (corrupt-selection! w value)
          (doseq [resolve-workspace [#(g/optional-workspace w)
                                     #(spindel/with-world w (bash/default-workspace))
                                     #(spindel/with-world w (sandbox-workspace/workspace-root))
                                     #(tools/make-context {:execution-ctx w})
                                     #(sandbox/setup-agent-namespaces! sci w)]]
            (is (thrown? clojure.lang.ExceptionInfo (resolve-workspace)))))))))

(deftest optional-resolution-tolerates-unselected-lookup-failure
  (with-workspaces ["room-repo-owned"]
    (fn [w _]
      (let [failure (ex-info "lookup failed" {})]
        (with-redefs [g/current-workspace (fn [_] (throw failure))]
          (is (nil? (g/optional-workspace w)))
          (spindel/with-world w
            (is (nil? (bash/default-workspace)))
            (is (nil? (sandbox-workspace/workspace-root))))
          (is (nil? (:workspace (tools/make-context {:execution-ctx w})))))
        (with-redefs [g/current-workspace (fn [w] (g/select-workspace! w "room-repo-owned") (throw failure))]
          (is (identical? failure (try (g/optional-workspace w) nil (catch Throwable e e)))))))))

(deftest worldless-consumers-have-no-implicit-workspace
  (spindel/with-world nil
    (is (nil? (g/optional-workspace nil)))
    (is (nil? (bash/default-workspace)))
    (is (nil? (sandbox-workspace/workspace-root)))
    (is (nil? (sandbox-workspace/load-fn {:namespace 'workspace-only})))
    (is (= :no-changes (:status (deps/sync-deps! nil))))
    (is (not (.contains (prompt/assemble-system-prompt "Work." {:tools #{:clojure_eval}})
                        "## Your workspace guide (AGENTS.md)")))
    (is (nil? (:workspace (tools/make-context {}))))))

(deftest selected-workspace-precedes-attachments-and-must-remain-available
  (with-workspaces ["room-repo-attached" "room-repo-owned"]
    (fn [w conns]
      (doseq [[id conn] conns]
        (repo/write! conn "workspace_only.clj" (.getBytes id "UTF-8")))
      (repo/write! (get conns "room-repo-owned") "AGENTS.md" (.getBytes "selected room guide" "UTF-8"))
      (repo/write! (get conns "room-repo-attached") "attached_only.clj"
                   (.getBytes "(ns attached-only) (def value :attached)" "UTF-8"))
      (g/select-workspace! w "room-repo-owned")
      (spindel/with-world w
        (let [mounts (with-redefs [system-rooms/room-repos (constantly [{:path "attached"}])]
                       (system-rooms/room-load-roots w :room))]
          (binding [sandbox-workspace/*workspace-roots* mounts]
            (is (= "room-repo-owned"
                   (:source (sandbox-workspace/load-fn {:namespace 'workspace-only}))))
            (let [ctx (tools/make-context {:sci-ctx (sandbox/create-base-ctx)
                                           :principal principal/local-principal
                                           :execution-ctx w})
                  result (tools/execute "clojure_eval"
                                        {:code "(require 'attached-only) attached-only/value"}
                                        ctx)]
              (is (= :success (:type result)) (pr-str result))
              (is (= :attached (get-in result [:metadata :value]))))
            (test-support/with-room-world [_]
              (is (nil? (sandbox-workspace/load-fn {:namespace 'attached-only}))))
            (is (.contains (prompt/assemble-system-prompt "Work." {:tools #{:clojure_eval}})
                           "selected room guide"))
            (systems/unregister! w "room-repo-owned")
            (is (thrown? clojure.lang.ExceptionInfo (deps/sync-deps! nil)))
            (is (thrown? clojure.lang.ExceptionInfo
                         (prompt/assemble-system-prompt "Work." {:tools #{:clojure_eval}})))
            (is (thrown? clojure.lang.ExceptionInfo
                         (sandbox-workspace/load-fn {:namespace 'attached-only})))))))))

(defn- with-admitted [ids f]
  (with-workspaces ids
    (fn [w conns]
      (tw/with-room! {:ctx w} (fn [_] (f w conns))))))

(deftest selection-inherits-through-nested-forks-without-entangling-parents
  ;; Workspace selection and immutable store versions inherit together.
  (with-admitted ["room-repo-attached" "room-repo-owned"]
    (fn [w conns]
      (g/select-workspace! w "room-repo-owned")
      (let [child (tw/fork! w {})
            cw (:world child)]
        (try
          (is (= "room-repo-owned" (g/selected-system-id cw) (current-id cw)))
          (is (nil? (:conn (g/current-workspace cw))))
          (g/select-workspace! cw "room-repo-attached")
          (let [grandchild (tw/fork! cw {})
                gw (:world grandchild)]
            (try
              (is (= "room-repo-attached" (g/selected-system-id gw) (current-id gw)))
              (g/select-workspace! gw "room-repo-owned")
              (is (= "room-repo-owned" (current-id gw)))
              (fs/write-string! (g/filesystem (g/current-workspace gw)) "/out/selected.txt" "grandchild" false)
              (finally (tw/discard! grandchild))))
          (is (= "room-repo-attached" (g/selected-system-id cw) (current-id cw)))
          (is (= "room-repo-owned" (g/selected-system-id w) (current-id w)))
          (is (= "unchanged parent" (fs/read-file (g/filesystem (g/current-workspace w)) "/out/selected.txt")))
          (finally (tw/discard! child))))
      (is (= "room-repo-owned" (g/selected-system-id w) (current-id w))))))

(deftest a-fork-does-not-follow-later-parent-choices
  (with-admitted ["room-repo-attached" "room-repo-owned"]
    (fn [w _]
      (g/select-workspace! w "room-repo-owned")
      (let [child (tw/fork! w {})]
        (try
          (g/select-workspace! w "room-repo-attached")
          (is (= "room-repo-owned" (g/selected-system-id (:world child)) (current-id (:world child))))
          (is (= "room-repo-attached" (current-id w)))
          (finally (tw/discard! child)))))))

(deftest inherited-selection-does-not-allocate-a-writer
  (with-admitted ["room-repo-attached" "room-repo-owned"]
    (fn [w _]
      (g/select-workspace! w "room-repo-owned")
      (let [child (tw/fork! w {})
            cw (:world child)]
        (try
          (is (= "room-repo-owned" (g/selected-system-id cw) (current-id cw)))
          (is (some? (g/current-workspace cw)))
          (is (= {} (systems/held cw)))
          (is (= (stores/versions w) (stores/versions cw)))
          (is (= {} @(stores/changes cw)))
          (is (fs/write-string! (g/filesystem (g/current-workspace cw)) "/changed" "child" false))
          (is (= #{"room-repo-owned"} (set (keys @(stores/changes cw)))))
          (finally (tw/discard! child)))))))

(deftest substrate-merge-does-not-publish-the-childs-computation-selection
  (with-admitted ["room-repo-attached" "room-repo-owned"]
    (fn [w _]
      (g/select-workspace! w "room-repo-owned")
      (let [child (tw/fork! w {})]
        (g/select-workspace! (:world child) "room-repo-attached")
        (is (= "room-repo-attached" (current-id (:world child))))
        (is (= :merged (:status (settlement/settle! child :merge {}))))
        (is (= "room-repo-owned" (g/selected-system-id w) (current-id w))
            "world state does not merge (F7): only stores do")))))

(deftest explicit-run-local-selection-does-not-follow-later-parent-choices
  ;; forks are frozen: an explicit selection in the fork, and an
  ;; untouched one alike (`a-fork-does-not-follow-later-parent-choices`),
  ;; keep the fork's choice whatever the parent selects after
  (with-admitted ["room-repo-attached" "room-repo-owned"]
    (fn [w _]
      (g/select-workspace! w "room-repo-owned")
      (let [child (tw/fork! w {})
            cw (:world child)]
        (try
          (g/select-workspace! cw "room-repo-owned")
          (g/select-workspace! w "room-repo-attached")
          (is (= "room-repo-owned" (g/selected-system-id cw) (current-id cw)))
          (is (= "room-repo-attached" (current-id w)))
          (finally (tw/discard! child)))))))

(defn- trees [conn] (mapv #(repo/tree conn %) [:head :index :worktree]))

(deftest implicit-descendants-inherit-the-same-workspace-before-and-after-a-parent-read
  (with-admitted ["room-repo-owned"]
    (fn [w _]
      (let [sid "room-repo-owned"
            ws (g/current-workspace w)
            initial (get (stores/versions w) sid)
            text #(.getBytes ^String % "UTF-8")
            expected (g/with-canonical!
                       ws (fn [{:keys [conn]}]
                            (repo/write! conn "identity.txt" (text "staged"))
                            (repo/stage-all! conn)
                            (repo/write! conn "identity.txt" (text "working"))
                            (repo/write! conn "untracked.txt" (text "draft"))
                            (trees conn)))
            parent (tw/fork! w {})
            pw (:world parent)]
        (try
          (g/with-canonical! ws #(repo/write! (:conn %) "untracked.txt" (text "later root edit")))
          (let [unopened (tw/fork! pw {})
                pc (g/current-workspace pw)
                _ (is (= expected (g/read-workspace! pc trees)))
                opened (tw/fork! pw {})
                restored (tw/fork! pw {:bases {sid {:snapshot (str initial)}}})]
            (try
              (fs/write-string! (g/filesystem pc) "/untracked.txt" "later parent edit" false)
              (doseq [child [unopened opened]]
                (let [cc (g/current-workspace (:world child))]
                  (is (= expected (g/read-workspace! cc trees)))
                  (fs/write-string! (g/filesystem cc) "/child-only.txt" "child" false)
                  (is (nil? (fs/read-file (g/filesystem pc) "/child-only.txt")))))
              (is (= (repeat 3 (first expected))
                     (g/read-workspace! (g/current-workspace (:world restored)) trees)))
              (finally (doseq [child [restored opened unopened]] (tw/discard! child)))))
          (finally (tw/discard! parent)))))))

(deftest storage-gc-keeps-the-exact-base-of-an-unopened-workspace
  ;; The file backend persists index roots, unlike the memory fixture.
  (test-support/with-room-world [w]
    (let [sid "room-repo-owned"
          dir (file/create-temp-dir {:prefix "dvergr-workspace-gc"})
          config (g/repository-config (str dir))]
      (try
        (d/create-database config)
        (let [conn (d/connect config)]
          (try
            (repo/init! conn {:name sid})
            (repo/write! conn "seed.txt" (.getBytes "committed" "UTF-8"))
            (repo/stage-all! conn)
            (repo/commit! conn {:message "seed"})
            (systems/register! w (gy/create conn {:system-name sid}) :repo)
            (repo/write! conn "pending.txt" (.getBytes "original unpublished data" "UTF-8"))
            (tw/with-room! {:ctx w}
              (fn [_]
                (let [fork (tw/fork! w {})
                      before (repo/worktree conn)]
                  (try
                    (g/with-canonical! (g/current-workspace w) #(repo/remove! (:conn %) "pending.txt"))
                    (is (= {} (systems/held (:world fork))))
                ;; Use the adapter's all-history mark and zero native sweep grace.
                    (let [result (async/<!! (gc/gc-storage! @conn (java.util.Date. 0) {:min-age-ms 0}))]
                      (is (and (some? result) (not (instance? Throwable result))) (pr-str result)))
                    (is (= before (g/read-workspace! (g/current-workspace (:world fork)) repo/worktree)))
                    (let [child (g/current-workspace (:world fork))]
                      (is (= "original unpublished data" (fs/read-file (g/filesystem child) "/pending.txt"))))
                    (finally (tw/discard! fork))))))
            (finally
              (systems/unregister! w sid)
              (d/release conn)
              (d/delete-database config))))
        (finally (file/delete-tree dir))))))

(deftest an-unavailable-explicit-checkpoint-cannot-fall-back-to-a-live-workspace
  (with-admitted ["room-repo-owned"]
    (fn [w _]
      (let [sid "room-repo-owned"
            before (stores/versions w)]
        (is (thrown? clojure.lang.ExceptionInfo
                     (tw/fork! w {:bases {sid {:snapshot (str (random-uuid))}}})))
        (is (= before (stores/versions w)))
        (is (= "room-repo-owned" (fs/read-file (g/filesystem (g/current-workspace w)) "/identity.txt")))))))

(deftest publication-also-checks-the-parents-checked-out-ref
  (with-admitted ["room-repo-owned"]
    (fn [w conns]
      (let [sid "room-repo-owned"
            parent (get conns sid)
            main (repo/current-ref parent)
            topic "refs/heads/topic"
            path "identity.txt"
            inherited (.getBytes "inherited dirty file" "UTF-8")]
        (repo/create-ref! parent topic (repo/head-commit parent))
        (repo/write! parent path inherited)
        (stores/refresh! w)
        (let [fork (tw/fork! w {})
              child (g/current-workspace (:world fork))
              publish (fn [conn]
                        (repo/checkout! conn topic {:force? true})
                        (repo/write! conn path inherited)
                        (repo/stage-all! conn)
                        (repo/commit! conn {:message "Commit inherited edit"})
                        nil)]
          (try
            (g/edit-workspace! child publish)
            (g/with-canonical! (g/current-workspace w)
              (fn [{:keys [conn]}] (publish conn) (repo/checkout! conn main)))
            (let [before (repo/refs parent)
                  error (try
                          (locking (g/workspace-lock (g/current-workspace w))
                            (g/assert-publication-basis! fork :head))
                          nil
                          (catch clojure.lang.ExceptionInfo error error))]
              (is (= ::g/inherited-edits-diverged (:type (ex-data error))))
              (is (= [path] (:paths (ex-data error))))
              (is (= before (repo/refs parent))))
            (finally (tw/discard! fork))))))))

(deftest review-diff-compares-the-same-logical-system-despite-a-different-parent-choice
  (with-admitted ["room-repo-attached" "room-repo-owned"]
    (fn [w conns]
      (let [id "room-repo-owned"
            conn (get conns id)]
        (repo/write! conn "inherited.txt" (.getBytes "inherited dirty file" "UTF-8"))
        (stores/refresh! w)
        (let [child (tw/fork! w {})
              cw (:world child)]
          (try
            (g/select-workspace! cw id)
            (g/with-canonical! (g/workspace-by-id! w id)
              #(repo/write! (:conn %) "inherited.txt" (.getBytes "parent moved on" "UTF-8")))
            (is (= [] (:files (g/diff-since-fork cw))))
            (fs/write-string! (g/filesystem (g/current-workspace cw)) "/out/selected.txt"
                              "only selected child changed" false)
            (is (= "room-repo-attached" (current-id w)))
            (is (= ["out/selected.txt"] (:files (g/diff-since-fork cw))))
            (finally (tw/discard! child))))))))

(deftest explicit-selected-diff-refuses-a-missing-parent-counterpart
  (with-admitted ["room-repo-attached" "room-repo-owned"]
    (fn [w _]
      (let [child (tw/fork! w {})]
        (try
          (g/select-workspace! (:world child) "room-repo-owned")
          (is (thrown? clojure.lang.ExceptionInfo (systems/unregister! w "room-repo-owned")))
          (let [has? systems/has?]
            (with-redefs [systems/has? (fn [x sid] (and (not (identical? x w)) (has? x sid)))]
              (is (thrown? clojure.lang.ExceptionInfo (g/diff-since-fork (:world child))))))
          (finally (tw/discard! child)))))))

(defn- sci-team []
  (let [child {:kind :sci :source "(ns selected.child)(defn main [_] (slurp \"/identity.txt\"))"
               :entrypoint 'selected.child/main :args [] :timeout-ms 60000}
        parent {:kind :sci
                :source (str "(ns selected.parent)(require '[dvergr.agent :as agent])"
                             "(defn main [_] (let [team (agent/make-agent (agent/roster) '"
                             (pr-str {:id :child :tools #{} :sandbox #{} :program child})
                             ") handle (agent/hire! team :child {:task :child :settlement :discard})"
                             " result @(agent/result-spin handle) marker (:run/value result)]"
                             "(spit \"/out/selected.txt\" marker) (slurp \"/out/selected.txt\")))")
                :entrypoint 'selected.parent/main :args [] :timeout-ms 60000}]
    (roster/make-agent (roster/make-roster) {:id :candidate :tools #{} :sandbox #{} :program parent})))

(deftest async-sci-parent-child-tools-and-capture-use-the-same-selected-cloned-workspace
  (let [selected "room-repo-owned"
        systems (into {} (for [sid ["room-repo-attached" selected]]
                           [sid {:type :repo :files {"identity.txt" sid "out/selected.txt" "unchanged parent"}}]))]
    (tw/with-room! {:systems systems}
      (fn [room]
        (let [w (:ctx room)]
          (is (= "room-repo-attached" (current-id w)))
          (let [setup (evaluation/make-world-setup
                       {:id :test/selected-workspace :version 1 :basis selected
                        :prepare (fn [{world :room}]
                                   (g/select-workspace! (:ctx world) selected))})
                evaluator (evaluation/make-evaluator
                           {:id :test/selected-capture :version 1 :basis selected
                            :capture (fn [{world :world/room}]
                                       (let [w (:ctx world)]
                                         {:id (current-id w) :selected (g/selected-system-id w)
                                          :repository (g/read-workspace! (g/current-workspace w) #(:geschichte.repo/id (query/repository @%)))
                                          :text (fs/read-file (g/filesystem (g/current-workspace w)) "/out/selected.txt")}))
                            :observe (fn [{:keys [default] evidence :execution/evidence}]
                                       (assoc default :workspace evidence))
                            :verify (fn [_ evidence]
                                      (let [right? (= selected (get-in evidence [:workspace :id])
                                                      (get-in evidence [:workspace :selected])
                                                      (get-in evidence [:workspace :text]))]
                                        {:checks {:selected? right?} :reward (if right? 1.0 0.0)}))})
                ref (evaluation/evaluator-ref evaluator)
                env (environment/make-environment
                     {:id :test/selected-sci :task :work
                      :verifier {:id (:verifier/id ref) :version (:verifier/version ref) :basis (:verifier/basis ref)}
                      :limits {:timeout-ms 60000 :cancel-timeout-ms 5000}
                      :world {:isolation :ctx :settlement :discard :setup (evaluation/world-setup-ref setup)}})
                result @(evaluation/evaluate room (sci-team) :candidate env evaluator
                                             {:world-setup setup
                                              :delegation-policy {:tools #{} :sandboxes #{#{}} :providers #{}
                                                                  :program-kinds #{:sci} :max-attempts 2 :max-parallelism 1}})
                certified (episode/attempt room (:run/id result))]
            (is (= :completed (get-in result [:attempt-receipt :attempt/status])))
            (is (= {:selected? true} (get-in result [:attempt-receipt :attempt/checks])))
            (is (= selected (get-in certified [:attempt/evidence :workspace :text])))
            (is (= "room-repo-attached" (current-id w)) "Run selection did not mutate the control Room")
            (is (nil? (g/selected-system-id w)))
            (doseq [sid (keys systems)]
              (is (= "unchanged parent" (fs/read-file (g/filesystem (g/workspace-by-id! w sid))
                                                      "/out/selected.txt"))))))))))
