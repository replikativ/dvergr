(ns dvergr.test-support
  "Shared by tests."
  (:require [clojure.test :as t]
            [datahike.api :as dh]
            [dvergr.model.registry :as registry]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.substrate.systems :as systems]
            [geschichte.repo :as repo]
            [org.replikativ.spindel.core :as spindel]
            [yggdrasil.adapters.datahike :as dh-adapter]
            [yggdrasil.adapters.geschichte :as gy]))

(defn skip!
  "Report the running test as pending. A test that needs a checkout the machine
   does not have (CI) must say so: kaocha fails a test that ran without
   assertions."
  [message]
  (println "SKIP" message)
  (t/do-report {:type :kaocha/pending}))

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

(defn texts
  "The `:datum/text` values of a Datahike connection, sorted."
  [conn]
  (sort (dh/q '[:find [?t ...] :where [_ :datum/text ?t]] @conn)))

(defn call-with-free-models
  "Calls `f` with the model ids `ids` registered as free by intent
   (`:free? true`): the stand-ins a test's fake `model.chat/chat` answers for.
   An evaluation's notional budget refuses a model it cannot price."
  [ids f]
  (let [before (select-keys @registry/registry ids)]
    (try
      (doseq [id ids] (registry/register-model! {:id id :free? true}))
      (f)
      (finally
        (doseq [id ids]
          (if-let [entry (get before id)]
            (registry/register-model! entry)
            (registry/unregister-model! id)))))))

(defmacro with-free-models
  "Runs `body` with `ids` registered as free models (`call-with-free-models`)."
  [ids & body]
  `(call-with-free-models ~ids (fn [] ~@body)))
