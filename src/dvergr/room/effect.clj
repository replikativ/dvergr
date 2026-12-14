(ns dvergr.room.effect
  "Host interpreter for reviewed Spindel room programs (RP2). The SCI side
   names a granted operation and supplies data. No handler, Run or payer is
   stored in the forkable continuation."
  (:require [dvergr.agent.run :as run]
            [dvergr.effects :as effects]
            [dvergr.resource :as resource]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.runtime.host :as host]
            [dvergr.runtime.host-scope :as host-scope]
            [hasch.core :as hasch]
            [org.replikativ.spindel.core :as sp]))

;; Exact worlds only. A fork can inherit policy but never a host grant.
(defonce ^:private installations (atom {}))

(defn- endpoint [room actor [op {:keys [control run invoke model accept!] :as spec}]]
  (when-not (and (keyword? op) (fn? invoke) (or (nil? accept!) (fn? accept!))
                 (or (nil? model) (string? model))
                 (or (and control (uuid? run)) (and (nil? control) (nil? run) (nil? model))))
    (throw (ex-info "Invalid room effect grant" {:op op})))
  (let [owner (when run (run/effect-owner control run))
        subject {:agent-id (or (:actor owner) actor) :room-runtime-id (or (:id control) room)}
        effect (if model
                 {:effect :model/call :resource {:model model}}
                 {:effect :tool/call :resource {:tool (str op)}})]
    [op (assoc spec :subject subject :check! (:check! owner) :effect (cond-> effect run (assoc :class #{:spend})))]))

(defn install!
  "Install one trusted operation table. Execution is local to this world.
   A funded endpoint takes its subject from the live Run. The host supplies
   a fixed address for local tools. Returns a bounded receipt sink."
  [world {:keys [room actor operations output]}]
  (host/refuse-in-body! "Install room effects" {})
  (when-not (and world (keyword? room) (keyword? actor) (map? operations)
                 (or (nil? output) (fn? output)))
    (throw (ex-info "Invalid room effect installation" {})))
  (let [sink (effects/make-sink)
        table (into {} (map (partial endpoint room actor)) operations)]
    (locking installations
      (swap! installations assoc world {:table table :sink sink :output output :ticket (random-uuid)}))
    sink))

(defn revoke! [world]
  (locking installations (swap! installations dissoc world))
  nil)

(defn close!
  "For a dedicated program world. Join before releasing a workflow or payer."
  [world]
  (host/refuse-in-body! "Close room effects" {})
  (revoke! world)
  (sp/release-world! world)
  (sp/await-complete world))

(defn output-ticket [world]
  (let [{:keys [output ticket]} (get @installations world)]
    (when output ticket)))

(defn emit!
  "Deliver a local projection only to the stream installed at task start.
   The callback must be nonblocking. Never transfer a sink into a fork."
  [ticket op value]
  (locking installations
    (let [entry (get @installations (sp/current-world))
          endpoint (get-in entry [:table op])]
      (when-not (and endpoint ticket (= ticket (:ticket entry)) (:output entry))
        (throw (ex-info "Stale room output" {:type ::stale})))
      (when-let [check! (:check! endpoint)] (check!))
      ((:output entry) value))))

(def ^:private ^:dynamic *guard* nil)
(def ^:private ^:dynamic *payer* nil)

(defn check!
  "Recheck the current grant after a host wait, before a debit or dispatch."
  []
  (when-not *guard*
    (throw (ex-info "Missing room effect owner" {:type ::denied})))
  (*guard*))

(defn payer!
  "For synchronous trusted operation handlers. A local handler, a worker
   inheriting bindings, or a retained callback cannot borrow this lease."
  []
  (let [{:keys [thread] :as payer} (some-> *payer* deref)]
    (when-not (identical? thread (Thread/currentThread))
      (throw (ex-info "No active funded room operation" {:type ::denied})))
    (check!)
    (dissoc payer :thread)))

(defn- execute! [{:keys [control run invoke workflow-ticket]} op value guard!]
  (let [lease (when run (lifecycle/acquire-lease! control (resource/run-wallet-id run) :scope op))
        payer (when run (volatile! {:thread (Thread/currentThread) :control control
                                    :run run :workflow-ticket workflow-ticket}))]
    (try
      (guard!)
      (binding [*guard* guard! *payer* payer] (invoke value))
      (finally
        (when payer (vreset! payer nil))
        (lifecycle/release-lease! lease)))))

(defn- invoke! [world ticket op value task]
  (let [installation (get @installations world)
        {:keys [subject effect check! invoke scope revision control run accept!] :as endpoint}
        (get-in installation [:table op])
        guard! (fn []
                 (when-not (and invoke (= ticket (:ticket installation))
                                (not (host-scope/cancelled?))
                                (identical? installation (get @installations world)))
                   (throw (ex-info "Operation denied" {:type ::denied :op op})))
                 (when check! (check!)))]
    (guard!)
    (let [withdraw (when run (run/register-cancel-hook! run (Object.) #(sp/cancel-task! task)))]
      (try
        (guard!)
        (let [boundary (effects/boundary-resolver
                        (constantly subject) (:sink installation)
                        {:world #(effects/compose (when control (effects/world-handlers (:ctx control)))
                                                  (when-not (identical? world (:ctx control))
                                                    (effects/world-handlers world)))
                         :world-sink #(effects/world-sink world)})
              request (assoc effect :key (hasch/uuid [subject op (or scope run) revision value]))
              answer (effects/perform! boundary request #(execute! endpoint op value guard!))]
          ;; Local handoff only, never perform business I/O under this lock.
          (locking installations
            (guard!)
            (when accept! (accept! answer)))
          answer)
        (finally (when withdraw (withdraw)))))))

(defn operation
  "Return a Spindel effect op from a defeffect handler. The child belongs
   to the calling task. Native work must exit before that task can join."
  [op value]
  (let [world (sp/current-world)
        ticket (:ticket (get @installations world))
        model? (some? (get-in @installations [world :table op :model]))
        ;; Only the offloaded worker dereferences this handle. The world
        ;; never waits for the cancellation hook or the native call.
        self (promise)
        task (sp/task
              (when-not (identical? world (sp/current-world))
                (throw (ex-info "Foreign room continuation" {:type ::denied})))
              (if model?
                (host/stall-bounded (invoke! world ticket op value @self))
                (host/cancellable (invoke! world ticket op value @self))))]
    (deliver self task)
    [:await task]))
