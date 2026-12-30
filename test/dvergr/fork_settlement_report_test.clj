(ns dvergr.fork-settlement-report-test
  "A fork's settlement says what it acknowledged (`d/settlement-report`):
   its decision, its runtime's close, its stores' cleanup and its hook. A
   close that left work open neither releases the world nor lets the layer
   clean the stores under that work; it has a recovery owner
   (`d/resume-settlement-closes!`, the parent's close) and is never reported
   as a finished settlement."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.test-world :as tw]
            [dvergr.substrate.systems :as systems]
            [datahike.api :as dh]
            [dvergr.agent.world :as world]
            [dvergr.catalog.workspace :as workspace]
            [dvergr.discourse :as d]
            [dvergr.room.registry :as registry]
            [dvergr.rooms.forks :as forks]
            [dvergr.rooms.world :as host]
            [dvergr.rooms.world-publication :as journal]
            [dvergr.system.db :as sdb]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.preparation :as preparation]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.interpreters :as interpreters]
            [dvergr.system.forks :as system-forks]
            [org.replikativ.spindel.stores :as stores]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.rooms.settlement :as settlement])
  (:import [java.util.concurrent CountDownLatch]))

(defn- uninterruptible-host-operation!
  "A host operation on `room` that ignores interruption until `gate` opens;
   returns its future once it runs."
  [room ^CountDownLatch gate]
  (let [entered (promise)
        op (future (preparation/with-host-operation!
                     room (fn [_]
                            (deliver entered true)
                            (loop [] (when-not (try (.await gate) true (catch InterruptedException _ false)) (recur)))
                            :exited)))]
    (is (true? (deref entered 5000 false)))
    op))

(deftest a-discard-under-live-host-work-reports-it-and-is-resumed
  (let [parent (d/make-room {:id (keyword (str "settle-report-" (random-uuid))) :ctx (rctx/world)})
        fork (d/fork-room parent {:isolation :ctx :clone-participants? false})
        gate (CountDownLatch. 1)]
    (try
      (let [op (uninterruptible-host-operation! fork gate)
            {:keys [outcome settlement]} (with-redefs [d/default-close-deadline-ms 300]
                                           (d/discard-outcome fork))]
        (testing "the decision stands; the teardown is reported outstanding"
          (is (= :discarded outcome))
          (is (= :discarded (:decision settlement)))
          (is (false? (:complete? settlement)))
          (is (map? (:runtime settlement)))
          (is (= :pending (:cleanup settlement)) "no store is cleaned under the live work")
          (is (not (spindel/complete? (:ctx fork))) "its world is not released under it"))
        (testing "the parent's close does not end the parent's world under it"
          (let [r (d/close-room! parent {:deadline-ms 300})]
            (is (= :stuck (:status r)))
            (is (contains? (:open r) :settlement-closes))))
        (.countDown gate)
        (is (= :exited (deref op 5000 ::timeout)))
        (testing "resumed: the world ends, the layer cleans, the hook runs again"
          (is (= {} (d/resume-settlement-closes! (:id parent) 5000)))
          (is (true? (spindel/await-complete (:ctx fork) 5000 false)))
          (let [report (d/settlement-report fork)]
            (is (true? (:complete? report)) (pr-str report))
            (is (= :done (:cleanup (settlement/status (d/fork-handle fork))))))))
      (finally
        (.countDown gate)
        (d/close-room! parent)))))

(deftest a-review-worlds-stuck-close-is-reported
  (let [parent (d/make-room {:id (keyword (str "settle-review-" (random-uuid))) :ctx (rctx/world)})
        rw (world/open! parent (random-uuid) :review)
        gate (CountDownLatch. 1)]
    (try
      (let [op (uninterruptible-host-operation! (:work rw) gate)
            r (with-redefs [d/default-close-deadline-ms 300] (world/settle! rw :completed))]
        (is (= :review (:status r)))
        (is (= :stuck (get-in r [:report :runtime :status])) (pr-str r))
        (.countDown gate)
        (is (= :exited (deref op 5000 ::timeout)))
        (is (nil? (d/close-room! (:work rw) {:deadline-ms 5000})) "a later close resumes it"))
      (finally
        (.countDown gate)
        (d/discard (:work rw))
        (d/close-room! parent)))))

