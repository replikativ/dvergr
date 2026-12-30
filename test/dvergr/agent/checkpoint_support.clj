(ns dvergr.agent.checkpoint-support
  "Write test versions on actual private providers and inspect exact origins."
  (:require [datahike.api :as dh]
            [dvergr.substrate.systems :as systems]
            [geschichte.query :as gquery]))

(defn edit! [w sid f]
  (systems/edit! w sid (fn [conn] (f conn) :ok))
  (get (systems/versions w) sid))

(defn origin [w sid]
  (systems/read! w sid
                 (fn [db]
                   {:version 1 :kind :datahike :commit (dh/commit-id db)
                    :source {:store (get-in db [:config :store :id])
                             :repository (:geschichte.repo/id (gquery/repository db))}})))
