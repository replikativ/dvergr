(ns dvergr.test-support
  "Shared by tests."
  (:require [clojure.test :as t]
            [dvergr.runtime.ctx :as rctx]
            [org.replikativ.spindel.v2.core :as v2]))

(defn skip!
  "Report the running test as pending. A test that needs a checkout the machine
   does not have (CI) must say so: kaocha fails a test that ran without
   assertions."
  [message]
  (println "SKIP" message)
  (t/do-report {:type :kaocha/pending}))

(def ^:private join-ms
  "How long a fixture waits for what it released to complete."
  10000)

(defn call-with-room-world
  "Call `(f w)` with a fresh room world `w` (`dvergr.runtime.ctx/world`) bound
   as `v2/*world*`; release it afterwards and join it: the running test fails
   when the world does not complete (something it ran outlived the test)."
  [f]
  (let [w (rctx/world)]
    (try (binding [v2/*world* w] (f w))
         (finally
           (v2/release-world! w)
           (t/is (true? (v2/await-complete w join-ms false))
                 "the test's room world completed after its release")))))

(defmacro with-room-world
  "`(with-room-world [w] body…)`: body with a fresh room world `w`, bound as
   `v2/*world*`, released and joined afterwards."
  [[sym] & body]
  `(call-with-room-world (fn [~sym] ~@body)))

(defn close-registered-rooms!
  "Fixture teardown: close every registered room
   (`dvergr.discourse/close-registered-rooms!`) and fail the running test when
   one is stuck. Returns the result."
  []
  (let [{:keys [stuck] :as result} ((requiring-resolve 'dvergr.discourse/close-registered-rooms!))]
    (t/is (empty? stuck) "every registered room closed")
    result))
