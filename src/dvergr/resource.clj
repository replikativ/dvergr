(ns dvergr.resource
  "Conserved, affine authority for Rooms and Runs.

   Resource facts live in the durable control Room store. Work-world forks may
   create or discard speculative application state, but they never copy or
   settle this authority: a child receives resources only through one governed
   Kontor transfer from its parent wallet."
  (:require [clojure.string :as str]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.room.evidence :as evidence]
            [dvergr.room.registry :as rreg]
            [dvergr.room.store :as store]
            [kontor.resource.identity :as kontor]
            [dvergr.resource.world :as world]
            [replikativ.logging :as log]
            [dvergr.model.pricing :as pricing]
            [dvergr.model.registry :as registry]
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

(def schedule-admissions
  "Optional room-wide admission units for scheduled code and prompt slots.
   Only the host installs and funds this coordinate."
  "schedule-admission")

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

(defn resource-store!
  "The conserved-resource store of `room`: the evidence store of its control
   room (`dvergr.room.evidence`), so a fork's wallets, grants and Run
   allocations are on its control room's ledger."
  [room]
  (let [resource-store (evidence/store-of room)]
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

(declare funding-wallet top-up! wallet-funding-chain)

(defn root-wallet
  "The root wallet of `room`'s control room (`dvergr.room.evidence`): mints,
   pools and host commands of a fork are its control room's."
  [room]
  (room-wallet-id (:id (evidence/control-room room))))

(defn balance
  "Read the wallet a top-level Run of `room` is funded from
   (`funding-wallet`: a Room's root wallet, a granted fork's grant), or an
   explicitly named wallet UUID/ref."
  ([room]
   (balance room (kontor/account-ref (funding-wallet room))))
  ([room account]
   (store/-resource-balance (resource-store! room) account)))

(defn run-balance [room run-id]
  (balance room (kontor/account-ref (run-wallet-id run-id))))

(defn run-funds
  "What Run `run-id` can spend or grant: its wallet's balance, and what the first
   wallet that it draws from on demand holds (`allocate-run!` `:draw-from`), which
   other Runs may draw from too."
  [room run-id]
  (let [source (first (wallet-funding-chain room (run-wallet-id run-id)))]
    (cond-> (run-balance room run-id)
      source (update microdollars (fnil + 0M) (get (balance room (kontor/account-ref source)) microdollars 0M)))))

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
  "Trusted host provisioning operation for units that are not money (a
   dispatch allowance, a review unit). `spec` requires a stable UUID `:id`
   plus a positive `:resources` vector; minting is never exposed inside SCI.
   Money (`microdollars`) is not minted here: it enters by `pay-in!`, which
   names who paid it in and why, and the ledger refuses a mint of it without
   them (`:dvergr.resource.ledger/unlogged-money`)."
  [room {:keys [id resources effective-date posted-at actor]}]
  (when (contains? resources microdollars)
    (throw (ex-info "Money enters the ledger only as a top-up that names who paid it in and why (pay-in!)"
                    {:type :dvergr.resource.ledger/unlogged-money :transfer id})))
  (store/-transfer-resources!
   (resource-store! room)
   (cond-> {:id id
            :kind :mint
            :source kontor/source-account
            :destination (kontor/account-ref (root-wallet room))
            :resources resources}
     effective-date (assoc :effective-date effective-date)
     posted-at (assoc :posted-at posted-at)
     actor (assoc :actor actor))))

(defn root?
  "Is `wallet` the Room root of `room`?"
  [room wallet] (= wallet (root-wallet room)))

;; ---------------------------------------------------------------------------
;; Money from outside: the development account and its top-ups

(defn development-account
  "The wallet uuid of `room`'s development account: the root wallet of its
   control room's ledger. Money is paid into it from outside (`pay-in!`),
   and work that names it as its source is funded from it."
  [room]
  (root-wallet room))

(defn- top-up-store [room]
  (let [st (resource-store! room)]
    (when-not (satisfies? store/PTopUps st)
      (throw (ex-info "The Room's ledger records no top-ups"
                      {:type ::top-ups-unsupported :room-id (:id room)})))
    st))

(defn- payment [room {:keys [id who why] amount :microdollars}]
  (let [id (or id (UUID/randomUUID))
        text? #(and (string? %) (not (str/blank? %)))]
    (when-not (uuid? id)
      (throw (ex-info "A top-up's :id is a uuid" {:type ::invalid-top-up :id id})))
    (when-not (and (number? amount) (pos? amount))
      (throw (ex-info "A top-up pays in a positive amount" {:type ::invalid-top-up :microdollars amount})))
    (when-not (and (text? who) (text? why))
      (throw (ex-info "A top-up names who pays in and why" {:type ::invalid-top-up :who who :why why})))
    {:id id :destination (kontor/account-ref (development-account room))
     :resources {microdollars (bigdec amount)}
     :who (str/trim who) :why (str/trim why)}))

(defn pay-in!
  "Trusted host operation, and the one place money enters a Room's ledger:
   pay `:microdollars` into `room`'s development account as one top-up, a
   mint that names who paid it in (`:who`) and why (`:why`), both non-blank
   text, in the same transaction. `:id` is the caller's stable uuid (default
   a fresh one): a replay of the same top-up pays in once, an id used for
   another is refused. A caller whose money is kept in another book (a
   company's budget) posts its side there and passes that posting's id.
   Never exposed inside SCI. Returns the receipt with `:who` and `:why`.

   A trusted workflow host may supply a third argument to append one
   journal entry with the payment. Pass an explicit payment id and
   {:conn conn :ticket ticket :attributes [slot-key workflow-key event-key]
    :slot uuid :event string}. These are the control Room connection,
   its current ownership ticket, and three host attributes (unique-value
   UUID, UUID and string). Replay checks the entry too. A duplicate
   confirms existing evidence only and never authorizes another launch."
  ([room spec]
   (let [p (payment room spec)]
     (merge (store/-top-up! (top-up-store room) p) (select-keys p [:who :why]))))
  ([room spec entry]
   (when-not (and (:id spec) (map? entry))
     (throw (ex-info "A journal payment requires an id and entry" {:type ::invalid-top-up})))
   (let [p (payment room spec)]
     (merge (store/-top-up! (top-up-store room) p entry) (select-keys p [:who :why])))))

(defn top-ups
  "The top-ups of `room`'s ledger, oldest first: `{:id :who :why :at
   :account :resources}` (`pay-in!`); empty for a ledger that records none."
  [room]
  (let [st (evidence/store-of room)]
    (if (satisfies? store/PTopUps st) (store/-top-ups st) [])))

(defn- sealed-refusal
  "The refusal of `what` (a charge, an admission) against sealed `wallet`,
   logged: the provider usage it stood for stays in the usage records."
  [what wallet subject]
  (log/warn ::charge-after-seal "A charge or admission against a sealed wallet is refused" {:wallet wallet :what what :subject subject})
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

(defn- account-balance
  "The balance of `wallet` (a uuid), or nil when its account does not exist."
  [room wallet]
  (try (balance room (kontor/account-ref wallet))
       (catch clojure.lang.ExceptionInfo e
         (if (= :kontor.resource/account-not-found (:type (ex-data e))) nil (throw e)))))

;; ---------------------------------------------------------------------------
;; Pools (doc/worlds-and-forks.md, Worlds, savepoints and budgets)
;;
;; A pool is a closable wallet a trusted host opens as a child of the Room
;; root (one per agent assignment, say), funds from the root and returns to
;; it, and that Runs draw from on demand (`allocate-run!` `:draw-from`). Host
;; API only, never exposed to SCI. Every command carries the host's stable
;; uuid, so a replay moves nothing new. A pool is durable: it ends only when
;; its host closes it. Cold-start recovery keeps it open with its balance
;; (returning the draws of the dead Runs that drew from it) and restores its
;; custody (`dvergr.resource.recovery`), so the next process draws from it,
;; funds it and closes it as before.

(defn- funding-store
  "`room`'s store when its ledger supports pools and funding chains
   (`store/PFundingChain`, `store/PWalletSeal`)."
  [room]
  (let [st (resource-store! room)]
    (when-not (and (satisfies? store/PFundingChain st) (satisfies? store/PWalletSeal st))
      (throw (ex-info "The Room's ledger has no pools or funding chains"
                      {:type ::funding-chain-unsupported :room-id (:id room)})))
    st))

(defn- pool-mark [pool-id] (stable-id [:dvergr/pool pool-id]))
(defn- pool-close-mark [pool-id] (stable-id [:dvergr/pool-close pool-id]))

(defn pool?
  "Was wallet uuid `wallet` opened as a pool of `room`'s ledger (`open-pool!`)?"
  [room wallet]
  (store/-marked? (resource-store! room) (pool-mark wallet)))

(defn pool-close-requested?
  "Was pool `pool-id`'s close requested (`close-pool!`)? Durable: a pool
   whose close a crash interrupted is sealed after the next start's
   recovery, and never opened again."
  [room pool-id]
  (store/-marked? (resource-store! room) (pool-close-mark pool-id)))

(defn- require-pool! [room pool-id]
  (when-not (and (uuid? pool-id) (pool? room pool-id))
    (throw (ex-info "Not a pool of this Room's ledger" {:type ::not-a-pool :pool pool-id})))
  pool-id)

(defn open-pool!
  "Trusted host operation: open pool wallet `pool-id` (a uuid the host
   chooses and keeps) as a child of `room`'s root wallet, empty. It refunds
   to the root when it closes (`close-pool!`). A replay of an open pool is
   answered with its account ref; a closing or closed one is not opened again
   (`::pool-closed`, also once its close was requested), nor is an id
   another wallet has (`::pool-conflict`). A pool is durable: it outlives
   its process with its balance, and after a restart (once the ledger's
   recovery restored its custody) opening it again is such a replay. Returns
   the pool's account ref."
  [room pool-id]
  (when-not (uuid? pool-id)
    (throw (ex-info "A pool id is a uuid" {:type ::not-a-pool :pool pool-id})))
  (let [st (funding-store room)
        root (root-wallet room)
        spec {:id pool-id :purpose :pool :name (str "Pool " pool-id) :refund-to root}
        replay! #(do (require-pool! room pool-id) (store/-open-resource-wallet! st spec))
        closed (ex-info "The pool is closing or closed" {:type ::pool-closed :pool pool-id})]
    (cond
      (or (pool-close-requested? room pool-id)
          (not (contains? #{nil :open} (lifecycle/closure-state pool-id)))
          (lifecycle/wallet-seal room pool-id))
      (throw closed)

      (= :open (lifecycle/closure-state pool-id)) (replay!)

      (account-balance room pool-id)
      (if (pool? room pool-id)
        ;; an open pool of an earlier process: the ledger's recovery barrier
        ;; restores its custody (`resume-wallet!` waits for it)
        (do (lifecycle/resume-wallet! room pool-id)
            (if (= :open (lifecycle/closure-state pool-id)) (replay!) (throw closed)))
        (throw (ex-info "A wallet with this id exists and is not an open pool"
                        {:type ::pool-conflict :pool pool-id})))

      :else
      (do (store/-mark! st (pool-mark pool-id))
          (if-let [{:keys [funding]} (try (lifecycle/open-wallet! room pool-id root {:durable? true})
                                          (catch clojure.lang.ExceptionInfo e
                                            ;; a concurrent open of the same pool
                                            (when-not (= ::lifecycle/wallet-open (:type (ex-data e))) (throw e))))]
            (lifecycle/fund! funding #(store/-open-resource-wallet! st spec))
            (replay!))))
    (kontor/account-ref pool-id)))

(defn- pool-command!
  "One host command on pool `pool-id` under the host's stable uuid `id`,
   leased on the pool while it is open (a replay of a committed one takes no
   lease)."
  [room pool-id id spec]
  (require-pool! room pool-id)
  (when-not (uuid? id)
    (throw (ex-info "A pool command needs the host's stable uuid :id" {:type ::invalid-pool-command :id id})))
  (lease-command! :funding {:room room :wallet pool-id} id
                  #(store/-transfer-resources! (resource-store! room) (assoc spec :id id))))

(defn fund-pool!
  "Trusted host operation: move `resources` from `room`'s root wallet into
   open pool `pool-id`, one conserved grant under the host's stable uuid
   `id`. Refused when the root holds less (`:kontor.resource/insufficient`)
   or the pool is closing or closed. Returns the receipt."
  [room pool-id {:keys [id resources]}]
  (pool-command! room pool-id id {:kind :grant
                                  :source (kontor/account-ref (root-wallet room))
                                  :destination (kontor/account-ref pool-id)
                                  :resources resources}))

(defn return-from-pool!
  "Trusted host operation: move `resources` from open pool `pool-id` back to
   `room`'s root wallet, one conserved return under the host's stable uuid
   `id`. Refused when the pool holds less, or is closing or closed (its seal
   returns what it has). Returns the receipt."
  [room pool-id {:keys [id resources]}]
  (pool-command! room pool-id id {:kind :return
                                  :source (kontor/account-ref pool-id)
                                  :destination (kontor/account-ref (root-wallet room))
                                  :resources resources}))

(defn pool-balance
  "What pool `pool-id` holds: `{unit amount}`."
  [room pool-id]
  (balance room (kontor/account-ref (require-pool! room pool-id))))

(defn close-pool!
  "Trusted host operation: close pool `pool-id`. From now it takes no draw
   and no host command; the ledger seals it, returning what it holds to the
   root, once its last writer is done and every wallet that drew from it is
   sealed (a Run's wallet returns its draws first). The request is durable
   (`pool-close-requested?`, recorded before the close begins): a crash
   before the seal leaves the pool closing, and the next start's recovery
   has it sealed; it is never opened again. Never waits; with `timeout-ms`
   it waits for the seal (`lifecycle/await-closed!`: `{:state
   :sealed|:absent|:pending}`). Idempotent."
  ([room pool-id]
   (require-pool! room pool-id)
   (store/-mark! (resource-store! room) (pool-close-mark pool-id))
   (lifecycle/close-wallet! room pool-id))
  ([room pool-id timeout-ms]
   (close-pool! room pool-id)
   (lifecycle/await-closed! room pool-id timeout-ms)))

;; ---------------------------------------------------------------------------
;; Run allocation and its dispatch policy

(defn wallet-funding-chain
  "The funding chain recorded with wallet uuid `wallet` (`allocate-run!`
   `:draw-from`): a vector of wallet uuids, or nil (also when `room`'s ledger
   has no funding chains)."
  [room wallet]
  (let [st (evidence/store-of room)]
    (when (satisfies? store/PFundingChain st)
      (store/-funding-chain st wallet))))

(defn- policy-mark
  "The durable marker that Run `run-id`'s allocation opted into dispatch
   policy `k` (`:money-governed?`, `:list-price?`)."
  [run-id k]
  (stable-id [:dvergr/run-dispatch-policy run-id k]))

(def ^:private dispatch-policy-keys [:money-governed? :list-price?])

(defn- recorded-policy
  "`policy` as one marker: a list price without governed money is refused
   (`effective-dispatch-policy`), so its marker says both."
  [policy]
  (some #(when (% policy) %) [:list-price? :money-governed?]))

(defn run-dispatch-policy
  "The dispatch policy Run `run-id`'s allocation opted into (`allocate-run!`),
   read from durable markers in control Room `room`'s ledger and the funding
   chain recorded with its wallet: `{:money-governed? bool :list-price?
   bool}`, with `:draw-from [wallet …]` when it has a chain. Never derived
   from a balance."
  [room run-id]
  (let [st (resource-store! room)
        chain (wallet-funding-chain room (run-wallet-id run-id))]
    (cond-> (let [marked? #(store/-marked? st (policy-mark run-id %))
                  list-price? (marked? :list-price?)]
              {:list-price? list-price? :money-governed? (or list-price? (marked? :money-governed?))})
      chain (assoc :draw-from chain))))

(defn- effective-dispatch-policy
  "The policy a new allocation records: what `opts` ask for, and what its
   parent Run's allocation recorded when the child is granted microdollars
   (a governed parent's money stays governed in its child; a child granted
   none, a single-use CLI Run, spends no money). Throws on a policy that
   cannot hold."
  [room parent-run resources {:keys [money-governed? list-price? draw-from] :as opts}]
  (when-let [unknown (seq (remove (conj (set dispatch-policy-keys) :draw-from :from) (keys opts)))]
    (throw (ex-info "Unknown Run allocation option" {:type ::invalid-dispatch-policy :options unknown})))
  (let [inherited (when (and parent-run (or (contains? resources microdollars) (some? draw-from)))
                    (run-dispatch-policy room parent-run))
        policy {:money-governed? (boolean (or money-governed? (:money-governed? inherited)))
                :list-price? (boolean (or list-price? (:list-price? inherited)))}]
    (when (and (:list-price? policy) (not (:money-governed? policy)))
      (throw (ex-info "List-price charging needs a money-governed Run"
                      {:type ::invalid-dispatch-policy :policy policy})))
    (when (and (:money-governed? policy) (not (contains? resources microdollars)) (nil? draw-from))
      (throw (ex-info "A money-governed Run needs a microdollar allocation or a funding chain"
                      {:type ::invalid-dispatch-policy :policy policy :resources resources})))
    (when (and (some? draw-from) (not (:money-governed? policy)))
      (throw (ex-info "A funding chain needs a money-governed Run"
                      {:type ::invalid-dispatch-policy :policy policy :draw-from draw-from})))
    policy))

(defn- chain-entry
  "The wallet uuid a funding chain entry names: a uuid or an account ref."
  [entry]
  (cond
    (uuid? entry) entry
    (and (vector? entry) (= :kontor.resource-account/id (first entry)) (uuid? (second entry))) (second entry)
    :else (throw (ex-info "A funding chain names wallets by uuid or account ref"
                          {:type ::invalid-funding-chain :reason :not-a-wallet :entry entry}))))

(defn- funding-chain!
  "Funding chain `draw-from` of Run `run-id` as wallet uuids, or a typed
   refusal (`::invalid-funding-chain`). A top-level Run draws from the Room
   root and pools (`open-pool!`); a child only narrows: each entry is its
   parent Run's wallet or an entry of its parent's chain."
  [room run-id parent-run draw-from]
  (funding-store room)
  (let [chain (if (sequential? draw-from)
                (mapv chain-entry draw-from)
                (throw (ex-info "A funding chain is a sequence of wallets"
                                {:type ::invalid-funding-chain :reason :not-a-sequence :draw-from draw-from})))
        refuse! (fn [reason data]
                  (throw (ex-info "The Run's funding chain is refused"
                                  (merge {:type ::invalid-funding-chain :reason reason
                                          :run/id run-id :draw-from chain} data))))
        root (funding-wallet room)]
    (when (empty? chain) (refuse! :empty {}))
    (when-not (apply distinct? chain) (refuse! :duplicate {}))
    (when (some #{(run-wallet-id run-id)} chain) (refuse! :own-wallet {}))
    (if parent-run
      (let [allowed (into #{(run-wallet-id parent-run)} (wallet-funding-chain room (run-wallet-id parent-run)))]
        (when-let [wider (seq (remove allowed chain))]
          (refuse! :not-attenuated {:parent-run parent-run :allowed allowed :not-allowed (vec wider)})))
      (when-let [other (seq (remove #(or (= root %) (pool? room %)) chain))]
        (refuse! :not-a-pool {:not-allowed (vec other)})))
    chain))

(defn source-wallet
  "The wallet uuid funding source `source` names in `room`'s ledger:
   `:development` (or \"development\") the Room's development account
   (`development-account`), a uuid (or its text) that account or an open
   pool (`open-pool!`). Anything else is refused (`::invalid-source`): a
   source is an account of this ledger its caller controls."
  [room source]
  (let [wallet (cond
                 (contains? #{:development "development"} source) (development-account room)
                 (uuid? source) source
                 (string? source) (try (UUID/fromString source) (catch IllegalArgumentException _ nil)))]
    (when-not (and wallet (or (= wallet (development-account room))
                              (and (pool? room wallet) (not (pool-close-requested? room wallet)))))
      (throw (ex-info "A funding source is :development or an open pool of the Room's ledger"
                      {:type ::invalid-source :source source :room-id (:id room)})))
    wallet))

(defn- cover-grant!
  "A parent Run that draws its money on demand holds little of it. Draw what its
   grant to a child lacks from its chain first, under the grant's id. Where no
   wallet of the chain has it, the grant itself is refused."
  [room parent-wallet resources grant-id]
  (when-let [chain (when (pos? (get resources microdollars 0)) (wallet-funding-chain room parent-wallet))]
    (top-up! room parent-wallet (get resources microdollars) chain [:dvergr/child-grant grant-id])))

(defn allocate-run!
  "Atomically create `run-id`'s wallet and split `resources` from its immediate
   parent Run wallet, or for a top-level Run from the wallet its Room funds
   Runs from (`funding-wallet`: the Room root wallet, or a granted fork's
   grant). The wallet refunds there when it closes (`close-wallet!` at the Run's finish).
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
     :draw-from        a funding chain: wallets (uuids or account refs) the
                       Run's wallet draws from on demand. Before each
                       reservation it cannot cover, the shortfall is drawn
                       whole from the first entry that covers it
                       (`top-up!`, `dispatch/reserve-dispatch!`); when none
                       does, the dispatch is refused before egress
                       (`::dispatch/insufficient-funds`). At its seal the
                       wallet returns what it has to the entries it drew
                       from, in reverse order of the draws and each up to
                       what it supplied, the rest to its refund-to
                       (`dvergr.resource.seal`). A top-level Run's entries
                       are the Room root and pools (`open-pool!`); a child's
                       are its parent Run's wallet and entries of its
                       parent's chain (`::invalid-funding-chain`). Needs
                       `:money-governed?`; `resources` may then hold no
                       microdollars (zero amounts are dropped), and with
                       nothing left the wallet opens empty.
     :from             a top-level Run only: the funding source its grant
                       is split from and refunds to (`source-wallet`: the
                       Room's development account or an open pool), in
                       place of the wallet the Room funds Runs from. A
                       replay naming another is refused by the committed
                       transfer (an idempotency conflict).
   The policy is recorded durably before the allocation commits (markers in
   the ledger, `run-dispatch-policy`; the chain is written with the wallet),
   and a child of a Run that opted in inherits it (not the chain). A replay
   that asks for a policy or a chain the committed allocation was made
   without is refused (`::dispatch-policy-conflict`). The wallet, its
   allocation and the Run record are in the evidence store of `room`'s
   control room (`dvergr.room.evidence`), a fork's Runs included."
  ([room run-id parent-run resources]
   (allocate-run! room run-id parent-run resources nil))
  ([room run-id parent-run resources {:keys [draw-from from] :as opts}]
   (when (or (seq resources) (some? draw-from))
     (when (and (some? from) parent-run)
       (throw (ex-info "Only a top-level Run names its funding source: a child is granted from its parent"
                       {:type ::invalid-source :run/id run-id :parent-run parent-run :source from})))
     (let [opts (dissoc opts :from)
           resources (if (some? draw-from) (into {} (remove (comp zero? val)) resources) resources)
           resource-store (resource-store! room)
           parent-wallet (cond
                           parent-run (run-wallet-id parent-run)
                           (some? from) (source-wallet room from)
                           :else (funding-wallet room))
           run (store/-load-run resource-store (evidence/conversation-id room) run-id)
           started-at (:run/started-at run)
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
           chain (when (some? draw-from) (funding-chain! room run-id parent-run draw-from))
           committed? (if (seq resources)
                        (some? (store/-resource-receipt resource-store (:id transfer)))
                        ;; an empty chain wallet: its chain is written with it
                        (some? (wallet-funding-chain room (run-wallet-id run-id))))]
       (if committed?
         ;; a committed allocation's policy was recorded before it: a replay
         ;; asking for more cannot add it after its Run may have dispatched
         (let [recorded (run-dispatch-policy room run-id)]
           (doseq [k dispatch-policy-keys :when (and (k policy) (not (k recorded)))]
             (throw (ex-info "The Run was allocated without this dispatch policy"
                             {:type ::dispatch-policy-conflict :run/id run-id
                              :requested policy :recorded recorded})))
           (when (and chain (not= chain (:draw-from recorded)))
             (throw (ex-info "The Run was allocated without this funding chain"
                             {:type ::dispatch-policy-conflict :run/id run-id
                              :requested chain :recorded recorded}))))
         ;; recorded before the allocation commits, so no committed
         ;; allocation of an opted-in Run is ever read without its policy
         (when-let [k (recorded-policy policy)]
           (store/-mark! resource-store (policy-mark run-id k))))
       {:wallet (kontor/account-ref (run-wallet-id run-id))
        :receipt (let [wallet-spec (cond-> {:id (run-wallet-id run-id)
                                            :purpose :run
                                            :owner [:run/id run-id]
                                            :name (str "Run " run-id)
                                            ;; it refunds where its grant came from
                                            :refund-to parent-wallet}
                                     chain (assoc :draw-from chain))
                       allocate! (if (seq resources)
                                   #(store/-allocate-resource-wallet! resource-store wallet-spec transfer)
                                   ;; nothing granted: the wallet opens empty
                                   ;; with its chain, and returns no receipt
                                   #(do (store/-open-resource-wallet! resource-store wallet-spec) nil))]
                   (cond
                     ;; replay first: a committed command takes no funding
                     ;; lease; its wallet is in custody here, or sealed
                     committed?
                     (let [receipt (allocate!)]
                       (lifecycle/resume-wallet! room (run-wallet-id run-id))
                       receipt)

                     (and (empty? resources) (contains? store/terminal-run-statuses (:run/status run)))
                     (throw (ex-info "A terminal Run cannot open its wallet"
                                     {:type ::run-terminal :run/id run-id :run/status (:run/status run)}))

                     :else
                     (let [_ (when parent-run (cover-grant! room parent-wallet resources (:id transfer)))
                           {:keys [funding]} (lifecycle/open-wallet! room (run-wallet-id run-id) parent-wallet)]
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
     :draw-from        (only when the Run has one) its funding chain: what
                       a reservation lacks is drawn from it (`top-up!`)
   A scope map without `:admission?` (one a host builds itself) is read as
   admission-governed, as before these keys."
  [room run-id]
  (when (satisfies? store/PResourceStore (evidence/store-of room))
    (let [receipt (store/-resource-receipt (evidence/store-of room) (allocation-id run-id))
          chain (wallet-funding-chain room (run-wallet-id run-id))]
      (when (or receipt chain)
        (let [admission? (contains? (:resources receipt) model-dispatches)
              {:keys [money-governed? list-price?]} (run-dispatch-policy room run-id)
              money-governed? (and money-governed? (or (contains? (:resources receipt) microdollars) (some? chain)))]
          (when (or admission? money-governed?)
            (cond-> {:room room :run-id run-id :admission? admission?
                     :money-governed? (boolean money-governed?)
                     :list-price? (boolean (and money-governed? list-price?))}
              (and money-governed? chain) (assoc :draw-from chain))))))))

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
   carries microdollars, or it draws them from a funding chain."
  [room run-id]
  (when (satisfies? store/PResourceStore (evidence/store-of room))
    (let [allocation (store/-resource-receipt (evidence/store-of room) (allocation-id run-id))]
      (when (or (contains? (:resources allocation) microdollars)
                (some? (wallet-funding-chain room (run-wallet-id run-id))))
        {:room room :run-id run-id :wallet (run-wallet-id run-id)}))))

(defn room-spend-wallet
  "The wallet `room` funds its Runs from (`funding-wallet`) as a spend
   wallet: when it holds microdollars."
  [room]
  (when (satisfies? store/PResourceStore (evidence/store-of room))
    (let [wallet (funding-wallet room)]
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

(defn account-microdollars
  "What wallet uuid `wallet` of `room`'s ledger holds, in microdollars (0M
   for an account that does not exist)."
  [room wallet]
  (get (account-balance room wallet) microdollars 0M))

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

(defn funding-wallet
  "The wallet a top-level Run hired in `room` is funded from, in its control
   room's ledger (`dvergr.room.evidence`): a fork whose world owns a funded
   grant (`dvergr.system.forks/grant!`) funds them from its grant (A5);
   a fork without one, and a Room, from the control room's root wallet. A
   fork whose world inherited a wallet it does not own (a fork of a granted
   fork, without a grant of its own) funds none (`::unfunded-world`): it
   cannot spend its ancestor's grant."
  [room]
  (let [control (evidence/control-room room)]
    (if (= (:id control) (:id room))
      (room-wallet-id (:id room))
      (let [w (:ctx room)
            state (some-> w wallet-state)]
        (cond
          (nil? state) (room-wallet-id (:id control))

          (and (owns? w state) (= :world (:kind state))
               (not (contains? #{:pending :refused} (:funding state))))
          (:wallet state)

          :else
          (throw (ex-info "The fork's world has no grant of its own and inherited one it does not own: it funds no Run"
                          {:type ::unfunded-world :room-id (:id room)})))))))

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
   (`reserve-dispatch!`), so its parent's grant bounds what it can spend.

   Money alone does in a tree of `money-governed?` Runs: the child inherits
   that policy (`allocate-run!`), so no call leaves without its cost reserved,
   and an admission would bound nothing more."
  ([resources] (funded-grant? resources false))
  ([resources money-governed?]
   (boolean (and (pos? (get resources microdollars 0))
                 (or money-governed? (pos? (get resources model-dispatches 0)))))))

(defn money-governed-run?
  "Did Run `run-id` of control Room `room` opt into governance by money
   (`run-dispatch-policy`)?"
  [room run-id]
  (boolean (and room run-id (satisfies? store/PResourceStore (evidence/store-of room))
                (:money-governed? (run-dispatch-policy room run-id)))))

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
  "Is the wallet that would pay a charge made now spent, and with it every
   wallet of the funding chain it draws from (`allocate-run!` `:draw-from`)?
   nil when no wallet pays. For the consumers of a settled answer
   (`:usage-settled`), which charge nothing but end a budget that is spent."
  []
  (when-let [{:keys [room wallet]} (monetary-payer)]
    (letfn [(spent? [w]
              (and (<= (wallet-left {:room room :wallet w}) 0M)
                   (every? spent? (wallet-funding-chain room w))))]
      (spent? wallet))))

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
   again. Under a scope that was granted no money (`:ungranted?`) usage
   that costs, or that has no price (a fake model's apart), is refused
   (`:dvergr.resource.dispatch/insufficient-funds`)."
  ([model usage] (charge-usage! model usage nil))
  ([model usage {:keys [settled? priced usage-incomplete?]}]
   (when (or (map? usage) usage-incomplete?)
     (let [priced (or priced (when (map? usage) (pricing/priced-usage model usage)))]
       ;; work that was granted no money (an observation without a judge's
       ;; grant) made a call that cost: there is no wallet it may be
       ;; charged to, and it is not recorded as if it had been paid
       (when (and (:ungranted? *model-scope*) (map? usage) (not settled?)
                  (not (or (:fake? (registry/get-model model))
                           (and (:priced? priced) (zero? (or (:microdollars priced) 0))))))
         (throw (ex-info (str "A model call that costs needs a grant, and this work was given none"
                              " (an experiment's judge is funded by its :judge option)")
                         {:type :dvergr.resource.dispatch/insufficient-funds :ungranted? true :model model})))
       (when-let [{:keys [calls]} *spend-wallet*]
         (swap! calls conj (cond-> {:model model :usage usage :priced priced}
                             usage-incomplete? (assoc :usage-incomplete? true))))
       ;; charged where no scope is bound too: in a world with its own wallet
       (when (and (map? usage) (not settled?))
         (charge-spend! (or (:microdollars priced) 0)))))))

;; ---------------------------------------------------------------------------
;; Drawing on demand from a funding chain (`allocate-run!` `:draw-from`)

(defn- caused-by?
  "Does `t`'s cause chain carry an `ex-info` of a type in `types`?"
  [types t]
  (loop [t t]
    (cond
      (nil? t) false
      (contains? types (:type (ex-data t))) true
      :else (recur (ex-cause t)))))

(defn draw-id
  "The id of the draw into `wallet` from `source` for draw key `draw-key`
   (a dispatch's id and attempt), try `n`."
  [draw-key wallet source n]
  (stable-id [:dvergr/draw draw-key wallet source n]))

(defn- draw-once!
  "One draw of `amount` microdollars from `source` into `wallet` under `id`,
   leased on `source` while it is open: `:drawn` (also: committed before, or
   committed with its acknowledgement lost), `:insufficient` (Kontor refused
   it: the source holds less) or `:unavailable` (the source is closing or
   sealed). Anything else throws."
  [room source wallet amount id]
  (let [st (funding-store room)
        submit! #(store/-draw-resources! st {:id id
                                             :source (kontor/account-ref source)
                                             :destination (kontor/account-ref wallet)
                                             :resources {microdollars amount}})]
    (if (store/-resource-receipt st id)
      (do (submit!) :drawn)
      (let [handle (try (lifecycle/acquire-lease! room source :draw id)
                        (catch clojure.lang.ExceptionInfo e
                          (if (contains? #{::lifecycle/wallet-closing ::lifecycle/wallet-sealed} (:type (ex-data e)))
                            ::unavailable
                            (throw e))))]
        (if (= ::unavailable handle)
          :unavailable
          (try
            (if handle (lifecycle/fund! handle submit!) (submit!))
            :drawn
            (catch Throwable t
              (cond
                (caused-by? #{:kontor.resource/insufficient} t) :insufficient
                (caused-by? #{:dvergr.resource.seal/violation} t) :unavailable
                ;; committed, its acknowledgement lost (a resolver replays it)
                (store/-resource-receipt st id) :drawn
                :else (throw t)))))))))

(declare top-up!)

(defn- draw-from!
  "Draw `amount` microdollars from `source` into `wallet`, whole: the draws
   made (`[{:id :source :destination :amount}]`), or nil when `source` does
   not cover it. A source that is itself a wallet drawing on demand (a parent
   Run with a chain) first tops itself up from its own chain."
  [room source wallet amount draw-key]
  (let [draw (fn [n] (let [id (draw-id draw-key wallet source n)]
                       [(draw-once! room source wallet amount id)
                        {:id id :source source :destination wallet :amount amount}]))
        [outcome d] (draw 0)]
    (case outcome
      :drawn [d]
      :unavailable nil
      :insufficient
      (when-let [chain (wallet-funding-chain room source)]
        (when-let [upstream (top-up! room source amount chain draw-key)]
          (let [[outcome d] (draw 1)]
            (when (= :drawn outcome) (conj upstream d))))))))

(defn top-up!
  "Make `wallet` (a wallet drawing on demand from funding chain `chain`,
   `allocate-run!` `:draw-from`) hold at least `need` microdollars: when it
   holds less, draw the shortfall from the first wallet of `chain` that
   covers it whole (the shortfall is never split across sources; a source
   that is closing, sealed or short is passed over). Each draw is a conserved
   grant marked as a draw (the wallet's seal returns it), under an id
   derived from `draw-key` (a dispatch's id and attempt): a replay draws
   once. Returns the draws made (`[]` when none was needed), or nil when no
   wallet of the chain covers the shortfall. It takes no lock: its caller
   serializes the reservations it tops up for (`dispatch/reserve-dispatch!`
   holds the wallet's lock); a parent's top-up for its child is not
   serialized with the parent's own reservations, so either may find the
   other took the money and is refused (the child then tries its next
   source)."
  [room wallet need chain draw-key]
  (let [shortfall (- (bigdec need) (wallet-left {:room room :wallet wallet}))]
    (if (pos? shortfall)
      (some #(draw-from! room % wallet shortfall draw-key) chain)
      [])))
