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

(defn- start! [{:keys [room run-id actor message] ctx :chat-ctx}
               {:keys [source preference owner attempts limit]} activation policy]
  ;; The listener issues one permit, then waits for a gap or termination.
  ;; Queues are private to this activation, never stored in the SCI world.
  (let [trigger (:id message)
        permits (java.util.concurrent.LinkedBlockingQueue.)
        results (java.util.concurrent.LinkedBlockingQueue.)
        scope (or (resource/model-scope room run-id)
                  (throw (ex-info "Missing dispatch grant" {})))
        payer (resource/spend-wallet room run-id)
        exchange (fn [step]
                   (let [{:keys [cancel?] :as opts} (.take permits)
                         stopped? #(or (run/cancel-requested? run-id) (cancel?))]
                     (effect/check!)
                     (sp/with-world (:ctx room)
                       (binding [resource/*model-scope* (assoc scope :dispatch-owner owner :cancel? stopped?)]
                         (resource/with-spend-scope (resource/spending payer [:speaker run-id activation step])
                           (when-not (= (:wallet payer) (:wallet (resource/current-payer)))
                             (throw (ex-info "Speaker cannot use another wallet" {})))
                           (cond
                             (stopped?) :cancelled
                             (> (swap! attempts inc) limit) (throw (ex-info "Speaker step limit reached" {}))
                             :else (agent/run-agent-turn! ctx (assoc opts :cancel? stopped?))))))))
        {:keys [invoke verify]} (supervisor ctx trigger limit exchange)
        grant {:room (:id room) :actor actor
               :operations {:exchange {:control room :run run-id :model (:model policy)
                                       :scope [run-id activation] :revision policy
                                       :invoke invoke
                                       :accept! (fn [result]
                                                  (when (= :again result) (.add results :continue)))}}}
        {:keys [world events task]} (program/open! {:source source :preference preference :grant grant})]
    (try
      (sp/on-joined task #(.add results :joined))
      (sp/append! events trigger)
      (sp/close! events)
      {:world world :policy policy
       :advance! (fn [opts]
                   (.add permits opts)
                   (case (.poll results 60 java.util.concurrent.TimeUnit/SECONDS)
                     :continue :continue
                     :joined (let [result (verify (sp/value task))]
                               (if (= :step-limit result)
                                 (throw (ex-info "Speaker step limit reached" {}))
                                 result))
                     (throw (ex-info "Speaker did not reach a boundary" {}))))}
      (catch Throwable t (effect/close! world) (throw t)))))

(defn funded-turn
  "Conformance host only. One transfer per Run. A preempted exchange can
   restart its SCI activation but never replenishes the grant or step cap."
  [room source preference allocation limit]
  (fn [{:keys [run-id] actual :room :as session}]
    (when-not (identical? room actual) (throw (ex-info "Foreign speaker room" {})))
    (let [owner (dispatch/make-dispatch-owner)
          wallet (resource/run-wallet-id run-id)
          driver {:source source :preference preference :owner owner :attempts (atom 0) :limit limit}
          activation (atom 0)
          active (atom nil)
          stop! (fn []
                  (when-let [world (:world @active)]
                    (effect/close! world)
                    (reset! active nil)))
          close! (fn []
                   (try (stop!)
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
        {:close! close!
         :exchange!
         (fn [opts]
           (let [policy (select-keys opts [:model :provider])]
             (when-not (= policy (:policy @active)) (stop!))
             (when-not @active
               (reset! active (start! session driver (swap! activation inc) policy)))
             (let [result (try ((:advance! @active) opts)
                               (catch Throwable t
                                 ;; The listener must not reuse this context
                                 ;; while an interrupted worker still runs.
                                 (stop!)
                                 (throw t)))]
               (when-not (= :continue result) (stop!))
               result)))}
        (catch Throwable t (close!) (throw t))))))
