(ns dvergr.room.speaker
  "A Spindel conversation program shared by listeners and bounded hires.
   The host interprets one request and retains the cursor and authority.
   Only a fresh request advances the absolute step. A model switch can
   replace an interrupted attempt at the same logical step.")

(defn again [state] [::next state])
(defn retry-step [state] [::retry state])
(defn finish [value] [::finished value])

(defmacro drive
  "Run inside the caller's task so a racing summary belongs to the whole
   conversation. The body performs one admission and returns a transition."
  [[step initial-step state initial-state] & body]
  `(loop [~step ~initial-step ~state ~initial-state]
     (let [[op# value#] (do ~@body)]
       (case op#
         ::next (recur (inc ~step) value#)
         ::retry (recur ~step value#)
         ::finished value#
         (throw (ex-info "Invalid speaker transition" {:op op#}))))))