(deftest a-native-cleanup-failure-remains-recoverable-after-engine-completion
  (let [parent (d/make-room {:id (keyword (str "settle-native-" (random-uuid))) :ctx (rctx/world)})
        fork (d/fork-room parent {:isolation :ctx :clone-participants? false})
        original interpreters/finish-room-cleanup!]
    (try
      (let [result (with-redefs [interpreters/finish-room-cleanup!
                                 (fn [room]
                                   (if (identical? fork room)
                                     (throw (ex-info "native cleanup unavailable" {}))
                                     (original room)))]
                     (forks/discard! fork))]
        (is (false? (:ok? result)))
        (is (= :discarded (get-in result [:settlement :decision])))
        (is (= {:interpreter-cleanup "native cleanup unavailable"}
               (get-in result [:settlement :runtime :open])))
        (is (spindel/complete? (:ctx fork)))
        (is (identical? fork (registry/lookup (:id fork))))
        (is (not (d/room-closed? fork)))
        (is (= {} (d/resume-settlement-closes! (:id parent) 5000)))
        (is (:complete? (d/settlement-report fork)))
        (is (nil? (registry/lookup (:id fork)))))
      (finally (d/close-room! parent)))))

(deftest reconciliation-preserves-the-exact-conflicts-until-a-fresh-decision
  (let [parent (d/make-room {:id (keyword (str "settle-picks-" (random-uuid))) :ctx (rctx/world)})
        fork (d/fork-room parent {:isolation :ctx :clone-participants? false})
        conflicts [{:system "db" :entity 1 :attr :a :ours false :theirs true}
                   {:system "db" :entity 2 :attr :b :ours :old :theirs nil}]
        attempts (atom [])]
    (try
      (with-redefs [forks/fork-conflicts (constantly conflicts)
                    d/merge-room (fn [_ _ opts] (swap! attempts conj opts))]
        (let [result (forks/reconcile-merge! fork)]
          (is (false? (:ok? result)))
          (is (= ::forks/preparation-required (:type result)))
          (is (= conflicts (:conflicts result)))
          (is (empty? @attempts))
          (is (= :open (d/fork-status fork)))))
      (finally (d/discard fork) (d/close-room! parent)))))

