(ns dvergr.resource.wallet-closure-test
  "A closable wallet closes through one protocol (design v4 §5): leases hold
   it open while work can still move value into or out of it, a close
   request stops new liability, the release of its last lease hands it to its
   ledger's close worker, and the ledger's seal is the authority. Every
   interleaving here is forced deterministically (redefs, latches); waits on
   the asynchronous seal are `await-closed!`."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [dvergr.agent.run :as run]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.chat.context :as chat]
            [dvergr.chat.schema :as chat-schema]
            [dvergr.discourse :as d]
            [dvergr.discourse.attention :as attention]
            [dvergr.discourse.llm :as llm]
            [dvergr.effects :as effects]
            [dvergr.jobs :as jobs]
            [dvergr.runtime.host-scope :as host-scope]
            [dvergr.model.api.openai :as openai]
            [dvergr.model.providers :as providers]
            [dvergr.model.chat :as model-chat]
            [dvergr.model.gateway :as gateway]
            [dvergr.resource :as resource]
            [dvergr.resource.dispatch :as dispatch]
            [dvergr.resource.ledger :as ledger]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.resource.lifecycle-support :as support]
            [dvergr.resource.recovery :as recovery]
            [dvergr.resource.seal :as seal]
            [dvergr.room.meter :as meter]
            [dvergr.room.ownership :as ownership]
            [dvergr.room.program :as program]
            [dvergr.room.speaker-support :as speaker]
            [dvergr.room.store :as room-store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.room.store.governance :as governance]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.test-support :as ts]
            [dvergr.tools :as tools]
            [kontor.governance :as kontor-governance]
            [kontor.resource.identity :as kontor]
            [kontor.resource]
            [org.replikativ.spindel.core :as spindel])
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
        (ts/mint! room {:id (random-uuid) :resources resources})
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

