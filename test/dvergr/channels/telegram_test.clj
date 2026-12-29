(ns dvergr.channels.telegram-test
  "Tests for the Telegram channel with mock HTTP."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [dvergr.channels.core :as ch]
            [dvergr.channels.telegram :as tg]
            [dvergr.tools :as tools]
            [dvergr.test-registries :as test-registries]
            [babashka.http-client :as http]))

;; ============================================================================
;; Fixtures
;; ============================================================================

(use-fixtures :each test-registries/fixture)

;; ============================================================================
;; Mock Telegram API
;; ============================================================================

(def ^:private mock-responses (atom {}))

(defn- install-mock-api!
  "Replace the Telegram api-call with a mock that returns canned responses."
  [responses]
  (reset! mock-responses responses))

(defn- mock-http-post [url _opts]
  (let [method (last (clojure.string/split url #"/"))
        response (get @mock-responses method)]
    (if response
      {:status 200
       :body (jsonista.core/write-value-as-string
              {:ok true :result response})}
      {:status 404
       :body (jsonista.core/write-value-as-string
              {:ok false :description (str "Mock: no response for " method)})})))

;; ============================================================================
;; Tests
;; ============================================================================

(deftest test-make-telegram
  (testing "make-telegram creates valid channel"
    (let [ch (tg/make-telegram {:token "123456:ABC" :poll? false})]
      (is (= :telegram (:type ch)))
      (is (keyword? (:id ch)))
      (is (contains? (:capabilities ch) :tg/send-text))
      (is (contains? (:capabilities ch) :tg/receive))
      (is (contains? (:capabilities ch) :tg/send-photo))
      (is (contains? (:capabilities ch) :tg/get-updates))
      (is (contains? (:capabilities ch) :tg/chat-info)))))

(deftest test-default-permissions
  (testing "Default permissions exclude send-photo"
    (let [ch (tg/make-telegram {:token "123456:ABC" :poll? false})]
      (is (contains? (:permissions ch) :tg/send-text))
      (is (contains? (:permissions ch) :tg/receive))
      (is (contains? (:permissions ch) :tg/get-updates))
      (is (contains? (:permissions ch) :tg/chat-info))
      (is (not (contains? (:permissions ch) :tg/send-photo))))))

(deftest test-custom-permissions
  (testing "Custom permissions override defaults"
    (let [ch (tg/make-telegram {:token "123456:ABC"
                                :poll? false
                                :permissions #{:tg/send-text :tg/send-photo}})]
      (is (= #{:tg/send-text :tg/send-photo} (:permissions ch))))))

(deftest test-connect-registers-tools
  (testing "Connecting registers tools in global registry and MCP"
    (let [tg-ch (tg/make-telegram {:token "123456:ABC" :poll? false})]
      ;; Connect without polling
      (with-redefs [http/post mock-http-post]
        (install-mock-api! {"getUpdates" []})
        (ch/connect! tg-ch))

      ;; Default permission tools should be registered
      (is (some? (tools/get-tool "telegram_send")))
      (is (some? (tools/get-tool "telegram_updates")))
      (is (some? (tools/get-tool "telegram_chat_info")))
      (is (some? (tools/get-tool "telegram_poll")))

      ;; telegram_send_photo should NOT be registered (not in default permissions)
      (is (nil? (tools/get-tool "telegram_send_photo")))

      ;; Clean up
      (ch/disconnect! (:id tg-ch)))))

(deftest test-send-message-tool
  (testing "telegram_send tool calls Telegram API"
    (let [tg-ch (tg/make-telegram {:token "123456:ABC" :poll? false})
          sent-requests (atom [])]
      (with-redefs [http/post
                    (fn [url opts]
                      (let [method (last (clojure.string/split url #"/"))
                            body (jsonista.core/read-value (:body opts)
                                                           (jsonista.core/object-mapper {:decode-key-fn keyword}))]
                        (swap! sent-requests conj {:method method :body body})
                        {:status 200
                         :body (jsonista.core/write-value-as-string
                                {:ok true
                                 :result {:message_id 42
                                          :chat {:id (:chat_id body)}}})}))]
        (ch/connect! tg-ch)

        (let [ctx (tools/make-context {:principal dvergr.principal/local-principal :cwd "."})
              result (tools/execute "telegram_send"
                                    {:chat_id 12345 :text "Hello!"}
                                    ctx)]
          (is (= :success (:type result)))
          (is (clojure.string/includes? (:content result) "Message sent"))
          (is (clojure.string/includes? (:content result) "12345")))

        ;; Verify API was called
        (is (some #(= "sendMessage" (:method %)) @sent-requests))

        (ch/disconnect! (:id tg-ch))))))

(deftest test-get-updates-tool
  (testing "telegram_updates tool returns normalized messages"
    (let [tg-ch (tg/make-telegram {:token "123456:ABC" :poll? false})]
      (with-redefs [http/post
                    (fn [_url _opts]
                      {:status 200
                       :body (jsonista.core/write-value-as-string
                              {:ok true
                               :result [{:update_id 100
                                         :message {:message_id 1
                                                   :from {:id 999 :username "testuser" :first_name "Test"}
                                                   :chat {:id 12345}
                                                   :text "Hello bot!"
                                                   :date 1700000000}}]})})]
        (ch/connect! tg-ch)

        (let [ctx (tools/make-context {:principal dvergr.principal/local-principal :cwd "."})
              result (tools/execute "telegram_updates" {:limit 5} ctx)]
          (is (= :success (:type result)))
          (is (clojure.string/includes? (:content result) "Test"))
          (is (clojure.string/includes? (:content result) "Hello bot!")))

        (ch/disconnect! (:id tg-ch))))))

(deftest test-disconnect-unregisters-tools
  (testing "Disconnecting unregisters all channel tools"
    (let [tg-ch (tg/make-telegram {:token "123456:ABC" :poll? false})]
      (with-redefs [http/post mock-http-post]
        (install-mock-api! {"getUpdates" []})
        (ch/connect! tg-ch))

      (is (some? (tools/get-tool "telegram_send")))

      (ch/disconnect! (:id tg-ch))

      (is (nil? (tools/get-tool "telegram_send")))
      (is (nil? (tools/get-tool "telegram_updates"))))))

(deftest test-on-message-wiring
  (testing "Incoming messages are dispatched to on-message callback"
    (let [received (atom [])
          tg-ch (tg/make-telegram {:token "123456:ABC" :poll? false})]
      (with-redefs [http/post mock-http-post]
        (install-mock-api! {"getUpdates" []})
        (ch/connect! tg-ch :on-message (fn [msg] (swap! received conj msg))))

      ;; Simulate what the polling loop would do
      (let [on-msg (:on-message @(:state tg-ch))]
        (is (fn? on-msg))
        (on-msg {:channel :telegram :text "test message"})
        (is (= 1 (count @received)))
        (is (= "test message" (:text (first @received)))))

      (ch/disconnect! (:id tg-ch)))))

(deftest test-token-validation
  (testing "make-telegram requires non-empty token"
    (is (thrown? AssertionError
                 (tg/make-telegram {:token ""})))))

(deftest messages-in-order-and-confirmed-after-they-are-kept
  (let [update (fn [id] {:update_id id :message {:message_id (* 10 id) :chat {:id 1} :date 1 :text (str id)}})
        telegram (atom (mapv update (range 1 5)))   ; what Telegram still has
        kept (atom []) attempts (atom []) waited (atom []) offsets (atom [])
        run! (fn [handle!]
               (let [polls (atom 0)]
                 (with-redefs [tg/api-call (fn [_ method {:keys [offset]}]
                                             (is (= "getUpdates" method))
                                             (swap! offsets conj offset)
                                             (swap! polls inc)
                                             (when (= 2 @polls) (throw (ex-info "x" {:description "Conflict"})))
                                             (swap! telegram (fn [all] (filterv #(<= offset (:update_id %)) all))))]
                   (tg/receive! "t" {:handle! handle! :pause! #(swap! waited conj %)
                                     :running? #(or (< @polls 3) (seq @telegram))}))))]
    (testing "what is not kept comes again, before anything that was said later"
      (run! (fn [{:keys [text]}]
              (swap! attempts conj text)
              (when (and (= "2" text) (< (count (filter #{"2"} @attempts)) 3)) (throw (ex-info "disk full" {})))
              (swap! kept conj text)))
      (is (= ["1" "2" "3" "4"] @kept))
      (is (= ["1" "2" "2" "2" "3" "4"] @attempts))
      (is (= [] @telegram))
      (is (= [0 2 2 2 5] @offsets) "nothing is confirmed before it is kept")
      (is (= 3 (count @waited))))
    (testing "one that always fails is left out after a while"
      (reset! telegram (mapv update (range 5 8))) (reset! kept [])
      (run! (fn [{:keys [text]}] (if (= "6" text) (throw (ex-info "bad" {})) (swap! kept conj text))))
      (is (= ["5" "7"] @kept)))
    (testing "who stops while handling confirms nothing more"
      (reset! telegram (mapv update (range 8 10))) (reset! offsets [])
      (let [on? (atom true)]
        (with-redefs [tg/api-call (fn [_ _ {:keys [offset]}] (swap! offsets conj offset) @telegram)]
          (tg/receive! "t" {:handle! (fn [_] (reset! on? false)) :running? #(deref on?)})))
      (is (= [0] @offsets)))))

(def ^:private group-updates ["message" "edited_message" "my_chat_member"])

(deftest a-host-receives-whole-updates-before-acknowledging
  (let [message {:message_id 17 :chat {:id -99} :message_thread_id 4 :reply_to_message {:message_id 12}}
        batch [{:update_id 71 :message message}
               {:update_id 72 :edited_message (assoc message :text "Wednesday")}
               ;; Already queued when the host changed its subscription.
               {:update_id 73 :callback_query {:id "old"}}
               {:update_id 74 :my_chat_member {:chat {:id -99} :new_chat_member {:status "left"}}}]
        calls (atom []) seen (atom [])]
    (with-redefs [tg/api-call (fn [_ method {:keys [offset allowed_updates]}]
                                (is (= "getUpdates" method))
                                (is (= group-updates allowed_updates))
                                (case (count (swap! calls conj offset))
                                  1 batch
                                  2 []
                                  3 [{:update_id 3 :message message}]
                                  []))]
      (tg/receive-updates! "t" {:allowed-updates group-updates
                                :handle! #(do (swap! seen conj %) :ack)
                                :running? #(< (count @calls) 4)}))
    (is (= [0 75 0 4] @calls))
    (is (= (conj batch {:update_id 3 :message message}) @seen))))

(deftest failed-storage-stops-before-confirming-or-dispatching-later-updates
  (let [queue (atom (mapv #(hash-map :update_id %) [21 22 23]))
        calls (atom []) handled (atom [])
        keep! (fn [f]
                (with-redefs [tg/api-call (fn [_ _ {:keys [offset]}]
                                            (swap! calls conj offset)
                                            (swap! queue #(filterv (fn [u] (>= (:update_id u) offset)) %)))]
                  (tg/receive-updates! "t"
                                       {:allowed-updates group-updates
                                        :running? #(and (seq @queue) (< (count @calls) 12))
                                        :pause! (constantly nil)
                                        :handle! (fn [{id :update_id}]
                                                   (swap! handled conj id)
                                                   (f id))})))]
    (let [error (try
                  (keep! (fn [id] (cond
                                    (= id 21) :ack
                                    (even? (count @handled)) (throw (ex-info "private message" {}))
                                    :else nil)))
                  (catch clojure.lang.ExceptionInfo e e))]
      (is (= {:reason :unacknowledged :update-id 22} (ex-data error)))
      (is (= [0 22 22 22 22] @calls))
      (is (= [21 22 22 22 22 22] @handled)))
    (testing "a replacement receiver resumes at the first unconfirmed update"
      (keep! (constantly :ack))
      (is (= [22 23] (take-last 2 @handled)))
      (is (empty? @queue)))))

(deftest a-failed-update-cannot-disappear-between-polls
  (let [calls (atom []) seen (atom [])]
    (with-redefs [tg/api-call (fn [_ _ {:keys [offset]}]
                                (case (count (swap! calls conj offset))
                                  1 [{:update_id 11}]
                                  2 (throw (ex-info "network" {}))
                                  [{:update_id 12}]))]
      (is (= {:reason :missing-update :update-id 11}
             (try
               (tg/receive-updates! "t" {:allowed-updates group-updates
                                         :running? #(< (count @calls) 4)
                                         :pause! (constantly nil)
                                         :handle! #(do (swap! seen conj (:update_id %)) nil)})
               (catch clojure.lang.ExceptionInfo e (ex-data e)))))
      (is (= [11] @seen))
      (is (= [0 0 0] @calls)))))

(deftest a-host-can-stop-and-report-a-polling-failure
  (doseq [[code attempts] [[409 1] [401 1] [503 5]]]
    (let [calls (atom 0)]
      (with-redefs [tg/api-call (fn [& _]
                                  (swap! calls inc)
                                  (throw (ex-info "private detail" {:error_code code})))]
        (is (= {:reason :poll-failed :error-code code}
               (try
                 (tg/receive-updates! "t" {:allowed-updates group-updates
                                           :running? #(< @calls 6)
                                           :pause! (constantly nil)
                                           :handle! (constantly :ack)})
                 (catch clojure.lang.ExceptionInfo e (ex-data e)))))
        (is (= attempts @calls))))))

(deftest a-host-must-choose-update-types-and-an-acknowledging-handler
  (with-redefs [tg/api-call (fn [& _] (is false "no request for an invalid subscription"))]
    (doseq [options [{:allowed-updates group-updates}
                     {:allowed-updates [] :handle! identity}
                     {:allowed-updates [:message] :handle! identity}]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Expected" (tg/receive-updates! "t" options))))))

(deftest a-stop-between-commit-and-confirmation-leaves-the-update-for-replay
  (let [running? (atom true) offsets (atom []) attempts (atom [])
        receive (fn [commit!]
                  (tg/receive-updates! "t" {:allowed-updates group-updates
                                            :running? #(and @running? (< (count @offsets) 5))
                                            :handle! (fn [{id :update_id}]
                                                       (swap! attempts conj id)
                                                       (commit! id)
                                                       :ack)}))]
    (with-redefs [tg/api-call (fn [_ _ {:keys [offset]}]
                                (swap! offsets conj offset)
                                (if (zero? offset)
                                  [{:update_id 4} {:update_id 7}]
                                  (do (reset! running? false) [])))]
      (receive (fn [_] (reset! running? false)))
      (is (= [0] @offsets))
      (is (= [4] @attempts))
      (reset! running? true)
      (receive identity)
      (is (= [0 0 8] @offsets))
      (is (= [4 4 7] @attempts)))))
