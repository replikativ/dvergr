(ns dvergr.rooms.fork-isolation-test
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.discourse :as d]
            [dvergr.room.store.memory :as memory]
            [dvergr.rooms.forks :as forks]
            [dvergr.runtime.ctx :as rctx]))

(deftest isolation-is-the-rooms-own-capability-not-its-worlds-ancestry
  (let [host (d/make-room {:id (keyword (str "isolation-host-" (random-uuid)))
                           :ctx (rctx/world) :store (memory/make)})
        ;; A room's world may itself be a fork of another world. This
        ;; ancestry does not make the room, or a conversational fork of it,
        ;; an isolated Room fork with substrate settlement authority.
        room-world (rctx/fork-world! (:ctx host))
        room (d/make-room {:id (keyword (str "isolation-room-" (random-uuid)))
                           :ctx room-world :store (memory/make)})]
    (try
      (testing "a normal room may live in a forked world"
        (is (rctx/descendant-world? room-world (:ctx host)))
        (is (false? (forks/fork? room)))
        (is (false? (forks/ctx-fork? room)))
        (is (false? (forks/ctx-fork? host)))
        (is (false? (forks/ctx-fork? nil))))
      (let [shared (d/fork-room room {:isolation :none})]
        (try
          (testing "a conversational fork shares that forked world"
            (is (forks/fork? shared))
            (is (identical? room-world (:ctx shared)))
            (is (nil? (d/fork-handle shared)))
            (is (false? (forks/ctx-fork? shared))))
          (let [isolated (d/fork-room room {:isolation :ctx})]
            (try
              (testing "an isolated fork has its own world and settlement record"
                (is (forks/fork? isolated))
                (is (not (identical? room-world (:ctx isolated))))
                (is (rctx/descendant-world? (:ctx isolated) room-world))
                (is (some? (d/fork-handle isolated)))
                (is (true? (forks/ctx-fork? isolated)))
                (is (= :open (d/fork-status isolated))))
              (finally (d/discard isolated))))
          (finally (d/discard shared))))
      (finally
        (d/close-room! room)
        (d/close-room! host)))))
