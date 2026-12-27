(ns dvergr.sandbox.ns.kb
  "SCI injectors — knowledge/world surface: llm (cheap calls), calendar, fulltext
   search, entity graph, and the unified room API. Split out of dvergr.sandbox
   (Phase 4). Subsystems reached via inline require + ns-resolve; entity/room use
   datahike + spindel directly."
  (:require [dvergr.substrate.load :as load]
            [sci.core :as sci]
            [clojure.string :as str]
            [dvergr.effects :as effects]
            [dvergr.runtime.ctx :as runtime-ctx]
            [dvergr.runtime.host :as host]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.sandbox.model-grant :as model-grant]
            [dvergr.sandbox.ns.doc :as doc]
            [dvergr.room.registry :as rreg]
            [dvergr.room.store :as rstore]))

(defn add-llm-ns!
  "Expose cheap one-shot LLM calls as 'llm namespace in SCI.

   Agents can write natural Clojure in clojure_eval:

     (require '[llm])
     (llm/summarize transcript {:max-tokens 300})
     (llm/call \"Extract product names:\" content)

   Returns {:text :usage :model} or {:error}. Top-level sandboxes retain the
   historical unbounded surface. A nested authority with
   `:provider-effects? false` removes this provider-spend bypass, except for
   the Run of a SCI program that declares models: its ceiling's
   `:model-grant` (`dvergr.sandbox.model-grant`) admits a call from that
   program that names one of the granted models in `:model` (no default
   model) and refuses any other with `::model-grant/model-not-granted`.
   A granted call is the grant's one call in flight (`model-grant/call!`:
   another made meanwhile is refused, and the call bound and the budget are
   checked holding the grant); it takes the Run's cancellation check and
   room, and for a Claude Code model explicit text mode
   (`model-grant/call-opts`); its `:max-tokens` is at most
   `model-grant/max-output-tokens`. One that fails on the way to the model
   (the `{:error}` it returns) marks the grant faulted
   (`model-grant/fault!`): the Run ends as a fault.

   With `chat-ctx`, calls are the agent's spend: refused over budget and
   charged, as the `llm_call` tool is (`dvergr.agent.turn/rebind-working-ctx!`
   binds it). A granted Run whose call is refused over budget or past its
   call bound stops (`model-grant/stop`)."
  [sci-ctx & [agent-program-ceiling chat-ctx effects]]
  (let [raw-call-fn  @(load/resolve! 'dvergr.tools.llm-call/cheap-llm-call)
        grant        (:model-grant agent-program-ceiling)
        over-budget? #(boolean (and chat-ctx ((load/resolve! 'dvergr.chat.context/budget-exceeded?) chat-ctx)))
        ;; The call as an effect of the world, its response charged to the
        ;; chat. What the world itself does counts for a grant: the call
        ;; enters the provider path (`provider-call!`), and one that fails
        ;; on the way to the model is not the program's to turn into an
        ;; answer (`fault!`; a cancelled Run's call ends that way too). An
        ;; effect a handler denies or answers reaches no provider.
        perform      (fn [prompt content opts]
                       (effects/perform!
                        effects {:effect :model/call
                                 :resource {:model (str (or (:model opts) "cheap"))}
                                 :result-of :text}
                        (fn []
                          (let [result (if grant
                                         (do (model-grant/provider-call! grant)
                                             (try (raw-call-fn prompt content opts)
                                                  (catch Throwable t
                                                    (model-grant/usage-unknown! grant)
                                                    (throw t))))
                                         (raw-call-fn prompt content opts))]
                            (when chat-ctx
                              ((load/resolve! 'dvergr.tools.llm-call/account-response!) chat-ctx result))
                            (when (and grant (:error result) (not ((:cancel? grant))))
                              ;; refused before it started, the wallet not
                              ;; covering it: the budget is spent
                              (if (:budget-refused? result)
                                (model-grant/budget-refused! grant)
                                (model-grant/fault! grant (:error result))))
                            result))))
        call-fn      (fn [& args]
                       (when (and (nil? grant) (false? (:provider-effects? agent-program-ceiling)))
                         (throw (ex-info
                                 "LLM provider effects exceed this sandbox's delegation ceiling"
                                 {:type ::provider-effects-disallowed})))
                       ;; The documented 2-arity: default opts. Of the
                       ;; caller's opts only the documented ones count: the
                       ;; cancellation check, the room and the execution
                       ;; mode are the Run's, never the program's.
                       (let [[prompt content opts] args
                             opts (select-keys (or opts {}) [:model :max-tokens :system])]
                         (if grant
                           (let [model (model-grant/model! grant (:model opts))
                                 opts (merge (cond-> (assoc opts :model model)
                                               (contains? opts :max-tokens)
                                               (update :max-tokens model-grant/bounded-max-tokens))
                                             (model-grant/call-opts grant model))]
                             (model-grant/call! grant over-budget? #(perform prompt content opts)))
                           (do (when (over-budget?)
                                 (throw (ex-info "Budget exceeded — llm call refused" {:type :budget-exceeded})))
                               (perform prompt content opts)))))
        summarize-fn (fn [content & [opts]]
                       (call-fn "Summarize the key points concisely:"
                                content (or opts {})))]
    (sci/add-namespace! sci-ctx 'llm
                        (doc/with-docs
                          {'call      (host/host-only "llm/call" call-fn)
                           'summarize (host/host-only "llm/summarize" summarize-fn)}
                          '{call      [([system-prompt content] [system-prompt content opts]) "One-shot call to a CHEAP model — for mechanical language work (extract, classify, rewrite) inside a larger job, not for reasoning you should do yourself. `opts` takes :max-tokens and :model. Available only when this sandbox has provider-effect authority; a program that declares :models names one of them in :model and makes one call at a time."
                                       [:=> [:cat :string [:maybe :string]
                                             [:? [:map [:max-tokens {:optional true} :int]
                                                  [:model {:optional true} :string]
                                                  [:system {:optional true} :string]]]]
                                        [:or [:map [:text :string] [:usage [:maybe :map]] [:model :string]]
                                         [:map [:error [:maybe :string]]]]]]
                            summarize [([content] [content opts]) "Summarize text with the cheap model. `opts` takes :max-tokens, e.g. (llm/summarize page {:max-tokens 300})."
                                       [:=> [:cat [:maybe :string]
                                             [:? [:maybe [:map [:max-tokens {:optional true} :int]
                                                          [:model {:optional true} :string]
                                                          [:system {:optional true} :string]]]]]
                                        [:or [:map [:text :string] [:usage [:maybe :map]] [:model :string]]
                                         [:map [:error [:maybe :string]]]]]]}))))

;; (RF5: the calendar folded into the per-room scheduler — see `scheduler/*` +
;; `dvergr.room/schedules`. The standalone calendar subsystem is gone.)

(def ^:private authorship-keys
  "Message fields that name an author. The runtime sets them; `post!` refuses
   them from the caller."
  [:from :source-user :source-username :source-user-id])

(defn- room-ref
  "A room reference as a receipt names it: its id for a Room, else as given."
  [ref]
  (str (if (map? ref) (:id ref) ref)))

(def ^:private room-effects
  "Each room op's effect: its kind and the resource, from its arguments."
  (let [room (fn [[ref]] {:room (room-ref ref)})
        read (fn [op] [:room/read (fn [[ref]] (cond-> {:op op} ref (assoc :room (room-ref ref))))])]
    {'create!      [:room/create (fn [[opts]] {:slug (str (:slug opts))})]
     'post!        [:room/post room]
     'set-parent!  [:room/write (fn [[child parent]] {:room (room-ref child) :parent (room-ref parent)})]
     'join!        [:room/join (fn [[ref who]] {:room (room-ref ref) :who (str who)})]
     'leave!       [:room/join (fn [[ref who]] {:room (room-ref ref) :who (str who) :leave true})]
     'delete!      [:room/delete room]
     'fork!        [:room/fork room]
     'merge!       [:room/merge (fn [[parent fork]] {:room (room-ref parent) :fork (room-ref fork)})]
     'discard!     [:room/discard room]
     'list         (read :list)
     'get          (read :get)
     'messages     (read :messages)
     'children     (read :children)
     'diff         (read :diff)
     'review       (read :review)
     'forks        (read :forks)
     'participants (read :participants)
     'root         (read :root)}))

(def ^:private teardown-ops
  "The room ops that wait for a room's teardown: its Runs and listeners must
   stop, which needs the engine's drain."
  #{'delete! 'merge! 'discard!})

(defn- refuse-on-drain!
  "A spin continuation runs on the drain, which `op`'s teardown needs: it is
   refused there, as `@spin` is."
  [op]
  (when (spindel/in-run?)
    (throw (ex-info (str op " waits for the room's teardown, which cannot happen"
                         " inside a spin body; call it outside the spin, e.g. on"
                         " the value of @(spin …)")
                    {:type ::settle-in-drain :op op}))))

(defn- through-boundary
  "Route every room op through the effect boundary (`dvergr.effects`), a
   teardown op only off the drain."
  [effects ops]
  (reduce-kv (fn [m sym f]
               (if-let [[kind resource] (get room-effects sym)]
                 (assoc m sym (with-meta (fn [& args]
                                           (when (teardown-ops sym) (refuse-on-drain! sym))
                                           (effects/perform! effects {:effect kind :resource (resource args)}
                                                             #(apply f args)))
                                (meta f)))
                 m))
             ops ops))

(defn room-ops-map
  "The unified Room-ops map — `create!`/`list`/`get`/`post!`/`messages`/`children`/
   `set-parent!`/`join!`/`leave!`/`delete!`/`fork!`/`merge!`/`discard!`/`diff`/
   `review`/`classify`/`forks`/`participants`/`root` — for the `dvergr.room` SCI
   namespace (mounted, merged with the DB surface, by `dvergr.sandbox.ns.room`).
   Persistent rooms + forks are behind one surface — same for agents and hosts."
  [spindel-ctx & [agent-program-ceiling source-room {:keys [acting-agent effects]}]]
  (let [selected-ctx    #(runtime-ctx/selected-world spindel-ctx)
        fork-diff*      @(load/resolve! 'dvergr.rooms.forks/fork-diff)
        fork-review*    @(load/resolve! 'dvergr.rooms.forks/review)
        fork-classify*  @(load/resolve! 'dvergr.rooms.forks/classify)
        post*           @(load/resolve! 'dvergr.discourse/post!)
        msg*            @(load/resolve! 'dvergr.discourse/message)
        join-disc*      @(load/resolve! 'dvergr.discourse/join)
        leave-disc*     @(load/resolve! 'dvergr.discourse/leave)
        messages*       @(load/resolve! 'dvergr.discourse/messages)
        fork-room*      @(load/resolve! 'dvergr.discourse/fork-room)
        merge-fork*     @(load/resolve! 'dvergr.rooms.forks/merge-into!)
        discard-fork*   @(load/resolve! 'dvergr.rooms.forks/discard!)
        create-room!*   @(load/resolve! 'dvergr.rooms/create-room!)
        join-agent!*    @(load/resolve! 'dvergr.rooms/join-agent!)
        leave-agent!*   @(load/resolve! 'dvergr.rooms/leave-agent!)
        set-parent!*    @(load/resolve! 'dvergr.rooms/set-parent!)
        archive-room!*  @(load/resolve! 'dvergr.rooms/archive-room!)
        get-by-slug*    @(load/resolve! 'dvergr.rooms/get-room-by-slug)
        slug->id*       rstore/slug->room-id
        rreg-lookup*    rreg/lookup
        rreg-list*      rreg/list-rooms
        rreg-children*  rreg/children
        registry*       (find-ns 'dvergr.room.registry)
        rstore-ns*      (find-ns 'dvergr.room.store)
        current-source-room (fn []
                              (if (fn? source-room)
                                (source-room)
                                source-room))
        ;; Helpers
        resolve-room    (fn [ref]
                          (spindel/with-world (selected-ctx)
                            (cond
                              (and (map? ref) (:id ref))
                              (rreg-lookup* (:id ref))            ; canonical Room only
                              (keyword? ref) (rreg-lookup* ref)
                              (string? ref)  (or (rreg-lookup* ref)
                                                 (rreg-lookup* (slug->id* ref))))))
        ;; What sandbox code gets for a Room: plain data, never the live record
        ;; (its participants/meta atoms, bus, execution context and store
        ;; would let code mutate any room past the effect boundary). A view
        ;; is also a ref: every op takes it back by its :id.
        view            (fn [room]
                          (when room
                            (let [forked-from (:forked-from @(:meta room))]
                              (cond-> {:id (:id room) :slug (:slug room) :title (:title room)
                                       :parent-id (:parent-id room) :fork? (some? forked-from)}
                                forked-from (assoc :forked-from forked-from)))))
        ;; ---------- API ----------
        create-fn   (fn [{:keys [title slug type telegram-chat-id agents
                                 agent-ids parent-id]
                          :as _opts}]
                      ;; room lifecycle (stores, registry): a host operation
                      (host/refuse-in-body! "dvergr.room/create!" {})
                      (let [world (selected-ctx)]
                        (spindel/with-world world
                          (let [aset (set (or agents agent-ids))]
                            (create-room!*
                             (cond-> {:title title
                                      :slug  slug
                                      :type  (or type :internal)
                                      :ctx   world}
                               telegram-chat-id (assoc :telegram-chat-id telegram-chat-id)
                               (seq aset)       (assoc :agent-ids aset)
                               parent-id        (assoc :parent-id parent-id)))
                            {:slug slug :title (or title slug) :agents aset
                             :room (view (rreg-lookup* (slug->id* slug)))}))))
        list-fn     (fn [& {:keys [where]}]
                      (spindel/with-world (selected-ctx)
                        ;; the caller's predicate sees views too
                        (cond->> (mapv view (rreg-list*))
                          where (filterv where))))
        get-fn      (fn [ref] (view (resolve-room ref)))
        ;; The author is the acting identity from the runtime, never the
        ;; caller's: code cannot post as a human or another agent
        ;; (doc/effects.md, hardening 7). Without one (a bare sandbox) the
        ;; message is the sandbox's own.
        post-fn     (fn [ref {:keys [content] :as opts}]
                      (when-let [claimed (seq (filter (set (keys opts)) authorship-keys))]
                        (throw (ex-info (str "post! takes its author from the runtime; drop "
                                             (str/join ", " claimed))
                                        {:refused (vec claimed)})))
                      (if-let [room (resolve-room ref)]
                        (spindel/with-world (:ctx room)
                          (post* room (msg* (or (when acting-agent (acting-agent)) :sandbox)
                                            nil content nil {}))
                          {:posted-to (:id room) :content content})
                        {:error (str "Room not found: " ref)}))
        messages-fn (fn [ref & {:keys [limit since]}]
                      (when-let [room (resolve-room ref)]
                        (messages* room (cond-> {} limit (assoc :limit limit)
                                                since (assoc :since since)))))
        children-fn (fn [ref]
                      (spindel/with-world (selected-ctx)
                        (when-let [room (resolve-room ref)]
                          (mapv view (rreg-children* (:id room))))))
        set-parent-fn (fn [child-ref parent-ref]
                        (host/refuse-in-body! "dvergr.room/set-parent!" {})
                        (let [c (resolve-room child-ref)
                              p (resolve-room parent-ref)]
                          (if (and c p)
                            (do (set-parent!* c p)
                                {:child (:id c) :parent (:id p)})
                            {:error "Child or parent not found"})))
        join-fn     (fn [ref agent-id]
                      (when-let [room (resolve-room ref)]
                        (join-agent!* room agent-id)
                        {:joined agent-id :room (:id room)}))
        leave-fn    (fn [ref agent-id]
                      (when-let [room (resolve-room ref)]
                        (leave-agent!* room agent-id)
                        {:left agent-id :room (:id room)}))
        delete-fn   (fn [ref]
                      (host/refuse-in-body! "dvergr.room/delete!" {})
                      (spindel/with-world (selected-ctx)
                        (if-let [room (resolve-room ref)]
                          (do
                            ;; An SCI evaluation cannot synchronously join its
                            ;; own controller/context teardown. Self-deletion is
                            ;; a supervisor effect; subordinate Rooms are safe.
                            (let [source-room (current-source-room)]
                              (when (and (= (:id source-room) (:id room))
                                         (= (:incarnation source-room)
                                            (:incarnation room)))
                                (throw (ex-info "A Room cannot delete itself from its own SCI runtime"
                                                {:type ::self-delete
                                                 :room-id (:id room)}))))
                            (let [result (archive-room!* room)]
                              (if (:ok? result)
                                {:deleted (:id room)}
                                (throw (ex-info "Room deletion failed"
                                                {:type ::room-delete-failed
                                                 :room-id (:id room)
                                                 :error (:error result)})))))
                          {:error (str "Room not found: " ref)})))
        ;; The sandbox fork is ISOLATED by default (`:isolation :ctx` — its
        ;; own branched git repo, databases and execution state), which is what
        ;; the documented fork→work→merge!/discard! loop needs. `fork-room`'s
        ;; own default (`:none`, shared ctx) is for message-only probes; an
        ;; agent can still ask for it explicitly — explicit opts win.
        fork-fn     (fn fork-fn
                      ([ref] (fork-fn ref {}))
                      ([ref opts]
                       (host/refuse-in-body! "dvergr.room/fork!" {})
                       (spindel/with-world (selected-ctx)
                         (when-let [room (resolve-room ref)]
                           ;; an isolated fork forks the SCI participants'
                           ;; heaps too (port step 6d), also when the agent
                           ;; forks its own room from its evaluation
                           (spindel/with-world (:ctx room)
                             (view (fork-room* room (merge {:isolation :ctx} opts))))))))
        merge-fn    (fn [parent-ref fork-ref & states]
                      (when (and (seq states) (not (and (= 1 (count states)) (string? (first states)))))
                        (throw (ex-info "Pass the state string from review" {:type ::invalid-review-state})))
                      (host/refuse-in-body! "dvergr.room/merge!" {})
                      (let [[parent fork] (spindel/with-world (selected-ctx)
                                            [(resolve-room parent-ref) (resolve-room fork-ref)])]
                        (cond
                          (nil? parent) {:error (str "Room not found: " parent-ref)}
                          (nil? fork)   {:error (str "Room not found: " fork-ref)}
                          :else (let [result (try (spindel/with-world (:ctx fork)
                                                    (merge-fork* parent fork (first states)))
                                                  (catch clojure.lang.ExceptionInfo e
                                                    ;; a discard holds or settled the fork
                                                    (if (= :dvergr.discourse/already-settled (:type (ex-data e)))
                                                      {:error (ex-message e)}
                                                      (throw e))))]
                                  (if (and (map? result) (:ctx result))
                                    (view result)
                                    result)))))
        discard-fn  (fn [fork-ref]
                      (host/refuse-in-body! "dvergr.room/discard!" {})
                      (if-let [fork (spindel/with-world (selected-ctx)
                                      (resolve-room fork-ref))]
                        (let [snapshot (view fork)]
                          (let [{:keys [ok? error]} (spindel/with-world (:ctx fork) (discard-fork* fork))]
                            ;; not when a merge holds or settled the fork
                            (if (false? ok?) {:error error} snapshot)))
                        {:error (str "Room not found: " fork-ref)}))
        ;; Merge review — the per-system diff + tier the agent reads to decide.
        diff-fn     (fn [fork-ref]
                      (spindel/with-world (selected-ctx)
                        (some-> (resolve-room fork-ref) fork-diff*)))
        review-fn   (fn [fork-ref]
                      (spindel/with-world (selected-ctx)
                        (some-> (resolve-room fork-ref) fork-review*)))
        forks-fn    (fn []
                      (spindel/with-world (selected-ctx)
                        (mapv view (rreg-list* :where #(some? (:forked-from @(:meta %)))))))
        participants-fn (fn [ref]
                          (when-let [room (spindel/with-world (selected-ctx)
                                            (resolve-room ref))]
                            (vec (keys @(:participants room)))))
        root-fn     (fn []
                      (spindel/with-world (selected-ctx)
                        (view (or (rreg-lookup* :daemon)
                                  (rreg/discourse-root)))))]
    (doc/with-docs
      (through-boundary
       effects
       {'create!      create-fn
        'list         list-fn
        'get          get-fn
        'post!        post-fn
        'messages     messages-fn
        'children     children-fn
        'set-parent!  set-parent-fn
        'join!        join-fn
        'leave!       leave-fn
        'delete!      delete-fn
        'fork!        fork-fn
        'merge!       merge-fn
        'discard!     discard-fn
        'diff         diff-fn
        'review       review-fn
        'classify     fork-classify*
        'forks        forks-fn
        'participants participants-fn
        'root         root-fn})
      '{create!      [([opts]) "Create a persistent room. `opts` takes :slug :title :agents. Rooms are the unit of work: each has its own git repo, knowledge base and schedules."]
        list         [([]) "Every room you can see, as maps {:id :slug :title :parent-id :fork?} (plain data; pass one, or its slug or id, to the other ops)."]
        get          [([ref]) "One room by slug or id, or nil."]
        post!        [([ref {:keys [content]}]) "Post a message into a room — how you talk to the people and agents in it. `ref` is a slug or id; the message is a map, e.g. (dvergr.room/post! \"ops\" {:content \"deploy done\"}). You are its author: `:from` and `:source-user…` are refused."]
        messages     [([ref] [ref opts]) "Recent messages in a room, OLDEST first (chronological; the last element is the newest). `opts` takes :limit (default 100 — the most recent n) and :since (a java.util.Date)."]
        children     [([ref]) "Rooms whose parent is this one."]
        set-parent!  [([child parent]) "Re-parent a room, building the room tree."]
        join!        [([ref who]) "Join a room so `who` (an agent id) receives its messages."]
        leave!       [([ref who]) "Stop `who` (an agent id) receiving a room's messages."]
        delete!      [([ref]) "Delete a room: it is closed and archived, its history kept (an operator can unarchive or purge it). On a fork, prefer discard!."]
        fork!        [([ref] [ref opts]) "Branch a room into an ISOLATED copy — its own git repo AND database — so you can experiment freely. This is the safe way to attempt a substantial or risky change: fork, work, then merge! or discard!. Returns the fork, as a room map. `opts` defaults to {:isolation :ctx}; pass {:isolation :none} only for a message-only probe that shares the parent's state."]
        merge!       [([parent fork] [parent fork state]) "Pass :state from review as the third argument to refuse a changed fork. Collapse a fork's work (git + databases + messages) back into its parent — the other half of the fork→test→merge loop. `parent` and `fork` are each a slug, id or room map. Read `diff`/`review` first to judge it. Returns the PARENT room map, or {:error …} if either room is not found."]
        discard!     [([fork]) "Throw a fork away, keeping the parent untouched. `fork` is a slug, id or room map. Returns the fork's room map, or {:error …} if it is not found."]
        diff         [([fork]) "What a fork CHANGED versus its parent — code and data — so you can judge it before merging."]
        review       [([fork]) "The merge-review data for a fork. Pass :state to merge! to require the reviewed version. :pending-repositories counts uncommitted files by system outside the selected workspace when present. `:tier` is how mergeable it is (:trivial/:reviewable/:conflict, see `classify`), `:diff` the per-system changes (as `diff`), `:conflicts` concurrent edits with the parent. Pure data — no agent is consulted; nil for a fork that is not isolated."]
        classify     [([diff conflicts]) "How mergeable a fork's diff is (its tier) — used to route it as a task vs a proposal."]
        forks        [([]) "Every fork of this room."]
        participants [([ref]) "Who is in a room (a slug, id or room map) — agents and humans, as a vector of ids; nil if the room is not found."]
        root         [([]) "The root room of the tree. Delegate work through dvergr.agent/hire! so it remains Run-backed and Spindel-composable."]})))
