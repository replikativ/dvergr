(ns dvergr.room.store.datahike-test
  "Tests for the DatahikeStore — focused on structured tool-use fidelity
   (the room store now persists + returns :message/tool-uses, closing the
   gap where the room-store path used to drop the tool activity the
   chat-ctx path kept)."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [dvergr.agent.attempt :as attempt]
            [dvergr.agent.attempt.governance :as attempt-governance]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.roster :as roster]
            [dvergr.artifact :as artifact]
            [dvergr.chat.persist :as persist]
            [dvergr.chat.schema :as schema]
            [dvergr.discourse :as discourse]
            [dvergr.rooms.messages :as messages]
            [dvergr.runtime.ctx :as ctx]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.room.store :as store]
            [dvergr.room.store.contract :as contract]
            [dvergr.room.store.datahike :as dhs]
            [dvergr.tools :as tools]
            [hasch.core :as hasch]
            [kontor.resource :as kontor]))

(defn- mem-store []
  (let [cfg {:store {:backend :memory :id (random-uuid)}
             :keep-history? false
             :schema-flexibility :write}]
    (dh/create-database cfg)
    (let [conn (dh/connect cfg)]
      (schema/ensure-full-schema! conn)
      [conn (dhs/make conn)])))

(deftest job-cleanup-witness-contract
  (let [[conn st] (mem-store)]
    (try (contract/assert-job-cleanup-witnesses! st :job-cleanup-datahike)
         (finally (dh/release conn)))))

(defn- store-running-run! [st room-id run-id]
  (let [now (java.util.Date.)]
    (store/-store-run!
     st room-id
     {:run/id run-id
      :run/kind :agent-task
      :run/room room-id
      :run/actor :agent
      :run/trigger (random-uuid)
      :run/status :running
      :run/created-at now
      :run/started-at now
      :run/updated-at now})))

(deftest borrowing-the-room-connection-resolves-only-its-own-store
  (let [[conn st] (mem-store)
        fork (dhs/lazy (constantly st) nil)]
    (try
      (is (nil? (store/room-connection {})))
      (is (not (dhs/resolved? fork)))
      (is (identical? conn (store/room-connection {:store fork})))
      (is (dhs/resolved? fork))
      (is (identical? conn (store/room-connection {:store st})))
      (finally (dh/release conn)))))

(deftest family-at-prunes-foreign-edges-before-limiting
  (let [[conn st] (mem-store)
        room :family-read
        root (random-uuid)
        local (random-uuid)
        forks (repeatedly 32 random-uuid)
        add (fn [id parent owner time]
              {:run/id id :run/chat [:room/slug "family-read"] :run/parent parent
               :run/room owner :run/started-at (java.util.Date. (long time))
               :run/status :running :run/error "private"})]
    (try
      (store/-store-room! st room {:slug "family-read"})
      (store-running-run! st room root)
      (let [before @conn]
        (dh/transact conn (into [(add local root room 1)
                                 (add (random-uuid) (first forks) room 2)]
                                (map #(add % root :fork 3)) forks))
        (let [db @conn
              family #(dhs/run-family-at db room root %)]
          (is (= [root] (mapv :run/id (:rows (dhs/run-family-at before room root 2)))))
          (is (= {:rows [] :limited? false} (dhs/run-family-at db room (first forks) 2)))
          (is (:limited? (family 1)))
          (is (false? (:limited? (family 2))))
          (is (= [root local] (mapv :run/id (:rows (family 100)))))
          (is (not-any? :run/error (:rows (family 100))))
          (is (= 35 (count (store/-list-runs st room {:root-run-id root :limit 100}))))
          (is (= 33 (count (store/-list-runs st room {:parent-run-id root :limit 100}))))))
      (finally (dh/release conn)))))

(defn- certified-attempt [run-id agent & [extra-metrics]]
  (let [definition
        (environment/make-environment
         {:id :datahike/exact :task {:answer 42}
          :verifier {:id :datahike/exact :version 1}
          :world {:isolation :ctx :settlement :review}})
        receipt
        (environment/make-attempt-receipt
         definition
         {:run-id run-id :provider :dvergr :model "echo"
          :status :completed :started-at 1000 :elapsed-ms 10
          :metrics (merge {:program-kind :echo :model-resolution :not-applicable
                           :agent-version 1 :agent-def-hash (hasch/uuid agent)
                           :interpreter-version 5}
                          extra-metrics)
          :checks {:exact? true :portable? true} :reward 1.0
          :trace {:runs [{:run/id run-id :run/status :completed}]}})]
    (attempt/make-attempt definition agent receipt
                          {:trace {:runs [{:run/id run-id
                                           :run/status :completed}]}}
                          :review)))

(defn- certified-scorecard [value agent]
  (let [definition
        (experiment/make-experiment
         {:id :datahike/scorecard
          :dataset
          (experiment/make-dataset
           {:id :datahike/scorecard
            :environments [(:attempt/environment value)]})
          :candidates [agent]})
        candidate (first (:experiment/candidates definition))]
    (experiment/make-scorecard
     definition
     [{:experiment/job
       {:candidate/id (:candidate/id candidate)
        :candidate/agent (:candidate/agent candidate)
        :candidate/agent-content-id (:candidate/agent-content-id candidate)
        :environment
        (environment/environment-ref (:attempt/environment value))
        :repetition 0}
       :attempt value}])))

(deftest certified-scorecard-round-trips-through-indexed-attempt-joins
  (let [[conn _] (mem-store)
        artifacts (artifact/memory-store)
        st (dhs/make conn artifacts)
        room-id :datahike-scorecard
        other-room-id :other-scorecard-room
        run-id (random-uuid)
        agent (-> (roster/make-roster)
                  (roster/make-agent {:id :candidate
                                      :program {:kind :echo}})
                  (roster/agent :candidate))
        value (certified-attempt run-id agent)
        scorecard (certified-scorecard value agent)
        scorecard-id (:scorecard/content-id scorecard)
        now (java.util.Date. 1000)]
    (doseq [id [room-id other-room-id]]
      (store/-store-room! st id {:slug (name id)}))
    (store/-store-run!
     st room-id
     {:run/id run-id :run/kind :agent-task :run/room room-id
      :run/actor :candidate :run/trigger (random-uuid)
      :run/status :completed :run/created-at now :run/started-at now
      :run/updated-at now :run/ended-at (java.util.Date. 1010)
      :run/agent-version 1 :run/program-kind :echo
      :run/interpreter-version 5 :run/agent-def-hash (hasch/uuid agent)})
    (store/-store-attempt! st room-id value)
    (is (= scorecard (store/-store-scorecard! st room-id scorecard)))
    (is (= scorecard (store/-store-scorecard! st room-id scorecard)))
    (is (= scorecard (store/-load-scorecard st room-id scorecard-id)))
    (is (= [scorecard]
           (store/-list-scorecards
            st room-id
            {:experiment-id :datahike/scorecard
             :experiment-content-id
             (get-in scorecard [:scorecard/experiment :experiment/content-id])
             :dataset-id :datahike/scorecard
             :candidate-id :candidate
             :candidate-content-id (hasch/uuid agent)})))
    (is (empty? (store/-list-scorecards st room-id
                                        {:candidate-id :absent})))
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo #"another Room"
         (store/-store-scorecard! st other-room-id scorecard)))
    (let [unbacked (-> scorecard
                       (assoc-in [:scorecard/entries 0 :attempt/id]
                                 (random-uuid))
                       (dissoc :scorecard/content-id))
          unbacked (assoc unbacked :scorecard/content-id
                          (hasch/uuid [:dvergr/experiment-scorecard unbacked]))]
      (is (= unbacked (experiment/validate-scorecard unbacked)))
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo #"Attempt set differs"
           (store/-store-scorecard! st other-room-id unbacked))))
    (let [mismatched (-> scorecard
                         (assoc-in [:scorecard/entries 0 :attempt/content-id]
                                   (random-uuid))
                         (dissoc :scorecard/content-id))
          mismatched
          (assoc mismatched :scorecard/content-id
                 (hasch/uuid [:dvergr/experiment-scorecard mismatched]))]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo #"certified Attempt"
           (store/-store-scorecard! st room-id mismatched))))
    (let [forged (-> scorecard
                     (assoc-in [:scorecard/entries 0 :reward] 99.0)
                     (assoc-in [:scorecard/summary 0 :reward-sum] 99.0)
                     (assoc-in [:scorecard/summary 0 :reward-mean] 99.0)
                     (dissoc :scorecard/content-id))
          forged (assoc forged :scorecard/content-id
                        (hasch/uuid [:dvergr/experiment-scorecard forged]))]
      (is (= forged (experiment/validate-scorecard forged)))
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo #"certified Attempt"
           (store/-store-scorecard! st room-id forged))))
    (testing "typed joins and summaries are queryable"
      (is (= [run-id]
             (dh/q '[:find [?attempt-id ...]
                     :where
                     [?s :scorecard/id _]
                     [?s :scorecard/attempts ?a]
                     [?a :attempt/id ?attempt-id]] @conn)))
      (is (= #{[:candidate 1 1 1.0]}
             (dh/q '[:find ?candidate ?attempts ?passed ?reward
                     :where
                     [?s :scorecard/id _]
                     [?s :scorecard/summaries ?summary]
                     [?summary :scorecard.summary/candidate-id ?candidate]
                     [?summary :scorecard.summary/attempt-count ?attempts]
                     [?summary :scorecard.summary/passed-count ?passed]
                     [?summary :scorecard.summary/reward-mean ?reward]] @conn))))
    (testing "the mandatory writer predicate guards scorecards and summaries"
      (is (thrown-with-msg?
           Throwable #"trusted writer"
           (dh/transact conn [{:scorecard/id (random-uuid)}])))
      (is (thrown-with-msg?
           Throwable #"trusted writer"
           (dh/transact conn [{:scorecard.summary/id (random-uuid)}])))
      (is (thrown-with-msg?
           Throwable #"immutable"
           (dh/transact conn [[:db/add [:scorecard/id scorecard-id]
                               :scorecard/experiment-id :forged]]))))
    (store/-delete-room! st room-id)
    (is (nil? (store/-load-scorecard st room-id scorecard-id)))
    (is (zero? (or (dh/q '[:find (count ?summary) .
                           :where [?s :scorecard/summaries ?summary]] @conn)
                   0)))))

