(ns dvergr.catalog.workspace-lifecycle-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as d]
            [dvergr.catalog.workspace :as ws]
            [dvergr.runtime.ctx :as ctx]
            [dvergr.substrate.systems :as systems]
            [org.replikativ.spindel.core :as spindel]
            [org.replikativ.spindel.yggdrasil :as ygg]))

(deftest adopted-workspace-lives-until-its-owner-discards
  (let [root (ctx/world)]
    (try
      (let [owner (ygg/fork! root {})
            creator (ygg/fork! (:world owner) {})
            conn (ws/open-memory-workspace! {:ctx (:world creator)})
            cfg (:config @conn)]
        (ws/seed! {:ctx (:world creator)} {"/out/value" "original"})
        (is (= :merged (:status (ygg/merge! creator {}))))
        (doseq [settle! [ygg/discard! ygg/merge!]]
          (let [child (ygg/fork! (:world owner) {})]
            (ws/seed! {:ctx (:world child)} {"/out/value" "edited"})
            (settle! child {})
            (is (d/database-exists? cfg))))
        (is (= {"/out/value" "edited"} (ws/read-tree {:ctx (:world owner)} "/out")))
        (ygg/discard! owner {})
        (is (false? (d/database-exists? cfg))))
      (finally (spindel/release-world! root)))))

(deftest failed-registration-releases-unpublished-workspace
  (let [cfg (atom nil)]
    (with-redefs [systems/register! (fn [_ system & _]
                                      (reset! cfg (:config @(:conn system)))
                                      (throw (ex-info "registration failure" {})))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"registration failure"
                            (ws/open-memory-workspace! {}))))
    (is (false? (d/database-exists? @cfg)))))
