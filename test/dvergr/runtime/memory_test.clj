(ns dvergr.runtime.memory-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.discourse :as d]
            [dvergr.principal :as principal]
            [dvergr.room.capacity :as capacity]
            [dvergr.room.registry :as registry]
            [dvergr.room.store.memory :as store]
            [dvergr.rooms.forks :as forks]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.memory :as memory]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.interpreters :as interpreters]
            [dvergr.tools :as tools]
            [org.replikativ.spindel.core :as spindel]
            [sci.core :as sci]))

(def mb 1048576)

(deftest the-library-is-built-from-its-source
  (is (memory/available?))
  (is (= (memory/source-hash)
         (format "%064x" (BigInteger. 1 (.digest (java.security.MessageDigest/getInstance "SHA-256")
                                                 (.readAllBytes (io/input-stream "native/memory/meter.c"))))))
      "run native/memory/build.sh"))

(defn- on-virtual
  "Where agent code runs."
  [f]
  (let [p (promise)]
    (.start (Thread/ofVirtual) #(deliver p (try (f) (catch Throwable t t))))
    (deref p 60000 ::timeout)))

(defn- interpreter [room]
  (interpreters/register! (sandbox/create-interpreter) (:ctx room) {:policy :copy}))

(defn- ev [ctx code] (on-virtual #(sandbox/eval-code ctx code :timeout-ms 50000)))

(defn- held
  "What the room holds without garbage. The interpreter lets go of the values of dropped atoms and
   lazy sequences only after a first collection."
  [room]
  (@#'memory/collect! (@#'memory/account-of (:ctx room)) 0 0)
  (get-in (capacity/status room) [:heap :held]))

(defmacro ^:private with-room [[room id] & body]
  `(let [~room (d/make-room {:id ~id :ctx (rctx/world) :store (store/make)})]
     (try (spindel/with-world (:ctx ~room) (registry/register! ~room))
          ~@body
          (finally (d/close-room! ~room)))))

(def garbage "((fn f [i] (if (pos? i) (do (vec (range 100)) (recur (dec i))) :done)) 100000)")

(defn- counted
  "{owner-number [live ever-allocated samples]} of the room, in bytes."
  [room]
  (into {} (for [slot @(:slots (@#'memory/account-of (:ctx room)))]
             [slot (mapv #(@#'memory/count-of % slot) [:live :total :samples])])))

(deftest a-room-holds-what-its-code-keeps
  (with-room [room :memory-held]
    (let [ctx (interpreter room) steps (atom [])
          held (fn [step] (let [n (held room)] (swap! steps conj [step n (counted room)]) n))
          ;; now and then up to 21 MB more are counted on CI, on main too: this says since which step, and whether they stay
          report #(do (Thread/sleep 1000) (held :later) (pr-str @steps))
          below (fn [step limit] (let [n (held step)] (or (< n limit) (do (println "Held too much:" (report)) false))))]
      (held :start)
      (is (:success (ev ctx "(def big (vec (range 1000000)))")))
      (is (below :big (* 40 mb)) "about 29 MB")
      (is (< (* 20 mb) (second (peek @steps))))
      (is (:success (ev ctx garbage)))
      (is (below :garbage (* 40 mb)) "garbage is not held")
      (is (:success (ev ctx "(def big nil)")))
      (is (below :dropped (* 8 mb)) "and what is let go of comes back"))))

(deftest code-that-would-keep-too-much-is-stopped
  (with-room [room :memory-limit]
    (let [ctx (interpreter room) changes (atom [])]
      (capacity/set-limits! room {:heap (* 64 mb)})
      (capacity/on-level! ::test #(when (= (:id room) (:id (:room %))) (swap! changes conj %)))
      (try
        (testing "making garbage many times the limit is allowed"
          (let [{:keys [success error]} (ev ctx garbage)]
            (is success (pr-str error))))
        (testing "a program that keeps more and more is stopped, and what it kept is free again"
          (let [{:keys [success error]} (ev ctx "(loop [kept []] (recur (conj kept (vec (range 10000)))))")]
            (is (not success))
            (is (= ::memory/limit (get-in error [:data :type])) (pr-str error))
            (is (str/includes? (:message error) "of 64 MB")))
          (is (< (held room) (* 20 mb))))
        (testing "so is a session that keeps more and more"
          (let [results (doall (for [i (range 12)] (do (held room) (ev ctx (str "(def big" i " (vec (range 500000)))")))))]
            (is (every? :success (take 4 results)))
            (is (= [false ::memory/limit] ((juxt :success (comp :type :data :error)) (last results)))))
          (is (< (* 40 mb) (held room) (* 80 mb))))
        (testing "also when it goes on at once"
          (dotimes [i 8] (ev ctx (str "(def more" i " (vec (range 500000)))")))
          (is (< (* 40 mb) (held room) (* 80 mb))))
        (testing "the agent and the host are told"
          (is (contains? #{:low :full} (get-in (capacity/status room) [:heap :level])))
          (is (some #(= [:full :heap] ((juxt :level :capacity) %)) @changes))
          (let [answer (on-virtual #(tools/execute "clojure_eval" {:code "(+ 1 2)"} {:sci-ctx ctx :execution-ctx (:ctx room) :principal principal/local-principal}))]
            (is (str/starts-with? (:content answer) "=> 3") "small steps still work")
            (is (str/includes? (:content answer) "Memory: this room holds"))))
        (testing "freeing it is possible, and enough"
          (is (:success (ev ctx (str "(do" (apply str (for [[n k] {"big" 12 "more" 8} i (range k)] (str " (def " n i " nil)"))) ")"))))
          (is (< (held room) (* 20 mb)))
          (is (= :ok (get-in (capacity/status room) [:heap :level])))
          (is (= :ok (:level (last @changes))))
          (is (nil? (memory/notice (:ctx room)))))
        (finally (capacity/on-level! ::test nil))))))

(deftest a-room-is-measured-again-when-its-code-has-freed-memory
  (with-room [room :memory-again]
    (capacity/set-limits! room {:heap (* 64 mb)})
    (let [ctx (interpreter room) status #(:heap (capacity/status room))
          ;; no collection of the test's own
          within (fn [seconds pred] (loop [n (* 10 seconds)] (cond (pred) true (zero? n) false :else (do (Thread/sleep 100) (recur (dec n))))))]
      (doseq [i (range 12)] (ev ctx (str "(def big" i " (vec (range 500000)))")))
      (is (within 20 #(not= :ok (:level (status)))) (pr-str (status)))
      (ev ctx (str "(do" (apply str (for [i (range 12)] (str " (def big" i " nil)"))) ")"))
      (is (within 20 #(= :ok (:level (status)))) (pr-str (status)))
      (is (nil? (memory/notice (:ctx room))))
      (testing "also when it was not called full: what it dropped is not shown as held"
        (let [told (atom [])]
          (capacity/on-level! ::again #(swap! told conj (:held %)))
          ;; how much garbage is left depends on when the JVM collected
          (try (is (some (fn [_] (ev ctx "(dotimes [_ 4] (vec (range 500000)))") (< (* 0.8 64 mb) (:held (status)))) (range 30)))
               (is (within 20 #(< (:held (status)) (* 20 mb))) (pr-str (status)))
               (is (within 5 #(some-> (peek @told) (< (* 20 mb)))) "and who shows it is told")
               (finally (capacity/on-level! ::again nil))))))))

(deftest dropped-atoms-give-their-memory-back
  (with-room [room :memory-atoms]
    (capacity/set-limits! room {:heap (* 64 mb)})
    (let [ctx (interpreter room)]
      (testing "within one evaluation"
        (let [{:keys [success error]} (ev ctx "(dotimes [i 15] (atom (vec (range 500000))))")]
          (is success (pr-str error))))
      (testing "from one evaluation to the next, in a session that never forks"
        (is (= #{true} (set (mapv (fn [_] (:success (ev ctx "(def state (atom (vec (range 500000))))"))) (range 10)))))
        (ev ctx "(def state nil)")
        (held room)
        (ev ctx "nil")
        (is (< (held room) (* 8 mb))))
      (testing "but atoms that are kept count"
        (let [{:keys [success error]} (last (mapv #(do (held room) (ev ctx (str "(def kept" % " (atom (vec (range 500000))))")))
                                                  (range 12)))]
          (is (not success))
          (is (= ::memory/limit (get-in error [:data :type])) (pr-str error)))))))

(def in-tasks "(require '[org.replikativ.spindel.core :refer [task await sleep]]) ")

(deftest the-code-of-tasks-counts-for-its-room
  (with-room [room :memory-tasks]
    (let [ctx (interpreter room)
          value (fn [code] (on-virtual #(try (spindel/value (:value (sandbox/eval-code ctx (str in-tasks code) :timeout-ms 50000 :realize? false)) 50000 ::timeout)
                                             (catch Throwable t (or (ex-data t) t)))))]
      (testing "what it keeps after a wait, on another thread than the evaluation"
        (is (= :done (value "(def kept (atom nil)) (task (sleep 50) (reset! kept (vec (range 1000000))) :done)")))
        (is (< (* 20 mb) (held room) (* 40 mb)) "about 29 MB")
        (is (:success (ev ctx "(reset! kept nil)")))
        (is (< (held room) (* 8 mb))))
      (testing "and it is stopped at the limit"
        (capacity/set-limits! room {:heap (* 64 mb)})
        (is (= ::memory/limit (:type (value "(task (sleep 10) (loop [kept []] (recur (conj kept (vec (range 10000))))))"))))
        (is (= 3 (value "(task (sleep 10) (+ 1 2))")) "and the room goes on")))))

(deftest a-fork-uses-the-memory-of-its-room
  (with-room [room :memory-fork]
    (with-room [other :memory-other]
      (let [ctx (interpreter room)
            fork (spindel/with-world (:ctx room) (forks/fork! room))
            copy (interpreters/register! (sci/fork ctx) (:ctx fork) {:policy :copy})]
        (is (:success (ev copy "(def mine (vec (range 1000000)))")))
        (is (< (* 20 mb) (held room)))
        (is (= (:held (:heap (capacity/status room))) (:held (:heap (capacity/status fork)))))
        (is (< (held other) mb) "another room's is its own")
        (d/discard fork)))))

(deftest a-closed-room-leaves-no-account ; CP6
  (let [accounts #(set (keys @@#'memory/accounts)) key (atom nil)]
    (with-room [room :memory-closed]
      (reset! key (rctx/world-token (:ctx room)))
      (capacity/set-limits! room {:heap (* 64 mb)})
      (ev (interpreter room) "(def big (vec (range 1500000)))")
      (is (contains? (accounts) @key))
      (testing "closing a fork changes nothing for the room"
        (doseq [isolation [:none :ctx]]
          (d/close-room! (d/fork-room room {:isolation isolation}))
          (is (= (* 64 mb) (get-in (capacity/status room) [:heap :limit])) (str isolation)))))
    (is (not (contains? (accounts) @key)))
    (Thread/sleep 6000)
    (is (not (contains? (accounts) @key)) "and the measurement that was due does not bring it back")))

(deftest a-limit-is-checked
  (with-room [room :memory-arguments]
    (is (thrown? clojure.lang.ExceptionInfo (capacity/set-limits! room {:heap 0})))
    (is (thrown? clojure.lang.ExceptionInfo (capacity/set-limits! room {:disk 10})))
    (capacity/set-limits! room {:heap (* 10 mb)})
    (is (= (* 10 mb) (get-in (capacity/status room) [:heap :limit])))
    (capacity/set-limits! room {:heap nil})
    (is (= (quot (.maxMemory (Runtime/getRuntime)) 4) (get-in (capacity/status room) [:heap :limit])))))

(deftest the-estimate-is-close-for-objects-of-every-size
  (doseq [size [24 1400 10000 300000]]
    (with-room [room :memory-sizes]
      (let [kept (object-array (quot 50000000 size))
            real (* (alength kept) (bit-and (+ size 23) -8))] ; with header, aligned
        (on-virtual #(memory/call-charged (Object.) (:ctx room)
                                          (fn [] (dotimes [i (alength kept)] (aset kept i (byte-array size))))))
        (is (< 0.75 (/ (held room) (double real)) 1.25) (str size " bytes each"))
        (is (some? (aget kept 0)))))))
