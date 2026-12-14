(ns dvergr.participant
  "Opt-in, local residents for a trusted controller. A controller may use
   a host-supplied journal for selected addresses. Discourse owns membership,
   delivery and cancellation. Keep callbacks pure and free of effects."
  (:require [dvergr.discourse :as d]
            [dvergr.participant.journal :as journal]
            [dvergr.portable :as data]
            [dvergr.runtime.host :as host]
            [org.replikativ.spindel.core :as sp]
            [sci.core :as sci]
            [sci.ctx-store :as ctx-store]))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:type reason}))))

(defn- portable [v]
  (data/value! v ::nonportable))

(def ^:private ^:dynamic *callback* false)

(defn- controlled [controller f]
  (host/refuse-in-body! "participant control" {})
  (check (not *callback*) ::recursive-control)
  (locking (:gate controller)
    (check (not @(:closed? controller)) ::closed)
    (f)))

(defn controller
  "Bind trusted room aliases, manageable [room actor] addresses and allowed
   parent-to-child edges. Each edge grants a set of :questions and a :schema
   mapping export keys to predicates. Optional :journals maps managed addresses
   to durable journals. Keep one controller per author session."
  [{:keys [rooms addresses exports speaker journals]}]
  (check (and (keyword? speaker) (set? addresses)
              (or (nil? journals)
                  (and (map? journals)
                       (every? (fn [[a j]] (and (contains? addresses a)
                                                (satisfies? journal/Journal j))) journals)))
              (every? (fn [a] (and (vector? a) (= 2 (count a)) (every? keyword? a)
                                   (= (first a) (:id (rooms (first a)))))) addresses))
         ::invalid-grant)
  {:rooms rooms :addresses addresses :exports exports :speaker speaker
   :journals journals
   :gate (Object.) :closed? (atom false) :members (atom {}) :history (atom {})})

(defn- member [{:keys [rooms members journals]} [room actor :as a]]
  (let [m (get @members a)]
    (check m ::unavailable)
    (check (= (get-in m [:ticket :generation])
              (:participant/incarnation (get @(:participants (rooms room)) actor)))
           ::stale)
    (when-let [j (get journals a)]
      (check (journal/current? j (rooms room) a (get-in m [:ticket :generation])) ::stale))
    m))

