(ns dvergr.system.rooms-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as dh]
            [datahike.tx-preds :as tx-preds]
            [dvergr.chat.schema :as chat-schema]
            [dvergr.resource :as resource]
            [dvergr.room.registry :as rreg]
            [dvergr.room.store :as rstore]
            [dvergr.rooms :as droom]
            [dvergr.discourse :as discourse]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.substrate.datahike :as substrate-datahike]
            [dvergr.system.db :as system-db]
            [dvergr.system.rooms :as rooms]
            [dvergr.test-support :as test-support]
            [kontor.governance :as governance]))

(deftest repeated-hydration-preserves-the-live-room-context
  ;; rooms are independent worlds (no daemon root): a repeated hydration in
  ;; the same process keeps every hydrated room's world
  (let [room-id (random-uuid) lookups (atom 0)]
    (rooms/clear-room-ctxs!)
    (try
      (with-redefs [system-db/all-rooms (fn [] [{:room/id room-id}])
                    system-db/systems-for-room (fn [_] (swap! lookups inc) [])]
        (let [first-context (do (rooms/hydrate-rooms!) (rooms/room-ctx-for room-id))]
          (is (some? first-context))
          (rooms/hydrate-rooms!)
          (is (identical? first-context (rooms/room-ctx-for room-id)))
          (is (= 1 @lookups) "No store reconnect or replacement world on web-only restart")))
      (finally
        (rooms/clear-room-ctxs!)))))

(deftest previously-failed-room-hydration-can-retry
  (let [room-id (random-uuid)
        fail? (atom true) attempts (atom 0)]
    (rooms/clear-room-ctxs!)
    (try
      (with-redefs-fn
        {#'system-db/all-rooms (fn [] [{:room/id room-id}])
         #'system-db/systems-for-room (fn [_] [{:system {:system/type :msgs :system/scope "fixture"}}])
         #'rooms/register-system-into! (fn [w _]
                                         (is (some? w) "registration names the room's world")
                                         (swap! attempts inc)
                                         (when @fail? (throw (ex-info "Temporary failure" {}))))}
        #(do
           (rooms/hydrate-rooms!)
           (is (thrown? clojure.lang.ExceptionInfo (rooms/room-ctx-for room-id)))
           (reset! fail? false)
           (rooms/hydrate-rooms!)
           (is (some? (rooms/room-ctx-for room-id)))
           (rooms/hydrate-rooms!)
           (is (= 2 @attempts))))
      (finally (rooms/clear-room-ctxs!)))))

(deftest both-hydration-stages-preserve-a-registered-room-and-its-context
  (let [room-id (random-uuid)
        slug (str "hydration-identity-" (random-uuid))
        keyword-id (rstore/slug->room-id slug) created (atom nil)]
    (rooms/clear-room-ctxs!)
    (try
      (with-redefs [system-db/all-rooms (fn [] [{:room/id room-id :room/slug slug :room/name "Identity"}])
                    system-db/systems-for-room (constantly [])]
        (rooms/hydrate-rooms!)
        (let [first-context (rooms/room-ctx-for room-id)
              live (discourse/make-room {:id keyword-id :ctx first-context :title "Identity"})]
          (reset! created live)
          (is (identical? live (rreg/lookup keyword-id)))
          (dotimes [_ 2]
            (rooms/hydrate-rooms!)
            (droom/hydrate-registry!)
            (is (identical? live (rreg/lookup keyword-id)))
            (is (identical? (:ctx live) (rooms/room-ctx-for room-id))))))
      (finally
        (when-let [live @created]
          (discourse/close-room! live))
        (rooms/clear-room-ctxs!)))))

(deftest resource-kernel-installs-on-provision-and-reconnect
  (let [cfg {:store {:backend :memory :id (random-uuid)}
             :keep-history? true
             :schema-flexibility :write}
        slug "resource-bootstrap"
        room-id (keyword slug)
        chat-id (random-uuid)]
    (dh/create-database cfg)
    (try
      (doseq [_ [:provision :reconnect]]
        (let [conn (dh/connect cfg)]
          (try
            (chat-schema/ensure-full-schema! conn)
            (when-not (dh/entity @conn [:chat/id chat-id])
              (dh/transact conn
                           [(merge (chat-schema/create-chat-entity
                                    {:id chat-id :title slug})
                                   {:room/slug slug :room/type :internal})]))
            (#'rooms/ensure-msgs-resources! conn)
            (is (= {} (resource/balance
                       {:id room-id :store (datahike-store/make conn)})))
            (finally
              (governance/ungovern! conn)
              (dh/release conn)))))
      (finally
        (dh/delete-database cfg)))))

(deftest failed-mandatory-hydration-withholds-the-room-context
  (let [room-id (random-uuid)
        registrations (atom [])]
    (rooms/clear-room-ctxs!)
    (try
      (with-redefs-fn
        {#'system-db/all-rooms (fn [] [{:room/id room-id}])
         #'system-db/systems-for-room
         (fn [_] [{:system {:system/type :kb :system/scope "kb"}}
                  {:system {:system/type :msgs :system/scope "broken"}}
                  {:system {:system/type :repo :system/scope "repo"}}])
         #'rooms/register-system-into!
         (fn [_ {:system/keys [type]}]
           (swap! registrations conj type)
           (when (= :msgs type)
             (throw (ex-info "governance unavailable" {}))))}
        #(rooms/hydrate-rooms!))
      (is (= [:msgs] @registrations)
          "mandatory accounting is established before any optional system")
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"hydration failed"
           (rooms/room-ctx-for room-id)))
      (finally
        (rooms/clear-room-ctxs!)))))

