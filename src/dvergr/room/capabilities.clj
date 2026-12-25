(ns dvergr.room.capabilities
  "Host grants for reviewed room programs. One alias pins one registry tool
   or AgentDef. SCI supplies only input data via (room/perform alias input)."
  (:require [dvergr.agent.authority :as authority]
            [dvergr.agent.program :as agent]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.agent.sci-program :as sci]
            [dvergr.resource :as resource]
            [dvergr.room.effect :as effect]
            [dvergr.room.registry :as registry]
            [dvergr.runtime.host :as host]
            [dvergr.runtime.host-scope :as scope]
            [dvergr.tools :as tools]
            [hasch.core :as hasch]
            [org.replikativ.spindel.core :as sp]))

(defn- refuse! [reason]
  (throw (ex-info reason {:type ::denied})))

(defn- await-child! [control handle]
  ;; Cancellation interrupts this worker. The grant's lease still owns the
  ;; wait until the native child has physically joined and settled.
  (scope/on-cancel! #(run/cancel-room-run! (:id control) (agent/run-id handle)))
  (loop []
    (let [result (try (agent/await-ended handle)
                      (catch InterruptedException _ ::interrupted))]
      (if (= ::interrupted result)
        (do (run/cancel-room-run! (:id control) (agent/run-id handle)) (recur))
        (or result (refuse! "Child failed to settle"))))))

(defn- hire [control work run actor team policy {:keys [agent resources settlement speaker-source] :as spec}]
  (when-not (and (every? #{:agent :resources :limits :role :settlement :speaker-source} (keys spec))
                 (contains? #{nil :discard :review} settlement))
    (refuse! "Invalid named hire"))
  (let [definition (or (roster/agent team agent) (refuse! "Unknown AgentDef"))
        ref (roster/agent-ref definition)
        options (cond-> {:delegation-policy policy}
                  (some? speaker-source) (assoc :speaker-source speaker-source))
        request (assoc (select-keys spec [:resources :limits :role])
                       :settlement (or settlement :discard) :from actor :parent-run run)]
    (authority/check-agent! definition options)
    (agent/check-speaker! (:agent/program definition) nil speaker-source)
    (when (and (= :llm (get-in definition [:agent/program :kind]))
               (not (resource/funded-grant? resources (resource/money-governed-run? control run))))
      (refuse! "A model worker needs dispatch admissions and microdollars"))
    {:agent (:agent/id definition)
     :revision (hasch/uuid [definition request policy])
     :invoke (fn [input]
               (let [task (sci/portable-value! input)]
                 (effect/check!)
                 (let [handle (sp/with-world (:ctx work)
                                (agent/hire-in! control work team ref (assoc request :task task) options))
                       result (await-child! control handle)]
                   (sci/portable-value!
                    (select-keys result [:run/id :run/status :run/reason :run/value
                                         :run/world :run/settlement-status :run/settlement-reason
                                         :run/settlement-error])))))}))

(defn- read-tool [control work run actor policy {:keys [tool session-id] :as spec}]
  (when-not (and (every? #{:tool :session-id} (keys spec)) (keyword? tool)
                 (or (nil? session-id) (string? session-id) (uuid? session-id))
                 (contains? (:tools policy) tool))
    (refuse! "Tool is outside the host policy"))
  (let [[tool-name definition] (first (tools/normalize-tools #{tool}))]
    ;; Direct access is deliberately small. Active tools, including shells,
    ;; eval and provider calls, require the bounded worker's sandbox.
    (when-not (and (= :reads (tools/effect-classification definition))
                   (= :read (tools/tool-action tool-name definition {})))
      (refuse! "Only registered read tools can be exposed directly"))
    {:tool tool-name
     :revision (hasch/uuid [tool-name session-id (:parameters definition)])
     :invoke (fn [value]
               (let [input (sci/portable-value! value)]
                 (when-not (map? input) (refuse! "Tool input must be a map"))
                 (sp/with-world (:ctx work)
                   (let [ctx (tools/make-context
                              {:room work :control-room control :execution-ctx (:ctx work)
                               :actor actor :run-id run :session-id session-id :tools {tool-name definition} :isolation :sci})]
                     (effect/check!)
                     (sci/portable-value!
                      (select-keys (tools/execute tool-name input ctx)
                                   [:type :content :error]))))))}))

(defn- owned-operation [control work run check! {:keys [invoke] :as op}]
  (assoc op :control control :run run :work work
         :invoke (fn [input]
                   ;; A previously prepared operation cannot be installed for a
                   ;; replacement Run under the same UUID or another payer.
                   (check!)
                   (let [payer (effect/payer!)]
                     (when-not (and (= run (:run payer)) (identical? control (:control payer))
                                    (registry/admitted-incarnation? work))
                       (refuse! "Wrong payer or stale work room")))
                   (invoke input))))

(defn operations
  "Build :grant :operations on the host for one exact live Run. A roster
   entry names a child in its own fork, with the Run as parent and payer.
   Host-fixed limits can only narrow the AgentDef. The default settlement
   discards the child world. A host choosing :review owns its later cleanup.

   (operations {:control room :run id :roster team :delegation-policy policy}
               {:review {:agent :reviewer :resources grant :limits {:max-model-steps 1}}
                :lookup {:tool :code-query :session-id session}})"
  [{:keys [control run roster delegation-policy]} specs]
  (host/refuse-in-body! "Prepare room capabilities" {})
  (when-not (and (map? specs) (every? keyword? (keys specs)))
    (refuse! "Expected a map of named operations"))
  (let [{:keys [actor check!]} (run/effect-owner control run)
        policy (authority/validate-policy! delegation-policy)
        world (:run/world (run/run control run))
        work (if world (registry/lookup world) control)]
    (when-not (and work (registry/admitted-incarnation? work)
                   (or (nil? world) (= run (:run-id @(:meta work)))))
      (refuse! "Missing or stale work room"))
    (update-vals specs
                 (fn [spec]
                   (when-not (map? spec) (refuse! "Expected an operation descriptor"))
                   (owned-operation control work run check!
                                    (if (contains? spec :tool)
                                      (read-tool control work run actor policy spec)
                                      (hire control work run actor roster policy spec)))))))
