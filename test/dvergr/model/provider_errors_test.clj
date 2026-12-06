(ns dvergr.model.provider-errors-test
  "A failure a Run retains is typed: the class of its fault, never the text of
   a provider's or an exception's message."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [dvergr.chat.outcome :as outcome]
            [dvergr.model.provider-errors :as provider-errors]))

(def ^:private leak "https://api.test/v1/chat?key=SECRET-KEY near /home/someone/prompt.txt")

(deftest an-exception-is-retained-as-its-class
  (doseq [[e cause status]
          [[(ex-info (str "API error 400: " leak) {:status 400 :message leak}) "provider-rejected" 400]
           [(ex-info (str "API error 429: " leak) {:status 429}) "rate-limited" 429]
           [(ex-info "turn failed" {} (ex-info (str "API error 503: " leak) {:status 503}))
            "provider-unavailable" 503]
           [(java.net.SocketTimeoutException. (str "Read timed out " leak)) "timeout" nil]
           [(java.net.ConnectException. (str "Connection refused " leak)) "connection" nil]
           [(IllegalStateException. (str "a bug near " leak)) "harness" nil]
           ;; a recognized status decides before the message
           [(ex-info "API error 401: quota of this key" {:status 401}) "unauthorized" 401]
           ;; the part of the harness that failed, when the exception names it
           [(ex-info (str "conversation failed (user-model): " leak) {:fault/source :user-model}) "harness" nil]]]
    (let [f (provider-errors/exception-failure e)]
      (is (= :infrastructure (:kind f)))
      (is (= cause (:cause f)) (ex-message e))
      (is (= status (:status f)))
      (is (= (= "harness" cause) (:harness? f)))
      (is (contains? provider-errors/fault-causes (:cause f)))
      (is (= (:fault/source (ex-data e)) (:source f)))
      (doseq [x ["SECRET-KEY" "/home/someone" "api.test"]]
        (is (not (str/includes? (pr-str f) x)) x))
      (is (= f (provider-errors/retained-failure f outcome/harness-causes))
          "a typed failure is retained as it is"))))

(deftest the-retention-boundary-keeps-typed-keys-and-known-causes
  (let [retain #(provider-errors/retained-failure % outcome/harness-causes)]
    (is (nil? (retain nil)))
    (is (= {:kind :model :cause "budget exhausted" :model-step 3}
           (retain {:kind :model :cause "budget exhausted" :model-step 3})))
    (is (= {:kind :model :cause "timed out after 60000 ms"}
           (retain {:kind :model :cause "timed out after 60000 ms"})))
    (is (= {:kind :model :cause outcome/stop-diagnostic :reason :repeated-tool-call}
           (retain {:kind :model :cause outcome/stop-diagnostic :reason :repeated-tool-call})))
    (is (= {:kind :infrastructure :cause "unclassified"}
           (retain {:kind :infrastructure :cause (str "API error 400: " leak) :message leak :data {:x 1}}))
        "raw text and unknown keys are not retained")
    (is (= {:kind :model :cause "unclassified"}
           (retain {:kind :model :cause "timed out after 60000 ms reading /home/someone/secret"}))
        "a pattern matches the whole cause")
    (is (= {:kind :infrastructure :cause "timeout"}
           (retain {:kind :infrastructure :cause "timeout" :exception "not a class name /home/x"}))
        "a field outside its domain is dropped")
    (is (= {:kind :fake-script :cause "the script has 1 turns; the model was asked for turn 2 (1 tool results seen)"}
           (retain {:kind :fake-script :cause "the script has 1 turns; the model was asked for turn 2 (1 tool results seen)"}))
        "a fake model's diagnostic of its script is the harness's own text")))
