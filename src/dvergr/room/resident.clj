(ns dvergr.room.resident
  "One continuous SCI task per installation. A host step admits a single
   input, then waits for the program to commit a portable state and output.
   The host owns replacement, storage, grants and the lifetime of the world."
  (:refer-clojure :exclude [replace!])
  (:require [dvergr.room.continuation :as journal :refer [portable!]]
            [dvergr.room.delivery :as delivery]
            [dvergr.room.effect :as effect]
            [dvergr.room.program :as program]
            [dvergr.runtime.host :as host]
            [org.replikativ.spindel.core :as sp]))

(defn- require! [ok kind]
  (when-not ok (throw (ex-info (name kind) {:type kind}))))

(defn- configuration! [{:keys [source grant initial preference timeout-ms revision] :as opts}]
  (effect/validate-grant! grant)
  (require! (and (string? source) (seq source) (not (contains? (:operations grant) ::program/commit))
                 (or (nil? timeout-ms) (pos-int? timeout-ms))) ::invalid)
  (assoc opts :initial (portable! initial) :revision (portable! revision) :preference (portable! preference)))

(defn- build [opts store]
  (let [view (atom (if store (journal/snapshot store)
                       {:state (:initial opts) :position 0 :revision (:revision opts)
                        :source-id (journal/source-id (:source opts))}))]
    {:owner (delivery/owner (Object.)) :view view :gate (atom nil)
     :config (atom opts) :store (atom store)}))

(defn open!
  "Open passively. Supply :source, :grant, optional :preference, :initial,
   :revision and :timeout-ms. With :storage {:conn conn :workflow uuid}
   and :revision, reopen the last committed checkpoint under a new claim.
   The journal holds committed state, not configuration: a stored resident
   requires an explicit :preference (nil allowed), the value the supervisor
   last set with `prefer!`, and takes its :timeout-ms from the opener."
  [{:keys [storage source revision grant initial] :as opts}]
  (host/refuse-in-body! "Open resident" {})
  (require! (or (nil? storage) (contains? opts :preference)) ::preference-required)
  (let [opts (configuration! opts)
        store (when storage
                (journal/open! (merge storage (select-keys grant [:room :actor])
                                      {:source source :initial initial :revision revision})))]
    (try (build (dissoc opts :storage) store)
         (catch Throwable t (when store (journal/close! store)) (throw t)))))

