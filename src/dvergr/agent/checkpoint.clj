(ns dvergr.agent.checkpoint
  "Run checkpoints (port step 7, D10 option B): a dvergr record on the Run row
   that holds it, written at each gap between an LLM Run's model steps.

   The record names the step, the AgentDef the loop runs, the task, the
   limits its hire set (`:limits`, which bound the loop and so bind its
   successors too), the captured conversation (`dvergr.agent.conversation-capture`) and one exact
   base per store. Its id is the content hash of the record without the id.
   `:checkpoint/run` is the Run that produced it and never changes; the row
   that holds it changes only through a resume's claim, so a holder's record
   was produced by the holder or by one of its `:run/resumes` ancestors
   (the producer contract the store's loader checks).

   The record is plain EDN on the row (`:run/checkpoint`); its conversation
   bytes are the GC-tracked artifact under `:run/conversation-ref`, and the
   large texts that envelope references (v2) are rooted by the same row under
   `:run/conversation-text-refs`.

   `write!` is the turn gap's host work: pins first (a durable branch at each
   writable base's commit, `pin!`), then the guarded record transaction, then
   the superseded record's pins are deleted. A failed write costs
   resumability, never progress. `preflight!` checks, before a resume claims
   a record, that its bases still load."
  (:require [clojure.edn :as edn]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [datahike.api :as dh]
            [datahike.versioning :as dv]
            [dvergr.agent.conversation-capture :as capture]
            [dvergr.portable :as portable]
            [dvergr.room.evidence :as evidence]
            [dvergr.room.store :as store]
            [dvergr.runtime.byte-pool :as byte-pool]
            [dvergr.runtime.host :as host]
            [dvergr.substrate.geschichte :as gs]
            [dvergr.substrate.systems :as systems]
            [dvergr.system.db :as sdb]
            [dvergr.system.forks :as forks]
            [geschichte.workspace :as gworkspace]
            [hasch.core :as hasch]
            [org.replikativ.spindel.yggdrasil :as ygg]
            [replikativ.logging :as log]
            [yggdrasil.adapters.git :as git-adapter]
            [yggdrasil.protocols :as yp]
            [dvergr.room.registry :as rreg]
            [dvergr.substrate.load :as load]))

(def version 4)

(def record-keys
  #{:checkpoint/version :checkpoint/run :checkpoint/control-room :checkpoint/step
    :checkpoint/agent :checkpoint/task :checkpoint/limits :checkpoint/conversation
    :checkpoint/bases :checkpoint/id})

(defn- invalid! [message data]
  (throw (ex-info message (assoc data :type ::invalid-checkpoint))))

(defn record-id
  "The checkpoint id of `record`: the content hash of the record without it."
  [record]
  (hasch/uuid (dissoc record :checkpoint/id)))

(defn base?
  "A base in the layer's form: `{:snapshot id}` (a Datahike physical commit, a
   Git head, a Geschichte logical commit the fork recorded) or
   `{:checkpoint origin}` (a Geschichte workspace origin)."
  [b]
  (and (map? b) (= 1 (count b))
       (if (contains? b :checkpoint)
         (yp/checkpoint-origin? (:checkpoint b))
         (let [s (:snapshot b)] (and (string? s) (seq s))))))

