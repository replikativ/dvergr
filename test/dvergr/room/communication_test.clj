(ns dvergr.room.communication-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [datahike.api :as dh]
            [dvergr.discourse :as d]
            [dvergr.effects :as effects]
            [dvergr.room.communication :as comm]
            [dvergr.room.program :as program]
            [dvergr.room.resident :as resident]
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

(defn- await-position [r n]
  (let [state (:view r)
        ready (promise)]
    (add-watch state ready (fn [_ _ _ m] (when (= n (:position m)) (deliver ready true))))
    (try (or (= n (:position @state)) (deref ready 10000 false))
         (finally (remove-watch state ready)))))

(deftest continuous-reviewer-handles-another-case-while-waiting
  (let [room (make-room :continuous)
        assignments (atom [])
        reviews (atom [])
        requested (promise)
        reported (promise)
        handler (fn [m] (when (= 2 (count (swap! assignments conj m))) (deliver requested true)))]
    (try
      (capture! room :host (fn [m] (when (= 4 (count (swap! reviews conj m))) (deliver reported true))))
      (capture! room :first handler)
      (capture! room :second handler)
      (let [p (comm/join! room {:id :coordinator :continuous? true :initial {} :revision :v1
                                :preference :first :receive-from #{:host :first :second}
                                :routes {:first :first :second :second :host :host}
                                :source (slurp (io/resource "dvergr/room/examples/resident.sci"))})
            r (:resident p)
            first-msg (d/message :host :coordinator "A")
            second-msg (d/reply :host :coordinator "B" first-msg)]
        (is (thrown? Exception (d/join room p)))
        (d/post! room first-msg)
        (is (await-position r 1))
        (resident/prefer! r :second)
        (d/post! room second-msg)
        (is (true? (deref requested 10000 false)))
        (is (await-position r 2))
        (is (= (into {} (map (juxt :id :to)) @assignments) (:state (resident/observe r))))
        (doseq [m (reverse (sort-by :content @assignments))]
          (d/post! room (d/reply (:to m) :coordinator (str "ok " (:content m)) m)))
        (is (true? (deref reported 10000 false)))
        (is (await-position r 4))
        (is (= ["Review requested" "Review requested" "Review: ok B" "Review: ok A"]
               (mapv :content @reviews)))
        (is (empty? (:state (resident/observe r))))
        (d/leave room :coordinator)
        (is (true? @(:released? (:owner r)))))
      (finally (d/close-room! room)))))

(deftest leaving-joins-native-work-before-releasing-the-resident
  (let [room (make-room :shutdown)
        entered (promise)
        interrupted (promise)
        release (promise)
        block (fn [_]
                (deliver entered true)
                (try @release
                     (catch InterruptedException _ (deliver interrupted true) @release)))]
    (try
      (let [p (comm/join! room {:id :worker :continuous? true
                                :operations {:block {:invoke block}}
                                :source (str imports "(sp/task (let [[m _] (sp/await inbox)]
                                                       (room/perform :block nil)
                                                       (room/commit (:id m) nil {:reply \"late\"})))")})]
        (d/post! room (d/message :host :worker "go"))
        (is (true? (deref entered 10000 false)))
        (let [leaving (future (d/leave room :worker) :done)]
          (is (true? (deref interrupted 10000 false)))
          (is (not (realized? leaving)))
          (deliver release true)
          (is (= :done (deref leaving 10000 :timeout)))
          (is @(:released? (:owner (:resident p))))
          (is (= ["go"] (mapv :content (d/messages room))))))
      (finally (deliver release true) (d/close-room! room)))))

(deftest malformed-reply-pauses-the-live-inbox-until-reconciled
  (let [cfg {:store {:backend :memory :id (random-uuid)} :value-caps :default
             :keep-history? false :schema-flexibility :write}
        _ (dh/create-database cfg)
        conn (dh/connect cfg)
        room (make-room :recovery)
        answer (promise)
        failure (promise)
        bad (d/message :host :worker "bad")
        good (d/message :host :worker "good")]
    (try
      (capture! room :host #(if (d/handler-failure? %) (deliver failure %) (deliver answer %)))
      (let [p (comm/join! room {:id :worker :continuous? true :revision :v1 :preference nil
                                :storage {:conn conn :workflow (random-uuid)}
                                :source (str imports "(sp/task (loop [cursor inbox]
                                                       (when-let [[m tail] (sp/await cursor)]
                                                         (room/commit (:id m) (:content m)
                                                           (if (= \"bad\" (:content m)) :invalid {:reply \"ok\"}))
                                                         (recur tail))))")})
            r (:resident p)
            paused (promise)]
        (add-watch (:view r) paused (fn [_ _ _ v] (when (:pending v) (deliver paused true))))
        (d/post! room bad)
        (d/post! room good)
        (is (true? (deref paused 10000 false)))
        (is (zero? (:position (resident/observe r))))
        (is (= {:kind :handler :input (:id bad)}
               (select-keys (get-in (deref failure 10000 nil) [:metadata :failure]) [:kind :input]))
            "the sender learns that its input failed")
        (is (not (realized? answer)))
        (resident/resolve! r (:id bad) {:action :abandon :evidence {:actor :operator :reason :invalid}})
        (is (= (:id good) (:in-reply-to (deref answer 10000 nil))))
        (is (= "good" (:state (resident/observe r))))
        (is (= 2 (:position (resident/observe r)))))
      (finally (d/close-room! room) (dh/release conn) (dh/delete-database cfg)))))

(deftest joined-resident-step-failure-answers-the-sender
  (let [room (make-room :resident-failure)
        got (java.util.concurrent.LinkedBlockingQueue.)
        bad (d/message :host :worker "bad")
        good (d/message :host :worker "good")]
    (try
      (capture! room :host #(.offer got %))
      (comm/join! room {:id :worker :continuous? true :initial nil :revision :v1 :preference nil
                        :source (str imports "(sp/task (loop [cursor inbox]
                                               (when-let [[m tail] (sp/await cursor)]
                                                 (when (= \"bad\" (:content m))
                                                   (room/perform :missing nil))
                                                 (room/commit (:id m) nil {:reply \"ok\"})
                                                 (recur tail))))")})
      (d/post! room bad)
      (let [reply (.poll got 10 java.util.concurrent.TimeUnit/SECONDS)]
        (is (d/handler-failure? reply))
        (is (= (:id bad) (:in-reply-to reply)))
        (is (= {:kind :handler :participant :worker :input (:id bad)}
               (select-keys (get-in reply [:metadata :failure]) [:kind :participant :input]))))
      (d/post! room good)
      (let [reply (.poll got 10 java.util.concurrent.TimeUnit/SECONDS)]
        (is (= ["ok" (:id good)] [(:content reply) (:in-reply-to reply)])
            "the participant handles its next message"))
      (sp/with-world (:ctx room)
        (let [e (try (sp/value (d/ask room :worker {:content "bad"}) 10000 ::timeout)
                     (catch clojure.lang.ExceptionInfo e e))]
          (is (= :dvergr.discourse/handler-failed (:type (ex-data e))) "an ask fails with the cause")
          (is (= :worker (:participant (ex-data e))))))
      (finally (d/close-room! room)))))

(deftest finite-program-failure-answers-the-sender
  (let [room (make-room :finite-failure)
        got (java.util.concurrent.LinkedBlockingQueue.)]
    (try
      (capture! room :host #(.offer got %))
      (comm/join! room {:id :worker :receive-from #{:host :worker-b}
                        :source (str imports "(sp/task (let [[m _] (sp/await inbox)]
                                               (if (= \"bad\" (:content m))
                                                 (throw (ex-info \"program bug\" {:case :bad}))
                                                 {:reply \"ok\"})))")})
      (comm/join! room {:id :worker-b :receive-from #{:worker}
                        :source (str imports "(sp/task (throw (ex-info \"always\" {})))")})
      (d/post! room (d/message :host :worker "bad"))
      (let [reply (.poll got 10 java.util.concurrent.TimeUnit/SECONDS)]
        (is (d/handler-failure? reply))
        (is (re-find #"program bug" (:content reply))))
      (d/post! room (d/message :host :worker "fine"))
      (is (= "ok" (:content (.poll got 10 java.util.concurrent.TimeUnit/SECONDS))))
      (let [before (count (d/messages room))]
        ;; :worker-b fails on a failure reply from :worker: logged, not answered
        (d/post! room (d/message :worker :worker-b "Handling message failed" nil
                                 {:failure {:kind :handler :participant :worker}}))
        (Thread/sleep 500)
        (is (= (inc before) (count (d/messages room))) "a failure reply is not answered"))
      (finally (d/close-room! room)))))
