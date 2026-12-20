(ns dvergr.mcp.server-test
  "Tests for the dvergr MCP server — now a pure projection of `dvergr.ops` (+ the
   `dvergr.tools` registry for coding tools). These check the derivation and the
   JSON-RPC protocol shape in-process (no live daemon, no network). Live tool/
   resource round-trips against a running daemon are exercised from the REPL."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.runtime.ctx :as runtime]
            [dvergr.agent.run :as run]
            [dvergr.discourse :as d]
            [dvergr.mcp.server :as server]
            [dvergr.mcp.repl]
            [sci.core]
            [dvergr.mcp.json-rpc :as json-rpc]
            [dvergr.mcp.surface :as surface]
            [dvergr.ops :as ops]
            [dvergr.room.registry :as rreg]
            [dvergr.room.store.memory :as memory]
            [dvergr.tools :as tools]
            [dvergr.agent.ops]
            [dvergr.orchestration.daemon]
            [jsonista.core]))

(defn- ctx []
  (server/session-context (fn [_] nil) (surface/selection {:profile "admin"}) dvergr.principal/local-principal))

(defn- init! [c]
  (json-rpc/handle-message c {:jsonrpc "2.0" :id 1 :method "initialize"
                              :params {:protocolVersion "2024-11-05" :capabilities {}
                                       :clientInfo {:name "t" :version "1"}}})
  (json-rpc/handle-message c {:jsonrpc "2.0" :method "notifications/initialized"})
  c)

(deftest tools-derived-from-ops-and-registry
  (testing "every dvergr.ops op is an MCP tool (named by op->name) + coding tools"
    (let [names (set (map :name @server/tool-definitions))]
      (doseq [op (keys ops/specification)]
        (is (contains? names (ops/op->name op)) (str op " is a tool")))
      (is (contains? names "clojure_eval") "registry coding tools re-served")
      (is (= (set (keys @server/tool-handlers)) names) "one handler per tool def"))))

