(ns dvergr.test-support
  "Shared by tests."
  (:require [clojure.test :as t]
            [datahike.api :as dh]
            [dvergr.agent.experiment.funding :as funding]
            [dvergr.agent.roster :as roster]
            [dvergr.chat.schema :as chat-schema]
            [dvergr.model.chat :as model-chat]
            [dvergr.model.provider :as model-provider]
            [dvergr.resource :as resource]
            [dvergr.room.store :as room-store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.substrate.systems :as systems]
            [geschichte.repo :as repo]
            [org.replikativ.spindel.core :as spindel]
            [yggdrasil.adapters.datahike :as dh-adapter]
            [yggdrasil.adapters.geschichte :as gy]))

(defn skip!
  "Report the running test as pending. A test that needs a checkout the machine
   does not have (CI) must say so: kaocha fails a test that ran without
   assertions. Where the checkouts are provided (CI's `upstream-test` job sets
   `DVERGR_TEST_NO_SKIP`), a skip is a failure: what was meant to run did not."
  [message]
  (if (System/getenv "DVERGR_TEST_NO_SKIP")
    (t/do-report {:type :fail :message (str "skipped where it must run: " message)
                  :expected 'ran :actual 'skipped})
    (t/do-report {:type :kaocha/pending :message message})))

(def ^:private join-ms
  "How long a fixture waits for what it released to complete."
  10000)

(defn call-with-room-world
  "Call `(f w)` with a fresh room world `w` (`dvergr.runtime.ctx/world`) bound
   under `spindel/with-world`; release it afterwards and join it: the running test fails
   when the world does not complete (something it ran outlived the test)."
  [f]
  (let [w (rctx/world)]
    (try (spindel/with-world w (f w))
         (finally
           (spindel/release-world! w)
           (t/is (true? (spindel/await-complete w join-ms false))
                 "the test's room world completed after its release")))))

