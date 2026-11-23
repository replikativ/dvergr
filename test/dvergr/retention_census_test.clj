(ns dvergr.retention-census-test
  "Retention censuses (spec-v2 §11, architecture audit §7): finished work
   leaves nothing behind in process-global tables, and what it ran is
   collectable.

   - the close census over every room-keyed table: closed rooms leave no
     entry, and their worlds are collected;
   - the Run census: finished Runs, a search and a job leave no Run, search,
     job, receipt or token state;
   - the retention census: over many finished attempts the tables stay at
     their size, every attempt's world and the room's world are collected,
     and the heap per attempt stays flat. It runs outside the default suite
     (`^:census`, one -Xmx1g JVM); `dvergr.census.attempts` sets how many
     attempts (default 1000).

   The deterministic measures are table sizes and weak references cleared
   after collection; the heap is a coarse second check. A failing case names
   the tables that still hold what it finished."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.observation :as observation]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.agent.search :as search]
            [dvergr.agent.workflow :as workflow]
            [dvergr.agent.world :as world]
            [dvergr.discourse :as d]
            [dvergr.discourse.commands :as commands]
            [dvergr.jobs :as jobs]
            [dvergr.principal :as principal]
            [dvergr.resource :as resource]
            [dvergr.retention-support :as rs]
            [dvergr.room.registry :as rreg]
            [dvergr.room.store.memory :as memory]
            [dvergr.rooms.facts :as facts]
            [dvergr.runtime.ctx :as rctx]
            [org.replikativ.spindel.v2.core :as v2])
  (:import [java.lang.ref WeakReference]))

(def ^:private wait-ms 30000)

(defn- fresh-room [prefix]
  (d/make-room {:id (keyword (str prefix "-" (random-uuid))) :ctx (rctx/world) :store (memory/make)}))

(defn- eventually [pred]
  (let [deadline (+ (System/nanoTime) (* 1000000 wait-ms))]
    (loop []
      (cond (pred) true
            (> (System/nanoTime) deadline) false
            :else (do (Thread/sleep 20) (recur))))))

