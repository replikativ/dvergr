(ns dvergr.rooms.forks
  "Shared fork-management operations every surface calls — describe a
   fork vs its parent, merge a fork back, or discard it. Thin wrappers over
   `dvergr.discourse` + `dvergr.substrate.geschichte` so the two surfaces behave
   identically.

   Two kinds of fork (see `dvergr.discourse/fork-room`):
   - `:isolation :ctx` — a layer fork of the room's world
     (`org.replikativ.spindel.yggdrasil`) whose Datahike and Geschichte
     stores branch when the fork first uses them; merging collapses those
     branches into the parent. Review (`review`, `state-token`,
     `fork-diff`, `fork-conflicts`, `uncommitted`) reads host data, so it
     also works on a fork whose runtime was closed (F11).
   - `:isolation :none` — shares the parent world; \"merge\" is just a
     conversation-log append, and there is no git history to browse."
  (:require [dvergr.room.registry :as rreg]
            [dvergr.agent.run :as agent-run]
            [dvergr.discourse :as d]
            [dvergr.substrate.geschichte :as git]
            [dvergr.system.rooms :as srooms]
            [dvergr.rooms.publication :as publication]
            [geschichte.repo :as repo]
            [clojure.string :as str]
            [hasch.core :as hasch]
            [dvergr.substrate.systems :as systems]
            [org.replikativ.spindel.yggdrasil :as ygg]
            [datahike.api :as datahike-api]
            [dvergr.rooms.messages :as messages]
            [dvergr.tools.llm-call :as llm-call]
            [yggdrasil.protocols :as yp]))

(declare fork-diff)

(defn- run-record-room
  "The Room whose store keeps the Run a Run world belongs to. That is the
   world's parent, unless the Run was recorded elsewhere: a benchmark's cells
   fork its fixture room while their Runs are kept in the room it reports to."
  [fork parent]
  (or (some-> fork :meta deref :record-room-id rreg/lookup) parent))

(defn deferred?
  "True when a Run world is retained behind its host-owned settlement gate."
  [fork]
  (let [meta (some-> fork :meta deref)]
    (and (= :deferred (:settlement-policy meta))
         (not (:settlement-released? meta)))))

(defn release-deferred!
  "Release an existing deferred Run world for ordinary review/settlement.

   Durable projection is updated before the process-local gate opens, so a
   reviewer can never merge a world whose certification state is still
   `:deferred`. This does not merge, copy, or create another fork."
  ([fork reason]
   (release-deferred! fork reason (constantly true)))
  ([fork reason claim!]
   (d/with-room-lock fork
     (let [parent (rreg/lookup (:parent-id fork))
           live (rreg/lookup (:id fork))
           meta @(:meta fork)
           run-id (:run-id meta)]
       (when-not (and (= fork live)
                      (= :deferred (:settlement-policy meta))
                      (not (:settlement-released? meta))
                      (nil? (:settlement-claim meta)))
         (throw (ex-info "Fork is not awaiting deferred settlement"
                         {:type ::not-deferred :fork/id (:id fork)})))
       (when-not (and parent run-id)
         (throw (ex-info "Deferred Run world has no live settlement owner"
                         {:type ::missing-settlement-owner
                          :fork/id (:id fork)
                          :run/id run-id})))
       (when-not (claim!)
         (throw (ex-info "Deferred release lost its settlement race"
                         {:type ::deferred-settlement-aborted
                          :fork/id (:id fork)})))
       (agent-run/update-durable-settlement! (run-record-room fork parent) run-id :review reason)
       (swap! (:meta fork) assoc :settlement-released? true
              :settlement-claim :release)
       {:ok? true :status :review :run/id run-id :fork/id (:id fork)}))))

(defn- discard-result [fork]
  (let [report (d/settlement-report fork)]
    (cond-> {:ok? (true? (:complete? report))
             :fork/id (:id fork)
             :settlement report}
      (not (:complete? report)) (assoc :error "Fork discard teardown requires recovery"))))

(defn discard-deferred!
  "Durability-first consumption of a deferred Run world's discard capability.

   The terminal projection is written by the claim callback while the fork's
   affine settlement lock is held, before substrate destruction. A projection
   failure therefore leaves the world live. The projection retains
   `:discard-recovery-required` until the settlement hook acknowledges
   teardown. A refusal before settlement compensates to `:deferred`."
  ([fork reason]
   (discard-deferred! fork reason (constantly true)))
  ([fork reason claim!]
   (let [parent (rreg/lookup (:parent-id fork))
         run-id (some-> fork :meta deref :run-id)
         record (when (and parent run-id) (run-record-room fork parent))
         prepared? (atom false)
         durable-claim!
         (fn []
           (when (claim!)
             (when record
               (reset! prepared? true)
               (agent-run/update-durable-settlement! record run-id :recovery-required :discard-recovery-required))
             true))
         durable-abort!
         (fn []
           (when (and @prepared? record
                      (not= :deferred (:run/settlement-status (agent-run/run record run-id))))
             (agent-run/update-durable-settlement! record run-id :deferred :discard-failed)))
         durable-complete!
         (fn []
           (when record
             (agent-run/update-durable-settlement! record run-id :discarded reason)))]
     (try
       (d/with-settlement-record-use!
         record fork
         (fn []
           (d/discard-deferred fork durable-claim! durable-abort!
                               (when record
                                 {:record-room record
                                  :mark-pending! #(agent-run/update-durable-settlement!
                                                   record run-id :discarded :discard-recovery-required)
                                  :after-discard! durable-complete!}))
           (discard-result fork)))
       (catch Throwable error
         (assoc (discard-result fork) :ok? false :error (ex-message error)))))))

(defn retry-deferred-discard-abort!
  "Restore a live world fenced by a failed durable discard compensation."
  [fork]
  (d/with-room-lock fork
    (let [meta @(:meta fork)
          parent (rreg/lookup (:parent-id fork))
          live (rreg/lookup (:id fork))
          run-id (:run-id meta)]
      (when-not (and (= fork live)
                     (= :deferred (:settlement-policy meta))
                     (= :discard-recovery (:settlement-claim meta))
                     parent run-id)
        (throw (ex-info "Fork has no current deferred discard recovery"
                        {:type ::no-discard-recovery
                         :fork/id (:id fork)})))
      (agent-run/update-durable-settlement! (run-record-room fork parent) run-id :deferred
                                            :discard-failed)
      (swap! (:meta fork) dissoc :settlement-claim)
      {:ok? true :status :deferred :run/id run-id :fork/id (:id fork)})))

