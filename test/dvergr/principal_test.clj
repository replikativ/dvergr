(ns dvergr.principal-test
  "One principal, one authorization check: every op and every registry tool
   declares what it acts on, `ops/invoke` asks the authorizer before it acts,
   a listing shows only what the caller may read, a post never names someone
   else, and a host can add ops and seams without a daemon."
  (:require [clojure.set]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [dvergr.discourse :as d]
            [dvergr.jobs :as jobs]
            [dvergr.ops :as ops]
            [dvergr.principal :as principal]
            [dvergr.room.registry :as rreg]
            [dvergr.room.store.memory :as memory]
            [dvergr.rooms :as rooms]
            [dvergr.orchestration.daemon]
            [dvergr.discourse.commands]
            [dvergr.system.db]
            [dvergr.substrate.paths]
            [dvergr.security.allowlist :as allowlist]
            [dvergr.tools :as tools]
            [dvergr.runtime.ctx :as runtime]
            [org.replikativ.spindel.core :as spindel]))

(def alice {:principal/id "party/alice" :principal/kind :human :principal/scopes #{:dvergr/admin}})
(def bob {:principal/id "party/bob" :principal/kind :human :principal/scopes #{:dvergr/admin}})

;; ---------------------------------------------------------------------------
;; Coverage: what every op and every registry tool acts on

(def ^:private resource-kinds #{:room :agent :job :global})

(deftest every-op-declares-what-it-acts-on
  (doseq [[op {:keys [authz schema]}] (ops/operations)]
    (let [decl (ops/authz-decl op)
          room? (some #(and (vector? %) (= :room (first %))) (rest schema))]
      (testing (str op)
        (is (some? decl) "an :authz, or a :room to derive it from")
        (is (or room? (:resource authz)) "an op without a room declares its resource")
        (is (fn? (:resource decl)))
        (let [action (:action decl)
              a (if (fn? action) (action {}) action)]
          (is (contains? principal/actions a)))
        (is (contains? resource-kinds (first ((:resource decl) {:room "r" :id "i" :job "j"}))))))))

(def ^:private resource-like-keys
  "Argument names that point at something besides the room: an op taking one
   says explicitly what it acts on."
  #{:agent :agents :workflow :source :file :id :fork :parent :job :experiment :scorecard})

(deftest writes-and-ops-naming-other-resources-declare-explicitly
  (doseq [[op {:keys [kind authz schema]}] (ops/operations)]
    (when (= :write kind)
      (is (:action authz) (str op ": a write declares its :authz")))
    (let [ks (set (keep #(when (vector? %) (first %)) (rest schema)))]
      (when (seq (clojure.set/intersection ks resource-like-keys))
        (is (some? authz) (str op " takes " (clojure.set/intersection ks resource-like-keys)
                               ": it declares what it acts on"))))))

(deftest every-registry-tool-is-classified
  ;; a new tool must say what it does to its room: an effect class, or an
  ;; entry in tools/tool-authz (unclassified falls back to :admin, and fails here)
  (doseq [[tname tool] @tools/registry]
    (is (or (contains? tools/tool-authz tname) (some? (tools/effect-classification tool)))
        (str tname " has no classification"))))

(deftest acting-on-a-room-is-never-global
  (testing "an op whose schema names a required room acts on that room"
    (doseq [[op _] (ops/operations)
            :let [entry (some #(when (and (vector? %) (= :room (first %))) %)
                              (rest (ops/malli-schema op)))]
            :when (and entry (not (and (map? (second entry)) (:optional (second entry)))))
            ;; these two create the room their `room` names: there is none to act on yet
            :when (not (#{:room/import :catalog/promote} op))]
      (is (= [:room "r"] ((:resource (ops/authz-decl op)) {:room "r"})) (str op)))))

(deftest every-registry-tool-declares-its-action
  (doseq [[tname tool] @tools/registry]
    (is (contains? principal/actions (tools/tool-action tname tool {})) tname))
  (testing "the REPL and what evaluates code are the room's whole capability"
    (is (= :admin (tools/tool-action "clojure_eval" (get @tools/registry "clojure_eval") {:code "1"})))
    (is (= :admin (tools/tool-action "shell" (get @tools/registry "shell") {:command "ls"}))))
  (testing "a read-only tool reads; an unclassified one is admin (fail closed)"
    (is (= :read (tools/tool-action "read_file" (get @tools/registry "read_file") {:path "/x"})))
    (is (= :admin (tools/tool-action "nobody_knows" {} {}))))
  (testing "a tool call's request names the room it acts on"
    (is (= {:op :tool/read_file :action :read :resource [:room "r"] :resolved {:room "r"}}
           (dissoc (tools/authz-request "read_file" nil {:path "/x"} {:id :r}) :args)))))

;; ---------------------------------------------------------------------------
;; A daemon of two rooms, with a test authorizer

(def ^:dynamic *rooms* nil)

(defn- daemon [authorize]
  {:execution-ctx (:ctx (first *rooms*)) :config {:auth {:authorize authorize}}})

(use-fixtures :each
  (fn [f]
    (let [rooms (volatile! [])]
      (try
        (doseq [id [:authz-open :authz-closed]]
          (vswap! rooms conj (d/make-room {:id id :ctx (runtime/world) :store (memory/make)})))
        (binding [*rooms* @rooms] (f))
        (finally
          (doseq [room @rooms]
            (is (nil? (d/close-room! room)))))))))

(defn- only-open
  "Anyone may list; only Alice reads and writes a room, the open one."
  [p {:keys [resolved resource]}]
  (or (= [:global] resource)
      (and (= "party/alice" (:principal/id p)) (= {:room "authz-open"} resolved))))

(deftest a-denied-call-never-runs
  (let [dmn (daemon only-open)
        ran (atom 0)]
    (with-redefs [d/post! (fn [& _] (swap! ran inc))]
      (testing "the authorizer sees the op, the action and the resolved room"
        (let [seen (atom nil)]
          (ops/invoke {:execution-ctx (:execution-ctx dmn)
                       :config {:auth {:authorize (fn [_ r] (reset! seen r) true)}}}
                      alice :room/post {:room "authz-open" :text "hi"})
          (is (= {:op :room/post :action :write :resource [:room "authz-open"]
                  :resolved {:room "authz-open"}}
                 (dissoc @seen :args)))))
      (reset! ran 0)
      (let [e (try (ops/invoke dmn alice :room/post {:room "authz-closed" :text "hi"}) nil
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (= 403 (ops/error-status e)))
        (is (re-find #"Not authorized" (ex-message e)))
        (is (zero? @ran) "nothing was posted"))
      (is (thrown? clojure.lang.ExceptionInfo
                   (ops/invoke dmn bob :room/post {:room "authz-open" :text "hi"})))
      (testing "the local principal is the process: never asked"
        (ops/invoke (daemon (constantly false)) principal/local-principal
                    :room/post {:room "authz-closed" :text "hi"})
        (is (= 1 @ran))))))

(deftest there-is-no-default-principal
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"needs a principal"
                        (ops/invoke (daemon only-open) nil :room/list {}))))

(deftest a-resolution-that-throws-denies
  (with-redefs [jobs/owner (fn [_] (throw (ex-info "store gone" {})))]
    (let [e (try (ops/invoke (daemon (constantly true)) alice :job/status {:job (str (random-uuid))}) nil
                 (catch clojure.lang.ExceptionInfo e e))]
      (is (= 403 (ops/error-status e)) "fail closed, even under an authorizer that allows all"))))

(deftest a-job-is-read-as-its-owner-and-room
  (let [job (str (random-uuid))
        seen (atom nil)]
    (with-redefs [jobs/owner (fn [_] {:room (first *rooms*) :owner :party/alice})
                  jobs/status (fn [& _] nil)]
      (is (thrown? clojure.lang.ExceptionInfo
                   (ops/invoke (daemon (fn [_ r] (reset! seen r) false)) bob :job/status {:job job})))
      (is (= {:room "authz-open" :owner :party/alice} (:resolved @seen))))))

(deftest room-list-shows-what-the-caller-may-read
  (let [dmn (daemon only-open)
        ids #(set (map :id %))]
    (is (= #{"authz-open"} (ids (ops/invoke dmn alice :room/list {}))))
    (is (= #{} (ids (ops/invoke dmn bob :room/list {}))) "bob reads no room")
    (is (clojure.set/subset? (set (map :slug *rooms*))
                             (ids (ops/invoke dmn principal/local-principal :room/list {})))
        "the local principal sees both fixture rooms")))

;; ---------------------------------------------------------------------------
;; No impersonation

(deftest a-principal-posts-as-itself
  (let [dmn (daemon (constantly true))
        posted (atom [])]
    (with-redefs [d/post! (fn [_ m] (swap! posted conj (:from m)))]
      (ops/invoke dmn alice :room/post {:room "authz-open" :text "hi"})
      (is (= [:party/alice] @posted) "the actor of its id")
      (let [e (try (ops/invoke dmn alice :room/post {:room "authz-open" :text "hi" :as "party/bob"}) nil
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (= 403 (ops/error-status e)) "naming another poster is refused")
        (is (= 1 (count @posted))))
      (testing "the local principal still chooses, defaulting to :mcp"
        (ops/invoke dmn principal/local-principal :room/post {:room "authz-open" :text "hi" :as "local"})
        (ops/invoke dmn principal/local-principal :room/post {:room "authz-open" :text "hi"})
        (is (= [:party/alice :local :mcp] @posted))))))

;; ---------------------------------------------------------------------------
;; A host adds ops and seams, without a daemon

(deftest a-host-registers-an-op-and-its-seams
  (try
    (testing "an op must say what it acts on"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"declares no :authz"
                            (ops/register-op! :host/ping {:doc "ping" :kind :read :schema [:map]
                                                          :impl (fn [_ _] :pong)})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"dvergr's own"
                            (ops/register-op! :room/list {:doc "x" :kind :read :schema [:map]
                                                          :impl (fn [_ _] nil)}))))
    (ops/register-op! :host/ping {:doc "ping" :kind :read :schema [:map [:room :string]]
                                  :impl (fn [_ {:keys [room]}] {:pong room})})
    (is (contains? (ops/operations) :host/ping))
    (principal/configure! {:authorize only-open})
    (let [host {:execution-ctx (:execution-ctx (daemon nil))}]
      (is (= {:pong "authz-open"} (ops/invoke host alice :host/ping {:room "authz-open"})))
      (is (thrown? clojure.lang.ExceptionInfo (ops/invoke host alice :host/ping {:room "authz-closed"}))
          "the process-wide authorizer decides when there is no daemon config"))
    (finally
      (principal/configure! {})
      (ops/unregister-op! :host/ping))))

;; ---------------------------------------------------------------------------
;; Authentication defaults

(deftest the-default-authenticator-takes-credentials-only
  (let [auth principal/default-authenticate]
    (is (principal/local? (auth {:transport :mcp-stdio})) "stdio: its owner spawned it")
    (testing "the local token is the local principal, on every network transport"
      (doseq [t [:mcp-tcp :mcp-http :web]]
        (is (principal/local? (auth {:transport t :bearer "t" :local-token "t"})) (str t))
        (is (nil? (auth {:transport t :bearer "x" :local-token "t"})) (str t ": a wrong token"))
        (is (nil? (auth {:transport t :local-token "t" :remote-addr "127.0.0.1"}))
            (str t ": loopback without a token is nobody"))))
    (testing "where the request comes from grants nothing, a proxy's headers included"
      (is (principal/local? (auth {:transport :web :bearer "t" :local-token "t" :remote-addr "10.1.2.3"
                                   :headers {"x-forwarded-for" "10.9.9.9"}})))
      (is (nil? (auth {:transport :web :remote-addr "127.0.0.1" :headers {"x-forwarded-for" "127.0.0.1"}}))))
    (testing "without :local-token, the home's"
      (is (principal/local? (auth {:transport :web :bearer (principal/local-token)}))))
    (testing "a run token is its agent, pinned; revoked or expired it is nobody"
      (let [t (principal/mint-run-token! {:actor :worker :room "r1" :tools ["read_file"]})
            p (auth {:transport :mcp-tcp :bearer t})]
        (is (= :worker (principal/actor p)))
        (is (not (principal/local? p)))
        (is (= "r1" (:principal/room p)))
        (is (= #{"read_file"} (:principal/tools p)))
        (principal/revoke-run-token! t)
        (is (nil? (auth {:transport :mcp-tcp :bearer t}))))
      (let [t (principal/mint-run-token! {:actor :worker :room "r1" :tools [] :ttl-ms -1})]
        (is (nil? (auth {:transport :mcp-tcp :bearer t})) "expired")))))

(deftest run-token-claims-reach-the-host-authorizer
  (let [claims {:principal/delegation "delegation/1" :principal/run "run/1"
                :host/evidence {:actions #{:merge} :nested [nil false {:x 1}]}}
        t (principal/mint-run-token! {:actor :worker :room "authz-open" :tools ["room_detail"]
                                      :claims claims})
        p (principal/run-token-principal t)
        seen (atom nil)]
    (try
      (is (= claims (select-keys p (keys claims))))
      (is (= :worker (principal/actor p)))
      (is (= :agent (:principal/kind p)))
      (is (empty? (:principal/scopes p)))
      (is (:allow? (principal/decide (daemon (fn [who _] (reset! seen who) true)) p
                                     {:op :room/detail :action :read :resource [:room "authz-open"]
                                      :resolved {:room "authz-open"}})))
      (is (identical? p @seen) "the host sees the principal untouched")
      (finally (principal/revoke-run-token! t)))))

(deftest run-token-claims-cannot-override-authority
  (doseq [k [:principal/id :principal/actor :principal/room :principal/tools
             :principal/kind :principal/scopes :dvergr.principal/local]
          value [nil (get principal/local-principal k)]]
    (testing (str k " with " (pr-str value))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"may not override dvergr authority"
                            (principal/mint-run-token! {:room "r" :tools [] :claims {k value}})))))
  (doseq [claims [[] [:principal/run "run/1"] "claims" false]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"claims must be a map"
                          (principal/mint-run-token! {:room "r" :tools [] :claims claims})))))

(deftest a-run-token-works-in-its-room-only
  (let [t (principal/mint-run-token! {:actor :worker :room "authz-open" :tools ["room_detail"]})
        p (principal/run-token-principal t)]
    (try
      (is (:allow? (principal/decide (daemon (constantly true)) p
                                     {:op :room/detail :action :read :resource [:room "authz-open"]
                                      :resolved {:room "authz-open"}})))
      (is (not (:allow? (principal/decide (daemon (constantly true)) p
                                          {:op :room/detail :action :read :resource [:room "authz-closed"]
                                           :resolved {:room "authz-closed"}})))
          "another room: refused whatever the authorizer says")
      (is (not (:allow? (principal/decide (daemon (constantly true)) p
                                          {:op :room/create :action :write :resource [:global]})))
          "nor anything global")
      (finally (principal/revoke-run-token! t)))))

(deftest local-is-an-identity-not-a-claim
  (let [forged {:principal/id :local :principal/kind :local :principal/scopes #{:dvergr/admin}}]
    (is (principal/local? principal/local-principal))
    (is (principal/local? (assoc principal/local-principal :principal/claims {:x 1})) "it survives assoc")
    (is (not (principal/local? forged)))
    (is (not (principal/local? (select-keys principal/local-principal
                                            [:principal/id :principal/kind :principal/scopes])))
        "nor a copy of its keys")
    (let [e (try (ops/invoke (daemon (constantly true)) forged :room/list {}) nil
                 (catch clojure.lang.ExceptionInfo e e))]
      (is (= 403 (ops/error-status e)) "invoke refuses a principal claiming :local"))))

(deftest a-telegram-sender-is-local-only-as-a-configured-owner
  (let [user {:id 42 :username "alice"}
        auth #(principal/default-authenticate (merge {:transport :telegram :telegram/user %1} %2))]
    (try
      (allowlist/set-strict! false)
      (allowlist/set-users! [])
      (is (nil? (auth user {})) "an open (empty) allowlist identifies nobody")
      (allowlist/set-users! [42])
      (is (= "telegram/42" (:principal/id (auth user {}))) "listed: a principal of its own")
      (is (not (principal/local? (auth user {}))) "never the local one by being listed")
      (is (nil? (auth {:id 7} {})) "not listed: nobody")
      (is (principal/local? (auth user {:telegram/owner? true})) "the configured owner is the operator")
      (finally (allowlist/set-users! []) (allowlist/set-strict! false)))))

(deftest an-agents-tool-call-is-authorized-as-the-agent
  (let [seen (atom nil)]
    (try
      (principal/configure! {:authorize (fn [p r] (reset! seen [p (dissoc r :args)]) false)})
      (let [r (tools/execute "read_file" {:path "/x"} {:actor :var :room {:id :r}})]
        (is (= :error (:type r)))
        (is (re-find #"Not authorized" (:error r)))
        (is (= :denied (get-in r [:authorization :decision]))))
      (is (= [(principal/agent-principal :var)
              {:op :tool/read_file :action :read :resource [:room "r"] :resolved {:room "r"}}]
             @seen))
      (testing "a call for nobody (no principal, no actor) is refused, unasked"
        (reset! seen nil)
        (let [r (tools/execute "read_file" {:path "/x"} {})]
          (is (= :error (:type r)))
          (is (re-find #"runs for nobody" (:error r))))
        (is (nil? @seen)))
      (finally (principal/configure! {})))))

;; ---------------------------------------------------------------------------
;; Declarations that point past their room

(defn- recorder [allow?]
  (let [seen (atom [])]
    [seen (fn [_ r] (swap! seen conj [(:action r) (:resource r) (:resolved r)]) (allow? r))]))

(deftest a-merge-needs-a-merge-on-the-parent-and-a-read-of-the-fork
  (let [fork (d/make-room {:id :authz-fork :parent-id :authz-open :ctx (runtime/world)
                           :store (memory/make)})]
    (try
      (let [[seen authz] (recorder (constantly true))]
        (ops/authorize! (daemon authz) alice :room/merge {:room "authz-fork"})
        (is (= [[:read [:room "authz-fork"] {:room "authz-fork"}]
                [:merge [:room "authz-open"] {:room "authz-open"}]]
               @seen)))
      (testing "a fork-pinned reviewer still needs the host's merge permission on its parent"
        (let [token (principal/mint-run-token! {:actor :reviewer :room "authz-fork"
                                                :tools #{"room_diff" "room_review" "room_merge"}})
              p (principal/run-token-principal token)
              [seen authz] (recorder (constantly true))]
          (try
            (is (nil? (ops/authorize! (daemon authz) p :room/merge {:room "authz-fork"})))
            (is (= [[:read [:room "authz-fork"] {:room "authz-fork"}]
                    [:merge [:room "authz-open"] {:room "authz-open" :via-room "authz-fork"}]] @seen))
            (let [[_ deny-parent] (recorder #(not= :merge (:action %)))]
              (is (thrown? clojure.lang.ExceptionInfo
                           (ops/authorize! (daemon deny-parent) p :room/merge {:room "authz-fork"}))))
            (doseq [[op args] [[:room/merge {:room "authz-open"}]
                               [:room/write {:room "authz-open"}]
                               [:room/review {:room "authz-closed"}]]]
              (is (thrown? clojure.lang.ExceptionInfo (ops/authorize! (daemon authz) p op args))))
            (finally (principal/revoke-run-token! token)))))
      (testing "writing the fork is not enough: the merge lands on the parent"
        (let [[_ authz] (recorder #(not= :merge (:action %)))]
          (is (thrown? clojure.lang.ExceptionInfo
                       (ops/authorize! (daemon authz) alice :room/merge {:room "authz-fork"})))))
      (testing "no parent, no merge (fail closed)"
        (is (thrown? clojure.lang.ExceptionInfo
                     (ops/authorize! (daemon (constantly true)) alice :room/merge {:room "authz-open"}))))
      (finally
        (d/close-room! fork {:close-context? false})))))

(deftest a-room-workflow-benchmark-reads-its-room-and-creates-one
  (let [[seen authz] (recorder (constantly true))]
    (ops/authorize! (daemon authz) alice :catalog/benchmark {:workflow "authz-closed/sums" :models ["m"]})
    (is (= #{[:write [:global] nil] [:read [:room "authz-closed"] {:room "authz-closed"}]}
           (set @seen))))
  (testing "a catalog workflow names no room"
    (let [[seen authz] (recorder (constantly true))]
      (ops/authorize! (daemon authz) alice :catalog/benchmark {:workflow "wiki/v1" :models ["m"]})
      (is (= #{[:write [:global] nil]} (set @seen))))))

(deftest what-else-an-op-puts-to-work-is-authorized-too
  (let [[seen authz] (recorder (constantly true))]
    (ops/authorize! (daemon authz) alice :room/invite {:room "authz-open" :agent "var"})
    (is (some #{[:write [:agent "var"] nil]} @seen) "inviting an agent puts it to work"))
  (testing "a developer Run is the room's whole capability"
    (is (= :admin (:action (ops/authz-request (daemon nil) :workflow/start {:room "r" :task "t" :profile "developer"}))))
    (is (= :write (:action (ops/authz-request (daemon nil) :workflow/start {:room "r" :task "t"})))))
  (testing "a top-up creates money: the host's operator's act, on its own and inside a benchmark's call (D8)"
    (let [[seen authz] (recorder (constantly true))]
      (ops/authorize! (daemon authz) alice :wallet/topup {:room "authz-open" :dollars 1.0 :who "w" :why "y"})
      (is (some #{[:admin [:room "authz-open"] nil]} (map #(assoc % 2 nil) @seen)) "it acts on the room")
      (is (some #{[:admin [:global] nil]} @seen) "and needs host-wide admin rights"))
    (let [[seen authz] (recorder (constantly true))]
      (ops/authorize! (daemon authz) alice :catalog/benchmark
                      {:workflow "wiki/v1" :models ["m"] :top-up {:dollars 1.0 :who "w" :why "y"}})
      (is (some #{[:admin [:global] nil]} @seen)))
    (let [[seen authz] (recorder (constantly true))]
      (ops/authorize! (daemon authz) alice :catalog/start
                      {:workflow "wiki/v1" :top-up {:dollars 1.0 :who "w" :why "y"}})
      (is (some #{[:admin [:global] nil]} @seen)))
    (let [[seen authz] (recorder (constantly true))]
      (ops/authorize! (daemon authz) alice :catalog/benchmark {:workflow "wiki/v1" :models ["m"]})
      (is (not-any? #{[:admin [:global] nil]} @seen) "a benchmark without one does not")))
  (testing "an export to a file writes the host's state root"
    (let [[seen authz] (recorder (constantly true))]
      (ops/authorize! (daemon authz) alice :attempt/export {:room "authz-open" :file "x.jsonl"})
      (is (some #{[:admin [:global] nil]} @seen))))
  (is (= [:global] ((:resource (ops/authz-decl :catalog/promote)) {:room "r"}))
      "promoting a verifier is trusted host-wide"))

(deftest an-agents-turn-runs-its-tool-calls-as-the-agent
  ;; the real path: an llm-agent in a room, its turn (chat.agent) asking the
  ;; model, which calls a tool; the tool call is authorized as that agent on
  ;; that room before it runs
  (let [seen (atom [])
        asked (promise)
        calls (atom 0)
        r (d/make-room {:id :authz-turn :ctx (runtime/world) :store (memory/make)})
        tool-call {:id "t1" :name "read_file" :input {:path "/nothing-here"}}]
    (try
      (principal/configure! {:authorize (fn [p req]
                                          (swap! seen conj [p (dissoc req :args)])
                                          (deliver asked true)
                                          false)})
      (with-redefs [dvergr.chat.agent/messages->api-format (fn [messages _ _] messages)
                    dvergr.model.chat/chat (fn [& _]
                                             (if (= 1 (swap! calls inc))
                                               {:content "" :tool-calls [tool-call] :usage {} :stop-reason :tool-use}
                                               {:content "done" :tool-calls [] :usage {} :stop-reason :stop}))]
        (spindel/with-world (:ctx r)
          (d/join r ((requiring-resolve 'dvergr.discourse.llm/llm-agent)
                     {:id :worker :spec {:provider :test :model "stub"}
                      :tools {"read_file" (tools/get-tool "read_file")}})))
        (spindel/with-world (:ctx r)
          (spindel/task (spindel/await (d/ask r :worker {:content "read it"}))))
        (do
          (is (true? (deref asked 30000 ::timeout)) "the turn reached the authorizer")))
      (let [[p req] (first @seen)]
        (is (= (principal/agent-principal :worker) p))
        (is (= {:op :tool/read_file :action :read :resource [:room "authz-turn"] :resolved {:room "authz-turn"}}
               req)))
      (finally
        (principal/configure! {})
        (d/close-room! r)))))

;; ---------------------------------------------------------------------------
;; Creating: never someone else's room, and a failed grant can be retried

(defmacro ^:private with-system-db
  "Run `body` against a fresh system DB under a temporary home."
  [& body]
  `(let [prev# (dvergr.substrate.paths/home)]
     (dvergr.substrate.paths/set-home! (str (System/getProperty "java.io.tmpdir") "/dvergr-principal-test-" (random-uuid)))
     (dvergr.system.db/reset-conn!)
     (try ~@body
          (finally (dvergr.system.db/reset-conn!) (dvergr.substrate.paths/set-home! prev#)))))

(deftest a-create-never-hands-over-an-existing-room
  (with-system-db
    (let [granted (atom [])
          fail? (atom false)
          dmn (assoc-in (daemon (constantly true)) [:config :auth :on-created]
                        (fn [p r] (when @fail? (throw (ex-info "grant store down" {})))
                          (swap! granted conj [(:principal/id p) r])))
          made (atom 0)]
      (with-redefs [rooms/create-room! (fn [{:keys [slug title]}]
                                         (swap! made inc)
                                         (dvergr.system.db/create-room! {:slug slug :name title})
                                         (when-not (rreg/lookup (keyword slug))
                                           (d/make-room {:id (keyword slug) :ctx (runtime/world) :store (memory/make)}))
                                         (keyword slug))]
        (try
          (testing "a failed grant fails the create; the same call again grants it"
            (reset! fail? true)
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"same call again"
                                  (ops/invoke dmn alice :room/create {:title "A" :slug "authz-a"})))
            (reset! fail? false)
            (ops/invoke dmn alice :room/create {:title "A" :slug "authz-a"})
            (is (= [["party/alice" [:room "authz-a"]]] @granted))
            (is (= 1 @made) "the retry granted, it did not create again"))
          (testing "another principal's create of that slug is refused, and grants nothing"
            (let [e (try (ops/invoke dmn bob :room/create {:title "mine now" :slug "authz-a"}) nil
                         (catch clojure.lang.ExceptionInfo e e))]
              (is (= 409 (ops/error-status e)))
              (is (= 1 (count @granted)))))
          (testing "an existing room created by the process is nobody's to claim"
            (ops/invoke dmn principal/local-principal :room/create {:title "L" :slug "authz-l"})
            (is (= 1 (count @granted)) "the local principal needs no grant")
            (is (= 409 (ops/error-status (try (ops/invoke dmn alice :room/create {:title "L" :slug "authz-l"}) nil
                                              (catch clojure.lang.ExceptionInfo e e))))))
          (testing "the agents a create joins are put to work"
            (let [[seen authz] (recorder (constantly true))]
              (ops/authorize! (daemon authz) alice :room/create {:title "x" :agents ["var" "huginn"]})
              (is (= #{[:write [:global] nil] [:write [:agent "var"] nil] [:write [:agent "huginn"] nil]}
                     (set @seen)))))
          (finally
            (doseq [k [:authz-a :authz-l]]
              (when-let [r (rreg/lookup k)] (d/close-room! r)))))))))

(deftest a-principal-opens-its-own-dm-with-an-agent
  (with-system-db
    (let [opened (atom [])]
      (with-redefs [dvergr.orchestration.daemon/ensure-agent-room!
                    (fn [_ agent-id & [{:keys [slug]}]]
                      (let [slug (or slug (str "dm-" (name agent-id)))]
                        (swap! opened conj slug)
                        (dvergr.system.db/create-room! {:slug slug :name slug})
                        (or (rreg/lookup (keyword slug))
                            (d/make-room {:id (keyword slug) :ctx (runtime/world) :store (memory/make)}))))]
        (try
          (let [dmn (daemon (constantly true))]
            (ops/invoke dmn alice :agent/open {:id "var"})
            (ops/invoke dmn bob :agent/open {:id "var"})
            (ops/invoke dmn principal/local-principal :agent/open {:id "var"})
            (let [[a b l] @opened]
              (is (= "dm-var" l) "the local user keeps the shared DM")
              (is (not= a b) "each principal its own")
              (is (every? #(re-matches #"dm-var-[0-9a-f]{8}" %) [a b]))))
          (finally
            (doseq [s @opened]
              (when-let [r (rreg/lookup (keyword s))] (d/close-room! r)))))))))

(deftest a-forged-local-is-refused-by-decide-itself
  (is (false? (:allow? (principal/decide {:config {:auth {:authorize (constantly true)}}}
                                         {:principal/id :local :principal/kind :local}
                                         {:op :room/list :action :read :resource [:global]})))
      "even an authorizer that allows everything is not asked"))

(deftest commands-run-for-their-principal
  (let [cmd (requiring-resolve 'dvergr.discourse.commands/execute!)
        action (requiring-resolve 'dvergr.discourse.commands/command-action)]
    (is (= :read (action {:name "help" :kind :builtin})))
    (is (= :admin (action {:name "model" :kind :builtin})))
    (is (= :write (action {:name "x" :kind :prompt})))
    (is (= :admin (action {:name "x" :kind :handler})))
    (is (re-find #"runs for nobody" (:reply (cmd "/model x" {:available-tools []}))))
    (try
      (principal/configure! {:authorize (fn [_ r] (= :read (:action r)))})
      (is (re-find #"Not authorized" (:reply (cmd "/model x" {:principal bob :available-tools []}))))
      (is (not (re-find #"Not authorized" (str (:reply (cmd "/help" {:principal bob :available-tools []
                                                                     :notify! identity}))))))
      (finally (principal/configure! {})))))

;; ---------------------------------------------------------------------------
;; The credentials themselves

(deftest a-blank-token-is-no-credential
  (is (nil? (principal/default-authenticate {:transport :web :bearer "" :local-token ""})))
  (is (nil? (principal/default-authenticate {:transport :web :bearer "  " :local-token "  "})))
  (let [dir (java.io.File. (str (System/getProperty "java.io.tmpdir") "/dvergr-blank-" (random-uuid)))
        f (java.io.File. dir "t")]
    (.mkdirs dir)
    (spit f "  \n")
    (java.nio.file.Files/setPosixFilePermissions (.toPath f) (java.nio.file.attribute.PosixFilePermissions/fromString "rw-------"))
    (let [t (principal/ensure-token! f)]
      (is (= 64 (count t)) "a blank file gets a new token")
      (is (= t (clojure.string/trim (slurp f)))))))

(deftest a-token-file-is-the-owners-alone
  (let [home (java.io.File. (str (System/getProperty "java.io.tmpdir") "/dvergr-perm-" (random-uuid)))
        perms #(java.nio.file.attribute.PosixFilePermissions/toString
                (java.nio.file.Files/getPosixFilePermissions (.toPath ^java.io.File %) (make-array java.nio.file.LinkOption 0)))
        t (principal/local-token home)
        f (principal/local-token-file home)]
    (is (= "rw-------" (perms f)) "created 0600")
    (is (= "rwx------" (perms home)) "in a 0700 home")
    (testing "readable by others: no secret any more, so a new one"
      (java.nio.file.Files/setPosixFilePermissions (.toPath f) (java.nio.file.attribute.PosixFilePermissions/fromString "rw-r--r--"))
      (let [t2 (principal/local-token home)]
        (is (not= t t2))
        (is (= "rw-------" (perms f)))))
    (testing "a symbolic link is refused"
      (let [other (java.io.File. home "elsewhere")]
        (spit other "x")
        (.delete f)
        (java.nio.file.Files/createSymbolicLink (.toPath f) (.toPath other) (make-array java.nio.file.attribute.FileAttribute 0))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"symbolic link" (principal/local-token home)))))))

(deftest a-run-principal-carries-no-scope-of-its-own
  (let [t (principal/mint-run-token! {:actor :w :room "r" :tools ["read_file"]})]
    (try
      (is (empty? (:principal/scopes (principal/run-token-principal t))))
      (testing "a revoked run's principal authorizes nothing more, even held on to"
        (let [p (principal/run-token-principal t)
              closed (atom false)]
          (principal/on-revoke! t #(reset! closed true))
          (principal/revoke-run-token! t)
          (is @closed "what it authenticated is closed")
          (is (not (:allow? (principal/decide (daemon (constantly true)) p
                                              {:op :room/read :action :read :resource [:room "r"] :resolved {:room "r"}}))))))
      (finally (principal/revoke-run-token! t)))))

(deftest a-claim-holds-only-the-room-its-create-made
  (with-system-db
    (let [dmn (daemon (constantly true))
          fail? (atom false)]
      (with-redefs [rooms/create-room! (fn [{:keys [slug title]}]
                                         (when @fail? (throw (ex-info "provisioning failed" {})))
                                         (dvergr.system.db/create-room! {:slug slug :name title})
                                         (when-not (rreg/lookup (keyword slug))
                                           (d/make-room {:id (keyword slug) :ctx (runtime/world) :store (memory/make)}))
                                         (keyword slug))]
        (try
          (testing "a create that fails to provision releases its claim"
            (reset! fail? true)
            (is (thrown? Exception (ops/invoke dmn bob :room/create {:title "B" :slug "authz-b"})))
            (is (nil? (dvergr.system.db/room-claim "authz-b"))))
          (testing "so the owner's later room of that slug is never the attacker's retry"
            (reset! fail? false)
            (ops/invoke dmn principal/local-principal :room/create {:title "Owner's" :slug "authz-b"})
            (is (= 409 (ops/error-status (try (ops/invoke dmn bob :room/create {:title "B" :slug "authz-b"}) nil
                                              (catch clojure.lang.ExceptionInfo e e))))))
          (testing "the process takes a claimed slug over"
            (with-redefs [rooms/create-room! (fn [_] (throw (ex-info "not yet" {})))]
              (dvergr.system.db/claim-room! "authz-c" (pr-str "party/bob")))
            (ops/invoke dmn principal/local-principal :room/create {:title "C" :slug "authz-c"})
            (is (nil? (dvergr.system.db/room-claim "authz-c")))
            (is (= 409 (ops/error-status (try (ops/invoke dmn bob :room/create {:title "C" :slug "authz-c"}) nil
                                              (catch clojure.lang.ExceptionInfo e e))))))
          (finally
            (doseq [k [:authz-b :authz-c]]
              (when-let [r (rreg/lookup k)] (d/close-room! r)))))))))

(deftest telegram-owners-are-numeric-ids
  (is (nil? (dvergr.orchestration.daemon/check-telegram-owners! {:owners [12345]})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"numeric"
                        (dvergr.orchestration.daemon/check-telegram-owners! {:owners [12345 "@me"]}))))

(deftest an-owner-only-token-file-may-be-read-only
  (let [home (java.io.File. (str (System/getProperty "java.io.tmpdir") "/dvergr-ro-" (random-uuid)))
        t (principal/local-token home)
        f (principal/local-token-file home)]
    (java.nio.file.Files/setPosixFilePermissions (.toPath f) (java.nio.file.attribute.PosixFilePermissions/fromString "r--------"))
    (is (= t (principal/local-token home)) "0400 is as private as 0600: kept")))

(deftest a-slug-taken-over-mid-create-is-not-granted
  (with-system-db
    (let [granted (atom [])
          dmn (assoc-in (daemon (constantly true)) [:config :auth :on-created] (fn [p r] (swap! granted conj r)))]
      (with-redefs [rooms/create-room! (fn [{:keys [slug title]}]
                                         ;; the process takes the slug over while this create provisions
                                         (dvergr.system.db/release-claim! slug)
                                         (dvergr.system.db/create-room! {:slug slug :name title})
                                         (keyword slug))]
        (is (= 409 (ops/error-status (try (ops/invoke dmn bob :room/create {:title "D" :slug "authz-d"}) nil
                                          (catch clojure.lang.ExceptionInfo e e)))))
        (is (empty? @granted) "nothing granted for a room that is not this create's")))))
