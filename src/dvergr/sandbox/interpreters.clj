(ns dvergr.sandbox.interpreters
  "Which SCI interpreter a world runs an agent's code in (port step 6b,
   option A; 6d slice 1: fork batches, capture leases, per-key policy).

   An interpreter's key is its SCI lineage (`:sci.impl/lineage`), shared by
   the interpreter and its `sci/fork`s; every interpreter dvergr makes is a
   fresh `sci/init`, so a key names one working context's heap. The registry
   maps a key to at most one entry per world (the world's dvergr token, or
   the world itself when dvergr did not stamp it). It is host state: an
   entry is owned by its world and by the working context holding the key,
   never by a task (R2, F9), so restarting a room's runtime keeps it.

   An entry is a heap (`:interp`, with a revision) or, in a managed fork, a
   share pointer to an origin entry. Its `:policy` decides what a managed
   fork's birth does with it: `:copy` (working contexts: the fork gets an
   `sci/fork` of it), `:share` (opted in: the fork gets a pointer) or
   `:private` (the fork gets nothing; inherited code of the key refuses).

   `own` is the exact lookup host management uses. `resolve` is the lookup of
   the spindel.sci resolver (`resolver`): the world's own entry; else the lineage
   tokens newest first up to the nearest SCI boundary (a managed fork's own
   token: there a missing key refuses; through other tokens an unmanaged
   fork reads through, D7); else, after a lineage with no boundary, the
   registered interpreter the code was captured in.

   The registry is one atom: selection, capture leases and batch
   registration are pure updates (no monitor, no wait), so a fork's copy
   item can use them under the parent's gate. Retirement (`sci/retire!`)
   never runs there: a released or replaced heap leaves the resolver's view
   at once and is retired off-gate once no capture lease holds it, by one
   worker claim per heap. A world's completion signals its cleanup owner
   (`set-cleanup-owner!`), which cleans extensions and scratch before it
   releases the world's entries. Both run on the host executor, never on the
   engine's timer thread (which fires every sleep, timeout and deadline).

   Revisions and share generations come from one registry clock: they never
   repeat, also across a release and a re-registration of the same key, so a
   pinned revision or a share pointer can never name a later heap."
  (:refer-clojure :exclude [resolve])
  (:require [dvergr.runtime.ctx :as runtime-ctx]
            [dvergr.runtime.host-scope :as host-scope]
            [org.replikativ.spindel.core :as spindel]
            [sci.core :as sci]
            [replikativ.logging :as log]))