(defn observe
  "Read the last committed projection without starting any work."
  [resident]
  (update @(:view resident) :pending #(when % (select-keys % [:event-id :input]))))

(defn watch!
  "Publish a snapshot then subsequent committed views into a caller-owned
   Spindel stream. Returns a removal function. Observation never admits work."
  [{:keys [view owner] :as resident} stream]
  (host/refuse-in-body! "Watch resident" {})
  (let [id (random-uuid)
        publish (fn []
                  (try (sp/submit! stream (observe resident))
                       (catch Exception _ (remove-watch view id))))]
    (locking (:state owner)
      (delivery/ensure-open! owner)
      (add-watch view id (fn [& _] (publish)))
      (publish))
    #(remove-watch view id)))

(defn await-ready!
  "Park a live inbox while its previous input requires reconciliation.
   Close wakes the waiter. Direct step! callers receive a conflict instead."
  [{:keys [owner view]}]
  (host/refuse-in-body! "Await resident" {})
  (let [monitor (:state owner)]
    (locking monitor
      (loop []
        (delivery/ensure-open! owner)
        (when (:pending @view)
          (.wait monitor)
          (recur))))))

(defn- admission [gate store basis]
  ;; Capture at effect creation. A scheduled operation cannot borrow the
  ;; following input's permit. Never read Datahike on the engine thread.
  (let [{:keys [token input ordinal]} (locking gate
                                        (when @gate (swap! gate update :ordinal inc)))]
    (fn []
      (locking gate
        (require! (and token (= token (:token @gate))) ::outside-delivery)
        (swap! gate update :busy inc))
      (let [exit! #(locking gate (swap! gate update :busy dec))]
        {:input input :occurrence [basis (:id input) ordinal] :exit! exit!
         :check! (when store #(journal/check! store token))}))))

(defn- start! [{:keys [gate config store view]} emit]
  (let [{:keys [grant source preference]} @config
        ;; Bind at activation so a replacement or fork uses its own generation.
        ;; A domain with an independent journal can supply its own ticket.
        ticket (:ticket @store)
        bind-ticket (fn [op]
                      (if (and ticket (:run op) (nil? (:workflow-ticket op)))
                        (assoc op :workflow-ticket ticket)
                        op))
        output (fn [[id :as value]]
                 (locking gate
                   (require! (and @gate (= id (get-in @gate [:input :id]))
                                  (zero? (:busy @gate))) ::invalid-commit)
                   (reset! gate nil))
                 (emit value))]
    (program/open!
     {:source source :initial (:state @view) :preference preference
      :grant (-> grant
                 (update :operations update-vals bind-ticket)
                 (assoc :output output :admission (partial admission gate @store (select-keys @view [:workflow :revision :source-id])))
                 (assoc-in [:operations ::program/commit]
                           {:invoke (fn [_] (throw (ex-info "Use room/commit" {})))}))})))

(defn step!
  "Deliver a command and return its correlated result. Durable duplicates
   return the saved result without waking the interpreter."
  [{:keys [owner view config store gate] :as resident} {:keys [id] :as input}]
  (host/refuse-in-body! "Resident delivery" {})
  (require! (and (map? input) (some? id)) ::missing-id)
  (delivery/with-delivery owner
    (let [db @store
          input (portable! input)]
      (try
        (let [claim (if db (journal/begin! db id input) {:token (random-uuid)})
              token (:token claim)]
          (if (= :duplicate (:status claim))
            (do (require! (not= :abandoned (:outcome claim)) ::abandoned) (:result claim))
            (delivery/exchange!
             owner (partial start! resident) input (:timeout-ms @config)
             (fn [[event state result]]
               (require! (= id event) ::wrong-event)
               (let [state (portable! state)
                     result (portable! result)]
                 (when-let [validate! (:validate-result! @config)] (validate! result))
                 (reset! view (if db (journal/commit! db token state result)
                                  (-> @view (assoc :state state) (update :position inc))))
                 result))
             #(reset! gate {:input input :token token :busy 0 :ordinal 0}))))
        (catch Throwable t
          (when db
            (try (let [snapshot (journal/snapshot db)]
                   (when (not= snapshot @view) (reset! view snapshot)))
                 (catch Throwable recovery (.addSuppressed t recovery))))
          (throw t))
        (finally (reset! gate nil))))))

(defn prefer!
  "Change the signal at a safe boundary. The program chooses how to use it."
  [{:keys [owner config]} value]
  (host/refuse-in-body! "Set preference" {})
  (delivery/with-delivery owner
    (let [value (portable! value)]
      (swap! config assoc :preference value)
      (when-let [signal (:preference @(:worker owner))] (reset! signal value))
      value)))

(defn close! [{:keys [owner store view]}]
  (host/refuse-in-body! "Close resident" {})
  (delivery/close! owner (fn []
                           (doseq [id (keys (.getWatches ^clojure.lang.IRef view))] (remove-watch view id))
                           (when-let [db @store] (journal/close! db)))))

(def ^:private inherited
  "Configuration a successor keeps unless its opts name the key (nil
   included): the live preference, the result wait and the result check."
  [:preference :timeout-ms :validate-result!])

(defn- successor-config [config opts]
  (merge (select-keys config inherited) opts))

(defn replace!
  "Wait for a safe boundary and compare the supervisor's expected revision.
   Join the old task before migrating to reviewed source. The new grant is
   mandatory, even for the same actor. The successor keeps the current
   :preference, :timeout-ms and :validate-result! unless opts name them
   (an explicit nil resets). Activation is lazy."
  [{:keys [owner view store config] :as resident} expected
   {:keys [source grant revision migrate] :or {migrate identity} :as opts}]
  (host/refuse-in-body! "Replace resident" {})
  (delivery/with-delivery owner
    (let [old @view
          identity-keys [:room :actor]]
      (require! (and (= expected (:revision old)) (some? revision) (not= expected revision)
                     (= (select-keys grant identity-keys)
                        (select-keys (:grant @config) identity-keys))) ::stale)
      (require! (nil? (:pending old)) ::pending)
      (let [state (portable! (migrate (:state old)))
            next-config (configuration! (assoc (successor-config @config (dissoc opts :migrate))
                                               :initial state))]
        (delivery/retire! owner)
        (locking (:state owner)
          (delivery/ensure-open! owner)
          (let [updated (if-let [db @store]
                          (journal/snapshot (reset! store (journal/replace! db source revision state)))
                          (assoc old :state state :source-id (journal/source-id source) :revision revision))]
            (reset! config next-config)
            (reset! view updated)
            (observe resident)))))))

(defn fork!
  "Branch at an acknowledged gap. The child gets portable state, a fresh
   SCI world and only the grant supplied here. It keeps the parent's
   source, revision, current :preference, :timeout-ms and :validate-result!
   unless opts name :preference or :timeout-ms (an explicit nil resets).
   Durable children require their own :workflow UUID and share the
   parent's authoritative writer."
  [{:keys [owner view store config]} {:keys [grant workflow] :as fork-opts}]
  (host/refuse-in-body! "Fork resident" {})
  (delivery/with-delivery owner
    (let [parent @view
          opts (configuration! (merge (select-keys @config [:source :revision])
                                      (successor-config @config (select-keys fork-opts [:preference :timeout-ms]))
                                      {:grant grant :initial (:state parent)}))]
      (require! (nil? (:pending parent)) ::pending)
      (if-let [db @store]
        (let [child (journal/fork! db (assoc (select-keys grant [:room :actor]) :workflow workflow))]
          (try (build opts child)
               (catch Throwable t (journal/close! child) (throw t))))
        (let [child (build opts nil)]
          (swap! (:view child) assoc :position (:position parent))
          child)))))

(defn resolve!
  "After checking the external outcome, explicitly abandon the pending
   obligation or supply the confirmed state and result. Never dispatches."
  [{:keys [owner store view config] :as resident} event-id {:keys [action state result evidence]}]
  (host/refuse-in-body! "Reconcile resident" {})
  (delivery/with-delivery owner
    (let [db @store
          pending (:pending @view)]
      (require! (and db pending (= event-id (:event-id pending))) ::stale)
      (when (and (= action :confirm) (:validate-result! @config))
        ((:validate-result! @config) result))
      (delivery/retire! owner)
      (locking (:state owner)
        (delivery/ensure-open! owner)
        (reset! view (case action
                       :abandon (journal/abandon! db (:token pending) evidence)
                       :confirm (journal/reconcile! db (:token pending) state result evidence)))
        (.notifyAll (:state owner))
        (observe resident)))))
