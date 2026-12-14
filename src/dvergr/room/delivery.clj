(ns dvergr.room.delivery
  "Host lifecycle for a serial request/reply stream in a dedicated world.
   The caller owns durable admission, selection of the head and result commit.
   One owner per local workflow. No distributed lease or implicit retry."
  (:require [dvergr.room.effect :as effect]
            [org.replikativ.spindel.core :as sp])
  (:import [java.util.concurrent ArrayBlockingQueue]
           [java.util.concurrent.locks ReentrantLock]))

(defn owner
  "Use the same monitor that serializes admission and result commits."
  [state]
  {:state state :closed? (atom false) :released? (atom false)
   :service (atom nil) :worker (atom nil) :wake (ArrayBlockingQueue. 1)
   :delivery-lock (ReentrantLock.)})

(defn ensure-open! [{:keys [closed?]}]
  (when @closed? (throw (ex-info "closed" {:type ::closed}))))

(defn wake!
  "After durable admission. Notifications may coalesce."
  [{:keys [^ArrayBlockingQueue wake]}]
  (.offer wake true))

(defmacro with-delivery
  "Exclude another delivery or checkpoint without excluding admission.
   Acquire this lock before the state monitor, never in reverse order."
  [owner & body]
  `(let [owner# ~owner
         ^ReentrantLock lock# (:delivery-lock owner#)]
     (.lock lock#)
     (try
       (ensure-open! owner#)
       ~@body
       (finally (.unlock lock#)))))

(defn- stop-stream! [worker]
  (when-let [{:keys [world cancel]} @worker]
    (cancel)
    (effect/close! world)
    (reset! worker nil)))

(defn retire!
  "At a delivery boundary, join the old stream before changing its program."
  [{:keys [worker ^ReentrantLock delivery-lock]}]
  (when-not (.isHeldByCurrentThread delivery-lock)
    (throw (ex-info "Retirement requires exclusive access" {})))
  (stop-stream! worker))

(defn- stream! [worker open!]
  (or @worker
      (let [reply (atom nil)
            terminal (promise)
            {:keys [world events task preference]} (open! (fn [value]
                                                            (when-let [p @reply] (deliver p [:ok value]))))]
        (try
          (let [cancel (sp/value-async task
                                       (fn [value failed?]
                                         (let [error (if failed? value (ex-info "Stream ended" {:type ::ended}))]
                                           (deliver terminal error)
                                           (when-let [p @reply] (deliver p [:error error])))))]
            (reset! worker {:world world :events events :preference preference :reply reply :terminal terminal :cancel cancel}))
          (catch Throwable e (effect/close! world) (throw e))))))

(defn exchange!
  "Inside with-delivery, append one input and await one reply. open! takes
   a nonblocking reply function and returns a dedicated world, events and task.
   commit! runs under the admission monitor after a final fence check.
   It verifies correlation and commits the domain result. Any failure
   retires the advanced continuation before the next delivery."
  ([owner open! input timeout-ms commit!]
   (exchange! owner open! input timeout-ms commit! nil))
  ([{:keys [state worker ^ReentrantLock delivery-lock] :as owner} open! input timeout-ms commit! admit!]
   (when-not (.isHeldByCurrentThread delivery-lock)
     (throw (ex-info "Delivery requires exclusive access" {})))
   (let [{:keys [reply events terminal]} (stream! worker open!)
         p (promise)]
     (try
       (locking state
         (ensure-open! owner)
         (reset! reply p)
         (when (realized? terminal) (throw @terminal))
         (when admit! (admit!))
         (sp/append! events input))
       (let [[status value] (if timeout-ms (deref p timeout-ms [:timeout nil]) @p)]
         (case status
           :ok (locking state (ensure-open! owner) (commit! value))
           :error (throw value)
           :closed (throw (ex-info "closed" {:type ::closed}))
           :timeout (throw (ex-info "timeout" {:type ::timeout}))))
       (catch Throwable e (stop-stream! worker) (throw e))
       (finally (reset! reply nil))))))

(defn- serve! [{:keys [^ArrayBlockingQueue wake closed?]} step!]
  (loop []
    (when-not @closed?
      (when-not (step!) (.take wake))
      (recur))))

(defn start!
  "Drain recovered work then wait for admission. step! returns a truthy
   result for progress or nil for idle. The promise yields nil on close
   or the failure that stopped delivery. Restart is explicit."
  [{:keys [state service] :as owner} step!]
  (locking state
    (ensure-open! owner)
    (when (and @service (not (realized? (:done @service))))
      (throw (ex-info "already-serving" {:type ::already-serving})))
    (let [done (promise)
          thread (.unstarted (Thread/ofVirtual)
                             (bound-fn []
                               (let [result (try (serve! owner step!)
                                                 (catch Throwable e
                                                   (when-not (= ::closed (:type (ex-data e))) e)))]
                                 (locking state
                                   (deliver done result)
                                   (.notifyAll state)))))]
      ;; Publish before the first step can try to close its own supervisor.
      (reset! service {:thread thread :done done})
      (try (.start thread)
           (catch Throwable e (reset! service nil) (throw e)))
      done)))

(defn stopped? [{:keys [service]}]
  (boolean (some-> @service :done realized?)))

(defn await-while!
  "Wait while a command is outstanding and its service is running. The
   host notifies the state monitor on commit. Timeout never cancels work."
  [{:keys [state service closed?]} pending? timeout-ms]
  (let [deadline (+ (System/nanoTime) (* timeout-ms 1000000))]
    (locking state
      (loop []
        (let [remaining (- deadline (System/nanoTime))
              done (:done @service)]
          (when (and done (not @closed?) (not (realized? done))
                     (pos? remaining) (pending?))
            (.wait state (long (max 1 (quot remaining 1000000))))
            (recur)))))))

(defn fence!
  "Stop admission and wake the owner after an ambiguous write. The workflow
   stays claimed until the supervisor calls close! and joins its work."
  [{:keys [state worker closed?] :as owner}]
  (locking state
    (reset! closed? true)
    (when-let [p (some-> @worker :reply deref)] (deliver p [:closed nil]))
    (wake! owner)
    (.notifyAll state)))

(defn close!
  "Called by the supervisor. Fence admission, wake both waits and join
   the worker before releasing the caller's claim. Cleanup is retryable."
  [{:keys [worker state released? service delivery-lock] :as owner} release!]
  (when (or (identical? (Thread/currentThread) (:thread @service))
            (.isHeldByCurrentThread ^ReentrantLock delivery-lock)
            (Thread/holdsLock state))
    (throw (ex-info "Close from outside delivery and admission" {:type ::self-join})))
  (locking released?
    (when-not @released?
      (fence! owner)
      (let [interrupted? (volatile! (Thread/interrupted))]
        (try
          (when-let [thread (:thread @service)]
            (loop []
              (when-not (try (.join ^Thread thread) true
                             (catch InterruptedException _ (vreset! interrupted? true) false))
                (recur))))
          (.lock ^ReentrantLock delivery-lock)
          (try
            (stop-stream! worker)
            (release!)
            (reset! released? true)
            (finally (.unlock ^ReentrantLock delivery-lock)))
          (finally (when @interrupted? (.interrupt (Thread/currentThread))))))))
  nil)
