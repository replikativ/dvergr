(ns dvergr.close-census-test
  "Spec §11 close census (L8): after closing rooms with activity — replies,
   listeners, timers, `:none` forks and host work in flight — nothing the
   rooms ran is live, every room world is complete and the per-room host
   registries are empty."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.discourse :as d]
            [dvergr.room.registry :as registry]
            [dvergr.room.store.memory :as memory]
            [dvergr.rooms.facts :as facts]
            [dvergr.rooms.messages :as msgs]
            [dvergr.rooms.scheduler :as rsched]
            [dvergr.rooms.tree :as tree]
            [dvergr.runtime.bus :as bus]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.host :as host]
            [dvergr.runtime.preparation :as preparation]
            [dvergr.runtime.room-scope :as room-scope]
            [org.replikativ.spindel.core :as spindel])
  (:import [java.util.concurrent CountDownLatch TimeUnit]))

(defn- host-records [room-id]
  (into {} (remove (comp nil? val))
        {:messages (get @@#'msgs/room-signals room-id)
         :facts (get @@#'facts/feeds room-id)
         :scheduler (get @@#'rsched/room-schedulers room-id)
         :tree (get @@#'tree/watched room-id)}))

(deftest closing-rooms-leaves-nothing-live
  (let [n 4
        started (CountDownLatch. (* 3 n))
        running (atom 0)
        ;; host work that runs until it is interrupted
        work! (fn []
                (swap! running inc)
                (.countDown started)
                (try (Thread/sleep 600000)
                     (catch InterruptedException _ nil)
                     (finally (swap! running dec))))
        rooms (vec (for [_ (range n)]
                     (d/make-room {:id (keyword (str "census-" (random-uuid)))
                                   :ctx (rctx/world) :store (memory/make)})))
        forks (mapv (fn [room]
                      (d/join room (d/echo :echo))
                      (d/join room (d/participant {:id :worker
                                                   :on-message (fn [_ _] (spindel/task (host/blocking (work!))))}))
                      (d/on-each-message room (fn [m] (when (= "block" (:content m)) (work!))))
                      (facts/watch! room ::census (fn []))
                      ;; a timer the room runs
                      (d/spawn-in! room #(spindel/task (spindel/sleep 600000)))
                      (let [fork (d/fork-room room {:isolation :none})]
                        (d/join fork (d/participant {:id :prober
                                                     :on-message (fn [_ _] (spindel/task (host/blocking (work!))))}))
                        (d/post! fork (d/message :human :prober "probe" nil))
                        (let [pos (bus/tail-position (:bus room))]
                          (d/post! room (d/message :human :echo "hi" nil))
                          ;; the echo's reply (after the post itself)
                          (is (= "echo: hi" (:content (first (spindel/value (second (spindel/value pos 3000 nil)) 3000 nil))))))
                        (d/post! room (d/message :human :worker "block" nil))
                        fork))
                    rooms)]
    (is (.await started 5 TimeUnit/SECONDS) "every room has host work in flight")
    (is (= (* 3 n) @running))
    (testing "every close completes"
      (is (every? nil? (mapv #(d/close-room! % {:deadline-ms 10000}) rooms))))
    (testing "nothing the rooms ran is live"
      (is (zero? @running) "every host work exited before its room's close returned")
      (is (every? #(spindel/complete? (:ctx %)) rooms)
          "every room world is complete: no task, offload, timer or subscription left")
      (is (every? #(room-scope/joined? (:scope %)) forks) "every fork's owner joined")
      (is (every? d/room-closed? (concat rooms forks)))
      (is (every? #(nil? (registry/lookup (:id %))) (concat rooms forks)))
      (is (every? #(empty? (preparation/open-leases %)) (concat rooms forks)))
      (is (every? #(and (empty? @(:pending (:bus %))) (empty? @(:committing (:bus %)))
                        (not (.get ^java.util.concurrent.atomic.AtomicBoolean (:commit-scheduled (:bus %)))))
                  (concat rooms forks))
          "no post in flight, no commit scheduled"))
    (testing "the per-room host registries are empty"
      (is (= {} (into {} (keep (fn [r] (let [h (host-records (:id r))] (when (seq h) [(:id r) h]))))
                      (concat rooms forks)))))))
