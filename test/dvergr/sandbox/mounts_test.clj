(ns dvergr.sandbox.mounts-test
  (:require [babashka.fs :as fs]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [dvergr.drive.core :as drive]
            [dvergr.drive.integration :as drive-integration]
            [dvergr.intake.bash :as bash]
            [dvergr.intake.jail :as jail]
            [dvergr.principal :as principal]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.rooms.forks :as forks]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.mounts :as mounts]
            [dvergr.substrate.datahike :as sdh]
            [dvergr.substrate.geschichte :as g]
            [dvergr.substrate.systems :as systems]
            [dvergr.system.db :as sdb]
            [dvergr.system.rooms :as srooms]
            [dvergr.test-support :as ts]
            [dvergr.tools :as tools]
            [muschel.fs.disk :as fs.disk]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.test-world :as tw]
            [dvergr.rooms.settlement :as settlement]
            [org.replikativ.spindel.stores :as stores]
            [geschichte.repo :as repo]
            [yggdrasil.adapters.geschichte :as gy]))

(defn- with-world
  "A world whose Geschichte workspace holds /own.md, and a host directory
   holding hello.md, handed to `f` as `{:world :dir}`."
  [f]
  (let [home (fs/create-temp-dir {:prefix "dvergr-mounts-"})
        scope (str (fs/path home "store"))
        dir (fs/create-dirs (fs/path home "mounted"))
        system (g/create-system :scope scope :system-name "mounts-test"
                                :source (str (fs/path home "absent")))
        world (rctx/world)]
    (try
      (systems/register! world system :repo)
      (spit (str (fs/path dir "hello.md")) "from the mount")
      (tools/workspace-write! (tools/make-context {:execution-ctx world :principal principal/local-principal})
                              "/own.md" "the workspace's own")
      (f {:world world :dir (str dir)})
      (finally
        (spindel/release-world! world)
        (d/release (gy/connection system))
        (g/delete-repository! scope)
        (fs/delete-tree home)))))

(defn- with-provider
  ([id f body] (with-provider id {} f body))
  ([id opts f body]
   (mounts/register! id f opts)
   (try (body) (finally (mounts/unregister! id)))))

(defn- tool-context [world & [options]]
  (tools/make-context (merge {:execution-ctx world :principal principal/local-principal} options)))

(defn- sci [world]
  (spindel/with-world world
    (let [ctx (sandbox/create-base-ctx)]
      (sandbox/setup-agent-namespaces! ctx world)
      ctx)))

(defn- eval-in [world ctx code]
  (let [{:keys [success value error]} (spindel/with-world world (sandbox/eval-code ctx code))]
    (if success value (throw (ex-info (str (:message error)) {:code code})))))

