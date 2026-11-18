(ns dvergr.runtime.host-cancellable-test
  "Host work an interrupt does not reach (a socket read, a subprocess) is
   stopped by what it registers with `on-cancel!` (spec-v2 K4); the task joins
   once the work has returned (K3)."
  (:require [clojure.test :refer [deftest is]]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.host :as host]
            [org.replikativ.spindel.v2.core :as v2])
  (:import [java.net ServerSocket Socket]))

(deftest a-cancelled-socket-read-is-closed-and-joined
  (with-open [server (ServerSocket. 0)]
    (let [w (rctx/world)
          reading (promise) exited (atom nil)
          t (binding [v2/*world* w]
              (v2/task
               (host/cancellable
                (let [sock (Socket. "127.0.0.1" (.getLocalPort server))]
                  (host/on-cancel! #(.close sock))
                  (deliver reading true)
                  ;; blocks: the server never writes, and an interrupt does
                  ;; not reach a socket read
                  (try (.read (.getInputStream sock))
                       (catch Exception e (reset! exited (class e)) (throw e)))))))]
      (with-open [_peer (.accept server)]
        (is (true? (deref reading 5000 false)))
        (v2/cancel-task! t)
        (is (true? (v2/await-joined t 5000 false)) "joined once the read returned")
        (is (= java.net.SocketException @exited)))
      (v2/release-world! w)
      (is (true? (v2/await-complete w 5000 false))))))

(deftest on-cancel-outside-cancellable-work-does-nothing
  (is (nil? (host/on-cancel! #(throw (ex-info "never" {}))))))

(deftest cancellable-work-returns-its-value-and-rethrows
  (let [w (rctx/world)]
    (is (= 42 (v2/value (binding [v2/*world* w] (v2/task (host/cancellable (* 6 7)))) 5000 nil)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"boom"
                          (v2/value (binding [v2/*world* w] (v2/task (host/cancellable (throw (ex-info "boom" {})))))
                                    5000 nil)))
    (v2/release-world! w)
    (is (true? (v2/await-complete w 5000 false)))))