(deftest certified-attempt-round-trips-through-typed-index-and-cas
  (let [[conn _] (mem-store)
        artifacts (artifact/memory-store)
        st (dhs/make conn artifacts)
        room-id :datahike-attempt
        run-id (random-uuid)
        agent (-> (roster/make-roster)
                  (roster/make-agent {:id :candidate
                                      :program {:kind :echo}})
                  (roster/agent :candidate))
        value (certified-attempt run-id agent)
        now (java.util.Date. 1000)]
    (store/-store-room! st room-id {:slug (name room-id)})
    (store/-store-run!
     st room-id
     {:run/id run-id :run/kind :agent-task :run/room room-id
      :run/actor :candidate :run/trigger (random-uuid)
      :run/status :completed :run/created-at now :run/started-at now
      :run/updated-at now :run/ended-at (java.util.Date. 1010)
      :run/agent-version 1 :run/program-kind :echo
      :run/interpreter-version 5 :run/agent-def-hash (hasch/uuid agent)})
    (is (= value (store/-store-attempt! st room-id value)))
    (is (= value (store/-load-attempt st room-id run-id)))
    (is (= [value]
           (store/-list-attempts st room-id
                                 {:environment-content-id
                                  (get-in value [:attempt/environment
                                                 :environment/content-id])
                                  :model "echo"})))
    (is (= 2
           (dh/q '[:find (count ?check) .
                   :where [?a :attempt/checks ?check]] @conn)))
    (testing "the mandatory writer predicate guards raw API writes"
      (is (thrown-with-msg?
           Throwable #"trusted writer"
           (dh/transact conn [{:attempt/id (random-uuid)}])))
      (is (thrown-with-msg?
           Throwable #"immutable"
           (dh/transact conn [[:db/add [:attempt/id run-id]
                               :attempt/reward 0.0]]))))
    (testing "the writer predicate guards an Attempt's checks"
      (let [check (dh/q '[:find ?c . :where [_ :attempt/checks ?c]] @conn)
            passed? (:attempt.check/passed? (dh/pull @conn [:attempt.check/passed?] check))]
        (is (thrown-with-msg?
             Throwable #"Attempt checks are immutable"
             (dh/transact conn [[:db/add check :attempt.check/passed? (not passed?)]])))
        (is (thrown-with-msg?
             Throwable #"Attempt checks require the trusted writer"
             (dh/transact conn [{:attempt.check/id (random-uuid)}])))
        (is (thrown-with-msg?
             Throwable #"immutable|deletion requires Attempt deletion"
             (dh/transact conn [[:db/retractEntity check]])))))
    (testing "an arbitrary transaction function is not a trusted writer"
      (let [rogue-run-id (random-uuid)
            rogue (certified-attempt rogue-run-id agent)
            chat-id (dh/q '[:find ?chat-id . :in $ ?slug
                            :where
                            [?c :room/slug ?slug]
                            [?c :chat/id ?chat-id]]
                          @conn (name room-id))
            rogue-entity (#'dhs/attempt->entity
                          chat-id
                          rogue (artifact/put-value! artifacts rogue))]
        (store/-store-run!
         st room-id
         {:run/id rogue-run-id :run/kind :agent-task :run/room room-id
          :run/actor :candidate :run/trigger (random-uuid)
          :run/status :completed :run/created-at now :run/started-at now
          :run/updated-at now :run/ended-at (java.util.Date. 1010)
          :run/agent-version 1 :run/program-kind :echo
          :run/interpreter-version 5 :run/agent-def-hash (hasch/uuid agent)})
        (is (thrown-with-msg?
             Throwable #"trusted writer"
             (dh/transact conn [[:db.fn/call (fn [_] [])] rogue-entity])))
        (is (nil? (store/-load-attempt st room-id rogue-run-id)))))
    (testing "installing Kontor preserves both mandatory governors"
      (kontor/install! conn)
      (attempt-governance/govern! conn)
      (is (thrown-with-msg?
           Throwable #"immutable"
           (dh/transact conn [[:db/add [:attempt/id run-id]
                               :attempt/reward 0.25]]))))
    (testing "the typed row points to the terminal Run rather than copying it"
      (is (= run-id
             (dh/q '[:find ?run-id .
                     :where
                     [?a :attempt/id _]
                     [?a :attempt/run ?r]
                     [?r :run/id ?run-id]] @conn))))
    (testing "Room deletion removes Attempt components through the same governor"
      (store/-delete-room! st room-id)
      (is (nil? (store/-load-attempt st room-id run-id)))
      (is (zero? (or (dh/q '[:find (count ?check) .
                             :where [?a :attempt/checks ?check]] @conn)
                     0))))))