(deftest a-committed-merge-retries-its-hook-without-repeating-storeless-history
  (let [parent (d/make-room {:id (keyword (str "settle-merge-" (random-uuid))) :ctx (rctx/world)})
        fork (d/fork-room parent {:isolation :ctx :clone-participants? false})
        msg (d/message :source :reader "new on the fork")
        copies #(count (filter (comp #{(:id msg)} :id) (d/log parent)))]
    (try
      (d/post! fork msg)
      (with-redefs [system-forks/settled! (fn [& _] (throw (ex-info "wallet unavailable" {})))]
        (let [result (forks/merge! fork)]
          (is (false? (:ok? result)))
          (is (= ::d/merge-recovery-required (:type result)))
          (is (= [:merged :failed false]
                 ((juxt :decision :hook :complete?) (:settlement result))))
          (is (identical? fork (registry/lookup (:id fork))))
          (is (= 1 (copies)))
          (is (false? (:ok? (forks/merge! fork :expect-state "state already consumed"))))
          (is (= 1 (copies)))))
      (is (= {:ok? true :parent-slug (:slug parent) :parent-id (:id parent)}
             (forks/reconcile-merge! fork :expect-state "state already consumed")))
      (is (:complete? (d/settlement-report fork)))
      (is (= 1 (copies)))
      (finally (d/close-room! parent)))))

(deftest an-automatic-run-merge-carries-the-committed-recovery-report
  (let [parent (d/make-room {:id (keyword (str "settle-auto-merge-" (random-uuid))) :ctx (rctx/world)})
        rw (world/open! parent (random-uuid) :automatic)]
    (try
      (let [result (with-redefs [system-forks/settled! (fn [& _] (throw (ex-info "wallet unavailable" {})))]
                     (world/settle! rw :completed))]
        (is (= [:merged :merge-recovery-required] ((juxt :status :reason) result)))
        (is (= [:merged :failed] ((juxt :decision :hook) (:report result)))))
      (is (= {} (d/resume-settlement-closes! (:id parent) 5000)))
      (finally (d/close-room! parent)))))

(deftest cascading-discard-acknowledges-the-childs-native-cleanup
  (let [parent (d/make-room {:id (keyword (str "settle-cascade-native-" (random-uuid))) :ctx (rctx/world)})
        outer (d/fork-room parent {:isolation :ctx :clone-participants? false})
        child (d/fork-room outer {:isolation :ctx :clone-participants? false})
        child-world (:ctx child)
        interpreter (interpreters/register! (sandbox/create-interpreter) child-world)
        entered (promise)
        release (promise)
        attempts (atom 0)
        original interpreters/release-world-entries!]
    (try
      (with-redefs [interpreters/release-world-entries!
                    (fn [w]
                      (when (and (identical? child-world w) (= 1 (swap! attempts inc)))
                        (deliver entered true)
                        (deref release 5000 false)
                        (throw (ex-info "cascaded native cleanup unavailable" {})))
                      (original w))]
        (let [discarded (future (d/discard-outcome outer))]
          (try
            (is (true? (deref entered 5000 false)))
            (is (spindel/complete? child-world) "engine completion alone cannot acknowledge native cleanup")
            (let [report (d/settlement-report child)]
              (is (= {:open {:interpreter-cleanup :pending}} (:runtime report)) (pr-str report))
              (is (false? (:complete? report)) (pr-str report)))
            (is (identical? child (registry/lookup (:id child))))
            (is (identical? interpreter (interpreters/own (interpreters/key-of interpreter) child-world)))
            (finally (deliver release true)))
          (let [{:keys [outcome settlement]} (deref discarded 5000 ::timeout)]
            (is (= :discarded outcome))
            (is (false? (:complete? settlement)))
            (is (= :pending (:cleanup settlement))
                "the outer stores wait for the child's acknowledgement"))
          (let [report (d/settlement-report child)]
            (is (= {:open {:interpreter-cleanup "cascaded native cleanup unavailable"}} (:runtime report))
                (pr-str report))
            (is (= :failed (:cleanup report)))
            (is (= :pending (:hook report)))
            (is (false? (:complete? report))))
          (is (= {} (d/resume-settlement-closes! (:id outer) 5000)))
          (is (= 2 @attempts) "the explicit retry owns the second native cleanup")
          (is (:complete? (d/settlement-report child)))
          (is (nil? (registry/lookup (:id child))))
          (is (nil? (interpreters/own (interpreters/key-of interpreter) child-world)))
          (is (= {} (d/resume-settlement-closes! (:id parent) 5000)))
          (is (:complete? (d/settlement-report outer)))))
      (finally
        (deliver release true)
        (d/close-room! child)
        (d/close-room! parent)))))

(deftest outer-discard-keeps-its-workspace-during-descendant-host-access
  (tw/with-room!
    {:systems {"room-repo-cascade" {:type :repo :files {"owned.txt" "initial"}}}}
    (fn [parent]
      (let [outer (d/fork-room parent {:isolation :ctx :clone-participants? false})
            _ (workspace/ensure-workspace! outer)
            _ (workspace/seed! outer {"/owned.txt" "outer overlay"})
            child (d/fork-room outer {:isolation :ctx :clone-participants? false})
            entered (promise)
            release (promise)
            operation (future
                        (preparation/with-host-operation!
                          child (fn [_]
                                  (deliver entered true)
                                  (deref release 5000 false)
                                  (workspace/read-tree outer "/"))))]
        (try
          (is (true? (deref entered 5000 false)))
          (let [result (with-redefs [d/default-close-deadline-ms 50]
                         (try (d/discard-outcome outer)
                              (catch clojure.lang.ExceptionInfo e (ex-data e))))]
            (is (= ::d/descendant-host-access (:type result)) (pr-str result))
            (is (= (:id child) (:room-id result)))
            (is (= :open (d/fork-status outer)))
            (is (= :open (d/fork-status child)))
            (is (not (spindel/complete? (:ctx outer)))))
          (deliver release true)
          (is (= {"/owned.txt" "outer overlay"} (deref operation 5000 ::timeout)))
          (is (true? (get-in (d/discard-outcome outer) [:settlement :complete?])))
          (is (:complete? (d/settlement-report child)))
          (finally
            (deliver release true)
            (d/discard outer)))))))

(deftest a-grandchild-retry-retains-its-parents-workspace
  (tw/with-room!
    {:systems {"room-repo-nested" {:type :repo :files {"witness.txt" "initial"}}}}
    (fn [room]
      (let [fork #(d/fork-room % {:isolation :ctx :clone-participants? false})
            outer (fork room)
            middle (fork outer)
            holder (stores/holder (:ctx middle))
            tree {"/witness.txt" "needed by inner cleanup"}
            _ (workspace/seed! middle tree)
            inner (fork middle)
            _ (interpreters/register! (sandbox/create-interpreter) (:ctx inner))
            fail? (atom true)
            read-on-retry (atom nil)
            release! interpreters/release-world-entries!]
        (try
          (with-redefs [interpreters/release-world-entries!
                        (fn [world]
                          (when (identical? world (:ctx inner))
                            (when @fail? (throw (ex-info "inner cleanup unavailable" {})))
                            (reset! read-on-retry (workspace/read-tree middle "/")))
                          (release! world))]
            (is (false? (get-in (d/discard-outcome outer) [:settlement :complete?])))
            (is (false? (:complete? (d/settlement-report inner))))
            (is (= :pending (:cleanup (d/settlement-report middle))))
            (is (not (spindel/complete? (:ctx middle))))
            (reset! fail? false)
            (is (= {} (d/resume-settlement-closes! room 5000)))
            (is (= tree @read-on-retry))
            (is (every? (comp :complete? d/settlement-report) [inner middle outer]))
            (is (= :deleted (:status (stores/await-closed holder 5000)))))
          (finally
            (reset! fail? false)
            (d/discard outer)))))))

(deftest a-closed-review-stays-closed-after-refusal-and-can-merge
  (tw/with-room!
    {:systems {"room-kb" {:type :kb}}}
    (fn [parent]
      (let [fork (d/fork-room parent {:isolation :ctx :clone-participants? false})]
        (try
          (systems/edit! (:ctx fork) "room-kb" #(do (dh/transact % [{:datum/text "one"}]) :ok))
          (is (nil? (d/close-room! fork)))
          (is (= ::d/not-the-parent
                 (:type (ex-data (try (d/merge-room (assoc parent :incarnation (random-uuid)) fork)
                                      (catch Exception e e))))))
          (is (= ::stale-review
                 (:type (ex-data (try (d/merge-room parent fork
                                                    {:precheck #(throw (ex-info "Stale review" {:type ::stale-review}))})
                                      (catch Exception e e))))))
          (is (d/room-closed? fork))
          (is (spindel/complete? (:ctx fork)))
          (is (= :open (d/fork-status fork)))
          (is (identical? parent (d/merge-room parent fork)))
          (is (= ["one"] (systems/read! (:ctx parent) "room-kb"
                                        #(dh/q '[:find [?t ...] :where [?e :datum/text ?t]] %))))
          (finally (d/discard fork)))))))

(deftest interrupted-publication-never-replays-or-cleans-an-unresolved-row
  (tw/with-room!
    {:systems {"room-kb" {:type :kb}}}
    (fn [parent]
      (let [fork (d/fork-room parent {:isolation :ctx :clone-participants? false})
            h (host/host (:ctx parent))
            publish! journal/publish!
            dispatched (atom 0)
            confirmations (atom 0)
            reports (atom [])
            cleaned (atom [])]
        (systems/edit! (:ctx fork) "room-kb" #(do (dh/transact % [{:datum/text "visible"}]) :ok))
        (with-redefs [journal/publish! (fn [& args]
                                         (swap! dispatched inc)
                                         (apply publish! args)
                                         (throw (ex-info "Lost reply after durable publication" {})))]
          (is (= ::d/merge-incomplete
                 (:type (ex-data (try (d/merge-room parent fork) (catch Exception error error))))))
          (is (= :incomplete (d/fork-status fork)))
          (is (not (host/active? h)))
          (let [{:keys [plan] :as row} (settlement/describe (d/fork-handle fork))
                confirm! (fn [record observations]
                           (swap! confirmations inc)
                           (is (= (:decision plan) (get-in record [:approval :id])))
                           (is (= {"room-kb" :included} observations))
                           true)
                cleanup! #(system-forks/cleanup-fork-rows! {:report! (fn [_ r] (swap! reports conj r))})]
            (is (= :world-publication (:kind plan)))
            (with-redefs [sdb/open-fork-rows (constantly [row])
                          sdb/write-fork-row! (fn [id update] (swap! cleaned conj [id update]))]
              (is (empty? (cleanup!)))
              (is (empty? @reports))
              (is (empty? @cleaned))
              (is (:complete? (d/reconcile-merge! fork confirm!)))
              (is (:complete? (d/reconcile-merge! fork confirm!)))
              (is (= :merged (d/fork-status fork)))
              (is (= [(:fork/id row)] (cleanup!)))
              (is (= ["room-kb"] (:landed (first @reports))))
              (is (= [[(:fork/id row) {:status :cleaned}]] @cleaned)))))
        (is (= 1 @dispatched @confirmations))
        (is (host/active? h))
        (is (= ["visible"] (systems/read! (:ctx parent) "room-kb"
                                          #(dh/q '[:find [?t ...] :where [?e :datum/text ?t]] %))))))))
