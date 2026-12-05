(ns dvergr.chat.outcome
  "Closed controlled-stop outcome shared by turn drivers. No execution state.")

(def repeated-tool-call {:status :stopped :reason :repeated-tool-call})
(def stop-diagnostic "Stopped after repeated identical tool calls produced no progress.")

(def harness-causes
  "Every failure `:cause` the harness writes itself, fixed text that names
   no input: what an Attempt's receipt retains besides the fault classes
   (`dvergr.model.provider-errors/retained-failure`). A cause not in it
   is retained as `unclassified`."
  #{stop-diagnostic
    "output cut off at the output-token limit"
    "empty response after a corrective retry"
    "unknown turn error"
    "budget exhausted"
    "model-step bound reached"
    ;; an environment that counts its timeout as a verdict
    #"timed out after \d+ ms"})

(defn stopped? [result]
  (= repeated-tool-call result))

(defn as-error [result]
  (when (stopped? result)
    (ex-info stop-diagnostic {:type ::stopped :outcome result})))

(defn error-stop-reason [error]
  (when (= {:type ::stopped :outcome repeated-tool-call} (ex-data error))
    :repeated-tool-call))
