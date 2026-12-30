(ns dvergr.agent.review-test
  "The review stage over retained worlds, with a scripted reviewer: checks
   first (a failed one never asks the reviewer), the verdict, spot checks,
   merges pinned to the reviewed state, escalation and the stored record."
  (:require [datahike.api :as dh]
            [dvergr.catalog.kb-pages-test :as kb-pages]
            [dvergr.system.rooms :as rooms]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [dvergr.agent.review :as review]
            [dvergr.agent.workflow]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.room.store :as store]
            [dvergr.runtime.bus :as bus]
            [dvergr.rooms.history :as history]
            [dvergr.system.forks :as lifecycle]
            [dvergr.resource :as resource]
            [dvergr.test-support :as support]
            [org.replikativ.spindel.stores :as stores]
            [dvergr.model.chat :as model-chat]
            [dvergr.catalog :as catalog]
            [dvergr.catalog.wiki-gen :as gen]
            [dvergr.catalog.wiki-v4 :as v4]
            [dvergr.catalog.workspace]
            [dvergr.discourse :as d]
            [muschel.fs]
            [dvergr.ops :as ops]
            [dvergr.rooms.forks :as forks]
            [dvergr.substrate.systems :as systems]
            [geschichte.repo :as repo]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.principal :as principal]
            [dvergr.substrate.paths :as paths]
            [dvergr.system.db :as sdb]
            [org.replikativ.spindel.core :as spindel]))

(def ^:dynamic *daemon* nil)

(use-fixtures :once
  (fn [f]
    (let [prev-home (paths/home)]
      (paths/set-home! (str (System/getProperty "java.io.tmpdir") "/dvergr-review-test-" (random-uuid)))
      (sdb/reset-conn!)
      (let [dmn (daemon/start! {:agents {}})]
        (try
          (binding [*daemon* dmn] (f))
          (finally
            (try (daemon/stop! dmn) (catch Exception _))
            (sdb/reset-conn!)
            (paths/set-home! prev-home)))))))

(defn- op [k args] (ops/invoke *daemon* principal/local-principal k args))

(defn- texts [m] (into {} (map (fn [[p t]] [p {:text t}])) m))

(defn- room-with-fork
  "A room with `base` files committed, and a fork of it with `changes`
   committed: `[parent fork-id]`."
  [slug base changes]
  (let [room (:id (op :room/create {:title slug :slug slug}))]
    (when (seq base) (op :room/write {:room room :files (texts base)}))
    (let [fork (:id (op :room/fork {:room room}))]
      (when (seq changes) (op :room/write {:room fork :files (texts changes)}))
      [(ops/resolve-room *daemon* room) fork])))

(defn- fork-id [fork] (:id (ops/resolve-room *daemon* fork)))

(defn- scripted
  "A reviewer that returns `verdict` and counts its calls."
  [calls verdict]
  (fn [input] (swap! calls conj input) verdict))

(def ^:private wiki-only
  {:review/checks [:fork/review-tier [:diff/only-paths ["wiki/"]]]
   :review/reviewer {:instructions "Approve faithful wiki updates."}})

(defn- escalations
  "The room's durable escalation messages."
  [room]
  (filter #(= :review/escalated (get-in % [:metadata :kind]))
          (d/messages (ops/resolve-room *daemon* (name (:id room))))))

(defn- raw-write!
  "Write a file into a room's workspace without committing it, as a tool does."
  [room path text]
  (muschel.fs/write-string! (dvergr.catalog.workspace/room-fs (ops/resolve-room *daemon* room)) path text false))

