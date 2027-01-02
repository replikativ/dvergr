(ns dvergr.chat.persist
  "One durability policy for message persistence.

   Before this, the two persist paths disagreed on failure: the chat-ctx path
   (`context/add-message!`) transacted UNGUARDED — a bad transact threw into the
   turn — while the room-store path (`store.datahike/-store-message!`) caught the
   throwable and SILENTLY log-dropped it (message loss, no surfacing, no retry),
   with which path ran selected by a `:durable?` boolean set elsewhere.

   `persist-tx!` handles standalone writes and fallback: attempt → retry once (transient
   lock/contention, e.g. a write-lock held for a moment) → on a second failure
   surface LOUDLY at :error and dead-letter the payload. It never throws and
   never silently drops."
  (:require [datahike.api :as d]
            [replikativ.logging :as log]))

(def ^:private dead-letter-cap
  "Bound the in-memory dead-letter buffer so a persistent failure can't grow it
   without limit."
  256)

;; Messages that failed to persist even after a retry — kept for post-mortem and
;; manual recovery (inspect/replay via the REPL). Bounded ring; every add is also
;; surfaced at :error.
(defonce dead-letters (atom []))

(defn persist-tx-result!
  "Apply the shared retry/dead-letter policy, returning the Datahike report on
   success and false after terminal failure."
  ([conn tx-data] (persist-tx-result! conn tx-data {}))
  ([conn tx-data {:keys [op room-id msg-id tx-meta] :as ctx}]
   (letfn [(attempt []
             (d/transact conn
                         (if tx-meta
                           {:tx-data tx-data :tx-meta tx-meta}
                           tx-data)))]
     (try
       (attempt)
       (catch Throwable t1
         (log/warn :persist/retry "message persist failed — retrying once" {:op op :room-id room-id :msg-id msg-id :error (.getMessage t1)})
         (try
           (attempt)
           (catch Throwable t2
             (swap! dead-letters
                    (fn [dl] (vec (take-last dead-letter-cap
                                             (conj dl {:ctx ctx
                                                       :error (.getMessage t2)
                                                       :tx-data tx-data})))))
             (log/error :persist/dead-letter "message persist failed twice — DEAD-LETTERED (message not durable)" {:op op :room-id room-id :msg-id msg-id
                                                                                                                   :error (.getMessage t2)
                                                                                                                   :dead-letter-count (count @dead-letters)})
             false)))))))

(defn persist-tx!
  "Transact under the shared retry/dead-letter policy. Never throws; returns
   true on success and false after terminal failure."
  ([conn tx-data] (persist-tx! conn tx-data {}))
  ([conn tx-data ctx]
   (boolean (persist-tx-result! conn tx-data ctx))))

(defn- insert-private [db messages]
  ;; A :message/id upsert alone would append a second set of anonymous
  ;; :tool-use components after a lost acknowledgement.
  (if (d/entity db [:message/id (:message/id (first messages))]) [] messages))

(defn private-messages!
  "Retry the same private append, including any nested tool components."
  [conn messages]
  (persist-tx! conn (if (some :message/tool-uses messages)
                      [[:db.fn/call insert-private messages]]
                      messages)
               {:op (if (next messages) :add-messages :add-message)
                :msg-id (:message/id (peek messages))}))

(defn try-with-messages!
  "Try one private turn write. All message IDs are fresh, so finding
   the first after an exception acknowledges the whole transaction.
   Otherwise the caller must submit the evidence independently and
   use the usual message retry policy."
  [conn evidence messages]
  (try
    (d/transact conn (into [evidence] messages))
    true
    (catch Exception error
      (log/warn :persist/turn-write "Checking a failed turn write"
                {:exception (.getName (class error))})
      (some? (d/entity @conn [:message/id (:message/id (first messages))])))))
