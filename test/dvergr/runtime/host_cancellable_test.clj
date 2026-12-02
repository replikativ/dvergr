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

(deftest cancellable-work-returns-its-value-and-rethrows
  (let [w (rctx/world)]
    (is (= 42 (spindel/value (binding [spindel/*world* w] (spindel/task (host/cancellable (* 6 7)))) 5000 nil)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"boom"
                          (spindel/value (binding [spindel/*world* w] (spindel/task (host/cancellable (throw (ex-info "boom" {})))))
                                         5000 nil)))
    (spindel/release-world! w)
    (is (true? (spindel/await-complete w 5000 false)))))

(deftest a-failing-cancel-hook-keeps-neither-the-later-hooks-nor-the-interrupt
  ;; the first destructor throws; the second closes what unblocks the work,
  ;; and the interrupt still reaches the work's thread
  (let [w (rctx/world)
        closed (promise) started (promise) seen (atom nil)
        t (binding [spindel/*world* w]
            (spindel/task
             (host/cancellable
              (host-scope/on-cancel! #(throw (ex-info "first destructor failed" {})))
              (host-scope/on-cancel! #(deliver closed true))
              (deliver started true)
              ;; the close and the interrupt race: the interrupt may end the
              ;; wait itself
              (reset! seen (try (let [v (deref closed 10000 :not-closed)]
                                  (if (Thread/interrupted) :interrupted v))
                                (catch InterruptedException _ :interrupted))))))]
    (is (true? (deref started 5000 false)))
    (binding [spindel/*world* w] (spindel/cancel-task! t))
    (is (true? (spindel/await-joined t 5000 false)) "joined at once, not after the work's own bound")
    (is (realized? closed) "the second hook ran")
    (is (= :interrupted @seen) "the interrupt reached the work")
    (spindel/release-world! w)
    (is (true? (spindel/await-complete w 5000 false)))))

(deftest cancel-runs-every-hook-and-reports-the-failures
  (let [scope (host-scope/cancel-scope)
        ran (atom [])]
    (host-scope/call-in-scope
     scope
     (fn []
       (host-scope/on-cancel! #(do (swap! ran conj 1) (throw (ex-info "one" {}))))
       (host-scope/on-cancel! #(swap! ran conj 2))
       (host-scope/on-cancel! #(do (swap! ran conj 3) (throw (ex-info "three" {}))))))
    (is (= ["one" "three"] (mapv ex-message (host-scope/cancel! scope))))
    (is (= [1 2 3] @ran))))
