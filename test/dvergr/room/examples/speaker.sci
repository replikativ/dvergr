;; One admitted message. The host owns the chat, model, tools and step limit.
(require '[org.replikativ.spindel.core :as sp] '[room :as room])

(def mode (sp/spin (latest (sp/track preference))))

(sp/task
  (when-let [[id _] (sp/await inbox)]
    (loop [step 0]
      (let [decision (room/checkpoint :speaker/before-step [id step] (sp/await mode))]
        (if (= :advance decision)
          (let [result (room/perform :exchange [id step])]
            (if (= :again result)
              (recur (inc step))
              result))
          :paused)))))
