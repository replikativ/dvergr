(ns dvergr.laws.programs-test
  "Laws of dvergr's programming model, checked over generated programs.

   Each property generates programs as data (`dvergr.laws.programs`), runs
   each against a real room and checks the laws once the program has
   quiesced. test.check shrinks a failing program to a smallest one and the
   report names its seed:

     DVERGR_LAW_SEED=<seed> clojure -M:test --focus dvergr.laws.programs-test
     DVERGR_LAW_TRIALS=200 clojure -M:test --focus dvergr.laws.programs-test

   A law dvergr does not keep yet is a known failure below: the property
   still runs, a trial that breaks only known failures passes, and the test
   reports each known failure it met as pending with its reason. A
   violation that no known failure explains fails the test."
  (:require [clojure.string :as str]
            [clojure.test :as t :refer [deftest is use-fixtures]]
            [clojure.test.check :as tc]
            [clojure.test.check.properties :as prop]
            [clojure.test.check.results :as results]
            [dvergr.discourse :as d]
            [dvergr.discourse.definitions :as definitions]
            [dvergr.laws.programs :as lp]
            [dvergr.ops :as ops]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.principal :as principal]
            [dvergr.resource :as resource]
            [dvergr.substrate.paths :as paths]
            [dvergr.system.db :as sdb]
            [dvergr.test-support :as test-support]))

;; ---------------------------------------------------------------------------
;; Trials and seeds

(defn- env-long [k] (some-> (System/getenv k) str/trim not-empty parse-long))

(defn- trials
  "`DVERGR_LAW_TRIALS` scales every property's trial count: the ask property
   (default 20) runs that many trials, the others keep their proportion."
  [default]
  (if-let [n (env-long "DVERGR_LAW_TRIALS")]
    (max 1 (long (Math/ceil (* default (/ n 20.0)))))
    default))

;; ---------------------------------------------------------------------------
;; Known failures: laws dvergr does not keep yet

