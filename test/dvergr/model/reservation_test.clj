(ns dvergr.model.reservation-test
  "A funded model dispatch reserves a bound of its cost before it leaves and
   is settled once (doc/design/runs-as-worlds.md, Budgets as a tree)."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [datahike.api :as dh]
            [dvergr.agent.run :as run]
            [dvergr.chat.schema :as schema]
            [dvergr.chat.agent :as agent]
            [dvergr.chat.context :as chat-ctx]
            [dvergr.discourse :as d]
            [dvergr.model.api.openai :as openai]
            [dvergr.model.api.codex-subscription :as codex]
            [dvergr.model.chat :as chat]
            [dvergr.model.gateway :as gateway]
            [dvergr.model.provider :as provider]
            [dvergr.model.registry :as registry]
            [dvergr.agent.spend :as spend]
            [dvergr.catalog.room :as catalog-room]
            [dvergr.model.pricing :as pricing]
            [dvergr.model.api.anthropic]
            [dvergr.resource :as resource]
            [dvergr.resource.dispatch :as dispatch]
            [dvergr.resource.ledger :as ledger]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.room.store :as store]
            [dvergr.test-support :as ts]
            [jsonista.core :as json]
            [kontor.resource]
            [dvergr.room.store.datahike :as datahike-store])
  (:import [java.io ByteArrayInputStream IOException]))

(use-fixtures :each
  (fn [f]
    ;; Funded dispatch tests mock provider initialization, but still need the
    ;; shipped model identities and prices.
    (with-redefs-fn {#'registry/registry (atom registry/default-models)
                     #'registry/aliases (atom @registry/aliases)
                     #'registry/defaults (atom @registry/defaults)}
      #(do
         (registry/load-models-resource!)
         (f)))))

