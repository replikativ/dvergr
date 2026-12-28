(ns dvergr.sandbox.rooms-ops-test
  "Rooms operations and the mailbox from agent SCI code on Spindel (port
   step 6c): `dvergr.room/fork!` policy until 6d, `dvergr.mail` resolution."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [dvergr.discourse :as d]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox :as sandbox]
            [dvergr.test-support :as ts]
            [org.replikativ.spindel.core :as spindel]))

(defn- room [id] (d/make-room {:id (keyword (str id "-" (random-uuid))) :ctx (rctx/world) :store (memory/make)}))

(defn- sandbox-of [room]
  (let [i (sandbox/fork-for-session (:ctx room))]
    (sandbox/setup-agent-namespaces! i (:ctx room) :room-id (:id room))
    i))

(defn- ev [i code]
  (let [r (sandbox/eval-code i code :timeout-ms 30000)]
    (if (:success r) [:ok (:value r)] [:err (get-in r [:error :message])])))

(deftest fork-merge-and-discard-from-sci
  (let [parent (room "rooms-ops")
        i (sandbox-of parent)]
    (try
      (testing "a :none fork, then its discard"
        (let [[tag view] (ev i (str "(dvergr.room/fork! " (pr-str (:id parent)) " {:isolation :none})"))]
          (is (= :ok tag) (pr-str view))
          (is (:fork? view))
          (is (= [:ok (dissoc view :forked-from)] (update (ev i (str "(dvergr.room/discard! " (pr-str (:id view)) ")"))
                                                          1 dissoc :forked-from)))))
      (testing "an isolated fork of a room without SCI participants, then its merge"
        (let [[tag view] (ev i (str "(dvergr.room/fork! " (pr-str (:id parent)) ")"))]
          (is (= :ok tag) (pr-str view))
          (is (= :ok (first (ev i (str "(dvergr.room/merge! " (pr-str (:id parent)) " " (pr-str (:id view)) ")")))))))
      (testing "a coordinator can bind a merge to its review"
        (let [[_ fork] (ev i (str "(dvergr.room/fork! " (pr-str (:id parent)) ")"))
              id (pr-str (:id fork))
              merge-with #(ev i (str "(dvergr.room/merge! " (pr-str (:id parent)) " " id " " % ")"))]
          (is (= :err (first (merge-with (pr-str "stale")))))
          (is (= :ok (first (merge-with (str "(:state (dvergr.room/review " id "))")))))))
      (testing "forks are host operations"
        (is (re-find #"host operation"
                     (str (ev i (str "(require '[org.replikativ.spindel.core :refer [task]]) "
                                     "@(task (dvergr.room/fork! " (pr-str (:id parent)) " {:isolation :none}))"))))))
      (finally (d/close-room! parent)))))

;; (6c refused an isolated fork of a room with SCI participants until 6d:
;; dvergr.agent.ctx-fork-sci-test covers the fork now)

(deftest the-mailbox-resolves-where-the-sandbox-acts
  (let [parent (room "rooms-ops-mail")
        i (sandbox-of parent)]
    (try
      (is (= [:ok nil] (ev i "(dvergr.mail/inbox)")) "no mailbox attached")
      (let [conn (ts/register-datahike! (:ctx parent) "mail" :mail)]
        (dh/transact conn [{:datum/text "hello"}])
        (testing "a mailbox attached after the sandbox was built"
          (is (= [:ok #{["hello"]}]
                 (ev i "(require '[datahike.api :as dh]) (dh/q '[:find ?t :where [_ :datum/text ?t]] @(dvergr.mail/inbox))")))
          (is (= [:ok #{["hello"]}]
                 (ev i "(dh/q '[:find ?t :where [_ :datum/text ?t]] @dvergr.mail/*inbox*)")))))
      (finally (d/close-room! parent)))))
