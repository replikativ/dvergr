(ns dvergr.room.delivery-test
  (:require [clojure.test :refer [deftest is]]
            [dvergr.room.delivery :as delivery]
            [org.replikativ.spindel.core :as sp]))

(defn- echo [emit!]
  (let [world (sp/world)]
    (sp/with-world world
      (let [events (sp/stream)
            start (sp/position events)]
        {:world world :events events
         :task (sp/task
                (loop [cursor start]
                  (when-let [[request tail] (sp/await cursor)]
                    (when-not (= :end request)
                      (when-not (= :ignore request) (emit! request))
                      (recur tail)))))}))))

(deftest stopped-streams-are-replaced-explicitly
  (let [owner (delivery/owner (atom {}))
        starts (atom 0)
        open! (fn [emit!] (swap! starts inc) (echo emit!))
        send! (fn [request ms]
                (delivery/with-delivery owner
                  (delivery/exchange! owner open! request ms identity)))
        releases (atom 0)
        close! #(delivery/close! owner (fn [] (swap! releases inc)))]
    (try
      (is (= :one (send! :one 5000)))
      (is (= :two (send! :two 5000)))
      (is (= 1 @starts))
      (is (thrown-with-msg? Exception #"Stream ended" (send! :end 5000)))
      (is (thrown-with-msg? Exception #"timeout" (send! :ignore 50)))
      (is (= :recovered (send! :recovered 5000)))
      (is (= 3 @starts))
      (is (thrown-with-msg? Exception #"bad reply"
                            (delivery/with-delivery owner
                              (delivery/exchange! owner open! :bad 5000
                                                  (fn [_] (throw (ex-info "bad reply" {})))))))
      (is (= :retry (send! :retry 5000)))
      (is (= 4 @starts))
      (finally (close!)))
    (close!)
    (is (= 1 @releases))
    (is (thrown-with-msg? Exception #"closed" (send! :late 5000)))))

(deftest failure-stops-delivery-and-preserves-ownership
  (let [state (atom 0)
        owner (delivery/owner state)
        fail! (fn [] (swap! state inc) (throw (ex-info "failed" {})))
        release! (fn [] (throw (ex-info "release failed" {})))]
    (try
      (is (instance? Throwable (deref (delivery/start! owner fail!) 5000 nil)))
      (delivery/wake! owner)
      (is (delivery/stopped? owner))
      (is (= 1 @state))
      (let [done (delivery/start! owner #(delivery/close! owner release!))]
        (is (= ::delivery/self-join (:type (ex-data (deref done 5000 nil))))))
      (is (thrown-with-msg? Exception #"release failed" (delivery/close! owner release!)))
      (is (thrown-with-msg? Exception #"closed" (delivery/start! owner fail!)))
      (finally (delivery/close! owner (constantly nil))))))
