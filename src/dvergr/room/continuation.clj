(ns dvergr.room.continuation
  "Durable cuts of a serial program on one authoritative Datahike writer.
   A pending delivery fences progress across process loss. A new owner gets
   data only. Reconciliation requires trusted evidence about outside effects."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [datahike.api :as dh]
            [dvergr.agent.roster :as roster]
            [dvergr.artifact :as artifact]
            [dvergr.room.ownership :as own]
            [hasch.core :as hasch]))

(defn- require! [ok kind]
  (when-not ok (throw (ex-info (name kind) {:type kind}))))

(defn source-id [source]
  (require! (and (string? source) (not (str/blank? source))) ::invalid-source)
  (hasch/uuid [::source source]))

(defn- portable-pair [value]
  (require! (roster/data-value? value) ::nonportable)
  (let [s (artifact/canonical-edn value)]
    (let [data (edn/read-string s)]
      (require! (= value data) ::nonportable)
      [s data])))

(defn- encode [value] (first (portable-pair value)))

(defn portable!
  "Cross the same EDN boundary for live and recovered data, dropping metadata."
  [value]
  (second (portable-pair value)))

(defn- install! [conn]
  (own/install! conn)
  (when-not (dh/entity @conn [:db/ident :continuation/id])
    (dh/transact conn
                 [{:db/ident :continuation/id :db/valueType :db.type/uuid
                   :db/cardinality :db.cardinality/one :db/unique :db.unique/value}
                  {:db/ident :continuation/data :db/valueType :db.type/string
                   :db/cardinality :db.cardinality/one}
                  {:db/ident :continuation/head :db/valueType :db.type/uuid
                   :db/cardinality :db.cardinality/one}
                  {:db/ident :continuation/pending :db/valueType :db.type/string
                   :db/cardinality :db.cardinality/one}])))

(defn- owner [db workflow]
  (dh/entity db [:delivery/workflow workflow]))

(defn- read-cut [db id]
  (some-> (dh/entity db [:continuation/id id]) :continuation/data edn/read-string))

(defn checkpoint
  "Passive historical lookup by checkpoint UUID. :parent names the previous
   cut, including across a fork. A delivery cut retains its receipt."
  [conn id]
  (read-cut @conn id))

(defn- current [db workflow]
  (let [row (owner db workflow)]
    (when-let [id (:continuation/head row)]
      (let [cut (read-cut db id)]
        (require! (and (= workflow (:workflow cut)) (= id (:checkpoint cut))) ::corrupt)
        (assoc (dissoc cut :receipt) :pending (some-> row :continuation/pending edn/read-string))))))

(defn inspect
  "Read a stopped or running program without installing or claiming it."
  [conn workflow]
  (let [db @conn]
    (when (dh/entity db [:db/ident :continuation/head])
      (current db workflow))))

(defn snapshot [{:keys [conn ticket]}]
  (let [db @conn]
    (own/check! db ticket)
    (current db (:workflow ticket))))

(defn- write-cut [cut]
  (let [{:keys [workflow checkpoint]} cut]
    [{:continuation/id checkpoint :continuation/data (encode (dissoc cut :pending))}
     [:db/add [:delivery/workflow workflow] :continuation/head checkpoint]]))

(defn- available! [db workflow]
  (require! (not (:delivery/section (owner db workflow))) ::busy))

(defn- safe-cut [db ticket]
  (own/check! db ticket)
  (available! db (:workflow ticket))
  (let [cut (current db (:workflow ticket))]
    (require! (nil? (:pending cut)) ::pending)
    cut))

(defn- verify-basis! [cut basis]
  (when cut
    (require! (= basis (select-keys cut (keys basis))) ::changed-program)))

(defn- initialize [db basis initial parent-ticket id]
  (let [workflow (:workflow basis)
        cut (current db workflow)]
    (verify-basis! cut basis)
    (cond
      parent-ticket
      (let [parent (safe-cut db parent-ticket)]
        (require! (nil? cut) ::already-exists)
        (verify-basis! parent (select-keys basis [:source-id :revision]))
        (write-cut (assoc basis :checkpoint id :parent (:checkpoint parent)
                          :position (:position parent) :state (:state parent))))
      cut []
      :else (write-cut (assoc basis :checkpoint id :position 0 :state initial)))))

(defn- claim! [{:keys [conn workflow room actor source revision initial replace]} parent]
  (require! (and conn (uuid? workflow) (keyword? room) (keyword? actor) (some? revision)) ::invalid)
  (let [basis {:workflow workflow :room room :actor actor
               :source-id (source-id source) :revision revision}]
    (encode basis)
    (encode initial)
    (install! conn)
    ;; Refuse a mismatched replacement before displacing a live owner.
    (let [prior (inspect conn workflow)]
      (when parent (require! (nil? prior) ::already-exists))
      (verify-basis! prior basis))
    (let [ticket (own/acquire! conn workflow (hasch/uuid [::program room actor]) replace)]
      (try
        (own/transact! conn ticket [[:db.fn/call initialize basis initial (:ticket parent) (random-uuid)]])
        {:conn conn :ticket ticket :source source}
        (catch Throwable e
          (own/release! conn ticket)
          (throw e))))))

