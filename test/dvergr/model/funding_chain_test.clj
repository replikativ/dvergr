(ns dvergr.model.funding-chain-test
  "Pools and funding chains: a host opens pool wallets under the Room root,
   and a money-governed Run allocated with `:draw-from` draws what a
   reservation lacks from the first wallet of its chain that covers it,
   before egress; its seal returns its draws in reverse order
   (doc/worlds-and-forks.md, Worlds, savepoints and budgets)."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [dvergr.agent.run :as run]
            [dvergr.chat.schema :as schema]
            [dvergr.discourse :as d]
            [dvergr.model.gateway :as gateway]
            [dvergr.model.reservation-test :as fixture]
            [dvergr.resource :as resource]
            [dvergr.resource.allocation :as allocation]
            [dvergr.resource.dispatch :as dispatch]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.resource.lifecycle-support :as support]
            [dvergr.resource.recovery :as recovery]
            [dvergr.resource.seal :as seal]
            [dvergr.resource.statement :as statement]
            [dvergr.room.store :as store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.test-support :as ts]
            [kontor.gate :as gate]
            [kontor.resource.identity :as kontor])
  (:import [java.io IOException]
           [java.util Date]
           [java.util.concurrent CountDownLatch TimeUnit]))

(def ^:private minted 100000M)

(defn- with-room
  "`f` with a control Room whose root holds `minted` microdollars, and its
   connection. Every wallet `f` registers (`:close!`) is closed after it."
  [f]
  (let [cfg {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}
        id (keyword (str "funding-chain-" (random-uuid)))
        chat-id (random-uuid)]
    (dh/create-database cfg)
    (let [conn (dh/connect cfg)]
      (schema/ensure-full-schema! conn)
      (dh/transact conn [(merge (schema/create-chat-entity {:id chat-id :title "chains"})
                                {:room/slug (store/room-id->slug id) :room/type :internal})])
      (resource/install-connection! conn id chat-id)
      (let [room (d/make-room {:id id :ctx (rctx/world) :store (datahike-store/make conn)})
            runs (atom [])]
        (try
          (ts/mint! room {:id (random-uuid) :resources {resource/microdollars minted}})
          (f room conn runs)
          (finally
            ;; children first, pools last (opened first)
            (doseq [[_ w] (reverse @runs)]
              (lifecycle/close-wallet! room w)
              (lifecycle/await-closed! room w 10000))
            (doseq [[kind w] @runs :when (= :run kind)] (run/finish! w :completed))
            (d/close-room! room)
            (dh/release conn)))))))

(defn- start-run!
  "A durable Run of `room`, closed after the test."
  [room runs]
  (let [run-id (random-uuid) trigger (d/message :test :_runs "chain" nil {:role :user})]
    (d/post! room trigger)
    (run/start! room :test trigger nil {:id run-id})
    (swap! runs conj [:run run-id])
    run-id))

(defn- allocated-run!
  "A Run allocated `resources` with `opts` (under `parent`, when given)."
  ([room runs resources opts] (allocated-run! room runs nil resources opts))
  ([room runs parent resources opts]
   (let [run-id (start-run! room runs)]
     (resource/allocate-run! room run-id parent resources opts)
     run-id)))

(defn- pool!
  "An open pool holding `amount` microdollars from the root, closed after
   the test."
  [room runs amount]
  (let [pool (random-uuid)]
    (resource/open-pool! room pool)
    (swap! runs conj [:pool pool])
    (when (pos? amount)
      (resource/fund-pool! room pool {:id (random-uuid) :resources {resource/microdollars amount}}))
    pool))

(defn- md [room wallet] (get (resource/balance room (kontor/account-ref wallet)) resource/microdollars 0M))
(defn- root [room] (resource/room-wallet-id (:id room)))

