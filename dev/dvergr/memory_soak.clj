(ns dvergr.memory-soak
  "Deterministic, opt-in whole-Run memory measurements."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [datahike.api :as dh]
            [datahike.connections :as connections]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.observation :as observation]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.agent.search :as search]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.chat.context :as chat]
            [dvergr.chat.schema :as chat-schema]
            [dvergr.discourse :as discourse]
            [dvergr.jobs :as jobs]
            [dvergr.model.providers :as providers]
            [dvergr.principal :as principal]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.retention-support :as retention]
            [dvergr.room.registry :as registry]
            [dvergr.room.store.datahike :as store]
            [dvergr.storage-probe :as storage]
            [dvergr.runtime.ctx :as ctx]
            [dvergr.sandbox]
            [dvergr.substrate.home-lock :as home-lock]
            [dvergr.substrate.paths :as paths]
            [dvergr.substrate.systems :as systems]
            [dvergr.system.db :as system-db]
            [dvergr.system.rooms :as system-rooms]
            [memory.measure :as m]
            [org.replikativ.spindel.v2.core :as v2]
            [org.replikativ.spindel.v2.rows :as rows]
            [yggdrasil.adapters.datahike :as datahike])
  (:import [java.lang.ref WeakReference]
           [java.util Map]))

(def ^:private wait-ms 60000)
(def ^:private defaults {:rounds 5 :warmup-rounds 2 :rooms 2 :runs 3 :steps 3 :verify-rows? false :storage? false})

