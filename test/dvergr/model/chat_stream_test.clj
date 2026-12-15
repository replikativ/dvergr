(ns dvergr.model.chat-stream-test
  "A response stream that goes quiet stalls its call (spec-v2 K5): the call is
   cancelled and the stream closed, not waited on until something above gives
   up."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.discourse.generation :as gen]
            [dvergr.model.chat :as chat]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.host :as host]
            [dvergr.runtime.host-scope :as host-scope]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.model.provider :as p]
            [dvergr.model.gateway :as gateway])
  (:import [java.io ByteArrayInputStream]
           [java.net InetSocketAddress]
           [java.net.http HttpTimeoutException]
           [com.sun.net.httpserver HttpServer HttpHandler]))

(def ^:private events
  (str "data: {\"type\":\"response.output_text.delta\",\"delta\":\"ok\"}\n\n"
       "data: {\"type\":\"response.completed\",\"response\":{\"id\":\"r1\",\"model\":\"m\",\"usage\":{}}}\n\n"))

(defn- provider []
  (reify
    p/LLMProvider
    (provider-id [_] :test-stream)
    (api-type [_] :openai-responses)
    (build-request [_ _ _] {:url "http://test.invalid" :headers {} :body {}})
    (create-accumulator [_ _] {:content ""})
    (accumulate-event [_ state type event _]
      (if (= "response.output_text.delta" type) (update state :content str (:delta event)) state))
    (extract-response [_ state] {:content (:content state) :stop-reason :end-turn})))

(defn- silent-stream
  "Headers arrived, then nothing; closing it aborts the blocked read, as
   closing an HTTP response body does."
  [closed]
  (proxy [java.io.InputStream] []
    (read ([] (deref closed) (throw (java.io.IOException. "closed")))
      ([_ _ _] (deref closed) (throw (java.io.IOException. "closed"))))
    (close [] (deliver closed true))))

