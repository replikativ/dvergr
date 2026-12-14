;; Run from the Dvergr checkout with clojure -M examples/room_review.clj
(require '[clojure.java.io :as io]
         '[dvergr.discourse :as d]
         '[dvergr.room.communication :as comm]
         '[dvergr.room.resident :as resident]
         '[dvergr.room.store.memory :as memory]
         '[dvergr.runtime.ctx :as ctx]
         '[org.replikativ.spindel.core :as sp])

(defn review-demo []
  (let [room (d/make-room {:id :desk :ctx (ctx/world) :store (memory/make)})
        reports (java.util.concurrent.LinkedBlockingQueue.)]
    (try
      (d/join room (d/participant
                    {:id :host
                     :on-message (fn [_ msg]
                                   (sp/task
                                    (.offer reports (:content msg))
                                    nil))}))
      (doseq [actor [:first :second]] (d/join room (d/echo actor)))
      (let [source (slurp (io/resource "dvergr/room/examples/resident.sci"))
            lead (comm/join! room {:id :coordinator :source source
                                   :continuous? true :initial {} :revision :v1
                                   :preference :first
                                   :receive-from #{:host :first :second}
                                   :routes {:host :host :first :first :second :second}})
            r (:resident lead)]
        (doseq [[reviewer draft] [[:first "Draft A"] [:second "Draft B"]]]
          (resident/prefer! r reviewer)
          (d/post! room (d/message :host :coordinator draft))
          ;; The coordinator acknowledges the assignment, then reports the review.
          (doseq [expected ["Review requested" (str "Review: echo: " draft)]]
            (let [answer (.poll reports 30 java.util.concurrent.TimeUnit/SECONDS)]
              (when-not (= expected answer)
                (throw (ex-info "Unexpected reply" {:expected expected :received answer})))
              (println answer))))
        (let [assignments (into [] (comp (filter #(#{:first :second} (:to %)))
                                         (map (juxt :to :content))) (d/messages room))]
          (assert (= [[:first "Draft A"] [:second "Draft B"]] assignments))
          (println "Assignments" assignments)))
      (finally (d/close-room! room)))))

(try (review-demo) (finally (shutdown-agents)))
