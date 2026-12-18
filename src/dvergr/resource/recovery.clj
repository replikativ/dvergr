(ns dvergr.resource.recovery
  "The ledger recovery barrier (design v4 §7; `ledger-lifecycle-owner.md`
   §1): once per ledger per process, at its first admission, what a crash
   or an earlier process left is forfeited, consumed or sealed
   (`dvergr.resource.seal/recover!`) before the ledger admits work; a
   durable wallet (a pool) stays open, and its custody is restored as the
   barrier ends (`lifecycle/recovered!`): open under its host, or sealing
   when its close was requested before (`resource/pool-close-requested?`).
   It runs under the lifecycle's fence: the ledger is `:recovering` from the plan's
   selection to its last commit, so no custody can begin in between, and
   the plan needs no re-check."
  (:require [dvergr.resource :as resource]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.room.store :as store]
            [taoensso.telemere :as tel]))

(defn ensure-ledger-recovered!
  "The admission of durable Room `room` on its ledger (`lifecycle/admit!`):
   at the ledger's first admission in this process its cold-start recovery
   runs, and concurrent admissions wait for it. Historical wallets refund
   to this admitting Room's root. A failure is logged with the plan and the
   error and thrown; the ledger is not admitted, so the next admission tries
   again. Never call it for a fork room (its store is a branch of its
   durable room's); a Room without a sealing ledger has nothing to recover."
  [room]
  (when-let [ledger (lifecycle/ledger-of room)]
    (let [root (resource/room-wallet-id (:id room))]
      (when (= :recover (lifecycle/admit! ledger room root))
        (let [plan (atom nil)
              log-plan! (fn [summary]
                          (reset! plan summary)
                          (tel/log! {:level :info :id ::recovery-plan
                                     :data (assoc summary :room-id (:id room) :ledger ledger)}
                                    "Ledger recovery: the plan, before anything is written"))
              [summary durable]
              (try
                (let [summary (store/-recover-ledger! (:store room) {:default-root root :log-plan! log-plan!})]
                  [(dissoc summary :durable)
                   (mapv (fn [[wallet refund-to]]
                           {:wallet wallet :refund-to refund-to
                            :close? (resource/pool-close-requested? room wallet)})
                         (:durable summary))])
                (catch Throwable t
                  (lifecycle/recovery-failed! ledger)
                  (tel/log! {:level :error :id ::ledger-recovery-failed
                             :data {:room-id (:id room) :ledger ledger :plan @plan
                                    :error (ex-message t)}}
                            "Ledger recovery failed: the Room is not admitted")
                  (throw (ex-info "Ledger recovery failed" {:type ::recovery-failed
                                                            :room-id (:id room)} t))))]
          (lifecycle/recovered! ledger room durable)
          (tel/log! {:level :info :id ::ledger-recovered
                     :data (assoc summary :room-id (:id room) :ledger ledger)}
                    "Ledger recovered"))))))