(defmacro with-room-world
  "`(with-room-world [w] body…)`: body with a fresh room world `w`, bound as
   under `spindel/with-world`, released and joined afterwards."
  [[sym] & body]
  `(call-with-room-world (fn [~sym] ~@body)))

(defn close-registered-rooms!
  "Fixture teardown: close every registered room
   (`dvergr.discourse/close-registered-rooms!`) and fail the running test when
   one is stuck. Returns the result."
  []
  (let [{:keys [stuck] :as result} ((requiring-resolve 'dvergr.discourse/close-registered-rooms!))]
    (t/is (empty? stuck) "every registered room closed")
    result))

(defn system-map-redefs
  "`with-redefs-fn` bindings that make the systems of world `w` the map in
   the atom `registry` ({sid system}): every `dvergr.substrate.systems`
   resolution must name `w` (the running test fails otherwise).
   `:register`/`:unregister` replace what registering/unregistering does
   (default: assoc/dissoc in `registry`); they get the world's arguments."
  [w registry & {:keys [register unregister]}]
  (let [world! (fn [x] (t/is (identical? w x) "resolution names the Room's world") x)]
    {#'systems/registered (fn [x & _] (world! x) @registry)
     #'systems/metas (fn [x] (world! x) (update-vals @registry (constantly {})))
     #'systems/system (fn [x id] (world! x) (get @registry id))
     #'systems/view (fn [x id] (world! x) (get @registry id))
     #'systems/held (fn [x] (world! x) @registry)
     #'systems/has? (fn [x id] (world! x) (contains? @registry id))
     #'systems/register! (or register
                             (fn [x system & _] (world! x)
                               (swap! registry assoc (:id system) system)
                               (:id system)))
     #'systems/unregister! (or unregister
                               (fn [x id] (world! x) (swap! registry dissoc id) true))}))

(defn register-repository!
  "An in-memory Geschichte repository with `files` ({path text}) committed,
   registered in world `w` as system `id` of type `:repo`. Returns its
   connection."
  ([w id] (register-repository! w id {"identity.txt" id}))
  ([w id files]
   (let [cfg (assoc @(requiring-resolve 'dvergr.substrate.geschichte/repository-options)
                    :store {:backend :memory :id (random-uuid)})]
     (dh/create-database cfg)
     (let [conn (dh/connect cfg)]
       (try
         (repo/init! conn {:name id})
         (doseq [[path text] files]
           (repo/write! conn path (.getBytes (str text) "UTF-8")))
         (repo/stage-all! conn)
         (repo/commit! conn {:message "Seed"})
         (systems/register! w (gy/create conn {:system-name id}) :repo)
         conn
         (catch Throwable e (dh/release conn) (throw e)))))))

(defn register-datahike!
  "An in-memory Datahike store with a `:datum/text` attribute, registered in
   world `w` as system `id` of dvergr `type` (default `:kb`). Returns its
   connection."
  ([w id] (register-datahike! w id :kb))
  ([w id type]
   (let [cfg {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write
              :keep-history? true :commit-graph? true}]
     (dh/create-database cfg)
     (let [conn (dh/connect cfg)]
       (dh/transact conn [{:db/ident :datum/text :db/valueType :db.type/string
                           :db/cardinality :db.cardinality/one}])
       (systems/register! w (dh-adapter/create conn {:system-name id}) type)
       conn))))

(defn install-ledger!
  "Give the room store on Datahike connection `conn` (full chat schema) the
   resource ledger of Room `id`. Returns `conn`."
  [conn id]
  (let [chat-id (random-uuid)]
    (dh/transact conn [(merge (chat-schema/create-chat-entity {:id chat-id :title (name id)})
                              {:room/slug (room-store/room-id->slug id) :room/type :internal})])
    (resource/install-connection! conn id chat-id)
    conn))

(defn ledger-store
  "A Datahike (memory) room store with a resource ledger, for the Room `id`:
   a candidate that calls models that cost runs on a grant
   (`dvergr.agent.evaluation/evaluate`), and a grant needs a ledger."
  [id]
  (let [cfg {:store {:backend :memory :id (random-uuid)} :keep-history? true :schema-flexibility :write}]
    (dh/create-database cfg)
    (let [conn (dh/connect cfg)]
      (chat-schema/ensure-full-schema! conn)
      (datahike-store/make (install-ledger! conn id)))))

(defn pay-in!
  "Pay `microdollars` into `room`'s development account as a test's
   operator would (`dvergr.resource/pay-in!`: the one way money enters a
   Room's ledger). Returns the receipt."
  ([room microdollars] (pay-in! room microdollars "a test"))
  ([room microdollars why]
   (resource/pay-in! room {:microdollars microdollars :who "test" :why why})))

(defn mint!
  "Provision `room`'s root wallet as a test's host would. Money
   (`resource/microdollars`) is paid in (`resource/pay-in!`, the one way it
   enters a ledger, under the spec's `:id`); every other unit is minted
   (`resource/mint!`, under an id derived from the spec's when the spec also
   names money). Returns the money's receipt, else the mint's."
  [room {:keys [id resources] :as spec}]
  (let [money (get resources resource/microdollars)
        others (dissoc resources resource/microdollars)
        paid (when money
               (resource/pay-in! room {:id id :microdollars money :who "test" :why "a test's provisioning"}))
        minted (when (seq others)
                 (resource/mint! room (assoc spec :resources others
                                             :id (if money
                                                   (java.util.UUID/nameUUIDFromBytes (.getBytes (str "dvergr.test/mint|" id)))
                                                   id))))]
    (or paid minted)))

(def real-chat
  "`dvergr.model.chat/chat` as it is, for a test whose fixture redefines it
   and that wants the real money path all the same (`reserving-provider`)."
  model-chat/chat)

(defn reserving-provider
  "A model double that reserves (review 2, finding 14): a provider whose
   every call is one bounded dispatch (`model-provider/BoundedDirectChat`),
   so `dvergr.model.chat/chat` takes it down the real money path. A Run on a
   grant reserves the call's bound before `(model messages opts)` answers it
   and settles the usage the answer reports; a call the wallet does not
   cover is refused and `model` is never called. A double that redefines
   `chat` itself reserves nothing: its usage is charged after the call.

   `(extent messages opts)` is the call's size, `{:body-bytes n :max-output
   n}`: its bound is `(n + 4096)` input tokens and the output limit at the
   model's prices (`dvergr.resource.dispatch/dispatch-bound`). Use it as
   `(with-redefs [providers/get-provider! (constantly (ts/reserving-provider
   model extent)) model-chat/chat ts/real-chat] ...)`."
  [model extent]
  (reify
    model-provider/LLMProvider
    (provider-id [_] :test-reserving)
    (api-type [_] :test)
    model-provider/DirectChat
    (direct-chat [_ messages opts]
      ;; the handoff to the transport, as a provider's send makes it
      (model-provider/before-dispatch!)
      (model messages opts))
    model-provider/BoundedDirectChat
    (dispatch-extent [_ messages opts]
      (merge {:body {:messages []} :opts opts} (extent messages opts)))))

(defn funded
  "Options that fund an experiment of `room` from its development account,
   after paying `dollars` into it: `{:source :development :amount-dollars
   dollars}` merged into `opts`."
  ([room dollars] (funded room dollars {}))
  ([room dollars opts]
   (pay-in! room (funding/microdollars dollars) "an experiment's cells")
   (assoc opts :source :development :amount-dollars dollars)))

(defn funds
  "Arguments that fund a job an op starts (`catalog_benchmark`,
   `catalog_start`): `dollars` (default 1000) paid into the development
   account of the room that keeps it, as a test's operator would, and named
   as the job's source and amount."
  ([] (funds 1000.0))
  ([dollars]
   {:source "development" :amount-dollars (double dollars)
    :top-up {:dollars (double dollars) :who "test" :why "a test's attempts"}}))

(defn funded-plan
  "The funding plan of `experiment` over `team` (`funding/plan` with
   `opts`) as a test's operator funds it: its total paid into `room`'s
   development account, which the plan names as its source, with the total
   as its amount. A plan that grants nothing is returned as it is."
  ([room team experiment] (funded-plan room team experiment {}))
  ([room team experiment opts]
   (let [plan (funding/plan team experiment opts)]
     (if (pos? (:total plan))
       (do (pay-in! room (:total plan) "an experiment's cells")
           (assoc plan :source :development :amount (:total plan)))
       plan))))

(defn granted
  "Evaluation options `opts` for `agent-ref` of `team` in `environment`,
   with the grant an experiment's funding gives such a cell
   (`funding/cell-grant`) when the candidate needs one, paid into `room`'s
   development account first (the grant is split from it). A test that runs
   a paid candidate through a redefined model call funds it this way."
  ([room team agent-ref environment] (granted room team agent-ref environment {}))
  ([room team agent-ref environment opts]
   (if-let [grant (when-not (get-in environment [:environment/world :resources resource/microdollars])
                    (some-> (roster/agent team agent-ref) (funding/cell-grant environment) :microdollars))]
     (do (pay-in! room grant "a cell's grant")
         (assoc opts :grant {resource/microdollars grant}))
     opts)))

(defn texts
  "The `:datum/text` values of a Datahike connection, sorted."
  [conn]
  (sort (dh/q '[:find [?t ...] :where [_ :datum/text ?t]] @conn)))
