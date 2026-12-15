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
            [org.replikativ.spindel.core :as spindel]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.agent.turn :as turn]
            [dvergr.agent.run :as run]
            [dvergr.rooms.messages :as messages]
            [dvergr.agent.room-context :as room-context]
            [dvergr.chat.context :as cctx]
            [org.replikativ.spindel-tui.components.text-input :as ti]
            [org.replikativ.spindel-tui.components.spinner :as spinner]
            [org.replikativ.spindel-tui.harness :as h]
            [org.replikativ.spindel-tui.sinks :as sinks]
            [org.replikativ.spindel-tui.tui :as tui]
            [org.replikativ.spindel.diagnostics :as diag]))

(def ^:private strip h/strip-ansi)
(def ^:private timeout-ms 10000)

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
  (let [cleanups (atom [])
        accepting? (atom true)
        publish! #(#'app/publish-to-ui! (:world hh) accepting? %)]
    (start-room-mirror! hh publish! #(swap! cleanups conj %))
    (fn []
      (when (compare-and-set! accepting? true false)
        (#'app/cleanup! (rseq @cleanups))))))

(defn- wait-frame [hh pred]
  (boolean
   ((:await-frame hh) #(pred (strip (str/join "\n" (:lines %)))) timeout-ms nil)))

(defn- signal-value [hh k]
  (spindel/value (get-in hh [:signals k]) timeout-ms ::timeout))

(defn- await-signal [hh k expected]
  (let [result (promise)
        withdraw (spindel/observe! (get-in hh [:signals k])
                                   (fn [value error?]
                                     (when (and (not error?) (= expected value))
                                       (deliver result value))))]
    (try
      (deref result timeout-ms ::timeout)
      (finally (withdraw)))))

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

(defn- render-harness [opts]
  (let [on-key (:on-key opts)
        hh (h/harness
            (assoc opts :on-key
                   (fn [signals {handled ::handled :as event}]
                     (try
                       (on-key signals event)
                       (finally (deliver handled true))))))]
    (assoc hh :send-key
           (fn [event]
             (let [handled (promise)]
               ((:post-key! hh) (assoc event ::handled handled))
               (is (true? (deref handled timeout-ms false)) "controller dispatched input"))))))

(defn- room-harness [room-id extra-signals]
  (render-harness
   {:signals (merge {:view-mode :room :current-room room-id
                     :scroll 0 :room-messages nil :status :idle
                     :input (ti/text-input-state :prompt "» ")}
                    extra-signals)
    :render (fn [sm w ht] (dashboard-view sm w ht))
    :on-key (fn [_ _] nil)
    :size   {:width 80 :height 30}}))

(deftest room-view-renders-conversation-and-activity
  (testing "the :room view (mirror) shows chat + tool activity, reactively"
    (let [room (d/room :tg-view (runtime/world))
          _ (d/post! room (d/message :alice :var "search please"))
          _ (d/post! room (d/message :var :_activity "🔧 grep" nil {:role :tool}))
          _ (d/post! room (d/message :var :alice "found it"))
          hh   (room-harness :tg-view nil)
          stop-mirror! (start-mirror! hh)]
      (try
        (is (wait-frame hh #(and (str/includes? % "search please")
                                 (str/includes? % "grep")
                                 (str/includes? % "found it")))
            "room view rendered the conversation + tool activity (no nudge)")
        (finally
          (stop-mirror!)
          ((:stop! hh))
          (d/close-room! room))))))

(deftest room-view-fits-the-terminal-width
  (testing "every line of the :room view, hints included, fits the terminal after a resize"
    (let [room (d/room :tg-width (runtime/world))
          _ (d/post! room (d/message :alice :var "width probe"))
          hh (room-harness :tg-width nil)
          stop-mirror! (start-mirror! hh)]
      (try
        (is (wait-frame hh #(str/includes? % "width probe")))
        (doseq [[w h] [[80 30] [50 20]]]
          ((:resize hh) w h)
          (is ((:await-frame hh)
               (fn [{:keys [lines width]}]
                 (and (= w width)
                      (str/includes? (strip (str/join "\n" lines)) "width probe")
                      (every? #(<= (count (strip %)) w) lines)))
               timeout-ms nil)
              (str "no line wider than " w)))
        (finally
          (stop-mirror!)
          ((:stop! hh))
          (d/close-room! room))))))

(deftest room-mirror-rerenders-on-new-message
  (testing "a new bus message re-renders the :room view with no keypress/resize"
    (let [room (d/room :tg-watch (runtime/world))
          _ (d/post! room (d/message :alice :var "first message"))
          hh   (room-harness :tg-watch nil)
          stop-mirror! (start-mirror! hh)]
      (try
        (is (wait-frame hh #(str/includes? % "first message")))
        (d/post! room (d/message :var :alice "a fresh reply"))
        (is (wait-frame hh #(str/includes? % "a fresh reply"))
            "new message appeared with no keypress/resize nudge")
        (is (seq (:messages (signal-value hh :room-messages))) ":room-messages populated")
        (finally
          (stop-mirror!)
          ((:stop! hh))
          (d/close-room! room))))))

(deftest room-mirror-clears-status-on-agent-reply
  (testing "the mirror flips :status :idle when an agent reply becomes the
            latest message; tool activity keeps it running"
    (let [room (d/room :dm-st (runtime/world))
          hh   (room-harness :dm-st {:status :running
                                     :spinner (spinner/spinner-state :dots)})
          stop-mirror! (start-mirror! hh)]
      (try
        (is (= :running (signal-value hh :status)))
        (d/post! room (d/message :bot :_activity "🔧 grep" nil {:role :tool}))
        (is (wait-frame hh #(str/includes? % "grep")))
        (is (= :running (signal-value hh :status)) "tool activity keeps it running")
        (d/post! room (d/message :bot :alice "done" nil {:role :assistant}))
        (is (= :idle (await-signal hh :status :idle))
            ":status cleared to :idle when the reply landed")
        (finally
          (stop-mirror!)
          ((:stop! hh))
          (d/close-room! room))))))

(def ^:private register-room-turn!   turn/register-room-turn!)
(def ^:private unregister-room-turn! turn/unregister-room-turn!)

(deftest dashboards-release-their-own-silent-turn-watches
  (let [room (d/room :silent-turn (runtime/world))
        chat (room-context/ensure-ctx! room :bot {})
        open-dashboard (fn []
                         (let [h (room-harness (:id room) {:status :running})]
                           (assoc h :stop-mirror! (start-mirror! h))))
        first-view (open-dashboard)
        second-view (open-dashboard)]
    (try
      (let [id (register-room-turn! (:id room) :bot chat)]
        (unregister-room-turn! id)
        (is (= [:idle :idle] (mapv #(await-signal % :status :idle) [first-view second-view]))))
      ((:stop-mirror! first-view))
      (doseq [h [first-view second-view]] ((:set! h) :status :running))
      (let [id (register-room-turn! (:id room) :bot chat)]
        (unregister-room-turn! id)
        (is (= :running (signal-value first-view :status)))
        (is (= :idle (await-signal second-view :status :idle))))
      (finally
        (unregister-room-turn! (:id room) :bot)
        (doseq [h [first-view second-view]]
          ((:stop-mirror! h))
          ((:stop! h)))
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
          (is (empty? (run/active-runs :r1)) "unregister retires the Run")
          (is (zero? (daemon/cancel-room-turn! nil :r1)) "nothing left to cancel")
          (cctx/close-chat! c)
          (dh/delete-database {:store {:backend :memory :id id}})
          (spindel/release-world! world)
          (is (spindel/await-complete world timeout-ms false)))))))

(deftest room-escape-cancels-running-turn-else-leaves
  (testing "Esc in :room cancels an in-flight turn (stays in room); when idle
            it leaves to :tree"
    (let [world (runtime/world)
          id (random-uuid)
          turn (cctx/create-chat-context {:execution-context world :chat-id id :budget-dollars 0.01 :with-sci? false})
          hh   (render-harness
                {:signals {:view-mode :room :current-room :dm-esc
                           :scroll 0 :room-messages nil :status :idle
                           :input (ti/text-input-state :prompt "» ")}
                 :render (fn [sm w ht] (dashboard-view sm w ht))
                 :on-key (fn [sm ev] (dashboard-on-key {} sm ev {}))
                 :size   {:width 80 :height 30}})]
      (try
        (let [run-id (register-room-turn! :dm-esc :bot turn)]
          ((:send-key hh) {:key "escape"})
          (is (turn/cancel-requested? run-id) "Esc cancelled the Run"))
        (is (= :room (signal-value hh :view-mode)) "stayed in the room while cancelling")
        (unregister-room-turn! :dm-esc :bot)
        ((:send-key hh) {:key "escape"})
        (is (= :tree (signal-value hh :view-mode)) "Esc when idle returns to the tree")
        (finally
          (unregister-room-turn! :dm-esc :bot)
          ((:stop! hh))
          (cctx/close-chat! turn)
          (dh/delete-database {:store {:backend :memory :id id}})
          (spindel/release-world! world)
          (is (spindel/await-complete world timeout-ms false)))))))

(deftest create-room-from-dashboard
  (let [requests (atom [])
        hh (render-harness {:signals {:view-mode :create-room
                                      :input (ti/text-input-state :value "  demo  ")}
                            :render (fn [_ _ _] [])
                            :on-key (fn [signals event] (dashboard-on-key {} signals event {}))})]
    (try
      (with-redefs [rooms/create-room! (fn [opts] (swap! requests conj opts) :demo)]
        ((:send-key hh) {:key "enter"}))
      (is (= [{:title "demo" :slug "demo" :type :internal}] @requests))
      (is (= :tree (signal-value hh :view-mode)))
      (finally
        ((:stop! hh))))))

(deftest room-input-routes-to-agent-and-reply-renders
  (testing "typing in a 1-agent room addresses that agent via room-target (no
            UI selection, no adapter); the agent's reply lands in the room and
            the mirror renders it — no daemon, no LLM"
    (let [room (d/room :dm-bot (runtime/world))
          _ (d/join room (d/scripted :bot ["reply from bot"] (:ctx room)))
          hh   (render-harness
                {:signals {:view-mode :room :current-room :dm-bot
                           :scroll 0 :room-messages nil :status :idle
                           :input (ti/text-input-state :prompt "» " :value "ping")}
                 :render (fn [sm w ht] (dashboard-view sm w ht))
                 :on-key (fn [sm ev] (dashboard-on-key {} sm ev {}))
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
          (d/close-room! room))))))

(deftest room-switch-fences-the-previous-observer
  (let [first-room (d/room :tui-first (runtime/world))
        next-room (d/room :tui-next (runtime/world))
        first-signal (messages/messages-signal first-room)
        old-callback (promise)
        observe! spindel/observe!
        hh (room-harness (:id first-room) nil)
        stop-mirror! (with-redefs [spindel/observe! (fn [signal callback]
                                                      (when (identical? signal first-signal)
                                                        (deliver old-callback callback))
                                                      (observe! signal callback))]
                       (let [stop! (start-mirror! hh)]
                         (is (ifn? (deref old-callback timeout-ms nil)))
                         stop!))]
    (try
      (d/post! first-room (d/message :alice :local "first room"))
      (is (wait-frame hh #(str/includes? % "first room")))
      (d/post! next-room (d/message :bob :local "next room"))
      ((:set! hh) :current-room (:id next-room))
      (is (wait-frame hh #(str/includes? % "next room")))
      ((:set! hh) :status :running)
      (when-let [callback (deref old-callback 0 nil)]
        (callback [{:from :alice :role :assistant :content "old room callback"}] false))
      (is (= (:id next-room) (:id (signal-value hh :room-messages))))
      (is (= :running (signal-value hh :status)))
      (is (not (str/includes? ((:text hh)) "old room callback")))
      (finally
        (stop-mirror!)
        ((:stop! hh))
        (d/close-room! first-room)
        (d/close-room! next-room)))))

(deftest dashboard-owns-the-world-through-controller-shutdown
  (let [start! tui/start!
        release! spindel/release-world!
        started (promise)
        runs-at-release (promise)]
    (with-redefs [tui/start! (fn [opts]
                               (let [sink (sinks/mock-sink)
                                     ctrl (start! (assoc opts :sink sink))]
                                 (deliver started ctrl)
                                 ctrl))
                  spindel/release-world! (fn [world]
                                           (when (identical? world (:world (deref started 0 nil)))
                                             (deliver runs-at-release
                                                      (:runs (diag/census world))))
                                           (release! world))]
      (let [result (future (app/run {}))
            ctrl (deref started timeout-ms nil)]
        (try
          (is (some? ctrl))
          (when ctrl
            (let [frame-text #(str/join "\n" (:lines (peek (sinks/frames (:sink ctrl)))))]
              ;; Use a separate sink watch to witness frames from the production run.
              (doseq [[key title] [[nil "Rooms · Agents · Forks"] ["tab" "Processes"]]]
                (let [frame (promise)
                      frames (:frames (:sink ctrl))
                      watch-key (Object.)
                      check! #(when (str/includes? (frame-text) title) (deliver frame true))]
                  (add-watch frames watch-key (fn [_ _ _ _] (check!)))
                  (try
                    (when key ((:post-key! ctrl) {:key key}))
                    (check!)
                    (is (true? (deref frame timeout-ms false)) title)
                    (finally (remove-watch frames watch-key)))))
              (is (not (spindel/complete? (:world ctrl))))
              (let [advanced (promise)
                    withdraw (spindel/observe! (get-in ctrl [:signals :spinner])
                                               (fn [state error?]
                                                 (when (and (not error?) (pos? (:frame state)))
                                                   (deliver advanced true))))]
                (try
                  (reset! (get-in ctrl [:signals :status]) :running)
                  (is (true? (deref advanced timeout-ms false)) "owned spinner advanced")
                  (finally (withdraw))))
              ((:post-key! ctrl) {:key "ctrl+c"})
              (is (identical? ctrl (deref result timeout-ms nil)))
              (is (false? @(:running ctrl)))
              (is (spindel/complete? (:world ctrl)))
              (is (= 0 (deref runs-at-release 0 ::missing)) "all UI runs joined before release")))
          (finally
            (when ctrl ((:stop! ctrl)))
            (future-cancel result)))))))

(deftest controller-startup-failure-completes-ui-world
  (let [captured (atom nil)
        failure (ex-info "injected controller startup failure" {})]
    (with-redefs [tui/start! (fn [opts]
                               (reset! captured (:world opts))
                               (throw failure))]
      (is (identical? failure (try (app/run {}) (catch Throwable t t)))))
    (is (some? @captured))
    (when-let [world @captured]
      (is (spindel/await-complete world timeout-ms false)))))

(deftest background-jobs-have-bounded-admission-and-join-on-cleanup
  (let [world (spindel/world {:inline? false})
        cleanups (atom [])
        submit! (#'app/start-background-work! world #(swap! cleanups conj %))
        release (promise)
        ran (java.util.concurrent.CountDownLatch. 32)]
    (try
      (dotimes [_ 32]
        (is (true? (submit! #(do (deref release 10000 nil) (.countDown ran))))))
      (is (false? (submit! (fn [] :overflow))))
      (deliver release true)
      (is (.await ran 10 java.util.concurrent.TimeUnit/SECONDS))
      (finally
        (deliver release true)
        (#'app/cleanup! (rseq @cleanups))
        (spindel/release-world! world)))))
