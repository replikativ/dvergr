(ns dvergr.agent.program
  "Run-backed execution of portable AgentDefs.

   Roster construction is pure; `hire!` is the effect boundary that admits a
   durable Run, posts its precise task trigger, and starts the Run's work.

   A Run's world is a `:ctx` fork room of its world parent (`agent/world`).
   Its work is one task in that fork room's runtime (O1): host work
   (world setup, resource allocation, provider calls, a protocol's `:run`)
   runs in `blocking` inside it (K4), its deadline is one race inside it
   (K5), and cancelling the Run cancels it (K1). Once it has joined (K3) the
   host finishes the Run (R9): the Run family's return, the registered
   cleanups, the dispatch reconciliation and resource return, the world's
   settlement by its policy, then the durable end and the result
   (`result`, `@handle`).

   `run-inputs`/`inputs-id` say what a Run presents to its candidate when it
   starts (assembled prompt, tools, resolved model), which an experiment's
   resume compares per cell. `resume!` continues a stopped LLM Run from the
   checkpoint it wrote at its last turn gap (`dvergr.agent.checkpoint`)."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.coordination :as coordination]
            [dvergr.agent.sci-program :as sci-program]
            [dvergr.agent.authority :as delegation]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.agent.conversation-capture :as capture]
            [dvergr.agent.invocations :as invocations]
            [dvergr.sandbox.extensions :as extensions]
            [dvergr.sandbox.model-grant :as model-grant]
            [dvergr.agent.prompt :as prompt]
            [dvergr.agent.room-context :as room-context]
            [dvergr.room.run-traces :as run-traces]
            [dvergr.room.store.datahike :as store-dh]
            [dvergr.room.registry :as rreg]
            [dvergr.room.speaker :as speaker]
            [dvergr.rooms.forks :as forks]
            [dvergr.sandbox.mounts :as mounts]
            [dvergr.room.sci-speaker :as sci-speaker]
            [dvergr.agent.run :as run]
            [dvergr.agent.turn :as turn]
            [dvergr.agent.workspace :as workspace]
            [dvergr.agent.world :as world]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.chat.context :as chat-context]
            [dvergr.chat.outcome :as turn-outcome]
            [dvergr.discourse :as d]
            [dvergr.model.providers :as providers]
            [dvergr.model.registry :as registry]
            [dvergr.model.api.claude-code :as claude-code]
            [dvergr.resource :as resource]
            [dvergr.resource.dispatch :as dispatch]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.resource.seal :as seal]
            [dvergr.room.effect :as room-effect]
            [dvergr.room.evidence :as evidence]
            [dvergr.room.operation :as operation]
            [dvergr.room.store :as room-store]
            [dvergr.runtime.host :as host]
            [dvergr.runtime.host-scope :as host-scope]
            [dvergr.substrate.geschichte :as gs]
            [dvergr.system.rooms :as system-rooms]
            [dvergr.tools :as tools]
            [hasch.core :as hasch]
            [muschel.fs :as mfs]
            [org.replikativ.spindel.core :as spindel]
            [sci.interrupt :as interrupt]
            [replikativ.logging :as log])
  (:import [java.nio.charset StandardCharsets]
           [java.util UUID]))

(def run-sink
  "Reserved non-subscribed Room address for private Run inputs and outputs.
   Internal coordination is returned through the Run's result; publishing
   to a Participant is a separate, explicit speech act."
  :_runs)

(def interpreter-version 13)

(def sci-interpreter-version
  "The version of how a SCI program's Run is interpreted: part of a SCI
   program's inputs (`run-inputs`) beside `interpreter-version`, so a change
   to it gives stored program-candidate cells other inputs (they run again)
   and leaves the inputs ids of LLM and protocol cells as they are.
   2: a program that declares models calls them from its own code, on a
   grant.
   3: SCI Runs participate in live family messaging."
  3)

(def ^:private default-max-model-steps 128)

;; ---------------------------------------------------------------------------
;; The Run's execution context (process-local, never durable or forked)
;;
;; What the Run's work and its host finish share: its identity, the dispatch
;; owner its provider calls reserve under, the metrics it collects, the
;; cleanups its world setup registered, and the host capabilities its hire
;; was given. It is not a supervisor: the Run's task owns the work (O1).

(defn- run-context
  [control-room run-id {:keys [deadline-nanos] :as host-options}]
  (cond-> {:run-id run-id
           :control-room control-room
           :dispatch-owner (dispatch/make-dispatch-owner)
           ;; the Runs its REPL hired that it has not read (`hired-note!`)
           :hired (atom [])
           ;; a model Run's messages after its last whole step, which its
           ;; handle keeps for a follow-up (`hire!` `:continue`)
           :conversation (atom nil)
           :metrics (atom nil)
           ;; LIFO; closed once the host finish runs them
           :cleanups (atom {:open? true :stack []})}
    deadline-nanos (assoc :deadline-nanos deadline-nanos)
    (:on-stage host-options) (assoc :on-stage (:on-stage host-options))
    (:on-text host-options) (assoc :on-text (:on-text host-options))
    (:on-wait host-options) (assoc :on-wait (:on-wait host-options))
    (:take-guidance! host-options) (assoc :take-guidance! (:take-guidance! host-options)
                                          :guidance-ready? (:guidance-ready? host-options))
    (:speaker-source host-options) (assoc :speaker-source (:speaker-source host-options))
    (contains? host-options :experiment-capabilities)
    (assoc :experiment-capabilities (:experiment-capabilities host-options))
    (contains? host-options :delegation-policy)
    (assoc :delegation-policy (:delegation-policy host-options))
    ;; a Run in a workspace: its reservation, and the operations its
    ;; initiator allows
    (::workspace host-options) (assoc ::workspace (::workspace host-options))
    ;; the room the Run was hired in: its control room, or a fork below it
    (::hire-room host-options) (assoc ::hire-room (::hire-room host-options))
    ;; HOST: how the Run's grant is governed (`resource/allocate-run!`'s
    ;; options: money governance and list prices)
    (:allocation host-options) (assoc ::allocation (:allocation host-options))
    (contains? host-options :operations) (assoc ::operations (:operations host-options))))

(defn- update-llm-metrics! [rc f & args]
  (apply swap! (:metrics rc) f args)
  nil)

