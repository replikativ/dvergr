(ns dvergr.agent.workspace
  "Workspaces: a Run is a transaction on a held fork.

   A workspace is a `:ctx` fork of a Room's world that one actor (an agent
   id) holds: its REPL session (an SCI interpreter registered in the fork's
   world: the session of the last completed Run that had one) and its
   branched stores. An actor may hold several. It lives until it is
   discarded or adopted.

   A Run hired with `:workspace` (`dvergr.agent.program/hire!`) forks the
   workspace, with a copy of the actor's session, and the workspace is
   reserved for it: at most one active Run per workspace (W3; a second hire
   is refused `::busy`). A completed Run fast-forwards the workspace: its
   stores merge into it, checked to be a fast-forward (the workspace has not
   moved since the Run forked it), and its session replaces the workspace's
   (a compare-and-set on the interpreter registry). A failed or cancelled
   Run is discarded and changes nothing in the workspace (W1). A waiting Run
   keeps the workspace reserved while its world is open.

   `adopt!` merges a workspace's stores into its Room as a reviewed merge.
   Interpreters never merge (W5): the Room's session and other workspaces'
   are left as they were, and the adopted workspace's session ends.

   Workspaces are process-local, like the interpreters they hold: a daemon
   restart ends them (their forks are cleaned at boot like every unsettled
   fork)."
  (:require [dvergr.discourse :as d]
            [dvergr.room.registry :as rreg]
            [dvergr.rooms.forks :as forks]
            [dvergr.runtime.host :as host]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.interpreters :as interpreters]
            [dvergr.sci.fork :as sci-fork]
            [replikativ.logging :as log]))

;; id → {:id :actor :room-id :world-id :key :capability-id :default? :authority
;;       :state :open :active nil | active}; an ended workspace leaves it
;; active: {:run-id :expected interp :token state :snapshot (atom interp)
;;          :held? bool :run-world-id id}
(defonce ^:private registry (atom {}))

(def ^:private authority-keys [:experiment-capabilities :delegation-policy :operations])

(defn- public [{:keys [id actor room-id world-id default?]}]
  {:workspace/id id :workspace/actor actor :workspace/room room-id
   :workspace/world world-id :workspace/default? (boolean default?)})

(defn- id-of [ws]
  (cond (uuid? ws) ws
        (map? ws) (:workspace/id ws)
        :else (throw (ex-info "Not a workspace" {:type ::invalid-workspace :workspace ws}))))

(defn- world-room [entry]
  (rreg/lookup (:world-id entry)))

(defn- live?
  "Whether `entry` is open and its fork still is (a closed parent discards
   its forks)."
  [entry]
  (and (= :open (:state entry))
       (when-let [room (world-room entry)]
         (and (= :open (d/fork-status room)) (not (d/room-closed? room))))))

(defn- entry! [ws]
  (let [id (id-of ws)
        entry (get @registry id)]
    (when-not entry
      (throw (ex-info "No such workspace" {:type ::not-found :workspace/id id})))
    (when-not (live? entry)
      (throw (ex-info "The workspace is no longer open"
                      {:type ::closed :workspace/id id :state (:state entry)})))
    entry))

(defn lookup
  "The workspace `id` (or a workspace value), as data, while it is open;
   else nil."
  [ws]
  (when-let [entry (get @registry (id-of ws))]
    (when (live? entry) (public entry))))

