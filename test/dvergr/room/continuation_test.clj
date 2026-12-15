(ns dvergr.room.continuation-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as dh]
            [dvergr.room.continuation :as c]
            [dvergr.room.ownership :as own]))

(defn- settings []
  {:workflow (random-uuid) :room :office :actor :clerk :initial {:count 0}
   :source "(sp/task :first)" :revision :v1})

(defn- with-program [f]
  (let [cfg {:store {:backend :memory :id (random-uuid)}
             :value-caps :default :keep-history? false :schema-flexibility :write}
        _ (dh/create-database cfg)
        conn (dh/connect cfg)
        opts (assoc (settings) :conn conn)]
    (try (f opts (c/open! opts))
         (finally (dh/release conn) (dh/delete-database cfg)))))

(deftest unresolved-input-survives-file-reopen-and-needs-evidence
  (let [path (java.nio.file.Files/createTempDirectory "program-cut-" (make-array java.nio.file.attribute.FileAttribute 0))
        cfg {:store {:backend :file :path (str (.resolve path "store")) :id (random-uuid)}
             :value-caps :default :keep-history? false :schema-flexibility :write}
        {:keys [workflow] :as opts} (settings)
        event (random-uuid)
        evidence {:actor :reviewer :receipt (random-uuid)}]
    (try
      (dh/create-database cfg)
      (let [conn (dh/connect cfg)
            {:keys [token]} (try
                              (let [h (c/open! (assoc opts :conn conn))]
                                (try (c/begin! h event :draft)
                                     (finally (c/close! h))))
                              (finally (dh/release conn)))
            reopened (dh/connect cfg)]
        (try
          (let [pending (:pending (c/inspect reopened workflow))]
            (is (= [token event :draft] ((juxt :token :event-id :input) pending)))
            (is (not (contains? pending :generation))))
          (is (nil? (own/active @reopened workflow)))
          (let [h (c/open! (assoc opts :conn reopened))]
            (is (thrown-with-msg? Exception #"pending" (c/begin! h event :draft)))
            (is (thrown-with-msg? Exception #"pending" (c/begin! h (random-uuid) :other)))
            (is (thrown-with-msg? Exception #"pending" (c/fork! h (settings))))
            (is (thrown-with-msg? Exception #"pending" (c/replace! h "changed" :v2 {})))
            (is (thrown-with-msg? Exception #"reconciliation-required" (c/check! h token)))
            (is (thrown-with-msg? Exception #"reconciliation-required" (c/commit! h token {} :made-up)))
            (is (thrown-with-msg? Exception #"missing-evidence" (c/abandon! h token {})))
            (is (thrown-with-msg? Exception #"missing-evidence" (c/abandon! h token {:actor :lead :reason nil})))
            (let [cut (c/reconcile! h token {:count 1} :drafted evidence)]
              (is (= [1 {:count 1} nil] ((juxt :position :state :pending) cut)))
              (is (= evidence (get-in (c/checkpoint reopened (:checkpoint cut)) [:receipt :evidence])))
              (is (= {:status :duplicate :outcome :reconciled :result :drafted} (c/begin! h event :draft)))
              (is (thrown-with-msg? Exception #"conflict" (c/begin! h event :changed)))
              (is (thrown-with-msg? Exception #"wrong-token" (c/abandon! h token evidence))))
            (c/close! h))
          (finally (dh/release reopened))))
      (finally (dh/delete-database cfg) (java.nio.file.Files/deleteIfExists path)))))

(deftest replacement-and-fork-keep-their-own-generations
  (with-program
    (fn [{:keys [conn workflow] :as opts} h]
      (let [old (get-in h [:ticket :generation])
            event (random-uuid)
            {:keys [status token]} (c/begin! h event {:message "one"})
            cut (c/commit! h token {:count 1} :done)
            child-opts {:workflow (random-uuid) :actor :copy :room :branch}
            child (c/fork! h child-opts)
            branch (c/snapshot child)]
        (is (= :started status))
        (is (= {:workflow workflow :room :office :actor :clerk :revision :v1}
               (select-keys cut [:workflow :room :actor :revision])))
        (is (= #{:conn :ticket :source} (set (keys child))))
        (is (= (:position cut) (:position (c/snapshot h))))
        (is (= {:status :duplicate :outcome :committed :result :done}
               (c/begin! h event {:message "one"})))
        (is (= (:checkpoint cut) (:parent branch)))
        (is (= [1 {:count 1} :branch :copy] ((juxt :position :state :room :actor) branch)))
        (is (not= (:generation (:ticket child)) old))
        (is (thrown-with-msg? Exception #"already-exists" (c/fork! h child-opts)))
        (is (thrown-with-msg? Exception #"changed-program" (c/open! (assoc opts :replace old :source "other"))))
        (is (= cut (c/snapshot h)))
        (let [new-source "(sp/task :second)"
              successor (c/replace! h new-source :v2 {:migrated 1})]
          (is (thrown-with-msg? Exception #"stale" (c/snapshot h)))
          (c/close! h)
          (is (= (:generation (:ticket successor)) (own/active @conn workflow)))
          (is (thrown-with-msg? Exception #"conflict" (c/begin! successor event {:message "one"})))
          (is (= [1 {:migrated 1} (c/source-id new-source) (:checkpoint cut)]
                 ((juxt :position :state :source-id :parent) (c/snapshot successor))))
          (is (= branch (c/snapshot child)))
          (let [claim (c/begin! child event {:message "changed"})]
            (is (= 2 (:position (c/commit! child (:token claim) {:count 2} :answer)))))
          (c/close! successor)
          (is (thrown-with-msg? Exception #"changed-program" (c/open! opts)))
          (let [h2 (c/open! (assoc opts :revision :v2 :source new-source))]
            (is (= {:migrated 1} (:state (c/snapshot h2))))
            (c/close! h2)))
        (c/close! child)))))

(deftest competing-deliveries-and-old-owners-cannot-advance-a-cursor
  (with-program
    (fn [opts h]
      (let [go (promise)
            id (random-uuid)
            claim #(future @go (try (c/begin! h id :x) (catch Exception e (:type (ex-data e)))))
            attempts [(claim) (claim)]
            _ (deliver go true)
            results (mapv #(deref % 10000 ::timeout) attempts)
            {:keys [token]} (first (filter map? results))]
        (is (= 1 (count (filter #(= :started (:status %)) results))))
        (is (some #{::c/pending} results))
        (is (thrown-with-msg? Exception #"nonportable" (c/commit! h token {:handler identity} nil)))
        (is (thrown-with-msg? Exception #"nonportable" (c/commit! h token {} (atom {}))))
        (is (= 0 (:position (c/snapshot h))))
        (is (nil? (c/check! h token)))
        (let [new (c/open! (assoc opts :replace (get-in h [:ticket :generation])))]
          (is (thrown-with-msg? Exception #"stale" (c/commit! h token {} :late)))
          (is (thrown-with-msg? Exception #"wrong-token" (c/abandon! new (random-uuid) {:actor :host :reason :lost})))
          (is (= [1 {:count 0} nil]
                 ((juxt :position :state :pending) (c/abandon! new token {:actor :host :reason :unknown}))))
          (is (= {:status :duplicate :outcome :abandoned :result nil} (c/begin! new id :x)))
          (c/close! new))))))