(defn validate!
  "Return `record` when it is a well-formed checkpoint record whose id
   hashes; else throw `::invalid-checkpoint`."
  [record]
  (let [v (:checkpoint/version record)
        required (case v
                   1 record-keys
                   2 (conj record-keys :checkpoint/outputs-nudged?)
                   3 (conj record-keys :checkpoint/outputs-nudged? :checkpoint/delegation-policy)
                   4 (conj record-keys :checkpoint/outputs-nudged? :checkpoint/delegation-policy
                           :checkpoint/authority)
                   (invalid! "Unsupported checkpoint version" {:version v}))]
    (when-not (and (map? record) (= required (set (keys record))))
      (invalid! "Checkpoint record keys" {:keys (when (map? record) (set (keys record)))}))
    (when (and (#{3 4} v)
               (not (or (and (= v 4) (nil? (:checkpoint/delegation-policy record)))
                        (and (map? (:checkpoint/delegation-policy record))
                             (portable/data-value? (:checkpoint/delegation-policy record))))))
      (invalid! "Invalid delegation policy" {}))
    (when (= v 4)
      (let [{:keys [capability-refs deadline-at] :as authority} (:checkpoint/authority record)]
        (when-not (and (map? authority) (seq authority)
                       (every? #{:capability-refs :deadline-at} (keys authority))
                       (or (not (contains? authority :capability-refs))
                           (and (map? capability-refs) (portable/data-value? capability-refs)))
                       (or (not (contains? authority :deadline-at)) (integer? deadline-at)))
          (invalid! "Invalid checkpoint authority" {}))))
    (when (or (and (= v 2) (not (true? (:checkpoint/outputs-nudged? record))))
              (and (#{3 4} v) (not (boolean? (:checkpoint/outputs-nudged? record)))))
      (invalid! "Invalid output reminder state" {})))
  (let [{:checkpoint/keys [run control-room step agent task limits conversation bases id]} record]
    (when-not (and (uuid? run) (keyword? control-room) (uuid? id))
      (invalid! "Checkpoint identity" {}))
    (when-not (and (integer? step) (not (neg? step)))
      (invalid! "Checkpoint step must be a non-negative integer" {:step step}))
    (when-not (and (map? agent) (portable/data-value? agent))
      (invalid! "Checkpoint AgentDef must be plain data" {}))
    (when-not (portable/data-value? task)
      (invalid! "Checkpoint task must be plain data" {}))
    (when-not (and (map? limits) (portable/data-value? limits))
      (invalid! "Checkpoint limits must be a plain map" {}))
    (try (capture/validate-manifest! conversation)
         (catch Throwable t (invalid! "Checkpoint conversation manifest" {:error (ex-message t)})))
    (when-not (and (map? bases) (every? (fn [[sid b]] (and (string? sid) (base? b))) bases))
      (invalid! "Checkpoint bases" {:bases bases}))
    (when-not (= id (record-id record))
      (invalid! "Checkpoint id does not hash" {:id id})))
  record)

(defn make-record
  "A validated checkpoint record of the gap after model step `step` (0-based)
   of Run `run`, recorded by `control-room`. `authority` bounds a successor
   (`dvergr.agent.program/resume!`): `:capability-refs`, the refs of the
   Run's host capability scope (`dvergr.agent.evaluators/offered`; absent
   when the Run had none), and `:deadline-at`, its deadline in epoch ms."
  [{:keys [run control-room step agent task limits conversation bases outputs-nudged? delegation-policy
           authority]}]
  (let [record {:checkpoint/version 1
                :checkpoint/run run
                :checkpoint/control-room control-room
                :checkpoint/step step
                :checkpoint/agent agent
                :checkpoint/task task
                :checkpoint/limits (or limits {})
                :checkpoint/conversation conversation
                :checkpoint/bases bases}
        ;; Preserve existing encodings for unrestricted runs. Older
        ;; readers must refuse a delegated resume they cannot constrain.
        record (cond
                 (seq authority) (assoc record :checkpoint/version 4
                                        :checkpoint/authority authority
                                        :checkpoint/delegation-policy delegation-policy
                                        :checkpoint/outputs-nudged? (boolean outputs-nudged?))
                 delegation-policy (assoc record :checkpoint/version 3
                                          :checkpoint/delegation-policy delegation-policy
                                          :checkpoint/outputs-nudged? (boolean outputs-nudged?))
                 outputs-nudged? (assoc record :checkpoint/version 2 :checkpoint/outputs-nudged? true)
                 :else record)
        record (assoc record :checkpoint/id (record-id record))]
    (validate! record)
    (when-not (= record (edn/read-string (portable/canonical-edn record)))
      (invalid! "Checkpoint record does not round-trip through EDN" {}))
    record))

(defn encode
  "The durable form of `record` (`:run/checkpoint`): canonical EDN, the same
   whatever printer vars the calling thread binds."
  [record]
  (portable/canonical-edn record))

(defn decode
  "The record of durable `:run/checkpoint` string `s`, or nil."
  [s]
  (when s (edn/read-string s)))

(defn run-record
  "The checkpoint record durable `run` holds, or nil."
  [run]
  (decode (:run/checkpoint run)))

;; ---------------------------------------------------------------------------
;; Exact bases (§2.3)

(defn- git
  "Run git in `dir`: `{:exit :out :err}`."
  [dir & args]
  (apply shell/sh "git" "-C" (str dir) args))

(defn git-clean?
  "Whether the Git worktree `dir` is clean as §2.3 states it, all three:
   porcelain (untracked files listed one by one, submodules never ignored,
   also where `submodule.<n>.ignore=all` is configured) is empty; no index
   entry is marked assume-unchanged (a lowercase `ls-files -v` tag, e.g. `h`)
   or skip-worktree (`S`), whose edits porcelain does not report; and no
   submodule is off its gitlink (`+`), uninitialized (`-`) or in conflict
   (`U`). Ignored files are outside the contract. A failing git command is
   not clean."
  [dir]
  (let [status (git dir "status" "--porcelain=v1" "--untracked-files=all" "--ignore-submodules=none")
        files (git dir "ls-files" "-v")
        subs (git dir "submodule" "status")]
    (and (every? (comp zero? :exit) [status files subs])
         (str/blank? (:out status))
         (not-any? (fn [line]
                     (let [tag (first line)]
                       (or (= \S tag) (Character/isLowerCase (char tag)))))
                   (remove str/blank? (str/split-lines (:out files))))
         (not-any? #(contains? #{\+ \- \U} (first %))
                   (remove str/blank? (str/split-lines (:out subs)))))))

(defn- git-worktree
  "The worktree of Git system handle `h` (its current branch's)."
  [h]
  (#'git-adapter/current-wt (:repo-path h) (:worktrees-dir h) (:current-branch h)))

(defn- commit-graph?
  "Whether the Datahike store of handle `h` keeps its commit graph (a commit
   loads by id: what a pin and a historical overlay need). Default true."
  [h]
  (not (false? (get-in @(:conn h) [:config :commit-graph?]))))

(defn geschichte-origin
  "The exact repository database origin of Geschichte handle `h`."
  [h]
  (systems/geschichte-origin h))

(defn- branched-base
  "`{:base b}` of system handle `h`, which the Run world branched, or
   `{:inexact reason}`."
  [h]
  (case (yp/system-type h)
    :datahike (if (commit-graph? h)
                {:base {:snapshot (str (yp/snapshot-id h))}}
                {:inexact :commit-graph-disabled})
    ;; never the logical commit `snapshot-id` names: it leaves out the
    ;; worktree and the index
    :geschichte (let [origin (try (geschichte-origin h) (catch Throwable _ nil))]
                  (if (yp/checkpoint-origin? origin)
                    {:base {:checkpoint origin}}
                    {:inexact :no-origin}))
    :git (let [head (yp/snapshot-id h)]
           (if (and (string? head) (seq head) (git-clean? (git-worktree h)))
             {:base {:snapshot head}}
             {:inexact :git-unclean}))
    {:inexact :unsupported-system}))

(defn exact-bases
  "The bases of Run work world `w` at a turn gap, as host work:
   `{:bases {sid base}}`, plus `:inexact {sid reason}` when a system has no
   exact base now (that gap is then not checkpointed). A system the Run world
   branched (`systems/held`) is read from its handle; one it did not branch
   keeps the base the layer recorded at the fork (`ygg/snapshot-ids`). A
   system registered in the Run world itself has no base (its parent does
   not hold it) and is left out. `durable` (sid → the durable Room's handle,
   or nil) checks a Datahike system's commit graph where the Run world holds
   no handle."
  [w durable]
  (host/refuse-in-body! "checkpoint/exact-bases" {})
  (let [parent (systems/parent-world w)
        held (systems/held w)]
    (reduce-kv
     (fn [acc sid token]
       (cond
         (and parent (not (systems/has? parent sid))) acc
         (contains? held sid)
         (let [{:keys [base inexact]} (branched-base (get held sid))]
           (if base (assoc-in acc [:bases sid] base) (assoc-in acc [:inexact sid] inexact)))
         (nil? token) (assoc-in acc [:inexact sid] :no-base)
         :else
         (let [h (durable sid)]
           (if (and h (= :datahike (yp/system-type h)) (not (commit-graph? h)))
             (assoc-in acc [:inexact sid] :commit-graph-disabled)
             (assoc-in acc [:bases sid] (if (map? token) {:checkpoint token} {:snapshot (str token)}))))))
     {:bases {}}
     (ygg/snapshot-ids w))))

;; ---------------------------------------------------------------------------
;; Pins (§4.3)

(def pin-prefix
  "The name prefix of every pin branch (`dvergr.system.rooms`'s boot cleanup
   keeps branches named so)."
  "dvergr-checkpoint.")

(defn pin-branch?
  "Whether `branch` (a Datahike or Geschichte workspace branch key) is a pin.
   On `name`: a Geschichte branch key is namespaced."
  [branch]
  (str/starts-with? (name branch) pin-prefix))

(defn pin-name
  "The pin name of `record`'s bases: control Room, producer, checkpoint id."
  [record]
  (str pin-prefix (name (:checkpoint/control-room record)) "."
       (:checkpoint/run record) "." (:checkpoint/id record)))

(defn git-pin-ref [pin] (str "refs/dvergr-checkpoint/" pin))

(defn- error-types [t]
  (loop [t t acc []] (if t (recur (ex-cause t) (conj acc (:type (ex-data t)))) acc)))

(defn- already-exists? [t] (boolean (some #{:branch-already-exists} (error-types t))))

(defn- branch-head
  "The commit Datahike branch `branch` of `store` names, or nil."
  [store branch]
  (some-> (dv/branch-as-db store branch) dh/commit-id))

(defn- conflict! [pin head wanted]
  (throw (ex-info "A pin of that name names another commit"
                  {:type ::pin-conflict :pin pin :head head :wanted wanted})))

(defn- pin-datahike! [h pin s]
  (let [branch (keyword pin)
        commit (or (parse-uuid s)
                   (throw (ex-info "A Datahike base names no commit uuid" {:type ::unpinnable :base s})))]
    (try (yp/branch! h branch commit) :created
         (catch Throwable t
           (if (already-exists? t)
             (let [head (branch-head (:store @(:conn h)) branch)]
               (if (= head commit) :confirmed (conflict! pin head commit)))
             (throw t))))))

(defn- pin-geschichte! [h pin origin]
  (let [conn (gs/gy-connection h)
        db (gworkspace/resolve-checkpoint conn origin)]
    (try (gworkspace/fork-at-checkpoint! conn pin origin db) :created
         (catch Throwable t
           (if (already-exists? t)
             (let [head (branch-head (:store @conn) (gworkspace/branch-key pin))]
               (if (= head (:commit origin)) :confirmed (conflict! pin head (:commit origin))))
             (throw t))))))

(defn- pin-git! [h pin commit]
  (let [dir (:repo-path h)
        ref (git-pin-ref pin)
        ;; create-only: the old value is the zero object id
        created (git dir "update-ref" ref commit (apply str (repeat (count commit) "0")))]
    (if (zero? (:exit created))
      :created
      (let [head (str/trim (:out (git dir "rev-parse" "--verify" "--quiet" ref)))]
        (cond (= head commit) :confirmed
              (seq head) (conflict! pin head commit)
              :else (throw (ex-info "A Git pin was not created"
                                    {:type ::pin-failed :pin pin :error (:err created)})))))))

(defn pin!
  "Pin `base` as branch `pin` of the durable store handle `h`: Datahike, a
   branch at the commit uuid; a Geschichte origin, a workspace branch of the
   repository database at it; Git, the ref `refs/dvergr-checkpoint/<pin>`.
   Idempotent by comparing heads: an existing pin at the wanted commit is
   `:confirmed`, at another one `::pin-conflict` (the pin unchanged); else
   `:created`. A Geschichte logical commit (`{:snapshot}` of a workspace the
   Run world did not branch) is repository data, kept with the repository:
   `:unpinned`."
  [h base pin]
  (host/refuse-in-body! "checkpoint/pin!" {})
  (case [(yp/system-type h) (if (contains? base :checkpoint) :checkpoint :snapshot)]
    [:datahike :snapshot] (pin-datahike! h pin (:snapshot base))
    [:geschichte :checkpoint] (pin-geschichte! h pin (:checkpoint base))
    [:geschichte :snapshot] :unpinned
    [:git :snapshot] (pin-git! h pin (:snapshot base))
    (throw (ex-info "No pin for this system and base" {:type ::unpinnable :pin pin
                                                       :system-type (yp/system-type h)}))))

(defn- delete-pin!
  "Delete pin `pin` from the durable store handle `h` if it is there.
   Returns whether one was deleted."
  [h pin]
  (case (yp/system-type h)
    :datahike (let [branch (keyword pin)]
                (boolean (when (contains? (set (yp/branches h)) branch)
                           (yp/delete-branch! h branch)
                           true)))
    :geschichte (let [conn (gs/gy-connection h)]
                  (boolean (when (contains? (set (gworkspace/list conn)) (gworkspace/branch-key pin))
                             (gworkspace/remove! conn pin)
                             true)))
    :git (zero? (:exit (git (:repo-path h) "update-ref" "-d" (git-pin-ref pin))))
    false))

(defn unpin!
  "Delete pin `pin` of `base` from the durable store handle `h`, if it is
   there. Returns whether one was deleted."
  [h base pin]
  (host/refuse-in-body! "checkpoint/unpin!" {})
  (if (and (= :geschichte (yp/system-type h)) (contains? base :snapshot))
    false
    (delete-pin! h pin)))

(defn- listed-pins
  "The pin names durable store handle `h` lists."
  [h]
  (case (yp/system-type h)
    :datahike (keep #(when (pin-branch? %) (name %)) (yp/branches h))
    :geschichte (keep #(when (pin-branch? %) (name %)) (gworkspace/list (gs/gy-connection h)))
    :git (let [{:keys [exit out]} (git (:repo-path h) "for-each-ref" "--format=%(refname)"
                                       "refs/dvergr-checkpoint/")]
           (when (zero? exit)
             (keep #(when-let [ref (not-empty (str/trim %))]
                      (subs ref (count "refs/dvergr-checkpoint/")))
                   (str/split-lines out))))
    nil))

(defn parse-pin
  "`{:room control-room :producer run-id :id checkpoint-id}` of pin name
   `pin` (`pin-name`), or nil when it is not one."
  [pin]
  (when (str/starts-with? pin pin-prefix)
    (let [parts (str/split (subs pin (count pin-prefix)) #"\.")
          n (count parts)]
      (when (>= n 3)
        (let [producer (parse-uuid (nth parts (- n 2)))
              id (parse-uuid (nth parts (- n 1)))
              room (str/join "." (subvec parts 0 (- n 2)))]
          (when (and producer id (seq room))
            {:room (keyword room) :producer producer :id id}))))))

(defn embedded-store
  "Opt a host-owned control room into checkpointing against its own root.
   Only systems explicitly registered with ::durable? true may hold pins.
   The host owns stable store identities, exclusive room ownership, and
   sweeping. Never consult the daemon registry by a coincidentally equal slug."
  [store]
  (assoc store ::embedded true))

(defn- embedded-stores [room]
  (let [world (:ctx room)
        metadata (systems/metas world)]
    (into {} (filter (fn [[sid _]] (true? (::durable? (get metadata sid)))))
          (systems/held world))))

(defn- durable-room
  "The embedded root handles or daemon identity that owns the checkpoint."
  [control-room]
  (if (::embedded (:store control-room))
    {:stores (embedded-stores control-room)}
    (let [slug (or (some-> control-room :meta deref :origin-slug) (:slug control-room)
                   (store/room-id->slug (:id control-room)))]
      {:slug slug :room-id (some-> (sdb/room-by-slug slug) :room/id)})))

(defn- durable-handle [{:keys [slug stores]} sid]
  (if stores (get stores sid) (first (forks/room-system slug sid))))

(defn- pin-targets
  "`[[sid base handle] …]` of `bases` to pin: those of systems the durable
   Room may write (`system-write-check`); a base of another Room's store is
   recorded, not pinned. A writable system without a durable handle refuses."
  [{:keys [room-id stores] :as durable} bases]
  (let [writable? (if stores (constantly true)
                      ((load/resolve! 'dvergr.system.rooms/system-write-check) room-id false))]
    (into []
          (keep (fn [[sid base]]
                  (when (writable? sid)
                    (let [h (durable-handle durable sid)]
                      (when-not h
                        (throw (ex-info "A writable base has no durable store to pin it on"
                                        {:type ::no-durable-store :sid sid})))
                      [sid base h]))))
          (sort-by key bases))))

(defn pin-bases!
  "Pin every writable base of `record` (§2.5 row 4). Returns `{sid result}`."
  [durable record]
  (host/refuse-in-body! "checkpoint/pin-bases!" {})
  (let [pin (pin-name record)]
    (into {} (map (fn [[sid base h]] [sid (pin! h base pin)]))
          (pin-targets durable (:checkpoint/bases record)))))

(defn unpin-bases!
  "Delete the pins of `record` (§2.5 row 6). A pin whose deletion fails stays
   for the sweep. Returns `{sid deleted?}`."
  [durable record]
  (host/refuse-in-body! "checkpoint/unpin-bases!" {})
  (let [pin (pin-name record)]
    (into {}
          (map (fn [[sid base h]]
                 [sid (try (boolean (unpin! h base pin))
                           (catch Throwable t
                             (log/warn ::pin-not-deleted "A superseded checkpoint pin was not deleted; the sweep removes it" {:pin pin :sid sid :error (ex-message t)})
                             false))]))
          (try (pin-targets durable (:checkpoint/bases record))
               (catch Throwable t
                 (log/warn ::pin-not-deleted "Superseded checkpoint pins were not deleted; the sweep removes them" {:pin pin :error (ex-message t)})
                 [])))))

;; ---------------------------------------------------------------------------
;; The pin sweep and expiry (§4.4)

(defn room-inventory
  "Every checkpoint id the rows of open Room `room-id` hold, read from one
   database value of its store (`-checkpoint-inventory`), or nil when the
   Room is not open, keeps no checkpoints, or the read fails: such a Room
   has no inventory, and the sweep keeps all its pins."
  [room-id]
  (host/refuse-in-body! "checkpoint/room-inventory" {})
  (let [room (rreg/lookup room-id)
        st (:store room)]
    (when (and st (satisfies? store/PRunCheckpointStore st))
      (try (store/-checkpoint-inventory st (store/conversation-id room))
           (catch Throwable t
             (log/warn ::inventory-failed "A Room's checkpoint inventory could not be read; its pins are kept" {:room room-id :error (ex-message t)})
             nil)))))

(defn- durable-rooms
  "`[room-id world]` of every hydrated durable Room."
  []
  (let [room-ctx-for (load/resolve! 'dvergr.system.rooms/room-ctx-for)]
    (keep (fn [{:room/keys [id slug]}]
            (when-let [w (try (room-ctx-for id) (catch Throwable _ nil))]
              {:id id :room (store/slug->room-id slug) :world w}))
          (sdb/all-rooms))))

(defn- release-expired!
  "Release every checkpoint a `:failed` or `:cancelled` row of open Room
   `room-id` holds whose Run ended before `before` (§2.6). A release a
   concurrent claim won is refused and logged. Returns the released ids."
  [room-id before]
  (let [room (rreg/lookup room-id)]
    (into []
          (keep (fn [[id {:keys [run status ended-at]}]]
                  (when (and (#{:failed :cancelled} status) ended-at (.before ^java.util.Date ended-at before))
                    (try (store/-release-run-checkpoint! (:store room) (store/conversation-id room) run id)
                         id
                         (catch Throwable t
                           (log/info ::release-refused "An expired checkpoint was not released (it moved or changed)" {:room room-id :run/id run :checkpoint/id id :error (ex-message t)})
                           nil)))))
          (:held (room-inventory room-id)))))

(defn- list-pins
  "Every pin the durable Rooms' stores list (`[{:pin :handle :sid} …]`, once
   per store), parsed. Only stores a Room may write carry pins; a store that
   cannot be listed is skipped."
  [rooms]
  (let [write-check (load/resolve! 'dvergr.system.rooms/system-write-check)]
    (->> rooms
         (mapcat (fn [{:keys [id world]}]
                   (let [writable? (try (write-check id false) (catch Throwable _ (constantly false)))]
                     (for [[sid h] (try (systems/registered world) (catch Throwable _ nil))
                           :when (writable? sid)
                           pin (try (listed-pins h)
                                    (catch Throwable t
                                      (log/warn ::pins-not-listed "A store's pins could not be listed; it is skipped" {:sid sid :error (ex-message t)})
                                      nil))
                           :let [parsed (parse-pin pin)]
                           :when parsed]
                       (assoc parsed :pin pin :sid sid :handle h :store (yp/system-id h))))))
         (reduce (fn [acc p] (assoc acc [(:store p) (:pin p)] p)) {})
         vals)))

(defn- sweep-listed! [listed inventory]
  (let [live (set (map :run/id ((load/resolve! 'dvergr.agent.run/active-runs))))
        inventories (into {} (keep (fn [room] (some->> (inventory room) (vector room))))
                          (distinct (map :room listed)))
        deleted (into []
                      (keep (fn [{:keys [room producer id handle pin sid]}]
                              (when-let [{:keys [held]} (get inventories room)]
                                (when-not (or (contains? held id) (contains? live producer))
                                  (try (when (delete-pin! handle pin) {:sid sid :pin pin})
                                       (catch Throwable t
                                         (log/warn ::pin-not-deleted "An unneeded checkpoint pin was not deleted; the next sweep tries again" {:pin pin :sid sid :error (ex-message t)})
                                         nil))))))
                      listed)]
    {:listed (count listed) :live live
     :inventories (update-vals inventories :basis-t) :deleted deleted}))

(defn sweep-embedded!
  "Sweep only this embedded room’s pins, even when stores are shared.
   List before reading active Runs and the room inventory, as in sweep-pins!."
  [room]
  (host/refuse-in-body! "checkpoint/sweep-embedded!" {})
  (when-not (::embedded (:store room))
    (throw (ex-info "Expected embedded room" {:type ::not-embedded})))
  (let [listed (vec (for [[sid handle] (embedded-stores room)
                          pin (listed-pins handle)
                          :let [parsed (parse-pin pin)]
                          :when (= (:id room) (:room parsed))]
                      (assoc parsed :pin pin :sid sid :handle handle)))]
    (sweep-listed! listed (fn [_] (store/-checkpoint-inventory (:store room) (store/conversation-id room))))))

(defn sweep-pins!
  "Delete the pins no checkpoint needs any more (§4.4), as host work: at
   boot after the fork-row cleanup, and at the start of a storage-GC sweep
   before anything is collected. In order:
   1. with `:release-before` (a Date: the GC's retention), release the
      checkpoints of `:failed`/`:cancelled` Runs that ended before it;
   2. list the pins of every durable Room's writable stores;
   3. snapshot the live Runs;
   4. read, per control Room a listed pin names, its inventory from one
      database value (`room-inventory`; none for a Room that is not open or
      whose read fails);
   5. delete a listed pin only when its control Room has an inventory that
      does not hold its checkpoint id and its producer was not live.
   A pin listed at 2 was made by a producer admitted before 2; a record it
   committed before 4's database value is in that inventory on whichever row
   holds it (a claim moves it within one transaction), one committed after
   was made by a producer live at 3. So no needed pin is deleted.
   Returns `{:released [id …] :listed n :live #{run-id …} :inventories {room
   basis-t} :deleted [{:sid :pin} …]}`."
  ([] (sweep-pins! {}))
  ([{:keys [release-before]}]
   (host/refuse-in-body! "checkpoint/sweep-pins!" {})
   (let [rooms (durable-rooms)
         released (if release-before (vec (mapcat #(release-expired! (:room %) release-before) rooms)) [])
         listed (list-pins rooms)]
     (assoc (sweep-listed! listed room-inventory) :released released))))

;; ---------------------------------------------------------------------------
;; The resume preflight (§3.2 step 4b)

(defn- base-available?
  "Whether `base` loads on the durable store handle `h` now, read-only: a
   Datahike commit by its id; a Geschichte origin by the adapter's own
   preflight; a Git head as a commit object. A Geschichte logical commit (an
   unbranched workspace) is repository data, kept with the repository."
  [h base]
  (case [(yp/system-type h) (if (contains? base :checkpoint) :checkpoint :snapshot)]
    [:datahike :snapshot] (some? (some->> (parse-uuid (:snapshot base))
                                          (dv/commit-as-db (:store @(:conn h)))))
    [:geschichte :checkpoint] (do (yp/validate-checkpoint-origin! h (:checkpoint base) {:sync? true})
                                  true)
    [:geschichte :snapshot] true
    [:git :snapshot] (zero? (:exit (git (:repo-path h) "cat-file" "-e" (str (:snapshot base) "^{commit}"))))
    false))

(defn preflight!
  "Check, read-only and before a resume writes anything, that `record`'s
   bases can still be used (§3.2 step 4b): neither the layer's fork nor
   `world/open!` loads a base, so an unavailable one would otherwise fail
   the successor only at its first use, after the claim. Each base's system
   must still be held by `world-parent`, the successor's world parent
   (`::checkpoint-systems-changed`), and the base must load on the durable
   Room's registered handle of it, where its pin lives
   (`::checkpoint-unavailable`). Returns nil."
  [control-room world-parent record]
  (host/refuse-in-body! "checkpoint/preflight!" {})
  (let [durable (delay (durable-room control-room))]
    (doseq [[sid base] (sort-by key (:checkpoint/bases record))]
      (when-not (systems/has? (:ctx world-parent) sid)
        (throw (ex-info "A system the checkpoint names is no longer in the world it resumes in"
                        {:type ::checkpoint-systems-changed :sid sid
                         :checkpoint/id (:checkpoint/id record)})))
      (let [unavailable #(ex-info "A checkpoint base is no longer available"
                                  {:type ::checkpoint-unavailable :sid sid :base base
                                   :checkpoint/id (:checkpoint/id record)}
                                  %)
            h (durable-handle @durable sid)]
        (when-not (try (and h (base-available? h base))
                       (catch Throwable t (throw (unavailable t))))
          (throw (unavailable nil)))))))

;; ---------------------------------------------------------------------------
;; The write at a turn gap (§2.5)

(defn write!
  "Checkpoint the gap after model step `step` of running LLM Run `run-id`, as
   host work of its task (§2.5): unless its family holds a child
   (`family-quiescent?`, a thunk), reserve the capture's bytes from the host
   pool (`dvergr.runtime.byte-pool`; none left skips the gap), capture the
   conversation (`messages`, `tools`; `text-cache` is the Run's
   `capture/text-cache`), read the exact bases of its work world `work-world`
   (an inexact system skips the gap), build the record, read the row's
   current one, pin every writable base, write the record over the current
   one (the store's guarded transaction), and after its committed
   acknowledgement delete the superseded record's pins. A conversation over
   the capture's bounds skips the gap and the row keeps its previous record.
   Returns `{:status :written :record r}` or `{:status :skipped :reason k}`;
   throws when a pin or the write fails (the caller logs it: the Run goes on)."
  [{:keys [control-room work-world run-id step agent task limits messages tools family-quiescent?
           text-cache outputs-nudged? delegation-policy authority]}]
  (host/refuse-in-body! "checkpoint/write!" {})
  (let [room-store (evidence/store-of control-room)]
    (cond
      (not (satisfies? store/PRunCheckpointStore room-store))
      {:status :skipped :reason :unsupported-store}

      (not (family-quiescent?))
      {:status :skipped :reason :family-holds-a-child}

      :else
      (if-let [reservation (byte-pool/try-reserve! (capture/encode-budget messages))]
        (try
          (if-let [prepared (try (capture/prepare messages tools {:cache text-cache})
                                 (catch clojure.lang.ExceptionInfo e
                                   (when-not (capture/too-large? e) (throw e))))]
            (let [durable (delay (durable-room control-room))
                  durable-handle (fn [sid] (durable-handle @durable sid))
                  {:keys [bases inexact]} (exact-bases work-world durable-handle)]
              (if (seq inexact)
                {:status :skipped :reason :inexact :systems inexact}
                (let [record (make-record {:run run-id :control-room (:id control-room) :step step
                                           :agent agent :task task :limits limits :outputs-nudged? outputs-nudged?
                                           :delegation-policy delegation-policy :authority authority
                                           :conversation (capture/manifest prepared) :bases bases})
                      room-id (evidence/conversation-id control-room)
                      current (run-record (store/-load-run room-store room-id run-id))]
                  (when (seq bases) (pin-bases! @durable record))
                  (store/-record-run-checkpoint! room-store room-id run-id (:checkpoint/id current)
                                                 record prepared)
                  ;; committed: the superseded record was on this row only
                  (when (and current (seq (:checkpoint/bases current)))
                    (unpin-bases! @durable current))
                  {:status :written :record record})))
            {:status :skipped :reason :too-large})
          (finally (byte-pool/release! reservation)))
        {:status :skipped :reason :memory-budget}))))