(defn- retained
  "The weak references among `refs` whose referent outlived a collection."
  [refs]
  ;; one bounded wait for all of them, then those still there
  (rs/collected? (WeakReference. (Object.)))
  (filterv #(not (rs/collected? %)) refs))

(defn- retained-message [what refs retainers]
  (str (count refs) " " what " retained"
       (when-let [x (some #(.get ^WeakReference %) refs)]
         (let [held (retainers x)]
           (str "; the first is in " held
                (when (every? #(re-find #"\(weak\)" %) held)
                  (str " — no listed table holds it strongly: look for a binding frame kept by a"
                       " thread, a go block or a Datahike writer, or a pending timer or join"
                       " subscription (a heap dump's path to GC roots names it)")))))))

;; ---------------------------------------------------------------------------
;; Attempts: one evaluation whose protocol returns at once, in a discarded
;; Run world

(defn- attempt-kit
  "What `attempt!` needs: a protocol that records a weak reference to each
   attempt's world in `worlds`."
  [worlds]
  (let [protocol (evaluation/make-protocol
                  {:id :retention/at-once
                   :run (fn [{room :room}]
                          (swap! worlds conj (WeakReference. (:ctx room)))
                          {:done true})})]
    {:protocol protocol
     :evaluator (evaluation/make-evaluator
                 {:id :retention/check :observe (fn [{:keys [default]}] default)
                  :verify (fn [_ _] {:checks {:ok? true} :reward 1.0})})
     :env (environment/make-environment
           {:id :retention/env :task :retention :verifier {:id :retention/check :version 1}
            :limits {:timeout-ms wait-ms}
            :world {:isolation :ctx :settlement :discard
                    :protocol (evaluation/protocol-ref protocol)}})
     :team (roster/make-agent (roster/make-roster) {:id :candidate :program {:kind :echo}})}))

(defn- attempt!
  "One finished attempt in `room`: its Attempt row."
  [room {:keys [protocol evaluator env team]}]
  (let [t (binding [v2/*world* (:ctx room)]
            (evaluation/evaluate room team :candidate env evaluator {:protocol protocol}))
        v (v2/value t wait-ms ::timeout)]
    (when (= ::timeout v)
      (throw (ex-info "An attempt did not finish" {:room (:id room)})))
    v))

;; ---------------------------------------------------------------------------
;; The close census over every room-keyed table

(defn- active-room!
  "A room with activity in as many room-keyed tables as a room touches: a
   message, a facts watcher, a finished Run (its world funded from the room's
   ledger), a /plan mode, a model override, and a `:ctx` fork with a message
   of its own. Returns the room and its fork."
  [kit]
  (let [room (fresh-room "close-census")]
    (d/join room (d/echo :echo))
    (d/post! room (d/message :human :echo "hi" nil))
    (facts/watch! room ::census (fn []))
    (attempt! room kit)
    (is (:handled? (commands/execute! "/plan" {:principal principal/local-principal :room room})))
    (swap! commands/model-overrides assoc [(:id room) :echo] "census-model")
    (resource/register-ledger-room! room)
    (let [fork (d/fork-room room {:isolation :ctx})]
      (d/post! fork (d/message :human :echo "in the fork" nil))
      [room fork])))

(defn- closed-rooms
  "Close `n` active rooms; weak references to them and their worlds, and
   what their tables held right after the close."
  [n kit]
  (let [rooms (vec (mapcat (fn [_] (active-room! kit)) (range n)))
        [roots forks] [(take-nth 2 rooms) (take-nth 2 (rest rooms))]]
    (is (every? nil? (mapv #(d/close-room! % {:deadline-ms wait-ms}) roots)) "every room closes")
    ;; the end of a room's world discards its unsettled `:ctx` forks (the
    ;; layer's parent-ended rule), on the layer's executor after the close
    (eventually #(every? (fn [f] (nil? (rreg/lookup (:id f)))) forks))
    {:held (into {} (keep (fn [r]
                            (let [h (into (rs/room-retainers r)
                                          (remove #(re-find #"\(weak\)" %))
                                          (rs/world-retainers (:ctx r)))]
                              (when (seq h) [(:id r) h]))))
                 rooms)
     :forks-gone? (every? #(nil? (rreg/lookup (:id %))) forks)
     :rooms (mapv #(WeakReference. %) rooms)
     :worlds (mapv #(WeakReference. (:ctx %)) rooms)}))

(deftest closing-rooms-empties-every-room-table
  (let [worlds (atom [])
        {:keys [held forks-gone? rooms] room-worlds :worlds} (closed-rooms 3 (attempt-kit worlds))]
    (is forks-gone? "the end of each room's world discarded its fork")
    (is (= {} held) "no room-keyed table holds a closed room (room id -> tables)")
    (let [r (retained room-worlds)]
      (is (empty? r) (retained-message "closed room worlds" r rs/world-retainers)))
    (let [r (retained rooms)]
      (is (empty? r) (retained-message "closed rooms" r rs/room-retainers)))
    (let [r (retained @worlds)]
      (is (empty? r) (retained-message "Run worlds" r rs/world-retainers)))))

;; ---------------------------------------------------------------------------
;; The Run census

(defn- echo-candidates [{:keys [models]}]
  (let [ids (mapv #(keyword "workflow" (str "echo-" %)) (range (max 1 (count models))))]
    {:team (reduce #(roster/make-agent %1 {:id %2 :prompt "Echo" :tools #{} :program {:kind :echo}})
                   (roster/make-roster {:id :census/search}) ids)
     :ids ids}))

(defn- run-tables
  "The sizes of the process-global Run, search, job, receipt and token
   tables. agent.search/search-members is not one: a search id names one
   set of members for the process's life (ids only)."
  []
  {"agent.run/active" (count (run/active-runs))
   "agent.run/search-reservations" (count @@#'run/search-reservations)
   "agent.run/resume-reservations" (count @@#'run/resume-reservations)
   "agent.run/void-successors" (count @@#'run/void-successors)
   "agent.search/merged-worlds" (count @@#'search/merged-worlds)
   "agent.search/search-locks" (count @@#'search/search-locks)
   "agent.evaluation/held-cleanups" (count @@#'evaluation/held-cleanups)
   "agent.observation/issued-receipts" (count @@#'observation/issued-receipts)
   "principal/run-tokens" (count @@#'principal/run-tokens)
   "jobs/live" (count @@#'jobs/live)
   "resource/ledger-rooms" (count @@#'resource/ledger-rooms)})

(defn- changed [before after]
  (into (sorted-map) (keep (fn [[k v]] (when (not= v (get before k)) [k [(get before k) v]]))) after))

(deftest finished-runs-leave-no-run-state
  (let [worlds (atom [])
        kit (attempt-kit worlds)
        before (run-tables)
        room (fresh-room "run-census")]
    (try
      (testing "Runs: attempts, a search, a job"
        (dotimes [_ 5] (attempt! room kit))
        (with-redefs [workflow/candidates echo-candidates]
          (let [weights (atom [-2.0 -0.1 -1.0])]
            (is (some? (:search/selected
                        (search/search! room {:task "tidy" :attempts 3 :models ["m"]
                                              :weigh (fn [_] (let [w (first @weights)] (swap! weights subvec 1) w))}))))))
        (let [job (jobs/start! room {:kind :workflow} (fn [_] (v2/task :done)))]
          (is (= :completed (:status (jobs/status (:id job) 20000))))))
      (testing "while the room lives, only its ledger entry stays"
        (is (= {"resource/ledger-rooms" [(get before "resource/ledger-rooms")
                                         (inc (get before "resource/ledger-rooms"))]}
               (changed before (run-tables)))
            "table -> [before after]"))
      (finally (d/close-room! room {:deadline-ms wait-ms})))
    (testing "after its close, nothing"
      (is (= {} (changed before (run-tables))) "table -> [before after]"))
    (let [r (retained @worlds)]
      (is (empty? r) (retained-message "Run worlds" r rs/world-retainers)))))

;; ---------------------------------------------------------------------------
;; The retention census

(def ^:private attempts
  (Long/getLong "dvergr.census.attempts" 1000))

(deftest ^:census heap-per-finished-attempt-is-flat
  (let [worlds (atom [])
        kit (attempt-kit worlds)
        warm (fresh-room "retention-warm")
        _ (dotimes [_ 5] (attempt! warm kit))
        _ (d/close-room! warm {:deadline-ms wait-ms})
        _ (reset! worlds [])
        sizes (rs/table-sizes)
        heap (rs/used-heap)
        [room-ref room-world] (let [room (fresh-room "retention-census")]
                                (dotimes [_ attempts] (attempt! room kit))
                                (testing "while the room lives"
                                  (let [grown (changed sizes (rs/table-sizes))]
                                    (is (every? (fn [[_ [a b]]] (= b (inc a))) grown)
                                        (str "after " attempts " attempts, a table has more than the live room's"
                                             " entry (table -> [before after]): " grown)))
                                  (let [r (retained @worlds)]
                                    (is (empty? r) (retained-message "finished attempt worlds" r rs/world-retainers))))
                                (is (nil? (d/close-room! room {:deadline-ms wait-ms})))
                                [(WeakReference. room) (WeakReference. (:ctx room))])]
    (testing "after the room's close"
      (is (= {} (changed sizes (rs/table-sizes))) "table -> [before after]")
      (let [r (retained [room-world])]
        (is (empty? r) (retained-message "room worlds" r rs/world-retainers)))
      (let [r (retained [room-ref])]
        (is (empty? r) (retained-message "rooms" r rs/room-retainers))))
    (testing "the heap (coarse)"
      (let [per-attempt (/ (double (- (rs/used-heap) heap)) attempts)]
        (println "retention census:" attempts "attempts," (long per-attempt) "bytes of heap per attempt")
        ;; the old leak was 1.8 MB per attempt
        (is (< per-attempt (* 16 1024)) (str (long per-attempt) " bytes of heap per finished attempt"))))))
