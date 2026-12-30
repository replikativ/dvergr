(ns dvergr.rooms.workspace-test
  "Read and write an admitted Geschichte repository through the actual
   registry, host, store provider and sandbox filesystem."
  (:require [clojure.test :refer [deftest is]]
            [dvergr.catalog.workspace :as catalog]
            [dvergr.rooms.files :as files]
            [dvergr.rooms.world :as world]
            [dvergr.rooms.world-test :as fixtures]
            [dvergr.sandbox.mounts :as mounts]
            [dvergr.substrate.geschichte :as gs]
            [dvergr.substrate.systems :as systems]
            [geschichte.repo :as repo]
            [muschel.fs :as fs]
            [org.replikativ.spindel.stores :as stores]
            [yggdrasil.adapters.geschichte :as gy]))

(def sid "room-repo-test")

(defn- setup [conn]
  (repo/init! conn {:name sid})
  (repo/write! conn "seed.txt" (.getBytes "old" "UTF-8"))
  (repo/stage-all! conn)
  (repo/commit! conn {:message "seed" :author "host"})
  (gy/create conn {:system-name sid}))

(defn- in-fork [host room f]
  (let [child (world/workspace! host room (if (= :worker (:id room)) :nested :worker))
        w (systems/inherit! (:ctx room) (:ctx child))]
    (try (f w child)
         (finally
           (is (= :deleted (:status (stores/await-closed (stores/close! w) 10000))))
           (systems/forget-world-state! w)))))

