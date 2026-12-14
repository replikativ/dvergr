(ns dvergr.room.speaker-support
  "Conformance host for the reviewed, single-message SCI example."
  (:require [dvergr.agent.run :as run]
            [dvergr.chat.agent :as agent]
            [dvergr.chat.context :as chat]
            [dvergr.chat.outcome :as outcome]
            [dvergr.discourse.llm :as llm]
            [dvergr.resource :as resource]
            [dvergr.resource.dispatch :as dispatch]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.room.effect :as effect]
            [dvergr.room.program :as program]
            [dvergr.room.store :as store]
            [hasch.core :as hasch]
            [org.replikativ.spindel.core :as sp]))

(defn supervisor
  "Only the host opens the next step. Once the world has joined, check
   its return against the last actual exchange before releasing a reply."
  [ctx id limit exchange]
  (let [state (atom {:next 0})]
    {:invoke
     (fn [request]
       (let [{:keys [next] :as before} @state]
         (when-not (and next (= [id next] request)
                        (compare-and-set! state before :busy))
           (throw (ex-info "Unadmitted speaker step" {:request request})))
         (let [result (cond
                        (chat/budget-exceeded? ctx) :budget-exhausted
                        (>= next limit) :step-limit
                        :else (let [result (exchange next)]
                                (case (outcome/disposition result)
                                  :readmit :again
                                  :invalid :error
                                  result)))]
           (reset! state (if (= :again result) {:next (inc next)} {:terminal result}))
           result)))
     :verify
     (fn [value]
       (let [observed @state]
         (cond
           (and (:next observed) (= :paused value)) ::llm/paused
           (and (contains? observed :terminal) (= value (:terminal observed))) value
           :else (throw (ex-info "Unconfirmed speaker result" {})))))}))

(defn funded-turn
  "Test supervisor for one listener Run. The fixture grants dispatch units
   from the room exactly once. Never install this policy on a public inbox."
  [room source preference units limit]
  (fn [ctx {:keys [run-id model cancel?] :as opts}]
    (let [owner (dispatch/make-dispatch-owner)
          wallet (resource/run-wallet-id run-id)
          {:run/keys [actor trigger]} (run/run room run-id)]
      ((:check! (run/effect-owner room run-id)))
      (when-not (= :marked (store/-mark! (:store room) (hasch/uuid [::speaker run-id])))
        (throw (ex-info "Speaker Run already entered" {})))
      (try
        (resource/allocate-run! room run-id nil {resource/model-dispatches units})
        (let [scope (or (resource/model-scope room run-id)
                        (throw (ex-info "Missing dispatch grant" {})))
              stopped? #(or (run/cancel-requested? run-id) (cancel?))
              exchange (fn [step]
                         (effect/check!)
                         ;; Late provider usage belongs to the listener even
                         ;; when the dedicated SCI world is being released.
                         (sp/with-world (:ctx room)
                           (binding [resource/*spend-wallet* nil
                                     resource/*model-scope* (assoc scope :dispatch-owner owner :cancel? stopped?)]
                             (if (stopped?)
                               :cancelled
                               (agent/run-agent-turn! ctx (assoc opts :turn-number step :cancel? stopped?))))))
              {:keys [invoke verify]} (supervisor ctx trigger limit exchange)
              grant {:room (:id room) :actor actor
                     :operations {:exchange {:control room :run run-id :model model :invoke invoke}}}]
          (let [result (verify (program/execute! {:source source :preference preference :grant grant} [trigger]))]
            (if (= :step-limit result)
              (throw (ex-info "Speaker step limit reached" {}))
              result)))
        (finally
          (try (dispatch/reconcile-dispatch-owner! owner room wallet)
               (finally (lifecycle/close-wallet! room wallet)))
          (when-not (= :sealed (:state (lifecycle/await-closed! room wallet 30000)))
            (throw (ex-info "Speaker wallet has not settled" {}))))))))
