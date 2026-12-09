(ns dvergr.formal.ledger.stage0b-test
  "Loading the Stage 0b namespaces checks their proofs in the kernel; this names the headline
  statements."
  (:require [clojure.test :refer [deftest is]]
            [ansatz.core :as a]
            [dvergr.formal.ledger.subtree]
            [dvergr.formal.ledger.sys-theorems]
            [dvergr.formal.ledger.frozen]
            [dvergr.formal.ledger.final]
            [dvergr.formal.ledger.blocked]
            [dvergr.formal.ledger.charge]
            [dvergr.formal.ledger.target-theorems]
            [dvergr.formal.ledger.target-invariants]
            [dvergr.formal.ledger.target-seal]
            [dvergr.formal.ledger.target-life]
            [dvergr.formal.ledger.target-traces]))

(def theorems '[led-subtree-flow led-subtree-bound sys-led sys-exit-keeps sys-retained sys-final-stable sys-submit-fenced sys-late-resv sys-late-inbound sys-late-nested sys-late-hold sys-frozen sys-charge-hold-first sys-resv-not-empty
                tgt-led tgt-sealed-untouched tgt-seal-no-lease tgt-seal-flow tgt-seal-replay tgt-fund-sealed
                tgt-child-blocks tgt-recover-seals tgt-traces tgt-g1-refused-settle
                tgt-unsettled-leased tgt-unsettled-blocks tgt-edges-ranked led-edge-rank tgt-seal-legs tgt-sweep-noop
                tgt-fence-reach tgt-recovery-no-custody tgt-recovery-seals-no-custody tgt-no-custody-refused
                tgt-charge-replay tgt-charge-records])

(deftest headline-constants
  (doseq [t theorems]
    (is (some? (.lookup ^ansatz.kernel.Env @a/ansatz-env (ansatz.kernel.Name/fromString (str t)))) (str t))))
