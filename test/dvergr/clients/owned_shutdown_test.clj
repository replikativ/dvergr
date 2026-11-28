(ns dvergr.clients.owned-shutdown-test
  (:require [clojure.test :refer [deftest is]]
            [dvergr.clients.client :as client]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.rooms.messages :as messages]
            [dvergr.runtime.control :as control]))

(deftest lite-shutdown-retains-control-until-release-acknowledges
  (let [plane (Object.)
        instance {:control plane}
        current (atom instance)
        lite (atom plane)
        failure (ex-info "Store owner still held" {})
        events (atom [])]
    (with-redefs-fn
      {#'client/!lite lite #'daemon/current-daemon current
       #'daemon/release-rooms! (fn [_] (when (= [:rooms] (swap! events conj :rooms)) (throw failure)))
       #'messages/clear-all! #(swap! events conj :messages)
       #'control/stop! (fn [p] (is (identical? plane p)) (swap! events conj :control))
       #'daemon/release-home! #(swap! events conj :home)}
      (fn []
        (is (identical? failure (try (client/stop!) nil (catch Throwable error error))))
        (is (identical? plane @lite))
        (is (identical? instance @current))
        (is (= [:rooms] @events))
        (is (= :stopped (client/stop!)))
        (is (= [:rooms :rooms :messages :control :home] @events))
        (is (nil? @lite))
        (is (nil? @current))))))
