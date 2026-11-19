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
            [dvergr.rooms.forks :as forks]
            [dvergr.runtime.peer-bus :as peer-bus]
            [dvergr.sandbox.work :as sandbox-work]
            [dvergr.substrate.datahike :as sdh]
            [dvergr.system.forks :as fork-lifecycle]
            [dvergr.system.rooms :as srooms]
            [dvergr.test-support :as test-support]
            [geschichte.repo :as repo]
            [org.replikativ.spindel.v2.core :as v2]
            [org.replikativ.spindel.v2.yggdrasil :as vygg]))

;; The daemon's control plane (its control world, the peer bus, the rooms
;; tree) for one test; rooms are worlds of their own, `:ctx` forks are layer
;; forks of them.
(defn- with-control [test-fn]
  (let [control (control/create!)]
    (try
      (test-fn)
      (finally
        (doseq [room (registry/list-rooms)] (d/close-room! room))
        (control/stop! control)))))

(use-fixtures :each with-control)

;; ============================================================================
;; Helpers
;; ============================================================================

(defn- peer-events-of-type [tag]
  (->> (peer-bus/log)
       (filter #(= tag (:type %)))
       vec))

(defn- pending-5c-3 [what]
  (test-support/skip! (str what ": fork transfer/partition, port step 5c-3")))

(defn- room-with-repo
  "A room whose world holds a repository (`room-repo-<id>`)."
  [id]
  (let [room (d/room id (rctx/world))]
    (test-support/register-repository! (:ctx room) (str "room-repo-" (name id)))
    room))

(defn- commit-in!
  "Write `path` in `room`'s workspace and commit it (in a fork: on its
   branch)."
  [room path text]
  (let [{:keys [conn]} (geschichte/current-workspace (:ctx room))]
    (repo/write! conn path (.getBytes ^String text "UTF-8"))
    (repo/stage-all! conn)
    (repo/commit! conn {:message (str "Add " path)})))

;; ============================================================================
;; Tests
;; ============================================================================

(deftest peer-bus-is-registered-on-daemon-init
  (is (some? (peer-bus/current))))

(deftest fork-room-emits-fork-created-event
  (let [parent (d/room :parent (rctx/world))
        fork   (d/fork-room parent {:isolation :ctx})]
    (is (= {:status :open :meta {:room-id (:id fork) :parent-id :parent :origin-slug "parent"}}
           (select-keys (d/fork-descriptor fork) [:status :meta]))
        "the Room projects its layer settlement record")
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
        rooms-before (set (keys (registry/snapshot)))
        discarded (atom [])
        discard! vygg/discard!]
    (d/join parent bad)
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo #"clone failed"
         (with-redefs [vygg/discard!
                       (fn [fork & args]
                         (swap! discarded conj fork)
                         (apply discard! fork args))]
           (d/fork-room parent {:isolation :ctx}))))
    (is (= 1 (count @discarded)) "the unpublished fork was discarded")
    (is (= :discarded (:status (vygg/status (first @discarded)))))
    (is (true? (v2/await-complete (:world (first @discarded)) 10000 false))
        "its world was closed")
    (is (= rooms-before (set (keys (registry/snapshot))))
        "no partially constructed Room became reachable")
    (is (empty? (registry/structural-children (:id parent)))
        "no stale settlement topology survived rollback")
    (is (empty? (peer-events-of-type :dvergr/fork-discarded))
        "an unpublished fork's rollback is not announced")))

(deftest failed-fork-construction-drops-deferred-grants
  ;; F8: a store a fork creates is a child-only registration carrying its
  ;; grant; the rollback's discard deletes it (its `:cleanup`)
  (let [parent (d/room :rollback-grant-parent (rctx/world))
        grant {:room-id (random-uuid) :name "scratch" :scope (str (random-uuid)) :type :data}
        dropped (atom [])
        bad (assoc (d/echo :bad-grant)
                   :factory (fn [child]
                              (sdh/provision! child {:cfg {:store {:backend :memory :id (random-uuid)}
                                                           :schema-flexibility :read}
                                                     :schema? false :system-name "room-data-scratch"
                                                     :system-type :data :meta {:grant grant}
                                                     :policy {:cleanup fork-lifecycle/child-only-cleanup}})
                              (throw (ex-info "clone failed after grant" {}))))]
    (d/join parent bad)
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo #"clone failed after grant"
         (with-redefs [srooms/drop-fork-grant! #(swap! dropped conj %)]
           (d/fork-room parent {:isolation :ctx}))))
    (is (= [grant] @dropped)
        "rollback releases storage grants provisioned inside the child world")))