(def known-failures
  [{:id :fork-without-store
    :reason (str "A :ctx fork of a room whose messages store is not a provisioned Yggdrasil system"
                 " (a memory or ad-hoc Datahike room) gets no store (`ctx-fork-room!`: fork-store nil):"
                 " Runs hired in it leave no durable record (observe returns {}), a :sci Run that hires"
                 " children fails (\"Durable Run causality requires a Room store\") and funded hires"
                 " are refused (\"no durable conserved-resource store\").")
    :matches? (fn [{:keys [program]} v]
                (and (#{:memory :ledger} (:variant program))
                     (pos? (:depth v 0))
                     (or (= "a hired Run has no durable record" (:what v))
                         (str/includes? (str (get-in v [:result :run/error])) "requires a Room store")
                         (and (= :L-conserve (:law v))
                              (str/includes? (str (:error v)) "no durable conserved-resource store")))))}
   {:id :funded-hire-in-fork
    :reason (str "A hire with :resources inside a :ctx fork room is refused (::resource/funded-hire-in-fork),"
                 " whether the fork has a grant or not; the same hire in the room itself, or into a workspace,"
                 " is admitted. The fork's Runs are recorded in its branch of the durable room's store,"
                 " whose ledger is the one at the fork, while the fork's grant is a wallet on the durable"
                 " room's ledger, and a wallet's owner is its Run's record in the same database.")
    :matches? (fn [_ v]
                (and (= :L-conserve (:law v)) (:fork? v)
                     (str/includes? (str (:error v)) "is granted no resources")))}])

(defn- classify
  "Split an observation's violations: `{:unknown [...] :known {id [obs]}}`."
  [obs]
  (reduce (fn [acc v]
            (if-let [k (some #(when ((:matches? %) obs v) (:id %)) known-failures)]
              (update-in acc [:known k] (fnil conj []) v)
              (update acc :unknown conj v)))
          {:unknown [] :known {}} (:violations obs)))

;; ---------------------------------------------------------------------------
;; Checking a property

(defn- outcome [obs known]
  (let [{:keys [unknown] :as c} (classify obs)]
    (doseq [[k vs] (:known c)]
      (swap! known update k (fn [e] (-> (or e {:trials 0 :example {:program (:program obs) :violations vs}})
                                        (update :trials inc)))))
    (reify results/Result
      (pass? [_] (empty? unknown))
      (result-data [_] {:violations unknown}))))

(defn- check!
  "Run `run!` over `n` programs from `gen`. Fails with the seed, the shrunk
   program and its violations when a law breaks in a way no known failure
   explains; reports the known failures it met as pending."
  [label gen run! n]
  (let [known (atom {})
        seed (env-long "DVERGR_LAW_SEED")
        t0 (System/currentTimeMillis)
        result (tc/quick-check n (prop/for-all [program gen] (outcome (run! program) known))
                               :seed (or seed (System/currentTimeMillis)) :max-size 30)
        shrunk (:shrunk result)]
    (println (format "[laws] %s: %d trials, seed %d, %.1f s%s" label (:num-tests result (:num-tests shrunk 0))
                     (:seed result) (/ (- (System/currentTimeMillis) t0) 1000.0)
                     (if (:pass? result) "" " FAILED")))
    (is (true? (:pass? result))
        (str label " broke a law. Reproduce: DVERGR_LAW_SEED=" (:seed result)
             " clojure -M:test --focus " (some-> t/*testing-vars* first symbol) "\n"
             "smallest program: " (pr-str (first (:smallest shrunk))) "\n"
             "violations: " (pr-str (get-in shrunk [:result-data :violations]
                                            (get-in result [:result-data :violations])))
             (when-let [e (:result result)] (when (instance? Throwable e) (str "\nthrew: " e)))))
    ;; one pending report per test: kaocha's summary shows one message per test
    (when-let [met (seq (keep (fn [{:keys [id reason]}]
                                (when-let [{:keys [trials example]} (get @known id)]
                                  (str "known failure " id " in " trials " of " (:num-tests result) " trials: "
                                       reason " Example: " (pr-str example))))
                              known-failures))]
      (test-support/skip! (str label ": " (str/join "\n  " met))))))

;; ---------------------------------------------------------------------------
;; The daemon a :daemon trial forks its room from

(def ^:dynamic *env* nil)

(def base-funds
  "What the base room's wallet holds; each :daemon trial's fork takes
   `lp/trial-grant` of it and must give it back."
  1000000M)

(defn- with-daemon [f]
  (let [prev-home (paths/home)]
    (paths/set-home! (str (System/getProperty "java.io.tmpdir") "/dvergr-laws-" (random-uuid)))
    (sdb/reset-conn!)
    (with-redefs [definitions/autostart-agents (constantly {})]
      (let [dmn (daemon/start! {:agents {}})]
        (try
          (ops/invoke dmn principal/local-principal :room/create {:title "laws" :slug "laws"})
          (let [base (ops/resolve-room dmn "laws")]
            (resource/mint! base {:id (random-uuid) :resources {lp/usd base-funds}})
            (binding [*env* {:daemon dmn :base base}] (f)))
          (finally
            (try (daemon/stop! dmn) (catch Exception _))
            (sdb/reset-conn!)
            (paths/set-home! prev-home)))))))

(use-fixtures :once with-daemon)

;; ---------------------------------------------------------------------------
;; Properties

(deftest runs-keep-the-laws
  ;; hire (host and REPL, several per evaluation, each kind and settlement,
  ;; funded), cancel, await in any order, fork then merge or discard: on
  ;; memory, ledger and daemon rooms
  (check! "Run programs" (lp/gen-run-program [:memory :ledger :daemon]) #(lp/run-program! *env* %) (trials 4)))

(deftest sibling-forks-keep-the-parents-writes
  ;; fork A, the parent writes, fork B, both write, both settle in either
  ;; order with the parent's update/retraction before or between them
  (check! "Sibling forks" lp/gen-siblings-program #(lp/run-program! *env* %) (trials 2)))

(deftest asks-keep-the-laws
  ;; ask, fan-out, race and quorum to participants of which some throw,
  ;; synchronously or in their task, several requests at once
  (check! "Ask programs" lp/gen-ask-program lp/run-ask-program! (trials 20)))

(deftest residents-keep-the-laws
  ;; step (answering, throwing, failing its result check, hanging past its
  ;; timeout), prefer!, replace! and fork! with and without overrides
  (check! "Resident programs" lp/gen-resident-program lp/run-resident-program! (trials 15)))

(deftest continuous-residents-keep-the-laws
  ;; a joined continuous resident (in memory or on a journal) that never
  ;; quiesces: its laws are checked after every message, burst, failing step,
  ;; replace! (also amid a burst), fork! and reopen
  (check! "Continuous residents" lp/gen-continuous-program lp/run-continuous-program! (trials 15)))

(deftest experiments-keep-the-laws
  ;; a child experiment from the room's REPL, with a crashing candidate
  (check! "Experiment programs" lp/gen-experiment-program lp/run-experiment-program! (trials 1)))
