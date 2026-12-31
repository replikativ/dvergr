(ns dvergr.agent.world-test
  (:require [clojure.test :refer [deftest is]]
            [dvergr.agent.world :as world]
            [dvergr.test-world :as tw]
            [dvergr.discourse :as d]
            [dvergr.rooms.forks :as forks]
            [dvergr.substrate.geschichte :as workspace]
            [dvergr.system.rooms :as srooms]
            [geschichte.content :as content]
            [geschichte.repo :as repo]
            [muschel.fs :as fs]
            [org.replikativ.spindel.core :as spindel]))

(defn- with-parent [f]
  (tw/with-room! {:systems {"room-repo" {:type :repo :files {"old.txt" "remove" "keep.txt" "unchanged"}}}}
    (fn [root]
      (let [parent (d/fork-room root {:isolation :ctx :clone-participants? false})]
        (try (f parent)
             (finally (d/discard parent)))))))

(defn- pending-files! [room]
  (spindel/with-world (:ctx room)
    (let [filesystem (workspace/filesystem (workspace/current-workspace (:ctx room)))]
      (fs/mkdir filesystem "/out")
      (with-open [sink (fs/-open-sink filesystem "/out/run.bin" false)]
        (.write ^java.io.OutputStream sink (byte-array [0 -1 -128 10 42])))
      (fs/chmod filesystem "/out/run.bin" 0x81ED)
      (fs/delete filesystem "/old.txt"))))

(defn- tree [room]
  (spindel/with-world (:ctx room)
    (workspace/read-workspace! (workspace/current-workspace (:ctx room)) repo/worktree)))

