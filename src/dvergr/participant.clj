(ns dvergr.participant
  "Opt-in, local residents for a trusted controller. A controller owns its
   observation history for its lifetime. Discourse owns membership, delivery
   and cancellation. No durable admission or external effects in callbacks."
  (:require [dvergr.agent.roster :as roster]
            [dvergr.discourse :as d]
            [dvergr.runtime.host :as host]
            [org.replikativ.spindel.core :as sp]
            [sci.core :as sci]
            [sci.ctx-store :as ctx-store]))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:type reason}))))

(defn- portable [v]
  (check (roster/data-value? v) ::nonportable)
  v)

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
   mapping export keys to predicates. Keep one controller per author session."
  [{:keys [rooms addresses exports speaker]}]
  (check (and (keyword? speaker) (set? addresses)
              (every? (fn [a] (and (vector? a) (= 2 (count a)) (every? keyword? a)
                                   (= (first a) (:id (rooms (first a)))))) addresses))
         ::invalid-grant)
  {:rooms rooms :addresses addresses :exports exports :speaker speaker
   :gate (Object.) :closed? (atom false) :members (atom {}) :history (atom {})})

(defn- member [{:keys [rooms members]} [room actor :as a]]
  (let [m (get @members a)]
    (check m ::unavailable)
    (check (= (get-in m [:ticket :generation])
              (:participant/incarnation (get @(:participants (rooms room)) actor)))
           ::stale)
    m))

(defn- validate-policy [{:keys [rooms exports] :as c} [room :as a]
                        {:keys [revision delegate questions fields initial observe answer] :as policy}]
  (check (keyword? revision) ::invalid-policy)
  (if delegate
    (let [grant (get exports [a delegate])]
      (check (and (= (set (keys policy)) #{:revision :delegate :questions :fields})
                  grant (= room (:parent-id (rooms (first delegate))))
                  (set? questions) (seq questions) (every? (:questions grant) questions)
                  (set? fields) (seq fields) (every? #(contains? (:schema grant) %) fields))
             ::denied)
      (member c delegate))
    (do (check (and (= (set (keys policy)) #{:revision :initial :observe :answer})
                    (fn? observe) (fn? answer)) ::invalid-policy)
        (portable initial))))

(defn- fold [observe state event]
  (binding [*callback* true] (portable (observe state event))))

(defn- accept! [history a state observe event]
  (let [id (:id event) prior (get-in @history [a :by-id id])]
    (if prior
      (do (check (= prior event) ::conflict) :duplicate)
      (let [next-state (fold observe @state event)]
        (swap! history update a
               #(-> % (assoc-in [:by-id id] event) (update :events (fnil conj []) event)))
        (reset! state next-state)
        :accepted))))

(declare request!)

(defn- handle [c a state {:keys [delegate fields questions answer observe]} [op x]]
  (case op
    :tell (do (check (not delegate) ::representative)
              (accept! (:history c) a state observe x))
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

(defn- retire! [{:keys [rooms members] :as c} {:keys [address generation] :as ticket}]
  (check (= ticket (:ticket (member c address))) ::stale)
  (d/leave (rooms (first address)) (second address) generation)
  (swap! members dissoc address)
  true)

(defn- activate! [{:keys [rooms members history addresses] :as c} [room actor :as a] policy old]
  (check (contains? addresses a) ::denied)
  (if old
    (let [{:keys [ticket pending]} (member c a)]
      (check (= old ticket) ::stale)
      (check (nil? @pending) ::busy))
    (check (not (contains? @(:members c) a)) ::occupied))
  (validate-policy c a policy)
  (let [r (rooms room)
        snapshot (when-not (:delegate policy)
                   (reduce (partial fold (:observe policy)) (:initial policy) (get-in @history [a :events])))
        pending (atom nil)]
    (when old (retire! c old))
    (sp/with-world (:ctx r)
      (d/with-room-lock r
        (check (not (contains? @(:participants r) actor)) ::occupied)
        (let [state (sp/signal snapshot)
              run #(handle c a state policy %)
              joined (d/join r
                       (d/participant
                        {:id actor
                         :on-message
                         (fn [_ m]
                           (sp/task
                             (when (and (= actor (:to m)) (= :user/message (:type m)))
                               (when-let [token (host/blocking (receive! pending run m))]
                                 (d/reply actor (:from m) token m)))))}))
              ticket {:address a :revision (:revision policy)
                      :generation (:participant/incarnation joined)}]
          (swap! members assoc a {:ticket ticket :pending pending})
          ticket)))))

(defn install!
  "Join a local policy or child representative. Return its incarnation ticket."
  [c address policy]
  (controlled c #(activate! c address policy nil)))

(defn replace!
  "Replay locally accepted observations before retiring this exact incarnation."
  [c ticket policy]
  (controlled c #(activate! c (:address ticket) policy ticket)))

(defn stop!
  "Retire this incarnation, keeping its address history until controller close."
  [c ticket]
  (controlled c #(retire! c ticket)))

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
   Room lifetime and other controllers' installations are unaffected."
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
