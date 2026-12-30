(ns dvergr.laws.programs
  "Programs over dvergr's calculus as data, an interpreter that runs one
   against a real room, and the laws checked once it has quiesced
   (`dvergr.laws.programs-test` states the properties, doc/testing.md
   \"Laws over generated programs\" explains them).

   A program is plain data, so test.check generates and shrinks it and a
   failure prints the smallest program that breaks a law. Interpreting one
   returns an observation: what each operation answered, the Runs it started
   with their durable records, and the violations of each law (`:law`,
   `:what`, the evidence). Nothing here sleeps for a fixed time: each wait
   is on a condition with a generous bound, and running out of the bound is
   itself a violation (doc/testing.md, \"Writing tests that stay green\")."
  (:require [clojure.string :as str]
            [clojure.test.check.generators :as gen]
            [datahike.api :as dh]
            [dvergr.agent.program :as program]
            [dvergr.agent.room-context :as room-context]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.agent.workspace :as workspace]
            [dvergr.chat.context :as chat-context]
            [dvergr.chat.schema :as chat-schema]
            [dvergr.discourse :as d]
            [dvergr.principal :as principal]
            [dvergr.resource :as resource]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.room.evidence :as evidence]
            [dvergr.room.registry :as registry]
            [dvergr.room.resident :as resident]
            [dvergr.room.store :as room-store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.substrate.systems :as systems]
            [dvergr.system.forks :as forks]
            [dvergr.rooms.forks :as reviews]
            [dvergr.test-support :as ts]
            [dvergr.tools :as tools]
            [kontor.governance :as kontor-governance]
            [kontor.resource :as kontor]
            [org.replikativ.spindel.core :as spindel]
            [taoensso.trove :as trove]))

;; ---------------------------------------------------------------------------
;; Bounds and waits

(def answer-ms
  "How long anything that must answer gets: an ask, a Run's result, a
   resident step, an evaluation. A passing trial never waits it out; a cold
   CI JVM can be slow."
  30000)

(def settle-ms
  "How long a wallet gets to close, a world to complete, a Run to stop
   being active."
  20000)

(def settled-grace-ms
  "A Run's result is delivered once it has ended: its task joined, its world
   settled, its end durable (`dvergr.agent.program/result`). So its record
   is terminal and settled when its result has arrived; this grace only
   separates a late record from one that never settles."
  2000)

(def marker
  "Every failure a program provokes on purpose carries this in its message,
   so the log check can tell an intended error from an unintended one."
  "law-boom")

(defn- bounded
  "`(f)` on another thread, at most `ms`: `{:value v}`, `{:error t}`, or
   `{:timeout ms}` (the thread is left to finish on its own)."
  [ms f]
  (let [fut (future (try {:value (f)} (catch Throwable t {:error t})))
        r (deref fut ms ::timeout)]
    (if (= ::timeout r) {:timeout ms} r)))

(defn- wait-until
  "Poll `(f)` until it returns truthy or `ms` passed: its value, or nil."
  [ms f]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop []
      (or (f)
          (when (< (System/currentTimeMillis) deadline)
            (Thread/sleep 10)
            (recur))))))

