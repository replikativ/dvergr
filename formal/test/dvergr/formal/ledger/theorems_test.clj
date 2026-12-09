(ns dvergr.formal.ledger.theorems-test
  "Loading dvergr.formal.ledger.theorems checks every proof in the kernel; this test names the
  headline statements and refuses an escape hatch in the sources."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [ansatz.core :as a]
            [dvergr.formal.ledger.theorems]))

(def theorems
  '[LReach led-reach-inv led-reach-inv2 led-conserved led-conserved-wallets led-source-empty
    led-guarded led-atomic led-frame-acct led-frame-com led-receipt-once led-dup led-conflict-id
    led-replay-dup led-replay-bal led-open-dup led-open-conflict led-open-new led-alloc-together
    led-alloc-live led-alloc-replay-dup led-post-id])

(deftest headline-constants
  (doseq [t theorems]
    (is (some? (.lookup ^ansatz.kernel.Env @a/ansatz-env (ansatz.kernel.Name/fromString (str t)))) (str t))))

(deftest no-escape-hatch
  (doseq [f (file-seq (io/file "src")) :when (.endsWith (.getName ^java.io.File f) ".clj")]
    (is (not (re-find #"\((sorry|admit)\)|\baxiom\b" (slurp f))) (str f))))