(defn- register-cleanup!
  "Register `cleanup`, run on the host after the Run's task has joined, in
   reverse registration order (as lexical `finally` scopes unwind). Every
   registered cleanup runs even when an earlier one fails; the first error
   fails the Run. Refused once the cleanups have started."
  [rc cleanup]
  (when-not (fn? cleanup)
    (throw (ex-info "Run cleanup must be a function" {:type ::invalid-cleanup})))
  (let [[before _] (swap-vals! (:cleanups rc)
                               #(if (:open? %) (update % :stack conj cleanup) %))]
    (when-not (:open? before)
      (throw (ex-info "Cleanup registered after the Run's cleanups began"
                      {:type ::late-cleanup-registration}))))
  nil)

(defn- run-cleanups!
  "Close cleanup registration and run the registered cleanups, last first.
   Returns the first error, or nil."
  [rc]
  (let [[{:keys [stack]} _] (swap-vals! (:cleanups rc) assoc :open? false :stack [])]
    (reduce (fn [error cleanup]
              (let [e (try (cleanup) nil (catch Throwable t t))]
                (or error e)))
            nil (rseq (vec stack)))))

(defn- cancel-requested? [rc]
  (run/cancel-requested? (:run-id rc)))

(declare own-child!)

(defn- child-program-authority
  "Authority made available to code and tools running inside one paid LLM Run.
   Keep this one value shared by the SCI and native-tool surfaces so a model
   cannot bypass delegation attenuation by choosing a different interface.

   The Run of a SCI program that declares models carries its `model-grant`
   (`:model-grant`): the one opening of `:provider-effects? false`, for
   `llm/call` from that Run's own program and for the granted models only.
   It is this Run's: a child's ceiling is built for the child, from the
   child's own program, so a child inherits none."
  [run-id rc]
  (cond-> {:program-kinds #{:echo :scripted :sci}
   ;; A child that calls providers is admitted only when its grant funds
   ;; them (`resource/funded-grant?`): money and dispatch admissions split
   ;; from this Run's wallet, which bound what it can spend, each dispatch's
   ;; cost reserved before it leaves (doc/design/runs-as-worlds.md, Budgets
   ;; as a tree). An unfunded child, an experiment's candidates, and provider
   ;; calls made from this Run's own sandbox stay closed, except the models
   ;; a SCI program declares (`:model-grant`).
           :funded-program-kinds #{:llm}
           :provider-effects? false
           ;; then money alone funds a child (`resource/funded-grant?`)
           :money-governed? (resource/money-governed-run? (:control-room rc) run-id)
           :parent-run run-id
           ;; Native, non-forking control owner of this Run. World ancestry
           ;; may lead to a clean fixture rather than this Room. This is
           ;; never part of portable inputs or world/IO bindings.
           :control-room (:control-room rc)
           ;; Every admitted child is leased to this Run's family before
           ;; `hire!` returns to agent code (R6). It closes over the two keys
           ;; it reads, not the Run's context: the sandbox keeps this value,
           ;; and a workspace's session outlives the Run.
           :own-child! (let [family (select-keys rc [:control-room :run-id])]
                         #(own-child! family %))}
    ;; as above: the list, not the Run's context
    (:hired rc) (assoc :hired! (let [hired (:hired rc)] #(swap! hired conj %)))
    (::model-grant rc) (assoc :model-grant (::model-grant rc))
    (contains? rc :experiment-capabilities)
    (assoc :experiment-capabilities (:experiment-capabilities rc))
    (contains? rc :delegation-policy)
    (merge (select-keys (:delegation-policy rc) [:max-attempts :max-parallelism])
           {:delegation-policy (:delegation-policy rc)})))

(defn- cause-chain [^Throwable t]
  (take-while some? (iterate #(.getCause ^Throwable %) t)))

(defn- capability-refs
  "The refs a host capability scope offers, by kind: what a successor's
   scope may not exceed."
  [scope]
  (cond-> {:evaluators (set (keys (:evaluators scope)))
           :world-setups (set (keys (:world-setups scope)))}
    (contains? scope :invocations) (assoc :invocations (invocations/refs scope))))

(defn- checkpoint-authority
  "What bounds a successor of the Run of `rc` (`resume!`): the refs of its
   host capability scope when it has one (none means the whole host
   catalog), and its deadline in epoch ms."
  [rc]
  (cond-> {}
    (contains? rc :experiment-capabilities)
    (assoc :capability-refs (capability-refs (:experiment-capabilities rc)))
    (:deadline-nanos rc)
    (assoc :deadline-at (+ (System/currentTimeMillis)
                           (quot (- (long (:deadline-nanos rc)) (System/nanoTime)) 1000000)))))

(defn- refs-within?
  "Whether every ref of capability refs `given` is among `bound`'s."
  [given bound]
  (every? (fn [[kind refs]]
            (and (contains? bound kind)
                 (every? (set (get bound kind)) refs)))
          (filter (fn [[_ refs]] (seq refs)) given)))

(defn- workspace-authority
  "The host options of a Run in a workspace: the owner's authority (recorded
   when the workspace was opened) intersected with the initiator's (the
   hire's `host-options`), never more than either (W4). A capability scope
   the initiator supplies must offer no ref the owner's lacks
   (`::capabilities-widened`); without one the owner's applies. Delegation
   policies intersect (`dvergr.agent.authority/intersect-policies`). The
   initiator's `:operations` (a set of operation keys) narrows the table the
   owner's `:operations` derives for the Run."
  [{:keys [authority workspace-id]} host-options]
  (let [owner-scope? (contains? authority :experiment-capabilities)
        given-scope? (contains? host-options :experiment-capabilities)]
    (when (and owner-scope? given-scope?
               (not (refs-within? (capability-refs (:experiment-capabilities host-options))
                                  (capability-refs (:experiment-capabilities authority)))))
      (throw (ex-info "A Run's host capability scope cannot exceed its workspace owner's"
                      {:type ::capabilities-widened :workspace/id workspace-id})))
    (let [policy (delegation/intersect-policies (:delegation-policy authority)
                                                (:delegation-policy host-options))]
      (cond-> (dissoc host-options :experiment-capabilities :delegation-policy)
        given-scope? (assoc :experiment-capabilities (:experiment-capabilities host-options))
        (and owner-scope? (not given-scope?)) (assoc :experiment-capabilities (:experiment-capabilities authority))
        policy (assoc :delegation-policy policy)))))

(defn- install-workspace-operations!
  "Install the room-effect table the workspace owner's `:operations` derives
   for this Run on the Run's world (exact world, never inherited), narrowed
   to the initiator's `:operations` when given; revoked when the Run's
   cleanups run."
  [rc control-room work-room run-id actor initiator]
  (when-let [derive (get-in rc [::workspace :authority :operations])]
    (when-let [grant (derive {:run/id run-id :room (::hire-room rc control-room) :world work-room
                              :actor actor :initiator initiator})]
      (let [grant (cond-> grant
                    (contains? rc ::operations)
                    (update :operations select-keys (::operations rc)))]
        (room-effect/install! (:ctx work-room) grant)
        (register-cleanup! rc #(room-effect/revoke! (:ctx work-room)))))))

(defn- successor-authority
  "The capability scope and deadline of a successor of a Run whose
   checkpoint recorded `authority`, given the caller's `opts`: never more
   than the predecessor had. A recorded scope requires the caller's scope,
   within its refs; a recorded deadline bounds the caller's, and one that
   passed refuses the resume. A checkpoint that recorded neither (or one
   written before authority was recorded) leaves the caller's opts as given."
  [run-id {recorded-refs :capability-refs deadline-at :deadline-at :as authority} opts]
  (let [refuse! (fn [message type] (throw (ex-info message {:type type :run/id run-id})))
        scope? (contains? authority :capability-refs)
        given? (contains? opts :experiment-capabilities)]
    (when scope?
      (when-not given?
        (refuse! "The stopped Run had a host capability scope: supply one no wider" ::capabilities-required))
      (when-not (refs-within? (capability-refs (:experiment-capabilities opts)) recorded-refs)
        (refuse! "A successor's host capability scope cannot exceed its predecessor's" ::capabilities-widened)))
    (let [remaining-ms (when deadline-at (- (long deadline-at) (System/currentTimeMillis)))
          _ (when (and remaining-ms (<= remaining-ms 0))
              (refuse! "The stopped Run's deadline has passed" ::deadline-passed))
          recorded (when remaining-ms (+ (System/nanoTime) (* 1000000 (long remaining-ms))))
          given (:deadline-nanos opts)]
      (cond-> {}
        given? (assoc :experiment-capabilities (:experiment-capabilities opts))
        (or given recorded) (assoc :deadline-nanos (if (and given recorded) (min given recorded) (or given recorded)))))))

(defn- program-result
  ([status value] {::status status ::value value})
  ([status value reason] {::status status ::value value ::reason reason})
  ([status value reason diagnostic]
   {::status status ::value value ::reason reason ::diagnostic diagnostic}))

(defn run-chat-id
  "The chat a Run's model turns are kept under, in its control room."
  [run-id]
  (UUID/nameUUIDFromBytes
   (.getBytes (str "dvergr-agent-run|" run-id) StandardCharsets/UTF_8)))

(defn- own-child!
  "Admit a structural child under this Run's family (R6): the canonical
   admission lease is taken before `admit-child!` creates the child's world.
   A child that publishes a settlement edge (`::on-settled!`) is given its
   publication acknowledgement."
  [rc admit-child!]
  (run/with-family-admission!
    (:control-room rc) (:run-id rc)
    (fn []
      (let [handle (admit-child!)]
        (when-let [on-settled! (when (map? handle) (::on-settled! handle))]
          (on-settled! (run/require-child-publication!)))
        handle))))

(defn- worker-run!
  "`on-worker!` whose work `f` is called with its Run's id; `actor` is who
   the Run is (`:settlement`, `:judge`)."
  [room owner actor f]
  (host/refuse-in-body! "program/on-worker!" {:room-id (:id room)})
  (run/call-with-child-admission!
   room owner (random-uuid)
   (fn [child-id]
     (let [r (run/start! room actor (random-uuid) nil
                         (cond-> {:id child-id :kind :settlement}
                           owner (assoc :parent owner)))
           id (:run/id r)
           outcome (atom nil)
           task (d/spawn-in!
                 room
                 #(spindel/task
                   (let [v (try (host/blocking (f id))
                                (catch Throwable t
                                  (when-not (spindel/cancelled? t) (reset! outcome {:error t}))
                                  (throw t)))]
                     (reset! outcome {:value v})
                     v)))
           joined (promise)]
       (run/own! id task {:on-joined #(deliver joined true)})
       @joined
       (run/await-family! room id)
       (let [{:keys [value error] :as o} @outcome]
         (cond
           (contains? o :value) (do (run/finish-durably! id :completed) value)
           error (do (run/finish-durably! id :failed {:reason :program-error :error error})
                     (throw error))
           :else (do (run/finish-durably! id :cancelled
                                          {:reason (if (run/cancel-requested? id) :cancel-requested :abandoned)})
                     (throw (ex-info "Settlement cancelled" {:type ::settlement-cancelled :run/id id})))))))))

(defn on-worker!
  "HOST: call `f` (host work) as the work of a `:settlement` Run admitted in
   `room` under the structural parent `owner` (nil: a root), and return its
   value (or rethrow its error). The work is a task in `room`'s runtime whose
   body runs `f` in `blocking`; cancelling the Run (or the parent's family)
   cancels it, and the Run ends once it has joined (R9). A cancelled Run
   throws `::settlement-cancelled`."
  [room owner f]
  (worker-run! room owner :settlement (fn [_] (f))))

(defn on-granted-worker!
  "HOST: `on-worker!` for host work that calls models on money of its own
   (a judge's observation of an Attempt). Its Run (actor `actor`) is granted
   `resources` (with microdollars) from `owner`'s wallet, the Room's root
   when `owner` is nil, before `f` runs: money-governed and at list prices
   (`resource/allocate-run!`), a hard ceiling no call of `f` exceeds. `f` is
   called with the Run's model scope (to bind as `resource/*model-scope*`
   around its model calls; it carries the Run's dispatch owner) and the
   Run's id: `(f scope run-id)`. When `f` has returned or thrown, the Run's
   dispatches are reconciled (`dispatch/reconcile-dispatch-owner!`: a
   settlement whose acknowledgement was lost is submitted again, so no
   reservation is left behind a closed wallet), then its wallet closes and
   what is left returns to where the grant came from; the seal is awaited at
   most `lifecycle/*close-await-ms*`. Returns `f`'s value or rethrows its
   error; an allocation the wallet it comes from does not cover is refused
   before `f` is called."
  [room owner actor resources f]
  (worker-run!
   room owner actor
   (fn [id]
     (let [owner-of-dispatches (dispatch/make-dispatch-owner)]
       (try
         ;; Funding can commit before an acknowledgement is lost. Close
         ;; the worker's custody even if allocation itself throws.
         (resource/allocate-run! room id owner resources {:money-governed? true :list-price? true})
         (f (assoc (resource/model-scope room id) :dispatch-owner owner-of-dispatches) id)
         (finally
           (dispatch/reconcile-dispatch-owner! owner-of-dispatches room (resource/run-wallet-id id))
           (lifecycle/close-wallet! room (resource/run-wallet-id id))
           (lifecycle/await-closed! room (resource/run-wallet-id id) lifecycle/*close-await-ms*)))))))

;; ---------------------------------------------------------------------------
;; Run handles

(declare ensure-owner-world!)

(deftype RunHandle [id room-id ^java.lang.ref.WeakReference owner completion task ended execution actor conversation]
  clojure.lang.ILookup
  (valAt [_ k]
    (case k
      :run/id id
      :run/room room-id
      nil))
  (valAt [_ k not-found]
    (case k
      :run/id id
      :run/room room-id
      not-found))

  ;; Blocking is available only on the host (a REPL, a test, host work): the
  ;; Run's result once it ended, in the world that hired it.
  clojure.lang.IDeref
  (deref [this]
    (spindel/value (.-completion ^RunHandle (ensure-owner-world! this))))
  clojure.lang.IBlockingDeref
  (deref [this timeout-ms timeout-value]
    (spindel/value (.-completion ^RunHandle (ensure-owner-world! this))
                   timeout-ms timeout-value))

  Object
  (toString [_]
    (str "#<RunHandle " id " room=" room-id ">")))

(defmethod print-method RunHandle [^RunHandle handle ^java.io.Writer writer]
  (.write writer (.toString handle)))

(defn- ensure-owner-world!
  "`handle`, used in the exact world that hired it (O3): its result is a
   source of that world, never awaited from another (H4). Compared by
   identity: a world id is unique only within its family, so an unrelated
   root with the same id is another world. A handle hired with no world
   bound is used with none. The handle holds its world weakly: a collected
   world is no current world."
  [^RunHandle handle]
  (let [ref (.-owner handle)
        owner (some-> ref .get)
        w (spindel/current-world)]
    (when-not (if ref (and (some? owner) (identical? owner w)) (nil? w))
      (throw (ex-info "RunHandle belongs to another world"
                      {:type ::foreign-world
                       :run/id (:run/id handle)
                       :owner-world-id (some-> owner spindel/world-id)
                       :current-world-id (some-> w spindel/world-id)})))
    handle))

(defn run-handle?
  "True for the live handle returned by a new hire. A replay returns the
   operation record instead. Both identify a Run via run-id."
  [value]
  (instance? RunHandle value))

(defn run-id "The durable Run UUID represented by `handle`." [handle]
  (:run/id handle))

(defn send!
  "Post a short note to a Run's parent or a direct child handle. The UUID
   acknowledges the post only. A model reads it at an admitted step."
  [room sender recipient kind text question-id]
  (when (or (and (= :ask kind) (not= :parent recipient))
            (and (= :reply kind) (= :parent recipient)))
    (throw (ex-info "Only helpers ask their parent" {:type ::invalid-recipient})))
  (let [target (cond
                 (= :parent recipient) :parent
                 (instance? RunHandle recipient) (run-id (ensure-owner-world! recipient))
                 :else (throw (ex-info "Expected :parent or a RunHandle" {:type ::invalid-recipient})))
        [id source dest] (run/run-inbox room sender target)]
    (coordination/post! (evidence/control-room room) sender source id dest kind text question-id)))

(defn message-at
  "A task of the calling SCI Run's work world, never an exposed delivery handle."
  [room sender position]
  (coordination/message-at (run/sci-inbox room sender) position))

(defn execution
  "What the finish of the Run of `handle` acknowledged about its execution
   (`execution-acknowledgement`), set before its result is published; nil
   before that. For a scorer of the Run (`dvergr.agent.evaluation`)."
  [^RunHandle handle]
  @(.-execution handle))

(defn await-ended
  "HOST: block until the Run of `handle` has ended (its host finish ran: its
   end durable, its world settled) and return its result; nil when its host
   finish failed (its live entry stays for recovery). Independent of the
   hiring world: it answers after that world was released too. Never call
   it in a body."
  [^RunHandle handle]
  (host/refuse-in-body! "program/await-ended" {:run/id (:run/id handle)})
  (let [r @(.-ended handle)]
    (when-not (::finish-failed r) r)))

(defn result
  "The Run's result, a deferred of the world that hired it, delivered
   once the Run has ended (its task joined, its world settled, its end
   durable): `(spindel/await (result h))` in a body of that world. Awaiting it is
   a passive observation: cancelling the awaiting work never cancels the Run
   (`owned-result` does). With `consumer-run-id`, a task (a child of the
   caller's run) that records the consumer's cause once the result arrived.
   Call it in a body, or on the host with that world bound."
  ([^RunHandle handle]
   (.-completion ^RunHandle (ensure-owner-world! handle)))
  ([consumer-run-id ^RunHandle handle]
   (let [r (result handle)
         cause-run-id (run-id handle)]
     (spindel/task
      (let [value (spindel/await r)]
        (host/blocking (run/record-cause! consumer-run-id cause-run-id))
        value)))))

(defn- owning
  "A task (a child of the caller's run) that awaits `r`, the result of the
   Run `handle`, then runs `(after value)` as host work, and owns the Run:
   when the task ends without the result (a race decided against it, its
   owner cancelled, also before it started), the Run is cancelled (K1)."
  [^RunHandle handle r after]
  (let [room-id (:run/room handle)
        id (:run/id handle)
        got (volatile! false)
        observer (spindel/task
                  (let [value (spindel/await r)]
                    (vreset! got true)
                    (host/blocking (after value))
                    value))]
    (host/after-join! observer #(when-not @got (run/cancel-room-run! room-id id)))
    observer))

(defn owned-result
  "A task (a child of the caller's run) that awaits the Run's result and owns
   the Run: when it ends without the result (a race decided against it, or
   its owner cancelled, even before it started), the Run is cancelled (K1).
   Prefer `result` for shared reads. With `consumer-run-id`, it records the
   consumer's cause once the result arrived."
  ([^RunHandle handle]
   (owning handle (result handle) (fn [_] nil)))
  ([consumer-run-id ^RunHandle handle]
   (let [cause-run-id (run-id handle)]
     (owning handle (result handle)
             (fn [_] (run/record-cause! consumer-run-id cause-run-id))))))

(defn- cancelled! [run-id]
  (throw (ex-info "Run cancelled" {:type ::cancelled :run/id run-id})))

(defn- candidate-clock [] (System/nanoTime))

(defn- check-candidate-entry! [{:keys [run-id deadline-at] :as rc}]
  (when (or (cancel-requested? rc) (.isInterrupted (Thread/currentThread)))
    (cancelled! run-id))
  (when-let [deadline @deadline-at]
    (when (not (pos? (- deadline (candidate-clock))))
      (throw (ex-info "Run deadline expired before candidate entry"
                      {:type ::candidate-entry-expired :run/id run-id})))))

(defn- enter-candidate! [{:keys [phase] :as rc}]
  (check-candidate-entry! rc)
  (reset! phase :candidate))

(defn- enter-provider! [{:keys [provider-entered?] :as rc}]
  (check-candidate-entry! rc)
  (reset! provider-entered? true))

(defn- execute-deterministic-program
  "Interpret the deterministic program vocabulary. Returns a task of a
   ProgramResult (a child of the caller's run): a delay is a sleep of the
   Run's task, so cancelling the Run stops it."
  [agent task rc]
  (let [{:keys [kind delay-ms reply result] :as program} (:agent/program agent)]
    (spindel/task
     (enter-candidate! rc)
     (when (pos? (long (or delay-ms 0)))
       (spindel/sleep (long delay-ms)))
     (case kind
       :scripted (program-result
                  :completed
                  (cond
                    (contains? program :result) result
                    (contains? program :reply) reply
                    :else nil))
       :echo (program-result :completed task)
       (throw (ex-info "No interpreter for AgentDef program kind"
                       {:type ::unknown-program-kind
                        :kind kind
                        :agent/id (:agent/id agent)}))))))

(defn- result-content [value]
  (if (string? value) value (pr-str value)))

(defn- missing-outputs-note
  "The note for a model that ended its turn before writing the files the
   environment requires (`:required-outputs`), or nil when they exist."
  [tool-ctx required]
  (when-let [missing (seq (remove #(try (tools/workspace-file? tool-ctx %) (catch Exception _ false))
                                  required))]
    (str "You ended your turn, but " (str/join ", " missing)
         (if (next missing) " do not exist yet." " does not exist yet.")
         " The task is scored on " (if (next required) "those files" "that file")
         " alone: write " (if (next missing) "them" "it") " before you finish.")))

(defn- last-assistant-content [chat-ctx]
  (some->> (chat-context/get-messages chat-ctx)
           reverse
           (some (fn [message]
                   (when (= :assistant
                            (or (:message/role message) (:role message)))
                     (or (:message/content message) (:content message)))))))

(defn- resolve-model-spec [agent]
  (providers/ensure-initialized!)
  (let [spec (or (:agent/model-policy agent)
                 (providers/default-spec)
                 (throw (ex-info "No LLM provider is available for AgentDef"
                                 {:type ::no-provider :agent/id (:agent/id agent)})))]
    (cond-> spec
      (:model spec) (update :model registry/resolve-candidate
                            (get-in agent [:agent/program :effort])))))

(defn llm-instructions
  "The system prompt an LLM Run of `agent` starts with, assembled the way the
   Run assembles it (`prompt/assemble-system-prompt`) for its `tool-map`: the
   harness preamble, the agent's own prompt, skills, the tool-use guideline,
   the sandbox pointer and the workspace guide of the bound context's
   workspace. Reads that workspace (skills, AGENTS.md), so blocking work."
  [agent tool-map]
  (prompt/assemble-system-prompt
   (str "You are a model inside the Dvergr harness. Dvergr owns the tools and sandbox."
        (when-let [agent-prompt (:agent/prompt agent)]
          (str "\n\n" agent-prompt)))
   {:tools tool-map :isolation :sci :profile :workflow}))

(defn- initial-messages [instructions task]
  [{:role :system :content instructions}
   {:role :user :content (result-content task)}])

(defn- with-access
  "`task` with what was handed over, as the hired model reads it."
  [task access]
  (cond-> task
    (seq access)
    (str "\n\n<note>Handed to you: "
         (str/join "; " (for [[path mode] (sort access)]
                          (str path (if (= :fork mode) " (your own fork: change it freely)" " (read only)"))))
         "</note>")))

(defn- follow-up
  "`task` as the next message of a conversation whose Run has ended."
  [task]
  (str task "\n\n<note>Your REPL session is new, and the files may have changed since: look before you rely on them.</note>"))

(defn- output-options [agent]
  (when-let [limit (get-in agent [:agent/program :max-output-tokens])]
    {:max-tokens limit}))

(defn prompt-id
  "The content id of system prompt `instructions` (`:attempt/prompt-id`)."
  [instructions]
  (hasch/uuid [:dvergr/llm-system-prompt instructions]))

(defn preview-llm
  "Read-only first-turn estimate for a fresh LLM hire in the bound world.
   Bind the workspace world if one exists, otherwise its parent. Reads skills
   and the workspace guide. No hire, reservation, compaction or model call.
   The prompt id identifies the assembled instructions, not the task."
  [agent task]
  (when-not (= :llm (get-in agent [:agent/program :kind]))
    (throw (ex-info "Expected an LLM agent" {:type ::not-llm})))
  (let [tool-map (tools/normalize-tools (or (:agent/tools agent) #{}))
        instructions (llm-instructions agent tool-map)
        messages (mapv (fn [{:keys [role content]}]
                         {:message/role role :message/content content})
                       (initial-messages instructions task))
        window (chat-agent/turn-window (:model (resolve-model-spec agent)))]
    (assoc (chat-agent/request-estimate messages window {:tools tool-map :model-opts (output-options agent)})
           :tools (vec (sort (keys tool-map))) :prompt-id (prompt-id instructions))))

(defn- model-inputs
  "What the Run's model is, resolved now: the alias resolved to its registry
   id, the provider, and the registry entry that shapes every request (API
   type, quirks such as sampling defaults, output limit, context size,
   capabilities, instruction role, reasoning efforts), and the rates it bills
   at (`:pricing`, its `:long-context` band): a Run's budget is counted at
   them, so a changed rate can change where a budget stops it. Its display
   name is not in it, nor the list price a subscription model's tokens are
   charged at under a grant (`:list-price-of`: `charging-inputs`, recorded
   beside the inputs id). A models.dev refresh that changes a limit or a
   rate changes it."
  [{:keys [provider model]}]
  (registry/ensure-models-loaded!)
  (let [id (when model (registry/resolve-alias model))
        definition (when id (registry/get-model id))]
    (merge (dissoc definition :id :name :list-price-of)
           {:provider (or provider (:provider definition))
            :model id})))

(defn- charging-inputs
  "What a subscription model's calls are charged as under a grant
   (`dvergr.resource.dispatch/charged-model`): the model `spec` names, the
   model whose list prices its calls reserve and settle at (`:charged-as`,
   its `:list-price-of`) and that entry's rates over its bands (`:pricing`,
   `:long-context`). nil for a model charged at its own rates, which
   `model-inputs` holds. A grant stops its Run where these rates say, so a
   changed list price can change what the Run does."
  [{:keys [model]}]
  (registry/ensure-models-loaded!)
  (when-let [id (some-> model registry/resolve-alias)]
    (when-let [charged (:list-price-of (registry/get-model id))]
      (let [entry (registry/get-model charged)]
        (cond-> {:model id :charged-as charged :pricing (:pricing entry)}
          (:long-context entry) (assoc :long-context (:long-context entry)))))))

(defn- charging-id
  "The content id of what the models `specs` (model specs; nil for none) are
   charged as (`charging-inputs`), or nil when each is charged at its own
   rates. A Run records it beside its inputs id (`:charging-id` of its
   metrics): the inputs id of a cell stored before list prices were charged
   stays what it was, and a resume compares the charging ids of the cells
   that recorded one (`dvergr.agent.experiment`)."
  [specs]
  (when-let [charged (seq (keep #(some-> % charging-inputs) specs))]
    (hasch/uuid [:dvergr/run-charging (vec charged)])))

(defn- tool-inputs
  "The tools a model is offered, as it is offered them: each one's name,
   description and input schema, in name order."
  [tool-map]
  (->> (vals tool-map)
       (map (fn [{:keys [name description parameters]}]
              {:name name :description description :parameters parameters}))
       (sort-by :name)
       vec))

(defn- pin-model
  "`agent` with its policy's model alias resolved: the model its Run calls
   throughout, whatever the alias names later."
  [agent]
  (registry/ensure-models-loaded!)
  (cond-> agent
    (get-in agent [:agent/model-policy :model])
    (update-in [:agent/model-policy :model] registry/resolve-alias)))

(defn- granted-model-specs
  "The models a SCI program of `agent` declares (`roster/granted-models`),
   each alias resolved to its registry id now, as model specs in id order;
   empty for a program that declares none."
  [agent]
  (registry/ensure-models-loaded!)
  (->> (roster/granted-models agent)
       (into (sorted-set) (map registry/resolve-alias))
       (mapv (fn [id] {:model id}))))

(defn- model-entry-changed!
  "When the registry entries of the models a Run calls (`specs`, nil for one
   it does not call) are no longer the ones its inputs id was computed from
   (`before`, their `model-inputs` then), the Run drops its inputs id and
   says so (`:inputs-drifted?`): its model calls were not all shaped alike,
   so no single id says what it was presented with, and it enters no
   Scorecard (a resume runs its cell again). The same when what they are
   charged as is no longer what the Run recorded at its start (the
   `:charging-id` of its metrics, `charging-id`): a subscription model's
   list price entry, at whose rates its grant is counted."
  [rc run-id before specs]
  (when (or (not= before (mapv #(some-> % model-inputs) specs))
            (and (not (:inputs-drifted? @(:metrics rc)))
                 (not= (:charging-id @(:metrics rc)) (charging-id specs))))
    (log/warn ::model-entry-changed "A model's registry entry changed during the Run: it records no inputs id" {:run/id run-id :models (mapv :model specs)})
    (update-llm-metrics! rc #(-> % (dissoc :inputs-id :charging-id) (assoc :inputs-drifted? true)))))

(defmacro ^:private with-model-entry-checked
  "`body` (one or more model calls), then `model-entry-changed!`."
  [rc run-id before specs & body]
  `(try ~@body
        (finally (model-entry-changed! ~rc ~run-id ~before ~specs))))

(defn- compaction-spec
  "Record the same resolved summary route used at turn admission."
  [agent model-spec policy]
  (let [{:keys [auto-compact? compaction-model] :or {auto-compact? true}} (:agent/program agent)]
    (when auto-compact?
      (let [route (chat-agent/summary-route model-spec compaction-model)]
        (when (and policy (not (contains? (:providers policy) (:provider route))))
          (throw (ex-info "Summary provider exceeds the host delegation policy"
                          {:type ::delegation/exceeds-policy :agent/id (:agent/id agent)
                           :provider (:provider route)})))
        route))))

(defn- llm-inputs
  "The `run-inputs` of an LLM Run that starts with `instructions`, offers
   `tool-map`, calls the model `model-spec`, compacts with `compaction` (a
   model spec, or nil) and installs the sandbox extensions `sandbox` (the
   AgentDef's `:sandbox` ids): what they resolve to in this process's
   registry (`extensions/refs`), since a changed extension changes what the
   candidate can call while its name, in the AgentDef, stays the same."
  [instructions tool-map model-spec compaction {sandbox :agent/sandbox {:keys [speaker-id execution-mode compact-tool-steps?]} :agent/program}]
  (cond-> {:inputs/kind :llm
           :interpreter-version interpreter-version
           :prompt-id (prompt-id instructions)
           :tools (tool-inputs tool-map)
           :model (model-inputs model-spec)}
    speaker-id (assoc :speaker-id speaker-id)
    execution-mode (assoc :execution-mode execution-mode :provider-policy (claude-code/execution-policy))
    compaction (assoc :compaction (model-inputs compaction))
    compact-tool-steps? (assoc :compact-tool-steps? true)
    (seq sandbox) (assoc :sandbox (extensions/refs sandbox))))

(defn speaker-id
  "Identity of reviewed bounded speaker source. The host supplies the source
   separately at hire and resume. An AgentDef cannot install code by itself."
  [source]
  (when-not (and (string? source) (seq source))
    (throw (ex-info "Invalid speaker source" {:type ::invalid-speaker})))
  (hasch/uuid [:dvergr/bounded-speaker source]))

(defn check-speaker!
  "Check the host's reviewed source before granting or starting a bounded hire."
  [program protocol source]
  (when (or (contains? program :speaker-id) (some? source))
    (when-not (and (nil? protocol) (= :llm (:kind program)) (not (:single-use? program))
                   (uuid? (:speaker-id program))
                   (= (:speaker-id program) (speaker-id source)))
      (throw (ex-info "Hire requires matching reviewed speaker source" {:type ::invalid-speaker})))))

(defn- with-experiment-inputs [inputs host-options]
  (cond-> inputs
    (and inputs (contains? host-options :experiment-capabilities))
    (assoc :experiment-capabilities
           (into {} (for [kind (cond-> [:evaluators :world-setups]
                                 (contains? (:experiment-capabilities host-options) :invocations) (conj :invocations))]
                      [kind (if (= :invocations kind)
                              (invocations/refs (:experiment-capabilities host-options))
                              (set (keys (get-in host-options [:experiment-capabilities kind]))))])))
    (and inputs (contains? host-options :delegation-policy))
    (assoc :delegation-policy (delegation/inputs (:delegation-policy host-options)))))

(defn run-inputs
  "What a Run of `agent` will present to its candidate when it starts now,
   as portable data: the inputs resolved at Run start that are not in the
   AgentDef or the EnvironmentDef, so not in an ExperimentDef's identity.

   - An LLM program: the interpreter version, assembled system prompt (by its `prompt-id`), the
     tools offered (`tool-inputs`), the resolved model (`model-inputs`) and,
     when its AgentDef names sandbox extensions, what they resolve to in the
     process's extension registry (`extensions/refs`), which the Run installs.
   - A protocol (`protocol`, the environment's): its ref, the resolved model
     of the AgentDef's policy, and what the protocol's own `:inputs` says
     (`dvergr.agent.evaluation/make-protocol`).
   - A SCI program: exact program data, interpreter version, the SCI
     interpreter's own version (`sci-interpreter-version`) and resolved
     sandbox extension revisions. Task data remains the EnvironmentDef's input.
     One that declares models (`:models`) adds each granted model resolved
     now (`model-inputs`: its registry id, provider, registry entry and
     rates), in id order, and the Claude Code execution policy when one of
     them is a Claude Code model.
   - Any other program: nil. A deterministic program (`:echo`, `:scripted`)
     resolves nothing at Run start: everything it does is in its AgentDef.

   The LLM case reads the bound context's workspace, as the Run reads its
   world's (`llm-instructions`). `inputs-id` is its content id."
  ([agent] (run-inputs agent nil))
  ([agent protocol]
   (cond
     protocol
     (let [agent (pin-model agent)]
       (cond-> {:inputs/kind :protocol
                ;; the interpreter runs the protocol's candidate: its limits
                ;; and how a stop is certified are this version's
                :interpreter-version interpreter-version
                :protocol (:ref protocol)
                :model (model-inputs (:agent/model-policy agent))}
         (:inputs protocol)
         (assoc :protocol-inputs
                (let [inputs ((:inputs protocol) agent)]
                  (when-not (roster/data-value? inputs)
                    (throw (ex-info "Protocol :inputs must return portable data"
                                    {:type ::non-portable-protocol-inputs :protocol (:ref protocol)})))
                  inputs))))

     (= :llm (get-in agent [:agent/program :kind]))
     (let [tool-map (tools/normalize-tools (or (:agent/tools agent) #{}))
           spec (resolve-model-spec agent)]
       (llm-inputs (llm-instructions agent tool-map) tool-map spec (compaction-spec agent spec nil) agent))

     (= :sci (get-in agent [:agent/program :kind]))
     (let [models (mapv model-inputs (granted-model-specs agent))]
       (cond-> {:inputs/kind :sci :program (:agent/program agent)
                :interpreter-version interpreter-version
                ;; a SCI program's own version: changing it re-runs program
                ;; candidates only
                :sci-interpreter-version sci-interpreter-version}
         (seq (:agent/sandbox agent)) (assoc :sandbox (extensions/refs (:agent/sandbox agent)))
         (seq models) (assoc :models models)
         (some #(= :claude-code (:provider %)) models)
         (assoc :provider-policy (claude-code/execution-policy))))

     :else nil))
  ([agent protocol host-options]
   (with-experiment-inputs (run-inputs agent protocol) host-options)))

(defn inputs-id
  "The content id of `run-inputs` (`:attempt/inputs-id`); nil for nil (a
   deterministic program, which resolves nothing at Run start)."
  [inputs]
  (when (some? inputs) (hasch/uuid [:dvergr/run-inputs inputs])))

(defn run-charging-id
  "The charging id (`charging-id`) a Run of `agent` records when it starts
   now, under `protocol` when the environment names one: what the models it
   calls are charged as when that is not their own rates (a subscription
   model at its list price); nil otherwise. Not part of the inputs id, so
   the inputs id of a stored cell does not depend on it; a resume compares
   it for the cells that recorded one."
  ([agent] (run-charging-id agent nil))
  ([agent protocol]
   (charging-id
    (cond
      protocol [(:agent/model-policy (pin-model agent))]
      (= :llm (get-in agent [:agent/program :kind]))
      (let [spec (resolve-model-spec agent)] [spec (compaction-spec agent spec nil)])
      (= :sci (get-in agent [:agent/program :kind])) (granted-model-specs agent)
      :else nil))))

(defn- new-program-context
  [control-room work-room run-id agent budget-dollars chat-id rc]
  (let [system-id (room-context/room-system-id work-room)
        ;; Model messages, tool results, authorization receipts, and costs are
        ;; control-plane evidence. Keep that trace in the parent even when the
        ;; work plane is later discarded.
        ;; The control room can have a durable ledger while the Run has
        ;; no message store. Give storeless work its own lazy scratch DB.
        ;; Its delay holds neither the Room nor its world. With a system
        ;; id the sandbox resolves `*room*` in the selected world.
        work-db (let [st (:store work-room)]
                  (cond
                    system-id nil
                    (store-dh/datahike-store? st) (delay (:conn st))
                    :else (run-traces/scratch-connection work-room)))
        trace-db (run-traces/ensure-connection! control-room)
        ws (::workspace rc)
        chat-ctx (turn/new-working-ctx
                  {:execution-ctx (:ctx work-room)
                   :chat-id chat-id
                   :title (str "agent-task " (name (:agent/id agent)))
                   :agent-id (:agent/id agent)
                   :sandbox-extensions (:agent/sandbox agent)
                   :budget-dollars budget-dollars
                   :db-conn work-db
                   :trace-conn trace-db
                   ;; with a room id the sandbox resolves `*kb*` when it is
                   ;; used, in the world then selected
                   :room-id system-id
                   :room-runtime-id (:id work-room)
                   :room-incarnation (:incarnation work-room)
                   ;; provider-free children, or children whose grant funds
                   ;; their provider calls (`child-program-authority`)
                   :agent-program-ceiling (child-program-authority run-id rc)
                   ;; in a workspace: the actor's session, copied into the
                   ;; Run's world at its birth, under the session's one
                   ;; capability identity (functions it holds select this
                   ;; Run's binding)
                   :sci-component (when (:expected ws) (:key ws))
                   :capability-id (:capability-id ws)})]
    chat-ctx))

(defn- register-session-release!
  "Release the Run's session from its world once the Run's work joined. In a
   workspace the session is snapshot first: what a completed Run
   fast-forwards the workspace to."
  [rc chat-ctx work-room]
  (register-cleanup!
   rc (fn []
        (when-let [ws (::workspace rc)]
          (workspace/capture! ws (chat-context/sci-context-in chat-ctx (:ctx work-room))))
        (chat-context/release-sci-in! chat-ctx (:ctx work-room)))))

(defn- llm-tool-context [control-room room chat-ctx agent run-id rc]
  (let [system-id (room-context/room-system-id room)
        tool-map (tools/normalize-tools (or (:agent/tools agent) #{}))
        work-db (run-traces/connection room)]
    {:tool-map tool-map
     :tool-ctx
     (-> (tools/make-context
          {:db-conn work-db
           :chat-ctx chat-ctx
           :sci-ctx (chat-context/sci-context-in chat-ctx (:ctx room))
           :tools tool-map
           :isolation :sci
           :execution-ctx (:ctx room)
           :control-room control-room
           ;; Delegation tools are adapters over the same Run interpreter as
           ;; the SCI API. Carry structural parentage and the identical
           ;; attenuation policy across this boundary explicitly.
           :run-id run-id
           :deadline-nanos (:deadline-nanos rc)
           :agent-program-ceiling (child-program-authority run-id rc)
           :actor (:agent/id agent)
           :model-policy (:agent/model-policy agent)})
         (assoc :workspace-roots
                (when system-id (system-rooms/room-load-roots (:ctx room) system-id)))
         (assoc :kb-conn
                (when system-id (system-rooms/room-kb-conn (:ctx room) system-id)))
         (assoc :room room))}))

;; ---------------------------------------------------------------------------
(defn- model-step-usage [budget uncertain?]
  (cond-> (select-keys budget [:used :by-type :by-model :unreported-types])
    uncertain? (update :unreported-types (fnil into #{}) [:input-tokens :output-tokens])))

(defn- completed-model-step-usage [budget disposition cancelled? failure]
  ;; :error is also a model-quality verdict after a measured response (e.g.
  ;; repeated empty output). Provider failures already mark the chat budget
  ;; incomplete at the call boundary. Only explicit :model verdicts occur
  ;; after response accounting: :error may also be an exception during that
  ;; accounting (malformed usage). Never treat that as an acknowledged step.
  (model-step-usage budget
                    (or cancelled?
                        (case disposition
                          (:complete :readmit :stopped) false
                          :error (not= :model (:kind failure))
                          true))))

(defn- rethrow-cancelled
  "Rethrow `t` when it is the cancellation of the enclosing task, else nil."
  [t]
  (when (spindel/cancelled? t) (throw t)))

(defn- candidate-max-model-steps
  "The model-step bound of an LLM AgentDef's candidate: its program's (else
   the default), lowered by the environment's `:max-model-steps` (`limits`)."
  [agent limits]
  (let [own (or (get-in agent [:agent/program :max-model-steps]) default-max-model-steps)]
    (min own (or (:max-model-steps limits) own))))

(def ^:private budget-exhausted
  "The `:failure` of a Run stopped because its budget is spent: which limit
   stopped it, as data (`:limit`; `evaluation`'s `:stopped-by :budget`)."
  {:kind :model :cause "budget exhausted" :limit :budget-dollars})

(def ^:private default-budget-dollars
  "The budget of an LLM Run whose program names none and that spends no
   wallet."
  1.0)

(defn model-call-bound
  "How many model calls a Run of `agent` makes at most under the
   environment's `limits`: an LLM program's model steps
   (`candidate-max-model-steps`), a SCI program's model calls
   (`:max-model-calls`); nil for a program that calls no model."
  [agent limits]
  (case (get-in agent [:agent/program :kind])
    :llm (candidate-max-model-steps agent limits)
    :sci (when (roster/granted-models agent)
           (get-in agent [:agent/program :max-model-calls] sci-program/default-max-model-calls))
    nil))

(defn- run-model-scope [control-room run-id rc]
  (some-> (resource/model-scope control-room run-id)
          (assoc :cancel? #(cancel-requested? rc)
                 :dispatch-owner (:dispatch-owner rc))))

(defn- run-budget-dollars
  "The budget of a Run in dollars: the least of what its program names
   (`own`, nil when it names none), the environment's `:budget-dollars`
   (`limits`) and, when the Run spends a wallet (`spend-wallet`), what that
   wallet holds for a fixed grant. A draw-only wallet starts empty and
   its chain is checked on each reservation. The default applies when
   neither a fixed grant nor an explicit program budget supplies a limit."
  [control-room run-id own default limits spend-wallet]
  (let [wallet (when spend-wallet
                 (let [amount (resource/wallet-microdollars control-room run-id)]
                   (when-not (and (zero? amount)
                                  (seq (resource/wallet-funding-chain control-room (:wallet spend-wallet))))
                     (/ (double amount) 1e6))))]
    (apply min (map double (remove nil? [(or own (when-not wallet default))
                                         (:budget-dollars limits)
                                         wallet])))))

(defn- init-llm-runtime!
  "Host work: build an LLM Run's working context, tools and model inputs."
  [control-room work-room run-id chat-id agent task rc limits budget-dollars spend-wallet]
  (when-let [expected (get-in agent [:agent/program :provider-policy])]
    (when-not (= expected (claude-code/execution-policy))
      (throw (ex-info "Admitted Claude Code policy changed" {:type ::provider-policy-drift}))))
  (when (get-in agent [:agent/program :single-use?])
    ;; The Run owns exactly ONE conserved admission, under one stable id per
    ;; Run, so a lost acknowledgement or a failure before the provider's
    ;; entry replays as the same debit (a duplicate), and initialization
    ;; goes on. Only its entry is claimed once (`bounded-exchange!`).
    (resource/consume! control-room run-id
                       {:id (resource/cli-admission-id run-id)
                        :resources {resource/cli-run-admissions 1M}}))
  (let [chat-ctx
        (new-program-context control-room work-room run-id agent budget-dollars chat-id rc)
        _ (register-session-release! rc chat-ctx work-room)
        {:keys [tool-map tool-ctx]}
        (llm-tool-context control-room work-room chat-ctx agent run-id rc)
        ;; every model step calls the model the inputs id names: an alias
        ;; re-registered mid-Run does not move it
        model-spec (let [spec (resolve-model-spec agent)]
                     ;; aliases come from models.edn too
                     (registry/ensure-models-loaded!)
                     (cond-> spec
                       (:model spec) (update :model registry/resolve-alias)))
        ;; Host initialization runs outside the engine's world processing.
        instructions (spindel/with-world (:ctx work-room)
                       (llm-instructions agent tool-map))
        ;; resuming from a checkpoint: the conversation so far is the stopped
        ;; Run's, up to its checkpoint, system prompt included; the inputs id
        ;; names the system prompt it continues with
        resumed (:messages (::resume agent))
        sent (if resumed
               (some #(when (= :system (:message/role %)) (:message/content %)) resumed)
               instructions)
        compaction (compaction-spec agent model-spec (:delegation-policy rc))
        inputs (with-experiment-inputs
                 (llm-inputs sent tool-map model-spec compaction agent)
                 rc)]
    (update-llm-metrics!
     rc
     (constantly
      (cond->
       {:prompt-id (:prompt-id inputs)
        ;; what this Run presented to its model, as `run-inputs` predicts
        ;; it: what a resume compares
        :inputs-id (inputs-id inputs)
        :provider (:provider model-spec)
        :model (:model model-spec)
        :model-steps 0
        :usage {}}
        ;; what its calls are charged as, when not at the model's own
        ;; rates: compared as the inputs id is
        (charging-id [model-spec compaction]) (assoc :charging-id (charging-id [model-spec compaction]))
        (seq limits) (assoc :limits {:max-model-steps (:max-model-steps limits)
                                     :budget-dollars budget-dollars}))))
    (if resumed
      (chat-context/replace-messages! chat-ctx resumed)
      (let [[system user] (initial-messages instructions task)
            before (remove #(= :system (:message/role %)) (::before rc))]
        (chat-context/add-message! chat-ctx system)
        ;; a follow-up: what was said before, under this Run's instructions
        (when (seq before)
          (chat-context/replace-messages! chat-ctx (into (vec (chat-context/get-messages chat-ctx)) before)))
        (chat-context/add-message! chat-ctx (-> (cond-> user (seq before) (update :content follow-up))
                                                (update :content with-access (::access rc))))))
    ;; Pin the exchange inputs once. The dispatch and cancellation checks
    ;; themselves run on every entry, even when the Run resumes.
    (let [mode (get-in agent [:agent/program :execution-mode])
          room-id (:id work-room)]
      {:chat-ctx chat-ctx
       :posted (atom (turn/tool-activity-count chat-ctx))
       :control-room control-room :rc rc :activity (volatile! (select-keys (::resume agent) [:outputs-nudged?]))
       :single-use? (get-in agent [:agent/program :single-use?])
       :spend-wallet spend-wallet :required-outputs (seq (:required-outputs limits))
       :inputs [(:model inputs) (:compaction inputs)]
       :specs [model-spec compaction]
       :provider-policy (:provider-policy inputs)
       :opts {:provider (:provider model-spec) :model (:model model-spec)
              :tools tool-map :tool-ctx tool-ctx
              :cancel? (turn/cancel?-fn chat-ctx (:ctx work-room) #(cancel-requested? rc))
              :auto-compact? (get-in agent [:agent/program :auto-compact?] true)
              :compact-tool-steps? (get-in agent [:agent/program :compact-tool-steps?])
              :summary-route compaction
              :run-id run-id :before-dispatch #(enter-provider! rc)
              ;; An external adapter enters the work room as this Run.
              :model-opts (cond-> (merge {:room-id (if (keyword? room-id) (subs (str room-id) 1) (str room-id))
                                          :actor (:agent/id agent) :run-id run-id}
                                         (output-options agent))
                            mode (assoc :execution-mode mode
                                        :expected-provider-policy (:provider-policy inputs)))}})))

(def ^:private max-guidance
  "Characters a host may hand over at one step: several messages of a person."
  65536)

(defn- take-guidance!
  "What the person has added for `step`, or nil."
  [{take! :take-guidance!} step]
  (when-let [text (when take! (take! step))]
    (when-not (and (string? text) (<= 1 (count text) max-guidance))
      (throw (ex-info "Invalid guidance" {:type ::invalid-guidance})))
    text))

(defn- before-posting
  "What a person added while the model wrote its last reply, as that model
   reads it. The note is part of the message: a system message would leave its
   place in the conversation with providers that keep one system prompt."
  [text]
  (str text "\n\n"
       "<note>I added this while you were writing your last reply, which was held back: I have not seen it. "
       "Only your next reply is posted, so it must stand alone and answer both my earlier request and what I added. "
       "Repeat what your last reply answered, and leave out only what I changed or withdrew. "
       "Do not mention this note.</note>"))

(def ^:private max-hired-answer
  "Characters of a hired Run's answer in a note; its whole result stays
   readable through its handle."
  8000)

(defn- hired-line
  "What the hirer needs to know about a hired Run that ended with `result`."
  [actor {:run/keys [id status settlement-status settlement-error value error reason world]}]
  (let [answer (some-> (or value error reason) result-content)]
    (str "## " (name actor) ", Run " id ": " (name status) "\n"
         (cond
           (= :merged settlement-status) "Its changes are merged into the world that hired it.\n"
           (= :review settlement-status)
           (str "Its changes are not merged" (when settlement-error (str " (" settlement-error ")")) ". They wait in its fork " world
                ": look with (dvergr.room/review " world "), then (dvergr.room/merge! (dvergr.agent/room-id) " world ") or (dvergr.room/discard! " world ").\n")
           settlement-status (str "Its changes are " (name settlement-status) ".\n"))
         (when answer
           (str "\n" (subs answer 0 (min max-hired-answer (count answer)))
                (when (< max-hired-answer (count answer)) "\n[cut: read the whole with (dvergr.agent/result handle)]"))))))

(defn- unread-hires!
  "The handles of the Runs this Run hired and whose result it has not read."
  [{:keys [hired control-room run-id]}]
  (when (seq @hired)
    (let [read (set (:run/caused-by (run/run control-room run-id)))]
      (seq (swap! hired (fn [handles] (into [] (remove #(read (:run/id %))) handles)))))))

(defn- hired-note!
  "A note about the hired Runs that ended and whose result this Run has not
   read, which then counts as read; nil when there are none. A cancelled Run
   is left out: whoever cancelled it knows."
  [{:keys [hired control-room run-id] :as rc}]
  (when-let [ended (seq (filter #(realized? (.-ended ^RunHandle %)) (unread-hires! rc)))]
    (let [ids (into #{} (map :run/id) ended)
          told (remove #(= :cancelled (:run/status @(.-ended ^RunHandle %))) ended)]
      (swap! hired (fn [handles] (into [] (remove (comp ids :run/id)) handles)))
      (doseq [handle told] (run/record-cause! run-id (:run/id handle)))
      (when (seq told)
        (str "<note>Runs that you hired have ended.\n\n"
             (str/join "\n\n" (map #(hired-line (.-actor ^RunHandle %) @(.-ended ^RunHandle %)) told))
             "</note>")))))

(defn- await-hired-note!
  "Park the model task between steps. A live message or the end of any
   direct hire wakes it. Waking does not consume a child result."
  [{:keys [inbox guidance-ready? on-wait] :as rc} step]
  (spindel/task
   (loop []
     (let [world (spindel/current-world)
           h (host/blocking (coordination/arm! inbox world))
           answer (host/blocking
                   (or (when (and guidance-ready? (compare-and-set! guidance-ready? true false))
                         (take-guidance! rc step))
                       (coordination/take-note! inbox) (hired-note! rc)
                       (when (seq (unread-hires! rc)) ::wait)))]
       (if (= ::wait answer)
         (do
           (when on-wait (host/blocking (on-wait true)))
           (spindel/await h)
           (when on-wait (host/blocking (on-wait false)))
           (recur))
         (do (host/blocking (coordination/wake! inbox)) answer))))))

(defn- undecided-note
  "A note naming the forks of `work-room` that are neither merged nor
   discarded: the Run's own work cannot be merged over them."
  [work-room]
  (when-let [forks (seq (d/unsettled-forks work-room))]
    (str "<note>These forks are neither merged nor discarded, and until they are your own work cannot be merged either: "
         (str/join ", " (map (comp str :id) forks))
         ". Decide each: (dvergr.room/merge! (dvergr.agent/room-id) fork) or (dvergr.room/discard! fork).</note>")))

(def ^:private held-back
  (str "\n\n<note>Your last reply was held back for this. Only your next reply is given, "
       "so it must stand alone. If other hired Runs still work, just reply: you are told when they end.</note>"))

(defn- bounded-exchange!
  "Host side of one step. Each charge uses the Run and absolute step,
   including after resume. A correction still needs a new admission."
  [{:keys [chat-ctx opts inputs specs provider-policy single-use? required-outputs
           spend-wallet activity control-room rc max-model-steps]} model-step failure]
  (let [run-id (:run-id opts)]
    (when (and provider-policy (not= provider-policy (claude-code/execution-policy)))
      (throw (ex-info "Claude Code execution policy changed" {:type ::provider-policy-drift})))
    (when (and single-use? (zero? model-step) (not (resource/claim-cli-entry! control-room run-id)))
      (throw (ex-info "A single-use Run is entered once" {:type ::single-use-entered :run/id run-id})))
    (binding [chat-agent/*turn-failure* failure
              chat-agent/*run-activity* activity
              resource/*spend-wallet* (some-> spend-wallet (resource/spending [:llm-step run-id model-step]))
              resource/*model-scope* (run-model-scope control-room run-id rc)]
      (let [outcome (with-model-entry-checked rc run-id inputs specs
                      (enter-candidate! rc)
                      ;; The host can steer only at a step boundary. Treat
                      ;; its input as a user message under normal admission.
                      (when-let [text (when (pos? model-step) (take-guidance! rc model-step))]
                        (chat-context/add-message! chat-ctx {:role :user :content text}))
                      (when-let [note (coordination/take-note! (:inbox rc))]
                        (chat-context/add-message! chat-ctx {:role :user :content note}))
                      (when-let [note (hired-note! rc)]
                        (chat-context/add-message! chat-ctx {:role :user :content note}))
                      (chat-agent/run-agent-turn!
                       chat-ctx (cond-> (assoc opts :turn-number model-step)
                                  (:on-stage rc) (assoc :on-stage (:on-stage rc))
                                  (:on-text rc)
                                  (assoc :on-text (fn [delta]
                                                    ;; A failed display must not retry a paid call.
                                                    (try ((:on-text rc) model-step delta)
                                                         (catch Exception _ nil)))))))]
        (if-let [note (when (and (= :complete outcome) required-outputs
                                 (not (:outputs-nudged? @activity)))
                        (missing-outputs-note (:tool-ctx opts) required-outputs))]
          (do (vswap! activity #(-> % (assoc :outputs-nudged? true) (dissoc :silent?)))
              (chat-context/add-system-note! chat-ctx note :important? true)
              :continue)
          ;; What was added while the model wrote its answer belongs to this
          ;; Run too, if it may take another step. Else the host keeps it.
          (if-let [text (when (and (= :complete outcome)
                                   (< (inc model-step) max-model-steps)
                                   (not (chat-context/budget-exceeded? chat-ctx)))
                          (take-guidance! rc (inc model-step)))]
            (do (vswap! activity dissoc :silent?)
                (chat-context/add-message! chat-ctx {:role :user :content (before-posting text)})
                :continue)
            outcome))))))

(defn- execute-llm-program
  "Run the shared speaker in a child of the Run's task. The bounded
   host checks each readmission and records the evaluation outcome.
   Each blocking model round-trip is host work of that task
   (`host/stall-bounded`: a stalled provider stream stops it, cancelling the
   Run interrupts it and closes its stream), so cancelling the Run stops the
   loop between and within steps.

   The working context is built through the SCI sandbox (`turn/new-working-ctx`).
   At each gap between model steps the Run checkpoints itself
   (`checkpoint/write!`); a resumed Run (`::resume`) starts from its
   predecessor's checkpoint: its conversation and the next step."
  [control-room work-room run-id chat-id agent task trigger rc limits]
  (let [max-model-steps (candidate-max-model-steps agent limits)
        ;; the one ledger (doc/worlds-and-forks.md, Worlds, savepoints and
        ;; budgets): a Run allocated microdollars spends its wallet
        spend-wallet (resource/spend-wallet control-room run-id)
        budget-dollars (run-budget-dollars control-room run-id
                                           (get-in agent [:agent/program :budget-dollars])
                                           default-budget-dollars limits spend-wallet)
        limits (cond-> limits (seq limits) (assoc :max-model-steps max-model-steps))]
    (spindel/task
     (let [{:keys [chat-ctx posted opts activity] :as runtime}
           (try
             (host/blocking
              (when-let [signal (:guidance-ready? rc)]
                ;; The flag covers steering before the waiter is armed. A
                ;; wake alone cannot admit a call, only actual guidance can.
                (add-watch signal run-id (fn [_ _ _ ready?]
                                           (when ready? (coordination/wake! (:inbox rc)))))
                (register-cleanup! rc #(remove-watch signal run-id)))
              (assoc (init-llm-runtime! control-room work-room run-id chat-id agent task rc limits budget-dollars spend-wallet)
                     :max-model-steps max-model-steps))
             (catch Throwable t
               (rethrow-cancelled t)
               (throw (ex-info "LLM runtime initialization failed"
                               {:type ::runtime-initialization-failed
                                :agent/id (:agent/id agent)}
                               t))))
           first-step (if-let [{:keys [step]} (::resume agent)] (inc step) 0)]
       ;; Resume at the absolute step. Reuse the Run's text hashes across gaps.
       (speaker/drive
        [model-step first-step text-cache (capture/text-cache)]
        (let [failure (volatile! nil)
              ;; An in-flight call has no complete usage report yet. If
              ;; cancellation stops it, terminal metrics must not retain the
              ;; previous step's known totals.
              _ (update-llm-metrics! rc update :usage model-step-usage true)
              outcome
              (try
                (host/stall-bounded (bounded-exchange! runtime model-step failure))
                (catch Throwable e
                  (rethrow-cancelled e)
                  {::step-error e}))
              disposition (turn-outcome/disposition outcome)
              budget (host/blocking (chat-context/get-budget chat-ctx))
              _ (when-not (or (#{:cancelled :error} disposition) (::step-error (when (map? outcome) outcome)))
                  (host/blocking (reset! (:conversation rc) (chat-context/get-messages chat-ctx))))
              _ (update-llm-metrics!
                 rc merge {:model-steps (inc model-step)
                           :usage (completed-model-step-usage budget disposition (cancel-requested? rc) @failure)})
              ;; posting the turn's rows is a durable write: host work
              _ (host/blocking
                 (turn/post-turn-activity! control-room (:agent/id agent) chat-ctx posted run-id trigger))
              ;; A question suspends the model loop, never the SCI tool or a
              ;; provider stream. No extra step beyond the admitted bounds.
              _ (when-let [ready (get-in @(:inbox rc) [:question :ready])]
                  (when (and (#{:readmit :complete} disposition)
                             (< (inc model-step) max-model-steps)
                             (not (host/blocking (chat-context/budget-exceeded? chat-ctx))))
                    (spindel/await (spindel/timeout ready 30000 false))
                    (host/blocking (coordination/finish-question! (:inbox rc)))))
              ;; Hold an early answer for live mail or an unread result.
              ;; Only a Run with hires needs to arm a wakeup. A Run that
              ;; leaves work undecided gets one reminder.
              hired-note (when (and (= :complete disposition)
                                    (< (inc model-step) max-model-steps)
                                    (not (host/blocking (chat-context/budget-exceeded? chat-ctx))))
                           (or (if (seq @(:hired rc))
                                 (spindel/await (await-hired-note! rc (inc model-step)))
                                 (coordination/take-note! (:inbox rc)))
                               (when-not (:forks-nudged? @activity)
                                 (when-let [note (host/blocking (undecided-note work-room))]
                                   (vswap! activity assoc :forks-nudged? true)
                                   note))))]
          (cond
            (and (map? outcome) (contains? outcome ::step-error))
            (let [e (::step-error outcome)
                  f (if (dispatch/insufficient-funds? e)
                      ;; a call the Run's wallet did not cover was refused
                      ;; before it started: its budget is spent
                      budget-exhausted
                      {:kind :infrastructure :cause (str (ex-message e))})
                  f (assoc f :model-step model-step)]
              (update-llm-metrics! rc assoc :failure f)
              (throw (ex-info (str "LLM model step failed: " (:cause f))
                              {:type ::llm-model-step-failed
                               :agent/id (:agent/id agent)
                               :model-step model-step
                               :failure f}
                              e)))

            (= :cancelled disposition)
            (cancelled! run-id)

            (= :error disposition)
            ;; Why the turn failed, as the turn recorded it: the model's own
            ;; failure is a verdict about the model, not a fault to retry.
            (let [f (assoc (or @failure {:kind :infrastructure :cause "unknown turn error"})
                           :model-step model-step)]
              (update-llm-metrics! rc assoc :failure f)
              (throw (ex-info (str "LLM model step failed (" (name (:kind f)) "): " (:cause f))
                              {:type ::llm-model-step-failed
                               :agent/id (:agent/id agent)
                               :model-step model-step
                               :failure f})))

            (= :stopped disposition)
            (let [reason (:reason outcome)
                  diagnostic (turn-outcome/diagnostic outcome)]
              (update-llm-metrics! rc assoc :failure
                                   {:kind :model :cause diagnostic
                                    :reason reason :model-step model-step})
              (speaker/finish (program-result :failed nil reason diagnostic)))

            hired-note
            (do (vswap! activity dissoc :silent?)
                (host/blocking (chat-context/add-message! chat-ctx {:role :user :content (str hired-note held-back)}))
                (speaker/again text-cache))

            (= :complete disposition)
            (if-let [value (if (:silent? @activity) "" (host/blocking (last-assistant-content chat-ctx)))]
              (speaker/finish (program-result :completed value))
              (throw (ex-info "LLM program completed without an assistant result"
                              {:type ::missing-llm-result
                               :agent/id (:agent/id agent)})))

            ;; `:budget-exhausted`: the turn's compaction summary spent the
            ;; budget before its model call (below)
            (not= :readmit disposition)
            (throw (ex-info "Unknown LLM model-step outcome"
                            {:type ::unknown-model-step-outcome
                             :outcome outcome
                             :model-step model-step}))

            (host/blocking (chat-context/budget-exceeded? chat-ctx))
            ;; An interactive Run waits for more budget. A Run under
            ;; verification (deferred settlement: an evaluation) has no one to
            ;; extend it, and a waiting Run cannot be certified: running out of
            ;; budget is then its verdict, scored like any failure.
            (if (= :deferred (some-> work-room :meta deref :settlement-policy))
              (let [f {:kind :model :cause "budget exhausted"
                       ;; which limit stopped it, as data (`:limit`)
                       :limit :budget-dollars :model-step model-step}]
                (update-llm-metrics! rc assoc :failure f)
                (throw (ex-info "LLM program exhausted its budget"
                                {:type ::budget-exhausted
                                 :agent/id (:agent/id agent)
                                 :failure f})))
              (speaker/finish (program-result :waiting nil :budget-exhausted)))

            (>= (inc model-step) max-model-steps)
            (do (update-llm-metrics! rc assoc :failure
                                     {:kind :model :cause "model-step bound reached"
                                      ;; which limit stopped it, as data: an
                                      ;; evaluator may score it (`:stopped-by`)
                                      :limit :max-model-steps
                                      :model-step model-step})
                (throw (ex-info "LLM program exceeded its model-step bound"
                                {:type ::model-step-limit-exceeded
                                 :agent/id (:agent/id agent)
                                 :max-model-steps max-model-steps})))

            ;; the gap after this step: a checkpoint to resume the Run from
            ;; (port step 7). A failed write costs resumability, not progress
            :else
            (let [saved (try
                          (host/blocking
                           (chat-agent/observe-stage
                            (:on-stage rc) :checkpoint
                            (fn []
                              (checkpoint/write!
                               {:control-room control-room :work-world (:ctx work-room) :run-id run-id
                                :step model-step :agent (dissoc agent ::protocol ::resume ::limits) :task task
                                :outputs-nudged? (:outputs-nudged? @activity)
                                :delegation-policy (:delegation-policy rc)
                                :authority (checkpoint-authority rc)
                                :limits (::limits agent)
                                :messages (chat-context/get-messages chat-ctx) :tools (:tools opts)
                                :family-quiescent? #(run/family-quiescent? run-id)
                                :text-cache text-cache}))))
                          (catch Throwable t
                            (rethrow-cancelled t)
                            (log/warn ::checkpoint/checkpoint-not-written "A Run checkpoint was not written; the Run goes on" {:run/id run-id :model-step model-step
                                                                                                                               :type (:type (ex-data t)) :error (ex-message t)})
                            nil))
                  decision (if-let [source (:speaker-source rc)]
                             (host/cancellable
                              (sci-speaker/gap-decision! source (:id control-room) (:agent/id agent) model-step))
                             ::speaker/request)]
              (case decision
                ::speaker/request (speaker/again text-cache)
                ::speaker/paused
                (cond
                  (= :deferred (some-> work-room :meta deref :settlement-policy))
                  (do (update-llm-metrics! rc assoc :failure
                                           {:kind :model :cause "speaker paused" :model-step model-step})
                      (speaker/finish (program-result :failed nil :speaker-paused "Speaker paused during evaluation")))
                  (= :written (:status saved))
                  (speaker/finish (program-result :cancelled nil :speaker-paused))
                  :else (throw (ex-info "Speaker pause requires a current checkpoint"
                                        {:type ::missing-speaker-checkpoint :model-step model-step}))))))))))))

(defrecord CandidateLimit [limit value])

(defn candidate-limit
  "What an environment protocol's `:run` returns when it stopped its
   candidate at the candidate's model-step bound (the protocol context's
   `:max-model-steps`): `limit` is `:max-model-steps`, `value` the Run's
   portable value so far. The Run fails as an LLM program's does at that
   bound (a model failure naming its `:limit`), so its evaluation says the
   bound stopped it (`:stopped-by :model-steps`) and certifies it by the
   environment's `:on-limit`; `value` stays the Run's (`:run/value`) for its
   evaluator. The protocol's own ends (a driver's step bound, say) are not
   the candidate's: it returns those as its value."
  [limit value]
  (when-not (= :max-model-steps limit)
    (throw (ex-info "A candidate limit is :max-model-steps"
                    {:type ::invalid-candidate-limit :limit limit})))
  (->CandidateLimit limit value))

(defn- execute-protocol-program
  "Run an environment protocol as this Run's program: a task (a child of the
   Run's task) whose body runs the protocol's `:run` as host work (`blocking`),
   interrupted when the Run is cancelled or its deadline passes.

   A protocol is a trusted host capability (see
   `dvergr.agent.evaluation/make-protocol`): instead of interpreting the
   AgentDef's program against one task, the Run hosts an interaction inside
   its isolated work Room, e.g. a conversation between the candidate and an
   environment driver. It returns the Run's portable value.

   Model calls a protocol makes are the Run's: the host work runs under the
   same `resource/*model-scope*` as an LLM program's turns (nil when the Run
   was allocated no `model-dispatches`), so they spend the Run's admissions.
   The binding is the host work's thread's; a protocol whose model calls happen
   on other threads (Room participants, futures) gets the scope as
   `:model-scope` and binds it there. Their cost is the Run's too: with a
   microdollar wallet, `resource/*spend-wallet*` is bound to it (charge scope
   `[:protocol run-id]`), and a protocol carries that binding to its other
   threads as `dvergr.benchmarks.live/scoped` does.

   A model turn the protocol runs on its thread (`chat.agent`'s
   `run-agent-turn!`) that fails for `:infrastructure` (transport, provider
   limits; see `chat-agent/*turn-failure*`) fails the Run, whatever the
   protocol returns: the path to the model failed, so the Attempt is a fault
   to re-run, not a verdict on the model. A protocol that binds
   `*turn-failure*` itself decides for its own turns; one whose turns run on
   other threads must make such a failure fail its `:run`.

   Any other failure of the protocol is a fault, unless its cause chain
   carries ex-data `:failure {:kind :program ...}`: the protocol's
   attribution of the failure to its candidate (its program or its handler,
   `dvergr.discourse/failure-data`), a verdict.

   An LLM AgentDef's candidate gets its model-step bound as
   `:max-model-steps` (`candidate-max-model-steps`: the environment's
   override applied), which the protocol applies to the candidate's model
   calls, not to its driver's; it returns `candidate-limit` when the bound
   stops the candidate."
  [control-room work-room run-id agent task rc protocol]
  (spindel/task
   (let [failure (volatile! nil)
         outcome
         (try
           (host/blocking
            (let [;; the model the inputs id names, resolved once
                  pinned (pin-model (dissoc agent ::limits ::protocol))
                  inputs (run-inputs pinned protocol rc)]
              ;; what the protocol presents, as `run-inputs` predicts it
              (update-llm-metrics! rc (constantly (cond-> {:inputs-id (inputs-id inputs)}
                                                    (charging-id [(:agent/model-policy pinned)])
                                                    (assoc :charging-id (charging-id [(:agent/model-policy pinned)])))))
              (let [scope (run-model-scope control-room run-id rc)]
                (binding [resource/*model-scope* scope
                          ;; the protocol's model calls, the candidate's and its
                          ;; driver's, are paid from the Run's wallet
                          ;; (`live/scoped` carries this binding to the threads
                          ;; they run on)
                          resource/*spend-wallet*
                          (some-> (resource/spend-wallet control-room run-id)
                                  (resource/spending [:protocol run-id]))
                          chat-agent/*turn-failure* failure]
                  (with-model-entry-checked rc run-id [(:model inputs)]
                    [(:agent/model-policy pinned)]
                    (enter-candidate! rc)
                    ((:run protocol)
                     {:control-room control-room
                      :room work-room
                      :run/id run-id
                      :agent pinned
                      :task task
                      :limits (::limits agent)
                      :max-model-steps (when (= :llm (get-in agent [:agent/program :kind]))
                                         (candidate-max-model-steps agent (::limits agent)))
                      :model-scope scope
                      ;; cancelling the Run interrupts this host work; a
                      ;; protocol that polls may also ask
                      :cancelled? (fn [] (cancel-requested? rc))}))))))
           (catch Throwable t
             (rethrow-cancelled t)
             ;; the protocol attributes a failure to its candidate (its
             ;; program or handler) by carrying `:failure {:kind :program}`
             (when-let [f (or (some #(let [f (:failure (ex-data %))]
                                       (when (and (map? f) (= :program (:kind f)) (roster/data-value? f)) f))
                                    (cause-chain t))
                              ;; a model call the Run's wallet did not cover
                              ;; was refused before it started: a verdict on
                              ;; how the candidate used its budget
                              (when (dispatch/insufficient-funds? t) budget-exhausted))]
               (update-llm-metrics! rc assoc :failure f))
             (throw (ex-info (str "Environment protocol failed: " (ex-message t))
                             {:type ::protocol-failed
                              :agent/id (:agent/id agent)}
                             t))))]
     (cond
       (= :infrastructure (:kind @failure))
       (throw (ex-info (str "Environment protocol failed: a model turn failed: "
                            (:cause @failure))
                       {:type ::protocol-failed
                        :agent/id (:agent/id agent)
                        :failure @failure}))

       (instance? CandidateLimit outcome)
       ;; the one limit a protocol stops its candidate at, whatever the
       ;; record says (`->CandidateLimit` skips `candidate-limit`'s check):
       ;; a protocol cannot claim the budget, or any other limit, stopped it
       (let [{:keys [value]} outcome
             limit :max-model-steps
             cause "model-step bound reached"]
         (when-not (roster/data-value? value)
           (throw (ex-info "Environment protocol must return portable data"
                           {:type ::non-portable-protocol-value
                            :agent/id (:agent/id agent)})))
         ;; as the LLM program's loop records it: which limit, as data
         (update-llm-metrics! rc assoc :failure {:kind :model :cause cause :limit limit})
         (program-result :failed value limit cause))

       (not (roster/data-value? outcome))
       (throw (ex-info "Environment protocol must return portable data"
                       {:type ::non-portable-protocol-value
                        :agent/id (:agent/id agent)}))

       :else (program-result :completed outcome)))))

(defn- host-fault?
  "Whether failure `t`, raised while a candidate's SCI program ran, is the
   host's rather than the program's: I/O (a store, a transport), an
   interrupt, a JVM error other than a stack overflow, or an error its
   thrower marked `:dvergr/fault true`."
  [t]
  (some (fn [e]
          (or (instance? java.io.IOException e)
              (instance? InterruptedException e)
              (= :thread-interrupt (:cause (ex-data e)))
              (and (instance? Error e) (not (instance? StackOverflowError e)))
              (true? (:dvergr/fault (ex-data e)))))
        (cause-chain t)))

(defn- program-failure
  "The `:failure` of a candidate program that failed with `t`: `{:kind
   :program}`, its message, the class of its root cause and that cause's
   portable ex-data."
  [^Throwable t]
  (let [root (last (cause-chain t))
        data (into {} (filter (fn [entry] (roster/data-value? (into {} [entry]))))
                   (ex-data root))]
    (cond-> {:kind :program
             :cause (or (ex-message t) (.getName (class root)))
             :class (.getName (class root))}
      (seq data) (assoc :data data))))

(defn- require-run-pays!
  "Throw, as a host fault, unless the model calls made now are paid from
   `spend-wallet`, the Run's (nil: the Run has none, nothing to check). A
   Run's world pays from its own wallet (`resource/current-payer`), the bound
   one only where no world with a wallet is selected: the two must be one
   before the program's first call."
  [run-id spend-wallet]
  (when spend-wallet
    (let [payer (try (resource/current-payer)
                     (catch clojure.lang.ExceptionInfo e
                       (throw (ex-info "The Run's world has no payer for its model calls"
                                       {:type ::spend-wallet-mismatch :dvergr/fault true :run/id run-id}
                                       e))))]
      (when (not= (:wallet spend-wallet) (:wallet payer))
        (throw (ex-info "The Run's world would pay its model calls from another wallet than the Run's"
                        {:type ::spend-wallet-mismatch :dvergr/fault true :run/id run-id}))))))

(defn- execute-sci-program
  "Run a pinned SCI program as a task (a child of the Run's task): its
   evaluation is cancellable host work, interrupted when the Run is
   cancelled. Its `:timeout-ms` bounds it inside the Run's own deadline: the
   Run has one deadline (K5), so the program's is the earlier of the two,
   raced by the Run's task. A failure of the program itself (its code threw,
   an operation it requested was denied, its result is not portable) fails
   the Run with `:failure {:kind :program}`, the candidate's; a stop or a
   host fault (`host-fault?`) fails it without one.

   A program that declares models (`:models`) calls them from its own code
   under its Run's model grant (`dvergr.sandbox.model-grant`, in the Run's
   ceiling). Its budget is the least of its `:budget-dollars`
   (`sci-program/default-budget-dollars`), the environment's limit and the
   Run's wallet (`run-budget-dollars`), as an LLM program's. Its calls are
   the Run's: the program executes under the Run's `resource/*model-scope*`
   and, in charge scope `[:sci-program run-id]`, its spend wallet
   (`resource/*spend-wallet*`), so each call is charged once, by its
   ordinal. The Run's metrics carry the granted models (`:models`), the
   number of calls (`:model-calls`) and what they used, per model
   (`:usage`, the chat budget). The grant admits one call at a time, so no
   two calls pass the budget check together. A call refused because the
   budget was exhausted stops the Run, whatever the program does with the
   refusal: it fails with `:failure {:kind :model :limit :budget-dollars}`,
   as an LLM program under evaluation does. So does the call that would
   exceed the program's `:max-model-calls`
   (`sci-program/default-max-model-calls`), the bound that holds for a model
   priced at zero: `:failure {:kind :model :limit :max-model-calls}`. A call
   that fails on the way to the model (transport, provider limits, a
   refused dispatch) ends the Run as a fault, `:failure {:kind
   :infrastructure}`, whatever the program does with the error, as an LLM
   program's failed model step does. A granted model whose registry entry
   changed while the program ran leaves the Run without an inputs id
   (`model-entry-changed!`). A program that declares none has no budget and
   calls no model."
  [control-room work-room run-id chat-id agent task rc]
  (let [program (:agent/program agent)
        limits (::limits agent)]
    (spindel/task
     (let [outcome
           (host/cancellable
            (let [stopped? (volatile! false)
                  ;; Setup or native work can consume the worker interrupt.
                  ;; Keep the Run cancellation visible to later SCI checkpoints.
                  _ (host-scope/on-cancel! #(vreset! stopped? true))
                  ;; what the Run presents, as `run-inputs` predicts it; the
                  ;; grant is for the models the inputs id names: an alias
                  ;; re-registered later does not move it
                  inputs (run-inputs agent nil rc)
                  granted (vec (:models inputs))
                  specs (mapv #(select-keys % [:model]) granted)
                  grant (when (seq granted)
                          (model-grant/grant run-id (map :model granted)
                                             #(run/cancel-requested? run-id)
                                             ;; as an LLM Run names its work room
                                             ;; to its model calls
                                             (let [room-id (:id work-room)]
                                               (if (keyword? room-id) (subs (str room-id) 1) (str room-id)))
                                             {:max-calls (:max-model-calls program sci-program/default-max-model-calls)
                                              ;; what a Claude Code call is held to
                                              :provider-policy (:provider-policy inputs)}))
                  rc (cond-> rc grant (assoc ::model-grant grant))
                  spend-wallet (when grant (resource/spend-wallet control-room run-id))
                  budget-dollars (if grant
                                   (run-budget-dollars control-room run-id
                                                       (:budget-dollars program)
                                                       sci-program/default-budget-dollars
                                                       limits spend-wallet)
                                   0.0)
                  chat-ctx
                  (new-program-context control-room work-room run-id agent budget-dollars chat-id rc)]
              (register-session-release! rc chat-ctx work-room)
              (update-llm-metrics!
               rc merge (cond-> {:inputs-id (inputs-id inputs)}
                          (charging-id specs) (assoc :charging-id (charging-id specs))
                          grant (assoc :models (mapv :model granted) :model-calls 0 :usage {})
                          (and grant (seq limits)) (assoc :limits {:budget-dollars budget-dollars})))
              (let [;; sticky, as the Run's cancellation is: a program that
                    ;; catches the refusal of a call over budget or past its
                    ;; call bound, or the error of a call that failed on the
                    ;; way to the model, still stops
                    check-run! #(do (when (or @stopped? (.isInterrupted (Thread/currentThread)))
                                      (interrupt/interrupt! "SCI program interrupted"))
                                    (when grant
                                      (when-let [cause (model-grant/fault grant)]
                                        (throw (ex-info (str "A model call failed on the way to the model: " cause)
                                                        {:type ::model-call-failed})))
                                      (case (model-grant/stop grant)
                                        :budget-dollars
                                        (throw (ex-info "Budget exceeded — the program's model budget is spent"
                                                        {:type :budget-exceeded}))
                                        :max-model-calls
                                        (throw (ex-info "Model-call bound reached — the program's model calls are spent"
                                                        {:type ::model-call-limit-exceeded}))
                                        nil)))
                    ;; the program's code acts in the Run's world: a `(task …)`
                    ;; it starts runs there
                    result (spindel/with-world (:ctx work-room)
                             (let [sci-ctx (chat-context/sci-context-in chat-ctx (:ctx work-room))
                                   execute! #(sci-program/execute! sci-ctx program task check-run!)]
                               (enter-candidate! rc)
                               ;; A failure of the program itself (its code
                               ;; threw, an operation it requested was
                               ;; denied, its result is not portable) is the
                               ;; candidate's; a stop or a host fault is not.
                               (try
                                 (if grant
                                   (binding [resource/*model-scope* (run-model-scope control-room run-id rc)
                                             resource/*spend-wallet* (model-grant/spending grant spend-wallet)]
                                     (require-run-pays! run-id spend-wallet)
                                     (with-model-entry-checked rc run-id granted specs
                                       (try
                                         (execute!)
                                         (finally
                                           (model-grant/close! grant)
                                           ;; what the calls used, also when
                                           ;; the program failed or was
                                           ;; stopped; a call still in flight
                                           ;; has no complete usage report
                                           (update-llm-metrics!
                                            rc merge
                                            {:model-calls (model-grant/calls grant)
                                             :usage (model-step-usage (chat-context/get-budget chat-ctx)
                                                                      (model-grant/usage-incomplete? grant))})))))
                                   (execute!))
                                 (catch Throwable t
                                   (when (or @stopped? (host-fault? t))
                                     (throw t))
                                   (cond
                                     ;; the path to a model failed: a fault,
                                     ;; as an LLM program's failed model
                                     ;; step, whatever the program made of
                                     ;; the error
                                     (and grant (model-grant/fault grant))
                                     (let [f {:kind :infrastructure :cause (model-grant/fault grant)}]
                                       (update-llm-metrics! rc assoc :failure f)
                                       (throw (ex-info (str "SCI program's model call failed: " (:cause f))
                                                       {:type ::model-call-failed
                                                        :agent/id (:agent/id agent)
                                                        :failure f}
                                                       t)))

                                     ;; which limit stopped it, as data
                                     ;; (`:limit`): a verdict on how the
                                     ;; candidate used its budget or its
                                     ;; calls
                                     (and grant (= :budget-dollars (model-grant/stop grant)))
                                     (let [f {:kind :model :cause "budget exhausted" :limit :budget-dollars}]
                                       (update-llm-metrics! rc assoc :failure f)
                                       (throw (ex-info "SCI program exhausted its budget"
                                                       {:type ::budget-exhausted
                                                        :agent/id (:agent/id agent)
                                                        :failure f}
                                                       t)))

                                     (and grant (= :max-model-calls (model-grant/stop grant)))
                                     (let [f {:kind :model :cause "model-call bound reached" :limit :max-model-calls}]
                                       (update-llm-metrics! rc assoc :failure f)
                                       (throw (ex-info "SCI program exceeded its model-call bound"
                                                       {:type ::model-call-limit-exceeded
                                                        :agent/id (:agent/id agent)
                                                        :max-model-calls (:max-model-calls program sci-program/default-max-model-calls)
                                                        :failure f}
                                                       t)))

                                     :else
                                     (let [f (program-failure t)]
                                       (update-llm-metrics! rc assoc :failure f)
                                       (throw (ex-info (str "SCI program failed: " (:cause f))
                                                       {:type ::program-failed :failure f}
                                                       t))))))))]
                (select-keys result [:value]))))]
       (program-result :completed (:value outcome))))))

(defn- execute-agent-program
  [control-room work-room run-id chat-id agent task trigger rc]
  (case (get-in agent [:agent/program :kind])
    :llm (execute-llm-program control-room work-room run-id chat-id agent task
                              trigger rc (::limits agent))
    :sci (execute-sci-program control-room work-room run-id chat-id agent task rc)
    (execute-deterministic-program agent task rc)))

(defn- execute-program
  "The Run's program, as a task (a child of the Run's task) of a ProgramResult."
  [control-room work-room run-id chat-id agent task trigger rc]
  (if-let [protocol (::protocol agent)]
    (execute-protocol-program control-room work-room run-id agent task rc protocol)
    (execute-agent-program control-room work-room run-id chat-id agent task trigger rc)))

(def ^:private hire-option-keys
  #{:task :from :parent-run :settlement :resources :limits :role :workspace :continue :access})

(defn- validate-program!
  [{:keys [kind delay-ms max-model-steps budget-dollars auto-compact? compact-tool-steps? compaction-model execution-mode single-use? provider-policy]
    :as program} agent-ref agent]
  (let [allowed (case kind
                  :scripted #{:kind :delay-ms :reply :result}
                  :echo #{:kind :delay-ms}
                  :sci #{:kind :source :entrypoint :args :timeout-ms :models :budget-dollars :max-model-calls}
                  :llm #{:kind :speaker-id :max-model-steps :budget-dollars :max-output-tokens
                         :auto-compact? :compact-tool-steps? :compaction-model :execution-mode :single-use? :provider-policy}
                  nil)]
    (when-not allowed
      (throw (ex-info "hire! does not have an interpreter for this program"
                      {:type ::unsupported-program
                       :agent-ref agent-ref
                       :kind kind})))
    (when-let [unknown (seq (remove allowed (keys program)))]
      (throw (ex-info "Unknown keys for AgentDef program kind"
                      {:type ::unknown-program-options
                       :agent-ref agent-ref
                       :kind kind
                       :unknown (set unknown)
                       :allowed allowed})))
    (when (and delay-ms
               (not (and (integer? delay-ms) (<= 0 delay-ms 600000))))
      (throw (ex-info "Program :delay-ms must be an integer from 0 to 600000"
                      {:type ::invalid-delay :delay-ms delay-ms})))
    (when (and (= :llm kind)
               (not (and (integer? (or max-model-steps default-max-model-steps))
                         (<= 1 (or max-model-steps default-max-model-steps) 256))))
      (throw (ex-info "LLM program :max-model-steps must be an integer from 1 to 256"
                      {:type ::invalid-max-model-steps
                       :max-model-steps max-model-steps})))
    (when (and (= :llm kind)
               (not (and (number? (or budget-dollars 1.0))
                         (Double/isFinite (double (or budget-dollars 1.0)))
                         (pos? (double (or budget-dollars 1.0))))))
      (throw (ex-info "LLM program :budget-dollars must be positive"
                      {:type ::invalid-budget :budget-dollars budget-dollars})))
    (when (and (= :llm kind) (contains? program :max-output-tokens)
               (not (pos-int? (:max-output-tokens program))))
      (throw (ex-info "LLM program :max-output-tokens must be a positive integer"
                      {:type ::invalid-max-output-tokens :max-output-tokens (:max-output-tokens program)})))
    (when (and (= :llm kind) (some? auto-compact?) (not (boolean? auto-compact?)))
      (throw (ex-info "LLM program :auto-compact? must be boolean"
                      {:type ::invalid-auto-compact :auto-compact? auto-compact?})))
    (when (and (some? compact-tool-steps?)
               (or (not (boolean? compact-tool-steps?))
                   (and compact-tool-steps? (false? auto-compact?))))
      (throw (ex-info "Tool-step compaction requires automatic compaction"
                      {:type ::invalid-tool-compaction})))
    (when (and (= :llm kind) compaction-model (not (string? compaction-model)))
      (throw (ex-info "LLM program :compaction-model must be a string"
                      {:type ::invalid-compaction-model :compaction-model compaction-model})))
    (when (and execution-mode
               (not (and (= :text execution-mode)
                         (= :claude-code (get-in agent [:agent/model-policy :provider])))))
      (throw (ex-info "Explicit text mode requires Claude Code" {:type ::invalid-execution-mode})))
    (when (and (contains? program :single-use?)
               (not (and (true? single-use?) (= :text execution-mode) (false? auto-compact?))))
      (throw (ex-info "Single-use CLI Runs require text mode and disabled compaction" {:type ::invalid-single-use})))
    (when (and provider-policy (not (and (= :text execution-mode) (map? provider-policy)
                                         (roster/data-value? provider-policy))))
      (throw (ex-info "Provider policy requires text mode and portable data" {:type ::invalid-provider-policy})))
    (when (= :llm kind)
      (let [policy (:agent/model-policy agent)]
        (when (and policy
                   (not (and (= #{:provider :model} (set (keys policy)))
                             (keyword? (:provider policy))
                             (string? (:model policy))
                             (seq (:model policy)))))
          (throw (ex-info "LLM AgentDef :model-policy must be {:provider keyword :model string}"
                          {:type ::invalid-model-policy
                           :agent-ref agent-ref
                           :model-policy policy})))))
    (when (= :sci kind) (sci-program/validate! program))
    program))

(defn- validate-hire!
  [roster agent-ref {:keys [task from parent-run resources limits role workspace] :as opts}]
  (when-let [unknown (seq (remove hire-option-keys (keys opts)))]
    (throw (ex-info "Unknown hire! options"
                    {:type ::unknown-hire-options
                     :unknown (set unknown)
                     :allowed hire-option-keys})))
  (when-not (contains? opts :task)
    (throw (ex-info "hire! requires :task"
                    {:type ::missing-task :agent-ref agent-ref})))
  (when-not (keyword? from)
    (throw (ex-info "hire! :from must be a keyword"
                    {:type ::invalid-hirer :from from})))
  (when (and parent-run (not (uuid? parent-run)))
    (throw (ex-info "hire! :parent-run must be a UUID"
                    {:type ::invalid-parent-run :parent-run parent-run})))
  (when (and (contains? opts :role) (not (keyword? role)))
    (throw (ex-info "hire! :role must be a keyword"
                    {:type ::invalid-role :role role})))
  (when (contains? opts :workspace)
    (when-not (or (uuid? workspace) (= :default workspace))
      (throw (ex-info "hire! :workspace must be a workspace id or :default"
                      {:type ::invalid-workspace :workspace workspace})))
    ;; a completed Run fast-forwards its workspace, or is dropped
    (when-not (#{:automatic :discard} (:settlement opts :automatic))
      (throw (ex-info "A Run in a workspace settles :automatic (fast-forward) or :discard"
                      {:type ::invalid-workspace-settlement :settlement (:settlement opts)}))))
  (when (contains? opts :access)
    (when-not (and (map? (:access opts)) (every? string? (keys (:access opts))) (every? #{:read :fork} (vals (:access opts))))
      (throw (ex-info "hire! :access is a map of a mounted path to :read or :fork, such as {\"/memories/plans\" :read}"
                      {:type ::invalid-access :access (:access opts)}))))
  (when (contains? opts :continue)
    (let [handle (:continue opts)
          agent (roster/agent roster agent-ref)
          refuse! #(throw (ex-info (str "hire! :continue " %) {:type ::invalid-continue :agent/id (:agent/id agent)}))]
      (cond
        (not (instance? RunHandle handle)) (refuse! "takes the RunHandle of the Run whose conversation goes on")
        (not= :llm (get-in agent [:agent/program :kind])) (refuse! "needs a model agent: others have no conversation")
        (not= (:agent/id agent) (.-actor ^RunHandle handle)) (refuse! (str "names a Run of " (.-actor ^RunHandle handle) ", not of this agent"))
        (not (realized? (.-ended ^RunHandle handle))) (refuse! "names a Run that is still working: read its result first")
        (empty? @(.-conversation ^RunHandle handle)) (refuse! "names a Run that ended before its model answered once"))))
  (when (and (some? resources)
             (not (and (map? resources)
                       (seq resources)
                       (every? (fn [[coordinate amount]]
                                 (and (or (string? coordinate)
                                          (keyword? coordinate))
                                      (number? amount)
                                      (pos? amount)))
                               resources))))
    (throw (ex-info "hire! :resources must be a non-empty positive resource vector"
                    {:type ::invalid-resources :resources resources})))
  (when-not (or (nil? limits) (map? limits))
    (throw (ex-info "hire! :limits must be a map"
                    {:type ::invalid-limits :limits limits})))
  (when-let [unknown (seq (remove #{:max-model-steps :budget-dollars :required-outputs}
                                  (keys limits)))]
    (throw (ex-info "hire! :limits contains unknown keys"
                    {:type ::unknown-limit-options
                     :unknown (set unknown)
                     :allowed #{:max-model-steps :budget-dollars :required-outputs}})))
  (when-let [paths (:required-outputs limits)]
    (when-not (and (vector? paths) (seq paths)
                   (every? #(and (string? %) (str/starts-with? % "/")) paths))
      (throw (ex-info "hire! limit :required-outputs must be a vector of absolute paths"
                      {:type ::invalid-required-outputs :required-outputs paths}))))
  (when-let [value (:max-model-steps limits)]
    (when-not (and (integer? value) (<= 1 value 256))
      (throw (ex-info "hire! limit :max-model-steps must be an integer from 1 to 256"
                      {:type ::invalid-max-model-steps :max-model-steps value}))))
  (when-let [value (:budget-dollars limits)]
    (when-not (and (number? value)
                   (Double/isFinite (double value))
                   (pos? (double value)))
      (throw (ex-info "hire! limit :budget-dollars must be positive"
                      {:type ::invalid-budget :budget-dollars value}))))
  (when-not (roster/data-value? task)
    (throw (ex-info "Task must be portable data"
                    {:type ::non-portable-task :task task})))
  (let [agent (or (roster/agent roster agent-ref)
                  (throw (ex-info "Unknown AgentRef"
                                  {:type ::unknown-agent :agent-ref agent-ref})))]
    (validate-program! (:agent/program agent) agent-ref agent)
    (when (= :sci (get-in agent [:agent/program :kind]))
      (sci-program/portable-value! task))
    ;; one admission, and beside it at most the microdollars its one call
    ;; is reserved from and settled at (list price)
    (when (and (get-in agent [:agent/program :single-use?])
               (not= {resource/cli-run-admissions 1M} (dissoc resources resource/microdollars)))
      (throw (ex-info "Single-use CLI Runs require exactly one CLI admission, and no provider grant but microdollars"
                      {:type ::invalid-cli-grant})))
    ;; model limits bound a program that calls models: an LLM program, or a
    ;; SCI program that declares models, whose one limit is its budget
    (when (and (seq limits)
               (not= :llm (get-in agent [:agent/program :kind]))
               (not (and (roster/granted-models agent)
                         (= #{:budget-dollars} (set (keys limits))))))
      (throw (ex-info "hire! model limits require an LLM AgentDef, or :budget-dollars a SCI program that declares models"
                      {:type ::limits-require-llm
                       :agent-ref agent-ref
                       :limits limits})))
    agent))

(defn- publish-result-and-release!
  "Write the finished Run's terminal state, then deliver its result and
   release its live lease (host, after the Run's task joined).

   The result is published only once its terminal state is durable, so a store
   that refuses the write (a full disk, say) is retried rather than given up on.
   It is logged when it starts failing and every minute it goes on failing, with
   a backoff from 25 ms to 5 s: otherwise it would look exactly like a hang."
  [id completion ended result finish-opts]
  (loop [attempt 0 delay-ms 25 failing-since nil logged-at nil]
    (let [retained (try
                     (run/retain-finished! id (:run/status result) finish-opts)
                     (catch Throwable t t))]
      (cond
        (instance? Throwable retained)
        (let [now (System/currentTimeMillis)
              since (or failing-since now)
              log? (or (nil? logged-at) (<= 60000 (- now logged-at)))]
          (when log?
            (log/log (if (zero? attempt) :warn :error) ::terminal-write-failing "A finished Run's terminal state could not be written; retrying" {:run/id id :run/status (:run/status result)
                                                                                                                                                  :attempts (inc attempt) :failing-ms (- now since)
                                                                                                                                                  :error (ex-message retained)}))
          (Thread/sleep (long delay-ms))
          (recur (inc attempt) (min 5000 (* 2 delay-ms)) since (if log? now logged-at)))

        retained
        (do (when failing-since
              (log/info ::terminal-write-recovered "A finished Run's terminal state was written after retries" {:run/id id :attempts (inc attempt)}))
            (run/publish-finished!
             id
             (fn [r]
               ;; the hirer's world may have ended: the result is durable
               (try (spindel/deliver! completion r)
                    (catch Throwable t
                      (log/debug ::result-not-delivered {:run/id id :error (ex-message t)}))))
             result)
            ;; the host's witness of the end, whatever became of the hirer's
            ;; world (`await-ended`)
            (deliver ended result))

        :else nil)))
  result)

(defn- settlement-result [run-world result]
  (let [{:keys [status reason report error]}
        (try
          (world/settle! run-world (:run/status result))
          (catch Throwable t
            (log/error ::world-settlement-failed "Run world settlement failed; retaining its canonical settlement state" {:run/id (:run/id result)
                                                                                                                          :run/world (:id run-world)
                                                                                                                          :error (ex-message t)})
            (world/settlement-failure run-world :settlement-failed t)))]
    {:result (cond-> (assoc result
                            :run/world (:id run-world)
                            :run/settlement-status status
                            :run/settlement-reason reason)
               ;; what the settlement left outstanding (its runtime's close,
               ;; its stores' cleanup, its hook), when anything
               report (assoc :run/settlement-report report)
               ;; why the work did not land, for whoever hired the Run
               error (assoc :run/settlement-error (ex-message error)))
     :finish-opts (cond-> {:settlement-status status}
                    reason (assoc :settlement-reason reason)
                    error (assoc :settlement-error (ex-message error)))}))

(defn- allocate-wallet!
  "Both admission paths own a requested wallet until physical settlement,
   including one that opens empty and draws from a funding chain."
  [state room id parent resources policy]
  (when (= :not-started @state)
    (reset! state :attempting)
    (try
      (resource/allocate-run! room id parent resources policy)
      (reset! state :allocated)
      (catch Throwable t
        (reset! state :uncertain)
        (throw t)))))

(defn- wallet-requested?
  "Was a wallet asked for this Run (whether or not it came to exist)?"
  [allocation-state]
  (contains? #{:attempting :allocated :uncertain} @allocation-state))

(defn- close-run-wallet!
  "The Run's work joined: its wallet closes (`lifecycle/close-wallet!`). No
   new liability from now; the ledger seals it, returning what is left to
   its grant source, once its last writer is done. Never waits."
  [room id allocation-state]
  (when (wallet-requested? allocation-state)
    (lifecycle/close-wallet! room (resource/run-wallet-id id))))

(defn- await-run-wallet!
  "Wait for the Run's wallet's seal, at most `lifecycle/*close-await-ms*`:
   `:sealed`, `:absent` (its allocation never committed) or `:pending` (the
   seal happens later, on its ledger's close worker or at boot)."
  [room id allocation-state]
  (when (wallet-requested? allocation-state)
    (let [{:keys [state]} (lifecycle/await-closed! room (resource/run-wallet-id id)
                                                   lifecycle/*close-await-ms*)]
      (when (= :pending state)
        (log/warn ::run-wallet-unsealed "A Run's wallet was not sealed in time; the Run publishes without waiting longer" {:run/id id}))
      state)))

(defn- execution-failure-reason [error]
  (loop [error error]
    (if error
      (case (:type (ex-data error))
        ::runtime-initialization-failed :runtime-initialization-failed
        ::world-setup-failed :world-setup-failed
        ::world-setup-cancelled :world-setup-cancelled
        ::resource-allocation-failed :resource-allocation-failed
        ::trigger-emission-failed :trigger-emission-failed
        (recur (ex-cause error)))
      :program-error)))

(defn- run-cancelled-error? [t]
  (loop [error t]
    (when error
      (or (= ::cancelled (:type (ex-data error)))
          (recur (ex-cause error))))))

(defn- run-pipeline
  "The Run's work: trusted world setup and resource allocation (host work),
   then the program, then the private output. A task (a child of the Run's
   task) of `{:result :finish-opts}`; a cancellation propagates."
  [{:keys [control-room work-room agent task trigger id chat-id parent-run resources
           rc allocation-state limits prepare-world! phase returned]}]
  (spindel/task
   (try
     (when (::workspace rc)
       (try
         (host/blocking
          (install-workspace-operations! rc control-room work-room id (:agent/id agent) (:from trigger)))
         (catch Throwable t
           (rethrow-cancelled t)
           (throw (ex-info (str "Run world setup failed: " (ex-message t))
                           {:type ::world-setup-failed :run/id id}
                           t)))))
     (when prepare-world!
       (reset! phase :world-setup)
       (try
         (host/blocking
          (d/with-room work-room
            (prepare-world!
             {:room work-room
              :run/id id
              ;; Host-only affine registrar. WorldSetup code may acquire several
              ;; live resources, but cannot transfer this process-local
              ;; authority to SCI or durable definitions.
              :register-cleanup! (fn [cleanup] (register-cleanup! rc cleanup))})))
         (catch Throwable t
           (rethrow-cancelled t)
           (throw (ex-info (str "Run world setup failed: " (ex-message t))
                           {:type ::world-setup-failed :run/id id}
                           t))))
       ;; Durable resource admission can block on Datahike: host work of the
       ;; Run's task, under the same cancellation and deadline as setup.
       (when (= :not-started @allocation-state)
         (reset! phase :resource-allocation)
         (try
           (host/blocking
            (allocate-wallet! allocation-state (::hire-room rc control-room) id parent-run resources
                              (::allocation rc)))
           (catch Throwable t
             (rethrow-cancelled t)
             (throw (ex-info "Run resource allocation failed"
                             {:type ::resource-allocation-failed :run/id id}
                             t))))))
     (let [{status ::status value ::value reason ::reason diagnostic ::diagnostic}
           ;; the candidate's return (its value or its own failure) is the
           ;; deadline's boundary: when this task has it, on the monotonic
           ;; clock (`returned`, read by the Run's finish)
           (try
             (let [r (spindel/await
                      (execute-program control-room work-room id chat-id
                                       (cond-> agent
                                         (seq limits) (assoc ::limits limits))
                                       task trigger rc))]
               (reset! returned (candidate-clock))
               r)
             (catch Throwable t
               (rethrow-cancelled t)
               (when (= :candidate @phase)
                 (reset! returned (candidate-clock)))
               (throw t)))]
       (when (cancel-requested? rc)
         (cancelled! id))
       (case status
         :completed
         (let [output (d/reply (:agent/id agent) run-sink
                               (result-content value) trigger
                               {:role :assistant :run-id id})]
           ;; Room posting is durability-first. Completion is acknowledged only
           ;; after the correlated private output exists.
           (host/blocking (d/post! control-room output))
           {:result {:run/id id
                     :run/status :completed
                     :run/value value
                     ;; plain data: the result crosses into sandboxes
                     :run/output (into {} output)}
            :finish-opts {}})

         :failed
         ;; a protocol's candidate stopped at its bound keeps the value so far
         {:result (cond-> {:run/id id :run/status :failed
                           :run/reason reason :run/error diagnostic}
                    (some? value) (assoc :run/value value))
          :finish-opts {:reason reason :error diagnostic}}

         :cancelled
         {:result {:run/id id :run/status :cancelled :run/reason reason}
          :finish-opts {:reason reason}
          ::stopped true}

         :waiting
         {:result {:run/id id :run/status :waiting :run/reason reason}
          :finish-opts {:reason reason}}

         (throw (ex-info "Interpreter returned an unknown program status"
                         {:type ::unknown-program-status
                          :status status
                          :agent/id (:agent/id agent)}))))
     (catch Throwable t
       (rethrow-cancelled t)
       (if (run-cancelled-error? t)
         {:result {:run/id id :run/status :cancelled}
          :finish-opts {:reason :cancel-requested}
          ::stopped true}
         {:result {:run/id id :run/status :failed :run/error (ex-message t)}
          :finish-opts {:reason (execution-failure-reason t) :error t}
          ::stopped true})))))

(defn- remaining-ms [deadline-nanos]
  ;; Ceiling avoids expiring a still-positive sub-millisecond remainder.
  (max 0 (long (Math/ceil (/ (- deadline-nanos (System/nanoTime)) 1000000.0)))))

(defn- run-deadline
  "The Run's one deadline (R8), `[nanos timer]`: the host's absolute
   `:deadline-nanos` (`{:timer :host}`), or a SCI program's own `:timeout-ms`
   when that is earlier (`{:timer :program :timeout-ms n}`); nil without
   either."
  [rc agent]
  (let [sci-ms (when (= :sci (get-in agent [:agent/program :kind]))
                 (get-in agent [:agent/program :timeout-ms]))
        sci (when sci-ms (+ (System/nanoTime) (* 1000000 (long sci-ms))))
        host (:deadline-nanos rc)]
    (cond
      (and sci (or (nil? host) (< sci host))) [sci {:timer :program :timeout-ms (long sci-ms)}]
      host [host {:timer :host}])))

(defn- record-outcome!
  "Record `value` as the Run's outcome in `outcome` (its work's end, or
   `::unstarted` when its task never started), once: a compare-and-set from
   nil. Returns `{:accepted? bool}`."
  [outcome value]
  {:accepted? (compare-and-set! outcome nil value)})

(defn- run-task-body
  "The Run's task: the pipeline, raced against the Run's deadline inside this
   task (K5): on timeout the pipeline is the loser, cancelled and joined with
   this task; a deadline already expired starts no pipeline. Records the
   outcome in `outcome`; a cancelled Run records none."
  [{:keys [rc agent outcome phase prepare-world! deadline-at deadline-timer] :as ctx}]
  (spindel/task
   (let [[deadline timer] (run-deadline rc agent)
         _ (reset! deadline-at deadline)
         _ (reset! deadline-timer timer)
         ;; a deadline that expired before the Run's task started (a late
         ;; admission: the deadline covers admission too) leaves no time for
         ;; any work; started anyway, the pipeline would race a zero-length
         ;; timer, and a short program could do its candidate work first
         r (cond
             (and deadline (<= (- deadline (System/nanoTime)) 0)) ::deadline
             deadline (spindel/await-any [(run-pipeline ctx)
                                          (spindel/task (spindel/sleep (remaining-ms deadline)) ::deadline)])
             :else (spindel/await (run-pipeline ctx)))]
     (record-outcome!
      outcome
      (cond
        (not= ::deadline r) r
        ;; expiry before the candidate entered is a host fault of
        ;; setup or allocation, never a model-quality verdict
        (and prepare-world! (not= :candidate @phase))
        (let [error (ex-info "Run deadline expired during world setup"
                             {:type ::world-setup-cancelled :run/id (:run-id rc)})]
          {:result {:run/id (:run-id rc) :run/status :failed :run/error (ex-message error)}
           :finish-opts {:reason :world-setup-cancelled :error error}
           ::stopped true})
        :else
        {:result {:run/id (:run-id rc) :run/status :cancelled}
         :finish-opts {:reason :deadline}
         ::stopped true}))
     nil)))

(defn- execution-acknowledgement
  "What the Run's finish acknowledges about its execution, for a scorer
   (`execution`, on its handle): how far its own work got (`:phase`:
   `:admitted`, `:world-setup`, `:resource-allocation`, `:candidate` once the
   candidate's program was entered), whether the candidate's program returned
   (with its value or its own failure), by how much that return missed the
   Run's deadline (`:overdue-ms`, monotonic clock, measured when the Run's
   task had the return), whether an LLM candidate reached the transport
   (`:provider-entered?`), whether every registered cleanup succeeded
   (`:cleanup` `:ok` or `:failed`), and which timer the Run's deadline was
   (`:deadline-timer`, `run-deadline`: the host's or the program's own)."
  [phase returned deadline timer provider-entry cleanup-error]
  (cond-> {:phase phase
           :candidate-returned? (some? returned)
           :cleanup (if cleanup-error :failed :ok)}
    timer (assoc :deadline-timer timer)
    provider-entry (assoc :provider-entered? @provider-entry)
    (and returned deadline (> (- (long returned) (long deadline)) 0))
    (assoc :overdue-ms (long (Math/ceil (/ (- (long returned) (long deadline)) 1000000.0))))))

(defn- finish-run!
  "Host, once the Run's task has joined (R9): the family's return, the
   registered cleanups, dispatch reconciliation, the wallet's close request,
   the world's settlement by its policy (which settles the forks it still
   owns, so their wallets close first), the wallet's seal (or its await
   deadline), then the durable end and the result."
  [{:keys [control-room admission-room run-world id rc allocation-state completion outcome parent-run
           phase prepare-world! returned deadline-at deadline-timer ended execution world-finish]}]
  (try
    (let [cleanup-error
          (try
            (d/with-run-world-use!
              admission-room (:work run-world)
              (fn []
                ;; A Run whose program did not end stops its children before
                ;; joining them. A completed, waiting or program-failed Run
                ;; waits for its children as they are.
                (let [o @outcome]
                  (when (or (nil? o) (::stopped o))
                    (run/cancel-family! admission-room id)))
                (run/await-family! admission-room id)
                (let [cleanup-error (run-cleanups! rc)]
                  (dispatch/reconcile-dispatch-owner! (:dispatch-owner rc) control-room (resource/run-wallet-id id))
                  (close-run-wallet! control-room id allocation-state)
                  cleanup-error)))
            ;; Settlement may already hold the fork. Publish the last-use
            ;; acknowledgement before trying to acquire that same claim.
            (finally (deliver world-finish true)))]
      (let [o @outcome]
        (let [metrics @(:metrics rc)
              stopped-reason (cond
                               (and prepare-world! (not= :candidate @phase)) :world-setup-cancelled
                               (run/cancel-requested? id) :cancel-requested
                               :else :abandoned)
              [result execution-opts]
              (cond
                cleanup-error
                [{:run/id id :run/status :failed :run/error (ex-message cleanup-error)}
                 {:reason :cleanup-error :error cleanup-error}]
                (:result o) [(:result o) (:finish-opts o)]
                :else [{:run/id id :run/status :cancelled} {:reason stopped-reason}])
              _ (reset! execution (execution-acknowledgement @phase @returned @deadline-at @deadline-timer
                                                             (:provider-entered? rc) cleanup-error))
              result (cond-> result
                       (and (= :failed (:run/status result)) (:reason execution-opts))
                       (assoc :run/reason (:reason execution-opts))
                       metrics (assoc :run/metrics metrics))
              {:keys [result finish-opts]} (settlement-result run-world result)
              ;; settled: a Run whose world stays open keeps its workspace,
              ;; any other end releases it
              _ (workspace/finished! (::workspace rc) result)
              closure (await-run-wallet! control-room id allocation-state)
              result (cond-> result closure (assoc :run/wallet-closure closure))]
          (publish-result-and-release! id completion ended result
                                       (merge execution-opts finish-opts)))))
    (catch Throwable t
      (deliver ended {::finish-failed t})
      (log/error ::run-finish-failed "A Run's host finish failed; its live entry stays for recovery" {:run/id id :error (ex-message t)}))
    (finally
      (when-let [box (run/parent-inbox admission-room parent-run)]
        (coordination/wake! box)))))

(defn- failed-world-construction
  "Drive the original failed constructor's disposal on its HOST caller.
   Only structured native refusals carry the internal admission ACK protocol;
   interruption and fatal errors retain their original Throwable identity."
  [error cleanup!]
  (let [acknowledged?
        (when cleanup!
          (try
            (when (spindel/in-run?)
              (throw (ex-info "Constructor disposal requires a HOST worker"
                              {:type ::construction-cleanup-on-engine})))
            (cleanup!)
            (run/child-preparation-cleaned!)
            true
            (catch Throwable cleanup-error
              (when-not (identical? error cleanup-error)
                (.addSuppressed ^Throwable error cleanup-error))
              false)))]
    (if (instance? clojure.lang.ExceptionInfo error)
      (ex-info (ex-message error)
               (cond-> (dissoc (ex-data error) ::admission-cleanup)
                 acknowledged? (assoc ::admission-cleanup :acknowledged))
               error)
      error)))

(defn- open-fork
  "The world of ended Run `handle` while it is neither merged nor discarded."
  [^RunHandle handle]
  (when (realized? (.-ended handle))
    (when-let [fork (some-> (:run/world @(.-ended handle)) rreg/lookup)]
      (when (= :open (d/fork-status fork)) fork))))

(defn read-file
  "The text in a Run's open review fork. A scoped SCI caller supplies the
   live hirer's room and its direct child's durable Run row for mounts."
  ([handle path] (read-file handle path nil nil))
  ([handle path hirer row]
   (let [fork (or (open-fork handle)
                  (throw (ex-info "The Run's fork is not open: it still works, or was merged or discarded"
                                  {:type ::fork-not-open :run/id (:run/id handle)})))
         fs (gs/filesystem (gs/held-workspace (:ctx fork)))
         path (if (str/starts-with? path "/") path (str "/" path))
         text (if (and hirer (:run/access row))
                (do
                  (ensure-owner-world! handle)
                  (when (and (= (:run/id row) (run-id handle)) (= (:run/world row) (:id fork))
                             (= (:id hirer) (:parent-id fork)) (= :review (:run/settlement-status row)))
                    (mounts/read-review-file fs (:ctx hirer) {:room-id (room-context/room-system-id hirer)}
                                             (:ctx fork) (edn/read-string (:run/access row)) path)))
                (when (mfs/exists? fs path) (mfs/read-file fs path)))]
     (or text (throw (ex-info (str "No file " path " in the fork") {:type ::no-file :path path}))))))

(defn- check-access!
  "A hire hands over only what its hirer has: paths mounted in the world the
   Run forks, and, when the hirer was itself hired, what it was handed, not
   more. Said at the hire, where it can be put right."
  [control-room world-parent parent-run access]
  (when (seq access)
    (let [mounted (set (keys (mounts/mounts (:ctx world-parent) {:room-id (room-context/room-system-id world-parent)})))
          held (when parent-run (:access (run/on-behalf-of control-room parent-run)))
          missing (remove mounted (keys access))
          more (when (map? held) (for [[path mode] access :when (not (or (= mode (held path)) (= :fork (held path))))] path))]
      (when (seq missing)
        (throw (ex-info (str "hire! :access names what is not mounted here: " (str/join ", " (sort missing))
                             ". Mounted: " (if (seq mounted) (str/join ", " (sort mounted)) "nothing"))
                        {:type ::access-not-mounted :paths (set missing)})))
      (when (seq more)
        (throw (ex-info (str "hire! :access hands over more than this Run was given: " (str/join ", " (sort more)))
                        {:type ::access-exceeded :paths (set more)}))))))

(defn- hire-prepared-unowned-in!
  "Host-only Run admission with a trusted fork-local world preparer.

   `control-room` owns durable Run/message facts. `world-parent` is the
   immediate room whose world the Run's world forks and later settles into.
   They are identical for a top-level hire and intentionally differ for
   recursive hires inside an already-isolated Run world. The Run is admitted
   in the room it was hired in (`::hire-room`, default `control-room`): a
   fork room's close cancels and drains it like any Run it admitted.

   The preparer runs in the Run's task against the isolated work Room after
   durable admission and before resource allocation or candidate-visible
   work. The private trigger is already durable at that point so a setup
   failure remains causally valid. The optional HOST `:bases` (`{sid
   {:snapshot id}}` or `{sid {:checkpoint origin}}`, the layer's form) or
   `:checkpoints` (`{sid origin}`, Geschichte workspace origins) select only
   this admission's initial store states. With `:resume` (`{:from predecessor
   :checkpoint id :step k :messages ms}`, `resume!`) the Run is a resumed
   Run's successor: its admission is the claim of the predecessor's
   checkpoint and its LLM loop continues from it. This entry point is
   deliberately absent from the SCI surface."
  [control-room world-parent roster agent-ref
   {:keys [task from parent-run settlement resources limits role continue access]
    :or {from :repl settlement :automatic}
    :as raw-opts}
   prepare-world! & [protocol {preset-id :id deadline-nanos :deadline-nanos resume :resume
                               :as host-options}]]
  (host/refuse-in-body! "program/hire!" {})
  (when (and (contains? host-options :bases) (contains? host-options :checkpoints))
    (throw (ex-info "A hire takes :bases or :checkpoints, not both" {:type ::invalid-bases})))
  (when-not (or (nil? deadline-nanos) (integer? deadline-nanos))
    (throw (ex-info "Run deadline must be an absolute monotonic timestamp"
                    {:type ::invalid-deadline})))
  (when-not (or (nil? prepare-world!) (fn? prepare-world!)
                ;; named for an operation id (`dvergr.room.operation/identify`)
                (and (var? prepare-world!) (fn? @prepare-world!)))
    (throw (ex-info "Run world preparer must be a function"
                    {:type ::invalid-world-preparer})))
  (when-not (or (nil? protocol) (fn? (:run protocol)))
    (throw (ex-info "Run protocol must be a host capability with a :run function"
                    {:type ::invalid-protocol})))
  (let [opts      (assoc raw-opts :from from)
        agent     (delegation/check-agent! (validate-hire! roster agent-ref opts) host-options)
        _ (check-speaker! (:agent/program agent) protocol (:speaker-source host-options))
        _ (when (and (nil? protocol) (:delegation-policy host-options)
                     (= :llm (get-in agent [:agent/program :kind]))
                     (get-in agent [:agent/program :auto-compact?] true))
            (compaction-spec agent (resolve-model-spec agent) (:delegation-policy host-options)))
        _ (check-access! control-room world-parent parent-run access)
        actor     (:agent/id agent)
        id        (or preset-id (random-uuid))
        admission-room (::hire-room host-options control-room)
        chat-id   (run-chat-id id)
        _ (when-not (contains? world/settlement-policies settlement)
            (throw (ex-info "Unknown Run settlement policy" {:type ::invalid-settlement-policy :policy settlement})))
        ;; the world that hired the Run: its handle's result is a source there
        owner-world (spindel/current-world)
        construction-cleanup (atom nil)
        world-finish (promise)
        run-world (try
                    (world/open! world-parent id settlement control-room
                                 (cond-> {:world-finish world-finish
                                          :workspace (::workspace host-options)
                                          :review-basis (:review-basis host-options)
                                          :commit-for-review? (:commit-for-review? host-options)
                                          :bases (or (:bases host-options)
                                                     (some-> (:checkpoints host-options)
                                                             (update-vals #(hash-map :checkpoint %))))
                                          ;; A retained review contributes its entire cut,
                                          ;; including dependencies on unchanged stores.
                                          :continuation (when-not (or (:bases host-options) (:checkpoints host-options))
                                                          (some-> continue open-fork d/fork-handle))}
                                   parent-run
                                   (assoc :retain-construction!
                                          (fn [cleanup!]
                                            (reset! construction-cleanup cleanup!)
                                            (run/child-preparation-entered!)
                                            (run/retain-child-preparation! cleanup!)))))
                    (catch Throwable error
                      (deliver world-finish true)
                      (throw (failed-world-construction error @construction-cleanup))))
        work-room (:work run-world)
        _ (some-> (::workspace host-options) (workspace/attach-world! (:id run-world)))
        ;; the Run's family and its children are admitted where it was
        rc (cond-> (run-context admission-room id host-options)
             (#{:llm :sci} (get-in agent [:agent/program :kind]))
             (assoc :inbox (coordination/inbox (get-in agent [:agent/program :kind]))))
        dispose-world! #((if (= :deferred settlement) d/discard-deferred d/discard) work-room)
        ;; The handle's completion lives in the hiring world and is made
        ;; before admission: once the Run is admitted, nothing but its own end
        ;; may touch a world a concurrent close can release (an admitted Run
        ;; that no path ends keeps that close waiting for it).
        completion (try (spindel/deferred (or owner-world (:ctx world-parent)))
                        (catch Throwable t
                          (deliver world-finish true)
                          (when-not parent-run
                            (try (dispose-world!)
                                 (catch Throwable cleanup-error (.addSuppressed t cleanup-error))))
                          (throw t)))
        allocation-state
        (atom (if (or (seq resources) (some? (get-in host-options [:allocation :draw-from])))
                :not-started :not-requested))
        ;; Private Run facts are still Room messages, but never addressed to an
        ;; installed Participant: direct interpretation and participant routing
        ;; must not execute the same task twice.
        trigger   (d/message from run-sink (result-content task) nil {:role :user})
        provenance (cond-> {:run/agent-version (:agent/version agent)
                            :run/program-kind (get-in agent [:agent/program :kind])
                            :run/interpreter-version interpreter-version
                            :run/agent-def-hash (hasch/uuid agent)
                            :run/world (:id run-world)
                            :run/isolation :ctx
                            :run/settlement-policy settlement
                            :run/settlement-status :open}
                     (= :llm (get-in agent [:agent/program :kind]))
                     (assoc :run/chat-id chat-id)
                     (:roster/id roster) (assoc :run/roster (:roster/id roster))
                     ;; the part the Run plays for its parent, which its spend
                     ;; is summed under (`dvergr.agent.budget/spend-by-role`)
                     role (assoc :run/role role)
                     (seq access) (assoc :run/access (pr-str (into (sorted-map) access))))]
    ;; Reserve durable Run ownership before any trigger effect. Teardown either
    ;; fences us out here or includes this Run in its fixed drain set; it can
    ;; never miss an orphan trigger between posting and admission.
    (try
      (d/with-run-world-use!
        admission-room work-room
        (fn []
          (run/start! admission-room actor trigger nil
                      (cond-> {:id id :kind :agent-task :provenance provenance
                               :native-controls
                               {:world-finish world-finish
                                :run-inbox (:inbox rc)
                                :work-room-meta (:meta work-room)
                                :settlement-observer
                                #(dispatch/dispatch-accounting-state (:dispatch-owner rc))}}
                        parent-run (assoc :parent parent-run)
                        ;; a resumed Run's successor: admitted by the claim of its
                        ;; predecessor's checkpoint, which caused it
                        resume (assoc :caused-by #{(:from resume)}
                                      :resume (select-keys resume [:from :checkpoint]))))))
      (catch Throwable t
        (deliver world-finish true)
        ;; Drop the world the Run never owned, by its own policy (a deferred
        ;; world refuses a plain discard), and keep the admission error. For a
        ;; structural child, its retained family recovery obligation disposes
        ;; the world.
        (when-not parent-run
          (try (dispose-world!)
               (catch Throwable cleanup-error (.addSuppressed t cleanup-error))))
        (throw t)))
    ;; The trigger is the Run's durable causal input, not candidate execution.
    ;; Persist it for every admitted Run—including setup failures—before any
    ;; work starts. The private run sink prevents participant routing, while
    ;; the exact message remains available to thread/audit projections.
    (try
      (d/post! control-room trigger)
      (catch Throwable t
        (deliver world-finish true)
        (let [{:keys [result finish-opts]}
              (settlement-result
               run-world
               {:run/id id :run/status :failed
                :run/error (ex-message t)})]
          (run/finish! id (:run/status result)
                       (merge {:reason :trigger-emission-failed :error t}
                              finish-opts)))
        (throw t)))
    ;; Without a trusted setup the allocation is part of admission and fails
    ;; it synchronously; with one it runs in the Run's task, behind the setup.
    (when-not prepare-world!
      (try
        (allocate-wallet! allocation-state (::hire-room host-options control-room) id parent-run resources
                          (:allocation host-options))
        (catch Throwable t
          ;; The durable transfer may have committed even when its caller saw an
          ;; exception. Reconcile its stable receipt and return any authority
          ;; before publishing the failed Run; hire! retains its synchronous
          ;; admission-failure contract without leaking a committed grant.
          (try
            (close-run-wallet! control-room id allocation-state)
            (await-run-wallet! control-room id allocation-state)
            (finally (deliver world-finish true)))
          (let [{:keys [status reason]} (world/settle! run-world :failed)]
            (run/finish! id :failed {:reason :resource-allocation-failed
                                     :error t
                                     :settlement-status status
                                     :settlement-reason reason}))
          (throw t))))
    (let [outcome (atom nil)
          phase (atom :admitted)
          deadline-at (atom nil)
          ended (promise)
          execution (atom nil)
          ctx {:control-room control-room :admission-room admission-room
               :work-room work-room :run-world run-world
               :agent (cond-> agent
                        protocol (assoc ::protocol protocol)
                        resume (assoc ::resume (select-keys resume [:from :step :messages :outputs-nudged?])))
               :task task :trigger trigger :id id :chat-id chat-id
               :parent-run parent-run :resources resources
               :rc (cond-> (assoc rc :phase phase :deadline-at deadline-at)
                     access (assoc ::access access)
                     continue (assoc ::before @(.-conversation ^RunHandle continue))
                     (and (nil? protocol) (= :llm (get-in agent [:agent/program :kind])))
                     (assoc :provider-entered? (atom false)))
               :allocation-state allocation-state :limits limits
               :prepare-world! prepare-world! :completion completion
               :outcome outcome :phase phase :ended ended :execution execution
               :world-finish world-finish
               :returned (atom nil) :deadline-at deadline-at :deadline-timer (atom nil)}
          started (try
                    ;; the fork room's runtime owns the Run's work (O1, F9)
                    (d/spawn-run-in! work-room #(run-task-body ctx))
                    (catch Throwable t
                      ;; Not started: nothing executed. The grant returns to
                      ;; where it came from, and the world is settled as failed.
                      (record-outcome! outcome {::unstarted true
                                                :result {:run/id id :run/status :failed :run/error (ex-message t)}
                                                :finish-opts {:reason :spawn-failed :error t}})
                      nil))]
      (if started
        ;; Cancelling the Run cancels the task (K1, a request made before is
        ;; applied at once); its end is written once it joined (R9).
        (run/own! id started {:on-joined #(finish-run! ctx)})
        (host-scope/settle! #(finish-run! ctx)))
      (RunHandle. id (:id admission-room) (some-> owner-world java.lang.ref.WeakReference.) completion started ended execution actor (:conversation rc)))))

(defn- reserve-workspace!
  "Reserve the workspace a hire names (`:workspace`, an id or `:default`)
   for Run `id` of the hired agent: a workspace of `control-room` owned by
   that agent (`dvergr.agent.workspace/reserve!`)."
  [control-room roster agent-ref {:keys [workspace]} id]
  (let [actor (or (:agent/id (roster/agent roster agent-ref))
                  (throw (ex-info "Unknown AgentRef" {:type ::unknown-agent :agent-ref agent-ref})))
        ws (if (= :default workspace)
             (workspace/default! control-room actor)
             (or (workspace/lookup workspace)
                 (throw (ex-info "No open workspace with this id"
                                 {:type ::workspace/not-found :workspace/id workspace}))))]
    (when-not (= (:id control-room) (:workspace/room ws))
      (throw (ex-info "The workspace belongs to another Room"
                      {:type ::workspace-of-another-room :workspace/id (:workspace/id ws)
                       :workspace/room (:workspace/room ws) :room-id (:id control-room)})))
    (workspace/reserve! ws actor id)))

(defn- hire-admitted-in!
  [room world-parent roster agent-ref opts prepare-world! protocol host-options]
  (let [id (or (:id host-options) (random-uuid))
        control-room (evidence/control-room room)
        host-options (assoc host-options ::hire-room room)
        hire (fn [world-parent host-options]
               (run/call-with-child-admission!
                room (:parent-run opts) id
                (fn [_]
                  (hire-prepared-unowned-in! control-room world-parent roster agent-ref opts prepare-world!
                                             protocol (assoc host-options :id id)))))]
    (if-not (contains? opts :workspace)
      (hire world-parent host-options)
      (do
        (validate-hire! roster agent-ref (assoc opts :from (:from opts :repl)))
        (let [active (reserve-workspace! room roster agent-ref opts id)]
          (try
            (hire (:room active) (assoc (workspace-authority active host-options) ::workspace active))
            (catch Throwable t
              (workspace/finished! active {:run/status :failed})
              (throw t))))))))

(defn ^:no-doc hire-operation-args
  "What identifies a hire under an operation id (`hire-prepared-in!`): the
   agent, its AgentDef, the task and options, the room and world parent,
   and what the host gives the Run, as portable descriptors: its
   experiment capabilities by reference (and which kinds it offers), its
   delegation policy (`dvergr.agent.authority/inputs`), its operations, allocation,
   checkpoints or bases, a resume, the reviewed speaker source (by its
   `speaker-id`), the protocol by its `:ref` and a world preparer by its
   stable name (`dvergr.room.operation/identify`). A protocol without a ref
   or an unnamed preparer is refused. The Run's id and deadline are not
   part of it: they belong to the call, not to what it does."
  [room world-parent roster agent-ref opts prepare-world! protocol host-options]
  (let [caps (:experiment-capabilities host-options)
        host (cond-> (with-experiment-inputs {} host-options)
               (contains? host-options :experiment-capabilities)
               (assoc :experiment-capability-kinds (into (sorted-set) (keys caps)))
               (:on-text host-options) (assoc :on-text (operation/identify :on-text (:on-text host-options)))
               (:take-guidance! host-options) (assoc :take-guidance! (operation/identify :take-guidance! (:take-guidance! host-options)))
               (:on-stage host-options) (assoc :on-stage (operation/identify :on-stage (:on-stage host-options)))
               (:on-wait host-options) (assoc :on-wait (operation/identify :on-wait (:on-wait host-options)))
               (:guidance-ready? host-options) (assoc :guidance-ready? true)
               (contains? host-options :allocation) (assoc :allocation (:allocation host-options))
               (contains? host-options :operations) (assoc :operations (:operations host-options))
               (contains? host-options :checkpoints) (assoc :checkpoints (:checkpoints host-options))
               (contains? host-options :bases) (assoc :bases (:bases host-options))
               (:commit-for-review? host-options) (assoc :commit-for-review? true)
               (contains? host-options :resume) (assoc :resume (:resume host-options))
               (:speaker-source host-options) (assoc :speaker (speaker-id (:speaker-source host-options))))]
    (when-not (roster/data-value? host)
      (throw (ex-info "A hire with an operation id takes host options that are portable data or named by reference"
                      {:type ::non-portable-hire-options})))
    {:agent agent-ref :agent-def (roster/agent roster agent-ref) :opts opts
     :room (:id room) :world-parent (:id world-parent)
     :protocol (when protocol
                 (or (:ref protocol)
                     (throw (ex-info "A hire with an operation id names its protocol by :ref"
                                     {:type ::operation/unidentified-fn :argument :protocol}))))
     :prepare-world (operation/identify :prepare-world! prepare-world!)
     :host host}))

(defn ^:no-doc hire-prepared-in!
  "HOST preparation boundary: acquire parent custody before creating a world.
   The Run is admitted in `room`, recorded in the control room of `room`
   (`dvergr.room.evidence/control-room`: `room` itself, or the room a fork's
   chain started from) and funded from what `room` funds its Runs from
   (`dvergr.resource/funding-wallet`), or its parent Run's wallet.
   A hire with `:workspace` reserves a workspace of `room` first (W3): its
   Run's world forks the workspace, under the owner's authority intersected
   with the caller's (`workspace-authority`); a hire that is not admitted
   releases it.

   Optional process-local host callbacks: `:on-text` takes a zero-based step
   and a provider text delta, `:take-guidance!` takes the next step number
   and returns nil or user text. It is asked after a tool exchange, and once
   the model has answered: text returned then readmits the Run for one
   complete answer, unless its steps or budget are spent. Neither is
   inherited by a child. Name both with operation/named for journaled hires.
   Optionally pass a fresh :guidance-ready? atom initialized to false.
   Reset it to true after journaling guidance to wake a parked coordinator.
   Only the callback can supply text. The flag carries no authority.
   :on-wait observes parking for helpers (true) and waking (false).
   :on-stage observes a bounded model Run's :provider (tracked chat), :tool
   (each execution) and :checkpoint (each write attempt, even if skipped).
   Called synchronously with stage and nil on entry, stage and elapsed ns
   on exit including failures. Keep it nonblocking. As with :on-wait,
   name it for journaled hires. Neither is inherited by child Runs.

   With `:op-id` in `opts` (an operation id, `dvergr.room.operation`) the
   Run is hired once per id in `room`'s control room: the first call
   returns its RunHandle; a repeat with the same arguments
   (`hire-operation-args`: agent, AgentDef, task, options and host options)
   returns the operation's record (`dvergr.room.operation/status`,
   with `:run/id`, the Run to `observe`), never a second Run; other
   arguments under the id are refused (`::operation/op-conflict`)."
  [room world-parent roster agent-ref opts prepare-world! & [protocol host-options]]
  (if-let [op-id (:op-id opts)]
    (let [opts (dissoc opts :op-id)
          run (or (:id host-options) (random-uuid))]
      (operation/admit!
       room {:id op-id :kind :run/hire :run? true :run run
             :args (hire-operation-args room world-parent roster agent-ref opts prepare-world!
                                        protocol host-options)
             ;; read as the Run is: its actor is the hired agent, its record
             ;; the control room's
             :authz (operation/job-authz run (:id (evidence/control-room room))
                                         (:agent/id (roster/agent roster agent-ref)))}
       (fn [{:operation/keys [run]}]
         (hire-admitted-in! room world-parent roster agent-ref opts prepare-world! protocol
                            (assoc host-options :id run)))
       :observe (fn [v] (assoc v :run/id (or (:resumed-as v) (:run v))))))
    (hire-admitted-in! room world-parent roster agent-ref opts prepare-world! protocol host-options)))

(defn- chain-tail
  "The last Run of the resume chain of Run `run-id` of `room` (§3.2 step 1):
   while a Run was resumed (`:run/resumed-by`), its successor."
  [room run-id]
  (loop [r (or (run/run room run-id)
               (throw (ex-info "No such Run" {:type ::run-not-found :run/id run-id})))]
    (if-let [successor (:run/resumed-by r)]
      (recur (run/run room successor))
      r)))

(defn- resumable!
  "Refuse to resume chain tail `tail` unless it is a stopped LLM agent-task
   Run that holds a checkpoint (§3.2 step 2): live here (`::run-live`), not
   `:failed`/`:cancelled` (`::run-not-stopped`: also a completed or waiting
   Run, which released its checkpoint at that write), no checkpoint
   (`::no-checkpoint`: a legacy row, or a Run stopped before its first gap),
   or a single-use Run (`::resume-denied`). Returns `tail`."
  [tail]
  (let [id (:run/id tail)
        refuse! (fn [message type] (throw (ex-info message {:type type :run/id id
                                                            :run/status (:run/status tail)})))
        record (checkpoint/run-record tail)]
    (cond
      (run/live? id) (refuse! "The Run is live in this process: nothing to resume" ::run-live)
      (not (#{:failed :cancelled} (:run/status tail)))
      (refuse! "Only a failed or cancelled Run is resumed" ::run-not-stopped)
      (nil? record) (refuse! "The Run holds no checkpoint to resume from" ::no-checkpoint)
      (not (and (= :agent-task (:run/kind tail)) (= :llm (:run/program-kind tail))))
      (refuse! "Only an LLM agent-task Run is resumed" ::resume-denied)
      (get-in record [:checkpoint/agent :agent/program :single-use?])
      (refuse! "Single-use CLI Runs require a new explicitly admitted task" ::resume-denied))
    tail))

(defn- resume-request
  "The default resources of `tail`'s successor (§3.4): what the seal of the
   nearest Run of the chain that had an allocation (`tail`, else back over
   `:run/resumes`) returned to its grant source; nil when no Run of the chain
   was allocated. Refuses `::wallet-not-sealed` while that wallet's close is
   behind (after `lifecycle/*close-await-ms*`) and `::nothing-left` when its
   seal returned nothing. A request, not a reservation: the source may have
   spent it since."
  [room tail]
  (let [st (evidence/store-of room)]
    (when (satisfies? room-store/PResourceStore st)
      (loop [r tail]
        (if (room-store/-resource-receipt st (resource/allocation-id (:run/id r)))
          (let [wallet (resource/run-wallet-id (:run/id r))]
            (when-not (or (lifecycle/wallet-seal room wallet)
                          (= :sealed (:state (lifecycle/await-closed! room wallet lifecycle/*close-await-ms*))))
              (throw (ex-info "The stopped Run's wallet is not sealed yet"
                              {:type ::wallet-not-sealed :run/id (:run/id tail) :wallet wallet})))
            (or (not-empty (:resources (room-store/-resource-receipt st (seal/return-id wallet))))
                (throw (ex-info "The stopped Run's wallet returned nothing at its seal"
                                {:type ::nothing-left :run/id (:run/id tail) :wallet wallet}))))
          (when-let [predecessor (:run/resumes r)]
            (recur (run/run room predecessor))))))))

(defn resume!
  "Continue a stopped Run from its checkpoint (`dvergr.agent.checkpoint`) as
   a new Run, its successor. Host only. Follows the resume chain from Run
   `run-id` of `control-room` to its last Run and resumes that one: a
   `:failed` or `:cancelled` LLM agent-task Run holding a checkpoint. Its
   successor forks `world-parent` at the checkpoint's bases, starts with the
   checkpoint's conversation and counts its model steps on from it; it keeps
   the predecessor's structural parent, settlement policy, role and the
   limits its original hire set (`:limits`: the step bound counts the whole
   chain's steps, the dollar bound applies to each Run as for any hire).

   Nothing is written before the checks: the chain tail, the checkpoint
   (loaded and validated), the funding, and every base, read-only on the
   durable stores (`checkpoint/preflight!`). Then the one hire path admits
   the successor by the claim: one transaction that admits it and moves the
   checkpoint from the predecessor onto it (`:run/resumed-by`, set once). A
   Run is resumed at most once; a refused claim changes nothing. A successor
   that fails after its claim holds the checkpoint and is resumed in turn.

   Funding (§3.4): the predecessor's wallet sealed at its end, returning what
   was left to its grant source; the successor is an ordinary allocation from
   that source (its parent Run's wallet, or the Room root), by default asking
   for that return (`resume-request`). `:resources` replace the default.
   `:deadline-nanos` is the successor's deadline. For a programmed hire,
   supply the same reviewed `:speaker-source` before claiming its checkpoint.

   A successor's authority is at most its predecessor's
   (`successor-authority`): when the stopped Run had a host capability
   scope (`:experiment-capabilities`), the caller supplies one offering no
   more refs, else the resume is refused (`::capabilities-required`,
   `::capabilities-widened`); the stopped Run's deadline bounds the
   successor's, and a deadline that passed refuses the resume
   (`::deadline-passed`).

   `:workspace` continues in a workspace (`dvergr.agent.workspace`): the
   successor forks it, with the session it holds (the stopped Run's session
   was discarded with its world, W1).

   The step the predecessor stopped in is redone from the checkpoint; its
   `:once` effects are the caller's to reconcile."
  ([control-room world-parent run-id] (resume! control-room world-parent run-id {}))
  ([control-room world-parent run-id {:keys [resources speaker-source] :as opts}]
   (host/refuse-in-body! "program/resume!" {})
   (let [tail (resumable! (chain-tail control-room run-id))
         tail-id (:run/id tail)
         st (evidence/store-of control-room)
         {:keys [record messages]}
         (or (when (satisfies? room-store/PRunCheckpointStore st)
               (room-store/-load-run-checkpoint st (evidence/conversation-id control-room) tail-id))
             (throw (ex-info "The Run holds no checkpoint to resume from"
                             {:type ::no-checkpoint :run/id tail-id})))
         bounds (successor-authority tail-id (:checkpoint/authority record) opts)
         resources (or resources (resume-request control-room tail))
         _ (checkpoint/preflight! control-room world-parent record)
         agent (:checkpoint/agent record)]
     (hire-prepared-in!
      control-room world-parent
      (assoc-in (roster/make-roster) [:roster/agents (:agent/id agent)] agent)
      (:agent/id agent)
      (cond-> {:task (:checkpoint/task record) :from :resume
               :settlement (:run/settlement-policy tail :automatic)}
        (:run/parent tail) (assoc :parent-run (:run/parent tail))
        (:run/role tail) (assoc :role (:run/role tail))
        (:run/access tail) (assoc :access (edn/read-string (:run/access tail)))
        (contains? opts :workspace) (assoc :workspace (:workspace opts))
        ;; the limits the original hire set bind the whole chain
        (seq (:checkpoint/limits record)) (assoc :limits (:checkpoint/limits record))
        (seq resources) (assoc :resources resources))
      nil nil
      (cond-> {:resume {:from tail-id :checkpoint (:checkpoint/id record)
                        :step (:checkpoint/step record) :messages messages
                        :outputs-nudged? (:checkpoint/outputs-nudged? record)}
               :bases (:checkpoint/bases record)
               :review-basis (:checkpoint/review-basis record)}
        (:checkpoint/delegation-policy record)
        (assoc :delegation-policy (:checkpoint/delegation-policy record))
        speaker-source (assoc :speaker-source speaker-source)
        true (merge bounds))))))

(def ^:private hire-host-keys
  (into #{:checkpoints :speaker-source :operations :id :allocation
          :on-text :on-stage :on-wait :take-guidance! :guidance-ready?}
        delegation/host-option-keys))

(defn hire-in!
  "Start one AgentDef execution with separate control and work parents.

   The control room of `control-room` (`dvergr.room.evidence/control-room`:
   itself, or for a fork the room its fork chain started from) owns durable
   Run/message facts; a top-level Run is funded from what `control-room`
   funds its Runs from (`dvergr.resource/funding-wallet`). `world-parent` is
   the immediate Spindel/Yggdrasil world that the child forks and later
   settles into. They are identical for a top-level hire and intentionally
   differ for recursive hires inside an already-isolated Run world.

   For an LLM AgentDef with :speaker-id, supply matching reviewed source
   as :speaker-source in host-options. Each gap runs a fresh decision task.
   `agent-ref` is a keyword id or versioned ref resolved against immutable
   `roster`. Options:

   - `:task`       portable task value (required)
   - `:from`       triggering actor, default `:repl`
   - `:parent-run` explicit structural parent Run UUID
   - `:settlement` `:automatic` (default), `:review`, `:discard`, or host-owned `:deferred`
   - `:resources`  positive conserved vector split from the parent Run/Room
   - `:limits`     restrictive LLM `:max-model-steps` / `:budget-dollars`, and
                   `:required-outputs` (files a turn must not end without)
   - `:workspace`  a workspace id of `control-room`, or `:default` (the hired
                   agent's default workspace, opened when it has none): the
                   Run's world forks the workspace with a copy of the agent's
                   session, and a completed Run fast-forwards the workspace
                   (`dvergr.agent.workspace`); one active Run per workspace;
                   settlement `:automatic` or `:discard`. The workspace's
                   owner must be the hired agent; its authority bounds the
                   host options (`:experiment-capabilities`,
                   `:delegation-policy`, and `:operations`: a set of
                   operation keys narrowing the table the owner derives).
   - `:op-id`      an operation id (uuid): the Run is hired once per id; a
                   repeat returns the operation's record, with `:run/id`
                   (`dvergr.room.operation`)
   Trusted host options only (never forward client options):
   - :id may equal the globally fresh :op-id to align a host journal and
     its Run. Otherwise omit it and Dvergr assigns the Run id.
   - :allocation is a dispatch policy for resource/allocate-run!, including
     :money-governed?, :list-price? and :draw-from.
   - :on-text [step delta], :on-wait [waiting?], :on-stage [stage elapsed-ns]
     (nil on entry), :take-guidance! [step] and its :guidance-ready? atom.
     Use operation/named for callbacks under an :op-id. Keep observers
     nonblocking. Child Runs do not inherit these hooks.
   Use run-handle? to distinguish fresh work from an operation replay.

   Built-in program kinds are deterministic `:scripted` / `:echo`, pinned
   `:sci` source entrypoints and the bounded `:llm` model/tool loop. (No simulation or replay
   interpreter exists; one would implement the same boundary.)"
  ([control-room world-parent roster agent-ref opts]
   (hire-in! control-room world-parent roster agent-ref opts {}))
  ([control-room world-parent roster agent-ref opts host-options]
   (when-let [unknown (seq (remove hire-host-keys (keys host-options)))]
     (throw (ex-info "Unknown host hiring capabilities" {:unknown (set unknown)})))
   (when (and (contains? host-options :id)
              (not (and (uuid? (:id host-options)) (= (:id host-options) (:op-id opts)))))
     (throw (ex-info "An explicit Run id must match the operation UUID" {:type ::invalid-run-id})))
   (when (contains? host-options :allocation)
     (let [policy (:allocation host-options)]
       (when-not (and (map? policy) (every? #{:money-governed? :list-price? :draw-from} (keys policy)))
         (throw (ex-info "Expected a dispatch allocation policy" {:type ::invalid-allocation})))))
   (when (contains? host-options :operations)
     (when-not (and (contains? opts :workspace) (set? (:operations host-options))
                    (every? keyword? (:operations host-options)))
       (throw (ex-info "Host :operations is a set of operation keys narrowing a workspace's table"
                       {:type ::invalid-operations}))))
   (hire-prepared-in! control-room world-parent roster agent-ref opts nil nil host-options)))

(defn hire!
  "Start a top-level AgentDef execution in `room` and return an opaque
   RunHandle. Its world forks `room`; it is recorded in `room`'s control room
   (`dvergr.room.evidence`): `room` itself, or for a fork the room its fork
   chain started from, tagged with its world (`:run/world`, a fork below
   `room`), and funded there (`dvergr.resource/funding-wallet`). Recursive
   runtimes use `hire-in!` so durable control facts remain in the control
   room while the child world forks its immediate parent."
  [room roster agent-ref opts]
  (hire-in! room room roster agent-ref opts))

(defn observe
  "Read the durable Run projection for `handle` or UUID."
  [room handle-or-id]
  (run/run room (if (uuid? handle-or-id) handle-or-id (run-id handle-or-id))))

(defn cancel!
  "Request room-scoped cancellation. A handle carries its Room capability;
   cancelling an arbitrary UUID requires the explicit Room arity."
  ([handle]
   (when (uuid? handle)
     (throw (ex-info "Cancelling a Run UUID requires an explicit Room"
                     {:type ::room-required :run/id handle})))
   (ensure-owner-world! handle)
   (run/cancel-room-run! (:run/room handle) (run-id handle)))
  ([room handle-or-id]
   (when-not (uuid? handle-or-id)
     (ensure-owner-world! handle-or-id))
   (run/cancel-room-run! (:id room)
                         (if (uuid? handle-or-id)
                           handle-or-id
                           (run-id handle-or-id)))))
