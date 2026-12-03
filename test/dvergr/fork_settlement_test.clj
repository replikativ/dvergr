(ns dvergr.fork-settlement-test
  "A fork is settled once: the merge or discard that claims it first settles
   it, in both isolation modes; the other does nothing and its caller reports
   the winner. A `:ctx` fork's claim is its layer settlement record (spec F3,
   `org.replikativ.spindel.yggdrasil`): held while the settlement runs,
   back to `:open` after a refusal before any store changed, terminal once
   the stores landed (its hooks run after, retried by a later merge)."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.agent.world :as world]
            [dvergr.agent.run :as agent-run]
            [dvergr.clients.client :as client]
            [dvergr.discourse :as d]
            [dvergr.ops :as ops]
            [dvergr.room.registry :as rreg]
            [dvergr.rooms.forks :as forks]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox.work :as sandbox-work]
            [org.replikativ.spindel.yggdrasil :as ygg]))

(defn- room [id] (d/room id (rctx/world)))

(defn- paused-close
  "close-room-work! that waits for `go` once `entered` is delivered."
  [entered go]
  (let [close sandbox-work/close-room-work!
        first? (atom true)]
    (fn [& args]
      (when (compare-and-set! first? true false)
        (deliver entered true)
        @go)
      (apply close args))))

(deftest a-settlement-in-progress-holds-the-fork
  (doseq [isolation [:ctx :none]]
    (testing (str "isolation " isolation)
      (let [parent (room (keyword (str "settle-held-" (name isolation))))
            fork (d/fork-room parent {:isolation isolation})
            entered (promise)
            go (promise)]
        (try
          (with-redefs [sandbox-work/close-room-work! (paused-close entered go)]
            (let [merging (future (d/merge-room parent fork))]
              (is (true? (deref entered 30000 ::timeout)))
              (testing "a discard while the merge holds the fork does nothing"
                (is (= {:outcome :lost :settlement {:op :merged :parent (:id parent)} :in-progress? true}
                       (d/discard-outcome fork)))
                (is (nil? (d/settlement fork)))
                (is (= {:op :merged :parent (:id parent)} (d/settlement-claim fork)))
                (is (= {:ok? false :error (str "fork " (:id fork) " is being merged")}
                       (forks/discard! fork))))
              (deliver go true)
              (is (= parent (deref merging 30000 ::timeout)))))
          (is (= {:op :merged :parent (:id parent)} (d/settlement fork)))
          (when (= :ctx isolation)
            (is (= :merged (d/fork-status fork)) "the layer record is the claim"))
          (testing "and after it completed"
            (is (= {:ok? false :error (str "fork " (:id fork) " was merged")}
                   (forks/discard! fork))))
          (finally
            (deliver go true)
            (d/close-room! parent)))))))

(deftest a-stop-that-failed-gives-the-claim-back
  (testing "a merge whose stop failed (the fork's work did not close)"
    (let [parent (room :settle-failed)
          fork (d/fork-room parent {:isolation :ctx})
          close sandbox-work/close-room-work!
          failed? (atom false)]
      (try
        (with-redefs [sandbox-work/close-room-work!
                      (fn [& args]
                        (if (compare-and-set! failed? false true)
                          (throw (ex-info "work did not close" {}))
                          (apply close args)))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"work did not close"
                                (d/merge-room parent fork))))
        (is (nil? (d/settlement-claim fork)))
        (is (= :open (d/fork-status fork)) "the record is open again, the fork stays stopped")
        (is (= fork (d/discard fork)) "the discard can settle it")
        (is (= {:op :discarded} (d/settlement fork)))
        (is (nil? (rreg/lookup (:id fork))) "the settled fork left the registry")
        (finally (d/close-room! parent)))))
  (testing "a merge whose listeners did not drain"
    (let [parent (room :settle-drain-failed)
          fork (d/fork-room parent {:isolation :ctx})
          drain @#'d/drain-room-listeners!
          failed? (atom false)]
      (try
        (with-redefs [d/drain-room-listeners!
                      (fn [& args]
                        (if (compare-and-set! failed? false true)
                          (throw (ex-info "listeners did not drain" {}))
                          (apply drain args)))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"did not drain"
                                (d/merge-room parent fork)))
          (is (nil? (d/settlement-claim fork)))
          (is (= fork (d/discard fork)))
          (is (= {:op :discarded} (d/settlement fork))))
        (finally (d/close-room! parent))))))

