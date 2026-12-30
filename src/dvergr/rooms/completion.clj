(ns dvergr.rooms.completion
  "Finish handling an already submitted store operation under its owner's
   fence even if the waiting thread is interrupted.")

;; Clojure bindings propagate to other threads. The caller alone owns this
;; interrupt, including in a virtual thread or a nested settlement.
(defonce ^:private ^ThreadLocal scope (ThreadLocal.))

(defn call!
  "Run f once. Restore an interrupt deferred by wait! when the outermost
   scope on this thread has recorded the effect and released its fences."
  [f]
  (if (.get scope)
    (f)
    (let [deferred (volatile! false)]
      (.set scope deferred)
      (try
        (f)
        (finally
          (.remove scope)
          (when @deferred (.interrupt (Thread/currentThread))))))))

(defn wait!
  "Wait for a Spindel reply promise. Retry only the wait, never submission.
   Use inside call! when the result needs further processing before return."
  [reply]
  (call!
   (fn []
     (let [deferred (.get scope)]
       (loop []
         (when (Thread/interrupted) (vreset! deferred true))
         (let [result (try @reply
                           (catch InterruptedException _
                             (vreset! deferred true)
                             deferred))]
           (if (identical? result deferred) (recur) result)))))))
