;; One finite program per successful gap. Resume starts at the next step.
(require '[org.replikativ.spindel.core :as sp] '[room :as room])

(sp/task
  (let [[gap _] (sp/await inbox)]
    (room/checkpoint :speaker/after-step (:step gap)
                     (if (zero? (:step gap)) :pause [:request (:next-step gap)]))))
