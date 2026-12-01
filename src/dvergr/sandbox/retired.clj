(ns dvergr.sandbox.retired
  "Retired interpreter spellings, rejected before a program runs.

   Agent code reaches the interpreter through `sci/eval-string*` and the
   workspace `:load-fn`, not through `org.replikativ.spindel.sci/eval-string`,
   so every entry point that evaluates submitted or stored source calls
   `check!` first. It rejects Spindel's retired spellings
   (`org.replikativ.spindel.sci/check-retired!`: the old one-shot `spin`, the
   old `await` and the interim body namespace) and Dvergr's own:
   `spindel.comb/sleep`, now `spindel.comb/timer`. The error names the
   current spelling; nothing of the program has run. Stored source with a
   retired spelling fails on its next load, and its author supplies a new
   revision. A retired name is a diagnostic, never an alias."
  (:require [clojure.string :as str]
            [org.replikativ.spindel.sci :as spindel-sci]))

(def ^:private comb-ns "spindel.comb")

(def spellings
  "Dvergr's retired names in its exported namespaces:
   `{retired-name current-spelling}`."
  {'sleep (str comb-ns "/timer (a computation that settles after ms; "
               "inside a body org.replikativ.spindel.core/sleep suspends the body)")})

(defn- code-text
  "`source` with the contents of its strings and its comments removed: their
   text names nothing. A scan rather than a regex: a regex over a long string
   literal recurses per character and overflows the stack (Spindel's
   `check-retired!` does, on an 8 KB literal), so its input is this."
  [^String source]
  (let [n (.length source)
        sb (StringBuilder. n)]
    (loop [i 0 mode :code]
      (if (>= i n)
        (str sb)
        (let [c (.charAt source i)]
          (case mode
            :code (case c
                    \" (do (.append sb c) (recur (inc i) :string))
                    \; (recur (inc i) :comment)
                    \\ (do (.append sb c)
                            (when (< (inc i) n) (.append sb (.charAt source (inc i))))
                            (recur (+ i 2) :code))
                    (do (.append sb c) (recur (inc i) :code)))
            :string (case c
                      \\ (recur (+ i 2) :string)
                      \" (do (.append sb c) (recur (inc i) :code))
                      (recur (inc i) :string))
            :comment (if (= c \newline)
                       (do (.append sb c) (recur (inc i) :code))
                       (recur (inc i) :comment))))))))

(defn- comb-aliases
  "`spindel.comb` and the aliases `source` gives it (`:as` in a libspec,
   `alias`)."
  [code]
  (into #{comb-ns}
        (concat (map second (re-seq #"\[\s*'?spindel\.comb(?![\w.-])[^\]]*?:as\s+([^\s\]\)]+)" code))
                (map second (re-seq #"\(\s*alias\s+'([^\s\)]+)\s+'spindel\.comb(?![\w.-])" code)))))

(defn- retired-ex [sym use]
  (ex-info (str sym " is retired; use " use)
           {:type ::retired :retired sym :use use}))

(defn check!
  "Rejects `source` (a string of forms) when it names a retired spelling,
   before any form is evaluated: Spindel's (`check-retired!`), or one of
   Dvergr's in `spindel.comb` qualified through the namespace or an alias, or
   referred by a `spindel.comb` libspec. Throws `::retired` naming the current
   spelling; returns nil otherwise. Like Spindel's check it reads tokens, not
   forms, so it conservatively rejects a retired name inside quoted data."
  [source]
  (let [code (code-text source)
        aliases (comb-aliases code)]
    (spindel-sci/check-retired! code)
    (doseq [[_ a n] (re-seq #"(?<![\w.*+!?<>=-])([\w.*+!?<>=-]+)/([\w*+!?<>=-]+)" code)
            :when (and (aliases a) (spellings (symbol n)))]
      (throw (retired-ex (symbol comb-ns n) (spellings (symbol n)))))
    (doseq [[_ refers] (re-seq #"\[\s*'?spindel\.comb(?![\w.-])[^\]]*?:refer\s+\[([^\]]*)\]" code)
            n (str/split (str/trim refers) #"\s+")
            :when (spellings (symbol n))]
      (throw (retired-ex (symbol comb-ns n) (spellings (symbol n)))))))
