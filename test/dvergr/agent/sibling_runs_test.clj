(ns dvergr.agent.sibling-runs-test
  "Sibling Runs settle independently. Runs hired one after the other in a
   durable room each fork the room's messages store, which also holds the
   Run records. The first one ends and its world merges, and its record is
   written `:completed`/`:merged`. A later sibling's world merges afterwards
   with its own fork point as the merge base. It must not write back the
   first Run's record as that sibling inherited it, still `:running` and
   `:open` (Yggdrasil's Datahike merge base, replikativ/yggdrasil#42)."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [dvergr.agent.run :as run]
            [dvergr.mcp.server :as mcp-server]
            [dvergr.ops :as ops]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.principal :as principal]
            [dvergr.substrate.paths :as paths]
            [dvergr.system.db :as sdb]))

(def ^:dynamic *daemon* nil)

(use-fixtures :once
  (fn [f]
    (let [prev-home (paths/home)]
      (paths/set-home! (str (System/getProperty "java.io.tmpdir") "/dvergr-sibling-runs-test-" (random-uuid)))
      (sdb/reset-conn!)
      (let [dmn (daemon/start! {:agents {}})]
        (try
          (binding [*daemon* dmn] (f))
          (finally
            (try (daemon/stop! dmn) (catch Exception _))
            (sdb/reset-conn!)
            (paths/set-home! prev-home)))))))

(defn- room! [slug]
  (ops/invoke *daemon* principal/local-principal :room/create {:title slug :slug slug})
  (ops/resolve-room *daemon* slug))

(defn- clojure-eval
  "Evaluate `code` in `room`'s sandbox as an MCP client's `clojure_eval` does."
  [room code]
  (#'mcp-server/run-coding-tool *daemon* principal/local-principal nil room "clojure_eval" {:code code}))

(defn- echo-agents [ids]
  (apply str (map #(str " (agent/make-agent {:id " % " :program {:kind :echo} :tools #{} :sandbox #{}})") ids)))

(defn- hires [ids]
  (str "[" (str/join " " (map #(str "(agent/hire! team " % " {:task \"" (name %) "\"})") ids)) "]"))

(defn- runs-of
  "`[actor status settlement]` of `room`'s Runs whose actor's name starts with `prefix`."
  [room prefix]
  (->> (run/runs room)
       (filter #(str/starts-with? (name (:run/actor %)) prefix))
       (map (juxt :run/actor :run/status :run/settlement-status))
       sort vec))

(defn- settled
  "`room`'s Runs of `prefix` once `n` of them have settled (or after 10 s)."
  [room prefix n]
  (loop [i 0]
    (let [rs (runs-of room prefix)]
      (if (or (and (= n (count rs)) (every? #(not= :open (nth % 2)) rs)) (> i 200))
        rs
        (do (Thread/sleep 50) (recur (inc i)))))))

(deftest sibling-runs-hired-in-one-evaluation-all-settle
  (let [room (room! "sibling-runs")]
    (doseq [n [2 3]]
      (testing (str n " sibling Runs from one clojure_eval evaluation")
        (let [prefix (str "sib" n "-")
              ids (map #(keyword (str prefix %)) (take n "abc"))
              code (str "(require '[dvergr.agent :as agent])"
                        "(let [team (-> (agent/roster {:id :" prefix "team})" (echo-agents ids) ")"
                        " hs " (hires ids) "]"
                        " (mapv #(:run/status @(agent/result %)) hs))")
              out (clojure-eval room code)]
          (is (str/includes? (pr-str out) (pr-str (vec (repeat n :completed)))) (pr-str out))
          (is (= (mapv #(vector % :completed :merged) ids) (settled room prefix n))
              "every Run ends :completed and its world merges; none is reverted to :running/:open"))))))

(deftest sibling-runs-hired-inside-a-run-all-settle
  (let [room (room! "sibling-runs-in-run")]
    (doseq [n [2 3]]
      (testing (str "a :sci Run that hires " n " sibling Runs")
        (let [prefix (str "nest" n "-")
              ids (map #(keyword (str prefix %)) (take n "abc"))
              source (str "(ns sibling.program) (require '[dvergr.agent :as agent])"
                          " (defn main [_] (let [team (-> (agent/roster {:id :" prefix "kids})" (echo-agents ids) ")"
                          " hs " (hires ids) "]"
                          " (mapv #(:run/status @(agent/result-spin %)) hs)))")
              coordinator {:id (keyword (str prefix "coordinator")) :tools #{} :sandbox #{}
                           :program {:kind :sci :source source :entrypoint 'sibling.program/main
                                     :args [] :timeout-ms 60000}}
              code (str "(require '[dvergr.agent :as agent])"
                        "(let [team (agent/make-agent (agent/roster {:id :" prefix "top}) '" (pr-str coordinator) ")"
                        " h (agent/hire! team " (:id coordinator) " {:task :go})]"
                        " (select-keys @(agent/result h) [:run/status :run/value :run/error]))")
              out (clojure-eval room code)]
          (is (str/includes? (pr-str out) (pr-str (vec (repeat n :completed)))) (pr-str out))
          (is (= (sort (map #(vector % :completed :merged) (cons (:id coordinator) ids)))
                 (settled room prefix (inc n)))
              "the coordinator and every child Run end :completed and merge"))))))