(deftest an-attempts-spend-and-experiment-cell-are-typed
  (let [[conn _] (mem-store)
        artifacts (artifact/memory-store)
        st (dhs/make conn artifacts)
        room-id :datahike-attempt-cell
        [cell plain] [(random-uuid) (random-uuid)]
        experiment-id (random-uuid)
        inputs-id (random-uuid)
        agent (-> (roster/make-roster)
                  (roster/make-agent {:id :candidate :program {:kind :echo}})
                  (roster/agent :candidate))
        now (java.util.Date. 1000)]
    (store/-store-room! st room-id {:slug (name room-id)})
    (doseq [run-id [cell plain]]
      (store/-store-run!
       st room-id
       {:run/id run-id :run/kind :agent-task :run/room room-id
        :run/actor :candidate :run/trigger (random-uuid)
        :run/status :completed :run/created-at now :run/started-at now
        :run/updated-at now :run/ended-at (java.util.Date. 1010)
        :run/agent-version 1 :run/program-kind :echo
        :run/interpreter-version 5 :run/agent-def-hash (hasch/uuid agent)}))
    (let [value (certified-attempt cell agent
                                   {:spend {:microdollars 1234 :priced? true :notional-microdollars 5678}
                                    :experiment-content-id experiment-id
                                    :experiment-candidate :candidate
                                    :experiment-repetition 0
                                    :inputs-id inputs-id})]
      (store/-store-attempt! st room-id value)
      (is (= value (store/-load-attempt st room-id cell))))
    (store/-store-attempt! st room-id (certified-attempt plain agent))
    (is (some? (store/-load-attempt st room-id plain)) "an Attempt without them still reads")
    (is (= #{[cell 5678]}
           (dh/q '[:find ?run-id ?n :where [?a :attempt/notional-microdollars ?n]
                   [?a :attempt/run ?r] [?r :run/id ?run-id]] @conn))
        "a subscription's list-price cost is typed next to what it cost")
    (is (= #{[cell 1234 experiment-id :candidate]}
           (dh/q '[:find ?run-id ?md ?exp ?candidate
                   :where
                   [?a :attempt/microdollars ?md]
                   [?a :attempt/experiment-content-id ?exp]
                   [?a :attempt/experiment-candidate ?candidate]
                   [?a :attempt/run ?r]
                   [?r :run/id ?run-id]] @conn)))
    (is (= #{[cell inputs-id]}
           (dh/q '[:find ?run-id ?inputs
                   :where [?a :attempt/inputs-id ?inputs] [?a :attempt/run ?r] [?r :run/id ?run-id]] @conn))
        "what the candidate was presented with is typed")
    (is (= #{[cell true true false] [plain false false false]}
           (dh/q '[:find ?run-id ?priced ?notional ?reported
                   :where [?a :attempt/run ?r] [?r :run/id ?run-id]
                   [?a :attempt/spend-priced? ?priced]
                   [?a :attempt/notional-priced? ?notional]
                   [?a :attempt/usage-reported? ?reported]] @conn)))
    (testing "false flags are projected and cannot be forged independently of the exact payload"
      (let [before (store/-load-attempt st room-id cell)
            entity (dh/q '[:find ?a . :in $ ?run :where [?a :attempt/id ?run]] @conn cell)
            projected (dh/pull @conn @#'dhs/attempt-pull-pattern entity)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Certified Attempt rows are immutable"
                              (dh/transact conn [[:db/add entity :attempt/usage-reported? true]])))
        ;; Exercise read-time validation separately from the write governor.
        (doseq [[flag forged] [[:attempt/usage-reported? true]
                               [:attempt/notional-priced? false]
                               [:attempt/spend-priced? false]]]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"typed projection differs"
                                (@#'dhs/entity->attempt (assoc projected flag forged) artifacts))))
        (is (= before (store/-load-attempt st room-id cell)))
        (is (= before (@#'dhs/entity->attempt
                       (dissoc projected :attempt/spend-priced? :attempt/notional-priced? :attempt/usage-reported?)
                       artifacts))
            "legacy rows missing flags still reconstruct the same payload")))))

(deftest legacy-artifact-injection-and-domain-readers-remain-compatible
  (let [[conn _] (mem-store)
        bytes-by-id (atom {})]
    (try
      (with-redefs [dvergr.drive.blobs/store!
                    (fn [bytes _]
                      (let [id (dvergr.drive.blobs/sha256-hex bytes)]
                        (swap! bytes-by-id assoc id bytes)
                        {:blob/id id}))
                    dvergr.drive.blobs/get-bytes #(get @bytes-by-id %)]
        (contract/assert-cross-room-scorecard-identity!
         (dhs/make conn (artifact/blob-store)))
        ;; Schema installation must leave historical string attributes intact.
        (dvergr.chat.schema/ensure-full-schema! conn)
        (is (= :db.type/string (get-in @conn [:schema :attempt/payload-blob :db/valueType])))
        (is (= :db.type/store-ref (get-in @conn [:schema :attempt/payload-ref :db/valueType])))
        (let [modern (dhs/make conn)]
          (is (= 1 (count (store/-list-attempts modern :scorecard-room-a {}))))
          (is (= 1 (count (store/-list-scorecards modern :scorecard-room-a {}))))))
      (finally (dh/release conn)))))

(deftest message-envelope-contract
  (let [[_conn st] (mem-store)]
    (contract/assert-message-envelope! st :envelope-datahike)))

(deftest multicast-address-is-typed-and-replayed
  (let [[conn st] (mem-store)
        id (random-uuid)
        targets #{:agent/a :agent/b}
        message {:id id :from :human :to nil :content "review"
                 :metadata {:dvergr/recipients targets}}]
    (try
      (store/-store-room! st :multicast {:slug "multicast" :title "Multicast"})
      (is (= :inserted (store/-store-message! st :multicast message)))
      (is (= targets (get-in (first (store/-list-messages st :multicast {}))
                             [:metadata :dvergr/recipients])))
      (is (= targets (set (dh/q '[:find [?recipient ...] :in $ ?id
                                  :where [?m :message/id ?id]
                                  [?m :message/recipients ?recipient]] @conn id))))
      (is (= :db.type/keyword (get-in @conn [:schema :message/recipients :db/valueType])))
      (is (= :db.cardinality/many (get-in @conn [:schema :message/recipients :db/cardinality])))
      (finally (dh/release conn)))))

(deftest cross-room-scorecard-identity-contract
  (let [[_conn st] (mem-store)]
    (contract/assert-cross-room-scorecard-identity! st)))

(deftest large-scorecard-contract
  (let [[_conn st] (mem-store)]
    (contract/assert-large-scorecard-round-trips! st)))

(deftest finite-scorecard-aggregate-contract
  (let [[_conn st] (mem-store)]
    (contract/assert-non-finite-scorecard-aggregates-rejected!
     st :scorecard-overflow-datahike)))

(deftest single-and-batch-writes-share-one-identity-decision
  (let [[conn st] (mem-store)
        room :mixed-writers
        a {:id (random-uuid) :from :alice :content "batch"}
        b {:id (random-uuid) :from :bob :content "second"}
        winner (assoc a :content "single")
        invalid (assoc b :metadata {:unsupported true})
        persist! persist/persist-tx-result!
        contexts (atom [])]
    (try
      (store/-store-room! st room {:title "Shared"})
      (testing "a single post wins after the batch preflight but before commit"
        (with-redefs [persist/persist-tx-result!
                      (fn [c tx ctx]
                        (swap! contexts conj ctx)
                        (when (= :store-messages (:op ctx))
                          (is (= :inserted (store/-store-message! st room winner))))
                        (persist! c tx ctx))]
          (is (= [:duplicate :inserted :duplicate :duplicate]
                 (store/store-messages! st room [a b a invalid]))))
        (is (= [{:op :store-messages :room-id room :msg-id [(:id a) (:id b)]}
                {:op :store-message :room-id room :msg-id (:id a)}]
               @contexts))
        (is (= #{"single" "second"}
               (set (map :content (store/-list-messages st room {}))))))
      (testing "retries skip both schema work and validation of the losing envelope"
        (let [tx (:max-tx @conn)]
          (with-redefs [schema/ensure-tool-use-schemas! (fn [& _] (throw (ex-info "unexpected schema work" {})))]
            (is (= :duplicate (store/-store-message! st room invalid)))
            (is (= [:duplicate :duplicate] (store/store-messages! st room [invalid a])))
            (is (= [] (store/store-messages! st room []))))
          (is (= tx (:max-tx @conn)))))
      (testing "a failed insert is not acknowledged as a duplicate on repetition"
        (let [c (assoc a :id (random-uuid))]
          (with-redefs [persist/persist-tx-result! (constantly false)]
            (is (= :failed (store/-store-message! st room c)))
            (is (= [:failed :duplicate :failed] (store/store-messages! st room [c a c]))))
          (is (= :inserted (store/-store-message! st room c)))))
      (finally (dh/release conn)))))

(deftest concurrent-message-writes-are-atomically-first-write-wins
  (testing "the first committed immutable envelope cannot be overwritten"
    (let [[_conn st] (mem-store)
          room-id :concurrent-envelope
          message-id (random-uuid)
          ready (java.util.concurrent.CountDownLatch. 2)
          reports (atom [])
          transact! dh/transact]
      (store/-store-room! st room-id {:slug (name room-id) :title "T"})
      (with-redefs [dh/transact
                    (fn [conn tx-data]
                      ;; Force both callers past the old unlocked existence read
                      ;; before either transaction runs. The transaction function
                      ;; must still let exactly one immutable envelope win.
                      (.countDown ready)
                      (when-not (.await ready 10
                                        java.util.concurrent.TimeUnit/SECONDS)
                        (throw (ex-info "concurrent writers did not rendezvous" {})))
                      (let [content (get-in tx-data [0 2 :message/content])
                            result (transact! conn tx-data)]
                        ;; Record the report, not return order: a thread may be
                        ;; descheduled after commit but before this swap.
                        (swap! reports conj {:content content :report result})
                        result))]
        (let [first-write (future
                            (store/-store-message!
                             st room-id
                             {:id message-id :from :alice :content "first"}))
              second-write (future
                             (store/-store-message!
                              st room-id
                              {:id message-id :from :bob :content "second"}))]
          (is (not= ::timeout (deref first-write 10000 ::timeout)))
          (is (not= ::timeout (deref second-write 10000 ::timeout)))))
      (let [stored (first (store/-list-messages st room-id {}))
            writers (filter (comp seq :tx-data :report) @reports)]
        (is (= 1 (count (store/-list-messages st room-id {}))))
        (is (= 1 (count writers))
            "only the winning transaction emits message datoms")
        (is (= (:content (first writers)) (:content stored))
            "the losing transaction observes the winner instead of upserting")))))

(deftest run-lifecycle-contract
  (let [[_conn st] (mem-store)]
    (contract/assert-run-lifecycle! st :runs-datahike)))

(deftest run-causality-contract
  (let [[_conn st] (mem-store)]
    (contract/assert-run-causality! st :run-causes-datahike)))

(deftest attention-projection-contract
  (let [[_conn st] (mem-store)]
    (contract/assert-attention-projection! st :attention-datahike)))

(deftest review-records-contract
  (let [[_conn st] (mem-store)]
    (contract/assert-review-records! st :reviews-datahike)))

(deftest concurrent-attention-identity-contract
  (let [[_conn st] (mem-store)]
    (contract/assert-concurrent-attention-identity!
     st :attention-race-datahike)))

(deftest cross-room-attention-identity-contract
  (let [[_conn st] (mem-store)]
    (contract/assert-cross-room-attention-identity! st)))

(deftest attention-metadata-validation-contract
  (let [[_conn st] (mem-store)]
    (contract/assert-attention-metadata-validation!
     st :attention-metadata-datahike)))

(deftest enqueue-result-run-contract
  (let [[_conn st] (mem-store)]
    (contract/assert-enqueue-result-run! st :enqueue-result-datahike)))

(deftest thread-filter-bounds-the-datahike-pull
  (testing "the indexed root predicate runs before message bodies are pulled"
    (let [[_conn st] (mem-store)
          room-id :bounded-thread-query
          root-id (random-uuid)
          child-id (random-uuid)
          other-id (random-uuid)
          pulled-entity-ids (atom nil)
          original-pull-many dh/pull-many]
      (store/-store-room! st room-id {:slug (name room-id) :title "T"})
      (doseq [message [{:id root-id :from :alice :content "root"
                        :thread-root-id root-id}
                       {:id child-id :from :bob :content "reply"
                        :in-reply-to root-id :thread-root-id root-id}
                       {:id other-id :from :alice :content "other"
                        :thread-root-id other-id}]]
        (store/-store-message! st room-id message))
      (with-redefs [dh/pull-many
                    (fn [db pattern entity-ids]
                      (reset! pulled-entity-ids (vec entity-ids))
                      (original-pull-many db pattern entity-ids))]
        (is (= #{root-id child-id}
               (set (map :id (store/-list-messages
                              st room-id {:thread-root-id root-id}))))))
      (is (= 2 (count @pulled-entity-ids))
          "the unrelated topic never crosses the pull boundary"))))

(deftest metadata-is-typed-and-queryable
  (testing "durable metadata is datoms, with UUID blobs marked as store refs"
    (let [[conn st] (mem-store)
          room-id :typed-metadata
          message-id (random-uuid)
          blob-id (random-uuid)
          object-id (random-uuid)]
      (store/-store-room! st room-id {:slug (name room-id) :title "T"})
      (store/-store-message!
       st room-id
       {:id message-id :from :party/alice :to :agent/reviewer
        :content "review" :ts 1787860800123
        :metadata {:role :user
                   :mentions #{"reviewer"}
                   :audience #{:agent/reviewer}
                   :object {:kind :proposal :id object-id}
                   :attachment {:blob-id blob-id :mime "audio/ogg"}
                   :provenance {:mode :live :source :screen}}})
      (let [stored (dh/pull @conn
                            [:message/audience :message/mention-handles
                             :message/attachment-store-ref :message/attachment-mime
                             :message/provenance-mode :message/provenance-source
                             :message/object-kind :message/object-id]
                            [:message/id message-id])]
        (is (= #{:agent/reviewer} (set (:message/audience stored))))
        (is (= #{"reviewer"} (set (:message/mention-handles stored))))
        (is (= blob-id (:message/attachment-store-ref stored)))
        (is (= {:message/attachment-mime "audio/ogg"
                :message/provenance-mode :live
                :message/provenance-source :screen
                :message/object-kind :proposal
                :message/object-id object-id}
               (select-keys stored [:message/attachment-mime
                                    :message/provenance-mode
                                    :message/provenance-source
                                    :message/object-kind
                                    :message/object-id]))))
      (is (= message-id
             (dh/q '[:find ?message-id .
                     :in $ ?kind ?object-id
                     :where
                     [?message :message/object-kind ?kind]
                     [?message :message/object-id ?object-id]
                     [?message :message/id ?message-id]]
                   @conn :proposal object-id))
          "applications can resolve the speech act from its typed object")
      (is (nil? (dh/q '[:find ?a .
                        :where [?a :db/ident :message/metadata]]
                      @conn))
          "the opaque EDN attribute is absent from fresh schema"))))

(deftest unknown-metadata-must-extend-the-schema
  (testing "unknown extensions fail instead of silently becoming opaque data"
    (let [[_conn st] (mem-store)
          room-id :unknown-metadata]
      (store/-store-room! st room-id {:slug (name room-id) :title "T"})
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Unknown durable message"
           (store/-store-message!
            st room-id
            {:id (random-uuid) :from :alice :content "hi"
             :metadata {:role :user :unmodelled/value 1}}))))))

(deftest foreign-content-addressed-blob-id-round-trip
  (testing "non-UUID IDs from a separately configured blob CAS remain strings"
    (let [[conn st] (mem-store)
          room-id :foreign-blob
          message-id (random-uuid)
          blob-id "sha256:9e107d9d372bb6826bd81d3542a419d6"]
      (store/-store-room! st room-id {:slug (name room-id) :title "T"})
      (store/-store-message!
       st room-id
       {:id message-id :from :party/alice :content "file"
        :metadata {:role :user
                   :attachment {:blob-id blob-id
                                :node-id "drive-node-1"
                                :name "proposal.pdf"
                                :size 4096}}})
      (let [stored (dh/pull @conn
                            [:message/attachment-store-ref
                             :message/attachment-blob-id]
                            [:message/id message-id])
            replayed (first (store/-list-messages st room-id {}))]
        (is (= {:message/attachment-blob-id blob-id} stored))
        (is (= {:blob-id blob-id
                :node-id "drive-node-1"
                :name "proposal.pdf"
                :size 4096}
               (get-in replayed [:metadata :attachment])))))))

(deftest notification-metadata-round-trip
  (testing "background notification correlation fields remain queryable"
    (let [[conn st] (mem-store)
          room-id :notification
          message-id (random-uuid)
          task-id (random-uuid)]
      (store/-store-room! st room-id {:slug (name room-id) :title "T"})
      (store/-store-message!
       st room-id
       {:id message-id :from :agent/planner :to :party/alice :content "done"
        :metadata {:role :assistant
                   :from :background
                   :notification/type :task-complete
                   :notification/agent :agent/planner
                   :notification/task task-id
                   :notification/elapsed 1234}})
      (is (= {:message/context-from :background
              :message/notification-type :task-complete
              :message/notification-agent :agent/planner
              :message/notification-task task-id
              :message/notification-elapsed 1234}
             (dh/pull @conn
                      [:message/context-from :message/notification-type
                       :message/notification-agent :message/notification-task
                       :message/notification-elapsed]
                      [:message/id message-id])))
      (is (= {:role :assistant
              :source-user "planner"
              :from :background
              :notification/type :task-complete
              :notification/agent :agent/planner
              :notification/task task-id
              :notification/elapsed 1234}
             (:metadata (first (store/-list-messages st room-id {}))))))))

(deftest scheduler-metadata-round-trip
  (testing "scheduled messages retain their typed origin and correlation id"
    (let [[conn st] (mem-store)
          room-id :scheduled-message
          message-id (random-uuid)
          schedule-id (random-uuid)]
      (store/-store-room! st room-id {:slug (name room-id) :title "T"})
      (store/-store-message!
       st room-id
       {:id message-id :from :scheduler :to :agent/planner :content "run"
        :metadata {:source :scheduler :schedule-id schedule-id}})
      (is (= {:message/source :scheduler
              :message/schedule-id schedule-id}
             (dh/pull @conn [:message/source :message/schedule-id]
                      [:message/id message-id])))
      (is (= {:role :assistant
              :source-user "scheduler"
              :source :scheduler
              :schedule-id schedule-id}
             (:metadata (first (store/-list-messages st room-id {}))))))))

(deftest plain-metadata-round-trip
  (testing "a message read as sent (an evaluation world's simulated user) stays plain"
    (let [[conn st] (mem-store)
          room-id :plain-message
          message-id (random-uuid)]
      (store/-store-room! st room-id {:slug (name room-id) :title "T"})
      (store/-store-message!
       st room-id
       {:id message-id :from :customer :to :agent :content "I need help with an exchange."
        :metadata {:role :user :plain? true}})
      (is (true? (:message/plain? (dh/pull @conn [:message/plain?] [:message/id message-id]))))
      (is (true? (:plain? (:metadata (first (store/-list-messages st room-id {})))))))))

(deftest failure-metadata-round-trip
  (testing "a handler failure reply keeps its failure data"
    (let [[_ st] (mem-store)
          room-id :failure-message
          input (random-uuid)
          failure {:kind :handler :participant :worker :input input
                   :message "Operation denied" :class "clojure.lang.ExceptionInfo"
                   :data {:op [:room/send :first]}}]
      (store/-store-room! st room-id {:slug (name room-id) :title "T"})
      (store/-store-message!
       st room-id
       {:id (random-uuid) :from :worker :to :host :content "Handling message failed"
        :metadata {:role :assistant :failure failure}})
      (is (= failure (:failure (:metadata (first (store/-list-messages st room-id {})))))))))

(deftest tool-uses-round-trip
  (testing "the room store persists and returns structured :tool-uses"
    (let [[_conn st] (mem-store)
          room-id    :tg-1]
      (store/-store-room! st room-id {:slug "tg-1" :title "T"})
      (store/-store-message! st room-id
                             {:id (random-uuid) :from :var :content "running tools"
                              :metadata {:role :tool
                                         :tool-uses [{:tool-use/id "tu1" :tool-use/name "grep"}
                                                     {:tool-use/id "tu2" :tool-use/name "read_file"}]}})
      (let [msgs (store/-list-messages st room-id {})
            m    (first msgs)]
        (is (= 1 (count msgs)))
        (is (= :tool (:role m)) "role from metadata is preserved")
        (is (= #{"grep" "read_file"}
               (set (map :tool-use/name (:tool-uses m))))
            "structured tool-uses round-trip through the store")))))

(deftest late-registered-tool-input-schema-is-installed-on-first-use
  (testing "a trusted semantic tool registered after Room provisioning remains durable"
    (let [[conn st] (mem-store)
          room-id :late-tool-schema
          tool-name "late_bound_probe"
          previous (tools/get-tool tool-name)
          tool {:name tool-name
                :description "late-bound test tool"
                :parameters {:type "object"
                             :properties {:value {:type "string"}}
                             :required ["value"]}}]
      (try
        (store/-store-room! st room-id {:slug (name room-id) :title "T"})
        (tools/register! tool)
        (let [message-id (random-uuid)
              tool-uses
              (:message/tool-uses
               (schema/create-message-entity
                {:chat-id (random-uuid) :role :assistant :content ""
                 :tool-uses [{:tool-use/id "late-1"
                              :tool-use/name tool-name
                              :tool-use/input {:value "durable"}}]}))]
          (is (= :inserted
                 (store/-store-message!
                  st room-id
                  {:id message-id :from :agent :content "late tool"
                   :metadata {:role :assistant :tool-uses tool-uses}})))
          (is (some? (dh/entity @conn :tool-input.late-bound-probe/value)))
          (is (= "durable"
                 (-> (store/-list-messages st room-id {}) first
                     :metadata :tool-uses first :tool-use/input
                     :tool-input.late-bound-probe/value)))
          (tools/register!
           (assoc-in tool [:parameters :properties :revision]
                     {:type "integer"}))
          (let [revised-tool-uses
                (:message/tool-uses
                 (schema/create-message-entity
                  {:chat-id (random-uuid) :role :assistant :content ""
                   :tool-uses [{:tool-use/id "late-2"
                                :tool-use/name tool-name
                                :tool-use/input {:value "again"
                                                 :revision 2}}]}))]
            (is (= :inserted
                   (store/-store-message!
                    st room-id
                    {:id (random-uuid) :from :agent :content "revised tool"
                     :metadata {:role :assistant
                                :tool-uses revised-tool-uses}})))
            (is (some? (dh/entity @conn
                                  :tool-input.late-bound-probe/revision))
                "a revised late-bound definition installs its added field")
            (let [incompatible (assoc-in tool [:parameters :properties :value]
                                         {:type "integer"})]
              (is (= ::tools/incompatible-tool-schema
                     (try
                       (tools/register! incompatible)
                       ::not-rejected
                       (catch clojure.lang.ExceptionInfo e
                         (:type (ex-data e)))))
                  "a populated durable attribute cannot change type")
              ;; Simulate registry drift from another process/version. An exact
              ;; durable retry is still a duplicate and must not attempt the
              ;; now-incompatible schema transaction first.
              (locking tools/registry
                (swap! tools/registry assoc tool-name incompatible))
              (is (= :duplicate
                     (store/-store-message!
                      st room-id
                      {:id message-id :from :agent :content "late tool"
                       :metadata {:role :assistant :tool-uses tool-uses}}))))))
        (finally
          (locking tools/registry
            (if previous
              (swap! tools/registry assoc tool-name previous)
              (swap! tools/registry dissoc tool-name))))))))

(deftest plain-message-has-no-tool-uses-key
  (testing "a message without tool activity carries no :tool-uses key"
    (let [[_conn st] (mem-store)
          room-id    :tg-2]
      (store/-store-room! st room-id {:slug "tg-2" :title "T"})
      (store/-store-message! st room-id
                             {:id (random-uuid) :from :alice :content "hi" :metadata {:role :user}})
      (let [m (first (store/-list-messages st room-id {}))]
        (is (= "hi" (:content m)))
        (is (not (contains? m :tool-uses)))))))

(deftest semantic-activities-round-trip
  (testing "typed activities remain attached to their canonical room message"
    (let [[_conn st] (mem-store)
          room-id :activity-round-trip
          activity-id (random-uuid)
          run-id (random-uuid)
          activity {:activity/id activity-id
                    :activity/run-id run-id
                    :activity/kind :tool
                    :activity/verb :invoke
                    :activity/tool-name "clojure_eval"
                    :activity/tool-use-id "call-1"
                    :activity/at (java.util.Date.)}]
      (store/-store-room! st room-id {:slug (name room-id) :title "T"})
      (store-running-run! st room-id run-id)
      (store/-store-message!
       st room-id
       {:id (random-uuid) :from :agent :content "used a tool"
        :metadata {:role :tool :run-id run-id :activities [activity]}})
      (let [stored (-> (store/-list-messages st room-id {}) first :metadata :activities first)]
        (is (= (dissoc activity :activity/at)
               (dissoc stored :activity/at)))
        (is (= (.getTime ^java.util.Date (:activity/at activity))
               (.getTime ^java.util.Date (:activity/at stored))))))))

(deftest semantic-activity-run-cannot-contradict-its-message
  (let [[_conn st] (mem-store)
        room-id :activity-run-mismatch]
    (store/-store-room! st room-id {:slug (name room-id) :title "T"})
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"activity Run must match"
         (store/-store-message!
          st room-id
          {:id (random-uuid) :from :agent :content "impossible provenance"
           :metadata {:role :tool
                      :run-id (random-uuid)
                      :activities [{:activity/id (random-uuid)
                                    :activity/run-id (random-uuid)
                                    :activity/kind :tool
                                    :activity/verb :invoke}]}})))))

