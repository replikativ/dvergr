(ns dvergr.system.fork-lifecycle-test
  "What a `:ctx` fork owes beyond its layer settlement (port step 5c-2):
   durable fork rows (F6a) and their boot cleanup, fork wallets granted from
   the parent's and returned at merge, discard and stop (B1/B2, conserved),
   stores a fork creates (F8), a runtime rebuilt whole after a refused merge
   (F5), and the close census with forks (L8)."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [dvergr.chat.schema :as chat-schema]
            [dvergr.discourse :as d]
            [dvergr.resource :as resource]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.resource.lifecycle-support :as support]
            [dvergr.resource.recovery :as recovery]
            [dvergr.retention-support :as retention]
            [dvergr.room.registry :as registry]
            [dvergr.room.store :as room-store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.rooms.messages :as msgs]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.rooms :as live]
            [dvergr.rooms.settlement :as settlement]
            [dvergr.substrate.datahike :as sdh]
            [dvergr.substrate.systems :as systems]
            [dvergr.system.db :as sdb]
            [dvergr.system.forks :as forks]
            [dvergr.system.rooms :as srooms]
            [dvergr.test-support :as test-support]
            [kontor.governance :as kontor-governance]
            [kontor.resource :as kontor]
            [org.replikativ.spindel.core :as spindel]
            [yggdrasil.protocols :as yp])
  (:import [java.lang.ref WeakReference]))

(def ^:private usd resource/microdollars)

(defn- ledger-room
  "A room whose store holds a conserved-resource ledger, with `minted`
   microdollars in its root wallet and a KB store `room-kb-ledger`."
  ([minted] (ledger-room minted true))
  ([minted hosted?]
   (let [id (keyword (str "ledger-" (random-uuid)))
         cfg {:store {:backend :memory :id (random-uuid)} :keep-history? true :schema-flexibility :write}
         chat-id (random-uuid)]
     (dh/create-database cfg)
     (let [conn (dh/connect cfg)]
       (chat-schema/ensure-full-schema! conn)
       (dh/transact conn [(merge (chat-schema/create-chat-entity {:id chat-id :title "ledger"})
                                 {:room/slug (room-store/room-id->slug id) :room/type :internal})])
       (resource/install-connection! conn id chat-id)
       (let [w (rctx/world)
             kb (test-support/register-datahike! w "room-kb-ledger")
             slug (name id)
             spec (when hosted?
                    (let [rid (sdb/create-room! {:slug slug :name slug})
                          sid (sdb/register-system! {:type :kb :name slug :scope (str "/" slug "/ledger")})]
                      (sdb/attach! rid sid :owner)
                      {:incarnation rid :registry (sdb/get-conn)
                       :directory (.toFile (java.nio.file.Files/createTempDirectory
                                            "ledger-room-" (make-array java.nio.file.attribute.FileAttribute 0)))
                       :quiescent? (constantly true) :with-fence! sdb/with-publication-fence!
                       :registrations {"room-kb-ledger" {:system-id sid :owned? false
                                                         :release! (constantly nil)}}}))
             room (d/make-room (cond-> {:id id :ctx w :store (datahike-store/make conn)}
                                 spec (assoc :world-spec spec)))]
         (test-support/mint! room {:id (random-uuid) :resources {usd (bigdec minted)}})
         {:room room :conn conn :kb kb :spec spec})))))