(defn- require-settleable! [fork operation]
  (when (deferred? fork)
    (throw (ex-info "Deferred Run world must be released before settlement"
                    {:type ::settlement-deferred
                     :operation operation
                     :fork/id (:id fork)
                     :run/id (some-> fork :meta deref :run-id)}))))

(defn fork?
  "Is this Room a fork? The canonical marker is `:forked-from` in the room's
   meta — set by `fork-room` — the SAME thing `dvergr.rooms.tree` keys its
   `:fork` node kind on. (`:parent-id` alone is not enough: a DM room nests
   under a parent in the tree without being a fork.)"
  [room]
  (boolean (some-> room :meta deref :forked-from)))

(defn ctx-fork?
  "True when the fork holds its OWN forked world (`:isolation :ctx`) — i.e.
   it has stores to merge. `:none` forks share the parent world, which may
   itself be a fork. The fork's layer record, not the world's ancestry,
   distinguishes the two isolation modes."
  [fork]
  (boolean (d/fork-handle fork)))

(defn fork!
  "Fork `room` into an isolated `:ctx` branch — its own Geschichte workspace
   branch + Datahike branches — so the fork can later be merged (`reconcile-merge!`) or discarded
   (`discard!`). The canonical fork op.
   Returns the new fork Room."
  [room]
  (d/fork-room room {:isolation :ctx}))

(defn detail
  "Fork-vs-parent summary for the management UI, or nil for a non-fork:
     {:slug :id :parent-id :parent-slug :isolation
      :commits :commit-list :diff-stat :files :msgs-since :mergeable?}
   Call with the daemon ctx bound."
  [fork]
  (when (fork? fork)
    (let [parent (rreg/lookup (:parent-id fork))
          gdiff  (when (ctx-fork? fork)
                   (try (git/diff-since-fork (:ctx fork)) (catch Throwable _ nil)))
          ;; Datahike side of the diff — what the KB / messages-&-schedules stores
          ;; gained, alongside the git diff. Shared so a review shows BOTH the
          ;; git AND the database changes a `merge!` would collapse into the parent.
          db-changes (when (ctx-fork? fork)
                       (try (->> (fork-diff fork)
                                 (keep (fn [[sid delta]]
                                         (let [s (:summary delta)]
                                           (when (and s (pos? (long (or (:added-datoms s) 0))))
                                             {:system   (str sid)
                                              :store    (cond (clojure.string/includes? (str sid) "-kb-")   :knowledge
                                                              (clojure.string/includes? (str sid) "-msgs-") :messages
                                                              :else :other)
                                              :added    (:added-datoms s)
                                              :removed  (:removed-datoms s)
                                              :entities (:entities-touched s)}))))
                                 vec)
                            (catch Throwable _ nil)))
          flen   (or (:forked-at-len fork) 0)
          total  (try (count (d/log fork)) (catch Throwable _ 0))]
      {:slug        (:slug fork)
       :id          (:id fork)
       :parent-id   (:parent-id fork)
       :parent-slug (some-> parent :slug)
       :isolation   (if (ctx-fork? fork) :ctx :none)
       :commits     (count (:commits gdiff))
       :commit-list (vec (:commits gdiff))
       :diff-stat   (:stat gdiff)
       :files       (vec (:files gdiff))
       :db-changes  db-changes
       :msgs-since  (max 0 (- total flen))
       :mergeable?  (boolean (and parent (not (deferred? fork))))
       :settlement-deferred? (deferred? fork)})))

