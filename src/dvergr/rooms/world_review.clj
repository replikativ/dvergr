(ns dvergr.rooms.world-review
  "Process-local reviews for rooms backed by Spindel store anchors.
   The trusted host supplies room identities and the complete read set."
  (:require [org.replikativ.spindel.core :as sp]
            [org.replikativ.spindel.stores :as stores]))

(defn- room-key [{:keys [id incarnation ctx]}]
  (when-not (and id incarnation ctx)
    (throw (ex-info "Review requires a room identity and world" {:type ::invalid-room})))
  [id incarnation (sp/world-id ctx)])

(defn fork!
  "Fork the store world and record the parent at creation. The returned
   room fields belong to the host. It must close :ctx with stores/close!."
  [parent id]
  (when-not (and id (not= id (:id parent)))
    (throw (ex-info "A fork needs its own room id" {:type ::invalid-room})))
  (let [origin (room-key parent)]
    {:id id :incarnation (random-uuid) :parent-id (:id parent)
     ::origin origin :ctx (stores/fork! (:ctx parent))}))

(defn- selection [world writes reads bindings]
  (when-not (and (set? writes) (seq writes) (set? reads) (not-any? #(contains? reads %) writes))
    (throw (ex-info "Select changed stores and a disjoint set of unchanged reads"
                    {:type ::invalid-selection})))
  (let [selected (stores/select-changes (stores/changes world reads) writes)]
    (when-not (= (set (keys bindings))
                 (set (remove #(get-in @selected [% :before]) writes)))
      (throw (ex-info "New registrations require explicit target providers"
                      {:type ::new-registration})))
    selected))

(defn retained [pending]
  (let [{:keys [status error changes]} (deref pending 0 nil)]
    (case status
      :retained changes
      :failed (throw error)
      (throw (ex-info "Review retention is still pending" {:type ::pending})))))

(defn retain!
  "Freeze writes and their unchanged read dependencies from fork for parent.
   Include any store whose value authorizes the decision in reads. The host
   must check grants outside the store map separately.

   Wait on :retention before inspection or landing. On success inspect
   :changes with stores/view-change, and close :holder with stores/close!
   when done. Keep the promise across timeouts, including a landing timeout.

   (:land! review) takes the current parent and the exact approved :state.
   Returns Spindel's landing promise. Only a derived parent can receive it."
  ([parent fork writes reads] (retain! parent fork writes reads {}))
  ([parent fork writes reads bindings]
   (let [target (room-key parent)
         origin (room-key fork)
         world (:ctx parent)]
     (when-not (and (= (:parent-id fork) (:id parent))
                    (= target (::origin fork)) (not (identical? world (:ctx fork))))
       (throw (ex-info "Review requires the fork's own parent" {:type ::wrong-parent})))
     (let [selected (selection (:ctx fork) writes reads bindings)
           state {:parent target :fork origin :writes writes :reads reads :entries @selected}
           pending (stores/retain! selected)]
       {:state state
        :bindings bindings
        :retention pending
        :land! (fn [current approved]
                 (when-not (and (= target (room-key current)) (identical? world (:ctx current)))
                   (throw (ex-info "The parent room has been replaced" {:type ::wrong-parent})))
                 (when-not (= state approved)
                   (throw (ex-info "Approval does not match this review" {:type ::review-changed})))
                 (if (seq bindings)
                   (stores/land-in-fork! world (retained pending) {:bindings bindings})
                   (stores/land-in-fork! world (retained pending))))}))))
