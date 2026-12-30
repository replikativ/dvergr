(ns dvergr.resource.ledger-closure-test
  "Every microdollar a wallet is granted eventually returns or is consumed:
   once the owner of a wallet has ended (a Run's finish, a fork's discard and
   its dispatch owner's reconciliation), no wallet below the Room's root —
   the wallet itself, its hold, its dispatch reservations — keeps a balance.

   Two ways it did not before ledger design v4 (formal ledger stage 0b, fixtures `hold-strand` and
   `late-release`):

   - a settled dispatch's hold keeps what the charges that followed did not
     draw: nothing disposes of it (`resource/reconcile-return!` returned only
     the Run's wallet);
   - a fork's return samples its wallet once: a release its dispatch owner
     commits later lands in the returned wallet, and the return cannot be
     retried under its id."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.chat.schema :as chat-schema]
            [dvergr.discourse :as d]
            [dvergr.model.gateway :as gateway]
            [dvergr.resource :as resource]
            [dvergr.resource.dispatch :as dispatch]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.room.store :as room-store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.system.forks :as forks]
            [dvergr.test-support :as ts]
            [kontor.governance :as kontor-governance]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.rooms.settlement :as settlement])
  (:import [java.io IOException]))

(def ^:private usd resource/microdollars)
(def ^:private dispatch resource/model-dispatches)

(defn- ledger-room
  "A Room whose store holds a conserved-resource ledger, with `resources`
   minted into its root wallet."
  [resources]
  (let [id (keyword (str "ledger-closure-" (random-uuid)))
        cfg {:store {:backend :memory :id (random-uuid)} :keep-history? true :schema-flexibility :write}
        chat-id (random-uuid)]
    (dh/create-database cfg)
    (let [conn (dh/connect cfg)]
      (chat-schema/ensure-full-schema! conn)
      (dh/transact conn [(merge (chat-schema/create-chat-entity {:id chat-id :title "ledger closure"})
                                {:room/slug (room-store/room-id->slug id) :room/type :internal})])
      (resource/install-connection! conn id chat-id)
      (let [room (d/make-room {:id id :ctx (rctx/world) :store (datahike-store/make conn)})]
        (resource/install-unit! room {:symbol dispatch :name "Native model dispatch admission" :precision 0})
        (ts/mint! room {:id (random-uuid) :resources resources})
        [room conn]))))

(defn- close! [room conn]
  (doseq [f (d/unsettled-forks room)]
    (try (d/discard f) (catch clojure.lang.ExceptionInfo _ nil)))
  (kontor-governance/ungovern! conn)
  (d/close-room! room)
  (dh/release conn))

