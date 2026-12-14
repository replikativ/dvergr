(ns dvergr.room.sci-speaker
  "Trusted listener adapter for reviewed SCI. The host supplies one
   authorized exchange and retains all funding and provider capabilities."
  (:require [dvergr.chat.context :as chat]
            [dvergr.chat.outcome :as outcome]
            [dvergr.room.communication :as communication]
            [dvergr.room.effect :as effect]
            [dvergr.room.program :as program]
            [dvergr.room.speaker :as speaker]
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
           (reset! state (if (= :again result) {:pending (inc next)} {:terminal result}))
           result)))
     :request!
     (fn [request]
       (let [{:keys [pending] :as before} @state]
         (when-not (and pending (= [id pending] request)
                        (compare-and-set! state before {:next pending}))
           (throw (ex-info "Unadmitted speaker request" {:request request})))
         request))
     :verify
     (fn [value]
       (let [observed @state]
         (cond
           (and (or (:next observed) (:pending observed)) (= :paused value)) ::speaker/paused
           (and (contains? observed :terminal) (= value (:terminal observed))) value
           :else (throw (ex-info "Unconfirmed speaker result" {})))))}))

(defn- start! [{:keys [room run-id actor message] ctx :chat-ctx :as session}
               {:keys [source preference exchange! limit communication]} activation policy]
  ;; The listener issues one permit, then waits for a gap or termination.
  ;; The permit stream stays separate from the opt-in message projection.
  (let [trigger (:id message)
        permit (atom nil)
        results (java.util.concurrent.LinkedBlockingQueue.)
        exchange (fn [_]
                   (let [opts (or (first (swap-vals! permit (constantly nil)))
                                  (throw (ex-info "No open speaker boundary" {})))]
                     (effect/check!)
                     (exchange! opts)))
        {:keys [invoke request! verify]} (supervisor ctx trigger limit exchange)
        grant {:room (:id room) :actor actor
               :operations {:exchange {:control room :run run-id :model (:model policy)
                                       :scope [run-id activation] :revision policy
                                       :invoke invoke}
                            ;; An accepted exchange never wakes the listener on
                            ;; its own. Only the program can ask for another gap.
                            :request {:control room :run run-id
                                      :scope [run-id activation] :revision policy
                                      :invoke identity
                                      :accept! (fn [request]
                                                 (request! request)
                                                 (.add results ::speaker/request))}}}
        grant (if communication
                (update grant :operations merge (communication/sends session (:routes communication)))
                grant)
        delivered (volatile! 0)
        {:keys [world events task messages] signal :preference}
        (program/open! {:source source :messages? (boolean communication)
                        :preference (when-not (fn? preference) preference) :grant grant})]
    (try
      (sp/on-joined task #(.add results :joined))
      {:world world :policy policy
       :advance! (fn [opts]
                   ;; The listener has now applied safe-boundary attention.
                   ;; Publish the current preference before waking the program.
                   (when (fn? preference) (reset! signal (preference ctx)))
                   (when-not (compare-and-set! permit nil opts)
                     (throw (ex-info "Speaker boundary already open" {})))
                   (when messages
                     (let [inputs (if-let [included (:included session)] (included) [message])]
                       (doseq [m (subvec inputs @delivered)]
                         (sp/append! messages (communication/envelope m)))
                       (vreset! delivered (count inputs))))
                   (sp/append! events trigger)
                   (case (.take results)
                     ::speaker/request ::speaker/request
                     :joined (let [result (verify (sp/value task))]
                               (if (= :step-limit result)
                                 (throw (ex-info "Speaker step limit reached" {}))
                                 result))
                     (throw (ex-info "Speaker did not reach a boundary" {}))))}
      (catch Throwable t (effect/close! world) (throw t)))))

(defn open!
  "Open inside a trusted :open-turn! factory. The caller owns the Run,
   grant and exchange! function. A model change replaces the activation,
   never the Run counter. close! joins before the caller settles funding."
  [session {:keys [limit exchange!] :as options}]
  (when-not (and (pos-int? limit) (fn? exchange!))
    (throw (ex-info "A speaker needs a bounded exchange" {})))
  (let [activation (atom 0)
        attempts (atom 0)
        closed? (atom false)
        active (atom nil)
        driver (assoc options :exchange!
                      (fn [opts]
                        (when (> (swap! attempts inc) limit)
                          (throw (ex-info "Speaker step limit reached" {})))
                        (exchange! opts)))
        stop! (fn []
                (when-let [world (:world @active)]
                  (effect/close! world)
                  (reset! active nil)))]
    {:close! (fn [] (reset! closed? true) (stop!))
     :program!
     (fn [opts]
       (when @closed? (throw (ex-info "Closed speaker session" {})))
       (let [policy (select-keys opts [:model :provider])]
         (when-not (= policy (:policy @active)) (stop!))
         (when-not @active
           (reset! active (start! session driver (swap! activation inc) policy)))
         (let [result (try ((:advance! @active) opts)
                           (catch Throwable t
                             (stop!)
                             (throw t)))]
           (when-not (= ::speaker/request result) (stop!))
           result)))}))

(defn gap-decision!
  "One bounded hire gap. Only portable observations cross the boundary.
   No effect grants or live continuation have to survive Run recovery."
  [source room actor step]
  (let [decision (program/execute!
                  {:source source :timeout-ms nil :grant {:room room :actor actor :operations {}}}
                  [{:step step :next-step (inc step)}])]
    (cond
      (= [:request (inc step)] decision) ::speaker/request
      (= :pause decision) ::speaker/paused
      :else (throw (ex-info "Invalid bounded speaker decision" {:step step})))))
