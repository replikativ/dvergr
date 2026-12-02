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
  (:require [org.replikativ.spindel.sci :as spindel-sci]))

(def ^:private comb-ns "spindel.comb")

(def spellings
  "Dvergr's retired names in its exported namespaces:
   `{retired-name current-spelling}`."
  {'sleep (str comb-ns "/timer (a computation that settles after ms; "
               "inside a body org.replikativ.spindel.core/sleep suspends the body)")})

(defn- whitespace? [^long c]
  (or (== c 44) (Character/isWhitespace (int c))))

(defn- terminating?
  "Ends a token: `\" ; @ ^ ` ~ ( ) [ ] { } \\`."
  [^long c]
  (or (== c 34) (== c 59) (== c 64) (== c 94) (== c 96) (== c 126) (== c 92)
      (== c 40) (== c 41) (== c 91) (== c 93) (== c 123) (== c 125)))

(defn- token-end ^long [^String s ^long i]
  (let [n (.length s)]
    (loop [j i]
      (if (or (>= j n) (let [c (long (int (.charAt s j)))] (or (whitespace? c) (terminating? c))))
        j
        (recur (inc j))))))

(defn- line-end ^long [^String s ^long i]
  (let [n (.length s)]
    (loop [j i]
      (if (or (>= j n) (== 10 (long (int (.charAt s j)))) (== 13 (long (int (.charAt s j))))) j (recur (inc j))))))

(defn- string-end
  "The index after the string literal whose `\"` is at `i`, or -1 when it is
   not closed."
  ^long [^String s ^long i]
  (let [n (.length s)]
    (loop [j (inc i)]
      (if (>= j n)
        -1
        (let [c (long (int (.charAt s j)))]
          (cond (== c 34) (inc j)
                (== c 92) (recur (+ j 2))
                :else (recur (inc j))))))))

(defn- scan!
  "Calls `(f kind text)` for each token of `source` as the reader splits it,
   in order: `:open`/`:close` for a delimiter (`text` is \"(\" \"[\" \"{\" or
   the closing one), `:keyword` for a keyword, `:symbol` for a symbol.
   Skipped: strings and regexes, `;` and `#!` comments, character literals,
   numbers, the dispatch prefixes and the reader macros (quote, syntax quote,
   `~`, `@`, `^`). A character scanner: each character is read a bounded
   number of times, so the scan is linear in `source` (once a string is
   unclosed every later one is: it is not scanned again)."
  [^String s f]
  (let [n (.length s)]
    (loop [i 0 unclosed n]
      (when (< i n)
        (let [c (long (int (.charAt s i)))]
          (cond
            (whitespace? c) (recur (inc i) unclosed)
            (== c 34) (let [e (if (< i unclosed) (string-end s i) -1)]
                        (if (neg? e) (recur (inc i) (min i unclosed)) (recur e unclosed)))
            (== c 59) (recur (line-end s (inc i)) unclosed)
            (== c 92) (recur (min n (+ i 2)) unclosed)
            (== c 35) (let [d (if (< (inc i) n) (long (int (.charAt s (inc i)))) -1)]
                        (if (== d 33) (recur (line-end s (+ i 2)) unclosed) (recur (inc i) unclosed)))
            (or (== c 40) (== c 91) (== c 123)) (do (f :open (str (char c))) (recur (inc i) unclosed))
            (or (== c 41) (== c 93) (== c 125)) (do (f :close (str (char c))) (recur (inc i) unclosed))
            (== c 58) (let [e (token-end s (inc i))] (f :keyword (subs s i e)) (recur e unclosed))
            (or (Character/isDigit (int c))
                (and (or (== c 43) (== c 45)) (< (inc i) n) (Character/isDigit (.charAt s (inc i)))))
            (recur (token-end s (inc i)) unclosed)
            (or (terminating? c) (== c 39)) (recur (inc i) unclosed)
            :else (let [e (token-end s (inc i))] (f :symbol (subs s i e)) (recur e unclosed))))))))

(defn- qualified
  "`[namespace name]` of symbol token `tok`, or nil when it is unqualified."
  [^String tok]
  (let [i (.indexOf tok "/")]
    (when (and (pos? i) (< i (dec (.length tok))))
      [(subs tok 0 i) (subs tok (inc i))])))

(defn- retired-ex [sym use]
  (ex-info (str sym " is retired; use " use)
           {:type ::retired :retired sym :use use}))

(defn- refuse! [n]
  (throw (retired-ex (symbol comb-ns n) (spellings (symbol n)))))

(defn check!
  "Rejects `source` (a string of forms) when it names a retired spelling,
   before any form is evaluated: Spindel's (`check-retired!`), or one of
   Dvergr's in `spindel.comb` qualified through the namespace or an alias
   (`[spindel.comb :as c]`, `(alias 'c 'spindel.comb)`), or referred by a
   `spindel.comb` libspec (`:refer [...]`). Throws `::retired` naming the
   current spelling; returns nil otherwise. Like Spindel's check it reads
   tokens, not forms, in one linear pass: it conservatively rejects a retired
   name inside quoted data, and never one in a string, a comment or a
   keyword."
  [source]
  (spindel-sci/check-retired! source)
  (let [;; one frame per open delimiter: what this form is so far
        stack (java.util.ArrayDeque.)
        aliases (doto (java.util.HashSet.) (.add comb-ns))
        ;; the qualified uses of a retired name, checked once every alias is known
        uses (java.util.ArrayList.)]
    (scan! source
           (fn [kind ^String text]
             (let [top (.peek stack)]
               (case kind
                 :open (let [refer? (and top (= :refer (:pending @top)) (= "[" text))]
                         (when refer? (vswap! top assoc :pending nil))
                         (.push stack (volatile! {:delim text :n 0 :refer? refer?})))
                 :close (do (when top (.pop stack)) nil)
                 :keyword (when top
                            (vswap! top (fn [fr] (-> fr
                                                     (assoc :pending (when (:comb? fr)
                                                                       (case text ":as" :as ":refer" :refer nil)))
                                                     (update :n inc)))))
                 :symbol
                 (do
                   (when-let [[a n] (qualified text)]
                     (when (spellings (symbol n)) (.add uses [a n])))
                   (when top
                     (let [{:keys [delim n pending comb? refer? alias-of]} @top]
                       (cond
                         refer? (when (spellings (symbol text)) (refuse! text))
                         (and (= "[" delim) (zero? n) (= comb-ns text)) (vswap! top assoc :comb? true)
                         (and comb? (= :as pending)) (do (.add aliases text) (vswap! top assoc :pending nil))
                         (and (= "(" delim) (zero? n) (= "alias" text)) (vswap! top assoc :alias? true)
                         (and (:alias? @top) (= 1 n)) (vswap! top assoc :alias-of text)
                         (and (:alias? @top) (= 2 n) (= comb-ns text) alias-of) (.add aliases alias-of))
                       (vswap! top update :n inc))))))))
    (doseq [[a n] uses :when (.contains aliases a)]
      (refuse! n))))
