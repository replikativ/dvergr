(ns dvergr.resource.lifecycle-support
  "Test support for the ledgers' closure custody (`dvergr.resource.lifecycle`)."
  (:require [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.system.forks :as forks]))

(defn restart!
  "Forget this process's closure custody, as a crash and a restart do: every
   ledger's threads stop (an attempt in flight ends first), then its custody,
   its roots and its recovered state are gone. Completion callbacks of
   earlier custody no longer act, and a ledger's next admission
   (`dvergr.resource.recovery/ensure-ledger-recovered!`) recovers it again."
  []
  (let [ledgers @#'lifecycle/ledgers
        halted (swap! ledgers update-vals #(assoc % :halt? true))]
    (doseq [l (vals halted)
            :let [{:keys [wake thread]} (:worker l)
                  resolvers (keep :thread (vals (:resolvers l)))]]
      (some-> ^java.util.concurrent.ArrayBlockingQueue wake (.offer true))
      (run! #(.interrupt ^Thread %) resolvers)
      (doseq [^Thread t (cons thread resolvers) :when t] (.join t 10000)))
    (reset! ledgers {})
    nil))

(defn await-fork-closed!
  "Wait up to `timeout-ms` for fork `fork-id`'s wallet's seal
   (`lifecycle/await-closed!`), its ledger Room named by its row;
   `{:state :absent}` when it has no wallet."
  [fork-id timeout-ms]
  (if-let [room (#'forks/row-ledger-room fork-id)]
    (lifecycle/await-closed! room (forks/wallet-id fork-id) timeout-ms)
    {:state :absent}))
