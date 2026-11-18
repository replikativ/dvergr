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

(defn call-with-room-world
  "Call `(f w)` with a fresh room world `w` (`dvergr.runtime.ctx/world`) bound
   as `v2/*world*`; release it afterwards."
  [f]
  (let [w (rctx/world)]
    (try (binding [v2/*world* w] (f w))
         (finally (v2/release-world! w)))))

(defmacro with-room-world
  "`(with-room-world [w] body…)`: body with a fresh room world `w`, bound as
   `v2/*world*` and released afterwards."
  [[sym] & body]
  `(call-with-room-world (fn [~sym] ~@body)))
