(ns dvergr.room.communication-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [dvergr.discourse :as d]
            [dvergr.effects :as effects]
            [dvergr.room.communication :as comm]
            [dvergr.room.program :as program]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as ctx]
            [org.replikativ.spindel.core :as sp]))

(defn- make-room [id]
  (d/make-room {:id id :ctx (ctx/world) :store (memory/make)}))

(defn- capture! [room actor f]
  (d/join room (d/participant {:id actor :on-message (fn [_ m] (sp/task (f m) nil))})))

(def imports "(require '[org.replikativ.spindel.core :as sp] '[room :as room]) ")

(deftest host-coordinator-peer-roundtrip
  (let [room (make-room :communicating)
        received (atom [])
        done (promise)
        msg (d/message :host :coordinator "check" nil {:source-username "secret"})]
    (try
      (capture! room :host (fn [m] (when (= 2 (count (swap! received conj m))) (deliver done true))))
      (d/join room (d/echo :reviewer))
      (comm/join! room {:id :coordinator :receive-from #{:host :reviewer}
                        :routes {:reviewer :reviewer :host :host}
                        :source (slurp (io/resource "dvergr/room/examples/coordinator.sci"))})
      (is (thrown? Exception (comm/join! room {:id :coordinator :source "nil"})))
      (is (nil? (meta (comm/envelope (with-meta msg {:private room})))))
      (is (thrown? Exception (comm/envelope (assoc msg :to room))))
      (d/post! room msg)
      (is (= true (deref done 15000 false)))
      (is (= ["Review requested" "Review: echo: check"] (mapv :content @received)))
      (is (= [:coordinator :coordinator] (mapv :from @received)))
      (is (= 5 (count (d/messages room))))
      (is (every? #(d/same-thread? msg %) (d/messages room)))
      (is (= (:id msg) (:in-reply-to (first @received))))
      (is (not (contains? (comm/envelope msg) :metadata)))
      (finally (d/close-room! room)))))

(defn- dispatch! [room route source]
  (let [message (d/message :host :worker "go")
        ops (comm/sends {:room room :actor :worker :message message} route)]
    (program/execute! {:source (str imports "(sp/task " source ")")
                       :grant {:room (:id room) :actor :worker :operations ops}} [])))

(deftest routes-are-explicit-and-governed-on-both-sides
  (let [room (make-room :origin)
        child (d/make-room {:id :child :parent-id :origin :ctx (ctx/world) :store (memory/make)})
        other (make-room :other)
        routes {:team {:room child :to :reviewer}}
        send "(room/send :team \"review\")"]
    (try
      (is (thrown? Exception (dispatch! room {} send)))
      (is (thrown? Exception (dispatch! room routes "(room/send :team {:from :admin})")))
      (is (empty? (d/messages child)))
      (is (thrown? Exception (dispatch! room {:team {:room other :to :reviewer}} send)))
      (is (thrown? Exception (comm/join! room {:id :mcp/worker :source "nil"})))
      (is (thrown-with-msg? Exception #"Invalid room effect grant"
                            (program/execute!
                             {:source (str imports "(sp/task " send ")")
                              :grant {:room :origin :actor :mcp/worker
                                      :operations (comm/sends {:room room :actor :mcp/worker
                                                               :message (d/message :host :mcp/worker "go")}
                                                              {:team {:room other :to :reviewer}})}} [])))
      (is (empty? (d/messages other)))
      (let [id (dispatch! room routes send)
            msg (first (d/messages child))]
        (is (uuid? id))
        (is (= [:worker :reviewer "review" id id nil]
               ((juxt :from :to :content :id :thread-root-id :in-reply-to) msg))))
      (is (empty? (d/messages room)))
      (effects/install-world! (:ctx child) [[:read-only]])
      (is (thrown? Exception (dispatch! room routes send)))
      (is (= 1 (count (d/messages child))))
      (effects/install-world! (:ctx room) [[:read-only]])
      (is (thrown? Exception (dispatch! room {:team :other} send)))
      (is (empty? (d/messages room)))
      (finally (d/close-room! other) (d/close-room! child) (d/close-room! room)))))

(deftest a-nested-review-needs-a-separate-return-route
  (let [parent (make-room :office)
        child (d/make-room {:id :review :parent-id :office :ctx (ctx/world) :store (memory/make)})
        result (promise)]
    (try
      (capture! parent :host #(deliver result %))
      ;; Membership gives the reviewer permission to write back to the parent.
      (d/join parent (d/scripted :reviewer []))
      (comm/join! child {:id :reviewer :receive-from #{:coordinator}
                         :routes {:report {:room parent :to :host}}
                         :source (str imports "(sp/task (let [[m _] (sp/await inbox)]
                                                (room/send :report (str \"checked \" (:content m))) nil))")})
      (comm/join! parent {:id :coordinator :receive-from #{:host}
                          :routes {:review {:room child :to :reviewer}}
                          :source (str imports "(sp/task (let [[m _] (sp/await inbox)]
                                                 (room/send :review (:content m)) nil))")})
      (d/post! parent (d/message :other :coordinator "ignore"))
      (d/post! parent (d/message :host :coordinator "file"))
      (is (= [:reviewer :host "checked file"] ((juxt :from :to :content) (deref result 15000 nil))))
      (is (= ["file"] (mapv :content (d/messages child))))
      (d/leave parent :reviewer)
      (is (thrown? Exception
                   (program/execute!
                    {:source (str imports "(sp/task (room/send :report \"stale\"))")
                     :grant {:room :review :actor :reviewer
                             :operations (comm/sends {:room child :actor :reviewer
                                                      :message (first (d/messages child))}
                                                     {:report {:room parent :to :host}})}} [])))
      (is (= ["ignore" "file" "checked file"] (mapv :content (d/messages parent))))
      (finally (d/close-room! child) (d/close-room! parent)))))
