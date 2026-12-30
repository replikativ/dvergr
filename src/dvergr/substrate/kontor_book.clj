(ns dvergr.substrate.kontor-book
  "A business book is a versioned application store. The payment ledger
   remains a host control. Prepare book changes by replaying the proposed
   intents against the target in a private writer before approval."
  (:require [kontor.core :as kontor]
            [kontor.settlement :as settlement]
            [dvergr.substrate.systems :as systems]
            [yggdrasil.adapters.datahike :as dh-adapter]))

(defn prepare-book!
  "Spindel preparation resolver for a book. Replay allocates sequence
   numbers on the target branch. A claimed footprint requires a new decision."
  [{:keys [sid before after target writer]}]
  (when-not before
    (throw (ex-info "A book requires an admitted base" {:type ::no-base :system sid})))
  (let [claims (set (settlement/parent-claims before target))
        intents (->> (settlement/extract before after)
                     (reduce (fn [m intent]
                               (let [id (:intent/id intent)]
                                 (when (and (contains? m id) (not= intent (get m id)))
                                   (throw (ex-info "Conflicting book intent" {:type ::ambiguous :system sid})))
                                 (assoc m id intent))) {})
                     vals (sort-by (juxt :effective-date #(str (:intent/id %)))) vec)
        conflicts (vec (distinct (for [intent intents key (:footprint intent)
                                       :when (contains? claims key)]
                                   {:system sid :key key :intent (:intent/id intent) :with :parent})))]
    (when (seq conflicts)
      (throw (ex-info "The parent has already claimed this entry"
                      {:type ::conflicts :conflicts conflicts})))
    (settlement/stamp! writer intents)
    :prepared))

(defn register-book!
  "Register the kontor book on `conn` as yggdrasil system `system-name` of
   type `:book` in world `w`, with its settlement policy. Installs kontor's
   schema (idempotent). `meta` is more registration metadata (e.g. its
   grant); `cleanup` the `:cleanup` hook of a book created in a fork.
   Returns the system id."
  ([w conn system-name] (register-book! w conn system-name nil))
  ([w conn system-name meta] (register-book! w conn system-name meta nil))
  ([w conn system-name meta cleanup]
   (systems/require-world! w "register-book!")
   (kontor/install-schema! conn)
   (systems/register! w (dh-adapter/create conn {:system-name system-name}) :book
                      {:meta meta :policy (cond-> {:prepare! prepare-book!} cleanup (assoc :cleanup cleanup))})))
