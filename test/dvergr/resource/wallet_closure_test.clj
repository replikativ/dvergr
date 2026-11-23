(ns dvergr.resource.wallet-closure-test
  "A closable wallet closes through one protocol (design v4 §5): leases hold
   it open while work can still move value into or out of it, a close
   request stops new liability, the release of its last lease hands it to its
   ledger's close worker, and the ledger's seal is the authority. Every
   interleaving here is forced deterministically (redefs, latches); waits on
   the asynchronous seal are `await-closed!`."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [dvergr.agent.run :as run]
            [dvergr.chat.schema :as chat-schema]
            [dvergr.discourse :as d]
            [dvergr.model.gateway :as gateway]
            [dvergr.resource :as resource]
            [dvergr.room.store :as room-store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.runtime.ctx :as rctx]
            [kontor.governance :as kontor-governance])
  (:import [java.io IOException]))

(def ^:private usd resource/microdollars)
(def ^:private dispatch resource/model-dispatches)

(defn- ledger-room [resources]
  (let [id (keyword (str "wallet-closure-" (random-uuid)))
        cfg {:store {:backend :memory :id (random-uuid)} :keep-history? true :schema-flexibility :write}
        chat-id (random-uuid)]
    (dh/create-database cfg)
    (let [conn (dh/connect cfg)]
      (chat-schema/ensure-full-schema! conn)
      (dh/transact conn [(merge (chat-schema/create-chat-entity {:id chat-id :title "wallet closure"})
                                {:room/slug (room-store/room-id->slug id) :room/type :internal})])
      (resource/install-connection! conn id chat-id)
      (let [room (d/make-room {:id id :ctx (rctx/world) :store (datahike-store/make conn)})]
        (resource/install-unit! room {:symbol dispatch :name "Native model dispatch admission" :precision 0})
        (resource/mint! room {:id (random-uuid) :resources resources})
        [room conn]))))

(defn- close! [room conn]
  ;; children before their parents: finish what can finish, until nothing can
  (loop [n 3]
    (when (pos? n)
      (doseq [{:run/keys [id]} (run/active-runs (:id room))]
        (try (run/finish! id :completed) (catch clojure.lang.ExceptionInfo _ nil)))
      (when (seq (run/active-runs (:id room))) (recur (dec n)))))
  (kontor-governance/ungovern! conn)
  (d/close-room! room)
  (dh/release conn))

(defn- view [room] (room-store/-resource-read-view (:store room)))

