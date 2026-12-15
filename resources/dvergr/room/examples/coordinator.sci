(require '[org.replikativ.spindel.core :as sp] '[room :as room])

(sp/task
  (let [[msg _] (sp/await inbox)]
    (case (:from msg)
      :host (do (room/send :reviewer (:content msg))
                {:reply "Review requested"})
      :reviewer (do (room/send :host (str "Review: " (:content msg)))
                    nil)
      nil)))