(defn- checked-policy [{:keys [rooms exports] :as c} [room :as a]
                       {:keys [revision delegate questions fields initial observe answer] :as policy}]
  (check (keyword? revision) ::invalid-policy)
  (if delegate
    (let [grant (get exports [a delegate])]
      (check (and (= (set (keys policy)) #{:revision :delegate :questions :fields})
                  grant (= room (:parent-id (rooms (first delegate))))
                  (set? questions) (seq questions) (every? (:questions grant) questions)
                  (set? fields) (seq fields) (every? #(contains? (:schema grant) %) fields))
             ::denied)
      (member c delegate)
      policy)
    (do (check (and (= (set (keys policy)) #{:revision :initial :observe :answer})
                    (fn? observe) (fn? answer)) ::invalid-policy)
        (assoc policy :initial (portable initial)))))

(defn- fold [observe state event]
  (binding [*callback* true] (portable (observe state event))))

(defn- accept! [{:keys [history journals rooms members]} a state observe event]
  (let [id (:id event) prior (get-in @history [a :by-id id])]
    (if prior
      (do (check (= prior event) ::conflict) :duplicate)
      (let [next-state (fold observe @state event)]
        (when-let [j (get journals a)]
          (journal/append! j (rooms (first a)) a (get-in @members [a :ticket :generation])
                           (count (get-in @history [a :events])) event))
        (swap! history update a
               #(-> % (assoc-in [:by-id id] event) (update :events (fnil conj []) event)))
        (reset! state next-state)
        :accepted))))

(declare request!)

(defn- handle [c a state {:keys [delegate fields questions answer observe]} [op x]]
  (case op
    :tell (do (check (not delegate) ::representative)
              (accept! c a state observe x))
    :ask (if delegate
           (let [schema (get-in c [:exports [a delegate] :schema])]
             (check (contains? questions x) ::denied)
             (let [result (request! c delegate [:ask x])]
               (check (map? result) ::invalid-export)
               (let [v (select-keys result fields)]
                 (doseq [[k value] v] (check ((schema k) value) ::invalid-export))
                 v)))
           (binding [*callback* true] (portable (answer @state x))))))

;; A room post is never a control command. The controller supplies the
;; operation out of band. Only the matching live request can consume it.
(defn- receive! [pending run m]
  (let [{:keys [token command result] :as entry} @pending]
    ;; Keep the busy marker until the handler exits, even if its caller
    ;; has already timed out and released the controller gate.
    (when (and token (= token (:content m)) (compare-and-set! pending entry ::running))
      (try (deliver result [:ok (run command)])
           (catch Exception e (deliver result [:error e]))
           (finally (reset! pending nil)))
      token)))

(defn- request! [{:keys [rooms] :as c} [room actor :as a] command]
  (let [{:keys [pending]} (member c a)
        r (rooms room)
        token (str (random-uuid))
        result (promise)
        entry {:token token :result result :command command}]
    (check (compare-and-set! pending nil entry) ::busy)
    (try
      (sp/with-world (:ctx r)
        (let [reply (sp/value (d/ask r actor {:content token}) 5000 ::timeout)]
          (check (and (= actor (:from reply)) (= token (:content reply)) (realized? result))
                 ::unconfirmed)
          (let [[status v] @result] (if (= status :ok) v (throw v)))))
      (finally (compare-and-set! pending entry nil)))))

(defn- retire! [{:keys [rooms members]} {:keys [address generation]}]
  (d/leave (rooms (first address)) (second address) generation)
  (swap! members dissoc address)
  true)

(defn- activate! [{:keys [rooms members history addresses journals] :as c}
                  [room actor :as a] spec old restoring?]
  (check (contains? addresses a) ::denied)
  (if old
    (let [{:keys [ticket pending]} (member c a)]
      (check (= old ticket) ::stale)
      (check (nil? @pending) ::busy))
    (check (not (contains? @(:members c) a)) ::occupied))
  (let [r (rooms room)
        j (get journals a)
        before (when j (journal/snapshot j r a))
        program (when j
                  (cond
                    restoring? (do (check (:active? before) ::inactive) (:program before))
                    :else (do (check (and (map? spec) (= #{:program} (set (keys spec)))
                                          (map? (:program spec))) ::program-required)
                              (if old
                                (check (= (:generation old) (:generation before)) ::stale)
                                (check (not (:active? before)) ::occupied))
                              (:program spec))))
        policy (checked-policy c a (if j (journal/resolve-policy! j r a program) spec))
        events (if j (:events before) (get-in @history [a :events]))
        snapshot (when-not (:delegate policy)
                   (reduce (partial fold (:observe policy)) (:initial policy) events))
        pending (atom nil)]
    (when old (retire! c old))
    (let [joined
          (sp/with-world (:ctx r)
            (d/with-room-lock r
              (check (not (contains? @(:participants r) actor)) ::occupied)
              (let [state (sp/signal snapshot)
                    run #(handle c a state policy %)]
                (d/join r
                        (d/participant
                         {:id actor
                          :on-message
                          (fn [_ m]
                            (sp/task
                             (when (and (= actor (:to m)) (= :user/message (:type m)))
                               (when-let [token (host/blocking (receive! pending run m))]
                                 (d/reply actor (:from m) token m)))))})))))
          generation (:participant/incarnation joined)
          ticket (cond-> {:address a :revision (:revision policy) :generation generation}
                   j (assoc :program program))]
      (try
        (when j
          (journal/transition! j r a before generation program)
          (swap! history assoc a {:events (vec events) :by-id (into {} (map (juxt :id identity)) events)}))
        (swap! members assoc a {:ticket ticket :pending pending})
        ticket
        (catch Throwable e
          (d/leave r actor generation)
          (throw e))))))

(defn restore!
  "Host only. Recover an active durable address after its previous runtime
   has stopped. Revalidate the program and replay before acquiring a fresh generation."
  [c address]
  (controlled c #(do (check (get (:journals c) address) ::no-journal)
                     (activate! c address nil nil true))))

(defn install!
  "Join a local policy or child representative. Return its incarnation ticket."
  [c address policy]
  (controlled c #(activate! c address policy nil false)))

(defn replace!
  "Replay locally accepted observations before retiring this exact incarnation."
  [c ticket policy]
  (controlled c #(activate! c (:address ticket) policy ticket false)))

(defn stop!
  "Retire this incarnation. A durable stop preserves observations and prevents restore."
  [c ticket]
  (controlled c
              (fn []
                (let [a (:address ticket) r (get-in c [:rooms (first a)])]
                  (check (= ticket (:ticket (member c a))) ::stale)
                  (when-let [j (get (:journals c) a)]
                    (let [before (journal/snapshot j r a)]
                      (check (= (:generation ticket) (:generation before)) ::stale)
                      (journal/transition! j r a before (random-uuid) nil)))
                  (retire! c ticket)))))

(defn tell!
  "Fold once per address and observation ID. Reuse the ID on uncertain delivery."
  [c address id value]
  (check (or (keyword? id) (uuid? id)) ::invalid-id)
  (controlled c #(request! c address [:tell {:from (:speaker c) :id id :value (portable value)}])))

(defn ask!
  "Ask the current resident for one portable value."
  [c address question]
  (controlled c #(request! c address [:ask (portable question)])))

(defn close!
  "Join this controller's remaining residents before retiring its SCI session.
   Durable bindings remain eligible for explicit host recovery."
  [c]
  (host/refuse-in-body! "participant close" {})
  (check (not *callback*) ::recursive-control)
  (locking (:gate c)
    (reset! (:closed? c) true)
    (doseq [[[room actor] {:keys [ticket]}] @(:members c)]
      (d/leave (get-in c [:rooms room]) actor (:generation ticket)))
    (reset! (:members c) {})
    (reset! (:history c) {})
    nil))

(defn expose!
  "Expose five operations only in the given trusted SCI session. The host
   retains the controller and must close it before retiring the session."
  [i c]
  (let [session (:env i)
        local (fn [f]
                (fn [& args]
                  (check (identical? session (:env (ctx-store/get-ctx))) ::wrong-session)
                  (apply f c args)))]
    (sci/add-namespace! i 'dvergr.participant
                        {'install! (local install!) 'replace! (local replace!)
                         'stop! (local stop!) 'tell! (local tell!) 'ask! (local ask!)}))
  nil)
