;; Invoked by rehearse.sh in a fresh JVM per phase.
(require '[clojure.java.io :as io])

(defn check! [condition message]
  (when-not condition (throw (ex-info message {}))))

(def home (System/getenv "DVERGR_HOME"))
(def action (first *command-line-args*))
(def old? (contains? #{"create" "restore"} action))
(check! (and (or old? (contains? #{"approve" "restart"} action))
             (re-matches #"/dev/shm/dvergr-upgrade\.[a-zA-Z0-9]+/active" (or home ""))
             (= home (.getCanonicalPath (io/file home))))
        "Run this through integration/upgrade/rehearse.sh")

(require '[clojure.edn :as edn]
         '[clojure.string :as str]
         '[datahike.api :as d]
         '[dvergr.agent.experiment.runner :as runner]
         '[dvergr.discourse :as discourse]
         '[dvergr.ops :as ops]
         '[dvergr.principal :as principal]
         '[dvergr.rooms.files :as files]
         '[dvergr.rooms.forks :as forks]
         '[dvergr.substrate.store-ids :as ids]
         '[dvergr.system.db :as registry]
         '[dvergr.system.rooms :as rooms])

(def slug "upgrade")
(def identity-file (io/file (.getParentFile (io/file home)) "identities.edn"))

(defn mount [{:keys [system permission]}]
  (let [{:system/keys [id type scope]} system
        path (if (= :repo type) (io/file scope "datahike") (io/file scope))
        store-id (parse-uuid (first (str/split (str/trim (slurp (ids/id-file path))) #"\s+")))]
    (check! (and (uuid? id) store-id
                 (= (io/file home "systems") (.getParentFile (.getCanonicalFile (io/file scope)))))
            "Expected an identified store in the synthetic home")
    {:system id :type type :scope scope :permission permission :store-id store-id}))

(defn identities [room-id]
  (let [{:home/keys [id path]} (edn/read-string (slurp (io/file home "home.edn")))
        mounts (set (map mount (registry/systems-for-room room-id)))]
    (check! (and (uuid? id) (= path home) (uuid? room-id)
                 (= #{:msgs :kb :repo} (set (map :type mounts)))
                 (= 3 (count mounts) (count (set (map :store-id mounts)))))
            "Missing home, room or store identity")
    {:home id :path path :room room-id :mounts mounts}))

(defn kb [room room-id]
  (rooms/room-kb-conn (:ctx room) room-id))

(defn write-both! [room room-id title]
  (let [conn (kb room room-id)
        write! (fn [c] (d/transact c [{:entity/title title}]) true)]
    (if old?
      (write! conn)
      ((requiring-resolve 'dvergr.substrate.datahike/edit!) conn write!)))
  (check! (:commit (files/write! room {"memo.txt" {:text title}} {}))
          "Expected a new Geschichte commit"))

(defn verify! [room room-id titles memo]
  (let [conn (kb room room-id)
        read-titles #(set (d/q '[:find [?t ...] :where [_ :entity/title ?t]] %))
        actual (if old?
                 (read-titles @conn)
                 ((requiring-resolve 'dvergr.substrate.datahike/with-db!) conn read-titles))]
    (check! (= titles actual) (str "Unexpected KB contents in " action " " (pr-str actual)))
    (check! (= memo (:text (files/read-file room "memo.txt" {})))
            (str "Unexpected workspace contents in " action))))

(defn before! [room id] (verify! room id #{"original"} "original"))
(defn after! [room id] (verify! room id #{"original" "approved"} "approved"))

(defn approve! [room id]
  (before! room id)
  (let [child (discourse/fork-room room {:isolation :ctx :clone-participants? false})]
    (write-both! child id "approved")
    (after! child id)
    (before! room id)
    (let [token (forks/state-token child)]
      (check! (some? token) "Missing approval basis")
      (check! (:ok? (forks/merge! child :expect-state token)) "Approval refused")))
  (after! room id))

(runner/with-home home
  (fn [daemon]
    (when (= action "create")
      (ops/invoke daemon principal/local-principal :room/create {:slug slug :title "Synthetic upgrade"}))
    (let [room (ops/resolve-room daemon slug)
          id (:room/id (registry/room-by-slug slug))]
      (check! room "Room was not hydrated")
      (if (= action "create")
        (do (write-both! room id "original")
            (before! room id)
            (spit identity-file (pr-str (identities id))))
        (do (check! (= (edn/read-string (slurp identity-file)) (identities id))
                    "A home, store, room, grant or scope changed on open")
            (case action
              "approve" (approve! room id)
              "restart" (after! room id)
              "restore" (before! room id)))))))

(println "Verified" action "and closed the headless daemon")
(shutdown-agents)
