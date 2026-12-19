(ns dvergr.sandbox.mounts-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [dvergr.intake.bash :as bash]
            [dvergr.principal :as principal]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.mounts :as mounts]
            [dvergr.substrate.geschichte :as g]
            [dvergr.substrate.systems :as systems]
            [dvergr.tools :as tools]
            [muschel.fs.disk :as fs.disk]
            [org.replikativ.spindel.core :as spindel]
            [org.replikativ.spindel.yggdrasil :as ygg]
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

(defn- with-provider [id f body]
  (mounts/register! id f)
  (try (body) (finally (mounts/unregister! id))))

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
      (with-provider ::extra (fn [_] {"/mnt/extra" (fs.disk/make dir {:mount-at "/"})})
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

(deftest a-fork-resolves-its-own-mounts
  (with-world
    (fn [{:keys [world dir]}]
      (let [asked (atom [])]
        (with-provider ::extra (fn [{w :world}]
                                 (swap! asked conj w)
                                 {"/mnt/extra" (fs.disk/make dir {:mount-at "/"})})
          (fn []
            (tools/execute "read_file" {:path "/mnt/extra/hello.md"} (tool-context world))
            (tools/execute "read_file" {:path "/mnt/extra/hello.md"} (tool-context world))
            (is (= [world] @asked) "a world resolves its mounts once")
            (let [child (:world (ygg/fork! world {}))]
              (is (= "from the mount"
                     (:content (tools/execute "read_file" {:path "/mnt/extra/hello.md"} (tool-context child)))))
              (is (= [world child] @asked) "the fork asks again, with its own world"))))))))

(deftest providers-that-have-nothing-or-fail-mount-nothing
  (with-world
    (fn [{:keys [world dir]}]
      (let [chat? (atom false)]
        (with-provider ::broken (fn [_] (throw (ex-info "broken provider" {})))
          (fn []
            (with-provider ::chat-only (fn [{:keys [chat-ctx]}]
                                         (when chat-ctx
                                           (reset! chat? true)
                                           {"/mnt/chat" (fs.disk/make dir {:mount-at "/"})}))
              (fn []
                (testing "a failing provider does not take the tools down"
                  (is (= "the workspace's own"
                         (:content (tools/execute "read_file" {:path "/own.md"} (tool-context world))))))
                (testing "a provider that answered nil is asked again where it has its context"
                  (is (= :error (:type (tools/execute "read_file" {:path "/mnt/chat/hello.md"} (tool-context world)))))
                  (is (= "from the mount"
                         (:content (tools/execute "read_file" {:path "/mnt/chat/hello.md"}
                                                  (tool-context world {:chat-ctx {:spindel-ctx world}})))))
                  (is @chat?))))))))))

(deftest writes-under-a-mount-name-the-mount
  (with-world
    (fn [{:keys [world dir]}]
      (with-provider ::extra (fn [_] {"/mnt/extra" (fs.disk/make dir {:mount-at "/"})})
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
