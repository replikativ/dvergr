(ns dvergr.portable
  "The portable data subset shared by room policies, streams and journals.
   Values must already be finite. Sandbox resource limits belong to the caller."
  (:require [clojure.edn :as edn]))

(defn data-value?
  "Check data shapes without attempting serialization."
  [x]
  (cond
    (or (nil? x)
        (boolean? x)
        (string? x)
        (number? x)
        (keyword? x)
        (symbol? x)
        (uuid? x)) true
    (map? x) (every? (fn [[k v]] (and (data-value? k) (data-value? v))) x)
    (vector? x) (every? data-value? x)
    (set? x) (every? data-value? x)
    (list? x) (every? data-value? x)
    :else false))

(defn canonical-edn
  "`pr-str` of `value` under fixed printer settings: the EDN that content
   ids, hashes and stored bytes are made of, whatever printer vars the calling
   thread binds (a REPL's, or ones conveyed into host work). Unbound length
   and level (never truncated), no metadata, no print-dup, readable strings,
   no namespace-map syntax."
  ^String [value]
  (binding [*print-length* nil
            *print-level* nil
            *print-meta* false
            *print-dup* false
            *print-readably* true
            *print-namespace-maps* false]
    (pr-str value)))

(defn- round-trip [value reason]
  (when-not (data-value? value)
    (throw (ex-info (name reason) {:type reason})))
  (let [encoded (canonical-edn value)
        data (edn/read-string encoded)]
    (when-not (= data value)
      (throw (ex-info (name reason) {:type reason})))
    [encoded data]))

(defn encode
  "Encode journal data only if it round-trips without changing its value."
  [value reason]
  (first (round-trip value reason)))

(defn value!
  "Project live data through the journal codec, removing metadata recursively."
  [value reason]
  (second (round-trip value reason)))
