(ns dvergr.system.room-preparation-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as d]
            [datahike.connector :as connector]
            [dvergr.room.registry :as registry]
            [dvergr.system.room-preparation :as preparation]
            [dvergr.substrate.systems :as systems]
            [dvergr.test-support :as test-support]
            [yggdrasil.protocols :as p]))

(defn- fixture
  "A fresh room world whose systems are a map: the world's registrations go
   through `dvergr.substrate.systems`, redefined here per world."
  [f]
  (test-support/with-room-world [ctx]
    (let [systems (atom {}) rooms (atom []) events (atom [])
          conn (Object.)
          spec (fn [id] {:id id :acquire! (fn [] (swap! events conj [:acquire id]) conn)
                         :prepare! (fn [c] (swap! events conj [:prepare id]) {:id id :conn c})})
          world! (fn [w] (is (identical? ctx w) "resolution names the Room's world") w)]
      (with-redefs [connector/connection? #(identical? conn %)
                    registry/list-rooms #(deref rooms)
                    systems/registered (fn [w & _] (world! w) @systems)
                    systems/metas (fn [w] (world! w) (update-vals @systems (constantly {})))
                    systems/system (fn [w id] (world! w) (get @systems id))
                    systems/has? (fn [w id] (world! w) (contains? @systems id))
                    systems/register! (fn [w system & _] (world! w)
                                        (swap! events conj [:register (:id system)])
                                        (swap! systems assoc (:id system) system)
                                        (:id system))
                    systems/unregister! (fn [w id] (world! w)
                                          (swap! events conj [:unregister id]) (swap! systems dissoc id) true)
                    p/system-id :id
                    d/release (fn [c] (is (identical? conn c)) (swap! events conj [:release]))]
        (f {:ctx ctx :systems systems :rooms rooms :events events :conn conn :spec spec})))))

(defn- attempt [f] (try (f) nil (catch Throwable error error)))

