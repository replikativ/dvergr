(ns dvergr.runtime.peer-bus-review-test
  "End-to-end tests for the peer-bus + PR-style merge-review primitives:
   - Per-room messages relay to the peer-bus tagged with origin + scope
   - fork-room emits :dvergr/fork-created
   - propose-merge! emits :dvergr/merge-proposed + a tagged chat message
   - merge-room emits :dvergr/fork-merged
   - discard emits :dvergr/fork-discarded
   - pending-proposals scans a room's log
   Fork transfer and partition (simmis proposals) come back with port step
   5c-3."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [dvergr.runtime.bus :as bus]
            [dvergr.runtime.control :as control]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.discourse :as d]
            [dvergr.substrate.geschichte :as geschichte]
            [dvergr.room.registry :as registry]
            [dvergr.room.store.datahike :as store]
            [dvergr.rooms.forks :as forks]
            [dvergr.runtime.peer-bus :as peer-bus]
            [dvergr.sandbox.work :as sandbox-work]
            [dvergr.substrate.datahike :as sdh]
            [dvergr.system.forks :as fork-lifecycle]
            [dvergr.system.rooms :as srooms]
            [dvergr.test-support :as test-support]
            [dvergr.test-world :as tw]
            [dvergr.substrate.systems :as systems]
            [geschichte.repo :as repo]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.rooms :as rooms]
            [dvergr.rooms.settlement :as settlement]))

;; The daemon's control plane (its control world, the peer bus, the rooms
;; tree) for one test; rooms are worlds of their own, `:ctx` forks are layer
;; forks of them.
(defn- with-control [test-fn]
  (let [preexisting (set (registry/list-rooms))
        control (control/create!)]
    (try
      (test-fn)
      (finally
        (try
          (let [rooms (remove preexisting (registry/list-rooms))]
            (doseq [room rooms
                    :when (and (identical? room (registry/lookup (:id room)))
                               (= :open (d/fork-status room)))]
              (d/discard room))
            (doseq [room rooms
                    :when (identical? room (registry/lookup (:id room)))]
              (is (nil? (d/close-room! room))))
            (is (empty? (remove preexisting (registry/list-rooms)))
                "the test released all of its rooms"))
          (finally (control/stop! control)))))))

(use-fixtures :each with-control)

;; ============================================================================
;; Helpers
;; ============================================================================

(defn- peer-events-of-type [tag]
  (->> (peer-bus/log)
       (filter #(= tag (:type %)))
       vec))

(defn- commit-in! [room path text]
  (geschichte/edit-workspace!
   (geschichte/current-workspace (:ctx room))
   (fn [conn]
     (repo/write! conn path (.getBytes ^String text "UTF-8"))
     (repo/stage-all! conn)
     (repo/commit! conn {:message (str "Add " path)})
     :committed)))

;; ============================================================================
;; Tests
;; ============================================================================

(deftest peer-bus-is-registered-on-daemon-init
  (is (some? (peer-bus/current))))

(deftest fork-room-emits-fork-created-event
  (let [parent (d/room :parent (rctx/world))
        fork   (d/fork-room parent {:isolation :ctx})]
    (is (= {:fork/status :open :fork/room-id (:id fork) :fork/parent-id :parent}
           (select-keys (d/fork-descriptor fork) [:fork/status :fork/room-id :fork/parent-id]))
        "the Room projects its layer settlement record")
    (is (= #{:fork/id :fork/settlement-id :fork/root-id :fork/leaf :fork/systems :fork/status :fork/owner
             :fork/room-id :fork/parent-id :fork/hook-status :fork/locators :fork/decision}
           (set (keys (d/fork-descriptor fork))))
        "the descriptor's contract (D1): exactly these keys, plain data")
    (is (= (d/fork-descriptor fork) (read-string (pr-str (d/fork-descriptor fork)))) "it round-trips as EDN")
    (Thread/sleep 50)                                ; let drain catch up
    (let [evts (peer-events-of-type :dvergr/fork-created)]
      (is (= 1 (count evts)) "exactly one fork-created event")
      (is (= (:id fork) (:dvergr/origin (first evts))))
      (is (= :parent (:dvergr/parent (first evts))))
      (is (= (:fork/id (d/fork-descriptor fork)) (:fork/id (first evts)))))))