(deftest semantic-activity-requires-an-enclosing-message-run
  (let [[_conn st] (mem-store)
        room-id :activity-missing-message-run]
    (store/-store-room! st room-id {:slug (name room-id) :title "T"})
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"requires an enclosing message Run"
         (store/-store-message!
          st room-id
          {:id (random-uuid) :from :agent :content "orphan"
           :metadata {:role :tool
                      :activities [{:activity/id (random-uuid)
                                    :activity/run-id (random-uuid)
                                    :activity/kind :tool
                                    :activity/verb :invoke}]}})))))

(deftest semantic-activity-requires-a-run-in-the-same-room
  (let [[_conn st] (mem-store)
        room-a :activity-room-a
        room-b :activity-room-b
        run-id (random-uuid)
        activity {:activity/id (random-uuid)
                  :activity/run-id run-id
                  :activity/kind :tool
                  :activity/verb :invoke}]
    (doseq [room-id [room-a room-b]]
      (store/-store-room! st room-id {:slug (name room-id) :title "T"}))
    (is (= :failed
           (store/-store-message!
            st room-a
            {:id (random-uuid) :from :agent :content "missing"
             :metadata {:role :tool :run-id run-id :activities [activity]}})))
    (store-running-run! st room-b run-id)
    (is (= :failed
           (store/-store-message!
            st room-a
            {:id (random-uuid) :from :agent :content "cross-room"
             :metadata {:role :tool :run-id run-id :activities [activity]}})))
    (is (empty? (store/-list-messages st room-a {})))))