(defn- release-ledger! [{:keys [room conn kb spec]}]
  (when spec
    (systems/unload! (:ctx room))
    (sdb/delete-room! (:incarnation spec) [(get-in spec [:registrations "room-kb-ledger" :system-id])])
    (run! #(.delete %) (reverse (file-seq (:directory spec)))))
  (kontor-governance/ungovern! conn)
  (dh/release kb)
  (dh/release conn))

(defn- close-ledger! [{:keys [room] :as ledger}]
  ;; what a test left unsettled; one the layer is discarding already (a
  ;; fork of a closed fork) is left to it and to the parent's end
  (doseq [r (registry/list-rooms) :when (= (:id room) (:parent-id r))]
    (try (d/discard r) (catch clojure.lang.ExceptionInfo _ nil)))
  (d/close-room! room)
  (release-ledger! ledger))

(defn- room-usd [room]
  (get (resource/balance room) usd 0M))

(defn- wallet-usd [room fork]
  (get (resource/balance room (kontor/account-ref (forks/wallet-id (:id (d/fork-handle fork))))) usd 0M))

(defn- row [fork] (sdb/fork-row (:id (d/fork-handle fork))))

(defn- sealed!
  "Wait for `fork`'s wallet's seal: its ledger's close worker seals it once
   the fork's world completed (design v4 §5)."
  [room fork]
  (is (contains? #{:sealed :absent}
                 (:state (lifecycle/await-closed! room (forks/wallet-id (:id (d/fork-handle fork))) 10000)))))

(defn- write-kb! [fork text]
  (systems/edit! (:ctx fork) "room-kb-ledger"
                 (fn [writer] (dh/transact writer [{:datum/text text}]) :ok)))

(deftest a-granted-fork-owns-a-wallet-and-returns-it
  (let [{:keys [room] :as ledger} (ledger-room 10)]
    (try
      (let [fork (d/fork-room room {:isolation :ctx :fork-opts {:grant {usd 3M}}})]
        (testing "one transfer from the parent's wallet into the fork's"
          (is (= 3M (wallet-usd room fork)))
          (is (= 7M (room-usd room)))
          (is (= (spindel/world-id (:ctx fork)) (:world-id (forks/owned-wallet (:ctx fork))))
              "the wallet names the fork's world (B1)")
          (is (nil? (forks/owned-wallet (:ctx room)))))
        (testing "the durable row names the wallet"
          (is (= :funded (get-in (row fork) [:wallet :funding]))))
        (d/merge-room room fork)
        (sealed! room fork)
        (testing "the merge returns the remainder"
          (is (= 0M (wallet-usd room fork)))
          (is (= 10M (room-usd room)))
          (is (= :merged (:status (row fork))) "the row is terminal")))
      (let [fork (d/fork-room room {:isolation :ctx :fork-opts {:grant {usd 4M}}})]
        (d/discard fork)
        (sealed! room fork)
        (is (= 10M (room-usd room)) "the discard returns it too")
        (is (= :discarded (:status (row fork)))))
      (testing "a grant the parent cannot afford discards the fresh fork"
        (is (thrown? Exception (d/fork-room room {:isolation :ctx :fork-opts {:grant {usd 100M}}})))
        (is (empty? (registry/children (:id room))))
        (is (empty? (d/unsettled-forks room)))
        (is (= 10M (room-usd room))))
      (finally (close-ledger! ledger)))))

(deftest budgets-are-conserved-over-fork-merge-discard-and-stop
  ;; spec §11 budget conservation: whatever is forked, merged, discarded or
  ;; stopped, the room's wallet and its forks' wallets sum to what was minted
  (doseq [seed (range 4)]
    (let [rnd (java.util.Random. seed)
          {:keys [room] :as ledger} (ledger-room 100)
          live (atom [])
          total #(+ (room-usd room) (reduce + 0M (map (fn [f] (wallet-usd room f)) @live)))]
      (try
        (dotimes [_ 12]
          (case (.nextInt rnd 4)
            0 (let [g (bigdec (inc (.nextInt rnd 5)))]
                (swap! live conj (d/fork-room room {:isolation :ctx :fork-opts {:grant {usd g}}})))
            1 (when-let [f (first @live)]
                (write-kb! f (str "work " (random-uuid)))
                (d/merge-room room f)
                (sealed! room f)
                (swap! live (comp vec rest)))
            2 (when-let [f (last @live)]
                (d/discard f)
                (sealed! room f)
                (swap! live pop))
            3 (when-let [f (first @live)]
                ;; a stop asks for the close of a fork's wallet: it seals
                ;; once the fork's world completed
                (forks/return! (:id (d/fork-handle f)))))
          (is (= 100M (total)) (str "conserved (seed " seed ")")))
        (doseq [f @live] (d/discard f) (sealed! room f))
        (is (= 100M (room-usd room)))
        (finally (close-ledger! ledger))))))

(deftest a-fork-row-identifies-the-dispatched-versions-and-ends-terminal
  (let [{:keys [room] :as ledger} (ledger-room 1)]
    (try
      (let [fork (d/fork-room room {:isolation :ctx})
            write! sdb/write-fork-row! written (atom [])]
        (write-kb! fork "in the fork")
        (is (nil? (row fork)) "Private edits do not create a mutable branch obligation")
        (let [locator (get-in (settlement/describe (d/fork-handle fork)) [:locators "room-kb-ledger"])]
          (is (every? some? (map locator [:base :version :identity])))
          (is (not= (:base locator) (:version locator)))
          (with-redefs [sdb/write-fork-row! (fn [id r] (swap! written conj r) (write! id r))]
            (d/merge-room room fork))
          (is (= locator (get-in (first @written) [:locators "room-kb-ledger"]))))
        (is (= {:room (:id fork) :parent-room (:id room) :origin-slug (:slug room)}
               (select-keys (row fork) [:room :parent-room :origin-slug])))
        (is (= :world-publication (get-in (first @written) [:plan :kind])))
        (is (= :merged (:status (row fork))))
        (is (= #{"room-kb-ledger"} (set (:done (row fork))))))
      (finally (close-ledger! ledger)))))

(deftest a-store-created-in-a-fork-is-hidden-until-merged
  (let [slug (str "late-" (random-uuid))
        room (registry/lookup (live/create-room! {:slug slug :title slug :parent-id false}))
        id (:room/id (sdb/room-by-slug slug))]
    (try
      (doseq [op [:discard :merge]]
        (let [fork (d/fork-room room {:isolation :ctx})]
          (try
            (let [db (srooms/create-room-db! (:ctx fork) id "scratch" :schema-flexibility :read)]
              (sdh/edit! db (fn [writer] (dh/transact writer [{:x 42}]) :ok))
              (is (nil? (srooms/room-db-conn (:ctx room) id "scratch")))
              (if (= op :discard)
                (do (d/discard fork)
                    (is (empty? (srooms/room-data-dbs id))))
                (do (d/merge-room room fork)
                    (is (= 42 (sdh/with-db! (srooms/room-db-conn (:ctx room) id "scratch")
                                #(dh/q '[:find ?x . :where [_ :x ?x]] %)))))))
            (finally (when (= :open (d/fork-status fork)) (d/discard fork))))))
      (finally (d/close-room! room) (srooms/release-room-stores!)))))

(deftest boot-cleanup-settles-what-a-crash-left
  ;; a crash mid-merge: the row says :settling with nothing landed, a branch
  ;; and a funded wallet exist; nothing of the fork is in the process
  (let [{:keys [room] :as ledger} (ledger-room 10 false)
        kb (systems/system (:ctx room) "room-kb-ledger")
        fork-id (random-uuid)
        scratch (spindel/fork! (:ctx room))
        reports (atom [])]
    (try
      (yp/branch! kb :overlay-crashed)
      (is (contains? (set (yp/branches kb)) :overlay-crashed))
      (sdb/write-fork-row! fork-id {:room :crashed-fork :parent-room (:id room) :origin-slug (:slug room)
                                    :status :open :locators {"room-kb-ledger" {:base nil}} :done #{}})
      (forks/grant! room fork-id (:ctx room) scratch {usd 4M})
      (sdb/write-fork-row! fork-id {:status :settling :operation :merge
                                    :locators {"room-kb-ledger" {:base {:snapshot "x"} :branch :overlay-crashed}}})
      (is (= 6M (room-usd room)))
      ;; the crash: nothing of the fork is left in the process; the next
      ;; boot's ledger recovery seals its wallet
      (support/restart!)
      (recovery/ensure-ledger-recovered! room)
      (let [cleaned (forks/cleanup-fork-rows!
                     {:report! (fn [room-id report] (swap! reports conj [room-id report]))
                      :resolve-system (fn [slug sid]
                                        (when (= slug (:slug room))
                                          [(systems/system (:ctx room) sid) (get (systems/metas (:ctx room)) sid)]))})]
        (is (some #{fork-id} cleaned))
        (is (= [[(:id room) {:fork/id fork-id :status :settling :operation :merge :landed []}]]
               (filterv #(= fork-id (:fork/id (second %))) @reports))
            "the parent room hears which stores landed")
        (is (not (contains? (set (yp/branches kb)) :overlay-crashed)) "exactly the listed branch is gone")
        (is (= 10M (room-usd room)) "the wallet's remainder returned")
        (is (= :cleaned (:status (sdb/fork-row fork-id))))
        (is (not-any? #(= fork-id (:fork/id %)) (sdb/open-fork-rows)) "no resume, nothing left for the next boot"))
      (finally
        (spindel/release-world! scratch)
        (close-ledger! ledger)))))

(deftest a-pre-cut-row-round-trips-and-its-cleanup-retries
  ;; a row as the engine before the namespace cut journaled it: the layer's
  ;; record minus its own (namespace-qualified) keys, so it holds Dvergr
  ;; fields and plain keywords only, and no data reader migration applies.
  ;; An interrupted merge whose first cleanup fails stays open; the next
  ;; boot's cleanup settles it and reports the same landed stores.
  (let [{:keys [room] :as ledger} (ledger-room 10 false)
        kb (systems/system (:ctx room) "room-kb-ledger")
        fork-id (random-uuid)
        pre-cut {:room :crashed-fork :parent-room (:id room) :origin-slug (:slug room)
                 :status :incomplete :operation :merge :plan ["room-kb-ledger"] :done #{"room-kb-ledger"}
                 :locators {"room-kb-ledger" {:base {:snapshot "x"} :branch :overlay-pre-cut}}}
        reports (atom [])
        resolve (fn [slug sid]
                  (when (= slug (:slug room))
                    [(systems/system (:ctx room) sid) (get (systems/metas (:ctx room)) sid)]))]
    (try
      (yp/branch! kb :overlay-pre-cut)
      (sdb/write-fork-row! fork-id pre-cut)
      (is (= (select-keys pre-cut [:status :operation :plan :done :locators])
             (select-keys (sdb/fork-row fork-id) [:status :operation :plan :done :locators]))
          "the durable fields read back as written")
      (let [cleaned (forks/cleanup-fork-rows! {:report! (fn [_ r] (swap! reports conj r))
                                               :resolve-system (fn [& _] (throw (ex-info "store unavailable" {})))})]
        (is (not-any? #{fork-id} cleaned))
        (is (= :incomplete (:status (sdb/fork-row fork-id))) "a failed cleanup leaves the row for the next boot"))
      (let [cleaned (forks/cleanup-fork-rows! {:report! (fn [_ r] (swap! reports conj r)) :resolve-system resolve})]
        (is (some #{fork-id} cleaned))
        (is (= :cleaned (:status (sdb/fork-row fork-id))))
        (is (not (contains? (set (yp/branches kb)) :overlay-pre-cut))))
      (is (= 2 (count (filter #(= {:fork/id fork-id :status :incomplete :operation :merge :landed ["room-kb-ledger"]} %)
                              @reports)))
          "each attempt reports the landed stores")
      (finally (close-ledger! ledger)))))

(deftest boot-cleanup-retries-an-unresolved-branch
  (let [{:keys [room] :as ledger} (ledger-room 1 false)
        sid "room-kb-ledger"
        kb (systems/system (:ctx room) sid)
        fork-id (random-uuid)
        row {:room :crashed-fork :parent-room (:id room) :origin-slug (:slug room)
             :status :abandoned :locators {sid {:branch :orphan}}}]
    (try
      (yp/branch! kb :orphan)
      (sdb/write-fork-row! fork-id row)
      (is (not-any? #{fork-id} (forks/cleanup-fork-rows! {:resolve-system (constantly nil)})))
      (is (= :abandoned (:status (sdb/fork-row fork-id))))
      (is (contains? (set (yp/branches kb)) :orphan))
      (is (not-any? #{fork-id} (forks/cleanup-fork-rows! {:resolve-system (constantly [:uninspectable {:type :kb}])})))
      (is (= :abandoned (:status (sdb/fork-row fork-id))))
      (let [on-orphan (yp/checkout kb :orphan)]
        (try
          (is (not-any? #{fork-id} (forks/cleanup-fork-rows! {:resolve-system (constantly [on-orphan {:type :kb}])})))
          (is (= :abandoned (:status (sdb/fork-row fork-id))))
          (is (contains? (set (yp/branches kb)) :orphan))
          (finally (dh/release (:conn on-orphan)))))
      ;; A prior attempt may already have removed the branch and lost the
      ;; acknowledgement. Its resolved store can confirm absence on retry.
      (yp/delete-branch! kb :orphan)
      (let [resolver (fn [slug system-id]
                       (when (= [(:slug room) sid] [slug system-id])
                         [kb (get (systems/metas (:ctx room)) sid)]))]
        (is (some #{fork-id} (forks/cleanup-fork-rows! {:resolve-system resolver})))
        (is (= :cleaned (:status (sdb/fork-row fork-id)))))
      (finally (close-ledger! ledger)))))

(deftest boot-cleanup-keeps-a-store-whose-grant-the-merge-committed
  ;; a crash after the merge's settlement hook committed the grant of an
  ;; adopted child-only store, before the row ended: the store is the
  ;; parent room's now, and boot must not delete it; a child-only store
  ;; whose grant was never committed is still deleted
  (let [{:keys [room] :as ledger} (ledger-room 1 false)
        fork-id (random-uuid)
        grant (fn [] {:type :data :name "scratch" :scope (str (random-uuid)) :room-id (:id room)})
        adopted (grant)
        pending (grant)
        dropped (atom [])]
    (try
      (srooms/commit-fork-grants! [adopted])
      (sdb/write-fork-row! fork-id {:room :crashed-fork :parent-room (:id room) :origin-slug (:slug room)
                                    :status :settling :operation :merge
                                    :locators {"room-data-adopted" {:base nil :child-only true :meta {:grant adopted}}
                                               "room-data-pending" {:base nil :child-only true :meta {:grant pending}}}
                                    :done #{"room-data-adopted"}})
      (with-redefs [srooms/drop-fork-grant! #(swap! dropped conj %)]
        (is (some #{fork-id} (forks/cleanup-fork-rows! {}))))
      (is (= [pending] @dropped) "only the store no room was granted is deleted")
      (is (sdb/scope-registered? (:scope adopted)) "the adopted store stays registered")
      (is (= :cleaned (:status (sdb/fork-row fork-id))))
      (finally (close-ledger! ledger)))))

(deftest a-daemon-stop-returns-wallets-and-closes-private-workspaces
  ;; F11: a fork and its own fork are abandoned to boot cleanup (the
  ;; outermost first, before any world closes), their runtimes closed and
  ;; their wallets returned
  (let [{:keys [room] :as ledger} (ledger-room 10)]
    (try
      (let [fork (d/fork-room room {:isolation :ctx :fork-opts {:grant {usd 3M}}})
            nested (d/fork-room fork {:isolation :ctx :fork-opts {:grant {usd 1M}}})]
        (write-kb! fork "unsettled work")
        (write-kb! nested "nested unsettled work")
        (let [{:keys [abandoned stuck]} (d/stop-forks!)]
          (is (empty? stuck))
          ;; the stop asks for the closes; the daemon's drain waits for them
          (sealed! room nested)
          (sealed! room fork)
          (is (= 10M (room-usd room)) "the stop returned both wallets (B2)")
          (is (every? d/room-closed? [fork nested]) "their runtimes closed")
          ;; The stop is process-wide; only this test's forks are asserted.
          (is (= #{(:id fork) (:id nested)} (set (filter #{(:id fork) (:id nested)} abandoned))))
          (d/close-room! room)
          (is (= [:discarded :discarded] (mapv (comp :status row) [fork nested])))
          (is (every? #(nil? (get-in (row %) [:locators "room-kb-ledger" :branch])) [fork nested])
              "A clean shutdown leaves no mutable branch to sweep")))
      (finally (close-ledger! ledger)))))

(deftest a-refused-merge-rebuilds-the-whole-runtime
  ;; F5: everything the fork's runtime ran starts again, not only its
  ;; participants: its message projection and whatever else registered
  (let [parent (d/room (keyword (str "rebuilt-" (random-uuid))) (rctx/world))
        fork (d/fork-room parent {:isolation :ctx})
        ticks (atom 0)
        start-ticker! (fn [room]
                        (d/spawn-in! room #(spindel/task (loop [] (swap! ticks inc) (spindel/sleep 5) (recur)))))
        signal (msgs/messages-signal fork)]
    (try
      (start-ticker! fork)
      (d/add-runtime-restart! fork ::ticker start-ticker!)
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"refused for the test"
                            (d/merge-room parent fork {:precheck #(throw (ex-info "refused for the test" {}))})))
      (let [after @ticks]
        (Thread/sleep 100)
        (is (< after @ticks) "the registered part runs again"))
      (d/post! fork (d/message :human nil "after the refusal"))
      (let [deadline (+ (System/currentTimeMillis) 3000)]
        (while (and (not-any? #(= "after the refusal" (:content %)) @signal)
                    (< (System/currentTimeMillis) deadline))
          (Thread/sleep 10)))
      (is (some #(= "after the refusal" (:content %)) @signal) "the message projection folds again")
      (finally
        (d/discard fork)
        (d/close-room! parent)))))

(defn- close-fork-lineage!
  "Close a room with a granted fork, a closed fork and a fork of that fork,
   asserting what the close owes them. Only weak references to the worlds of
   the lineage leave this fn, and no assertion takes a room or a world as an
   operand: Kaocha keeps the operands of every assertion in its history."
  []
  (let [{:keys [room] :as ledger} (ledger-room 5)
        live (d/fork-room room {:isolation :ctx :fork-opts {:grant {usd 2M}}})
        closed (d/fork-room room {:isolation :ctx})
        nested (d/fork-room live {:isolation :ctx})
        forks [live closed nested]
        lineage (mapv :ctx (cons room forks))]
    (try
      (write-kb! live "work")
      (write-kb! nested "nested work")
      (d/close-room! closed)
      (is (nil? (d/close-room! room)))
      (is (= #{:discarded} (into #{} (map d/fork-status) forks)))
      (is (empty? (keep #(registry/lookup (:id %)) forks)))
      (is (= [:discarded nil nil] (mapv (comp :status row) forks))
          "every fork that held something durable has a terminal row; one that held nothing has none")
      (sealed! room live)
      (is (= 5M (room-usd room)) "the wallets returned")
      (is (= [true true true true] (mapv #(spindel/await-complete % 10000 false) lineage))
          "each world of the lineage completes")
      (mapv #(WeakReference. %) lineage)
      (finally (release-ledger! ledger)))))

(deftest closing-a-parent-leaves-no-fork-of-its-lineage
  ;; L8 with forks: after a parent's close every fork row is terminal, every
  ;; world of the lineage completes and nothing keeps one reachable (the
  ;; layer's holder and settlement tables are spindel's:
  ;; yggdrasil-test/completed-lineage-retires-holders-and-settlements)
  (doseq [world (close-fork-lineage!)]
    (is (retention/collected? world)
        (str "a world of the closed lineage is retained; tables holding it: "
             (some-> (.get ^WeakReference world) retention/world-retainers)))))

(deftest boot-recovery-seals-what-a-crash-left-leaves-first
  ;; a crash left two fork rows, a parent fork's and its child fork's whose
  ;; wallet refunds into the parent's; and a terminal row whose wallet was
  ;; never sealed: the ledger's recovery seals all three, the child before
  ;; its parent, and boot cleanup settles the rows
  (let [{:keys [room] :as ledger} (ledger-room 10 false)
        [p c t] (repeatedly 3 random-uuid)
        worlds (atom [])
        world! #(let [w (spindel/fork! (:ctx room))] (swap! worlds conj w) w)]
    (try
      (let [pw (world!) cw (world!) tw (world!)]
        (doseq [[id status] [[p :open] [c :open] [t :open]]]
          (sdb/write-fork-row! id {:room (keyword (str "crashed-" id)) :parent-room (:id room) :origin-slug (:slug room)
                                   :status status :locators {} :done #{}}))
        (forks/grant! room p (:ctx room) pw {usd 4M})
        (forks/grant! room c pw cw {usd 1M})
        (forks/grant! room t (:ctx room) tw {usd 2M})
        (sdb/write-fork-row! t {:status :discarded})
        (is (= 4M (room-usd room)))
        (support/restart!)
        (recovery/ensure-ledger-recovered! room)
        (is (= 10M (room-usd room)) "all three wallets returned")
        (is (every? #(some? (lifecycle/wallet-seal room (forks/wallet-id %))) [p c t]))
        (let [cleaned (forks/cleanup-fork-rows! {})]
          (is (= #{p c} (set (filter #{p c t} cleaned)))))
        (is (= :discarded (:status (sdb/fork-row t))) "the terminal row stays as it was")
        (is (some? (lifecycle/wallet-seal room (forks/wallet-id t)))))
      (finally
        (doseq [w @worlds] (spindel/release-world! w))
        (close-ledger! ledger)))))