(deftest failed-fork-construction-rolls-back-the-world
  (let [parent (d/room :rollback-parent (rctx/world))
        bad (assoc (d/echo :bad)
                   :factory (fn [_]
                              (throw (ex-info "clone failed" {:type ::clone-failed}))))
        discarded (atom [])
        discard! settlement/settle!]
    (d/join parent bad)
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo #"clone failed"
         (with-redefs [settlement/settle!
                       (fn [fork & args]
                         (swap! discarded conj fork)
                         (apply discard! fork args))]
           (d/fork-room parent {:isolation :ctx}))))
    (is (= 1 (count @discarded)) "the unpublished fork was discarded")
    (is (= :discarded (:status (settlement/status (first @discarded)))))
    (is (true? (spindel/await-complete (:world (first @discarded)) 10000 false))
        "its world was closed")
    (is (empty? (registry/children (:id parent)))
        "no partially constructed Room became reachable")
    (is (empty? (registry/structural-children (:id parent)))
        "no stale settlement topology survived rollback")
    (is (empty? (peer-events-of-type :dvergr/fork-discarded))
        "an unpublished fork's rollback is not announced")))

(deftest failed-fork-construction-refuses-a-grant-bypass
  (tw/with-room!
    {:id :rollback-grant-parent}
    (fn [parent]
      (let [bad (assoc (d/echo :bad-grant)
                       :factory (fn [child]
                                  (systems/register! child :unapproved :data {:id "room-data-scratch"})))]
        (d/join parent bad)
        (is (= ::systems/requires-attachment
               (:type (ex-data (try (d/fork-room parent {:isolation :ctx})
                                    (catch Exception e e))))))
        (is (empty? (registry/structural-children (:id parent))))
        (is (empty? (systems/versions (:ctx parent))))))))

(deftest fork-created-observability-failure-does-not-roll-back-publication
  (let [parent (d/room :event-failure-parent (rctx/world))
        discarded (atom 0)
        fork (with-redefs [peer-bus/post! (fn [_ _]
                                            (throw (ex-info "observer unavailable" {})))
                           settlement/settle! (fn [& _] (swap! discarded inc))]
               (d/fork-room parent {:isolation :ctx}))]
    (try
      (is (identical? fork (registry/lookup (:id fork)))
          "the published Room remains authoritative")
      (is (zero? @discarded)
          "a failed control-plane notification cannot settle its live fork")
      (is (= :open (d/fork-status fork)))
      (finally
        (d/discard fork)))))

