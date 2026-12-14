(ns dvergr.chat.outcome
  "Closed controlled-stop outcomes shared by turn drivers. No execution state.")

(def repeated-tool-call {:status :stopped :reason :repeated-tool-call})
(def context-limit {:status :stopped :reason :context-limit})
(def stop-diagnostic "Stopped after repeated identical tool calls produced no progress.")

(defn needs-admission?
  "The exchange reached a gap where the driver must check budget and
   other limits again. Neither outcome authorizes another provider call."
  [result]
  (or (= :continue result) (= :budget-exhausted result)))

(defn diagnostic [result]
  (cond
    (= repeated-tool-call result) stop-diagnostic
    (= context-limit result)
    "Estimated request exceeds the model context window. Narrow the task or choose a larger window."))

(defn stopped? [result]
  (some? (diagnostic result)))

(defn as-error [result]
  (when-let [message (diagnostic result)]
    (ex-info message {:type ::stopped :outcome result})))

(defn error-stop-reason [error]
  (let [{:keys [outcome] :as data} (ex-data error)]
    (when (and (= {:type ::stopped :outcome outcome} data) (stopped? outcome))
      (:reason outcome))))
