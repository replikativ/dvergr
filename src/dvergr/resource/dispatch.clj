(ns dvergr.resource.dispatch
  "Dispatch reservations and admissions: the ledger commands of one governed
   model call, their settlement and their owner's reconciliation, through
   the lease API of `dvergr.resource.lifecycle`."
  (:require [dvergr.model.image-content :as image-content]
            [dvergr.model.registry :as registry]
            [dvergr.resource :as resource]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.room.store :as store]
            [kontor.resource.identity :as kontor]
            [replikativ.logging :as log])
  (:import [java.nio.charset StandardCharsets]
           [java.util UUID]))

(defn- stable-id [value]
  (UUID/nameUUIDFromBytes (.getBytes (str value) StandardCharsets/UTF_8)))

;; ---------------------------------------------------------------------------
;; Dispatch reservations (doc/design/runs-as-worlds.md, Budgets as a tree)
;;
;; Admissions cap the number of provider calls, not their cost: a call in
;; flight when the process dies, or a streamed retry, can incur usage that is
;; never charged. A governed call that has a paying wallet therefore reserves
;; a conservative bound of its cost before every dispatch (an HTTP request,
;; or one bounded CLI text call, `dvergr.model.provider/BoundedDirectChat`),
;; under the dispatch's own id, and each reservation is settled once.
;;
;; Which governance applies is the Run's model scope's
;; (`resource/model-scope`): an allocation carrying `model-dispatches` spends
;; one per egress (`:admission?`), and a Run allocated with
;; `{:money-governed? true}` reserves even without that unit, so a
;; microdollars-only Run is bounded by money alone. With `:list-price?` a
;; subscription model (`:list-price-of`) is reserved and settled at its list
;; price model's prices (`charged-model`). A Run that opted into neither and
;; holds microdollars only is not governed: its spend is charged after each
;; call (`resource/charge-spend!`), as before.
;;
;; A money-governed Run with a funding chain (`:draw-from`) tops its wallet
;; up before a reservation it cannot cover: the shortfall is drawn whole from
;; the first wallet of the chain that covers it (`resource/top-up!`), under
;; the wallet's lock, so the Run's reservations in this process neither
;; overdraw nor take each other's draws. When no wallet of the chain covers
;; it, the dispatch is refused before egress (`::insufficient-funds`).
;;
;; - a definitive refusal (an HTTP error status, or refused before it left)
;;   is returned whole at once, so the next attempt can reserve;
;; - the answer, when the provider reported its final usage, consumes that
;;   usage's cost from the reservation and returns the rest to the wallet; a
;;   cost beyond the bound is debited from the wallet (what is left of it);
;; - every other outcome (a broken or truncated stream, an exception, a
;;   crash) is consumed whole.
;;
;; The settlement pays the call: the response says so (`:usage-settled`,
;; `dvergr.model.chat/chat`), and its consumers record its usage without
;; charging it again. A dispatch costs its wallet its usage, or its bound
;; when the outcome is unknown, and a settled reservation keeps nothing.
;; ---------------------------------------------------------------------------

