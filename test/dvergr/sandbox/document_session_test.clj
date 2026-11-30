(ns dvergr.sandbox.document-session-test
  (:require [clojure.test :refer [deftest is]]
            [dvergr.discourse :as discourse]
            [dvergr.runtime.ctx :as ctx]
            [dvergr.runtime.preparation :as preparation]
            [dvergr.sandbox :as sandbox]
            [sci.core :as sci]))

(deftest party-sessions-are-owned-and-partial-evals-retire-the-exact-ref
  (let [room (discourse/make-room {:id :document-session :ctx (ctx/world)})
        opts {:timeout-ms 3000 :authorize! (constantly true)}
        value (fn [room party code] (:value (sandbox/eval-document! room party code opts)))]
    (try
      (let [alice (sandbox/eval-document! room :alice "(def draft 11) draft" opts)]
        (is (= 11 (:value alice)))
        (is (nil? (value room :bob "(resolve 'draft)")))
        (is (= 22 (value room :bob "(def draft 22) draft")))
        (let [fork (discourse/fork-room room {:isolation :none :clone-participants? false})]
          (try
            (is (nil? (value fork :alice "(resolve 'draft)")))
            (is (= 33 (value fork :alice "(def draft 33) draft")))
            (finally (discourse/discard fork))))
        (is (= 11 (value room :alice "draft")))
        (let [entered (promise)
              held (fn [] (deliver entered true) (deref (promise) 3000 nil))
              timed-out (sandbox/eval-document!
                         room :alice "(def draft 55) (document-test/held)"
                         (assoc opts :timeout-ms 500
                                :configure! #(sci/merge-opts % {:namespaces {'document-test {'held held}}})))]
          (is (realized? entered))
          (is (= :timeout (get-in timed-out [:error :data :cause])))
          (is (:session-quarantined? timed-out))
          (is (nil? (sandbox/sci-context-in (:ctx room) (:session-ref alice)))))
        (let [replacement (sandbox/eval-document! room :alice "(def draft 77) draft" opts)
              late (future (sandbox/retire-document-session! room :alice (:session-ref alice)))]
          (is (false? (deref late 5000 ::timeout)))
          (is (not= (:session-ref alice) (:session-ref replacement)))
          (is (= 77 (value room :alice "draft")))
          (is (= 22 (value room :bob "draft")))))
      (finally (is (nil? (discourse/close-room! room)))))))

(deftest retained-document-cleanup-owns-only-the-quarantined-interpreter
  (let [room (discourse/make-room {:id :document-cleanup :ctx (ctx/world)})
        opts {:timeout-ms 3000 :authorize! (constantly true)}
        original (sandbox/eval-document! room :alice "(def draft 11) draft" opts)
        ref (:session-ref original)
        join! (promise)
        late-release! (promise)
        retain! preparation/retain-host-cleanup!
        entered (promise)
        proceed (promise)]
    (try
      (with-redefs [sandbox/release-interpreter! (fn [_ _] (throw (ex-info "release refused" {})))
                    preparation/retain-host-cleanup!
                    (fn [lease entries release]
                      (deliver late-release! #(release ref))
                      (retain! lease entries release))]
        (is (:session-quarantined?
             (sandbox/eval-document! room :alice "{:success false :partial? true}"
                                     (assoc opts :on-cleanup-held! #(deliver join! %))))))
      (is (some? (sandbox/sci-context-in (:ctx room) ref)))
      (is (= ::preparation/capacity-exhausted
             (try
               (sandbox/eval-document! room :alice "draft" opts)
               (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
      ((deref join! 5000 nil) 5000)
      (is (nil? (sandbox/sci-context-in (:ctx room) ref)))
      (let [held (fn [] (deliver entered true) (deref proceed 2000 ::timeout))
            replacement (future (sandbox/eval-document!
                                 room :alice "(def draft 99) (document-test/held) draft"
                                 (assoc opts :configure! #(sci/merge-opts
                                                           % {:namespaces {'document-test {'held held}}}))))]
        (try
          (is (true? (deref entered 5000 false)))
          ((deref late-release! 5000 nil))
          (finally (deliver proceed true)))
        (let [result (deref replacement 5000 ::timeout)]
          (is (= 99 (:value result)))
          (is (some? (sandbox/sci-context-in (:ctx room) (:session-ref result))))))
      (finally
        (deliver proceed true)
        (is (nil? (discourse/close-room! room)))))))
