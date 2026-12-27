(ns dvergr.room.capacity
  "HOST: what a room may hold at a time (spec-v2 §7a).

   Money and dispatches are spent (`dvergr.resource`). A capacity is held and
   given back: it has a limit, no balance and no history. A room shares its
   capacities with its forks and with the Runs hired in it.

   `:heap`, the memory that its code keeps, is counted and enforced
   (`dvergr.runtime.memory`). A host can add others (`provide!`), such as what
   the programs of a room hold in processes of their own."
  (:require [clojure.string :as str]
            [dvergr.room.registry :as registry]
            [dvergr.runtime.ctx :as ctx]
            [dvergr.runtime.memory :as memory]
            [replikativ.logging :as log]))

(defonce ^:private providers (atom (sorted-map))) ; {capacity provider}
(defonce ^:private levels (atom {}))              ; {[capacity account] level} as last told
(defonce ^:private listeners (atom {}))

(defn provide!
  "Let rooms hold the capacity `id`, a keyword, nil to end that. `provider` enforces the
   limit and has

     :usage       (fn [account]) `{:held bytes :limit bytes}`, or nil while the account
                  holds nothing or has no limit
     :set-limit!  (fn [account bytes]), nil for its default
     :close!      (fn [account]) when the room closes: end what holds something
     :name        what a room holds, for agents, such as \"Memory of programs\"
     :advice      what to do when little is left

   An account is a string, the same for a room, its forks and its hired Runs
   (`account`). Call `measured!` when what a room holds may have changed."
  [id provider]
  (when (or (= :heap id) (not (keyword? id)))
    (throw (ex-info "Not a name for a capacity of a host" {:type ::id :capacity id})))
  (locking levels
    (swap! providers #(if provider (assoc % id provider) (dissoc % id)))
    (swap! levels (fn [m] (into {} (remove (fn [[[of] _]] (= id of))) m))))
  nil)

(defn account
  "The name of the account that `world` holds capacities on, or nil for a world that
   dvergr did not make."
  [world]
  (some-> (memory/room-key world) str))

(defn- measure
  "What `account` holds of a capacity, nil for nothing, or ::unknown when its provider fails."
  [id {:keys [usage]} account]
  (try (when-let [{:keys [held limit] :as u} (usage account)]
         (when limit
           (assoc u :level (cond (<= limit held) :full (<= (* 0.8 limit) held) :low :else :ok))))
       (catch Throwable t
         (log/warn ::provider "A capacity could not be measured" {:capacity id :error (ex-message t)})
         ::unknown)))

(defn- provided [id provider account]
  (let [m (measure id provider account)] (when-not (= ::unknown m) m)))

(defn- status-in [world]
  (let [account (delay (account world))]
    (not-empty
     (into (or (memory/status world) {})
           (keep (fn [[id p]] (when-let [s (and @account (provided id p @account))] [id s])))
           @providers))))

(defn status
  "`{:heap {:held bytes :limit bytes :level :ok|:low|:full}}` of `room`, with the
   capacities that a host provides beside `:heap`, or nil where nothing can be
   counted (docs: tools-and-sandbox.md)."
  [room]
  (status-in (:ctx room)))

(defn- in-mb [n] (str (Math/round (/ (double n) 1048576)) " MB"))

(defn summary
  "What the room of `world` holds, a line for each capacity, or nil."
  [world]
  (let [more (dissoc (status-in world) :heap)]
    (not-empty
     (str/join "\n" (cond->> (for [[id {:keys [held limit]}] more]
                               (str (:name (@providers id)) ": this room holds " (in-mb held) " of " (in-mb limit)))
                      (memory/summary world) (cons (memory/summary world)))))))

(defn notice
  "What to tell an agent of the room of `world` when little of a capacity is left, or nil."
  [world]
  (let [more (dissoc (status-in world) :heap)]
    (not-empty
     (str/join "\n" (cond->> (for [[id {:keys [held limit level]}] more :when (not= :ok level)
                                   :let [{:keys [name advice]} (@providers id)]]
                               (str name ": this room holds " (in-mb held) " of " (in-mb limit) ". " advice))
                      (memory/notice world) (cons (memory/notice world)))))))

(defn set-limits!
  "Set the limits of `room` named in `limits`, such as `{:heap bytes}`; nil for the
   default. They last as long as the room is loaded: a host that lets people
   set them keeps them and calls this when it opens the room. A room may
   already hold more: then its code can go on and free memory, but not take more."
  [room limits]
  (let [known @providers]
    (when-let [unknown (seq (remove #(or (= :heap %) (known %)) (keys limits)))]
      (throw (ex-info "Unknown capacity" {:type ::unknown :capacities (vec unknown)})))
    (when-let [[id bytes] (first (remove (fn [[_ bytes]] (or (nil? bytes) (pos-int? bytes))) limits))]
      (throw (ex-info "A limit is a positive number of bytes, or nil" {:type ::limit :capacity id :bytes bytes})))
    (doseq [[id bytes] limits]
      (if (= :heap id)
        (memory/set-limit! (:ctx room) bytes)
        (when-let [account (account (:ctx room))] ((:set-limit! (known id)) account bytes)))))
  nil)

(defn- own-world?
  "Not for a fork that works in its parent's world."
  [room]
  (not (identical? (:ctx room) (:ctx (some-> (:parent-id room) registry/lookup)))))

(defn- room-of [world-token]
  (first (registry/list-rooms :where #(and (= world-token (ctx/world-token (:ctx %))) (own-world? %)))))

(defn- close! [{world :ctx :as room}]
  (when (and (own-world? room) (memory/own-account? world))
    (memory/close-account! world)
    (let [account (account world)]
      (doseq [[id {:keys [close!]}] @providers]
        (swap! levels dissoc [id account])
        ;; a room must be able to close
        (try (close! account)
             (catch Throwable t (log/warn ::close "A capacity could not be given back" {:capacity id :error (ex-message t)})))))))

(registry/add-pre-unregister-hook! ::close close!)

(defn- tell! [{:keys [world-token] :as change} fs]
  (when-let [room (room-of world-token)]
    (doseq [[id f] fs]
      (try (f (-> change (dissoc :world-token) (assoc :room room)))
           (catch Throwable t (log/warn ::listener "A listener failed" {:listener id :error (ex-message t)}))))))

(defn measured!
  "For the provider of the capacity `id`: what the room of `world` holds may have changed.
   Tells the listeners of `on-level!` when its level did."
  [id world]
  (when-let [provider (@providers id)]
    (when-let [account (account world)]
      (let [m (measure id provider account)]
        (when-not (= ::unknown m)
          (let [{:keys [level] :as now} (or m {:held 0 :limit nil :level :ok})
                k [id account]
                was (locking levels
                      ;; what a provider said that is no longer there does not count
                      (when (identical? provider (@providers id))
                        (get (first (swap-vals! levels #(if (= :ok level) (dissoc % k) (assoc % k level)))) k :ok)))]
            (when (and was (not= was level))
              (tell! (assoc now :capacity id :was was :world-token (memory/room-key world)) @listeners)))))))
  nil)

(defn on-level!
  "Call `(f {:room :capacity :held :limit :level :was})` on a host thread when
   the level of a loaded room changes, for example to tell its people, and for `:heap`
   when it was measured again after its code ended near the limit. `:low` begins at
   80 % of the limit. `:limit` is nil when the room holds nothing any more. `key` names the listener; `f` nil removes it."
  [key f]
  (swap! listeners #(if f (assoc % key f) (dissoc % key)))
  (memory/on-level! key (when f #(tell! (assoc % :capacity :heap) {key f}))))
