(ns dvergr.rooms.history
  "Durable, typed history of a canonical daemon merge. Only messages cross
   this boundary. Events, listeners and participant state are transient."
  (:require [dvergr.portable :as portable]
            [dvergr.room.store :as store]
            [dvergr.runtime.bus :as bus]
            [dvergr.substrate.load :as load]))

(defn- validate! [m]
  (when-not (and (store/message-shape? m) (uuid? (:id m))
                 (or (nil? (:ts m)) (integer? (:ts m))))
    (throw (ex-info "Invalid history envelope" {:type ::invalid})))
  (store/validate-message-metadata! (:metadata m))
  (bus/recipients m)
  (store/normalize-message-thread m))

(defn capture [parent fork-id entries]
  (when-let [messages (seq (filter store/message-shape? entries))]
    (portable/value!
     {:version 1 :conversation (store/conversation-id parent) :fork fork-id
      :entries (mapv (fn [m] [(record? m) (validate! (into {} m))]) messages)}
     ::invalid)))

(defn replay!
  "Import the landed suffix as history. The bus deduplicates by durable
   message id, including after a lost acknowledgment halfway through."
  [parent fork-id {:keys [version conversation fork entries] :as payload}]
  (when-not (and (:store parent) (= 1 version) (= fork-id fork)
                 (= conversation (store/conversation-id parent))
                 (vector? entries) (seq entries) (portable/data-value? payload))
    (throw (ex-info "Invalid or misdirected fork history" {:type ::invalid})))
  (let [message (load/resolve! 'dvergr.discourse/map->Message)]
    (bus/append-log! (:bus parent)
                     (mapv (fn [[typed? envelope :as entry]]
                             (when-not (and (vector? entry) (= 2 (count entry)) (boolean? typed?))
                               (throw (ex-info "Invalid history entry" {:type ::invalid})))
                             (let [m (validate! envelope)]
                               (if typed? (message m) m)))
                           entries))))
