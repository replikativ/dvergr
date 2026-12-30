(ns dvergr.system.mail
  "Attach a briefkasten mailbox to a room's world as a yggdrasil
   datahike system, so the room's sandbox reads it (fork-aware) via the mounted
   `dvergr.mail/*inbox*`. A forked agent's triage runs on a CoW copy — the real
   inbox is untouched until merged.

   IMAP sync stays daemon-side (`sync!`); sending is NOT implemented (briefkasten
   has no SMTP — a postal-based send can come later). briefkasten + clojure-mail
   are OPTIONAL deps (the :cli/:dev/:test aliases), so everything here is lazy via
   resolved at runtime — this namespace loads fine without them."
  (:require [clojure.java.io :as io]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.runtime.control :as control]
            [dvergr.runtime.host :as host]
            [dvergr.substrate.config :as config]
            [dvergr.system.rooms :as rooms]
            [dvergr.substrate.systems :as systems]
            [replikativ.logging :as log]
            [dvergr.substrate.load :as load]))

(defonce ^:private accounts (atom {}))
(defonce ^:private mounts (atom {}))

(defn available?
  "True when briefkasten is on the classpath."
  []
  (try (load/require! 'org.replikativ.briefkasten.core) true (catch Throwable _ false)))

(defn- create-account! [cfg]
  ((load/resolve! 'org.replikativ.briefkasten.core/create-account!) cfg))

(defn- close-account! [account]
  ((load/resolve! 'org.replikativ.briefkasten.core/close!) account))

(defn- pull! [account folders]
  ((load/resolve! 'org.replikativ.briefkasten.core/sync!) account :folders folders))

(defn- open-account!
  "Open the configured local account only. No IMAP access."
  [account-id]
  (locking accounts
    (or (get @accounts account-id)
        (when (available?)
          (when-let [cfg (config/mail-account account-id)]
            (let [acct (create-account! (assoc cfg :id account-id))]
              (swap! accounts assoc account-id acct)
              acct))))))

(defn- close-accounts! []
  (locking accounts
    (doseq [[account-id account] @accounts]
      (close-account! account)
      (swap! mounts dissoc account-id)
      (swap! accounts dissoc account-id)))
  true)

(defn- attach-owned!
  "Mount a configured local mailbox on its authorized canonical room.
   A child cannot attach or obtain the native account handle."
  [w account-id]
  (systems/require-world! w "attach!")
  (when (available?)
    (when-let [{:keys [data-path]} (config/mail-account account-id)]
      ;; The deterministic store id used by Briefkasten 0.1.3. Check the
      ;; actual opened connection before writing or reusing the grant.
      (let [id (java.util.UUID/nameUUIDFromBytes (.getBytes (str "briefkasten/" (name account-id))))
            path (io/file data-path "datahike")
            sid (rooms/mount-mail! w id path #(open-account! account-id))]
        (swap! mounts assoc account-id {:world w :sid sid})
        (log/info :mail/attached "Mailbox attached to room execution context" {:account account-id})
        sid))))

(defn sync!
  "Daemon-only read-only IMAP pull. Authorize and serialize its local
   Datahike writes with canonical publication. Refresh after either outcome."
  [account-id & {:keys [folders] :or {folders ["INBOX"]}}]
  (when-let [{:keys [world sid]} (get @mounts account-id)]
    (systems/with-canonical!
      world sid
      (fn [handle]
        (locking accounts
          (let [account (get @accounts account-id)]
            (when-not (and account (= {:world world :sid sid} (get @mounts account-id))
                           (= (get-in @(:conn account) [:config :store])
                              (get-in @(:conn handle) [:config :store])))
              (throw (ex-info "Mailbox owner changed" {:type ::wrong-owner})))
            (pull! account folders)))))))

;; ---------------------------------------------------------------------------
;; Daemon integration: attach to a room + a background pull (a control-world task)
;; ---------------------------------------------------------------------------

(defonce ^:private sync-task (atom nil)) ; the running sync loop's task, or nil

(def ^:private stop-join-ms
  "How long `stop-sync!` (a step of the daemon's stop, K6) waits for the
   cancelled loop to join; a sync in flight finishes first."
  30000)

(defn- cancel! [h]
  (try (spindel/cancel-task! h) (catch Throwable _ nil)))

(defn attach!
  "Host-only attachment. Return the stable local system id."
  [w account-id]
  (locking sync-task (attach-owned! w account-id)))

(defn- join-sync! [timeout-ms]
  (if-let [h @sync-task]
    (do
      (cancel! h)
      (when (true? (spindel/await-joined h timeout-ms false))
        (reset! sync-task nil)
        true))
    true))

(defn start-sync!
  "Start the background pull: a task in the daemon's control world (spec-v2
   O1a, F1) that runs `sync!` for `account-id` every `interval-ms` (fixed
   delay; the first run after one interval) as host work of the task that a
   cancel does not interrupt (`host/uninterrupted`, as the store GC loop): an
   interrupt can close the store's file channels mid-write, and the IMAP
   socket reads ignore it anyway. Errors are logged, never fatal. Replaces any prior loop (cancelled; the control
   world joins it). Stopped by `stop-sync!` or by the control world's stop.
   Without a running daemon nothing starts. Returns the task, or nil."
  [account-id interval-ms]
  (locking sync-task
    (when-not (join-sync! stop-join-ms)
      (throw (ex-info "Previous mail sync is still active" {:type ::sync-pending})))
    (if-let [c (control/current)]
      (let [h (spindel/with-world (:world c)
                (spindel/task
                 (loop []
                   (spindel/sleep interval-ms)
                   (try (host/uninterrupted (sync! account-id))
                        (catch Throwable e
                          (when (spindel/cancelled? e) (throw e))
                          (log/warn :mail/sync-failed "Mail IMAP sync failed" {:account account-id :error (ex-message e)})))
                   (recur))))]
        (reset! sync-task h)
        h)
      (do (log/warn :mail/no-control-world "No daemon control plane: mail sync not started" {:account account-id})
          nil))))

(defn stop-sync!
  "Stop the background pull: cancel its task and join it (a sync in flight
   finishes first), waiting at most `timeout-ms` (default 30 s; a step of the
   daemon's stop). Returns true when it joined (or nothing ran). A sync that
   did not end in time stays owned here, so a later call joins it again
   before anything releases the stores it uses."
  ([] (stop-sync! stop-join-ms))
  ([timeout-ms]
   (locking sync-task
     (if (join-sync! timeout-ms)
       (close-accounts!)
       (do (log/warn :mail/sync-not-joined "The mail sync did not stop in time; it stays owned for the next stop" {:timeout-ms timeout-ms})
           false)))))

(defn start-integration!
  "Daemon hook (local-only, no write-back): attach `account-id`'s mailbox to
   `room-ctx` (a room's execution context) and start the scheduled READ-ONLY IMAP
   pull. No-op when briefkasten or the account config is absent. Returns true on
   attach."
  [{:keys [account-id room-ctx interval-ms] :or {interval-ms 600000}}]
  (when (and (available?) room-ctx (config/mail-account account-id))
    (locking sync-task
      (when (attach! room-ctx account-id)
        (start-sync! account-id interval-ms)
        (log/info :mail/integration-started "Mail integration started (attach + scheduled pull)" {:account account-id :interval-ms interval-ms})
        true))))