(defn open!
  "Initialize or recover {:conn :workflow :room :actor :source :revision :initial}.
   A supervisor replacing a live owner must name its exact generation in
   :replace. Pending input remains blocked even after an authorized takeover.
   The store pins the source digest; the host must supply the reviewed code."
  [opts]
  (claim! opts nil))

(defn close! [{:keys [conn ticket]}]
  (own/release! conn ticket))

(defn fork!
  "Branch at the current safe cut under a new workflow on the same writer.
   The child inherits code identity, position and state. It needs new grants."
  [{:keys [conn source] :as parent} opts]
  (require! (and (nil? (:replace opts)) (or (nil? (:conn opts)) (identical? conn (:conn opts)))) ::invalid)
  (let [cut (safe-cut @conn (:ticket parent))]
    (claim! (merge {:conn conn :source source :revision (:revision cut)} opts) parent)))

(defn- replace-program [db ticket source-id revision state id generation]
  (let [cut (safe-cut db ticket)]
    (require! (and (some? revision) (not= revision (:revision cut))) ::changed-revision-required)
    (conj (write-cut (assoc cut :checkpoint id :parent (:checkpoint cut)
                            :source-id source-id :revision revision :state state))
          [:db/add [:delivery/workflow (:workflow ticket)] :delivery/generation generation])))

(defn replace!
  "Publish the migrated state, new code identity and a fresh owner generation
   in one write. The host must first stop and join the old activation."
  [{:keys [conn ticket]} source revision state]
  (let [generation (random-uuid)]
    (own/transact! conn ticket [[:db.fn/call replace-program ticket (source-id source)
                                 revision state (random-uuid) generation]])
    {:conn conn :ticket (assoc ticket :generation generation) :source source}))

(defn- receipt-id [workflow event-id]
  (hasch/uuid [::receipt workflow event-id]))

(defn- admit [db ticket pending]
  (let [cut (safe-cut db ticket)
        workflow (:workflow ticket)
        prior (read-cut db (receipt-id workflow (:event-id pending)))]
    (if prior
      (do (require! (= (select-keys cut [:source-id :revision])
                       (select-keys prior [:source-id :revision])) ::conflict)
          (require! (= (:input pending) (get-in prior [:receipt :input])) ::conflict)
          [])
      [[:db/add [:delivery/workflow workflow] :continuation/pending (encode pending)]])))

(defn- claim-id [ticket token]
  ;; A projection containing a pending event must not expose a writer ticket.
  (hasch/uuid [::claim (:generation ticket) token]))

(defn begin!
  "Call before waking the program. Only :started authorizes execution.
   A duplicate is an observation of the original outcome."
  [{:keys [conn ticket]} event-id input]
  (require! (uuid? event-id) ::invalid)
  (encode input)
  (let [token (random-uuid)
        pending {:token token :claim (claim-id ticket token) :event-id event-id :input input}
        report (own/transact! conn ticket [[:db.fn/call admit ticket pending]])
        prior (read-cut (:db-after report) (receipt-id (:workflow ticket) event-id))]
    (if prior
      (assoc (select-keys (:receipt prior) [:result :outcome]) :status :duplicate)
      {:status :started :token token})))

(defn- claimed [db ticket token]
  (own/check! db ticket)
  (let [cut (current db (:workflow ticket))]
    (require! (and (uuid? token) (= token (get-in cut [:pending :token]))) ::wrong-token)
    cut))

(defn- active! [ticket cut]
  (let [{:keys [token claim]} (:pending cut)]
    (require! (= (claim-id ticket token) claim) ::reconciliation-required)))

(defn check!
  "Recheck the active claim immediately before an effect. This is a fence,
   not a grant or a guarantee that already admitted work has stopped."
  [{:keys [conn ticket]} token]
  (active! ticket (claimed @conn ticket token)))

(defn- resolve-input [db ticket token outcome state result evidence]
  (let [{:keys [workflow position checkpoint pending] :as cut} (claimed db ticket token)
        entry (owner db workflow)]
    (available! db workflow)
    (if (= :committed outcome)
      (active! ticket cut)
      (require! (and (map? evidence) (:actor evidence)
                     (some some? (vals (dissoc evidence :actor)))) ::missing-evidence))
    (conj (write-cut (assoc cut :checkpoint (receipt-id workflow (:event-id pending))
                            :parent checkpoint :position (inc position)
                            :state (if (= :abandoned outcome) (:state cut) state)
                            :receipt (assoc pending :outcome outcome :result result :evidence evidence)))
          [:db/retract (:db/id entry) :continuation/pending (:continuation/pending entry)])))

(defn- finish! [{:keys [conn ticket]} token outcome state result evidence]
  (let [report (own/transact! conn ticket [[:db.fn/call resolve-input ticket token outcome state result evidence]])]
    (current (:db-after report) (:workflow ticket))))

(defn commit!
  "Advance the cursor and record the state and result together."
  [h token state result]
  (finish! h token :committed state result nil))

(defn reconcile!
  "Trusted recovery only. Join the old worker and verify external evidence
   before supplying the recovered state and result. No effect is dispatched."
  [h token state result evidence]
  (finish! h token :reconciled state result evidence))

(defn abandon!
  "Resolve a stopped delivery once, without mutating state or implying a refund."
  [h token evidence]
  (finish! h token :abandoned nil nil evidence))