(defn workspaces
  "The open workspaces of `room` (a Room or its id), of `actor` when given."
  ([room] (workspaces room nil))
  ([room actor]
   (let [room-id (if (map? room) (:id room) room)]
     (->> (vals @registry)
          (filter #(and (= room-id (:room-id %)) (or (nil? actor) (= actor (:actor %))) (live? %)))
          (sort-by :opened-at)
          (mapv public)))))

(defn host-state
  "An atom of application data owned by the trusted host for this open
   workspace. Use namespaced keys. It is local to this process, excluded
   from listings, Run forks and adoption. It conveys no authority. Discard
   references when the workspace closes."
  [ws]
  (:host-state (entry! ws)))

(defn room-of
  "The fork Room the workspace holds (its world and stores), for inspection
   and for hiring into it."
  [ws]
  (or (world-room (entry! ws))
      (throw (ex-info "The workspace is no longer open" {:type ::closed :workspace/id (id-of ws)}))))

(defn interpreter
  "The workspace's session: the actor's interpreter in the workspace's world,
   nil until a Run that had one completed in it. Host inspection; code runs
   in it only through a Run (`hire!` with `:workspace`), never by evaluating
   in it directly."
  [ws]
  (let [{:keys [key] :as entry} (entry! ws)]
    (when key (sandbox/sci-context-in (:ctx (world-room entry)) key))))

(defn open!
  "Open a workspace of `actor` (an agent id) on `room`: a held `:ctx` fork
   of the Room. Its session starts with its first Run. Host only. Options:
   `:default?` marks it the actor's default workspace in this Room (one at a
   time); `:experiment-capabilities`, `:delegation-policy` and `:operations`
   are the owner's authority, which bounds every Run in it (`hire!`):
   `:operations` is a host function of `{:run/id :room :world :actor
   :initiator}` returning the room-effect grant installed on that Run's
   world (`dvergr.room.effect/install!`), or nil. Returns the workspace as
   data."
  ([room actor] (open! room actor {}))
  ([room actor {:keys [default?] :as opts}]
   (host/refuse-in-body! "workspace/open!" {:room-id (:id room)})
   (when-not (keyword? actor)
     (throw (ex-info "A workspace's actor is an agent id (a keyword)" {:type ::invalid-actor :actor actor})))
   (when-let [unknown (seq (remove (set (conj authority-keys :default?)) (keys opts)))]
     (throw (ex-info "Unknown workspace options" {:type ::unknown-options :unknown (set unknown)})))
   (when (and (contains? opts :operations) (not (fn? (:operations opts))))
     (throw (ex-info "Workspace :operations is a host function deriving a Run's grant"
                     {:type ::invalid-operations})))
   (let [id (random-uuid)
         fork (d/fork-room room {:isolation :ctx :clone-participants? false :plan :empty})]
     (try
       (swap! (:meta fork) assoc :workspace/id id :workspace/actor actor)
       (let [entry {:id id :actor actor :room-id (:id room) :world-id (:id fork) :key nil
                    :capability-id (random-uuid) :default? (boolean default?)
                    :host-state (atom {})
                    :authority (select-keys opts authority-keys)
                    :state :open :opened-at (System/nanoTime)}]
         (let [[old new] (swap-vals! registry
                                     (fn [m]
                                       (when (and default? (some #(and (:default? %) (= (:room-id %) (:id room))
                                                                       (= actor (:actor %)) (live? %))
                                                                 (vals m)))
                                         (throw (ex-info "The actor already has a default workspace in this Room"
                                                         {:type ::default-exists :actor actor :room-id (:id room)})))
                                       ;; drop workspaces whose fork ended elsewhere
                                       ;; (a closed Room, a merge or discard of the fork)
                                       (assoc (into {} (filter (comp live? val)) m) id entry)))]
           (doseq [[gone e] old :when (not (contains? new gone))]
             (interpreters/retire-unregistered! (some-> e :active :snapshot deref))))
         (public entry))
       (catch Throwable t
         (try (d/discard fork) (catch Throwable e (.addSuppressed t e)))
         (throw t))))))

