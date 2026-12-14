;; One activation. Each inbox event opens one decision for this trigger.
(require '[org.replikativ.spindel.core :as sp] '[room :as room])

(def mode (sp/spin (latest (sp/track preference))))

(sp/task
  (loop [cursor inbox step 0]
    (when-let [[id tail] (sp/await cursor)]
      (let [decision (room/checkpoint :speaker/before-step [id step] (sp/await mode))]
        (if (= :advance decision)
          (let [result (room/perform :exchange [id step])]
            (if (= :again result)
              (do (room/perform :request [id (inc step)])
                  (recur tail (inc step)))
              result))
          :paused)))))
