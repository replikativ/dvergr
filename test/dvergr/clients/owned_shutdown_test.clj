(ns dvergr.clients.owned-shutdown-test
  (:require [clojure.test :refer [deftest is]]
            [dvergr.clients.client :as client]
            [dvergr.discourse :as d]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.room.registry :as rreg]
            [dvergr.rooms.messages :as messages]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.control :as control]))

(deftest lite-shutdown-retains-control-until-release-acknowledges
  (let [plane (Object.)
        instance {::daemon/lite? true :control plane :status (atom :running)}
        current (atom instance)
        failure (ex-info "Store owner still held" {})
        events (atom [])]
    (with-redefs-fn
      {#'daemon/current-daemon current
       #'daemon/release-rooms! (fn [_] (when (= [:rooms] (swap! events conj :rooms)) (throw failure)))
       #'messages/clear-all! #(swap! events conj :messages)
       #'control/stop! (fn [p] (is (identical? plane p)) (swap! events conj :control) true)
       #'daemon/release-home! #(swap! events conj :home)}
      (fn []
        (is (identical? failure (try (client/stop!) nil (catch Throwable error error))))
        (is (identical? instance @current))
        (is (= [:rooms] @events))
        (is (= :stopped (client/stop!)))
        (is (= [:rooms :rooms :messages :control :home] @events))
        (is (nil? @current))))))

(deftest stale-shutdown-keeps-the-replacement-daemon
  (with-redefs [daemon/current-daemon (atom nil)]
    (is (= :booted-lite (client/start!)))
    (let [old @daemon/current-daemon]
      (is (= :stopped (daemon/stop! old)))
      (let [control (control/create!)
            room (d/make-room {:id :replacement-daemon-room :ctx (rctx/world)})
            replacement {:control control :status (atom :running)}]
        (try
          (reset! daemon/current-daemon replacement)
          (rreg/set-discourse-root! room)
          (is (= :attached (client/start!)))
          (is (= :attached-noop (client/stop!)))
          (is (= :stopped (daemon/stop! old)))
          (is (= ::daemon/stale-daemon
                 (try (daemon/stop! (assoc old :status (atom :running)))
                      (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
          (is (= ::control/already-running
                 (try (daemon/start! {})
                      (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
          (is (= ::control/already-running
                 (try (daemon/abort-start!)
                      (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
          (is (identical? replacement @daemon/current-daemon))
          (is (identical? control (control/current)))
          (is (identical? room (rreg/discourse-root)))
          (is (identical? room (rreg/lookup (:id room))))
          (finally
            (daemon/stop! replacement)))))))
