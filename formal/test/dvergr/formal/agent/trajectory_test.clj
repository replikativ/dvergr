(ns dvergr.formal.agent.trajectory-test
  (:require [ansatz.core :as a]
            [clojure.test :refer [deftest is]]
            [dvergr.formal.agent.trajectory]))

(deftest trajectory-theorems-in-kernel
  (doseq [theorem '[traj-children-see-capture
                    traj-read-preserves-branch
                    traj-prefix-accounted
                    traj-prefix-once
                    traj-left-extension-frame
                    traj-right-extension-frame
                    traj-sibling-extensions-commute
                    traj-fresh-left-event-once
                    traj-fresh-right-event-once
                    traj-left-extension-preserves-other-count
                    traj-right-extension-preserves-other-count]]
    (is (some? (.lookup ^ansatz.kernel.Env @a/ansatz-env
                       (ansatz.kernel.Name/fromString (str theorem))))
        (str theorem))))