(deftest an-approved-world-is-merged-and-recorded
  (let [[parent fork] (room-with-fork "rv-approve" {"docs/a.md" "A."} {"wiki/a.md" "# A\n"})
        calls (atom [])
        rv (review/review! parent (fork-id fork) wiki-only
                           :reviewer (scripted calls {:review/verdict :approve :review/reasons ["faithful"]})
                           :invoke op)]
    (is (= :merged (:review/decision rv)))
    (is (= 1 (count @calls)))
    (is (= ["wiki/a.md"] (get-in (first @calls) [:review/diff :files])) "the reviewer sees what changed")
    (is (every? :pass? (:review/checks rv)))
    (is (= "# A\n" (get (catalog/read-tree (ops/resolve-room *daemon* (name (:id parent))) "/wiki") "/wiki/a.md")) "the parent has the merged page")
    (is (= [rv] (review/reviews parent)) "the Review is stored in the room")
    (let [[listed] (op :review/list {:room "rv-approve"})]
      (is (= "merged" (:decision listed)))
      (is (= (:review/state-token rv) (:state_token listed)))
      (is (= "approve" (get-in listed [:verdict :review/verdict]))))))

(deftest a-failed-check-escalates-without-asking-the-reviewer
  (let [[parent fork] (room-with-fork "rv-scope" {} {"wiki/a.md" "# A\n" "schedules.edn" "{:every 1}"})
        calls (atom [])
        rv (review/review! parent (fork-id fork) wiki-only
                           :reviewer (scripted calls {:review/verdict :approve}))]
    (is (= :escalated (:review/decision rv)))
    (is (empty? @calls) "the reviewer is never asked")
    (is (= ["schedules.edn"] (get-in (second (:review/checks rv)) [:evidence :outside])))
    (is (some? (ops/resolve-room *daemon* fork)) "the world is kept for a person")
    (let [[m] (escalations parent)]
      (is (= (:review/id rv) (get-in m [:metadata :object :id])) "the message names the Review")
      (is (str/includes? (str (:content m)) "needs a person")))
    (is (instance? dvergr.discourse.Message (last (filter #(= :review/escalated (get-in % [:metadata :kind]))
                                                          (d/log (ops/resolve-room *daemon* (name (:id parent)))))))
        "a room message like any other: conversation listeners see it")
    (is (nil? (get (catalog/read-tree (ops/resolve-room *daemon* (name (:id parent))) "/") "/wiki/a.md")) "nothing merged")
    (is (= 1 (count (op :review/list {:room "rv-scope" :decision "escalated"}))))))