;; {:entries {key {wk entry}}  entry: {:interp i | :share {:origin wk :gen g}
;;                                     :world w :rev n :policy p :share-gen g
;;                                     :leases #{lease-id} :revoked? bool}
;;  :worlds  {wk withdraw}       ; the completion subscription per world
;;  :retire  {id {:interp i :leases #{…} :claimed? bool :error e}}
;;  :clock   n}                   ; the last revision / share generation issued
(defonce ^:private registry (atom {:entries {} :worlds {} :retire {} :clock 0}))

(defn- tick
  "`m` with its clock advanced; the new value is `(:clock m')`."
  [m]
  (update m :clock (fnil inc 0)))

(defn key-of
  "The registry key of `interpreter`: its SCI lineage."
  [interpreter]
  (or (:sci.impl/lineage interpreter)
      (throw (ex-info "Not a forkable SCI interpreter" {:type ::not-forkable}))))

(defn- world-key [w]
  (or (runtime-ctx/world-token w) w))

(defn- entry-of [m key w]
  (let [es (get-in m [:entries key])]
    (or (get es w) (get es (world-key w)))))

(defn- slot-of
  "The key under which `w`'s entry of `key` is stored."
  [m key w]
  (if (get-in m [:entries key w]) w (world-key w)))

(defn own
  "The interpreter registered for `key` in exactly world `w` (its own heap,
   not a share pointer), else nil."
  [key w]
  (when (and key w)
    (:interp (entry-of @registry key w))))

(defn entry-rev
  "The revision of `w`'s own heap of `key`, else nil."
  [key w]
  (when-let [e (entry-of @registry key w)] (when (:interp e) (:rev e))))

(defn in-world
  "The interpreters registered for exactly world `w` (any lineage)."
  [w]
  (let [wk (world-key w)]
    (vec (keep (fn [es] (:interp (or (get es w) (get es wk)))) (vals (:entries @registry))))))

(defn world-of
  "The world `interpreter` is registered in, else nil."
  [interpreter]
  (when-let [key (:sci.impl/lineage interpreter)]
    (some (fn [e] (when (identical? (:interp e) interpreter) (:world e)))
          (vals (get-in @registry [:entries key])))))

;; ---------------------------------------------------------------------------
;; Retirement: off-gate, one claim per heap, after its capture leases drain

(defn- enqueue-retirement [m e]
  (if-let [i (:interp e)]
    (assoc-in m [:retire (random-uuid)] {:interp i :leases (or (:leases e) #{}) :claimed? false})
    m))

(defn drain-retirements!
  "Retire every queued heap no capture lease holds, each claimed by exactly
   one caller. A failure stays queued (`:error`) for the next drain. Never
   call it under a world's gate."
  []
  (doseq [[id {:keys [leases claimed?]}] (:retire @registry)
          :when (and (empty? leases) (not claimed?))]
    (let [claimable? #(let [r (get-in % [:retire id])]
                        (and r (empty? (:leases r)) (not (:claimed? r))))
          [old _] (swap-vals! registry #(if (claimable? %) (assoc-in % [:retire id :claimed?] true) %))]
      (when (claimable? old)
        (try (sci/retire! (get-in old [:retire id :interp]))
             (swap! registry update :retire dissoc id)
             (catch Throwable t
               (log/warn ::retire-failed "An interpreter could not be retired; kept for retry" {:error (ex-message t)})
               (swap! registry update-in [:retire id] assoc :claimed? false :error t)))))))

(defn- retire-soon!
  "Drain retirements on the host executor: whoever releases a heap (a world
   item, an engine callback, a host thread), `sci/retire!` never runs on its
   thread."
  []
  (host-scope/settle! drain-retirements!))

;; ---------------------------------------------------------------------------
;; World completion → the cleanup owner

(declare release-world-entries!)

(defonce ^:private cleanup-owner
  ;; (fn [w]) run off-gate when a registered world completes; the default
  ;; releases its entries, a room context first cleans what it installed
  (atom (fn [w] (release-world-entries! w))))

(defn set-cleanup-owner!
  "Install the owner a world's completion signals; it must end by calling
   `release-world-entries!`."
  [f]
  (reset! cleanup-owner f))

(defonce ^:private room-cleanup-acks
  (java.util.Collections/synchronizedMap (java.util.WeakHashMap.)))

(defonce ^:private room-cleanup (atom nil))

(defn set-room-cleanup! [f]
  (reset! room-cleanup f))

(defn ^:no-doc claim-room-cleanup!
  "Give the Room's close and settlement hooks ownership of the world's native
   cleanup, including when an ancestor releases the world. Returns their
   shared cleanup acknowledgement."
  [w]
  (locking room-cleanup-acks
    (or (.get ^java.util.Map room-cleanup-acks w)
        (let [closed? (atom false)]
          (.put ^java.util.Map room-cleanup-acks w closed?)
          closed?))))

(defn release-room-world! [w]
  ;; Claim before release can schedule the standalone world's cleanup.
  (claim-room-cleanup! w)
  (spindel/release-world! w))

(defn finish-room-cleanup! [room]
  ;; Close and layer settlement can both observe engine completion. Only one
  ;; does native cleanup; a failure leaves ownership for the next caller.
  (let [w (:ctx room)
        closed? (claim-room-cleanup! w)]
    (locking closed?
      (when-not @closed?
        (when-let [f @room-cleanup] (f room))
        (release-world-entries! w)
        (reset! closed? true))))
  nil)

(defn- watch-world!
  "Subscribe `w`'s completion once: it signals the cleanup owner off-gate.
   The slot is claimed before the subscription: a world already complete
   fires at once, and its cleanup (another thread) may remove the slot
   before the subscription returns; the withdraw fn is recorded only into
   the claim it made, never into a slot the cleanup already removed."
  [w]
  (let [wk (world-key w)
        claim (Object.)
        [old _] (swap-vals! registry (fn [m] (if (contains? (:worlds m) wk) m (assoc-in m [:worlds wk] claim))))]
    (when-not (contains? (:worlds old) wk)
      (let [withdraw (try
                       (spindel/on-complete
                        w (fn []
                            (host-scope/settle!
                             #(try (when-not (.containsKey ^java.util.Map room-cleanup-acks w)
                                     (@cleanup-owner w))
                                   (catch Throwable t
                                     (log/warn ::world-cleanup-failed "A world's interpreter cleanup failed" {:error (ex-message t)}))))))
                       (catch Throwable t
                         (swap! registry (fn [m] (if (identical? claim (get-in m [:worlds wk])) (update m :worlds dissoc wk) m)))
                         (throw t)))]
        (swap! registry (fn [m] (if (identical? claim (get-in m [:worlds wk])) (assoc-in m [:worlds wk] withdraw) m)))))))

;; ---------------------------------------------------------------------------
;; Registration, release, replacement

(defn register!
  "Register `interpreter` for world `w` (an interpreter is registered in one
   world), with `:policy` (`:private` by default; working contexts `:copy`;
   `:share` needs a world dvergr stamped). Its world's completion releases
   it (through the cleanup owner). Returns `interpreter`."
  ([interpreter w] (register! interpreter w {}))
  ([interpreter w {:keys [policy] :or {policy :private}}]
   (let [key (key-of interpreter)
         wk (world-key w)]
     (when (and (= :share policy) (nil? (runtime-ctx/world-token w)))
       (throw (ex-info "A shared interpreter needs a world with a stable dvergr token"
                       {:type ::share-needs-token})))
     (swap! registry (fn [m]
                       (when-let [other (get-in m [:entries key wk])]
                         (when-not (identical? (:interp other) interpreter)
                           (throw (ex-info "This world already has an interpreter of this lineage"
                                           {:type ::registered}))))
                       (let [m (tick m) n (:clock m)]
                         (assoc-in m [:entries key wk] {:interp interpreter :world w :rev n :policy policy
                                                        :share-gen n :leases #{}}))))
     (watch-world! w)
     interpreter)))

(defn release!
  "Remove `w`'s entry of `key`, if any: it leaves the resolver's view at
   once; its heap retires once no capture lease holds it (off-gate).
   Returns the released interpreter."
  [key w]
  (let [[old _] (swap-vals! registry
                            (fn [m]
                              (if-let [e (entry-of m key w)]
                                (let [m (update-in m [:entries key] dissoc (slot-of m key w))
                                      m (if (empty? (get-in m [:entries key])) (update m :entries dissoc key) m)]
                                  (enqueue-retirement m e))
                                m)))]
    (retire-soon!)
    (:interp (entry-of old key w))))

(defn release-world-entries!
  "Release every entry of world `w` (all lineages)."
  [w]
  (doseq [key (keys (:entries @registry))]
    (release! key w))
  (swap! registry update :worlds dissoc (world-key w) w))

(defn replace!
  "Replace `old`, registered for world `w`, by `new` (an `sci/fork` of it:
   the same lineage) in one registry update: a new revision with the same
   policy and share generation (share pointers follow it). `old` leaves the
   resolver's view at once and retires once its capture leases drain.
   Refused when `old` is no longer `w`'s interpreter. Returns `new`."
  [old new w]
  (let [key (key-of old)]
    (when-not (= key (key-of new))
      (throw (ex-info "A replacement interpreter is a fork of the one it replaces"
                      {:type ::other-lineage})))
    (swap! registry (fn [m]
                      (let [e (entry-of m key w)]
                        (when-not (identical? old (:interp e))
                          (throw (ex-info "The interpreter to replace is no longer this world's"
                                          {:type ::stale-interpreter})))
                        (let [m (tick m)]
                          (-> m
                              (assoc-in [:entries key (slot-of m key w)]
                                        (assoc e :interp new :rev (:clock m) :leases #{}))
                              (enqueue-retirement e))))))
    (retire-soon!)
    new))

(defn retire-unregistered!
  "Retire `interpreter`, a heap no world registers (a snapshot that was not
   installed): off-gate, like a released one."
  [interpreter]
  (when interpreter
    (swap! registry enqueue-retirement {:interp interpreter})
    (retire-soon!))
  nil)

(defn revoke-share!
  "Revoke the share of `w`'s entry of `key`: every pointer to it refuses
   from now on (terminal), also after a later re-registration (a fresh
   generation). A revoked pointer `w` holds refuses in `w` and is not
   inherited."
  [key w]
  (swap! registry (fn [m]
                    (if (entry-of m key w)
                      (let [m (tick m)]
                        (update-in m [:entries key (slot-of m key w)]
                                   assoc :revoked? true :share-gen (:clock m)))
                      m)))
  nil)

;; ---------------------------------------------------------------------------
;; Managed fork batches (6d slice 1)

(declare follow)

(defn share-plan
  "The share pointers a managed fork of world `w` inherits: for each key `w`
   selects through a live `:share` entry (its own, or a pointer it holds that
   still follows), the origin and generation. A revoked or stale pointer is
   not inherited."
  [w]
  (let [m @registry]
    (vec (for [[key es] (:entries m)
               :let [e (or (get es w) (get es (world-key w)))]
               :when (and e (not (:revoked? e)))
               :let [ptr (cond
                           (:share e) (when-not (= ::refused (follow m key e)) (:share e))
                           (= :share (:policy e)) {:origin (world-key w) :gen (:share-gen e)})]
               :when ptr]
           [key ptr]))))

(defn select-and-lease!
  "One pure update: for each pinned `[key rev]`, `w`'s own heap of `key` at
   exactly that revision gets capture lease `lease-id`. Returns
   `[[key interp] …]`; throws `::selection-changed` when a pin no longer
   holds. Safe under `w`'s gate (no wait)."
  [w lease-id pins]
  (let [picked (volatile! nil)]
    (swap! registry (fn [m]
                      (vreset! picked [])
                      (reduce (fn [m [key rev]]
                                (let [e (entry-of m key w)]
                                  (when-not (and (:interp e) (= rev (:rev e)))
                                    (throw (ex-info "A pinned interpreter changed before the fork's copy"
                                                    {:type ::selection-changed :key key})))
                                  (vswap! picked conj [key (:interp e)])
                                  (update-in m [:entries key (slot-of m key w) :leases] (fnil conj #{}) lease-id)))
                              m pins)))
    @picked))

(defn release-lease!
  "Remove capture lease `lease-id` wherever it is (entries and the retire
   queue); retirement it unblocks runs off-gate."
  [lease-id]
  (swap! registry (fn [m]
                    (-> m
                        (update :entries (fn [es] (into {} (for [[k ws] es]
                                                             [k (into {} (for [[wk e] ws]
                                                                           [wk (update e :leases disj lease-id)]))]))))
                        (update :retire (fn [rq] (into {} (for [[id r] rq] [id (update r :leases disj lease-id)])))))))
  (retire-soon!))

(defn register-batch!
  "Register a managed fork's birth entries under its token `t`, before the
   fork exists (the child's first slice resolves them by its birth
   identity): `copies` `[[key interp]]` (`:copy` heaps) and `shares`
   `[[key ptr]]`."
  [t copies shares]
  (swap! registry
         (fn [m]
           (as-> m m
             (reduce (fn [m [key i]]
                       (let [m (tick m) n (:clock m)]
                         (assoc-in m [:entries key t] {:interp i :world nil :rev n :policy :copy
                                                       :share-gen n :leases #{}})))
                     m copies)
             (reduce (fn [m [key ptr]]
                       (let [m (tick m) n (:clock m)]
                         (assoc-in m [:entries key t] {:share ptr :world nil :rev n :policy :share
                                                       :share-gen n :leases #{}})))
                     m shares))))
  t)

(defn attach-batch!
  "The fork's world `w` exists (its token is `t`): record it on the batch's
   entries and subscribe its completion."
  [t w]
  (swap! registry update :entries
         (fn [es] (into {} (for [[k ws] es]
                             [k (if-let [e (get ws t)] (assoc ws t (assoc e :world w)) ws)]))))
  (watch-world! w))

(defn drop-batch!
  "Release a batch whose fork never came to exist (or failed before its
   world was attached)."
  [t]
  (swap! registry (fn [m]
                    (reduce (fn [m key]
                              (if-let [e (get-in m [:entries key t])]
                                (-> m (update-in [:entries key] dissoc t) (enqueue-retirement e))
                                m))
                            m (keys (:entries m)))))
  (retire-soon!))

(defn fork-batch!
  "The copy step of a managed fork, run in a host item of `parent` (under its
   gate; port step 6d slice 1): refuse a released parent (T21) before the
   first capture; select and lease the pinned heaps (`:copy`), `sci/fork`
   each, register the batch under `t` with the `:share` pointers; release the
   lease in `finally` (retirement happens off-gate). Returns `t`."
  [parent {:keys [pins shares]} t]
  ;; T21, read under the parent's gate, which this item holds
  (when (spindel/released? parent)
    (throw (ex-info "The parent world was released before the fork's copy"
                    {:type ::spindel/released})))
  (let [lease-id (random-uuid)
        copies (volatile! [])]
    (try
      (doseq [[key src] (select-and-lease! parent lease-id pins)]
        (vswap! copies conj [key (sci/fork src)]))
      (register-batch! t @copies shares)
      (catch Throwable e
        ;; copies that will never be registered retire off-gate
        (swap! registry (fn [m] (reduce (fn [m [_ i]] (enqueue-retirement m {:interp i})) m @copies)))
        (throw e))
      (finally (release-lease! lease-id)))))

;; ---------------------------------------------------------------------------
;; Resolution

(defn- registered
  "The registered interpreter `interpreter` is, or derives from: SCI binds
   an `assoc`ed context map while it evaluates, which keeps the
   interpreter's `:env` (a fork has its own)."
  [m key interpreter]
  (some (fn [e] (when-let [i (:interp e)] (when (identical? (:env i) (:env interpreter)) i)))
        (vals (get-in m [:entries key]))))

(defn- follow
  "The heap entry `e` selects: itself, or its share pointer's live origin at
   the pointer's generation; ::refused otherwise (also a revoked pointer)."
  [m key e]
  (if-let [{:keys [origin gen]} (:share e)]
    (let [o (get-in m [:entries key origin])]
      (if (and (not (:revoked? e)) o (:interp o) (not (:revoked? o)) (= gen (:share-gen o)))
        (:interp o)
        ::refused))
    (:interp e)))

(defn resolve
  "The interpreter code of `key` captured in `captured` runs in, in world
   `w`: `w`'s own entry; else the lineage tokens newest first, up to the
   nearest SCI boundary (a managed fork's token, a Run's: a missing key
   refuses there; a share pointer is followed, a revoked or stale one
   refuses); else, after a lineage with no boundary, the registered
   interpreter `captured` derives from (fresh inference worlds, stamped
   fresh roots). A lineage that cannot be read here (another world's item,
   a released world) refuses: it is never taken for an empty one, which
   would fall through to the captured interpreter. nil refuses."
  [key w captured]
  (let [m @registry
        own-e (entry-of m key w)
        found (if own-e
                (follow m key own-e)
                (if-let [{:keys [tokens boundaries]} (runtime-ctx/lineage-view w)]
                  (loop [ts (rseq (vec tokens))]
                    (when-let [t (first ts)]
                      (if-let [e (get-in m [:entries key t])]
                        (follow m key e)
                        (if (contains? boundaries t) ::refused (recur (next ts))))))
                  ::refused))]
    (cond
      (= ::refused found) nil
      found found
      captured (registered m key captured))))

(defn resolver
  "The spindel.sci resolver of the interpreters of `key`."
  [key]
  (fn [w captured] (resolve key w captured)))