(deftest versioned-workspace
  (fixtures/room-fixture
   {sid {:type :repo :setup setup}}
   (fn [{:keys [host room]}]
     (let [root (:ctx room)
           _ (gs/select-workspace! root sid)
           base (gs/current-workspace root)
           root-fs (gs/filesystem base)]
       (is (nil? (:conn base)))
       (is (= "old" (fs/read-file root-fs "/seed.txt")))
       (in-fork
        host room
        (fn [w child]
          (let [ws (gs/current-workspace w)
                filesystem (gs/filesystem ws)
                cut (stores/versions w)]
            (is (= sid (:sid ws)))
            (is (nil? (:conn ws)))
            (is (not= (:id base) (:id ws)))
            (is (thrown? clojure.lang.ExceptionInfo (gs/workspace-for-system! w (:system base))))
            (is (thrown? clojure.lang.ExceptionInfo (gs/with-canonical! ws (fn [_] (is false)))))
            (is (= "old" (fs/read-file filesystem "/seed.txt")))
            (is (= 0 (:exit (gs/execute-git ws ["status" "--porcelain"]))))
            (is (= cut (stores/versions w)))
            (is (true? (fs/write-string! filesystem "/seed.txt" "-child" true)))
            (is (= "old-child" (fs/read-file filesystem "/seed.txt")))
            (is (= "old" (gs/read-origin! ws #(String. ^bytes (repo/read % "seed.txt") "UTF-8"))))
            (is (= "old" (fs/read-file root-fs "/seed.txt")))
            (is (= ["seed.txt"] (:files (gs/diff-since-fork w))))
            (in-fork
             host child
             (fn [copy _]
               (let [copy-fs (gs/filesystem (gs/current-workspace copy))]
                 (is (true? (fs/write-string! filesystem "/later" "parent" false)))
                 (is (nil? (fs/read-file copy-fs "/later")))
                 (is (true? (fs/write-string! copy-fs "/my-file" "child" false)))
                 (is (= ["my-file"] (:files (gs/diff-since-fork copy))))
                 (is (nil? (fs/read-file filesystem "/my-file"))))))
            (is (zero? (:exit (gs/execute-git ws ["add" "-A"]))))
            (is (zero? (:exit (gs/execute-git ws ["commit" "-m" "Only here"]))))
            (is (= ["Only here"] (mapv :subject (:commits (gs/diff-since-fork w))))))))
       (let [calls (atom 0)]
         (gs/with-canonical! base
           (fn [native]
             (swap! calls inc)
             (repo/write! (:conn native) "host" (.getBytes "root" "UTF-8"))
             nil))
         (is (= 1 @calls))
         (is (= "root" (fs/read-file root-fs "/host"))))))))

(deftest admission-is-live-on-buffered-sinks
  (fixtures/room-fixture
   {sid {:type :repo :setup setup}}
   (fn [{:keys [host room]}]
     (let [write? (atom true)]
       (mounts/register! ::test (fn [_] {"/memory" (mounts/repository sid {:git-read? true})})
                         {:admit #(or (= :read (:action %)) @write?)})
       (try
         (in-fork
          host room
          (fn [w _]
            (let [filesystem (mounts/filesystem w (gs/current-workspace w) {:room-id (:id room)})
                  at (mounts/repository-at filesystem "/memory/seed.txt")
                  out (fs/open-sink filesystem "/memory/seed.txt" true)
                  cut (stores/versions w)]
              (is (= sid (get-in at [:workspace :sid])))
              (is (nil? (:conn at)))
              (.write ^java.io.OutputStream out (.getBytes "attempt" "UTF-8"))
              (reset! write? false)
              (is (thrown? clojure.lang.ExceptionInfo (.close ^java.io.OutputStream out)))
              (is (= cut (stores/versions w)))
              (is (= "old" (fs/read-file filesystem "/memory/seed.txt")))
              (reset! write? true)
              (let [s (fs/open-sink filesystem "/memory/seed.txt" true)]
                (.write ^java.io.OutputStream s (.getBytes "-once" "UTF-8"))
                (.close ^java.io.OutputStream s)
                (.close ^java.io.OutputStream s))
              (is (= "old-once" (fs/read-file filesystem "/memory/seed.txt"))))))
         (finally (mounts/unregister! ::test)))))))

(deftest guarded-room-batches
  (fixtures/room-fixture
   {sid {:type :repo :setup setup}}
   (fn [{:keys [host room]}]
     (gs/select-workspace! (:ctx room) sid)
     (in-fork
      host room
      (fn [w child]
        (let [cut (stores/versions w)
              request {"seed.txt" {:text "new"} "copy" {:text "same"}}
              skip (fn [effect next] (when-not (= :fs/write (:effect effect)) (next effect)))
              seen (atom [])
              repeated (fn [effect next]
                         (swap! seen conj (:effect effect))
                         (next effect)
                         (next effect))]
          (is (false? (:applied? (files/write! child request {:boundary (constantly {:handlers [skip]})}))))
          (is (= cut (stores/versions w)))
          (is (thrown? clojure.lang.ExceptionInfo
                       (files/write! child request {:expected-worktree {"/seed.txt" nil "/copy" nil}})))
          (is (= cut (stores/versions w)))
          (let [result (files/write! child request {:boundary (constantly {:handlers [repeated]})})]
            (is (:applied? result))
            (is (= 2 (count (:written result))))
            (is (= [:git/commit :fs/write :fs/write] @seen))
            (is (= 1 (count (:commits (gs/diff-since-fork w))))))
          (is (= "new" (:text (files/read-file child "/seed.txt" {}))))
          (is (= "old" (:text (files/read-file room "/seed.txt" {}))))
          (is (= ["/copy"] (:removed (files/write! child {"copy" nil} {}))))
          (is (= 1 (:total (files/list-dir child "/"))))
          (is (:applied? (files/write! room {"trunk" {:text "host"}} {})))
          (is (= "host" (:text (files/read-file room "/trunk" {}))))
          (is (= 1 (:total (files/list-dir child "/"))))
          (is (:changed? (catalog/seed-in-context! w {"/fixture.txt" "private"} catalog/fixture-seed-limits)))
          (is (= "private" (:text (files/read-file child "/fixture.txt" {}))))
          (is (= 2 (:total (files/list-dir room "/"))))
          (is (= 1 (catalog/seed! child {"/extra.txt" "speculative"})))
          (is (= 1 (catalog/seed! room {"/extra.txt" "canonical"})))
          (is (= "speculative" (:text (files/read-file child "/extra.txt" {}))))
          (is (= "canonical" (:text (files/read-file room "/extra.txt" {}))))))))))

(deftest revocation-before-delivery-withholds-realized-reads
  (fixtures/room-fixture
   {sid {:type :repo :setup setup}}
   (fn [{:keys [room]}]
     (let [checks (atom nil)
           w (:ctx room)]
       (mounts/register! ::delivery (fn [_] {"/memory" (mounts/repository sid {:git-read? true})})
                         {:admit (fn [_] (or (nil? @checks) (= 1 (swap! checks inc))))})
       (try
         (let [filesystem (mounts/filesystem w (gs/current-workspace w) {})
               mount (:filesystem (mounts/repository-at filesystem "/memory"))]
           ;; The grant is live at use. Its withdrawal at delivery must
           ;; withhold both the value and any buffered stream.
           (doseq [read [#(fs/-read-file mount "/seed.txt")
                         #(fs/-read-bytes mount "/seed.txt")
                         #(fs/-open-source mount "/seed.txt")
                         #(fs/-stat mount "/seed.txt")
                         #(fs/-list-dir mount "/")]]
             (reset! checks 0)
             (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not readable here" (read)))
             (is (= 2 @checks))))
         (finally (mounts/unregister! ::delivery)))))))
