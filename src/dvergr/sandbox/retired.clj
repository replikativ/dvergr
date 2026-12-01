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

(def ^:private ignored
  ;; strings and comments: their text names nothing
  #"\"(?:\\.|[^\"\\])*\"|;[^\n]*")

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
  (spindel-sci/check-retired! source)
  (let [code (str/replace source ignored " ")
        aliases (comb-aliases code)]
    (doseq [[_ a n] (re-seq #"(?<![\w.*+!?<>=-])([\w.*+!?<>=-]+)/([\w*+!?<>=-]+)" code)
            :when (and (aliases a) (spellings (symbol n)))]
      (throw (retired-ex (symbol comb-ns n) (spellings (symbol n)))))
    (doseq [[_ refers] (re-seq #"\[\s*'?spindel\.comb(?![\w.-])[^\]]*?:refer\s+\[([^\]]*)\]" code)
            n (str/split (str/trim refers) #"\s+")
            :when (spellings (symbol n))]
      (throw (retired-ex (symbol comb-ns n) (spellings (symbol n)))))))
