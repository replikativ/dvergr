(ns dvergr.retention-test
  "Process-global tables are bounded by live work, not by history (spec-v2
   §11, architecture audit §7): what a finished Room, Run, search or job put
   there leaves with it."
  (:require [clojure.test :refer [deftest is]]
            [dvergr.agent.world :as world]
            [dvergr.discourse :as d]
            [dvergr.resource :as resource]
            [dvergr.retention-support :as rs]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx])
  (:import [java.lang.ref WeakReference]))

(defn- closed-room-with-a-finished-run
  "Open a Run world on a fresh room, discard it, close the room. Only weak
   references and the room's id leave this fn."
  []
  (let [room (d/make-room {:id (keyword (str "retention-" (random-uuid)))
                           :ctx (rctx/world) :store (memory/make)})
        w (world/open! room (random-uuid) :discard)]
    (is (identical? room (resource/ledger-room (:id room))) "a Run world's record room funds it")
    (is (= :discarded (:status (world/settle! w :completed))))
    (is (nil? (d/close-room! room)))
    {:id (:id room)
     :room (WeakReference. room)
     :world (WeakReference. (:ctx room))}))

(deftest a-closed-room-leaves-the-resource-ledger
  ;; resource/ledger-rooms kept every record Room a Run world opened on: a
  ;; closed room's world, bus log and stores stayed reachable, and with
  ;; them every weak-keyed table entry of that world
  (let [{:keys [id room world]} (closed-room-with-a-finished-run)]
    (is (nil? (resource/ledger-room id)) "resource/ledger-rooms still holds the closed room")
    (is (rs/collected? world)
        (str "the closed room's world is retained; tables holding it: "
             (some-> (.get ^WeakReference world) rs/world-retainers)
             ", tables holding its room: " (some-> (.get ^WeakReference room) rs/room-retainers)))))
