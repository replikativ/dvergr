(ns dvergr.sandbox.scratch-cleanup-test
  "Scratch databases an agent created are deleted at cleanup, also in a fork
   of its world (port step 6d)."
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as dh]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox.ns.datahike :as ns-datahike]
            [org.replikativ.spindel.core :as spindel]))

(defn- with-scratch [w cfg]
  (dh/create-database cfg)
  (rctx/install-sandbox-binding! w :cap {:ephemeral-databases {"s" {:config cfg :connection (dh/connect cfg)}}}))

(deftest scratch-databases-are-deleted-at-cleanup
  (let [w (rctx/world)
        cfg {:store {:backend :memory :id (random-uuid)} :schema-flexibility :read}]
    (try
      (with-scratch w cfg)
      (doseq [world [w (rctx/fork-world! w)]]
        (is (= (rctx/update-sandbox-binding! world :cap identity) (rctx/sandbox-binding world :cap))
            "an update returns the binding"))
      (let [fork (rctx/fork-world! w)]
        (binding [spindel/*world* fork]
          (is (empty? (ns-datahike/dispose-ephemeral-databases!
                       (rctx/sandbox-binding-resolver fork :cap)
                       (fn [f & args] (apply rctx/update-sandbox-binding! fork :cap f args))))
              "the fork's cleanup owns the entries it read"))
        (is (not (dh/database-exists? cfg))))
      (finally (spindel/release-world! w)))))