(defn default!
  "The default workspace of `actor` in `room`, opened (with `opts`) when it
   has none."
  ([room actor] (default! room actor {}))
  ([room actor opts]
   (or (some #(when (:workspace/default? %) %) (workspaces room actor))
       (try (open! room actor (assoc opts :default? true))
            (catch clojure.lang.ExceptionInfo e
              ;; opened concurrently
              (if (= ::default-exists (:type (ex-data e)))
                (or (some #(when (:workspace/default? %) %) (workspaces room actor)) (throw e))
                (throw e)))))))

;; ---------------------------------------------------------------------------
;; Runs in a workspace (`dvergr.agent.program`, `dvergr.agent.world`)

(defn- settled-elsewhere?
  "A held Run world (waiting, or retained for review) settled by review
   (`dvergr.rooms.forks`): its reservation is over."
  [{:keys [held? run-world-id]}]
  (and held?
       (let [w (rreg/lookup run-world-id)]
         (or (nil? w) (not= :open (d/fork-status w))))))

(defn- drop-active [m id run-id]
  (if (= run-id (get-in m [id :active :run-id])) (assoc-in m [id :active] nil) m))

(defn reserve!
  "Reserve workspace `ws` for Run `run-id` of `actor`, before its world is
   forked (W3). Refused when the workspace is closed (`::closed`), another
   actor's (`::not-owner`) or reserved for another Run (`::busy`). Returns
   the reservation: the session's key and expected interpreter, the
   workspace's state token at reservation (the fast-forward basis), its
   capability identity and the owner's authority."
  [ws actor run-id]
  (let [{:keys [id key] :as entry} (entry! ws)
        room (world-room entry)]
    (when-not (= actor (:actor entry))
      (throw (ex-info "A workspace runs only its owner's agent"
                      {:type ::not-owner :workspace/id id :workspace/actor (:actor entry) :actor actor})))
    ;; The immutable version vector witnesses movement without opening
    ;; any Memory on the actor's behalf.
    (let [active {:workspace-id id :run-id run-id :key key
                  :expected (when key (sandbox/sci-context-in (:ctx room) key))
                  :token (forks/state-token room)
                  :snapshot (atom nil)}
          [old _] (swap-vals! registry
                              (fn [m]
                                (let [e (get m id)
                                      current (:active e)]
                                  (if (and (= :open (:state e))
                                           (or (nil? current) (settled-elsewhere? current)))
                                    (assoc-in m [id :active] active)
                                    m))))
          e (get old id)
          current (:active e)]
      (cond
        (not= :open (:state e))
        (throw (ex-info "The workspace is no longer open" {:type ::closed :workspace/id id}))
        (and current (not (settled-elsewhere? current)))
        (throw (ex-info "The workspace has an active Run; a workspace runs one at a time"
                        {:type ::busy :workspace/id id :run/id (:run-id current)}))
        :else
        (do (when current (interpreters/retire-unregistered! @(:snapshot current)))
            (assoc active
                   :room room
                   :capability-id (:capability-id entry)
                   :authority (:authority entry)))))))

(defn attach-world!
  "Record the reserved Run's world (its fork Room id)."
  [{:keys [workspace-id run-id]} run-world-id]
  (swap! registry (fn [m] (if (= run-id (get-in m [workspace-id :active :run-id]))
                            (assoc-in m [workspace-id :active :run-world-id] run-world-id)
                            m)))
  nil)

(defn capture!
  "Snapshot the Run's session `interpreter` (in its world, after the Run's
   work joined and before its interpreter is released): what a completed
   Run fast-forwards the workspace to. A value in it that cannot be copied,
   such as an open reader, ends with the Run (`dvergr.sci.fork/leave`)."
  [{:keys [snapshot]} interpreter]
  (when interpreter
    (interpreters/retire-unregistered! (first (reset-vals! snapshot (sci-fork/leave interpreter))))))

(defn assert-fast-forward!
  "On the stopped Run world, before its stores merge: the workspace has not
   moved since the Run forked it, so the merge is a fast-forward (its state
   token, and its session, are those of the reservation). Refuses
   `::moved`, nothing written."
  [{:keys [workspace-id token key expected room]}]
  (let [now (forks/state-token room)
        interp (if key
                 (sandbox/sci-context-in (:ctx room) key)
                 (:key (get @registry workspace-id)))]
    (when-not (and (= token now) (identical? expected interp))
      (throw (ex-info "The workspace moved since the Run forked it; its merge is not a fast-forward"
                      {:type ::moved :workspace/id workspace-id
                       :expected token :actual now :session-moved? (not (identical? expected interp))})))))

(defn fast-forward-session!
  "After the Run world's stores merged: the workspace's session becomes the
   Run's (a compare-and-set: refused when the workspace's session moved;
   the first session is registered in the workspace's world). A Run that
   held no session leaves the workspace's as it is."
  [{:keys [workspace-id snapshot expected room]}]
  (when-let [new (first (reset-vals! snapshot nil))]
    (if expected
      (interpreters/replace! expected new (:ctx room))
      (let [key (interpreters/key-of new)
            [old _] (swap-vals! registry (fn [m] (if (and (get m workspace-id) (nil? (get-in m [workspace-id :key])))
                                                   (assoc-in m [workspace-id :key] key)
                                                   m)))]
        (when-not (and (get old workspace-id) (nil? (get-in old [workspace-id :key])))
          (interpreters/retire-unregistered! new)
          (throw (ex-info "The workspace's session moved" {:type ::moved :workspace/id workspace-id})))
        (interpreters/register! new (:ctx room) {:policy :copy})))))

(defn finished!
  "The Run of reservation `active` ended with `result` (its status, and
   settlement status once settled): a Run whose world stays open (waiting,
   or retained for review) keeps the workspace reserved while that world is
   open; any other end releases it, and a snapshot that was not installed
   retires."
  [{:keys [workspace-id run-id snapshot] :as active} {:run/keys [status settlement-status]}]
  (when active
    (if (or (= :waiting status) (= :review settlement-status))
      (swap! registry (fn [m] (if (= run-id (get-in m [workspace-id :active :run-id]))
                                (assoc-in m [workspace-id :active :held?] true)
                                m)))
      (do (swap! registry drop-active workspace-id run-id)
          (interpreters/retire-unregistered! (first (reset-vals! snapshot nil))))))
  nil)

;; ---------------------------------------------------------------------------
;; Ending a workspace

(defn- refuse-busy! [{:keys [id active]}]
  (when (and active (not (settled-elsewhere? active)))
    (throw (ex-info "The workspace has an active Run" {:type ::busy :workspace/id id :run/id (:run-id active)}))))

(defn- end! [id]
  (swap! registry dissoc id))

(defn discard!
  "Discard the workspace: its fork, stores and session. Refused while a Run
   is active in it."
  [ws]
  (host/refuse-in-body! "workspace/discard!" {})
  (let [entry (entry! ws)]
    (refuse-busy! entry)
    (d/discard (world-room entry))
    (end! (:id entry))
    nil))

(defn adopt!
  "Merge the workspace's stores into its Room, as a reviewed merge
   (`dvergr.rooms.forks/merge!`; `:expect-state` pins the reviewed state,
   `forks/review`). Host only: adoption is the controller's (N2). Refused
   while a Run is active in it. Interpreters never merge: the Room's session
   and other workspaces' keep their own heaps, and this one's session ends
   with it. Returns the merge result (`{:ok? …}`); a refused merge leaves the
   workspace open."
  ([ws] (adopt! ws {}))
  ([ws {:keys [expect-state]}]
   (host/refuse-in-body! "workspace/adopt!" {})
   (let [entry (entry! ws)]
     (refuse-busy! entry)
     (let [result (forks/merge! (world-room entry) :expect-state expect-state)]
       (if (:ok? result)
         (end! (:id entry))
         (log/info ::adoption-refused "A workspace's adoption was refused; it stays open"
                   {:workspace/id (:id entry) :error (:error result)}))
       result))))
