(ns dvergr.agent.fork-birth-test
  "6d slice 1 barrier tests: a managed fork's SCI batch is registered under
   its birth token before the world forks, so inherited code never runs on
   the parent's heap (review probes A, A', B, C); capture leases, off-gate
   single-claim retirement, birth identity, per-key policy, Runs, and the
   interim heap-behind-world window (closed by slice 2)."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.agent.room-context :as room-context]
            [dvergr.chat.context :as cc]
            [dvergr.discourse :as d]
            [dvergr.discourse.llm :as llm]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.interpreters :as interpreters]
            [org.replikativ.spindel.v2.core :as v2]
            [sci.core :as sci]))

(defn- room [id]
  (d/make-room {:id (keyword (str (name id) "-" (random-uuid))) :slug (name id)
                :ctx (rctx/world) :store (memory/make)}))

(defn- with-agent [id f]
  (let [r (room id)]
    (try
      (binding [v2/*world* (:ctx r)]
        (d/join r (llm/llm-agent {:id :agent :spec {:provider :mock :model "mock"}
                                  :run-turn-fn (fn [_ _] :complete)})))
      (let [working (room-context/ensure-ctx! r :agent {:budget-dollars 1.0})]
        (f r (cc/sci-context-in working (:ctx r))))
      (finally (d/close-room! r)))))

(defn- ev [i w code]
  (let [x (sandbox/eval-code i (str "(require '[org.replikativ.spindel.v2.core :refer [task await sleep]]) " code)
                             :execution-context w :timeout-ms 30000)]
    (if (:success x) (:value x) [:error (get-in x [:error :message])])))

(defn- entries-of [key]
  (get-in @@#'interpreters/registry [:entries key]))

(defn- child-interp [fork]
  (cc/sci-context-in (room-context/lookup (:id fork) :agent) (:ctx fork)))

(deftest probe-a-inherited-slices-never-run-on-the-parent-heap
  ;; a parent task records, in its heap, the token of the world each slice
  ;; runs in; the fork's copy of it must record into the child's heap only
  (with-agent :birth-a
    (fn [r parent-i]
      (sci/intern parent-i (sci/create-ns 'user nil) 'here
                  #(rctx/world-token (v2/current-world)))
      (ev parent-i (:ctx r) "(def marks (atom #{})) (def bg (task (loop [] (sleep 1) (swap! marks conj (here)) (recur)))) :ok")
      (let [parent-token (rctx/world-token (:ctx r))
            leaks (atom 0)]
        (dotimes [_ 20]
          (let [fork (d/fork-room r {:isolation :ctx})]
            (Thread/sleep 30)
            (when (contains? (ev parent-i (:ctx r) "@marks") (rctx/world-token (:ctx fork)))
              (swap! leaks inc))
            (is (contains? (ev (child-interp fork) (:ctx fork) "@marks") (rctx/world-token (:ctx fork)))
                "the child's copy runs, in the child's heap")
            (d/discard fork)))
        (is (= 0 @leaks) "0/20 child slices on the parent's heap")
        (is (= #{parent-token} (ev parent-i (:ctx r) "@marks")))
        (v2/cancel-task! (ev parent-i (:ctx r) "bg"))))))

(deftest probe-a-prime-a-slice-queued-at-the-fork
  (with-agent :birth-a-prime
    (fn [r parent-i]
      (let [gate (binding [v2/*world* (:ctx r)] (v2/deferred))]
        (sci/intern parent-i (sci/create-ns 'user nil) 'gate gate)
        (sci/intern parent-i (sci/create-ns 'user nil) 'here #(rctx/world-token (v2/current-world)))
        (ev parent-i (:ctx r) "(def marks (atom #{})) (def bg (task (await gate) (swap! marks conj (here)))) :ok")
        ;; the slice that resumes the task is queued when the fork happens
        (v2/deliver! gate :go)
        (let [fork (d/fork-room r {:isolation :ctx})]
          (Thread/sleep 200)
          (is (not (contains? (ev parent-i (:ctx r) "@marks") (rctx/world-token (:ctx fork)))))
          (d/discard fork))))))

(deftest probe-b-a-released-child-entry-refuses
  (with-agent :birth-b
    (fn [r parent-i]
      (let [fork (d/fork-room r {:isolation :ctx})
            key (interpreters/key-of parent-i)]
        (interpreters/release! key (:ctx fork))
        (is (nil? (interpreters/resolve key (:ctx fork) parent-i))
            "no read-through to the parent once the child's own entry is gone")
        (d/discard fork)))))

(deftest probe-c-a-failed-world-fork-leaves-no-entry
  (with-agent :birth-c
    (fn [r parent-i]
      (let [key (interpreters/key-of parent-i)
            before (count (entries-of key))]
        (with-redefs [dvergr.substrate.systems/fork! (fn [& _] (throw (ex-info "injected" {})))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"injected" (d/fork-room r {:isolation :ctx}))))
        (is (= before (count (entries-of key)))
            "the batch registered before the failed world fork is dropped")))))

(deftest probe-c-a-failed-stamp-or-attach-leaves-no-entry-and-no-fork
  (with-agent :birth-c-stamp
    (fn [r parent-i]
      (let [key (interpreters/key-of parent-i)
            before (count (entries-of key))]
        (doseq [[label v] [[:stamp #'rctx/stamp-born!] [:attach #'interpreters/attach-batch!]]]
          (testing label
            (let [born (atom nil)]
              (with-redefs-fn {v (fn [& args] (reset! born (last args)) (throw (ex-info "injected" {})))}
                #(is (thrown-with-msg? clojure.lang.ExceptionInfo #"injected" (d/fork-room r {:isolation :ctx}))))
              (is (= before (count (entries-of key))) "the unattached batch is dropped")
              (is (not-any? #(nil? (:world %)) (vals (entries-of key))))
              (is (some? @born))
              (is (not= ::timeout (v2/await-complete @born 5000 ::timeout)) "the fork is discarded"))))))))


(deftest the-birth-token-is-exact
  (with-agent :birth-token
    (fn [r _]
      (let [fork (d/fork-room r {:isolation :ctx})
            t (rctx/world-token (:ctx fork))
            raw (v2/fork! (:ctx fork))]
        (is (= t (:token (v2/get-in-world (:ctx fork) [:dvergr/birth]))))
        (is (nil? (rctx/world-token raw)) "a raw descendant has no exact token")
        (is (= t (peek (rctx/lineage-tokens raw))) "its lineage confers ancestry only")
        (v2/release-world! raw)
        (d/discard fork)))))

(deftest keys-are-copied-shared-or-private
  (with-agent :birth-keys
    (fn [r _]
      (let [private-i (sandbox/fork-for-session (:ctx r))
            shared-i (sandbox/fork-for-session (:ctx r) {:share-into-forks? true})
            kp (interpreters/key-of private-i)
            ks (interpreters/key-of shared-i)
            fork (d/fork-room r {:isolation :ctx})
            cw (:ctx fork)]
        (is (nil? (interpreters/resolve kp cw private-i)) "a private session key is refused in the managed child")
        (is (identical? shared-i (interpreters/resolve ks cw shared-i)) "an opted-in key is shared")
        (interpreters/revoke-share! ks (:ctx r))
        (is (nil? (interpreters/resolve ks cw shared-i)) "revocation is terminal")
        (d/discard fork)
        (testing "a raw stamped fork keeps reading through"
          (let [raw (rctx/fork-world! (:ctx r))]
            (is (identical? private-i (interpreters/resolve kp raw private-i)))
            (v2/release-world! raw)))))))

(deftest a-run-world-is-born-a-boundary-with-no-ancestor-entries
  (with-agent :birth-run
    (fn [r parent-i]
      (let [run-world ((requiring-resolve 'dvergr.agent.world/open!) r (random-uuid) :discard)
            w (:ctx (:work run-world))
            k (interpreters/key-of parent-i)]
        (try
          (is (contains? (rctx/sci-boundaries w) (rctx/world-token w)))
          (is (nil? (interpreters/resolve k w parent-i)) "the parent's heap is refused in the Run")
          (let [own (interpreters/register! (sandbox/create-interpreter) w {:policy :copy})
                particle (v2/fork! w)]
            (is (identical? own (interpreters/resolve (interpreters/key-of own) particle own))
                "the Run's own interpreter reads through to its particles")
            (v2/release-world! particle))
          (finally ((requiring-resolve 'dvergr.agent.world/settle!) run-world :failed)))))))

(deftest interim-the-childs-heap-is-behind-its-world
  ;; pinned until slice 2 puts the world fork in the copy item: a parent
  ;; write between the copy item and the world fork reaches the child's world
  ;; state but not its heap
  (with-agent :birth-window
    (fn [r parent-i]
      (ev parent-i (:ctx r) "(def heap-n (atom 0)) :ok")
      (let [fork (binding [d/*after-fork-copies*
                           (fn [room]
                             (v2/swap-world! (:ctx room) assoc :window-n 1)
                             (ev parent-i (:ctx room) "(reset! heap-n 1)"))]
                   (d/fork-room r {:isolation :ctx}))]
        (is (= 1 (v2/get-in-world (:ctx fork) [:window-n])) "the world has the write")
        (is (= 0 (ev (child-interp fork) (:ctx fork) "@heap-n")) "the heap does not (interim)")
        (d/discard fork)))))