(deftest repeated-semantic-id-cannot-mutate-an-earlier-message
  (let [[conn st] (mem-store)
        room-id :activity-component-ownership
        run-id (random-uuid)
        activity-id (random-uuid)
        message-ids [(random-uuid) (random-uuid)]]
    (store/-store-room! st room-id {:slug (name room-id) :title "T"})
    (store-running-run! st room-id run-id)
    (doseq [[message-id tool-name] (map vector message-ids ["first" "second"])]
      (is (= :inserted
             (store/-store-message!
              st room-id
              {:id message-id :from :agent :content tool-name
               :metadata {:role :tool
                          :run-id run-id
                          :activities [{:activity/id activity-id
                                        :activity/run-id run-id
                                        :activity/kind :tool
                                        :activity/verb :invoke
                                        :activity/tool-name tool-name}]}}))))
    (is (= ["first" "second"]
           (mapv #(-> % :metadata :activities first :activity/tool-name)
                 (store/-list-messages st room-id {}))))
    (let [component-eids
          (dh/q '[:find [?a ...]
                  :in $ ?activity-id
                  :where [?a :activity/id ?activity-id]]
                @conn activity-id)]
      (is (= 2 (count component-eids)))
      (dh/transact conn [[:db/retractEntity [:message/id (first message-ids)]]])
      (is (= "second"
             (-> (store/-list-messages st room-id {}) first
                 :metadata :activities first :activity/tool-name))))))

