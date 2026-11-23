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
        (open! st {:id (random-uuid) :purpose :world :owner [:run/id (random-uuid)]})  ; new wallet, owner unknown
        (open! st {:id (random-uuid) :purpose :bogus})
        (open! st {:id (random-uuid) :purpose :run})           ; a :run wallet names its Run
        (open! st {:id (random-uuid) :purpose :run :owner [:run/id r]})
        (open! st {:id r :purpose :run :owner [:run/id r]})
        (open! st {:id r :purpose :run :owner [:run/id r]})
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
              wallet {:id running :purpose :run :owner [:run/id running] :name (str "Run " running)}]
          (attempt #(store/-allocate-resource-wallet! rs wallet xfer))                          ; exact: duplicate
          (attempt #(store/-allocate-resource-wallet! rs (assoc wallet :id (random-uuid)) xfer)) ; wallet missing
          (attempt #(store/-allocate-resource-wallet! rs (assoc wallet :purpose :world) xfer))   ; purpose conflict
          (attempt #(store/-allocate-resource-wallet! rs (assoc wallet :owner [:run/id ended]) xfer)))  ; owner conflict
        (dh/transact conn [{:run/id ended :run/status :completed}])
        (attempt #(resource/allocate-run! room ended nil {usd 1M}))
        (attempt #(resource/allocate-run! room short nil {usd 100M}))
        (attempt #(store/-open-resource-wallet! (#'resource/resource-store! room)
                                                {:id opened :purpose :run :owner [:run/id opened]}))
        (attempt #(resource/allocate-run! room opened nil {usd 1M}))
        ;; the wallet exists exactly as allocate-run! would assert it (its name included)
        (attempt #(store/-open-resource-wallet! (#'resource/resource-store! room)
                                                {:id same :purpose :run :owner [:run/id same]
                                                 :name (str "Run " same)}))
        (attempt #(resource/allocate-run! room same nil {usd 1M}))
        ;; the allocation path builds the transfer itself (no clock): an omitted date is refused
        (attempt #(store/-allocate-resource-wallet!
                   (#'resource/resource-store! room)
                   {:id undated :purpose :run :owner [:run/id undated] :name (str "Run " undated)}
                   {:id (resource/allocation-id undated) :kind :grant :source (root room) :destination (ref undated)
                    :resources {usd 1M}}))
        ;; through the store: a wallet owned by the Room's chat is not a Run allocation
        (let [w (random-uuid)]
          (attempt #(store/-allocate-resource-wallet!
                     (#'resource/resource-store! room)
                     {:id w :purpose :run :owner [:chat/id chat]}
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
        (open! st {:id w :purpose :world})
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
            wallet {:id wid :purpose :world :name (str "fork " fid)}
            grant {:id (forks/grant-transfer-id fid) :kind :grant :source (root room) :destination (ref wid)
                   :resources {usd 2M} :effective-date e1}
            ret {:id (forks/return-transfer-id fid) :kind :return :source (ref wid) :destination (root room)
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

(defn hold-strand
  "A Run's dispatch settles as a hold of 1200 (the rest released); a charge draws 500 of it; the
  Run returns its wallet the way its finish does (`reconcile-return!`). What the charge did not
  draw stays in the hold wallet: nothing returns it."
  []
  (with-registry
    #((rt 'with-funded-run)
      2M 1000000M
      (fn [room run-id]
        (let [request (rt 'request)
              request-fn (requiring-resolve 'dvergr.model.gateway/*request-fn*)
              request! (requiring-resolve 'dvergr.model.gateway/request!)]
          (with-bindings {request-fn (fn [_] {:status 200})
                          #'resource/*dispatches* (atom [])
                          #'resource/*dispatch-bound* 5000M}
            (request! request)
            (resource/settle-dispatches! 1200M)
            (resource/charge-spend! 500M))
          (resource/reconcile-return! room run-id nil (atom :allocated)))))))

(defn late-release
  "A funded fork world's model call: its reservation settles as a hold and a release, and the
  release fails (the store refuses before committing); the call exits, its owner keeps it. The
  fork is discarded: `forks/return!` returns what the wallet has. Then the owner's
  `reconcile-dispatch-owner!` retries the release, which lands in the returned fork wallet."
  []
  (with-registry
    (fn []
      (let [[room conn] ((requiring-resolve 'dvergr.resource.authority-test/ledger-room))
            request (rt 'request)
            request-fn (requiring-resolve 'dvergr.model.gateway/*request-fn*)
            request! (requiring-resolve 'dvergr.model.gateway/request!)
            fork-room (requiring-resolve 'dvergr.discourse/fork-room)
            discard (requiring-resolve 'dvergr.discourse/discard)
            v2-world (requiring-resolve 'org.replikativ.spindel.v2.core/*world*)]
        (try
          (resource/install-unit! room {:symbol dispatch :name "Native model dispatch admission" :precision 0})
          (resource/mint! room {:id (random-uuid) :resources {usd 10000M dispatch 2M}})
          (let [child (fork-room room {:isolation :ctx :fork-opts {:grant {usd 6000M dispatch 1M}}})
                owner (resource/make-dispatch-owner)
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
                               #'resource/*dispatch-bound* 5000M
                               request-fn (constantly {:status 200})}
                 (attempt #(resource/with-dispatch-accounting
                             (request! request)
                             (resource/settle-dispatches! 1200M))))
               (discard child)
               (reset! fail? false)
               (resource/reconcile-dispatch-owner! owner))))
          (finally
            (kontor-governance/ungovern! conn)
            (d/close-room! room)))))))

(defn zero-remainder
  "A funded fork world spends its whole grant (a charge in the world), then is discarded:
  `forks/return!` reads nothing and writes nothing, so no receipt shows the return ran (plan w3)."
  []
  (let [[room conn] ((requiring-resolve 'dvergr.resource.authority-test/ledger-room))
        fork-room (requiring-resolve 'dvergr.discourse/fork-room)
        discard (requiring-resolve 'dvergr.discourse/discard)
        v2-world (requiring-resolve 'org.replikativ.spindel.v2.core/*world*)]
    (try
      (resource/mint! room {:id (random-uuid) :resources {usd 1000M}})
      (let [child (fork-room room {:isolation :ctx :fork-opts {:grant {usd 300M}}})]
        (with-bindings {v2-world (:ctx child)} (resource/charge-spend! 300M))
        (discard child))
      (finally
        (kontor-governance/ungovern! conn)
        (d/close-room! room)))))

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
                          #'resource/*dispatches* (atom [])
                          #'resource/*dispatch-bound* 5000M}
            (attempt (fn [] (request! request)))
            (attempt (fn [] (resource/settle-dispatches! 0M)))))))))

;; ---------------------------------------------------------------------------
;; Generation

(def tests
  "[name source test-var]"
  [["ledger-view" "test/dvergr/resource/ledger_test.clj:81 view-is-pinned-and-balances-match-kontor"
    'dvergr.resource.ledger-test/view-is-pinned-and-balances-match-kontor]
   ["reservation-settlement-lost-ack"
    "test/dvergr/model/reservation_test.clj:93 settlement-lost-ack-retains-the-original-ledger-commands"
    'dvergr.model.reservation-test/settlement-lost-ack-retains-the-original-ledger-commands]
   ["reservation-reserve-lost-ack"
    "test/dvergr/model/reservation_test.clj:118 reserve-lost-ack-is-retained-and-does-not-become-provider-spend"
    'dvergr.model.reservation-test/reserve-lost-ack-is-retained-and-does-not-become-provider-spend]
   ["fork-grant-return" "test/dvergr/system/fork_lifecycle_test.clj:68 a-granted-fork-owns-a-wallet-and-returns-it"
    'dvergr.system.fork-lifecycle-test/a-granted-fork-owns-a-wallet-and-returns-it]
   ["fork-budgets" "test/dvergr/system/fork_lifecycle_test.clj:97 budgets-are-conserved-over-fork-merge-discard-and-stop (transfer prefix only)"
    'dvergr.system.fork-lifecycle-test/budgets-are-conserved-over-fork-merge-discard-and-stop]
   ["fork-daemon-stop" "test/dvergr/system/fork_lifecycle_test.clj:202 a-daemon-stop-returns-fork-wallets-and-leaves-forks-to-boot"
    'dvergr.system.fork-lifecycle-test/a-daemon-stop-returns-fork-wallets-and-leaves-forks-to-boot]
   ["rt-owner-unwind" "test/dvergr/model/reservation_test.clj:140 original-owner-retains-a-call-after-unwind-and-seals-admission"
    'dvergr.model.reservation-test/original-owner-retains-a-call-after-unwind-and-seals-admission]
   ["rt-admission-ack-loss" "test/dvergr/model/reservation_test.clj:176 admission-only-ack-loss-retains-identity-without-ever-entering-http"
    'dvergr.model.reservation-test/admission-only-ack-loss-retains-identity-without-ever-entering-http]
   ["rt-refusal-refund" "test/dvergr/model/reservation_test.clj:201 refusal-refund-failure-closes-the-untransferred-response"
    'dvergr.model.reservation-test/refusal-refund-failure-closes-the-untransferred-response]
   ["rt-nested-calls" "test/dvergr/model/reservation_test.clj:248 nested-model-calls-have-independent-settlement-plans"
    'dvergr.model.reservation-test/nested-model-calls-have-independent-settlement-plans]
   ["rt-refused-settlement" "test/dvergr/model/reservation_test.clj:267 a-refused-settlement-command-remains-an-outstanding-obligation"
    'dvergr.model.reservation-test/a-refused-settlement-command-remains-an-outstanding-obligation]
   ["rt-answer-hold-draw" "test/dvergr/model/reservation_test.clj:365 the-answer-settles-its-reservation-and-the-charge-draws-on-it"
    'dvergr.model.reservation-test/the-answer-settles-its-reservation-and-the-charge-draws-on-it]
   ["rt-ambiguous" "test/dvergr/model/reservation_test.clj:391 an-ambiguous-dispatch-keeps-its-reservation"
    'dvergr.model.reservation-test/an-ambiguous-dispatch-keeps-its-reservation]
   ["rt-refused-dispatch" "test/dvergr/model/reservation_test.clj:402 a-refused-dispatch-returns-its-reservation-at-once"
    'dvergr.model.reservation-test/a-refused-dispatch-returns-its-reservation-at-once]
   ["rt-draw-every-hold" "test/dvergr/model/reservation_test.clj:502 a-charge-draws-on-every-hold-before-the-wallet"
    'dvergr.model.reservation-test/a-charge-draws-on-every-hold-before-the-wallet]
   ["rt-replayed-charge" "test/dvergr/model/reservation_test.clj:514 a-replayed-wallet-charge-does-not-draw-a-later-hold"
    'dvergr.model.reservation-test/a-replayed-wallet-charge-does-not-draw-a-later-hold]
   ["at-charge-scope" "test/dvergr/resource/authority_test.clj:234 a-charge-scope-debits-each-charge-once"
    'dvergr.resource.authority-test/a-charge-scope-debits-each-charge-once]
   ["at-charge-race" "test/dvergr/resource/authority_test.clj:280 a-charge-takes-what-another-writer-left"
    'dvergr.resource.authority-test/a-charge-takes-what-another-writer-left]
   ["bt-reservations-holds" "test/dvergr/agent/budget_test.clj:67 actual-reservations-holds-and-charges-count-once"
    'dvergr.agent.budget-test/actual-reservations-holds-and-charges-count-once]])

(def written
  [["neg-vectors" "formal/gen scenarios/vectors" vectors]
   ["neg-receipts" "formal/gen scenarios/receipts" receipts]
   ["neg-accounts" "formal/gen scenarios/accounts" accounts]
   ["neg-allocations" "formal/gen scenarios/allocations" allocations]
   ["units" "formal/gen scenarios/units" units]
   ["actors" "formal/gen scenarios/actors" actors]
   ["fork-route" "formal/gen scenarios/fork-route" fork-route]
   ["hold-strand" "formal/gen scenarios/hold-strand (reservation_test helpers)" hold-strand]
   ["late-release" "formal/gen scenarios/late-release (authority_test and reservation_test helpers)" late-release]
   ["zero-remainder" "formal/gen scenarios/zero-remainder (authority_test helpers)" zero-remainder]
   ["refused-reserve" "formal/gen scenarios/refused-reserve (reservation_test helpers)" refused-reserve]])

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
  (doseq [fs (doall (generate! (or dir "formal/test/dvergr/formal/ledger/oracle") only))] (doseq [f fs] (println f)))
  (shutdown-agents)
  (System/exit 0))