(defn- stranded [room]
  (into {}
        (keep (fn [[id {:keys [purpose balance]}]]
                (let [left (into {} (filter (comp pos? val)) balance)]
                  (when (and (contains? #{:run :world :escrow :reservation :hold} purpose) (seq left))
                    [[purpose id] left]))))
        (:accounts (view room))))

(defn- consumed [room]
  (reduce (fn [out {:keys [kind resources]}] (if (= :consume kind) (merge-with + out resources) out))
          {} (:transfers (view room))))

(defn- transfers [room] (count (:transfers (view room))))

(defn- start-run!
  "A durable Run `id` (child of `parent` when given) granted `resources`."
  [room resources & [parent]]
  (let [id (random-uuid)
        trigger (d/message :test :_runs "wallet closure" nil {:role :user})]
    (d/post! room trigger)
    (run/start! room :test trigger nil (cond-> {:id id} parent (assoc :parent parent)))
    (resource/allocate-run! room id parent resources)
    id))

(def ^:private request
  {:url "https://model.test/v1/chat/completions" :method :post
   :credentials (gateway/static-credentials :test {} #{"https://model.test"})})

(defmacro ^:private with-run-scope [room run-id & body]
  `(binding [resource/*model-scope* (resource/model-scope ~room ~run-id)
             resource/*spend-wallet* (resource/spending (resource/spend-wallet ~room ~run-id) [:test ~run-id])]
     ~@body))

(defn- sealed? [room wallet]
  (= :sealed (:state (resource/await-closed! room wallet 10000))))

(defn- error-type [f]
  (try (f) nil
       (catch Throwable t
         (loop [t t] (when t (or (:type (ex-data t)) (recur (.getCause t))))))))

;; ---------------------------------------------------------------------------
;; Close versus admission

(deftest a-close-refuses-new-liability-and-waits-for-the-old
  (let [[room conn] (ledger-room {usd 1000000M dispatch 4M})]
    (try
      (let [run-id (start-run! room {usd 10000M dispatch 3M})
            entered (atom 0)]
        (with-run-scope room run-id
          (binding [gateway/*request-fn* (fn [_] (swap! entered inc) {:status 200})
                    resource/*dispatches* (atom [])
                    resource/*dispatch-bound* 5000M]
            (gateway/request! request)
            (testing "a reservation taken before the close holds the wallet open"
              (resource/close-wallet! room run-id)
              (is (= :closing (resource/closure-state run-id)))
              (is (= {:state :pending} (resource/await-closed! room run-id 50))))
            (testing "a reservation after the close is refused before any effect"
              (let [before (transfers room)]
                (binding [resource/*dispatches* (atom [])]
                  (is (= ::resource/wallet-closing (error-type #(gateway/request! request)))))
                (is (= 1 @entered) "the refused dispatch never left")
                (is (= before (transfers room)) "nothing was reserved or admitted")))
            (testing "the last settlement hands the wallet to its seal"
              (resource/settle-dispatches! 1200M)
              (is (sealed? room run-id))
              (is (nil? (resource/closure-state run-id))))))
        (is (= {} (stranded room)))
        (is (= {usd 1200M dispatch 1M} (consumed room)))
        (is (= {usd 998800M dispatch 3M} (resource/balance room)) "the rest returned to the root"))
      (finally (close! room conn)))))

(deftest a-zero-bound-dispatch-record-holds-a-lease-too
  (let [[room conn] (ledger-room {usd 1000M dispatch 2M})]
    (try
      (let [run-id (start-run! room {dispatch 1M})]
        (with-run-scope room run-id
          (binding [gateway/*request-fn* (constantly {:status 200})
                    resource/*dispatches* (atom [])
                    resource/*dispatch-bound* 0M]
            (gateway/request! request)
            (resource/close-wallet! room run-id)
            (is (= :closing (resource/closure-state run-id)) "the admission-only record is a writer")
            (resource/settle-dispatches! nil)
            (is (sealed? room run-id))))
        (is (= {dispatch 1M} (consumed room)))
        (is (= {usd 1000M dispatch 1M} (resource/balance room))))
      (finally (close! room conn)))))

(deftest a-refused-append-releases-its-lease
  (let [[room conn] (ledger-room {usd 100000M dispatch 2M})]
    (try
      (let [run-id (start-run! room {usd 10000M dispatch 1M})]
        (with-run-scope room run-id
          (binding [gateway/*request-fn* (constantly {:status 200})
                    resource/*dispatches* (atom [])
                    resource/*dispatch-bound* 5000M]
            (with-redefs-fn {#'resource/append-dispatch!
                             (fn [_] (throw (ex-info "owner sealed" {:type ::refused})))}
              #(is (= ::refused (error-type (fn [] (gateway/request! request))))))))
        (resource/close-wallet! room run-id)
        (is (sealed? room run-id) "no lease was left behind")
        (is (= {usd 100000M dispatch 2M} (resource/balance room))))
      (finally (close! room conn)))))

;; ---------------------------------------------------------------------------
;; The worker retries a seal that fails

(defn- with-seal-faults
  "Run `(f attempts failed)` with the first `n` seal attempts failing:
   `attempts` counts them, `failed` is delivered at the first failure."
  [n f]
  (let [seal-store @#'resource/seal-store
        attempts (atom 0)
        failed (promise)]
    (with-redefs-fn {#'resource/seal-store
                     (fn [room]
                       (let [s (seal-store room)]
                         (reify room-store/PWalletSeal
                           (-seal-wallet! [_ spec]
                             (if (<= (swap! attempts inc) n)
                               (do (deliver failed true)
                                   (throw (IOException. "store unavailable")))
                               (room-store/-seal-wallet! s spec)))
                           (-wallet-seal [_ w] (room-store/-wallet-seal s w))
                           (-ledger-id [_] (room-store/-ledger-id s)))))}
      #(f attempts failed))))

(deftest the-last-settlers-close-is-retried-until-it-seals
  (let [[room conn] (ledger-room {usd 100000M dispatch 2M})]
    (try
      (let [run-id (start-run! room {usd 10000M dispatch 1M})]
        (with-seal-faults
          2
          (fn [attempts _]
            (with-run-scope room run-id
              (binding [gateway/*request-fn* (constantly {:status 200})
                        resource/*dispatches* (atom [])
                        resource/*dispatch-bound* 5000M]
                (gateway/request! request)
                (resource/close-wallet! room run-id)
                (resource/settle-dispatches! 1200M)))
            (is (sealed? room run-id))
            (is (= 3 @attempts) "two failed attempts, then the seal")))
        (is (= {} (stranded room)))
        (is (= 1 (count (filter #(and (= :return (:kind %)) (= run-id (:source %))) (:transfers (view room)))))
            "the wallet returned once, at its one seal")
        (is (= {usd 98800M dispatch 1M} (resource/balance room))))
      (finally (close! room conn)))))

(declare with-release-fault)

(deftest a-refused-settlement-keeps-its-lease-until-it-settles
  ;; the record's dispatch lease goes at `:settled?` only: a settlement the
  ;; store refuses keeps the wallet closing (custody), and its owner's
  ;; reconciliation, once it settles, hands the wallet to its seal
  (let [[room conn] (ledger-room {usd 100000M dispatch 2M})]
    (try
      (let [run-id (start-run! room {usd 10000M dispatch 1M})
            owner (resource/make-dispatch-owner)]
        (with-run-scope room run-id
          (binding [resource/*model-scope* (assoc resource/*model-scope* :dispatch-owner owner)
                    gateway/*request-fn* (constantly {:status 200})
                    resource/*dispatch-bound* 5000M]
            (with-release-fault room
              (fn []
                (is (thrown? clojure.lang.ExceptionInfo
                             (resource/with-dispatch-accounting
                               (gateway/request! request)
                               (resource/settle-dispatches! 1200M))))
                (resource/close-wallet! room run-id)
                (is (= :closing (resource/closure-state run-id)) "the refused settlement keeps its lease")
                (is (= {:state :pending} (resource/await-closed! room run-id 50)))))))
        (resource/reconcile-dispatch-owner! owner)
        (is (sealed? room run-id))
        (is (= {} (stranded room)))
        (is (= {usd 98800M dispatch 1M} (resource/balance room))))
      (finally (close! room conn)))))

(deftest a-replayed-allocation-is-fenced-like-any-other
  (let [[room conn] (ledger-room {usd 1000M})]
    (try
      (let [run-id (start-run! room {usd 1000M})]
        ;; the custody of its first allocation is gone (as after a crash):
        ;; the replay, answered from its receipt, begins it again
        (resource/reset-process-state!)
        (is (= :duplicate (get-in (resource/allocate-run! room run-id nil {usd 1000M}) [:receipt :status])))
        (is (= :open (resource/closure-state run-id)))
        (let [holder (resource/acquire-lease! run-id :dispatch :test)]
          (is (some? holder) "a dispatch on it takes a lease")
          (resource/close-wallet! room run-id)
          (is (= :closing (resource/closure-state run-id)))
          (is (= ::resource/wallet-closing (error-type #(start-run! room {usd 100M} run-id)))
              "no child is funded from it while it closes")
          (resource/release-lease! run-id holder))
        (is (sealed? room run-id))
        (testing "a replay after the seal begins nothing"
          (is (= :duplicate (get-in (resource/allocate-run! room run-id nil {usd 1000M}) [:receipt :status])))
          (is (nil? (resource/closure-state run-id))))
        (is (= {usd 1000M} (resource/balance room))))
      (finally (close! room conn)))))

;; ---------------------------------------------------------------------------
;; A child refunds while its parent is closing

(deftest a-parent-seals-after-its-child-refunded
  (let [[room conn] (ledger-room {usd 1000M})]
    (try
      (let [parent (start-run! room {usd 1000M})
            child (start-run! room {usd 400M} parent)]
        (resource/close-wallet! room parent)
        (is (= :closing (resource/closure-state parent)) "the child's edge holds it")
        (is (= {:state :pending} (resource/await-closed! room parent 50)))
        (testing "with the leases bypassed, the ledger refuses the parent's seal"
          (is (= :dvergr.resource.seal/seal-children-open
                 (error-type #(room-store/-seal-wallet! (:store room) {:wallet parent :exit :close})))))
        (resource/consume! room child {:id (random-uuid) :resources {usd 100M}})
        (resource/close-wallet! room child)
        (is (sealed? room child))
        (is (sealed? room parent))
        (is (= {} (stranded room)))
        (is (= {usd 900M} (resource/balance room)) "the parent's return includes the child's refund"))
      (finally (close! room conn)))))

(deftest a-child-cannot-be-funded-from-a-closing-parent
  (let [[room conn] (ledger-room {usd 1000M})]
    (try
      (let [parent (start-run! room {usd 1000M})
            holder (resource/acquire-lease! parent :dispatch :test)]
        (resource/close-wallet! room parent)
        (is (= ::resource/wallet-closing (error-type #(start-run! room {usd 400M} parent))))
        (resource/release-lease! parent holder)
        (is (sealed? room parent))
        (is (= {usd 1000M} (resource/balance room))))
      (finally (close! room conn)))))

;; ---------------------------------------------------------------------------
;; A restart after each committed leg: the ledger, not process state, closes

(defn- restart-and-close!
  "Drop this process's closure custody (a restart) and close `wallet` as an
   owner that ended before this boot."
  [room wallet]
  (resource/reset-process-state!)
  (resource/request-close! room wallet)
  (sealed? room wallet))

(defn- with-release-fault [room f]
  (let [st (:store room)
        wrapped (reify room-store/PResourceStore
                  (-open-resource-wallet! [_ spec] (room-store/-open-resource-wallet! st spec))
                  (-install-resource-unit! [_ spec] (room-store/-install-resource-unit! st spec))
                  (-allocate-resource-wallet! [_ wallet transfer] (room-store/-allocate-resource-wallet! st wallet transfer))
                  (-resource-balance [_ account] (room-store/-resource-balance st account))
                  (-resource-receipt [_ id] (room-store/-resource-receipt st id))
                  (-transfer-resources! [_ command]
                    (if (= :return (:kind command))
                      (throw (IOException. "store unavailable"))
                      (room-store/-transfer-resources! st command))))]
    (with-redefs-fn {(ns-resolve 'dvergr.resource 'resource-store!) (constantly wrapped)} f)))

(deftest a-restart-after-each-committed-leg-closes-from-the-ledger
  (doseq [[point legs! sink refund]
          [["after the reserve: the reservation is forfeit whole"
            (fn [_room] (gateway/request! request))
            5000M 5000M]
           ["after the settlement consumed, before its release"
            (fn [room]
              (gateway/request! request)
              (with-release-fault room #(try (resource/settle-dispatches! 1200M) (catch Exception _ nil))))
            5000M 5000M]
           ["after the release, before the close"
            (fn [_room]
              (gateway/request! request)
              (resource/settle-dispatches! 1200M))
            1200M 8800M]
           ["after a seal attempt the store refused"
            (fn [room]
              (gateway/request! request)
              (resource/settle-dispatches! 1200M)
              (with-seal-faults 1000
                (fn [_ failed]
                  (resource/close-wallet! room (:run-id resource/*model-scope*))
                  (is (deref failed 10000 false))
                  ;; the crash, while the store still refuses
                  (resource/reset-process-state!))))
            1200M 8800M]]]
    (testing point
      (let [[room conn] (ledger-room {usd 100000M dispatch 2M})]
        (try
          (let [run-id (start-run! room {usd 10000M dispatch 1M})]
            (with-run-scope room run-id
              (binding [gateway/*request-fn* (constantly {:status 200})
                        resource/*dispatches* (atom [])
                        resource/*dispatch-bound* 5000M]
                (legs! room)))
            (is (restart-and-close! room run-id))
            (is (= {} (stranded room)))
            (is (= sink (get (consumed room) usd)))
            (is (= (+ 90000M refund) (get (resource/balance room) usd)))
            (testing "a second cold start posts nothing"
              (let [n (transfers room)]
                (is (restart-and-close! room run-id))
                (is (= n (transfers room))))))
          (finally (close! room conn)))))))

(deftest a-restart-after-a-childs-seal-closes-the-parent
  (let [[room conn] (ledger-room {usd 1000M})]
    (try
      (let [parent (start-run! room {usd 1000M})
            child (start-run! room {usd 400M} parent)]
        (resource/close-wallet! room child)
        (is (sealed? room child))
        (is (restart-and-close! room parent))
        (is (= {} (stranded room)))
        (is (= {usd 1000M} (resource/balance room))))
      (finally (close! room conn)))))