(deftest a-merge-of-a-discarded-fork-is-refused
  (doseq [isolation [:none :ctx]]
    (testing (str "isolation " isolation)
      (let [parent (room (keyword (str "settle-refused-" (name isolation))))
            fork (d/fork-room parent {:isolation isolation})]
        (try
          (d/discard fork)
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"was already discarded"
                                (d/merge-room parent fork)))
          (is (= {:op :discarded} (d/settlement fork)))
          (finally (d/close-room! parent)))))))

(deftest a-run-world-reports-the-settlement-that-won
  (let [parent (room :settle-world)
        w (world/open! parent (random-uuid) :discard)]
    (try
      (d/merge-room parent (:work w))
      (is (= {:status :merged :reason :settled-elsewhere}
             (world/settle! w :completed))
          "its discard policy found the work merged")
      (finally (d/close-room! parent)))))

(deftest a-concurrent-retry-leaves-the-holding-attempts-claim
  (doseq [isolation [:ctx :none]]
    (testing (str "isolation " isolation)
      (let [parent (room (keyword (str "settle-retry-" (name isolation))))
            fork (d/fork-room parent {:isolation isolation})
            entered (promise)
            go (promise)]
        (try
          (with-redefs [sandbox-work/close-room-work! (paused-close entered go)]
            (let [merging (future (d/merge-room parent fork))]
              (is (true? (deref entered 30000 ::timeout)))
              (let [retry (try (d/merge-room parent fork) nil (catch clojure.lang.ExceptionInfo e e))]
                (is (re-find #"is being merged" (str (ex-message retry))))
                (is (= ::d/already-settled (:type (ex-data retry))))
                (is (true? (:in-progress? (ex-data retry)))))
              (is (= {:op :merged :parent (:id parent)} (d/settlement-claim fork))
                  "the first attempt still holds the fork")
              (deliver go true)
              (is (= parent (deref merging 30000 ::timeout)))))
          (is (= {:op :merged :parent (:id parent)} (d/settlement fork)))
          (finally
            (deliver go true)
            (d/close-room! parent)))))))

(deftest a-discard-that-lost-stays-lost-when-the-winner-fails
  ;; the discard's outcome is decided when it finds the merge holding the
  ;; fork. The merge then fails and gives the claim back: the Run's status
  ;; must not become :discarded, and a later discard settles the fork
  (let [parent (room :settle-lost)
        fork (d/fork-room parent {:isolation :ctx})
        run-id (random-uuid)
        merge-entered (promise) merge-go (promise)
        writes (atom [])
        close sandbox-work/close-room-work!
        first? (atom true)]
    (swap! (:meta fork) assoc :run-id run-id)
    (try
      (with-redefs [sandbox-work/close-room-work!
                    (fn [& args]
                      (if (compare-and-set! first? true false)
                        (do (deliver merge-entered true) @merge-go (throw (ex-info "work did not close" {})))
                        (apply close args)))
                    agent-run/update-durable-settlement! (fn [& args] (swap! writes conj args))]
        (let [merging (future (try (d/merge-room parent fork) (catch Throwable t t)))]
          (is (true? (deref merge-entered 30000 ::timeout)))
          (is (= {:ok? false :error (str "fork " (:id fork) " is being merged")}
                 (forks/discard! fork)))
          (deliver merge-go true)
          (is (instance? Throwable (deref merging 30000 ::timeout)))
          (is (nil? (d/settlement-claim fork)) "the failed merge gave its claim back")
          (is (empty? @writes) "no :discarded status for a discard that did nothing")))
      (is (= :discarded (:outcome (d/discard-outcome fork))) "a later discard settles it")
      (finally
        (deliver merge-go true)
        (d/close-room! parent)))))

(deftest a-discard-between-a-none-merges-unregister-and-its-completion-lost
  ;; a `:none` settlement unregisters the fork before it records its
  ;; completion; a discard in between reads the claim, not "gone"
  (let [parent (room :settle-window-none)
        fork (d/fork-room parent {:isolation :none})
        entered (promise)
        go (promise)
        hooks @#'rreg/unregister-hooks]
    (rreg/add-unregister-hook! ::pause (fn [id] (when (= id (:id fork)) (deliver entered true) @go)))
    (try
      (let [merging (future (d/merge-room parent fork))]
        (is (true? (deref entered 30000 ::timeout)))
        (is (nil? (rreg/lookup (:id fork))))
        (is (= {:outcome :lost :settlement {:op :merged :parent (:id parent)} :in-progress? true}
               (d/discard-outcome fork)))
        (is (= {:ok? false :error (str "fork " (:id fork) " is being merged")}
               (forks/discard! fork)))
        (deliver go true)
        (is (= parent (deref merging 30000 ::timeout))))
      (finally
        (swap! hooks dissoc ::pause)
        (deliver go true)
        (d/close-room! parent)))))

(deftest a-ctx-fork-is-merged-once-its-stores-landed
  ;; the layer's record is terminal before the settlement's hooks run: a
  ;; discard meanwhile finds the merge done, not in progress
  (let [parent (room :settle-window-ctx)
        fork (d/fork-room parent {:isolation :ctx})
        entered (promise)
        go (promise)
        hooks @#'rreg/unregister-hooks]
    (rreg/add-unregister-hook! ::pause (fn [id] (when (= id (:id fork)) (deliver entered true) @go)))
    (try
      (let [merging (future (d/merge-room parent fork))]
        (is (true? (deref entered 30000 ::timeout)))
        (is (= :merged (d/fork-status fork)))
        (is (= {:outcome :lost :settlement {:op :merged :parent (:id parent)} :in-progress? false}
               (d/discard-outcome fork)))
        (is (= {:ok? false :error (str "fork " (:id fork) " was merged")}
               (forks/discard! fork)))
        (deliver go true)
        (is (= parent (deref merging 30000 ::timeout))))
      (finally
        (swap! hooks dissoc ::pause)
        (deliver go true)
        (d/close-room! parent)))))

(deftest a-merge-whose-hook-failed-stays-merged-and-a-retry-reruns-it
  ;; the stores landed: the fork is merged whatever fails after; a discard
  ;; cannot take it, and a retry of the merge runs the failed hook again
  (let [parent (room :settle-hook-failed)
        fork (d/fork-room parent {:isolation :ctx})
        settled @#'d/fork-settled!
        failed? (atom false)]
    (try
      (with-redefs-fn {#'d/fork-settled! (fn [& args]
                                           (if (compare-and-set! failed? false true)
                                             (throw (ex-info "the fork room did not unregister" {}))
                                             (apply settled args)))}
        (fn []
          (let [e (try (d/merge-room parent fork)
                       (catch clojure.lang.ExceptionInfo e e))]
            (is (= ::d/merge-recovery-required (:type (ex-data e))))
            (is (= :merged (get-in (ex-data e) [:settlement :decision]))))
          (is (= {:op :merged :parent (:id parent)} (d/settlement fork)))
          (is (= :failed (:hook-status (ygg/status (d/fork-handle fork)))))
          (is (identical? fork (rreg/lookup (:id fork))) "its hook did not unregister it")
          (is (= :lost (:outcome (d/discard-outcome fork))) "a discard cannot take it")
          (is (= parent (d/merge-room parent fork)) "a retry reruns the hook")
          (is (= :completed (:hook-status (ygg/status (d/fork-handle fork)))))
          (is (nil? (rreg/lookup (:id fork))))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"was already merged"
                                (d/merge-room parent fork)))))
      (finally (d/close-room! parent)))))

(deftest a-close-during-a-merge-is-refused-and-the-merge-completes
  (let [parent (room :settle-close-during)
        fork (d/fork-room parent {:isolation :ctx})
        entered (promise)
        go (promise)]
    (try
      (with-redefs [sandbox-work/close-room-work! (paused-close entered go)]
        (let [merging (future (d/merge-room parent fork))]
          (is (true? (deref entered 30000 ::timeout)))
          (is (= ::d/room-lifecycle-in-progress
                 (try (d/close-room! fork) nil
                      (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
              "the merge's fence holds the room's lifecycle")
          (deliver go true)
          (is (= parent (deref merging 30000 ::timeout)))))
      (is (= {:op :merged :parent (:id parent)} (d/settlement fork)))
      (is (d/room-closed? fork))
      (finally
        (deliver go true)
        (d/close-room! parent)))))

(deftest the-client-refuses-a-discard-that-lost
  (let [parent (room :settle-client)
        fork (d/fork-room parent {:isolation :ctx})
        entered (promise)
        go (promise)]
    (try
      (with-redefs-fn {#'sandbox-work/close-room-work! (paused-close entered go)
                       #'client/current-daemon! (constantly {:execution-ctx (:ctx parent)})}
        (fn []
          (let [merging (future (d/merge-room parent fork))]
            (is (true? (deref entered 30000 ::timeout)))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"is being merged" (client/discard! fork)))
            (deliver go true)
            (is (= parent (deref merging 30000 ::timeout))))))
      (finally
        (deliver go true)
        (d/close-room! parent)))))

(deftest a-run-world-that-lost-to-a-discard-reports-a-discard
  (let [parent (room :settle-world-discarded)
        w (world/open! parent (random-uuid) :discard)]
    (try
      (with-redefs [d/discard-outcome (constantly {:outcome :lost :settlement {:op :discarded} :in-progress? false})]
        (is (= {:status :discarded :reason :settled-elsewhere} (world/settle! w :completed))))
      (finally
        (d/discard (:work w))
        (d/close-room! parent)))))

(deftest the-fork-ops-refuse-a-discard-that-lost
  (let [parent (room :settle-ops)
        fork (d/fork-room parent {:isolation :ctx})
        entered (promise)
        go (promise)]
    (try
      (with-redefs [sandbox-work/close-room-work! (paused-close entered go)]
        (let [merging (future (d/merge-room parent fork))]
          (is (true? (deref entered 30000 ::timeout)))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"refused: fork .* is being merged"
                                (ops/invoke {:execution-ctx (:ctx parent)} dvergr.principal/local-principal :room/discard
                                            {:room (subs (str (:id fork)) 1)})))
          (deliver go true)
          (is (= parent (deref merging 30000 ::timeout)))))
      (finally
        (deliver go true)
        (d/close-room! parent)))))

(deftest a-run-world-settles-once-the-competing-settlement-ended
  (testing "the competitor completes: the world reports its merge"
    (let [parent (room :settle-world-won)
          w (world/open! parent (random-uuid) :discard)
          entered (promise)
          go (promise)]
      (try
        (with-redefs [sandbox-work/close-room-work! (paused-close entered go)]
          (let [merging (future (d/merge-room parent (:work w)))]
            (is (true? (deref entered 30000 ::timeout)))
            (is (= {:status :review :reason :settlement-in-progress} (world/settle! w :completed)))
            (deliver go true)
            (deref merging 30000 ::timeout)))
        (is (= {:status :merged :reason :settled-elsewhere} (world/settle! w :completed))
            "the provisional answer was not kept")
        (finally
          (deliver go true)
          (d/close-room! parent)))))
  (testing "the competitor fails: the world's own settlement runs"
    (let [parent (room :settle-world-retry)
          w (world/open! parent (random-uuid) :discard)
          entered (promise)
          go (promise)
          close sandbox-work/close-room-work!
          first? (atom true)]
      (try
        (with-redefs [sandbox-work/close-room-work!
                      (fn [& args]
                        (if (compare-and-set! first? true false)
                          (do (deliver entered true) @go (throw (ex-info "work did not close" {})))
                          (apply close args)))]
          (let [merging (future (try (d/merge-room parent (:work w)) (catch Throwable t t)))]
            (is (true? (deref entered 30000 ::timeout)))
            (is (= {:status :review :reason :settlement-in-progress} (world/settle! w :completed)))
            (deliver go true)
            (deref merging 30000 ::timeout))
          (is (= {:status :discarded :reason :policy} (world/settle! w :completed))))
        (is (= {:op :discarded} (d/settlement (:work w))))
        (finally
          (deliver go true)
          (d/close-room! parent))))))

(deftest a-fork-of-a-fork-being-settled-is-open
  ;; the fork's world is sealed while it settles (F5): its forks exist
  ;; before, and each settles on its own
  (let [parent (room :settle-nested)
        fork (d/fork-room parent {:isolation :ctx})
        child (d/fork-room fork {:isolation :none})
        entered (promise)
        go (promise)
        drain @#'d/drain-room-listeners!
        first? (atom true)]
    (try
      (with-redefs-fn {#'d/drain-room-listeners!
                       (fn [& args]
                         (when (compare-and-set! first? true false)
                           (deliver entered true)
                           @go)
                         (apply drain args))}
        (fn []
          (let [merging (future (d/merge-room parent fork))]
            (is (true? (deref entered 30000 ::timeout)))
            (is (= {:op :merged :parent (:id parent)} (d/settlement-claim fork)) "the merge holds its fork")
            (is (nil? (d/settlement-claim child)) "the child is not settled with it")
            (is (= :discarded (:outcome (d/discard-outcome child))))
            (deliver go true)
            (is (= parent (deref merging 30000 ::timeout))))))
      (finally
        (deliver go true)
        (d/close-room! parent)))))

(deftest concurrent-discards-settle-once-and-both-report-the-discard
  ;; the second discard finds the first in progress and reports it; once the
  ;; first completed, a discard reports it done and writes the Run's status
  (let [parent (room :settle-plain-winner)
        fork (d/fork-room parent {:isolation :ctx})
        run-id (random-uuid)
        writes (atom [])
        entered (promise) go (promise)
        begin @#'d/begin-room-quiescence!
        first? (atom true)]
    (swap! (:meta fork) assoc :run-id run-id)
    (try
      (with-redefs-fn {#'d/begin-room-quiescence!
                       (fn [room operation]
                         (when (and (identical? room fork) (compare-and-set! first? true false))
                           (deliver entered true)
                           @go)
                         (begin room operation))
                       #'agent-run/update-durable-settlement! (fn [& args] (swap! writes conj (vec (drop 1 args))))}
        (fn []
          (let [winner (future (d/discard fork))]
            (is (true? (deref entered 30000 ::timeout)))
            (is (= {:ok? false :error (str "fork " (:id fork) " is being discarded")}
                   (forks/discard! fork)))
            (is (empty? @writes))
            (deliver go true)
            (is (= fork (deref winner 30000 ::timeout)))
            (is (= {:ok? true} (forks/discard! fork)))
            (is (= [[run-id :discarded :review-rejected]] @writes)))))
      (finally
        (deliver go true)
        (d/close-room! parent)))))

(deftest missing-fork-without-discard-ack-cannot-create-a-discarded-projection
  (with-redefs-fn
    {#'forks/require-settleable! (fn [& _] nil)
     #'d/discard-outcome (constantly {:outcome :gone})
     #'rreg/lookup (constantly nil)}
    (fn []
      (is (= {:ok? false :error "fork has no completed discard acknowledgement"}
             (forks/discard! {:id :unacknowledged :meta (atom {})}))))))