(deftest the-reviewer-can-escalate
  (let [[parent fork] (room-with-fork "rv-esc" {} {"wiki/a.md" "# A\nThe river flows west.\n"})
        rv (review/review! parent (fork-id fork) wiki-only
                           :reviewer (scripted (atom []) {:review/verdict :escalate
                                                          :review/reasons ["contradicts the charter"]}))]
    (is (= :escalated (:review/decision rv)))
    (is (some #{"contradicts the charter"} (:review/reasons rv)))
    (is (= :escalate (get-in rv [:review/verdict :review/verdict])))))

(deftest spot-checks-sample-approved-reviews-deterministically
  (let [id (random-uuid)]
    (is (= (review/spot-checked? id {:rate 0.5 :seed 1}) (review/spot-checked? id {:rate 0.5 :seed 1})))
    (is (not (review/spot-checked? id {:rate 0.0 :seed 1})))
    (is (review/spot-checked? id {:rate 1.0 :seed 1}))
    (let [n (count (filter (fn [_] (review/spot-checked? (random-uuid) {:rate 0.1 :seed 3})) (range 2000)))]
      (is (< 120 n 280) (str n " of 2000 at rate 0.1"))))
  (let [[parent fork] (room-with-fork "rv-spot" {} {"wiki/a.md" "# A\n"})
        rv (review/review! parent (fork-id fork) (assoc wiki-only :review/spot-check {:rate 1.0 :seed 1})
                           :reviewer (scripted (atom []) {:review/verdict :approve}))]
    (is (= :escalated (:review/decision rv)))
    (is (:review/spot-check? rv))))

(deftest a-world-changed-after-review-is-not-merged
  (let [[parent fork] (room-with-fork "rv-race" {} {"wiki/a.md" "# A\n"})
        ;; the world changes while the reviewer reads it
        sneaky (fn [_] (op :room/write {:room fork :files (texts {"wiki/b.md" "# B\n"})})
                 {:review/verdict :approve})
        rv (review/review! parent (fork-id fork) wiki-only :reviewer sneaky :invoke op)]
    (is (= :escalated (:review/decision rv)))
    (is (some #(str/includes? % "changed since") (:review/reasons rv)) (pr-str (:review/reasons rv)))
    (is (nil? (get (catalog/read-tree (ops/resolve-room *daemon* (name (:id parent))) "/") "/wiki/a.md")))))

(deftest on-fail-discard-and-propose
  (testing "a failed check discards the world under :review/on-fail :discard"
    (let [[parent fork] (room-with-fork "rv-discard" {} {"notes.md" "x"})
          rv (review/review! parent (fork-id fork) (assoc wiki-only :review/on-fail :discard)
                             :reviewer (scripted (atom []) {:review/verdict :approve}))]
      (is (= :discarded (:review/decision rv)))
      (is (empty? (escalations parent)))))
  (testing ":review/on-pass :propose leaves the merge to a person"
    (let [[parent fork] (room-with-fork "rv-propose" {} {"wiki/a.md" "# A\n"})
          rv (review/review! parent (fork-id fork) (assoc wiki-only :review/on-pass :propose)
                             :reviewer (scripted (atom []) {:review/verdict :approve}))]
      (is (= :escalated (:review/decision rv)))
      (is (nil? (get (catalog/read-tree (ops/resolve-room *daemon* (name (:id parent))) "/") "/wiki/a.md")))))
  (testing "a spec that names a reviewer needs one"
    (let [[parent fork] (room-with-fork "rv-none" {} {"wiki/a.md" "# A\n"})]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"names a reviewer"
                            (review/review! parent (fork-id fork) wiki-only))))))

(deftest the-wiki-v4-check-scores-the-world
  (let [w (gen/world 1)
        docs (into {} (map (fn [[p t]] [(subs p 1) t])) (gen/documents w))
        wiki (into {} (map (fn [[p t]] [(subs p 1) t])) (v4/reference-wiki w))
        spec {:review/checks [:fork/review-tier [:diff/only-paths ["wiki/"]] :wiki/v4]}]
    (testing "the reference wiki passes and is merged with no reviewer"
      (let [[parent fork] (room-with-fork "rv-v4-good" docs wiki)
            rv (review/review! parent (fork-id fork) spec)]
        (is (= :merged (:review/decision rv)) (pr-str (:review/checks rv)))
        (is (= 1.0 (get-in rv [:review/checks 2 :evidence :reward])))))
    (testing "an unquoted wiki fails the check"
      (let [unquoted (into {} (map (fn [[p t]] [p (str/replace t #"(?m)^> .*\n" "")])) wiki)
            [parent fork] (room-with-fork "rv-v4-bad" docs unquoted)
            rv (review/review! parent (fork-id fork) spec)]
        (is (= :escalated (:review/decision rv)))
        (is (some #{:every-claim-quoted?} (get-in rv [:review/checks 2 :evidence :failed])))))))

(deftest a-reviewer-must-approve-explicitly
  (doseq [[slug reviewer why] [["rv-nil" (fn [_] nil) "no verdict"]
                               ["rv-odd" (fn [_] {:review/verdict :sure}) "no verdict"]
                               ["rv-throw" (fn [_] (throw (ex-info "provider down" {}))) "failed: provider down"]]]
    (let [[parent fork] (room-with-fork slug {} {"wiki/a.md" "# A\n"})
          rv (review/review! parent (fork-id fork) wiki-only :reviewer reviewer)]
      (is (= :escalated (:review/decision rv)) slug)
      (is (some #(str/includes? % why) (:review/reasons rv)) (pr-str (:review/reasons rv)))
      (is (= [rv] (review/reviews parent)) "recorded")
      (is (nil? (get (catalog/read-tree (ops/resolve-room *daemon* (name (:id parent))) "/") "/wiki/a.md"))))))

(deftest uncommitted-files-are-reviewed-and-pinned
  (testing "an uncommitted file under the declared paths is reviewed and merged"
    (let [[parent fork] (room-with-fork "rv-dirty" {} {})]
      (raw-write! fork "/wiki/a.md" "# A\n")
      (let [calls (atom [])
            rv (review/review! parent (fork-id fork) wiki-only :reviewer (scripted calls {:review/verdict :approve}) :invoke op)]
        (is (= :merged (:review/decision rv)) (pr-str rv))
        (is (= ["wiki/a.md"] (get-in (first @calls) [:review/diff :files])))
        (is (= "# A\n" (get (catalog/read-tree (ops/resolve-room *daemon* (name (:id parent))) "/wiki") "/wiki/a.md"))))))
  (testing "an uncommitted write while the reviewer reads is not merged"
    (doseq [[slug invoke] [["rv-dirty-race" op] ["rv-dirty-race-direct" nil]]]
      (let [[parent fork] (room-with-fork slug {} {"wiki/a.md" "# A\n"})
            sneaky (fn [_] (raw-write! fork "/schedules.edn" "{:every 1}") {:review/verdict :approve})
            rv (review/review! parent (fork-id fork) wiki-only :reviewer sneaky :invoke invoke)]
        (is (= :escalated (:review/decision rv)) slug)
        (is (some #(str/includes? % "changed since") (:review/reasons rv)) (pr-str (:review/reasons rv)))
        (is (nil? (get (catalog/read-tree (ops/resolve-room *daemon* (name (:id parent))) "/") "/schedules.edn")))))))

(deftest a-database-change-is-outside-the-declared-paths
  (let [changed? #'review/system-changed?]
    (is (changed? {:summary {:added-datoms 0 :removed-datoms 3}}) "retractions count")
    (is (changed? {:summary {:added-datoms 2}}))
    (is (not (changed? {:summary {:added-datoms 0 :removed-datoms 0}})))
    (is (changed? {:error "diff failed"}))
    (is (changed? {:intents [{:op :book}]}))
    (is (changed? {:something :unknown}) "unclear goes to a person")))

(deftest the-state-token-covers-uncommitted-names-contents-and-modes
  (let [[_ fork] (room-with-fork "rv-token" {} {})
        f #(ops/resolve-room *daemon* fork)
        token #(dvergr.rooms.forks/state-token (f))]
    (raw-write! fork "/wiki/a.md " "one")
    (let [t1 (token)]
      (is (= ["wiki/a.md "] (map :path (dvergr.rooms.forks/uncommitted (f)))) "the exact name, its space kept")
      (raw-write! fork "/wiki/a.md " "two")
      (let [t2 (token)]
        (is (not= t1 t2) "a changed content changes the token")
        (muschel.fs/chmod (dvergr.catalog.workspace/room-fs (f)) "/wiki/a.md " 0755)
        (is (not= t2 (token)) "a changed mode too")))))

(deftest an-escalation-reaches-room-message-listeners
  (let [[parent fork] (room-with-fork "rv-listen" {} {"notes.md" "x"})
        p (ops/resolve-room *daemon* (name (:id parent)))
        seen (promise)]
    (d/on-each-message p (fn [m] (when (= :review/escalated (get-in m [:metadata :kind])) (deliver seen m))))
    (let [rv (review/review! parent (fork-id fork) {:review/checks [[:diff/only-paths ["wiki/"]]]})
          m (deref seen 10000 nil)]
      (is (= :escalated (:review/decision rv)))
      (is (some? m) "on-each-message sees the escalation")
      (is (= (:review/id rv) (get-in m [:metadata :object :id]))))))

(deftest sibling-worlds-reviewed-in-turn-both-merge
  ;; simmis: fork A, review it, post; fork B (it inherits A's Review), review,
  ;; post; merge A, then B. B's merge replayed the inherited Review and failed
  ;; on its unique id, leaving B half-released
  (let [room (:id (op :room/create {:title "rv-sib" :slug "rv-sib"}))
        r #(ops/resolve-room *daemon* room)
        spec {:review/checks [:fork/review-tier] :review/on-pass :propose}
        post! #(d/post! (r) (d/message :someone (d/room-target (r)) % nil {:role :system}))
        a (:id (op :room/fork {:room room}))
        _ (op :room/write {:room a :files (texts {"wiki/a.md" "a\n"})})
        ra (review/review! (r) (fork-id a) spec)
        _ (post! "after A")
        b (:id (op :room/fork {:room room}))
        _ (op :room/write {:room b :files (texts {"wiki/b.md" "b\n"})})
        rb (review/review! (r) (fork-id b) spec)
        _ (post! "after B")]
    (is (:merged (op :room/merge {:room a :expect-state (:review/state-token ra)})))
    (let [original (ops/resolve-room *daemon* b)
          resolve! (fn [{:keys [before target after writer]}]
                     (when (or (repo/read (delay before) "wiki/b.md") (repo/read (delay target) "wiki/b.md"))
                       (throw (ex-info "Addition conflicts" {})))
                     (repo/write! writer "wiki/b.md" (repo/read (delay after) "wiki/b.md"))
                     (repo/stage! writer ["wiki/b.md"])
                     (repo/commit! writer {:message "Review addition"}))
          _ (is (thrown? Exception (forks/prepare! (r) original (:review/state-token rb)
                                                   (fn [_] (throw (ex-info "Refused" {}))))))
          prepared (forks/prepare! (r) original (:review/state-token rb) resolve!)
          rc (review/review! (r) (:id prepared) spec)]
      (is (= {"/wiki/a.md" "a\n"} (catalog/read-tree (r) "/wiki")))
      (is (= (:review/state-token rb) (forks/state-token original)))
      (is (false? (:ok? (forks/merge! prepared :expect-state (:review/state-token rb)))))
      (is (:ok? (forks/merge! prepared :expect-state (:review/state-token rc))))
      (is (= {"/wiki/a.md" "a\n" "/wiki/b.md" "b\n"} (catalog/read-tree (r) "/wiki")))
      (is (= #{(:review/id ra) (:review/id rb) (:review/id rc)} (set (map :review/id (review/reviews (r)))))
          "each Review once")
      (d/discard original))))

(deftest kb-review-reads-the-merge-base-and-composes-with-paths
  (let [room (:id (op :room/create {:title "rv-kb" :slug "rv-kb"}))
        parent (ops/resolve-room *daemon* room)
        rid (:room/id (sdb/room-by-slug "rv-kb"))
        system (:system (first (sdb/systems-for-room-of-type rid :kb)))
        sid (rooms/kb-system-name (:system/scope system))
        registry-id (:system/id system)
        _ (systems/with-canonical!
            (:ctx parent) sid
            (fn [{:keys [conn]}]
              (dh/transact conn kb-pages/schema)
              (dh/transact conn (mapv #(cond-> (update % :db/id + 10000)
                                         (:block/parent %) (update :block/parent + 10000))
                                      kb-pages/fixture))))
        fork-name (:id (op :room/fork {:room room}))
        fork (ops/resolve-room *daemon* fork-name)
        spec {:review/checks [[:diff/only-paths ["wiki/"]]
                              [:diff/only-kb-pages {:system registry-id
                                                    :kinds #{:wiki/atom :wiki/overview :wiki/index}}]]
              :review/on-pass :propose}]
    (systems/with-canonical! (:ctx parent) sid
      #(dh/transact (:conn %) [{:db/id 10300 :S.Page/title "Concurrent notes" :S.Page/kind :note}]))
    (systems/edit! (:ctx fork) sid #(do (dh/transact % [{:db/id 10104 :block/content "<p>Edited</p>" :block/references 10100}]) :ok))
    (let [rv (review/review! parent (:id fork) spec)]
      (is (every? :pass? (:review/checks rv)) (pr-str (:review/checks rv))))
    (systems/edit! (:ctx fork) sid #(do (dh/transact % [{:db/id 10100 :grant/permission :owner}]) :ok))
    (let [rv (review/review! parent (:id fork) spec)]
      (is (not (get-in rv [:review/checks 1 :pass?])))
      (is (= [{:entity 10100 :attribute :grant/permission}]
             (get-in rv [:review/checks 1 :evidence :offenders]))))
    (is (not (:pass? (review/run-check (second (:review/checks spec))
                                       {:fork fork :other-systems ["another-kb"]}))))))

(deftest failed-checks-never-call-the-model-and-revoke-the-token
  (doseq [scoped? [false true]]
    (let [[parent world] (room-with-fork (str "rv-model-check-fails-" scoped?) {} {"schedules.edn" "{}"})
          spec (assoc-in wiki-only [:review/reviewer :model] "claude-haiku-4-5")
          mint principal/mint-run-token!
          token (atom nil)
          caller (cond-> {:principal/delegation "grant"}
                   scoped? (assoc :principal/delegation-scope {:paths ["wiki/"]}))]
      (with-redefs [principal/mint-run-token! (fn [opts] (reset! token (mint opts)))
                    model-chat/chat (fn [& _] (throw (AssertionError. "model must not be called")))]
        (let [reviewer (review/model-reviewer *daemon* parent (fork-id world) spec caller)
              rv (review/review! parent (fork-id world) spec :reviewer reviewer)]
          (is (= :escalated (:review/decision rv)))
          (is (empty? (run/runs parent)))
          (is (= scoped? (some? @token)) "only scoped delegation creates a reviewer principal")
          (is (nil? (principal/run-token-principal @token))))))))

(deftest settlement-enforces-trusted-delegation-on-actual-file-changes
  (doseq [[suffix declared changed expected]
          [["narrow" ["wiki/" "docs/"] "docs/outside.md" :escalated]
           ["root-outside" ["/"] "docs/outside.md" :escalated]
           ["root-inside" ["/"] "wiki/allowed.md" :merged]
           ["boundary" ["/"] "wiki-escape/outside.md" :escalated]]]
    (let [[parent _] (room-with-fork (str "scoped-" suffix) {"docs/base.md" "Base"} {})
          scope {:paths [(if (= "boundary" suffix) "wiki" "wiki/")]}
          token (principal/mint-run-token! {:actor :caller :room (name (:id parent)) :tools #{}
                                            :claims {:principal/delegation "narrow-grant"
                                                     :principal/delegation-scope scope}})
          caller (principal/run-token-principal token)
          requests (atom [])
          dmn (assoc-in *daemon* [:config :auth :authorize]
                        (fn [p request]
                          (when (= :merge (:action request)) (swap! requests conj [p request]))
                          (or (not= :merge (:action request))
                              (and (= :reviewer (:principal/actor p))
                                   (= "narrow-grant" (get-in request [:args :principal/delegation]))
                                   (= scope (get-in request [:args :principal/delegation-scope]))))))]
      (try
        (with-redefs [dvergr.agent.workflow/candidates
                      (fn [_]
                        {:team (roster/make-agent (roster/make-roster {:id :scope/test})
                                                  {:id :echo :prompt "Echo" :tools #{} :sandbox #{}
                                                   :program {:kind :sci
                                                             :source (str "(ns review.write) (defn main [_] (spit "
                                                                          (pr-str (str "/" changed)) " \"Scoped change\"))")
                                                             :entrypoint 'review.write/main :args [] :timeout-ms 30000}})
                         :ids [:echo]})]
          (let [started (dvergr.agent.workflow/start
                         parent {:task "prepare" :principal caller :daemon dmn
                                 :workflow/writes {:repo declared}
                                 :review {:review/checks [] :review/on-pass :merge}})
                rs (spindel/value (:task started))
                [row] ((:finish started) rs)
                rv (:decision row)]
            (is (= expected (:review/decision rv)) (pr-str [suffix (:review/reasons rv) (:review/checks rv)]))
            (is (= (assoc scope :kb {}) (get-in rv [:review/effective-policy :review/write-scope])))
            (is (= {:repo declared} (get-in rv [:review/effective-policy :review/declared-writes])))
            (is (= scope (get-in rv [:review/effective-policy :review/delegation-scope])))
            (is (= scope (:review/delegation-scope rv)))
            (is (= (assoc scope :kb {}) (:review/write-scope rv)))
            (is (= (if (= :merged expected) {"/wiki/allowed.md" "Scoped change"} {})
                   (catalog/read-tree parent "/wiki")))
            (is (= {"/docs/base.md" "Base"} (catalog/read-tree parent "/docs")))
            (when (= :merged expected)
              (is (some #(= :reviewer (get-in % [0 :principal/actor])) @requests)))))
        (finally (principal/revoke-run-token! token))))))

(deftest pending-mounts-count-even-when-the-committed-diff-is-empty
  (let [rev {:diff {} :pending-repositories {"plans" 2}}
        ctx (with-redefs [dvergr.rooms.forks/uncommitted (constantly [{:path "wiki/index.md"}])]
              (assoc (#'review/changed-files {} rev) :review rev))]
    (is (= {:pass? false :evidence {:other-systems ["plans"]}}
           (review/run-check [:diff/only-paths ["wiki/"]] ctx)))
    (is (= {:pass? false :evidence {:files 3 :max 2}}
           (review/run-check [:diff/max-files 2] ctx)))
    (is (:pass? (review/run-check [:diff/max-files 3] ctx)))))

(deftest interrupted-import-is-replayed-only-for-the-landed-decision
  (doseq [write? [false true]]
    (let [[parent id] (room-with-fork (str "rv-history-" write?) {} (when write? {"wiki/h.md" "hello"}))
          child (ops/resolve-room *daemon* id)
          fid (:id (d/fork-handle child))
          _ (support/mint! parent {:id (random-uuid) :resources {resource/microdollars 3M}})
          _ (lifecycle/grant! parent fid (:ctx parent) (:ctx child) {resource/microdollars 1M})
          wallet (:wallet (sdb/fork-row fid))
          m (d/post! child (d/message :operator nil "first"))
          reply (d/post! child (into {:type :agent/reply} (d/message :helper nil "second" (:id m))))
          ids #{(:id m) (:id reply)}
          imported #(filterv (comp ids :id) (d/log parent))
          append! bus/append-log!
          write-row! sdb/write-fork-row!]
      (is (thrown? Exception (history/capture parent fid [(assoc m :content (atom 0))])))
      (is (= :funded (:funding wallet)))
      (with-redefs [d/fork-merged! (fn [& _] (throw (ex-info "interrupted before import" {})))
                    sdb/write-fork-row! (fn [i row]
                                          (write-row! i row)
                                          (when (and (= i fid) (= :history-only (get-in row [:plan :kind]))
                                                     (= :settling (:status row)))
                                            (throw (ex-info "lost dispatch ack" {}))))]
        (is (false? (:ok? (forks/merge! child)))))
      (let [{:keys [plan status]} (sdb/fork-row fid)]
        (is (= :settling status))
        (is (= (if write? :world-publication :history-only) (:kind plan)))
        (is (= 2 (count (get-in plan [:history :entries]))))
        (is (empty? (imported)))
        (with-redefs [sdb/open-fork-rows (fn [] [(assoc-in (sdb/fork-row fid) [:plan :room 1] (random-uuid))])]
          (is (= [] (lifecycle/cleanup-fork-rows! {})) "another incarnation cannot accept this history")
          (is (empty? (imported))))
        (with-redefs [sdb/open-fork-rows (fn [] [(sdb/fork-row fid)])]
          (with-redefs [bus/append-log! (fn [b entries]
                                          (append! b (take 1 entries))
                                          (throw (ex-info "interrupted mid-import" {})))]
            (is (= [] (lifecycle/cleanup-fork-rows! {}))))
          (is (= [(:id m)] (mapv :id (imported))))
          (is (= [fid] (lifecycle/cleanup-fork-rows! {})))))
      (is (= [m reply] (imported)))
      (is (= [:user/message :agent/reply] (mapv :type (imported))))
      (is (= ids (set (map :id (store/-list-messages (:store parent) (d/conversation-id parent)
                                                     {:message-ids (vec ids)})))))
      (is (every? bus/history? (imported)))
      (is (record? (first (imported))))
      (is (not (record? (second (imported)))))
      (is (= :cleaned (:status (sdb/fork-row fid))))
      (is (nil? (get-in (sdb/fork-row fid) [:plan :history])))
      (is (= wallet (:wallet (sdb/fork-row fid))))
      (is (:ok? (forks/merge! child)) (some-> (d/fork-handle child) :state deref :hook-error ex-message))
      (is (= [m reply] (imported))))))

(deftest interrupted-merge-waits-for-its-one-retained-holder
  (let [[_ id] (room-with-fork "rv-interrupt" {} {"wiki/h.md" "hello"})
        child (ops/resolve-room *daemon* id)
        retain! stores/retain!
        entered (promise)
        gate (promise)
        done (promise)
        worker (Thread. (bound-fn []
                          (let [result (forks/merge! child)]
                            (deliver done [result (.isInterrupted (Thread/currentThread))]))))]
    (with-redefs [stores/retain! (fn [delta]
                                   (if (identical? worker (Thread/currentThread))
                                     (do (deliver entered (retain! delta)) gate)
                                     (retain! delta)))]
      (.start worker)
      (let [underlying (deref entered 10000 nil)]
        (when (is (some? underlying))
          (try
            (.interrupt worker)
            (is (= :pending (deref done 100 :pending)))
            (finally (deliver gate @underlying)))
          (let [[outcome interrupted?] (deref done 15000 nil)]
            (is (:ok? outcome) (pr-str outcome))
            (is interrupted?)
            (is (= :deleted (:status (stores/await-closed (stores/close! (:holder @gate)) 2000))))))))
    (.join worker 5000)
    (is (not (.isAlive worker)))))

(deftest an-uncertain-history-commit-needs-an-exact-receipt-before-live-recovery
  (let [[parent id] (room-with-fork "rv-unknown-history" {} {})
        child (ops/resolve-room *daemon* id)
        fid (:id (d/fork-handle child))
        message (d/post! child (d/message :helper nil "pending"))
        imports #(count (filter (fn [entry] (= (:id message) (:id entry))) (d/log parent)))
        write! sdb/write-fork-row!
        read! sdb/fork-row
        attempts (atom 0)
        confirms (atom 0)
        confirm! (fn [row observations]
                   (swap! confirms inc)
                   (and (= fid (:fork/id row)) (= :history-only (get-in row [:plan :kind]))
                        (= {} observations)))]
    (with-redefs [sdb/write-fork-row! (fn [i row]
                                        (write! i row)
                                        (when (and (= i fid) (= :history-only (get-in row [:plan :kind]))
                                                   (= :settling (:status row)))
                                          (swap! attempts inc)
                                          (throw (ex-info "Lost ACK" {}))))
                  sdb/fork-row (fn [i]
                                 (if (and (= i fid) (pos? @attempts))
                                   (throw (ex-info "Readback unavailable" {}))
                                   (read! i)))]
      (is (false? (:ok? (forks/merge! child)))))
    (is (= :incomplete (d/fork-status child)))
    (doseq [row [nil (assoc-in (read! fid) [:plan :room 1] (random-uuid))]]
      (with-redefs [sdb/fork-row (constantly row)]
        (is (thrown? Exception (d/reconcile-merge! child confirm!)))))
    (is (zero? @confirms))
    (is (thrown? Exception (d/reconcile-merge! child (constantly false))))
    (is (= :incomplete (d/fork-status child)))
    (is (zero? (imports)))
    (is (:complete? (d/reconcile-merge! child confirm!)))
    (is (= 1 @attempts @confirms (imports)))
    (is (= :merged (:status (read! fid))))))
