(ns dvergr.system.profiled-room-creation-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as d]
            [dvergr.substrate.geschichte :as g]
            [dvergr.substrate.datahike :as sdh]
            [dvergr.substrate.paths :as paths]
            [dvergr.system.db :as db]
            [dvergr.system.rooms :as rooms]
            [geschichte.repo :as repo]
            [dvergr.substrate.systems :as systems]
            [dvergr.test-support :as test-support]
            [kontor.governance :as governance]
            [org.replikativ.spindel.core :as spindel]))

;; the room worlds provisioning makes in the running fixture
(def ^:private ^:dynamic *worlds* nil)

(defn- memory-config []
  {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write
   :keep-history? false :attribute-refs? false :crypto-hash? true :commit-graph? true})

;; Test-native ownership, not application state. If teardown is uncertain, retain
;; the exact resources rather than deleting stores or losing the recovery owner
;; when with-redefs restores the production registries. Never retry blindly.
(defonce ^:private held-native-fixture (atom nil))

(defn- with-fixture [f]
  (when @held-native-fixture
    (throw (ex-info "Previous fixture requires native teardown investigation" {})))
  (let [control-config (memory-config) configs (atom {}) worlds (atom [])
        conn-ref (atom nil) joined? (atom false)
        contexts (atom {}) errors (atom {}) cleanup-lease (atom nil)
        owner {:control-config control-config :configs configs
               :conn conn-ref :contexts contexts :errors errors :cleanup-lease cleanup-lease}
        config-for (fn [scope] (get (swap! configs #(if (contains? % scope) % (assoc % scope (memory-config)))) scope))]
    (try
      (d/create-database control-config)
      (let [conn (d/connect control-config)]
        (reset! conn-ref conn)
        (with-redefs-fn
          {#'db/get-conn (constantly conn)
           #'paths/systems-dir (constantly "/virtual/profiled-room-test")
           #'g/repository-config config-for
           #'rooms/msgs-cfg config-for
           #'rooms/kb-cfg config-for
           #'rooms/room-ctxs contexts
           #'rooms/room-hydration-errors errors
           #'rooms/fork-room-ctx (let [make @#'rooms/fork-room-ctx]
                                   (fn [] (let [w (make)] (swap! worlds conj w) w)))}
          #(binding [*worlds* worlds]
             (try
               (d/transact conn db/schema)
               (f {:conn conn :configs configs})
               (finally
                 (rooms/release-room-stores!)
                 (reset! joined? true))))))
      (finally
        (if-not @joined?
          (reset! held-native-fixture owner)
          (try
            (doseq [cfg (vals @configs) :when (d/database-exists? cfg)]
              (let [native (d/connect cfg)]
                (reset! cleanup-lease native)
                (governance/ungovern! native)
                (d/release native)
                (reset! cleanup-lease nil))
              (d/delete-database cfg))
            (d/release @conn-ref)
            (d/delete-database control-config)
            (catch Throwable error
              (reset! held-native-fixture owner)
              (throw error))))))))

(defn- policies [events]
  {:fixture/knowledge
   {:initialize! (fn [conn _] (swap! events conj :initialize) (repo/init! conn {:name "Typed fixture"}))
    :prepare-open! (fn [_ _] (swap! events conj :prepare-open)
                     (is (every? #(empty? (systems/metas %)) @*worlds*)
                         "Mandatory adapters are private until all are prepared"))
    :abort-create! (fn [& _] (swap! events conj :abort))}})

(deftest explicit-creation-publishes-three-prepared-systems-after-durable-readiness
  (with-fixture
    (fn [{:keys [conn]}]
      (let [events (atom []) result (rooms/provision-profiled-room!
                                     {:slug "typed-created" :repository-profile :fixture/knowledge} (policies events))
            id (:room-id result)]
        (is (= [:initialize :prepare-open] @events))
        (is (= :ready (:room/provisioning-state (db/room-by-slug "typed-created"))))
        (is (identical? (:room-ctx result) (rooms/room-ctx-for id)))
        (is (= (:repo-id result) (:system/id (db/default-repository id))))
        (is (= {:msgs 2 :repo 0 :kb 2}
               (into {} (map (juxt :type :merge-rank)) (vals (systems/metas (:room-ctx result))))))
        (let [before @conn]
          (is (thrown? clojure.lang.ExceptionInfo
                       (rooms/provision-profiled-room! {:slug "typed-created" :repository-profile :fixture/knowledge}
                                                       (policies events))))
          (is (= before @conn))
          (is (= [:initialize :prepare-open] @events)))))))

(deftest personal-room-is-owned-and-typed-before-native-initialization
  (with-fixture
    (fn [{:keys [conn]}]
      (let [owner (random-uuid)
            events (atom [])
            profile (policies events)
            initialize! (get-in profile [:fixture/knowledge :initialize!])]
        (d/transact conn [{:party/id owner :party/type :human}])
        (let [result (rooms/provision-profiled-room!
                      {:slug "personal-created" :type :personal-ai :owner-id owner
                       :repository-profile :fixture/knowledge}
                      (assoc-in profile [:fixture/knowledge :initialize!]
                                (fn [native options]
                                  (let [pending (db/room-by-slug "personal-created")]
                                    (is (= :personal-ai (:room/type pending)))
                                    (is (= :pending (:room/provisioning-state pending)))
                                    (is (= owner (get-in (d/pull @conn '[{:room/owner [:party/id]}]
                                                                 [:room/id (:room/id pending)])
                                                         [:room/owner :party/id]))))
                                  (initialize! native options))))
              room (db/room-by-slug "personal-created")]
          (is (= :personal-ai (:room/type room)))
          (is (= :ready (:room/provisioning-state room)))
          (is (identical? (:room-ctx result) (rooms/room-ctx-for (:room-id result)))))))))

(deftest unknown-policy-and-child-world-are-refused-before-control-intent
  (with-fixture
    (fn [{:keys [conn]}]
      (let [before @conn events (atom [])]
        (doseq [room-type [nil false :unknown :personal-ai]]
          (is (thrown? clojure.lang.ExceptionInfo
                       (rooms/provision-profiled-room! {:slug "invalid-type" :type room-type
                                                        :repository-profile :fixture/knowledge}
                                                       (policies events)))))
        (is (thrown? clojure.lang.ExceptionInfo
                     (rooms/provision-profiled-room! {:slug "unknown" :repository-profile :fixture/knowledge} {})))
        ;; there is no ambient world to provision into: what is refused is a
        ;; body (provisioning is host work)
        (test-support/with-room-world [w]
          (is (= ::rooms/requires-host
                 (:type (ex-data (try (spindel/value (binding [spindel/*world* w]
                                                       (spindel/task (rooms/provision-profiled-room!
                                                                      {:slug "child" :repository-profile :fixture/knowledge}
                                                                      (policies events))))
                                                     3000 nil)
                                      nil
                                      (catch Throwable t t)))))))
        (is (= before @conn))
        (is (empty? @events))))))

(deftest schema-failure-after-the-last-acquisition-keeps-pending-intent-without-publication
  (with-fixture
    (fn [{:keys [configs]}]
      (let [events (atom []) provision! sdh/provision! failure (ex-info "KB preparation failed after schema" {})]
        (with-redefs [sdh/provision! (fn redef
                                       ([options] (redef nil options))
                                       ([w options]
                                        (let [result (provision! w options)]
                                          (when (false? (:schema? options)) (throw failure))
                                          result)))]
          (is (identical? failure
                          (try (rooms/provision-profiled-room! {:slug "failed-kb" :repository-profile :fixture/knowledge}
                                                               (policies events))
                               (catch Throwable error error)))))
        (let [room (db/room-by-slug "failed-kb")]
          (is (= :pending (:room/provisioning-state room)))
          (is (= 3 (count (db/systems-for-room (:room/id room)))))
          (is (thrown? clojure.lang.ExceptionInfo (rooms/room-ctx-for (:room/id room))))
          (is (= 3 (count @configs)))
          (is (every? d/database-exists? (vals @configs))))))))

(deftest failed-initializer-cleanup-owner-cannot-be-cleared-or-retried-around
  (with-fixture
    (fn [_]
      (let [events (atom []) abort-fails? (atom true)
            hooks (-> (get (policies events) :fixture/knowledge)
                      (assoc :initialize! (fn [conn _] (repo/init! conn {:name "Partial"})
                                            (throw (ex-info "Initializer failed" {}))))
                      (assoc :abort-create! (fn [& _] (when @abort-fails? (throw (ex-info "Abort not joined" {}))))))
            error (try (rooms/provision-profiled-room! {:slug "retained-init" :repository-profile :fixture/knowledge}
                                                       {:fixture/knowledge hooks})
                       (catch Throwable error error))
            id (:room/id (db/room-by-slug "retained-init"))]
        (try
          (is (g/initialization-recovery-required? error))
          (is (thrown? clojure.lang.ExceptionInfo (rooms/clear-room-ctxs!)))
          (is (thrown? clojure.lang.ExceptionInfo (rooms/hydrate-rooms!)))
          (finally
            (reset! abort-fails? false)
            (rooms/recover-room-preparation! id)))))))
