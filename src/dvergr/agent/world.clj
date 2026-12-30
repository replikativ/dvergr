(ns dvergr.agent.world
  "Fork-backed work plane for one durable Run.

   A RunWorld is a `:ctx` fork room of its parent (no participants): the Run's
   work is a task in that fork room's runtime (`dvergr.agent.program`), the
   parent Room stays the control plane. Settlement is deliberately a second
   axis from execution, decided after the Run's task joined: a completed
   program may be merged, retained for review, or discarded without
   rewriting its execution outcome."
  (:require [clojure.string :as str]
            [dvergr.agent.workspace :as workspace]
            [dvergr.discourse :as d]
            [dvergr.resource :as resource]
            [dvergr.rooms.forks :as forks]
            [dvergr.substrate.systems :as systems]
            [kontor.resource :as kontor]
            [org.replikativ.spindel.core :as spindel]
            [replikativ.logging :as log]))

(def settlement-policies #{:automatic :review :discard :deferred})

(defrecord RunWorld [id parent work policy])

(defn open!
  "Open an isolated work plane for `run-id`, a fork of `parent`. The returned
   world is visible in the Room registry while open, so an explicitly reviewed
   world remains inspectable after its executor has quiesced. `record-room`
   (default `parent`) is the Room that keeps the Run. `:workspace` (a
   reservation, `dvergr.agent.workspace/reserve!`): `parent` is the
   workspace's fork and the Run world copies the actor's session from it."
  ([parent run-id policy] (open! parent run-id policy parent))
  ([parent run-id policy record-room] (open! parent run-id policy record-room nil))
  ([parent run-id policy record-room {:keys [bases review-basis continuation retain-construction! world-finish commit-for-review?] ws :workspace}]
   (when-not (contains? settlement-policies policy)
     (throw (ex-info "Unknown Run settlement policy"
                     {:type ::invalid-settlement-policy
                      :policy policy
                      :allowed settlement-policies})))
   (forks/checkpoint-run-world! parent)
   (let [fork! (if retain-construction!
                 #(d/fork-room-owned! %1 %2 retain-construction!) d/fork-room)
         ;; A Run world is an internal transaction, not a child
         ;; conversation: nested agents enter only through explicit
         ;; hire/tool effects, so no participant is cloned. Its stores start
         ;; at the host's selected `bases` when given, in the layer's form
         ;; (`{sid {:snapshot id}}`, `{sid {:checkpoint origin}}`). A resumed
         ;; Run keeps its original parent versions as the merge guards.
         ;; An SCI boundary with no ancestor entries from birth (port step
         ;; 6d slice 1, Q-6c-1): the Run gets an interpreter of its own; in
         ;; a workspace, a copy of the actor's session and nothing else
         work (fork! parent (cond-> {:isolation :ctx :clone-participants? false
                                     :plan (if (:expected ws) {:copy #{(:key ws)}} :empty)
                                     :birth {:dvergr/run-id run-id}}
                              world-finish (assoc :dvergr/run-world-finish world-finish)
                              (seq bases) (assoc :fork-opts {:bases bases :review-basis review-basis})
                              continuation (assoc :fork-opts {:continuation continuation})))]
     ;; the world knows its Run: a resource authority spends from its wallet
     (resource/register-ledger-room! record-room)
     ;; A Run owns its payer; never inherit a funded ancestor world's wallet
     ;; (B1, port step 5c-2: keyed by the fork room and world-id)
     (spindel/swap-world! (:ctx work) assoc
                          :dvergr/run-id run-id
                          :dvergr/wallet {:kind :run :fork-id (:id (d/fork-handle work))
                                          :world-id (spindel/world-id (:ctx work))
                                          :run-id run-id :wallet (resource/run-wallet-id run-id)
                                          :account (kontor/account-ref (resource/run-wallet-id run-id))
                                          :room-id (:id record-room)})
     (swap! (:meta work) assoc
            :run-world? true
            :run-id run-id
           ;; Where the Run is recorded, which settlement updates: the
           ;; parent, or the control room of a Run whose world forks another.
            :record-room-id (:id record-room)
            :settlement-policy policy)
     (cond-> (->RunWorld (:id work) parent work policy)
       commit-for-review? (assoc :review-commit (str "Attempt " run-id))
       ws (assoc :workspace ws)))))

(defn- with-report
  "`result` with the settlement's report (`d/settlement-report`) when its
   teardown is not finished: its runtime still open, its stores' cleanup
   pending or failed, its hook failed. The decision stands; the report says
   what is outstanding, and who resumes it (`d/resume-settlement-closes!`, a
   later close of the parent, `ygg/recover!`)."
  [result fork]
  (let [report (d/settlement-report fork)]
    (cond-> result
      (and report (not (:complete? report))) (assoc :report (dissoc report :complete?)))))

(defn settlement-failure
  "Project a failed settlement from its canonical substrate authority, not the
   operation a lifecycle claim attempted. Only an open capability is ordinary
   review. Partial mutation requires recovery; a terminal substrate settlement
   remains terminal even if later cleanup/projection failed."
  [world reason error]
  (let [fork (:work world)
        handle (d/fork-handle fork)
        status (d/fork-status fork)
        completed (:op (d/settlement fork))]
    (cond->
     (cond
       (= :incomplete status) {:status :recovery-required :reason :settlement-incomplete}
       (= ::d/merge-recovery-required (:type (ex-data error)))
       {:status :merged :reason :merge-recovery-required}
       (= :merged completed) {:status :merged :reason :settled-elsewhere}
       (= :discarded completed) {:status :discarded :reason :settled-elsewhere}
       (= :merged status) {:status :merged :reason :settlement-cleanup-failed}
       (= :discarded status) {:status :discarded :reason :settlement-cleanup-failed}
       (and handle (= :open status)) {:status :review :reason reason}
       :else {:status :recovery-required :reason :settlement-authority-unavailable})
      (#{:merged :discarded} status) (with-report fork)
      error (assoc :error error))))

(defn- discarded
  "Discard the work plane, reporting `status`, or the settlement that holds
   or settled it (`:review` while that one is in progress)."
  [world status]
  (let [{:keys [outcome settlement in-progress?]} (d/discard-outcome (:work world))]
    (cond
      (= :discarded outcome) (with-report status (:work world))
      (= :gone outcome) {:status :recovery-required :reason :discard-unacknowledged}
      (and in-progress?
           (not= :incomplete (d/fork-status (:work world))))
      {:status :review :reason :settlement-in-progress}
      (and (not in-progress?) (#{:merged :discarded} (:op settlement))
           (not= :incomplete (d/fork-status (:work world))))
      (cond-> {:status (:op settlement) :reason :settled-elsewhere}
        (= (:op settlement) (d/fork-status (:work world))) (with-report (:work world)))
      :else (settlement-failure world :settlement-failed nil))))

(defn- close-unsettled!
  "End the runtime of a Run world that stays unsettled (F11): its world
   completes, its settlement record stays `:open`, reviewable and settled
   later (merge, discard, the deferred gate, adoption). Returns nil when it
   closed, else what its close left: `{:status :stuck :open …}` (the world
   stays registered and fenced; a later close, or its parent's, resumes it)
   or `{:status :failed :error message}`."
  [world]
  (when-let [work (:work world)]
    (when-not (d/room-closed? work)
      (let [r (try (d/close-room! work)
                   (catch Throwable t {:status :failed :error (ex-message t)}))]
        (when r
          (log/warn ::run-world-not-closed "An unsettled Run world's runtime did not close" {:world (:id world) :close r}))
        r))))

(defn- unsettled
  "`result` of a world that stays unsettled, with what its close left open
   (`:report {:runtime …}`), if anything."
  [world result]
  (if-let [r (close-unsettled! world)]
    (assoc result :report {:decision :open :runtime r})
    result))

(defn settle!
  "Settle `world` by its policy and the Run's `execution-status`, on the host
   after the Run's task has joined (R9), so it never races the Run's work.
   The layer's settlement record is the one claim (F3): a world settled
   elsewhere reports that settlement.

   Successful `:automatic` work merges (a Run world's stop is empty: its
   work has joined, F5). `:discard`, failure and cancellation discard it.
   `:review` and `:deferred` worlds, and work that stopped at `:waiting`,
   stay `:open`: their runtime ends (the world is closed), unsettled and
   reviewable. An automatic merge failure is retained for review only if
   authority is still open (a merge whose Datahike merge base is lost with
   reason `:dvergr.substrate.systems/merge-base-lost`). Partial mutation is retained as
   `:recovery-required`, never advertised as ordinary review.

   A Run world in a workspace (`dvergr.agent.workspace`) fast-forwards it:
   the merge's precheck refuses a workspace that moved since the Run forked
   it (`:dvergr.agent.workspace/moved`, retained for review, nothing
   written), and once the stores merged the Run's session replaces the
   workspace's."
  [world execution-status]
  (cond
    (#{:failed :cancelled} execution-status)
    (if (= :deferred (:policy world))
      (do (d/discard-deferred (:work world))
          (if (and (= :discarded (:op (d/settlement (:work world))))
                   (= :discarded (d/fork-status (:work world))))
            (with-report {:status :discarded :reason execution-status} (:work world))
            {:status :recovery-required :reason :discard-unacknowledged}))
      (discarded world {:status :discarded :reason execution-status}))

    ;; Deferred settlement is a generic two-phase gate. The work plane stays
    ;; inspectable, but cannot be merged or adopted until its host policy
    ;; explicitly releases it after verification/approval.
    (= :deferred (:policy world))
    (do
      ;; A workflow reviews commits. Finish its private commit before
      ;; freezing the retained cut. Other deferred worlds keep their index
      ;; and worktree exactly as the Run left them.
      (when-let [message (:review-commit world)]
        (forks/commit-workspace! (:work world) message))
      (unsettled world {:status :deferred :reason :policy}))

    (= :waiting execution-status)
    (unsettled world {:status :review :reason :execution-waiting})

    (= :discard (:policy world))
    (discarded world {:status :discarded :reason :policy})

    (= :review (:policy world))
    ;; a reviewer sees what its files hold, not only which ones changed
    (do (forks/commit-workspace! (:work world) (str "Work of fork " (name (:id (:work world)))))
        (unsettled world {:status :review :reason :policy}))

    :else
    (try
      (let [ws (:workspace world)]
        (when-let [open (seq (d/unsettled-forks (:work world)))]
          (throw (ex-info (str "Forks of this Run are neither merged nor discarded: "
                               (str/join ", " (map (comp name :id) open)))
                          {:type ::unsettled-forks :forks (mapv :id open)})))
        (d/merge-room (:parent world) (:work world)
                      (cond-> (forks/workspace-merge-guard (:parent world) (:work world))
                        ws (update :precheck (fn [precheck]
                                               (fn []
                                                 (workspace/assert-fast-forward! ws)
                                                 (when precheck (precheck)))))))
        ;; under W3 the session cannot have moved (the precheck saw it);
        ;; were it refused, the stores stay merged and the report says so
        (let [session-error (when ws
                              (try (workspace/fast-forward-session! ws) nil
                                   (catch Throwable e
                                     (log/error ::session-not-fast-forwarded "A workspace's stores merged but its session did not move"
                                                {:world (:id world) :error (ex-message e)})
                                     (ex-message e))))]
          (cond-> (with-report {:status :merged} (:work world))
            session-error (assoc-in [:report :session] session-error))))
      (catch Throwable t
        (if (and (= :dvergr.discourse/already-settled (:type (ex-data t)))
                 (:in-progress? (ex-data t))
                 (not= :incomplete (d/fork-status (:work world))))
          {:status :review :reason :settlement-in-progress}
          (let [failure (settlement-failure world (case (:type (ex-data t))
                                                    ::systems/merge-base-lost ::systems/merge-base-lost
                                                    ::workspace/moved ::workspace/moved
                                                    ::unsettled-forks ::unsettled-forks
                                                    ::d/merge-refused (if (= :parent-moved (:reason (ex-data t)))
                                                                        :parent-moved
                                                                        :automatic-merge-failed)
                                                    :automatic-merge-failed)
                                            t)]
            (if (= :review (:status failure)) (unsettled world failure) failure)))))))