(deftest failed-hydration-keeps-the-room-unloaded
  ;; The caller of `room-ctx-for` must not swallow its refusal and build a
  ;; store-less stand-in Room on the daemon ctx (which would auto-register).
  (let [room-id (random-uuid)
        slug (str "broken-" (random-uuid))
        room-kw (rstore/slug->room-id slug)]
    (rooms/clear-room-ctxs!)
    (try
      (with-redefs-fn
        {#'system-db/all-rooms (fn [] [{:room/id room-id :room/slug slug :room/name slug}])
         #'system-db/room-by-slug (fn [s] (when (= s slug) {:room/id room-id :room/slug slug}))
         #'system-db/systems-for-room
         (fn [_] [{:system {:system/type :msgs :system/scope "broken"}}])
         #'rooms/register-system-into!
         (fn [_ _] (throw (ex-info "governance unavailable" {})))}
        #(do
           (rooms/hydrate-rooms!)
           (droom/hydrate-registry!)))
      (is (nil? (rreg/lookup room-kw))
          "a room whose hydration failed is not registered")
      (finally
        (when (rreg/lookup room-kw) (rreg/unregister! room-kw))
        (rooms/clear-room-ctxs!)))))

(deftest failed-context-registration-preserves-store-global-governance
  (let [cfg {:store {:backend :memory :id (random-uuid)}
             :keep-history? true
             :schema-flexibility :write}
        slug "shared-resource-governance"
        chat-id (random-uuid)]
    (dh/create-database cfg)
    (let [conn (dh/connect cfg)
          released (atom [])]
      (try
        (chat-schema/ensure-full-schema! conn)
        (dh/transact conn
                     [(merge (chat-schema/create-chat-entity
                              {:id chat-id :title slug})
                             {:room/slug slug :room/type :internal})])
        (#'rooms/ensure-msgs-resources! conn)
        (let [store-id (get-in cfg [:store :id])
              installed (tx-preds/tx-pred-for store-id)]
          (is (ifn? installed))
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"Messages resource kernel failed"
               (with-redefs [substrate-datahike/provision!
                             (fn [& args]
                               (let [{:keys [register?]} (last args)]
                                 (if (false? register?)
                                   conn
                                   (throw (ex-info "registration failed" {})))))
                             dh/release #(swap! released conj %)]
                 (#'rooms/register-system-into!
                  (Object.)
                  ;; a scope in the test's temp dir: building its config
                  ;; records a store id beside it
                  {:system/type :msgs
                   :system/scope (str (java.io.File. (System/getProperty "java.io.tmpdir")
                                                     (str "shared-" (random-uuid))))}))))
          (is (= [conn] @released)
              "the failed registration releases its attempted connection")
          (is (identical? installed (tx-preds/tx-pred-for store-id))
              "a failed new context cannot ungovern an existing shared store"))
        (finally
          (governance/ungovern! conn)
          (dh/release conn)
          (dh/delete-database cfg))))))

(deftest a-room-that-cannot-be-provisioned-is-not-created
  ;; without a repository source too: the caller learns the room is missing
  ;; instead of receiving the id of a room that never registered
  ;; (a caller's `:ctx` is ignored: a room gets a world of its own at
  ;; provisioning, so the old "no execution context" refusal is gone)
  (let [slug (str "unprovisioned-" (random-uuid))
        room-kw (rstore/slug->room-id slug)]
    (try
      (with-redefs [rooms/provision-room! (fn [_] (throw (ex-info "store unavailable" {})))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"could not be provisioned: store unavailable"
                              (droom/create-room! {:slug slug :parent-id false}))))
      (test-support/with-room-world [w]
        (with-redefs [rooms/provision-room! (fn [_] {:room-ctx w})
                      droom/room-store (fn [_ _] nil)]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"has no messages store"
                                (droom/create-room! {:slug slug :parent-id false})))))
      (is (nil? (rreg/lookup room-kw)) "nothing registered")
      (finally
        (when (rreg/lookup room-kw) (rreg/unregister! room-kw))))))