(deftest propose-merge!-emits-event-and-tagged-message
  (tw/with-room!
    {:id :p :systems {"room-repo-p" {:type :repo}}}
    (fn [parent]
      (let [fork   (d/fork-room parent {:isolation :ctx})
            _      (commit-in! fork "side.txt" "added")
            prop   (d/propose-merge! fork :note "Adds side.txt")]
        (Thread/sleep 100)
        (testing "proposal payload includes a diff"
          (is (string? (get-in prop [:diff :branch])))
          (is (= ["side.txt"] (get-in prop [:diff :files])))
          (is (re-find #"side.txt" (get-in prop [:diff :stat]))))
        (testing "peer-bus saw :dvergr/merge-proposed"
          (let [evts (peer-events-of-type :dvergr/merge-proposed)]
            (is (= 1 (count evts)))
            (is (= (:id fork) (:dvergr/origin (first evts))))))
        (testing "fork's log carries a :dvergr/proposal message"
          (is (= 1 (count (d/pending-proposals fork)))))))))

(deftest merge-room-emits-fork-merged
  (tw/with-room!
    {:id :p :systems {"room-repo-p" {:type :repo}}}
    (fn [parent]
      (let [fork   (d/fork-room parent {:isolation :ctx})
            handle (d/fork-handle fork)]
        (commit-in! fork "m.txt" "m")
        (d/merge-room parent fork)
        (is (= :merged (:status (settlement/status handle))))
        (is (= "m" (String. ^bytes (geschichte/read-workspace! (geschichte/current-workspace (:ctx parent)) #(repo/read % "m.txt"))
                            "UTF-8"))
            "the fork's commit landed in the parent's workspace")
        (Thread/sleep 50)
        (let [evts (peer-events-of-type :dvergr/fork-merged)]
          (is (= 1 (count evts)))
          (is (= (:id fork) (:dvergr/origin (first evts)))))))))

(deftest discard-emits-fork-discarded
  (let [parent (d/room :p (rctx/world))
        fork   (d/fork-room parent {:isolation :ctx})
        handle (d/fork-handle fork)
        later-world (rctx/world)
        later-bus (bus/create-bus {:ctx later-world})]
    (try
      (with-redefs [peer-bus/current (constantly later-bus)]
        (d/discard fork))
      (is (= :discarded (:status (settlement/status handle))))
      (let [evts (peer-events-of-type :dvergr/fork-discarded)]
        (is (= 1 (count evts)))
        (is (= (:id fork) (:dvergr/origin (first evts)))))
      (is (empty? (bus/log later-bus)) "a later peer bus never receives the old fork's event")
      (finally
        (spindel/release-world! later-world)
        (is (true? (spindel/await-complete later-world 5000 false)))))
    (is (nil? (peer-bus/post! later-bus {:type :dvergr/fork-discarded}))
        "a retired peer bus has no live destination")))

;; ---------------------------------------------------------------------------
;; Adoption (D1): a retained fork's settlement moves to a durable owner,
;; splits into caller-keyed leaves, and each leaf settles once

(deftest fork-history-is-private-until-merge
  (tw/with-room!
    {:id :history}
    (fn [parent]
      (let [prior (d/message :human nil "before")
            local (d/message :human nil "after")]
        (d/post! parent prior)
        (let [child (d/fork-room parent {:isolation :ctx})]
          (is (= :history (d/conversation-id child)))
          (is (nil? (:store child)))
          (is (nil? (:durable-append-batch! (:bus child))))
          (is (= [(:id prior)] (mapv :id (d/log child))))
          (d/post! child local)
        ;; The peer may itself deduplicate IDs. Count handoffs at the source.
          (let [forwarded #(get-in (bus/health (:bus child)) [:relay :forwarded])
                deadline (+ (System/nanoTime) 3000000000)]
            (while (and (zero? (forwarded)) (< (System/nanoTime) deadline))
              (Thread/sleep 5))
            (is (= 1 (forwarded)))
            (is (some #(= (:id local) (:id %)) (peer-bus/log))))
          (is (= [(:id prior) (:id local)] (mapv :id (d/messages child))))
          (is (= [(:id prior)] (mapv :id (d/messages parent))))
          (d/discard child))))))

(defn- write! [room sid text]
  (systems/edit! (:ctx room) sid #(do (datahike.api/transact % [{:datum/text text}]) :ok)))

(defn- worked-fork
  "A `:ctx` fork of `parent` that wrote into both stores."
  [parent]
  (let [fork (d/fork-room parent {:isolation :ctx})]
    (write! fork "room-kb-a" "a work")
    (write! fork "room-kb-b" "b work")
    fork))

(defn- adopt [fork owner & [opts]]
  (forks/adopt! fork owner (merge {:prepare! (fn [descriptor] [:receipt (:fork/id descriptor)])} opts)))

(defn- discard-adoption! [transfer]
  (when (:ok? transfer)
    (forks/release-adoption! (forks/settle-adoption! transfer :discard))))

(defn- error-type [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(defn- texts [room sid] (systems/read! (:ctx room) sid #(vec (test-support/texts (delay %)))))

(defn- partition! [transfer split]
  ;; The two fixtures write independent literal facts to disjoint databases.
  (forks/partition-adoption! transfer split {:independent? (fn [_ _] true)}))

(deftest fork-transfer-is-durability-first-and-affine
  (tw/with-room!
    {:id :transfer-durable :systems {"room-kb-a" {:type :kb} "room-kb-b" {:type :kb}}}
    (fn [parent]
      (let [fork (worked-fork parent)
            seen (atom nil)
            transfer (adopt fork :governance
                            {:prepare! (fn [descriptor]
                                     ;; durability first: the owner is recorded
                                     ;; while the fork still settles itself
                                         (reset! seen [descriptor (d/fork-status fork)])
                                         :receipt)})]
        (is (:ok? transfer) (pr-str transfer))
        (is (= [:governance :open] [(:fork/owner (first @seen)) (second @seen)]))
        (is (= :receipt (:fork/receipt transfer)))
        (is (= :transferred (:fork/status (:fork/descriptor transfer))))
        (testing "the fork room can no longer settle itself"
          (is (= ::d/adopted (error-type #(d/merge-room parent fork))))
          (is (false? (:ok? (forks/discard! fork))))
          (is (false? (:ok? (adopt fork :someone-else))) "authority moved once"))
        (testing "the owner settles it"
          (let [settled (forks/settle-adoption! transfer :merge)]
            (try
              (is (= :committed (get-in settled [:fork/settlement :status])))
              (is (= ["a work"] (texts parent "room-kb-a")))
              (finally (forks/release-adoption! settled)))))))))

(deftest transferred-world-partitions-into-exhaustive-affine-authority
  (tw/with-room!
    {:id :transfer-partition :systems {"room-kb-a" {:type :kb} "room-kb-b" {:type :kb}}}
    (fn [parent]
      (let [transfer (adopt (worked-fork parent) [:proposal 1])]
        (is (= ::forks/invalid-partition
               (error-type #(partition! transfer {:a #{"room-kb-a"}})))
            "a split must cover every system")
        (is (= ::forks/invalid-partition
               (error-type #(partition! transfer {:a #{"room-kb-a" "room-kb-b"} :b #{"room-kb-b"}})))
            "and not overlap")
        (let [tree (partition! transfer {:a #{"room-kb-a"} :b #{"room-kb-b"}})
              [a b] (:fork/partitions tree)]
          (is (= :partitioned (:fork/status (:fork/descriptor tree))))
          (is (= [:a :b] (mapv :fork/leaf (:fork/partitions tree))))
          (is (= {"room-kb-a" {:type :kb :merge-rank 2}}
                 (update-vals (:fork/systems (:fork/descriptor a)) #(select-keys % [:type :merge-rank]))))
          (forks/settle-adoption! a :merge)
          (forks/settle-adoption! b :discard)
          (is (= ["a work"] (texts parent "room-kb-a")))
          (is (= [] (texts parent "room-kb-b")) "the discarded leaf's system did not land")
          (is (= ::forks/settled (error-type #(forks/settle-adoption! a :discard))) "each leaf settles once")
          (is (true? (forks/release-adoption! tree))))))))

(deftest partition-commit-failure-returns-every-live-capability
  ;; D1: no partition-commit phase. Leaf ids are deterministic, so the owner
  ;; records its components before partitioning; a repeated split returns
  ;; the same leaves, a different one is refused
  (tw/with-room!
    {:id :transfer-leaf-ids :systems {"room-kb-a" {:type :kb} "room-kb-b" {:type :kb}}}
    (fn [parent]
      (let [transfer (adopt (worked-fork parent) [:proposal 2])
            root-id (:fork/id (:fork/descriptor transfer))
            named {:a (forks/leaf-id root-id :a) :b (forks/leaf-id root-id :b)}
            split {:a #{"room-kb-a"} :b #{"room-kb-b"}}
            tree (partition! transfer split)]
        (is (= named (into {} (map (juxt :fork/leaf (comp :fork/id :fork/descriptor)) (:fork/partitions tree))))
            "the leaves have the ids the owner named before")
        (is (= (mapv (comp :fork/settlement-id :fork/descriptor) (:fork/partitions tree))
               (mapv (comp :fork/settlement-id :fork/descriptor) (:fork/partitions (partition! transfer split))))
            "repeating the split returns the same leaves")
        (is (= ::forks/invalid-partition
               (error-type #(partition! transfer {:x #{"room-kb-a"} :y #{"room-kb-b"}}))))
        (doseq [leaf (:fork/partitions tree)] (forks/settle-adoption! leaf :discard))
        (forks/release-adoption! tree)))))

(deftest governed-settlement-prepares-exactly-one-concurrent-decision
  (tw/with-room!
    {:id :transfer-concurrent :systems {"room-kb-a" {:type :kb} "room-kb-b" {:type :kb}}}
    (fn [parent]
      (let [transfer (adopt (worked-fork parent) [:proposal 3])
            prepared (atom 0)
            entered (promise) go (promise)
            first-settle (future (forks/settle-adoption! transfer :merge
                                                         {:prepare! (fn [_]
                                                                      (swap! prepared inc)
                                                                      (deliver entered true)
                                                                      (when-not (deref go 10000 false)
                                                                        (throw (ex-info "Settlement gate timed out" {}))))}))]
        (try
          (is (true? (deref entered 10000 ::timeout)))
          (is (= ::forks/settling
                 (error-type #(forks/settle-adoption! transfer :discard {:prepare! (fn [_] (swap! prepared inc))}))))
          (finally
            (deliver go true)
            (let [settled (deref first-settle 10000 ::timeout)]
              (is (= :committed (get-in settled [:fork/settlement :status])))
              (is (= 1 @prepared) "exactly one decision was prepared")
              (when (map? settled) (forks/release-adoption! settled)))))))))

(deftest whole-world-governance-retries-only-portable-durable-commit
  (tw/with-room!
    {:id :transfer-retry :systems {"room-kb-a" {:type :kb} "room-kb-b" {:type :kb}}}
    (fn [parent]
      (let [transfer (adopt (worked-fork parent) [:proposal 4])
            commits (atom 0)
            settled (forks/settle-adoption! transfer :merge
                                            {:commit! (fn [_] (when (= 1 (swap! commits inc))
                                                                (throw (ex-info "projection unavailable" {}))))})]
        (is (= :commit-failed (get-in settled [:fork/settlement :status])))
        (is (= ["a work"] (texts parent "room-kb-a")) "the stores landed: the outcome stands")
        (is (thrown? clojure.lang.ArityException
                     (apply forks/retry-settlement-commit! [settled (constantly nil)])))
        (let [retried (forks/retry-settlement-commit! settled)]
          (is (= :committed (get-in retried [:fork/settlement :status])))
          (is (= 2 @commits) "only the commit ran again")
          (is (= ["a work"] (texts parent "room-kb-a")) "the substrate was not merged twice")
          (forks/release-adoption! retried))))))

(deftest failed-settlement-compensation-retains-recovery-receipt
  ;; compensation is the caller's catch (D1): a refused settlement throws a
  ;; dvergr error with the record still the owner's, nothing landed
  (tw/with-room!
    {:id :transfer-refused :systems {"room-kb-a" {:type :kb} "room-kb-b" {:type :kb}}}
    (fn [parent]
      (let [transfer (adopt (worked-fork parent) [:proposal 5])
            settling (atom #{})
            result (try (forks/settle-adoption! transfer :merge
                                                {:prepare! (fn [d] (swap! settling conj (:fork/id d))
                                                             (throw (ex-info "permission refused" {})))})
                        (catch clojure.lang.ExceptionInfo e
                          (swap! settling empty)   ; the caller's compensation
                          (ex-data e)))]
        (is (= [::forks/merge-refused false] [(:type result) (:landed? result)]))
        (is (= ::forks/not-commit-recoverable
               (error-type #(forks/retry-settlement-commit! transfer))))
        (is (empty? @settling))
        (is (= :transferred (:fork/status (forks/fork-descriptor transfer))))
        (is (= [] (texts parent "room-kb-a")))
        (forks/settle-adoption! transfer :discard)
        (forks/release-adoption! transfer)))))

(deftest failed-transfer-preparation-preserves-the-review-world
  (tw/with-room!
    {:id :transfer-prepare-failed :systems {"room-kb-a" {:type :kb} "room-kb-b" {:type :kb}}}
    (fn [parent]
      (let [fork (worked-fork parent)
            result (adopt fork [:proposal 6] {:prepare! (fn [_] (throw (ex-info "store unavailable" {})))})]
        (is (= {:ok? false :prepared? false} (select-keys result [:ok? :prepared?])))
        (is (= :open (d/fork-status fork)) "authority did not move")
        (is (identical? fork (registry/lookup (:id fork))) "the fork stays registered")
        (is (= :reviewable (:tier (forks/review fork))) "and reviewable")
        (let [transfer (adopt fork [:proposal 6])]
          (try
            (is (:ok? transfer) "a later adoption succeeds")
            (finally (discard-adoption! transfer))))))))

(deftest transfer-waits-for-an-active-listener-callback
  ;; the transfer acts on a fork whose runtime ended: the close joins a
  ;; callback still running
  (tw/with-room!
    {:id :transfer-listener :systems {"room-kb-a" {:type :kb} "room-kb-b" {:type :kb}}}
    (fn [parent]
      (let [fork (worked-fork parent)
            exited (promise)
            _ (d/on-each-message fork (fn [_] (try (Thread/sleep 200) (finally (deliver exited true)))))
            _ (d/post! fork (d/message :human nil "in flight"))
            _ (Thread/sleep 20)
            transfer (adopt fork [:proposal 7])]
        (try
          (is (:ok? transfer))
          (is (realized? exited) "the callback had exited when authority moved")
          (is (d/room-closed? fork))
          (finally (discard-adoption! transfer)))))))

(deftest transfer-requires-compensation-before-fencing-the-room
  ;; durability first: no prepare! callback, no adoption, and nothing of the
  ;; fork was touched
  (tw/with-room!
    {:id :transfer-no-prepare :systems {"room-kb-a" {:type :kb} "room-kb-b" {:type :kb}}}
    (fn [parent]
      (let [fork (worked-fork parent)
            result (forks/adopt! fork [:proposal 8] {})]
        (is (= [false ::forks/durable-prepare-required] [(:ok? result) (:type result)]))
        (is (not (d/room-closed? fork)) "its runtime still runs")
        (is (= :open (d/fork-status fork)))))))

(deftest transfer-fence-rejects-participants-and-children-during-prepare
  (tw/with-room!
    {:id :transfer-fenced :systems {"room-kb-a" {:type :kb} "room-kb-b" {:type :kb}}}
    (fn [parent]
      (let [fork (worked-fork parent)
            during (atom nil)
            transfer (adopt fork [:proposal 9]
                            {:prepare! (fn [_]
                                         (reset! during
                                                 [(d/room-closed? fork)
                                                  (some? (error-type #(d/post! fork (d/message :human nil "late"))))])
                                         :receipt)})]
        (try
          (is (:ok? transfer))
          (is (= [true true] @during) "while the owner prepares, the room admits nothing")
          (finally (discard-adoption! transfer)))))))

(deftest failed-compensation-keeps-the-world-fenced-for-recovery
  ;; the owner was recorded but authority did not move: the result says so,
  ;; the caller compensates, and the fork stays open for a later adoption
  (tw/with-room!
    {:id :transfer-after-prepare :systems {"room-kb-a" {:type :kb} "room-kb-b" {:type :kb}}}
    (fn [parent]
      (let [fork (worked-fork parent)
            result (with-redefs [settlement/transfer! (fn [& _] (throw (ex-info "transfer interrupted" {})))]
                     (adopt fork [:proposal 10]))]
        (is (= {:ok? false :prepared? true :receipt [:receipt (:fork/id (d/fork-descriptor fork))]}
               (select-keys result [:ok? :prepared? :receipt])))
        (is (= :open (d/fork-status fork)))
        (let [transfer (adopt fork [:proposal 10])]
          (try
            (is (:ok? transfer))
            (finally (discard-adoption! transfer))))))))

(deftest transfer-race-aborts-the-durable-preparation
  (tw/with-room!
    {:id :transfer-race :systems {"room-kb-a" {:type :kb} "room-kb-b" {:type :kb}}}
    (fn [parent]
      (let [fork (worked-fork parent)
            entered (promise) go (promise)
            first-adoption (future (adopt fork :first {:prepare! (fn [_]
                                                                   (deliver entered true)
                                                                   (or (deref go 10000 nil)
                                                                       (throw (ex-info "Adoption gate timed out" {}))))}))
            second-adoption (volatile! nil)]
        (try
          (is (true? (deref entered 10000 ::timeout)))
          (vreset! second-adoption (adopt fork :second))
          (finally
            (deliver go :first)
            (let [first-result (deref first-adoption 10000 ::timeout)
                  results [first-result @second-adoption]
                  winner (first (filter :ok? results))]
              (try
                (is (= 1 (count (filter :ok? results))) "one owner wins")
                (is (every? :prepared? (remove :ok? results)) "the loser learns it must compensate")
                (is (= (if (:ok? first-result) :first :second)
                       (:fork/owner (d/fork-descriptor fork))))
                (finally (discard-adoption! winner))))))))))

(deftest parent-transfer-requires-children-to-settle-first
  (tw/with-room!
    {:id :transfer-children :systems {"room-kb-a" {:type :kb} "room-kb-b" {:type :kb}}}
    (fn [parent]
      (let [fork (worked-fork parent)
            child (d/fork-room fork {:isolation :ctx})
            result (adopt fork [:proposal 11])]
        (is (= [false ::forks/open-children false] ((juxt :ok? :type :prepared?) result)))
        (d/discard child)
        (let [transfer (adopt fork [:proposal 11])]
          (try
            (is (:ok? transfer))
            (finally (discard-adoption! transfer))))))))

(deftest transferred-child-remains-structurally-owned-until-settlement
  ;; P5/P7: an adopted fork stays registered, addressable and reviewable
  ;; until its owner settles it, and counts as unsettled for its parent
  (tw/with-room!
    {:id :transfer-structural :systems {"room-kb-a" {:type :kb} "room-kb-b" {:type :kb}}}
    (fn [parent]
      (let [fork (worked-fork parent)
            transfer (adopt fork [:proposal 12])]
        (is (identical? fork (registry/lookup (:id fork))))
        (is (= [(:id fork)] (mapv :fork/id (registry/structural-children (:id parent)))))
        (is (string? (forks/state-token fork)))
        (is (contains? (forks/fork-diff transfer) "room-kb-a"))
        (is (= [(:id fork)] (:forks (dvergr.rooms/archive-room! parent))) "an adopted fork blocks its parent's deletion")
        (let [settled (forks/settle-adoption! transfer :discard)]
          (forks/release-adoption! settled))
        (is (nil? (registry/lookup (:id fork))))
        (is (empty? (registry/structural-children (:id parent))))))))

(deftest transferred-ancestry-requires-a-terminal-authority-state
  (tw/with-room!
    {:id :transfer-terminal :systems {"room-kb-a" {:type :kb} "room-kb-b" {:type :kb}}}
    (fn [parent]
      (let [transfer (adopt (worked-fork parent) [:proposal 13])
            tree (partition! transfer {:a #{"room-kb-a"} :b #{"room-kb-b"}})
            [a b] (:fork/partitions tree)]
        (is (= ::forks/not-settled (error-type #(forks/release-adoption! tree))))
        (let [a (forks/settle-adoption! a :merge)]
          (is (= ::forks/partition-cannot-release (error-type #(forks/release-adoption! a))))
          (is (= ::forks/not-settled (error-type #(forks/release-adoption! (assoc tree :fork/partitions [a b])))))
          (let [b (forks/settle-adoption! b :discard)]
            (is (true? (forks/release-adoption! (assoc tree :fork/partitions [a b]))))))))))

(deftest a-parents-end-dismisses-adopted-leaves-through-the-standing-hook
  ;; P2: the owner hears of every terminal outcome, the parent-ended
  ;; discard included
  (tw/with-room!
    {:id :transfer-parent-ended :systems {"room-kb-a" {:type :kb} "room-kb-b" {:type :kb}}}
    (fn [parent]
      (let [heard (atom [])
            completed (promise)
            transfer (adopt (worked-fork parent) [:proposal 14]
                            {:on-settled (fn [event]
                                           (when (= 2 (count (swap! heard conj event)))
                                             (deliver completed true)))})
            tree (partition! transfer {:a #{"room-kb-a"} :b #{"room-kb-b"}})
            [a] (:fork/partitions tree)]
        (forks/settle-adoption! a :merge)
        (d/close-room! parent)
        (is (true? (deref completed 10000 false)))
        (try
          (is (= #{[:merged nil] [:discarded :parent-ended]} (set (map (juxt :status :reason) @heard))))
          (is (= #{:a :b} (set (map :leaf @heard))))
          (finally (forks/release-adoption! tree)))))))

(deftest failed-merge-reopens-listener-admission
  ;; a refusal before any store changed (F5): the fork's runtime restarts,
  ;; its listeners, SCI work admission and relay with it
  (let [parent (d/room :failed-merge-listener-parent (rctx/world))
        fork (d/fork-room parent {:isolation :ctx})
        relayed (promise)
        _listener (d/on-each-message fork (fn [_] (deliver relayed true)))
        error (try
                (d/merge-room parent fork {:precheck #(throw (ex-info "preflight conflict" {}))})
                (catch clojure.lang.ExceptionInfo error error))]
    (is (= "preflight conflict" (ex-message error)))
    (is (= :open (d/fork-status fork)))
    (is (= :open (get-in @@#'sandbox-work/rooms*
                         [(#'sandbox-work/lifecycle-key (:ctx fork) (:id fork)) :state]))
        "failed settlement reopens the exact SCI work-admission generation")
    (d/post! fork (d/message :human nil "relay after failed merge"))
    (is (= true (deref relayed 2000 ::timeout)))
    (Thread/sleep 100)
    (is (some #(= "relay after failed merge" (:content %))
              (filter #(= (:id fork) (:dvergr/origin %)) (peer-bus/log)))
        "the restarted relay mirrors the fork's posts")
    (d/discard fork)))

(deftest concurrent-merge-has-one-integration-owner
  (do
    (let [parent (d/room :single-merge-owner-parent (rctx/world))
          fork (d/fork-room parent {:isolation :none :clone-participants? false})
          entered (promise)
          release (promise)
          ;; the callback ignores interruption: the first merge's listener
          ;; drain waits for it to exit, so that merge holds the settlement
          _listener (d/on-each-message
                     fork
                     (fn [_]
                       (deliver entered true)
                       (loop []
                         (when-not (try (deref release) true
                                        (catch InterruptedException _ false))
                           (recur)))))]
      (d/post! fork (d/message :human nil "merge exactly once"))
      (is (= true (deref entered 2000 ::timeout)))
      (let [first-merge (future
                          (do
                            (d/merge-room parent fork)))
            _ (Thread/sleep 50)
            contender (try
                        (d/merge-room parent fork)
                        (catch clojure.lang.ExceptionInfo error error))]
        ;; the first merge holds the fork's settlement: the contender is
        ;; refused before it touches the lifecycle
        (is (= ::d/already-settled (:type (ex-data contender))))
        (is (true? (:in-progress? (ex-data contender))))
        (is (= {:op :merged :parent (:id parent)} (d/settlement-claim fork)))
        (deliver release true)
        (is (identical? parent (deref first-merge 5000 ::timeout)))
        (is (= 1 (count (filter #(= "merge exactly once" (:content %))
                                (d/log parent)))))))))

(deftest room-messages-relay-to-peer-bus-with-scope-tag
  (do
    (let [parent (d/room :pp (rctx/world))
          fork   (d/fork-room parent {:isolation :ctx})]
      (bus/post! (:bus parent) {:type :test/ping :from :tester :body "parent"})
      (bus/post! (:bus fork)   {:type :test/ping :from :tester :body "fork"})
      (Thread/sleep 100)
      (let [pings (do
                    (->> (peer-bus/log)
                         (filter #(= :test/ping (:type %)))
                         vec))
            parent-ping (first (filter #(= :pp (:dvergr/origin %)) pings))
            fork-ping   (first (filter #(= (:id fork) (:dvergr/origin %)) pings))]
        (is (= 2 (count pings)))
        (testing "parent's relay is tagged :scope :room"
          (is (= :room (:dvergr/scope parent-ping))))
        (testing "fork's relay is tagged :scope :fork"
          (is (= :fork (:dvergr/scope fork-ping))))))))
