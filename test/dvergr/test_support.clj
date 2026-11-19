(ns dvergr.test-support
  "Shared by tests."
  (:require [clojure.test :as t]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.substrate.systems :as systems]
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

(defn system-map-redefs
  "`with-redefs-fn` bindings that make the systems of world `w` the map in
   the atom `registry` ({sid system}): every `dvergr.substrate.systems`
   resolution must name `w` (the running test fails otherwise).
   `:register`/`:unregister` replace what registering/unregistering does
   (default: assoc/dissoc in `registry`); they get the world's arguments."
  [w registry & {:keys [register unregister]}]
  (let [world! (fn [x] (t/is (identical? w x) "resolution names the Room's world") x)]
    {#'systems/registered (fn [x & _] (world! x) @registry)
     #'systems/metas (fn [x] (world! x) (update-vals @registry (constantly {})))
     #'systems/system (fn [x id] (world! x) (get @registry id))
     #'systems/has? (fn [x id] (world! x) (contains? @registry id))
     #'systems/register! (or register
                             (fn [x system & _] (world! x)
                               (swap! registry assoc (:id system) system)
                               (:id system)))
     #'systems/unregister! (or unregister
                               (fn [x id] (world! x) (swap! registry dissoc id) true))}))