(defn- stranded
  "Every wallet below the Room's root that still has something, by purpose:
   `{[purpose wallet-id] {commodity amount}}`."
  [room]
  (let [{:keys [accounts]} (room-store/-resource-read-view (:store room))]
    (into {}
          (keep (fn [[id {:keys [purpose balance]}]]
                  (let [left (into {} (filter (comp pos? val)) balance)]
                    (when (and (contains? #{:run :world :escrow :reservation :hold} purpose) (seq left))
                      [[purpose id] left]))))
          accounts)))

(defn- consumed
  "What the Room's ledger consumed into its sink, by commodity."
  [room]
  (reduce (fn [out {:keys [kind resources]}]
            (if (= :consume kind) (merge-with + out resources) out))
          {} (:transfers (room-store/-resource-read-view (:store room)))))

(def ^:private request
  {:url "https://model.test/v1/chat/completions" :method :post
   :credentials (gateway/static-credentials :test {} #{"https://model.test"})})

(defn- with-store-fault
  "Run `f` with every ledger command `dvergr.resource` submits passed to
   `(fault commit! command)`."
  [room fault f]
  (let [st (:store room)
        wrapped (reify room-store/PResourceStore
                  (-open-resource-wallet! [_ spec] (room-store/-open-resource-wallet! st spec))
                  (-install-resource-unit! [_ spec] (room-store/-install-resource-unit! st spec))
                  (-allocate-resource-wallet! [_ wallet transfer] (room-store/-allocate-resource-wallet! st wallet transfer))
                  (-resource-balance [_ account] (room-store/-resource-balance st account))
                  (-resource-receipt [_ id] (room-store/-resource-receipt st id))
                  (-mark! [_ id] (room-store/-mark! st id))
                  (-marked? [_ id] (room-store/-marked? st id))
                  (-transfer-resources! [_ command] (fault #(room-store/-transfer-resources! st command) command)))]
    (with-redefs-fn {(ns-resolve 'dvergr.resource 'resource-store!) (constantly wrapped)} f)))

;; ---------------------------------------------------------------------------
;; Bug 1: a hold is never disposed

(deftest a-finished-runs-hold-keeps-nothing
  ;; A funded protocol Run makes one model call the way `dvergr.model.chat`
  ;; does: its dispatch reserves a bound of 5000, the answer's usage costs
  ;; 1200. Its settlement consumes the 1200 and releases 3800 (design v4,
  ;; S1: nothing is held, and the consumers of a settled answer —
  ;; `chat.context/account-usage!`, `resource/charge-usage!` — do not charge
  ;; it again). A further charge of 500 (`charge-spend!`) is a charge of its
  ;; own, from the Run's wallet. The Run's host finish reconciles its
  ;; dispatch owner and returns its wallet (`program/finish-run!`).
  (doseq [[why charged] [["a further charge follows the settled call" 500M]
                         ["the Run ends after its settled call" nil]]]
    (testing why
      (let [[room conn] (ledger-room {usd 1000000M dispatch 2M})
            team (roster/make-agent (roster/make-roster)
                                    {:id :candidate :model-policy {:provider :test :model "stub"}
                                     :program {:kind :llm :max-model-steps 1}})
            protocol {:run (fn [_]
                             (binding [dispatch/*dispatch-bound* 5000M
                                       gateway/*request-fn* (constantly {:status 200})]
                               (dispatch/with-dispatch-accounting
                                 (gateway/request! request)
                                 (dispatch/settle-dispatches! 1200M)))
                             (when charged (resource/charge-spend! charged))
                             {:done true})}]
        (try
          (let [handle (spindel/with-world (:ctx room)
                         (program/hire-prepared-in! room room team :candidate
                                                    {:task "one model call" :settlement :discard
                                                     :resources {usd 1000000M dispatch 2M}}
                                                    nil protocol))
                result (spindel/with-world (:ctx room)
                         (try (spindel/value (program/owned-result handle) 30000 ::timeout)
                              (catch Throwable t t)))
                run-id (program/run-id handle)]
            (is (= :completed (:run/status result)) (pr-str result))
            (is (= {} (resource/run-balance room run-id)) "the Run's wallet returned")
            (is (= {} (stranded room))
                "the Run's hold, reservation and wallet keep nothing once it has finished")
            (is (= (+ 1200M (or charged 0M)) (get (consumed room) usd))
                "the settlement paid the call's usage once, the further charge its own"))
          (finally (close! room conn)))))))

;; ---------------------------------------------------------------------------
;; Bug 2: a fork's return is not fenced against a late release

(deftest a-discarded-forks-grant-returns-whole-after-its-owner-reconciles
  ;; A granted fork's model call: its reservation settles by consuming 1200
  ;; and releasing 3800; the release is refused before it commits, so the
  ;; call exits with its owner keeping it. The fork is discarded (its wallet
  ;; returns), then the owner reconciles (`program/finish-run!` does this
  ;; after the Run's program, which may have discarded the fork, returned).
  (let [[room conn] (ledger-room {usd 10000M dispatch 2M})]
    (try
      (let [child (d/fork-room room {:isolation :ctx :fork-opts {:grant {usd 6000M dispatch 1M}}})
            fork-id (:id (d/fork-handle child))
            owner (dispatch/make-dispatch-owner)
            fail? (atom true)]
        (with-store-fault
          room
          (fn [commit! command]
            (if (and @fail? (= :return (:kind command)))
              (throw (IOException. "store unavailable"))
              (commit!)))
          (fn []
            (spindel/with-world (:ctx child)
              (binding [resource/*model-scope* {:dispatch-owner owner} dispatch/*dispatch-bound* 5000M gateway/*request-fn* (constantly {:status 200})]
                (is (thrown? clojure.lang.ExceptionInfo
                             (dispatch/with-dispatch-accounting
                               (gateway/request! request)
                               (dispatch/settle-dispatches! 1200M))))))
            (is (= [:exited] (map :phase (vals (:calls @owner))))
                "the owner keeps the unacknowledged release")
            (d/discard child)
            (testing "the discarded fork's wallet waits for its owner's release"
              (is (= :closing (lifecycle/closure-state (forks/wallet-id fork-id))))
              (is (= {:state :pending} (lifecycle/await-closed! room (forks/wallet-id fork-id) 50))))
            (reset! fail? false)
            (dispatch/reconcile-dispatch-owner! owner room (forks/wallet-id fork-id))))
        ;; the release of its last lease hands the wallet to its ledger's
        ;; close worker (design v4 §5): the seal is asynchronous
        (is (= :sealed (:state (lifecycle/await-closed! room (forks/wallet-id fork-id) 10000))))
        (is (= :complete (:reservation-reconciliation (dispatch/dispatch-accounting-state owner))))
        (is (= {} (stranded room))
            "the fork's wallet, hold and reservation keep nothing once its owner reconciled")
        (is (= 1200M (get (consumed room) usd)) "the settlement consumed the usage, nothing more")
        (is (= {usd 8800M dispatch 1M} (resource/balance room))
            "the fork's 4800 and its unused admission returned to the root")
        (testing "returning the fork's wallet again is idempotent"
          (is (nil? (try (forks/return! fork-id) nil (catch Throwable t t))))
          (is (= :sealed (:state (lifecycle/await-closed! room (forks/wallet-id fork-id) 10000))))
          (is (= {usd 8800M dispatch 1M} (resource/balance room)))))
      (finally (close! room conn)))))

;; ---------------------------------------------------------------------------
;; A fork whose world ends before its wallet's custody began

(deftest a-fork-discarded-before-its-grant-still-closes-its-wallet
  ;; the fork's construction pauses after its room exists and before its
  ;; grant. Settle the unpublished child at the layer while its parent's
  ;; constructor is still active. An ordinary Room discard joins the
  ;; constructor first, so it cannot exercise a grant after settlement.
  (let [[room conn] (ledger-room {usd 10000M dispatch 2M})]
    (try
      (let [parent (d/fork-room room {:isolation :ctx})
            entered (promise) go (promise) hooked (promise)
            grant forks/grant!
            settled forks/settled!]
        (with-redefs-fn {#'forks/grant! (fn [ledger fork-id parent-world child resources]
                                          (deliver entered [fork-id child])
                                          (when-not (deref go 10000 false)
                                            (throw (ex-info "Late grant was not released" {})))
                                          (grant ledger fork-id parent-world child resources))
                         #'forks/settled! (fn [operation fork-id & more]
                                            (let [r (apply settled operation fork-id more)]
                                              (deliver hooked fork-id)
                                              r))}
          (fn []
            (let [built (future (try (d/fork-room parent {:isolation :ctx :fork-opts {:grant {usd 3000M}}})
                                     (catch Throwable t t)))
                  [fork-id child] (deref entered 10000 nil)
                  discarded (future (settlement/settle! (get @@#'settlement/scopes child) :discard {:deadline-ms 10000}))]
              (try
                (is (true? (spindel/await-complete child 10000 false))
                    "the fork's world completed before its wallet's custody began")
                (is (= fork-id (deref hooked 10000 nil))
                    "its settlement hook ran before the grant, and found no wallet to close")
                (deliver go true)
                (finally (deliver go false)))
              (is (instance? Throwable (deref built 10000 ::timeout)) "a closed fork is never published")
              (is (= :discarded (:status (deref discarded 10000 nil))))
              (is (= :sealed (:state (lifecycle/await-closed! room (forks/wallet-id fork-id) 10000))))
              (is (nil? (lifecycle/closure-state (forks/wallet-id fork-id))) "nothing is retained")))))
      (is (= {} (stranded room)))
      (is (= {usd 10000M dispatch 2M} (resource/balance room)))
      (finally (close! room conn)))))

(deftest a-grant-to-a-world-that-already-completed-closes-its-wallet
  ;; the order-independence itself: custody that begins after its owner (the
  ;; fork's world) ended is closed by that end all the same, with no
  ;; settlement hook to ask for it
  (let [[room conn] (ledger-room {usd 10000M dispatch 2M})]
    (try
      (let [fork-id (random-uuid)
            w (spindel/fork! (:ctx room))]
        (spindel/release-world! w)
        (is (true? (spindel/await-complete w 10000 false)))
        ;; the funding commits; recording it in the released world then fails
        (is (thrown? clojure.lang.ExceptionInfo (forks/grant! room fork-id (:ctx room) w {usd 3000M})))
        (is (= :sealed (:state (lifecycle/await-closed! room (forks/wallet-id fork-id) 10000))))
        (is (nil? (lifecycle/closure-state (forks/wallet-id fork-id))) "nothing is retained"))
      (is (= {} (stranded room)))
      (is (= {usd 10000M dispatch 2M} (resource/balance room)))
      (finally (close! room conn)))))
