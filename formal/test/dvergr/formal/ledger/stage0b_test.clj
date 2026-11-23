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
            [dvergr.formal.ledger.target]))

(def theorems '[led-subtree-flow led-subtree-bound sys-led sys-exit-keeps sys-retained sys-final-stable sys-submit-fenced sys-late-resv sys-late-inbound sys-late-nested sys-late-hold sys-frozen sys-charge-hold-first sys-resv-not-empty
                tgt-led tgt-close-drained tgt-stuck-custody tgt-close-sealed-noop tgt-closed-flow
                tgt-sealed-no-credit tgt-sealed-stays-empty tgt-findings-clean])

(deftest headline-constants
  (doseq [t theorems]
    (is (some? (.lookup ^ansatz.kernel.Env @a/ansatz-env (ansatz.kernel.Name/fromString (str t)))) (str t))))
