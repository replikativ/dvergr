(ns dvergr.substrate.kontor-book
  "A room's business book: a kontor datahike store that settles by replay
   (kontor ADR-172), never by datom merge.

   Registered as a yggdrasil system of type `:book` in the room's world
   (`dvergr.substrate.systems`), so every fork of the room carries an
   autonomous book — an agent books, numbers and reverses in it as in the
   root. When the parent takes the fork in, `kontor.settlement` extracts what
   the fork booked since its base, checks it against what the parent claimed
   meanwhile, and re-posts it through kontor's gate in the parent.

   `settlement-policy` is that settlement as Spindel's yggdrasil layer's
   per-system hooks (`org.replikativ.spindel.yggdrasil`, §2.6):
   `:conflicts` are the fork's intents whose footprint the parent claimed
   since the base, `:diff` is `{:intents …}`, `:merge` stamps the intents
   into the parent's book; the layer then discards the fork's overlay.
   `register-book!` registers the book with it.

   The three dbs a hook needs come from its handles: the fork's and the
   parent's current values, and the base — the common ancestor of their
   heads (the base the layer recorded at the fork while the parent has not
   branched)."
  (:require [datahike.api :as d]
            [kontor.core :as kontor]
            [kontor.settlement :as settlement]
            [dvergr.substrate.systems :as systems]
            [taoensso.telemere :as tel]
            [yggdrasil.adapters.datahike :as dh-adapter]
            [yggdrasil.protocols :as yp]))

(defn- dbs
  "{:base :world :parent} dbs of a hook's handles (`:parent` nil when the
   parent fork has not branched the book: its value is the base)."
  [{:keys [sid child parent base]}]
  (let [base-id (or (when parent
                      (yp/common-ancestor child (yp/snapshot-id child) (yp/snapshot-id parent)))
                    (:snapshot base))]
    (when-not base-id
      (throw (ex-info "The fork's book has no common ancestor with its parent's: its base is gone (garbage collected?)"
                      {:type ::no-base :system sid})))
    (let [base-db (yp/as-of child base-id)]
      {:base base-db
       :world (d/db (:conn child))
       :parent (if parent (d/db (:conn parent)) base-db)})))

(defn- intents [ctx]
  (let [{:keys [base world]} (dbs ctx)]
    (settlement/extract base world)))

(defn- conflicts
  "The fork's intents whose footprint the parent claimed since the base:
   the parent's claims on them, never a state conflict."
  [{:keys [sid parent] :as ctx}]
  (if (nil? parent)
    []
    (let [{:keys [base world] parent-db :parent} (dbs ctx)
          claims (set (settlement/parent-claims base parent-db))]
      (vec (distinct (for [i (settlement/extract base world)
                           k (:footprint i)
                           :when (contains? claims k)]
                       {:system sid :key k :intent (:intent/id i) :with :parent}))))))

(defn- stamp!
  "Re-post the fork's intents through the parent book's gate: the parent
   numbers them consecutively. Idempotent per intent (a retry books nothing
   twice)."
  [{:keys [sid parent] :as ctx}]
  (let [stamps (settlement/stamp!
                (:conn parent)
                (->> (intents ctx)
                     ;; the same intent reached twice is one
                     (reduce (fn [acc i] (if (some #(= (:intent/id i) (:intent/id %)) acc) acc (conj acc i))) [])
                     (sort-by (juxt :effective-date #(str (:intent/id %))))))]
    (tel/log! {:level :info :id ::stamped :data {:system sid :stamps stamps}})
    stamps))

(def settlement-policy
  "The book's settlement hooks for Spindel's yggdrasil layer (`register!`'s
   `:policy`)."
  {:conflicts conflicts
   :diff (fn [ctx] {:intents (vec (intents ctx))})
   :merge stamp!})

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
                      {:meta meta :policy (cond-> settlement-policy cleanup (assoc :cleanup cleanup))})))