(defn- with-funded-run
  "A Run whose allocation carries `dispatches` admissions and `md`
   microdollars, with its spend wallet and admissions bound."
  [dispatches md f]
  (let [cfg {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}
        id (keyword (str "reservation-" (random-uuid)))
        chat-id (random-uuid)
        run-id (random-uuid)]
    (dh/create-database cfg)
    (let [conn (dh/connect cfg)]
      (schema/ensure-full-schema! conn)
      (dh/transact conn [(merge (schema/create-chat-entity {:id chat-id :title "reservation"})
                                {:room/slug (store/room-id->slug id) :room/type :internal})])
      (resource/install-connection! conn id chat-id)
      (let [room (d/make-room {:id id :ctx (rctx/world) :store (datahike-store/make conn)})
            trigger (d/message :test :_runs "reservation" nil {:role :user})]
        (try
          (resource/install-unit! room {:symbol resource/model-dispatches
                                        :name "Native model dispatch admission" :precision 0})
          (ts/mint! room {:id (random-uuid) :resources {resource/model-dispatches dispatches
                                                        resource/microdollars md}})
          (d/post! room trigger)
          (run/start! room :test trigger nil {:id run-id})
          (resource/allocate-run! room run-id nil {resource/model-dispatches dispatches
                                                   resource/microdollars md})
          (binding [resource/*model-scope* (resource/model-scope room run-id)
                    resource/*spend-wallet* (resource/spending (resource/spend-wallet room run-id)
                                                               [:test run-id])]
            (f room run-id))
          (finally
            ;; the Run's wallet closes as its finish closes it
            (lifecycle/close-wallet! room run-id)
            (lifecycle/await-closed! room run-id 10000)
            (run/finish! run-id :completed)
            (d/close-room! room)
            (dh/release conn)))))))

(def ^:private request
  {:url "https://model.test/v1/chat/completions" :method :post
   :credentials (gateway/static-credentials :test {} #{"https://model.test"})})

(defn- left [room run-id] (resource/wallet-microdollars room run-id))

(defn- with-transfer-fault [room fault f]
  (let [st (:store room)
        wrapped (reify store/PResourceStore
                  (-open-resource-wallet! [_ spec] (store/-open-resource-wallet! st spec))
                  (-install-resource-unit! [_ spec] (store/-install-resource-unit! st spec))
                  (-allocate-resource-wallet! [_ wallet transfer]
                    (fault #(store/-allocate-resource-wallet! st wallet transfer) transfer))
                  (-resource-balance [_ account] (store/-resource-balance st account))
                  (-resource-receipt [_ id] (store/-resource-receipt st id))
                  (-mark! [_ id] (store/-mark! st id))
                  (-marked? [_ id] (store/-marked? st id))
                  (-transfer-resources! [_ command] (fault #(store/-transfer-resources! st command) command)))]
    ;; Protocol calls compile to interface dispatch; redefining their Vars
    ;; would silently leave the real implementation uninstrumented.
    (with-redefs-fn {(ns-resolve 'dvergr.resource 'resource-store!) (constantly wrapped)} f)))

(deftest settlement-lost-ack-retains-the-original-ledger-commands
  (with-funded-run
    4M 50000M
    (fn [room run-id]
      (doseq [kind [:consume :return]]
        (binding [gateway/*request-fn* (constantly {:status 200})
                  dispatch/*dispatches* (atom [])
                  dispatch/*dispatch-bound* 5000M]
          (gateway/request! request)
          (let [fail? (atom true) commands (atom [])]
            (with-transfer-fault room
              (fn [commit! command]
                (swap! commands conj command)
                (let [result (commit!)]
                  (when (and (= kind (:kind command)) (compare-and-set! fail? true false))
                    (throw (IOException. "Committed; acknowledgement lost")))
                  result))
              (fn []
                (is (thrown? clojure.lang.ExceptionInfo (dispatch/settle-dispatches! 1200M)))
                (is (seq @dispatch/*dispatches*) "Unacknowledged settlement stays reachable")
                (dispatch/settle-dispatches! 1200M)
                (doseq [[_ attempts] (group-by :id @commands)]
                  (is (apply = attempts) "Replay keeps the exact command, including audit timestamps")))))))
      (is (= 47600M (left room run-id))))))

(deftest one-receipt-for-the-whole-settlement
  (with-funded-run
    2M 20000M
    (fn [room run-id]
      (let [st (:store room) conn (:conn st)
            settle ledger/settle-dispatch!]
        (doseq [after? [false true]]
          (binding [gateway/*request-fn* (constantly {:status 200})
                    dispatch/*dispatches* (atom [])
                    dispatch/*dispatch-bound* 5000M]
            (gateway/request! request)
            (let [attempts (atom []) before (left room run-id)]
              (with-redefs [ledger/settle-dispatch!
                            (fn [conn legs note]
                              (swap! attempts conj [legs note])
                              (if (= 1 (count @attempts))
                                (do (when after? (settle conn legs note))
                                    (throw (IOException. "Unknown settlement outcome")))
                                (settle conn legs note)))]
                (is (thrown? clojure.lang.ExceptionInfo (dispatch/settle-dispatches! 1200M)))
                (let [[legs note] (first @attempts)
                      receipts (fn [] (dh/q '[:find ?id ?tx :in $ ?dispatch
                                              :where [?n :dvergr.dispatch/id ?dispatch ?tx]
                                              [?t :kontor.resource-transfer/id ?id ?tx]]
                                            @conn (:dispatch note)))]
                  (is (= [:consume :return] (mapv :kind legs)))
                  (is (= (if after? 2 0) (count (receipts))))
                  (is (= (if after? (+ before 3800M) before) (left room run-id)))
                  (is (not (:settled? (first @dispatch/*dispatches*))))
                  ;; Reconciliation has no new usage. Both transfers and the
                  ;; note must still be the frozen ones, on either failure.
                  (dispatch/settle-dispatches! nil)
                  (is (= [[legs note] [legs note]] @attempts))
                  (is (= (set (map :id legs)) (set (map first (receipts)))))
                  (is (= (+ before 3800M) (left room run-id)))
                  (let [head @conn]
                    (doseq [[xs n] [[(subvec legs 0 1) note]
                                    [(assoc-in legs [0 :effective-date] (java.util.Date. 0)) note]
                                    [legs (assoc note :model "changed")]
                                    [(assoc-in legs [0 :id] (random-uuid)) note]]]
                      (is (thrown? clojure.lang.ExceptionInfo (settle conn xs n))))
                    (is (identical? head @conn))))))))
        (is (= 17600M (left room run-id)))))))

(deftest concurrent-settlement-replay-cannot-split-the-receipt
  (with-funded-run
    1M 10000M
    (fn [room run-id]
      (binding [dispatch/*dispatches* (atom []) dispatch/*dispatch-bound* 5000M
                gateway/*request-fn* (constantly {:status 200})]
        (gateway/request! request)
        (let [st (:store room) conn (:conn st)
              commit ledger/settle-dispatch!]
          (with-redefs [ledger/settle-dispatch!
                        (fn [conn legs note]
                          (let [before @conn
                                bad (assoc-in legs [1 :destination] kontor.resource/sink-account)
                                root (resource/root-wallet room)
                                redirected (assoc-in legs [1 :destination] (kontor.resource/account-ref root))]
                            (is (thrown? clojure.lang.ExceptionInfo (commit conn bad note)))
                            (is (thrown? clojure.lang.ExceptionInfo
                                         (commit conn redirected (assoc note :payer root))))
                            (is (thrown? clojure.lang.ExceptionInfo
                                         (commit conn (subvec legs 0 1) (assoc note :reserved 1000M))))
                            (is (identical? before @conn))
                            (let [gate (java.util.concurrent.CyclicBarrier. 2)
                                  race #(do (.await gate 5 java.util.concurrent.TimeUnit/SECONDS)
                                            (commit conn legs note))
                                  other (future (race))]
                              (is (= #{:committed :duplicate} (set [(race) (deref other 10000 :timeout)]))))
                            :committed))]
            (dispatch/settle-dispatches! 1000M))
          (is (= 9000M (left room run-id)))
          (is (= 1 (count (store/-dispatch-notes st run-id)))))))))

(deftest reservation-wallet-and-grant-commit-together
  (with-funded-run
    1M 10000M
    (fn [room run-id]
      (let [conn (get-in room [:store :conn])]
        (binding [dispatch/*dispatches* (atom []) dispatch/*dispatch-bound* 5000M]
          (let [{:keys [wallet reserve-command]} (dispatch/reserve-dispatch!)]
            (is (some? (dh/q '[:find ?tx . :in $ ?wallet ?transfer
                               :where [?a :kontor.resource-account/id ?wallet ?tx]
                               [?t :kontor.resource-transfer/id ?transfer ?tx]]
                             @conn wallet (:id reserve-command))))
            (is (= 5000M (left room run-id)))
            (dispatch/settle-dispatches! nil)))
        (binding [dispatch/*dispatches* (atom []) dispatch/*dispatch-bound* 20000M]
          (is (thrown? clojure.lang.ExceptionInfo (dispatch/reserve-dispatch!)))
          (let [{:keys [wallet reserve-command reserve-command-state]} (first @dispatch/*dispatches*)]
            (is (= :refused reserve-command-state))
            (is (nil? (dh/entity @conn (kontor.resource/account-ref wallet))))
            (is (nil? (store/-resource-receipt (:store room) (:id reserve-command))))
            (dispatch/settle-dispatches! nil)
            (is (= 10000M (left room run-id)))))))))

(deftest reservation-grants-cannot-repurpose-another-wallet
  (with-funded-run
    1M 10000M
    (fn [room run-id]
      (let [id (random-uuid)
            wallet {:id id :purpose :reservation :refund-to run-id}
            grant {:id (random-uuid) :kind :grant :effective-date (java.util.Date.)
                   :source (kontor.resource/account-ref run-id)
                   :destination (kontor.resource/account-ref id)
                   :resources {resource/microdollars 1000M}}
            st (:store room)]
        (doseq [invalid [(assoc wallet :owner [:run/id run-id])
                         (assoc wallet :refund-to (resource/room-wallet-id (:id room)))]]
          (is (thrown? clojure.lang.ExceptionInfo (store/-allocate-resource-wallet! st invalid grant))))
        (store/-open-resource-wallet! st wallet)
        (is (thrown? clojure.lang.ExceptionInfo (store/-allocate-resource-wallet! st wallet grant)))
        (is (nil? (store/-resource-receipt st (:id grant))))
        (is (= 10000M (left room run-id)))))))

(deftest replay-binds-the-grant-to-its-own-reservation
  (with-funded-run
    2M 10000M
    (fn [room run-id]
      (binding [dispatch/*dispatches* (atom []) dispatch/*dispatch-bound* 2000M]
        (let [a (dispatch/reserve-dispatch!)
              b (dispatch/reserve-dispatch!)
              wallet {:id (:wallet a) :purpose :reservation :refund-to run-id}
              allocate! #(store/-allocate-resource-wallet! (:store room) %1 %2)]
          (try
            (is (= :duplicate (:status (allocate! wallet (:reserve-command a)))))
            ;; Both halves are genuine, but they never committed as a pair.
            (is (thrown? clojure.lang.ExceptionInfo (allocate! wallet (:reserve-command b))))
            (is (thrown? clojure.lang.ExceptionInfo
                         (allocate! (dissoc wallet :refund-to) (:reserve-command a))))
            (is (= 6000M (left room run-id)))
            (finally (dispatch/settle-dispatches! nil))))))))

(deftest reserve-lost-ack-is-retained-and-does-not-become-provider-spend
  (with-funded-run
    1M 10000M
    (fn [room run-id]
      (doseq [failure [:before-commit :after-commit]]
        (binding [dispatch/*dispatches* (atom []) dispatch/*dispatch-bound* 5000M]
          (let [fail? (atom true) entered (atom 0) grants (atom [])]
            (with-transfer-fault room
              (fn [commit! command]
                (when (= :grant (:kind command)) (swap! grants conj command))
                (if (compare-and-set! fail? true false)
                  (do (when (= failure :after-commit) (commit!))
                      (throw (IOException. "Reserve outcome unknown")))
                  (commit!)))
              (fn []
                (binding [gateway/*request-fn* (fn [_] (swap! entered inc) {:status 200})]
                  (is (thrown? clojure.lang.ExceptionInfo (gateway/request! request))))
                (is (zero? @entered))
                (is (seq @dispatch/*dispatches*))
                (is (= (if (= failure :after-commit) 5000M 10000M) (left room run-id)))
                (dispatch/settle-dispatches! nil)
                (is (= 2 (count @grants)))
                (is (= (first @grants) (second @grants)))
                (is (= 10000M (left room run-id)))
                (is (= 1M (get (resource/run-balance room run-id) resource/model-dispatches)))))))))))

(deftest original-owner-retains-a-call-after-unwind-and-seals-admission
  (with-funded-run
    3M 10000M
    (fn [room run-id]
      (let [owner (dispatch/make-dispatch-owner) fail? (atom true) commands (atom [])]
        (binding [resource/*model-scope* (assoc resource/*model-scope* :dispatch-owner owner)
                  dispatch/*dispatch-bound* 5000M
                  gateway/*request-fn* (constantly {:status 200})]
          (with-transfer-fault
            room
            (fn [commit! command]
              (swap! commands conj command)
              (let [result (commit!)]
                (when (and @fail? (= :consume (:kind command))
                           (contains? (:resources command) resource/microdollars))
                  (throw (IOException. "Settlement committed; acknowledgement unavailable")))
                result))
            (fn []
              (is (thrown? clojure.lang.ExceptionInfo
                           (dispatch/with-dispatch-accounting
                             (gateway/request! request)
                             (dispatch/settle-dispatches! 1200M))))
              (is (= :pending (:reservation-reconciliation (dispatch/dispatch-accounting-state owner))))
              (is (= [:exited] (mapv :phase (:calls (dispatch/dispatch-accounting-state owner)))))
              (reset! fail? false)
              (let [a (future (dispatch/reconcile-dispatch-owner! owner room run-id) :done)
                    b (future (dispatch/reconcile-dispatch-owner! owner room run-id) :done)]
                (is (= :done (deref a 5000 :timeout)))
                (is (= :done (deref b 5000 :timeout))))
              (is (= :complete (:reservation-reconciliation (dispatch/dispatch-accounting-state owner))))
              (is (= :settled (:usage-consumption (dispatch/dispatch-accounting-state owner))))
              (is (= 8800M (left room run-id)))
              (is (thrown? clojure.lang.ExceptionInfo (gateway/request! request)))
              (doseq [[_ attempts] (group-by :id @commands)] (is (apply = attempts))))))))))

(deftest admission-only-ack-loss-retains-identity-without-ever-entering-http
  (with-funded-run
    1M 1000M
    (fn [room run-id]
      (let [owner (dispatch/make-dispatch-owner) fail? (atom true) entered (atom 0)]
        (binding [resource/*model-scope* (assoc resource/*model-scope* :dispatch-owner owner)
                  resource/*spend-wallet* nil
                  gateway/*request-fn* (fn [_] (swap! entered inc) {:status 200})]
          (with-transfer-fault
            room
            (fn [commit! command]
              (let [result (commit!)]
                (when (and @fail? (contains? (:resources command) resource/model-dispatches))
                  (throw (IOException. "Admission committed; acknowledgement unavailable")))
                result))
            (fn []
              (is (thrown? clojure.lang.ExceptionInfo (gateway/request! request)))
              (is (zero? @entered))
              (is (= :pending (:reservation-reconciliation (dispatch/dispatch-accounting-state owner))))
              (reset! fail? false)
              (dispatch/reconcile-dispatch-owner! owner room run-id)
              (is (= :complete (:reservation-reconciliation (dispatch/dispatch-accounting-state owner))))
              (is (= {resource/microdollars 1000M} (resource/run-balance room run-id)))
              (is (zero? @entered)))))))))

(deftest refusal-refund-failure-closes-the-untransferred-response
  (with-funded-run
    1M 10000M
    (fn [room run-id]
      (let [owner (dispatch/make-dispatch-owner) fail? (atom true) closed? (atom false)
            body (proxy [ByteArrayInputStream] [(byte-array 0)]
                   (close [] (reset! closed? true)))]
        (binding [resource/*model-scope* (assoc resource/*model-scope* :dispatch-owner owner)
                  dispatch/*dispatch-bound* 5000M
                  gateway/*request-fn* (constantly {:status 400 :body body})]
          (with-transfer-fault
            room
            (fn [commit! command]
              (let [result (commit!)]
                (when (and @fail? (= :return (:kind command)))
                  (throw (IOException. "Refund committed; acknowledgement unavailable")))
                result))
            (fn []
              (let [error (try (gateway/request! request) nil (catch Exception e e))]
                (is (= ::dispatch/dispatch-accounting-failed (:type (ex-data error))))
                (is (false? (@#'chat/retryable-error? error))))
              (is @closed?)
              (reset! fail? false)
              (dispatch/reconcile-dispatch-owner! owner room run-id)
              (is (= 10000M (left room run-id))))))))))

(deftest active-call-is-not-physical-return-and-sealed-scope-cannot-admit
  (let [owner (dispatch/make-dispatch-owner) entered (promise) release (promise)
        worker (future
                 (binding [resource/*model-scope* {:dispatch-owner owner}]
                   (dispatch/with-dispatch-accounting
                     (deliver entered true) @release)))
        finalizer (atom nil)]
    (try
      (is (= true (deref entered 5000 :timeout)))
      (reset! finalizer (future (dispatch/reconcile-dispatch-owner! owner nil nil) :returned))
      (loop [remaining 100]
        (when (and (pos? remaining) (not (:sealed? @owner)))
          (Thread/sleep 5) (recur (dec remaining))))
      (is (:sealed? @owner))
      (is (= :waiting (deref @finalizer 20 :waiting)))
      (binding [resource/*model-scope* {:dispatch-owner owner}]
        (is (thrown? clojure.lang.ExceptionInfo (dispatch/with-dispatch-accounting :late))))
      (finally (deliver release :exited) (deref worker 5000 nil)
               (when @finalizer (is (= :returned (deref @finalizer 5000 :timeout))))))))

(deftest nested-model-calls-have-independent-settlement-plans
  (with-funded-run
    2M 10000M
    (fn [room run-id]
      (let [owner (dispatch/make-dispatch-owner)]
        (binding [resource/*model-scope* (assoc resource/*model-scope* :dispatch-owner owner)
                  gateway/*request-fn* (constantly {:status 200})]
          (dispatch/with-dispatch-accounting
            (binding [dispatch/*dispatch-bound* 5000M] (gateway/request! request))
            (let [outer dispatch/*dispatches*]
              (dispatch/with-dispatch-accounting
                (is (not (identical? outer dispatch/*dispatches*)))
                (binding [dispatch/*dispatch-bound* 2000M] (gateway/request! request))
                (dispatch/settle-dispatches! 100M)))
            (dispatch/settle-dispatches! 1000M))
          (is (= 8900M (left room run-id)))
          (is (= :complete (:reservation-reconciliation (dispatch/dispatch-accounting-state owner)))))))))

(deftest a-refused-settlement-command-remains-an-outstanding-obligation
  (with-funded-run
    1M 10000M
    (fn [room run-id]
      (let [owner (dispatch/make-dispatch-owner) fail? (atom true)]
        (binding [resource/*model-scope* (assoc resource/*model-scope* :dispatch-owner owner)
                  dispatch/*dispatch-bound* 5000M gateway/*request-fn* (constantly {:status 200})]
          (with-transfer-fault
            room
            (fn [commit! command]
              (if (and @fail? (= :return (:kind command)))
                (throw (ex-info "Settlement refused" {:type :kontor.resource/insufficient}))
                (commit!)))
            (fn []
              (is (thrown? clojure.lang.ExceptionInfo
                           (dispatch/with-dispatch-accounting
                             (gateway/request! request) (dispatch/settle-dispatches! 1200M))))
              (is (= :pending (:reservation-reconciliation (dispatch/dispatch-accounting-state owner))))
              (is (= :submitted (-> (dispatch/dispatch-accounting-state owner) :calls first :dispatches first :release-command-state)))
              (reset! fail? false)
              (dispatch/reconcile-dispatch-owner! owner room run-id)
              (is (= 8800M (left room run-id)))
              (is (= :complete (:reservation-reconciliation (dispatch/dispatch-accounting-state owner)))))))))))

(deftest raw-success-response-closes-if-its-final-accounting-loses-acknowledgement
  (with-funded-run
    1M 10000M
    (fn [room run-id]
      (let [owner (dispatch/make-dispatch-owner) fail? (atom true) closed? (atom false)
            body (proxy [ByteArrayInputStream] [(byte-array 0)] (close [] (reset! closed? true)))]
        (binding [resource/*model-scope* (assoc resource/*model-scope* :dispatch-owner owner)
                  dispatch/*dispatch-bound* 5000M gateway/*request-fn* (constantly {:status 200 :body body})]
          (with-transfer-fault
            room
            (fn [commit! command]
              (let [result (commit!)]
                (when (and @fail? (= :consume (:kind command))
                           (contains? (:resources command) resource/microdollars))
                  (throw (IOException. "Forfeit committed; acknowledgement unavailable")))
                result))
            (fn []
              (is (thrown? clojure.lang.ExceptionInfo (gateway/request! request)))
              (is @closed?)
              (is (= :pending (:reservation-reconciliation (dispatch/dispatch-accounting-state owner))))
              (reset! fail? false)
              (dispatch/reconcile-dispatch-owner! owner room run-id)
              (is (= 5000M (left room run-id)))
              (is (= :complete (:reservation-reconciliation (dispatch/dispatch-accounting-state owner)))))))))))

(deftest original-cleanup-hands-off-only-after-it-stops-touching-the-call
  (let [owner (dispatch/make-dispatch-owner) entered (promise) release (promise)
        worker (atom nil) finalizer (atom nil)]
    (try
      (with-redefs [dispatch/settle-dispatches! (fn [_] (deliver entered true) @release)]
        (reset! worker (future
                         (binding [resource/*model-scope* {:dispatch-owner owner}]
                           (try (dispatch/with-dispatch-accounting (throw (ex-info "Original failure" {})))
                                (catch Exception _ :failed)))))
        (is (= true (deref entered 5000 :timeout)))
        (is (= [:active] (mapv :phase (:calls (dispatch/dispatch-accounting-state owner)))))
        (reset! finalizer (future (dispatch/reconcile-dispatch-owner! owner nil nil) :done))
        (is (= :waiting (deref @finalizer 20 :waiting)))
        (deliver release true)
        (is (= :failed (deref @worker 5000 :timeout)))
        (is (= :done (deref @finalizer 5000 :timeout)))
        (is (empty? (:calls @owner))))
      (finally (deliver release true)
               (when @worker (deref @worker 5000 nil))
               (when @finalizer (deref @finalizer 5000 nil))))))

(deftest conveyed-gateway-calls-cannot-reuse-a-different-threads-call-record
  (with-funded-run
    2M 10000M
    (fn [_ _]
      (doseq [start-before-exit? [true false]]
        (let [owner (dispatch/make-dispatch-owner) start (promise) entered (promise) release (promise)
              child (atom nil)]
          (try
            (binding [resource/*model-scope* (assoc resource/*model-scope* :dispatch-owner owner)
                      dispatch/*dispatch-bound* 0M
                      gateway/*request-fn* (fn [_] (deliver entered true) @release {:status 200})]
              (dispatch/with-dispatch-accounting
                (reset! child (future @start (gateway/request! request)))
                (when start-before-exit?
                  (deliver start true)
                  (is (= true (deref entered 5000 :timeout)))))
              (deliver start true)
              (is (= true (deref entered 5000 :timeout)))
              (let [state (dispatch/dispatch-accounting-state owner)]
                (is (= :pending (:reservation-reconciliation state)))
                (is (= 1 (count (:calls state)))))
              (deliver release true)
              (is (= 200 (:status (deref @child 5000 nil))))
              (dispatch/reconcile-dispatch-owner! owner nil nil)
              (is (= :complete (:reservation-reconciliation (dispatch/dispatch-accounting-state owner)))))
            (finally (deliver start true) (deliver release true)
                     (when @child (deref @child 5000 nil)))))))))

(defn- consumed
  "Microdollars the Room's ledger consumed into its sink."
  [room]
  (reduce (fn [n {:keys [kind resources]}]
            (if (= :consume kind) (+ n (get resources resource/microdollars 0M)) n))
          0M (:transfers (store/-resource-read-view (:store room)))))

(deftest the-answer-settles-its-reservation-by-consuming-its-cost
  (with-funded-run
    2M 1000000M
    (fn [room run-id]
      (binding [gateway/*request-fn* (fn [_] {:status 200})
                dispatch/*dispatches* (atom [])
                dispatch/*dispatch-bound* 5000M]
        (gateway/request! request)
        (is (= 995000M (left room run-id)) "the bound is reserved before the answer")
        (dispatch/settle-dispatches! 1200M)
        (is (= 998800M (left room run-id)) "the rest returns once the usage is known")
        (is (= 1200M (consumed room)) "the settlement consumed the usage's cost: nothing is held")
        (testing "settling again changes nothing"
          (dispatch/settle-dispatches! 1200M)
          (is (= 998800M (left room run-id)))
          (is (= 1200M (consumed room))))
        (testing "a further charge is a charge of its own, from the wallet"
          (is (= 100M (:charged (resource/charge-spend! 100M))))
          (is (= 998700M (left room run-id))))))))

(deftest a-cost-beyond-the-bound-takes-the-rest-from-the-wallet
  (with-funded-run
    2M 10000M
    (fn [room run-id]
      (binding [gateway/*request-fn* (fn [_] {:status 200})
                dispatch/*dispatches* (atom [])
                dispatch/*dispatch-bound* 1000M]
        (gateway/request! request)
        (dispatch/settle-dispatches! 1200M)
        (is (= 8800M (left room run-id)) "1000 from the reservation, 200 from the wallet")
        (is (= 1200M (consumed room)))
        (testing "settling again debits the rest once"
          (dispatch/settle-dispatches! 1200M)
          (is (= 8800M (left room run-id))))))))

(deftest an-excess-debit-whose-acknowledgement-was-lost-is-found-by-its-receipt
  (with-funded-run
    2M 10000M
    (fn [room run-id]
      (binding [gateway/*request-fn* (fn [_] {:status 200})
                dispatch/*dispatches* (atom [])
                dispatch/*dispatch-bound* 1000M]
        (gateway/request! request)
        (let [wallet (kontor.resource/account-ref (resource/run-wallet-id run-id))
              lost (atom 0)]
          (with-transfer-fault room
            (fn [commit! command]
              (let [result (commit!)]
                (when (and (= :consume (:kind command)) (= wallet (:source command))
                           (contains? (:resources command) resource/microdollars)
                           (= 1 (swap! lost inc)))
                  (throw (IOException. "Excess committed; acknowledgement lost")))
                result))
            #(is (thrown? clojure.lang.ExceptionInfo (dispatch/settle-dispatches! 1200M))))
          (is (= 1 @lost))
          (is (not (:settled? (first @dispatch/*dispatches*))) "the record is not settled yet")
          (is (= 8800M (left room run-id)) "the excess committed once")
          (dispatch/settle-dispatches! 1200M)
          (is (:settled? (first @dispatch/*dispatches*)))
          (is (= 8800M (left room run-id)) "its replay found the receipt: no second debit")
          (is (= 1200M (consumed room))))))))

(deftest a-zero-bound-paid-record-debits-a-positive-price-from-the-wallet
  ;; a monetary dispatch whose bound is zero (zero-rate prices) reserves
  ;; nothing; a positive final price is still paid by its settlement, from
  ;; the wallet, what is left of it (v4 §3), so no consumer pays it again
  (with-funded-run
    2M 10000M
    (fn [room run-id]
      (binding [gateway/*request-fn* (fn [_] {:status 200})
                dispatch/*dispatches* (atom [])
                dispatch/*dispatch-bound* 0M]
        (gateway/request! request)
        (is (nil? (:reserve-command (first @dispatch/*dispatches*))))
        (dispatch/settle-dispatches! 1200M)
        (is (= 8800M (left room run-id)))
        (is (= 1200M (consumed room)))
        (dispatch/settle-dispatches! 1200M)
        (is (= 8800M (left room run-id)) "settled once")))))

(deftest a-cost-beyond-what-is-left-takes-what-is-left
  (with-funded-run
    1M 1000M
    (fn [room run-id]
      (binding [gateway/*request-fn* (fn [_] {:status 200})
                dispatch/*dispatches* (atom [])
                dispatch/*dispatch-bound* 900M]
        (gateway/request! request)
        (dispatch/settle-dispatches! 5000M)
        (is (= 0M (left room run-id)) "the provider was paid: the wallet gives what it has")
        (is (= 1000M (consumed room)))))))

(deftest an-ambiguous-dispatch-keeps-its-reservation
  (with-funded-run
    2M 1000000M
    (fn [room run-id]
      (binding [gateway/*request-fn* (fn [_] (throw (IOException. "broken")))
                dispatch/*dispatches* (atom [])
                dispatch/*dispatch-bound* 5000M]
        (is (thrown? IOException (gateway/request! request)))
        (dispatch/settle-dispatches! nil)
        (is (= 995000M (left room run-id)))))))

(deftest a-refused-dispatch-returns-its-reservation-at-once
  (with-funded-run
    2M 5000M
    (fn [room run-id]
      (let [credentials (reify gateway/Credentials
                          (credential-kind [_] :test)
                          (allowed-origins [_] #{"https://model.test"})
                          (resolve-auth! [_ _] {:headers {} :version :test})
                          (recover-auth! [_ _ _] true))
            called (atom 0)]
        (binding [gateway/*request-fn* (fn [_] (if (= 1 (swap! called inc)) {:status 401} {:status 200}))
                  dispatch/*dispatches* (atom [])
                  dispatch/*dispatch-bound* 5000M]
          (is (= 200 (:status (gateway/request! (assoc request :credentials credentials))))
              "a wallet that covers one bound can retry after a refusal")
          (is (= 0M (left room run-id)))
          (dispatch/settle-dispatches! 300M)
          (is (= 4700M (left room run-id))))))))

(deftest a-dispatch-without-a-bound-or-cover-does-not-leave
  (doseq [[why md bound] [["no bound" 1000000M nil] ["the wallet cannot cover it" 1000M 5000M]]]
    (testing why
      (with-funded-run
        1M md
        (fn [room run-id]
          (let [called (atom 0)]
            (binding [gateway/*request-fn* (fn [_] (swap! called inc) {:status 200})
                      dispatch/*dispatches* (atom [])
                      dispatch/*dispatch-bound* bound]
              (is (thrown? Exception (gateway/request! request)))
              (is (zero? @called))
              (is (= {resource/model-dispatches 1M resource/microdollars md}
                     (resource/run-balance room run-id))))))))))

(deftest a-funded-dispatch-must-be-settled-by-its-model-call
  (with-funded-run
    1M 1000000M
    (fn [_ _]
      (binding [gateway/*request-fn* (fn [_] {:status 200})
                dispatch/*dispatch-bound* 5000M]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"settles it"
                              (gateway/request! request)))))))

(deftest content-its-size-does-not-bound-has-no-bound
  (let [model {:pricing {:input 1.0 :output 2.0}}]
    (is (some? (dispatch/dispatch-bound model {:messages [{:content "hi"}]} 100 10)))
    (is (nil? (dispatch/dispatch-bound model {:messages [{:content [{:type "image_url" :image_url {:url "https://example.org/a.png"}}]}]} 100 10)))
    (is (nil? (dispatch/dispatch-bound model {:messages [{:content [{:type "image" :source {:type "url" :url "https://example.org/a.png"}}]}]} 100 10)))
    (is (nil? (dispatch/dispatch-bound model {:input [{:type "input_file" :file_id "file-1"}]} 100 10)))
    (is (nil? (dispatch/dispatch-bound model {:messages [{:content [{:type "document" :source {:type "base64" :media_type "application/pdf" :data "JVBERi0"}}]}]} 100 10))
        "an inline PDF's encoded size does not bound its pages")
    (is (nil? (dispatch/dispatch-bound model {:messages [{:content [{:type "input_audio" :input_audio {:data "AA" :format "wav"}}]}]} 100 10)))
    (is (nil? (dispatch/dispatch-bound model {:messages []} 100 nil)) "no output limit")
    (is (nil? (dispatch/dispatch-bound {:pricing {:input 1.0}} {} 100 10)) "no output price")
    (testing "a URL or file id in a tool call's arguments is data, not content"
      (is (some? (dispatch/dispatch-bound
                  model
                  {:messages [{:role "assistant"
                               :content [{:type "tool_use" :id "t" :name "fetch"
                                          :input {:url "https://example.org" :file_id "f-1"
                                                  :type "document"}}]}
                              {:role "assistant"
                               :tool_calls [{:type "function"
                                             :function {:name "fetch" :arguments "{\"url\":\"https://example.org\"}"}}]}]
                   :tools [{:name "fetch" :input_schema {:type "object" :properties {:url {:type "string"}}}}]}
                  100 10))))
    (testing "an inline image is bounded by a per-image allowance, not its bytes"
      (is (< (dispatch/dispatch-bound model {:messages [{:content "x"}]} 100 10)
             (dispatch/dispatch-bound model {:messages [{:content [{:type "image_url" :image_url {:url "data:image/png;base64,AA"}}]}]} 100 10))))))

(deftest a-stream-without-final-usage-keeps-its-reservation
  (with-funded-run
    3M 10000000M
    (fn [room run-id]
      (let [sse (str "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"hi\"}}]}\n\n")
            model "gpt-5.6-luna"
            spent (atom nil)]
        (binding [gateway/*request-fn*
                  (fn [_] {:status 200 :body (ByteArrayInputStream. (.getBytes sse "UTF-8"))})]
          (with-redefs-fn {#'dvergr.model.providers/get-provider!
                           (constantly (openai/create {:api-key "test" :base-url "https://model.test"}))
                           #'dvergr.model.providers/ensure-initialized! (constantly nil)
                           #'dispatch/settle-dispatches!
                           (let [settle dispatch/settle-dispatches!]
                             (fn [cost] (reset! spent cost) (settle cost)))}
            #(let [response (chat/chat [{:role "user" :content "hello"}] {:model model :max-tokens 100})]
               (is (= {:input-tokens 0 :output-tokens 0} (:usage response))
                   "no usage is left for the caller to charge on top"))))
        (is (nil? @spent) "a truncated stream reports no final usage")
        (is (< (left room run-id) 10000000M) "its reservation is consumed whole")))))

(defn- settled-dispatch!
  "One funded dispatch whose answer settles at `cost`."
  [cost]
  (binding [gateway/*request-fn* (fn [_] {:status 200})
            dispatch/*dispatches* (atom [])
            dispatch/*dispatch-bound* 5000M]
    (gateway/request! request)
    (dispatch/settle-dispatches! cost)))

(deftest settled-calls-keep-nothing-and-a-later-charge-pays-from-the-wallet
  (with-funded-run
    3M 1000000M
    (fn [room run-id]
      (settled-dispatch! 100M)
      (settled-dispatch! 200M)
      (is (= 999700M (left room run-id)))
      (is (= 300M (consumed room)) "each settlement consumed its own call's cost")
      (is (every? #(not= :hold (:purpose %))
                  (vals (:accounts (store/-resource-read-view (:store room)))))
          "no hold account is opened")
      (is (= 50M (:charged (resource/charge-spend! 50M))))
      (is (= 999650M (left room run-id))))))

(deftest a-model-call-reserves-from-its-request-and-settles-at-the-usage-price
  (with-funded-run
    3M 10000000M
    (fn [room run-id]
      (let [sse (str "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"hi\"}}]}\n\n"
                     "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                     "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":10}}\n\n"
                     "data: [DONE]\n\n")
            seen (atom nil)
            model "gpt-5.6-luna"
            {:keys [input output]} (:pricing (registry/get-model model))]
        (binding [gateway/*request-fn*
                  (fn [_] (reset! seen (left room run-id))
                    {:status 200 :body (ByteArrayInputStream. (.getBytes sse "UTF-8"))})]
          (with-redefs-fn {#'dvergr.model.providers/get-provider!
                           (constantly (openai/create {:api-key "test" :base-url "https://model.test"}))
                           #'dvergr.model.providers/ensure-initialized! (constantly nil)}
            #(let [response (chat/chat [{:role "user" :content "hello"}] {:model model :max-tokens 100})]
               (is (= "hi" (:content response)))
               (is (true? (:usage-settled response)) "the answer says its settlement paid it")
               (is (true? (:priced? (:priced response))) "and carries its one price")
               (is (< @seen 10000000M) "the bound was reserved before the dispatch left")
               (is (= (- 10000000M (bigdec (+ (* 100 input) (* 10 output))))
                      (left room run-id))
                   "settled at the usage's price, nothing else kept"))))))))

(deftest a-funded-retired-model-call-reserves-settles-and-charges-the-successor
  (with-funded-run
    3M 10000000M
    (fn [room run-id]
      (let [ctx (chat-ctx/create-chat-context {:title "funded successor" :with-sci? false
                                               :execution-context (:ctx room)})
            old "accounts/fireworks/models/kimi-k2p5"
            successor "accounts/fireworks/models/kimi-k3"
            sent (atom nil)
            reserved (atom nil)
            bounded-model (atom nil)
            bound dispatch/dispatch-bound
            sse (str "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"hi\"}}]}\n\n"
                     "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                     "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":1000,\"completion_tokens\":0}}\n\n"
                     "data: [DONE]\n\n")]
        (try
          (binding [gateway/*request-fn*
                    (fn [request]
                      (reset! sent (:model (json/read-value (:body request) json/keyword-keys-object-mapper)))
                      (reset! reserved (- 10000000M (left room run-id)))
                      {:status 200 :body (ByteArrayInputStream. (.getBytes sse "UTF-8"))})]
            (with-redefs-fn {#'dvergr.model.providers/get-provider!
                             (constantly (openai/create {:api-key "test" :base-url "https://model.test"}))
                             #'dvergr.model.providers/ensure-initialized! (constantly nil)
                             #'dispatch/dispatch-bound
                             (fn [model & args]
                               (reset! bounded-model (:id model))
                               (apply bound model args))}
              #(is (= :complete (agent/run-agent-turn! ctx {:provider :fireworks :model old :tools {}
                                                            :auto-compact? false
                                                            :model-opts {:max-tokens 100}})))))
          (is (= successor @sent @bounded-model))
          (is (< 3000M @reserved) "the successor's bound was reserved before egress")
          (is (= {resource/model-dispatches 2M resource/microdollars 9997000M}
                 (resource/run-balance room run-id)) "one admission and one usage charge")
          (is (= 3000 (:used (chat-ctx/get-budget ctx))
                 (dvergr.chat.accounting/get-total-cost (:db-conn ctx) (:chat-id ctx))))
          (is (= #{[successor :input-tokens 3000] [successor :output-tokens 0]}
                 (set (dh/q '[:find ?model ?resource ?cost :in $ ?chat-id
                              :where [?c :chat/id ?chat-id] [?l :ledger/context ?c]
                              [?l :ledger/resource ?resource]
                              [?l :ledger/model ?model] [?l :ledger/cost-microdollars ?cost]]
                            @(:db-conn ctx) (:chat-id ctx)))))
          (is (= 3000M (consumed room)) "the settlement paid the usage; the turn did not pay it again")
          (finally (chat-ctx/close-chat! ctx)))))))

(deftest final-usage-requires-both-reported-counts
  (doseq [[adapter events]
          [[(openai/create {:api-key "test"})
            (fn [in out] [["message" {:usage {:prompt_tokens in :completion_tokens out}}]])]
           [(codex/create {:credentials ::fake})
            (fn [in out] [["response.completed" {:response {:usage {:input_tokens in :output_tokens out}}}]])]
           [(dvergr.model.api.anthropic/create {:api-key "test"})
            (fn [in out] [["message_start" {:message {:usage (if in {:input_tokens in} {})}}]
                          ["message_delta" {:delta {:stop_reason "end_turn"}
                                            :usage (if out {:output_tokens out} {})}]])]]
          [in out final?] [[0 0 true] [nil 1 false] [1 nil false]]]
    (let [state (reduce (fn [s [kind data]] (provider/accumulate-event adapter s kind data nil))
                        (provider/create-accumulator adapter nil) (events in out))]
      (is (= final? (:usage-final? (provider/extract-response adapter state)))
          (str (type adapter) " " [in out])))))

(deftest anthropic-usage-counts-cached-input-and-is-final-with-the-stop-reason
  (let [p (dvergr.model.api.anthropic/create {:api-key "test"})
        state (provider/create-accumulator p nil)
        state (provider/accumulate-event p state "message_start"
                                         {:message {:id "m" :model "claude"
                                                    :usage {:input_tokens 10
                                                            :cache_read_input_tokens 1000
                                                            :cache_creation_input_tokens 200
                                                            :output_tokens 1}}} nil)
        started (provider/extract-response p state)
        state (provider/accumulate-event p state "message_delta"
                                         {:delta {:stop_reason "end_turn"} :usage {:output_tokens 42}} nil)
        done (provider/extract-response p state)]
    (is (false? (:usage-final? started)) "the opening usage is not final")
    (is (= {:input-tokens 1210 :output-tokens 42 :cache-read-tokens 1000 :cache-creation-tokens 200}
           (:usage done)))
    (is (true? (:usage-final? done)))
    (testing "cache writes kept an hour are priced at their own rate"
      (let [state (provider/accumulate-event p (provider/create-accumulator p nil) "message_start"
                                             {:message {:usage {:input_tokens 0
                                                                :cache_creation_input_tokens 10000
                                                                :cache_creation {:ephemeral_5m_input_tokens 0
                                                                                 :ephemeral_1h_input_tokens 10000}}}}
                                             nil)
            usage (:usage (provider/extract-response p state))]
        (is (= 10000 (:cache-write-1h-tokens usage)))
        (is (= 100000 (:microdollars (dvergr.agent.spend/of-usage "claude-opus-4-7" usage)))
            "10,000 one-hour writes at $10 per million")
        (is (= 100000 (dvergr.chat.accounting/calculate-cost :cache-write-1h-tokens 10000
                                                             {:model "claude-opus-4-7"}))
            "chat accounting prices them as settlement does")
        (is (= 100000 (:microdollars (dvergr.agent.spend/of-budget
                                      "claude-opus-4-7"
                                      {:used 100000 :by-type {:cache-write-1h-tokens 10000}}))))))))

(deftest a-long-prompt-is-bounded-settled-and-charged-at-its-band
  (let [haiku (registry/get-model "claude-haiku-5-5")
        usage {:input-tokens 100001 :output-tokens 64000}
        billed (+ (* 100001 0.50) (* 64000 2.50))]
    (is (<= billed (dispatch/dispatch-bound haiku {:messages []} 300000 64000))
        "the bound covers the long-context band")
    (is (= (Math/round billed) (:microdollars (dvergr.agent.spend/of-usage "claude-haiku-5-5" usage)))
        "settlement prices the whole request in its band")
    (is (= (Math/round (* 100001 0.50))
           (dvergr.chat.accounting/calculate-cost :input-tokens 100001
                                                  {:model "claude-haiku-5-5" :prompt-tokens 100001}))
        "chat accounting prices it in the same band")
    (is (= (Math/round (* 1000 0.10))
           (dvergr.chat.accounting/calculate-cost :input-tokens 1000
                                                  {:model "claude-haiku-5-5" :prompt-tokens 1000})))))

(deftest the-persisted-ledger-prices-a-long-prompt-in-its-band
  (let [cfg {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}
        chat-id (random-uuid)]
    (dh/create-database cfg)
    (let [conn (dh/connect cfg)]
      (try
        (schema/ensure-full-schema! conn)
        (dh/transact conn [(schema/create-chat-entity {:id chat-id :title "ledger"})])
        (let [{:keys [cost-microdollars]}
              (dvergr.chat.accounting/record-usage! conn chat-id :input-tokens 100001
                                                    :model "claude-haiku-5-5" :prompt-tokens 100001)]
          (is (= (Math/round (* 100001 0.50)) cost-microdollars))
          (is (= cost-microdollars
                 (dh/q '[:find ?u . :in $ ?id :where [?c :chat/id ?id] [?c :chat/budget-used ?u]]
                       @conn chat-id))
              "what is persisted, and restored after a restart, is the band's cost"))
        (finally (dh/release conn))))))

(deftest a-judge-retry-preserves-the-price-of-known-usage-and-the-gap
  (let [model "gpt-5.6-luna"
        judging (resource/spending nil [:test])
        usage {:input-tokens 100 :output-tokens 10}]
    (binding [resource/*spend-wallet* judging]
      (doseq [response [{:content "yes" :usage usage :usage-incomplete? true}
                        {:content "yes" :usage usage}]]
        (with-redefs [chat/chat (fn [& _] response)]
          (is (= "yes" ((#'catalog-room/model-judge model) "Question"))))))
    (let [report (spend/of-calls @(:calls judging))]
      (is (= 64 (:microdollars report)))
      (is (false? (:priced? report)))
      (is (false? (get-in report [:by-model model :priced?])))
      (is (false? (:usage-reported? (spend/measurements [report])))))))

(deftest a-judged-answer-is-priced-once-from-its-response-to-its-report
  ;; an ungoverned judge whose answer reports its final usage: the response
  ;; carries its one price; the judge charges it and the report folds it,
  ;; whatever the rates are by then
  (with-funded-run
    1M 10000000M
    (fn [room run-id]
      (let [sse (str "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"yes\"}}]}\n\n"
                     "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                     "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":10}}\n\n"
                     "data: [DONE]\n\n")
            model "gpt-5.6-luna"
            priced-usage pricing/priced-usage
            pricings (atom 0)
            judging (resource/spending (resource/spend-wallet room run-id) [:observe run-id])
            before (left room run-id)]
        (with-redefs-fn {#'dvergr.model.providers/get-provider!
                         (constantly (openai/create {:api-key "test" :base-url "https://model.test"}))
                         #'dvergr.model.providers/ensure-initialized! (constantly nil)
                         #'pricing/priced-usage (fn [& args] (swap! pricings inc) (apply priced-usage args))}
          (fn []
            (binding [gateway/*request-fn* (fn [_] {:status 200 :body (ByteArrayInputStream. (.getBytes sse "UTF-8"))})
                      resource/*model-scope* nil
                      resource/*spend-wallet* judging]
              (is (= "yes" ((#'catalog-room/model-judge model) "Is it?"))))
            (let [[{:keys [priced]} :as calls] @(:calls judging)
                  md (:microdollars priced)]
              (is (= 1 (count calls)))
              (is (pos? md))
              (is (= 1 @pricings) "priced once, where the answer came back")
              (is (= (bigdec md) (- before (left room run-id))) "the judge charged that price")
              (testing "the rates change before the report"
                (with-redefs-fn {#'registry/long-context-pricing (constantly nil)
                                 #'registry/pricing-of (constantly {:input 1000 :output 1000})}
                  #(is (= md (:microdollars (spend/of-calls calls))) "the report keeps the answer's price")))
              (is (= 1 @pricings) "nothing priced it again"))))))))

(deftest reported-tokens-count-cache-writes-once
  ;; the bill takes the larger of the two names of one count; so does the report
  (let [usage {:input-tokens 1000 :output-tokens 10 :cache-creation-tokens 300 :cache-write-tokens 300}]
    (is (= {:input 1000 :output 10 :cache-write 300} (:tokens (spend/of-usage "gpt-5.6-luna" usage))))
    (is (= 300 (get-in (spend/of-roles {:driver "gpt-5.6-luna"} {:driver usage}) [:tokens :cache-write])))))

(deftest parallel-calls-share-an-owner-but-settle-independently
  (with-funded-run
    2M 10000M
    (fn [room run-id]
      (let [owner (dispatch/make-dispatch-owner)
            both (java.util.concurrent.CountDownLatch. 2)
            release (promise)]
        (binding [resource/*model-scope* (assoc resource/*model-scope* :dispatch-owner owner)
                  gateway/*request-fn* (fn [_]
                                         (.countDown both)
                                         @release
                                         {:status 200})]
          (let [workers (mapv (fn [cost]
                                (future
                                  (dispatch/with-dispatch-accounting
                                    (binding [dispatch/*dispatch-bound* 3000M] (gateway/request! request))
                                    (dispatch/settle-dispatches! cost))
                                  :done))
                              [1000M 100M])]
            (try
              (is (.await both 10 java.util.concurrent.TimeUnit/SECONDS))
              (is (= 2 (count (:calls (dispatch/dispatch-accounting-state owner)))))
              (is (= 4000M (left room run-id)))
              (finally
                (deliver release true)
                (doseq [w workers] (is (= :done (deref w 10000 :timeout))))))
            (dispatch/reconcile-dispatch-owner! owner room (resource/run-wallet-id run-id))
            (is (= :complete (:reservation-reconciliation (dispatch/dispatch-accounting-state owner))))
            (is (= 8900M (left room run-id)))))))))

(deftest inline-image-reservations-are-independent-of-base64-length
  (let [model (registry/get-model! "gpt-6.3-astra")
        url #(str "data:image/png;base64," (.encodeToString (java.util.Base64/getEncoder) (byte-array %)))
        amount (fn [provider body]
                 (dispatch/dispatch-bound model body (alength (json/write-value-as-bytes body))
                                          100 {:provider provider}))
        small (url 3)
        big (url 480000)
        part (fn [x] {:type "image_url" :image_url {:url x}})
        message (fn [x] {:role "user" :content [(part x)]})
        request (fn [x] {:model (:id model) :messages [(message x)]})
        cost #(amount :openai (request %))]
    (is (= (cost small) (cost big)))
    (let [at #(assoc-in (message big) [:content 0 :image_url :detail] %)
          priced (fn [& details] (amount :openai {:model (:id model) :messages (mapv at details)}))]
      (is (< (priced "low") (priced "high") (priced "original")))
      (is (< (priced "high") (priced "auto")))
      (is (< (priced "low" "high") (priced "original") (priced "low" "original")))
      (is (< 12000000M (priced "unsupported"))))
    (is (< (cost big) 500000M))
    (is (nil? (cost "https://example.org/x.png")))
    (is (nil? (amount :codex-subscription {:model (:id model)
                                           :input [{:type "message" :role "user"
                                                    :content [{:type "input_image" :image_url "https://example.org/x.png"}]}]})))
    (is (< (cost small) (amount :openai (assoc (request big) :messages [(message big) (message big)]))))
    (is (< (cost big) (cost (str big "!"))) "invalid encoding keeps the entire byte bound")
    (doseq [body [{:model (:id model) :messages [{:role "user" :content big}]}
                  {:model (:id model) :tools [(message big)]}
                  {:model (:id model) :messages [{:role "assistant" :content [(part big)]}]}
                  {:model (:id model) :messages [{:role "user" :content [{:type "tool_use" :input (message big)}]}]}
                  (assoc (request big) :model "other")
                  (assoc (request big) :metadata (message big))]]
      (is (< 12000000M (amount :openai body)) "ordinary text remains in the long price band"))
    (is (< 12000000M (amount :other (request big))) "other providers retain the byte bound")
    (is (< 12000000M (dispatch/dispatch-bound (dissoc model :image-token-bound)
                                              (request big) 640100 100)) "unknown image pricing retains the byte bound")))

(deftest astra-reserves-and-settles-at-the-same-context-boundary
  (let [id "gpt-6.3-astra@high"
        model (registry/get-model! id)]
    (doseq [[n write output] [[272000 10 40] [272001 20 60]]]
      (let [bound (dispatch/dispatch-bound model {} (- n dispatch/dispatch-overhead-tokens) 1)
            usage {:input-tokens n :cache-write-tokens n :output-tokens 1}]
        (is (= (bigdec (+ (* n write) output)) bound))
        (is (== bound (:microdollars (pricing/priced-usage id usage))))))))