(deftest automatic-settlement-commits-binary-mode-and-deletion-after-quiescence
  (with-parent
    (fn [parent]
      (let [w (world/open! parent (random-uuid) :automatic)]
        (try
          (pending-files! (:work w))
          (is (= #{"old.txt" "keep.txt"} (set (keys (tree parent)))))
          (is (seq (forks/workspace-changes (:work w))))
          (is (= {:status :merged} (world/settle! w :completed)))
          (let [after (tree parent)]
            (is (= #{"out/run.bin" "keep.txt"} (set (keys after))))
            (is (= 0x81ED (get-in after ["out/run.bin" :mode])))
            (spindel/with-world (:ctx parent)
              (is (= [0 -1 -128 10 42]
                     (workspace/read-workspace! (workspace/current-workspace (:ctx parent))
                                                #(vec (content/read-by-id % (get-in after ["out/run.bin" :content]))))))))
          (finally (when-not (d/settlement (:work w)) (d/discard (:work w)))))))))

(deftest sibling-writes-keep-the-reviewed-parent-version
  (with-parent
    (fn [parent]
      (let [a (world/open! parent (random-uuid) :automatic)
            b (world/open! parent (random-uuid) :automatic)]
        (try
          (doseq [[w path] [[a "/a.txt"] [b "/b.txt"]]]
            (let [ctx (:ctx (:work w))]
              (spindel/with-world ctx
                (fs/write-string! (workspace/filesystem (workspace/current-workspace ctx)) path path false))))
          (is (= :merged (:status (world/settle! a :completed))))
          (let [result (world/settle! b :completed)]
            (is (= [:review :parent-moved] ((juxt :status :reason) result)))
            (is (false? (:landed? (ex-data (:error result)))))
            (is (= :open (d/fork-status (:work b))))
            (is (= ["b.txt"] (mapv :path (mapcat :files (vals (forks/fork-diff (:work b)))))))
            (is (= #{"a.txt" "old.txt" "keep.txt"} (set (keys (tree parent))))))
          (finally
            (doseq [w [a b]]
              (when-not (d/settlement (:work w)) (d/discard (:work w))))))))))

(deftest dirty-parent-retains-fork-before-committing-any-of-its-work
  (with-parent
    (fn [parent]
      (let [w (world/open! parent (random-uuid) :automatic)]
        (try
          (pending-files! (:work w))
          (spindel/with-world (:ctx parent)
            (fs/write-string! (workspace/filesystem (workspace/current-workspace (:ctx parent))) "/dirty.txt" "parent change" false))
          (let [result (world/settle! w :completed)]
            (is (= :review (:status result)))
            (is (= :automatic-merge-failed (:reason result)))
            (is (= #{"old.txt" "keep.txt" "dirty.txt"} (set (keys (tree parent)))))
            (is (seq (forks/workspace-changes (:work w))))
            (is (contains? (tree (:work w)) "out/run.bin")))
          (finally (d/discard (:work w))))))))

(deftest permissions-are-rechecked-after-committing-before-substrate-merge
  (with-parent
    (fn [parent]
      (let [w (world/open! parent (random-uuid) :automatic)
            checks (atom [])]
        (try
          (pending-files! (:work w))
          (with-redefs [srooms/assert-merge-permitted!
                        (fn [_ _]
                          (swap! checks conj (boolean (seq (forks/workspace-changes (:work w)))))
                          (throw (ex-info "Grant revoked" {})))]
            (is (= :review (:status (world/settle! w :completed)))))
          ;; the merge's precheck commits the fork's working files first, then
          ;; checks the permission against what it would merge (port step 5c)
          (is (= [false] @checks) "the check sees the committed file changes")
          (is (= #{"old.txt" "keep.txt"} (set (keys (tree parent)))))
          (is (contains? (tree (:work w)) "out/run.bin"))
          (finally (d/discard (:work w))))))))

(deftest failed-and-cancelled-worlds-never-commit-or-merge-pending-files
  (doseq [status [:failed :cancelled]]
    (with-parent
      (fn [parent]
        (let [w (world/open! parent (random-uuid) :automatic)
              commits (atom 0)
              commit forks/commit-workspace!]
          (pending-files! (:work w))
          (with-redefs [forks/commit-workspace! (fn [& args] (swap! commits inc) (apply commit args))]
            (is (= {:status :discarded :reason status} (world/settle! w status))))
          (is (zero? @commits))
          (is (= #{"old.txt" "keep.txt"} (set (keys (tree parent))))))))))

(deftest absent-world-without-a-discard-receipt-is-not-successful-disposal
  (let [w (world/->RunWorld :absent nil {} :discard)]
    (with-redefs [d/discard-outcome (constantly {:outcome :gone})]
      (is (= {:status :recovery-required :reason :discard-unacknowledged}
             (world/settle! w :completed))))))

(deftest deferred-disposal-needs-positive-native-and-integration-return
  (let [w (world/->RunWorld :absent nil {} :deferred)]
    (with-redefs [d/discard-deferred (constantly nil) d/settlement (constantly nil)]
      (is (= {:status :recovery-required :reason :discard-unacknowledged}
             (world/settle! w :failed))))))

(deftest a-room-close-closes-a-run-world-no-live-run-holds
  ;; A Run world is its Run's to end; one its Run left open (it ended; a
  ;; refused merge reopens a world for review) closes with its parent like
  ;; any `:ctx` fork.
  (tw/with-room! {}
    (fn [parent]
      (let [w (world/open! parent (random-uuid) :review)]
        (is (not (d/room-closed? (:work w))))
        (is (nil? (d/close-room! parent)))
        (is (d/room-closed? (:work w)))))))

(defn- write! [room path text]
  (spindel/with-world (:ctx room)
    (fs/write-string! (workspace/filesystem (workspace/current-workspace (:ctx room))) path text false)))

(defn- text [room path]
  (spindel/with-world (:ctx room)
    (slurp (fs/-open-source (workspace/filesystem (workspace/current-workspace (:ctx room))) path))))

(deftest hired-work-requires-fresh-approval-after-its-hirer-keeps-writing
  (with-parent
    (fn [parent]
      (let [lead (world/open! parent (random-uuid) :automatic)]
        (try
          (write! (:work lead) "/lead.txt" "one\n")
          (let [helper (world/open! (:work lead) (random-uuid) :automatic)]
            ;; both go on, the hirer in a file it had not committed
            (write! (:work lead) "/lead.txt" "one\ntwo\n")
            (write! (:work helper) "/helper.txt" "done")
            (let [{:keys [status error]} (world/settle! helper :completed)]
              (is (= :review status))
              (is (= ::d/merge-refused (:type (ex-data error))))
              (is (false? (:landed? (ex-data error))))
              (is (not (contains? (tree (:work lead)) "helper.txt")))
              (is (contains? (tree (:work helper)) "helper.txt")))
            (try
              (tw/approve-addition! (:work lead) (:work helper) "helper.txt")
              (finally (d/discard (:work helper)))))
          (is (= "one\ntwo\n" (text (:work lead) "/lead.txt")))
          (is (= "done" (text (:work lead) "/helper.txt")))
          (is (= {:status :merged} (world/settle! lead :completed)))
          (is (= #{"old.txt" "keep.txt" "lead.txt" "helper.txt"} (set (keys (tree parent)))))
          (finally (when-not (d/settlement (:work lead)) (d/discard (:work lead)))))))))

(deftest a-run-that-leaves-a-fork-open-says-which
  (with-parent
    (fn [parent]
      (let [lead (world/open! parent (random-uuid) :automatic)
            helper (world/open! (:work lead) (random-uuid) :review)]
        (try
          (write! (:work helper) "/helper.txt" "done")
          (is (= :review (:status (world/settle! helper :completed))))
          (let [{:keys [status reason error]} (world/settle! lead :completed)]
            (is (= [:review ::world/unsettled-forks] [status reason]))
            (is (re-find (re-pattern (name (:id helper))) (ex-message error))))
          ;; ending the lead's runtime discards what it left open
          (finally
            (loop [n 100]
              (when (and (pos? n) (seq (d/unsettled-forks (:work lead)))) (Thread/sleep 50) (recur (dec n))))
            (d/discard (:work lead))))))))

(deftest an-explicit-merge-takes-uncommitted-files-along
  (with-parent
    (fn [parent]
      (let [fork (d/fork-room parent {:isolation :ctx})]
        (write! fork "/draft.txt" "draft")
        (is (= parent (forks/merge-into! parent fork)))
        (is (= "draft" (text parent "/draft.txt")))))))

(deftest deferred-workflow-finishes-its-commit-before-freezing
  (with-parent
    (fn [parent]
      (doseq [review? [false true]]
        (let [w (world/open! parent (random-uuid) :deferred parent {:commit-for-review? review?})
              work (:work w)]
          (try
            (write! work "/draft.txt" "draft")
            (is (seq (forks/workspace-changes work)))
            (is (= :deferred (:status (world/settle! w :completed))))
            (is (= (not review?) (boolean (seq (forks/workspace-changes work)))))
            (is (contains? (tree work) "draft.txt"))
            (is (not (contains? (tree parent) "draft.txt")))
            (finally (d/discard-deferred work))))))))
