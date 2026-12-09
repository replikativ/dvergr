(ns dvergr.resource.world
  "The world a charge is made in, as the runtime supplies it.

   Charging follows the world (doc/design/speculation.md, Law 4): a funded
   world carries its wallet in its state. Reading that state needs the
   engine, and the model clients (`dvergr.model.gateway`, `.chat`,
   `.providers`) charge without loading it. So `dvergr.resource` asks this
   namespace, and the runtime installs the provider when it loads
   (`dvergr.runtime.ctx`, the constructor of every Dvergr world, hence of
   every world that can carry a wallet). Without a provider there is no
   charging world: charges go to the bound payer (`dvergr.resource/
   *spend-wallet*`), as for a world without a wallet.

   A provider is a map of functions:
     :charging-world  (fn [])    the world a charge made now is made in, or nil
     :wallet-state    (fn [w])   `[:dvergr/wallet]` of world `w`, or nil
     :world-id        (fn [w])   `w`'s world id
     :next-debit!     (fn [w])   increments the debit ordinal in `w`'s
                                 wallet state and returns it")

(defonce ^:private provider (atom nil))

(defn install!
  "Install the runtime's world provider (see the ns doc). Returns nil."
  [{:keys [charging-world wallet-state world-id next-debit!] :as p}]
  (when-not (and (fn? charging-world) (fn? wallet-state) (fn? world-id) (fn? next-debit!))
    (throw (ex-info "A world provider needs :charging-world, :wallet-state, :world-id and :next-debit!"
                    {:type ::invalid-provider :keys (set (keys p))})))
  (reset! provider p)
  nil)

(defn charging-world
  "The world a charge made now is made in, or nil (no provider: no runtime)."
  []
  (when-let [{f :charging-world} @provider] (f)))

(defn wallet-state
  "The wallet state of world `w`, or nil."
  [w]
  (when w ((:wallet-state @provider) w)))

(defn world-id
  "The world id of `w`."
  [w]
  ((:world-id @provider) w))

(defn next-debit!
  "The next debit ordinal of world `w`'s wallet, recorded in its state."
  [w]
  ((:next-debit! @provider) w))