(defn- with-stub-provider [make-request f]
  (with-redefs-fn {#'dvergr.model.providers/ensure-initialized! (constantly nil)
                   #'dvergr.model.registry/resolve-alias identity
                   #'dvergr.model.registry/get-model! (constantly {:id "m" :provider :test-stream})
                   #'dvergr.model.registry/supports? (constantly true)
                   #'dvergr.model.registry/get-quirk (constantly nil)
                   #'dvergr.model.providers/get-provider! (fn [_] (provider))
                   #'dvergr.model.chat/make-request make-request}
    f))

(deftest a-stalled-stream-cancels-the-call-and-is-closed
  (let [calls (atom 0)
        closed (promise)
        worker-exited (promise)
        exited-before-interrupt (promise)
        cancel! host-scope/cancel!
        w (rctx/world)]
    (try
      (with-redefs-fn
        {#'chat/calculate-backoff (constantly 0)
         #'host-scope/cancel! (fn [scope]
                                (let [result (cancel! scope)]
                                  ;; Let the worker see the failed read before
                                  ;; the host cancellation path interrupts it.
                                  (deliver exited-before-interrupt (deref worker-exited 5000 false))
                                  result))}
        #(with-stub-provider
           (fn [& _] (swap! calls inc) {:status 200 :body (silent-stream closed)})
           (fn []
             (let [t (spindel/with-world w
                       (binding [chat/*stream-idle-ms* 300]
                         (spindel/task (host/stall-bounded
                                        (try
                                          (chat/chat [{:role "user" :content "hi"}] {:model "m" :provider :test-stream})
                                          (finally (deliver worker-exited true)))))))
                   e (try (spindel/value t 10000 ::timeout) (catch clojure.lang.ExceptionInfo e e))]
               (is (= ::host/stalled (:type (ex-data e))) (pr-str e))
               (is (true? (spindel/await-joined t 5000 false)) "the call joined")
               (is (realized? closed) "the stalled stream was closed")
               (is (true? (deref exited-before-interrupt 5000 false)))
               (is (= 1 @calls) "closing a stalled stream does not dispatch again")))))
      (finally
        (spindel/release-world! w)
        (is (true? (spindel/await-complete w 5000 false)))))))

(deftest a-stalled-generation-delivers-its-error
  (let [closed (promise)
        w (rctx/world)]
    (try
      (with-stub-provider
        (fn [& _] {:status 200 :body (silent-stream closed)})
        (fn []
          (let [h (binding [chat/*stream-idle-ms* 300]
                    (gen/future-handle w #(chat/chat [{:role "user" :content "hi"}]
                                                     {:model "m" :provider :test-stream})))
                v (spindel/value (:done h) 10000 ::timeout)]
            (is (gen/error-result? v) (pr-str v))
            (is (re-find #"timed out" (str (::gen/error v))))
            ;; :done is delivered at once (Q8 (a)); the stalled call is
            ;; closed by its cancellation right after
            (is (true? (deref closed 5000 false))))))
      (finally
        (spindel/release-world! w)
        (is (true? (spindel/await-complete w 5000 false)))))))

(deftest a-stream-that-sends-is-read-to-its-end
  (with-stub-provider
    (fn [& _] {:status 200 :body (ByteArrayInputStream. (.getBytes events "UTF-8"))})
    (fn []
      (let [w (rctx/world)]
        (try
          (is (= "ok" (:content (spindel/value (spindel/with-world w
                                                 (spindel/task (host/stall-bounded
                                                                (chat/chat [{:role "user" :content "hi"}]
                                                                           {:model "m" :provider :test-stream}))))
                                               10000 ::timeout))))
          (finally (spindel/release-world! w)))))))

(defn- http-server [handler]
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)]
    (.createContext server "/" (reify HttpHandler (handle [_ exchange] (handler exchange))))
    (.start server)
    server))

(defn- open-local-request [server]
  (let [origin (str "http://127.0.0.1:" (.getPort (.getAddress server)))]
    (#'chat/make-request :test-stream origin {} {} (gateway/unauthenticated-credentials #{origin}) {})))

(deftest response-headers-have-a-deadline
  (let [accepted (promise)
        release (promise)
        server (http-server (fn [exchange]
                              (deliver accepted true)
                              @release
                              (.close exchange)))
        call (binding [chat/*request-open-timeout-ms* 300]
               (future (try (open-local-request server)
                            (catch Throwable e e))))]
    (try
      (is (= true (deref accepted 5000 ::timeout)) "the provider accepted the request")
      (is (instance? HttpTimeoutException (deref call 5000 ::timeout))
          "waiting for response headers ends even though the connection succeeded")
      (finally
        (deliver release true)
        (future-cancel call)
        (.stop server 0)))))

(deftest opening-deadline-does-not-limit-an-open-stream
  (let [release (promise)
        server (http-server
                (fn [exchange]
                  (try
                    (.sendResponseHeaders exchange 200 0)
                    (with-open [body (.getResponseBody exchange)]
                      (.write body (int \a))
                      (.flush body)
                      @release
                      (.write body (int \b)))
                    (finally (.close exchange)))))]
    (try
      (binding [chat/*request-open-timeout-ms* 300]
        (with-open [body (:body (open-local-request server))]
          (is (= (int \a) (.read body)))
          (let [next-byte (future (.read body))]
            (try
              (is (= ::waiting (deref next-byte 700 ::waiting))
                  "a valid open stream can outlive its opening deadline")
              (deliver release true)
              (is (= (int \b) (deref next-byte 5000 ::timeout)))
              (finally (future-cancel next-byte))))))
      (finally
        (deliver release true)
        (.stop server 0)))))

(deftest interrupted-opening-is-not-retried
  (doseq [error [(InterruptedException. "cancelled while opening")
                 (java.util.concurrent.CancellationException. "cancelled while opening")]]
    (let [calls (atom 0)]
      (with-redefs [gateway/request! (fn [_] (swap! calls inc) (throw error))]
        (is (identical? error
                        (try (chat/stream-chat (provider) {:id "m"} [] {})
                             (catch Exception e e))))
        (is (= 1 @calls) "an interrupted dispatch does not start a replacement request")))))

(deftest cancelled-opening-is-not-dispatched-again
  (let [calls (atom 0)
        cancelled? (atom false)]
    (with-redefs-fn {#'gateway/request! (fn [_]
                                          (swap! calls inc)
                                          (reset! cancelled? true)
                                          (throw (java.net.http.HttpTimeoutException. "no headers")))
                     #'dvergr.model.chat/calculate-backoff (constantly 0)}
      (fn []
        (is (thrown? java.util.concurrent.CancellationException
                     (chat/stream-chat (provider) {:id "m"} [] {:cancel? #(deref cancelled?)})))
        (is (= 1 @calls) "cancelling the opening wait prevents a retry dispatch")))))

(deftest unmetered-retries-preserve-uncertain-usage
  (doseq [failure [:open :read :refusal]]
    (testing (name failure)
      (let [calls (atom 0)
            request (fn [& _]
                      (if (= 1 (swap! calls inc))
                        (case failure
                          :open (throw (HttpTimeoutException. "no headers"))
                          :read {:status 200 :body (silent-stream (deliver (promise) true))}
                          :refusal (throw (ex-info "rate limited" {:status 429})))
                        {:status 200 :body (ByteArrayInputStream. (.getBytes events "UTF-8"))}))]
        (with-redefs-fn {#'chat/calculate-backoff (constantly 0)}
          #(with-stub-provider request
             (fn []
               (let [answer (chat/chat [{:role "user" :content "hi"}] {:model "m" :provider :test-stream})]
                 (is (= 2 @calls))
                 (is (= "ok" (:content answer)))
                 (is (= (not= failure :refusal) (boolean (:usage-incomplete? answer))))))))))))
