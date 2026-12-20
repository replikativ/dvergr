(ns dvergr.room.evidence.attributes
  "The evidence attributes (doc/worlds-and-forks.md, Two planes, A4): what a
   world's settlement delta never carries. Kept apart from
   `dvergr.room.evidence` so that resolving a control room loads no
   database schema."
  (:require [dvergr.chat.schema :as schema]
            [dvergr.resource.ledger :as ledger]
            [dvergr.resource.seal :as seal]
            [dvergr.room.store.operations :as operations]
            [kontor.schema :as kontor-schema]))

(def attribute-namespaces
  "The namespaces of the evidence attributes, derived from their schemas:
   Runs, Attempts, Scorecards, Reviews, operation records and the conserved-resource ledger
   (Kontor's resource schema and dvergr's wallet purposes, markers, seals and
   funding chains). The one place that says what is evidence."
  (into #{}
        (map (comp namespace :db/ident))
        (concat schema/run-schema
                schema/attempt-schema
                schema/scorecard-schema
                schema/review-schema
                kontor-schema/resource
                ledger/schema
                seal/schema
                operations/schema)))

(defn attribute?
  "Is `attr` an evidence attribute?"
  [attr]
  (and (keyword? attr) (contains? attribute-namespaces (namespace attr))))

(defn delta-attributes
  "The evidence attributes a Datahike system's settlement delta (the
   layer's diff from the fork's base: `:added` and `:removed` datoms) adds
   or retracts; empty for any other delta."
  [delta]
  (into (sorted-set)
        (comp (map #(nth % 2 nil)) (filter attribute?))
        (concat (:added delta) (:removed delta))))

(defn assert-no-evidence!
  "A4: refuse a settlement whose delta (`changes`, system id → the layer's
   delta) carries evidence attributes
   (`:dvergr.room.evidence/evidence-in-settlement`): evidence
   is recorded in its control room's store, so no merge can add, change or
   revert it. Throws before anything is written."
  [changes]
  (let [found (into {} (keep (fn [[sid delta]]
                               (let [attrs (delta-attributes delta)]
                                 (when (seq attrs) [sid attrs]))))
                    changes)]
    (when (seq found)
      (throw (ex-info (str "The world's settlement carries evidence " (pr-str found)
                           ": evidence is recorded in its control room, never in a world; the merge is refused")
                      {:type :dvergr.room.evidence/evidence-in-settlement :systems found})))))
