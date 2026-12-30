(ns dvergr.system.mail-mount-test
  "A real daemon and file-backed local mailbox. No account or network access."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [datahike.api :as dh]
            [dvergr.discourse :as d]
            [dvergr.ops :as ops]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.principal :as principal]
            [dvergr.substrate.config :as config]
            [dvergr.substrate.paths :as paths]
            [dvergr.substrate.systems :as systems]
            [dvergr.system.db :as sdb]
            [dvergr.system.mail :as mail]))

(defn- with-daemon [f]
  (sdb/reset-conn!)
  (let [daemon (daemon/start! {:agents {}})]
    (try (f daemon)
         (finally (daemon/stop! daemon) (sdb/reset-conn!)))))

(defn- mail-id [room]
  (some (fn [[sid m]] (when (= :mail (:type m)) sid)) (systems/metas (:ctx room))))

(defn- texts [room]
  (systems/read! (:ctx room) (mail-id room)
                 #(set (dh/q '[:find [?x ...] :where [_ :mail/subject ?x]] %))))

(deftest explicit-mail-lease-survives-daemon-restart
  (let [previous (paths/home)
        dir (io/file (System/getProperty "java.io.tmpdir") (str "mail-" (random-uuid)))
        local (io/file dir "mail" "fixture")
        id (java.util.UUID/nameUUIDFromBytes (.getBytes "briefkasten/fixture"))
        cfg {:store {:backend :file :path (str (io/file local "datahike")) :id id}
             :schema-flexibility :write :keep-history? true}
        counts (atom {:opened 0 :closed 0 :sync 0})]
    (.mkdirs local)
    (paths/set-home! (str dir))
    (try
      (with-redefs [mail/available? (constantly true)
                    config/mail-account (fn [account] (when (= :fixture account) {:data-path (str local)}))
                    mail/create-account! (fn [_]
                                           (when-not (dh/database-exists? cfg)
                                             (dh/create-database cfg))
                                           (let [conn (dh/connect cfg)]
                                             (when-not (:mail/subject (dh/schema @conn))
                                               (dh/transact conn [{:db/ident :mail/subject
                                                                   :db/valueType :db.type/string
                                                                   :db/cardinality :db.cardinality/one}]))
                                             (swap! counts update :opened inc)
                                             {:conn conn}))
                    mail/close-account! (fn [{:keys [conn]}]
                                          (dh/release conn)
                                          (swap! counts update :closed inc))
                    mail/pull! (fn [{:keys [conn]} _]
                                 (dh/transact conn [{:mail/subject "daemon pull"}])
                                 (swap! counts update :sync inc))]
        (with-daemon
          (fn [daemon]
            (ops/invoke daemon principal/local-principal :room/create {:slug "mail-room" :title "Mail"})
            (let [room (ops/resolve-room daemon "mail-room")
                  old (d/fork-room room {:isolation :ctx})]
              (try
                (is (thrown? Exception (mail/attach! (:ctx old) :fixture)))
                (is (zero? (:opened @counts)))
                (is (some? (mail/attach! (:ctx room) :fixture)))
                (is (nil? (mail-id old)) "A pre-existing world has its own membership")
                (finally (d/discard old)))
              (let [sid (mail-id room)
                    fork (d/fork-room room {:isolation :ctx})]
                (try
                  (is (= sid (mail-id fork)))
                  (systems/edit! (:ctx fork) sid #(do (dh/transact % [{:mail/subject "private"}]) true))
                  (is (= #{"private"} (texts fork)))
                  (is (empty? (texts room)))
                  (d/merge-room room fork)
                  (is (= #{"private"} (texts room)))
                  (finally (when (= :open (d/fork-status fork)) (d/discard fork)))))
              (mail/sync! :fixture)
              (is (= #{"private" "daemon pull"} (texts room))))))
        (is (= {:opened 1 :closed 1 :sync 1} @counts))
        (with-daemon
          (fn [daemon]
            (let [room (ops/resolve-room daemon "mail-room")
                  w (:ctx room)
                  system (get-in (systems/metas w) [(mail-id room) :system-id])]
              (is (= #{"private" "daemon pull"} (texts room)))
              (is (some? (mail/attach! w :fixture)))
              (is (= 1 (count (filter #(= :mail (:type %)) (vals (systems/metas w))))))
              (sdb/attach! (:incarnation room) system :read)
              (is (thrown? Exception (mail/attach! w :fixture)))
              (is (thrown? Exception (mail/sync! :fixture)))
              (is (= #{"private" "daemon pull"} (texts room))))))
        (is (= {:opened 2 :closed 2 :sync 1} @counts)))
      (finally (paths/set-home! previous)))))