(deftest file-tools-sci-and-shell-see-one-filesystem
  (with-world
    (fn [{:keys [world dir]}]
      (with-provider ::extra (fn [_] {"/mnt/extra" (mounts/shared (fs.disk/make dir {:mount-at "/"}))})
        (fn []
          (let [ctx (tool-context world)
                sci-ctx (sci world)]
            (testing "the file tools read and write under the mount"
              (is (= "from the mount" (:content (tools/execute "read_file" {:path "/mnt/extra/hello.md"} ctx))))
              (is (= :success (:type (tools/execute "write_file" {:path "/mnt/extra/tool.md" :content "tool"} ctx))))
              (is (= :success (:type (tools/execute "edit_file" {:path "/mnt/extra/tool.md"
                                                                 :old_string "tool" :new_string "edited"} ctx))))
              (is (= "edited" (slurp (str (fs/path dir "tool.md"))))))
            (testing "the SCI file functions see the same mount"
              (is (= "edited" (eval-in world sci-ctx "(slurp \"/mnt/extra/tool.md\")")))
              (eval-in world sci-ctx "(spit \"/mnt/extra/sci.md\" \"sci\")")
              (is (= "sci" (slurp (str (fs/path dir "sci.md"))))))
            (testing "and so does the shell"
              (let [{:keys [stdout exit]} (bash/run {:spindel-ctx world} "cat /mnt/extra/sci.md; ls /mnt/extra")]
                (is (zero? exit))
                (is (str/starts-with? stdout "sci"))
                (is (every? #(str/includes? stdout %) ["hello.md" "tool.md" "sci.md"]))))
            (testing "the workspace's own files stay where they are"
              (is (= "the workspace's own" (:content (tools/execute "read_file" {:path "/own.md"} ctx))))
              (is (= "the workspace's own" (eval-in world sci-ctx "(slurp \"/own.md\")")))
              (is (not (fs/exists? (fs/path dir "own.md")))))))))))

(deftest a-room-resolves-its-mounts-once-and-a-fork-inherits-them
  (with-world
    (fn [{:keys [world dir]}]
      (tw/with-room! {:ctx world}
        (fn [_]
          (let [asked (atom [])]
            (with-provider ::extra (fn [{w :world}]
                                     (swap! asked conj w)
                                     {"/mnt/extra" (mounts/shared (fs.disk/make dir {:mount-at "/"}))})
              (fn []
                (tools/execute "read_file" {:path "/mnt/extra/hello.md"} (tool-context world))
                (tools/execute "read_file" {:path "/mnt/extra/hello.md"} (tool-context world))
                (is (= [world] @asked) "a world resolves a room's mounts once")
                (let [fork (tw/fork! world {})
                      child (:world fork)]
                  (is (= "from the mount"
                         (:content (tools/execute "read_file" {:path "/mnt/extra/hello.md"} (tool-context child)))))
                  (is (= [world] @asked) "the fork inherits the answer")
                  (tw/discard! fork))))))))))

(defn- memory-system!
  "Register a drive-format tree in `world` as the system \"memory-test\"."
  [world]
  (sdh/provision! world {:cfg {:store {:backend :memory :id (random-uuid)}
                               :keep-history? true :commit-graph? true :schema-flexibility :write}
                         :schema? false :extra-schema drive/fs-node-schema
                         :system-name "memory-test" :system-type :data}))

(defn- memory-files [conn]
  (set (map :fs.node/name (drive/ls conn))))

(deftest a-system-mount-forks-merges-and-discards-with-the-world
  (with-world
    (fn [{:keys [world]}]
      (let [conn (memory-system! world)
            workspace (g/current-workspace world)]
        ;; a merge refuses a dirty parent workspace
        (doseq [argv [["add" "."] ["commit" "-m" "own"]]]
          (is (zero? (:exit (g/execute-git workspace argv)))))
        (tw/with-room! {:ctx world}
          (fn [_]
            (with-provider ::memory (fn [_] {"/memories/team" "memory-test"})
              (fn []
                (testing "an admitted root changes only by an explicit decision"
                  (let [request {:path "/memories/team/a.md" :content "a"}
                        fork (tw/fork! world {})]
                    (is (= :error (:type (tools/execute "write_file" request (tool-context world)))))
                    (is (= :success (:type (tools/execute "write_file" request (tool-context (:world fork))))))
                    (is (empty? (memory-files conn)))
                    (is (= :merged (:status (settlement/settle! fork :merge {})))))
                  (is (= #{"a.md"} (memory-files conn)))
                  (is (= {:mount "/memories/team" :system "memory-test"}
                         (mounts/owning-mount (:filesystem (tool-context world)) "/memories/team/a.md"))
                      "a write there names the system"))
                (testing "a discarded fork leaves the system as it was"
                  (let [fork (tw/fork! world {})
                        ctx (tool-context (:world fork))]
                    (is (= :success (:type (tools/execute "write_file" {:path "/memories/team/discarded.md"
                                                                        :content "x"} ctx))))
                    (is (= "x" (:content (tools/execute "read_file" {:path "/memories/team/discarded.md"} ctx))))
                    (is (= #{"a.md"} (memory-files conn)) "the fork wrote its own branch")
                    (tw/discard! fork)
                    (is (= #{"a.md"} (memory-files conn)))))
                (testing "a merged fork's writes reach the system"
                  (let [fork (tw/fork! world {})
                        sci-ctx (sci (:world fork))]
                    (eval-in (:world fork) sci-ctx "(spit \"/memories/team/merged.md\" \"m\")")
                    (is (= #{"a.md"} (memory-files conn)))
                    (is (= :merged (:status (settlement/settle! fork :merge {}))))
                    (is (= #{"a.md" "merged.md"} (memory-files conn)))))))))))))

(defn- with-notes
  "Register a second repository and select the primary explicitly."
  [world f]
  (let [home (fs/create-temp-dir {:prefix "dvergr-notes-"})
        scope (str (fs/path home "store"))
        system (g/create-system :scope scope :system-name "notes-test"
                                :source (str (fs/path home "absent")))]
    (try
      (g/select-workspace! world "mounts-test")
      (systems/register! world system :repo)
      (f (gy/connection system))
      (finally
        (systems/unregister! world "notes-test")
        (d/release (gy/connection system))
        (g/delete-repository! scope)
        (fs/delete-tree home)))))

(defn- committed-paths [conn]
  (set (keys (repo/tree-at conn (:geschichte.commit/id (repo/head-commit conn))))))

(deftest a-repository-mount-forks-merges-and-discards-with-the-world
  (with-world
    (fn [{:keys [world]}]
      (let [workspace (g/current-workspace world)]
        (doseq [argv [["add" "."] ["commit" "-m" "own"]]]
          (is (zero? (:exit (g/execute-git workspace argv)))))
        (with-notes world
          (fn [conn]
            (testing "a plain system id naming a repository mounts nothing"
              (with-provider ::plain (fn [_] {"/notes" "notes-test"})
                #(is (= {} (mounts/mounts world {})))))
            (testing "nor does a declared repository that is none"
              (memory-system! world)
              (with-provider ::wrong (fn [_] {"/notes" (mounts/repository "memory-test")})
                #(is (= {} (mounts/mounts world {})))))
            (tw/with-room! {:ctx world}
              (fn [_]
                (with-provider ::notes (fn [_] {"/notes" (mounts/repository "notes-test")})
                  (fn []
                    (testing "a fork changes the repository version only when it writes the mount"
                      (let [fork (tw/fork! world {})
                            ctx (tool-context (:world fork))]
                        (tools/execute "read_file" {:path "/own.md"} ctx)
                        (is (not (contains? @(stores/changes (:world fork)) "notes-test")))
                        (is (= :success (:type (tools/execute "write_file" {:path "/notes/discarded.md" :content "x"} ctx))))
                        (is (contains? @(stores/changes (:world fork)) "notes-test"))
                        (is (= {:mount "/notes" :system "notes-test"}
                               (mounts/owning-mount (:filesystem ctx) "/notes/discarded.md"))
                            "a write there names the system")
                        (tw/discard! fork)
                        (is (= :error (:type (tools/execute "read_file" {:path "/notes/discarded.md"}
                                                            (tool-context world))))
                            "a discarded fork leaves the repository as it was")))
                    (testing "a merged fork's writes reach it, through the file tools, SCI and the shell"
                      (let [before (committed-paths conn)
                            fork (tw/fork! world {})
                            w (:world fork)]
                        (tools/execute "write_file" {:path "/notes/tool.md" :content "tool"} (tool-context w))
                        (eval-in w (sci w) "(spit \"/notes/sci.md\" \"sci\")")
                        (is (zero? (:exit (bash/run {:spindel-ctx w :chat-id "notes"} "echo shell > /notes/shell.md"))))
                        (let [notes (g/workspace-by-id! w "notes-test")]
                          (is (zero? (:exit (g/execute-git notes ["add" "-A"]))))
                          (is (zero? (:exit (g/execute-git notes ["commit" "-m" "written in a fork"])))))
                        (is (= :merged (:status (settlement/settle! fork :merge {}))))
                        (is (= #{"tool.md" "sci.md" "shell.md"} (set/difference (committed-paths conn) before)))
                        (is (= "tool" (:content (tools/execute "read_file" {:path "/notes/tool.md"}
                                                               (tool-context world)))))))))))))))))

(deftest a-provider-admits-every-operation-under-its-system-mounts
  (with-world
    (fn [{:keys [world]}]
      (memory-system! world)
      (let [rights (atom #{:read :write})
            asked (atom [])]
        (with-provider ::memory
          {:admit (fn [{:keys [action] :as request}]
                    (swap! asked conj (dissoc request :world))
                    (contains? @rights action))}
          (fn [_] {"/memories/team" "memory-test"})
          (fn []
            (let [ctx (tool-context world)
                  sci-ctx (sci world)
                  shell #(bash/run {:spindel-ctx world :chat-id "admit"} %)]
              (is (= :success (:type (tools/execute "write_file" {:path "/memories/team/a.md" :content "a"} ctx))))
              (is (some #(= {:room-id nil :mount "/memories/team" :system "memory-test" :action :write :path "/a.md"} %)
                        @asked)
                  "the host is asked with the mount, its system, the action and the path under the mount")
              (testing "a right withdrawn while the world lives stops the next write"
                (reset! rights #{:read})
                (is (= :error (:type (tools/execute "write_file" {:path "/memories/team/b.md" :content "b"} ctx))))
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"read-only here"
                                      (eval-in world sci-ctx "(spit \"/memories/team/b.md\" \"b\")")))
                (is (not (zero? (:exit (shell "echo b > /memories/team/b.md")))))
                (is (= "a" (:content (tools/execute "read_file" {:path "/memories/team/a.md"} ctx))))
                (is (= "a" (eval-in world sci-ctx "(slurp \"/memories/team/a.md\")")))
                (is (= "a" (:stdout (shell "cat /memories/team/a.md")))))
              (testing "and the next read"
                (reset! rights #{})
                (is (= :error (:type (tools/execute "read_file" {:path "/memories/team/a.md"} ctx))))
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not readable here"
                                      (eval-in world sci-ctx "(slurp \"/memories/team/a.md\")")))
                (let [{:keys [exit stdout]} (shell "cat /memories/team/a.md; ls /memories/team")]
                  (is (not (zero? exit)))
                  (is (not (str/includes? (str stdout) "a"))))
                (is (= "the workspace's own" (:content (tools/execute "read_file" {:path "/own.md"} ctx)))
                    "the workspace's own files are not the provider's to admit")))))))))

(deftest a-mount-names-only-systems-of-its-world
  (with-world
    (fn [{:keys [world]}]
      (memory-system! world)
      (with-provider ::bad (fn [_] {"/mnt/absent" "no-such-system" "/mnt/repo" "mounts-test"})
        (fn []
          (let [m (mounts/mounts world {})]
            (is (not (contains? m "/mnt/absent")) "a system the world does not hold")
            (is (not (contains? m "/mnt/repo")) "a repository is not a drive-format tree")))))))

(deftest a-chat-scoped-answer-is-not-kept-for-another-chat
  (with-world
    (fn [{:keys [world]}]
      (let [home (fs/create-temp-dir {:prefix "dvergr-chat-mounts-"})]
        (try
          (doseq [who ["ada" "bo"]]
            (fs/create-dirs (fs/path home who))
            (spit (str (fs/path home who "who.md")) who))
          (with-provider ::per-chat {:per :chat} (fn [{:keys [chat-ctx]}]
                                                   {"/mnt/mine" (mounts/shared (fs.disk/make (str (fs/path home (:who chat-ctx)))
                                                                                             {:mount-at "/"}))})
            (fn []
              (let [read-as (fn [who]
                              (:content (tools/execute "read_file" {:path "/mnt/mine/who.md"}
                                                       (tool-context world {:chat-ctx {:spindel-ctx world :who who}}))))]
                (is (= "ada" (read-as "ada")))
                (is (= "bo" (read-as "bo")))
                (is (= :error (:type (tools/execute "read_file" {:path "/mnt/mine/who.md"} (tool-context world))))
                    "nor seen where no chat is known"))
              (testing "nor by another chat's shell"
                (doseq [who ["ada" "bo"]]
                  (is (= who (:stdout (bash/run {:spindel-ctx world :chat-id who :who who}
                                                "cat /mnt/mine/who.md"))))))))
          (finally (fs/delete-tree home)))))))

(deftest providers-that-have-nothing-or-fail-mount-nothing
  (with-world
    (fn [{:keys [world dir]}]
      (let [chat? (atom false)]
        (with-provider ::broken (fn [_] (throw (ex-info "broken provider" {})))
          (fn []
            (with-provider ::chat-only {:per :chat} (fn [{:keys [chat-ctx]}]
                                                      (when chat-ctx
                                                        (reset! chat? true)
                                                        {"/mnt/chat" (mounts/shared (fs.disk/make dir {:mount-at "/"}))}))
              (fn []
                (testing "a failing provider does not take the tools down"
                  (is (= "the workspace's own"
                         (:content (tools/execute "read_file" {:path "/own.md"} (tool-context world))))))
                (testing "a chat-scoped provider is asked only where a chat is known"
                  (is (= :error (:type (tools/execute "read_file" {:path "/mnt/chat/hello.md"} (tool-context world)))))
                  (is (= "from the mount"
                         (:content (tools/execute "read_file" {:path "/mnt/chat/hello.md"}
                                                  (tool-context world {:chat-ctx {:spindel-ctx world}})))))
                  (is @chat?))))))))))

(deftest a-room-provider-that-answered-nil-is-asked-again
  (with-world
    (fn [{:keys [world dir]}]
      (let [ready? (atom false)]
        (with-provider ::later (fn [_] (when @ready? {"/mnt/later" (mounts/shared (fs.disk/make dir {:mount-at "/"}))}))
          (fn []
            (is (= {} (mounts/mounts world {})))
            (reset! ready? true)
            (is (= #{"/mnt/later"} (set (keys (mounts/mounts world {})))))))))))

(deftest writes-under-a-mount-name-the-mount
  (with-world
    (fn [{:keys [world dir]}]
      (with-provider ::extra (fn [_] {"/mnt/extra" (mounts/shared (fs.disk/make dir {:mount-at "/"}))})
        (fn []
          (let [seen (atom [])
                ctx (tool-context world {:effect-boundary
                                         (fn [] {:handlers [(fn [effect next]
                                                              (swap! seen conj (:resource effect))
                                                              (next effect))]})})]
            (tools/workspace-write! ctx "/mnt/extra/a.md" "a")
            (tools/workspace-write! ctx "/own.md" "own")
            (is (= {:path "/mnt/extra/a.md" :mount "/mnt/extra"} (first @seen)))
            (is (= "/own.md" (:path (second @seen))))
            (is (not (contains? (second @seen) :mount)) "the workspace's own file names its repository")
            (testing "a compare-and-write refuses a mounted path"
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"under the mount /mnt/extra"
                                    (tools/workspace-write! ctx "/mnt/extra/a.md" "b" {:expect nil})))
              (is (= "a" (slurp (str (fs/path dir "a.md"))))))))))))

(deftest the-shell-s-git-works-with-mounts
  (with-world
    (fn [{:keys [world dir]}]
      (with-provider ::extra (fn [_] {"/mnt/extra" (mounts/shared (fs.disk/make dir {:mount-at "/"}))})
        (fn []
          (let [{:keys [stdout exit]} (bash/run {:spindel-ctx world :chat-id "git"} "git status; ls /mnt/extra")]
            (is (zero? exit) stdout)
            (is (str/includes? stdout "hello.md"))))))))

(deftest the-shell-sees-a-mount-that-appears-later
  (with-world
    (fn [{:keys [world dir]}]
      (let [ready? (atom false)]
        (with-provider ::later (fn [_] (when @ready? {"/mnt/later" (mounts/shared (fs.disk/make dir {:mount-at "/"}))}))
          (fn []
            (is (not (zero? (:exit (bash/run {:spindel-ctx world :chat-id "c"} "cat /mnt/later/hello.md")))))
            (reset! ready? true)
            (is (= "from the mount" (:stdout (bash/run {:spindel-ctx world :chat-id "c"} "cat /mnt/later/hello.md"))))))))))

(deftest a-fork-changes-a-mounted-version-only-on-write
  (with-world
    (fn [{:keys [world]}]
      (memory-system! world)
      (tw/with-room! {:ctx world}
        (fn [_]
          (with-provider ::memory (fn [_] {"/memories/team" "memory-test"})
            (fn []
              (let [fork (tw/fork! world {})
                    ctx (tool-context (:world fork))]
                (is (= "the workspace's own" (:content (tools/execute "read_file" {:path "/own.md"} ctx))))
                (is (not (contains? @(stores/changes (:world fork)) "memory-test")) "reading the workspace leaves it alone")
                (tools/execute "write_file" {:path "/memories/team/b.md" :content "b"} ctx)
                (is (contains? @(stores/changes (:world fork)) "memory-test"))
                (tw/discard! fork)))))))))

(deftest a-failing-provider-is-asked-again
  (with-world
    (fn [{:keys [world dir]}]
      (let [calls (atom 0)]
        (with-provider ::flaky (fn [_] (when (= 1 (swap! calls inc)) (throw (ex-info "transient" {})))
                                 {"/mnt/flaky" (mounts/shared (fs.disk/make dir {:mount-at "/"}))})
          (fn []
            (is (= {} (mounts/mounts world {})))
            (is (= #{"/mnt/flaky"} (set (keys (mounts/mounts world {})))))
            (mounts/mounts world {})
            (is (= 2 @calls) "a kept answer is not asked for again")))))))

(deftest the-drive-mounts-once-the-room-has-one
  (with-world
    (fn [{:keys [world]}]
      (memory-system! world)
      (let [drive (atom nil)]
        (with-redefs [drive/room-drive-system-id (fn [_] @drive)]
          (drive-integration/install-mounts!)
          (try
            (is (= {} (mounts/mounts world {:room-id (random-uuid)})) "no drive yet: nothing mounted, none made")
            (reset! drive "memory-test")
            (let [rid (random-uuid)]
              (is (= #{"/drive"} (set (keys (mounts/mounts world {:room-id rid})))))
              (is (= {:mount "/drive" :system "memory-test"}
                     (mounts/owning-mount (mounts/filesystem world (g/current-workspace world) {:room-id rid})
                                          "/drive/x.md"))))
            (finally (mounts/unregister! :dvergr.drive.integration/drive))))))))

(deftest the-trunk-policy-checks-writes-under-a-mount-against-its-system
  (let [hook @#'srooms/trunk-write-policy-hook
        before @hook
        rid (random-uuid)]
    (try
      (srooms/set-trunk-write-policy! (constantly :fork-only))
      (with-redefs [sdb/systems-for-room (constantly [{:system {:system/id 1 :system/type :data}}
                                                      {:system {:system/id 2 :system/type :repo}}])
                    srooms/trunk-write-refusal (fn [_ _ sid] (str "refused " sid))]
        (let [refusal #(srooms/effect-write-refusal nil rid %)]
          (is (nil? (refusal {:effect :fs/read :resource {:path "/m/a" :mount "/m" :system-id 1}})) "a read")
          (is (= "refused 1" (refusal {:effect :fs/write :resource {:path "/m/a" :mount "/m" :system-id 1}})))
          (is (nil? (refusal {:effect :fs/write :resource {:path "/m/a" :mount "/m"}})) "a shared mount")
          (is (= "refused 2" (refusal {:effect :fs/write :resource {:path "/a"}})) "the workspace's repository")))
      (finally (reset! hook before)))))

(deftest a-repository-can-be-the-initial-working-directory
  (with-world
    (fn [{:keys [world]}]
      (with-notes world
        (fn [_]
          (with-provider ::notes
            (fn [_] {"/notes" (mounts/repository "notes-test" {:working-directory? true})})
            (fn []
              (let [ctx (tool-context world)
                    interpreter (sci world)
                    shell #(bash/run {:spindel-ctx world} %)]
                (is (= "/notes" (:cwd ctx)))
                (is (= :success (:type (tools/execute "write_file" {:path "a.md" :content "draft"} ctx))))
                (is (= "draft" (eval-in world interpreter "(slurp \"a.md\")")))
                (is (= "draft" (eval-in world interpreter "(slurp (first (babashka.fs/list-dir \".\")))")))
                (is (= "draft" (str/trim (:stdout (shell "cat a.md")))))
                (testing "file functions answer with an absolute path when given one, as babashka.fs does"
                  (is (= ["/notes/a.md"] (eval-in world interpreter "(mapv str (babashka.fs/glob \"/notes\" \"a*\"))")))
                  (is (= ["a.md"] (eval-in world interpreter "(mapv str (babashka.fs/glob \".\" \"a*\"))")))
                  (is (some #{"/notes/a.md"} (eval-in world interpreter "(mapv str (babashka.fs/list-dir \"/notes\"))")))
                  (is (= "/notes/a.md" (eval-in world interpreter "(str (babashka.fs/absolutize \"a.md\"))")))
                  (is (= "a.md" (eval-in world interpreter "(str (babashka.fs/relativize \"/notes\" (first (babashka.fs/glob \"/notes\" \"a*\"))))"))))
                (testing "a document or image is read from the same directory"
                  (is (= "draft" (some-> (bash/read-file {:spindel-ctx world} "a.md") (String. "UTF-8"))))
                  (is (= "draft" (some-> (bash/read-file {:spindel-ctx world} "/notes/a.md") (String. "UTF-8"))))
                  (is (nil? (bash/read-file {:spindel-ctx world} "own.md"))))
                (is (= "the workspace's own" (eval-in world interpreter "(slurp \"/own.md\")")))
                (is (zero? (:exit (shell "cd /"))))
                (is (= "/" (str/trim (:stdout (shell "pwd")))))
                (is (= "draft" (:content (tools/execute "read_file" {:path "a.md"} ctx))))))))))))

(deftest a-fork-can-start-without-its-parents-project
  (with-world
    (fn [{:keys [world]}]
      (with-notes world
        (fn [_]
          (tw/with-room! {:ctx world}
            (fn [_]
              (let [refusal (atom :denied)]
                (with-provider ::notes
                  {:admit (fn [{w :world}]
                            (or (identical? w world)
                                (when-let [reason @refusal]
                                  (throw (ex-info "No project access" {:reason reason})))))}
                  (fn [_] {"/notes" (mounts/repository "notes-test" {:working-directory? true})})
                  (fn []
                    (is (= "/notes" (:cwd (tool-context world))))
                    (let [fork (tw/fork! world {})
                          child (:world fork)]
                      (try
                        (let [interpreter (sci child)]
                          (is (= "the workspace's own" (eval-in child interpreter "(slurp \"own.md\")")))
                          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No project access"
                                                (eval-in child interpreter "(slurp \"/notes/a.md\")"))))
                        (reset! refusal nil)
                        (is (nil? (mounts/initial-directory (mounts/mounts child {}))))
                        (reset! refusal :provider-error)
                        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No project access"
                                              (mounts/initial-directory (mounts/mounts child {}))))
                        (is (= "/notes" (:cwd (tool-context world))))
                        (finally (tw/discard! fork))))))))))))))

(deftest conflicting-working-directories-fail-before-use
  (with-world
    (fn [{:keys [world]}]
      (with-notes world
        (fn [_]
          (let [m (mounts/repository "notes-test" {:working-directory? true})]
            (with-provider ::notes
              (fn [_] {"/first" m "/second" m})
              (fn []
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Multiple mounts"
                                      (tool-context world)))))))))))

(deftest mounted-git-reads-the-world-repository-under-current-admission
  (with-world
    (fn [{:keys [world]}]
      (with-notes world
        (fn [conn]
          (repo/write! conn "draft.md" (.getBytes "before\n" "UTF-8"))
          (repo/stage-all! conn)
          (repo/commit! conn {:message "notes only" :author "test"})
          (let [allowed? (atom true)
                run #(bash/run {:spindel-ctx world} %)]
            (with-provider ::notes {:admit (fn [_] @allowed?)}
              (fn [_] {"/notes" (mounts/repository "notes-test" {:git-read? true})})
              (fn []
                (is (= "/notes" (:cwd (run "cd /notes"))))
                (is (zero? (:exit (run "echo after > draft.md"))))
                (is (str/includes? (:stdout (run "git status --short")) "draft.md"))
                (is (str/includes? (:stdout (run "git log --oneline")) "notes only"))
                (is (str/includes? (:stdout (run "git diff -- draft.md")) "+after"))
                (is (not (zero? (:exit (run "git add draft.md")))))
                (reset! allowed? false)
                (is (not (zero? (:exit (run "git log --oneline")))))))))))))

(deftest programs-run-in-the-mounted-repository
  (if-not @@#'jail/available?
    (ts/skip! "no bubblewrap")
    (with-world
      (fn [{:keys [world]}]
        (with-notes world
          (fn [conn]
            (repo/write! conn "a.txt" (.getBytes "a" "UTF-8"))
            (let [run #(bash/run {:spindel-ctx world} %)
                  allowed (atom {:commands ["python3"]})
                  read-only? (atom false)
                  ended (atom [])]
              (jail/register! ::test (fn [_] (some-> @allowed (assoc :on-exit #(swap! ended conj %)))))
              (try
                (with-provider ::notes {:admit (fn [{:keys [action]}] (or (= :read action) (not @read-only?)))}
                  (fn [_] {"/notes" (mounts/repository "notes-test" {:git-read? true})})
                  (fn []
                    (run "cd /notes")
                    (let [{:keys [exit stdout stderr]} (run "python3 -c \"import os; print(os.getcwd(), os.listdir('/'), os.listdir('.')); open('b.txt','w').write('b')\"")]
                      (is (zero? exit) stderr)
                      (is (str/starts-with? stdout "/notes "))
                      (is (str/includes? stdout "'a.txt'"))
                      (is (not (str/includes? stdout "home")) "the room's own worktree is not there"))
                    (is (= "b" (str/trim (:stdout (run "cat /notes/b.txt")))))
                    (is (set/subset? #{"/a.txt" "/b.txt"} (set (keys (:tree (first @ended))))))
                    (is (= (:content (get (repo/tree conn :worktree) "b.txt")) (get-in (first @ended) [:tree "/b.txt"])))
                    (is (= "red" (str/trim (:stdout (run "python3 -c \"print('\\033[31mred\\033[0m')\"")))) "without colors")
                    (testing "a repository that can only be read keeps nothing"
                      (reset! read-only? true)
                      (let [{:keys [stderr]} (run "python3 -c \"open('c.txt','w').write('c')\"")]
                        (is (str/includes? stderr "c.txt (read-only)")))
                      (is (not (contains? (repo/tree conn :worktree) "c.txt"))))
                    (testing "what is allowed holds from the next command on"
                      (reset! allowed {:commands []})
                      (is (not (zero? (:exit (run "python3 -c 1"))))))))
                (finally (jail/unregister! ::test))))))))))

(deftest a-review-reads-the-helpers-file-with-the-hirers-current-grant
  (with-world
    (fn [{:keys [world]}]
      (with-notes world
        (fn [_]
          (tw/with-room! {:ctx world}
            (fn [_]
              (let [can-read? (atom true) reads (atom [])]
                (with-provider ::review
                  {:admit (fn [request]
                            (if (identical? world (:world request))
                              (do (swap! reads conj (select-keys request [:action :path])) @can-read?)
                              true))}
                  (fn [_] {"/notes" (mounts/repository "notes-test")})
                  (fn []
                    (let [base (g/filesystem (g/current-workspace world))
                          fork (tw/fork! world {})
                          child (:world fork)
                          read-as #(mounts/read-review-file base world {} child % "/notes/a.md")]
                      (try
                        (is (nil? (read-as {"/notes" :fork})))
                        (is (not (contains? @(stores/changes child) "notes-test")))
                        (is (= :success (:type (tools/execute "write_file" {:path "/notes/a.md" :content "draft"}
                                                              (tool-context child)))))
                        (let [room {:ctx child :fork-handle fork}
                              edits (#'forks/pending-repositories room)
                              token (forks/state-token room)]
                          (is (= ["a.md"] (mapv :path (get edits "notes-test"))))
                          (is (= :success (:type (tools/execute "write_file" {:path "/notes/a.md" :content "revised"}
                                                                (tool-context child)))))
                          (is (not= token (forks/state-token room))
                              "another edit to the same path changes the reviewed state"))
                        (is (nil? (read-as {})))
                        (is (nil? (read-as {"/notes" :read})))
                        (is (empty? @reads))
                        (is (= "revised" (read-as {"/notes" :fork})))
                        (is (= (repeat 2 {:action :read :path "/a.md"}) @reads))
                        (reset! can-read? false)
                        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not readable" (read-as {"/notes" :fork})))
                        (finally (tw/discard! fork))))))))))))))

(deftest required-providers-fail-closed-at-composition
  (with-world
    (fn [{:keys [world dir]}]
      (let [fs (fs.disk/make dir {:mount-at "/"})
            mount {"/catalog" (mounts/shared fs)}
            reason (fn []
                     (try (mounts/mounts world {:room-id (random-uuid) :chat-ctx {}}) nil
                          (catch clojure.lang.ExceptionInfo e
                            (is (= ::mounts/unavailable (:type (ex-data e))))
                            (:reason (ex-data e)))))]
        (doseq [per [:room :chat]]
          (let [answer (atom nil)]
            (with-provider ::required {:per per :required? true}
              (fn [_] (if (= :fail @answer) (throw (ex-info "catalog unavailable" {})) @answer))
              (fn []
                (is (nil? (reason)) "No mounts requested")
                (reset! answer :fail)
                (is (= :provider-failed (reason)))
                (reset! answer {"relative" "unknown"})
                (is (= :provider-invalid (reason)))
                (reset! answer {"/catalog" "unknown"})
                (is (= :mount-unavailable (reason)))
                (reset! answer mount)
                (with-provider ::earlier (constantly mount)
                  (fn [] (is (= :mount-conflict (reason)))))
                (is (identical? fs (get (mounts/mounts world {:chat-ctx {}}) "/catalog"))
                    "A provider can recover")))))))))

(deftest static-shared-mounts-use-one-token-per-provider-and-object
  (with-world
    (fn [{:keys [world dir]}]
      (let [shared (fs.disk/make dir {:mount-at "/"})
            tokens #(filter (fn [[id]] (= ::static id)) (keys @@#'mounts/shared-registry))]
        (with-provider ::static (fn [_] {"/catalog" (mounts/shared shared)})
          (fn []
            (dotimes [_ 6]
              (is (identical? shared (get (mounts/mounts world {:room-id (random-uuid)}) "/catalog"))))
            (is (= 1 (count (tokens))))))
        (is (empty? (tokens)))))))
