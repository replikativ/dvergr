(ns dvergr.runtime.host-cancellable-test
  "Host work an interrupt does not reach (a socket read, a subprocess) is
   stopped by what it registers with `on-cancel!` (spec-v2 K4); the task joins
   once the work has returned (K3)."
  (:require [clojure.test :refer [deftest is]]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.host :as host]
            [dvergr.runtime.host-scope :as host-scope]
            [org.replikativ.spindel.core :as spindel])
  (:import [java.net ServerSocket Socket]))

(deftest a-cancelled-socket-read-is-closed-and-joined
  (with-open [server (ServerSocket. 0)]
    (let [w (rctx/world)
          reading (promise) exited (atom nil)
          t (binding [spindel/*world* w]
              (spindel/task
               (host/cancellable
                (let [sock (Socket. "127.0.0.1" (.getLocalPort server))]
                  (host-scope/on-cancel! #(.close sock))
                  (deliver reading true)
                  ;; blocks: the server never writes, and an interrupt does
                  ;; not reach a socket read
                  (try (.read (.getInputStream sock))
                       (catch Exception e (reset! exited (class e)) (throw e)))))))]
      (with-open [_peer (.accept server)]
        (is (true? (deref reading 5000 false)))
        (spindel/cancel-task! t)
        (is (true? (spindel/await-joined t 5000 false)) "joined once the read returned")
        (is (= java.net.SocketException @exited)))
      (spindel/release-world! w)
      (is (true? (spindel/await-complete w 5000 false))))))

(deftest on-cancel-outside-cancellable-work-does-nothing
  (is (nil? (host-scope/on-cancel! #(throw (ex-info "never" {}))))))

(deftest on-cancel-in-an-engine-start-without-the-hook-throws
  ;; the runtime installs the engine's hook when it loads; were it missing,
  ;; a hook registered in an engine operation's start would be dropped
  (let [hook @#'host-scope/engine-hook
        installed @hook]
    (try
      (reset! hook nil)
      (with-redefs [spindel/can-register-cancel-hook? (constantly true)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no engine cancel hook"
                              (host-scope/on-cancel! (fn [])))))
      (with-redefs [spindel/can-register-cancel-hook? (constantly false)]
        (is (nil? (host-scope/on-cancel! (fn []))) "outside an engine start it stays a no-op"))
      (finally (reset! hook installed)))))

(deftest cancellable-work-returns-its-value-and-rethrows
  (let [w (rctx/world)]
    (is (= 42 (spindel/value (binding [spindel/*world* w] (spindel/task (host/cancellable (* 6 7)))) 5000 nil)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"boom"
                          (spindel/value (binding [spindel/*world* w] (spindel/task (host/cancellable (throw (ex-info "boom" {})))))
                                         5000 nil)))
    (spindel/release-world! w)
    (is (true? (spindel/await-complete w 5000 false)))))
