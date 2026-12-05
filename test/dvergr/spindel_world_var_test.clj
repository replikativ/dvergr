(ns dvergr.spindel-world-var-test
  "ClojureScript only warns about an undeclared var, so a binding of the
   removed `org.replikativ.spindel.core/*world*` would compile there and bind
   nothing the engine reads. Select a world with `with-world`, read it with
   `current-world`."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- world-var-spellings
  "Occurrences of `<alias>/*world*` for an alias of spindel's core, or the
   qualified name, in the .cljs and .cljc sources under `roots`."
  [roots]
  (for [root roots
        f (file-seq (io/file root))
        :when (re-find #"\.clj[cs]$" (.getName f))
        :let [text (slurp f)
              aliases (into #{"org.replikativ.spindel.core"}
                            (map second)
                            ;; :as anywhere in the libspec, after :refer [...] too
                            (re-seq #"\[org\.replikativ\.spindel\.core\b(?:[^\[\]]|\[[^\]]*\])*?:as\s+([\w.-]+)" text))]
        [i line] (map-indexed vector (str/split-lines text))
        [_ a] (re-seq #"([\w.-]+)/\*world\*" line)
        :when (aliases a)]
    (str (.getPath f) ":" (inc i) ": " (str/trim line))))

(deftest no-clojurescript-source-binds-the-removed-world-var
  (is (empty? (world-var-spellings ["src" "src-clients" "test" "dev" "examples"]))))