(defn- in-run
  "`f` under Run `run-id`'s model scope and spend wallet."
  [room run-id f]
  (binding [resource/*model-scope* (resource/model-scope room run-id)
            resource/*spend-wallet* (resource/spending (resource/spend-wallet room run-id) [:test run-id])]
    (f)))

(def ^:private request @#'fixture/request)

(defn- dispatch!
  "One gateway dispatch bounded at `bound`, settled at `cost`."
  [bound cost request-fn]
  (binding [gateway/*request-fn* request-fn
            dispatch/*dispatch-bound* bound]
    (dispatch/with-dispatch-accounting
      (gateway/request! request)
      (dispatch/settle-dispatches! cost))))

(defn- refusal [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(defn- close! [room wallet]
  (lifecycle/close-wallet! room wallet)
  (:state (lifecycle/await-closed! room wallet 10000)))

(def ^:private governed {:money-governed? true})

(defn- fact-tx [db attr id]
  (dh/q '[:find ?tx . :in $ ?a ?id :where [_ ?a ?id ?tx]] db attr id))

(deftest allocation-commits-policy-with-wallet
  (with-room
    (fn [room conn runs]
      (let [parent (allocated-run! room runs {resource/microdollars 50M} (assoc governed :list-price? true))
            chain [parent]]
        (doseq [amount [0M 10M]]
          (let [id (start-run! room runs)
                allocate #(resource/allocate-run! room id parent {resource/microdollars amount} {:draw-from chain})
                submit gate/transact-with-validation
                lost? (atom false)
                before (:max-tx @conn)
                result (with-redefs [gate/transact-with-validation
                                     (fn [c tx]
                                       (let [result (submit c tx)]
                                         (if (and (identical? c conn) (dh/entity @conn (kontor/account-ref id))
                                                  (compare-and-set! lost? false true))
                                           (throw (IOException. "lost allocation acknowledgment"))
                                           result)))]
                         (allocate))
                db @conn
                wallet-tx (fact-tx db :kontor.resource-account/id id)
                grant-tx (fact-tx db :kontor.resource-transfer/id (resource/allocation-id id))]
            (is @lost?)
            (is (= (inc before) wallet-tx (:max-tx db)))
            (is (= wallet-tx (fact-tx db :dvergr.ledger-marker/id (allocation/policy-mark id :list-price?))))
            (is (= wallet-tx (dh/q '[:find ?tx . :in $ ?id
                                     :where [?w :kontor.resource-account/id ?id]
                                     [?w :dvergr.resource-account/draw-from _ ?tx]] db id)))
            (is (= (when (pos? amount) wallet-tx) grant-tx))
            (is (= (when (pos? amount) :duplicate) (get-in result [:receipt :status])))
            (is (= {:money-governed? true :list-price? true :draw-from chain}
                   (resource/run-dispatch-policy room id)))
            (is (= result (allocate)))
            (is (= (:max-tx db) (:max-tx @conn)))
            (is (= amount (md room id)))
            (when (pos? amount)
              (is (= :room-store/invalid-run-resource-allocation
                     (:type (refusal #(resource/allocate-run! room id parent {} {:draw-from chain}))))))))
        (is (= 40M (md room parent)))))))

(deftest a-refused-allocation-leaves-no-policy
  (with-room
    (fn [room conn runs]
      (let [id (start-run! room runs)]
        (is (= :kontor.resource/insufficient
               (:type (refusal #(resource/allocate-run! room id nil {resource/microdollars (inc minted)}
                                                        (assoc governed :list-price? true))))))
        (is (nil? (dh/entity @conn (kontor/account-ref id))))
        (is (nil? (fact-tx @conn :kontor.resource-transfer/id (resource/allocation-id id))))
        (is (= {:money-governed? false :list-price? false} (resource/run-dispatch-policy room id)))
        (is (= minted (md room (root room))))))))

(deftest first-grant-cannot-upgrade-a-concurrent-open
  (with-room
    (fn [room conn runs]
      (doseq [policy [nil governed]]
        (let [id (start-run! room runs)
              submit gate/transact-with-validation
              opened? (atom false)
              ;; Force an identical bare account to appear between the
              ;; allocator's read and submission, without a policy marker.
              error (with-redefs [gate/transact-with-validation
                                  (fn [c tx]
                                    (when (and (identical? c conn) (compare-and-set! opened? false true))
                                      (store/-open-resource-wallet!
                                       (:store room) {:id id :owner [:run/id id] :purpose :run
                                                      :name (str "Run " id) :refund-to (root room)}))
                                    (submit c tx))]
                      (refusal #(resource/allocate-run! room id nil {resource/microdollars 10M} policy)))]
          (is @opened?)
          (is (= (when policy ::resource/dispatch-policy-conflict) (:type error)))
          (is (false? (:money-governed? (resource/run-dispatch-policy room id))))
          (is (= (if policy 0M 10M) (md room id))))))))

(deftest an-empty-wallet-checks-liveness-at-the-writer
  (with-room
    (fn [room conn runs]
      (let [id (start-run! room runs)
            submit gate/transact-with-validation
            finished? (atom false)
            error (with-redefs [gate/transact-with-validation
                                (fn [c tx]
                                  (when (and (identical? c conn) (compare-and-set! finished? false true))
                                    (run/finish! id :completed))
                                  (submit c tx))]
                    (refusal #(resource/allocate-run! room id nil {} (assoc governed :draw-from [(root room)]))))]
        (is @finished?)
        (is (= :room-store/terminal-run-resource-allocation (:type error)))
        (is (nil? (dh/entity @conn (kontor/account-ref id))))
        (is (false? (:money-governed? (resource/run-dispatch-policy room id))))))))

(deftest legacy-standalone-policy-is-preserved
  (with-room
    (fn [room conn runs]
      (let [id (start-run! room runs)
            marker (allocation/policy-mark id :money-governed?)]
        (store/-mark! (:store room) marker)
        (let [before (fact-tx @conn :dvergr.ledger-marker/id marker)]
          (is (some? before))
          (resource/allocate-run! room id nil {resource/microdollars 10M} governed)
          (is (= before (fact-tx @conn :dvergr.ledger-marker/id marker)))
          (is (:money-governed? (resource/run-dispatch-policy room id))))))))

;; ---------------------------------------------------------------------------
;; Pools
;; ---------------------------------------------------------------------------

(deftest a-pool-is-funded-from-the-root-returns-to-it-and-conserves
  (with-room
    (fn [room _ _]
      (let [pool (random-uuid) fund (random-uuid)]
        (is (= (kontor/account-ref pool) (resource/open-pool! room pool)))
        (is (= (kontor/account-ref pool) (resource/open-pool! room pool)) "a replay of the open is answered")
        (resource/fund-pool! room pool {:id fund :resources {resource/microdollars 4000M}})
        (resource/fund-pool! room pool {:id fund :resources {resource/microdollars 4000M}})
        (is (= {resource/microdollars 4000M} (resource/pool-balance room pool)) "a replayed funding moves nothing new")
        (resource/return-from-pool! room pool {:id (random-uuid) :resources {resource/microdollars 1000M}})
        (is (= 3000M (md room pool)))
        (is (= (- minted 3000M) (md room (root room))))
        (testing "a pool cannot give more than it holds, nor the root more than it has"
          (is (= :kontor.resource/insufficient
                 (:type (refusal #(resource/return-from-pool! room pool {:id (random-uuid) :resources {resource/microdollars 3001M}})))))
          (is (= :kontor.resource/insufficient
                 (:type (refusal #(resource/fund-pool! room pool {:id (random-uuid) :resources {resource/microdollars (* 2 minted)}}))))))
        (is (= {:state :sealed} (select-keys (resource/close-pool! room pool 10000) [:state])))
        (is (= minted (md room (root room))) "its seal returned what it held to the root")
        (testing "a closed pool takes nothing and is not opened again"
          (is (some? (:type (refusal #(resource/fund-pool! room pool {:id (random-uuid) :resources {resource/microdollars 1M}})))))
          (is (= ::resource/pool-closed (:type (refusal #(resource/open-pool! room pool))))))
        (testing "only a pool is a pool"
          (is (= ::resource/not-a-pool (:type (refusal #(resource/fund-pool! room (random-uuid) {:id (random-uuid) :resources {resource/microdollars 1M}})))))
          (is (= ::resource/not-a-pool (:type (refusal #(resource/close-pool! room (root room)))))))))))

;; ---------------------------------------------------------------------------
;; Drawing on demand
;; ---------------------------------------------------------------------------

(deftest a-run-with-nothing-allocated-draws-its-shortfall-from-its-pool-before-egress
  (with-room
    (fn [room _ runs]
      (let [pool (pool! room runs 10000M)
            run-id (allocated-run! room runs {resource/microdollars 0M} (assoc governed :draw-from [pool]))]
        (is (= {:money-governed? true :list-price? false :draw-from [pool]} (resource/run-dispatch-policy room run-id)))
        (is (= {:room room :run-id run-id :admission? false :money-governed? true :list-price? false :draw-from [pool]}
               (resource/model-scope room run-id)))
        (is (zero? (md room run-id)))
        (in-run room run-id
                (fn []
                  (let [seen (atom nil)]
                    (dispatch! 4000M 1000M (fn [_] (reset! seen [(md room pool) (md room run-id)]) {:status 200}))
                    (is (= [6000M 0M] @seen) "the shortfall left the pool and was reserved before egress")
                    (is (= 3000M (md room run-id)) "settled at its cost, the rest back in the Run's wallet"))
                  (dispatch! 2000M 500M (fn [_] {:status 200}))
                  (is (= 6000M (md room pool)) "a bound the wallet covers draws nothing")
                  (is (= 2500M (md room run-id)))))
        (is (= :sealed (close! room run-id)))
        (is (= 8500M (md room pool)) "the close returned what the Run drew and did not spend")
        (is (= minted (+ (md room (root room)) (md room pool) 1500M)) "conserved: root, pool and what was spent")))))

(deftest a-cost-beyond-its-bound-is-drawn-from-the-chain-too
  ;; the wallet holds nothing beside its reservation, so the excess left it
  ;; empty and ended the Run although its pool still had money
  (with-room
    (fn [room _ runs]
      (let [pool (pool! room runs 10000M)
            run-id (allocated-run! room runs {resource/microdollars 0M} (assoc governed :draw-from [pool]))]
        (in-run room run-id
                (fn []
                  (dispatch! 4000M 4500M (fn [_] {:status 200}))
                  (is (= [5500M 0M] [(md room pool) (md room run-id)]) "the pool paid the whole cost")
                  (is (= 0M (get-in (statement/statement room run-id) [:totals :unpaid])))
                  (is (false? (resource/spend-exhausted?)) "the Run goes on: its pool has money")
                  (dispatch! 5500M 6000M (fn [_] {:status 200}))
                  (is (= 0M (md room pool)))
                  (is (= 500M (get-in (statement/statement room run-id) [:totals :unpaid]))
                      "what no wallet covers stays unpaid")
                  (is (true? (resource/spend-exhausted?)))))
        (is (= :sealed (close! room run-id)))))))

(deftest an-empty-pool-falls-back-to-the-room-root
  (with-room
    (fn [room _ runs]
      (let [pool (pool! room runs 1000M)
            run-id (allocated-run! room runs {} (assoc governed :draw-from [pool (root room)]))
            root-before (md room (root room))]
        (in-run room run-id #(dispatch! 4000M 4000M (fn [_] {:status 200})))
        (is (= 1000M (md room pool)) "a pool that cannot cover the shortfall whole gives nothing")
        (is (= (- root-before 4000M) (md room (root room))))))))

(deftest without-a-source-that-covers-it-the-dispatch-is-refused-before-egress
  (with-room
    (fn [room _ runs]
      (let [pool (pool! room runs 1000M)
            run-id (allocated-run! room runs {} (assoc governed :draw-from [pool]))
            root-before (md room (root room))
            calls (atom 0)]
        (in-run room run-id
                (fn []
                  (let [e (refusal #(dispatch! 4000M 1M (fn [_] (swap! calls inc) {:status 200})))]
                    (is (= ::dispatch/insufficient-funds (:type e)))
                    (is (= {:bound 4000M :draw-from [pool]} (select-keys e [:bound :draw-from]))))
                  (testing "it is not the unbounded refusal"
                    (is (= ::dispatch/unbounded-dispatch (:type (refusal #(dispatch! nil 1M (fn [_] (swap! calls inc) {:status 200})))))))))
        (is (zero? @calls))
        (is (= [1000M 0M root-before] [(md room pool) (md room run-id) (md room (root room))]) "nothing was debited")))))

(deftest the-close-returns-each-draw-to-its-source-in-reverse-order
  (with-room
    (fn [room _ runs]
      (let [pool (pool! room runs 4000M)
            run-id (allocated-run! room runs {resource/microdollars 1000M} (assoc governed :draw-from [pool (root room)]))]
        (in-run room run-id
                (fn []
                  ;; 3000 short: the pool covers it
                  (dispatch! 4000M 1000M (fn [_] {:status 200}))
                  (is (= [1000M 3000M] [(md room pool) (md room run-id)]))
                  ;; 2000 short: the pool cannot, the root does
                  (dispatch! 5000M 500M (fn [_] {:status 200}))
                  (is (= [1000M 4500M] [(md room pool) (md room run-id)]))))
        (is (= :sealed (close! room run-id)))
        (is (= 3500M (md room pool)) "the pool got back what was left of its draw after the root's")
        (is (= (- minted 5000M) (md room (root room))) "the root got its fallback draw back, the allocation was spent")
        (testing "a replayed close moves nothing"
          (is (= :duplicate (:status (store/-seal-wallet! (:store room) {:wallet run-id :exit :close}))))
          (is (= 3500M (md room pool))))
        (testing "beyond the draws, the remainder goes to the refund-to"
          (let [run-id (allocated-run! room runs {resource/microdollars 3000M} (assoc governed :draw-from [pool]))
                root-before (md room (root room))]
            (in-run room run-id #(dispatch! 4000M 100M (fn [_] {:status 200})))
            (is (= 2500M (md room pool)))
            (is (= :sealed (close! room run-id)))
            (is (= 3500M (md room pool)))
            (is (= (+ root-before 2900M) (md room (root room))))))))))

(deftest a-lost-draw-acknowledgement-draws-once
  (with-room
    (fn [room _ runs]
      (let [pool (pool! room runs 10000M)
            run-id (allocated-run! room runs {} (assoc governed :draw-from [pool]))
            st (:store room)
            lost? (atom true)
            draws (atom [])
            wrapped (reify
                      store/PResourceStore
                      (-open-resource-wallet! [_ spec] (store/-open-resource-wallet! st spec))
                      (-install-resource-unit! [_ spec] (store/-install-resource-unit! st spec))
                      (-allocate-resource-wallet! [_ w t] (store/-allocate-resource-wallet! st w t))
                      (-resource-balance [_ account] (store/-resource-balance st account))
                      (-resource-receipt [_ id] (store/-resource-receipt st id))
                      (-mark! [_ id] (store/-mark! st id))
                      (-marked? [_ id] (store/-marked? st id))
                      (-transfer-resources! [_ command] (store/-transfer-resources! st command))
                      store/PFundingChain
                      (-draw-resources! [_ spec]
                        (swap! draws conj spec)
                        (let [r (store/-draw-resources! st spec)]
                          (when (compare-and-set! lost? true false)
                            (throw (IOException. "Draw committed; acknowledgement lost")))
                          r))
                      (-funding-chain [_ w] (store/-funding-chain st w))
                      store/PWalletSeal
                      (-seal-wallet! [_ spec] (store/-seal-wallet! st spec))
                      (-wallet-seal [_ w] (store/-wallet-seal st w))
                      (-ledger-id [_] (store/-ledger-id st))
                      (-recover-ledger! [_ opts] (store/-recover-ledger! st opts)))
            calls (atom 0)]
        (with-redefs-fn {#'resource/resource-store! (constantly wrapped)}
          #(in-run room run-id
                   (fn [] (dispatch! 4000M 1000M (fn [_] (swap! calls inc) {:status 200})))))
        (is (= 1 @calls) "the committed draw was recognized and the dispatch went ahead")
        (is (= 6000M (md room pool)) "the pool paid the shortfall once")
        (is (= 3000M (md room run-id)))
        (is (apply = (map :id @draws)) "every submission was the one draw")))))

(deftest concurrent-reservations-from-one-run-never-overdraw
  (doseq [[label chain-of answered] [["a pool that covers two" (fn [pool _] [pool]) 2]
                                     ["the root behind it covers the rest" (fn [pool root] [pool root]) 5]]]
    (testing label
      (with-room
        (fn [room _ runs]
          (let [pool (pool! room runs 10000M)
                run-id (allocated-run! room runs {} (assoc governed :draw-from (chain-of pool (root room))))
                n 5 attempted (CountDownLatch. n) release (CountDownLatch. 1) entered (atom 0)
                scope (resource/model-scope room run-id)
                spend (resource/spend-wallet room run-id)
                jobs (mapv (fn [i]
                             (future
                               (binding [resource/*model-scope* scope
                                         resource/*spend-wallet* (resource/spending spend [:test run-id i])]
                                 (try
                                   (dispatch! 4000M 1000M (fn [_]
                                                            (swap! entered inc)
                                                            (.countDown attempted)
                                                            (.await release 10 TimeUnit/SECONDS)
                                                            {:status 200}))
                                   :answered
                                   (catch clojure.lang.ExceptionInfo e
                                     (.countDown attempted)
                                     (:type (ex-data e)))))))
                           (range n))]
            (is (.await attempted 10 TimeUnit/SECONDS) "no reservation waits forever")
            (is (= answered @entered) "only the reservations the chain covers leave")
            (is (every? #(not (neg? %)) [(md room pool) (md room run-id) (md room (root room))]))
            (.countDown release)
            (is (= (cond-> {:answered answered}
                     (< answered n) (assoc ::dispatch/insufficient-funds (- n answered)))
                   (frequencies (map #(deref % 10000 :timeout) jobs))))
            (is (= (* answered 3000M) (md room run-id)))
            (is (= 2000M (md room pool)))
            (is (= :sealed (close! room run-id)))
            (is (= minted (+ (md room (root room)) (md room pool) (* answered 1000M))) "conserved")))))))

;; ---------------------------------------------------------------------------
;; Attenuation and recursive top-up
;; ---------------------------------------------------------------------------

(deftest a-parent-that-draws-on-demand-grants-from-its-chain
  (with-room
    (fn [room _ runs]
      (let [pool (pool! room runs 3000M)
            parent (allocated-run! room runs {} (assoc governed :draw-from [pool]))
            child (allocated-run! room runs parent {resource/microdollars 2000M} {})]
        (is (= [2000M 0M 1000M] [(md room (resource/run-wallet-id child)) (md room (resource/run-wallet-id parent)) (md room pool)]))
        (is (= 1000M (get (resource/run-funds room parent) resource/microdollars)) "what it can still grant")
        (is (resource/money-governed-run? room child))
        (is (resource/funded-grant? {resource/microdollars 1M} (resource/money-governed-run? room parent)))
        (is (not (resource/funded-grant? {resource/microdollars 1M})) "without that policy a call needs an admission")
        (is (refusal #(resource/allocate-run! room (start-run! room runs) parent {resource/microdollars 2000M} {}))
            "more than its chain holds")
        (is (= 1000M (+ (md room pool) (md room (resource/run-wallet-id parent)))) "a refused grant costs nothing")))))

(deftest a-childs-chain-only-narrows-its-parents
  (with-room
    (fn [room _ runs]
      (let [pool (pool! room runs 1000M)
            other (pool! room runs 1000M)
            parent (allocated-run! room runs {} (assoc governed :draw-from [pool (root room)]))
            refused (fn [parent resources opts]
                      (let [child (start-run! room runs)]
                        (refusal #(resource/allocate-run! room child parent resources opts))))]
        (testing "accepted: the parent's wallet and entries of the parent's chain"
          (doseq [chain [[parent pool] [(root room)] [pool parent]]]
            (let [child (allocated-run! room runs parent {} {:draw-from chain})]
              (is (= {:money-governed? true :list-price? false :draw-from chain}
                     (resource/run-dispatch-policy room child))
                  "a child drawing from a chain inherits its parent's money governance"))))
        (testing "refused: a wallet the parent cannot draw from"
          (is (= [::resource/invalid-funding-chain :not-attenuated]
                 ((juxt :type :reason) (refused parent {} {:draw-from [parent other]})))))
        (testing "refused: a top-level Run naming another Run's wallet"
          (is (= [::resource/invalid-funding-chain :not-a-pool]
                 ((juxt :type :reason) (refused nil {} (assoc governed :draw-from [parent]))))))
        (testing "refused: an empty or repeated chain, a chain without money governance"
          (is (= :empty (:reason (refused nil {} (assoc governed :draw-from [])))))
          (is (= :duplicate (:reason (refused nil {} (assoc governed :draw-from [pool pool])))))
          (is (= ::resource/invalid-dispatch-policy (:type (refused nil {} {:draw-from [pool]})))))
        (testing "a replay asking for another chain is refused"
          (let [child (allocated-run! room runs nil {} (assoc governed :draw-from [pool]))]
            (is (some? (resource/allocate-run! room child nil {} (assoc governed :draw-from [pool]))))
            (is (= ::resource/dispatch-policy-conflict
                   (:type (refusal #(resource/allocate-run! room child nil {} (assoc governed :draw-from [other]))))))))))))

(deftest a-child-drawing-from-its-short-parent-tops-the-parent-up
  (with-room
    (fn [room _ runs]
      (let [pool (pool! room runs 10000M)
            parent (allocated-run! room runs {} (assoc governed :draw-from [pool]))
            child (allocated-run! room runs parent {} {:draw-from [parent]})]
        (in-run room child #(dispatch! 3000M 1000M (fn [_] {:status 200})))
        (is (= [7000M 0M 2000M] [(md room pool) (md room parent) (md room child)])
            "the parent drew the shortfall from its pool, the child from the parent")
        (is (= :sealed (close! room child)))
        (is (= 2000M (md room parent)) "the child's remainder went back to its parent")
        (is (= :sealed (close! room parent)))
        (is (= 9000M (md room pool)) "and the parent's to the pool")))))

;; ---------------------------------------------------------------------------
;; Closure and recovery
;; ---------------------------------------------------------------------------

(deftest a-pool-seals-after-the-runs-that-drew-from-it
  (with-room
    (fn [room _ runs]
      (let [pool (pool! room runs 5000M)
            run-id (allocated-run! room runs {} (assoc governed :draw-from [pool]))]
        (in-run room run-id #(dispatch! 4000M 1000M (fn [_] {:status 200})))
        (is (= :pending (:state (resource/close-pool! room pool 200))) "a Run that drew from it is still open")
        (testing "a closing pool is passed over"
          (is (= ::dispatch/insufficient-funds
                 (:type (in-run room run-id #(refusal (fn [] (dispatch! 4000M 1M (fn [_] {:status 200})))))))))
        (is (= :sealed (close! room run-id)))
        (is (= :sealed (:state (lifecycle/await-closed! room pool 10000))))
        (is (= (- minted 1000M) (md room (root room))) "the Run's return reached the pool before its seal")))))

(defn- restart!
  "A crash and a restart: this process's custody is gone, and the ledger's
   next admission runs its cold-start recovery (`seal/recover!`)."
  [room]
  (support/restart!)
  (recovery/ensure-ledger-recovered! room))

(deftest boot-recovery-returns-draws-in-reverse-order-to-the-open-pool
  (with-room
    (fn [room conn runs]
      (let [pool (pool! room runs 3000M)
            run-id (allocated-run! room runs {} (assoc governed :draw-from [pool (root room)]))]
        (in-run room run-id
                (fn []
                  (dispatch! 3000M 0M (fn [_] {:status 200}))
                  (dispatch! 5000M 1000M (fn [_] {:status 200}))))
        (is (= [0M 4000M] [(md room pool) (md room run-id)]) "the second dispatch drew 2000 from the root")
        (let [plan (seal/recovery-plan @conn (root room))]
          (is (= [run-id] (mapv first (:seal plan))) "the dead Run is sealed")
          (is (= [[pool (root room)]] (:durable plan)) "the pool is kept open"))
        (restart! room)
        (is (some? (store/-wallet-seal (:store room) run-id)))
        (is (nil? (store/-wallet-seal (:store room) pool)) "the pool outlives the process")
        (is (= :open (lifecycle/closure-state pool)) "and is back in custody")
        (is (zero? (md room run-id)))
        (is (= 2000M (md room pool)) "the root got its later draw back first, the pool the rest")
        (is (= (- minted 3000M) (md room (root room))))
        (is (= minted (+ (md room (root room)) (md room pool) 1000M)) "conserved")))))

(deftest a-funded-pool-survives-a-restart
  (with-room
    (fn [room _ runs]
      (let [pool (pool! room runs 5000M)]
        (restart! room)
        (is (nil? (store/-wallet-seal (:store room) pool)))
        (is (= {resource/microdollars 5000M} (resource/pool-balance room pool)) "with its balance")
        (is (= (kontor/account-ref pool) (resource/open-pool! room pool)) "opening it again is a replay")
        (testing "a Run of the new process draws from it, and its close returns the remainder"
          (let [run-id (allocated-run! room runs {} (assoc governed :draw-from [pool]))]
            (in-run room run-id #(dispatch! 3000M 1000M (fn [_] {:status 200})))
            (is (= [2000M 2000M] [(md room pool) (md room run-id)]))
            (is (= :sealed (close! room run-id)))
            (is (= 4000M (md room pool)))))
        (testing "the host funds it, takes from it and closes it"
          (resource/fund-pool! room pool {:id (random-uuid) :resources {resource/microdollars 1000M}})
          (resource/return-from-pool! room pool {:id (random-uuid) :resources {resource/microdollars 500M}})
          (is (= 4500M (md room pool)))
          (is (= minted (+ (md room (root room)) (md room pool) 1000M)) "conserved")
          (is (= :sealed (:state (resource/close-pool! room pool 10000))))
          (is (= (- minted 1000M) (md room (root room))) "its seal returned what it held to the root"))
        (testing "a drain at shutdown leaves an open pool open, without waiting for it"
          (let [other (pool! room runs 100M)
                ledger (lifecycle/ledger-of room)]
            (is (nil? (lifecycle/drain! [ledger] 10000)) "the ledger stopped")
            (recovery/ensure-ledger-recovered! room)
            (is (nil? (store/-wallet-seal (:store room) other)))
            (is (= 100M (md room other)))))))))

(deftest a-closed-pool-stays-closed-after-a-restart
  (with-room
    (fn [room _ runs]
      (let [sealed (pool! room runs 1000M)
            closing (pool! room runs 3000M)
            run-id (allocated-run! room runs {} (assoc governed :draw-from [closing]))]
        (is (= :sealed (:state (resource/close-pool! room sealed 10000))))
        (in-run room run-id #(dispatch! 2000M 500M (fn [_] {:status 200})))
        (is (= :pending (:state (resource/close-pool! room closing 200))) "a Run that drew from it is still open")
        (restart! room)
        (testing "a sealed pool"
          (is (= ::resource/pool-closed (:type (refusal #(resource/open-pool! room sealed))))))
        (testing "a pool whose close the crash interrupted is sealed once its dead drawer is"
          (is (some? (store/-wallet-seal (:store room) run-id)))
          (is (= :sealed (:state (lifecycle/await-closed! room closing 10000))))
          (is (= ::resource/pool-closed (:type (refusal #(resource/open-pool! room closing)))))
          (is (= (- minted 500M) (md room (root room))) "everything but the spend is back at the root"))))))

(deftest the-seal-returns-to-a-source-at-most-what-was-drawn-from-it
  (with-room
    (fn [room conn runs]
      (let [pool (pool! room runs 1000M)
            run-id (allocated-run! room runs {resource/microdollars 3000M} (assoc governed :draw-from [pool]))]
        (in-run room run-id #(dispatch! 4000M 0M (fn [_] {:status 200})))
        (is (= [0M 4000M] [(md room pool) (md room run-id)]))
        (let [{:keys [draws] :as s} (seal/sample @conn run-id)
              [[source v]] draws
              unit (key (first v))]
          (is (= [[pool {unit 1000M}]] draws))
          (testing "a seal claiming the pool supplied all of it is refused"
            (let [why (try (gate/transact-with-validation
                            conn (seal/seal-tx-data (assoc s :draws [[source {unit 4000M}]]) :close (root room) (Date.)))
                           nil
                           (catch Throwable t
                             (loop [t t out []]
                               (if t (recur (.getCause t) (conj out [(ex-message t) (:type (ex-data t))])) out))))]
              (is (some #(and (= ::seal/violation (second %))
                              (re-find #"at most what the wallet drew" (str (first %))))
                        why)
                  (str "refused by the seal predicate, was: " why))
              (is (nil? (store/-wallet-seal (:store room) run-id)))
              (is (= 0M (md room pool)) "nothing moved")))
          (is (= :sealed (close! room run-id)))
          (is (= [1000M (- minted 1000M)] [(md room pool) (md room (root room))])
              "the honest seal returned the draw to the pool, the allocation to the root"))))))

;; ---------------------------------------------------------------------------
;; Runs without a chain
;; ---------------------------------------------------------------------------

(deftest a-run-without-a-chain-is-unchanged
  (with-room
    (fn [room _ runs]
      (let [pool (pool! room runs 10000M)
            run-id (allocated-run! room runs {resource/microdollars 3000M} governed)]
        (is (= {:money-governed? true :list-price? false} (resource/run-dispatch-policy room run-id)))
        (is (not (contains? (resource/model-scope room run-id) :draw-from)))
        (in-run room run-id
                (fn []
                  ;; it was `::dispatch/dispatch-accounting-failed`: a grant
                  ;; is a hard ceiling with or without a chain, and the
                  ;; refusal now says so (a budget verdict, not a fault)
                  (is (= ::dispatch/insufficient-funds
                         (:type (refusal #(dispatch! 4000M 1M (fn [_] {:status 200})))))
                      "a reservation the wallet cannot cover is refused before egress")
                  (dispatch! 2000M 500M (fn [_] {:status 200}))))
        (is (= 10000M (md room pool)) "nothing was drawn")
        (is (= 2500M (md room run-id)))))))
