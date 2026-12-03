(ns dvergr.orchestration.stats
  "Per-agent aggregate statistics: spend, last-active, 1-line LLM status summary.

   Queries the datahike ledger for cost and last-active timestamp; calls
   cheap-llm-call to generate a one-sentence status summary from the agent's
   most recent assistant message.

   All values are cached with short TTLs to avoid DB/LLM pressure on every
   render:
     cost / last-active — refreshed every 30 s
     summary            — refreshed every 5 min (LLM call, async)

   Usage:
     (stats/get-stats :huginn)      ; => {:cost-dollars 0.027
                                    ;      :last-active #inst \"2026-02-22T...\"
                                    ;      :last-active-str \"5m ago\"
                                    ;      :summary \"Sweep stored 1 signal...\"}
     (stats/refresh-all!)           ; force-refresh all agents"
  (:require [datahike.api :as dh]
            [dvergr.runtime.control :as control]
            [dvergr.runtime.host :as host]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.tools.llm-call :as llm]
            [dvergr.model.registry :as model-registry]
            [dvergr.actors :as actors]
            [dvergr.room.registry :as rreg]
            [dvergr.agent.room-context :as room-context]
            [clojure.string :as str]
            [taoensso.telemere :as tel])
  (:import [java.util.concurrent TimeUnit]
           [java.util.concurrent.locks ReentrantReadWriteLock]))

;; ============================================================================
;; State
;; ============================================================================

;; RF5 S4: stats no longer hold a single chat-db conn — cost lives per-room and
;; queries fan out over the registry.

;; The per-agent stats cache is a host registry (one daemon per process,
;; Q12): stats are host reads over the room stores, so nothing of them lives
;; in a world's state (O2/H1).
(defonce ^:private cache (atom {}))

;; A standalone forced refresh can still be reading when a daemon starts.
;; Keep its read lock through those queries and take the write lock before
;; releasing stores, regardless of which control plane is current.
(defonce ^:private ^ReentrantReadWriteLock standalone-refresh-lock
  (ReentrantReadWriteLock. true))

(defn- cache-get [agent-id]
  (get @cache agent-id))

(defn- cache-update! [agent-id f & args]
  (swap! cache (fn [m] (assoc m agent-id (apply f (get m agent-id) args)))))

(defn clear-cache!
  "Drop every cached stat (tests, daemon restart)."
  []
  (reset! cache {})
  nil)

(def ^:private cost-ttl-ms    (* 30 1000))   ; 30 s
(def ^:private summary-ttl-ms (* 300 1000))  ; 5 min

;; ============================================================================
;; Helpers
;; ============================================================================

(defn- age-str
  "Human-readable age of a java.util.Date: '5m ago', '2h ago', '3d ago'."
  [^java.util.Date ts]
  (when ts
    (let [ms (- (System/currentTimeMillis) (.getTime ts))]
      (cond
        (< ms 60000)    "just now"
        (< ms 3600000)  (format "%dm ago"  (long (/ ms 60000)))
        (< ms 86400000) (format "%dh ago"  (long (/ ms 3600000)))
        :else           (format "%dd ago"  (long (/ ms 86400000)))))))

;; ============================================================================
;; Datahike Queries
;; ============================================================================

;; RF5 S4: the cost ledger lives in each ROOM's own msgs store now (not the
;; legacy chat-db). Per-agent stats are therefore a FAN-OUT over every room's
;; store. An agent's working chat in a room has a stable id derived from the
;; (room, agent) pair (`room-context/stable-chat-id`), so the fan-out matches
;; that exact chat: matching the "<agent>-<room>" title by prefix would count
;; `:variant`'s spend as `:var`'s. The rooms come from the host registry.

