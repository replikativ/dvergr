(ns dvergr.runtime.ctx-test
  "Which world a stable handle acts in: its owner, a fork of it, and never the
  owner from a fresh inference world."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.runtime.ctx :as runtime-ctx]
            [org.replikativ.foerster.core :as infer]
            [org.replikativ.foerster.dist :as dist]
            [org.replikativ.foerster.effects :refer [sample]]
            [org.replikativ.foerster.measure :as m]
            [org.replikativ.spindel.core :as spindel :refer [task]]))

(defn- messages [e] (loop [e e acc []] (if e (recur (ex-cause e) (conj acc (ex-message e))) acc)))

(defn- in-body
  "`(f)` in a body of world `w`; its value, or its error's messages."
  [w f]
  (try {:value (binding [spindel/*world* w] (spindel/value (task (f)) 10000 ::timeout))}
       (catch Exception e {:error (messages e)})))

(deftest lineage
  (let [parent (runtime-ctx/world)
        owner (runtime-ctx/fork-world! parent)
        child (runtime-ctx/fork-world! owner)
        sibling (runtime-ctx/fork-world! parent)
        foreign (spindel/fork! owner)
        unrelated (runtime-ctx/world)]
    (try
      (is (runtime-ctx/descendant-world? child owner))
      (is (runtime-ctx/descendant-world? child parent))
      (is (runtime-ctx/descendant-world? foreign owner) "a fork dvergr did not make descends too")
      (is (not (runtime-ctx/descendant-world? sibling owner)))
      (is (not (runtime-ctx/descendant-world? parent owner)))
      (is (not (runtime-ctx/descendant-world? unrelated owner)))
      (is (some? (runtime-ctx/world-token owner)))
      (is (nil? (runtime-ctx/world-token foreign)) "it owns nothing it inherited")
      (is (= 5 (count (distinct (map runtime-ctx/world-token [parent owner child sibling unrelated])))))
      (finally (run! spindel/release-world! [foreign child sibling owner parent unrelated])))))

(deftest session-owning-ancestor-is-not-a-fresh-inference-world
  (let [parent (runtime-ctx/world)
        owner (runtime-ctx/fork-world! parent)
        sibling (runtime-ctx/fork-world! parent)
        unrelated (runtime-ctx/world)]
    (try
      (binding [spindel/*world* parent]
        (is (identical? owner (runtime-ctx/selected-world owner))
            "a coordinator retains the child-owned handle, not its own projection"))
      (is (= {:value true} (in-body parent #(identical? owner (runtime-ctx/selected-world owner))))
          "also from a body of the ancestor")
      (binding [spindel/*world* owner]
        (is (identical? owner (runtime-ctx/selected-world parent))))
      (doseq [w [unrelated sibling]]
        (is (some #(re-find #"cannot reach room state" (str %))
                  (:error (in-body w #(runtime-ctx/selected-world owner))))))
      (finally (run! spindel/release-world! [owner sibling unrelated parent])))))

(defn- run [owner opts]
  (binding [spindel/*world* owner]
    (try
      (let [model (fn [] (task (sample (dist/normal 0.0 1.0) :id :x)
                               (identical? owner (runtime-ctx/selected-world owner))))]
        {:values (mapv (comp m/get-value first)
                       (m/get-particles (spindel/value (infer/infer model opts) 60000 ::timeout)))})
      (catch Exception e {:error (messages e)}))))

(deftest a-fresh-inference-world-cannot-reach-the-owner
  (let [owner (runtime-ctx/world)]
    (try
      (doseq [opts [{:method :smc :particles 2} {:method :mh :iterations 2 :chains 1}]]
        (let [{:keys [error]} (run owner opts)]
          (is (some #(re-find #"cannot reach room state" (str %)) error) (str (:method opts) " " error))))
      (testing "a canonical fork selects itself"
        (is (= {:values [false false]} (run owner {:method :smc :particles 2 :world-policy :fork}))))
      (testing "host code bound to an unrelated world still gets the owner"
        (let [other (runtime-ctx/world)]
          (try (binding [spindel/*world* other]
                 (is (identical? owner (runtime-ctx/selected-world owner))))
               (finally (spindel/release-world! other)))))
      (finally (spindel/release-world! owner)))))

(deftest an-unknown-lineage-refuses
  ;; an unmanaged fork's lineage is in its state: read inside it or from a
  ;; host thread; from another world's item, or once released, it is
  ;; unknown, and every reader refuses instead of taking it for unrelated
  (let [owner (runtime-ctx/world)
        other (runtime-ctx/world)
        foreign (spindel/fork! owner)
        released (spindel/fork! owner)
        refusal (fn [f] (try (f) :no-refusal (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))]
    (try
      (is (runtime-ctx/descendant-world? foreign owner) "from a host thread the lineage is read")
      (is (= {:value true} (in-body foreign #(runtime-ctx/descendant-world? foreign owner))) "and inside the fork")
      (is (= ::runtime-ctx/lineage-unknown
             (spindel/host-call! other #(refusal (fn [] (runtime-ctx/descendant-world? foreign owner)))))
          "from another world's item it is unknown: refused")
      (is (= ::runtime-ctx/lineage-unknown
             (spindel/host-call! other #(refusal (fn [] (binding [spindel/*world* foreign] (runtime-ctx/selected-world owner))))))
          "a handle is never given its owner for a fork whose lineage is unknown")
      (spindel/release-world! released)
      (is (not= ::timeout (spindel/await-complete released 5000 ::timeout)))
      (is (= ::runtime-ctx/lineage-unknown (refusal #(runtime-ctx/descendant-world? released owner))))
      (is (= ::runtime-ctx/lineage-unknown (refusal #(binding [spindel/*world* released] (runtime-ctx/selected-world owner)))))
      (finally (run! spindel/release-world! [foreign other owner])))))
