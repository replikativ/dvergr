(ns dvergr.room.speaker-support
  "Conformance host for the reviewed, single-message SCI example."
  (:require [dvergr.agent.run :as run]
            [dvergr.chat.agent :as agent]
            [dvergr.resource :as resource]
            [dvergr.resource.dispatch :as dispatch]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.room.sci-speaker :as sci-speaker]
            [dvergr.room.store :as store]
            [hasch.core :as hasch]
            [org.replikativ.spindel.core :as sp]))

(defn funded-turn
  "Conformance host only. One transfer per Run. A preempted exchange can
   restart its SCI activation but never replenishes the grant or step cap."
  ([room source preference allocation limit]
   (funded-turn room source preference allocation limit nil))
  ([room source preference allocation limit communication]
   (fn [{:keys [run-id] actual :room :as session}]
     (when-not (identical? room actual) (throw (ex-info "Foreign speaker room" {})))
     (let [owner (dispatch/make-dispatch-owner)
           wallet (resource/run-wallet-id run-id)
           close-program (atom nil)
           close! (fn []
                    (try (when-let [stop! @close-program] (stop!))
                         (finally
                           (try (dispatch/reconcile-dispatch-owner! owner room wallet)
                                (finally (lifecycle/close-wallet! room wallet)))
                           (when-not (= :sealed (:state (lifecycle/await-closed! room wallet 30000)))
                             (throw (ex-info "Speaker wallet has not settled" {}))))))]
       ((:check! (run/effect-owner room run-id)))
       (when-not (= :marked (store/-mark! (:store room) (hasch/uuid [::speaker run-id])))
         (throw (ex-info "Speaker Run already entered" {})))
       (try
         (resource/allocate-run! room run-id nil allocation)
         (let [scope (or (resource/model-scope room run-id)
                         (throw (ex-info "Missing dispatch grant" {})))
               payer (resource/spend-wallet room run-id)
               ordinal (atom 0)
               exchange! (fn [{:keys [cancel?] :as opts}]
                           (let [stopped? #(or (run/cancel-requested? run-id) (cancel?))]
                             (sp/with-world (:ctx room)
                               (binding [resource/*model-scope* (assoc scope :dispatch-owner owner :cancel? stopped?)]
                                 (resource/with-spend-scope (resource/spending payer [:speaker run-id (swap! ordinal inc)])
                                   (when-not (= (:wallet payer) (:wallet (resource/current-payer)))
                                     (throw (ex-info "Speaker cannot use another wallet" {})))
                                   (if (stopped?) :cancelled
                                       (agent/run-agent-turn! (:chat-ctx session) (assoc opts :cancel? stopped?))))))))
               driver (if source
                        (sci-speaker/open! session {:source source :preference preference :communication communication
                                                    :limit limit :exchange! exchange!})
                        {:exchange! exchange!})]
           (reset! close-program (:close! driver))
           (assoc driver :close! close!))
         (catch Throwable t (close!) (throw t)))))))
