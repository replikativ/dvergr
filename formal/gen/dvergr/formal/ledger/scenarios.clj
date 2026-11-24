(ns dvergr.formal.ledger.scenarios
  "The post-fix fixtures (oracle/post-fix): dvergr tests on the ledger fix replayed under the
  recorder, plus scenarios written for the oracle (refusals, duplicates, conflicts, fractional and
  mixed vectors; the fix checks `*-fixed`). The pre-fix fixtures (oracle/pre-fix) were recorded by
  this namespace's earlier version, before the fix, and are kept as recorded. Every fixture is
  recorded from a real Kontor ledger in a Datahike store; none is written by hand.

  Generate (from the dvergr root, on its test classpath; see formal/README.md):
    clojure -Sdeps '{:aliases {:rec {:extra-paths [\"formal/gen\"]
                                      :main-opts [\"-m\" \"dvergr.formal.ledger.scenarios\"]}}}' \\
            -M:test:rec formal/test/dvergr/formal/ledger/oracle/post-fix"
  (:require [datahike.api :as dh]
            [dvergr.chat.schema :as schema]
            [dvergr.discourse :as d]
            [dvergr.formal.ledger.record :as rec]
            [dvergr.resource :as resource]
            [dvergr.resource.dispatch :as dispatch-acct]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.room.store :as store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.system.forks :as forks]
            [kontor.actor :as actor]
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
(defn- root-id [room] (resource/room-wallet-id (:id room)))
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
        (open! st {:id w :purpose :world :refund-to (root-id room)})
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
        (open! st {:id w :purpose :world :refund-to (root-id room)})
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
    (fn [{:keys [room conn chat st]}]
      ;; the fix: a :run or :world wallet names where it refunds (here the Room's root)
      (let [w (random-uuid) r (run-entity! conn chat :running) to (root-id room)]
        (open! st {:id w :purpose :world :owner [:chat/id chat] :refund-to to})
        (open! st {:id w :purpose :world :owner [:chat/id chat] :refund-to to})
        (open! st {:id w :purpose :world :refund-to to})       ; owner omitted: not compared
        (open! st {:id w :purpose :hold})                      ; purpose conflict
        (open! st {:id w :purpose :world :owner [:run/id r] :refund-to to})  ; owner conflict
        (open! st {:id w :purpose :world :owner [:run/id (random-uuid)] :refund-to to})  ; owner unknown
        (open! st {:id (random-uuid) :purpose :world :owner [:run/id (random-uuid)] :refund-to to})  ; new wallet, owner unknown
        (open! st {:id (random-uuid) :purpose :bogus})
        (open! st {:id (random-uuid) :purpose :run :refund-to to})  ; a :run wallet names its Run
        (open! st {:id (random-uuid) :purpose :run :owner [:run/id r] :refund-to to})
        (open! st {:id r :purpose :run :owner [:run/id r] :refund-to to})
        (open! st {:id r :purpose :run :owner [:run/id r] :refund-to to})
        (open! st {:id kontor/source-id :purpose :room})))))

(defn allocations
  "Run allocation: a committed grant, its exact replay and a replay with another vector, replays
  whose wallet is missing or has another purpose or owner,
  a terminal Run, a short parent, a wallet that exists without its grant (with another name: refused;
  identical to the one the allocation asserts: Datahike re-asserts it as a no-op and the grant
  commits), a request without an effective date, an owner that is not a Run."
  []
  (with-ledger-room
    (fn [{:keys [room conn chat]}]
      (resource/install-unit! room {:symbol dispatch :precision 0})
      (resource/mint! room {:id (random-uuid) :resources {usd 20M dispatch 2M}})
      (let [running (run-entity! conn chat :running)
            ended (run-entity! conn chat :running)
            short (run-entity! conn chat :running)
            opened (run-entity! conn chat :running)
            same (run-entity! conn chat :running)
            undated (run-entity! conn chat :running)]
        (attempt #(resource/allocate-run! room running nil {usd 5M dispatch 1M}))
        (attempt #(resource/allocate-run! room running nil {usd 5M dispatch 1M}))
        (attempt #(resource/allocate-run! room running nil {usd 6M dispatch 1M}))  ; same id, another vector
        ;; the replay path's wallet checks (allocate-run!'s transfer, another wallet spec)
        (let [rs (#'resource/resource-store! room)
              xfer {:id (resource/allocation-id running) :kind :grant :source (root room)
                    :destination (ref running) :resources {usd 5M dispatch 1M}
                    :effective-date (:run/started-at (dh/pull @conn [:run/started-at] [:run/id running]))}
              wallet {:id running :purpose :run :owner [:run/id running] :name (str "Run " running)
                      :refund-to (root-id room)}]
          (attempt #(store/-allocate-resource-wallet! rs wallet xfer))                          ; exact: duplicate
          (attempt #(store/-allocate-resource-wallet! rs (assoc wallet :id (random-uuid)) xfer)) ; wallet missing
          (attempt #(store/-allocate-resource-wallet! rs (assoc wallet :purpose :world) xfer))   ; purpose conflict
          (attempt #(store/-allocate-resource-wallet! rs (assoc wallet :owner [:run/id ended]) xfer)))  ; owner conflict
        (dh/transact conn [{:run/id ended :run/status :completed}])
        (attempt #(resource/allocate-run! room ended nil {usd 1M}))
        (attempt #(resource/allocate-run! room short nil {usd 100M}))
        (attempt #(store/-open-resource-wallet! (#'resource/resource-store! room)
                                                {:id opened :purpose :run :owner [:run/id opened]
                                                 :refund-to (root-id room)}))
        (attempt #(resource/allocate-run! room opened nil {usd 1M}))
        ;; the wallet exists exactly as allocate-run! would assert it (its name included)
        (attempt #(store/-open-resource-wallet! (#'resource/resource-store! room)
                                                {:id same :purpose :run :owner [:run/id same]
                                                 :name (str "Run " same) :refund-to (root-id room)}))
        (attempt #(resource/allocate-run! room same nil {usd 1M}))
        ;; the allocation path builds the transfer itself (no clock): an omitted date is refused
        (attempt #(store/-allocate-resource-wallet!
                   (#'resource/resource-store! room)
                   {:id undated :purpose :run :owner [:run/id undated] :name (str "Run " undated)
                    :refund-to (root-id room)}
                   {:id (resource/allocation-id undated) :kind :grant :source (root room) :destination (ref undated)
                    :resources {usd 1M}}))
        ;; through the store: a wallet owned by the Room's chat is not a Run allocation
        (let [w (random-uuid)]
          (attempt #(store/-allocate-resource-wallet!
                     (#'resource/resource-store! room)
                     {:id w :purpose :run :owner [:chat/id chat] :refund-to (root-id room)}
                     {:id (resource/allocation-id w) :kind :grant :source (root room) :destination (ref w)
                      :resources {usd 1M} :effective-date (java.util.Date.)})))))))

;; Kontor's install-unit! upserts the commodity's name and precision: a no-op when equal, an
;; update while no posting uses it, refused (immutable history) once one does
(defn units
  "Re-installing a unit with the same, another, and then (after a posting) another definition."
  []
  (with-ledger-room
    (fn [{:keys [room]}]
      (resource/install-unit! room {:symbol dispatch :precision 0})
      (resource/install-unit! room {:symbol dispatch :precision 0})
      (attempt #(resource/install-unit! room {:symbol dispatch :precision 2}))
      (attempt #(resource/install-unit! room {:symbol dispatch :name "Dispatches" :precision 2}))
      (resource/mint! room {:id (random-uuid) :resources {usd 3M dispatch 1.5M}})
      (attempt #(resource/install-unit! room {:symbol dispatch :name "Dispatches" :precision 3}))
      (attempt #(resource/install-unit! room {:symbol dispatch :name "Dispatches" :precision 2}))
      ;; the Room's own unit, installed with a name; omitting it names the unit by its symbol
      (attempt #(resource/install-unit! room {:symbol usd :name "Micro US dollars" :precision 0}))
      (attempt #(resource/install-unit! room {:symbol usd :precision 0})))))

(defn actors
  "Audited transfers: an actor is part of the command; Kontor resolves it to its entity, so two
  spellings of one actor are the same command and a dropped or another actor is a conflict."
  []
  (with-ledger-room
    (fn [{:keys [room conn st]}]
      (actor/register-actor! conn {:uid "ops" :name "Operations" :kind :system})
      (actor/register-actor! conn {:uid "audit" :name "Audit" :kind :system})
      (resource/mint! room {:id (random-uuid) :resources {usd 20M} :actor "ops"})
      (let [w (random-uuid) g (random-uuid) c (random-uuid)
            e1 #inst "2026-11-22T10:00:00.000-00:00"
            grant {:id g :kind :grant :source (root room) :destination (ref w) :resources {usd 5M}
                   :effective-date e1 :actor "ops"}]
        (open! st {:id w :purpose :world :refund-to (root-id room)})
        (xfer! st grant)
        (xfer! st grant)
        (xfer! st (assoc grant :actor [:kontor.actor/uid "ops"]))  ; the same entity
        (xfer! st (dissoc grant :actor))                          ; the audited actor dropped
        (xfer! st (assoc grant :actor "audit"))
        (xfer! st {:id c :kind :consume :source (ref w) :destination kontor/sink-account
                   :resources {usd 1M} :actor :audit})
        (xfer! st {:id c :kind :consume :source (ref w) :destination kontor/sink-account
                   :resources {usd 1M} :actor "audit"})))))

(defn fork-route
  "A fork's wallet through `dvergr.system.forks`' route to the ledger (grant!/return!'s two calls,
  with fixed dates): replays of the grant and the return are duplicates, other payloads conflicts."
  []
  (with-ledger-room
    (fn [{:keys [room]}]
      (resource/mint! room {:id (random-uuid) :resources {usd 10M}})
      (let [fst (#'forks/ledger-store room)
            fid (random-uuid)
            wid (forks/wallet-id fid)
            e1 #inst "2026-11-22T10:00:00.000-00:00" e2 #inst "2026-11-22T11:00:00.000-00:00"
            wallet {:id wid :purpose :world :name (str "fork " fid) :refund-to (root-id room)}
            grant {:id (forks/grant-transfer-id fid) :kind :grant :source (root room) :destination (ref wid)
                   :resources {usd 2M} :effective-date e1}
            ;; `forks/return-transfer-id` is gone with the fix: a local stable id, as it was
            ret {:id (java.util.UUID/nameUUIDFromBytes (.getBytes (pr-str [fid :return]) "UTF-8"))
                 :kind :return :source (ref wid) :destination (root room)
                 :resources {usd 2M} :effective-date e2}]
        (open! fst wallet)
        (xfer! fst grant)
        (open! fst wallet)
        (xfer! fst grant)
        (xfer! fst (assoc grant :resources {usd 3M}))
        (xfer! fst (assoc grant :effective-date e2))   ; a re-run grant! reads its clock anew
        (xfer! fst ret)
        (xfer! fst ret)
        (xfer! fst (assoc ret :resources {usd 1M}))))))

;; ---------------------------------------------------------------------------
;; Stage 0b: dispatch accounting through the real paths (reservation_test's helpers and fixture)

(defn- rt [sym] @(requiring-resolve (symbol "dvergr.model.reservation-test" (name sym))))

(defn- with-registry
  "reservation_test's :each fixture (the shipped model registry), around `f`."
  [f]
  (require 'dvergr.model.reservation-test)
  ((clojure.test/join-fixtures (:clojure.test/each-fixtures (meta (find-ns 'dvergr.model.reservation-test)))) f))

(defn hold-strand-fixed
  "hold-strand on the fix: a Run's dispatch settles at 1200 of a 5000 bound (the settlement consumes
  1200 and returns the rest, S1: no hold), a later charge of 500 debits the Run's wallet, and the
  Run's finish closes it: the seal returns what is left to the Room's root."
  []
  (with-registry
    #((rt 'with-funded-run)
      2M 1000000M
      (fn [_room _run-id]
        (let [request (rt 'request)
              request-fn (requiring-resolve 'dvergr.model.gateway/*request-fn*)
              request! (requiring-resolve 'dvergr.model.gateway/request!)]
          (with-bindings {request-fn (fn [_] {:status 200})
                          #'dispatch-acct/*dispatches* (atom [])
                          #'dispatch-acct/*dispatch-bound* 5000M}
            (request! request)
            (dispatch-acct/settle-dispatches! 1200M)
            (resource/charge-spend! 500M)))))))

(defn late-release-fixed
  "late-release on the fix: a funded fork world's model call settles at 1200; its release (3800)
  fails before the store; the fork is discarded (its world completes, its close is requested)
  while the dispatch lease keeps the wallet closing; the fault clears and the owner reconciles:
  the release lands in the wallet, the lease ends, and the seal returns everything to the root."
  []
  (with-registry
    (fn []
      (let [[room conn] ((requiring-resolve 'dvergr.resource.authority-test/ledger-room))
            request (rt 'request)
            request-fn (requiring-resolve 'dvergr.model.gateway/*request-fn*)
            request! (requiring-resolve 'dvergr.model.gateway/request!)
            fork-room (requiring-resolve 'dvergr.discourse/fork-room)
            fork-handle (requiring-resolve 'dvergr.discourse/fork-handle)
            discard (requiring-resolve 'dvergr.discourse/discard)
            v2-world (requiring-resolve 'org.replikativ.spindel.v2.core/*world*)]
        (try
          (resource/install-unit! room {:symbol dispatch :name "Native model dispatch admission" :precision 0})
          (resource/mint! room {:id (random-uuid) :resources {usd 10000M dispatch 2M}})
          (let [child (fork-room room {:isolation :ctx :fork-opts {:grant {usd 6000M dispatch 1M}}})
                wid (forks/wallet-id (:id (fork-handle child)))
                owner (dispatch-acct/make-dispatch-owner)
                fail? (atom true)]
            ((rt 'with-transfer-fault)
             room
             (fn [commit! command]
               (if (and @fail? (= :return (:kind command)))
                 (throw (java.io.IOException. "store unavailable"))
                 (commit!)))
             (fn []
               (with-bindings {v2-world (:ctx child)
                               #'resource/*model-scope* {:dispatch-owner owner}
                               #'dispatch-acct/*dispatch-bound* 5000M
                               request-fn (constantly {:status 200})}
                 (attempt #(dispatch-acct/call-with-dispatch-accounting!
                            (fn [] (request! request) (dispatch-acct/settle-dispatches! 1200M)))))
               (discard child)
               (reset! fail? false)
               (dispatch-acct/reconcile-dispatch-owner! owner room wid)))
            (lifecycle/await-closed! room wid 10000))
          (finally
            (kontor-governance/ungovern! conn)
            (d/close-room! room)))))))

(defn zero-remainder-fixed
  "zero-remainder on the fix: a fork world spends its whole grant (a charge in the world) and is
  discarded: its seal returns nothing."
  []
  (let [[room conn] ((requiring-resolve 'dvergr.resource.authority-test/ledger-room))
        fork-room (requiring-resolve 'dvergr.discourse/fork-room)
        fork-handle (requiring-resolve 'dvergr.discourse/fork-handle)
        discard (requiring-resolve 'dvergr.discourse/discard)
        v2-world (requiring-resolve 'org.replikativ.spindel.v2.core/*world*)]
    (try
      (resource/mint! room {:id (random-uuid) :resources {usd 1000M}})
      (let [child (fork-room room {:isolation :ctx :fork-opts {:grant {usd 300M}}})
            wid (forks/wallet-id (:id (fork-handle child)))]
        (with-bindings {v2-world (:ctx child)} (resource/charge-spend! 300M))
        (discard child)
        (lifecycle/await-closed! room wid 10000))
      (finally
        (kontor-governance/ungovern! conn)
        (d/close-room! room)))))

(defn nested-fixed
  "A Run and a child Run funded from it: the parent's close waits on the child's refund lease;
  the child's seal returns its rest to the parent, then the parent's seal returns everything to
  the Room's root, leaves first."
  []
  (with-ledger-room
    (fn [{:keys [room conn chat]}]
      (resource/mint! room {:id (random-uuid) :resources {usd 1000M}})
      (let [p (run-entity! conn chat :running)
            c (run-entity! conn chat :running)]
        (resource/allocate-run! room p nil {usd 600M})
        (resource/allocate-run! room c p {usd 200M})
        (lifecycle/close-wallet! room p)
        (lifecycle/close-wallet! room c)
        (lifecycle/await-closed! room c 10000)
        (lifecycle/await-closed! room p 10000)))))

(defn refused-for-good-fixed
  "A settlement the store refuses for good (the release, definitively): it keeps its dispatch
  lease, so the Run's wallet stays closing after its finish; a restart (custody gone) and the
  next admission's recovery forfeit the reservation's remainder and seal the wallet."
  []
  (with-registry
    #((rt 'with-funded-run)
      2M 10000M
      (fn [room run-id]
        (let [request (rt 'request)
              request-fn (requiring-resolve 'dvergr.model.gateway/*request-fn*)
              request! (requiring-resolve 'dvergr.model.gateway/request!)
              restart! (requiring-resolve 'dvergr.resource.lifecycle-support/restart!)
              recover! (requiring-resolve 'dvergr.resource.recovery/ensure-ledger-recovered!)
              owner (dispatch-acct/make-dispatch-owner)]
          ((rt 'with-transfer-fault)
           room
           (fn [commit! command]
             (if (= :return (:kind command))
               (throw (ex-info "Settlement refused" {:type :kontor.resource/insufficient}))
               (commit!)))
           (fn []
             (with-bindings {#'resource/*model-scope* (assoc resource/*model-scope* :dispatch-owner owner)
                             #'dispatch-acct/*dispatch-bound* 5000M
                             request-fn (constantly {:status 200})}
               (attempt (fn [] (dispatch-acct/call-with-dispatch-accounting!
                                (fn [] (request! request) (dispatch-acct/settle-dispatches! 1200M))))))
             ;; the Run's finish: its owner reconciles to the deadline (the record keeps its lease),
             ;; its wallet closes and waits; then the process restarts
             (with-bindings {#'lifecycle/*close-await-ms* 300}
               (dispatch-acct/reconcile-dispatch-owner! owner room run-id))
             (lifecycle/close-wallet! room run-id)
             (lifecycle/await-closed! room run-id 300)
             (restart!)))
          ;; the next admission recovers the ledger: the reservation is forfeited, the wallet sealed
          (recover! room)
          (lifecycle/await-closed! room run-id 10000))))))

(defn refused-reserve
  "A Run's model call whose bound (5000) exceeds its wallet (1000): Kontor refuses the
  reservation for insufficient balance, the code marks the slot refused (a definite answer, not a
  lost acknowledgement), and the record settles with no settlement command submitted."
  []
  (with-registry
    #((rt 'with-funded-run)
      2M 1000M
      (fn [_room _run-id]
        (let [request (rt 'request)
              request-fn (requiring-resolve 'dvergr.model.gateway/*request-fn*)
              request! (requiring-resolve 'dvergr.model.gateway/request!)]
          (with-bindings {request-fn (fn [_] {:status 200})
                          #'dispatch-acct/*dispatches* (atom [])
                          #'dispatch-acct/*dispatch-bound* 5000M}
            (attempt (fn [] (request! request)))
            (attempt (fn [] (dispatch-acct/settle-dispatches! 0M)))))))))

;; ---------------------------------------------------------------------------
;; Generation

(def tests
  "[name source test-var], recorded on the ledger fix (9d53d5a3)"
  [["ledger-view" "test/dvergr/resource/ledger_test.clj:86 view-is-pinned-and-balances-match-kontor"
    'dvergr.resource.ledger-test/view-is-pinned-and-balances-match-kontor]
   ["reservation-settlement-lost-ack" "test/dvergr/model/reservation_test.clj:103 settlement-lost-ack-retains-the-original-ledger-commands"
    'dvergr.model.reservation-test/settlement-lost-ack-retains-the-original-ledger-commands]
   ["reservation-reserve-lost-ack" "test/dvergr/model/reservation_test.clj:128 reserve-lost-ack-is-retained-and-does-not-become-provider-spend"
    'dvergr.model.reservation-test/reserve-lost-ack-is-retained-and-does-not-become-provider-spend]
   ["fork-grant-return" "test/dvergr/system/fork_lifecycle_test.clj:78 a-granted-fork-owns-a-wallet-and-returns-it"
    'dvergr.system.fork-lifecycle-test/a-granted-fork-owns-a-wallet-and-returns-it]
   ["fork-budgets" "test/dvergr/system/fork_lifecycle_test.clj:109 budgets-are-conserved-over-fork-merge-discard-and-stop"
    'dvergr.system.fork-lifecycle-test/budgets-are-conserved-over-fork-merge-discard-and-stop]
   ["fork-daemon-stop" "test/dvergr/system/fork_lifecycle_test.clj:221 a-daemon-stop-returns-fork-wallets-and-leaves-forks-to-boot"
    'dvergr.system.fork-lifecycle-test/a-daemon-stop-returns-fork-wallets-and-leaves-forks-to-boot]
   ["rt-owner-unwind" "test/dvergr/model/reservation_test.clj:149 original-owner-retains-a-call-after-unwind-and-seals-admission"
    'dvergr.model.reservation-test/original-owner-retains-a-call-after-unwind-and-seals-admission]
   ["rt-admission-ack-loss" "test/dvergr/model/reservation_test.clj:184 admission-only-ack-loss-retains-identity-without-ever-entering-http"
    'dvergr.model.reservation-test/admission-only-ack-loss-retains-identity-without-ever-entering-http]
   ["rt-refusal-refund" "test/dvergr/model/reservation_test.clj:209 refusal-refund-failure-closes-the-untransferred-response"
    'dvergr.model.reservation-test/refusal-refund-failure-closes-the-untransferred-response]
   ["rt-nested-calls" "test/dvergr/model/reservation_test.clj:255 nested-model-calls-have-independent-settlement-plans"
    'dvergr.model.reservation-test/nested-model-calls-have-independent-settlement-plans]
   ["rt-refused-settlement" "test/dvergr/model/reservation_test.clj:273 a-refused-settlement-command-remains-an-outstanding-obligation"
    'dvergr.model.reservation-test/a-refused-settlement-command-remains-an-outstanding-obligation]
   ["rt-answer-consumes" "test/dvergr/model/reservation_test.clj:378 the-answer-settles-its-reservation-by-consuming-its-cost"
    'dvergr.model.reservation-test/the-answer-settles-its-reservation-by-consuming-its-cost]
   ["rt-ambiguous" "test/dvergr/model/reservation_test.clj:470 an-ambiguous-dispatch-keeps-its-reservation"
    'dvergr.model.reservation-test/an-ambiguous-dispatch-keeps-its-reservation]
   ["rt-refused-dispatch" "test/dvergr/model/reservation_test.clj:481 a-refused-dispatch-returns-its-reservation-at-once"
    'dvergr.model.reservation-test/a-refused-dispatch-returns-its-reservation-at-once]
   ["at-charge-scope" "test/dvergr/resource/authority_test.clj:243 a-charge-scope-debits-each-charge-once"
    'dvergr.resource.authority-test/a-charge-scope-debits-each-charge-once]
   ["at-charge-race" "test/dvergr/resource/authority_test.clj:292 a-charge-takes-what-another-writer-left"
    'dvergr.resource.authority-test/a-charge-takes-what-another-writer-left]
   ["bt-reservations-settlements" "test/dvergr/agent/budget_test.clj:70 actual-reservations-settlements-and-charges-count-once"
    'dvergr.agent.budget-test/actual-reservations-settlements-and-charges-count-once]])

(def written
  [["neg-vectors" "formal/gen scenarios/vectors" vectors]
   ["neg-receipts" "formal/gen scenarios/receipts" receipts]
   ["neg-accounts" "formal/gen scenarios/accounts" accounts]
   ["neg-allocations" "formal/gen scenarios/allocations" allocations]
   ["units" "formal/gen scenarios/units" units]
   ["actors" "formal/gen scenarios/actors" actors]
   ["fork-route" "formal/gen scenarios/fork-route" fork-route]
   ["refused-reserve" "formal/gen scenarios/refused-reserve (reservation_test helpers)" refused-reserve]
   ["hold-strand-fixed" "formal/gen scenarios/hold-strand-fixed (reservation_test helpers)" hold-strand-fixed]
   ["late-release-fixed" "formal/gen scenarios/late-release-fixed (authority_test and reservation_test helpers)" late-release-fixed]
   ["zero-remainder-fixed" "formal/gen scenarios/zero-remainder-fixed (authority_test helpers)" zero-remainder-fixed]
   ["nested-fixed" "formal/gen scenarios/nested-fixed" nested-fixed]
   ["refused-for-good-fixed" "formal/gen scenarios/refused-for-good-fixed (reservation_test helpers)" refused-for-good-fixed]])

(defn- write-all! [dir name source raw]
  (let [sks (rec/stores raw)]
    (vec (for [[i sk] (map-indexed vector sks)]
           (rec/write-fixture! dir (if (= 1 (count sks)) name (str name "-" (inc i)))
                               (rec/fixture name source raw sk))))))

(defn generate!
  "Every fixture, or only those named in `only` (scenario names, as in `tests` and `written`)."
  ([dir] (generate! dir nil))
  ([dir only]
   (let [pick (fn [rows] (if (seq only) (filter #((set only) (first %)) rows) rows))]
     (doseq [n (distinct (map (comp symbol namespace #(nth % 2)) tests))] (require n))
     (concat
      (for [[name source v] (pick tests)
            :let [{:keys [log counters]} (rec/run-test-var (resolve v))]]
        (do (when (pos? (+ (:fail counters) (:error counters)))
              (throw (ex-info "a recorded test failed" {:test v :counters counters})))
            (write-all! dir name source log)))
      (for [[name source f] (pick written)]
        (write-all! dir name source (rec/with-recorder {} f)))))))

(defn -main
  "Write the fixtures into `dir`; further arguments name the scenarios to regenerate (default all)."
  [& [dir & only]]
  (doseq [fs (doall (generate! (or dir "formal/test/dvergr/formal/ledger/oracle/post-fix") only))] (doseq [f fs] (println f)))
  (shutdown-agents)
  (System/exit 0))
