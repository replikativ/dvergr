(ns dvergr.resource.lifecycle-support
  "Test support for the ledgers' closure custody (`dvergr.resource.lifecycle`)."
  (:require [dvergr.resource.lifecycle :as lifecycle]))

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
