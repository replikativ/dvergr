(ns dvergr.substrate.systems-layer-probe
  "The scenarios of `dvergr.substrate.systems-test` that hold Spindel's
   yggdrasil layer's lifecycle work. The layer's executor is process-wide
   configuration (`ygg/set-executor!`), so these run in a process of their
   own (`-main`, started by the test): holding it there delays no other
   world's cleanup, and nothing has to be restored afterwards. Each scenario
   returns plain data, which `-main` prints for the test to check."
  (:require [datahike.api :as d]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.substrate.systems :as systems]
            [org.replikativ.spindel.core :as spindel]
            [org.replikativ.spindel.yggdrasil :as ygg]
            [yggdrasil.adapters.datahike :as dh-adapter]))

(defn- with-store [f]
  (let [cfg {:store {:backend :memory :id (random-uuid)} :keep-history? true
             :commit-graph? true :schema-flexibility :read}]
    (d/create-database cfg)
    (let [conn (d/connect cfg)]
      (try (f conn)
           (finally (d/release conn) (d/delete-database cfg))))))

(defn- holding-layer-work
  "Call `(f run-held!)` with the layer's lifecycle work queued instead of
   run; `(run-held!)` runs what is queued on the calling thread and lets
   later work run on a thread of its own (as the layer's default executor
   does)."
  [f]
  (let [held (atom [])
        released? (atom false)
        run-held! (fn []
                    (reset! released? true)
                    (let [[queued _] (reset-vals! held [])] (run! #(%) queued)))]
    (ygg/set-executor! (fn [thunk] (if @released? (future-call thunk) (swap! held conj thunk)) nil))
    (try (f run-held!)
         (finally (run-held!)))))

(defn unregistered-before-the-layer-drops
  "A system unregistered from a complete world whose layer entry is still
   held: what dvergr answers before and after the layer drops the world."
  []
  (with-store
    (fn [conn]
      (let [w (rctx/world)]
        (holding-layer-work
         (fn [run-held!]
           (systems/register! w (dh-adapter/create conn {:system-name "room-msgs-x"}) :msgs)
           (spindel/release-world! w)
           (let [complete? (spindel/await-complete w 10000 false)
                 layer-held? (contains? (ygg/systems w) "room-msgs-x")
                 unregistered? (systems/unregister! w "room-msgs-x")
                 window {:complete? complete?
                         :layer-held? layer-held?
                         :unregistered? unregistered?
                         :has? (systems/has? w "room-msgs-x")
                         :metas (systems/metas w)
                         :system? (some? (systems/system w "room-msgs-x"))
                         :second-unregister (systems/unregister! w "room-msgs-x")
                         :absent-unregister (systems/unregister! w "room-msgs-absent")
                         :remembered (get @#'systems/unregistered w)}]
             (run-held!)
             (assoc window
                    :metas-after (systems/metas w)
                    :remembered-after (get @#'systems/unregistered w)))))))))

(defn- stale-snapshot-race
  "Unregister a system from a complete world whose layer entry the held
   executor keeps; then caller A reads the layer's systems and is held right
   after that read while the layer drops the world and caller B queries it
   (B is let through, or found waiting for A); then A goes on. Returns
   `{:paused? … :a-result …}`, A's result of `(a-op w sid)`."
  [conn a-op]
  (let [w (rctx/world)
        sid "room-msgs-x"
        systems ygg/systems
        a-thread (atom nil)
        paused (promise)
        gate (promise)
        a-result (promise)]
    (holding-layer-work
     (fn [run-held!]
       (try
         (systems/register! w (dh-adapter/create conn {:system-name sid}) :msgs)
         (spindel/release-world! w)
         (let [complete? (spindel/await-complete w 10000 false)
               unregistered? (systems/unregister! w sid)]
           (with-redefs [ygg/systems (fn [w']
                                       (let [r (systems w')]
                                         (when (identical? (Thread/currentThread) @a-thread)
                                           (deliver paused true)
                                           (deref gate 10000 nil))
                                         r))]
             (let [a (Thread. #(deliver a-result (a-op w sid)))]
               (reset! a-thread a)
               (.start a)
               (let [paused? (deref paused 10000 ::timeout)]
                 ;; the layer drops the world while A holds its snapshot
                 (run-held!)
                 (let [b (Thread. #(systems/metas w))
                       deadline (+ (System/currentTimeMillis) 10000)]
                   (.start b)
                   (loop []
                     (when-not (or (= Thread$State/TERMINATED (.getState b))
                                   (= Thread$State/BLOCKED (.getState b))
                                   (> (System/currentTimeMillis) deadline))
                       (Thread/sleep 5)
                       (recur)))
                   (deliver gate true)
                   (.join b 10000))
                 (.join a 10000)
                 {:complete? complete?
                  :unregistered? unregistered?
                  :paused? paused?
                  :a-result (deref a-result 10000 ::timeout)}))))
         (finally (deliver gate true)))))))

(defn stale-snapshots
  "The stale-snapshot race for `metas` and for a second `unregister!`."
  []
  {:metas (with-store #(update (stale-snapshot-race % (fn [w _] (systems/metas w))) :a-result keys))
   :unregister (with-store #(stale-snapshot-race % systems/unregister!))})

(defn -main [& _]
  (let [result {:unregistered-before-the-layer-drops (unregistered-before-the-layer-drops)
                :stale-snapshots (stale-snapshots)}]
    (println (str "PROBE-RESULT " (pr-str result))))
  (shutdown-agents)
  (System/exit 0))