(def ^:private team
  (-> (roster/make-roster {:id :memory/soak})
      (roster/make-agent {:id :worker :tools #{:clojure_eval}
                          :model-policy {:provider :codex-subscription :model "codex-subscription-sol"}
                          :program {:kind :llm :max-model-steps 256 :auto-compact? false}})
      (roster/make-agent {:id :echo :tools #{} :program {:kind :echo}})))

(def ^:private evaluator
  (evaluation/make-evaluator
   {:id :memory/exact :version 1
    :observe (fn [{:keys [default]}] default)
    :verify (fn [env evidence]
              (let [exact? (= (:environment/task env) (:result evidence))]
                {:checks {:exact? exact?} :reward (if exact? 1.0 0.0)}))}))

(def ^:private environment
  (environment/make-environment
   {:id :memory/echo :task "fixed evidence"
    :verifier {:id :memory/exact :version 1}
    :limits {:timeout-ms wait-ms}
    :world {:isolation :ctx :settlement :discard}}))

(defn- with-db [path f]
  (let [store (if path
                {:backend :file :path path :id (random-uuid)}
                {:backend :memory :id (random-uuid)})
        cfg {:store store :keep-history? true :commit-graph? true :schema-flexibility :write}]
    (dh/create-database cfg)
    (try
      (let [conn (dh/connect cfg)]
        (try (f conn) (finally (dh/release conn))))
      (finally (dh/delete-database cfg)))))

(defn- in-world [room f] (binding [v2/*world* (:ctx room)] (f)))

(defn- tool-step! [chat-ctx step]
  (let [id (str "memory-tool-" step)]
    (chat/add-message! chat-ctx {:role :assistant :content ""
                                 :tool-uses [{:tool-use/id id
                                              :tool-use/name "clojure_eval"
                                              :tool-use/input {:code "(+ 1 1)"}}]})
    (chat/add-message! chat-ctx {:role :tool-result :tool-use-id id :content "=> 2"}))
  :continue)

(defn- driver [steps sid phase counts]
  (fn [chat-ctx {:keys [turn-number tool-ctx]}]
    (swap! counts update :provider-entries inc)
    (if (< turn-number (dec steps))
      (do
        (when (and (zero? turn-number) (pos-int? @phase))
          ;; The fork must actually change a store before automatic settlement.
          (let [db (:conn (systems/system (:execution-ctx tool-ctx) sid))
                n @phase]
            (dh/transact db [{:memory/key "merge-marker" :memory/value n}])
            (m/check! (= n (:memory/value (dh/entity @db [:memory/key "merge-marker"])))
                      "Scripted fork write was not visible" {:step turn-number})))
        (tool-step! chat-ctx turn-number)
        (swap! counts update :steps inc)
        :continue)
      (if (= :stop @phase)
        (throw (ex-info "Scripted stop after the last complete checkpoint" {:step turn-number}))
        (do
          (chat/add-message! chat-ctx {:role :assistant :content "done"})
          (swap! counts update :steps inc)
          :complete)))))

(defn- hire! [room settlement]
  (in-world room #(program/hire! room team :worker {:task "memory soak" :settlement settlement})))

(defn- await! [room handle]
  (let [result (in-world room #(deref handle wait-ms ::timeout))]
    (m/check! (map? result) "Run timed out" {:run (program/run-id handle)})
    result))

(defn- status! [result expected]
  (m/check! (= expected (:run/status result)) "Unexpected Run status"
            (select-keys result [:run/id :run/status :run/error :run/reason :run/settlement-status])))

(defn- eval! [room]
  (let [t (in-world room #(evaluation/evaluate room team :echo environment evaluator))
        result (v2/value t wait-ms ::timeout)]
    (m/check! (= 1.0 (get-in result [:attempt-receipt :attempt/reward]))
              "Echo evaluation did not pass" {:room (:id room) :result result})))

(defn- pin-count [conn]
  (count (filter checkpoint/pin-branch? (dh/branches conn))))

(defn- room-work! [room conn sid disk-sample {:keys [runs steps storage?]}]
  (let [phase (atom 1)
        counts (atom {:steps 0 :provider-entries 0})]
    (with-redefs [chat-agent/run-agent-turn! (driver steps sid phase counts)]
      (dotimes [i runs]
        (reset! phase (inc i))
        (let [result (await! room (hire! room :automatic))]
          (status! result :completed)
          (m/check! (= :merged (:run/settlement-status result)) "Run did not merge" {:result result})))
      (let [value (:memory/value (dh/entity @conn [:memory/key "merge-marker"]))]
        (m/check! (= runs value) "No merge write landed" {:expected runs :actual value}))
      (eval! room)
      (reset! phase :stop)
      (let [h (hire! room :discard)
            _ (status! (await! room h) :failed)
            id (program/run-id h)
            record (checkpoint/run-record (run/run room id))
            held (pin-count conn)]
        (when storage? (disk-sample :checkpoint-held))
        (m/check! (= (- steps 2) (:checkpoint/step record)) "Stopped Run lost its last checkpoint"
                  {:run id :step (:checkpoint/step record)})
        (m/check! (and (contains? (:checkpoint/bases record) sid)
                       (contains? (set (dh/branches conn)) (keyword (checkpoint/pin-name record))))
                  "No native checkpoint pin was created" {:run id :bases (:checkpoint/bases record)})
        (reset! phase :resume)
        (let [h (in-world room #(program/resume! room room id))
              result (await! room h)]
          (status! result :completed)
          (m/check! (= id (:run/resumes (run/run room (program/run-id h)))) "Resume link missing" {:run id})
          (m/check! (every? #(nil? (checkpoint/run-record (run/run room %))) [id (program/run-id h)])
                    "Checkpoint record survived successful resume" {:run id}))
        (let [before-sweep (pin-count conn)
              _ (when storage? (disk-sample :before-pin-sweep))
              sweep (checkpoint/sweep-pins!)
              _ (when storage? (disk-sample :after-pin-sweep))
              pending (pin-count conn)
              totals @counts
              expected-steps (* (inc runs) steps)
              rows (count (run/runs room {:limit (+ runs 4)}))]
          (m/check! (= expected-steps (:steps totals)) "Provider script did not execute all steps" totals)
          (m/check! (= (inc expected-steps) (:provider-entries totals)) "Unexpected scripted provider entries" totals)
          (m/check! (= (+ runs 3) rows) "Unexpected durable Run count" {:run-rows rows})
          (assoc (update totals :steps inc) :runs rows :pins-held-at-stop held
                 :pins-before-sweep before-sweep :pins-swept (count (:deleted sweep)) :pins-after-sweep pending))))))

(defn- open-world [verify-rows?]
  (let [w (ctx/world {:verify? verify-rows?})]
    (when verify-rows? (aset ^objects w rows/W-LOG nil))
    w))

(defn- run-room! [slug {:keys [verify-rows? storage?] :as options}]
  (let [msg-path (when storage? (paths/path "systems" (str slug "-msgs")))
        kb-path (when storage? (paths/path "systems" (str slug "-kb")))
        storage-samples (atom {})
        work
        (with-db msg-path
          (fn [messages]
            (with-db kb-path
              (fn [conn]
                (chat-schema/ensure-full-schema! messages)
                (dh/transact conn [{:db/ident :memory/key :db/valueType :db.type/string
                                    :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
                                   {:db/ident :memory/value :db/valueType :db.type/long
                                    :db/cardinality :db.cardinality/one}])
                (let [room-id (system-db/create-room! {:slug slug :name slug :type :internal})
                      scope (paths/path "systems" (str slug "-kb"))
                      sid (system-rooms/kb-system-name scope)
                      store-id (system-db/register-system! {:type :kb :name sid :scope scope})
                      world (open-world verify-rows?)]
                  (try
                    (system-db/attach! room-id store-id :owner)
                    (#'system-rooms/cache-context! room-id world nil)
                    (systems/register! world (datahike/create conn {:system-name sid}) :kb)
                    (let [room (discourse/make-room {:id (keyword slug) :ctx world :store (store/make messages)})
                          sample! (fn [stage]
                                    (swap! storage-samples assoc stage
                                           {:messages (storage/store messages) :kb (storage/store conn)}))]
                      (try
                        (when storage? (sample! :before-runs))
                        (let [work (room-work! room conn sid sample! options)]
                          (when storage?
                            (storage/with-zero-age
                              #(doseq [[kind connection] [[:messages messages] [:kb conn]]]
                                 (swap! storage-samples assoc-in [:native-gc kind]
                                        (count (storage/await-gc (dh/gc-storage connection (java.util.Date. 0)))))))
                            (sample! :after-gc))
                          work)
                        (finally
                          (let [receipt (discourse/close-room! room {:deadline-ms wait-ms})]
                            (m/check! (nil? receipt) "Room close did not join" {:room (:id room) :receipt receipt}))
                          (when-let [ledger (lifecycle/ledger-of room)]
                            (m/check! (nil? (lifecycle/drain! [ledger] wait-ms))
                                      "Fixture ledger did not drain before store release" {:room (:id room)})))))
                    (finally
                      (v2/release-world! world)
                      (m/check! (v2/await-complete world wait-ms false) "Root world did not complete" {:room slug})
                      (when-let [entry (get @@#'system-rooms/room-ctxs room-id)]
                        (m/check! (identical? (:ctx entry) world) "Fixture lost its context cache entry" {:room slug})
                        (#'system-rooms/replace-entry! room-id entry nil))
                      (system-db/delete-room! room-id [store-id]))))))))]
    (cond-> work storage?
            (assoc :storage (assoc @storage-samples :after-room-deletion
                                   {:messages (storage/disk msg-path) :kb (storage/disk kb-path)})))))

(defn- engine-census [^objects w]
  {:complete? (v2/complete? w)
   :unretired-runs (aget w rows/W-RUNS)
   :engine-pins (.size ^Map (aget w rows/W-PINS))
   :rows (when-let [^Map registry (aget w rows/W-REG)]
           (frequencies (map #(aget ^objects % rows/TYPE) (.values registry))))})

(defn- tracking-hooks! [open closed]
  (registry/add-pre-register-hook!
   ::world
   (fn [{:keys [id ctx store] :as room}]
     (when (aget ^objects ctx rows/W-REG)
       (aset ^objects ctx rows/W-LOG nil))
     (swap! open assoc id {:world (WeakReference. ctx) :store (WeakReference. store)
                           :room (WeakReference. room)})))
  (registry/add-pre-unregister-hook!
   ::world
   (fn [{:keys [id ctx]}]
     (swap! closed assoc id (engine-census ctx)))))

(defn- weak-census! [refs]
  (let [surviving
        (into {}
              (filter (fn [[_ {:keys [world store room]}]]
                        (or (.get ^WeakReference world) (.get ^WeakReference store)
                            (.get ^WeakReference room))))
              @refs)]
    (reset! refs surviving)
    (into {}
          (map (fn [[id {:keys [world store room]}]]
                 [id (merge
                      (when-let [w (.get ^WeakReference world)]
                        {:world (engine-census w) :world-tables (retention/world-retainers w)})
                      (when (.get ^WeakReference store) {:store? true})
                      (when-let [r (.get ^WeakReference room)]
                        {:room? true :room-tables (retention/room-retainers r)}))]))
          surviving)))

(defn- table-sizes []
  (merge (retention/table-sizes)
         {"agent.run/search-reservations" (count @@#'run/search-reservations)
          "agent.search/merged-worlds" (count @@#'search/merged-worlds)
          "agent.search/search-locks" (count @@#'search/search-locks)
          "agent.evaluation/held-cleanups" (count @@#'evaluation/held-cleanups)
          "agent.observation/issued-receipts" (count @@#'observation/issued-receipts)
          "principal/run-tokens" (count @@#'principal/run-tokens)
          "jobs/live" (count @@#'jobs/live)
          "resource.lifecycle/ledgers" (count @@#'lifecycle/ledgers)}))

(defn- files []
  (reduce (fn [result ^java.io.File f]
            (if (.isFile f)
              (let [metric (if (.startsWith (.toPath f) (.toPath (io/file (paths/home) "system-db")))
                             :system-db-files :scratch-files)]
                (-> result (update metric inc) (update :file-bytes + (.length f))))
              result))
          {:system-db-files 0 :scratch-files 0 :file-bytes 0}
          (file-seq (io/file (paths/home)))))

(defn- fork-row-count []
  (dh/q '[:find (count ?id) . :where [?e :fork-row/id ?id]] @(system-db/get-conn)))

(defn- resources [stem refs]
  (let [rooms (registry/list-rooms)
        sys-worlds (vals (system-rooms/room-contexts))
        cache @connections/*connections*
        heap (m/heap-bytes)]
    {:heap-bytes heap :host (m/host) :threads (m/thread-census stem) :files (files)
     :rooms (count rooms) :open-worlds (count (distinct (concat (map :ctx rooms) sys-worlds)))
     :open-room-stores (count (distinct (keep :store rooms)))
     :datahike-connections (count cache)
     :datahike-references (reduce + (keep :count (vals cache)))
     :live-runs (count (run/active-runs))
     :live-worlds (into {} (map (fn [r] [(:id r) (engine-census (:ctx r))])) rooms)
     :survivors (weak-census! refs)
     :host-tables (table-sizes)
     :persisted-fork-rows (fork-row-count)}))

(defn- run-round! [round {:keys [rooms storage?] :as options}]
  (let [work (mapv #(run-room! (str "memory-" round "-" %) options) (range rooms))
        totals (apply merge-with + (map #(dissoc % :storage) work))]
    (cond-> totals storage? (assoc :room-storage (mapv :storage work)))))

(defn- system-storage! []
  (let [sample #(storage/store (system-db/get-conn))
        before (sample)
        stock (storage/sweep! {})
        after-stock (sample)
        aged (storage/with-zero-age #(storage/sweep! {}))]
    {:before-gc before :stock-report stock :after-stock-gc after-stock
     :aged-report aged :after-aged-gc (sample)}))

(defn- gates [samples idle-threads verify-rows?]
  (let [initial (first samples)
        heap (m/heap-gate samples)
        must-close (mapv vector [:rooms :open-worlds :open-room-stores :live-runs])
        other-paths (into [[:datahike-connections] [:datahike-references]]
                          (map (fn [k] [:host-tables k]) (keys (:host-tables initial))))
        expected (merge (zipmap must-close (repeat 0))
                        (into {} (map (fn [path] [path (get-in initial path)])) other-paths))
        changed (into {}
                      (keep (fn [[path expected]]
                              (let [series (mapv #(get-in % path) samples)]
                                (when-not (every? #{expected} series)
                                  [path {:expected expected :series series}]))))
                      expected)
        platform-series (mapv #(get-in % [:threads :platform]) samples)
        warm-threads (get-in initial [:threads :platform-threads])
        new-threads (into (sorted-map)
                          (remove (fn [[id _]] (contains? warm-threads id)))
                          (:platform-threads idle-threads))
        noise-paths [[:threads :virtual-estimate] [:threads :fd-count] [:files :scratch-files]]
        sustained (into {}
                        (keep (fn [path]
                                (let [series (mapv #(get-in % path) samples)]
                                  (when (every? #(> % (inc (first series))) (take-last 2 series))
                                    [path series]))))
                        noise-paths)
        terminal (filter :complete? (mapcat (comp vals :unregistered) (rest samples)))
        row-failures (filterv #(or (pos? (:unretired-runs %)) (pos? (:engine-pins %))
                                   (and verify-rows? (not= {rows/T-SCOPE 1} (:rows %))))
                              terminal)
        survivors (mapv #(count (:survivors %)) samples)
        pins (mapv #(get-in % [:work :pins-after-sweep]) (rest samples))]
    {:heap heap :resource-growth changed :sustained-excess sustained
     :platform-threads {:during-load platform-series :after-cooldown (:platform idle-threads)
                        :new-after-cooldown new-threads}
     :terminal-worlds-sampled (count terminal) :row-failures row-failures
     :weak-survivors survivors :pins-after-sweep pins
     :pass? (and (:pass? heap) (empty? changed) (empty? sustained) (empty? new-threads) (empty? row-failures)
                 (pos? (count terminal)) (every? zero? survivors) (every? zero? pins))}))

(defn- soak [stem {:keys [warmup-rounds rounds verify-rows? storage?] :as options}]
  (let [refs (atom {}) closed (atom {})]
    (tracking-hooks! refs closed)
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)]
        (dotimes [round warmup-rounds]
          (run-round! (- -1 round) options))
        (m/collect!)
        (let [hist-start (m/histogram! stem :start)
              initial-storage (when storage? (system-storage!))
              initial (cond-> (assoc (resources stem refs) :round 0)
                        storage? (assoc :storage initial-storage))
              samples
              (into [initial]
                    (for [round (range 1 (inc rounds))]
                      (let [_ (reset! closed {})
                            {:keys [value] :as measurement} (m/measure #(run-round! round options))
                            system-storage (when storage? (system-storage!))]
                        (m/collect!)
                        (cond-> (merge (resources stem refs)
                                       {:round round :work value :unregistered @closed
                                        :allocation (dissoc measurement :value)
                                        :per-step (m/per-unit measurement (:steps value))})
                          storage? (assoc :storage system-storage)))))
              system-cutoff
              (when storage?
                (let [cutoff (java.util.Date.)
                      report (storage/with-zero-age #(storage/sweep! {:remove-before cutoff}))]
                  {:cutoff cutoff :report report :after-gc (storage/store (system-db/get-conn))
                   :live-fork-rows (fork-row-count)}))
              hist-end (m/histogram! stem :end)
              ;; Sample before shutting down process-wide services, after cached workers can expire.
              cooldown-ms 75000
              _ (Thread/sleep cooldown-ms)
              idle-threads (m/thread-census stem)]
          {:samples samples :histograms [hist-start hist-end]
           :histogram-growth (m/histogram-growth stem [hist-start hist-end])
           :cooldown-ms cooldown-ms :idle-threads idle-threads
           :gates (gates samples idle-threads verify-rows?)
           :system-cutoff system-cutoff
           :allocation-spread (m/summarize (map :per-step (rest samples)))}))
      (finally
        (swap! @#'registry/pre-register-hooks dissoc ::world)
        (swap! @#'registry/pre-unregister-hooks dissoc ::world)
        (system-db/reset-conn!)
        (home-lock/release!)))))

(defn -main [stem options]
  (let [{:keys [rounds warmup-rounds rooms runs steps] :as opts} (m/args options defaults)
        _ (m/check! (and (every? pos-int? [rounds warmup-rounds rooms runs])
                         (<= 2 steps 256))
                    "Invalid soak size" opts)
        _ (when (:storage? opts)
            (m/check! (zero? (:files (storage/disk (paths/home))))
                      "Storage measurements need an empty fixture home" {:home (paths/home)}))
        metadata (assoc (m/metadata) :spindel-commit (or (System/getenv "MEMORY_SPINDEL_PIN")
                                                         (get-in (edn/read-string (slurp (System/getProperty "clojure.basis")))
                                                                 [:libs 'org.replikativ/spindel :git/sha])))
        _ (system-db/get-conn)
        idle (dissoc (m/measure #(Thread/sleep 100)) :value)
        result (soak stem opts)
        windows (mapv (fn [sample] [:whole-run (get-in sample [:allocation :window])])
                      (rest (:samples result)))
        profile (m/finish-profile! stem windows)]
    (m/write-result! stem (assoc result :metadata metadata :options opts
                                 :idle-100ms idle :profile profile :end-host (m/host)))
    (shutdown-agents)
    (System/exit (if (get-in result [:gates :pass?]) 0 2))))