(deftest all-prepare-before-registration-and-publish-transfers-leases
  (fixture
   (fn [{:keys [ctx spec events systems]}]
     (is (= :room (preparation/with-prepared! ctx [(spec "a") (spec "b")]
                    #(do (swap! events conj [:publish]) :room))))
     (is (= [[:acquire "a"] [:prepare "a"] [:acquire "b"] [:prepare "b"]
             [:register "a"] [:register "b"] [:publish]] @events))
     (is (= #{"a" "b"} (set (keys @systems)))))))

(deftest duplicate-connection-objects-still-own-two-leases
  (fixture
   (fn [{:keys [ctx spec events systems]}]
     (let [original systems/register! failure (ex-info "register b failed" {})]
       (with-redefs [systems/register! (fn [w system & more] (apply original w system more)
                                         (when (= "b" (:id system)) (throw failure)))]
         (is (identical? failure (attempt #(preparation/with-prepared! ctx [(spec "a") (spec "b")] identity)))))
       (is (empty? @systems))
       (is (= [[:unregister "b"] [:unregister "a"] [:release] [:release]] (take-last 4 @events)))))))

(deftest throwing-callbacks-with-hidden-registration-retain-every-known-lease
  (doseq [stage [:acquire! :prepare!]]
    (fixture
     (fn [{:keys [ctx spec conn systems events]}]
       (let [failure (ex-info "callback mutated then failed" {})
             hidden {:id "hidden" :conn conn}
             broken (assoc (spec "b") stage (fn [& _] (swap! systems assoc "hidden" hidden) (throw failure)))
             error (attempt #(preparation/with-prepared! ctx [(spec "a") broken] identity))]
         (is (preparation/recovery-required? error))
         (is (identical? failure (.getCause error)))
         (is (identical? hidden (get @systems "hidden")))
         (is (not-any? #{[:release]} @events))
         (is (preparation/recovery-required? (attempt #(preparation/recover! error))))
         (is (not-any? #{[:release]} @events)))))))

(deftest hidden-room-publication-quarantines-before-release
  (fixture
   (fn [{:keys [ctx spec rooms events]}]
     (let [broken (assoc (spec "a") :prepare! (fn [_] (swap! rooms conj {:ctx ctx}) (throw (ex-info "published" {}))))
           error (attempt #(preparation/with-prepared! ctx [broken] identity))]
       (is (preparation/recovery-required? error))
       (is (not-any? #{[:release]} @events))))))

(deftest unexpected-registration-during-register-quarantines
  (fixture
   (fn [{:keys [ctx spec conn systems events]}]
     (with-redefs [systems/register! (fn [_ system & _]
                                       (swap! systems assoc (:id system) system "foreign" {:id "foreign" :conn conn})
                                       (throw (ex-info "unexpected registration" {})))]
       (is (preparation/recovery-required? (attempt #(preparation/with-prepared! ctx [(spec "a")] identity))))
       (is (not-any? #{[:release]} @events))))))

(deftest publication-started-is-never-compensated
  (fixture
   (fn [{:keys [ctx spec events systems]}]
     (let [error (attempt #(preparation/with-prepared! ctx [(spec "a")]
                             (fn [] (throw (ex-info "uncertain publish" {})))))]
       (is (preparation/recovery-required? error))
       (is (contains? @systems "a"))
       (is (not-any? #{[:release]} @events))))))

(deftest successful-registration-return-must-install-the-mandatory-adapter
  (fixture
   (fn [{:keys [ctx spec events]}]
     (let [published (atom false)]
       (with-redefs [systems/register! (constantly nil)]
         (is (preparation/recovery-required?
              (attempt #(preparation/with-prepared! ctx [(spec "a")] (fn [] (reset! published true)))))))
       (is (false? @published))
       (is (not-any? #{[:release]} @events))))))

(deftest published-retirement-releases-acquisitions-not-distinct-connections
  (fixture
   (fn [{:keys [ctx spec events systems]}]
     (let [owner (preparation/with-prepared-owner! ctx [(spec "a") (spec "b")] identity)]
       (is (= :published (preparation/published-phase owner)))
       (do
         (is (true? (preparation/retire-published! ctx owner (constantly true))))
         (is (true? (preparation/retire-published! ctx owner (constantly true)))))
       (is (empty? @systems))
       (is (= 2 (count (filter #{[:release]} @events))))
       (is (= :retired (preparation/published-phase owner)))))))

(deftest retirement-preserves-acknowledged-progress-across-a-fence-failure
  (fixture
   (fn [{:keys [ctx spec events]}]
     (let [owner (preparation/with-prepared-owner! ctx [(spec "a") (spec "b")] identity)
           hold? (atom true)
           current! #(when (and @hold? (= 1 (count (filter #{[:release]} @events))))
                       (throw (ex-info "Native owner temporarily unavailable" {})))]
       (do
         (is (some? (attempt #(preparation/retire-published! ctx owner current!))))
         (is (= :retiring (preparation/published-phase owner)))
         (reset! hold? false)
         (is (true? (preparation/retire-published! ctx owner current!))))
       (is (= 2 (count (filter #{[:release]} @events))))))))

(deftest uncertain-release-is-never-blindly-repeated
  (fixture
   (fn [{:keys [ctx spec conn]}]
     (let [owner (preparation/with-prepared-owner! ctx [(spec "a") (spec "b")] identity)
           calls (atom 0)]
       (with-redefs [d/release (fn [actual]
                                 (is (identical? conn actual))
                                 (swap! calls inc)
                                 (throw (ex-info "Release acknowledgement lost" {})))]
         (do
           (is (some? (attempt #(preparation/retire-published! ctx owner (constantly true)))))
           (is (= :native-release-needs-reconciliation
                  (:reason (ex-data (attempt #(preparation/retire-published! ctx owner (constantly true)))))))))
       (is (= 1 @calls))))))

(deftest lost-unregister-ack-is-observed-without-repeating-native-removal
  (fixture
   (fn [{:keys [ctx spec events systems]}]
     (let [owner (preparation/with-prepared-owner! ctx [(spec "a") (spec "b")] identity)
           unregister systems/unregister! calls (atom 0)]
       (with-redefs [systems/unregister! (fn [w id]
                                           (unregister w id)
                                           (when (= 1 (swap! calls inc))
                                             (throw (ex-info "Unregister ACK lost" {}))))]
         (do
           (is (some? (attempt #(preparation/retire-published! ctx owner (constantly true)))))
           (is (true? (preparation/retire-published! ctx owner (constantly true))))))
       (is (= 2 @calls))
       (is (empty? @systems))
       (is (= 2 (count (filter #{[:release]} @events))))))))

(deftest foreign-registration-refuses-before-any-owned-release
  (fixture
   (fn [{:keys [ctx spec events systems]}]
     (let [owner (preparation/with-prepared-owner! ctx [(spec "a")] identity)]
       (swap! systems assoc "foreign" {:id "foreign" :conn (Object.)})
       (do
         (is (= :registration-owner-changed
                (:reason (ex-data (attempt #(preparation/retire-published! ctx owner (constantly true))))))))
       (is (not-any? #{[:release] [:unregister "a"]} @events))))))

(deftest invalid-publication-callback-refuses-before-any-acquisition
  (fixture
   (fn [{:keys [ctx spec events systems]}]
     (doseq [invalid [nil {} "not a function"]]
       (is (= :invalid-host-specs
              (:reason (ex-data (attempt #(preparation/with-prepared! ctx [(spec "a")] invalid)))))))
     (is (empty? @events))
     (is (empty? @systems)))))