(defn- agent-chats
  "`[db chat-id]` of `agent-id`'s working chat in every registered room's own
   store (deref'd)."
  [agent-id]
  (->> (rreg/list-rooms)
       (keep (fn [room]
               (when-let [conn (some-> room :store :conn)]
                 [@conn (room-context/stable-chat-id (:id room) agent-id)])))
       vec))

(defn- query-cost-db
  "Spend (dollars) of chat `chat-id` in one room DB, or nil when the query
   FAILS — unknown is not zero (a fabricated 0.0 reads as \"free\" on the
   dashboard; nil renders as an em-dash via fmt-cost, same contract as
   rooms/stats)."
  [db chat-id]
  (try
    (let [res (dh/q '[:find (sum ?cost) :with ?e :in $ ?cid
                      :where [?c :chat/id ?cid] [?e :ledger/context ?c]
                      [?e :ledger/cost-microdollars ?cost]]
                    db chat-id)]
      (/ (double (or (ffirst res) 0)) 1000000.0))
    (catch Exception e
      (tel/log! {:level :warn :id ::cost-query-failed
                 :data {:chat-id chat-id :error (.getMessage e)}})
      nil)))

(defn- query-cost
  "Total spend (dollars) of `agent-id`'s chats, summed over all rooms whose
   query succeeded; nil when EVERY room errored (unknown ≠ 0)."
  [agent-id]
  (let [costs (keep (fn [[db cid]] (query-cost-db db cid)) (agent-chats agent-id))]
    (when (seq costs) (reduce + 0.0 costs))))

(defn- query-last-active-db [db chat-id]
  (try
    (ffirst (dh/q '[:find (max ?ts) :in $ ?cid
                    :where [?c :chat/id ?cid] [?e :ledger/context ?c]
                    [?e :ledger/timestamp ?ts]]
                  db chat-id))
    (catch Exception _ nil)))

(defn- query-last-active
  "Most recent ledger timestamp of `agent-id`'s chats across all rooms."
  [agent-id]
  (->> (agent-chats agent-id)
       (keep (fn [[db cid]] (query-last-active-db db cid)))
       (sort #(compare %2 %1))
       first))

(defn- query-recent-content-db [db chat-id]
  (try
    (seq (dh/q '[:find ?content ?ts :in $ ?cid
                 :where [?c :chat/id ?cid]
                 [?m :message/chat ?c] [?m :message/role :assistant]
                 [?m :message/content ?content] [?m :message/created-at ?ts]]
               db chat-id))
    (catch Exception _ nil)))

