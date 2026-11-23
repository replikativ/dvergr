(ns dvergr.formal.ledger.scenarios
  "The Stage 0a fixtures: dvergr tests replayed under the recorder, plus scenarios written for
  the oracle (refusals, duplicates, conflicts, fractional and mixed vectors). Every fixture is
  recorded from a real Kontor ledger in a Datahike store; none is written by hand.

  Generate (from the dvergr root, on its test classpath; see formal/README.md):
    clojure -Sdeps '{:aliases {:rec {:extra-paths [\"formal/gen\"]
                                      :main-opts [\"-m\" \"dvergr.formal.ledger.scenarios\"]}}}' \\
            -M:test:rec formal/test/dvergr/formal/ledger/oracle"
  (:require [datahike.api :as dh]
            [dvergr.chat.schema :as schema]
            [dvergr.discourse :as d]
            [dvergr.formal.ledger.record :as rec]
            [dvergr.resource :as resource]
            [dvergr.room.store :as store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.runtime.ctx :as rctx]
            [kontor.governance :as kontor-governance]
            [kontor.resource :as kontor]))

(def usd resource/microdollars)
(def dispatch resource/model-dispatches)

;; ---------------------------------------------------------------------------
;; A Room with a ledger, as the dvergr tests build one

(defn- with-ledger-room [f]
  (let [cfg {:store {:backend :memory :id (random-uuid)} :keep-history? true :schema-flexibility :write}
        id (keyword (str "formal-" (random-uuid)))
        chat-id (random-uuid)]
    (dh/create-database cfg)
    (let [conn (dh/connect cfg)]
      (schema/ensure-full-schema! conn)
      (dh/transact conn [(merge (schema/create-chat-entity {:id chat-id :title "formal"})
                                {:room/slug (store/room-id->slug id) :room/type :internal})])
      (resource/install-connection! conn id chat-id)
      (let [room (d/make-room {:id id :ctx (rctx/world) :store (datahike-store/make conn)})]
        (try (f {:room room :conn conn :chat chat-id :st (#'resource/resource-store! room)})
             (finally (d/close-room! room) (kontor-governance/ungovern! conn) (dh/release conn)))))))

(defn- attempt
  "Run a ledger call; the recorder logs its outcome, so a refusal is data here."
  [f] (try (f) (catch Exception _ nil)))

(defn- root [room] (kontor/account-ref (resource/room-wallet-id (:id room))))
(defn- ref [id] (kontor/account-ref id))
(defn- xfer! [st spec] (attempt #(store/-transfer-resources! st spec)))
(defn- open! [st spec] (attempt #(store/-open-resource-wallet! st spec)))

(defn- run-entity! [conn chat-id status]
  (let [rid (random-uuid)]
    (dh/transact conn [{:run/id rid :run/chat [:chat/id chat-id] :run/status status
                        :run/started-at (java.util.Date.)}])
    rid))

;; ---------------------------------------------------------------------------
;; Scenarios written for the oracle

(defn vectors
  "Mixed commodities and exact fractional amounts; every shape refusal; a two-commodity vector
  with one insufficient coordinate; topology and unknown-commodity refusals."
  []
  (with-ledger-room
    (fn [{:keys [room st]}]
      (resource/install-unit! room {:symbol dispatch :precision 0})
      (resource/mint! room {:id (random-uuid) :resources {usd 100.25M dispatch 4M}})
      (let [w (random-uuid) v (random-uuid)]
        (open! st {:id w :purpose :world})
        (xfer! st {:id (random-uuid) :kind :grant :source (root room) :destination (ref w)
                   :resources {usd 10.5M dispatch 1M}})
        ;; one coordinate is short: nothing moves
        (xfer! st {:id (random-uuid) :kind :grant :source (ref w) :destination (root room)
                   :resources {usd 1M dispatch 9M}})
        (doseq [bad [{usd 0M} {usd -1M} {} {usd 1M (keyword usd) 2M}]]
          (xfer! st {:id (random-uuid) :kind :grant :source (root room) :destination (ref w) :resources bad}))
        (xfer! st {:id (random-uuid) :kind :grant :source (ref w) :destination (ref w) :resources {usd 1M}})
        (xfer! st {:id (random-uuid) :kind :bogus :source (ref w) :destination (root room) :resources {usd 1M}})
        ;; topology: a mint from a wallet, a grant into an unopened wallet, a consume into a wallet
        (xfer! st {:id (random-uuid) :kind :mint :source (ref w) :destination (root room) :resources {usd 1M}})
        (xfer! st {:id (random-uuid) :kind :grant :source (ref w) :destination (ref v) :resources {usd 1M}})
        (xfer! st {:id (random-uuid) :kind :consume :source (ref w) :destination (root room) :resources {usd 1M}})
        ;; an uninstalled commodity: short in a wallet, unresolvable in a mint
        (xfer! st {:id (random-uuid) :kind :grant :source (ref w) :destination (root room) :resources {"nope" 1M}})
        (xfer! st {:id (random-uuid) :kind :mint :source kontor/source-account :destination (ref w)
                   :resources {"nope" 1M}})
        (xfer! st {:id (random-uuid) :kind :consume :source (ref w) :destination kontor/sink-account
                   :resources {usd 0.125M}})
        (xfer! st {:id (random-uuid) :kind :return :source (ref w) :destination (root room)
                   :resources {usd 10.375M dispatch 1M}})))))

(defn receipts
  "Exact replays, idempotency conflicts and the refusals of the replay path."
  []
  (with-ledger-room
    (fn [{:keys [room st]}]
      (resource/mint! room {:id (random-uuid) :resources {usd 50M}})
      (let [w (random-uuid) g (random-uuid) h (random-uuid)
            e1 #inst "2026-11-22T10:00:00.000-00:00" e2 #inst "2026-11-22T11:00:00.000-00:00"
            grant {:id g :kind :grant :source (root room) :destination (ref w) :resources {usd 10.5M}
                   :effective-date e1}]
        (open! st {:id w :purpose :world})
        (xfer! st grant)
        (xfer! st grant)                                        ; lost acknowledgement: same command
        (xfer! st (assoc grant :resources {usd 10.50M}))         ; the same decimal: duplicate
        (xfer! st (dissoc grant :effective-date))               ; an omitted date is not compared
        (xfer! st (assoc grant :effective-date e2))             ; audit conflict
        (xfer! st (assoc grant :resources {usd 11M}))
        (xfer! st (assoc grant :resources {usd 0M}))            ; no shape check on replay: conflict
        (xfer! st (assoc grant :kind :return :source (ref w) :destination (root room)))
        (xfer! st (assoc grant :resources {usd 10.5M (keyword usd) 10.5M}))  ; duplicate coordinate
        (xfer! st (assoc grant :resources {"nope" 10.5M}))       ; unknown commodity
        (xfer! st (assoc grant :destination (ref (random-uuid)))) ; unknown account
        ;; generated dates: the replay without dates is a duplicate, with an explicit one a conflict
        (let [c {:id h :kind :consume :source (ref w) :destination kontor/sink-account :resources {usd 0.5M}}]
          (xfer! st c)
          (xfer! st c)
          (xfer! st (assoc c :effective-date e1)))))))

(defn accounts
  "Opening, re-opening, purpose and owner conflicts."
  []
  (with-ledger-room
    (fn [{:keys [conn chat st]}]
      (let [w (random-uuid) r (run-entity! conn chat :running)]
        (open! st {:id w :purpose :world :owner [:chat/id chat]})
        (open! st {:id w :purpose :world :owner [:chat/id chat]})
        (open! st {:id w :purpose :world})                     ; owner omitted: not compared
        (open! st {:id w :purpose :hold})                      ; purpose conflict
        (open! st {:id w :purpose :world :owner [:run/id r]})  ; owner conflict
        (open! st {:id w :purpose :world :owner [:run/id (random-uuid)]})  ; owner unknown
        (open! st {:id (random-uuid) :purpose :bogus})
        (open! st {:id (random-uuid) :purpose :run})           ; a :run wallet names its Run
        (open! st {:id (random-uuid) :purpose :run :owner [:run/id r]})
        (open! st {:id r :purpose :run :owner [:run/id r]})
        (open! st {:id r :purpose :run :owner [:run/id r]})
        (open! st {:id kontor/source-id :purpose :room})))))

(defn allocations
  "Run allocation: a committed first grant, its exact replay, a terminal Run, a short parent,
  a wallet that exists without its grant, an owner that is not a Run."
  []
  (with-ledger-room
    (fn [{:keys [room conn chat]}]
      (resource/install-unit! room {:symbol dispatch :precision 0})
      (resource/mint! room {:id (random-uuid) :resources {usd 20M dispatch 2M}})
      (let [running (run-entity! conn chat :running)
            ended (run-entity! conn chat :running)
            short (run-entity! conn chat :running)
            opened (run-entity! conn chat :running)]
        (attempt #(resource/allocate-run! room running nil {usd 5M dispatch 1M}))
        (attempt #(resource/allocate-run! room running nil {usd 5M dispatch 1M}))
        (dh/transact conn [{:run/id ended :run/status :completed}])
        (attempt #(resource/allocate-run! room ended nil {usd 1M}))
        (attempt #(resource/allocate-run! room short nil {usd 100M}))
        (attempt #(store/-open-resource-wallet! (#'resource/resource-store! room)
                                                {:id opened :purpose :run :owner [:run/id opened]}))
        (attempt #(resource/allocate-run! room opened nil {usd 1M}))
        ;; through the store: a wallet owned by the Room's chat is not a Run allocation
        (let [w (random-uuid)]
          (attempt #(store/-allocate-resource-wallet!
                     (#'resource/resource-store! room)
                     {:id w :purpose :run :owner [:chat/id chat]}
                     {:id (resource/allocation-id w) :kind :grant :source (root room) :destination (ref w)
                      :resources {usd 1M} :effective-date (java.util.Date.)})))))))

;; ---------------------------------------------------------------------------
;; Generation

(def ^:private with-ctx
  "reservation_test builds its Room without `:ctx`, which `make-room` requires at the pin; the
  recorder supplies a fresh world, as the other tests pass one. Nothing else changes."
  (delay (let [orig d/make-room]
           {#'d/make-room (fn [m] (orig (cond-> m (nil? (:ctx m)) (assoc :ctx (rctx/world)))))})))

(def tests
  "[name source test-var extra-redefs]"
  [["ledger-view" "test/dvergr/resource/ledger_test.clj:81 view-is-pinned-and-balances-match-kontor"
    'dvergr.resource.ledger-test/view-is-pinned-and-balances-match-kontor nil]
   ["reservation-settlement-lost-ack"
    "test/dvergr/model/reservation_test.clj:93 settlement-lost-ack-retains-the-original-ledger-commands"
    'dvergr.model.reservation-test/settlement-lost-ack-retains-the-original-ledger-commands :ctx]
   ["reservation-reserve-lost-ack"
    "test/dvergr/model/reservation_test.clj:118 reserve-lost-ack-is-retained-and-does-not-become-provider-spend"
    'dvergr.model.reservation-test/reserve-lost-ack-is-retained-and-does-not-become-provider-spend :ctx]
   ["fork-grant-return" "test/dvergr/system/fork_lifecycle_test.clj:68 a-granted-fork-owns-a-wallet-and-returns-it"
    'dvergr.system.fork-lifecycle-test/a-granted-fork-owns-a-wallet-and-returns-it nil]
   ["fork-budgets" "test/dvergr/system/fork_lifecycle_test.clj:97 budgets-are-conserved-over-fork-merge-discard-and-stop (transfer prefix only)"
    'dvergr.system.fork-lifecycle-test/budgets-are-conserved-over-fork-merge-discard-and-stop nil]
   ["fork-daemon-stop" "test/dvergr/system/fork_lifecycle_test.clj:202 a-daemon-stop-returns-fork-wallets-and-leaves-forks-to-boot"
    'dvergr.system.fork-lifecycle-test/a-daemon-stop-returns-fork-wallets-and-leaves-forks-to-boot nil]])

(def written
  [["neg-vectors" "formal/gen scenarios/vectors" vectors]
   ["neg-receipts" "formal/gen scenarios/receipts" receipts]
   ["neg-accounts" "formal/gen scenarios/accounts" accounts]
   ["neg-allocations" "formal/gen scenarios/allocations" allocations]])

(defn- write-all! [dir name source raw]
  (let [sks (rec/stores raw)]
    (vec (for [[i sk] (map-indexed vector sks)]
           (rec/write-fixture! dir (if (= 1 (count sks)) name (str name "-" (inc i)))
                               (rec/fixture name source raw sk))))))

(defn generate! [dir]
  (doseq [n (distinct (map (comp symbol namespace #(nth % 2)) tests))] (require n))
  (concat
   (for [[name source v ctx] tests
         :let [{:keys [log counters]} (rec/run-test-var (resolve v) (if ctx @with-ctx {}))]]
     (do (when (pos? (+ (:fail counters) (:error counters)))
           (throw (ex-info "a recorded test failed" {:test v :counters counters})))
         (write-all! dir name source log)))
   (for [[name source f] written]
     (write-all! dir name source (rec/with-recorder {} f)))))

(defn -main [& [dir]]
  (doseq [fs (doall (generate! (or dir "formal/test/dvergr/formal/ledger/oracle")))] (doseq [f fs] (println f)))
  (shutdown-agents)
  (System/exit 0))
