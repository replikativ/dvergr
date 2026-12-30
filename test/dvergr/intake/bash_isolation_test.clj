(ns dvergr.intake.bash-isolation-test
  "End-to-end validation of the fully virtual Geschichte sandbox."
  (:require [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [dvergr.test-world :as tw]
            [dvergr.intake.bash :as b]
            [dvergr.test-support :as ts]
            [dvergr.substrate.systems :as systems]
            [dvergr.discourse :as d]
            [dvergr.room.registry :as rreg]
            [dvergr.rooms.forks :as forks]
            [dvergr.rooms.world :as world]
            [geschichte.repo :as repo]
            [org.replikativ.spindel.stores :as stores]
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
  ;; Run shell commands in a private workspace with a retained parent.
  (tw/with-room! {:systems {"room-repo-shell" {:type :repo :files {"README" "Workspace fixture"}}}}
    (fn [root]
      (let [room (d/fork-room root {:isolation :ctx :clone-participants? false})]
        (try
          (binding [*room* room] (test-fn))
          (finally
            (doseq [fork (filter #(= (:id room) (:parent-id %)) (rreg/list-rooms))]
              (d/discard fork))
            (d/discard room)))))))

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
        cut (stores/versions parent)]
    (doseq [pinned? [false true]]
      (let [fork (d/fork-room *room* {:isolation :ctx :clone-participants? false})
            state (when pinned? (:state (forks/review fork)))]
        (is (empty? (systems/held (:ctx fork))))
        (is (empty? @(stores/changes (:ctx fork))))
        (is (= cut (stores/versions parent)))
        (is (:ok? (forks/merge! fork :expect-state state)))
        (is (= cut (stores/versions parent)))))))

(defn- prepare-new-file!
  "Approve only the addition of the known file on the latest parent.
   Neither the child's inherited dirty files nor any refs are copied."
  [parent fork]
  (let [h (world/host (:ctx parent))
        changes (stores/changes (:ctx fork))
        {:keys [changes holder]} @(stores/retain! changes)
        review (world/frozen! h parent (random-uuid) :reviewer changes holder (set (keys @changes)) #{})
        resolve! (fn [{:keys [before target after writer]}]
                   (when (or (repo/read (delay before) "new.txt") (repo/read (delay target) "new.txt"))
                     (throw (ex-info "Destination is no longer absent" {})))
                   (repo/write! writer "new.txt" (repo/read (delay after) "new.txt"))
                   (repo/stage! writer ["new.txt"])
                   (repo/commit! writer {:message "Accept reviewed addition"}))]
    (try
      (let [prepared (world/prepare! h parent review resolve!)
            prepared-holder (:holder @(:retention prepared))]
        (try
          (is (thrown? clojure.lang.ExceptionInfo (world/land! h parent prepared (:state review))))
          (is (= :landed (:status (world/land! h parent prepared (:state prepared)))))
          (finally
            (world/release-review! h prepared)
            (is (= :deleted (:status (stores/await-closed prepared-holder 1000)))))))
      (finally
        (world/release-review! h review)
        (is (= :deleted (:status (stores/await-closed (stores/close! holder) 10000))))))))

(deftest a-parent-commit-requires-a-new-review-of-the-inherited-edit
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
      (let [error (try (d/merge-room *room* fork (forks/workspace-merge-guard *room* fork))
                       (catch clojure.lang.ExceptionInfo e e))]
        (is (= ::d/merge-refused (:type (ex-data error))))
        (is (false? (:landed? (ex-data error)))))
      (is (not= 0 (:exit (bash parent "cat new.txt"))))
      (prepare-new-file! *room* fork)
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
            lock (g/workspace-lock (g/current-workspace (:ctx fork)))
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

(deftest an-unrelated-commit-requires-preparation-on-a-moving-parent
  (let [parent (chat-on (:ctx *room*))]
    (is (= 0 (:exit (bash parent "echo inherited > shared.txt"))))
    (let [fork (d/fork-room *room* {:isolation :ctx :clone-participants? false})
          child (chat-on (:ctx fork))]
      (is (= 0 (:exit (bash parent "echo replacement > shared.txt && git add . && git commit -m replacement"))))
      (is (= 0 (:exit (bash child "echo child > new.txt && git add new.txt && git commit -m child"))))
      (let [error (try (d/merge-room *room* fork) (catch clojure.lang.ExceptionInfo e e))]
        (is (= ::d/merge-refused (:type (ex-data error))))
        (is (false? (:landed? (ex-data error)))))
      (is (= "replacement" (:stdout (bash parent "cat shared.txt"))))
      (is (not= 0 (:exit (bash parent "cat new.txt"))))
      (prepare-new-file! *room* fork)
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

(deftest discard-releases-the-private-version
  (let [fork (d/fork-room *room* {:isolation :ctx :clone-participants? false})
        child (chat-on (:ctx fork))
        parent (:ctx *room*)
        cut (stores/versions parent)
        holder (stores/holder (:ctx fork))]
    (is (= 0 (:exit
              (bash child "echo throwaway > t.txt && git add . && git commit -m wip"))))
    (is (not= cut (stores/versions (:ctx fork))))
    (d/discard fork)
    (is (= :deleted (:status (stores/await-closed holder 10000))))
    (is (= cut (stores/versions parent)))))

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
