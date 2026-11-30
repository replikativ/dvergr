(ns dvergr.test-report
  "Kaocha hook that keeps passing assertions' values out of the run history.")

(defn pre-report
  "Kaocha hook: drop `:actual` and `:expected` from `:pass` events.
   Kaocha's history keeps every report event until the run ends, and
   clojure.test puts the evaluated arguments of a passing predicate in
   `:actual`, so each value a test asserts on would stay reachable for
   the whole run. Failure and error events keep both."
  [event]
  (if (= :pass (:type event))
    (dissoc event :actual :expected)
    event))
