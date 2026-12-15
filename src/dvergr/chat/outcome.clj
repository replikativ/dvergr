(ns dvergr.chat.outcome
  "Closed exchange outcomes shared by turn drivers. No execution state.")

(def repeated-tool-call {:status :stopped :reason :repeated-tool-call})
(def context-limit {:status :stopped :reason :context-limit})
(def stop-diagnostic "Stopped after repeated identical tool calls produced no progress.")

(defn diagnostic [result]
  (cond
    (= repeated-tool-call result) stop-diagnostic
    (= context-limit result)
    "Estimated request exceeds the model context window. Narrow the task or choose a larger window."))

(defn stopped? [result]
  (some? (diagnostic result)))

(defn disposition
  "Classify one exchange. Only :complete signals terminal success. A driver
   may publish progress on a waiting Run.
   :readmit asks the host to check limits again, including when compaction
   spent the budget before dispatch. A transport exception belongs to its
   driver and is never a successful exchange."
  [result]
  (case result
    (:continue :budget-exhausted) :readmit
    (:complete :cancelled :error) result
    (if (stopped? result) :stopped :invalid)))

(defn needs-admission? [result]
  (= :readmit (disposition result)))

(defn as-error [result]
  (when-let [message (diagnostic result)]
    (ex-info message {:type ::stopped :outcome result})))

(defn error-stop-reason [error]
  (let [{:keys [outcome] :as data} (ex-data error)]
    (when (and (= {:type ::stopped :outcome outcome} data) (stopped? outcome))
      (:reason outcome))))
