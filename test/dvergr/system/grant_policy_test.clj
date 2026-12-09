(ns dvergr.system.grant-policy-test
  (:require [clojure.test :refer [deftest is]]
            [dvergr.system.rooms :as rooms]))

(deftest writable-kbs-follow-the-hosts-grant-policy
  (let [entries (mapv #(hash-map :slug (name %) :permission %)
                      [:owner :read-write :read :editor])
        writable #(mapv :permission (rooms/writable-kbs :room))]
    (with-redefs-fn {#'rooms/grant-permits-hook (atom nil)
                     #'rooms/room-kbs (constantly entries)}
      (fn []
        (is (= [:owner :read-write] (writable)))
        (rooms/set-grant-permits! (fn [grant action] (= [grant action] [:editor :write])))
        (is (= [:editor] (writable)))
        (rooms/set-grant-permits! (constantly false))
        (is (empty? (writable)))))))
