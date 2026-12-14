;; Each assignment and each review is a separate message. Waiting for a
;; review never prevents accepting the next case.
(require '[org.replikativ.spindel.core :as sp] '[room :as room])

(def reviewer (sp/spin (latest (sp/track preference))))

(sp/task
  (loop [cursor inbox pending initial]
    (when-let [[msg tail] (sp/await cursor)]
      (let [id (:id msg)
            parent (:in-reply-to msg)
            from (:from msg)
            next-state
            (cond
              (= from :host)
              (let [assigned (sp/await reviewer)
                    request (room/send assigned (:content msg))]
                (assoc pending request assigned))

              (= from (get pending parent))
              (do (room/send :host (str "Review: " (:content msg)))
                  (dissoc pending parent))

              :else pending)]
        (room/commit id next-state (when (= from :host) {:reply "Review requested"}))
        (recur tail next-state)))))
