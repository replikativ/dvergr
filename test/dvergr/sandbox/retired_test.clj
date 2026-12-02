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

(defn- ms
  "The fastest of three checks of `source`, in ms."
  [source]
  (apply min (repeatedly 3 #(let [t0 (System/nanoTime)]
                              (retired/check! source)
                              (/ (- (System/nanoTime) t0) 1e6)))))

(deftest the-scan-is-linear
  ;; Regexes over the source took 16 s for 256 KB of such input and could
  ;; not be interrupted; a token scan reads each character a bounded number
  ;; of times. Four times the input takes about four times as long (a
  ;; quadratic scan sixteen): compared as a ratio, so a loaded machine slows
  ;; both sides alike.
  (let [n (* 256 1024)
        shapes {"one long name" #(apply str (repeat % \a))
                "long names" #(apply str (repeat (quot % 8) "abcdefg "))
                "libspecs" #(apply str (repeat (quot % 14) "[spindel.comb "))
                "aliases" #(apply str (repeat (quot % 10) "(alias 'x "))
                "unclosed strings" #(apply str (repeat (quot % 2) "\"x"))
                "qualified" #(apply str (repeat (quot % 4) "a/b "))}]
    (ms ((shapes "long names") n))           ; warm up
    (doseq [[label shape] shapes]
      (testing label
        (let [small (shape n)
              large (shape (* 4 n))]
          (is (nil? (refused large)))
          (let [t1 (ms small) t4 (ms large)]
            (is (< t4 (+ (* 8 t1) 50.0))
                (str label ": " t1 " ms for 256 KB, " t4 " ms for 1 MB"))))))))
