(ns dvergr.discourse.enrichment-test
  "Tests for dvergr.discourse.enrichment — on-message wrappers.

   After the rooms unification, only two wrappers remain:
   with-self-filter and with-silence. The room-context and
   intel-routing wrappers are gone — per-room Participants make them
   unnecessary."
  (:require [clojure.test :refer [deftest is testing are]]
            [dvergr.discourse :as d]
            [dvergr.discourse.enrichment :as enr]
            [dvergr.runtime.ctx :as runtime]
            [org.replikativ.spindel.core :as spindel]))

;; ============================================================================
;; Helpers
;; ============================================================================

(defn- ask [room text timeout-ms]
  (binding [spindel/*world* (:ctx room)]
    (spindel/value (d/ask room :a {:content text}) timeout-ms ::timeout)))

(defn- recording-participant [events delivered]
  (d/participant
   {:id :a
    :on-message
    (fn [_p env]
      (spindel/task
       (swap! events conj env)
       (when (= :driver (:from env)) (deliver delivered true))
       nil))}))

;; ============================================================================
;; with-self-filter
;; ============================================================================

;; (self-filter's :source-event path was removed along with the engine's
;; with-sources/:source drivers — scheduled/external work now arrives as
;; ordinary Messages, covered by the self-authored-Message tests below.)

(deftest self-filter-passes-non-source-events
  (testing "A Message from someone ELSE passes through"
    (let [room (d/room :enrichment-pass (runtime/world))
          events (atom [])
          delivered (promise)]
      (try
        (d/join room (enr/with-self-filter (recording-participant events delivered)))
        (d/post! room (d/message :driver :a "hello"))
        (is (true? (deref delivered 3000 false)))
        (is (= 1 (count @events)) "inbox message delivered")
        (finally (d/close-room! room))))))

(deftest self-filter-drops-self-authored-messages
  (testing "Self-addressed messages and self-authored broadcasts are dropped"
    (let [room (d/room :enrichment-self (runtime/world))
          events (atom [])
          delivered (promise)]
      (try
        (d/join room (enr/with-self-filter (recording-participant events delivered)))
        (d/post! room (d/message :a :a "my own echo"))
        (d/post! room (d/message :a nil "my own broadcast"))
        (d/post! room (d/message :driver :a "from someone else"))
        (is (true? (deref delivered 3000 false)))
        (is (= 1 (count @events)) "only the non-self message is delivered")
        (is (= :driver (:from (first @events))))
        (finally (d/close-room! room))))))

;; ============================================================================
;; with-silence
;; ============================================================================

(deftest silence-drops-skip-and-blank-replies
  (testing "[SKIP]-prefixed and blank replies are filtered to nil"
    (let [room (d/room :enrichment-silence (runtime/world))
          participant (d/participant
                       {:id :a
                        :on-message
                        (fn [_ msg]
                          (spindel/task
                           {:to (:from msg)
                            :content (case (:content msg)
                                       "skip" "[SKIP] nothing"
                                       "blank" "   "
                                       "real" "real reply")}))})]
      (try
        (d/join room (enr/with-silence participant))
        (is (= "real reply" (:content (ask room "real" 3000))))
        (is (= ::timeout (ask room "skip" 500)) "[SKIP] reply suppressed")
        (is (= ::timeout (ask room "blank" 500)) "blank reply suppressed")
        (finally (d/close-room! room))))))

(deftest silent-reply-recognizes-variants
  (testing "the canonical [SKIP] plus tolerated spellings count as silence"
    (are [content] (true? (enr/silent-reply? content))
      ""  "   "  nil
      "[SKIP]"  "[skip]"  "  [SKIP] nothing to add"
      "SKIP"  "skip"  "NO_REPLY"  "no_reply"  "[NO_REPLY]"  "NOOP"  "no-op")
    (are [content] (false? (enr/silent-reply? content))
      "real reply"
      "I'll skip the tests for now"     ; 'skip' as a word, not the signal
      "skipping ahead")))

(deftest strip-context-annotation-removes-leaked-prefix
  (testing "a leaked [name · time] prefix is stripped; real content is untouched"
    (are [in out] (= out (enr/strip-context-annotation in))
      "[var · 15:55]\nDoing well, thanks!" "Doing well, thanks!"   ; the real leak
      "[christian · 9:05] hello there"      "hello there"
      "  [scribe · 23:09]   hi"             "hi"
      "Doing well, thanks!"                 "Doing well, thanks!"   ; no prefix → unchanged
      "[note] see [1] below"                "[note] see [1] below"  ; not the annotation shape
      "[SKIP]"                              "[SKIP]")               ; silence token untouched
    (is (nil? (enr/strip-context-annotation nil)))))

;; with-room-context and with-intel-room-routing tests removed —
;; those wrappers were deleted when rooms unified with discourse.
