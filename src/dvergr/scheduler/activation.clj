(ns dvergr.scheduler.activation
  "Fixed intervals for journal-owned, effect-free room transitions. Persist
   the returned plan and output together under the same ownership fence.
   A plan never authorizes a model, tool, external effect or wallet."
  (:require [hasch.core :as hasch]))

(defn- check [ok]
  (when-not ok (throw (ex-info "Invalid activation transition" {:reason :invalid}))))

(defn start [room principal id revision now period count-limit]
  (check (and room principal id revision (nat-int? now)
              (pos-int? period) (pos-int? count-limit)))
  {:id id :room room :principal principal :revision revision :state :enabled
   :interval period :remaining count-limit :next-fire (+ now period)})

(defn control [plan action now]
  (check (and (nat-int? now) (#{:enabled :paused :held} (:state plan))))
  (case action
    :pause (do (check (= :enabled (:state plan)))
               (assoc plan :state :paused :paused-at now))
    :resume (do (check (= :paused (:state plan)))
                ;; Paused slots are never replayed, including on clock rollback.
                (assoc (dissoc plan :paused-at) :state :enabled
                       :next-fire (max (:next-fire plan) (+ now (:interval plan)))))
    :stop (assoc plan :state :stopped)
    (check false)))

(defn step
  "Coalesce downtime into one observation anchored at the latest intended
   interval. Capture input at admission. The caller supplies current policy."
  [{:keys [state next-fire interval id room revision remaining] :as plan} now allowed? sample]
  (when (and (= state :enabled) (>= now next-fire))
    (let [missed (quot (- now next-fire) interval)
          at (+ next-fire (* missed interval))
          key (str (hasch/uuid [::interval room id revision at]))
          event {:id key :activation id :revision revision :intended at :observed now :coalesced missed}]
      (if (and (pos? remaining) (allowed? plan))
        {:plan (assoc plan :remaining (dec remaining) :next-fire (+ at interval)
                      :state (if (= remaining 1) :exhausted :enabled))
         :occurrence (assoc event :status :completed :output (sample))}
        {:plan (assoc plan :state :held)
         :occurrence (assoc event :status :blocked)}))))
