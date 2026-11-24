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
            [dvergr.resource.dispatch :as dispatch]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.resource.ledger :as ledger]
            [dvergr.resource.seal :as seal]
            [dvergr.room.store :as room-store]
            [dvergr.room.store.governance :as governance]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.runtime.ctx :as rctx]
            [kontor.governance :as kontor-governance]
            [kontor.resource]
            [kontor.resource.identity :as kontor])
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

(defn- durable-run!
  "A durable Run (child of `parent` when given), not yet granted anything."
  [room & [parent]]
  (let [id (random-uuid)
        trigger (d/message :test :_runs "wallet closure" nil {:role :user})]
    (d/post! room trigger)
    (run/start! room :test trigger nil (cond-> {:id id} parent (assoc :parent parent)))
    id))

(defn- start-run!
  "A durable Run (child of `parent` when given) granted `resources`."
  [room resources & [parent]]
  (let [id (durable-run! room parent)]
    (resource/allocate-run! room id parent resources)
    id))

(defn- entry [wallet] (get @@#'lifecycle/wallet-leases wallet))

(defn- pause-first
  "`f` whose first call delivers `entered`, then waits for `go`."
  [f entered go]
  (let [first? (atom true)]
    (fn [& args]
      (when (compare-and-set! first? true false)
        (deliver entered true)
        (deref go 10000 nil))
      (apply f args))))

(def ^:private request
  {:url "https://model.test/v1/chat/completions" :method :post
   :credentials (gateway/static-credentials :test {} #{"https://model.test"})})

(defmacro ^:private with-run-scope [room run-id & body]
  `(binding [resource/*model-scope* (resource/model-scope ~room ~run-id)
             resource/*spend-wallet* (resource/spending (resource/spend-wallet ~room ~run-id) [:test ~run-id])]
     ~@body))

(defn- sealed? [room wallet]
  (= :sealed (:state (lifecycle/await-closed! room wallet 10000))))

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
                    dispatch/*dispatches* (atom [])
                    dispatch/*dispatch-bound* 5000M]
            (gateway/request! request)
            (testing "a reservation taken before the close holds the wallet open"
              (lifecycle/close-wallet! room run-id)
              (is (= :closing (lifecycle/closure-state run-id)))
              (is (= {:state :pending} (lifecycle/await-closed! room run-id 50))))
            (testing "a reservation after the close is refused before any effect"
              (let [before (transfers room)]
                (binding [dispatch/*dispatches* (atom [])]
                  (is (= ::lifecycle/wallet-closing (error-type #(gateway/request! request)))))
                (is (= 1 @entered) "the refused dispatch never left")
                (is (= before (transfers room)) "nothing was reserved or admitted")))
            (testing "the last settlement hands the wallet to its seal"
              (dispatch/settle-dispatches! 1200M)
              (is (sealed? room run-id))
              (is (nil? (lifecycle/closure-state run-id))))))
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
                    dispatch/*dispatches* (atom [])
                    dispatch/*dispatch-bound* 0M]
            (gateway/request! request)
            (lifecycle/close-wallet! room run-id)
            (is (= :closing (lifecycle/closure-state run-id)) "the admission-only record is a writer")
            (dispatch/settle-dispatches! nil)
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
                    dispatch/*dispatches* (atom [])
                    dispatch/*dispatch-bound* 5000M]
            (with-redefs-fn {#'dispatch/append-dispatch!
                             (fn [_] (throw (ex-info "owner sealed" {:type ::refused})))}
              #(is (= ::refused (error-type (fn [] (gateway/request! request))))))))
        (lifecycle/close-wallet! room run-id)
        (is (sealed? room run-id) "no lease was left behind")
        (is (= {usd 100000M dispatch 2M} (resource/balance room))))
      (finally (close! room conn)))))

;; ---------------------------------------------------------------------------
;; The worker retries a seal that fails

(defn- with-seal-faults
  "Run `(f attempts failed)` with the first `n` seal attempts failing:
   `attempts` counts them, `failed` is delivered at the first failure."
  [n f]
  (let [seal-store @#'lifecycle/seal-store
        attempts (atom 0)
        failed (promise)]
    (with-redefs-fn {#'lifecycle/seal-store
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
                        dispatch/*dispatches* (atom [])
                        dispatch/*dispatch-bound* 5000M]
                (gateway/request! request)
                (lifecycle/close-wallet! room run-id)
                (dispatch/settle-dispatches! 1200M)))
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
            owner (dispatch/make-dispatch-owner)]
        (with-run-scope room run-id
          (binding [resource/*model-scope* (assoc resource/*model-scope* :dispatch-owner owner)
                    gateway/*request-fn* (constantly {:status 200})
                    dispatch/*dispatch-bound* 5000M]
            (with-release-fault room
              (fn []
                (is (thrown? clojure.lang.ExceptionInfo
                             (dispatch/with-dispatch-accounting
                               (gateway/request! request)
                               (dispatch/settle-dispatches! 1200M))))
                (lifecycle/close-wallet! room run-id)
                (is (= :closing (lifecycle/closure-state run-id)) "the refused settlement keeps its lease")
                (is (= {:state :pending} (lifecycle/await-closed! room run-id 50)))))))
        (dispatch/reconcile-dispatch-owner! owner)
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
        (lifecycle/reset-process-state!)
        (is (= :duplicate (get-in (resource/allocate-run! room run-id nil {usd 1000M}) [:receipt :status])))
        (is (= :open (lifecycle/closure-state run-id)))
        (let [holder (lifecycle/acquire-lease! run-id :dispatch :test)]
          (is (some? holder) "a dispatch on it takes a lease")
          (lifecycle/close-wallet! room run-id)
          (is (= :closing (lifecycle/closure-state run-id)))
          (is (= ::lifecycle/wallet-closing (error-type #(start-run! room {usd 100M} run-id)))
              "no child is funded from it while it closes")
          (lifecycle/release-lease! run-id holder))
        (is (sealed? room run-id))
        (testing "a replay after the seal begins nothing"
          (is (= :duplicate (get-in (resource/allocate-run! room run-id nil {usd 1000M}) [:receipt :status])))
          (is (nil? (lifecycle/closure-state run-id))))
        (is (= {usd 1000M} (resource/balance room))))
      (finally (close! room conn)))))

;; ---------------------------------------------------------------------------
;; A child refunds while its parent is closing

(deftest a-parent-seals-after-its-child-refunded
  (let [[room conn] (ledger-room {usd 1000M})]
    (try
      (let [parent (start-run! room {usd 1000M})
            child (start-run! room {usd 400M} parent)]
        (lifecycle/close-wallet! room parent)
        (is (= :closing (lifecycle/closure-state parent)) "the child's edge holds it")
        (is (= {:state :pending} (lifecycle/await-closed! room parent 50)))
        (testing "with the leases bypassed, the ledger refuses the parent's seal"
          (is (= :dvergr.resource.seal/seal-children-open
                 (error-type #(room-store/-seal-wallet! (:store room) {:wallet parent :exit :close})))))
        (resource/consume! room child {:id (random-uuid) :resources {usd 100M}})
        (lifecycle/close-wallet! room child)
        (is (sealed? room child))
        (is (sealed? room parent))
        (is (= {} (stranded room)))
        (is (= {usd 900M} (resource/balance room)) "the parent's return includes the child's refund"))
      (finally (close! room conn)))))

(deftest a-child-cannot-be-funded-from-a-closing-parent
  (let [[room conn] (ledger-room {usd 1000M})]
    (try
      (let [parent (start-run! room {usd 1000M})
            holder (lifecycle/acquire-lease! parent :dispatch :test)]
        (lifecycle/close-wallet! room parent)
        (is (= ::lifecycle/wallet-closing (error-type #(start-run! room {usd 400M} parent))))
        (lifecycle/release-lease! parent holder)
        (is (sealed? room parent))
        (is (= {usd 1000M} (resource/balance room))))
      (finally (close! room conn)))))

;; ---------------------------------------------------------------------------
;; A restart after each committed leg: the ledger, not process state, closes

(defn- restart-and-close!
  "Drop this process's closure custody (a restart) and close `wallet` as an
   owner that ended before this boot."
  [room wallet]
  (lifecycle/reset-process-state!)
  (lifecycle/request-close! room wallet)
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
              (with-release-fault room #(try (dispatch/settle-dispatches! 1200M) (catch Exception _ nil))))
            5000M 5000M]
           ["after the release, before the close"
            (fn [_room]
              (gateway/request! request)
              (dispatch/settle-dispatches! 1200M))
            1200M 8800M]
           ["after a seal attempt the store refused"
            (fn [room]
              (gateway/request! request)
              (dispatch/settle-dispatches! 1200M)
              (with-seal-faults 1000
                (fn [_ failed]
                  (lifecycle/close-wallet! room (:run-id resource/*model-scope*))
                  (is (deref failed 10000 false))
                  ;; the crash, while the store still refuses
                  (lifecycle/reset-process-state!))))
            1200M 8800M]]]
    (testing point
      (let [[room conn] (ledger-room {usd 100000M dispatch 2M})]
        (try
          (let [run-id (start-run! room {usd 10000M dispatch 1M})]
            (with-run-scope room run-id
              (binding [gateway/*request-fn* (constantly {:status 200})
                        dispatch/*dispatches* (atom [])
                        dispatch/*dispatch-bound* 5000M]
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
        (lifecycle/close-wallet! room child)
        (is (sealed? room child))
        (is (restart-and-close! room parent))
        (is (= {} (stranded room)))
        (is (= {usd 1000M} (resource/balance room))))
      (finally (close! room conn)))))


;; ---------------------------------------------------------------------------
;; Races, forced deterministically

(deftest a-lease-racing-a-close-is-refused-or-holds-the-close
  (let [[room conn] (ledger-room {usd 1000M})]
    (try
      (testing "the close commits while the acquire is in its swap: the acquire is refused"
        (let [w (start-run! room {usd 100M})
              holder (lifecycle/acquire-lease! w :dispatch :holder)
              entered (promise) go (promise)]
          (with-redefs-fn {#'lifecycle/acquire-in (pause-first @#'lifecycle/acquire-in entered go)}
            (fn []
              (let [racer (future (try (lifecycle/acquire-lease! w :dispatch :racer) (catch Throwable t t)))]
                (is (deref entered 10000 false))
                (lifecycle/close-wallet! room w)
                (deliver go true)
                (is (= ::lifecycle/wallet-closing (:type (ex-data (deref racer 10000 nil))))))))
          (is (= #{:holder} (set (map :subject (vals (:leases (entry w)))))) "no lease after the close")
          (lifecycle/release-lease! w holder)
          (is (sealed? room w))))
      (testing "the acquire commits while the close is in its swap: the lease holds the close"
        (let [w (start-run! room {usd 100M})
              entered (promise) go (promise)
              lease (atom nil)]
          (with-redefs-fn {#'lifecycle/close-entry (pause-first @#'lifecycle/close-entry entered go)}
            (fn []
              (let [closer (future (lifecycle/close-wallet! room w) :closed)]
                (is (deref entered 10000 false))
                (reset! lease (lifecycle/acquire-lease! w :dispatch :racer))
                (deliver go true)
                (is (= :closed (deref closer 10000 nil))))))
          (is (some? @lease))
          (is (= :closing (lifecycle/closure-state w)))
          (lifecycle/release-lease! w @lease)
          (is (sealed? room w))))
      (is (= {usd 1000M} (resource/balance room)))
      (finally (close! room conn)))))

(deftest a-worker-about-to-exit-still-seals-what-comes
  (let [[room conn] (ledger-room {usd 1000M})]
    (try
      (testing "a signal before the worker's exit check keeps it"
        (let [[a b] [(start-run! room {usd 100M}) (start-run! room {usd 100M})]
              entered (promise) go (promise)]
          (with-redefs-fn {#'lifecycle/exit-worker? (pause-first @#'lifecycle/exit-worker? entered go)}
            (fn []
              (lifecycle/close-wallet! room a)
              (is (deref entered 10000 false) "the worker sealed a and checks whether to exit")
              (lifecycle/close-wallet! room b)
              (deliver go true)
              (is (sealed? room a))
              (is (sealed? room b))))))
      (testing "a signal after the worker left starts another"
        (let [[a b] [(start-run! room {usd 100M}) (start-run! room {usd 100M})]
              exited (promise) go (promise)
              exit? @#'lifecycle/exit-worker?
              first? (atom true)]
          (with-redefs-fn {#'lifecycle/exit-worker?
                           (fn [& args]
                             (let [r (apply exit? args)]
                               (when (and r (compare-and-set! first? true false))
                                 (deliver exited true)
                                 (deref go 10000 nil))
                               r))}
            (fn []
              (lifecycle/close-wallet! room a)
              (is (deref exited 10000 false) "the worker sealed a and left")
              (lifecycle/close-wallet! room b)
              (is (sealed? room b) "a new worker sealed b")
              (deliver go true)
              (is (sealed? room a))))))
      (is (= {usd 1000M} (resource/balance room)))
      (finally (close! room conn)))))

(deftest a-replay-racing-a-seal-leaves-no-custody
  (let [[room conn] (ledger-room {usd 1000M})]
    (try
      (let [parent (start-run! room {usd 1000M})
            child (start-run! room {usd 400M} parent)
            store (:store room)]
        ;; a restart: no custody of either; the parent's replay resumes it
        (lifecycle/reset-process-state!)
        (resource/allocate-run! room parent nil {usd 1000M})
        (is (= :open (lifecycle/closure-state parent)))
        (testing "the child's seal commits between its replay's seal read and its custody"
          (let [reads (atom 0)]
            (with-redefs-fn {#'lifecycle/seal-store
                             (fn [_]
                               (reify room-store/PWalletSeal
                                 (-seal-wallet! [_ spec] (room-store/-seal-wallet! store spec))
                                 (-wallet-seal [_ w]
                                   (let [s (room-store/-wallet-seal store w)]
                                     (when (and (= w child) (= 1 (swap! reads inc)))
                                       ;; the close of another caller commits now
                                       (room-store/-seal-wallet! store {:wallet child :exit :close}))
                                     s))
                                 (-ledger-id [_] (room-store/-ledger-id store))))}
              #(is (= :duplicate (get-in (resource/allocate-run! room child parent {usd 400M}) [:receipt :status]))))
            (is (some? (room-store/-wallet-seal store child)))
            (is (nil? (lifecycle/closure-state child)) "the sealed wallet has no custody")
            (is (= #{:owner} (set (map :kind (vals (:leases (entry parent))))))
                "and no lease on its parent")))
        (lifecycle/close-wallet! room parent)
        (is (sealed? room parent))
        (is (= {} (stranded room)))
        (is (= {usd 1000M} (resource/balance room))))
      (finally (close! room conn)))))

(deftest a-historical-allocation-replays-as-a-duplicate
  ;; an allocation from before refund edges: its account has none
  (let [[room conn] (ledger-room {usd 1000M})]
    (try
      (let [id (durable-run! room)
            root (resource/room-wallet-id (:id room))
            started-at (:run/started-at (room-store/-load-run (:store room) (room-store/conversation-id room) id))]
        (governance/compose! conn :dvergr.resource.ledger/seal identity)
        (try
          (room-store/-allocate-resource-wallet!
           (:store room)
           {:id id :purpose :run :owner [:run/id id] :name (str "Run " id)}
           {:id (resource/allocation-id id) :kind :grant :source (kontor/account-ref root)
            :destination (kontor/account-ref id) :resources {usd 300M} :effective-date started-at})
          (finally (ledger/govern! conn)))
        (is (= :duplicate (get-in (resource/allocate-run! room id nil {usd 300M}) [:receipt :status])))
        (is (= :open (lifecycle/closure-state id)) "its custody begins")
        (lifecycle/close-wallet! room id)
        (is (sealed? room id) "it seals to its Room root")
        (is (= root (:refund-to (room-store/-wallet-seal (:store room) id))))
        (is (= {usd 1000M} (resource/balance room))))
      (finally (close! room conn)))))

(deftest an-interrupted-funding-keeps-its-custody-until-the-ledger-answers
  (let [[room conn] (ledger-room {usd 1000M})]
    (try
      (let [id (durable-run! room)
            st (:store room)
            committed (promise)
            first? (atom true)
            wrapped (reify
                      room-store/PRoomStore
                      (-load-run [_ room-id run-id] (room-store/-load-run st room-id run-id))
                      room-store/PResourceStore
                      (-open-resource-wallet! [_ spec] (room-store/-open-resource-wallet! st spec))
                      (-install-resource-unit! [_ spec] (room-store/-install-resource-unit! st spec))
                      (-allocate-resource-wallet! [_ wallet transfer]
                        (if (compare-and-set! first? true false)
                          ;; submitted: the writer commits it later, while the
                          ;; caller's wait is interrupted
                          (do (future (deref committed 10000 nil)
                                      (room-store/-allocate-resource-wallet! st wallet transfer))
                              (throw (InterruptedException. "the caller was cancelled")))
                          (do (deref committed 10000 nil)
                              (room-store/-allocate-resource-wallet! st wallet transfer))))
                      (-resource-balance [_ account] (room-store/-resource-balance st account))
                      (-resource-receipt [_ id] (room-store/-resource-receipt st id))
                      (-transfer-resources! [_ command] (room-store/-transfer-resources! st command)))]
        (with-redefs-fn {(ns-resolve 'dvergr.resource 'resource-store!) (constantly wrapped)}
          #(is (thrown? InterruptedException (resource/allocate-run! room id nil {usd 300M}))))
        (lifecycle/close-wallet! room id)
        (is (= :closing (lifecycle/closure-state id)) "the funding's outcome is unknown: its lease holds")
        (is (= {:state :pending} (lifecycle/await-closed! room id 50)))
        (deliver committed true)
        (is (sealed? room id) "sealed once the ledger answered, not :absent")
        (is (= {} (stranded room)))
        (is (= {usd 1000M} (resource/balance room)) "the committed grant came back"))
      (finally (close! room conn)))))

(deftest a-timed-out-wait-leaves-nothing-behind
  (let [[room conn] (ledger-room {usd 1000M})]
    (try
      (let [w (start-run! room {usd 100M})
            holder (lifecycle/acquire-lease! w :dispatch :holder)]
        (lifecycle/close-wallet! room w)
        (dotimes [_ 3] (is (= {:state :pending} (lifecycle/await-closed! room w 10))))
        (is (empty? (:waiters (entry w))))
        (lifecycle/release-lease! w holder)
        (is (sealed? room w)))
      (finally (close! room conn)))))

(deftest a-shutdown-keeps-the-stores-while-a-ledger-writer-is-live
  ;; a shutdown sees the whole process: nothing an earlier test left
  (lifecycle/reset-process-state!)
  (let [[room conn] (ledger-room {usd 1000M})]
    (try
      (let [held (start-run! room {usd 100M})
            holder (lifecycle/acquire-lease! held :dispatch :holder)]
        (lifecycle/close-wallet! room held)
        (is (= {:live-writers [held]} (lifecycle/drain-closes! 50))
            "a wallet with a live writer: nothing is stopped or forgotten")
        (is (= :closing (lifecycle/closure-state held)))
        (lifecycle/release-lease! held holder)
        (is (sealed? room held) "its close went on"))
      (finally (close! room conn)))))

(deftest a-shutdown-stops-the-workers-before-the-stores-go
  (lifecycle/reset-process-state!)
  (let [[room conn] (ledger-room {usd 1000M})]
    (try
      (let [failing (start-run! room {usd 100M})]
        (with-seal-faults
          1000000
          (fn [attempts failed]
            (lifecycle/close-wallet! room failing)
            (is (deref failed 10000 false))
            (let [threads (keep :thread (vals @@#'lifecycle/close-workers))]
              (is (= {:unresolved [failing]} (lifecycle/drain-closes! 50))
                  "no live writer: what is left is the next start's to recover")
              (is (empty? @@#'lifecycle/close-workers))
              (is (every? #(not (.isAlive ^Thread %)) threads) "no worker is left to retry")
              (let [n @attempts]
                (is (nil? (lifecycle/closure-state failing)))
                (is (= n @attempts))))))
        (is (nil? (room-store/-wallet-seal (:store room) failing)))
        (testing "the next start's recovery seals it"
          (lifecycle/ensure-ledger-recovered! room)
          (is (some? (room-store/-wallet-seal (:store room) failing)))
          (is (= {usd 1000M} (resource/balance room)))))
      (finally (close! room conn)))))

;; ---------------------------------------------------------------------------
;; Debits, scopes and admissions (C4)

(defn- with-paused-consume
  "Run `f` with the first microdollar consume paused: `entered` is
   delivered when it reaches the store, and it commits once `go` is."
  [room entered go f]
  (let [st (:store room)
        first? (atom true)
        wrapped (reify
                  room-store/PRoomStore
                  (-load-run [_ room-id run-id] (room-store/-load-run st room-id run-id))
                  room-store/PResourceStore
                  (-open-resource-wallet! [_ spec] (room-store/-open-resource-wallet! st spec))
                  (-install-resource-unit! [_ spec] (room-store/-install-resource-unit! st spec))
                  (-allocate-resource-wallet! [_ wallet transfer] (room-store/-allocate-resource-wallet! st wallet transfer))
                  (-resource-balance [_ account] (room-store/-resource-balance st account))
                  (-resource-receipt [_ id] (room-store/-resource-receipt st id))
                  (-transfer-resources! [_ command]
                    (when (and (= :consume (:kind command)) (contains? (:resources command) usd)
                               (compare-and-set! first? true false))
                      (deliver entered true)
                      (deref go 10000 nil))
                    (room-store/-transfer-resources! st command)))]
    (with-redefs-fn {(ns-resolve 'dvergr.resource 'resource-store!) (constantly wrapped)} f)))

(deftest a-charge-in-flight-holds-the-seal
  (let [[room conn] (ledger-room {usd 1000M})]
    (try
      (let [w (start-run! room {usd 1000M})
            holder (lifecycle/acquire-lease! w :dispatch :holder)
            entered (promise) go (promise)]
        (lifecycle/close-wallet! room w)
        (with-paused-consume room entered go
          (fn []
            (let [charge (future (binding [resource/*spend-wallet*
                                           (resource/spending (resource/spend-wallet room w) [:test :late])]
                                   (resource/charge-spend! 300M)))]
              (is (deref entered 10000 false) "a charge for usage already incurred is taken while closing")
              (lifecycle/release-lease! w holder)
              (is (= :closing (lifecycle/closure-state w)) "its debit lease holds the seal")
              (deliver go true)
              (is (= 300M (:charged (deref charge 10000 nil)))))))
        (is (sealed? room w))
        (is (= {usd 300M} (consumed room)))
        (is (= {usd 700M} (resource/balance room))))
      (finally (close! room conn)))))

(deftest a-charge-after-the-seal-is-refused
  (let [[room conn] (ledger-room {usd 1000M})]
    (try
      (let [w (start-run! room {usd 1000M})
            spending #(resource/spending (resource/spend-wallet room w) [:test %])
            consumed-id (random-uuid)]
        (resource/consume! room w {:id consumed-id :resources {usd 100M}})
        (testing "while it seals"
          (with-seal-faults
            1000000
            (fn [_ failed]
              (lifecycle/close-wallet! room w)
              (is (deref failed 10000 false))
              (is (= :sealing (lifecycle/closure-state w)))
              (is (= ::resource/wallet-sealed
                     (error-type #(binding [resource/*spend-wallet* (spending :sealing)]
                                    (resource/charge-spend! 50M))))))))
        (is (sealed? room w))
        (testing "once it is sealed"
          (let [n (transfers room)]
            (is (= ::resource/wallet-sealed
                   (error-type #(binding [resource/*spend-wallet* (spending :sealed)]
                                  (resource/charge-spend! 50M)))))
            (is (= ::resource/wallet-sealed
                   (error-type #(resource/consume! room w {:id (random-uuid) :resources {usd 1M}}))))
            (is (= n (transfers room)) "nothing was posted")))
        (testing "a replay of a debit committed before the seal is a duplicate"
          (is (= :duplicate (:status (resource/consume! room w {:id consumed-id :resources {usd 100M}})))))
        (is (= {usd 900M} (resource/balance room))))
      (finally (close! room conn)))))

(deftest a-spend-scope-leases-its-payer
  (let [[room conn] (ledger-room {usd 1000M})]
    (try
      (let [w (start-run! room {usd 1000M})
            spending #(resource/spending (resource/spend-wallet room w) [:observe %])]
        (testing "an open scope holds the payer's seal"
          (resource/with-spend-scope (spending 1)
            (resource/charge-spend! 100M)
            (lifecycle/close-wallet! room w)
            (is (= :closing (lifecycle/closure-state w))))
          (is (sealed? room w)))
        (testing "a scope on a payer that is closing is refused before it runs"
          (let [v (start-run! room {usd 500M})
                holder (lifecycle/acquire-lease! v :dispatch :holder)
                ran (atom false)]
            (lifecycle/close-wallet! room v)
            (is (= ::lifecycle/wallet-closing
                   (error-type #(resource/with-spend-scope (resource/spending (resource/spend-wallet room v) [:o])
                                  (reset! ran true)))))
            (is (false? @ran))
            (lifecycle/release-lease! v holder)
            (is (sealed? room v))))
        (is (= {usd 900M} (resource/balance room))))
      (finally (close! room conn)))))

(deftest a-room-root-pays-no-governed-dispatch
  (let [[room conn] (ledger-room {usd 100000M dispatch 2M})]
    (try
      (let [entered (atom 0)
            n (transfers room)]
        (binding [resource/*spend-wallet* (resource/spending (resource/room-spend-wallet room) [:root])
                  resource/*model-scope* {:room room}
                  dispatch/*dispatches* (atom [])
                  dispatch/*dispatch-bound* 5000M
                  gateway/*request-fn* (fn [_] (swap! entered inc) {:status 200})]
          (is (= ::dispatch/room-root-payer (error-type #(gateway/request! request))))
          (is (= ::dispatch/room-root-payer (error-type #(dispatch/admit-model-dispatch!)))))
        (is (zero? @entered))
        (is (= n (transfers room)) "refused before any effect"))
      (finally (close! room conn)))))

(deftest an-admission-without-a-record-is-leased
  (let [[room conn] (ledger-room {usd 1000M dispatch 4M})]
    (try
      (let [w (start-run! room {dispatch 3M})]
        (with-run-scope room w
          (dispatch/admit-model-dispatch!)
          (is (= {dispatch 2M} (resource/run-balance room w)) "an open payer admits")
          (let [holder (lifecycle/acquire-lease! w :dispatch :holder)]
            (lifecycle/close-wallet! room w)
            (is (= ::lifecycle/wallet-closing (error-type #(dispatch/admit-model-dispatch!)))
                "a closing payer admits no new egress")
            (lifecycle/release-lease! w holder))
          (is (sealed? room w))
          (is (= ::resource/wallet-sealed (error-type #(dispatch/admit-model-dispatch!)))
              "a sealed payer refuses it"))
        (is (= {dispatch 1M} (consumed room)))
        (is (= {usd 1000M dispatch 3M} (resource/balance room))))
      (finally (close! room conn)))))

;; ---------------------------------------------------------------------------
;; The cold-start recovery barrier (C5)

(defn- without-seal-guard
  "Run `f` with the seal predicate off, to build what an earlier dvergr left
   (pooled holds, wallets without refund-to)."
  [conn f]
  (governance/compose! conn :dvergr.resource.ledger/seal identity)
  (try (f) (finally (ledger/govern! conn))))

(deftest a-cold-start-recovers-the-ledger-leaves-first
  (let [[room conn] (ledger-room {usd 100000M dispatch 4M})]
    (try
      (let [root (resource/room-wallet-id (:id room))
            parent (start-run! room {usd 10000M dispatch 2M})
            child (start-run! room {usd 4000M dispatch 1M} parent)
            historical (random-uuid)
            plan (atom nil)]
        ;; the child's dispatch reserved 2000 when the process died
        (with-run-scope room child
          (binding [gateway/*request-fn* (constantly {:status 200})
                    dispatch/*dispatches* (atom [])
                    dispatch/*dispatch-bound* 2000M]
            (gateway/request! request)))
        ;; what an earlier dvergr left: a pooled hold on the root, a wallet
        ;; without refund-to
        (without-seal-guard conn
          #(do (ledger/open-account! conn {:id (seal/legacy-hold-id root) :purpose :hold})
               (kontor.resource/transfer! conn {:id (random-uuid) :kind :grant :source (kontor/account-ref root)
                                       :destination (kontor/account-ref (seal/legacy-hold-id root))
                                       :resources {usd 300M}})
               (ledger/open-account! conn {:id historical :purpose :world})
               (kontor.resource/transfer! conn {:id (random-uuid) :kind :grant :source (kontor/account-ref root)
                                       :destination (kontor/account-ref historical)
                                       :resources {usd 700M}})))
        ;; the restart: no custody of anything; a new Run of this process is live
        (lifecycle/reset-process-state!)
        (let [live (start-run! room {usd 1000M})]
          (with-redefs-fn {#'seal/recover! (let [recover seal/recover!]
                                             (fn [c opts]
                                               (recover c (assoc opts :log-plan! #(reset! plan %)))))}
            #(lifecycle/ensure-ledger-recovered! room))
          (is (= {:reservations-forfeited 1 :forfeited {usd 2000M}
                  :root-holds-consumed 1 :consumed {usd 300M}
                  :wallets-sealed 3 :returned {usd 8700M dispatch 1M}
                  :wallets-skipped 1}
                 @plan)
              "the plan, logged before anything was written (returns as sampled then)")
          (is (every? #(some? (room-store/-wallet-seal (:store room) %)) [parent child historical]))
          (is (= root (:refund-to (room-store/-wallet-seal (:store room) historical)))
              "a historical wallet refunds to its Room root")
          (is (= :open (lifecycle/closure-state live)) "the live Run is left alone")
          (is (nil? (room-store/-wallet-seal (:store room) live)))
          (is (= {usd 1000M} (resource/run-balance room live)))
          (is (= #{[:run live]} (set (keys (stranded room))))
              "nothing but the live Run (and the root) keeps a balance")
          (testing "it runs once per ledger per process"
            (let [n (transfers room)]
              (lifecycle/ensure-ledger-recovered! room)
              (is (= n (transfers room)))))
          (is (= {usd (- 100000M 2000M 300M 1000M) dispatch 3M} (resource/balance room))
              "the root got back all but the forfeit, the hold, the live grant and one admission")))
      (finally (close! room conn)))))

(deftest a-ledger-recovers-once-even-when-first-admissions-race
  (let [[room conn] (ledger-room {usd 1000M})]
    (try
      (lifecycle/reset-process-state!)
      (let [calls (atom 0) entered (promise) go (promise) fail? (atom true)
            recover seal/recover!]
        (with-redefs-fn {#'seal/recover! (fn [c opts]
                                           (swap! calls inc)
                                           (deliver entered true)
                                           (deref go 10000 nil)
                                           (if (compare-and-set! fail? true false)
                                             (throw (IOException. "store unavailable"))
                                             (recover c opts)))}
          (fn []
            (testing "a failed recovery is not marked done: the next admission tries again"
              (let [a (future (error-type #(lifecycle/ensure-ledger-recovered! room)))]
                (is (deref entered 10000 false))
                (deliver go true)
                (is (= ::lifecycle/recovery-failed (deref a 10000 nil)))
                (is (= 1 @calls))))
            (testing "concurrent first admissions wait for the one recovery"
              (let [[a b] (repeatedly 2 #(future (lifecycle/ensure-ledger-recovered! room) :ok))]
                (is (= [:ok :ok] [(deref a 10000 nil) (deref b 10000 nil)]))
                (is (= 2 @calls) "one more recovery, not two")))
            (lifecycle/ensure-ledger-recovered! room)
            (is (= 2 @calls) "done once: not again"))))
      (testing "never on a fork's branch"
        (is (= ::seal/fork-branch
               (error-type #(seal/recover! (atom {:config {:branch :fork-1}}) {:skip? (constantly false)})))))
      (finally (close! room conn)))))

(deftest a-shutdown-drains-only-the-ledgers-it-releases
  ;; another ledger of the process (a Room this stop does not release) and
  ;; its live writers are not this shutdown's
  (lifecycle/reset-process-state!)
  (let [[room conn] (ledger-room {usd 1000M})
        [other other-conn] (ledger-room {usd 1000M})]
    (try
      (let [w (start-run! room {usd 100M})
            live (start-run! other {usd 100M})]
        (lifecycle/close-wallet! room w)
        (is (sealed? room w))
        (is (= {:unresolved []} (lifecycle/drain-closes! 50 (lifecycle/ledgers-of [room]))))
        (is (= :open (lifecycle/closure-state live)) "the other ledger's wallet is untouched")
        (lifecycle/close-wallet! other live)
        (is (sealed? other live) "and its close still works"))
      (finally (close! room conn) (close! other other-conn)))))
