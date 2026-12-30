(ns dvergr.agent.run-world-discard-test
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as db]
            [dvergr.agent.checkpoint-admission-test :as fixture]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.discourse :as d]
            [dvergr.rooms.forks :as forks]
            [dvergr.room.registry :as registry]
            [dvergr.substrate.geschichte :as gs]
            [org.replikativ.spindel.stores :as stores]
            [geschichte.repo :as repo]
            [org.replikativ.spindel.core :as spindel]))

(defn- discard-during-owner-cleanup [cascade?]
  (#'fixture/with-room-workspace
   (fn [room conn]
     (#'fixture/commit! conn "base")
     (stores/refresh! (:ctx room))
     (let [parent (if cascade? (d/fork-room room {:isolation :ctx}) room)
           initial-branches (db/branches conn)
           team (roster/make-agent (roster/make-roster)
                                   {:id :candidate :program {:kind :echo}})
           entered (promise)
           release (promise)
           read-value (promise)]
       (try
         (let [handle (program/hire-prepared-in!
                       room parent team :candidate {:task :work :settlement :review}
                       (fn [{work-room :room register! :register-cleanup!}]
                         (let [workspace (gs/workspace-by-id! (:ctx work-room) "workspace")]
                           (gs/edit-workspace! workspace #(#'fixture/commit! % "still readable"))
                           (register! (fn []
                                        (deliver entered work-room)
                                        @release
                                        (deliver read-value
                                                 (gs/read-workspace! workspace #(String. ^bytes (repo/read % "state.md") "UTF-8"))))))))
               fork (deref entered 5000 nil)]
           (when (is (some? fork) "the owner reached its host cleanup")
             (let [versions (stores/versions (:ctx fork))
                   holder (stores/holder (:ctx fork))]
               (is (not= (stores/versions (:ctx room)) versions) "the Run pins a new, private version")
               (is (= "base" (String. ^bytes (repo/read conn "state.md") "UTF-8")))
               (let [target (if cascade? parent fork)]
                 (try
                   (let [error (with-redefs [d/default-close-deadline-ms 0]
                                 (try (d/discard-outcome target)
                                      (catch clojure.lang.ExceptionInfo e e)))]
                     (is (= ::d/run-drain-timeout (:type (ex-data error))))
                     (is (= :open (d/fork-status target))))
                   (is (false? (spindel/released? (:ctx fork))))
                   (is (= versions (stores/versions (:ctx fork))) "the private version survives blocked cleanup")
                   (finally (deliver release true)))
                 (is (= "still readable" (deref read-value 5000 nil)))
                 (is (= :completed (:run/status (deref handle 5000 nil))))
                 (is (= :discarded (:outcome (d/discard-outcome target)))))
               (is (= :deleted (:status (stores/await-closed holder 5000))))
               (is (= initial-branches (db/branches conn)) "private writes leave no work branch"))))
         (finally
           (deliver release true)
           (when cascade?
             (d/discard-outcome parent))))))))

(deftest direct-discard-retains-the-run-world-through-its-owners-cleanup
  (discard-during-owner-cleanup false))

(deftest cascading-discard-retains-the-run-world-through-its-owners-cleanup
  (discard-during-owner-cleanup true))

(defn- refusal [f]
  (with-redefs [d/default-close-deadline-ms 0]
    (try (f)
         (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))

(deftest run-cleanup-and-start-watcher-cannot-drain-their-own-world
  (#'fixture/with-room-workspace
   (fn [room _]
     (let [parent (d/fork-room room {:isolation :ctx})
           team (roster/make-agent (roster/make-roster) {:id :candidate :program {:kind :echo}})
           watcher-refusal (promise)
           cleanup-refusals (promise)
           watch-key (Object.)]
       (try
         (run/watch-runs!
          watch-key
          (fn [{:keys [type run]}]
            (when (and (= :run/started type) (= (:id room) (:run/room run)))
              (deliver watcher-refusal (refusal #(d/discard-outcome (registry/lookup (:run/world run))))))))
         (let [handle (program/hire-prepared-in!
                       room parent team :candidate {:task :work :settlement :discard}
                       (fn [{work-room :room register! :register-cleanup!}]
                         (register!
                          (fn []
                            (deliver cleanup-refusals
                                     [(refusal #(d/close-room! work-room))
                                      (refusal #(d/close-room! room))
                                      (refusal #(d/discard-outcome parent))
                                      (run/admission work-room)])))))]
           (is (= ::d/run-world-self-drain (deref watcher-refusal 5000 nil)))
           (is (= [::d/run-world-self-drain ::d/run-world-self-drain ::d/run-world-self-drain :open]
                  (deref cleanup-refusals 5000 nil)))
           (is (= :completed (:run/status (deref handle 5000 nil))))
           (is (= :open (d/fork-status parent))))
         (finally
           (run/unwatch-runs! watch-key)
           (d/discard-outcome parent)))))))

(deftest external-merge-refuses-while-the-run-still-uses-its-world
  (#'fixture/with-room-workspace
   (fn [room conn]
     (#'fixture/commit! conn "base")
     (stores/refresh! (:ctx room))
     (let [team (roster/make-agent (roster/make-roster) {:id :candidate :program {:kind :echo}})
           entered (promise)
           release (promise)
           finished (promise)
           contents #(String. ^bytes (repo/read conn "state.md") "UTF-8")
           handle (program/hire-prepared-in!
                   room room team :candidate {:task :work :settlement :review}
                   (fn [{work-room :room register! :register-cleanup!}]
                     (let [workspace (gs/workspace-by-id! (:ctx work-room) "workspace")]
                       (gs/edit-workspace! workspace #(#'fixture/commit! % "candidate"))
                       (register! (fn []
                                    (deliver entered work-room)
                                    @release
                                    (gs/edit-workspace! workspace #(#'fixture/commit! % "final"))
                                    (deliver finished true))))))
           fork (deref entered 5000 nil)]
       (try
         (when (is (some? fork) "the Run entered its host cleanup")
           (is (= {:ok? false :type ::d/run-world-busy}
                  (select-keys (forks/merge! fork) [:ok? :type])))
           (doseq [force? [false true]]
             (testing (if force? "forced merge" "ordinary merge")
               (is (= ::d/run-world-busy
                      (refusal #(d/merge-room room fork {:force? force? :deadline-ms 150}))))
               (is (= :open (d/fork-status fork)))
               (is (= :open (run/admission fork)))
               (is (false? (spindel/released? (:ctx fork))))
               (is (= "base" (contents)))
               (is (false? (realized? finished)))))
           (deliver release true)
           (is (true? (deref finished 5000 false)) "the cleanup committed to the live overlay")
           (is (= :completed (:run/status (deref handle 5000 nil))))
           (is (= "base" (contents)) "the review policy keeps the overlay isolated")
           (is (= room (d/merge-room room fork)))
           (is (= :merged (d/fork-status fork)))
           (is (= "final" (contents))))
         (finally (deliver release true)))))))
