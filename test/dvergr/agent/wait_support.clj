(ns dvergr.agent.wait-support
  "Bounded waits for the step-7 tests: each fails explicitly, naming what it
   waited for, when its deadline passes, instead of going on with a default.")

(defn await!
  "Deref `ref` (a promise, future or delivery) for at most `ms`; its value,
   or a throw `::timed-out` naming `what`."
  [ref ms what]
  (let [v (deref ref ms ::timed-out)]
    (when (= ::timed-out v)
      (throw (ex-info (str "Timed out after " ms " ms waiting for " what)
                      {:type ::timed-out :waiting-for what})))
    v))

(defn await-latch!
  "Await CountDownLatch `latch` for at most `ms`; true, or a throw
   `::timed-out` naming `what`."
  [^java.util.concurrent.CountDownLatch latch ms what]
  (when-not (.await latch ms java.util.concurrent.TimeUnit/MILLISECONDS)
    (throw (ex-info (str "Timed out after " ms " ms waiting for " what)
                    {:type ::timed-out :waiting-for what})))
  true)
