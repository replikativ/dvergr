(ns dvergr.room.communication
  "Host wiring for reviewed SCI programs on the existing participant bus.
   Routes are fixed by the installer and never enter the interpreter."
  (:require [dvergr.discourse :as d]
            [dvergr.effects :as effects]
            [dvergr.room.effect :as effect]
            [dvergr.room.program :as program]
            [dvergr.room.resident :as resident]
            [dvergr.runtime.host :as host]
            [org.replikativ.spindel.core :as sp]
            [replikativ.logging :as log]))

(defn envelope
  "Expose conversation data only. In particular, no caller metadata,
   provenance, delivery obligations or native Room references."
  [{:keys [id from to content ts in-reply-to thread-root-id]}]
  (when-not (and (uuid? id) (keyword? from) (or (nil? to) (keyword? to))
                 (string? content) (integer? ts)
                 (or (nil? in-reply-to) (uuid? in-reply-to))
                 (or (nil? thread-root-id) (uuid? thread-root-id)))
    (throw (ex-info "Expected a conversational message" {})))
  {:id id :from from :to to :content content :ts ts
   :in-reply-to in-reply-to :thread-root-id thread-root-id})

(defn- route [origin actor alias destination]
  (let [{:keys [room to]} (if (keyword? destination)
                            {:room origin :to destination}
                            destination)]
    (when-not (and (keyword? alias) (keyword? to) (:bus room)
                   (or (keyword? destination)
                       (and (map? destination) (= #{:room :to} (set (keys destination)))))
                   (not (and (= (:incarnation origin) (:incarnation room)) (= actor to))))
      (throw (ex-info "Invalid room route" {:alias alias})))
    [room to]))

(defn sends
  "One named effect per authorized address. Cross-room routes start a new
   thread under the same actor identity. No implicit return path."
  [{:keys [room actor message run-id]} routes]
  (into {}
        (for [[alias dest] routes
              :let [[target to] (route room actor alias dest)
                    local? (= (:incarnation target) (:incarnation room))]
              ;; The listener alone can settle the original reply obligation.
              :when (not (and run-id local? (= to (:from message))))]
          [[:room/send alias]
           {:control room :post-room target :run run-id
            :scope [(:id message) (:incarnation target) actor to]
            :invoke
            (fn [text]
              (when-not (string? text)
                (throw (ex-info "A room send requires text" {})))
              (effect/check!)
              (let [parent (or message (effect/current-input))
                    out (if local?
                          (d/reply actor to text parent (when run-id {:run-id run-id}))
                          (d/message actor to text))]
                (:id (d/post! target out))))}])))

(defn- handle! [p msg {:keys [source routes timeout-ms]}]
  (let [room (:room p)
        actor (:id p)
        event (envelope msg)]
    (program/execute!
     (cond-> {:source source
              :grant {:room (:id room) :actor actor
                      :operations (sends {:room room :actor actor :message msg} routes)}}
       timeout-ms (assoc :timeout-ms timeout-ms))
     [event])))

(defn- validate-reply! [result]
  (when-not (or (nil? result)
                (and (map? result) (= #{:reply} (set (keys result))) (string? (:reply result))))
    (throw (ex-info "Expected nil or a text reply" {}))))

(defn- reply [msg result]
  (validate-reply! result)
  (when (some? result)
    {:to (:from msg) :content (:reply result)}))

(defn- failed
  "The answer to `msg` when the program failed on it: logged, then a failure
   reply to the sender. A failure reply that itself fails is only logged."
  [id msg t]
  (log/error ::handler-failed "Room program failed on a message"
             {:participant id :message-id (:id msg) :from (:from msg)
              :data (ex-data t) :error t})
  (when-not (d/handler-failure? msg)
    (d/handler-failure id msg t)))

(defn- join-program! [room {:keys [id routes receive-from continuous? operations] :as opts} ready]
  (let [p (d/participant
           {:id id
            :on-message
            (fn [p msg]
              (when (and (instance? dvergr.discourse.Message msg)
                         (not= id (:from msg))
                         (or (nil? receive-from) (contains? receive-from (:from msg))))
                (sp/task
                 (try
                   (reply msg (host/cancellable
                               (if continuous?
                                 (let [r @ready]
                                   (resident/await-ready! r)
                                   (resident/step! r (envelope msg)))
                                 (handle! p msg opts))))
                   (catch Throwable t
                     (if (d/spin-cancellation? t)
                       (throw t)
                       (failed id msg t)))))))})
        open! (fn []
                (let [grant {:room (:id room) :actor id
                             :operations (merge operations (sends {:room room :actor id} routes))}
                      settings (select-keys opts [:source :initial :storage :preference :revision :timeout-ms])
                      r (try (resident/open! (assoc settings :grant grant :validate-result! validate-reply!))
                             (catch Throwable t (deliver ready t) (throw t)))]
                  (deliver ready r)
                  #(resident/close! r)))]
    (d/join room (cond-> p continuous? (assoc ::d/open! open!)))))

(defn join!
  "Join reviewed SCI to the native inbox. With :continuous? true the
   returned :resident spans the participant lifetime. Commit once per
   input with room/commit, yielding nil or {:reply text}. Finite handlers
   return their reply directly; their result wait is bounded by
   :timeout-ms (default `program/execute!`'s). When a step fails the sender
   gets a failure reply (`dvergr.discourse/handler-failure`) naming the
   input; a failure reply that fails is not answered. A fork must install
   its own grants."
  [room {:keys [id source routes receive-from continuous? operations] :as opts}]
  (host/refuse-in-body! "Join room program" {})
  (when-not (and (keyword? id) (not (effects/full-reach? id))
                 (string? source) (or (nil? routes) (map? routes))
                 (or (nil? continuous?) (boolean? continuous?))
                 (or continuous? (not-any? #(contains? opts %) [:initial :storage :preference :revision]))
                 (or (nil? (:timeout-ms opts)) (pos-int? (:timeout-ms opts)))
                 (or (nil? operations) (and continuous? (map? operations) (every? keyword? (keys operations))))
                 (or (nil? receive-from) (and (set? receive-from) (every? keyword? receive-from))))
    (throw (ex-info "Invalid room program participant" {})))
  (doseq [[alias destination] routes] (route room id alias destination))
  (let [ready (promise)
        joined (d/with-room-lock room
                 (when (contains? @(:participants room) id)
                   (throw (ex-info "Participant already joined" {:id id})))
                 (join-program! room opts ready))]
    (if continuous?
      (let [withdraw (sp/on-joined (:process joined) #(deliver ready nil))]
        (try
          (if-let [r @ready]
            (if (instance? Throwable r) (throw r) (assoc joined :resident r))
            (throw (ex-info "Resident failed to start" {:id id})))
          (catch Throwable t
            (d/leave room id (:participant/incarnation joined))
            (throw t))
          (finally (withdraw))))
      joined)))
