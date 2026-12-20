(ns dvergr.agent.authority
  "Host-owned, portable delegation bounds shared by every admission adapter."
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [dvergr.agent.run :as run]
            [dvergr.agent.invocations :as invocations]
            [dvergr.agent.roster :as roster]
            [dvergr.model.registry :as registry]
            [dvergr.sandbox.extensions :as extensions]))

(def host-option-keys [:experiment-capabilities :delegation-policy])

(defn validate-policy! [policy]
  (when-not
   (and (map? policy)
        (every? #{:tools :sandboxes :providers :program-kinds :max-attempts :max-parallelism} (keys policy))
        (every? #(and (set? (get policy %)) (every? keyword? (get policy %))) [:tools :providers])
        (set? (:sandboxes policy))
        (every? #(and (set? %) (every? qualified-keyword? %)) (:sandboxes policy))
        (or (not (contains? policy :program-kinds))
            (and (set? (:program-kinds policy))
                 (every? #{:echo :scripted :llm :sci} (:program-kinds policy))))
        (every? (fn [[key maximum]]
                  (or (not (contains? policy key))
                      (and (pos-int? (get policy key)) (<= (get policy key) maximum))))
                [[:max-attempts 256] [:max-parallelism 16]]))
    (throw (ex-info "Invalid host delegation policy" {:type ::invalid-policy})))
  policy)

(defn intersect-policies
  "The delegation policy both `a` and `b` allow: each set the intersection,
   each bound the lower. nil stands for no policy (no bound), so the other
   one is returned."
  [a b]
  (cond
    (nil? a) (some-> b validate-policy!)
    (nil? b) (validate-policy! a)
    :else
    (let [a (validate-policy! a) b (validate-policy! b)]
      (validate-policy!
       (merge
        {:tools (set/intersection (:tools a) (:tools b))
         :sandboxes (set/intersection (:sandboxes a) (:sandboxes b))
         :providers (set/intersection (:providers a) (:providers b))}
        (when (or (contains? a :program-kinds) (contains? b :program-kinds))
          ;; an absent set means `check-agent!`'s default
          {:program-kinds (set/intersection (get a :program-kinds #{:echo :scripted :llm})
                                            (get b :program-kinds #{:echo :scripted :llm}))})
        (into {} (for [k [:max-attempts :max-parallelism]
                       :let [vs (keep k [a b])]
                       :when (seq vs)]
                   [k (apply min vs)])))))))

(defn- tool-name [k] (str/replace (name k) "-" "_"))

(defn agent-providers
  "The providers a Run of `agent` calls on its own account: its model
   policy's for an `:llm` program, each granted model's for a `:sci` program
   that declares models (by the registry, the alias resolved; nil for a
   model the registry does not know); none for any other program."
  [agent]
  (cond
    (= :llm (get-in agent [:agent/program :kind]))
    [(get-in agent [:agent/model-policy :provider])]

    (roster/granted-models agent)
    (mapv #(:provider (registry/get-model (registry/resolve-alias %)))
          (sort (roster/granted-models agent)))

    :else []))

(defn check-agent!
  "Check before any Run, world or wallet admission. Missing policy preserves
   trusted legacy callers; an explicit policy must enumerate all three grants.
   The policy's `:providers` bound every provider the agent calls
   (`agent-providers`): an `:llm` program's, and each model a `:sci` program is
   granted."
  [agent host-options]
  (when (contains? host-options :experiment-capabilities)
    (invocations/refs (:experiment-capabilities host-options)))
  (when (contains? host-options :delegation-policy)
    (let [{:keys [tools sandboxes providers] :as policy}
          (validate-policy! (:delegation-policy host-options))]
      (when-not (and (set/subset? (into #{} (map tool-name) (:agent/tools agent))
                                  (into #{} (map tool-name) tools))
                     (contains? sandboxes (set (:agent/sandbox agent)))
                     (contains? (get policy :program-kinds #{:echo :scripted :llm})
                                (get-in agent [:agent/program :kind]))
                     (every? #(contains? providers %) (agent-providers agent)))
        (throw (ex-info "Agent exceeds the host delegation policy"
                        {:type ::exceeds-policy :agent/id (:agent/id agent)})))))
  agent)

(defn inputs
  "Portable policy plus exact offered extension refs, never installer functions."
  [policy]
  (validate-policy! policy)
  (assoc policy :sandbox-refs (extensions/refs (reduce set/union #{} (:sandboxes policy)))))

(defn require-scoped-run!
  "Exact same-store ancestry, independent of bounded observation/history lists.
   Nil scope is deliberately not a room-operator grant at this boundary."
  [room scope id]
  (when-not (and (uuid? scope) (uuid? id))
    (throw (ex-info "An ambient Run and target Run UUID are required" {:type ::invalid-scope})))
  (loop [candidate id seen #{}]
    (when (or (nil? candidate) (contains? seen candidate) (>= (count seen) 1024))
      (throw (ex-info "Run is outside the current Run subtree" {:type ::outside-scope})))
    (let [r (run/run room candidate)]
      (when-not r
        (throw (ex-info "Run is outside the current Run subtree" {:type ::outside-scope})))
      (if (= candidate scope)
        (run/run room id)
        (recur (:run/parent r) (conj seen candidate))))))
