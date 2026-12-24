(ns dvergr.intake.bash-isolation-test
  "End-to-end validation of the fully virtual Geschichte sandbox."
  (:require [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [datahike.api :as dh]
            [dvergr.intake.bash :as b]
            [dvergr.test-support :as ts]
            [dvergr.catalog.workspace :as workspace]
            [dvergr.discourse :as d]
            [dvergr.room.registry :as rreg]
            [dvergr.rooms.forks :as forks]
            [dvergr.runtime.ctx :as ctx]
            [dvergr.substrate.geschichte :as g]
            [muschel.fs :as mfs]))

(defn- chat-on [spindel-ctx]
  {:spindel-ctx spindel-ctx :chat-id (random-uuid) :title "test"})

(defn- bash [chat-ctx command]
  (let [result (b/run chat-ctx command)]
    {:exit (:exit result)
     :stdout (str/trim (or (:stdout result) ""))
     :stderr (str/trim (or (:stderr result) ""))
     :cwd (:cwd result)}))

(def ^:dynamic *room* nil)

(defn- with-sandbox [test-fn]
  (let [room (d/make-room {:ctx (ctx/world) :id (keyword (str "shell-" (random-uuid)))})]
    (try
      (let [conn (workspace/open-memory-workspace! room)
            cfg (:config @conn)]
        (try
          (workspace/seed! room {"/README" "Workspace fixture"})
          (binding [*room* room] (test-fn))
          (finally (try
                     ;; Forks a test left unsettled would stay registered
                     ;; until the room's world ends; discard them first.
                     (doseq [fork (filter #(= (:id room) (:parent-id %)) (rreg/list-rooms))]
                       (d/discard fork))
                     (d/close-room! room)
                     (finally (dh/release conn) (dh/delete-database cfg))))))
      (finally (d/close-room! room)))))

(use-fixtures :each with-sandbox)

(deftest room-shell-is-a-virtual-geschichte-root
  (let [chat (chat-on (:ctx *room*))
        workspace (g/current-workspace (:ctx *room*))]
    (is (some? workspace))
    (is (= "main" (:stdout (bash chat "git branch --show-current"))))
    (is (nil? (mfs/physical-path (g/filesystem workspace) "/")))
    (is (re-find #"AGENTS.md|README" (:stdout (bash chat "ls"))))
    (testing "an explicit host for this workspace uses its existing session"
      (let [host (b/make-host {:workspace workspace})]
        (is (= 0 (:exit (b/run chat "export DVERGR_SESSION_PROBE=managed" :host host))))
        (is (= "managed" (:stdout (bash chat "echo $DVERGR_SESSION_PROBE"))))))))

(deftest fork-has-an-independent-virtual-workspace-on-the-same-logical-branch
  (let [parent (chat-on (:ctx *room*))
        fork (d/fork-room *room* {:isolation :ctx :clone-participants? false})
        child (chat-on (:ctx fork))
        parent-id (:id (g/current-workspace (:ctx *room*)))
        child-id (:id (g/current-workspace (:ctx fork)))]
    (is (= "main" (:stdout (bash parent "git branch --show-current"))))
    (is (= "main" (:stdout (bash child "git branch --show-current"))))
    (is (not= parent-id child-id))
    (is (= "/" (:cwd (bash child "pwd"))))))

(deftest writes-in-fork-do-not-leak-to-parent
  (let [parent (chat-on (:ctx *room*))
        fork (d/fork-room *room* {:isolation :ctx :clone-participants? false})
        child (chat-on (:ctx fork))]
    (is (= 0 (:exit (bash child "echo hello > side.txt"))))
    (is (= "hello" (:stdout (bash child "cat side.txt"))))
    (is (not= 0 (:exit (bash parent "cat side.txt"))))))

(deftest parent-writes-after-fork-are-not-visible-in-frozen-child
  (let [parent (chat-on (:ctx *room*))
        fork (d/fork-room *room* {:isolation :ctx :clone-participants? false})
        child (chat-on (:ctx fork))]
    (is (= 0 (:exit (bash parent "echo parent > parent.txt"))))
    (is (not= 0 (:exit (bash child "cat parent.txt"))))))

(deftest merge-publishes-child-commit-to-parent
  (let [parent (chat-on (:ctx *room*))
        fork (d/fork-room *room* {:isolation :ctx :clone-participants? false})
        child (chat-on (:ctx fork))]
    (is (= 0 (:exit
              (bash child "echo merged > merged.txt && git add . && git commit -m wip"))))
    (is (not= 0 (:exit (bash parent "cat merged.txt"))))
    (d/merge-room *room* fork)
    (is (= "merged" (:stdout (bash parent "cat merged.txt"))))))

(deftest merging-an-unused-workspace-does-not-open-it
  (let [parent (:ctx *room*)
        conn (:conn (g/current-workspace parent))
        branches (dh/branches conn)]
    (doseq [pinned? [false true]]
      (let [fork (d/fork-room *room* {:isolation :ctx :clone-participants? false})
            state (when pinned? (:state (forks/review fork)))]
        (is (nil? (g/held-workspace (:ctx fork))))
        (is (= branches (dh/branches conn)))
        (is (:ok? (forks/merge! fork :expect-state state)))
        (is (= branches (dh/branches conn)))))))

(deftest merge-accepts-a-parent-that-committed-the-inherited-edit
  (let [parent (chat-on (:ctx *room*))]
    (is (= 0 (:exit (bash parent "echo inherited > shared.txt"))))
    (let [fork (d/fork-room *room* {:isolation :ctx :clone-participants? false})
          child (chat-on (:ctx fork))]
      (is (= "inherited" (:stdout (bash child "cat shared.txt"))))
      (is (= 0 (:exit (bash parent "git add . && git commit -m inherited"))))
      (is (= 0 (:exit (bash child "echo child > new.txt && git add . && git commit -m child"))))
      (let [error (try (d/merge-room *room* fork) nil
                       (catch clojure.lang.ExceptionInfo error error))]
        (is (= ::g/inherited-edits-need-lock (:type (ex-data error)))))
      (d/merge-room *room* fork (forks/workspace-merge-guard *room* fork))
      (is (= "child" (:stdout (bash parent "cat new.txt"))))
      (is (= "inherited" (:stdout (bash parent "cat shared.txt")))))))

(deftest refused-worktree-merge-preserves-the-reviewed-child
  (let [parent (chat-on (:ctx *room*))]
    (is (= 0 (:exit (bash parent "echo inherited > shared.txt"))))
    (let [fork (d/fork-room *room* {:isolation :ctx :clone-participants? false})
          child (chat-on (:ctx fork))]
      (is (= 0 (:exit (bash child "echo child > new.txt"))))
      (is (= 0 (:exit (bash parent "echo replacement > shared.txt && git add . && git commit -m replacement"))))
      (let [state (forks/state-token fork)
            head (:stdout (bash child "git rev-parse HEAD"))
            dirty (forks/uncommitted fork)
            lock (g/workspace-lock (:conn (g/current-workspace (:ctx fork))))
            check-basis! g/assert-publication-basis!]
        (is (seq dirty))
        (doseq [expected [state nil]]
          (let [result (with-redefs [g/assert-publication-basis!
                                     (fn [& args]
                                       (when (= :worktree (last args))
                                         (is (Thread/holdsLock lock)))
                                       (apply check-basis! args))]
                         (forks/merge! fork :expect-state expected))]
            (is (false? (:ok? result)))
            (is (re-find #"diverged from the inherited workspace edits" (str (:error result)))))
          (is (= head (:stdout (bash child "git rev-parse HEAD"))))
          (is (= dirty (forks/uncommitted fork)))
          (is (= state (forks/state-token fork))))))))

(deftest merge-without-a-workspace-lock-can-publish-an-unrelated-commit
  (let [parent (chat-on (:ctx *room*))]
    (is (= 0 (:exit (bash parent "echo inherited > shared.txt"))))
    (let [fork (d/fork-room *room* {:isolation :ctx :clone-participants? false})
          child (chat-on (:ctx fork))]
      (is (= 0 (:exit (bash parent "echo replacement > shared.txt && git add . && git commit -m replacement"))))
      (is (= 0 (:exit (bash child "echo child > new.txt && git add new.txt && git commit -m child"))))
      (d/merge-room *room* fork)
      (is (= "replacement" (:stdout (bash parent "cat shared.txt"))))
      (is (= "child" (:stdout (bash parent "cat new.txt")))))))

(deftest merge-refuses-inherited-edits-in-a-reverted-intermediate-commit
  (let [parent (chat-on (:ctx *room*))]
    (is (= 0 (:exit (bash parent "echo inherited > shared.txt"))))
    (let [fork (d/fork-room *room* {:isolation :ctx :clone-participants? false})
          child (chat-on (:ctx fork))]
      (is (= 0 (:exit (bash parent "rm shared.txt"))))
      (is (= 0 (:exit (bash child "git add shared.txt && git commit -m intermediate"))))
      (is (= 0 (:exit (bash child "git rm shared.txt && git commit -m revert"))))
      (let [error (try (d/merge-room *room* fork) nil
                       (catch clojure.lang.ExceptionInfo error error))]
        (is (= ::g/inherited-edits-need-lock (:type (ex-data error))))
        (is (= ["shared.txt"] (:paths (ex-data error))))))))

(deftest refused-history-merge-leaves-unrelated-child-work-uncommitted
  (let [parent (chat-on (:ctx *room*))]
    (is (= 0 (:exit (bash parent "echo inherited > shared.txt"))))
    (let [fork (d/fork-room *room* {:isolation :ctx :clone-participants? false})
          child (chat-on (:ctx fork))]
      (is (= 0 (:exit (bash parent "rm shared.txt"))))
      (is (= 0 (:exit (bash child "git add shared.txt && git commit -m intermediate"))))
      (is (= 0 (:exit (bash child "git rm shared.txt && git commit -m revert"))))
      (is (= 0 (:exit (bash child "echo pending > new.txt"))))
      (let [state (forks/state-token fork)
            dirty (forks/uncommitted fork)]
        (is (= ["new.txt"] (mapv :path dirty)))
        (doseq [expected [state nil]]
          (let [result (forks/merge! fork :expect-state expected)]
            (is (false? (:ok? result)))
            (is (re-find #"diverged from the inherited workspace edits" (str (:error result)))))
          (is (= dirty (forks/uncommitted fork)))
          (is (= state (forks/state-token fork))))))))

(deftest force-merge-cannot-publish-inherited-edits-that-the-parent-replaced
  (let [parent (chat-on (:ctx *room*))]
    (is (= 0 (:exit (bash parent "echo inherited > shared.txt"))))
    (let [fork (d/fork-room *room* {:isolation :ctx :clone-participants? false})
          child (chat-on (:ctx fork))]
      (is (= 0 (:exit (bash parent "echo replacement > shared.txt && git add . && git commit -m replacement"))))
      (is (= 0 (:exit (bash child "echo child > new.txt && git add . && git commit -m child"))))
      (let [error (try (d/merge-room *room* fork (assoc (forks/workspace-merge-guard *room* fork) :force? true)) nil
                       (catch clojure.lang.ExceptionInfo error error))]
        (is (= ::g/inherited-edits-diverged (:type (ex-data error))))
        (is (= ["shared.txt"] (:paths (ex-data error)))))
      (is (= "replacement" (:stdout (bash parent "cat shared.txt"))))
      (is (not= 0 (:exit (bash parent "cat new.txt")))))))

(deftest discard-removes-the-datahike-workspace
  (let [fork (d/fork-room *room* {:isolation :ctx :clone-participants? false})
        child (chat-on (:ctx fork))
        branch (second (:id (g/current-workspace (:ctx fork))))
        parent-conn (:conn (g/current-workspace (:ctx *room*)))]
    (is (= 0 (:exit
              (bash child "echo throwaway > t.txt && git add . && git commit -m wip"))))
    (is (contains? (set (dh/branches parent-conn)) branch))
    (d/discard fork)
    (is (not (contains? (set (dh/branches parent-conn)) branch)))))

(deftest virtual-root-refuses-host-paths
  (let [result (bash (chat-on (:ctx *room*)) "cat /etc/passwd")]
    (is (not= 0 (:exit result)))
    (is (re-find #"No such file" (:stderr result)))))

(deftest output-is-bounded-as-it-is-produced
  (let [chat (chat-on (:ctx *room*))
        r (b/run chat "for i in $(seq 1 20000); do echo line-$i-of-some-output; done" :max-out 1000)]
    (testing "the agent sees the start, marked as cut"
      (is (str/starts-with? (:stdout r) "line-1-of-some-output"))
      (is (str/ends-with? (:stdout r) "[...truncated]"))
      (is (< (count (:stdout r)) 1100))
      (is (true? (:truncated? r))))
    (testing "the rest was counted, not kept"
      (is (< 400000 (get-in r [:output-bytes :stdout]))))
    (testing "small output is whole"
      (let [s (b/run chat "echo hi")]
        (is (= "hi\n" (:stdout s)))
        (is (false? (:truncated? s)))))))
(deftest the-shell-has-no-network
  (let [chat (chat-on (:ctx *room*))]
    (doseq [cmd ["curl -s https://example.com" "sh -c 'curl -s https://example.com'"
                 "echo https://example.com | xargs curl -s" "wget -q -O - https://example.com"]]
      (let [r (b/run chat cmd)]
        (is (not (re-find #"(?i)example domain" (str (:stdout r)))) cmd)
        (is (not (zero? (:exit r))) cmd)))))

(deftest jailed-programs-work-on-the-virtual-worktree
  (let [installed? (zero? (:exit (shell/sh "sh" "-c" "command -v bwrap && test -x /usr/bin/python3")))
        probe (when installed?
                (shell/sh "timeout" "5s" "bwrap" "--unshare-user" "--unshare-net"
                          "--ro-bind" "/" "/" "--" "/usr/bin/true"))]
    (cond
      (not installed?)
      (ts/skip! "jailed-programs: no bwrap or /usr/bin/python3")

      (re-find #"No permissions to create a new namespace|Operation not permitted" (or (:err probe) ""))
      (ts/skip! "jailed-programs: this host refuses unprivileged namespaces")

      (not (zero? (:exit probe)))
      (throw (ex-info "Bubblewrap namespace probe failed" probe))

      :else
      (let [chat (chat-on (:ctx *room*))
            mirror (.toFile (java.nio.file.Files/createTempDirectory "dvergr-jail-" (make-array java.nio.file.attribute.FileAttribute 0)))
            ws (g/current-workspace (:ctx *room*))
            h (b/make-host {:workspace ws :jail {:mirror mirror :current (atom {:commands ["python3"] :tasks-max 64})}})
            run #(b/run chat % :host h)]
        (run "echo 'print(open(\"in.txt\").read().upper())' > up.py; echo hello > in.txt; echo gone > old.txt")
        (testing "a jailed program reads the worktree and its writes and deletes come back"
          (let [r (run "python3 -c \"import os; open('out.txt','w').write(open('in.txt').read()*2); os.remove('old.txt')\"")]
            (is (zero? (:exit r)) (pr-str r)))
          (is (= "hello\nhello\n" (:stdout (run "cat out.txt"))))
          (is (not (zero? (:exit (run "cat old.txt")))) "deleted in the jail, deleted in the worktree")
          (is (= "HELLO\n\n" (:stdout (run "python3 up.py")))))
        (testing "the jail has no network and no home"
          (let [r (run "python3 -c \"import urllib.request; urllib.request.urlopen('https://example.com', timeout=5)\"")]
            (is (not (zero? (:exit r)))))
          (let [r (run (str "python3 -c \"import os; print(os.path.exists('" (System/getProperty "user.home") "'))\""))]
            (is (= "False\n" (:stdout r)) (pr-str r))))
        (testing "a command not on the jail's list is still refused"
          (is (not (zero? (:exit (run "node -e 1"))))))))))
