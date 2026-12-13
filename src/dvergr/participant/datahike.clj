(ns dvergr.participant.datahike
  "Opt-in journal in the owning Room's Datahike connection. A binding and
   its event sequence share the writer's serialization point."
  (:require [clojure.edn :as edn]
            [datahike.api :as dh]
            [dvergr.participant.journal :as j]
            [dvergr.participant.workspace :as workspace]))

(def ^:private schema
  (mapv (fn [[attr type unique?]]
          (cond-> {:db/ident attr :db/valueType type :db/cardinality :db.cardinality/one}
            unique? (assoc :db/unique :db.unique/identity)))
        [[:resident/key :db.type/string true]
         [:resident/generation :db.type/uuid]
         [:resident/active :db.type/boolean]
         [:resident/program :db.type/string]
         [:resident/position :db.type/long]
         [:resident.change/key :db.type/string]
         [:resident.change/generation :db.type/uuid true]
         [:resident.change/previous :db.type/uuid]
         [:resident.change/active :db.type/boolean]
         [:resident.change/commit :db.type/uuid]
         [:resident.change/repository :db.type/string]
         [:resident.change/path :db.type/string]
         [:resident.change/sha256 :db.type/string]
         [:resident.change/position :db.type/long]
         [:resident.event/generation :db.type/uuid]
         [:resident.event/owner :db.type/ref]
         [:resident.event/position :db.type/long]
         [:resident.event/body :db.type/string]]))

(defn- encode [x]
  (let [s (binding [*print-length* nil *print-level* nil] (pr-str x))]
    (when-not (= x (edn/read-string s))
      (throw (ex-info "Expected round-trippable EDN" {:type ::unsupported})))
    s))

(defn- head-at [db k]
  (when-let [row (dh/entity db [:resident/key k])]
    {:generation (:resident/generation row) :active? (:resident/active row)
     :position (:resident/position row) :program (edn/read-string (:resident/program row))}))

(defn- check! [condition reason]
  (when-not condition (throw (ex-info (name reason) {:type reason}))))

(defn- write-binding [db k before generation program]
  (check! (= before (head-at db k)) ::stale)
  (check! (nil? (dh/entity db [:resident.change/generation generation])) ::reused-generation)
  ;; Keep a queryable provenance chain even on stores without history.
  (let [{:keys [commit repository path sha256] :as ref} (or program (:program before))
        position (get before :position 0)]
    [{:resident/key k :resident/generation generation
      :resident/active (some? program) :resident/program (encode ref)
      :resident/position position}
     (cond-> {:resident.change/key k :resident.change/generation generation
              :resident.change/position position :resident.change/active (some? program)
              :resident.change/commit commit :resident.change/repository repository
              :resident.change/path path :resident.change/sha256 sha256}
       before (assoc :resident.change/previous (:generation before)))]))

(defn- write-event [db k generation position body]
  (let [row (dh/entity db [:resident/key k])]
    (check! (and (:resident/active row) (= generation (:resident/generation row))
                 (= position (:resident/position row))) ::stale)
    [[:db/add (:db/id row) :resident/position (inc position)]
     {:resident.event/owner (:db/id row) :resident.event/position (inc position)
      :resident.event/body body :resident.event/generation generation}]))

(defn- key-for [expected actual scope address]
  (check! (and (identical? expected actual) (= (:id actual) (first address))) ::wrong-room)
  (encode [scope address]))

(defn journal
  "The host supplies a stable room UUID and an approval predicate of
   [address program]. Bind this instance to just this live Room. Recreate
   it with the same UUID and authoritative approvals on recovery."
  [room scope approved?]
  (let [conn (get-in room [:store :conn])
        key! #(key-for room %1 scope %2)]
    (check! (and conn (uuid? scope) (ifn? approved?)) ::configuration)
    (let [db @conn missing (filterv #(not (dh/entity db [:db/ident (:db/ident %)])) schema)]
      (when (seq missing) (dh/transact conn missing)))
    (reify j/Journal
      (snapshot [_ r a]
        (let [k (key! r a) db @conn head (head-at db k)]
          (when head
            (let [rows (sort-by first
                         (dh/q '[:find ?i ?s :in $ ?k
                                 :where [?b :resident/key ?k] [?e :resident.event/owner ?b]
                                        [?e :resident.event/position ?i] [?e :resident.event/body ?s]]
                               db k))
                  events (mapv #(edn/read-string (second %)) rows)]
              (check! (= (range 1 (inc (:position head))) (map first rows)) ::incomplete)
              (check! (every? #(and (map? %) (keyword? (:from %))
                                    (or (uuid? (:id %)) (keyword? (:id %)))
                                    (contains? % :value)) events) ::invalid-event)
              (check! (= (count events) (count (distinct (map :id events)))) ::duplicate)
              (assoc head :events events)))))
      (resolve-policy! [_ r a program]
        (key! r a)
        (check! (approved? a program) ::unapproved)
        (workspace/load-policy! r program))
      (transition! [_ r a before generation program]
        (dh/transact conn [[:db.fn/call write-binding (key! r a)
                            (dissoc before :events) generation program]]))
      (append! [_ r a generation position event]
        (dh/transact conn [[:db.fn/call write-event (key! r a) generation position (encode event)]]))
      (current? [_ r a generation]
        (let [head (head-at @conn (key! r a))]
          (and (:active? head) (= generation (:generation head))))))))
