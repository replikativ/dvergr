(ns dvergr.rooms.interruption-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as d]
            [dvergr.rooms.world :as world]
            [dvergr.rooms.world-test :refer [room-fixture]]
            [org.replikativ.spindel.stores :as stores]))

(defn- interrupted [op invoke]
  ;; Submit once and delay the reply after admission. Interrupt the owning
  ;; thread at its first wait. A refused caller cannot take this effect back.
  (let [submit @op
        sent (promise)
        reply (promise)
        result (promise)]
    (with-redefs-fn
      {op (fn [& args]
            (let [request (apply submit args)]
              (deliver sent request)
              (.interrupt (Thread/currentThread))
              reply))}
      (fn []
        (let [worker (Thread/startVirtualThread
                      (fn []
                        (try
                          (let [answer (invoke)]
                            (deliver result [answer (Thread/interrupted)]))
                          (catch Throwable t (deliver result [(class t) false])))))
              request (deref sent 10000 nil)]
          (is (some? request))
          (is (= ::waiting (deref result 100 ::waiting)))
          (deliver reply (when request (deref request 10000 nil)))
          (.join worker 10000)
          (deref result 0 [::timeout false]))))))

(deftest an-interrupt-cannot-reverse-a-committed-landing
  (room-fixture
   {}
   (fn [{:keys [host room]}]
     (let [target (world/workspace! host room :target)
           helper (world/workspace! host target :helper)
           _ (world/edit! host helper :base #(do (d/transact % [{:n 1}]) :ok))
           r (world/review! host target helper :actor)
           [answer interrupted?] (interrupted #'stores/land-in-fork!
                                              #(world/land! host target r (:state r)))]
       (is (= :landed (:status answer)) (pr-str answer))
       (is interrupted?)
       (is (= #{1} (world/read! host target :base #(set (d/q '[:find [?x ...] :where [?e :n ?x]] %)))))
       (world/release-review! host r)))))

(deftest interruption-through-publication-and-activation
  (room-fixture
   {}
   (fn [{:keys [host room dbs]}]
     (doseq [op [#'stores/publish! #'stores/activate!]]
       (let [target (world/workspace! host room (random-uuid))
             value (if (= op #'stores/publish!) 1 2)
             _ (world/edit! host target :base #(do (d/transact % [{:n value}]) :ok))
             _ (when (= op #'stores/activate!) (world/attach! host target :attached))
             [r acquired?] (interrupted #'stores/retain! #(world/review! host room target :actor))]
         (is acquired?)
         (try
           (let [p (world/proposal host r [:base])
                 [answer interrupted?] (interrupted op #(world/publish! host p (:state p)))]
             (is (= :landed (:status answer)) (pr-str answer))
             (is interrupted?)
             (is (= :landed (:status (world/receipt host (get-in p [:state :id])))))
             (is (world/active? host))
             (is (= (set (range 1 (inc value)))
                    (set (d/q '[:find [?x ...] :where [?e :n ?x]] @(:base dbs))))))
           (finally (world/release-review! host r)))))
     (is (= #{:base :attached} (set (keys (stores/versions (:ctx room)))))))))

(deftest a-refused-review-only-releases-its-own-hold
  (room-fixture
   {}
   (fn [{:keys [host room]}]
     (let [helper (world/workspace! host room :helper)
           _ (world/edit! host helper :base #(do (d/transact % [{:n 1}]) :ok))
           request (atom nil)
           submit stores/retain!
           check @#'world/authority]
       (with-redefs-fn
         {#'stores/retain! (fn [delta] (reset! request (submit delta)))
          #'world/authority (fn [& args]
                              (if @request
                                (throw (ex-info "Grant changed" {}))
                                (apply check args)))}
         #(is (thrown-with-msg? clojure.lang.ExceptionInfo #"Grant changed"
                                (world/review! host room helper :actor))))
       (is (= :deleted (:status (stores/status (:holder @@request)))))
       (is (empty? @(:reviews host)))
       (let [{:keys [changes holder]} @(stores/retain! (stores/changes (:ctx helper)))]
         (try
           (is (thrown? clojure.lang.ExceptionInfo
                        (world/frozen! host room (random-uuid) nil changes holder #{:base} #{})))
           (is (= :open (:status (stores/status holder))))
           (finally (stores/close! holder))))))))

(deftest a-private-edit-keeps-the-grant-fenced-until-it-completes
  (room-fixture
   {}
   (fn [{:keys [host room]}]
     (let [child (world/workspace! host room :child)
           ready (promise)
           continue (promise)
           result (promise)
           writer (Thread/startVirtualThread
                   (fn []
                     (try
                       (let [answer (world/edit! host child :base
                                                 (fn [conn]
                                                   (deliver ready true)
                                                   (when (true? (deref continue 10000 nil))
                                                     (d/transact conn [{:n 1}]))
                                                   :edited))]
                         (deliver result [answer (Thread/interrupted)]))
                       (catch Throwable t (deliver result (class t))))))]
       (is (= true (deref ready 10000 ::timeout)))
       (.interrupt writer)
       (is (= ::waiting (deref result 100 ::waiting)))
       (deliver continue true)
       (.join writer 10000)
       (is (= [:edited true] (deref result 0 ::timeout)))
       (is (= #{1} (world/read! host child :base #(set (d/q '[:find [?x ...] :where [?e :n ?x]] %)))))))))