;; ---------------------------------------------------------------------------
;; Unified diff + tier classification — the substrate the agent merge-reviewer
;; and a review UI both read: the layer's per-system diff (from the
;; base recorded at the fork) and conflicts (against the parent's head), over
;; the systems the fork branched. Host data: also on a closed fork.
;; ---------------------------------------------------------------------------

(defn fork-diff
  "Per-system delta of a `:ctx` fork's own changes since its fork — the
   unified diff a reviewer reads: {system-id → typed yggdrasil delta
   (GitDiff / DatahikeDiff / DiffError, a book's `{:intents …}`)}, for the
   systems it branched. nil for `:none` forks (no branched substrate).
   `fork` is a fork room or an adoption node (a leaf: its systems only, P3);
   host data, so also of a closed or adopted fork."
  [fork]
  (when-let [f (or (:fork/handle fork) (d/fork-handle fork))]
    (ygg/diff f)))

(defn fork-conflicts
  "Per-system conflicts of a `:ctx` fork vs its parent, each tagged `:system`.
   Often empty (datahike conflict detection is conservative today). `fork`
   is a fork room or an adoption node (a leaf: its systems only, P3)."
  [fork]
  (when-let [f (or (:fork/handle fork) (d/fork-handle fork))]
    (ygg/conflicts f)))

(defn- delta-trivial?
  "Did the FORK contribute nothing meaningful in this system? Duck-typed over
   the yggdrasil diff records (GitDiff :files, DatahikeDiff :summary, DiffError).

   For datahike we key on `:added-datoms` (the fork's OWN additions), not
   `:entities-touched` — because diffing parent→fork in a live system also
   reports the parent's concurrent advance as `removed`, which is a
   merge-from-parent (staleness) concern, not the fork's work. The precise fix
   is to diff against the merge-base (common-ancestor) so only fork-local
   changes show; `:added-datoms` is the safe first cut until then."
  [delta]
  (cond
    (nil? delta)               true
    (contains? delta :intents) (empty? (:intents delta))    ; a book settling by replay
    (:error delta)             false                       ; DiffError
    (contains? delta :files)   (empty? (:files delta))     ; GitDiff
    (contains? delta :summary) (zero? (long (or (:added-datoms (:summary delta)) 0)))
    :else                      false))

(defn classify
  "Tier a fork's diff + conflicts — the SAME tiers simmis uses:
     :trivial    — nothing meaningfully touched, no conflicts (safe to auto-merge)
     :reviewable — real changes worth a look
     :conflict   — at least one conflicting system."
  [diff-map conflicts]
  (cond
    (seq conflicts)                          :conflict
    (every? delta-trivial? (vals diff-map))  :trivial
    :else                                    :reviewable))

(defn- changed-paths [workspace]
  (let [{:keys [stdout exit]} (git/execute-git workspace ["status" "--porcelain"])]
    (when (zero? exit)
      (not-empty (vec (remove str/blank? (str/split-lines (str stdout))))))))

(defn workspace-changes
  "Uncommitted paths in `room`'s workspace (git porcelain status lines), or
   nil when it has none or no open workspace."
  [room]
  (try
    (some-> (git/held-workspace (:ctx room)) changed-paths)
    (catch Throwable _ nil)))

(defn- stage-and-commit! [room workspace message]
  (doseq [argv [["add" "."] ["commit" "-m" message]]]
    (let [{:keys [exit stderr]} (git/execute-git workspace argv)]
      (when-not (zero? exit)
        (throw (ex-info (str "git " (first argv) " failed in " (:id room) ": " stderr)
                        {:type ::workspace-commit-failed :room (:id room) :argv argv}))))))

(defn commit-workspace!
  "Commit every change in `room`'s workspace with `message`. A merge adopts
   commits only: uncommitted files in a fork are lost on merge, and a dirty
   parent refuses one. Returns the changed paths, or nil when clean."
  [room message]
  (when-let [changes (workspace-changes room)]
    (let [workspace (git/current-workspace (:ctx room))]
      (locking (git/workspace-lock (:conn workspace))
        (stage-and-commit! room workspace message)))
    changes))

(defn- configured-author
  "The author a Git commit in this repository gets: its user.name and
   user.email, as geschichte's `git commit` reads them."
  [conn]
  (let [cfg (repo/configuration conn)
        n (get cfg "user.name") e (get cfg "user.email")]
    (cond (and n e) (str n " <" e ">") n n :else "unknown")))

(defn commit-paths-in-workspace!
  "HOST API: commit exactly the paths of `expected` (`{path content-id}`, nil
   for a removed path) in one retained, registered workspace descriptor, under
   the workspace lock. The paths are staged by name (`repo/stage!`, no
   pathspec parsing). The index must hold nothing else staged, and once the
   paths are staged they must hold the expected content: otherwise nothing is
   committed (a concurrent writer changed them) and it throws. Returns the
   commit id, or nil when the paths already match HEAD. With `:receipt? true`,
   returns {:commit id-or-nil :tree validated-index}; the tree is captured
   BEFORE publication, so obtaining a receipt requires no postcommit read.
   Optional :expected-modes is checked against that same staged index. The
   exact descriptor is revalidated; ambient selection is never consulted."
  ([room workspace expected message] (commit-paths-in-workspace! room workspace expected message {}))
  ([room workspace expected message {:keys [receipt? expected-modes publication required-subtree removed-paths subtree-basis stage-witness]}]
   (when (and (map? publication) (contains? publication :validate-basis!)
              (not (fn? (:validate-basis! publication))))
     (throw (ex-info "An explicit publication validator must be a host function"
                     {:type ::invalid-publication-validator})))
   (do
     ;; a descriptor acts in the world it names: it must be this room's (a
     ;; parent's descriptor is no capability in its fork's room)
     (when-not (identical? (:world workspace) (:ctx room))
       (throw (ex-info "The workspace descriptor is not one of this room's world"
                       {:type :dvergr.substrate.geschichte/workspace-unavailable :room (:id room)})))
     (let [{:keys [conn]} (git/assert-workspace-current! workspace)
           rel #(str/replace (str %) #"^/+" "")
           expected (update-keys expected rel)
           paths (vec (sort (keys expected)))]
       (locking (git/workspace-lock conn)
         (git/assert-workspace-current! workspace)
         (let [staged (:staged (repo/status conn))]
           (when (seq (remove (set paths) staged))
             (throw (ex-info (str "The workspace of " (name (:id room)) " has staged changes ("
                                  (str/join ", " (take 5 staged)) "); commit them first")
                             {:type ::staged-changes :room (:id room) :staged staged}))))
         (when (seq paths)
           (if required-subtree
             (do (when-not (and (:noop? (:plan subtree-basis)) stage-witness)
                   (throw (ex-info "Missing original clean subtree stage basis" {:type ::concurrent-change})))
                 (publication/stage-subtree! conn subtree-basis required-subtree
                                             (mapv #(str "/" %) paths) stage-witness))
             (repo/stage! conn paths))
           (let [index (repo/index-tree conn)
                 staged (:staged (repo/status conn))
                ;; the content, and a regular file: a link to the same text has the same id
                 link? #(= 0120000 (bit-and (long (or (:mode (get index %)) 0)) 0170000))
                 differs (concat (filter #(or (not= (get expected %) (some-> (get index %) :content str))
                                              (link? %)
                                              (and (contains? expected-modes (str "/" %))
                                                   (not= (get expected-modes (str "/" %))
                                                         (:mode (get index %)))))
                                         paths)
                                 (remove (set paths) staged))]
             (when (seq differs)
               (throw (ex-info (str "Changed while it was written: " (str/join ", " differs))
                               {:type ::concurrent-change :room (:id room) :paths (vec differs)})))
             (let [options {:message message :author (configured-author conn)}
                   published
                   (when publication
                     (let [{:keys [identity authorize! before-dispatch! validate-basis!]} publication
                           plan (cond-> (if (contains? publication :validate-basis!)
                                          (publication/prepare conn options (mapv #(str "/" %) paths) validate-basis!)
                                          (publication/prepare conn options (mapv #(str "/" %) paths)))
                                  required-subtree (assoc :required-subtree required-subtree))
                           _ (when-not (= index (:index plan))
                               (throw (ex-info "Staged files changed during publication preparation"
                                               {:type ::concurrent-change :room (:id room)})))
                           candidate (publication/receipt
                                      plan
                                      (select-keys identity [:publication/id :publication/intent
                                                             :publication/actor :publication/proposal
                                                             :publication/manifest :publication/attempt])
                                      (into {} (map (fn [p] [(str "/" p) (get index p)])) paths))]
                       (when-not (= identity (select-keys candidate (keys identity)))
                         (throw (ex-info "Publication target changed before dispatch"
                                         {:type ::publication-target-changed})))
                       ;; Host policy is current at the final boundary. Journal
                       ;; applying durably BEFORE the native operation can start.
                       (publication/authorize! publication)
                       (when-let [reason (srooms/room-effect-write-refusal
                                          (:ctx room) room {:effect :room/write
                                                            :resource {:system-id (srooms/connection-system-id (:ctx room) conn)}})]
                         (throw (ex-info "Room policy changed before publication"
                                         {:type ::publication-policy-changed :reason reason})))
                       (git/assert-workspace-current! workspace)
                       (before-dispatch! candidate)
                       (publication/publish! conn plan candidate)))
                   conditional
                   (when (and required-subtree (nil? publication))
                     (let [plan (assoc (repo/prepare-commit conn options)
                                       :required-subtree required-subtree
                                       :subtree/removed (vec removed-paths))]
                       (when-not (every? #(and (contains? expected (rel %))
                                               (nil? (get expected (rel %)))) removed-paths)
                         (throw (ex-info "Invalid conditional cleanup paths" {:type ::concurrent-change})))
                       (when-not (= index (:index plan))
                         (throw (ex-info "Index changed before conditional publication" {:type ::concurrent-change})))
                       (when-let [reason (srooms/room-effect-write-refusal
                                          (:ctx room) room {:effect :room/write
                                                            :resource {:system-id (srooms/connection-system-id (:ctx room) conn)}})]
                         (throw (ex-info "Room policy changed before conditional publication"
                                         {:type ::publication-policy-changed :reason reason})))
                       (git/assert-workspace-current! workspace)
                       (publication/commit-prepared! conn plan)))
                   commit (cond publication (some-> (:publication/commit published) str)
                                required-subtree (:commit conditional)
                                (seq staged)
                                (do (git/assert-workspace-current! workspace)
                                    (some-> (repo/commit! conn options) :geschichte.commit/id str)))]
               (if receipt?
                 (cond-> {:commit commit :tree index} published (assoc :publication published))
                 commit)))))))))

(defn commit-paths!
  "Commit exactly `expected` paths in the room's workspace (its world's
   selected one). Resolution happens once; the explicit host implementation
   retains that same validated descriptor through staging and commit. See
   commit-paths-in-workspace!."
  ([room expected message] (commit-paths! room expected message {}))
  ([room expected message opts]
   (let [workspace (or (git/current-workspace (:ctx room))
                       (throw (ex-info "Room has no workspace"
                                       {:type ::no-workspace :room (:id room)})))]
     (commit-paths-in-workspace! room workspace expected message opts))))

(defn checkpoint-run-world!
  "Commit what a Run has written so far in its own world. A Run world is one
   Run's transaction whose files its settlement commits anyway, so doing it
   earlier loses nothing, and the forks it hires start from, and merge into,
   a committed base: a hirer may keep writing while others work for it. Every
   other room keeps its uncommitted files to itself (nil)."
  [room]
  (when (:run-world? @(:meta room))
    (commit-workspace! room "Work so far")))

(defn- refuse-dirty-parent! [parent]
  (when-let [dirty (some-> (git/held-workspace (:ctx parent)) changed-paths)]
    (throw (ex-info (str "The parent " (name (:id parent)) " has uncommitted changes ("
                         (str/join ", " (take 5 dirty)) (when (< 5 (count dirty)) ", …")
                         "); commit or discard them before merging a fork into it")
                    {:type ::parent-dirty :parent (:id parent) :uncommitted dirty}))))

(defn- pending-files [conn]
  (let [entries (repo/status-entries conn)]
    (when (seq entries)
      (let [work (repo/worktree conn)
            index (repo/index-tree conn)]
        (vec (for [{:keys [path] :as e} (sort-by :path entries)]
               {:path path :status e :worktree (get work path) :index (get index path)}))))))

(defn uncommitted
  "Changed paths of the selected workspace, with their status and worktree
   and index entries (content id and mode). Sorted by path, nil when clean."
  [room]
  (some-> (git/held-workspace (:ctx room)) :conn pending-files))

(defn- pending-repositories
  "Other held repositories can commit on merge. A commit ID alone misses
   these edits. Inspect only local handles, never branch a store to review it."
  [fork]
  (let [world (:ctx fork)
        selected (:system (git/held-workspace world))]
    (into (sorted-map)
          (for [[sid system] (systems/held world)
                :when (and (not (identical? system selected)) (= :geschichte (yp/system-type system)))
                :let [files (pending-files (:conn (git/workspace-for-system! world system)))]
                :when (seq files)]
            [sid files]))))

(defn- review-token [fork pending]
  (let [dirty (uncommitted fork)
        snapshots (into (sorted-map) (map (fn [[sid id]] [(str sid) (str id)]))
                        (ygg/snapshot-ids (:ctx fork)))
        base (cond-> snapshots dirty (assoc "workspace/uncommitted" dirty))]
    (str (hasch/uuid (if (seq pending) [base pending] base)))))

(defn state-token
  "Pin snapshots and pending file contents, paths and modes in the selected
   workspace and every other held repository. Host data, also on a closed fork."
  [fork]
  (when (ctx-fork? fork)
    (review-token fork (pending-repositories fork))))

(defn review
  "Classify a fork and pin the state seen. The diff covers commits. Other
   repositories that still have edits report counts by system, never file
   contents. A reviewer must inspect them through its own grants."
  [fork]
  (when (ctx-fork? fork)
    (let [pending (pending-repositories fork)
          state (review-token fork pending)
          diff (fork-diff fork)
          conf (fork-conflicts fork)
          uncommitted (workspace-changes fork)
          tier (classify diff conf)]
      (cond-> {:tier (if (and (= :trivial tier) (or (seq uncommitted) (seq pending))) :reviewable tier)
               :diff diff :conflicts conf :uncommitted (vec uncommitted) :state state}
        (seq pending) (assoc :pending-repositories (update-vals pending count))))))

(defn- assert-state! [fork expect-state]
  (let [now (state-token fork)]
    (when (not= expect-state now)
      (throw (ex-info (str "Fork " (name (:id fork)) " changed since it was reviewed"
                           " (reviewed " expect-state ", now " now "); review it again")
                      {:type ::fork-changed :expected expect-state :actual now})))))

(defn- merge-opts [parent fork expect-state]
  {:workspace-lock (some-> (git/held-workspace (:ctx parent)) :conn git/workspace-lock)
   :precheck (fn []
               (checkpoint-run-world! parent)
               (refuse-dirty-parent! parent)
               (if-let [{:keys [conn system] :as workspace} (git/held-workspace (:ctx fork))]
                 (locking (git/workspace-lock conn)
                   (when expect-state (assert-state! fork expect-state))
                   (git/assert-publication-basis! (d/fork-handle fork) (yp/system-id system) :worktree)
                   (when (seq (changed-paths workspace))
                     ;; Existing fork commits may publish inherited edits even when
                     ;; the tip worktree has restored them.
                     (git/assert-publication-basis! (d/fork-handle fork) :head)
                     (stage-and-commit! fork workspace (str "Work of fork " (name (:id fork))))))
                 (when expect-state (assert-state! fork expect-state))))})

(defn workspace-merge-guard
  "`discourse/merge-room` options for unpinned workspace settlement. Under the
   parent lock, commit what a Run world has written so far and refuse any
   other dirty parent. Under the stopped fork's workspace lock,
   check inherited edits before committing its work for merge permission checks."
  [parent fork]
  (merge-opts parent fork nil))

(defn merge-recovery?
  "Whether the fork's stores merged and teardown still requires recovery."
  [fork]
  (let [report (d/settlement-report fork)]
    (and (= :merged (:decision report)) (not (:complete? report)))))

(defn- merge-error [t]
  (let [{:keys [type settlement]} (ex-data t)]
    (cond-> {:ok? false :error (ex-message t)}
      (#{::d/run-world-busy ::d/merge-recovery-required} type) (assoc :type type)
      settlement (assoc :settlement settlement))))

(defn- merge-review! [parent fork opts reconcile!]
  (let [run-id (:run-id @(:meta fork))
        record (when run-id (run-record-room fork parent))
        finish! (fn []
                  (when reconcile! (reconcile!))
                  (when record
                    (agent-run/update-durable-settlement! record run-id :merged :review-approved)))]
    (if (d/fork-handle fork)
      (do
        (d/merge-room parent fork
                      (cond-> (assoc opts :after-merge! finish!)
                        record (assoc :record-room record
                                      :mark-pending! #(agent-run/update-durable-settlement!
                                                       record run-id :merged :merge-recovery-required))))
        ;; A low-level merge can have committed without a Run acknowledgement.
        (when (and record (not= :merged (:run/settlement-status (agent-run/run record run-id))))
          (finish!)))
      (do (d/merge-room parent fork opts) (finish!)))))

(defn merge-into!
  "Merge `fork` with all its files, uncommitted ones included, into `parent`
   and record it on the fork's Run. Returns `parent`; throws what refused it."
  ([parent fork] (merge-into! parent fork nil))
  ([parent fork expect-state]
   (merge-review! parent fork (when-not (merge-recovery? fork) (merge-opts parent fork expect-state)) nil)
   parent))

(defn merge!
  "Merge a fork into its parent. With `:expect-state` verify the review state
   before starting a new merge. A committed merge whose teardown is still open
   reports its settlement and is retried without reapplying the merge."
  [fork & {:keys [expect-state]}]
  (try
    (require-settleable! fork :merge)
    (if-let [parent (rreg/lookup (:parent-id fork))]
      (let [retry? (merge-recovery? fork)]
        (when (and expect-state (not retry?)) (assert-state! fork expect-state))
        (merge-review! parent fork (when-not retry? (merge-opts parent fork expect-state)) nil)
        {:ok? true :parent-slug (:slug parent) :parent-id (:id parent)})
      {:ok? false :error "fork has no live parent in the registry"})
    (catch Throwable t (merge-error t))))

;; ---------------------------------------------------------------------------
;; Agent conflict reconciler — when two branches changed the SAME field
;; differently (a genuine 3-way conflict the identity-keyed merge can't union),
;; a one-shot agent picks the winning value per field; we force past the merge
;; guard, then override the chosen fields in the parent.
;; ---------------------------------------------------------------------------

(def ^:private reconcile-instruction
  (str "You are reconciling a merge between two branches of an agent workspace "
       "that changed the SAME fields to DIFFERENT values. For EACH numbered "
       "conflict choose which value the merged result keeps: OURS (the parent's "
       "value) or THEIRS (the fork's value). Prefer the more correct / complete / "
       "recent value; when truly equivalent prefer THEIRS (the fork did the "
       "focused work). Reply one line per conflict, exactly: `N: OURS` or `N: THEIRS`."))

(defn- reconcile-prompt [conflicts]
  (str "Resolve these " (count conflicts) " field conflict(s):\n\n"
       (str/join "\n\n"
                 (map-indexed
                  (fn [i c]
                    (str (inc i) ". [" (:system c) "] " (pr-str (:entity c)) "  " (:attr c)
                         "\n   base:   " (pr-str (:base c))
                         "\n   OURS:   " (pr-str (:ours c))
                         "\n   THEIRS: " (pr-str (:theirs c))))
                  conflicts))))

(defn- parse-resolutions
  "Require one unambiguous numbered choice per conflict before allowing a forced merge."
  [text conflicts]
  (let [lines (remove str/blank? (str/split-lines (if (string? text) text "")))
        numbers (map str (range 1 (inc (count conflicts))))
        picks (into {} (for [line lines
                             :let [[_ n pick] (re-matches #"(?i)\s*([1-9]\d*)\s*[:.)-]\s*(OURS|THEIRS)\s*" line)]
                             :when pick]
                         [n (str/upper-case pick)]))]
    (when-not (and (= (count conflicts) (count lines)) (every? #(contains? picks %) numbers))
      (throw (ex-info "Expected exactly one numbered OURS or THEIRS choice per conflict"
                      {:type ::invalid-resolutions})))
    (mapv (fn [n c]
            (let [pick (get picks n)]
              (assoc c :pick pick :resolved (if (= pick "OURS") (:ours c) (:theirs c)))))
          numbers conflicts)))

(defn- resolution-hook
  "Apply each selected override once. Read back a lost transaction acknowledgment
   before retrying and refuse to overwrite a later parent edit."
  [parent resolutions]
  (let [remaining (atom (seq (remove #(= (:resolved %) (:theirs %)) resolutions)))]
    (fn []
      (loop []
        (when-let [{:keys [system entity attr resolved theirs]} (first @remaining)]
          (let [location {:system system :entity entity :attribute attr}
                conn (or (:conn (systems/system (:ctx parent) system))
                         (throw (ex-info "Merge resolution store is unavailable"
                                         (assoc location :type ::resolution-store-unavailable))))
                values #(mapv :v (datahike-api/datoms @conn :eavt entity attr))
                target (if (nil? resolved) [] [resolved])
                basis (if (nil? theirs) [] [theirs])
                current (values)]
            (when-not (= target current)
              (when-not (= basis current)
                (throw (ex-info "Parent field changed before its merge resolution"
                                (assoc location :type ::resolution-conflict))))
              (datahike-api/transact conn
                                     [(if (nil? resolved)
                                        [:db/retract entity attr theirs]
                                        [:db.fn/cas entity attr theirs resolved])])
              (when-not (= target (values))
                (throw (ex-info "Merge resolution was not acknowledged"
                                (assoc location :type ::resolution-unacknowledged)))))
            (swap! remaining next)
            (recur)))))))

(defn reconcile-merge!
  "Merge a fork, reconciling genuine 3-way field conflicts with a one-shot agent.
   No conflicts → a clean identity-keyed union (`merge!`). Conflicts → the agent
   picks OURS/THEIRS per field; we force past the conflict guard, then override
   the chosen fields in the parent. Returns
   {:ok? true :reconciled N :resolutions [...] :rationale …} or {:ok? false :error}.
   `:expect-state` pins it as in `merge!`."
  [fork & {:keys [expect-state]}]
  (let [conflicts (if (merge-recovery? fork) [] (vec (fork-conflicts fork)))
        ;; a book settling by replay conflicts on CLAIMS (a bank line, an
        ;; invoice both sides booked): no field to pick a side of, and forcing
        ;; would book it twice. A decision about which intents to drop.
        claims (filterv #(= :parent (:with %)) conflicts)]
    (cond
      (seq claims)
      {:ok? false
       :error (str "The fork's book claims what the room claimed meanwhile ("
                   (count claims) " conflict(s)); decide which of the fork's entries to drop — "
                   "they cannot be reconciled field by field")
       :book-conflicts claims}

      (empty? conflicts)
      (merge! fork :expect-state expect-state)

      :else
      (if-let [parent (rreg/lookup (:parent-id fork))]
        (try
          (when expect-state (assert-state! fork expect-state))
          (let [call        llm-call/cheap-llm-call
                resp        (call reconcile-instruction (reconcile-prompt conflicts) {})
                resolutions (parse-resolutions (:text resp) conflicts)
                resolve! (resolution-hook parent resolutions)]
            (merge-review! parent fork (assoc (merge-opts parent fork expect-state) :force? true)
                           (fn []
                             (resolve!)
                             (try (messages/refresh! parent)
                                  (catch Throwable _ nil))))
            {:ok? true :reconciled (count resolutions) :resolutions resolutions
             :parent-slug (:slug parent) :rationale (:text resp)})
          (catch Throwable t (merge-error t)))
        {:ok? false :error "fork has no live parent in the registry"}))))

(defn discard!
  "Discard a fork, writing the Run's final reason only after teardown joins.
   During a `:ctx` discard the Run records `:discard-recovery-required`
   until the layer acknowledges the settlement hook."
  ([fork]
   (discard! fork :review-rejected))
  ([fork reason]
   (try
     (require-settleable! fork :discard)
     (let [parent (rreg/lookup (:parent-id fork))
           run-id (some-> fork :meta deref :run-id)
           record (when (and parent run-id) (run-record-room fork parent))
           complete! (fn []
                       (when record
                         (agent-run/update-durable-settlement! record run-id :discarded reason)))
           opts (when record
                  {:record-room record
                   :claim! #(agent-run/update-durable-settlement!
                             record run-id :recovery-required :discard-recovery-required)
                   :mark-pending! #(agent-run/update-durable-settlement!
                                    record run-id :discarded :discard-recovery-required)
                   :after-discard! complete!})]
       (d/with-settlement-record-use!
         record fork
         (fn []
           (let [{:keys [outcome settlement in-progress?]} (d/discard-outcome fork opts)]
             (cond
               (and (= :lost outcome) (or in-progress? (not= :discarded (:op settlement))))
               {:ok? false
                :error (str "fork " (:id fork) (if in-progress? " is being " " was ") (name (:op settlement)))}

               (or (= :discarded outcome)
                   (and (= :lost outcome) (not in-progress?) (= :discarded (:op settlement))))
               (if (d/settlement-report fork)
                 (let [result (discard-result fork)]
                   (if (:ok? result)
                     (do
                       ;; A completed low-level discard may have no Run projection.
                       ;; Preserve the reason a previous workflow already recorded.
                       (when (and record (not= :discarded (:run/settlement-status (agent-run/run record run-id))))
                         (complete!))
                       {:ok? true})
                     result))
                 (do (complete!) {:ok? true}))

               :else {:ok? false :error "fork has no completed discard acknowledgement"})))))
     (catch Throwable t
       {:ok? false :error (ex-message t) :settlement (d/settlement-report fork)}))))

;; ---------------------------------------------------------------------------
;; Adoption (D1): a retained fork's settlement authority moves to an external
;; durable owner (a simmis Proposal), splits into leaves with caller-chosen
;; keys, and each leaf settles once. Over the layer's `transfer!`,
;; `partition!`, `leaf-id`, `describe` and `recover!`. Nodes are maps:
;;
;;   {:fork/handle      the layer `Fork` (process-local: never persisted)
;;    :fork/descriptor  the pinned plain-data descriptor (`fork-descriptor`)
;;    :fork/room-id :fork/parent-id
;;    :fork/receipt     what `:prepare!` returned (adopt!)
;;    :fork/leaf        a leaf's key
;;    :fork/partitions  [leaf-node …] (a partitioned tree, by leaf key)
;;    :fork/settlement  {:status :committed|:commit-failed :operation op}}
;;
;; Errors are dvergr's (P4): `::not-owner`, `::settled`, `::settling`,
;; `::fork-not-open`, `::open-children`, `::runtime-live`, `::parent-ended`,
;; `::invalid-partition`, `::merge-refused` (`:landed? false`),
;; `::merge-incomplete` (`:landed? true`), `::adoption-failed`.

(defn fork-descriptor
  "The pinned plain-data descriptor of a fork room or an adoption node (keys:
   `dvergr.discourse/settlement-descriptor`)."
  [fork-or-node]
  (if-let [h (:fork/handle fork-or-node)]
    (d/settlement-descriptor h)
    (d/fork-descriptor fork-or-node)))

(defn leaf-id
  "The id leaf `leaf-key` of a partition of fork `fork-id` gets: the same for
   every call, so the owner can name its components before partitioning."
  [fork-id leaf-key]
  (ygg/leaf-id fork-id leaf-key))

(def ^:private layer->dvergr
  {::ygg/not-owner ::not-owner
   ::ygg/settled ::settled
   ::ygg/settling ::settling
   ::ygg/fork-not-open ::fork-not-open
   ::ygg/open-children ::open-children
   ::ygg/children-settling ::settling
   ::ygg/runtime-live ::runtime-live
   ::ygg/parent-ended ::parent-ended
   ::ygg/parent-not-open ::parent-ended
   ::ygg/partitioned ::partitioned
   ::ygg/invalid-partition ::invalid-partition
   ::ygg/overlapping-partition ::invalid-partition
   ::ygg/incomplete-partition ::invalid-partition
   ::ygg/invalid-owner ::invalid-owner
   ::ygg/incomplete ::merge-incomplete})

(defn- adoption-error
  "A dvergr exception for the layer's `e` (P4: callers never match the
   layer's types, renamed at the swap). `extra` is merged into its data."
  [e extra]
  (let [{t :type :as data} (ex-data e)]
    (cond
      (= ::ygg/refused t)
      (let [cause (ex-cause e)]
        (ex-info (str "The settlement was refused: " (or (some-> cause ex-message) (name (:reason data))))
                 (merge {:type ::merge-refused :landed? false :reason (:reason data)} extra) e))
      (contains? layer->dvergr t)
      (ex-info (ex-message e)
               (merge {:type (layer->dvergr t) :landed? (= ::ygg/incomplete t)} (dissoc data :type) extra) e)
      (and t (= (namespace ::d/x) (namespace t))) (if (seq extra) (ex-info (ex-message e) (merge data extra) e) e)
      (and t (= (namespace ::x) (namespace t))) (if (seq extra) (ex-info (ex-message e) (merge data extra) e) e)
      :else (ex-info (str "Adoption failed: " (ex-message e))
                     (merge {:type ::adoption-failed} extra) e))))

(defmacro ^:private translating [extra & body]
  `(try ~@body
        (catch clojure.lang.ExceptionInfo e# (throw (adoption-error e# ~extra)))))

(defn- node-of [h room-id parent-id]
  {:fork/handle h :fork/descriptor (d/settlement-descriptor h)
   :fork/room-id room-id :fork/parent-id parent-id})

(defn adopt!
  "Promote a retained `:ctx` fork into the external durable owner `new-owner`
   (an opaque host value, e.g. `[:world-adoption/id id]`).

   The fork's runtime ends first (it stays registered and reviewable, F11),
   then `(prepare! descriptor)` — the prospective descriptor naming the
   owner — must durably record the owner before authority moves, then the
   layer transfers the settlement record: from now on only `settle-adoption!`
   with this owner settles it, and the room's own merge and discard are
   refused (`:dvergr.discourse/adopted`). `:on-settled` is a standing hook
   `(fn [{:fork/id :status :reason}])` run at every terminal outcome of the
   record and its leaves, whoever settles it — the end of the parent's world
   included (P2). A Run world's durable projection becomes `:adopted`.

   Returns `{:ok? true :fork/handle :fork/descriptor :fork/receipt
   :fork/room-id :fork/parent-id}`, or `{:ok? false :error msg :type t
   :prepared? b :receipt r}`: when `:prepared?` is true the owner was
   recorded but authority did not move — compensation is the caller's (D1)."
  [fork new-owner {:keys [prepare! on-settled]}]
  (let [prepared (volatile! nil)]
    (try
      (require-settleable! fork :adopt)
      (when-not (fn? prepare!)
        (throw (ex-info "Adoption requires a durable prepare! callback"
                        {:type ::durable-prepare-required :fork/id (:id fork)})))
      (when (nil? new-owner)
        (throw (ex-info "The adoption's owner cannot be nil" {:type ::invalid-owner :fork/id (:id fork)})))
      (let [h (or (d/fork-handle fork)
                  (throw (ex-info "Only a :ctx fork can be adopted" {:type ::fork-not-isolated :fork/id (:id fork)})))
            status (d/fork-status fork)]
        (when-not (= :open status)
          (throw (ex-info (str "Fork " (name (:id fork)) " is " (name status) ": it cannot be adopted")
                          {:type ::fork-not-open :fork/id (:id fork) :status status})))
        ;; its own forks settle first (F4), before anything is prepared
        (when-let [children (seq (d/unsettled-forks fork))]
          (throw (ex-info "The fork has unsettled forks: settle them first"
                          {:type ::open-children :fork/id (:id fork) :children (mapv :id children)})))
        ;; the layer transfers a fork whose runtime ended (F3)
        (when-let [stuck (d/close-room! fork)]
          (throw (ex-info "The fork's runtime did not end in time" {:type ::runtime-live :fork/id (:id fork) :open (:open stuck)})))
        (let [receipt (prepare! (assoc (d/settlement-descriptor h) :fork/owner new-owner))]
          (vreset! prepared {:prepared? true :receipt receipt})
          (translating @prepared
                       (ygg/transfer! h new-owner (cond-> {} on-settled (assoc :on-settled on-settled))))
          (let [parent (rreg/lookup (:parent-id fork))
                run-id (some-> fork :meta deref :run-id)
                projection-error (when (and parent run-id)
                                   (try (agent-run/update-durable-settlement!
                                         (run-record-room fork parent) run-id :adopted :governance-transfer)
                                        nil
                                        (catch Throwable error error)))]
            (cond-> (assoc (node-of h (:id fork) (:parent-id fork)) :ok? true :fork/receipt receipt)
              projection-error (assoc :warning "Fork adopted, but the Run settlement projection was not updated"
                                      :projection-error (ex-message projection-error))))))
      (catch Throwable error
        (merge {:ok? false :error (ex-message error) :type (:type (ex-data error))}
               (or @prepared {:prepared? false}))))))

(defn partition-adoption!
  "Split an adopted fork's settlement into leaves: `leaves` is `{leaf-key
   #{sid …}}` with caller-chosen keys, disjoint and exhaustive over its
   systems; leaf `k` gets the id `(leaf-id fork-id k)`, so the owner can
   record its components before this call. Repeating the same split returns
   the same leaves (idempotent; there is no separate commit phase); a
   different one is refused (`::invalid-partition`). `:on-settled` replaces
   the standing hook for the leaves. Returns the tree: the adoption node
   with `:fork/partitions` (leaf nodes, by leaf key)."
  ([adoption leaves] (partition-adoption! adoption leaves {}))
  ([adoption leaves {:keys [on-settled]}]
   (let [h (:fork/handle adoption)
         owner (:fork/owner (d/settlement-descriptor h))
         made (try (ygg/partition! h leaves (cond-> {:owner owner} on-settled (assoc :on-settled on-settled)))
                   (catch clojure.lang.ExceptionInfo e
                     (throw (if (= ::ygg/partitioned (:type (ex-data e)))
                              (ex-info "The adoption is partitioned already, into other leaves"
                                       {:type ::invalid-partition :leaves leaves} e)
                              (adoption-error e {})))))]
     (assoc adoption
            :fork/descriptor (d/settlement-descriptor h)
            :fork/partitions (mapv (fn [[k f]]
                                     (assoc (node-of f (:fork/room-id adoption) (:fork/parent-id adoption))
                                            :fork/leaf k))
                                   (sort-by (comp str key) made))))))

(defn- adoption-room [node]
  (rreg/lookup (:fork/room-id node)))

(defn- settled-node [node h operation]
  (let [{:keys [hook-status status]} (ygg/status h)]
    (assoc node
           :fork/descriptor (d/settlement-descriptor h)
           :fork/settlement {:status (cond (= :incomplete status) :incomplete
                                           (= :failed hook-status) :commit-failed
                                           :else :committed)
                             :operation operation})))

(defonce ^:private settling (java.util.concurrent.ConcurrentHashMap.))

(defn- with-settling
  "Run `f` as the one settlement of record `id` in this process: a second
   one meanwhile is refused at once (`::settling`), before its `prepare!`."
  [id f]
  (when (.putIfAbsent ^java.util.concurrent.ConcurrentHashMap settling id true)
    (throw (ex-info "Another settlement of this record is in progress" {:type ::settling :fork/id id})))
  (try (f) (finally (.remove ^java.util.concurrent.ConcurrentHashMap settling id))))

(defn settle-adoption!
  "Settle one adopted node (a leaf, or an unpartitioned transfer) as its
   owner: `:merge` or `:discard`. `(prepare! descriptor)` runs first — for a
   merge on the stopped record before any store changes (its permission
   check, the owner's durable `settling` row); a throw refuses the
   settlement and the record stays the owner's. The stores merge (grants
   rechecked at the frontier, F8) or are dropped. `(commit! descriptor)` is
   the post-commit hook: when it throws the outcome stands with
   `:fork/settlement {:status :commit-failed}` and `retry-settlement-commit!`
   runs it again (`recover!`). A refusal throws a dvergr error with the
   record back where it was: compensation (retracting the owner's settling
   row) is the caller's catch (D1). Returns the settled node."
  ([node operation] (settle-adoption! node operation {}))
  ([node operation {:keys [prepare! commit!]}]
   (let [h (:fork/handle node)
         {:fork/keys [owner room-id root-id] :as descriptor} (d/settlement-descriptor h)
         root-id (or root-id (:fork/id descriptor))
         room (adoption-room node)
         origin-slug (some-> room :meta deref :origin-slug)
         hook (fn [op payload]
                (when room (d/adoption-settled! room op payload root-id))
                (when commit! (commit! (d/settlement-descriptor h))))]
     (with-settling
       (:fork/id descriptor)
       #(translating {}
                     (case operation
                       :merge
                       (ygg/merge! h {:owner owner
                                      :precheck (fn [_]
                                                  (when prepare! (prepare! descriptor))
                                                  (git/assert-publication-basis! h :head))
                                      :guard (fn [sid _]
                                               (when origin-slug
                                                 (srooms/assert-system-merge-permitted! origin-slug h sid))
                                               (git/assert-publication-basis! h sid :head)
                                               true)
                                      :on-merge (fn [p] (hook :merge p))})
                       :discard
                       (do (when prepare! (prepare! descriptor))
                           (ygg/discard! h {:owner owner :on-discard (fn [p] (hook :discard p))})))))
     (settled-node node h operation))))

(defn retry-settlement-commit!
  "Retry a landed settlement's recorded post-commit callback. Returns the
   node with its settlement status. Repeating a successful retry is safe."
  [node]
  (let [h (:fork/handle node)
        owner (:fork/owner (d/settlement-descriptor h))
        {:keys [status hook-status]} (ygg/status h)]
    (when-not (and (#{:merged :discarded} status) (#{:failed :completed} hook-status))
      (throw (ex-info "Fork has no landed settlement commit to recover"
                      {:type ::not-commit-recoverable :status status})))
    (when (= :failed hook-status)
      (translating {} (ygg/recover! h {:owner owner})))
    (settled-node node h (get-in node [:fork/settlement :operation]))))

(defn- terminal? [h]
  (contains? #{:merged :discarded} (:status (ygg/status h))))

(defn release-adoption!
  "Release a whole adoption once every record of it settled: a settled
   transfer, or a tree whose every leaf settled. The fork room leaves the
   registry and the fork topology. A single leaf of a partition cannot
   release the tree (`::partition-cannot-release`); an unsettled record
   refuses (`::not-settled`). Returns true."
  [tree]
  (let [nodes (or (seq (:fork/partitions tree)) [tree])]
    (when (and (empty? (:fork/partitions tree)) (:fork/root-id (d/settlement-descriptor (:fork/handle tree))))
      (throw (ex-info "A leaf cannot release its partition: release the whole tree"
                      {:type ::partition-cannot-release})))
    (when-let [open (seq (remove (comp terminal? :fork/handle) nodes))]
      (throw (ex-info "Every record of the adoption must be settled before its release"
                      {:type ::not-settled
                       :open (mapv #(:fork/id (d/settlement-descriptor (:fork/handle %))) open)})))
    (when-let [room (adoption-room tree)]
      (d/release-fork-room! room))
    true))
