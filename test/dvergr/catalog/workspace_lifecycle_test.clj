(ns dvergr.catalog.workspace-lifecycle-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as d]
            [dvergr.catalog.workspace :as ws]
            [dvergr.rooms.settlement :as settlement]
            [dvergr.substrate.geschichte :as gs]
            [dvergr.test-world :as tw]
            [dvergr.substrate.systems :as systems]
            [geschichte.repo :as repo]))

(deftest adopted-workspace-lives-until-its-host-releases-the-lease
  (let [sid "room-repo-attempt"
        cfg (assoc gs/repository-options :store {:backend :memory :id (random-uuid)})
        _ (d/create-database cfg)
        conn (d/connect cfg)
        _ (repo/init! conn {:name sid})
        release (fn [_] (d/release conn true) (d/delete-database cfg))
        pending (systems/mount (gs/handle sid conn) :repo
                               {:system-id (random-uuid) :owned? false :proposal-only? true :release! release})]
    (tw/with-room! {:registrations {sid pending}}
      (fn [{:keys [ctx]}]
        (let [owner (tw/fork! ctx {})
              creator (tw/fork! (:world owner) {})]
          (systems/attach! (:world creator) sid)
          (ws/seed! {:ctx (:world creator)} {"/out/value" "original"})
          (is (= :merged (:status (settlement/settle! creator :merge {}))))
          (doseq [decision [:discard :merge]]
            (let [child (tw/fork! (:world owner) {})]
              (ws/seed! {:ctx (:world child)} {"/out/value" "edited"})
              (is (:acknowledged? (settlement/settle! child decision {})))
              (is (d/database-exists? cfg))))
          (is (= {"/out/value" "edited"} (ws/read-tree {:ctx (:world owner)} "/out")))
          (tw/discard! owner)
          (is (not (systems/has? ctx sid)))
          (is (d/database-exists? cfg)))))
    (is (not (d/database-exists? cfg)))))

(deftest failed-registration-releases-unpublished-workspace
  (let [cfg (atom nil)]
    (with-redefs [systems/register! (fn [_ system & _]
                                      (reset! cfg (:config @(:conn system)))
                                      (throw (ex-info "registration failure" {})))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"registration failure"
                            (ws/open-memory-workspace! {}))))
    (is (false? (d/database-exists? @cfg)))))
