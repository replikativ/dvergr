(ns dvergr.test-report
  "Kaocha hooks for compact assertion history and explicit pending reports."
  (:require [clojure.java.io :as io]
            [kaocha.plugin.junit-xml :as junit]
            [kaocha.plugin.junit-xml.xml :as xml]))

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

(defn- pending-reasons [result]
  (into (sorted-map)
        (for [test (junit/leaf-tests result)
              event (:kaocha.testable/events test)
              :when (= :kaocha/pending (:type event))]
          [(junit/test-name test) (or (:message event) "Pending")])))

(defn- mark-skipped [reasons suite]
  ;; The JUnit plugin emits empty testcases for both pass and pending.
  ;; Never replace a failure or error, even if the test also reported P.
  (let [cases (for [{:keys [tag attrs content] :as node} (:content suite)]
                (if-let [reason (and (= :testcase tag) (empty? content)
                                     (get reasons (:name attrs)))]
                  (assoc node :content [{:tag :skipped :attrs {:message reason}}])
                  node))]
    (-> suite
        (assoc :content cases)
        (assoc-in [:attrs :skipped] (count (filter #(= :skipped (-> % :content first :tag)) cases))))))

(defn post-run [result]
  (let [reasons (pending-reasons result)]
    (when (seq reasons)
      (println "[pending] Tests that reported P and why")
      (doseq [[test reason] reasons] (println " " test "—" reason)))
    (when-let [path (System/getenv "DVERGR_TEST_JUNIT")]
      (io/make-parents path)
      (with-open [writer (io/writer path)]
        (binding [*out* writer]
          (xml/emit (update (junit/result->xml result) :content #(map (partial mark-skipped reasons) %)))))))
  result)
