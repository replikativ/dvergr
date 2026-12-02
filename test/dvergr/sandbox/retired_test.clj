(ns dvergr.sandbox.retired-test
  "Retired spellings are found by one linear token scan: names, not keywords,
   strings or comments, and in time proportional to the source."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.sandbox.retired :as retired]))

(defn- refused [source]
  (try (retired/check! source) nil
       (catch clojure.lang.ExceptionInfo e
         (when (= ::retired/retired (:type (ex-data e))) (:retired (ex-data e))))))

(deftest retired-names-are-refused-however-they-are-spelled
  (doseq [source ["(spindel.comb/sleep 5)"
                  "(require '[spindel.comb :as c]) (c/sleep 5)"
                  "(require '[spindel.comb :as c :refer [timer]]) (c/sleep 5)"
                  "(require '[spindel.comb :refer [timeout sleep]]) (sleep 5)"
                  "(require '[spindel.comb :refer [timer]]) (alias 'k 'spindel.comb) (k/sleep 5)"
                  "(c/sleep 5) (require '[spindel.comb :as c])"]]
    (is (= 'spindel.comb/sleep (refused source)) source)))

(deftest keywords-strings-comments-and-other-namespaces-are-not-names
  (doseq [source [":spindel.comb/sleep"
                  "(require '[spindel.comb :as c]) [:c/sleep ::c/sleep]"
                  "\"spindel.comb/sleep\" ; spindel.comb/sleep"
                  "(require '[spindel.comb :as c :refer [timer]]) (other/sleep 5) (c/timer 5)"
                  "(require '[org.replikativ.spindel.core :refer [sleep]]) (sleep 5)"]]
    (is (nil? (refused source)) source)))

(deftest the-scan-is-linear
  ;; Regexes over the source took 16 s for 256 KB of such input and could
  ;; not be interrupted; a token scan reads each character a bounded number
  ;; of times.
  (let [n (* 1024 1024)]
    (doseq [[label source] [["one long name" (apply str (repeat n \a))]
                            ["long names" (apply str (repeat (quot n 8) "abcdefg "))]
                            ["libspecs" (apply str (repeat (quot n 14) "[spindel.comb "))]
                            ["aliases" (apply str (repeat (quot n 10) "(alias 'x "))]
                            ["unclosed strings" (apply str (repeat (quot n 2) "\"x"))]
                            ["qualified" (apply str (repeat (quot n 4) "a/b "))]]]
      (testing label
        (let [t0 (System/nanoTime)]
          (is (nil? (refused source)))
          (is (< (/ (- (System/nanoTime) t0) 1e6) 3000.0) (str label ": a megabyte in under 3 s")))))))
