(ns dvergr.room.capacity-test
  "Capacities that a host provides (spec-v2 CP1-CP6). `:heap` is in
   `dvergr.runtime.memory-test`."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.discourse :as d]
            [dvergr.principal :as principal]
            [dvergr.room.capacity :as capacity]
            [dvergr.room.registry :as registry]
            [dvergr.room.store.memory :as store]
            [dvergr.rooms.forks :as forks]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.interpreters :as interpreters]
            [dvergr.tools :as tools]
            [org.replikativ.spindel.core :as spindel]))

(def mb 1048576)

(deftest a-host-provides-a-capacity
  (let [accounts (atom {}) changes (atom []) broken? (atom false)
        room (d/make-room {:id :capacity-provided :ctx (rctx/world) :store (store/make)})
        account (capacity/account (:ctx room))
        shown #(:programs (capacity/status %))
        hold! (fn [world n] (swap! accounts assoc-in [account :held] (* n mb)) (capacity/measured! :programs world))]
    (capacity/provide! :programs {:usage (fn [a] (when @broken? (throw (ex-info "gone" {}))) (get @accounts a))
                                  :set-limit! (fn [a n] (swap! accounts update a merge {:held 0 :limit n}))
                                  :close! (fn [a] (swap! accounts dissoc a))
                                  :name "Memory of programs" :advice "End programs you no longer need."})
    (capacity/on-level! ::test #(when (= :programs (:capacity %)) (swap! changes conj ((juxt :level :was (comp :id :room)) %))))
    (try
      (spindel/with-world (:ctx room) (registry/register! room))
      (is (nil? (shown room)) "nothing is shown without a limit")
      (capacity/set-limits! room {:programs (* 100 mb)})
      (is (thrown? clojure.lang.ExceptionInfo (capacity/set-limits! room {:programs 0})))
      (is (thrown? clojure.lang.ExceptionInfo (capacity/set-limits! room {:disk 1})))
      (let [fork (spindel/with-world (:ctx room) (forks/fork! room))]
        (testing "a fork has the account of its room, and its host hears of the room"
          (hold! (:ctx fork) 85)
          (is (= {:held (* 85 mb) :limit (* 100 mb) :level :low} (shown fork) (shown room)))
          (is (= [[:low :ok :capacity-provided]] @changes)))
        (d/discard fork)
        (is (some? (shown room)) "which stays when the fork ends"))
      (testing "the agent is told"
        (let [sci (interpreters/register! (sandbox/create-interpreter) (:ctx room) {:policy :copy})
              content #(:content (tools/execute "clojure_eval" {:code "(+ 1 2)"}
                                                {:sci-ctx sci :execution-ctx (:ctx room) :principal principal/local-principal}))]
          (is (str/includes? (content) "Memory of programs: this room holds 85 MB of 100 MB. End programs"))
          (hold! (:ctx room) 100)
          (hold! (:ctx room) 100)
          (hold! (:ctx room) 10)
          (is (= [[:full :low :capacity-provided] [:ok :full :capacity-provided]] (rest @changes)) "each level once")
          (is (not (str/includes? (content) "Memory of programs")))
          (is (str/includes? (capacity/summary (:ctx room)) "Memory of programs: this room holds 10 MB of 100 MB"))))
      (testing "a room that holds nothing any more is told so, and warned the next time"
        (reset! changes [])
        (hold! (:ctx room) 100)
        (let [before @accounts]
          (reset! broken? true) (capacity/measured! :programs (:ctx room)) (reset! broken? false)
          (is (= 1 (count @changes)) "a provider that fails says nothing about it")
          (reset! accounts {}) (capacity/measured! :programs (:ctx room))
          (reset! accounts before) (capacity/measured! :programs (:ctx room)))
        (is (= [[:full :ok] [:ok :full] [:full :ok]] (map pop @changes)))
        (hold! (:ctx room) 10))
      (testing "a measurement that ends after its provider was removed changes nothing"
        (let [asked (promise) go (promise) heard (atom 0)
              provider {:usage (fn [_] (deliver asked true) (deref go 5000 nil) {:held 1 :limit 1}) :set-limit! (fn [_ _]) :close! identity :name "Slow" :advice ""}]
          (capacity/on-level! ::slow #(when (= :slow (:capacity %)) (swap! heard inc)))
          (capacity/provide! :slow provider)
          (let [measuring (future (capacity/measured! :slow (:ctx room)))]
            (deref asked 5000 nil)
            (capacity/provide! :slow nil)
            (deliver go true)
            (deref measuring 5000 nil))
          (capacity/on-level! ::slow nil)
          (is (zero? @heard))
          (is (not-any? #(= :slow (ffirst %)) @@#'capacity/levels))))
      (testing "only the capacity that changed is measured"
        (let [asked (atom 0)]
          (capacity/provide! :other {:usage (fn [_] (swap! asked inc) nil) :set-limit! (fn [_ _]) :close! identity :name "Other" :advice ""})
          (capacity/measured! :programs (:ctx room))
          (capacity/provide! :other nil)
          (is (zero? @asked))))
      (testing "a provider that fails hides its capacity and nothing else"
        (reset! broken? true)
        (is (nil? (shown room)))
        (is (some? (:heap (capacity/status room))))
        (reset! broken? false))
      (finally
        (d/close-room! room)
        (capacity/on-level! ::test nil)
        (capacity/provide! :programs nil)))
    (is (= {} @accounts) "a closed room holds nothing")))
