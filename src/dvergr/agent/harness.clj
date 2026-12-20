(ns dvergr.agent.harness
  "Host operations on a hired Run after execution. A product decides what
   to publish and which held work to abandon. Never accept a caller-supplied
   world or wallet as evidence of ownership."
  (:require [dvergr.agent.run :as run]
            [dvergr.resource :as resource]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.resource.statement :as statement]
            [dvergr.room.operation :as operation]
            [dvergr.room.registry :as registry]
            [dvergr.rooms.forks :as forks]
            [org.replikativ.spindel.core :as sp]))

(defn receipt
  "Read an idempotent hire by operation ID, including the original Run's
   financial statement. A resume has its own wallet and is named separately.
   May be incomplete while execution is in progress.
   Does not resume work, publish answers or return raw operation results."
  [room operation-id]
  (when-let [{:keys [run resumed-as kind]} (operation/status room operation-id)]
    (when (and (= :run/hire kind) run)
      (when-let [record (run/run room run)]
        (let [{:keys [totals granted drawn returned]} (statement/statement room run)]
          (cond-> {:run run :execution-status (:run/status record)
                   :settlement-status (:run/settlement-status record)
                   :settled? (some? (lifecycle/wallet-seal room (resource/run-wallet-id run)))}
            resumed-as (assoc :resumed-as resumed-as)
            totals (assoc :charged (:charged totals)
                          :accounting (assoc (select-keys totals [:calls :refused :settled :charged-list
                                                                  :forfeited :outstanding :unpaid])
                                             :granted granted :drawn drawn :returned returned))
            (some #(pos? (get totals % 0)) [:forfeited :outstanding :unpaid])
            (assoc :usage-incomplete? true)))))))

(defn abandon-automatic!
  "Explicitly discard a joined automatic hire held for review, including a
   waiting Run. Never dispose of a requested review, deferred publication,
   live work or uncertain settlement. A repeated discard is harmless."
  [room id]
  (let [r (run/run room id)]
    (when-not (and r (= (:id room) (:run/room r))
                   (= :automatic (:run/settlement-policy r))
                   (#{:completed :waiting} (:run/status r))
                   (#{:review :discarded} (:run/settlement-status r)))
      (throw (ex-info "No releasable automatic Run in this room" {:type ::not-held :run/id id})))
    (when (= :review (:run/settlement-status r))
      (let [held (registry/lookup (:run/world r))]
        (when-not (and held (= id (:run-id @(:meta held))))
          (throw (ex-info "Missing held Run world" {:type ::missing-world :run/id id})))
        (when-not (:ok? (sp/with-world (:ctx room) (forks/discard! held)))
          (throw (ex-info "Run discard did not settle" {:type ::unsettled :run/id id})))))
    :discarded))