(deftest operation-payer-is-local-to-the-funded-invocation
  (let [[room conn] (ledger-room {usd 8M})
        attrs [:fixture/op :fixture/evidence]
        operation {:id (random-uuid) :digest (random-uuid) :resources {usd 2M}}
        calls (atom 0)
        escaped (atom nil)
        spend #(meter/once! attrs operation (fn [] (swap! calls inc)))
        execute (fn [grant f]
                  (program/execute!
                   {:source "(require '[room :as room] '[org.replikativ.spindel.core :as sp])
                             (sp/task (room/perform :evaluate nil))"
                    :grant {:room :fixture :actor :worker
                            :operations {:evaluate (assoc grant :invoke (fn [_] (f)))}}}
                   []))]
    (try
      (meter/install! conn attrs)
      (let [payer (start-run! room {usd 4M})
            successor (start-run! room {usd 4M})
            ticket (ownership/acquire! conn (random-uuid) (random-uuid) nil)
            grant {:control room :run payer :workflow-ticket ticket}
            next-grant (assoc grant :run successor)]
        (is (thrown? Exception (spend)))
        (is (thrown? Exception (execute {} spend)))
        (is (= :denied
               (execute grant
                        (fn []
                          (reset! escaped (bound-fn [] (spend)))
                          (deref (future (try (spend) (catch Exception _ :denied))) 5000 :timeout)))))
        (is (thrown? Exception (@escaped)))
        (doseq [[fields cost] [[attrs {:usd 2M}] [attrs {usd 2}] [attrs {usd 0M}]
                               [[:fixture/op :fixture/typo] {usd 2M}]]]
          (is (thrown-with-msg? Exception #"Invalid meter"
                                (execute grant #(meter/once! fields (assoc operation :resources cost)
                                                             (fn [] (swap! calls inc)))))))
        (is (= :pending (meter/outcome room attrs (:id operation))))
        (is (= {usd 4M} (resource/run-balance room payer)))
        (is (zero? @calls))
        (is (= 1 (execute grant spend)))
        (is (= payer (get-in (meter/confirmed room attrs operation) [:receipt :payer])))
        (is (= 1 (execute next-grant spend)))
        (is (= 1 @calls))
        (is (thrown-with-msg? Exception #"unconfirmed"
                              (meter/confirmed room attrs (assoc operation :resources {usd 1M}))))
        (is (thrown-with-msg? Exception #"conflict"
                              (meter/confirmed room attrs (assoc operation :digest (random-uuid)))))
        (is (= {usd 2M} (resource/run-balance room payer)))
        (is (= {usd 4M} (resource/run-balance room successor)))
        (let [lost (assoc operation :id (random-uuid))
              attempt #(meter/once! attrs lost
                                    (fn [] (swap! calls inc) (throw (ex-info "interrupted" {}))))]
          (is (thrown-with-msg? Exception #"interrupted" (execute grant attempt)))
          (is (= :uncertain (meter/outcome room attrs (:id lost))))
          (is (thrown-with-msg? Exception #"uncertain" (execute next-grant attempt)))
          (is (= 2 @calls))
          (is (= {usd 4M} (resource/run-balance room successor))))
        (ownership/release! conn ticket))
      (finally (close! room conn)))))

(defn- entry [room wallet]
  (get-in @@#'lifecycle/ledgers [(lifecycle/ledger-of room) :entries wallet]))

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

(defn- speaker-steer! [room trigger scenario cancelled?]
  (let [switch? (#{:switch :switch-limit} scenario)
        message (if switch?
                  (assoc (d/message :human :speaker "switch")
                         :type :directive/switch-model :payload {:model "replacement"})
                  (d/reply :human :speaker "use the correction" trigger))
        ready? (fn []
                 (some #(and (= (:id message) (:attention/message-id %))
                             (= :ready (:attention/status %)))
                       (room-store/-list-attention (:store room) (:id room) {:participant :speaker})))
        deadline (+ (System/currentTimeMillis) 10000)]
    (d/post! room message)
    (loop []
      (cond
        (cancelled?) (throw (java.util.concurrent.CancellationException. "Steered"))
        (and (#{:include :feedback :correct-and-pause} scenario) (ready?)) nil
        (> (System/currentTimeMillis) deadline) (throw (ex-info "Steering was not observed" {}))
        :else (do (Thread/sleep 5) (recur))))))

(defn- run-speaker! [driver scenario expected-status expected-count]
  (let [units (if (= :empty scenario) 1M 3M)
        [room conn] (ledger-room {dispatch 4M})
        trigger (d/message :human :speaker "verify")
        finished (promise)
        entered (promise)
        interrupted (promise)
        release (promise)
        calls (atom [])
        perform! effects/perform!
        source (case scenario
                 :feedback
                 "(require '[org.replikativ.spindel.core :as sp] '[room :as room])
                  (sp/task (let [[id tail] (sp/await inbox)
                                 [trigger rest-messages] (sp/await messages)]
                             (room/perform :exchange [id 0])
                             (room/perform :request [id 1])
                             (sp/await tail)
                             (let [[correction _] (sp/await rest-messages)]
                               (when (= (:id trigger) (:in-reply-to correction))
                                 (room/send :supervisor (:content correction)))
                               :paused)))"
                 :bypass
                 "(require '[org.replikativ.spindel.core :as sp] '[room :as room])
                  (sp/task (sp/await inbox) (room/send :supervisor \"unconfirmed\") :paused)"
                 :notify
                 "(require '[org.replikativ.spindel.core :as sp] '[room :as room])
                  (sp/task (let [[id _] (sp/await inbox) [trigger _] (sp/await messages)]
                             (when (and (= id (:id trigger)) (= :human (:from trigger))
                                        (nil? (:metadata trigger)))
                               (room/send :supervisor (:content trigger)))
                             :paused))"
                 (:forged :repeat :pause-after-tool :skip-request :wrong-request)
                 (str "(require '[org.replikativ.spindel.core :as sp] '[room :as room])
                       (sp/task (let [[id _] (sp/await inbox)]
                         (room/perform :exchange [id 0]) "
                      (case scenario
                        :repeat "(room/perform :exchange [id 0])"
                        :skip-request "(room/perform :exchange [id 1])"
                        :wrong-request "(room/perform :request [id 2])"
                        :forged ":complete"
                        :pause-after-tool ":paused") "))")
                 (slurp (io/resource "dvergr/room/examples/speaker.sci")))
        context (promise)
        requests (atom [])
        sessions (atom 0)
        reply d/reply
        samples (atom [])
        turns (atom [])
        mode (case scenario
               :pause :pause
               :late-budget (fn [ctx] (swap! (:budget-signal ctx) assoc :total 0) :advance)
               :correct-and-pause
               (fn [ctx]
                 (let [corrections (count (filter #(re-find #"use the correction" (str (:message/content %)))
                                                  (chat/get-messages ctx)))]
                   (swap! samples conj corrections)
                   (if (pos? corrections) :pause :advance)))
               :advance)
        drive (speaker/funded-turn room (when (= driver :sci) source) mode
                                   {dispatch units} (if (#{:limit :switch-limit} scenario) 1 4)
                                   (case scenario
                                     (:feedback :notify) {:routes {:supervisor :manager}}
                                     :bypass {:routes {:supervisor :human}}
                                     nil))
        request! (fn [_]
                   (let [id (:run-id resource/*model-scope*)]
                     (swap! calls conj id)
                     (when (= scenario :cancel)
                       (deliver entered id)
                       (loop []
                         (when (= :interrupted
                                  (try (deref release 30000 nil)
                                       (catch InterruptedException _
                                         (deliver interrupted true)
                                         :interrupted)))
                           (recur))))
                     {:status 200}))]
    (try
      (run/watch-runs! (:id trigger)
                       (fn [{:keys [type run]}]
                         (when (and (= :run/finished type) (= (:id trigger) (:run/trigger run)))
                           (deliver finished run))))
      (with-redefs [effects/perform! (fn [boundary effect invoke]
                                       (if (and (= scenario :substitute) (= :model/call (:effect effect)))
                                         :complete
                                         (perform! boundary effect invoke)))
                    d/reply (fn [from to & args]
                              (when (and (= :post-failure scenario) (= :speaker from) (= :human to))
                                (throw (ex-info "Reply emission refused" {})))
                              (apply reply from to args))
                    chat-agent/messages->api-format (fn [messages _ _] messages)
                    tools/execute (fn [& _] {:type :success :content "verified"})
                    model-chat/chat
                    (fn [messages {:keys [model cancel?]}]
                      (when-not host-scope/*watch*
                        (throw (ex-info "Missing provider stall watch" {})))
                      (swap! requests conj {:model model :messages messages})
                      (binding [gateway/*request-fn* request!] (gateway/request! request))
                      (when (and (= 1 (count @calls)) (#{:include :feedback :correct-and-pause :restart :switch :switch-limit} scenario))
                        (speaker-steer! room trigger scenario cancel?))
                      (if (and (= 1 (count @calls)) (not (#{:silent :cancel} scenario)))
                        {:content "intermediate" :usage {} :stop-reason :tool-use
                         :tool-calls [{:id "fixture-1" :name "fixture" :input {}}]}
                        {:content (if (= scenario :silent) "[SKIP]" "answer")
                         :usage {:input-tokens 7 :output-tokens 2} :stop-reason :stop :tool-calls []}))]
        (spindel/with-world (:ctx room)
          (d/join room (llm/llm-agent {:id :speaker :spec {:provider :test :model "stub"}
                                       :tools #{} :compaction {:auto? false}
                                       :attention-policy (if (#{:include :feedback :correct-and-pause} scenario)
                                                           (fn [_] (attention/decision
                                                                    {:memory :include :control :continue
                                                                     :at :next-safe-boundary :reason :test/correct}))
                                                           llm/default-attention-policy)
                                       :open-turn! (fn [opts]
                                                     (swap! sessions inc)
                                                     (deliver context (:chat-ctx opts))
                                                     (let [session (drive opts)
                                                           key (if (= driver :sci) :program! :exchange!)]
                                                       (update session key
                                                               (fn [step!]
                                                                 (fn [options]
                                                                   (swap! turns conj (:turn-number options))
                                                                   (step! options))))))})))
        (d/post! room trigger)
        (when (= scenario :cancel)
          (try
            (let [id (deref entered 30000 nil)]
              (is (uuid? id))
              (when id
                (run/cancel-run! id)
                (is (true? (deref interrupted 10000 false)))
                (is (= :running (:run/status (run/run room id))))
                (is (= {dispatch 2M} (resource/run-balance room id)))
                (is (not (realized? finished)))))
            (finally (deliver release true))))
        (let [record (deref finished 30000 nil)
              id (:run/id record)
              replies (filter #(and (= :speaker (:from %)) (not= :_activity (:to %))) (d/messages room))]
          (is (= expected-status (:run/status record)) (str (:run/error record)))
          (is (= 1 (count (run/runs room))))
          (when (#{:cancel :success :silent :post-failure} scenario)
            (is (= {:input-tokens 7 :output-tokens 2}
                   (some-> (deref context 0 nil) chat/get-budget :by-type
                           (select-keys [:input-tokens :output-tokens])))
                "A late answer still records usage in the listener world"))
          (is (= 1 @sessions))
          (is (= (vec (repeat expected-count id)) @calls))
          (when (#{:include :restart :correct-and-pause} scenario)
            (if (= :correct-and-pause scenario)
              (is (= [0 1] @samples))
              (is (= 1 (count (filter #(re-find #"use the correction" (str (:message/content %)))
                                      (:messages (second @requests)))))))
            (is (= 1 (count (filter #(and (= :applied (:attention/status %))
                                          (not= (:id trigger) (:attention/message-id %)))
                                    (room-store/-list-attention (:store room) (:id room)
                                                                {:participant :speaker}))))))
          (when (= :switch scenario)
            (is (= ["stub" "replacement"] (mapv :model @requests))))
          (is (= {dispatch (- 4M expected-count)} (resource/balance room)))
          (when id
            (is (sealed? room id))
            (is (= {} (resource/run-balance room id))))
          (is (empty? (stranded room)))
          (case scenario
            (:feedback :notify)
            (is (= [[:manager (if (= :feedback scenario) "use the correction" "verify") id (:id trigger)]]
                   (mapv (juxt :to :content #(get-in % [:metadata :run-id]) :in-reply-to) replies)))
            (:success :include :restart :switch)
            (is (= [["answer" id (:id trigger)]]
                   (mapv (juxt :content #(get-in % [:metadata :run-id]) :in-reply-to) replies)))
            (is (empty? replies)))
          (when (= expected-status :waiting)
            (is (= (if (= scenario :late-budget) :budget-exhausted :speaker-paused) (:run/reason record))))
          (case scenario
            :silent (is (= :silent (:run/reason record)))
            :post-failure (is (= :reply-emission-failed (:run/reason record)))
            (:limit :switch-limit) (is (re-find #"Speaker step limit" (str (:run/error record))))
            (:forged :substitute) (is (re-find #"Unconfirmed speaker result" (str (:run/error record))))
            (:repeat :skip-request) (is (re-find #"Unadmitted speaker step" (str (:run/error record))))
            :wrong-request (is (re-find #"Unadmitted speaker request" (str (:run/error record))))
            nil)
          {:status (:run/status record) :reason (:run/reason record)
           :models (mapv :model @requests)
           :messages (mapv (fn [m] [(:to m) (:content m)
                                    (= id (get-in m [:metadata :run-id]))])
                           (filter #(= :speaker (:from %)) (d/messages room)))
           :usage (some-> (deref context 0 nil) chat/get-budget :by-type)
           :debits (consumed room)
           :turns @turns}))
      (finally
        (deliver release true)
        (run/unwatch-runs! (:id trigger))
        (close! room conn)))))

(defn- exercise-speaker! [scenario status calls]
  (run-speaker! :sci scenario status calls))

(deftest speaker-can-send-without-buying-an-exchange
  (exercise-speaker! :notify :waiting 0)
  (exercise-speaker! :feedback :waiting 1)
  (exercise-speaker! :bypass :failed 0))

(deftest speaker-program-matches-native-delivery-and-charges
  ;; Separate rooms, grants and Runs. Compare observations, never replay a
  ;; second driver against a live obligation.
  (doseq [[scenario status n] [[:success :completed 2] [:silent :completed 1]
                               [:include :completed 2] [:switch :completed 2]
                               [:post-failure :failed 2]]]
    (testing (name scenario)
      (is (= (run-speaker! :native scenario status n)
             (run-speaker! :sci scenario status n))))))

(defn- paid-stream [text final?]
  (let [sse (str "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"" text "\"}}]}\n\n"
                 "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                 (when final?
                   (str "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":10,"
                        "\"prompt_tokens_details\":{\"cached_tokens\":50}}}\n\n"))
                 "data: [DONE]\n\n")]
    {:status 200 :body (java.io.ByteArrayInputStream. (.getBytes sse "UTF-8"))}))

(defn- paid-speaker! [scenario n reported uncertain? answer?]
  (let [model "gpt-5.6-luna"
        [room conn] (ledger-room {dispatch 4M usd 20000000M})
        trigger (d/message :human :speaker "verify")
        finished (promise)
        entered (promise)
        release (promise)
        context (promise)
        calls (atom [])
        chat! model-chat/chat
        drive (speaker/funded-turn room (slurp (io/resource "dvergr/room/examples/speaker.sci"))
                                   :advance {dispatch (case scenario :one 1M :retry 3M 2M) usd 10000000M} 1)
        request! (fn [_]
                   (let [id (:run-id resource/*model-scope*)
                         summary? (< (count @calls) (if (= scenario :retry) 2 1))]
                     (swap! calls conj [id (get (resource/run-balance room id) usd)])
                     (when (and (#{:retry :retry-refused} scenario) (= 1 (count @calls)))
                       (throw (IOException. "Lost first attempt")))
                     (when (= scenario :cancel)
                       (deliver entered id)
                       (deref release 30000 nil)
                       (throw (java.util.concurrent.CancellationException. "Summary interrupted")))
                     (when (and summary? (= scenario :lost))
                       (throw (ex-info "Lost summary after dispatch" {})))
                     (if (#{:refused :retry-refused} scenario)
                       {:status 400 :body (java.io.ByteArrayInputStream. (.getBytes "{}" "UTF-8"))}
                       (paid-stream (if summary? "summary" "answer")
                                    (or (not summary?) (not= scenario :missing))))))]
    (try
      (run/watch-runs! (:id trigger)
                       (fn [{:keys [type run]}]
                         (when (and (= :run/finished type) (= (:id trigger) (:run/trigger run)))
                           (deliver finished run))))
      (with-redefs [providers/get-provider! (constantly (openai/create {:api-key "test" :base-url "https://model.test"}))
                    providers/ensure-initialized! (constantly nil)
                    chat-agent/turn-window (constantly 4096)
                    model-chat/chat (fn [messages opts]
                                      (when-not (fn? (:cancel? opts))
                                        (throw (ex-info "Missing cancellation control" {})))
                                      (binding [gateway/*request-fn* request!] (chat! messages opts)))]
        (spindel/with-world (:ctx room)
          (d/join room (llm/llm-agent
                        {:id :speaker :spec {:provider :openai :model model}
                         :tools #{} :compaction {:auto? true :model model}
                         :open-turn! (fn [{ctx :chat-ctx :as session}]
                                       (deliver context ctx)
                                       (doseq [n [10000 1 1]]
                                         (chat/add-message! ctx {:role :user :content "history" :tokens n}))
                                       (drive session))})))
        (d/post! room trigger)
        (when (= scenario :cancel)
          (let [id (deref entered 30000 nil)]
            (is (uuid? id))
            (when id (run/cancel-run! id))
            (deliver release true)))
        (let [record (deref finished 30000 nil)
              id (:run/id record)
              budget (some-> (deref context 0 nil) chat/get-budget)
              ;; Luna fixture rates in microdollars. 50 uncached + 50 cached + 10 output.
              price (+ 10M 1M 12M)
              held (when (seq @calls) (- 10000000M (second (first @calls))))
              known (* price reported)
              cost (when held (+ known (if uncertain? held 0M)))]
          (is (= (cond answer? :completed (= :cancel scenario) :cancelled :else :failed) (:run/status record)) (str (:run/error record)))
          (is (= (vec (repeat n id)) (mapv first @calls)))
          (is (and held (> held price)))
          (is (= {dispatch (bigdec n) usd cost} (merge {usd 0M} (consumed room))))
          (when cost (is (= {dispatch (- 4M n) usd (- 20000000M cost)} (resource/balance room))))
          (is (= known (bigdec (:used budget))))
          (is (= (if uncertain? #{:input-tokens :output-tokens} #{}) (set (:unreported-types budget))))
          (when (= scenario :paid)
            (is (= {:input-tokens 100 :cache-read-tokens 100 :output-tokens 20}
                   (select-keys (:by-type budget) [:input-tokens :cache-read-tokens :output-tokens]))))
          (is (= (if answer? ["answer"] [])
                 (mapv :content (filter #(and (= :speaker (:from %)) (= :human (:to %))) (d/messages room)))))
          (when id (is (sealed? room id)))
          (is (empty? (stranded room)))))
      (finally
        (deliver release true)
        (run/unwatch-runs! (:id trigger))
        (close! room conn)))))

(deftest paid-speaker-settles-summary-and-answer
  (doseq [[scenario calls reported uncertain? answer?]
          [[:paid 2 2 false true]
           [:one 1 1 false false]
           [:lost 1 0 true false]
           [:cancel 1 0 true false]
           [:missing 2 1 true true]
           [:retry 3 2 true true]
           [:refused 1 0 false false]
           [:retry-refused 2 0 true false]]]
    (testing (name scenario) (paid-speaker! scenario calls reported uncertain? answer?))))

(deftest funded-speaker-publishes-only-confirmed-exchanges
  (doseq [[scenario status n] [[:success :completed 2] [:silent :completed 1]
                               [:pause :waiting 0] [:pause-after-tool :waiting 1]
                               [:forged :failed 1] [:repeat :failed 1]
                               [:substitute :failed 0] [:late-budget :waiting 0] [:skip-request :failed 1] [:wrong-request :failed 1]
                               [:empty :failed 1] [:limit :failed 1]
                               [:post-failure :failed 2] [:cancel :cancelled 1]]]
    (testing (name scenario) (exercise-speaker! scenario status n))))

(deftest funded-speaker-steers-between-exchanges
  (testing "apply the correction before the SCI checkpoint can choose another exchange"
    (exercise-speaker! :correct-and-pause :waiting 1))
  (doseq [scenario [:include :restart :switch :switch-limit]]
    (testing (name scenario)
      (if (= :switch-limit scenario)
        (exercise-speaker! scenario :failed 1)
        (exercise-speaker! scenario :completed 2)))))

(deftest funded-speaker-queues-and-reopens-with-fresh-authority
  (let [[room conn] (ledger-room {dispatch 5M})
        source (slurp (io/resource "dvergr/room/examples/speaker.sci"))
        messages (mapv #(d/message :human :speaker %) ["first" "queued" "reopened"])
        finished (zipmap (map :id messages) (repeatedly 3 promise))
        seen (atom [])
        join! (fn [r]
                (spindel/with-world (:ctx r)
                  (d/join r (llm/llm-agent {:id :speaker :spec {:provider :test :model "stub"}
                                            :tools #{} :compaction {:auto? false}
                                            :open-turn! (speaker/funded-turn r source :advance {dispatch 2M} 3)}))))
        await-run (fn [msg] (deref (get finished (:id msg)) 30000 nil))
        key (random-uuid)]
    (try
      (run/watch-runs! key (fn [{:keys [type run]}]
                             (when (= type :run/finished)
                               (when-let [p (get finished (:run/trigger run))] (deliver p run)))))
      (with-redefs [chat-agent/messages->api-format (fn [history _ _] history)
                    model-chat/chat
                    (fn [history _]
                      (binding [gateway/*request-fn* (constantly {:status 200})]
                        (gateway/request! request))
                      (let [n (count (swap! seen conj [(:run-id resource/*model-scope*)
                                                       (mapv :message/content history)]))]
                        (when (= n 1) (d/post! room (second messages)))
                        {:content (str "answered-" n) :usage {} :stop-reason :stop :tool-calls []}))]
        (join! room)
        (d/post! room (first messages))
        (doseq [msg (take 2 messages)]
          (is (= :completed (:run/status (await-run msg)))))
        (is (= {dispatch 3M} (resource/balance room)))
        (d/close-room! room)
        (support/restart!)
        (let [reopened (d/make-room {:id (:id room) :ctx (rctx/world) :store (datahike-store/make conn)})]
          (try
            (join! reopened)
            (is (= {dispatch 3M} (resource/balance reopened)))
            (d/post! reopened (last messages))
            (is (= :completed (:run/status (await-run (last messages)))))
            (let [ids (mapv (comp :run/id await-run) messages)
                  history (second (last @seen))]
              (is (= 3 (count (set ids))))
              (is (= ids (mapv first @seen)))
              (is (= 3 (count (run/runs reopened))))
              (is (= {dispatch 2M} (resource/balance reopened)))
              (is (empty? (stranded reopened)))
              (doseq [text ["first" "queued" "answered-1" "answered-2" "reopened"]]
                (is (= 1 (count (filter #(str/includes? (str %) text) history))) text)))
            (finally (d/close-room! reopened)))))
      (finally
        (run/unwatch-runs! key)
        (close! room conn)))))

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
  (let [seal! room-store/-seal-wallet!
        attempts (atom 0)
        failed (promise)]
    (with-redefs-fn {#'room-store/-seal-wallet!
                     (fn [s spec]
                       (if (<= (swap! attempts inc) n)
                         (do (deliver failed true)
                             (throw (IOException. "store unavailable")))
                         (seal! s spec)))}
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
        (is (= :complete (dispatch/reconcile-dispatch-owner! owner room run-id)))
        (is (sealed? room run-id))
        (is (= {} (stranded room)))
        (is (= {usd 98800M dispatch 1M} (resource/balance room))))
      (finally (close! room conn)))))

(deftest a-replayed-allocation-finds-its-custody-or-its-seal
  (let [[room conn] (ledger-room {usd 1000M})]
    (try
      (let [run-id (start-run! room {usd 1000M})
            custody (entry room run-id)]
        (testing "a replay while the wallet is in custody keeps that custody"
          (is (= :duplicate (get-in (resource/allocate-run! room run-id nil {usd 1000M}) [:receipt :status])))
          (is (identical? (:gen custody) (:gen (entry room run-id)))))
        (let [holder (lifecycle/acquire-lease! room run-id :dispatch :test)]
          (lifecycle/close-wallet! room run-id)
          (is (= ::lifecycle/wallet-closing (error-type #(start-run! room {usd 100M} run-id)))
              "no child is funded from it while it closes")
          (lifecycle/release-lease! holder))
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
            holder (lifecycle/acquire-lease! room parent :dispatch :test)]
        (lifecycle/close-wallet! room parent)
        (is (= ::lifecycle/wallet-closing (error-type #(start-run! room {usd 400M} parent))))
        (lifecycle/release-lease! holder)
        (is (sealed? room parent))
        (is (= {usd 1000M} (resource/balance room))))
      (finally (close! room conn)))))

;; ---------------------------------------------------------------------------
;; A restart after each committed leg: the ledger, not process state, closes

(defn- restart-and-close!
  "Drop this process's closure custody (a restart): the ledger's next
   admission recovers it, sealing `wallet`."
  [room wallet]
  (support/restart!)
  (recovery/ensure-ledger-recovered! room)
  (sealed? room wallet))

(defn- with-release-fault [room f]
  (let [st (:store room)
        wrapped (reify room-store/PResourceStore
                  (-open-resource-wallet! [_ spec] (room-store/-open-resource-wallet! st spec))
                  (-install-resource-unit! [_ spec] (room-store/-install-resource-unit! st spec))
                  (-allocate-resource-wallet! [_ wallet transfer] (room-store/-allocate-resource-wallet! st wallet transfer))
                  (-resource-balance [_ account] (room-store/-resource-balance st account))
                  (-resource-receipt [_ id] (room-store/-resource-receipt st id))
                  (-mark! [_ id] (room-store/-mark! st id))
                  (-marked? [_ id] (room-store/-marked? st id))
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
                  (support/restart!))))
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
              holder (lifecycle/acquire-lease! room w :dispatch :holder)
              entered (promise) go (promise)]
          (with-redefs-fn {#'lifecycle/lease-granted? (pause-first @#'lifecycle/lease-granted? entered go)}
            (fn []
              (let [racer (future (try (lifecycle/acquire-lease! room w :dispatch :racer) (catch Throwable t t)))]
                (is (deref entered 10000 false))
                (lifecycle/close-wallet! room w)
                (deliver go true)
                (is (= ::lifecycle/wallet-closing (:type (ex-data (deref racer 10000 nil))))))))
          (is (= #{:holder} (set (map :subject (vals (:leases (entry room w)))))) "no lease after the close")
          (lifecycle/release-lease! holder)
          (is (sealed? room w))))
      (testing "the acquire commits while the close is in its swap: the lease holds the close"
        (let [w (start-run! room {usd 100M})
              entered (promise) go (promise)
              lease (atom nil)]
          (with-redefs-fn {#'lifecycle/close-entry (pause-first @#'lifecycle/close-entry entered go)}
            (fn []
              (let [closer (future (lifecycle/close-wallet! room w) :closed)]
                (is (deref entered 10000 false))
                (reset! lease (lifecycle/acquire-lease! room w :dispatch :racer))
                (deliver go true)
                (is (= :closed (deref closer 10000 nil))))))
          (is (some? @lease))
          (is (= :closing (lifecycle/closure-state w)))
          (lifecycle/release-lease! @lease)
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

(deftest a-historical-allocation-is-sealed-at-admission-and-replays-as-a-duplicate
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
        ;; the process that wrote it is gone: the ledger's next admission
        (support/restart!)
        (recovery/ensure-ledger-recovered! room)
        (is (= root (:refund-to (room-store/-wallet-seal (:store room) id)))
            "it is sealed to the admitting Room's root")
        (is (= :duplicate (get-in (resource/allocate-run! room id nil {usd 300M}) [:receipt :status])))
        (is (nil? (lifecycle/closure-state id)) "a sealed wallet takes no custody")
        (is (= {usd 1000M} (resource/balance room))))
      (finally (close! room conn)))))

(deftest an-unknown-funding-keeps-its-custody-until-the-ledger-answers
  ;; only a definitive rejection is an outcome: an interrupt, or any other
  ;; failure (a typed one too), leaves the funding to its resolver
  (doseq [[case error] [["an interrupt" (InterruptedException. "the caller was cancelled")]
                        ["a typed failure that is no rejection"
                         (ex-info "The writer is unavailable" {:type :datahike/writer-unavailable})]]]
    (testing case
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
                              ;; submitted: the writer commits it later, while
                              ;; the caller fails without knowing
                              (do (future (deref committed 10000 nil)
                                          (room-store/-allocate-resource-wallet! st wallet transfer))
                                  (throw error))
                              (do (deref committed 10000 nil)
                                  (room-store/-allocate-resource-wallet! st wallet transfer))))
                          (-resource-balance [_ account] (room-store/-resource-balance st account))
                          (-resource-receipt [_ id] (room-store/-resource-receipt st id))
                          (-mark! [_ id] (room-store/-mark! st id))
                          (-marked? [_ id] (room-store/-marked? st id))
                          (-transfer-resources! [_ command] (room-store/-transfer-resources! st command)))]
            (with-redefs-fn {(ns-resolve 'dvergr.resource 'resource-store!) (constantly wrapped)}
              #(is (identical? error (try (resource/allocate-run! room id nil {usd 300M}) nil
                                          (catch Throwable t t)))))
            (lifecycle/close-wallet! room id)
            (is (= :closing (lifecycle/closure-state id)) "the funding's outcome is unknown: its lease holds")
            (is (= {:state :pending} (lifecycle/await-closed! room id 50)))
            (deliver committed true)
            (is (sealed? room id) "sealed once the ledger answered, not :absent")
            (is (= {} (stranded room)))
            (is (= {usd 1000M} (resource/balance room)) "the committed grant came back"))
          (finally (close! room conn)))))))

(deftest a-definitive-rejection-ends-the-funding
  ;; every validation Kontor or the ledger's writer refuses a command with:
  ;; it did not commit, so its lease goes and nothing replays it
  (doseq [type [:kontor.resource/insufficient :kontor.resource/invalid-transfer
                :kontor.resource/idempotency-conflict :kontor.resource/immutable-history
                :kontor.resource/unreceipted-posting :kontor.resource/invalid-vector
                :kontor.resource/invalid-unit :kontor.resource/invalid-account
                :kontor.resource/account-not-found :kontor.resource/owner-not-found
                :room-store/terminal-run-resource-allocation
                :room-store/invalid-run-resource-allocation
                :dvergr.resource.seal/violation :dvergr.resource.ledger/invalid-purpose
                :dvergr.resource.ledger/purpose-conflict :dvergr.resource.ledger/refund-to-conflict]]
    (testing type
      (let [[room conn] (ledger-room {usd 1000M})]
        (try
          (let [id (durable-run! room)
                st (:store room)
                attempts (atom 0)
                wrapped (reify
                          room-store/PRoomStore
                          (-load-run [_ room-id run-id] (room-store/-load-run st room-id run-id))
                          room-store/PResourceStore
                          (-open-resource-wallet! [_ spec] (room-store/-open-resource-wallet! st spec))
                          (-install-resource-unit! [_ spec] (room-store/-install-resource-unit! st spec))
                          (-allocate-resource-wallet! [_ _ _]
                            (swap! attempts inc)
                            (throw (ex-info "Refused by the ledger" {:type type})))
                          (-resource-balance [_ account] (room-store/-resource-balance st account))
                          (-resource-receipt [_ id] (room-store/-resource-receipt st id))
                          (-mark! [_ id] (room-store/-mark! st id))
                          (-marked? [_ id] (room-store/-marked? st id))
                          (-transfer-resources! [_ command] (room-store/-transfer-resources! st command)))]
            (with-redefs-fn {(ns-resolve 'dvergr.resource 'resource-store!) (constantly wrapped)}
              (fn []
                (is (= type (error-type #(resource/allocate-run! room id nil {usd 300M}))))
                (lifecycle/close-wallet! room id)
                (is (= {:state :absent} (lifecycle/await-closed! room id 10000))
                    "no funding lease holds the close")
                (is (= 1 @attempts) "the refused command is not replayed")))
            (is (= {usd 1000M} (resource/balance room))))
          (finally (close! room conn)))))))

(deftest a-timed-out-wait-leaves-nothing-behind
  (let [[room conn] (ledger-room {usd 1000M})]
    (try
      (let [w (start-run! room {usd 100M})
            holder (lifecycle/acquire-lease! room w :dispatch :holder)]
        (lifecycle/close-wallet! room w)
        (dotimes [_ 3] (is (= {:state :pending} (lifecycle/await-closed! room w 10))))
        (is (empty? (:waiters (entry room w))))
        (lifecycle/release-lease! holder)
        (is (sealed? room w)))
      (finally (close! room conn)))))

(deftest a-shutdown-keeps-the-stores-while-a-ledger-writer-is-live
  (let [[room conn] (ledger-room {usd 1000M})
        ledger (lifecycle/ledger-of room)]
    (try
      (let [held (start-run! room {usd 100M})
            holder (lifecycle/acquire-lease! room held :scope :holder)]
        (lifecycle/close-wallet! room held)
        (is (= {ledger {:live-writers [held]}} (lifecycle/drain! [ledger] 50))
            "a wallet with a live writer: nothing is stopped or forgotten")
        (is (= :closing (lifecycle/closure-state held)))
        (is (contains? (lifecycle/stopping-ledgers) ledger))
        (lifecycle/release-lease! holder)
        (is (sealed? room held) "its close went on while the ledger stops")
        (is (nil? (lifecycle/drain! [ledger] 50)) "a later drain stops it"))
      (finally (close! room conn)))))

(deftest a-shutdown-stops-the-workers-before-the-stores-go
  (let [[room conn] (ledger-room {usd 1000M})
        ledger (lifecycle/ledger-of room)]
    (try
      (let [failing (start-run! room {usd 100M})]
        (with-seal-faults
          1000000
          (fn [_ failed]
            (lifecycle/close-wallet! room failing)
            (is (deref failed 10000 false))
            (let [worker (get-in @@#'lifecycle/ledgers [ledger :worker :thread])]
              (is (nil? (lifecycle/drain! [ledger] 50))
                  "no live writer: the ledger stops, what is left is the next start's")
              (is (not (.isAlive ^Thread worker)) "the worker was joined: nothing retries")
              (is (nil? (lifecycle/closure-state failing)))
              (is (nil? (get @@#'lifecycle/ledgers ledger))))))
        (is (nil? (room-store/-wallet-seal (:store room) failing)))
        (testing "the next start's recovery seals it"
          (recovery/ensure-ledger-recovered! room)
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
                  (-mark! [_ id] (room-store/-mark! st id))
                  (-marked? [_ id] (room-store/-marked? st id))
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
            holder (lifecycle/acquire-lease! room w :dispatch :holder)
            entered (promise) go (promise)]
        (lifecycle/close-wallet! room w)
        (with-paused-consume room entered go
          (fn []
            (let [charge (future (binding [resource/*spend-wallet*
                                           (resource/spending (resource/spend-wallet room w) [:test :late])]
                                   (resource/charge-spend! 300M)))]
              (is (deref entered 10000 false) "a charge for usage already incurred is taken while closing")
              (lifecycle/release-lease! holder)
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
                holder (lifecycle/acquire-lease! room v :dispatch :holder)
                ran (atom false)]
            (lifecycle/close-wallet! room v)
            (is (= ::lifecycle/wallet-closing
                   (error-type #(resource/with-spend-scope (resource/spending (resource/spend-wallet room v) [:o])
                                  (reset! ran true)))))
            (is (false? @ran))
            (lifecycle/release-lease! holder)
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
          (let [holder (lifecycle/acquire-lease! room w :dispatch :holder)]
            (lifecycle/close-wallet! room w)
            (is (= ::lifecycle/wallet-closing (error-type #(dispatch/admit-model-dispatch!)))
                "a closing payer admits no new egress")
            (lifecycle/release-lease! holder))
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
        ;; the restart: no custody of anything
        (support/restart!)
        (with-redefs-fn {#'seal/recover! (let [recover seal/recover!]
                                           (fn [c opts]
                                             (recover c (assoc opts :log-plan! #(reset! plan %)))))}
          #(recovery/ensure-ledger-recovered! room))
        (is (= {:reservations-forfeited 1 :forfeited {usd 2000M}
                :root-holds-consumed 1 :consumed {usd 300M}
                :wallets-sealed 3 :returned {usd 8700M dispatch 1M}
                :durable-kept 0}
               @plan)
            "the plan, logged before anything was written (returns as sampled then)")
        (is (every? #(some? (room-store/-wallet-seal (:store room) %)) [parent child historical]))
        (is (= root (:refund-to (room-store/-wallet-seal (:store room) historical)))
            "a historical wallet refunds to its Room root")
        (is (= {} (stranded room)) "nothing but the root keeps a balance")
        (testing "it runs once per ledger per process"
          (let [n (transfers room)]
            (recovery/ensure-ledger-recovered! room)
            (is (= n (transfers room)))))
        (testing "the recovered ledger admits work"
          (let [live (start-run! room {usd 1000M})]
            (is (= :open (lifecycle/closure-state live)))
            (lifecycle/close-wallet! room live)
            (is (sealed? room live))))
        (is (= {usd (- 100000M 2000M 300M) dispatch 3M} (resource/balance room))
            "the root got back all but the forfeit, the hold and one admission"))
      (finally (close! room conn)))))

(deftest a-ledger-recovers-once-even-when-first-admissions-race
  (let [[room conn] (ledger-room {usd 1000M})]
    (try
      (support/restart!)
      (let [calls (atom 0)
            gates (atom nil)
            gate! #(reset! gates {:entered (promise) :go (promise)})
            fail? (atom true)
            recover seal/recover!]
        (with-redefs-fn {#'seal/recover! (fn [c opts]
                                           (swap! calls inc)
                                           (let [{:keys [entered go]} @gates]
                                             (deliver entered true)
                                             (deref go 10000 nil))
                                           (if (compare-and-set! fail? true false)
                                             (throw (IOException. "store unavailable"))
                                             (recover c opts)))}
          (fn []
            (testing "a failed recovery is not marked done: the next admission tries again"
              (let [{:keys [entered go]} (gate!)
                    a (future (error-type #(recovery/ensure-ledger-recovered! room)))]
                (is (deref entered 10000 false))
                (deliver go true)
                (is (= ::recovery/recovery-failed (deref a 10000 nil)))
                (is (= 1 @calls))))
            (testing "a second first admission waits for the one recovery in flight"
              (let [{:keys [entered go]} (gate!)
                    a (future (recovery/ensure-ledger-recovered! room) :ok)
                    _ (is (deref entered 10000 false) "the first admission recovers")
                    b (future (recovery/ensure-ledger-recovered! room) :ok)]
                (is (= ::pending (deref b 200 ::pending)) "the second waits for the barrier")
                (deliver go true)
                (is (= [:ok :ok] [(deref a 10000 nil) (deref b 10000 nil)]))
                (is (= 2 @calls) "one more recovery, not two")))
            (recovery/ensure-ledger-recovered! room)
            (is (= 2 @calls) "done once: not again"))))
      (testing "never on a fork's branch"
        (is (= ::seal/fork-branch
               (error-type #(seal/recover! (atom {:config {:branch :fork-1}}) {})))))
      (finally (close! room conn)))))

(deftest a-shutdown-drains-only-the-ledgers-it-releases
  ;; the drain waits for the selected ledger's closes, and another ledger of
  ;; the process (a Room this stop does not release) is not its
  (let [[room conn] (ledger-room {usd 1000M})
        [other other-conn] (ledger-room {usd 1000M})
        ledger (lifecycle/ledger-of room)]
    (try
      (let [w (start-run! room {usd 100M})
            live (start-run! other {usd 100M})
            entered (promise) go (promise)]
        (with-redefs-fn {#'room-store/-seal-wallet! (pause-first room-store/-seal-wallet! entered go)}
          (fn []
            (lifecycle/close-wallet! room w)
            (is (deref entered 10000 false) "its seal is in flight")
            (let [release (future (loop [] (if (contains? (lifecycle/stopping-ledgers) ledger)
                                             (do (deliver go true) true)
                                             (do (Thread/sleep 5) (recur)))))]
              (is (nil? (lifecycle/drain! [ledger] 10000)) "the drain waited for it and stopped")
              (is (true? (deref release 10000 nil))))))
        (is (some? (room-store/-wallet-seal (:store room) w)) "the selected ledger's close was drained")
        (is (= :open (lifecycle/closure-state live)) "the other ledger's wallet is untouched")
        (lifecycle/close-wallet! other live)
        (is (sealed? other live) "and its close still works"))
      (finally (close! room conn) (close! other other-conn)))))

;; ---------------------------------------------------------------------------
;; The lifecycle fence: admission, recovery and drain (ledger-lifecycle-owner.md)

(defn- shared-ledger-room
  "A second Room on `room`'s ledger (its store's connection): a Room root
   of its own, one ledger."
  [conn]
  (let [id (keyword (str "wallet-closure-shared-" (random-uuid)))
        chat-id (random-uuid)]
    (dh/transact conn [(merge (chat-schema/create-chat-entity {:id chat-id :title "shared ledger"})
                              {:room/slug (room-store/room-id->slug id) :room/type :internal})])
    (resource/install-connection! conn id chat-id)
    {:id id :store (datahike-store/make conn)}))

(deftest custody-during-a-recovery-waits-for-its-barrier
  ;; two Rooms on one ledger: an admission recovers it while the other
  ;; Room's holder replays an allocation, between the plan's selection and
  ;; its last commit: the replay waits for the barrier
  (let [[room conn] (ledger-room {usd 1000M})
        other (shared-ledger-room conn)]
    (try
      (let [old (start-run! room {usd 300M})
            ledger (lifecycle/ledger-of room)
            selected (promise) go (promise)
            plan seal/recovery-plan]
        ;; a crash: the Run's custody is gone, its wallet unsealed
        (support/restart!)
        (with-redefs-fn {#'seal/recovery-plan (fn [db root]
                                                (let [p (plan db root)]
                                                  (deliver selected p)
                                                  (deref go 10000 nil)
                                                  p))}
          (fn []
            (let [admission (future (recovery/ensure-ledger-recovered! other) :admitted)
                  _ (is (some #(= old (first %)) (:seal (deref selected 10000 nil))) "the plan selected the old wallet")
                  replay (future (get-in (resource/allocate-run! room old nil {usd 300M}) [:receipt :status]))]
              (is (= ::pending (deref replay 200 ::pending)) "the replay waits for the barrier")
              (is (nil? (entry room old)))
              (deliver go true)
              (is (= :admitted (deref admission 10000 nil)))
              (is (= :duplicate (deref replay 10000 nil)) "the replay is answered from its receipt")
              (is (some? (room-store/-wallet-seal (:store room) old)) "the barrier sealed the old wallet")
              (is (nil? (lifecycle/closure-state old)) "no custody of a sealed wallet"))))
        (testing "the other Room's admission finds the ledger open"
          (recovery/ensure-ledger-recovered! room)
          (let [fresh (start-run! room {usd 200M})]
            (is (= :open (lifecycle/closure-state fresh)))
            (lifecycle/close-wallet! room fresh)
            (is (sealed? room fresh))))
        (is (= {usd 1000M} (resource/balance room))))
      (finally (close! room conn)))))

(deftest custody-waiting-for-a-failed-recovery-is-refused
  (let [[room conn] (ledger-room {usd 1000M})]
    (try
      (support/restart!)
      (let [selected (promise) go (promise)]
        (with-redefs-fn {#'seal/recovery-plan (fn [_ _]
                                                (deliver selected true)
                                                (deref go 10000 nil)
                                                (throw (IOException. "store unavailable")))}
          (fn []
            (let [admission (future (error-type #(recovery/ensure-ledger-recovered! room)))
                  _ (is (deref selected 10000 false))
                  custody (future (error-type #(start-run! room {usd 100M})))]
              (is (= ::pending (deref custody 200 ::pending)) "it waits while the ledger recovers")
              (deliver go true)
              (is (= ::recovery/recovery-failed (deref admission 10000 nil)))
              (is (= ::lifecycle/ledger-not-admitted (deref custody 10000 nil))
                  "the recovery failed: the custody is refused, not granted")))))
      (testing "the next admission recovers"
        (recovery/ensure-ledger-recovered! room)
        (let [w (start-run! room {usd 100M})]
          (lifecycle/close-wallet! room w)
          (is (sealed? room w))))
      (finally (close! room conn)))))

(deftest a-lease-on-a-wallet-without-custody-is-a-defect
  (let [[room conn] (ledger-room {usd 1000M})]
    (try
      (let [id (durable-run! room)
            root (resource/room-wallet-id (:id room))]
        ;; an unsealed closable wallet no custody began (written around it)
        (room-store/-allocate-resource-wallet!
         (:store room)
         {:id id :purpose :run :owner [:run/id id] :name (str "Run " id) :refund-to root}
         {:id (resource/allocation-id id) :kind :grant :source (kontor/account-ref root)
          :destination (kontor/account-ref id) :resources {usd 300M}
          :effective-date (:run/started-at (room-store/-load-run (:store room) (room-store/conversation-id room) id))})
        (is (= ::lifecycle/no-custody (error-type #(lifecycle/acquire-lease! room id :dispatch :test))))
        (is (= ::lifecycle/no-custody (error-type #(resource/allocate-run! room id nil {usd 300M})))
            "its replay is refused too")
        (is (nil? (lifecycle/acquire-lease! room root :dispatch :test)) "the root takes no lease")
        (testing "a recovery closes it"
          (support/restart!)
          (recovery/ensure-ledger-recovered! room)
          (is (some? (room-store/-wallet-seal (:store room) id)))
          (is (= ::resource/wallet-sealed
                 (error-type #(resource/consume! room id {:id (random-uuid) :resources {usd 1M}}))))))
      (finally (close! room conn)))))

(deftest a-seal-blocked-across-the-drain-deadline-keeps-the-stop-stuck
  (let [[room conn] (ledger-room {usd 1000M})
        ledger (lifecycle/ledger-of room)]
    (try
      (let [w (start-run! room {usd 100M})
            entered (promise) go (promise)]
        (with-redefs-fn {#'room-store/-seal-wallet! (pause-first room-store/-seal-wallet! entered go)}
          (fn []
            (lifecycle/close-wallet! room w)
            (is (deref entered 10000 false) "the worker is in the seal")
            (let [stuck (lifecycle/drain! [ledger] 50)]
              (is (= [:threads] (keys (get stuck ledger)))
                  "a worker still alive after the deadline keeps the ledger stopping")
              (is (contains? (lifecycle/stopping-ledgers) ledger))
              (is (= :sealing (lifecycle/closure-state w)) "its custody stays owned"))
            (is (= ::lifecycle/ledger-stopping (error-type #(start-run! room {usd 100M})))
                "a stopping ledger takes no new custody")
            (deliver go true)
            (is (sealed? room w) "the seal in flight commits")
            (is (nil? (lifecycle/drain! (lifecycle/stopping-ledgers) 50)) "a second stop resumes it and stops")
            (is (empty? (lifecycle/stopping-ledgers)))
            (is (nil? (get @@#'lifecycle/ledgers ledger)) "nothing of it is retained"))))
      (is (= {usd 1000M} (resource/balance room)))
      (finally (close! room conn)))))

(deftest a-permanently-refused-settlement-does-not-block-the-stop
  ;; OPEN-1: the settlement's replayer is stoppable; the stop joins it and
  ;; boot forfeits what the reservation still has
  (let [[room conn] (ledger-room {usd 100000M dispatch 2M})
        ledger (lifecycle/ledger-of room)]
    (try
      (let [run-id (start-run! room {usd 10000M dispatch 1M})
            owner (dispatch/make-dispatch-owner)]
        (with-release-fault room
          (fn []
            (with-run-scope room run-id
              (binding [resource/*model-scope* (assoc resource/*model-scope* :dispatch-owner owner)
                        gateway/*request-fn* (constantly {:status 200})
                        dispatch/*dispatch-bound* 5000M]
                (is (thrown? clojure.lang.ExceptionInfo
                             (dispatch/with-dispatch-accounting
                               (gateway/request! request)
                               (dispatch/settle-dispatches! 1200M))))))
            (binding [lifecycle/*close-await-ms* 100]
              (is (= :pending (dispatch/reconcile-dispatch-owner! owner room run-id))
                  "the finish hands the settlement to a resolver at its deadline"))
            (lifecycle/close-wallet! room run-id)
            (is (some? (get-in @@#'lifecycle/ledgers [ledger :resolvers run-id :thread])))
            (let [resolver (get-in @@#'lifecycle/ledgers [ledger :resolvers run-id :thread])]
              (is (nil? (lifecycle/drain! [ledger] 50)) "the stop does not wait for it")
              (is (not (.isAlive ^Thread resolver)) "it stopped it and joined it"))))
        (is (nil? (room-store/-wallet-seal (:store room) run-id)) "the obligation is durable")
        (recovery/ensure-ledger-recovered! room)
        (is (some? (room-store/-wallet-seal (:store room) run-id)))
        (is (= {} (stranded room)) "boot forfeited the reservation and closed the wallet")
        (is (= {usd 95000M} (select-keys (resource/balance room) [usd]))
            "the settled cost and the forfeit are spent; the rest came back"))
      (finally (close! room conn)))))

(deftest a-capped-debit-that-found-nothing-stays-zero-on-replay
  ;; an empty parent is charged, a child then refunds to it: the replay of
  ;; that debit (the same scope and ordinal) charges nothing either
  (let [[room conn] (ledger-room {usd 1000M})]
    (try
      (let [parent (start-run! room {usd 100M})
            child (start-run! room {usd 60M} parent)
            charge! #(binding [resource/*spend-wallet* (resource/spending (resource/spend-wallet room parent) [:test :empty])]
                       (resource/charge-spend! 50M))]
        (resource/consume! room parent {:id (random-uuid) :resources {usd 40M}})
        (is (= {:charged 0M :exhausted? true} (charge!)) "nothing was left: nothing charged")
        (lifecycle/close-wallet! room child)
        (is (sealed? room child))
        (is (= {usd 60M} (resource/run-balance room parent)) "the child's refund came back")
        (is (= 0M (:charged (charge!))) "the replay charges nothing now either")
        (is (= {usd 60M} (resource/run-balance room parent))))
      (finally (close! room conn)))))

(deftest a-historical-wallet-refunds-to-the-admitting-rooms-root
  ;; no provenance is derived (design v4 §7): on a shared ledger a historical
  ;; wallet funded from the other Room's root refunds to the root of the
  ;; Room whose admission recovers the ledger
  (let [[room conn] (ledger-room {usd 1000M})
        other (shared-ledger-room conn)
        historical (random-uuid)]
    (try
      (ts/mint! other {:id (random-uuid) :resources {usd 500M}})
      (without-seal-guard conn
                          #(do (ledger/open-account! conn {:id historical :purpose :world})
                               (kontor.resource/transfer! conn {:id (random-uuid) :kind :grant
                                                                :source (kontor/account-ref (resource/room-wallet-id (:id other)))
                                                                :destination (kontor/account-ref historical)
                                                                :resources {usd 200M}})))
      (support/restart!)
      (recovery/ensure-ledger-recovered! room)
      (is (= (resource/room-wallet-id (:id room))
             (:refund-to (room-store/-wallet-seal (:store room) historical))))
      (is (= {usd 1200M} (resource/balance room)))
      (is (= {usd 300M} (resource/balance other)))
      (finally (close! room conn)))))

(deftest cancelled-job-returns-only-after-the-adapter-joins-and-only-once
  (let [[room conn] (ledger-room {usd 1000M})
        entered (promise)
        exit (promise)
        gate (spindel/deferred (:ctx room))
        job (jobs/start! room {:kind :workflow} (fn [_] (spindel/task (spindel/await gate)))
                         :settled (fn [& _]
                                    (deliver entered true)
                                    (when-not (deref exit 5000 nil)
                                      (throw (ex-info "Adapter did not exit in time" {})))))
        id (:id job)
        deadline #(+ (System/nanoTime) (* 1000000 %))
        returns #(filter (fn [entry] (and (= :return (:kind entry)) (= id (:source entry))))
                         (:transfers (view %)))]
    (try
      (resource/allocate-run! room id nil {usd 200M})
      (is (run/cancel-room-run! (:id room) id))
      (is (true? (deref entered 5000 ::timeout)))
      (is (= :cancelled (:run/status (run/run room id))))
      (is (= ::jobs/await-deadline (error-type #(jobs/await-resource-return! room id (deadline 10)))))
      (is (= {usd 800M} (resource/balance room)))
      (is (empty? (returns room)))
      (deliver exit true)
      (is (:settled? (jobs/await-in! room id (deadline 5000))))
      (is (= :sealed (:state (jobs/await-resource-return! room id (deadline 5000)))))
      (is (nil? (d/close-room! room)))
      ;; Reset process custody before the next Room opens the same ledger.
      (support/restart!)
      (let [reopened (d/make-room {:id (:id room) :ctx (rctx/world) :store (datahike-store/make conn)})]
        (try
          (dotimes [_ 2]
            (is (= :sealed (:state (jobs/await-resource-return! reopened id (deadline 5000))))))
          (is (= {usd 1000M} (resource/balance reopened)))
          (is (= 1 (count (returns reopened))))
          (finally (is (nil? (d/close-room! reopened))))))
      (finally
        (deliver exit true)
        (close! room conn)))))

(deftest a-terminal-job-without-native-acknowledgements-cannot-authorize-return
  (let [[room conn] (ledger-room {usd 1000M})
        id (random-uuid)]
    (try
      (run/start! room :test (random-uuid) nil {:id id :kind :workflow})
      (resource/allocate-run! room id nil {usd 200M})
      (run/finish! id :cancelled)
      (is (= :cancelled (:outcome (jobs/observe-settlement room id))))
      (is (= ::jobs/settlement-unconfirmed
             (error-type #(jobs/await-resource-return! room id (+ (System/nanoTime) 5000000000)))))
      (is (= {usd 800M} (resource/balance room)))
      (finally
        (lifecycle/close-wallet! room id)
        (is (sealed? room id))
        (close! room conn)))))
