(ns dvergr.tui.app-test
  "Tests for the dvergr TUI — the pure room-message renderer and headless
   integration tests of the :room view via the spindel-tui harness. Rendering
   is driven by the room mirror (start-room-mirror!), which tracks the current
   room's shared message signal (dvergr.rooms.messages) into :room-messages."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [dvergr.tui.app :as app]
            [dvergr.discourse :as d]
            [dvergr.rooms :as rooms]
            [datahike.api :as dh]
            [dvergr.runtime.ctx :as runtime]
            [org.replikativ.spindel.v2.core :as v2]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.agent.turn :as turn]
            [dvergr.agent.room-context :as room-context]
            [dvergr.chat.context :as cctx]
            [org.replikativ.spindel.engine.context :as ctx]
            [org.replikativ.spindel.engine.impl.simple :as engine]
            [org.replikativ.spindel-tui.components.text-input :as ti]
            [org.replikativ.spindel-tui.components.spinner :as spinner]
            [org.replikativ.spindel-tui.harness :as h]))

(defn- strip [s] (str/replace s #"\[[0-9;?]*[A-Za-z]" ""))

(def ^:private render-room-message #'app/render-room-message)
(def ^:private dashboard-view      #'app/dashboard-view)
(def ^:private start-room-mirror!  #'app/start-room-mirror!)
(def ^:private dashboard-on-key    #'app/dashboard-on-key)
(def ^:private command-menu        #'app/command-menu)
(def ^:private command-menu-lines  #'app/command-menu-lines)

(deftest command-popup-helpers
  (testing "menu filters the registry by prefix; nil when not a bare command"
    (is (some #(= "fork" (:name %)) (command-menu "/fo")))
    (is (nil? (command-menu "/fork foo")))   ; arg started
    (is (nil? (command-menu "hello"))))
  (testing "menu-lines render the items (selected highlighted), no crash"
    (let [menu  (command-menu "/")
          lines (command-menu-lines menu 0 60 (fn [s _w] s))]
      (is (= (count menu) (count lines)))
      (is (re-find #"▸" (str (first lines)))))))

(defn- start-mirror! [hh]
  (start-room-mirror! {:ctx (:ctx hh) :signals (:signals hh)}))

(defn- wait-frame
  "Settle the reactive bus→signal→render chain, then test the rendered frame.
   Each iteration does a SHORT `await-drain-complete!` — its managedBlock park
   actively helps the engine make progress (compensating ForkJoinPool threads),
   unlike a plain sleep — then re-checks the frame. The drain timeout is kept
   short ON PURPOSE: under full-suite load the engine's running-node set is never
   fully idle (other tests' background spins), so a long drain would just burn its
   whole timeout without converging; short drains let us nudge-and-recheck the
   frame frequently against a generous wall-clock deadline. Returns the instant
   the rendered frame reflects the message."
  [hh pred]
  (let [deadline (+ (System/currentTimeMillis) 10000)]
    (loop []
      (engine/await-drain-complete! (:ctx hh) :timeout-ms 250)
      (cond (pred (strip ((:text hh)))) true
            (>= (System/currentTimeMillis) deadline) false
            :else (recur)))))

(deftest render-room-message-distinguishes-tool-activity
  (testing "a :role :tool message renders its content with no speaker line"
    (let [lines (render-room-message {:from :var :role :tool
                                      :content "🔧 grep, read_file"} 60 false)
          text  (strip (str/join "\n" lines))]
      (is (str/includes? text "grep, read_file"))
      (is (not (str/includes? text "var:")) "no speaker line for tool activity")))
  (testing "a chat message renders a speaker line + content"
    (let [lines (render-room-message {:from :alice :role :user
                                      :content "hello there"} 60 false)
          text  (strip (str/join "\n" lines))]
      (is (str/includes? text "alice:"))
      (is (str/includes? text "hello there"))))
  (testing "an assistant message renders speaker, markdown body, and inline tool calls"
    (let [lines (render-room-message
                 {:from :var :role :assistant
                  :content "Done — here is the result."
                  :tool-uses [{:tool-use/name "clojure_eval"
                               :tool-use/input {:tool-input.clojure-eval/code "(+ 1 2)"}}]}
                 60 false)
          text  (strip (str/join "\n" lines))]
      (is (str/includes? text "var:") "speaker line")
      (is (str/includes? text "Done — here is the result.") "body")
      (is (str/includes? text "clojure_eval") "inline tool-call name")
      (is (str/includes? text "(+ 1 2)") "inline tool-call code"))))

(deftest render-room-message-trace-mode-expands-reasoning-and-inputs
  (testing "trace? off: a tool-activity row shows only the summary"
    (let [m {:from :var :role :tool :content "🔧 clojure_eval"
             :reasoning "I should compute the product"
             :tool-uses [{:tool-use/name "clojure_eval"
                          :tool-use/input {:tool-input.clojure-eval/code "(* 19 23)"}}]}
          off (strip (str/join "\n" (render-room-message m 60 false)))]
      (is (not (str/includes? off "I should compute")) "reasoning hidden when collapsed")
      (is (not (str/includes? off "(* 19 23)")) "tool input hidden when collapsed")))
  (testing "trace? on: the same row expands reasoning + tool input"
    (let [m {:from :var :role :tool :content "🔧 clojure_eval"
             :reasoning "I should compute the product"
             :tool-uses [{:tool-use/name "clojure_eval"
                          :tool-use/input {:tool-input.clojure-eval/code "(* 19 23)"}}]}
          on (strip (str/join "\n" (render-room-message m 60 true)))]
      (is (str/includes? on "I should compute the product") "reasoning shown in trace")
      (is (str/includes? on "(* 19 23)") "tool input shown in trace"))))

(deftest render-room-message-shows-semantic-activity-correlation
  (let [run-id (java.util.UUID/fromString "12345678-1234-1234-1234-123456789abc")
        lines  (render-room-message
                {:from :var :role :tool :content "used a tool"
                 :run-id run-id
                 :activities [{:activity/kind :tool
                               :activity/verb :invoke
                               :activity/tool-name "clojure_eval"}]}
                60 false)
        text   (strip (str/join "\n" lines))]
    (is (str/includes? text "invoke · clojure_eval"))
    (is (str/includes? text "run 12345678"))))

(defn- room-harness [c room-id extra-signals]
  (h/harness
   {:execution-context c
    :signals (merge {:view-mode :room :current-room room-id
                     :scroll 0 :room-messages []
                     :input (ti/text-input-state :prompt "» ")}
                    extra-signals)
    :render (fn [sm w ht] (dashboard-view sm w ht))
    :on-key (fn [_ _] nil)
    :size   {:width 80 :height 30}}))

(deftest room-view-renders-conversation-and-activity
  (testing "the :room view (mirror) shows chat + tool activity, reactively"
    (let [c    (ctx/create-execution-context)
          room (d/room :tg-view (runtime/world))
          _ (d/post! room (d/message :alice :var "search please"))
          _ (d/post! room (d/message :var :_activity "🔧 grep" nil {:role :tool}))
          _ (d/post! room (d/message :var :alice "found it"))
          hh   (room-harness c :tg-view nil)
          stop-mirror! (start-mirror! hh)]
      (try
        (is (wait-frame hh #(and (str/includes? % "search please")
                                 (str/includes? % "grep")
                                 (str/includes? % "found it")))
            "room view rendered the conversation + tool activity (no nudge)")
        (finally
          (stop-mirror!)
          ((:stop! hh))
          (ctx/close-context! c)
          (d/close-room! room))))))

(deftest room-mirror-rerenders-on-new-message
  (testing "a new bus message re-renders the :room view with no keypress/resize"
    (let [c    (ctx/create-execution-context)
          room (d/room :tg-watch (runtime/world))
          _ (d/post! room (d/message :alice :var "first message"))
          hh   (room-harness c :tg-watch nil)
          stop-mirror! (start-mirror! hh)]
      (try
        (is (wait-frame hh #(str/includes? % "first message")))
        (d/post! room (d/message :var :alice "a fresh reply"))
        (is (wait-frame hh #(str/includes? % "a fresh reply"))
            "new message appeared with no keypress/resize nudge")
        (is (pos? (count ((:get hh) :room-messages))) ":room-messages populated")
        (finally
          (stop-mirror!)
          ((:stop! hh))
          (ctx/close-context! c)
          (d/close-room! room))))))

(deftest room-mirror-clears-status-on-agent-reply
  (testing "the mirror flips :status :idle when an agent reply becomes the
            latest message; tool activity keeps it running"
    (let [c    (ctx/create-execution-context)
          room (d/room :dm-st (runtime/world))
          hh   (room-harness c :dm-st {:status :running
                                       :spinner (spinner/spinner-state :dots)})
          stop-mirror! (start-mirror! hh)]
      (try
        (is (= :running ((:get hh) :status)))
        (d/post! room (d/message :bot :_activity "🔧 grep" nil {:role :tool}))
        (is (wait-frame hh #(str/includes? % "grep")))
        (is (= :running ((:get hh) :status)) "tool activity keeps it running")
        (d/post! room (d/message :bot :alice "done" nil {:role :assistant}))
        (is (loop [n 0] (cond (= :idle ((:get hh) :status)) true
                              (>= n 200) false
                              :else (do (Thread/sleep 20) (recur (inc n)))))
            ":status cleared to :idle when the reply landed")
        (finally
          (stop-mirror!)
          ((:stop! hh))
          (ctx/close-context! c)
          (d/close-room! room))))))

(def ^:private register-room-turn!   turn/register-room-turn!)
(def ^:private unregister-room-turn! turn/unregister-room-turn!)

(deftest dashboards-release-their-own-silent-turn-watches
  (let [room (d/room :silent-turn (runtime/world))
        chat (room-context/ensure-ctx! room :bot {})
        open-dashboard (fn []
                         (let [ctx (ctx/create-execution-context)
                               h (room-harness ctx (:id room) {:status :running})]
                           (assoc h :stop-mirror! (start-mirror! h))))
        first-view (open-dashboard)
        second-view (open-dashboard)]
    (try
      (let [id (register-room-turn! (:id room) :bot chat)]
        (unregister-room-turn! id)
        (is (= [:idle :idle] (mapv #((:get %) :status) [first-view second-view]))))
      ((:stop-mirror! first-view))
      (doseq [h [first-view second-view]] ((:set! h) :status :running))
      (let [id (register-room-turn! (:id room) :bot chat)]
        (unregister-room-turn! id)
        (is (= :running ((:get first-view) :status)))
        (is (= :idle ((:get second-view) :status))))
      (finally
        (unregister-room-turn! (:id room) :bot)
        (doseq [h [first-view second-view]]
          ((:stop-mirror! h))
          ((:stop! h))
          (ctx/close-context! (:ctx h)))
        (d/close-room! room)))))

(deftest daemon-room-turn-registry-cancels
  (testing "the room-turn registry targets the live Run without poisoning the
            reusable chat context"
    (let [world (runtime/world)
          id (random-uuid)
          c (cctx/create-chat-context {:execution-context world :chat-id id :budget-dollars 0.01 :with-sci? false})]
      (try
        (is (not (daemon/room-turn-running? :r1)))
        (let [run-id (register-room-turn! :r1 :bot c)]
          (is (daemon/room-turn-running? :r1))
          (is (= 1 (daemon/cancel-room-turn! nil :r1)) "one turn signalled")
          (is (turn/cancel-requested? run-id))
          (is (= :active (cctx/get-status c)) "chat context remains reusable"))
        (finally
          (unregister-room-turn! :r1 :bot)
          (is (not (daemon/room-turn-running? :r1)) "unregister clears it")
          (is (zero? (daemon/cancel-room-turn! nil :r1)) "nothing left to cancel")
          (cctx/close-chat! c)
          (dh/delete-database {:store {:backend :memory :id id}})
          (v2/release-world! world))))))

(deftest room-escape-cancels-running-turn-else-leaves
  (testing "Esc in :room cancels an in-flight turn (stays in room); when idle
            it leaves to :tree"
    (let [c    (ctx/create-execution-context)
          world (runtime/world)
          id (random-uuid)
          turn (cctx/create-chat-context {:execution-context world :chat-id id :budget-dollars 0.01 :with-sci? false})
          hh   (h/harness
                {:execution-context c
                 :signals {:view-mode :room :current-room :dm-esc
                           :scroll 0 :room-messages []
                           :input (ti/text-input-state :prompt "» ")}
                 :render (fn [sm w ht] (dashboard-view sm w ht))
                 :on-key (fn [sm ev] (dashboard-on-key {:execution-ctx c} sm ev (atom nil)))
                 :size   {:width 80 :height 30}})]
      (try
        (let [run-id (register-room-turn! :dm-esc :bot turn)]
          ((:send-key hh) {:key "escape"})
          (is (turn/cancel-requested? run-id) "Esc cancelled the Run"))
        (is (= :room ((:get hh) :view-mode)) "stayed in the room while cancelling")
        (unregister-room-turn! :dm-esc :bot)
        ((:send-key hh) {:key "escape"})
        (is (= :tree ((:get hh) :view-mode)) "Esc when idle returns to the tree")
        (finally
          (unregister-room-turn! :dm-esc :bot)
          ((:stop! hh))
          (ctx/close-context! c)
          (cctx/close-chat! turn)
          (dh/delete-database {:store {:backend :memory :id id}})
          (v2/release-world! world))))))

(deftest create-room-from-dashboard
  (let [c (ctx/create-execution-context)
        requests (atom [])
        hh (h/harness {:execution-context c
                       :signals {:view-mode :create-room
                                 :input (ti/text-input-state :value "  demo  ")}
                       :render (fn [_ _ _] [])
                       :on-key (fn [signals event] (dashboard-on-key {} signals event (atom nil)))})]
    (try
      (with-redefs [rooms/create-room! (fn [opts] (swap! requests conj opts) :demo)]
        ((:send-key hh) {:key "enter"}))
      (is (= [{:title "demo" :slug "demo" :type :internal}] @requests))
      (is (= :tree ((:get hh) :view-mode)))
      (finally
        ((:stop! hh))
        (ctx/close-context! c)))))

(deftest room-input-routes-to-agent-and-reply-renders
  (testing "typing in a 1-agent room addresses that agent via room-target (no
            UI selection, no adapter); the agent's reply lands in the room and
            the mirror renders it — no daemon, no LLM"
    (let [c    (ctx/create-execution-context)
          room (d/room :dm-bot (runtime/world))
          _ (d/join room (d/scripted :bot ["reply from bot"] (:ctx room)))
          hh   (h/harness
                {:execution-context c
                 :signals {:view-mode :room :current-room :dm-bot
                           :scroll 0 :room-messages []
                           :input (ti/text-input-state :prompt "» " :value "ping")}
                 :render (fn [sm w ht] (dashboard-view sm w ht))
                 :on-key (fn [sm ev] (dashboard-on-key {:execution-ctx c} sm ev (atom nil)))
                 :size   {:width 80 :height 30}})
          stop-mirror! (start-mirror! hh)]
      (try
        ((:send-key hh) {:key "enter"})
        (is (wait-frame hh #(and (str/includes? % "ping")
                                 (str/includes? % "reply from bot")))
            "user message + agent reply both rendered in the room")
        (let [msgs (d/messages room {:limit 50})
              u    (first (filter #(= :local (:from %)) msgs))]
          (is (some? u) "user message present, from :local")
          (is (= "ping" (:content u))))
        (finally
          (stop-mirror!)
          ((:stop! hh))
          (ctx/close-context! c)
          (d/close-room! room))))))
