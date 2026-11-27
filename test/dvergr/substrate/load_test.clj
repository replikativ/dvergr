(ns dvergr.substrate.load-test
  "A second resolver waits for a namespace already loading on another thread."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.substrate.load :as load])
  (:import [java.lang.management ManagementFactory]))

(def ^:private loading (promise))
(def ^:private gate (promise))

(defn hold-load!
  "Called by the fixture after the target is interned and before it is bound."
  []
  (deliver loading true)
  (when-not (deref gate 30000 false)
    (throw (ex-info "Timed out waiting for the fixture load gate" {}))))

(defn- blocked-on-require? [^Thread loader ^Thread resolver]
  (when-let [info (.getThreadInfo (ManagementFactory/getThreadMXBean)
                                  (.threadId resolver))]
    (when-let [lock (.getLockInfo info)]
      (and (= (.threadId loader) (.getLockOwnerId info))
           (= (System/identityHashCode clojure.lang.RT/REQUIRE_LOCK)
              (.getIdentityHashCode lock))))))

(defn- await-resolver [loader resolver result]
  (let [deadline (+ (System/nanoTime) 10000000000)]
    (loop []
      (cond
        (realized? result) :returned
        (blocked-on-require? loader resolver) :blocked
        (< (System/nanoTime) deadline) (do (Thread/sleep 5) (recur))
        :else :timeout))))

(deftest a-second-resolver-waits-for-the-load-in-progress
  (let [sym 'dvergr.substrate.load-gate-fixture/target
        first-result (promise)
        second-result (promise)
        call (fn [result]
               (try (deliver result ((load/resolve! sym)))
                    (catch Throwable t (deliver result t))))
        a (doto (Thread. #(call first-result)) (.setDaemon true))
        b (doto (Thread. #(call second-result)) (.setDaemon true))]
    (try
      (.start a)
      (is (true? (deref loading 10000 false)) "the first resolver reached the gate")
      (.start b)
      (is (= :blocked (await-resolver a b second-result))
          "the second resolver waits on the lock held by the first")
      (deliver gate true)
      (testing "both resolvers call the initialized function"
        (is (= :loaded (deref first-result 10000 ::timeout)))
        (is (= :loaded (deref second-result 10000 ::timeout))))
      (finally
        (deliver gate true)
        (.join a 10000)
        (.join b 10000)))))
