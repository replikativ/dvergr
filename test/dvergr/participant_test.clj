(ns dvergr.participant-test
  (:require [clojure.test :refer [deftest is]]
            [dvergr.discourse :as d]
            [dvergr.participant :as p]
            [dvergr.runtime.ctx :as ctx]
            [sci.core :as sci]
            [sci.ctx-store :as ctx-store]))

(def address [:team :counter])
(def counter
  {:revision :v1 :initial 0
   :observe (fn [s e] (+ s (:value e)))
   :answer (fn [s _] s)})

(defn control [room]
  (p/controller {:rooms {:team room} :addresses #{address} :speaker :lead}))

(defmacro with-controller [[room c] & body]
  `(let [~room (d/room :team (ctx/world)) ~c (control ~room)]
     (try ~@body (finally (d/close-room! ~room)))))

(deftest incarnation-and-history
  (with-controller [room c]
    (let [first-ticket (p/install! c address counter)]
      (is (= (:generation first-ticket)
             (:participant/incarnation (get @(:participants room) :counter))))
      (is (thrown? Exception (p/install! (control room) address counter)))
      (is (= :accepted (p/tell! c address :n 3)))
      (is (= :duplicate (p/tell! c address :n 3)))
      (is (thrown? Exception (p/tell! c address :n 9)))
      (is (thrown? Exception (p/replace! c first-ticket (assoc counter :observe (fn [_ _] (/ 1 0))))))
      (is (= 3 (p/ask! c address :total)))
      (let [v2 (p/replace! c first-ticket (assoc counter :revision :v2))
            v1 (p/replace! c v2 counter)]
        (is (not= first-ticket v1))
        (is (thrown? Exception (p/stop! c first-ticket)))
        (is (= 3 (p/ask! c address :total)))
        (is (p/stop! c v1))))))

(deftest only-controller-commands-fold
  (with-controller [room c]
    (p/install! c address counter)
    (d/post! room (d/message :lead :counter "[:tell {:id :n :value 50}]"))
    (is (= 0 (p/ask! c address :total)))
    (is (thrown? Exception (p/tell! c address :f (fn [] 0))))
    (is (thrown? Exception (p/tell! c address :bad :wrong-type)))
    (is (= :accepted (p/tell! c address :bad 7)))
    (is (= 7 (p/ask! c address :total)))))

(deftest contenders-and-external-replacement
  (with-controller [room c]
    (let [ticket (p/install! c address counter)
          calls (mapv (fn [_] (future (p/tell! c address :same 1))) (range 8))]
      (is (= {:accepted 1 :duplicate 7} (frequencies (map deref calls))))
      (is (= 1 (p/ask! c address :total)))
      (d/leave room :counter)
      (let [other (d/join room (d/scripted :counter ["other"]))]
        (is (thrown? Exception (p/stop! c ticket)))
        (is (= (:participant/incarnation other)
               (:participant/incarnation (get @(:participants room) :counter))))))))

(deftest session-lifetime
  (with-controller [room c]
    (let [other (d/join room (d/scripted :other ["ok"]))]
      (p/install! c address counter)
      (p/tell! c address :n 1)
      (p/close! c)
      (p/close! c)
      (is (nil? (get @(:participants room) :counter)))
      (is (identical? other (get @(:participants room) :other)))
      (is (thrown? Exception (p/install! c address counter))))))

(deftest callback-cannot-control-itself
  (with-controller [room c]
    (let [t (p/install! c address (assoc counter :answer (fn [_ _] (p/ask! c address :again))))]
      (is (thrown-with-msg? Exception #"recursive-control" (p/ask! c address :total)))
      (is (p/stop! c t)))))

(deftest scoped-to-originating-session
  (with-controller [room c]
    (let [i (sci/init {})
          run (fn [session]
                (ctx-store/with-ctx session
                  (sci/eval-string* session "(dvergr.participant/ask! [:team :counter] :total)")))]
      (p/expose! i c)
      (p/install! c address counter)
      (is (= 0 (run i)))
      (is (thrown-with-msg? Exception #"wrong-session" (run (sci/fork i))))
      (p/close! c)
      (is (thrown-with-msg? Exception #"closed" (run i))))))

(deftest replacement-waits-for-accepted-fold
  (with-controller [room c]
    (let [started (promise)
          release (promise)
          old (p/install! c address
                          (assoc counter :observe
                                 (fn [n e]
                                   (deliver started true)
                                   (deref release 5000 nil)
                                   (+ n (:value e)))))
          write (future (p/tell! c address :a 2))]
      (try
        (is (true? (deref started 2000 false)))
        (let [swap-policy (future (p/replace! c old (assoc counter :revision :v2)))]
          (deliver release true)
          (is (= :accepted (deref write 5000 nil)))
          (is (= :v2 (:revision (deref swap-policy 5000 nil))))
          (is (= 2 (p/ask! c address :total))))
        (finally (deliver release true))))))

(deftest policies-see-the-same-data-live-and-on-replay
  (with-controller [room c]
    (let [tagged (fn [v] (with-meta v {:private room}))
          policy {:revision :v1 :initial (tagged [])
                  :observe (fn [s e] (tagged (conj s (:value e))))
                  :answer (fn [s question]
                            (tagged [(nil? (meta s)) (nil? (meta question))
                                     (nil? (meta (first s))) s]))}
          t (p/install! c address policy)]
      (is (= [true true true []] (p/ask! c address (tagged {}))))
      (is (= :accepted (p/tell! c address :one (tagged [:value]))))
      (is (= :duplicate (p/tell! c address :one [:value])))
      (let [reply (p/ask! c address (tagged {}))]
        (is (nil? (meta reply)))
        (is (= [true true true [[:value]]] reply))
        (p/replace! c t (assoc policy :revision :v2))
        (is (= reply (p/ask! c address {}))))
      (is (thrown? Exception (p/tell! c address :two (symbol "cannot round trip"))))
      (is (= :accepted (p/tell! c address :two :ok))))))
