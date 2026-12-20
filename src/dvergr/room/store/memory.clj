(ns dvergr.room.store.memory
  "In-memory PRoomStore — atom-backed. Used by tests and by tau2's
   harness and probe (`dvergr.benchmarks.tau2.harness`, `.probe`); daemon rooms
   never use one."
  (:require [dvergr.agent.attempt :as attempt]
            [dvergr.room.store :as store]
            [dvergr.agent.experiment :as experiment]))

(defn- validate-scorecard [value]
  ;; Keep the generic Room store below the Experiment execution layer. The
  ;; validator is resolved only at this protocol boundary to avoid making Room
  ;; construction depend cyclically on agent/program/discourse namespaces.
  (experiment/validate-scorecard value))

(defn- validate-scorecard-attempts [value attempts]
  (experiment/validate-scorecard-attempts
   value attempts))

(defrecord MemoryStore [state]
  store/PMessageSnapshot
  (-message-id-snapshot [_ room-id]
    (let [messages (get-in @state [:messages room-id])]
      (fn [id] (some #(= id (:id %)) messages))))

  ;; state atom shape:
  ;;   {:rooms     {room-id metadata}
  ;;    :messages  {room-id [msg ...] (chronological)}
  ;;    :runs      {room-id {run-id run}}
  ;;    :attempts  {room-id {attempt-id attempt}}
  ;;    :scorecards {room-id {scorecard-id {:value scorecard :stored-at date}}}}
  store/PRoomStore

  (-store-room! [_ room-id metadata]
    (swap! state assoc-in [:rooms room-id] (assoc metadata :updated-at (java.util.Date.))))

  (-load-room [_ id-or-slug]
    (let [rooms (:rooms @state)]
      (or (get rooms id-or-slug)
          (some (fn [[_ m]] (when (= (:slug m) (str id-or-slug)) m))
                rooms))))

  (-delete-room! [_ room-id]
    (swap! state
           (fn [s]
             (let [attention-ids (keys (get-in s [:attention room-id] {}))
                   scorecard-ids (keys (get-in s [:scorecards room-id] {}))]
               (-> s
                   (update :rooms    dissoc room-id)
                   (update :messages dissoc room-id)
                   (update :runs     dissoc room-id)
                   (update :attempts dissoc room-id)
                   (update :scorecards dissoc room-id)
                   (update :scorecard-index
                           #(apply dissoc % scorecard-ids))
                   (update :attention dissoc room-id)
                   (update :reviews dissoc room-id)
                   (update :attention-index
                           #(apply dissoc % attention-ids)))))))

  (-list-rooms [_]
    (->> (vals (:rooms @state))
         (sort-by #(- (.getTime (or (:updated-at %) (java.util.Date. 0)))))
         vec))

  (-store-message! [_ room-id msg]
    (let [msg    (store/normalize-message-thread msg)
          msg-id (:id msg)
          _ (store/validate-message-metadata! (:metadata msg))
          [before _]
          (swap-vals! state
                      (fn [s]
                        (if (some #(= (:id %) msg-id)
                                  (get-in s [:messages room-id] []))
                          s
                          (do
                            (when-let [activity-run-id
                                       (some :activity/run-id
                                             (get-in msg [:metadata :activities]))]
                              (when-not (get-in s [:runs room-id activity-run-id])
                                (throw
                                 (ex-info
                                  "Run-correlated activity references a missing Run in this Room"
                                  {:type :room-store/orphan-message-activity
                                   :room-id room-id
                                   :message-id msg-id
                                   :run-id activity-run-id}))))
                            (-> s
                                (update-in [:messages room-id] (fnil conj []) msg)
                                (update-in [:rooms room-id]
                                           (fn [m]
                                             (when m
                                               (assoc m :updated-at
                                                      (java.util.Date.))))))))))]
      (if (some #(= (:id %) msg-id)
                (get-in before [:messages room-id] []))
        :duplicate
        :inserted)))

  (-message-thread-root [_ room-id message-id]
    (some #(when (= message-id (:id %)) (:thread-root-id %))
          (get-in @state [:messages room-id] [])))

  (-list-messages [_ room-id {:keys [limit since thread-root-id
                                     run-ids message-ids]}]
    (when (and thread-root-id (or (some? run-ids) (some? message-ids)))
      (throw (ex-info "Thread and execution message filters cannot be combined"
                      {:type :room-store/incompatible-message-filters})))
    (let [all (get-in @state [:messages room-id] [])
          selected-run-ids (set run-ids)
          selected-message-ids (set message-ids)
          filtered (cond->> all
                     since
                     (filter #(let [t (:ts %)]
                                (and t (> (.getTime ^java.util.Date (java.util.Date. ^long t))
                                          (.getTime ^java.util.Date since)))))

                     thread-root-id
                     (filter #(= thread-root-id (:thread-root-id %)))

                     (or (some? run-ids) (some? message-ids))
                     (filter #(or (contains? selected-run-ids
                                             (or (:run-id %)
                                                 (get-in % [:metadata :run-id])))
                                  (contains? selected-message-ids (:id %)))))
          n (or limit (count filtered))]
      (vec (take-last n filtered))))

  (-store-run! [_ room-id run]
    (let [run (store/validate-run! run)]
      (swap! state
             (fn [snapshot]
               (let [existing (get-in snapshot [:runs room-id (:run/id run)])
                     run (->> run
                              (store/validate-run-update! existing)
                              (store/validate-run-causes!
                               existing
                               #(get-in snapshot [:runs room-id %])))]
                 (assoc-in snapshot [:runs room-id (:run/id run)] run))))
      run))

  (-load-run [_ room-id run-id]
    (get-in @state [:runs room-id run-id]))

  (-list-runs [_ room-id {:keys [limit status actor root-run-id parent-run-id offset] :as opts}]
    (store/validate-run-query! opts)
    (when (and root-run-id (or status actor))
      (throw (ex-info "Structural Run queries do not combine with status/actor"
                      {:type :room-store/incompatible-run-filters
                       :root-run-id root-run-id :status status :actor actor})))
    (let [runs (vals (get-in @state [:runs room-id] {}))
          n (or limit 100)
          visible-runs
          (when root-run-id
            (when-let [root (some #(when (= root-run-id (:run/id %)) %) runs)]
              (loop [selected [root]
                     frontier [root-run-id]]
                (let [remaining (- n (count selected))]
                  (if (or (zero? remaining) (empty? frontier))
                    selected
                    (let [parents (set frontier)
                          children
                          (->> runs
                               (filter #(contains? parents (:run/parent %)))
                               (sort
                                (fn [left right]
                                  (let [left-time
                                        (some-> ^java.util.Date
                                         (:run/started-at left) .getTime)
                                        right-time
                                        (some-> ^java.util.Date
                                         (:run/started-at right) .getTime)
                                        time-order (compare right-time left-time)]
                                    (if (zero? time-order)
                                      (compare (str (:run/id left))
                                               (str (:run/id right)))
                                      time-order))))
                               (take remaining)
                               vec)]
                      (recur (into selected children)
                             (mapv :run/id children))))))))]
      (->> (if root-run-id visible-runs runs)
           (filter #(if parent-run-id (= parent-run-id (:run/parent %)) true))
           (filter #(if status (= status (:run/status %)) true))
           (filter #(if actor (= actor (:run/actor %)) true))
           (sort-by (juxt #(some-> ^java.util.Date (:run/started-at %) .getTime)
                          #(str (:run/id %)))
                    #(compare %2 %1))
           (drop (or offset 0))
           (take n)
           vec)))

  store/PAttemptStore

  (-store-attempt! [this room-id value named]
    ;; keeps no artifacts: an Attempt that names some is refused
    (when (seq named)
      (throw (ex-info "A memory store keeps no Attempt artifacts"
                      {:type :room-store/attempt-artifacts-unsupported
                       :attempt/id (:attempt/id value)})))
    (store/-store-attempt! this room-id value))

  (-store-attempt! [_ room-id value]
    (let [value (attempt/validate-attempt value)
          attempt-id (:attempt/id value)]
      (swap! state
             (fn [snapshot]
               (let [run (get-in snapshot [:runs room-id
                                           (:attempt/run-id value)])
                     existing (get-in snapshot [:attempts room-id attempt-id])]
                 (when-not (and run
                                (contains? store/terminal-run-statuses
                                           (:run/status run)))
                   (throw (ex-info "Attempt references a missing or non-terminal Run"
                                   {:type :room-store/invalid-attempt-run
                                    :room-id room-id
                                    :attempt/id attempt-id
                                    :run/id (:attempt/run-id value)})))
                 (when-not (= (:run/status run)
                              (get-in value [:attempt/receipt :attempt/status]))
                   (throw (ex-info "Attempt receipt status differs from its Run"
                                   {:type :room-store/attempt-run-status-mismatch
                                    :run/status (:run/status run)
                                    :attempt/status
                                    (get-in value [:attempt/receipt
                                                   :attempt/status])})))
                 (doseq [[attempt-key run-key]
                         [[:attempt/agent-def-hash :run/agent-def-hash]
                          [:program-kind :run/program-kind]
                          [:interpreter-version :run/interpreter-version]]]
                   (let [attempt-value
                         (if (= :attempt/agent-def-hash attempt-key)
                           (get value attempt-key)
                           (get-in value [:attempt/receipt :attempt/metrics
                                          attempt-key]))]
                     (when-not (= attempt-value (get run run-key))
                       (throw
                        (ex-info "Attempt provenance differs from its Run"
                                 {:type
                                  :room-store/attempt-run-provenance-mismatch
                                  :attempt/key attempt-key
                                  :attempt/value attempt-value
                                  :run/value (get run run-key)})))))
                 (doseq [evidence-run-id (:attempt/evidence-run-ids value)]
                   (when-not (get-in snapshot [:runs room-id evidence-run-id])
                     (throw
                      (ex-info "Attempt evidence Run is missing from this Room"
                               {:type :room-store/invalid-attempt-evidence-run
                                :room-id room-id
                                :attempt/id attempt-id
                                :run/id evidence-run-id}))))
                 (doseq [evidence-message-id
                         (:attempt/evidence-message-ids value)]
                   (when-not (some #(= evidence-message-id (:id %))
                                   (get-in snapshot [:messages room-id] []))
                     (throw
                      (ex-info "Attempt evidence message is missing from this Room"
                               {:type :room-store/invalid-attempt-evidence-message
                                :room-id room-id
                                :attempt/id attempt-id
                                :message/id evidence-message-id}))))
                 (when (and existing (not= existing value))
                   (throw (ex-info "Attempt identity is immutable"
                                   {:type :room-store/attempt-identity-collision
                                    :existing existing :attempt value})))
                 (if existing snapshot
                     (assoc-in snapshot [:attempts room-id attempt-id] value)))))
      value))

  (-load-attempt [_ room-id attempt-id]
    (get-in @state [:attempts room-id attempt-id]))

  (-list-attempts [_ room-id {:keys [limit environment-id
                                     environment-content-id provider model
                                     status]}]
    (->> (vals (get-in @state [:attempts room-id] {}))
         (filter #(if environment-id
                    (= environment-id
                       (get-in % [:attempt/environment :environment/id]))
                    true))
         (filter #(if environment-content-id
                    (= environment-content-id
                       (get-in % [:attempt/environment
                                  :environment/content-id]))
                    true))
         (filter #(if provider
                    (= provider (get-in % [:attempt/receipt
                                           :attempt/provider]))
                    true))
         (filter #(if model
                    (= model (get-in % [:attempt/receipt :attempt/model]))
                    true))
         (filter #(if status
                    (= status (get-in % [:attempt/receipt :attempt/status]))
                    true))
         (sort-by (juxt :attempt/certified-at #(str (:attempt/id %)))
                  #(compare %2 %1))
         (take (or limit 100))
         vec))

  store/PScorecardStore

  (-store-scorecard! [_ room-id value]
    (let [value (validate-scorecard value)
          scorecard-id (:scorecard/content-id value)]
      (swap! state
             (fn [snapshot]
               (let [global (get-in snapshot [:scorecard-index scorecard-id])
                     _ (when (and global (not= room-id (:room-id global)))
                         (throw
                          (ex-info "Scorecard identity belongs to another Room"
                                   {:type :room-store/scorecard-room-mismatch
                                    :scorecard/id scorecard-id})))
                     _ (validate-scorecard-attempts
                        value
                        (into {}
                              (keep (fn [entry]
                                      (when-let [stored
                                                 (get-in
                                                  snapshot
                                                  [:attempts room-id
                                                   (:attempt/id entry)])]
                                        [(:attempt/id entry) stored])))
                              (:scorecard/entries value)))
                     existing (get-in snapshot
                                      [:scorecards room-id scorecard-id :value])]
                 (when (and existing (not= existing value))
                   (throw (ex-info "Scorecard identity is immutable"
                                   {:type :room-store/scorecard-identity-collision
                                    :existing existing :scorecard value})))
                 (if existing
                   snapshot
                   (let [entry {:value value :stored-at (java.util.Date.)}]
                     (-> snapshot
                         (assoc-in [:scorecards room-id scorecard-id] entry)
                         (assoc-in [:scorecard-index scorecard-id]
                                   {:room-id room-id :value value})))))))
      value))

  (-load-scorecard [_ room-id scorecard-id]
    (get-in @state [:scorecards room-id scorecard-id :value]))

  (-list-scorecards [_ room-id {:keys [limit experiment-id
                                       experiment-content-id dataset-id
                                       dataset-content-id candidate-id
                                       candidate-content-id]}]
    (->> (vals (get-in @state [:scorecards room-id] {}))
         (filter
          (fn [{:keys [value]}]
            (and
             (if experiment-id
               (= experiment-id (get-in value [:scorecard/experiment
                                               :experiment/id]))
               true)
             (if experiment-content-id
               (= experiment-content-id
                  (get-in value [:scorecard/experiment
                                 :experiment/content-id]))
               true)
             (if dataset-id
               (= dataset-id (get-in value [:scorecard/experiment
                                            :experiment/dataset :dataset/id]))
               true)
             (if dataset-content-id
               (= dataset-content-id
                  (get-in value [:scorecard/experiment
                                 :experiment/dataset :dataset/content-id]))
               true)
             (if candidate-id
               (some #(= candidate-id (:candidate/id %))
                     (:scorecard/summary value))
               true)
             (if candidate-content-id
               (some #(= candidate-content-id
                         (:candidate/agent-content-id %))
                     (:scorecard/entries value))
               true))))
         (sort-by (juxt #(some-> ^java.util.Date (:stored-at %) .getTime)
                        #(str (get-in % [:value :scorecard/content-id])))
                  #(compare %2 %1))
         (take (or limit 100))
         (mapv :value)))

  store/PAttentionStore

  (-store-attention! [_ room-id fact]
    (let [fact (store/validate-attention! fact)
          attention-id (:attention/id fact)
          path [:attention room-id attention-id]
          [_ after]
          (swap-vals!
           state
           (fn [s]
             (if (get-in s [:attention-index attention-id])
               s
               (do
                 (when (= :applied (:attention/status fact))
                   (-> (store/validate-attention-disposition!
                        (get-in s [:attention-index (:attention/decision-id fact) :fact])
                        fact)
                       (store/validate-attention-result-run!
                        (get-in s [:runs room-id (:attention/result-run-id fact)]))))
                 (-> s
                     (assoc-in path fact)
                     (assoc-in [:attention-index attention-id]
                               {:room-id room-id :fact fact}))))))
          stored (get-in after [:attention-index attention-id])]
      (when-not (= {:room-id room-id :fact fact} stored)
        (throw (ex-info "Attention identity is immutable"
                        {:type :room-store/attention-identity-collision
                         :existing stored :fact fact})))
      fact))

  (-list-attention [_ room-id {:keys [id participant limit]}]
    (if id
      (some-> (get-in @state [:attention room-id id]) vector)
      (->> (vals (get-in @state [:attention room-id] {}))
           (filter #(if participant (= participant (:attention/participant %)) true))
           (sort-by (juxt #(some-> ^java.util.Date (:attention/created-at %) .getTime)
                          #(str (:attention/id %))))
           (take-last (or limit 1000))
           vec))))

(extend-type MemoryStore
  store/PReviewStore

  (-store-review! [{:keys [state]} room-id review]
    (let [review (store/validate-review! review)
          id (:review/id review)
          [_ after] (swap-vals! state (fn [s] (if (get-in s [:review-index id])
                                                s
                                                (-> s
                                                    (assoc-in [:reviews room-id id] review)
                                                    (assoc-in [:review-index id] {:room-id room-id :review review})))))]
      (when-not (= {:room-id room-id :review review} (get-in after [:review-index id]))
        (throw (ex-info "A Review is immutable" {:type :room-store/review-identity-collision :review/id id})))
      review))

  (-load-review [{:keys [state]} room-id review-id]
    (get-in @state [:reviews room-id review-id]))

  (-list-reviews [{:keys [state]} room-id {:keys [decision run-id limit]}]
    (->> (vals (get-in @state [:reviews room-id] {}))
         (filter #(or (nil? decision) (= decision (:review/decision %))))
         (filter #(or (nil? run-id) (= run-id (:review/run-id %))))
         (sort-by (juxt #(- (.getTime ^java.util.Date (:review/reviewed-at %))) #(str (:review/id %))))
         (take (or limit 100))
         vec)))

(extend-protocol store/PFactFeed
  MemoryStore
  (-listen! [this key f]
    (add-watch (:state this) key (fn [_ _ old new] (when-not (identical? old new) (f))))
    nil)
  (-unlisten! [this key]
    (remove-watch (:state this) key)
    nil))

(extend-type MemoryStore
  store/POperationStore
  (-operation-scope [{:keys [state]}] state)
  (-admit-operation! [{:keys [state]} room-id record]
    (when-not (uuid? (:operation/admission record))
      (throw (ex-info "An operation admission carries its unique token"
                      {:type :room-store/invalid-operation-admission})))
    (let [k [room-id (:operation/id record)]
          record (assoc record :operation/room room-id)
          after (swap! state (fn [s] (if (get-in s [:operations k]) s (assoc-in s [:operations k] record))))
          stored (get-in after [:operations k])]
      (if (= (:operation/admission record) (:operation/admission stored))
        {:admitted stored}
        {:existing stored})))
  (-load-operation [{:keys [state]} room-id op-id]
    (get-in @state [:operations [room-id op-id]]))
  (-settle-operation! [{:keys [state]} room-id op-id {:operation/keys [status result error]}]
    (when-not (contains? (disj store/operation-statuses :admitted) status)
      (throw (ex-info "An operation settles :completed, :failed or :cancelled"
                      {:type :room-store/invalid-operation-status :status status})))
    (let [k [room-id op-id]]
      (-> (swap! state (fn [s]
                         (if (= :admitted (get-in s [:operations k :operation/status]))
                           (update-in s [:operations k]
                                      #(cond-> (assoc % :operation/status status
                                                      :operation/settled-at (java.util.Date.))
                                         (some? result) (assoc :operation/result result)
                                         error (assoc :operation/error error)))
                           s)))
          (get-in [:operations k])))))

(defn make
  "Create a fresh in-memory store."
  []
  (->MemoryStore (atom {:rooms {} :messages {} :runs {} :attempts {}
                        :scorecards {} :scorecard-index {}
                        :attention {} :attention-index {}})))
