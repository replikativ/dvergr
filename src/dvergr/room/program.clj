(ns dvergr.room.program
  "Spindel streams for reviewed SCI source. This is a trusted host API,
   not the sandbox for untrusted agent code."
  (:require [dvergr.room.effect :as effect]
            [dvergr.runtime.host :as host]
            [org.replikativ.spindel.core :as sp]
            [org.replikativ.spindel.incremental.interval :as iv]
            [org.replikativ.spindel.savepoint :as sv]
            [org.replikativ.spindel.sci :as ssci]
            [sci.core :as sci]))

(sp/defeffect perform [[op value] _]
  (effect/operation op value))

(sp/defeffect send-message [[alias text] _]
  (effect/operation [:room/send alias] text))

(sp/defeffect checkpoint [[site id value] _]
  (sv/publish-op site value [site id]))

(def ^:private standard-effects
  {'room/perform 'dvergr.room.program/perform
   'room/send 'dvergr.room.program/send-message
   'room/checkpoint 'dvergr.room.program/checkpoint})

(defn prepare
  "Prepare in a caller-owned world without installing grants or running source.
   :effects replaces the standard SCI names. Call :start under the intended
   dynamic bindings. The caller owns the world even on failure."
  [world {:keys [source preference effects messages?] :or {effects standard-effects}}]
  (sp/with-world world
    (let [events (sp/stream)
          messages (when messages? (sp/stream))
          signal (sp/signal preference)
          ctx (ssci/install!
               (sci/init {:runtime-mode :forkable
                          :bindings (cond-> {'inbox (sp/position events)
                                             'preference signal 'latest iv/get-new}
                                      messages (assoc 'messages (sp/position messages)))})
               {:effects effects})]
      (cond-> {:events events :preference signal :start #(ssci/eval-string world ctx source)}
        messages (assoc :messages messages)))))

(defn open!
  "Install :grant using effect/install! before starting the program in a
   dedicated world. Hand the result to delivery or call effect/close! on
   its :world when done. Source must evaluate to a Spindel task."
  [{:keys [grant] :as opts}]
  (host/refuse-in-body! "Open room program" {})
  (let [world (sp/world)]
    (try
      (let [{:keys [start] :as prepared} (prepare world opts)]
        (effect/install! world grant)
        (sp/with-world world
          (let [task (start)]
            ;; The public join operation accepts only tasks. Withdraw the
            ;; callback immediately without waiting for the stream to end.
            (let [withdraw (sp/on-joined task (fn []))]
              (withdraw))
            (assoc (dissoc prepared :start) :world world :task task))))
      (catch Throwable e
        (effect/close! world)
        (throw e)))))

(defn execute!
  "Feed finite inputs, close the inbox and wait for the result. :timeout-ms
   bounds the result wait only. Always join owned work before returning."
  [{:keys [timeout-ms] :or {timeout-ms 120000} :as opts} inputs]
  (let [{:keys [world events task]} (open! opts)
        timeout (Object.)]
    (try
      (doseq [input inputs] (sp/append! events input))
      (sp/close! events)
      (let [result (sp/value task timeout-ms timeout)]
        (when (identical? timeout result)
          (throw (ex-info "Room timed out" {:type ::timeout})))
        result)
      (finally (effect/close! world)))))
