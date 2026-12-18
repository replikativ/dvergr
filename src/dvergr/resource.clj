(ns dvergr.resource
  "Conserved, affine authority for Rooms and Runs.

   Resource facts live in the durable control Room store. Work-world forks may
   create or discard speculative application state, but they never copy or
   settle this authority: a child receives resources only through one governed
   Kontor transfer from its parent wallet."
  (:require [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.room.registry :as rreg]
            [dvergr.room.store :as store]
            [kontor.resource.identity :as kontor]
            [dvergr.resource.world :as world]
            [taoensso.telemere :as tel]
            [dvergr.model.pricing :as pricing]
            [dvergr.substrate.load :as load])
  (:import [java.nio.charset StandardCharsets]
           [java.util UUID]))

(def microdollars
  "The initial numeraire coordinate. Other coordinates remain ordinary data and
   may be installed by the trusted host API."
  "microUSD")

(def model-dispatches
  "Optional conserved allowance for native provider HTTP dispatch admissions.
   This is neither a token budget nor a price. Each retry needs another unit."
  "model-dispatch")

(def cli-run-admissions
  "One bounded, non-resumable Claude text Run, not one internal HTTP request."
  "cli-run-admission")

(def ^:dynamic *model-scope*
  "Trusted process-local scope for a resource-governed model worker. Balances
   remain in Kontor's control store, never in this binding or a forked counter."
  nil)

(defn- stable-id [value]
  (UUID/nameUUIDFromBytes
   (.getBytes (str value) StandardCharsets/UTF_8)))

(defn room-wallet-id
  "Stable wallet UUID for a durable Room keyword."
  [room-id]
  (stable-id (str "dvergr/resource/room|" room-id)))

(defn run-wallet-id
  "A Run's durable UUID is also its wallet identity."
  [run-id]
  run-id)

(defn allocation-id [run-id]
  (stable-id (str "dvergr/resource/allocation|" run-id)))

(defn resource-store! [room]
  (let [resource-store (:store room)]
    (when-not (satisfies? store/PResourceStore resource-store)
      (throw (ex-info "Room has no durable conserved-resource store"
                      {:type ::resource-store-unavailable
                       :room-id (:id room)})))
    resource-store))

