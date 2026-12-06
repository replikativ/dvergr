(ns dvergr.model.provider-errors
  "Safe diagnostic text for provider failures."
  (:require [clojure.string :as str]))

(defn diagnostic-url [url]
  ;; Reconstruct from components: credentials, query and fragment never escape.
  (try
    (let [uri (java.net.URI. url)]
      (if (and (.getScheme uri) (.getHost uri))
        (str (.getScheme uri) "://" (.getHost uri)
             (when (not= -1 (.getPort uri)) (str ":" (.getPort uri)))
             (.getRawPath uri))
        "[invalid URL]"))
    (catch Exception _ "[invalid URL]")))

(defn sanitize-message
  "Redact provider credentials and bound diagnostic text."
  ([message] (sanitize-message message []))
  ([message secrets] (sanitize-message message secrets {}))
  ([message secrets {:keys [max-length truncate-marker?] :or {max-length 2048 truncate-marker? true}}]
   (let [redacted (reduce (fn [s secret]
                            (if (str/blank? secret) s (str/replace s secret "[REDACTED]")))
                          (str message) secrets)
         redacted (-> redacted
                      (str/replace #"(?i)[a-z][a-z0-9+.-]*://[^\s\"<>]+" diagnostic-url)
                      (str/replace #"(?i)(authorization[\"']?\s*(?::|=|\s)\s*[\"']?)[^\r\n\"'}]+" "$1[REDACTED]")
                      (str/replace #"(?i)\bbearer\s+[^\s\"',;}]+" "Bearer [REDACTED]")
                      (str/replace #"(?i)((?:[a-z0-9_-]*api[_ -]?key|access[_-]?token|refresh[_-]?token|token|secret)[\"']?\s*[:=]\s*[\"']?)[^\r\n\"',;}]+" "$1[REDACTED]")
                      (str/replace #"(?i)([?&][^=&#\s]*(?:key|token|secret|signature|auth)[^=&#\s]*=)[^&#\s\"']*" "$1[REDACTED]")
                      (str/replace #"(?i)\b(?:sk|gsk|fw)[-_][A-Za-z0-9_-]+" "[REDACTED]"))]
     (if (> (count redacted) max-length)
       (if truncate-marker?
         (str (subs redacted 0 (- max-length 14)) "...[truncated]")
         (subs redacted 0 max-length))
       redacted))))

;; ---------------------------------------------------------------------------
;; Failures a Run retains

(def ^:private fault-classes
  "How a fault of the path to a model is classified, first match wins: by
   the HTTP status a provider answered with, else by its messages."
  [["rate-limited" #(= 429 %) #"(?i)rate.?limit|too many requests|usage limit|quota"]
   ["unauthorized" #{401 403} #"(?i)unauthori[sz]ed|forbidden"]
   ["timeout" #{408 504} #"(?i)timed? ?out|timeout"]
   ["provider-unavailable" #(and % (<= 500 % 599)) #"(?i)unavailable|overloaded|http 5\d\d|status 5\d\d"]
   ["provider-rejected" #(and % (<= 400 % 499)) #"(?i)http 4\d\d|status 4\d\d"]
   ["retries-exhausted" (constantly false) #"(?i)max retries"]
   ["connection" (constantly false) #"(?i)connection|connect|reset by peer|eof"]
   ["provider-not-registered" (constantly false) #"(?i)provider not registered"]
   ["interrupted" (constantly false) #"(?i)interrupted"]])

(def fault-causes
  "The causes `exception-failure` names: a fault class, or `harness` (an
   error of the harness itself)."
  (conj (set (map first fault-classes)) "harness"))

(defn exception-failure
  "A turn's or model step's exception `e`, as the typed failure a Run
   retains (`:failure` of its metrics, then of its Attempt's receipt):
   `{:kind :infrastructure :cause class :harness? bool :exception name}`,
   with `:status` when a provider answered with an HTTP status, and
   `:source` when the exception names the part of the harness that failed
   (a simple keyword under `:fault/source` in its ex-data, such as a
   protocol's `:user-model`). The class
   (`fault-causes`) is read from the status and the messages of `e`'s cause
   chain; the messages themselves are never kept: a provider's may echo a
   URL, a request excerpt or a host path."
  [^Throwable e]
  (let [chain (take-while some? (iterate ex-cause e))
        msgs (str/join " | " (keep ex-message chain))
        status (some (fn [t] (let [s (:status (ex-data t))]
                               (when (and (int? s) (<= 100 s 599)) (long s))))
                     chain)
        source (some (fn [t] (let [s (:fault/source (ex-data t))]
                               (when (and (simple-keyword? s) (re-matches #"[a-z0-9-]{1,64}" (name s))) s)))
                     chain)
        ;; a recognized status decides before any message does
        cause (or (some (fn [[c by-status]] (when (by-status status) c)) fault-classes)
                  (some (fn [[c _ re]] (when (re-find re msgs) c)) fault-classes)
                  "harness")]
    (cond-> {:kind :infrastructure
             :cause cause
             :harness? (= "harness" cause)
             :exception (.getName (class (last chain)))}
      status (assoc :status status)
      source (assoc :source source))))

(def ^:private retained-keys
  #{:kind :cause :status :exception :harness? :model-step :reason :source})

(defn harness-cause?
  "Whether `cause` is one of `harness-causes`: a string equal to one, or
   matching a pattern of them whole."
  [cause harness-causes]
  (boolean (some #(if (instance? java.util.regex.Pattern %)
                    (and (string? cause) (re-matches % cause))
                    (= % cause))
                 harness-causes)))

(def failure-kinds
  "The kinds of failure a Run records: `:model` (the candidate's own, a
   verdict), `:infrastructure` (the path to the model, or the harness) and
   `:fake-script` (a fake model's script that does not fit,
   `dvergr.model.fake`)."
  #{:model :infrastructure :fake-script})

(defn retained-failure
  "Failure `f` as an Attempt's receipt retains it: its typed keys only, and
   a `:cause` only when it is one of `fault-causes` or of `harness-causes`
   (strings, or patterns a cause matches whole: the harness's own fixed
   diagnostics, `dvergr.chat.outcome/harness-causes`), else `unclassified`;
   a `:kind` only when it is one of `failure-kinds`, else `:unclassified`.
   Nil for nil."
  [f harness-causes]
  (when (map? f)
    (let [f (select-keys f retained-keys)
          cause (:cause f)]
      (cond-> (into {} (filter (fn [[k v]]
                                 (case k
                                   (:kind :reason :source) (keyword? v)
                                   :cause true
                                   (:status :model-step) (int? v)
                                   :exception (and (string? v) (re-matches #"[A-Za-z0-9_.$]{1,200}" v))
                                   :harness? (boolean? v))))
                    f)
        (contains? f :kind)
        (update :kind #(if (contains? failure-kinds %) % :unclassified))

        (contains? f :cause)
        (assoc :cause (if (or (contains? fault-causes cause) (harness-cause? cause harness-causes))
                        cause
                        "unclassified"))))))