(deftest fork-created-observability-failure-does-not-roll-back-publication
  (let [parent (d/room :event-failure-parent (rctx/world))
        discarded (atom 0)
        fork (with-redefs [peer-bus/post! (fn [_]
                                            (throw (ex-info "observer unavailable" {})))
                           vygg/discard! (fn [& _] (swap! discarded inc))]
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
  (let [parent (room-with-repo :p)
        fork   (d/fork-room parent {:isolation :ctx})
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
      (is (= 1 (count (d/pending-proposals fork)))))))

(deftest merge-room-emits-fork-merged
  (let [parent (room-with-repo :p)
        fork   (d/fork-room parent {:isolation :ctx})
        handle (d/fork-handle fork)]
    (commit-in! fork "m.txt" "m")
    (d/merge-room parent fork)
    (is (= :merged (:status (vygg/status handle))))
    (is (= "m" (String. ^bytes (repo/read (:conn (geschichte/current-workspace (:ctx parent))) "m.txt")
                        "UTF-8"))
        "the fork's commit landed in the parent's workspace")
    (Thread/sleep 50)
    (let [evts (peer-events-of-type :dvergr/fork-merged)]
      (is (= 1 (count evts)))
      (is (= (:id fork) (:dvergr/origin (first evts)))))))

(deftest discard-emits-fork-discarded
  (let [parent (d/room :p (rctx/world))
        fork   (d/fork-room parent {:isolation :ctx})
        handle (d/fork-handle fork)]
    (d/discard fork)
    (is (= :discarded (:status (vygg/status handle))))
    (Thread/sleep 50)
    (let [evts (peer-events-of-type :dvergr/fork-discarded)]
      (is (= 1 (count evts)))
      (is (= (:id fork) (:dvergr/origin (first evts)))))))

(deftest fork-transfer-is-durability-first-and-affine
  (pending-5c-3 "fork-transfer-is-durability-first-and-affine"))

(deftest transferred-world-partitions-into-exhaustive-affine-authority
  (pending-5c-3 "transferred-world-partitions-into-exhaustive-affine-authority"))

(deftest partition-commit-failure-returns-every-live-capability
  (pending-5c-3 "partition-commit-failure-returns-every-live-capability"))

(deftest governed-settlement-prepares-exactly-one-concurrent-decision
  (pending-5c-3 "governed-settlement-prepares-exactly-one-concurrent-decision"))

(deftest whole-world-governance-retries-only-portable-durable-commit
  (pending-5c-3 "whole-world-governance-retries-only-portable-durable-commit"))

(deftest failed-settlement-compensation-retains-recovery-receipt
  (pending-5c-3 "failed-settlement-compensation-retains-recovery-receipt"))

(deftest failed-transfer-preparation-preserves-the-review-world
  (pending-5c-3 "failed-transfer-preparation-preserves-the-review-world"))

(deftest transfer-waits-for-an-active-listener-callback
  (pending-5c-3 "transfer-waits-for-an-active-listener-callback"))

(deftest transfer-requires-compensation-before-fencing-the-room
  (pending-5c-3 "transfer-requires-compensation-before-fencing-the-room"))

(deftest transfer-fence-rejects-participants-and-children-during-prepare
  (pending-5c-3 "transfer-fence-rejects-participants-and-children-during-prepare"))

(deftest failed-compensation-keeps-the-world-fenced-for-recovery
  (pending-5c-3 "failed-compensation-keeps-the-world-fenced-for-recovery"))

(deftest transfer-race-aborts-the-durable-preparation
  (pending-5c-3 "transfer-race-aborts-the-durable-preparation"))

(deftest parent-transfer-requires-children-to-settle-first
  (pending-5c-3 "parent-transfer-requires-children-to-settle-first"))

(deftest transferred-child-remains-structurally-owned-until-settlement
  (pending-5c-3 "transferred-child-remains-structurally-owned-until-settlement"))

(deftest transferred-ancestry-requires-a-terminal-authority-state
  (pending-5c-3 "transferred-ancestry-requires-a-terminal-authority-state"))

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