(defn- query-recent-content
  "Most recent assistant message body (≤800 chars) for `agent-id` across rooms."
  [agent-id]
  (let [rows (mapcat (fn [[db cid]] (or (query-recent-content-db db cid) [])) (agent-chats agent-id))]
    (when (seq rows)
      (let [content (first (first (sort-by second #(compare %2 %1) rows)))]
        (when (seq content)
          (subs content 0 (min 800 (count content))))))))

;; ============================================================================
;; Refresh Logic
;; ============================================================================

(defn- refresh-cost!
  "Synchronously update cost and last-active for agent-id in the cache."
  [agent-id]
  (try
    (let [cost    (query-cost agent-id)
          last-at (query-last-active agent-id)]
      (cache-update! agent-id (fnil merge {})
                     {:cost-dollars        cost
                      :last-active         last-at
                      :last-active-str     (age-str last-at)
                      :cost-refreshed-at   (System/currentTimeMillis)}))
    (catch Exception e
      (tel/log! {:level :warn :id :stats/cost-error
                 :data {:agent-id agent-id :error (.getMessage e)}}
                "Stats cost refresh failed"))))

(defn- start-refresh! [{:keys [world stats-refreshes]} start!]
  ;; Shutdown fences admission under this lock before it snapshots the tasks.
  (locking stats-refreshes
    (when-not (:stopping? @stats-refreshes)
      (let [task (binding [spindel/*world* world] (start!))]
        (swap! stats-refreshes update :tasks conj task)
        (spindel/on-joined task #(swap! stats-refreshes update :tasks disj task))
        task))))

(defn- stop-control-refreshes!
  [timeout-ms]
  (if-let [refreshes (:stats-refreshes (control/current))]
    (let [deadline (+ (System/nanoTime) (* 1000000 (long timeout-ms)))
          tasks (locking refreshes (:tasks (swap! refreshes assoc :stopping? true)))]
      (doseq [task tasks]
        (try (spindel/cancel-task! task) (catch Throwable _ nil)))
      (every? (fn [task]
                (let [remaining (max 0 (quot (- deadline (System/nanoTime)) 1000000))]
                  (true? (spindel/await-joined task remaining false))))
              tasks))
    true))

(defn with-refreshes-drained!
  "Run `f` after joining standalone and control-world stats refreshes.
   `remaining-ms` supplies the remaining shutdown budget. Returns
   `::running` when a refresh outlives that budget. The write lock blocks
   standalone admission until teardown returns, including when no control
   plane was created."
  [remaining-ms f]
  (let [lock (.writeLock standalone-refresh-lock)]
    (if (and (stop-control-refreshes! (remaining-ms))
             (.tryLock lock (long (remaining-ms)) TimeUnit/MILLISECONDS))
      (try (f) (finally (.unlock lock)))
      ::running)))

(defn- refresh-async!
  "Run `(f)` as host work of a task in the daemon's control world (O1, Q5):
   store teardown joins it; a model stream it reads has its stall bound (K5).
   Without a running daemon nothing is refreshed in the background (the
   cached stats are served)."
  [control f]
  (when control
    (try (start-refresh! control #(spindel/task (host/stall-bounded (f))))
         ;; a stopping daemon's world refuses new work
         (catch Throwable _ nil)))
  nil)

(defn- refresh-summary!
  "Update the LLM status summary for agent-id."
  [agent-id]
  (do
    (try
      (do
        (when-let [content (query-recent-content agent-id)]
          (let [summary-model (or (model-registry/get-default :summary-model)
                                  "accounts/fireworks/models/llama-v3p2-3b-instruct")
                result (llm/cheap-llm-call
                        (str "Summarize in ONE concise sentence (max 15 words) "
                             "what this AI agent accomplished in its most recent activity:")
                        content
                         ;; 200 tokens needed — Fireworks models use internal thinking tokens
                        {:max-tokens 200 :model summary-model})
                summary (str/trim (or (:text result) ""))]
            (when (and (not (:error result)) (seq summary))
              (cache-update! agent-id (fnil assoc {})
                             :summary              summary
                             :summary-refreshed-at (System/currentTimeMillis))))))
      (catch Exception e
        (tel/log! {:level :warn :id :stats/summary-error
                   :data {:agent-id agent-id :error (.getMessage e)}}
                  "Stats summary refresh failed")))))

;; ============================================================================
;; Public API
;; ============================================================================

(defn get-stats
  "Return cached stats for agent-id, triggering async refreshes when stale.
   Views that only show spend and last active can pass {:summary? false}
   to skip scheduling an LLM summary.

   The cache is a host registry: no world needs to be bound."
  ([agent-id] (get-stats agent-id {:summary? true}))
  ([agent-id {:keys [summary?]}]
   (let [control (control/current)
         cached (cache-get agent-id)
         now (System/currentTimeMillis)
         cost-stale? (> (- now (or (:cost-refreshed-at cached) 0)) cost-ttl-ms)]
     (when cost-stale?
       (refresh-async! control #(refresh-cost! agent-id)))
     (when (and summary?
                (or (nil? (:summary cached))
                    (> (- now (or (:summary-refreshed-at cached) 0)) summary-ttl-ms)))
       (refresh-async! control #(refresh-summary! agent-id)))
     (or cached {:cost-dollars nil :last-active nil :last-active-str nil :summary nil}))))

(defn refresh-all!
  "Force-refresh stats for all registered agents. Blocks for cost queries
   and starts LLM summaries in the background. Skips work during teardown."
  []
  (let [lock (.readLock standalone-refresh-lock)]
    (when (and (not (.isWriteLockedByCurrentThread standalone-refresh-lock))
               (.tryLock lock 0 TimeUnit/MILLISECONDS))
      ;; Decide whether this is standalone with admission held. Once a
      ;; control plane exists, its task admission covers subsequent reads.
      (when-let [control (try
                           (or (control/current)
                               (doseq [agent-id (actors/online-ids)]
                                 (refresh-cost! agent-id)))
                           (finally (.unlock lock)))]
        (doseq [agent-id (actors/online-ids)]
          (when-let [task (start-refresh! control #(spindel/task (host/uninterrupted (refresh-cost! agent-id))))]
            (spindel/await-joined task))
          (refresh-async! control #(refresh-summary! agent-id)))))))
