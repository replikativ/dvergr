(ns dvergr.room.communication
  "Host wiring for reviewed SCI programs on the existing participant bus.
   Routes are fixed by the installer and never enter the interpreter."
  (:require [dvergr.discourse :as d]
            [dvergr.effects :as effects]
            [dvergr.room.effect :as effect]
            [dvergr.room.program :as program]
            [dvergr.runtime.host :as host]
            [org.replikativ.spindel.core :as sp]))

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
              (let [out (if local?
                          (d/reply actor to text message (when run-id {:run-id run-id}))
                          (d/message actor to text))]
                (:id (d/post! target out))))}])))

(defn- handle! [p msg source routes]
  (let [room (:room p)
        actor (:id p)
        event (envelope msg)
        result (program/execute!
                {:source source :timeout-ms nil
                 :grant {:room (:id room) :actor actor
                         :operations (sends {:room room :actor actor :message msg} routes)}}
                [event])]
    (when (some? result)
      (when-not (and (map? result) (= #{:reply} (set (keys result))) (string? (:reply result)))
        (throw (ex-info "Expected nil or a text reply" {})))
      ;; Let the participant pipeline construct and settle the actual reply.
      {:to (:from msg) :content (:reply result)})))

(defn join!
  "Join a reviewed program to one room. The native inbox serializes
   deliveries. Each accepted message gets one finite task in a fresh world.
   A fork must install its own routes. Leave via discourse/leave."
  [room {:keys [id source routes receive-from]}]
  (host/refuse-in-body! "Join room program" {})
  (when-not (and (keyword? id) (not (effects/full-reach? id))
                 (string? source) (or (nil? routes) (map? routes))
                 (or (nil? receive-from) (and (set? receive-from) (every? keyword? receive-from))))
    (throw (ex-info "Invalid room program participant" {})))
  (doseq [[alias destination] routes] (route room id alias destination))
  (d/with-room-lock room
    (when (contains? @(:participants room) id)
      (throw (ex-info "Participant already joined" {:id id})))
    (d/join room
            (d/participant
             {:id id
              :on-message
              (fn [p msg]
                (when (and (instance? dvergr.discourse.Message msg)
                           (not= id (:from msg))
                           (or (nil? receive-from) (contains? receive-from (:from msg))))
                  (sp/task (host/cancellable (handle! p msg source routes)))))}))))
