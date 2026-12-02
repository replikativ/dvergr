(ns dvergr.agent.world-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as db]
            [dvergr.agent.world :as world]
            [dvergr.catalog.workspace :as catalog]
            [dvergr.discourse :as d]
            [dvergr.room.store.memory :as memory]
            [dvergr.rooms.forks :as forks]
            [dvergr.substrate.geschichte :as workspace]
            [dvergr.system.rooms :as srooms]
            [geschichte.content :as content]
            [geschichte.repo :as repo]
            [muschel.fs :as fs]
            [dvergr.runtime.ctx :as rctx]
            [org.replikativ.spindel.core :as spindel]))

(defn- with-parent [f]
  (let [parent (d/make-room {:id (keyword (str "workspace-settle-" (random-uuid))) :ctx (rctx/world) :store (memory/make)})
        connection (binding [spindel/*world* (:ctx parent)]
                     (:conn (catalog/ensure-workspace! parent)))]
    (try
      (catalog/seed! parent {"/old.txt" "remove" "/keep.txt" "unchanged"})
      (f parent)
      (finally (d/close-room! parent) (db/release connection)))))

(defn- pending-files! [room]
  (binding [spindel/*world* (:ctx room)]
    (let [filesystem (workspace/filesystem (workspace/current-workspace (:ctx room)))]
      (fs/mkdir filesystem "/out")
      (with-open [sink (fs/-open-sink filesystem "/out/run.bin" false)]
        (.write ^java.io.OutputStream sink (byte-array [0 -1 -128 10 42])))
      (fs/chmod filesystem "/out/run.bin" 0x81ED)
      (fs/delete filesystem "/old.txt"))))

(defn- tree [room]
  (binding [spindel/*world* (:ctx room)]
    (repo/worktree (:conn (workspace/current-workspace (:ctx room))))))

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
            (binding [spindel/*world* (:ctx parent)]
              (is (= [0 -1 -128 10 42]
                     (vec (content/read-by-id (:conn (workspace/current-workspace (:ctx parent)))
                                              (get-in after ["out/run.bin" :content])))))))
          (finally (when-not (d/settlement (:work w)) (d/discard (:work w)))))))))

(deftest dirty-parent-retains-fork-before-committing-any-of-its-work
  (with-parent
    (fn [parent]
      (let [w (world/open! parent (random-uuid) :automatic)]
        (try
          (pending-files! (:work w))
          (binding [spindel/*world* (:ctx parent)]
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
  (let [parent (d/make-room {:id (keyword (str "run-world-close-" (random-uuid)))
                             :ctx (rctx/world) :store (memory/make)})
        w (world/open! parent (random-uuid) :review)]
    (try
      (is (not (d/room-closed? (:work w))))
      (is (nil? (d/close-room! parent)))
      (is (d/room-closed? (:work w)))
      (finally (d/close-room! parent)))))