(deftest resources-derived-from-reads
  (testing "fixed resources + templates derive from the spec's :read ops"
    (let [{:keys [resources templates]} (server/resource-definitions dvergr.principal/local-principal)]
      (is (some #(= "room://list" (:uri %)) resources))
      (is (some #(= "agent://list" (:uri %)) resources))
      (is (some #(= "room://{room}/messages" (:uriTemplate %)) templates))
      (is (some #(= "agent://{id}/config" (:uriTemplate %)) templates)))))

(deftest initialize-advertises-tools-and-resources
  (let [resp (json-rpc/handle-message (ctx)
                                      {:jsonrpc "2.0" :id 1 :method "initialize"
                                       :params {:protocolVersion "2024-11-05" :capabilities {} :clientInfo {}}})
        caps (get-in resp [:result :capabilities])]
    (is (some? (:tools caps)))
    (is (true? (get-in caps [:resources :subscribe])))))

(deftest tools-list-and-resources-list-return-derived
  (let [c (init! (ctx))]
    (let [tools (get-in (json-rpc/handle-message c {:jsonrpc "2.0" :id 2 :method "tools/list" :params {}})
                        [:result :tools])]
      (is (pos? (count tools)))
      (is (some #(= "room_list" (:name %)) tools)))
    (let [res (get-in (json-rpc/handle-message c {:jsonrpc "2.0" :id 3 :method "resources/list" :params {}})
                      [:result :resources])]
      (is (some #(= "room://list" (:uri %)) res)))))

(deftest tool-call-without-daemon-errors-cleanly
  (let [c (init! (ctx))
        resp (json-rpc/handle-message
              c {:jsonrpc "2.0" :id 2 :method "tools/call"
                 :params {:name "room_list" :arguments {}}})]
    ;; No current-daemon in a fresh JVM → a clean error result, never a crash.
    (is (map? (:result resp)))
    (is (true? (get-in resp [:result :isError])))))

(deftest embedded-host-keeps-the-caller-and-host-authorizer
  (let [calls (atom [])
        principal {:principal/id "party/test" :principal/kind :human
                   :principal/scopes #{:toolset/rooms}}
        host {:config {:auth {:authorize (fn [p request]
                                           (swap! calls conj [p (:op request)])
                                           false)}}}
        c (init! (server/session-context (fn [_]) (surface/selection {}) principal))
        call #(json-rpc/handle-message c {:jsonrpc "2.0" :id 2 :method "tools/call"
                                          :params {:name "room_list" :arguments {}}})]
    (try
      (server/set-host! host)
      (let [result (:result (call))]
        (is (true? (:isError result)))
        (is (re-find #"(?i)not authorized|denied" (-> result :content first :text)))
        (is (= [[principal :room/list]] @calls)))
      (is (thrown? clojure.lang.ExceptionInfo (server/set-host! :invalid-host)))
      (finally (server/set-host! nil)))
    (is (true? (get-in (call) [:result :isError])) "clearing restores no-host refusal")))

;; ============================================================================
;; Profiles, annotations, schemas, results
;; ============================================================================

(defn- list-tools [c]
  (get-in (json-rpc/handle-message c {:jsonrpc "2.0" :id 2 :method "tools/list" :params {}})
          [:result :tools]))

(defn- session [& [meta]]
  (let [c (server/session-context (fn [_] nil) (surface/selection {}) dvergr.principal/local-principal)]
    (json-rpc/handle-message c {:jsonrpc "2.0" :id 1 :method "initialize"
                                :params (cond-> {:protocolVersion "2025-06-18" :capabilities {}
                                                 :clientInfo {:name "t" :version "1"}}
                                          meta (assoc :_meta meta))})
    (json-rpc/handle-message c {:jsonrpc "2.0" :method "notifications/initialized"})
    c))

(deftest the-default-profile-is-small-and-leaves-out-host-tools
  (let [names (set (map :name (list-tools (session))))]
    ;; 24, plus room_import/room_export: bringing a client's code in and out
    ;; is what offloading work needs. It was 26; run_spend, a Run's
    ;; statement from the ledger (toolset wallets), is the 27th: who offloads
    ;; paid work reads what it cost. wallet_topup (toolset wallets) is the
    ;; 28th: paid work names its funding source, and money enters a room
    ;; only through it.
    (is (<= (count names) 28) "fits clients that cap tools around 40, with room for others")
    (is (every? names ["workflow_start" "job_status" "job_cancel" "room_fork" "room_review"
                       "room_merge" "room_discard" "room_wallet" "run_spend" "clojure_eval" "room_list"
                       "room_import" "room_export"]))
    (is (not (names "workflow_attempt")) "the blocking form outlasts client timeouts; opt-in")
    (is (not-any? names ["shell" "read_file" "write_file" "agent_delete" "system_stats"])
        "file/shell tools duplicate the host's; admin ops are opt-in")))

(deftest a-client-chooses-its-profile-and-toolsets-in-initialize-meta
  (let [admin (set (map :name (list-tools (session {:dvergr/profile "admin"}))))
        plus-code (set (map :name (list-tools (session {:dvergr/toolsets "code"}))))
        ro (list-tools (session {:dvergr/profile "readonly"}))]
    (is (contains? admin "shell"))
    (is (= (count admin) (count @server/tool-definitions)) "admin sees every tool")
    (is (and (contains? plus-code "read_file") (contains? plus-code "workflow_start")))
    (is (seq ro))
    (is (every? #(true? (get-in % [:annotations :readOnlyHint])) ro))
    (is (not-any? #{"room_post" "workflow_start" "clojure_eval"} (map :name ro)))
    (is (some #{"job_status"} (map :name ro)))))

(deftest the-bench-profile-builds-a-case-pack-from-scratch
  ;; the table in (room_write), the bundle made (catalog_cases), read back,
  ;; calibrated and benchmarked: no file has to come from outside the room
  (let [bench (set (map :name (list-tools (session {:dvergr/profile "bench"}))))
        ro (set (map :name (list-tools (session {:dvergr/profile "readonly"}))))
        write (first (filter #(= "room_write" (:name %)) @server/tool-definitions))]
    (is (every? bench ["room_create" "room_write" "room_files" "room_read" "catalog_cases"
                       "catalog_calibrate" "catalog_benchmark" "scorecard_detail"]))
    (is (and (ro "room_files") (ro "room_read") (not (ro "room_write"))))
    (is (= {:readOnlyHint false :destructiveHint true :idempotentHint true :openWorldHint false}
           (select-keys (:annotations write) [:readOnlyHint :destructiveHint :idempotentHint :openWorldHint])))
    (is (some #(= "room://{room}/files/{+path}" (:uriTemplate %)) (:templates (server/resource-definitions dvergr.principal/local-principal))))
    (is (not-any? #(= "room_read" (:name %)) (:templates (server/resource-definitions dvergr.principal/local-principal)))
        "room_read's path is in the file template, not a template of its own")))

(deftest an-unknown-profile-fails-at-connect
  (let [c (server/session-context (fn [_] nil) (surface/selection {}) dvergr.principal/local-principal)
        resp (json-rpc/handle-message c {:jsonrpc "2.0" :id 1 :method "initialize"
                                         :params {:protocolVersion "2025-06-18"
                                                  :_meta {:dvergr/profile "everything"}}})]
    (is (:error resp))
    (is (re-find #"Unknown dvergr MCP profile" (get-in resp [:error :message])))))

(deftest a-hidden-tool-cannot-be-called
  (let [resp (json-rpc/handle-message (session) {:jsonrpc "2.0" :id 3 :method "tools/call"
                                                 :params {:name "shell" :arguments {:command "id"}}})]
    (is (:error resp) "not listed for this session, so not callable")
    (is (nil? (:result resp)))))

(deftest every-tool-is-classified
  (testing "every op has a toolset and every write op its annotations"
    (doseq [[op {:keys [kind]}] ops/specification]
      (is (contains? surface/op-toolsets op) (str op " has a toolset"))
      (when (= :write kind)
        (is (contains? surface/write-annotations op) (str op " has write annotations")))))
  (testing "every registry tool has annotations"
    (doseq [tname (keys @@(requiring-resolve 'dvergr.tools/registry))]
      (is (contains? surface/coding-annotations tname) (str tname " has annotations")))))

(defn- schema-problems
  "What a strict model API (OpenAI strict, Gemini) would reject in `schema`."
  [schema]
  (let [problems (atom [])]
    (letfn [(walk [x path]
              (cond
                (map? x) (do (doseq [k [:oneOf :anyOf :allOf :not :$ref :$defs :definitions]]
                               (when (contains? x k) (swap! problems conj [path k])))
                             (doseq [[k v] x] (walk v (conj path k))))
                (sequential? x) (doseq [[i v] (map-indexed vector x)] (walk v (conj path i)))))]
      (walk schema [])
      (when-not (= "object" (:type schema)) (swap! problems conj [:root :type]))
      (when-not (false? (:additionalProperties schema)) (swap! problems conj [:root :additionalProperties]))
      (when-not (map? (:properties schema)) (swap! problems conj [:root :properties])))
    @problems))

(deftest every-tool-works-in-strict-clients
  (doseq [{:keys [name inputSchema annotations description title]} @server/tool-definitions]
    (is (re-matches #"[a-z][a-z0-9_]{0,39}" name)
        (str name ": a-z0-9_ and at most 40 chars (Cursor's 60 with the server prefix)"))
    (is (empty? (schema-problems inputSchema)) (str name ": " (schema-problems inputSchema)))
    (is (seq description) (str name " is described"))
    (is (seq title) (str name " has a title"))
    (is (every? #(boolean? (get annotations %))
                [:readOnlyHint :destructiveHint :idempotentHint :openWorldHint])
        (str name " carries every hint"))))

(deftest version-negotiation-answers-what-the-client-speaks
  (doseq [v ["2024-11-05" "2025-03-26" "2025-06-18" "2025-11-25"]]
    (is (= v (json-rpc/negotiate-version v))))
  (is (= "2025-11-25" (json-rpc/negotiate-version "2099-01-01")) "else the latest")
  (let [resp (json-rpc/handle-message (server/session-context (fn [_] nil) (surface/selection {}) dvergr.principal/local-principal)
                                      {:jsonrpc "2.0" :id 1 :method "initialize"
                                       :params {:protocolVersion "2025-06-18"}})]
    (is (= "2025-06-18" (get-in resp [:result :protocolVersion])))
    (is (re-find #"room" (get-in resp [:result :instructions])) "instructions are sent")))

(deftest results-are-json-with-structured-content
  (let [r (surface/data-result {:run/status :completed :n 2 :id #uuid "00000000-0000-0000-0000-000000000001"})]
    (is (= {"run/status" "completed" "n" 2 "id" "00000000-0000-0000-0000-000000000001"}
           (:structuredContent r)))
    (is (re-find #"\"run/status\":\"completed\"" (-> r :content first :text))))
  (is (= {"result" [1 2]} (:structuredContent (surface/data-result [1 2]))) "non-maps are wrapped")
  (let [big (surface/data-result {:s (apply str (repeat (+ 10 surface/max-text-chars) "x"))})]
    (is (true? (:isError big)))
    (is (= "result-too-large" (get-in big [:structuredContent "error" "type"]))))
  (is (true? (:isError (surface/tool-result {:type :error :error "nope" :suggestion "try x"}))))
  (is (= "hello" (-> (surface/tool-result {:type :success :content "hello"}) :content first :text))))

(deftest a-coding-tool-needs-a-room
  (with-redefs [server/current-daemon (fn [] {:execution-ctx nil})]
    (let [resp (json-rpc/handle-message (session) {:jsonrpc "2.0" :id 3 :method "tools/call"
                                                   :params {:name "clojure_eval"
                                                            :arguments {:code "(+ 1 2)"}}})]
      (is (true? (get-in resp [:result :isError])))
      (is (re-find #"needs a room" (-> resp :result :content first :text))))))

(deftest an-op-round-trips-through-the-protocol
  (let [room (d/make-room {:ctx (runtime/world) :id :mcp-server-test :store (memory/make)})]
    (try
      (rreg/register! room)
      (with-redefs [server/current-daemon (fn [] {:execution-ctx (:ctx room)})]
        (let [resp (json-rpc/handle-message (session) {:jsonrpc "2.0" :id 3 :method "tools/call"
                                                       :params {:name "room_detail"
                                                                :arguments {:room "mcp-server-test"}}})
              result (:result resp)]
          (is (false? (:isError result)) (pr-str result))
          (is (map? (:structuredContent result)))
          (is (= (:structuredContent result)
                 (jsonista.core/read-value (-> result :content first :text)))
              "text and structuredContent carry the same value")))
      (finally
        (d/close-room! room)))))

(deftest a-subscribed-room-resource-is-notified-on-every-kind-of-change
  ;; Not just messages: a Run (like an Attempt or a tool call) is a durable
  ;; change of the room, and experiment progress is a read of the room.
  (let [room (d/make-room {:ctx (runtime/world) :id :mcp-sub-test :store (memory/make)})
        sent (atom [])
        c (server/session-context #(swap! sent conj %) (surface/selection {:profile "admin"}) dvergr.principal/local-principal)
        uri "experiment://mcp-sub-test/progress"
        updates #(filter (fn [m] (and (= "notifications/resources/updated" (:method m))
                                      (= uri (get-in m [:params :uri]))))
                         @sent)]
    (try
      (rreg/register! room)
      (with-redefs [server/current-daemon (fn [] {:execution-ctx (:ctx room)})]
        (init! c)
        (json-rpc/handle-message c {:jsonrpc "2.0" :id 7 :method "resources/subscribe"
                                    :params {:uri uri}})
        (run/finish! (:run/id (run/start! room :worker (random-uuid) nil)) :completed)
        (is (loop [n 0] (cond (seq (updates)) true (< n 100) (do (Thread/sleep 20) (recur (inc n))) :else false))
            "a Run notifies the progress resource")
        (json-rpc/handle-message c {:jsonrpc "2.0" :id 8 :method "resources/unsubscribe"
                                    :params {:uri uri}})
        (Thread/sleep 400)
        (let [n (count (updates))]
          (run/finish! (:run/id (run/start! room :worker (random-uuid) nil)) :completed)
          (Thread/sleep 400)
          (is (= n (count (updates))) "nothing after the last unsubscribe")))
      (finally
        (d/close-room! room)))))

(deftest the-code-profile-is-the-repl-and-its-description
  (let [names (set (map :name (list-tools (session {:dvergr/profile "code"}))))]
    (is (= #{"clojure_eval" "repl_describe"} names) "the whole API is in the REPL"))
  (is (not (contains? (set (map :name (list-tools (session)))) "repl_describe"))
      "the default profile keeps its size; its clojure_eval says how to discover the API"))

(deftest repl-describe-lists-the-api-of-a-repl-session
  (let [ctx (sci.core/init {})
        describe #(sci.core/eval-string* ctx (str "(" @#'server/describe-form " " (pr-str %) ")"))]
    (with-redefs [ops/invoke (fn [_ _ op _] {:op op})]
      (dvergr.mcp.repl/install! ctx ::daemon (surface/selection {:profile "code"}) {:id :here}))
    (let [all (describe nil)
          ops-ns (first (filter #(= "dvergr.ops" (:ns %)) all))]
      (is (some #{"job-status"} (:fns ops-ns)) "without a query: namespaces and function names")
      (is (some #{"scorecard-detail"} (:fns ops-ns))))
    (let [hits (describe "scorecard")
          fns (mapcat :fns hits)]
      (is (every? (set (map :name fns)) ["scorecard-detail" "scorecard-list"])
          "names and docs match (catalog-benchmark's doc mentions its Scorecard)")
      (is (every? (comp string? :doc) fns) "with a query: signatures and first doc lines")
      (is (every? #(re-find #"args" (:arglists %)) fns)))))

(deftest a-connection-pinned-to-a-room-sees-exactly-its-tools-without-a-room-param
  (let [tools (list-tools (session {:dvergr/room "world-1" :dvergr/tools "read_file,write_file"}))]
    (is (= #{"read_file" "write_file"} (set (map :name tools))) "exactly the tools named")
    (is (every? #(not (contains? (get-in % [:inputSchema :properties]) :room)) tools)
        "the session supplies the room")
    (is (every? #(not (some #{"room"} (get-in % [:inputSchema :required]))) tools)))
  (testing "calls are pinned: the room is supplied, another is refused"
    (let [sel (surface/selection {:room "world-1" :tools "read_file"})]
      (is (= {:path "/x" :room "world-1"} (surface/pinned-args sel {:path "/x"})))
      (is (= {:path "/x" :room "world-1"} (surface/pinned-args sel {:path "/x" :room "world-1"})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"works in room world-1 only"
                            (surface/pinned-args sel {:path "/x" :room "other"})))
      (is (= {:path "/x"} (surface/pinned-args (surface/selection {}) {:path "/x"})) "unpinned: unchanged"))))

(deftest a-waiting-request-does-not-block-the-connection
  (let [release (promise)
        sent (atom [])
        c {:session (atom (json-rpc/create-session {}))
           :tool-defs (atom [{:name "slow" :inputSchema {:type "object"}}])
           :tool-handlers (atom {"slow" (fn [_ _] @release {:content [{:type "text" :text "done"}]})})}
        send! #(swap! sent conj %)
        responded? (fn [id] (some #(= id (:id %)) @sent))
        wait-for (fn [pred] (loop [i 0] (when (and (< i 200) (not (pred))) (Thread/sleep 10) (recur (inc i)))))]
    (init! c)
    (server/dispatch! c send! {:jsonrpc "2.0" :id 2 :method "tools/call" :params {:name "slow"}})
    (server/dispatch! c send! {:jsonrpc "2.0" :id 3 :method "ping"})
    (testing "a ping is answered while the tool call waits"
      (is (responded? 3))
      (is (not (responded? 2))))
    (testing "a call cancelled before it finishes gets no response"
      (server/dispatch! c send! {:jsonrpc "2.0" :id 4 :method "tools/call" :params {:name "slow"}})
      (server/dispatch! c send! {:jsonrpc "2.0" :method "notifications/cancelled" :params {:requestId 4}})
      (deliver release true)
      (wait-for #(responded? 2))
      (Thread/sleep 100)
      (is (responded? 2) "the uncancelled call answers once released")
      (is (not (responded? 4)))
      (is (empty? (:cancelled-requests @(:session c))) "and its id is forgotten"))))

(deftest an-unknown-resource-is-a-protocol-error
  (with-redefs-fn {#'dvergr.mcp.server/current-daemon (constantly :a-daemon)}
    (fn []
      (let [r (json-rpc/handle-message (init! (ctx)) {:jsonrpc "2.0" :id 9 :method "resources/read"
                                                      :params {:uri "dvergr://nope/nothing"}})]
        (is (= -32002 (get-in r [:error :code])))
        (is (nil? (:result r)))))))

(deftest a-failed-op-is-an-error-result
  (with-redefs [server/current-daemon (fn [] {:execution-ctx nil})]
    (let [resp (json-rpc/handle-message (session {:dvergr/profile "admin"})
                                        {:jsonrpc "2.0" :id 3 :method "tools/call"
                                         :params {:name "agent_create"
                                                  :arguments {:id "   "}}})]
      (is (true? (get-in resp [:result :isError])) (pr-str resp))
      (is (re-find #"id" (-> resp :result :content first :text))))))

(deftest create-takes-the-agents-tools
  (testing "the advertised schema has :tools, and an empty list reaches provisioning"
    (let [schema (:inputSchema (some #(when (= "agent_create" (:name %)) %) @server/tool-definitions))]
      (is (= "array" (get-in schema [:properties :tools :type]))))
    (let [seen (atom nil)]
      (with-redefs [server/current-daemon (fn [] {:execution-ctx nil})
                    dvergr.agent.ops/get-agent (fn [_] nil)
                    dvergr.orchestration.daemon/provision-agent! (fn [_ fields] (reset! seen fields) {:id (:id fields)})]
        (let [resp (json-rpc/handle-message (session {:dvergr/profile "admin"})
                                            {:jsonrpc "2.0" :id 3 :method "tools/call"
                                             :params {:name "agent_create"
                                                      :arguments {:id "t" :tools []}}})]
          (is (false? (get-in resp [:result :isError])) (pr-str resp))
          (is (= #{} (:tools @seen))))))))

(deftest a-failed-invite-is-an-error-result
  (with-redefs [server/current-daemon (fn [] {:execution-ctx nil})
                ops/resolve-room (fn [& _] nil)]
    (let [resp (json-rpc/handle-message (session {:dvergr/profile "admin"})
                                        {:jsonrpc "2.0" :id 3 :method "tools/call"
                                         :params {:name "room_invite"
                                                  :arguments {:room "nowhere" :agent "x"}}})]
      (is (true? (get-in resp [:result :isError])) (pr-str resp))
      (is (re-find #"No room nowhere" (-> resp :result :content first :text))))))

(deftest a-tool-registered-after-load-is-served
  ;; mail_* and schedule_* register when the daemon starts, after this
  ;; namespace loaded: the coding-tool list follows the registry.
  (let [tname "late_probe_tool"
        names #(set (map :name @server/tool-definitions))]
    (try
      (tools/register! {:name tname :description "probe"
                        :parameters {:type "object" :properties {}}
                        :execute (fn [_ _] {:type :success :content "ok"})})
      (is (contains? (names) tname))
      (is (fn? (get @server/tool-handlers tname)))
      (is (= :code (:dvergr/toolset (some #(when (= tname (:name %)) %) @server/tool-definitions))))
      (testing "an explicitly registered MCP tool of the same name replaces it, once"
        (server/register-tool! {:name tname :description "explicit" :inputSchema {:type "object"}}
                               (fn [_ _] {:content [] :isError false}))
        (is (= 1 (count (filter #(= tname (:name %)) @server/tool-definitions))))
        (is (= "explicit" (:description (some #(when (= tname (:name %)) %) @server/tool-definitions))))
        (tools/register! {:name tname :description "probe again"
                          :parameters {:type "object" :properties {}}
                          :execute (fn [_ _] {:type :success :content "ok"})})
        (is (= "explicit" (:description (some #(when (= tname (:name %)) %) @server/tool-definitions)))
            "a registry change does not displace the explicit tool")
        (server/unregister-tool! tname))
      (testing "a tool removed from the registry leaves the list"
        (swap! tools/registry dissoc tname)
        (is (not (contains? (names) tname)))
        (is (nil? (get @server/tool-handlers tname))))
      (finally
        (swap! tools/registry dissoc tname)
        (server/unregister-tool! tname)))))

(deftest the-profile-table-in-the-docs-counts-the-tools
  ;; doc/mcp.md's profile table said 31 bench tools when there were 32
  (let [doc (slurp "doc/mcp.md")]
    (doseq [profile ["offload" "bench" "code"]]
      (let [n (count (list-tools (session {:dvergr/profile profile})))
            row (re-find (re-pattern (str "(?m)^\\| `" profile "`[^\\n]*\\| (\\d+) \\|$")) doc)]
        (is row (str "doc/mcp.md has a row for " profile))
        (is (= (str n) (second row)) (str "doc/mcp.md's tool count of " profile))))))

(deftest oversized-structured-data-is-a-bounded-encoding-error-not-partial-success
  (doseq [payload [{:secret "DO-NOT-EXPOSE" :body (apply str (repeat surface/max-text-chars "x"))}
                   [(apply str (repeat surface/max-text-chars "y")) "DO-NOT-EXPOSE"]]]
    (let [result (surface/data-result payload)
          text (get-in result [:content 0 :text])
          decoded (jsonista.core/read-value text)]
      (is (true? (:isError result)))
      (is (= decoded (:structuredContent result)))
      (is (= "result-too-large" (get-in decoded ["error" "type"])))
      (is (= surface/max-text-chars (get-in decoded ["error" "limit-chars"])))
      (is (< surface/max-text-chars (get-in decoded ["error" "actual-chars"])))
      (is (true? (get-in decoded ["error" "operation-may-have-completed?"])))
      (is (not (clojure.string/includes? text "DO-NOT-EXPOSE")))
      (is (< (count text) surface/max-text-chars))))
  ;; JSON quotes count toward the text ceiling; exactly the cap is permitted.
  (let [at-limit (apply str (repeat (- surface/max-text-chars 2) "a"))
        accepted (surface/data-result at-limit)
        refused (surface/data-result (str at-limit "a"))]
    (is (false? (:isError accepted)))
    (is (= surface/max-text-chars (count (get-in accepted [:content 0 :text]))))
    (is (= at-limit (jsonista.core/read-value (get-in accepted [:content 0 :text]))))
    (is (true? (:isError refused))))
  ;; Plain tool text remains a deliberate human/model preview, not JSON data.
  (let [preview (surface/tool-result {:type :success :content (apply str (repeat (inc surface/max-text-chars) "z"))})]
    (is (false? (:isError preview)))
    (is (clojure.string/includes? (get-in preview [:content 0 :text]) "result cut at"))))

(deftest a-retired-argument-or-a-bad-budget-is-refused-at-the-call
  ;; a raw tools/call, past the published (closed) schema: the arguments are
  ;; refused before the op is authorized, let alone run
  (with-redefs [server/current-daemon (fn [] {})
                ops/authorize! (fn [& _] (throw (ex-info "the op was reached" {})))]
    (let [s (session {:dvergr/profile "admin"})
          call (fn [tool arguments]
                 (:result (json-rpc/handle-message s {:jsonrpc "2.0" :id 9 :method "tools/call"
                                                      :params {:name tool :arguments arguments}})))
          text #(-> % :content first :text)]
      (doseq [[tool arguments expected]
              [["catalog_benchmark" {"workflow" "wiki/v2" "models" ["m"] "score-on-timeout" true}
                #":score-on-timeout is retired: use a room workflow's workflow.edn :score-on-limit"]
               ["catalog_benchmark" {"workflow" "wiki/v2" "models" ["m"] "on-timeout" "verdict"}
                #":on-timeout is retired: use an EnvironmentDef's :limits :on-limit"]
               ["catalog_start" {"workflow" "wiki/v2" "budget-dollars" -1}
                #"budget-dollars must be a positive, finite number of USD, not -1"]
               ["catalog_start" {"workflow" "wiki/v2" "budget-dollars" 0}
                #"budget-dollars must be a positive, finite number of USD, not 0"]]]
        (let [r (call tool arguments)]
          (is (true? (:isError r)) (pr-str [tool arguments]))
          (is (re-find expected (str (text r))) (text r)))))))

(defn- eval-in [c room code]
  (let [resp (json-rpc/handle-message c {:jsonrpc "2.0" :id 9 :method "tools/call"
                                         :params {:name "clojure_eval"
                                                  :arguments {:room room :code code}}})]
    (is (false? (get-in resp [:result :isError])) (pr-str resp))
    (-> resp :result :content first :text)))

(deftest the-room-repl-describes-itself-and-has-the-configured-extensions
  (let [room (d/make-room {:ctx (runtime/world) :id :mcp-repl-help :store (memory/make)})]
    (try
      (rreg/register! room)
      (testing "doc, dir and help, as in a Clojure REPL"
        (with-redefs [server/current-daemon (fn [] {:execution-ctx (:ctx room)})]
          (let [c (session)]
            (is (re-find #"dvergr.agent/hire!" (eval-in c "mcp-repl-help" "(doc dvergr.agent/hire!)")))
            (is (re-find #"dvergr.agent/hire!" (eval-in c "mcp-repl-help" "(require '[dvergr.agent :as agent]) (doc agent/hire!)")))
            (is (re-find #"run-experiment!" (eval-in c "mcp-repl-help" "(dir dvergr.agent)")))
            (is (re-find #"room-list" (eval-in c "mcp-repl-help" "(dir dvergr.ops)")))
            (let [help (eval-in c "mcp-repl-help" "(help)")]
              (is (every? #(str/includes? help %) ["dvergr.agent" "dvergr.room" "dvergr.ops"]))
              (is (not (str/includes? help "infer —")) "inference only where it is installed"))
            (is (= "=> false" (eval-in c "mcp-repl-help" "(some? (find-ns 'infer))")))
            (is (= "=> :mine" (eval-in c "mcp-repl-help" "(defn help [] :mine) (help)"))
                "a definition of one's own replaces it"))))
      (testing "the daemon's MCP config adds sandbox extensions to a session"
        (with-redefs [server/current-daemon (fn [] {:execution-ctx (:ctx room)
                                                    :config {:mcp {:sandbox #{:foerster/inference}}}})]
          (let [c (session {:dvergr/profile "code"})]
            (is (= "=> true" (eval-in c "mcp-repl-help" "(some? (resolve 'infer/run))")))
            (is (str/includes? (eval-in c "mcp-repl-help" "(help)") "infer —")))))
      (finally
        (d/close-room! room)))))
