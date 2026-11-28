(ns dvergr.runtime.writer-lifetime-test
  (:require [clojure.core.async :as a]
            [clojure.core.async.impl.dispatch :as dispatch]
            [clojure.test :refer [deftest is]]
            [datahike.writer :as writer]
            [dvergr.discourse :as d]
            [dvergr.runtime.ctx :as ctx])
  (:import [java.lang.ref WeakReference]
           [java.util.concurrent Callable ExecutorService Executors TimeUnit]))

(def ^:dynamic *cleanup-room* nil)

(defn- on-worker [^ExecutorService e f]
  (.get (.submit e ^Callable f) 5 TimeUnit/SECONDS))

(defn- close-bound-writer [seen]
  (let [r (d/room :retention-regression (ctx/world))
        completed (a/chan)
        w (writer/map->LocalWriter {:thread completed :transaction-queue (a/chan 1)})
        ref (WeakReference. r)]
    (a/close! completed)
    (try
      (binding [*cleanup-room* r]
        (let [done (writer/-shutdown w)
              [result port] (a/alts!! [done (a/timeout 5000)])]
          (is (identical? done port))
          (is (nil? result))
          (is (= :retention-regression (first @seen)))))
      (finally (is (nil? (d/close-room! r)))))
    ref))

(deftest worker-releases-binding
  (let [pool (Executors/newSingleThreadExecutor)
        base-id (on-worker pool #(.threadId (Thread/currentThread)))
        seen (atom nil)
        dispatch! dispatch/exec
        route {#'dispatch/exec (fn [task kind]
                                 (if (and (= kind :mixed) *cleanup-room*)
                                   (.execute pool ^Runnable task)
                                   (dispatch! task kind)))}
        close @#'writer/close-local-resources!]
    (try
      (with-redefs-fn
        (assoc route #'writer/close-local-resources!
               (fn [& args]
                 (when *cleanup-room*
                   (reset! seen [(:id *cleanup-room*) (.threadId (Thread/currentThread))]))
                 (apply close args)))
        (fn []
          (let [ref (close-bound-writer seen)]
            (is (= base-id (second @seen)))
            ;; A raw executor task observes the frame that cleanup left installed.
            (is (= [base-id nil]
                   (on-worker pool #(vector (.threadId (Thread/currentThread)) (:id *cleanup-room*)))))
            (dotimes [_ 12] (when (.get ref) (System/gc) (Thread/sleep 30)))
            (is (nil? (.get ref)) "Room collects while its cleanup worker remains alive")
            (is (= base-id (on-worker pool #(.threadId (Thread/currentThread))))))))
      (finally (.shutdownNow pool)))))