(defn charged-model
  "The model whose prices a dispatch of `model-id` made now reserves and
   settles at: under a list-price scope (`:list-price?`, `resource/model-scope`)
   a subscription model's `:list-price-of`, else `model-id` itself."
  [model-id]
  (or (when (:list-price? resource/*model-scope*)
        (:list-price-of (registry/get-model model-id)))
      model-id))

(defn charged-model-def
  "`model-def` (a registry entry) or, under a list-price scope, its list price
   model's entry (`charged-model`)."
  [model-def]
  (let [charged (charged-model (:id model-def))]
    (if (= charged (:id model-def)) model-def (registry/get-model! charged))))

(defn output-limit
  "The output limit that bounds a dispatch of `model-def` (the executing
   model's registry entry) whose request enforces `requested` (nil when it
   sets none). Under a list-price scope a subscription request without its
   own limit is bounded by the model's `:max-output`. Otherwise only the
   request's own limit counts."
  [model-def requested]
  (or requested
      (when (and (:list-price? resource/*model-scope*) (:list-price-of model-def))
        (:max-output model-def))))

(def ^:dynamic *dispatch-facts*
  "What a dispatch made now calls, for its note (`dispatch-facts`), or nil."
  nil)

(defn dispatch-facts
  "What a dispatch of `model-def` (the executing model's registry entry)
   made now says in its note: the model, the model whose prices it reserves
   and settles at, and whether those are its own (`:billed`) or the list
   price of a subscription's model (`:list`)."
  [model-def]
  (let [charged (charged-model (:id model-def))]
    {:model (:id model-def) :charged-model charged
     :basis (if (= charged (:id model-def)) :billed :list)}))

(def ^:dynamic *dispatch-bound*
  "The microdollars a dispatch made now may cost at most, computed from the
   request (`dispatch-bound`), or nil."
  nil)

(def ^:dynamic *dispatches*
  "An atom of the dispatches of one model call (`[{:id :wallet :amount
   :payer :status :settled?}]`), bound by the caller that settles them."
  nil)

(def dispatch-overhead-tokens
  "Input tokens a provider may add to a request on its own (a tool-use system
   prompt), beyond what the request body says."
  4096)

(def image-tokens
  "Fallback image allowance, in addition to the full serialized body."
  10000)

(defn- content-parts
  "The maps of a request body's content, without what is data to the model
   rather than content the provider reads: a tool call's arguments (`:input`
   of a `tool_use` part, `:arguments`), tool definitions (`:tools`)."
  [body]
  (letfn [(kind [m] (or (:type m) (get m "type")))
          (children [x]
            (cond
              (map? x) (vals (cond-> (apply dissoc x [:tools "tools" :arguments "arguments"])
                               (#{"tool_use" "function_call"} (kind x))
                               (dissoc :input "input")))
              (coll? x) (seq x)))]
    (filter map? (tree-seq coll? children body))))

(def ^:private unbounded-part-types
  "Content parts whose cost their encoded size does not bound: a document's
   extracted text and page images, audio and video by duration."
  #{"document" "file" "input_file" "input_audio" "audio" "video"})

(defn- unbounded-content?
  "Does the request carry content whose cost its body does not show: content
   the provider fetches or keeps itself (a URL that is not a data URL, an
   uploaded file), or a document, audio or video part?"
  [body]
  (some (fn [m]
          (or (some (fn [k] (let [v (get m k)]
                              (and (string? v) (not (.startsWith ^String v "data:")))))
                    [:url "url" :image_url "image_url"])
              (some #(contains? m %) [:file_id "file_id"])
              (contains? unbounded-part-types (or (:type m) (get m "type")))))
        (content-parts body)))

(defn- image-count [body]
  (count (filter (fn [m] (contains? #{"image" "image_url" "input_image"}
                                    (or (:type m) (get m "type"))))
                 (content-parts body))))

(defn- inline-extent
  "Count only the base64 characters in a validated inline image. The MIME
   prefix, JSON syntax, detail and every other byte stay in the text bound."
  [image bounds]
  (when (and (map? image) (string? (:url image)))
    (try
      (let [[part] (image-content/parts [{:type "image_url" :image_url image}])]
        {:bytes (count (:data part))
         :tokens (get bounds (:detail part) (:default bounds))})
      (catch clojure.lang.ExceptionInfo _ nil))))

(defn- inline-images
  "Only direct user content at the transport's image slots. Never discount
   data in tools, arguments, message text, metadata or other providers."
  [body provider bounds]
  (let [messages (case provider
                   :codex-subscription (:input body)
                   :openai (:messages body)
                   nil)]
    (keep #(inline-extent % bounds)
          (for [{:keys [role content type]} (when (vector? messages) messages)
                :when (and (= "user" role) (vector? content)
                           (or (= provider :openai) (= "message" type)))
                part content]
            (case provider
              :codex-subscription (when (= "input_image" (:type part))
                                    {:url (:image_url part) :detail (:detail part)})
              :openai (when (= "image_url" (:type part)) (:image_url part))
              nil)))))

(defn- input-bound [model body body-bytes provider]
  (let [n (image-count body)
        bounds (:image-token-bound model)
        known? (and (pos? n) (map? bounds) (pos-int? (:default bounds))
                    (every? pos-int? (vals bounds))
                    (= (:model body) (or (:base-model model) (:id model)))
                    (#{:openai :codex-subscription} provider))
        images (when known? (inline-images body provider bounds))
        binary (reduce + 0 (map :bytes images))
        fallback (if known? (:default bounds) image-tokens)]
    (+ dispatch-overhead-tokens
       (if (and (< binary body-bytes) (<= (count images) n))
         (+ (- body-bytes binary)
            (reduce + 0 (map :tokens images))
            (* (- n (count images)) fallback))
         (+ body-bytes (* n fallback))))))

(defn- maps-of
  "Every map in request `body`, tool call arguments and tool definitions
   included."
  [body]
  (filter map? (tree-seq coll? #(if (map? %) (vals %) (seq %)) body)))

(defn- requested-cache-writes
  "The cache writes request `body` asks its provider for, as rate keys:
   `:cache-write` for a `cache_control` breakpoint (kept five minutes),
   `:cache-write-1h` for one with `ttl` \"1h\"."
  [body]
  (into #{}
        (keep (fn [m]
                (when-let [control (or (:cache_control m) (get m "cache_control"))]
                  (if (= "1h" (or (:ttl control) (get control "ttl"))) :cache-write-1h :cache-write))))
        (maps-of body)))

(def ^:private standard-tiers
  "Service tiers billed at the registry's rates."
  #{"default" "standard" "standard_only"})

(defn- priority-tier?
  "Does request `body` name a service tier the registry has no rates for
   (`service_tier` other than the standard one)?"
  [body]
  (when (map? body)
    (when-let [tier (or (:service_tier body) (get body "service_tier"))]
      (not (contains? standard-tiers (name tier))))))

(defn incurred-cache-writes
  "The cache-write rates a request to `provider` with `body` can be billed
   at. Anthropic's API writes a cache only where the request asks
   (`requested-cache-writes`). The Claude Code CLI sets its own breakpoints,
   for an hour on a subscription. Every other provider may write a cache on its
   own (Codex's automatic caching) and reports it without a lifetime, so it is
   billed at the five-minute rate (`dvergr.model.pricing/components`)."
  [provider body]
  (case provider
    :anthropic (requested-cache-writes body)
    :claude-code #{:cache-write :cache-write-1h}
    #{:cache-write}))

(defn dispatch-bound
  "A bound, in microdollars, of what a request costs: its `body-bytes` (a
   token is at least one byte, so an upper bound on its text input tokens),
   what a provider adds on its own (`dispatch-overhead-tokens`) and
   an allowance per image. For supported inline images the model's image
   bound replaces the base64 payload. Use the highest input-side rate the
   request can be billed at; plus its enforced output limit `max-output`
   (reasoning included) at the output rate. Prices are USD per million
   tokens, so microdollars per token.

   The rates are those of the band the request can reach
   (`registry/long-context-pricing`: the long band only when its input bound
   is above the threshold). The input-side rate is the input rate, or a cache
   rate above it that the request can incur: cache reads always, cache
   writes as `:cache-writes` says (a set of `:cache-write`,
   `:cache-write-1h`; default `incurred-cache-writes` for `:provider`, default
   the model's own). A request that names a service tier the registry does
   not price (`service_tier`) is bounded at twice that.

   Explicitly zero effective rates across all price bands have a zero
   monetary bound even without an output cap (native subscriptions). Dispatch
   admission still applies. nil when no reliable bound exists:
   missing/invalid prices, or a priced request without an output limit or
   with content whose cost its size does not bound."
  ([model-def body body-bytes max-output]
   (dispatch-bound model-def body body-bytes max-output nil))
  ([model-def body body-bytes max-output {:keys [provider cache-writes]}]
   (let [bands (remove nil? [(:pricing model-def) (get-in model-def [:long-context :pricing])])
         valid-rate? #(and (number? %) (Double/isFinite (double %)) (not (neg? %)))]
     (when (and (map? (:pricing model-def))
                (valid-rate? (get-in model-def [:pricing :input]))
                (valid-rate? (get-in model-def [:pricing :output]))
                (every? map? bands) (every? valid-rate? (mapcat vals bands)))
       (if (every? zero? (vals (registry/highest-pricing model-def)))
         0M
         (when (and (pos-int? max-output) (pos-int? body-bytes) (not (unbounded-content? body)))
           (let [in-tokens (input-bound model-def body body-bytes (or provider (:provider model-def)))
                 long (get model-def :long-context)
                 ;; as `pricing/rates` bills a rate a band does not list: a
                 ;; write at the band's input rate, an hour's at twice it.
                 ;; Each band is completed by itself: the long band is
                 ;; billed alone, so a rate it does not list is its own
                 ;; default, not the base band's listed one
                 complete (fn [band]
                            (let [in (:input band)]
                              (if (number? in)
                                (merge {:cache-read in :cache-write in :cache-write-1h (* 2 in)} band)
                                band)))
                 ;; the long band bills the whole request, input and output
                 {:keys [input output] :as rate-of}
                 (if (and long (> in-tokens (:above long)))
                   (merge-with max (complete (:pricing model-def)) (complete (:pricing long)))
                   (complete (:pricing model-def)))
                 writes (or cache-writes
                            (incurred-cache-writes (or provider (:provider model-def)) body))
                 in-price (apply max input (map rate-of (conj (set writes) :cache-read)))
                 cost (+ (* in-tokens in-price) (* max-output output))]
             (.setScale (bigdec (if (priority-tier? body) (* 2 cost) cost))
                        0 java.math.RoundingMode/CEILING))))))))

(declare dispatch-record)

(defn- note-refused!
  "Record that a dispatch of `payer` (`id`, or one that never got a record)
   was refused before anything was reserved or sent, because no wallet
   covered its bound `amount` (`store/PDispatchNotes`): a refusal is no
   transfer, so only its note lets the Run's statement list it. `facts`:
   the model it would have called (default: the record's). Best effort: the
   refusal stands without it."
  ([id payer amount] (note-refused! id payer amount (:facts (dispatch-record id))))
  ([id {:keys [room wallet run-id]} amount facts]
   (try
     (let [st (resource/resource-store! room)]
       (when (satisfies? store/PDispatchNotes st)
         (store/-note-dispatch! st (merge {:dispatch id :payer wallet :run run-id :bound amount
                                           :at (java.util.Date.) :outcome :refused}
                                          facts))))
     (catch Throwable _ nil))))

(defn whole-wallet-bound
  "The bound of a call that has none of its own (a Claude Code CLI agent
   call of many model turns): all the microdollars the scope Run's wallet
   holds, so the call's cost, settled when it reports its usage, cannot
   exceed the grant. Only a money-governed Run may make such a call
   (`::unbounded-dispatch`); an empty wallet refuses it
   (`::insufficient-funds`, noted with `facts`, the model it would have
   called, so the Run's statement lists the refusal)."
  ([] (whole-wallet-bound nil))
  ([facts]
   (let [{:keys [room run-id money-governed?]} resource/*model-scope*]
     (when-not (and money-governed? room run-id)
       (throw (ex-info "A model call without a cost bound of its own needs a money-governed Run: it reserves the Run's whole grant"
                       {:type ::unbounded-dispatch})))
     (let [left (resource/wallet-microdollars room run-id)]
       (when-not (pos? left)
         (note-refused! (UUID/randomUUID) {:room room :wallet (resource/run-wallet-id run-id) :run-id run-id} nil facts)
         (throw (ex-info "The Run's wallet is empty: nothing covers a call that reserves the whole grant"
                         {:type ::insufficient-funds :bound nil :wallet (resource/run-wallet-id run-id)
                          :run/id run-id :left left})))
       left))))

(def ^:dynamic *dispatch-id* nil)

(defn- current-dispatch []
  (when *dispatches*
    (if *dispatch-id*
      (some #(when (= *dispatch-id* (:id %)) %) @*dispatches*)
      (peek @*dispatches*))))

(defn- update-dispatch! [id f & args]
  (apply swap! *dispatches*
         (fn [records & xs]
           (mapv #(if (= id (:id %)) (apply f % xs) %) records)) args))

(defn- dispatch-record [id]
  (some #(when (= id (:id %)) %) @*dispatches*))

(defn- command-state [key] (keyword (str (name key) "-state")))

(defn- submit-dispatch-command!
  "Retain the exact intent until the ledger acknowledges it. Only Kontor's
   synchronous insufficient-balance rejection proves a definite refusal."
  [id key payer]
  (let [record (dispatch-record id) command (get record key)
        state-key (command-state key)]
    (when (and command (not (#{:acknowledged :refused} (get record state-key))))
      (update-dispatch! id assoc state-key :submitted)
      (try
        (let [st (resource/resource-store! (:room payer))]
          (if (= :reserve-command key)
            (store/-allocate-resource-wallet!
             st {:id (:wallet record) :purpose :reservation :name (str "dispatch " id)
                 :refund-to (:wallet payer)}
             command)
            (store/-transfer-resources! st command)))
        (update-dispatch! id assoc state-key :acknowledged)
        (catch Throwable error
          (when (and (#{:reserve-command :admission-command} key)
                     (= :kontor.resource/insufficient (:type (ex-data error))))
            (update-dispatch! id assoc state-key :refused))
          (throw (ex-info "Model dispatch accounting requires reconciliation"
                          {:type ::dispatch-accounting-failed :dispatch id :phase key} error)))))))

(declare append-dispatch!)

(defn- publish-dispatch!
  "Publish dispatch `record`, after a `:dispatch` lease on each wallet that
   pays it (`payers`): a wallet that is closing refuses it before any effect.
   The record keeps its leases until it settles (`settle-record!`)."
  [record payers]
  (let [leases (reduce (fn [acquired {:keys [room wallet]}]
                         (let [h (try (lifecycle/acquire-lease! room wallet :dispatch (:id record))
                                      (catch Throwable t
                                        (run! lifecycle/release-lease! acquired)
                                        (throw t)))]
                           (cond-> acquired h (conj h))))
                       [] (vals (into {} (map (juxt :wallet identity)) (filter :wallet payers))))
        record (assoc record :leases leases)]
    (try
      (append-dispatch! record)
      record
      (catch Throwable t
        (run! lifecycle/release-lease! leases)
        (throw t)))))

(defn- refuse-root-payer!
  "A governed dispatch or admission whose actual payer is its ledger's Room
   root is refused before any effect: the root never closes, so nothing would
   fence what it pays for."
  [{:keys [room wallet] :as payer}]
  (when (and payer room (resource/root? room wallet))
    (throw (ex-info "A governed model dispatch is not paid by the Room's root wallet"
                    {:type ::room-root-payer :room-id (:id room)}))))

(defn- admission-payer
  "Who pays a dispatch's admission (`admit-model-dispatch!`)."
  []
  (or (resource/current-payer)
      (when-let [{:keys [room run-id]} resource/*model-scope*]
        (when run-id {:room room :wallet (resource/run-wallet-id run-id)}))))

(def reserve-attempts
  "How often a reservation of a Run with a funding chain is drawn for and
   tried: a reservation refused after its draw (another writer, a child's
   grant, took from the wallet meanwhile) draws again."
  3)

(defn- funding-chain
  "The funding chain a reservation from `payer` draws on: the scope's, when
   `payer` is the scope Run's own wallet."
  [payer]
  (let [{:keys [run-id draw-from]} resource/*model-scope*]
    (when (and (seq draw-from) run-id (= (:wallet payer) (resource/run-wallet-id run-id)))
      draw-from)))

(defn- reserve-drawing!
  "Submit dispatch `id`'s reservation of `amount` from `payer`'s wallet,
   first drawing what the wallet lacks from `chain` (`resource/top-up!`),
   under the wallet's lock (`resource/wallet-lock`). Refused before egress
   (`::insufficient-funds`, with the bound and the chain) when no wallet of
   the chain covers the shortfall, or the reservation is refused
   `reserve-attempts` times; its record then counts as refused, so its
   settlement submits nothing."
  [id {:keys [room wallet run-id] :as payer} amount chain]
  (let [refuse! (fn [cause]
                  (update-dispatch! id assoc :reserve-command-state :refused)
                  (note-refused! id payer amount)
                  (throw (ex-info "No wallet of the Run's funding chain covers the dispatch's bound"
                                  {:type ::insufficient-funds :bound amount :draw-from chain
                                   :wallet wallet :run/id run-id
                                   :left (resource/wallet-microdollars room wallet)}
                                  cause)))]
    (locking (resource/wallet-lock wallet)
      (loop [attempt 0]
        (let [draws (resource/top-up! room wallet amount chain [id attempt])]
          (when-not draws (refuse! nil))
          (when (seq draws) (update-dispatch! id update :draws (fnil into []) draws))
          (when-let [error (try (submit-dispatch-command! id :reserve-command payer) nil
                                (catch clojure.lang.ExceptionInfo e e))]
            (cond
              (not= :refused (:reserve-command-state (dispatch-record id))) (throw error)
              (< (inc attempt) reserve-attempts)
              (do (update-dispatch! id dissoc :reserve-command-state) (recur (inc attempt)))
              :else (refuse! error))))))))

(defn- reserve!
  "Publish the reservation identity before submitting its atomic opening grant."
  [{:keys [room wallet] :as payer} amount payers]
  (let [id (UUID/randomUUID)
        reservation (stable-id [:dvergr/reservation id])
        chain (funding-chain payer)
        record {:id id :wallet reservation :amount amount :payer payer :chain chain
                :facts *dispatch-facts* :reserved-at (java.util.Date.)
                :reserve-command {:id (stable-id [:dvergr/reserve id]) :kind :grant
                                  :source (kontor/account-ref wallet)
                                  :destination (kontor/account-ref reservation)
                                  :effective-date (java.util.Date.) :resources {resource/microdollars amount}}}]
    (publish-dispatch! record payers)
    (if chain
      (reserve-drawing! id payer amount chain)
      ;; a grant is a hard ceiling: the ledger refuses, atomically, the
      ;; reservation the wallet does not cover, so of calls made together
      ;; only those the grant covers start
      (try (submit-dispatch-command! id :reserve-command payer)
           (catch clojure.lang.ExceptionInfo e
             (when (= :refused (:reserve-command-state (dispatch-record id)))
               (note-refused! id payer amount))
             (if (= :refused (:reserve-command-state (dispatch-record id)))
               (throw (ex-info "The Run's wallet does not cover the dispatch's bound"
                               {:type ::insufficient-funds :bound amount :wallet wallet
                                :run/id (:run-id payer)
                                :left (resource/wallet-microdollars room wallet)}
                               e))
               (throw e)))))
    (dispatch-record id)))

(defn insufficient-funds?
  "Was `t` caused by a dispatch refused before egress because no wallet
   covered its bound (`::insufficient-funds`): the Run's budget is spent, a
   verdict on how its candidate used it, not a failure of the path to the
   model?"
  [^Throwable t]
  (boolean (some #(= ::insufficient-funds (:type (ex-data %)))
                 (take-while some? (iterate ex-cause t)))))

(defn- dispatch-payer
  "Who pays a dispatch made now: the monetary payer (`resource/monetary-payer`),
   else, in a money-governed scope, the scope's Run wallet: a money-governed
   Run is never left without a payer because no spend wallet is bound."
  []
  (or (resource/monetary-payer)
      (let [{:keys [room run-id money-governed?]} resource/*model-scope*]
        (when (and money-governed? room run-id)
          (or (resource/spend-wallet room run-id)
              (throw (ex-info "A money-governed Run has no microdollar wallet"
                              {:type ::unfunded-dispatch :run/id run-id})))))))

(defn quote-bound
  "Show a reservation and the current payer's own balance. Never draw from
   a funding chain or reveal another wallet. The balance can change."
  [bound]
  (let [result {:reservation-microdollars bound}]
    (if-let [{:keys [room wallet]} (when (and resource/*model-scope*
                                              (not (:ungranted? resource/*model-scope*)))
                                     (dispatch-payer))]
      (let [left (resource/account-microdollars room wallet)]
        (assoc result :wallet-microdollars left :fits-wallet? (<= bound left)))
      result)))

(defn refuse-ungranted!
  "Under a scope that was granted no money (`:ungranted?`: an observation
   without a judge's grant) a model call that costs is refused before it is
   sent, as a call its wallet does not cover is (`insufficient-funds?`,
   with `:ungranted? true`): nothing paid runs outside a grant. `bound` is
   the call's cost bound in microdollars; only a call bounded at nothing (a
   free model) passes, so one without a bound is refused too."
  [bound]
  (when (:ungranted? resource/*model-scope*)
    (when-not (and (number? bound) (zero? bound))
      (throw (ex-info (str "A model call that costs needs a grant, and this work was given none"
                           " (an experiment's judge is funded by its :judge option)")
                      {:type ::insufficient-funds :ungranted? true :bound bound
                       :model (:model *dispatch-facts*)})))))

(defn reserve-dispatch!
  "Begin one governed dispatch before any ledger submission or HTTP entry.
   Zero-price and admission-only calls retain their admission identity too.
   A money-governed scope (`:money-governed?`) always has a payer, so its
   dispatch needs a bound (`::unbounded-dispatch`). A wallet that does not
   cover the bound refuses the dispatch (`::insufficient-funds`); with a
   funding chain (`:draw-from`) what it lacks is drawn first
   (`resource/top-up!`)."
  []
  (resource/require-model-scope!)
  (refuse-ungranted! *dispatch-bound*)
  (when resource/*model-scope*
    (let [payer (dispatch-payer) amount *dispatch-bound*]
      (when payer
        (when-not (and (number? amount) (Double/isFinite (double amount)) (not (neg? amount)))
          (throw (ex-info "A funded model dispatch needs a bound on its cost: a priced model, an output limit, no remote content"
                          {:type ::unbounded-dispatch})))
        (when-not *dispatches*
          (throw (ex-info "A funded model dispatch must be made by a model call that settles it"
                          {:type ::unsettled-dispatch}))))
      (let [payers [(admission-payer) payer]]
        (doseq [p payers] (refuse-root-payer! p))
        (if (and payer (pos? amount))
          (reserve! payer amount payers)
          (when *dispatches*
            (publish-dispatch! {:id (UUID/randomUUID) :amount 0M :payer payer} payers)))))))

(defn dispatch-entered!
  "The next native call may reach the provider. Recovery never enters HTTP."
  []
  (when-let [record (current-dispatch)]
    (update-dispatch! (:id record) assoc :egress-entered? true)))

(defn- refused? [status]
  (or (= :refused status) (and (number? status) (>= status 400))))

(defn- answered?
  "Did the dispatch return an answer: an HTTP success status, or `:answered`
   (a bounded CLI call that returned, `dispatch-status!`)?"
  [status]
  (or (= :answered status) (and (number? status) (< status 300))))

(defn- settlement-plan
  "The settlement of one dispatch record: `:settle` the answer at `cost`
   (consume what it cost from the reservation, return the rest; a cost
   beyond the bound is `:excess`, debited from the wallet), `:release` a
   refused one whole, `:forfeit` anything else whole."
  [{:keys [id wallet amount payer status egress-entered?]} cost final? usage]
  (let [kind (cond (or (not egress-entered?) (refused? status)) :release
                   (and final? (some? cost)) :settle
                   :else :forfeit)
        priced (when (= kind :settle) (max 0M (bigdec cost)))
        consumed (if priced (min amount priced) 0M)
        command (fn [suffix kind destination n]
                  (when (pos? n)
                    {:id (stable-id [suffix id]) :kind kind
                     :source (kontor/account-ref wallet) :destination destination
                     :effective-date (java.util.Date.) :resources {resource/microdollars n}}))]
    {:kind kind :consumed consumed :reported-cost (when final? cost)
     :usage (when (= kind :settle) usage)
     :excess (if priced (- priced consumed) 0M)
     :settle-command (when (pos? consumed)
                       (command :dvergr/settle :consume kontor/sink-account consumed))
     :release-command (when (#{:settle :release} kind)
                        (command :dvergr/release :return (kontor/account-ref (:wallet payer)) (- amount consumed)))
     :forfeit-command (when (= :forfeit kind)
                        (command :dvergr/forfeit :consume kontor/sink-account amount))}))

(defn- dispatch-note [{:keys [id wallet amount payer facts reserved-at settlement excess-paid]}]
  (cond-> (merge facts {:dispatch id :payer (:wallet payer) :run (:run-id payer)
                        :reservation wallet :reserved amount :at reserved-at
                        :outcome (:kind settlement)})
    (:usage settlement) (assoc :usage (:usage settlement))
    (pos? (or (:excess settlement) 0M))
    (assoc :excess (:excess settlement)
           :unpaid (max 0M (- (:excess settlement) (or excess-paid 0M))))))

(def ^:private settlement-keys [:settle-command :release-command :forfeit-command])

(defn- submit-settlement! [{:keys [id payer settlement reserve-command-state note-state] :as r}]
  (when (= :acknowledged reserve-command-state)
    (let [st (resource/resource-store! (:room payer))
          ks (filterv r settlement-keys)
          states (mapv command-state ks)]
      ;; A submitted group must replay as a group. Never fold separately
      ;; submitted legs into one either. An excess needs a later capped
      ;; debit before its note can say how much went unpaid.
      (if (or (= :submitted note-state)
              (and (zero? (:excess settlement)) (not-any? r states)
                   (satisfies? store/PDispatchSettlement st)))
        (let [mark! #(update-dispatch! id merge (zipmap (conj states :note-state) (repeat %)))]
          (mark! :submitted)
          (try
            (store/-settle-dispatch! st (mapv r ks) (dispatch-note r))
            (mark! :acknowledged)
            (catch Throwable error
              (throw (ex-info "Model dispatch accounting requires reconciliation"
                              {:type ::dispatch-accounting-failed :dispatch id :phase :settlement} error)))))
        (doseq [key ks] (submit-dispatch-command! id key payer))))))

(defn- note-dispatch! [{:keys [id payer reserve-command-state note-state] :as r}]
  (when (and (= :acknowledged reserve-command-state) (not= :acknowledged note-state))
    (let [st (resource/resource-store! (:room payer))]
      (when (satisfies? store/PDispatchNotes st)
        (try
          (store/-note-dispatch! st (dispatch-note r))
          (update-dispatch! id assoc :note-state :acknowledged)
          (catch Throwable error
            (throw (ex-info "Model dispatch accounting requires reconciliation"
                            {:type ::dispatch-accounting-failed :dispatch id :phase :note} error))))))))

(defn- settle-record! [id]
  (let [{:keys [payer admission-payer reserve-command reserve-command-state] :as r} (dispatch-record id)]
    (when-not (:settled? r)
      (when (and reserve-command (not= :refused reserve-command-state))
        ;; An unknown outcome replays the same wallet and grant together.
        (submit-dispatch-command! id :reserve-command payer))
      (when (:admission-command r)
        (submit-dispatch-command! id :admission-command admission-payer))
      (when-not (= :refused (:reserve-command-state (dispatch-record id)))
        (submit-settlement! (dispatch-record id))
        ;; the bound was too low (zero, for a record that reserved nothing):
        ;; the provider was paid, so the rest of the cost comes from the
        ;; paying wallet, what is left of it, which first draws what it
        ;; lacks from its funding chain, as a reservation does
        (let [excess (get-in r [:settlement :excess] 0M)]
          (when (and (:wallet payer) (pos? excess)
                     (not= :acknowledged (:excess-state (dispatch-record id))))
            (try
              (let [debit (locking (resource/wallet-lock (:wallet payer))
                            (when-let [draws (some->> (:chain r)
                                                      (#(resource/top-up! (:room payer) (:wallet payer) excess % [id :excess])))]
                              (update-dispatch! id update :draws (fnil into []) draws))
                            (resource/debit-capped! payer (stable-id [:dvergr/settle-excess id]) excess))]
                (update-dispatch! id assoc :excess-state :acknowledged
                                  :excess-paid (or (:charged debit) 0M)))
              (catch Throwable error
                (throw (ex-info "Model dispatch accounting requires reconciliation"
                                {:type ::dispatch-accounting-failed :dispatch id :phase :excess} error)))))))
      (note-dispatch! (dispatch-record id))
      (update-dispatch! id assoc :settled? true)
      ;; settled: its wallets may close
      (run! lifecycle/release-lease! (:leases r)))))

(defn dispatch-status!
  "Record refusal evidence before its fallible refund. A lost refund ACK must
   never turn a known refusal into ambiguous provider spend. `status` is an
   HTTP status, `:refused` (nothing left) or `:answered` (a call without an
   HTTP status, a CLI process, returned its answer)."
  [status]
  (when-let [r (current-dispatch)]
    (when (and (not (:settled? r)) (nil? (:status r)))
      (let [id (:id r)]
        ;; A native HTTP status also acknowledges provider entry. The
        ;; pre-invocation marker remains necessary for response-less failures.
        (update-dispatch! id #(cond-> (assoc % :status status)
                                (number? status) (assoc :egress-entered? true)))
        (when (refused? status)
          (let [plan (settlement-plan (dispatch-record id) nil false nil)]
            (update-dispatch! id #(if (:settlement %) % (merge % plan {:settlement plan}))))
          (settle-record! id))))))

(def ^:dynamic *settled-usage*
  "What the answer a `settle-dispatches!` made now settles reported, for its
   note (`note-dispatch!`), or nil."
  nil)

(defn settle-dispatches!
  "Freeze every unresolved plan before its first ledger submission. Retry
   resumes the original commands, including a partially acknowledged consume
   and return; no record is drained before acknowledgement."
  [cost]
  (when-let [ds *dispatches*]
    (let [records @ds
          usage *settled-usage*
          final (when (some? cost)
                  (:id (last (filter #(answered? (:status %)) records))))]
      (doseq [r records
              :when (and (some? cost) (= :settle (get-in r [:settlement :kind]))
                         (not= (bigdec cost) (bigdec (get-in r [:settlement :reported-cost]))))]
        (throw (ex-info "Dispatch settlement cost changed" {:type ::settlement-conflict :dispatch (:id r)})))
      (swap! ds (fn [rs]
                  (mapv (fn [r]
                          (if (or (:settled? r) (:settlement r)) r
                              (let [plan (settlement-plan r cost (= final (:id r)) usage)]
                                (merge r plan {:settlement plan})))) rs)))
      (doseq [r @ds :when (not (:settled? r))] (settle-record! (:id r))))))

(defn make-dispatch-owner
  "Private host custody for one executor's model calls. No balances live here;
   Kontor remains authoritative. Never put this owner in forkable Room state."
  []
  (atom {:sealed? false :calls {}}))

(def ^:dynamic *dispatch-call* nil)
(def ^:dynamic *dispatch-thread* nil)

(defn reusable-dispatch-call?
  "A conveyed binding is not ownership of its originating call. Raw requests
   on another thread or after that call exits must register a fresh call."
  []
  (boolean
   (and *dispatch-call* (identical? *dispatch-thread* (Thread/currentThread))
        (if-let [owner (:dispatch-owner resource/*model-scope*)]
          (let [call (get-in @owner [:calls *dispatch-call*])]
            (and (= :active (:phase call)) (identical? *dispatches* (:dispatches call))))
          true))))

(defn- append-dispatch! [record]
  (let [owner (:dispatch-owner resource/*model-scope*)]
    (locking (or owner *dispatches*)
      (when (and owner (:sealed? @owner))
        (throw (ex-info "Model dispatch owner is sealed" {:type ::dispatch-owner-sealed})))
      (when (and owner (not (reusable-dispatch-call?)))
        (throw (ex-info "Model dispatch has no live call owner" {:type ::dispatch-call-unowned})))
      (swap! *dispatches* conj record))))

(defn- complete-dispatch-call! [owner id ds]
  (when owner
    (locking owner
      (when (identical? ds (get-in @owner [:calls id :dispatches]))
        (swap! owner update :calls dissoc id)))))

(defn- hold-dispatch-call! [owner id ds error]
  (when owner
    (locking owner
      (when (identical? ds (get-in @owner [:calls id :dispatches]))
        (swap! owner update-in [:calls id] assoc :phase :exited :error error)))))

(defn call-with-dispatch-accounting!
  "Retain a model call before effects and through its physical exit. On error,
   the original owner keeps every unresolved ledger command. This function
   never repeats inference or authorizes another dispatch."
  [f]
  (let [owner (:dispatch-owner resource/*model-scope*)
        id (UUID/randomUUID) ds (atom [])]
    (when owner
      (locking owner
        (when (:sealed? @owner)
          (throw (ex-info "Model dispatch owner is sealed" {:type ::dispatch-owner-sealed})))
        (swap! owner assoc-in [:calls id] {:dispatches ds :phase :active})))
    (binding [*dispatches* ds *dispatch-call* id *dispatch-id* nil
              *dispatch-thread* (Thread/currentThread)]
      (try
        (let [result (f)]
          (settle-dispatches! nil)
          (complete-dispatch-call! owner id ds)
          result)
        (catch Throwable original
          (try
            (settle-dispatches! nil)
            (complete-dispatch-call! owner id ds)
            (catch Throwable reconciliation
                ;; Only now has this thread stopped touching the call. A HOST
                ;; reconciler may claim it after this monotonic handoff.
              (hold-dispatch-call! owner id ds reconciliation)
              (when-not (identical? original reconciliation)
                (.addSuppressed original reconciliation))))
          (throw original))))))

(defmacro with-dispatch-accounting [& body]
  `(call-with-dispatch-accounting! (fn [] ~@body)))

(defn dispatch-accounting-state
  "Read-only process-local acknowledgement facts. A settled answer's usage
   is consumed by its settlement (`:usage-consumption :settled` once no call
   is pending). Missing owner is unknown."
  [owner]
  (if-not owner
    {:reservation-reconciliation :unknown :usage-consumption :not-established}
    (let [{:keys [sealed? calls]} @owner]
      {:admission-sealed? sealed?
       :reservation-reconciliation (if (empty? calls) :complete :pending)
       :usage-consumption (if (empty? calls) :settled :pending)
       :calls (mapv (fn [[id {:keys [phase dispatches error]}]]
                      {:id id :phase phase :error-class (some-> error class .getName)
                       :dispatches (mapv #(select-keys % [:id :wallet :amount :draws :status :egress-entered?
                                                          :reserve-command-state :admission-command-state
                                                          :settle-command-state :release-command-state
                                                          :forfeit-command-state :excess-state :settled?]) @dispatches)}) calls)})))

(defn- reconcile-exited!
  "One pass over `owner`'s calls that exited: each settles
   (`settle-dispatches!`) or is held again with its error. True when no
   call is left."
  [owner]
  (doseq [id (keys (:calls @owner))]
    (when-let [call (locking owner
                      (let [current (get-in @owner [:calls id])]
                        (when (= :exited (:phase current))
                          (swap! owner assoc-in [:calls id :phase] :reconciling)
                          current)))]
      (let [ds (:dispatches call)]
        (binding [*dispatches* ds]
          (try
            (settle-dispatches! nil)
            (complete-dispatch-call! owner id ds)
            (catch Throwable error (hold-dispatch-call! owner id ds error)))))))
  (empty? (:calls @owner)))

(defn reconcile-dispatch-owner!
  "After the executor's physical join: close admission and settle the
   submitted commands of every call that exited, retried with backoff
   (`lifecycle/backoff-ms`, logged every 20) until the Run finish's
   deadline (`lifecycle/*close-await-ms*`). Active conveyed calls are not
   classified as exited. What is left then (a permanently refused
   settlement keeps its record and its dispatch lease) goes to the
   resolver of `wallet` (the Run's) on `room`'s ledger, which keeps
   replaying it; a shutdown stops it and boot recovery forfeits the
   reservation's remainder. Exact ledger commands only, never HTTP or
   consumer usage charging. Returns `:complete` or `:pending`."
  [owner room wallet]
  (if-not owner
    :complete
    (let [until (+ (System/currentTimeMillis) lifecycle/*close-await-ms*)]
      (locking owner (swap! owner assoc :sealed? true))
      (loop [n 1]
        (cond
          (reconcile-exited! owner) :complete

          (>= (System/currentTimeMillis) until)
          (let [handed? (some-> (lifecycle/ledger-of room)
                                (lifecycle/start-resolver! wallet {:attempt! #(reconcile-exited! owner)
                                                                   :describe #(dispatch-accounting-state owner)}))]
            (log/warn ::settlement-unresolved "A dispatch settlement is unresolved at its owner's end: it is replayed, and boot forfeits what a stop leaves" {:wallet wallet :resolver? (boolean handed?) :owes (dispatch-accounting-state owner)})
            :pending)

          :else
          (do (when (zero? (mod n 20))
                (log/warn ::settlement-retrying "A dispatch settlement keeps failing; it is retried" {:wallet wallet :attempts n :owes (dispatch-accounting-state owner)}))
              (try (Thread/sleep (long (lifecycle/backoff-ms n))) (catch InterruptedException _ nil))
              (recur (inc n))))))))

(defn admit-model-dispatch!
  "Spend one admission immediately before native model egress. No read/check/
   write race: Kontor validates the debit atomically. Rejected admission never
   reaches the provider. An admitted failed/ambiguous dispatch is not refunded.
   Each gateway retry has a new identity, not a replay of the previous effect:
   an admission pays for an egress, not for a result, so unlike a spend debit
   (`charge-spend!`) its id is fresh on purpose. A scope whose allocation
   carries no `model-dispatches` (`:admission? false`, a money-governed Run)
   spends none: its cancellation is still checked."
  []
  (resource/require-model-scope!)
  (when-let [{:keys [room run-id cancel?] :as scope} resource/*model-scope*]
    (when (or (.isInterrupted (Thread/currentThread)) (and cancel? (cancel?)))
      (throw (java.util.concurrent.CancellationException. "Model admission cancelled")))
    (when (resource/admission-governed? scope)
      (let [payer (or (resource/current-payer) {:room room :wallet (resource/run-wallet-id run-id)})
            command {:id (UUID/randomUUID) :kind :consume
                     :source (kontor/account-ref (:wallet payer)) :destination kontor/sink-account
                     :resources {resource/model-dispatches 1M}}
            record (current-dispatch)]
        (refuse-root-payer! payer)
        (if (and record (some #(= (:wallet payer) (:wallet %)) (:leases record)))
        ;; the record's lease on this payer covers the admission
          (do (update-dispatch! (:id record) assoc :admission-command command :admission-payer payer)
              (submit-dispatch-command! (:id record) :admission-command payer))
        ;; an egress no record leases: an admission lease of its own, only
        ;; while the payer is open; a sealed payer refuses it
          (resource/lease-command! :admission payer nil
                                   (if record
                                     #(do (update-dispatch! (:id record) assoc :admission-command command :admission-payer payer)
                                          (submit-dispatch-command! (:id record) :admission-command payer))
                                     #(store/-transfer-resources! (resource/resource-store! (:room payer)) command))))))))