(defn install-connection!
  "Install the minimal Kontor kernel and the Room's root wallet on `conn`.

   This is a trusted boot boundary, not an SCI capability. The chat entity must
   already exist so its lookup ref can own the wallet. Database initialization
   loads only at this host boot boundary, not in model/gateway clients."
  [conn room-id chat-id]
  ((load/resolve! 'dvergr.resource.datahike/install-connection!) conn room-id chat-id))

(defn install-unit!
  "Trusted host operation: install a resource coordinate in a Room's book."
  [room spec]
  (store/-install-resource-unit! (resource-store! room) spec))

(defn balance
  "Read a Room root wallet, or an explicitly named wallet UUID/ref."
  ([room]
   (balance room (kontor/account-ref (room-wallet-id (:id room)))))
  ([room account]
   (store/-resource-balance (resource-store! room) account)))

(defn run-balance [room run-id]
  (balance room (kontor/account-ref (run-wallet-id run-id))))

(defn run-wallet-balance
  "The balance of Run `run-id`'s wallet, or nil when the Run has none: its
   Room has no conserved-resource store, or the Run was never granted a
   wallet. A failed read throws."
  [room run-id]
  (try
    (run-balance room run-id)
    (catch clojure.lang.ExceptionInfo e
      (if (contains? #{::resource-store-unavailable :kontor.resource/account-not-found}
                     (:type (ex-data e)))
        nil
        (throw e)))))

(defn mint!
  "Trusted host provisioning operation. `spec` requires a stable UUID `:id`
   plus a positive `:resources` vector; minting is never exposed inside SCI."
  [room {:keys [id resources effective-date posted-at actor]}]
  (store/-transfer-resources!
   (resource-store! room)
   (cond-> {:id id
            :kind :mint
            :source kontor/source-account
            :destination (kontor/account-ref (room-wallet-id (:id room)))
            :resources resources}
     effective-date (assoc :effective-date effective-date)
     posted-at (assoc :posted-at posted-at)
     actor (assoc :actor actor))))

(defn root?
  "Is `wallet` the Room root of `room`?"
  [room wallet] (= wallet (room-wallet-id (:id room))))

(defn- sealed-refusal
  "The refusal of `what` (a charge, an admission) against sealed `wallet`,
   logged: the provider usage it stood for stays in the usage records."
  [what wallet subject]
  (tel/log! {:level :warn :id ::charge-after-seal :data {:wallet wallet :what what :subject subject}}
            "A charge or admission against a sealed wallet is refused")
  (ex-info "The wallet is sealed: nothing is charged to it any more"
           {:type ::wallet-sealed :wallet wallet :what what}))

(defn lease-command!
  "Lease `kind` on `payer`'s wallet around `submit!`, one exact ledger
   command `id` (`fund!` releases it once its outcome is known). A command
   with a receipt replays without a lease (it moves nothing new). The Room
   root takes no lease; a sealed wallet refuses it (`::wallet-sealed`,
   logged)."
  [kind {:keys [room wallet]} id submit!]
  (if (and id (store/-resource-receipt (resource-store! room) id))
    (submit!)
    (let [handle (try (lifecycle/acquire-lease! room wallet kind id)
                      (catch clojure.lang.ExceptionInfo e
                        (if (= ::lifecycle/wallet-sealed (:type (ex-data e)))
                          (throw (sealed-refusal kind wallet id))
                          (throw e))))]
      (if handle
        (lifecycle/fund! handle submit!)
        (submit!)))))

(defn- policy-mark
  "The durable marker that Run `run-id`'s allocation opted into dispatch
   policy `k` (`:money-governed?`, `:list-price?`)."
  [run-id k]
  (stable-id [:dvergr/run-dispatch-policy run-id k]))

(def ^:private dispatch-policy-keys [:money-governed? :list-price?])

(defn run-dispatch-policy
  "The dispatch policy Run `run-id`'s allocation opted into (`allocate-run!`),
   read from durable markers in control Room `room`'s ledger:
   `{:money-governed? bool :list-price? bool}`. Never derived from a balance."
  [room run-id]
  (let [st (resource-store! room)]
    (into {} (map (fn [k] [k (store/-marked? st (policy-mark run-id k))])) dispatch-policy-keys)))

(defn- effective-dispatch-policy
  "The policy a new allocation records: what `opts` ask for, and what its
   parent Run's allocation recorded when the child is granted microdollars
   (a governed parent's money stays governed in its child; a child granted
   none, a single-use CLI Run, spends no money). Throws on a policy that
   cannot hold."
  [room parent-run resources {:keys [money-governed? list-price?] :as opts}]
  (when-let [unknown (seq (remove (set dispatch-policy-keys) (keys opts)))]
    (throw (ex-info "Unknown Run allocation option" {:type ::invalid-dispatch-policy :options unknown})))
  (let [inherited (when (and parent-run (contains? resources microdollars))
                    (run-dispatch-policy room parent-run))
        policy {:money-governed? (boolean (or money-governed? (:money-governed? inherited)))
                :list-price? (boolean (or list-price? (:list-price? inherited)))}]
    (when (and (:list-price? policy) (not (:money-governed? policy)))
      (throw (ex-info "List-price charging needs a money-governed Run"
                      {:type ::invalid-dispatch-policy :policy policy})))
    (when (and (:money-governed? policy) (not (contains? resources microdollars)))
      (throw (ex-info "A money-governed Run needs a microdollar allocation"
                      {:type ::invalid-dispatch-policy :policy policy :resources resources})))
    policy))

(defn allocate-run!
  "Atomically create `run-id`'s wallet and split `resources` from its immediate
   parent Run wallet, or from the Room root wallet for a top-level Run. The
   wallet refunds there when it closes (`close-wallet!` at the Run's finish).
   A replay of a committed allocation is answered from its receipt.

   `opts` opt the Run into dispatch governance by money
   (doc/worlds-and-forks.md, Worlds, savepoints and budgets):
     :money-governed?  every model dispatch of the Run reserves a bound of
                       its cost from the wallet before egress and settles
                       it (`model-scope`), with or without a
                       `model-dispatches` allocation; needs `microdollars`
     :list-price?      a subscription model (`:list-price-of`) is reserved
                       and settled at its list price model's prices, so its
                       calls draw the wallet down; needs `:money-governed?`
   The policy is recorded durably before the allocation commits (markers in
   the ledger, `run-dispatch-policy`), and a child of a Run that opted in
   inherits it. A replay that asks for a policy the committed allocation was
   made without is refused (`::dispatch-policy-conflict`)."
  ([room run-id parent-run resources]
   (allocate-run! room run-id parent-run resources nil))
  ([room run-id parent-run resources opts]
   (when (seq resources)
     (let [resource-store (resource-store! room)
           parent-wallet (if parent-run
                           (run-wallet-id parent-run)
                           (room-wallet-id (:id room)))
           started-at (:run/started-at
                       (store/-load-run resource-store (store/conversation-id room) run-id))
           _ (when-not started-at
               (throw (ex-info "Run resource allocation requires a durable Run"
                               {:type ::run-not-durable :run/id run-id})))
           transfer {:id (allocation-id run-id)
                     :kind :grant
                     :source (kontor/account-ref parent-wallet)
                     :destination (kontor/account-ref (run-wallet-id run-id))
                     :resources resources
                     :effective-date started-at}
           policy (effective-dispatch-policy room parent-run resources opts)
           committed? (some? (store/-resource-receipt resource-store (:id transfer)))]
       (if committed?
         ;; a committed allocation's policy was recorded before it: a replay
         ;; asking for more cannot add it after its Run may have dispatched
         (let [recorded (run-dispatch-policy room run-id)]
           (doseq [k dispatch-policy-keys :when (and (k policy) (not (k recorded)))]
             (throw (ex-info "The Run was allocated without this dispatch policy"
                             {:type ::dispatch-policy-conflict :run/id run-id
                              :requested policy :recorded recorded}))))
         ;; recorded before the allocation commits, so no committed
         ;; allocation of an opted-in Run is ever read without its policy
         (doseq [k dispatch-policy-keys :when (k policy)]
           (store/-mark! resource-store (policy-mark run-id k))))
       {:wallet (kontor/account-ref (run-wallet-id run-id))
        :receipt (let [wallet-spec {:id (run-wallet-id run-id)
                                    :purpose :run
                                    :owner [:run/id run-id]
                                    :name (str "Run " run-id)
                                    ;; it refunds where its grant came from
                                    :refund-to parent-wallet}
                       allocate! #(store/-allocate-resource-wallet! resource-store wallet-spec transfer)]
                   (if committed?
                     ;; replay first: a committed command takes no funding
                     ;; lease; its wallet is in custody here, or sealed
                     (let [receipt (allocate!)]
                       (lifecycle/resume-wallet! room (run-wallet-id run-id))
                       receipt)
                     (let [{:keys [funding]} (lifecycle/open-wallet! room (run-wallet-id run-id) parent-wallet)]
                       (lifecycle/fund! funding allocate!))))}))))

(defn consume!
  "Consume resources from one Run into the global sink. A stable UUID `:id` is
   required so a retried effect cannot charge twice."
  [room run-id {:keys [id resources effective-date posted-at actor]}]
  (lease-command!
   :debit {:room room :wallet (run-wallet-id run-id)} id
   #(store/-transfer-resources!
     (resource-store! room)
     (cond-> {:id id
              :kind :consume
              :source (kontor/account-ref (run-wallet-id run-id))
              :destination kontor/sink-account
              :resources resources}
       effective-date (assoc :effective-date effective-date)
       posted-at (assoc :posted-at posted-at)
       actor (assoc :actor actor)))))

(defn cli-admission-id
  "The one admission debit of single-use Run `run-id`."
  [run-id]
  (stable-id [:dvergr/cli-admission run-id]))

(defn claim-cli-entry!
  "Claim the one physical entry of single-use Run `run-id` (its admission
   debited under `cli-admission-id`) in control Room `room`'s ledger, right
   before its provider is first entered: true, or false when the Run was
   entered before. Apart from the debit, so a debit replayed after a lost
   acknowledgement or a failure before the entry still enters once."
  [room run-id]
  (= :marked (store/-mark! (resource-store! room) (stable-id [:dvergr/cli-entry run-id]))))

(defn model-scope
  "Resolve opt-in dispatch authority from the original durable Run allocation
   and the policy recorded with it (`allocate-run!`), not its remaining
   balance (zero must never disable enforcement). nil when the Run is not
   governed; else `{:room :run-id :admission? :money-governed? :list-price?}`:
     :admission?       the allocation carries `model-dispatches`: each egress
                       spends one (`dispatch/admit-model-dispatch!`)
     :money-governed?  the Run opted in: each dispatch reserves a bound of
                       its cost before egress (`dispatch/reserve-dispatch!`)
     :list-price?      a subscription model is charged at its list price
   A scope map without `:admission?` (one a host builds itself) is read as
   admission-governed, as before these keys."
  [room run-id]
  (when (satisfies? store/PResourceStore (:store room))
    (when-let [allocation (store/-resource-receipt (:store room) (allocation-id run-id))]
      (let [admission? (contains? (:resources allocation) model-dispatches)
            {:keys [money-governed? list-price?]} (run-dispatch-policy room run-id)
            money-governed? (and money-governed? (contains? (:resources allocation) microdollars))]
        (when (or admission? money-governed?)
          {:room room :run-id run-id :admission? admission?
           :money-governed? (boolean money-governed?)
           :list-price? (boolean (and money-governed? list-price?))})))))

(defn admission-governed?
  "Does model scope `scope` spend one `model-dispatches` per egress? A scope
   that does not say (`:admission?` absent) does."
  [scope]
  (and (some? scope) (not (false? (:admission? scope)))))

(def ^:dynamic *spend-wallet*
  "Where model spend made here goes: a `spending` value, bound around the
   model calls of one charge scope (an LLM Run's model step, a protocol Run,
   an Attempt's observation). Its `:payer` is the conserved microUSD wallet
   that pays (`{:room :wallet}`, nil to only record); unlike `*model-scope*`
   it restricts no provider: it only moves spend onto the ledger
   (doc/worlds-and-forks.md, Worlds, savepoints and budgets)."
  nil)

(defn spend-wallet
  "The spend wallet of `run-id` in control Room `room`: when its allocation
   carries microdollars."
  [room run-id]
  (when (satisfies? store/PResourceStore (:store room))
    (let [allocation (store/-resource-receipt (:store room) (allocation-id run-id))]
      (when (contains? (:resources allocation) microdollars)
        {:room room :run-id run-id :wallet (run-wallet-id run-id)}))))

(defn room-spend-wallet
  "The Room root wallet of `room` as a spend wallet: when it holds
   microdollars."
  [room]
  (when (satisfies? store/PResourceStore (:store room))
    (let [wallet (room-wallet-id (:id room))]
      (when (contains? (try (balance room (kontor/account-ref wallet))
                            (catch clojure.lang.ExceptionInfo _ {}))
                       microdollars)
        {:room room :wallet wallet}))))

(defn spending
  "A `*spend-wallet*` value: model spend in charge scope `scope` (portable
   data naming what is charged, e.g. `[:llm-step run-id 3]`) paid by `payer`
   (a `spend-wallet`, or nil to only record). Each debit's id is derived from
   `scope` and the debit's ordinal within it, so the same scope charged again
   (a retried step) debits once, and each further charge in it is a new
   debit. `:calls` records the provider usage `charge-usage!` was given."
  [payer scope]
  {:payer payer :scope scope :debits (atom 0) :calls (atom [])})

(defn spend-debit-id
  "The debit id of the `n`th charge (from 1) in charge scope `scope`."
  [scope n]
  (stable-id (pr-str [:dvergr/resource-spend scope n])))

(defn- wallet-left [{:keys [room wallet]}]
  (get (balance room (kontor/account-ref wallet)) microdollars 0M))

(defn wallet-microdollars
  "What is left in `run-id`'s wallet, in microdollars."
  [room run-id]
  (get (run-balance room run-id) microdollars 0M))

(def ^:private wallet-locks
  ;; a capped debit reads what is left and then transfers, so charges to one
  ;; wallet (parallel observations sharing the Room's or a parent's) are
  ;; serialized within the process: by a lock striped by wallet, a fixed
  ;; set with nothing to reclaim (no charge takes a second wallet's lock)
  (vec (repeatedly 256 #(Object.))))

(defn wallet-lock
  "The lock that serializes capped debits of `wallet` in this process."
  [wallet]
  (nth wallet-locks (mod (hash wallet) (count wallet-locks))))

(defonce ^:private ledger-rooms
  ;; room id -> the control Room whose ledger holds the wallets of the Run
  ;; worlds it records (a world records only its Room's id, since a Room
  ;; (store, connection) cannot live in forked state), while it is
  ;; registered: Runs spend from it only while admitted, and a room's close
  ;; joins them before it unregisters. A granted fork's world finds its
  ;; ledger through its wallet's closure entry instead (`open-wallet!`),
  ;; which lives until the wallet is sealed. Holding an entry longer kept
  ;; every closed Room — its world, bus log and stores, and so every
  ;; weak-keyed table of that world — reachable for the life of the process.
  (atom {}))

(defn ledger-room
  "The control Room registered for ledger room id `room-id`
   (`register-ledger-room!`), or nil once that Room left the registry."
  [room-id]
  (get @ledger-rooms room-id))

(defn register-ledger-room!
  "Make `room`'s ledger reachable from the wallets of the Run worlds it
   records (`dvergr.agent.world/open!` calls it), while `room` is
   registered."
  [room]
  (swap! ledger-rooms assoc (:id room) room)
  room)

(defn- drop-ledger-room!
  "The registry dropped room `room-id`: its ledger entry goes too, unless it
   is the incarnation registered under the id since."
  [room-id]
  (swap! ledger-rooms (fn [m]
                        (let [r (get m room-id)]
                          (cond-> m (and r (not (identical? r (rreg/lookup room-id)))) (dissoc room-id))))))

(rreg/add-unregister-hook! ::ledger-rooms drop-ledger-room!)

(defn- charging-world
  "The world a charge made now is made in (`dvergr.resource.world`), or nil."
  []
  (world/charging-world))

(defn- wallet-state [w]
  (world/wallet-state w))

(defn- owns? [w state]
  ;; B1: a wallet names the world that owns it (its world id); a fork
  ;; inherits its parent's by value and does not own it
  (= (world/world-id w) (:world-id state)))

(defn current-payer
  "Select one owned payer. Copied authority is never a fallback to ambient
   bindings; explicitly unfunded worlds cannot make governed charges."
  []
  (let [w (charging-world)
        state (wallet-state w)
        bound (:payer *spend-wallet*)]
    (if state
      (do
        (when (or (not (owns? w state))
                  (= :unfunded (:kind state))
                  (contains? #{:pending :refused} (:funding state)))
          (throw (ex-info "World has no owned spending authority"
                          {:type ::unfunded-world :world-id (some-> w world/world-id)})))
        (let [room (or (ledger-room (:room-id state))
                       (lifecycle/leased-room (:wallet state))
                       (when (= (:room-id state) (get-in bound [:room :id])) (:room bound)))]
          (when-not room
            (throw (ex-info "World's resource ledger is unavailable"
                            {:type ::resource-store-unavailable :room-id (:room-id state)})))
          (case (:kind state)
            :run {:room room :run-id (:run-id state) :wallet (:wallet state)}
            :world {:room room :wallet (:wallet state)}
            (throw (ex-info "Unknown world funding state" {:type ::invalid-world-wallet})))))
      bound)))

(declare monetary-payer)

(defn call-with-spend-scope
  "Run `(f)` with `*spend-wallet*` bound to `spending`, under a `:scope`
   lease on the payer its charges go to (the effective one: a funded world's
   own wallet before the binding's): taken before `f` runs, so a payer that is
   closing refuses the scope before any provider call (`::wallet-closing`),
   and held until `f` returns, so the payer is not sealed under it."
  [spending f]
  (binding [*spend-wallet* spending]
    (let [;; a payer that cannot pay at all refuses the charges themselves
          {:keys [room wallet]} (try (monetary-payer) (catch clojure.lang.ExceptionInfo _ nil))
          handle (when wallet (lifecycle/acquire-lease! room wallet :scope (:scope spending)))]
      (try (f) (finally (lifecycle/release-lease! handle))))))

(defmacro with-spend-scope
  "`call-with-spend-scope` over `body`: a host charge scope (an Attempt's
   observation and its judge) made outside its payer's own world."
  [spending & body]
  `(call-with-spend-scope ~spending (fn [] ~@body)))

(defn monetary-payer
  "The payer of a monetary charge made now (`current-payer`), when it holds
   microdollars."
  []
  (when-let [{:keys [room run-id] :as payer} (current-payer)]
    ;; Identity does not depend on the money coordinate: admission-only Runs
    ;; still own a payer, but monetary accounting remains opt-in.
    (if run-id (spend-wallet room run-id) payer)))

(defn require-model-scope!
  "A dispatch-governed context cannot lose governance on another thread.
   Money-only Runs that did not opt into money governance (`allocate-run!`)
   keep their after-the-call accounting without pre-egress enforcement; an
   explicitly unfunded speculative child is not such a Run."
  []
  (when-let [state (wallet-state (charging-world))]
    (let [{:keys [room run-id]} (current-payer)
          funded? (or (= :world (:kind state))
                      (and run-id (model-scope room run-id)))]
      (when (and funded? (nil? *model-scope*))
        (throw (ex-info "Funded world dispatch requires a host model-call scope"
                        {:type ::missing-model-scope :world-id (some-> (charging-world) world/world-id)}))))))

(defn- world-charge
  "Where a charge made now goes, and the ordinal of its debit.

   Spend follows the world (doc/design/speculation.md, Law 4): a world the
   fork granted resources carries its own wallet and its own charge scope
   in its state, so its spend is charged to its share on whatever thread runs
   it. Inside a bound charge scope (`*spend-wallet*`, e.g. a Run's model
   step) the binding's ordinal names the debit, scoped further by the world;
   without one, a counter in the world's state does, so a replayed world
   debits the same ids. Otherwise the binding's payer pays, as before."
  []
  (let [bound *spend-wallet*
        w (charging-world)
        state (wallet-state w)
        world-key [(:room-id state) (some-> w world/world-id)]
        payer (monetary-payer)]
    (cond
      (and payer (= :world (:kind state)))
      {:payer payer
       :id (if bound
             (spend-debit-id [(:scope bound) world-key] (swap! (:debits bound) inc))
             (spend-debit-id [:dvergr/world world-key] (world/next-debit! w)))}

      payer
      {:payer payer
       :id (if bound
             (spend-debit-id (:scope bound) (swap! (:debits bound) inc))
             (spend-debit-id [:dvergr/run world-key] (world/next-debit! w)))})))

(defn funded-grant?
  "Does a child's grant `resources` fund provider calls: money to pay them
   and admissions to make them (doc/design/runs-as-worlds.md, Budgets as a
   tree)? A child so funded reserves each dispatch's cost from its own wallet
   (`reserve-dispatch!`), so its parent's grant bounds what it can spend."
  [resources]
  (boolean (and (pos? (get resources microdollars 0))
                (pos? (get resources model-dispatches 0)))))

(defn debit-capped!
  "Consume `cost` microdollars from `payer`'s wallet under debit `id`, or
   what is left when it has less: the provider was already paid, so the
   ledger cannot refuse it. A debit refused because another writer took from
   the wallet meanwhile (a grant to a new Run) takes the new rest. A debit
   that was made already (its id has a receipt, or the marker of a zero
   outcome: it found nothing left) is not made twice, so a replay after
   something came back to the wallet charges nothing either. Its caller
   holds the wallet's lock. Returns `{:charged n :exhausted? bool}`."
  [{:keys [room wallet] :as payer} id cost]
  (let [st (resource-store! room)]
    (if-let [done (or (store/-resource-receipt st id) (when (store/-marked? st id) {}))]
      {:charged (get-in done [:resources microdollars] 0M)
       :exhausted? (<= (wallet-left payer) 0M)}
      (let [cost (bigdec cost)]
        (loop [tries 0]
          (let [left (wallet-left payer)
                amount (min cost left)
                outcome (try
                          (if (pos? amount)
                            (store/-transfer-resources!
                             st
                             {:id id
                              :kind :consume
                              :source (kontor/account-ref wallet)
                              :destination kontor/sink-account
                              :resources {microdollars amount}})
                            (store/-mark! st id))
                          {:charged amount :exhausted? (<= left cost)}
                          (catch clojure.lang.ExceptionInfo e e))]
            (cond
              (map? outcome) outcome
              (store/-resource-receipt st id)
              {:charged amount :exhausted? (<= left cost)}
              (and (< tries 8) (< (wallet-left payer) amount)) (recur (inc tries))
              :else (throw outcome))))))))

(defn charge-spend!
  "Consume `cost` microdollars of model spend from the bound spend wallet.
   The provider was already paid, so the ledger cannot refuse it: a cost
   beyond what is left takes the rest; charges to one wallet are serialized,
   and a debit refused because another writer took from the wallet meanwhile
   takes the new rest (`debit-capped!`). The debit's id is the next one of
   the binding's charge scope (`spending`): when that debit was already made
   (the scope charged again, a retried step), it is not made twice. Returns
   `{:charged n :exhausted? bool}`, or nil when no wallet is bound or there is
   nothing to charge.

   A governed call's answer was paid by its settlement (`:usage-settled`):
   its consumers do not charge it here (`spend-exhausted?` tells them whether
   the wallet is spent).

   Spend follows the world (doc/design/speculation.md, Law 4): when the
   current world was granted a wallet of its own (a `:ctx` fork's,
   `dvergr.system.forks`), that wallet pays.  See `world-charge`."
  [cost]
  (when (pos? cost)
    (when-let [{:keys [payer id]} (world-charge)]
      (lease-command! :debit payer id
                      #(locking (wallet-lock (:wallet payer))
                         (debit-capped! payer id cost))))))

(defn spend-exhausted?
  "Is the wallet that would pay a charge made now spent? nil when no wallet
   pays. For the consumers of a settled answer (`:usage-settled`), which
   charge nothing but end a budget that is spent."
  []
  (when-let [payer (monetary-payer)]
    (<= (wallet-left payer) 0M)))

(defn charge-usage!
  "Record one model call's provider `usage` under `model` in the bound
   `spending` and charge what it cost to its payer: for model calls made
   outside a chat context (a protocol's driver or reference candidate, a
   judge). A chat context's turns are charged by
   `chat.context/account-usage!`. Its price is the answer's own (`priced`,
   the response's `:priced`), else the registry's now
   (`dvergr.model.pricing/priced-usage`), and the record keeps it, so its
   report does not price it again. An answer its settlement paid
   (`settled?`, the response's `:usage-settled`) is recorded, not charged
   again."
  ([model usage] (charge-usage! model usage nil))
  ([model usage {:keys [settled? priced usage-incomplete?]}]
   (when (or (map? usage) usage-incomplete?)
     (let [priced (or priced (when (map? usage) (pricing/priced-usage model usage)))]
       (when-let [{:keys [calls]} *spend-wallet*]
         (swap! calls conj (cond-> {:model model :usage usage :priced priced}
                             usage-incomplete? (assoc :usage-incomplete? true))))
       ;; charged where no scope is bound too: in a world with its own wallet
       (when (and (map? usage) (not settled?))
         (charge-spend! (or (:microdollars priced) 0)))))))
