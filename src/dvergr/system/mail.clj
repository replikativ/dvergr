(ns dvergr.system.mail
  "Attach a briefkasten mailbox to a room's world as a yggdrasil
   datahike system, so the room's sandbox reads it (fork-aware) via the mounted
   `dvergr.mail/*inbox*`. A forked agent's triage runs on a CoW copy — the real
   inbox is untouched until merged.

   IMAP sync stays daemon-side (`sync!`); sending is NOT implemented (briefkasten
   has no SMTP — a postal-based send can come later). briefkasten + clojure-mail
   are OPTIONAL deps (the :cli/:tui/:dev aliases), so everything here is lazy via
   resolved at runtime — this namespace loads fine without them."
  (:require [org.replikativ.spindel.core :as spindel]
            [dvergr.runtime.control :as control]
            [dvergr.runtime.host :as host]
            [dvergr.substrate.config :as config]
            [dvergr.substrate.datahike :as sdh]
            [dvergr.substrate.systems :as systems]
            [taoensso.telemere :as tel]
            [dvergr.substrate.load :as load]))

(def mail-system-name "mail")
(def ^:private accounts (atom {})) ; account-id → briefkasten handle (cached)

(defn available?
  "True when briefkasten is on the classpath."
  []
  (try (load/require! 'org.replikativ.briefkasten.core) true (catch Throwable _ false)))

(defn open-account!
  "Open + cache the briefkasten account for `account-id` (from config.local.edn
   `:mail`). Opening does NOT contact IMAP. Returns the handle, or nil if
   briefkasten or the config is absent."
  [account-id]
  (or (get @accounts account-id)
      (when (available?)
        (when-let [cfg (config/mail-account account-id)]
          (let [create! (load/resolve! 'org.replikativ.briefkasten.core/create-account!)
                acct    (create! (assoc cfg :id account-id))]
            (swap! accounts assoc account-id acct)
            acct)))))

(defn attach!
  "Register `account-id`'s mailbox datahike conn as the `mail` system (type
   `:mail`) in world `w`, a room's. Mirrors how rooms register their
   kb/msgs/repo. Attaching the same mailbox again is a no-op. Returns the
   account handle, or nil."
  [w account-id]
  (systems/require-world! w "attach!")
  (when-let [acct (open-account! account-id)]
    ;; briefkasten owns this conn + its schema — register only.
    (when-not (identical? (:conn acct) (:conn (systems/system w mail-system-name)))
      (sdh/provision! w {:conn (:conn acct) :schema? false
                         :system-name mail-system-name :system-type :mail}))
    (tel/log! {:id :mail/attached :data {:account account-id}}
              "Mailbox attached to room execution context")
    acct))

(defn sync!
  "Daemon-side IMAP pull (briefkasten `sync!`) for `account-id`. Never exposed to
   agents — this is the only IMAP touch-point, and it's READ-ONLY (briefkasten opens
   folders READ_ONLY for sync). Local datahike changes (fork triage, merges) never
   propagate to the server; pushing flags back would be a separate explicit step.
   Returns nil if mail isn't available."
  [account-id & {:keys [folders] :or {folders ["INBOX"]}}]
  (when-let [acct (open-account! account-id)]
    ((load/resolve! 'org.replikativ.briefkasten.core/sync!) acct :folders folders)))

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
  (some-> (first (reset-vals! sync-task nil)) cancel!)
  (if-let [c (control/current)]
    (let [h (binding [spindel/*world* (:world c)]
              (spindel/task
               (loop []
                 (spindel/sleep interval-ms)
                 (try (host/uninterrupted (sync! account-id))
                      (catch Throwable e
                        (when (spindel/cancelled? e) (throw e))
                        (tel/log! {:level :warn :id :mail/sync-failed
                                   :data {:account account-id :error (ex-message e)}}
                                  "Mail IMAP sync failed")))
                 (recur))))]
      (reset! sync-task h)
      h)
    (do (tel/log! {:level :warn :id :mail/no-control-world :data {:account account-id}}
                  "No daemon control plane: mail sync not started")
        nil)))

(defn stop-sync!
  "Stop the background pull: cancel its task and join it (a sync in flight
   finishes first), waiting at most `timeout-ms` (default 30 s; a step of the
   daemon's stop). Returns true when it joined (or nothing ran). A sync that
   did not end in time stays owned here, so a later call joins it again
   before anything releases the stores it uses."
  ([] (stop-sync! stop-join-ms))
  ([timeout-ms]
   (if-let [h @sync-task]
     (do (cancel! h)
         (if (true? (spindel/await-joined h timeout-ms false))
           (do (compare-and-set! sync-task h nil) true)
           (do (tel/log! {:level :warn :id :mail/sync-not-joined :data {:timeout-ms timeout-ms}}
                         "The mail sync did not stop in time; it stays owned for the next stop")
               false)))
     true)))

(defn start-integration!
  "Daemon hook (local-only, no write-back): attach `account-id`'s mailbox to
   `room-ctx` (a room's execution context) and start the scheduled READ-ONLY IMAP
   pull. No-op when briefkasten or the account config is absent. Returns true on
   attach."
  [{:keys [account-id room-ctx interval-ms] :or {interval-ms 600000}}]
  (when (and (available?) room-ctx (config/mail-account account-id))
    (when (attach! room-ctx account-id)
      (start-sync! account-id interval-ms)
      (tel/log! {:id :mail/integration-started
                 :data {:account account-id :interval-ms interval-ms}}
                "Mail integration started (attach + scheduled pull)")
      true)))