(deftest a-room-from-an-older-dvergr-gains-new-attributes
  ;; A room created before :attempt/notional-microdollars existed: pulling an
  ;; Attempt names it, and failed with "not defined in current schema"
  ;; (a simmis room hydrated by dvergr 0.1.152).
  (let [cfg {:store {:backend :memory :id (random-uuid)} :keep-history? false :schema-flexibility :write}
        _ (dh/create-database cfg)
        conn (dh/connect cfg)
        older (remove #(= :attempt/notional-microdollars (:db/ident %)) schema/full-schema)]
    (dh/transact conn (vec older))
    (is (nil? (dh/q '[:find ?e . :where [?e :db/ident :attempt/notional-microdollars]] @conn)))
    (let [st (dhs/make conn (artifact/memory-store))]
      (is (some? (dh/q '[:find ?e . :where [?e :db/ident :attempt/notional-microdollars]] @conn))
          "making the store upgrades its schema")
      (store/-store-room! st :older-room {:slug "older-room"})
      (is (nil? (store/-load-attempt st :older-room (random-uuid))) "and Attempts read again"))))

(deftest concurrent-reviews-under-one-id-keep-the-first
  (let [[_conn st] (mem-store)
        rooms [:reviews-race-a :reviews-race-b]
        _ (doseq [r rooms] (store/-store-room! st r {:slug (name r) :title "race"}))
        id (random-uuid)
        review (fn [world] {:review/id id :review/world world :review/state-token "s" :review/checks []
                            :review/decision :escalated :review/reviewed-at (java.util.Date. 1787860800000)})
        go (java.util.concurrent.CountDownLatch. 1)
        attempts (vec (for [[r w] [[:reviews-race-a "w1"] [:reviews-race-a "w2"] [:reviews-race-b "w3"]]]
                        (future (.await go)
                                (try (store/-store-review! st r (review w)) [r w]
                                     (catch clojure.lang.ExceptionInfo _ nil)))))
        _ (.countDown go)
        won (keep deref attempts)]
    (is (= 1 (count won)) "one write wins; the others are refused, not merged in")
    (let [[r w] (first won)
          other (first (remove #{r} rooms))]
      (is (= w (:review/world (store/-load-review st r id))) "the winner's Review, in the winner's room")
      (is (nil? (store/-load-review st other id)) "not moved to another room"))))

(deftest family-return-witness-contract
  (let [[conn st] (mem-store)]
    (try (contract/assert-family-return-witness! st :family-datahike)
         (finally (dh/release conn)))))

(deftest serialized-run-validation-refuses-a-delayed-admission-after-terminal-fence
  (let [[conn st] (mem-store)
        room-id :delayed-start now (java.util.Date. 1000)
        base {:run/id (random-uuid) :run/kind :agent-task :run/room room-id :run/actor :test
              :run/trigger (random-uuid) :run/status :running
              :run/created-at now :run/started-at now :run/updated-at now}]
    (try
      (store/-store-room! st room-id {:slug "delayed-start"})
      (store/-store-run! st room-id base)
      (let [chat-id (dh/q '[:find ?id . :where [?c :room/slug "delayed-start"] [?c :chat/id ?id]] @conn)
            ;; This is the exact admission command already constructed before
            ;; a later terminal fence, deliberately bypassing client pre-reads.
            delayed [[:db.fn/call @#'dhs/store-run-tx chat-id base now]]
            terminal (assoc base :run/status :failed :run/ended-at now :run/reason :admission-failed)]
        (store/-store-run! st room-id terminal)
        (is (thrown? Exception (dh/transact conn delayed)))
        (is (= terminal (store/-load-run st room-id (:run/id base)))))
      (finally (dh/release conn)))))

(deftest serialized-run-validation-refuses-another-conversations-identity
  (let [[conn st] (mem-store) now (java.util.Date. 1000)
        base {:run/id (random-uuid) :run/kind :agent-task :run/room :identity-origin :run/actor :test
              :run/trigger (random-uuid) :run/status :running
              :run/created-at now :run/started-at now :run/updated-at now}]
    (try
      (store/-store-room! st :identity-origin {:slug "identity-origin"})
      (store/-store-room! st :identity-other {:slug "identity-other"})
      (store/-store-run! st :identity-origin base)
      (let [other-chat (dh/q '[:find ?id . :where [?c :room/slug "identity-other"] [?c :chat/id ?id]] @conn)]
        (is (thrown? Exception
                     (dh/transact conn [[:db.fn/call @#'dhs/store-run-tx other-chat
                                         (assoc base :run/room :identity-other) now]])))
        (is (= base (store/-load-run st :identity-origin (:run/id base))))
        (is (nil? (store/-load-run st :identity-other (:run/id base)))))
      (finally (dh/release conn)))))

(deftest transcript-recovers-a-burst-without-a-live-reader
  (let [[conn st] (mem-store)
        id :burst-recovery
        open #(discourse/make-room {:id id :ctx (ctx/world) :store st})
        posts (mapv #(assoc (discourse/message :alice :bob (str %))
                            :ts 1700000000000) (range 65))
        ids (mapv :id posts)]
    (try
      (let [room (open)]
        (try
          (discourse/post-batch! room posts)
          (is (= ids (mapv :id (discourse/log room))))
          (is (= ids (mapv :id (discourse/messages room {:limit 100}))))
          (finally (discourse/close-room! room))))
      (let [room (open)]
        (try
          (discourse/post! room (last posts))
          (is (empty? (discourse/log room)) "a durable duplicate does not fire again")
          (is (= ids (mapv :id (spindel/value (messages/messages-signal room) 5000 []))))
          (finally (discourse/close-room! room))))
      (finally (dh/release conn)))))

(deftest message-page-from-a-single-value
  (let [[conn st] (mem-store)
        a (random-uuid) b (random-uuid) other (random-uuid)]
    (try
      (doseq [room [:first :other]]
        (store/-store-room! st room {:slug (name room) :title (name room)}))
      (doseq [[room id ts] [[:first a 200] [:first b 100] [:other other 300]]]
        (store/-store-message! st room {:id id :from :human :to :team :ts ts
                                        :content "original" :metadata {:mentions #{:var}}}))
      (let [db @conn
            row (fn [id] [(:db/id (dh/entity db [:message/id id])) id])
            old (into {} (map (juxt :id identity)) (store/-list-messages st :first {}))
            rows (mapv row [a b a])]
        (dh/transact conn [[:db/add (first (row a)) :message/content "edited"]])
        (is (= (mapv old [b a]) (dhs/list-messages-at db :first {})))
        (is (= [(old a)] (dhs/list-messages-at db :first {:limit 1})))
        (is (= [(old a)] (dhs/list-messages-at db :first {:since (java.util.Date. 100)})))
        (is (= [] (dhs/list-messages-at db :first {:message-ids []})))
        (is (nil? (dhs/list-messages-at db :missing {})))
        (is (= (mapv old [a b a]) (dhs/messages-at db :first rows)))
        (is (= "edited" (:content (first (dhs/messages-at @conn :first rows)))))
        (is (= [] (dhs/messages-at db :first [])))
        (doseq [invalid [[(row other)] [(row a) (row other)]
                         [[(first (row a)) b]] [[99999999 a]]]]
          (is (thrown? clojure.lang.ExceptionInfo (dhs/messages-at db :first invalid))))
        (is (thrown? clojure.lang.ExceptionInfo (dhs/messages-at db :missing rows))))
      (finally (dh/release conn)))))

(deftest listing-pins-before-selection-and-hydration
  (let [[conn st] (mem-store)
        id (random-uuid)
        reads (atom 0)]
    (try
      (store/-store-room! st :first {:slug "first" :title "First"})
      (store/-store-message! st :first {:id id :from :human :to :team :ts 200
                                        :content "original"})
      ;; Commit immediately after sampling the live value. A second deref
      ;; anywhere in the listing would now see a different revision.
      (let [changing (reify clojure.lang.IDeref
                       (deref [_]
                         (let [db @conn]
                           (when (= 1 (swap! reads inc))
                             (dh/transact conn [[:db/add [:message/id id] :message/content "edited"]]))
                           db)))
            page (store/-list-messages (assoc st :conn changing) :first {:message-ids [id]})]
        (is (= 1 @reads))
        (is (= ["original"] (mapv :content page)))
        (is (= ["edited"] (mapv :content (store/-list-messages st :first {})))))
      (finally (dh/release conn)))))
