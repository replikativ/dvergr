(ns notebooks.support
  "Bounded host-side waits for the live Clay examples.")

(defn settle
  "Wait for the demonstrated result before rendering the next cell."
  [description ready?]
  (let [deadline (+ (System/nanoTime) 10000000000)]
    (loop []
      (cond
        (ready?) nil
        (>= (System/nanoTime) deadline)
        (throw (ex-info (str "Timed out waiting for " description) {}))
        :else (do (Thread/sleep 10) (recur))))))
