(ns dvergr.agent.settlement-truth-test
  "What a Run world's settlement reports is the layer record's truth: a
   merge that landed some stores and failed is `:incomplete` (recovery, not
   review, not success, and not adoptable); a refusal before any store
   changed leaves an open, reviewable world; a search never projects a
   partial settlement as a winner."
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as dh]
            [dvergr.agent.program :as program]
            [dvergr.agent.run :as run]
            [dvergr.agent.search :as search]
            [dvergr.agent.world :as world]
            [dvergr.discourse :as d]
            [dvergr.effects :as effects]
            [dvergr.room.registry :as registry]
            [dvergr.room.store :as store]
            [dvergr.rooms.forks :as forks]
            [dvergr.rooms.settlement :as settlement]
            [dvergr.test-world :as tw]
            [yggdrasil.adapters.datahike :as adapter]
            [dvergr.substrate.systems :as systems]
            [org.replikativ.spindel.stores :as stores]))

(defn- with-world [f]
  (let [configs (mapv (fn [_] {:store {:backend :memory :id (random-uuid)}
                               :schema-flexibility :write :keep-history? true :commit-graph? true}) (range 2))
        sids (mapv #(str "settlement-truth-" %) (range 2))
        connections (atom [])]
    (try
      (doseq [cfg configs]
        (dh/create-database cfg)
        (let [conn (dh/connect cfg)]
          (swap! connections conj conn)
          (dh/transact conn [{:db/ident :datum/id :db/valueType :db.type/keyword
                              :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
                             {:db/ident :datum/text :db/valueType :db.type/string
                              :db/cardinality :db.cardinality/one}])
          (dh/transact conn [{:datum/id :entry :datum/text "parent"}])))
      (tw/with-room!
        {:systems (into {} (for [[sid conn] (map vector sids @connections)]
                             [sid {:type :kb :system (adapter/create conn {:system-name sid})}]))}
        (fn [room]
          (let [w (world/open! room (random-uuid) :automatic)
                fork (:work w)]
            (try
              (doseq [sid sids]
                (systems/edit! (:ctx fork) sid #(do (dh/transact % [{:datum/id :entry :datum/text "child"}]) :ok)))
              (f room w sids @connections)
              (finally
                (case (d/fork-status fork)
                  :incomplete (let [result (settlement/resolve-partial!
                                            (d/fork-handle fork) nil
                                            (fn [_ observations]
                                              (= (zipmap sids [:included :pending]) observations)))]
                                (is (= :discarded (:status result)))
                                (is (nil? (registry/lookup (:id fork)))))
                  :open (d/discard fork)
                  nil))))))
      (finally
        (doseq [conn @connections] (dh/release conn true))
        (doseq [cfg configs] (dh/delete-database cfg))))))

(defn- fail-after-first-system
  "Interrupt the physical dispatcher after a real, guarded first advance.
   Authorization of the whole original decision has already succeeded."
  [f]
  (let [publish! stores/publish!
        landed (atom nil)]
    (with-redefs [stores/publish!
                  (fn [root changes {:keys [order]} & [opts]]
                    (let [[sid & remaining] order
                          prefix (stores/select-changes changes #{sid})
                          approved (stores/publication-plan prefix [sid])
                          result @(publish! root prefix approved (or opts {}))]
                      (when (= :landed (:status result)) (reset! landed sid))
                      (deliver (promise) (assoc result :status :incomplete :remaining (vec remaining)))))]
      (f landed))))

(deftest partial-mutation-is-recovery-not-review-or-success
  (with-world
    (fn [room w systems conns]
      (let [result (fail-after-first-system
                    (fn [landed]
                      (let [result (world/settle! w :completed)]
                        (is (some? @landed))
                        (is (= "child" (dh/q '[:find ?text . :where [_ :datum/text ?text]]
                                             @(nth conns (.indexOf systems @landed)))))
                        result)))
            fork (:work w)]
        (is (= [:recovery-required :settlement-incomplete] ((juxt :status :reason) result)))
        (is (= :incomplete (d/fork-status fork)))
        (is (= fork (registry/lookup (:id fork))) "Structural recovery root remains registered")
        (is (nil? (d/settlement fork)))
        (is (false? (@#'search/confirmed-merged? fork)) "An incomplete merge is not terminal evidence")
        (is (= :recovery-required (:status (world/settle! w :completed))))
        (let [prepared (atom 0)
              adoption (forks/adopt! fork :review {:prepare! (fn [_] (swap! prepared inc))})]
          (is (= [false ::forks/fork-not-open] ((juxt :ok? :type) adoption)))
          (is (zero? @prepared)))
        (with-redefs [world/settle! (fn [& _] (throw (ex-info "settlement unavailable" {})))]
          (let [projection (@#'program/settlement-result w {:run/id (random-uuid) :run/status :completed})]
            (is (= :recovery-required (get-in projection [:result :run/settlement-status])))))))))

(deftest preflight-refusal-leaves-an-open-reviewable-world
  (with-world
    (fn [_ w _ conns]
      ;; a refusal before any store changed permits review
      (let [merge-room d/merge-room
            result (with-redefs [d/merge-room (fn [parent fork & _]
                                                (merge-room parent fork
                                                            {:precheck #(throw (ex-info "Preflight refused" {}))}))]
                     (world/settle! w :completed))]
        (is (= :review (:status result)))
        (is (= :open (d/fork-status (:work w))))
        (is (every? #(= "parent" (dh/q '[:find ?text . :where [_ :datum/text ?text]] @%)) conns))
        (d/discard (:work w))))))

(deftest search-never-projects-partial-settlement-as-a-successful-winner
  (doseq [failure-stage [:none :run-projection :search-row :stale-success]]
    (with-world
      (fn [room w _ _]
        (let [fork (:work w) run-id (:run-id @(:meta fork))
              read-run #(store/-load-run (:store room) (store/conversation-id room) run-id)]
          (swap! (:meta fork) assoc :settlement-policy :deferred)
          (effects/install-world! (:ctx fork) [[:admit (:admit search/speculative-effects)] [:speculative]])
          (store/-store-run! (:store room) (store/conversation-id room)
                             {:run/id run-id :run/room (:id room) :run/actor :fixture
                              :run/kind :echo :run/trigger (random-uuid)
                              :run/created-at (java.util.Date.) :run/started-at (java.util.Date.)
                              :run/updated-at (java.util.Date.) :run/ended-at (java.util.Date.)
                              :run/status :completed :run/world (:id fork)
                              :run/settlement-status :deferred})
          (let [search-id (random-uuid)
                failed? (atom false)
                update! run/update-durable-settlement!
                record! run/record-search!
                member {:run/id run-id :attempt {:attempt/receipt {:attempt/run-id run-id}}
                        :world (:id fork) :review {:state (forks/state-token fork)}}
                initial (with-redefs
                         [run/update-durable-settlement!
                          (fn [r id status & more]
                            (when (and (= :run-projection failure-stage) (= :recovery-required status)
                                       (compare-and-set! failed? false true))
                              (throw (ex-info "Recovery projection unavailable" {})))
                            (apply update! r id status more))
                          run/record-search!
                          (fn [r id data]
                            (when (and (= :search-row failure-stage) (= :incomplete (:search/status data))
                                       (compare-and-set! failed? false true))
                              (throw (ex-info "Search projection unavailable" {})))
                            (record! r id data))]
                          (try (fail-after-first-system
                                (fn [landed]
                                  (let [result (search/select! room [member] {:policy :automatic :search-id search-id
                                                                              :weigh (constantly 0.0)})]
                                    (is (some? @landed))
                                    result)))
                               (catch clojure.lang.ExceptionInfo error error)))
                write-failure? (boolean (#{:run-projection :search-row} failure-stage))
                _ (is (= write-failure? @failed?))
                _ (is (= write-failure? (instance? Throwable initial)))
                _ (when (= :stale-success failure-stage)
                    ;; Reproduce a result falsely projected by the old claim-
                    ;; based proof. Canonical incomplete must override it.
                    (run/update-durable-settlement! room run-id :merged :search-selected)
                    (run/record-search! room run-id
                                        (assoc (run/search-record (read-run))
                                               :search/status :settled :search/outcome :merged)))
                merge-calls (atom 0)
                result (if (= :none failure-stage) initial
                           (with-redefs [forks/merge! (fn [& _] (swap! merge-calls inc)
                                                        (throw (ex-info "Must not repeat substrate merge" {})))]
                             (search/select! room [member] {:policy :automatic :search-id search-id})))
                row (first (:search/members result))]
            (is (zero? @merge-calls))
            (is (nil? (:search/selected result)))
            (is (= [:recovery-required :incomplete] ((juxt :search/outcome :search/status) row)))
            (is (= :recovery-required (:run/settlement-status (read-run))))
            (is (= :incomplete (d/fork-status fork)))
            (let [again (search/select! room [member] {:policy :automatic :search-id (:search/id result)})]
              (is (nil? (:search/selected again)))
              (is (= [:recovery-required :incomplete]
                     ((juxt :search/outcome :search/status) (first (:search/members again)))))
              (is (= :recovery-required (:run/settlement-status (read-run)))))
            (is (= fork (registry/lookup (:id fork))))))))))