(defn- messages-of
  "Every message in a throwable's cause chain, joined."
  [^Throwable t]
  (str/join " | " (keep #(.getMessage ^Throwable %) (take-while some? (iterate #(.getCause ^Throwable %) t)))))

(defn intended? [x] (str/includes? (str x) marker))

;; ---------------------------------------------------------------------------
;; Error log capture (L-quiet)

(defonce ^:private captured (atom nil))
(defonce ^:private installed (atom nil))

(defn install-log-capture!
  "Wrap Trove's root log-fn once: while a trial captures, every :error
   record (any thread) is kept as well as written."
  []
  (when (compare-and-set! installed nil true)
    (alter-var-root
     #'trove/*log-fn*
     (fn [log-fn]
       (fn law-capture [ns coords level id lazy_]
         (when (and (= :error level) @captured)
           (let [{:keys [msg data error]} (force lazy_)]
             (swap! captured conj {:ns ns :id id :msg msg :data data
                                   :error (some-> error messages-of)})))
         (when log-fn (log-fn ns coords level id lazy_)))))))

(defn call-capturing-errors
  "Call `(f)` with :error records captured: `[value errors]`."
  [f]
  (install-log-capture!)
  (reset! captured [])
  (try (let [v (f)] [v @captured])
       (finally (reset! captured nil))))

(defn unintended-errors [errors]
  (vec (remove intended? errors)))

;; ---------------------------------------------------------------------------
;; Rooms

(defn- fresh-id [prefix] (keyword (str prefix "-" (subs (str (random-uuid)) 0 8))))

(defn- memory-room []
  (let [room (d/make-room {:id (fresh-id "laws") :ctx (rctx/world) :store (memory/make)})]
    (spindel/with-world (:ctx room) (registry/register! room))
    room))

(def ledger-minted
  "What a ledger room's root wallet holds at the start of a trial."
  1000M)

(def usd resource/microdollars)

(defn- ledger-room
  "A room on an in-memory Datahike store that holds a conserved-resource
   ledger with `ledger-minted` microdollars in its root wallet."
  []
  (let [id (fresh-id "laws-ledger")
        cfg {:store {:backend :memory :id (random-uuid)} :keep-history? true :schema-flexibility :write}
        chat-id (random-uuid)]
    (dh/create-database cfg)
    (let [conn (dh/connect cfg)]
      (chat-schema/ensure-full-schema! conn)
      (dh/transact conn [(merge (chat-schema/create-chat-entity {:id chat-id :title (name id)})
                                {:room/slug (room-store/room-id->slug id) :room/type :internal})])
      (resource/install-connection! conn id chat-id)
      (let [room (d/make-room {:id id :ctx (rctx/world) :store (datahike-store/make conn)})]
        (spindel/with-world (:ctx room) (registry/register! room))
        (ts/mint! room {:id (random-uuid) :resources {usd ledger-minted}})
        [room conn]))))

(defn- sci-evaluator
  "`clojure_eval` in `room`'s sandbox, as an agent tool call runs it."
  [room]
  (let [cctx (room-context/ensure-ctx! room :laws {})
        tctx (tools/make-context {:principal principal/local-principal
                                  :sci-ctx (chat-context/sci-context-in cctx (:ctx room))
                                  :chat-ctx cctx :execution-ctx (:ctx room) :isolation :sci
                                  :tools {"clojure_eval" (tools/get-tool "clojure_eval")}})]
    (fn [code] (tools/execute "clojure_eval" {:code code} tctx))))

(defn- mcp-evaluator
  "`clojure_eval` in `room`'s sandbox, as an MCP client calls it
   (`dvergr.mcp.server/run-coding-tool`)."
  [daemon room]
  (let [run-coding-tool @(requiring-resolve 'dvergr.mcp.server/run-coding-tool)]
    (fn [code] (run-coding-tool daemon principal/local-principal nil room "clojure_eval" {:code code}))))

(defn evaluator
  "A function of SCI source that evaluates it in `room` and returns the
   value, or throws with the evaluation's error text."
  [env room]
  (let [raw (if (= :daemon (:variant env)) (mcp-evaluator (:daemon env) room) (sci-evaluator room))]
    (fn [code]
      (let [res (raw code)]
        (if (= :success (:type res))
          (get-in res [:metadata :value])
          (throw (ex-info (str "clojure_eval failed: " (or (:error res) (:content res)))
                          {:type ::eval-failed :result (dissoc res :metadata)})))))))

(def trial-grant
  "What a `:daemon` trial's fork is granted from the base room's wallet."
  100M)

(defn open-room!
  "The room a trial runs in: `{:room :close! :after-close}`. `:memory` and
   `:ledger` make a fresh top-level room; `:daemon` forks the daemon's base
   room (`:base` in `env`, funded) with `:isolation :ctx` and a grant of
   `trial-grant`, which is cheaper than provisioning a room per trial and
   gives a real messages store and workspace. `:after-close` returns the
   L-conserve violations once the room is closed: the grant came back."
  [env variant]
  (case variant
    :memory (let [room (memory-room)] {:room room :close! #(d/close-room! room) :after-close (constantly [])})
    :ledger (let [[room conn] (ledger-room)]
              {:room room :close! #(do (d/close-room! room) (kontor-governance/ungovern! conn))
               :after-close (constantly [])})
    :daemon (let [base (:base env)
                  before (resource/balance base)
                  room (d/fork-room base {:isolation :ctx :fork-opts {:grant {usd trial-grant}}})
                  wallet (forks/wallet-id (:id (d/fork-handle room)))]
              {:room room :close! #(d/discard room)
               :after-close (fn []
                              (let [state (:state (lifecycle/await-closed! base wallet settle-ms))
                                    after (resource/balance base)]
                                (cond-> []
                                  (not (#{:sealed :absent} state))
                                  (conj {:law :L-conserve :what "the trial fork's wallet did not close" :state state})
                                  (not= before after)
                                  (conj {:law :L-conserve :what "the base room's wallet did not get the trial's grant back"
                                         :before before :after after}))))})))

(defn- room-quiet
  "Close a trial's room and check that its world completes."
  [{:keys [room close! after-close]}]
  (let [w (:ctx room)
        closed (bounded answer-ms close!)]
    (cond
      (:timeout closed) [{:law :L-quiet :what "closing the trial's room did not return" :room (:id room)}]
      (:error closed) [{:law :L-quiet :what "closing the trial's room failed" :room (:id room)
                        :error (messages-of (:error closed))}]
      (not (spindel/await-complete w settle-ms false))
      (into [{:law :L-quiet :what "the room's world did not complete after it was closed" :room (:id room)}]
            (after-close))
      :else (after-close))))

;; ---------------------------------------------------------------------------
;; Agents a program hires. One roster, built from the same data on the host
;; and in SCI.

(defn- sci-program [body]
  {:kind :sci :source (str "(ns laws.program) " body) :entrypoint 'laws.program/main :args [] :timeout-ms 60000})

(def agent-defs
  "AgentDef data by kind. A task is `{:marker m :children [settlement …]}`."
  {:echo {:program {:kind :echo}}
   :scripted {:program {:kind :scripted :reply "scripted"}}
   :slow {:program {:kind :scripted :delay-ms 300 :reply "slow"}}
   :sci {:program (sci-program "(defn main [task] {:sci (:marker task)})")}
   :sci-throw {:program (sci-program (str "(defn main [task] (throw (ex-info \"" marker ": the candidate threw\" {:marker (:marker task)})))"))}
   :sci-parent
   {:program (sci-program
              (str "(require '[dvergr.agent :as agent]) "
                   "(defn main [task] "
                   "  (let [team (agent/make-agent (agent/roster {:id :laws-children}) {:id :child :tools #{} :sandbox #{} :program {:kind :echo}}) "
                   "        hs (mapv (fn [i s] (agent/hire! team :child {:task [(:marker task) i] :settlement s})) (range) (:children task))] "
                   "    (mapv #(:run/value @(agent/result-spin %)) hs)))"))}
   :sci-write {:program (sci-program "(defn main [task] (spit (str (:marker task) \".txt\") (:marker task)) {:wrote (:marker task)})")}
   ;; a Run in a workspace (`workspace-step`): returns the session var and
   ;; the file it found, then defines and writes its own marker, waits,
   ;; fails when asked
   :ws {:program (sci-program
                  (str "(require '[org.replikativ.spindel.core :refer [task await]] '[spindel.comb :refer [timer]]) "
                       "(defn main [t] "
                       "  (let [seen [(some-> (resolve 'user/laws-ws) deref) "
                       "              (when (:file? t) (try (slurp \"laws-ws.txt\") (catch Exception _ nil)))]] "
                       "    (when (pos? (:delay-ms t)) @(task (await (timer (:delay-ms t))))) "
                       "    (intern 'user 'laws-ws (:marker t)) "
                       "    (when (:file? t) (spit \"laws-ws.txt\" (:marker t))) "
                       "    (when (:fail? t) (throw (ex-info \"" marker ": the workspace Run failed\" {}))) "
                       "    seen))"))}})

(defn- agent-def [kind]
  (merge {:id kind :tools #{} :sandbox #{}} (agent-defs kind)))

(def team
  (reduce (fn [r kind] (roster/make-agent r (agent-def kind)))
          (roster/make-roster {:id :laws}) (keys agent-defs)))

(def ^:private sci-team-source
  (str "(require '[dvergr.agent :as agent]) "
       "(def laws-team (reduce agent/make-agent (agent/roster {:id :laws}) '"
       (pr-str (mapv agent-def (keys agent-defs))) "))"))

(defn expected-value
  "What a completed Run of `kind` returns for `task`."
  [kind task]
  (case kind
    :echo task
    (:scripted :slow) (:reply (:program (agent-defs kind)))
    :sci {:sci (:marker task)}
    :sci-parent (mapv (fn [i _] [(:marker task) i]) (range) (:children task))
    :sci-write {:wrote (:marker task)}
    nil))

;; ---------------------------------------------------------------------------
;; Run programs: generation

(def kinds-by-variant
  {:memory [:echo :scripted :slow :sci :sci-throw :sci-parent]
   :ledger [:echo :scripted :slow :sci :sci-throw :sci-parent]
   :daemon [:echo :scripted :slow :sci :sci-throw :sci-parent :sci-write]})

(defn- gen-hire [variant]
  (gen/hash-map :kind (gen/elements (kinds-by-variant variant))
                :settlement (gen/elements [:automatic :discard])
                :children (gen/vector (gen/elements [:automatic :discard]) 1 2)
                :fund (if (#{:ledger :daemon} variant) (gen/elements [0 0 5]) (gen/return 0))))

(defn- gen-step [variant]
  (gen/frequency
   [[6 (gen/tuple (gen/return :hire)
                  (gen/hash-map :via (gen/elements [:host :sci])
                                :hires (gen/vector (gen-hire variant) 1 3)))]
    [2 (gen/tuple (gen/return :cancel) gen/nat)]
    [2 (gen/tuple (gen/return :await) gen/nat)]]))

(defn- gen-fork [variant]
  (gen/tuple (gen/return :fork)
             (gen/hash-map :settle (gen/elements [:merge :discard])
                           :grant (if (#{:ledger :daemon} variant) (gen/elements [0 50]) (gen/return 0))
                           :forge? (if (= :daemon variant) (gen/elements [false false true]) (gen/return false))
                           :steps (gen/vector (gen-step variant) 0 2))))

(defn- gen-workspace [variant]
  (gen/tuple (gen/return :workspace)
             (gen/hash-map :via (gen/elements [:host :sci])
                           :runs (gen/vector (gen/hash-map :fail? (gen/elements [false false true])
                                                           :fund (if (= :ledger variant) (gen/elements [0 5]) (gen/return 0)))
                                             1 3)
                           :busy? gen/boolean
                           :end (gen/elements [:adopt :discard]))))

(def ^:private gen-siblings
  (gen/tuple (gen/return :siblings)
             (gen/hash-map :change (gen/elements [:before-settles :between-settles])
                           :order (gen/elements [[:a :b] [:b :a]])
                           :settle-a (gen/elements [:merge :merge :discard])
                           :settle-b (gen/elements [:merge :merge :discard]))))

(def gen-siblings-program
  "A `:daemon` Run program of one `[:siblings …]` step, the class of
   overlapping sibling forks whose merges once reverted their parent's
   writes (replikativ/yggdrasil#42)."
  (gen/hash-map :variant (gen/return :daemon) :steps (gen/vector gen-siblings 1)))

(defn gen-run-program
  "A Run program for one of `variants`: `{:variant v :steps [step …]}`, a
   step one of `[:hire {:via :host|:sci :hires [hire …]}]` (one evaluation
   hiring each Run), `[:cancel n]` (the n-th outstanding Run, mod their
   count), `[:await seed]` (await every outstanding Run, in an order drawn
   from seed; 0 is hiring order) and `[:fork {:settle :merge|:discard
   :grant m :steps […]}]` (a `:ctx` fork of the room, the steps in it,
   then its settlement), `[:workspace {:via :runs [{:fail? :fund} …]
   :busy? :end :adopt|:discard}]` (Runs in a workspace, `workspace-step`);
   on `:daemon` rooms also `[:siblings {…}]`, two overlapping sibling forks
   around a change of the parent (`siblings-step`)."
  [variants]
  (gen/bind (gen/elements variants)
            (fn [variant]
              (gen/hash-map :variant (gen/return variant)
                            :steps (gen/vector (gen/frequency (cond-> [[8 (gen-step variant)] [2 (gen-fork variant)]
                                                                       [2 (gen-workspace variant)]]
                                                                (= :daemon variant) (conj [2 gen-siblings])))
                                               1 4)))))

;; ---------------------------------------------------------------------------
;; Run programs: interpretation

(def terminal #{:completed :failed :cancelled})

(defn- record-of [room id]
  (try (run/run room id) (catch Throwable _ nil)))

(defn- settled? [r]
  (and (terminal (:run/status r)) (#{:merged :discarded} (:run/settlement-status r))))

(defn- violation [s v] (update s :violations conj v))

(defn- task-of [hire]
  {:marker (str marker "-m" (subs (str (random-uuid)) 0 8)) :children (:children hire)})

(defn- hire-opts [hire task]
  (cond-> {:task task :settlement (:settlement hire)}
    (pos? (:fund hire)) (assoc :resources {usd (bigdec (:fund hire))})))

(declare hire-step)

(defn- unfunded-hires
  "A5/B1 in a fork whose world inherited its ancestor's grant (`:funding
   :inherited`): a funded hire there is refused (it cannot spend its
   ancestor's grant), and the program goes on with the same hires unfunded."
  [s {:keys [hires] :as step} result]
  (let [msg (some-> (:error result) messages-of)]
    (if (and msg (str/includes? (str msg) "funds no Run"))
      (hire-step s (assoc step :hires (mapv #(assoc % :fund 0) hires)))
      (violation s {:law :A5 :what "a funded hire in a fork without a grant of its own was not refused"
                    :via (:via step) :error msg}))))

(defn- hire-step
  "One evaluation that hires each Run of `hires`."
  [{:keys [room eval env] :as s} {:keys [via hires] :as step}]
  (let [tasks (mapv task-of hires)
        n (count (:runs s))
        vars (mapv #(str "laws-h" (+ n %)) (range (count hires)))
        result
        (bounded answer-ms
                 (fn []
                   (if (= :host via)
                     (spindel/with-world (:ctx room)
                       (mapv (fn [hire task] (program/hire! room team (:kind hire) (hire-opts hire task)))
                             hires tasks))
                     (eval (str sci-team-source " "
                                (str/join " " (map (fn [v hire task]
                                                     (str "(def " v " (agent/hire! laws-team " (:kind hire)
                                                          " '" (pr-str (hire-opts hire task)) "))"))
                                                   vars hires tasks))
                                " [" (str/join " " (map #(str "(agent/run-id " % ")") vars)) "]")))))]
    (cond
      (:timeout result)
      (violation s {:law :L-answer :what "hiring did not return" :via via :hires hires})

      (and (= :inherited (:funding s)) (some #(pos? (:fund %)) hires))
      (do (wait-until answer-ms #(empty? (run/active-runs (:id room))))
          (unfunded-hires s step result))

      (:error result)
      (let [msg (messages-of (:error result))]
        ;; the hires before the refused one started Runs this step does not
        ;; record: they end before the program goes on (a fork's merge
        ;; refuses while a Run world in it is open)
        (wait-until answer-ms #(empty? (run/active-runs (:id room))))
        (if (some #(pos? (:fund %)) hires)
          (violation s {:law :L-conserve :what "a funded hire the room can afford was refused" :via via
                        :depth (:depth s) :fork? (or (pos? (:depth s)) (= :daemon (:variant env))) :error msg})
          (violation s {:law :L-answer :what "hiring failed" :via via :hires hires :error msg})))

      :else
      (let [outstanding (set (map :id (filter :outstanding? (:runs s))))
            recs (mapv (fn [hire task v x]
                         (let [id (if (= :host via) (program/run-id x) x)]
                           (merge (select-keys hire [:kind :settlement :fund])
                                  {:id id :task task :via via :outstanding? true :room room
                                   :depth (:depth s) :handle (when (= :host via) x) :var v})))
                       hires tasks vars (:value result))
            ids (set (map :id recs))]
        (update s :runs into (map #(assoc % :concurrent (disj (into outstanding ids) (:id %))) recs))))))

(defn- outstanding [s] (keep-indexed (fn [i r] (when (:outstanding? r) i)) (:runs s)))

(defn- cancel-step [{:keys [eval] :as s} n]
  (if-let [idxs (seq (outstanding s))]
    (let [i (nth idxs (mod n (count idxs)))
          {:keys [via var id room]} (get-in s [:runs i])
          r (bounded answer-ms #(if (= :host via)
                                  (program/cancel! room id)
                                  (eval (str "(agent/cancel! " var ")"))))]
      (cond-> (assoc-in s [:runs i :cancelled?] true)
        (:timeout r) (violation {:law :L-answer :what "cancel! did not return" :run id})
        (:error r) (violation {:law :L-answer :what "cancel! failed" :run id :error (messages-of (:error r))})))
    s))

(defn- check-result
  "L-answer for a Run: its result answered, consistent with its kind."
  [s {:keys [id kind task cancelled? depth]} r]
  (let [status (:run/status r)
        ok? (case status
              :completed (= (expected-value kind task) (:run/value r))
              :failed (or (= :sci-throw kind) cancelled?)
              :cancelled cancelled?
              false)]
    (cond-> s
      (not ok?) (violation {:law :L-answer :what "a Run's result does not match its program" :run id :depth depth
                            :kind kind :cancelled? cancelled? :result (select-keys r [:run/status :run/value :run/error])}))))

(defn- await-run [{:keys [eval] :as s} i]
  (let [{:keys [via handle var id room] :as rec} (get-in s [:runs i])
        r (bounded answer-ms #(if (= :host via)
                                (spindel/with-world (:ctx room) (deref handle))
                                (eval (str "(select-keys @(agent/result " var ") [:run/status :run/value :run/error])"))))
        s (assoc-in s [:runs i :outstanding?] false)]
    (cond
      (:timeout r) (violation s {:law :L-answer :what "a Run's result never arrived" :run id :kind (:kind rec)})
      (:error r) (violation s {:law :L-answer :what "awaiting a Run's result threw" :run id :error (messages-of (:error r))})
      :else (check-result s rec (:value r)))))

(defn- await-step [s seed]
  (let [idxs (vec (outstanding s))
        order (if (zero? seed) idxs
                  (let [l (java.util.ArrayList. ^java.util.Collection idxs)]
                    (java.util.Collections/shuffle l (java.util.Random. seed))
                    (vec l)))]
    (reduce await-run s order)))

(defn- children-of
  "The Runs `room` holds whose parent is one of `ids`, recursively."
  [room ids]
  (loop [found [] frontier (set ids)]
    (let [kids (filter #(frontier (:run/parent %)) (run/runs room))]
      (if (seq kids)
        (recur (into found kids) (set (map :run/id kids)))
        found))))

(defn- settlement-ok?
  "The settlement a Run's record must reach: a completed Run settles as its
   policy says, a failed or cancelled one is discarded."
  [policy r]
  (case (:run/status r)
    :completed (= (:run/settlement-status r) (if (= :discard policy) :discarded :merged))
    (:failed :cancelled) (= :discarded (:run/settlement-status r))
    false))

(defn- reject-stale-write!
  "The trial owns its reviews. Reject only an intact, unmerged addition
   after a sibling writer landed. The normal barrier still checks the
   final durable discard and that the rejected file never reached the room."
  [room mine {:keys [id kind task settlement]}]
  (when (and (= :sci-write kind) (= :automatic settlement)
             (= [:completed :review :parent-moved]
                ((juxt :run/status :run/settlement-status :run/settlement-reason) (record-of room id)))
             (some #(and (= :sci-write (:kind %))
                         (= :merged (:run/settlement-status (record-of room (:id %))))) mine))
    (when-let [fork (some #(when (= id (:run-id @(:meta %))) %) (d/unsettled-forks room))]
      (let [files (mapcat :files (vals (reviews/fork-diff fork)))
            {:keys [path before after]} (first files)]
        (when (and (= 1 (count files)) (= path (str (:marker task) ".txt"))
                   (nil? before) (:content after) (:ok? (reviews/discard! fork)))
          id)))))

(defn- settle-runs
  "L-terminal for the Runs of `room` this trial started, and their children:
   each is terminal and settled as its policy says once its result arrived
   (`settled-grace-ms`).
   Marks them checked."
  [s room]
  (let [mine (filter #(and (identical? room (:room %)) (not (:checked? %))) (:runs s))
        ids (map :id mine)
        kids (children-of room ids)
        rejected (set (keep #(reject-stale-write! room mine %) mine))
        expect (concat (map (fn [r] [(:id r) (:settlement r) r]) mine)
                       (map (fn [k] [(:run/id k) (or (:run/settlement-policy k) :automatic) {:id (:run/id k) :child? true :parent (:run/parent k)}]) kids))
        ;; hire! is durability-first: once it returned, the record exists
        recorded? (fn [[id]] (seq (record-of room id)))
        _ (wait-until settled-grace-ms #(every? (fn [[id :as e]] (or (not (recorded? e)) (settled? (record-of room id)))) expect))
        s (reduce (fn [s [id policy rec]]
                    (let [r (record-of room id)]
                      (cond
                        (empty? r)
                        (violation s {:law :L-terminal :what "a hired Run has no durable record" :run id
                                      :kind (:kind rec) :via (:via rec) :depth (:depth rec)})

                        (not (settled? r))
                        (violation s {:law :L-terminal :what "a Run whose result arrived is not terminal and settled"
                                      :run id :kind (:kind rec) :child? (:child? rec) :via (:via rec)
                                      :concurrent (count (:concurrent rec)) :depth (:depth rec)
                                      :record (select-keys r [:run/status :run/settlement-status])})
                        (rejected id)
                        (if (= [:completed :discarded :review-rejected]
                               ((juxt :run/status :run/settlement-status :run/settlement-reason) r))
                          s
                          (violation s {:law :L-terminal :what "a reviewed sibling did not record its rejection" :run id}))

                        (and (not (:child? rec)) (not (settlement-ok? policy r)))
                        (violation s {:law :L-terminal :what "a Run settled against its policy" :run id :policy policy
                                      :record (select-keys r [:run/status :run/settlement-status])})
                        :else s)))
                  s expect)]
    (update s :runs (fn [runs] (mapv #(if (identical? room (:room %)) (assoc % :checked? true) %) runs)))))

(defn- run-ids [room] (set (map :run/id (run/runs room))))
(defn- message-ids [room] (set (map :id (d/messages room {:limit 100000}))))

(defn- workspace-has? [eval file]
  (eval (str "(try (some? (slurp " (pr-str file) ")) (catch Exception _ false))")))

(defn- check-writes
  "L-isolation for Runs that write a workspace file: the file reaches the
   room iff the Run merged."
  [s room ids]
  (reduce (fn [s {:keys [id task kind]}]
            (if (and (= :sci-write kind) (ids id))
              (let [r (record-of room id)
                    merged? (= :merged (:run/settlement-status r))
                    seen (bounded answer-ms #(workspace-has? (:eval s) (str (:marker task) ".txt")))]
                (cond-> s
                  (and (:value seen) (not merged?))
                  (violation {:law :L-isolation :what "a Run that was not merged wrote into its room's workspace" :run id
                              :record (select-keys r [:run/status :run/settlement-status])})
                  (and (= :completed (:run/status r)) merged? (false? (:value seen)))
                  (violation {:law :L-isolation :what "a merged Run's workspace write is missing" :run id})))
              s))
          s (filter #(identical? room (:room %)) (:runs s))))

(declare run-steps)

(defn- barrier
  "Await every outstanding Run of the current room, then check that each
   settled (L-terminal) and what it wrote (L-isolation)."
  [s]
  (let [room (:room s)
        unchecked (set (keep #(when (and (identical? room (:room %)) (not (:checked? %))) (:id %)) (:runs s)))]
    (-> (await-step s 0)
        (settle-runs room)
        (check-writes room unchecked))))

(defn- terminal-records [room]
  (into {} (keep (fn [r] (when (terminal (:run/status r)) [(:run/id r) (:run/status r)]))) (run/runs room)))

(defn- run-fact?
  "Is message `m` a Run fact: a trigger or output addressed to the Run sink,
   recorded with its Run in the control room?"
  [m]
  (= program/run-sink (:to m)))

(defn- work-messages
  "The ids of `room`'s messages that are its work plane (not Run facts)."
  [room]
  (set (keep #(when-not (run-fact? %) (:id %)) (d/messages room {:limit 100000}))))

(defn- run-fact-runs
  "Run fact message id -> the Run whose output it is (nil for a trigger,
   which its Run's record names), for `room`'s messages."
  [room]
  (into {} (keep (fn [m] (when (run-fact? m) [(:id m) (get-in m [:metadata :run-id])])))
        (d/messages room {:limit 100000})))

(defn- await-wallets!
  "Wait for the wallets of the funded Runs of `s` hired in `room-id` or a fork
   below it to close; the states that did not."
  [s ledger-room room-id]
  (into [] (comp (filter #(and (pos? (:fund %)) (evidence/within? room-id (:id (:room %)))))
                 (map #(:state (lifecycle/await-closed! ledger-room (resource/run-wallet-id (:id %)) settle-ms)))
                 (remove #{:sealed :absent}))
        (:runs s)))

(defn- fork-step
  "Fork the room (`:ctx`), post a marker, run the steps in the fork, then
   merge or discard it (doc/worlds-and-forks.md, Two planes).
   L-isolation: a discard leaves the parent's work plane (its messages but
   the Run facts) as it was, and the evidence plane grew only by Runs whose
   world is the fork or below it, and their Run facts; a merge brings the
   fork's (on a store that branches, `:daemon`) and never moves a terminal
   Run back. A3: the fork's Runs stay in the parent's view, terminal, either
   way. A2: once the fork settled and the wallets of its funded Runs and its
   grant closed, the parent's funding wallet holds what it held before the
   fork (nothing here spends). A4 (`:forge?`, on a store that branches): a
   fork that wrote a Run record into its own store is refused the merge
   (`::evidence/evidence-in-settlement`) and is discarded instead."
  [{:keys [room env] :as s} {:keys [settle grant steps forge?]}]
  (let [s (barrier s)
        ;; a fork that inherited its ancestor's grant funds nothing
        ledger? (and (#{:ledger :daemon} (:variant env)) (not= :inherited (:funding s)))
        _ (when ledger? (await-wallets! s room (:id room)))
        before-msgs (work-messages room)
        before-facts (run-fact-runs room)
        before-runs (run-ids room)
        before-terminal (terminal-records room)
        funds-before (when ledger? (resource/balance room))
        forked (bounded answer-ms #(d/fork-room room (cond-> {:isolation :ctx}
                                                       (pos? grant) (assoc :fork-opts {:grant {usd (bigdec grant)}}))))]
    (if-not (:value forked)
      (violation s {:law :L-answer :what "fork-room did not return a fork" :error (some-> (:error forked) messages-of)})
      (let [fork (:value forked)
            mark (d/post! fork (d/message :laws :all (str marker " fork marker")))
            inner (-> (assoc s :room fork :eval (evaluator env fork) :depth (inc (:depth s))
                             :funding (cond (pos? grant) :granted
                                            (#{:granted :inherited} (:funding s)) :inherited
                                            :else (:funding s)))
                      (run-steps steps)
                      barrier)
            fork-runs (run-ids fork)
            fork-terminal (terminal-records fork)
            forged? (and forge? (= :daemon (:variant env)))
            refused (when (and forged? (= :merge settle))
                      (bounded answer-ms #(d/merge-room room (assoc fork :store (evidence/store-of room)))))
            settle (if forged? :discard settle)
            settled (bounded answer-ms #(if (= :merge settle) (d/merge-room room fork) (d/discard fork)))
            s (-> (assoc inner :room room :eval (:eval s) :depth (:depth s) :funding (:funding s))
                  (update :forks conj {:settle settle :grant grant :fork (:id fork) :forged? forged? :refusal-expected? (boolean refused)}))]
        (cond
          (:timeout settled) (violation s {:law :L-answer :what "settling the fork did not return" :settle settle})
          (:error settled) (violation s {:law :L-answer :what "settling the fork failed" :settle settle
                                         :error (messages-of (:error settled))})
          :else
          (let [after-msgs (work-messages room)
                after-runs (run-ids room)
                added-runs (remove before-runs after-runs)
                added-facts (remove (set (keys before-facts)) (keys (run-fact-runs room)))
                fact-runs (run-fact-runs room)
                fork-tagged? (fn [id] (let [r (record-of room id)]
                                        (or (evidence/within? (:id fork) (:run/world r))
                                            (evidence/within? (:id fork) (:run/room r)))))
                reverted (into {} (keep (fn [[id st]]
                                          (let [now (:run/status (record-of room id))]
                                            (when (and (contains? after-runs id) (not (terminal now))) [id [st now]]))))
                               (merge before-terminal (when (= :merge settle) fork-terminal)))
                not-kept (remove #(terminal (:run/status (record-of room %))) fork-runs)
                grant-state (when (pos? grant)
                              (:state (lifecycle/await-closed! room (forks/wallet-id (:id (d/fork-handle fork))) settle-ms)))
                open-wallets (when (#{:ledger :daemon} (:variant env)) (await-wallets! s room (:id fork)))
                funds-after (when ledger? (resource/balance room))]
            (cond-> s
              (and refused (not= ::evidence/evidence-in-settlement (:type (ex-data (:error refused)))))
              (violation {:law :A4 :what "a fork carrying a control store was not refused the merge"
                          :outcome (if (:error refused) (messages-of (:error refused)) refused)})
              (and (= :discard settle) (not= before-msgs after-msgs))
              (violation {:law :L-isolation :what "a discarded fork changed its parent's work plane"
                          :added (count (remove before-msgs after-msgs)) :removed (count (remove after-msgs before-msgs))})
              (and (= :discard settle) (not-every? fork-tagged? added-runs))
              (violation {:law :L-isolation :what "a discarded fork added Runs to the evidence plane that are not its own"
                          :added (remove fork-tagged? added-runs)})
              (and (= :discard settle)
                   (not-every? #(or (contains? (set added-runs) (get fact-runs %))
                                    (contains? (set (map (comp :run/trigger (partial record-of room)) added-runs)) %))
                               added-facts))
              (violation {:law :L-isolation :what "a discarded fork added Run facts that are not its Runs'"
                          :added (count added-facts)})
              (and (= :merge settle) (= :daemon (:variant env)) (not (contains? after-msgs (:id mark))))
              (violation {:law :L-isolation :what "a merged fork's message is missing in its parent"})
              (not (every? after-runs fork-runs))
              (violation {:law :A3 :what "a settled fork's Runs are missing in its parent's view" :settle settle
                          :missing (remove after-runs fork-runs)})
              (seq not-kept)
              (violation {:law :A3 :what "a settled fork's Runs are not terminal" :settle settle :runs (vec not-kept)})
              (seq reverted)
              (violation {:law :L-terminal :what "a terminal Run is no longer terminal after a merge" :runs reverted})
              (and grant-state (not (#{:sealed :absent} grant-state)))
              (violation {:law :L-conserve :what "a fork's wallet did not close" :state grant-state})
              (seq open-wallets)
              (violation {:law :L-conserve :what "a funded Run's wallet in a fork did not close" :states open-wallets})
              (and ledger? (not= funds-before funds-after))
              (violation {:law :A2 :what "the parent's funds changed across a fork's settlement" :settle settle
                          :grant grant :before funds-before :after funds-after}))))))))

(defn- kb-id [room]
  (first (filter #(str/starts-with? % "room-kb-") (keys (systems/metas (:ctx room))))))

(defn- kb-entity [db id]
  (dh/q '[:find (pull ?e [:entity/id :entity/summary]) . :in $ ?id :where [?e :entity/id ?id]] db id))

(defn- kb-edit! [room tx]
  (let [w (:ctx room) sid (kb-id room)
        edit (fn [child] (systems/edit! child sid (fn [writer] (dh/transact writer tx) :ok)))]
    (if (d/fork-handle room) (edit w) (systems/host-edit! w edit))))

(defn- kb-put! [room id summary]
  (kb-edit! room [{:entity/id id :entity/title (str marker "-" id) :entity/type :law
                   :entity/summary summary}]))

(defn- merge-addition!
  "Only the new entity in this program can be resolved without a conflict."
  [parent source id]
  (let [sid (kb-id parent)
        resolve! (fn [{changed :sid :keys [before after target writer]}]
                   (when-not (and (= sid changed) (not (kb-entity before id)) (not (kb-entity target id))
                                  (= "fork" (:entity/summary (kb-entity after id))))
                     (throw (ex-info "Unexpected overlapping change" {:system changed})))
                   (dh/transact writer [(dh/pull after [:entity/id :entity/title :entity/type :entity/summary]
                                                 [:entity/id id])]))
        prepared (reviews/prepare! parent source (reviews/state-token source) resolve!)]
    (try
      (when-not (= "fork" (systems/read! (:ctx prepared) sid #(:entity/summary (kb-entity % id))))
        (throw (ex-info "Prepared fork lost the proposed addition" {})))
      (let [result (reviews/merge! prepared :expect-state (reviews/state-token prepared))]
        (when-not (:ok? result) (throw (ex-info "Prepared fork refused" result))))
      (finally
        (when (= :open (d/fork-status prepared)) (d/discard prepared))
        (d/discard source)))))

(defn- siblings-step
  "Overlapping sibling forks (`:daemon` rooms, whose stores branch): fork A;
   the parent adds two KB entities; fork B; each fork writes an entity of
   its own; the forks settle in `order`, and the parent changes its stores
   (updates the one entity, retracts the other, adds a third, posts a
   message) either before both settlements or between them (`:change`).
   L-isolation: the parent's change survives every settlement (an updated
   value is not reverted, a retracted entity is not resurrected), a merged
   fork's entity arrives and a discarded fork's does not."
  [{:keys [room] :as s} {:keys [change order settle-a settle-b] :as step}]
  (let [s (barrier s)
        [kept gone added] (repeatedly 3 random-uuid)
        fork! #(:value (bounded answer-ms (fn [] (d/fork-room room {:isolation :ctx}))))
        change! #(do (kb-put! room kept "after")
                     (kb-edit! room [[:db/retractEntity [:entity/id gone]]])
                     (kb-put! room added "after")
                     (:id (d/post! room (d/message :laws :all (str marker " between the forks")))))
        a (fork!)
        _ (do (kb-put! room kept "before") (kb-put! room gone "before"))
        b (fork!)
        forks {:a [a settle-a (random-uuid)] :b [b settle-b (random-uuid)]}
        settle! (fn [k]
                  (let [[f settle id] (forks k)
                        r (bounded answer-ms #(if (= :merge settle) (merge-addition! room f id) (d/discard f)))]
                    [k settle (or (some-> (:error r) messages-of) (when (:timeout r) :timeout))]))]
    (if-not (and a b)
      (violation s {:law :L-answer :what "fork-room did not return a fork"})
      (let [_ (doseq [[f _ id] (vals forks)] (kb-put! f id "fork"))
            msg (when (= :before-settles change) (change!))
            first-outcome (settle! (first order))
            msg (or msg (change!))
            outcomes [first-outcome (settle! (second order))]
            failed (filter last outcomes)
            seen (fn [id] (systems/read! (:ctx room) (kb-id room) #(kb-entity % id)))
            program {:siblings step}]
        (cond-> s
          (seq failed)
          (violation {:law :L-answer :what "settling a sibling fork failed" :outcomes failed :step program})
          (not= "after" (:entity/summary (seen kept)))
          (violation {:law :L-isolation :what "a sibling's settlement reverted the parent's update"
                      :value (:entity/summary (seen kept)) :step program})
          (some? (seen gone))
          (violation {:law :L-isolation :what "a sibling's settlement resurrected an entity the parent retracted"
                      :step program})
          (nil? (seen added))
          (violation {:law :L-isolation :what "a sibling's settlement lost an entity the parent added" :step program})
          (not (contains? (message-ids room) msg))
          (violation {:law :L-isolation :what "a sibling's settlement lost the parent's message" :step program})
          (and (empty? failed)
               (not-every? (fn [[_ settle id]] (= (= :merge settle) (some? (seen id)))) (vals forks)))
          (violation {:law :L-isolation :what "a fork's own write is not where its settlement put it" :step program
                      :present (into {} (map (fn [[k [_ settle id]]] [k [settle (some? (seen id))]]) forks))}))))))

(defn- ws-file
  "The workspace file `workspace-step` writes, as `room`'s evaluator sees it."
  [eval]
  (eval "(try (slurp \"laws-ws.txt\") (catch Exception _ nil))"))

(defn- ws-hire
  "Hire the `:ws` agent into its default workspace in `room` with `task`:
   a function returning the Run's result (`:run/id :run/status :run/value
   :run/settlement-status`)."
  [{:keys [room eval]} via task fund]
  (let [opts (cond-> {:task task :workspace :default}
               (pos? fund) (assoc :resources {usd (bigdec fund)}))]
    (if (= :host via)
      (let [h (spindel/with-world (:ctx room) (program/hire! room team :ws opts))]
        #(select-keys (spindel/with-world (:ctx room) @h)
                      [:run/id :run/status :run/value :run/settlement-status :run/error]))
      (let [v (str "laws-ws-" (subs (str (random-uuid)) 0 8))]
        (eval (str sci-team-source " (def " v " (agent/hire! laws-team :ws '" (pr-str opts) ")) nil"))
        #(eval (str "(select-keys @(agent/result " v ") "
                    "[:run/id :run/status :run/value :run/settlement-status :run/error])"))))))

(defn- workspace-step
  "Runs of the `:ws` agent, one after another, in its default workspace of
   the room (doc/runs.md, Runs in a workspace), then the workspace adopted
   or discarded. Each Run returns the session var and the file it found,
   then defines and writes its own marker; `:fail?` Runs throw after that.
   W1: a failed Run leaves its workspace as it was. W2: a completed Run
   finds the session and file the last completed Run left. W3 (`:busy?`):
   a hire while a Run is active in the workspace is refused. Isolation and
   W5: nothing of the workspace reaches the room before adoption; adoption
   brings the file and never the session."
  [{:keys [room env eval depth] :as s} {:keys [via runs busy? end] :as step}]
  (let [s (barrier s)
        file? (= :daemon (:variant env))
        trunk (fn [] (when file? (:value (bounded answer-ms #(ws-file eval)))))
        before (trunk)
        task (fn [run delay-ms] {:marker (str marker "-w" (subs (str (random-uuid)) 0 8)) :fail? (boolean (:fail? run))
                                 :file? file? :delay-ms delay-ms})
        ;; a fork that inherited its ancestor's grant funds nothing (A5)
        fund (fn [run] (if (= :inherited (:funding s)) 0 (:fund run 0)))
        record (fn [s r run] (update s :runs conj {:id (:run/id r) :kind :ws :fund (fund run) :room room :via via
                                                   :depth depth :settlement :automatic :checked? true}))
        hire (fn [s run delay-ms]
               (let [t (task run delay-ms)
                     started (bounded answer-ms #(ws-hire s via t (fund run)))]
                 (if-let [err (or (:error started) (when (:timeout started) :timeout))]
                   [(violation s {:law :L-answer :what "hiring into a workspace failed" :via via
                                  :error (if (keyword? err) err (messages-of err)) :step step})
                    nil t]
                   [s (:value started) t])))
        finish (fn [[_ {:keys [seen failed]}] run [s' await-result t]]
                 (let [r (when await-result (bounded answer-ms await-result))]
                   (cond
                     (nil? await-result) [s' {:seen seen :failed failed}]
                     (:timeout r) [(violation s' {:law :L-answer :what "a workspace Run's result never arrived" :step step})
                                   {:seen seen :failed failed}]
                     (:error r) [(violation s' {:law :L-answer :what "awaiting a workspace Run threw"
                                                :error (messages-of (:error r)) :step step})
                                 {:seen seen :failed failed}]
                     :else
                     (let [r (:value r)
                           s' (record s' r run)]
                       (if (:fail? run)
                         [(cond-> s'
                            (not= [:failed :discarded] [(:run/status r) (:run/settlement-status r)])
                            (violation {:law :W1 :what "a failing workspace Run did not fail and get discarded"
                                        :record (dissoc r :run/value) :step step}))
                          {:seen seen :failed (conj failed (:marker t))}]
                         (let [got (:run/value r)]
                           [(cond-> s'
                              (not= [:completed :merged] [(:run/status r) (:run/settlement-status r)])
                              (violation {:law :W2 :what "a workspace Run did not complete and fast-forward its workspace"
                                          :record (dissoc r :run/value) :step step})
                              (and (= :completed (:run/status r)) (not= seen got))
                              (violation {:law (if (some (set failed) got) :W1 :W2)
                                          :what (if (some (set failed) got)
                                                  "a workspace Run found what a failed Run left"
                                                  "a workspace Run did not find what the last completed Run left")
                                          :expected seen :found got :step step}))
                            {:seen (if (= [:completed :merged] [(:run/status r) (:run/settlement-status r)])
                                     [(:marker t) (when file? (:marker t))]
                                     seen)
                             :failed failed}]))))))
        ;; W3: a second hire while the first waits is refused
        [s state] (if-not busy?
                    [s {:seen [nil before] :failed []}]
                    (let [slow {:fail? false :fund 0}
                          [s handle :as started] (hire s slow 1500)
                          second (bounded answer-ms #(ws-hire s via (task slow 0) 0))
                          s (cond
                              (nil? handle) s
                              (:value second)
                              (violation s {:law :W3 :what "a second Run was admitted while the workspace's Run was active"
                                            :step step})
                              (not (str/includes? (str (some-> (:error second) messages-of)) "one at a time"))
                              (violation s {:law :W3 :what "a hire into a busy workspace failed otherwise than refused"
                                            :error (some-> (:error second) messages-of) :step step})
                              :else s)]
                      (finish [s {:seen [nil before] :failed []}] slow started)))
        [s {:keys [seen]}] (reduce (fn [acc run] (finish acc run (hire (first acc) run 0))) [s state] runs)
        w (first (filter :workspace/default? (workspace/workspaces room)))
        s (cond-> s
            (and file? (not= before (trunk)))
            (violation {:law :L-isolation :what "a workspace's file reached its room before adoption" :step step}))]
    (if-not w
      s
      (let [ended (bounded answer-ms #(if (= :adopt end) (workspace/adopt! w) (workspace/discard! w)))
            ok? (cond (or (:error ended) (:timeout ended)) false
                      (= :adopt end) (:ok? (:value ended))
                      :else true)]
        (cond-> s
          (not ok?)
          (violation {:law :L-answer :what "ending a workspace failed" :end end :step step
                      :error (or (some-> (:error ended) messages-of) (:timeout ended) (:value ended))})
          (and ok? file? (= :adopt end) (not= (or (second seen) before) (trunk)))
          (violation {:law :L-isolation :what "an adopted workspace's file is not in its room" :step step
                      :expected (or (second seen) before) :found (trunk)})
          (and ok? file? (= :discard end) (not= before (trunk)))
          (violation {:law :L-isolation :what "a discarded workspace's file reached its room" :step step})
          (and ok? (some? (:value (bounded answer-ms #(eval "(some-> (resolve 'user/laws-ws) deref)")))))
          (violation {:law :W5 :what "a workspace's session reached its room's" :step step}))))))

(defn run-steps [s steps]
  (reduce (fn [s [op arg]]
            (case op
              :hire (hire-step s arg)
              :cancel (cancel-step s arg)
              :await (await-step s arg)
              :fork (fork-step s arg)
              :siblings (siblings-step s arg)
              :workspace (workspace-step s arg)))
          s steps))

(defn- check-conserved
  "L-conserve: once every funded Run of `room` settled, its wallet closes;
   with `minted`, the root wallet then holds what was minted."
  [s room minted]
  (let [funded (filter #(and (pos? (:fund %)) (identical? room (:room %))) (:runs s))
        states (mapv #(:state (lifecycle/await-closed! room (resource/run-wallet-id (:id %)) settle-ms)) funded)
        balance (when minted (resource/balance room))]
    (cond-> s
      (not (every? #{:sealed :absent} states))
      (violation {:law :L-conserve :what "a funded Run's wallet did not close" :states states})
      (and minted (not= {usd minted} balance))
      (violation {:law :L-conserve :what "the root wallet does not hold what was minted after quiescence"
                  :minted minted :balance balance}))))

(defn- check-quiet
  "L-quiet: once every result arrived, no Run of the room is active."
  [s room]
  (let [active (wait-until settled-grace-ms #(empty? (run/active-runs (:id room))))]
    (cond-> s
      (not active) (violation {:law :L-quiet :what "Runs are still active after the program"
                               :active (mapv :run/id (run/active-runs (:id room)))}))))

(defn run-program!
  "Interpret a Run program in a fresh trial room (`open-room!`): the
   observation `{:program :runs :forks :violations}`."
  [env {:keys [variant steps] :as prog}]
  (let [env (assoc env :variant variant)
        [obs errors]
        (call-capturing-errors
         (fn []
           (let [opened (open-room! env variant)
                 room (:room opened)]
             (try
               (let [s (-> {:env env :room room :eval (evaluator env room) :depth 0
                            :runs [] :violations [] :forks []
                            ;; where a top-level Run is funded from: the
                            ;; room's root, or the :daemon trial fork's grant
                            :funding (if (= :daemon variant) :granted :root)}
                           (run-steps steps)
                           barrier
                           (check-quiet room)
                           (check-conserved room (when (= :ledger variant) ledger-minted)))]
                 (update s :violations into (room-quiet opened)))
               (catch Throwable t
                 (try ((:close! opened)) (catch Throwable _ nil))
                 {:violations [{:law :L-answer :what "the interpreter threw" :error (messages-of t)}]})))))]
    (-> (select-keys obs [:violations :forks])
        (assoc :program prog
               :runs (mapv #(select-keys % [:id :kind :settlement :via :depth :fund :cancelled? :concurrent]) (:runs obs)))
        (update :violations into (map (fn [e] {:law :L-quiet :what "an unintended error was logged" :log e})
                                      (let [refusals (into #{} (keep #(when (:refusal-expected? %) (:fork %))) (:forks obs))]
                                        ;; A4 deliberately asks for a merge that must be refused.
                                        (remove #(and (= :dvergr/merge-failed (:id %))
                                                      (contains? refusals (get-in % [:data :fork]))
                                                      (str/includes? (str (get-in % [:data :error])) "carries evidence"))
                                                (unintended-errors errors))))))))

;; ---------------------------------------------------------------------------
;; Ask programs: requests to participants, some of whose handlers throw

(def participants
  "Participant behaviours. A message whose content is \"boom\" makes the
   throwing ones throw, synchronously in `on-message` or in its task."
  {:ok-sync (fn [_ msg] (spindel/task {:to (:from msg) :content (str "ok:" (:content msg))}))
   :ok-async (fn [_ msg] (spindel/task (spindel/sleep 20) {:to (:from msg) :content (str "ok:" (:content msg))}))
   :throw-sync (fn [_ msg]
                 (when (= "boom" (:content msg)) (throw (ex-info (str marker ": on-message threw") {})))
                 (spindel/task {:to (:from msg) :content (str "ok:" (:content msg))}))
   :throw-async (fn [_ msg]
                  (spindel/task
                   (when (= "boom" (:content msg)) (throw (ex-info (str marker ": the handler's task threw") {})))
                   {:to (:from msg) :content (str "ok:" (:content msg))}))})

(def throwers #{:throw-sync :throw-async})

(def ^:private gen-request
  (gen/let [mode (gen/elements [:ask :fan-out :race :quorum])
            targets (gen/fmap (comp vec distinct) (gen/vector (gen/elements (keys participants)) 1 3))
            boom? gen/boolean
            n (gen/choose 1 3)]
    {:mode mode :targets (if (= :ask mode) [(first targets)] targets)
     :boom? boom? :n (min n (count targets))}))

(def gen-ask-program
  "`{:batches [[request …] …]}`: the requests of a batch are made
   concurrently, the batches one after the other. A request is `{:mode
   :ask|:fan-out|:race|:quorum :targets [id …] :boom? bool :n quorum}`."
  (gen/hash-map :batches (gen/vector (gen/vector gen-request 1 3) 1 4)))

(defn- request [room {:keys [mode targets boom? n]}]
  (let [spec {:content (if boom? "boom" "ping")}]
    (case mode
      :ask (d/ask room (first targets) spec)
      :fan-out (d/fan-out room targets spec)
      :race (d/race room targets spec)
      :quorum (d/quorum room targets spec n))))

(defn- reply? [m] (and (map? m) (string? (:content m)) (str/starts-with? (:content m) "ok:")))

(defn- answer-ok?
  "R1: a request answers with the replies its mode promises, or fails with
   a handler's error; it fails only when a handler it reached threw."
  [{:keys [mode targets boom? n]} [tag v]]
  (let [may-fail? (and boom? (some throwers targets))]
    (case tag
      :error (boolean (and may-fail? (intended? (messages-of v))))
      :ok (case mode
            (:ask :race) (and (reply? v) (contains? (set targets) (:from v)))
            :fan-out (and (= (count targets) (count v)) (every? reply? v) (= (set targets) (set (map :from v))))
            :quorum (and (= n (count v)) (every? reply? v) (every? (set targets) (map :from v)))))))

(defn- run-batch [room batch]
  (spindel/with-world (:ctx room)
    (let [c (spindel/spin
             (spindel/await-all
              (mapv (fn [req]
                      (spindel/spin (try (let [v (spindel/await (request room req))] [:ok v])
                                         (catch Throwable t [:error t]))))
                    batch)))]
      (spindel/value c answer-ms ::timeout))))

(defn run-ask-program!
  "Interpret an ask program in a fresh memory room with every participant of
   `participants` joined. L-answer: each request answers as `answer-ok?`
   says, within `answer-ms`; L-alive: afterwards every participant still
   replies; L-quiet: only intended errors were logged and the room's world
   completes once closed."
  [{:keys [batches] :as prog}]
  (let [[violations errors]
        (call-capturing-errors
         (fn []
           (let [room (memory-room)
                 opened {:room room :close! #(d/close-room! room) :after-close (constantly [])}]
             (try
               (spindel/with-world (:ctx room)
                 (doseq [[id f] participants] (d/join room (d/participant {:id id :on-message f}))))
               (let [answered (reduce (fn [vs batch]
                                        (let [rs (run-batch room batch)]
                                          (if (= ::timeout rs)
                                            (conj vs {:law :L-answer :what "a batch of requests did not answer" :batch batch})
                                            (into vs (keep (fn [[req r]]
                                                             (when-not (answer-ok? req r)
                                                               {:law :L-answer :what "a request answered against its mode"
                                                                :request req :answer (if (= :error (first r)) [:error (messages-of (second r))] r)})))
                                                  (map vector batch rs)))))
                                      [] batches)
                     alive (let [rs (run-batch room (mapv (fn [id] {:mode :ask :targets [id] :boom? false :n 1}) (keys participants)))]
                             (if (= ::timeout rs)
                               [{:law :L-alive :what "a participant no longer replies (timed out)"}]
                               (keep (fn [[id [tag v]]]
                                       (when-not (and (= :ok tag) (reply? v))
                                         {:law :L-alive :what "a participant no longer replies" :participant id
                                          :answer (if (= :error tag) (messages-of v) v)}))
                                     (map vector (keys participants) rs))))]
                 (-> answered (into alive) (into (room-quiet opened))))
               (catch Throwable t
                 (try (d/close-room! room) (catch Throwable _ nil))
                 [{:law :L-answer :what "the interpreter threw" :error (messages-of t)}])))))]
    {:program prog
     :violations (into (vec violations)
                       (map (fn [e] {:law :L-quiet :what "an unintended error was logged" :log e})
                            (unintended-errors errors)))}))

;; ---------------------------------------------------------------------------
;; Resident programs: a live program changed while it runs

(def ^:private resident-source
  (str "(require '[org.replikativ.spindel.core :as sp] '[room :as room]) "
       "(def pref (sp/spin (latest (sp/track preference)))) "
       "(sp/task "
       " (loop [xs inbox n initial] "
       "  (when-let [[event tail] (sp/await xs)] "
       "   (case (:op event) "
       "     :fail (throw (ex-info \"" marker ": the resident's step threw\" {:id (:id event)})) "
       "     :hang (sp/sleep 600000) "
       "     (let [p (sp/await pref) v (inc n)] "
       "       (room/commit (:id event) v {:state v :pref p :valid (not= :bad (:op event))}) "
       "       (recur tail v))))))"))

(def ^:private resident-grant {:room :laws :actor :resident :operations {}})

(defn- validate-result! [r]
  (when-not (:valid r) (throw (ex-info (str marker ": the result check refused") {:result r}))))

(def ^:private gen-overrides
  "What a successor's opts name: nothing (inherit), a preference (nil
   included: an explicit reset) and/or a timeout."
  (gen/let [pref? gen/boolean pref (gen/elements [:p1 :p2 nil])
            timeout? gen/boolean timeout (gen/elements [200 400])]
    (cond-> {} pref? (assoc :preference pref) timeout? (assoc :timeout-ms timeout))))

(def ^:private gen-resident-step
  (gen/frequency [[6 (gen/tuple (gen/return :step) (gen/frequency [[6 (gen/return :ok)] [2 (gen/return :fail)]
                                                                   [2 (gen/return :bad)] [1 (gen/return :hang)]]))]
                  [2 (gen/tuple (gen/return :prefer) (gen/elements [:p1 :p2 :p3]))]
                  [2 (gen/tuple (gen/return :replace) gen-overrides)]]))

(def gen-resident-program
  "`{:steps [...]}` of `[:step :ok|:fail|:bad|:hang]`, `[:prefer v]`,
   `[:replace overrides]` and `[:fork overrides [step …]]`. The resident
   opens with preference :p0, timeout 300 ms and a result check."
  (gen/hash-map :steps (gen/vector (gen/frequency [[8 gen-resident-step]
                                                   [2 (gen/tuple (gen/return :fork) gen-overrides
                                                                 (gen/vector gen-resident-step 0 3))]])
                                   1 8)))

(defn- resident-step
  "Step `r` with `op` and compare with the model `m` (`:state :pref
   :timeout`): violations."
  [r m op after-failure?]
  (let [t0 (System/currentTimeMillis)
        out (bounded answer-ms #(resident/step! r {:id (random-uuid) :op op}))
        ms (- (System/currentTimeMillis) t0)
        law (if after-failure? :L-alive :L-answer)
        config (select-keys @(:config r) [:preference :timeout-ms])]
    (cond-> []
      (not= {:preference (:pref m) :timeout-ms (:timeout m)} config)
      (conj {:law :L-successor :what "the resident's configuration is not what its history set" :op op
             :expected {:preference (:pref m) :timeout-ms (:timeout m)} :actual config})

      (:timeout out)
      (conj {:law (if (= :hang op) :L-successor law) :what "a step did not answer" :op op})

      (and (:value out) (not= op :ok))
      (conj {:law :L-successor :what "a step that must fail answered" :op op :answer (:value out)})

      (and (= :ok op) (:value out) (not= {:state (inc (:state m)) :pref (:pref m) :valid true} (:value out)))
      (conj {:law (if (= (:pref m) (:pref (:value out))) law :L-successor)
             :what "a step answered against the model" :expected {:state (inc (:state m)) :pref (:pref m)} :answer (:value out)})

      (and (:error out) (= :ok op))
      (conj {:law law :what "a step failed" :error (messages-of (:error out))})

      (and (:error out) (#{:fail :bad} op) (not (intended? (messages-of (:error out)))))
      (conj {:law (if (= :bad op) :L-successor :L-answer) :what "a step failed with another error than its own" :op op
             :error (messages-of (:error out))})

      (and (:error out) (= :hang op)
           (not (and (= :dvergr.room.delivery/timeout (:type (ex-data (:error out))))
                     (<= (- (:timeout m) 20) ms (+ (:timeout m) 5000)))))
      (conj {:law :L-successor :what "a hanging step was not stopped by the resident's timeout" :expected-ms (:timeout m)
             :ms ms :error (messages-of (:error out))}))))

(defn- run-resident-steps [r model steps]
  (reduce (fn [[m vs prev-failed?] [op a b]]
            (case op
              :step (let [v (resident-step r m a prev-failed?)]
                      [(cond-> m (and (= :ok a) (empty? v)) (update :state inc)) (into vs v) (not= :ok a)])
              :prefer (do (resident/prefer! r a) [(assoc m :pref a) vs prev-failed?])
              :replace (let [rev (:revision m)]
                         (resident/replace! r rev (merge {:source (str resident-source " ;; v" (inc rev))
                                                          :revision (inc rev) :grant resident-grant}
                                                         a))
                         [(cond-> (update m :revision inc)
                            (contains? a :preference) (assoc :pref (:preference a))
                            (contains? a :timeout-ms) (assoc :timeout (:timeout-ms a)))
                          vs prev-failed?])
              :fork (let [child (resident/fork! r (merge {:grant resident-grant} a))
                          cm (cond-> m
                               (contains? a :preference) (assoc :pref (:preference a))
                               (contains? a :timeout-ms) (assoc :timeout (:timeout-ms a)))
                          [_ cvs] (try (run-resident-steps child cm b)
                                       (finally (resident/close! child)))]
                      [m (into vs (map #(assoc % :in-fork? true) cvs)) prev-failed?])))
          [model [] false] steps))

(defn run-resident-program!
  "Interpret a resident program on a resident opened with preference :p0,
   timeout 300 ms and a result check, and compare every step with the
   model of what prefer!/replace!/fork! set (L-successor), every answer with
   the model (L-answer, L-alive after a failed step)."
  [{:keys [steps] :as prog}]
  (let [[violations errors]
        (call-capturing-errors
         (fn []
           (let [r (resident/open! {:source resident-source :initial 0 :revision 0 :preference :p0
                                    :timeout-ms 300 :validate-result! validate-result! :grant resident-grant})]
             (try (second (run-resident-steps r {:state 0 :pref :p0 :timeout 300 :revision 0} steps))
                  (catch Throwable t [{:law :L-answer :what "the interpreter threw" :error (messages-of t)}])
                  (finally (resident/close! r))))))]
    {:program prog
     :violations (into (vec violations)
                       (map (fn [e] {:law :L-quiet :what "an unintended error was logged" :log e})
                            (unintended-errors errors)))}))

;; ---------------------------------------------------------------------------
;; Experiment programs: a child experiment run from the room's REPL

(def ^:private candidate-sources
  {:answers "(ns cand) (defn run [task] (:case task))"
   :crashes (str "(ns cand) (defn run [task] (throw (ex-info \"" marker ": the candidate crashed\" {})))")})

(def gen-experiment-program
  "`{:candidates [:answers|:crashes …] :cases n :parallelism p}`: a crashing
   candidate is always among them."
  (gen/hash-map :candidates (gen/elements [[:crashes] [:answers :crashes] [:crashes :answers]])
                :cases (gen/choose 1 2)
                :parallelism (gen/choose 1 2)))

(defn- experiment-source [{:keys [candidates cases parallelism]}]
  (str "(require '[dvergr.agent :as agent]) "
       "(let [team (reduce agent/make-agent (agent/roster {:id :laws-candidates}) '"
       (pr-str (mapv (fn [c] {:id c :tools #{} :sandbox #{}
                              :program {:kind :sci :source (candidate-sources c) :entrypoint 'cand/run :timeout-ms 20000}})
                     candidates))
       ") envs (mapv (fn [i] (agent/environment {:id (keyword \"laws\" (str \"case-\" i)) :task {:case i}"
       " :verifier {:id :workflow/completion :version 1} :limits {:timeout-ms 30000}"
       " :world {:isolation :ctx :settlement :discard}})) (range " cases "))"
       " exp (agent/experiment {:id :laws/experiment :dataset (agent/dataset {:id :laws/cases :environments envs})"
       " :candidates (mapv #(agent/lookup team %) " (pr-str candidates) ") :repetitions 1})"
       " r @(agent/run-experiment! team exp {:parallelism " parallelism "})]"
       " {:status (:status r) :error (some-> (:error r) str)"
       "  :entries (mapv #(select-keys % [:attempt/id :candidate/id :reward :environment]) (:scorecard/entries (:scorecard r)))})"))

(defn run-experiment-program!
  "Run a child experiment from a fresh memory room's REPL. L-scorecard: it
   completes with one entry per cell, each a verdict (a crashing candidate's
   with `{:kind :program}` and reward 0); L-terminal: every Run it started is
   terminal and none is left open; L-quiet as for Runs."
  [{:keys [candidates cases] :as prog}]
  (let [[violations errors]
        (call-capturing-errors
         (fn []
           (let [room (memory-room)
                 opened {:room room :close! #(d/close-room! room) :after-close (constantly [])}]
             (try
               (let [out (bounded (* 2 answer-ms) #((evaluator {:variant :memory} room) (experiment-source prog)))
                     {:keys [status entries] :as v} (:value out)
                     load (fn [id] (room-store/-load-attempt (:store room) (room-store/conversation-id room) id))
                     verdict? @(requiring-resolve 'dvergr.agent.experiment/verdict?)
                     cells (* (count candidates) cases)
                     done? #(and (terminal (:run/status %)) (not= :open (:run/settlement-status %)))
                     _ (wait-until settle-ms #(every? done? (run/runs room)))]
                 (-> (cond
                       (:timeout out) [{:law :L-scorecard :what "the experiment did not answer"}]
                       (:error out) [{:law :L-scorecard :what "the experiment threw" :error (messages-of (:error out))}]
                       (not= :completed status) [{:law :L-scorecard :what "the experiment did not complete" :result v}]
                       (not= cells (count entries))
                       [{:law :L-scorecard :what "the Scorecard is incomplete" :cells cells :entries (count entries)}]
                       :else
                       (vec (keep (fn [{:keys [candidate/id reward] :as e}]
                                    (let [a (load (:attempt/id e))
                                          failure (get-in a [:attempt/receipt :attempt/metrics :failure])]
                                      (cond
                                        (not (verdict? a))
                                        {:law :L-scorecard :what "a cell is a fault, not a verdict" :candidate id :failure failure}
                                        (and (= :crashes id) (not= [:program 0.0] [(:kind failure) (double reward)]))
                                        {:law :L-scorecard :what "a crash is not a program verdict with reward 0" :failure failure :reward reward}
                                        (and (= :answers id) (not= 1.0 (double reward)))
                                        {:law :L-scorecard :what "a completed cell did not score" :reward reward})))
                                  entries)))
                     (into (keep (fn [r]
                                   (when-not (done? r)
                                     {:law :L-terminal :what "an experiment's Run is not terminal and settled"
                                      :record (select-keys r [:run/kind :run/status :run/settlement-status])}))
                                 (run/runs room)))
                     (into (room-quiet opened))))
               (catch Throwable t
                 (try (d/close-room! room) (catch Throwable _ nil))
                 [{:law :L-scorecard :what "the interpreter threw" :error (messages-of t)}])))))]
    {:program prog
     :violations (into (vec violations)
                       (map (fn [e] {:law :L-quiet :what "an unintended error was logged" :log e})
                            (unintended-errors errors)))}))

;; ---------------------------------------------------------------------------
;; Continuous residents: a joined program that never quiesces, so its laws
;; are checked at every step of a message sequence

(def ^:private continuous-source
  (str "(require '[org.replikativ.spindel.core :as sp] '[room :as room]) "
       "(sp/task (loop [cursor inbox state initial] "
       " (when-let [[m tail] (sp/await cursor)] "
       "  (if (= \"boom\" (:content m)) "
       "   (throw (ex-info \"" marker ": the resident's step threw\" {})) "
       "   (let [s (conj state (:content m))] "
       "     (room/commit (:id m) s {:reply (pr-str s)}) "
       "     (recur tail s))))))"))

(def gen-continuous-program
  "`{:stored? bool :steps [...]}` of `[:send]`, `[:burst k replace?]` (k
   asks at once, with `replace!` among them), `[:boom]`, `[:replace]`,
   `[:fork]` and `[:reopen]` (leave and join again from the journal; on a
   stored resident only)."
  (gen/let [stored? gen/boolean
            steps (gen/vector (gen/frequency [[5 (gen/return [:send])]
                                              [2 (gen/tuple (gen/return :burst) (gen/choose 2 3) gen/boolean)]
                                              [2 (gen/return [:boom])]
                                              [2 (gen/return [:replace])]
                                              [1 (gen/return [:fork])]
                                              [(if stored? 2 0) (gen/return [:reopen])]])
                              1 8)]
    {:stored? stored? :steps steps}))

(defn- storage-db []
  (let [cfg {:store {:backend :memory :id (random-uuid)} :value-caps :default
             :keep-history? false :schema-flexibility :write}]
    (dh/create-database cfg)
    {:cfg cfg :conn (dh/connect cfg)}))

(defn- join-worker! [room {:keys [storage revision]}]
  (let [comm-join! @(requiring-resolve 'dvergr.room.communication/join!)]
    (comm-join! room (cond-> {:id :worker :continuous? true :initial [] :revision revision :preference nil
                              :source (str continuous-source " ;; v" revision)}
                       storage (assoc :storage storage)))))

(defn- asks [room contents]
  (spindel/with-world (:ctx room)
    (mapv #(spindel/spin (try (let [v (spindel/await (d/ask room :worker {:content %}))] [:ok v])
                              (catch Throwable t [:error t])))
          contents)))

(defn- answers [room cs]
  (spindel/with-world (:ctx room)
    (spindel/value (spindel/spin (spindel/await-all cs)) answer-ms ::timeout)))

(defn- state-of [[tag v]]
  (when (= :ok tag) (try (read-string (:content v)) (catch Exception _ nil))))

(defn- continuous-step
  [{:keys [room joined model n stored?] :as c} [op k replace?]]
  (let [r (:resident joined)
        fresh (fn [i] (str "m" (+ n i)))
        v (fn [c law what & {:as more}] (update c :violations conj (merge {:law law :what what :op op} more)))
        expect-state (fn [c] (let [state (:state (resident/observe (:resident (:joined c))))]
                               (cond-> c (not= (:model c) state)
                                       (v :C2 "the resident's committed state is not the messages it handled, each once"
                                          :expected (:model c) :state state))))]
    (case op
      :send (let [rs (answers room (asks room [(fresh 0)]))
                  want (conj model (fresh 0))]
              (-> (cond
                    (= ::timeout rs) (v c :C1 "a message got no reply")
                    (not= want (state-of (first rs))) (v c :C1 "a reply is not the state after the message"
                                                         :expected want :answer (first rs))
                    :else c)
                  (assoc :model want :n (inc n))
                  expect-state))
      :burst (let [contents (mapv fresh (range k))
                   cs (asks room contents)
                   replaced (when replace?
                              (bounded answer-ms #(resident/replace! r (:revision c)
                                                                     {:source (str continuous-source " ;; v" (inc (:revision c)))
                                                                      :revision (inc (:revision c))
                                                                      :grant (:grant @(:config r))})))
                   rs (answers room cs)
                   states (when (vector? rs) (keep state-of rs))
                   final (last (sort-by count states))
                   c (cond-> (assoc c :n (+ n k))
                       (and replace? (:value replaced)) (update :revision inc))]
               (-> (cond
                     (= ::timeout rs) (v c :C1 "a message of a burst got no reply")
                     (and replace? (not (:value replaced)))
                     (v c :C2 "replace! amid a burst failed" :error (some-> (:error replaced) messages-of))
                     (or (not= k (count states))
                         (not= model (subvec final 0 (min (count model) (count final))))
                         (not= (set contents) (set (subvec final (min (count model) (count final)))))
                         (not= (count final) (+ (count model) k)))
                     (v c (if replace? :C2 :C1) "a burst's replies are not each message handled once, after the earlier ones"
                        :model model :answers (mapv #(if (= :error (first %)) [:error (messages-of (second %))] (state-of %)) rs))
                     :else (assoc c :model final))
                   expect-state))
      :boom (let [rs (answers room (asks room ["boom"]))
                  [tag e] (when (vector? rs) (first rs))
                  c (cond
                      (= ::timeout rs) (v c :C1 "a message whose step threw got no failure reply")
                      (not (and (= :error tag) (intended? (messages-of e))))
                      (v c :C1 "a message whose step threw did not fail with its error" :answer (first rs))
                      :else c)]
              ;; a stored resident parks its inbox on a failed step until the
              ;; supervisor reconciles it (doc/room-cookbook.md); do that
              (when-let [event (and stored? (:event-id (:pending (resident/observe r))))]
                (resident/resolve! r event {:action :abandon :evidence {:actor :laws :reason :boom}}))
              (expect-state c))
      :replace (let [out (bounded answer-ms #(resident/replace! r (:revision c)
                                                                {:source (str continuous-source " ;; v" (inc (:revision c)))
                                                                 :revision (inc (:revision c))
                                                                 :grant (:grant @(:config r))}))]
                 (if (:value out)
                   (expect-state (update c :revision inc))
                   (v c :C2 "replace! failed" :error (some-> (:error out) messages-of) :timeout (:timeout out))))
      :fork (let [child (resident/fork! r (cond-> {:grant (:grant @(:config r))}
                                            stored? (assoc :workflow (random-uuid))))
                  out (try (bounded answer-ms #(resident/step! child {:id (random-uuid) :content "forked"}))
                           (finally (resident/close! child)))
                  want (conj model "forked")]
              (-> (cond-> c
                    (not= {:reply (pr-str want)} (:value out))
                    (v :C2 "a fork does not continue from its parent's state" :expected want
                       :answer (or (:value out) (some-> (:error out) messages-of))))
                  expect-state))
      :reopen (let [left (bounded answer-ms #(d/leave room :worker (:participant/incarnation joined)))
                    again (when-not (:timeout left)
                            (bounded answer-ms #(join-worker! room {:storage (:storage c) :revision (:revision c)})))]
                (if-let [j (:value again)]
                  (let [state (:state (resident/observe (:resident j)))]
                    (cond-> (assoc c :joined j)
                      (not= model state) (v :C3 "a reopened resident does not continue from its journal"
                                            :expected model :state state)))
                  (v c :C3 "the stored resident could not be joined again"
                     :error (or (some-> (:error again) messages-of) (some-> (:error left) messages-of))))))))

(defn run-continuous-program!
  "Join a continuous resident (`dvergr.room.communication/join!`, stored on
   a Datahike journal when `:stored?`) to a fresh memory room and check
   after every step: C1, every message gets a reply, or a failure reply
   when its step threw; C2, `replace!` (also amid concurrent messages) and
   `fork!` hand over without loss or duplication: the committed state is
   exactly the messages handled, each once, in order; C3, a stored resident
   joined again continues from its journal."
  [{:keys [stored? steps] :as prog}]
  (let [[violations errors]
        (call-capturing-errors
         (fn []
           (let [room (memory-room)
                 db (when stored? (storage-db))
                 storage (when db {:conn (:conn db) :workflow (random-uuid)})]
             (try
               (let [c (reduce continuous-step
                               {:room room :stored? stored? :storage storage :model [] :n 0 :revision 0
                                :joined (join-worker! room {:storage storage :revision 0}) :violations []}
                               steps)]
                 (into (:violations c)
                       (room-quiet {:room room :close! #(d/close-room! room) :after-close (constantly [])})))
               (catch Throwable t
                 (try (d/close-room! room) (catch Throwable _ nil))
                 [{:law :C1 :what "the interpreter threw" :error (messages-of t)}])
               (finally (when db (dh/release (:conn db)) (dh/delete-database (:cfg db))))))))]
    {:program prog
     :violations (into (vec violations)
                       (map (fn [e] {:law :L-quiet :what "an unintended error was logged" :log e})
                            (unintended-errors errors)))}))
