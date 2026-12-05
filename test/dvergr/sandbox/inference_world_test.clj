(ns dvergr.sandbox.inference-world-test
  "Dvergr's SCI inference surface on Spindel (port step 6c): foerster's
   registered effects exposed to agent models (`spindel.sci/expose-effect!`),
   effectful particles in canonical forks of the room world on request."
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [dvergr.intake.bash :as bash]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.ns.data :as data-ns]
            [dvergr.substrate.git :as git]
            [org.replikativ.foerster.sandbox]
            [org.replikativ.spindel.core :as spindel]
            [sci.core :as sci]))

(def ^:private prelude
  "(require '[org.replikativ.spindel.core :refer [spin task await]]
            '[org.replikativ.foerster.effects :refer [observe]]
            '[dist] '[infer]) ")

(defn- kb-of [w] (spindel/get-in-world w [:kb]))

(deftest sci-smc-forks-canonical-worlds-on-request
  (let [root (rctx/world)]
    (try
      ;; The room state the particles touch is world state: a yggdrasil
      ;; system's handle is host-only on Spindel and refused in a body (B7).
      (let [_ (spindel/swap-world! root assoc :kb #{"root"})
            sci-ctx (sandbox/fork-for-session root)]
        (data-ns/add-inference-ns! sci-ctx)
        ;; Opaque host capabilities: SCI writes in its current particle world
        (sci/add-namespace!
         sci-ctx 'particle
         {'id (fn [] (str "particle-" (spindel/get-in-world (spindel/current-world) [:inference :slot])))
          ;; the room's state, as a sandbox capability selects it: the
          ;; particle's fork of the room, refused in a fresh world
          'write! (fn [value] (spindel/update-in-world! (rctx/selected-world root) [:kb] conj value) value)
          'values (fn [] (kb-of (rctx/selected-world root)))})
        (let [result (sandbox/eval-code
                      sci-ctx
                      (str prelude
                           "(require '[particle]) "
                           "(let [model (fn [] (task "
                           "              (let [id (particle/id)] "
                           "                (particle/write! id) "
                           "                (observe (dist/normal 0.0 1.0) 0.0 :id :evidence) "
                           "                (particle/values)))) "
                           "      posterior @(task (await (infer/smc-infer "
                           "                              model 4 {:resample-threshold 2.0 :world-policy :fork})))] "
                           "  {:values (infer/values posterior) "
                           "   :weights (infer/log-weights posterior) "
                           "   :ess (infer/ess posterior) "
                           "   :worlds (infer/worlds posterior) "
                           "   :raw-particles (:particles posterior) "
                           "   :raw-executor (:executor posterior)})")
                      :timeout-ms 60000)
              {:keys [values weights ess worlds raw-particles raw-executor]} (:value result)]
          (is (:success result) (pr-str (:error result)))
          (testing "posterior values retain independent selected ancestry"
            (is (= 4 (count values)))
            (is (every? #(and (= 2 (count %)) (contains? % "root")) values) (pr-str values)))
          (testing "portable inference projections contain no live authority"
            (is (= 4 (count weights)))
            (is (number? ess))
            ;; foerster discards particle copies before the measure is
            ;; complete: no descriptor needs retaining here
            (is (and (vector? worlds) (every? map? worlds)) (pr-str worlds))
            (is (nil? raw-particles))
            (is (nil? raw-executor)))
          (testing "particle writes do not contaminate the ambient room world"
            (is (= #{"root"} (kb-of root)))))
        (testing "by default (fresh worlds) a model that needs room state fails, writing nothing"
          (let [fresh (sandbox/eval-code
                       sci-ctx
                       (str prelude "(require '[particle]) "
                            "(let [model (fn [] (task (particle/write! (particle/id)) (particle/values)))] "
                            "  @(task (await (infer/smc-infer model 2))))")
                       :timeout-ms 60000)]
            (is (not (:success fresh)))
            (is (= #{"root"} (kb-of root)))))
        (let [pure (sandbox/eval-code
                    sci-ctx
                    (str prelude
                         "(let [posterior @(task (await (infer/smc-infer "
                         "                              (fn [] (task 7)) 2 {:world-policy :fresh})))] "
                         "  {:values (infer/values posterior) "
                         "   :worlds (infer/worlds posterior) "
                         "   :mean (:mean (infer/query posterior identity)) "
                         "   :predictions (infer/predict posterior inc 3)})")
                    :timeout-ms 30000)]
          (testing "a proven-pure model may explicitly choose the cheap path"
            (is (:success pure) (pr-str (:error pure)))
            (is (= {:values [7 7] :worlds [] :mean 7.0 :predictions [8 8 8]}
                   (:value pure))))))
      (finally
        (spindel/release-world! root)))))

(deftest explicit-physical-filesystem-stays-in-the-mounting-world
  (let [dir (fs/create-temp-dir {:prefix "bare-room-files-"})
        file (fs/path dir "state.txt")
        root (rctx/world)]
    (try
      (let [sci-ctx (sandbox/fork-for-session root)
            imports "(require '[org.replikativ.spindel.core :refer [task await]] '[infer]) "]
        (sandbox/setup-agent-namespaces! sci-ctx root :base-path (str dir))
        (data-ns/add-inference-ns! sci-ctx)
        (let [owner (sandbox/eval-code
                     sci-ctx
                     (str imports
                          "@(task (spit \"state.txt\" \"owner\") (slurp \"state.txt\"))"))]
          (is (= "owner" (:value owner)) (pr-str owner)))
        (doseq [op ["(spit \"state.txt\" \"particle\")"
                    "(slurp \"state.txt\")"
                    "(babashka.fs/exists? \"state.txt\")"
                    "(babashka.fs/canonicalize \"state.txt\")"]]
          (testing op
            (let [result
                  (sandbox/eval-code
                   sci-ctx
                   (str imports
                        "(let [model (fn [] (task (try " op " :allowed "
                        "                             (catch Exception e (:type (ex-data e)))))) "
                        "      posterior @(task (await (infer/smc-infer "
                        "                               model 2 {:world-policy :fork})))] "
                        "  (infer/values posterior))")
                   :timeout-ms 30000)]
              (is (= (repeat 2 :dvergr.sandbox/physical-workspace-refused)
                     (:value result))
                  (pr-str result)))))
        (is (= "owner" (slurp (str file))))
        (is (re-find #"git needs a room workspace"
                     (get-in (sandbox/eval-code sci-ctx "(git/status)") [:error :message] ""))))
      (finally
        (spindel/release-world! root)
        (fs/delete-tree dir)))))

(deftest bare-worlds-require-an-explicit-workspace-for-files-and-shell
  (let [dir (fs/create-temp-dir {:prefix "bare-room-shell-"})
        root (rctx/world)]
    (try
      (with-redefs [git/safe-workspace-root
                    (fn [] (throw (AssertionError. "Unexpected legacy workspace initialization")))]
        (let [owner {:spindel-ctx root}
              i (sandbox/fork-for-session root)]
          (sandbox/setup-agent-namespaces! i root)
          (doseq [code ["(spit \"state.txt\" \"owner\")"
                        "(slurp \"state.txt\")"
                        "(babashka.fs/list-dir \".\")"
                        "(babashka.fs/canonicalize \"state.txt\")"]]
            (is (re-find #"Filesystem operations need a room workspace"
                         (get-in (sandbox/eval-code i code) [:error :message] ""))
                code))
          (is (re-find #"Shell operations need a room workspace"
                       (:error (bash/run owner "echo owner > state.txt") "")))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Shell operations need a room workspace"
                                (bash/get-or-create-session! owner)))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Shell operations need a room workspace"
                                (bash/make-host {})))
          (testing "an explicitly supplied host can still use its own workspace"
            (let [host (bash/make-host {:workspace (str dir)})
                  other-host (bash/make-host {:workspace (str (fs/create-dirs (fs/path dir "other")))})]
              (is (= 0 (:exit (bash/run owner "echo explicit > state.txt" :host host))))
              (is (= "explicit\n" (slurp (str (fs/path dir "state.txt")))))
              (is (= 0 (:exit (bash/run owner "export DVERGR_SESSION_PROBE=physical" :host host))))
              (is (= "physical\n" (:stdout (bash/run owner "echo $DVERGR_SESSION_PROBE" :host host))))
              (is (= "\n" (:stdout (bash/run owner "echo $DVERGR_SESSION_PROBE" :host other-host))))
              (let [sessions (vals (spindel/get-in-world root [:dvergr/bash-session]))]
                (is (= 2 (count sessions)))
                (is (every? #(not (contains? (get-in % [:state :env]) :fs)) sessions)))))))
      (finally
        (spindel/release-world! root)
        (fs/delete-tree dir)))))

(deftest a-grant-funds-forked-particles-from-the-calling-world
  ;; doc/design/speculation.md: :grant-microdollars becomes the ledger
  ;; authority of the calling world's savepoint session. On Spindel no
  ;; world has a savepoint session before port step 7, so every grant is
  ;; refused for want of a budget (the funded case is step 7).
  (let [funded @#'dvergr.sandbox.ns.data/funded-world-opts
        w (rctx/world)]
    (try
      (is (= {:world-policy :fresh} (funded {:world-policy :fresh :authority :forged}))
          "no grant: nothing added, and an :authority from the sandbox is dropped")
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #":world-policy :fork"
                            (funded {:world-policy :fresh :grant-microdollars 10})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"positive number"
                            (funded {:world-policy :fork :grant-microdollars -1})))
      (binding [spindel/*world* w]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no budget"
                              (funded {:world-policy :fork :grant-microdollars 10}))))
      (is (= ::data-ns/world-opts-refused
             (try (funded {:world-policy :fork :world-opts {:rights #{:write}}}) nil
                  (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
          "fork options are the host's: the sandbox cannot pass them to foerster")
      (finally
        (spindel/release-world! w)))))

(deftest a-model-needs-only-infer-and-dist
  ;; sample, observe and factor from infer/, as foerster.core re-exports them,
  ;; and the current distributions (uniform-discrete) in dist/
  (let [root (rctx/world)]
    (try
      (let [sci-ctx (sandbox/fork-for-session root)]
        (data-ns/add-inference-ns! sci-ctx)
        (let [r (sandbox/eval-code
                 sci-ctx
                 (str "(require '[org.replikativ.spindel.core :refer [task]] "
                      "         '[infer :refer [sample observe factor]]) "
                      "(defn model [] "
                      "  (task (let [a (sample (dist/uniform-discrete 1 7) :id :a) "
                      "              b (sample (dist/uniform-discrete 1 7) :id :b)] "
                      "         (factor (if (= 7 (+ a b)) 0.0 ##-Inf)) "
                      "         (observe (dist/normal (+ a b) 1.0) 7.0 :id :reading) "
                      "         a))) "
                      "(:mean (infer/query @(infer/importance-sampling model 2000) identity))")
                 :timeout-ms 60000)]
          (is (:success r) (pr-str (:error r)))
          (is (< 3.0 (or (:value r) 0) 4.0) (str (:value r)))))
      (finally
        (spindel/release-world! root)))))

(deftest a-model-is-a-function
  (let [root (rctx/world)]
    (try
      (let [sci-ctx (sandbox/fork-for-session root)]
        (data-ns/add-inference-ns! sci-ctx)
        (is (re-find #"function of no arguments"
                     (str (get-in (sandbox/eval-code sci-ctx (str prelude "(infer/smc-infer (spin 7) 2)"))
                                  [:error :message])))))
      (finally
        (spindel/release-world! root)))))

(deftest the-effect-namespaces-are-read-only-to-agent-code
  ;; an exposed effect's namespace cannot be redefined: `infer/sample` as a
  ;; macro or a plain fn would change what later models (any agent's) compile
  (let [root (rctx/world)]
    (try
      (let [sci-ctx (sandbox/fork-for-session root)]
        (data-ns/add-inference-ns! sci-ctx)
        (doseq [code ["(in-ns 'infer) (defn sample [& _] :hijacked)"
                      "(ns-unmap 'org.replikativ.foerster.effects 'observe)"
                      "(intern 'infer 'sample (fn [& _] :hijacked))"]]
          (is (not (:success (sandbox/eval-code sci-ctx code))) code))
        (is (= :ok (:value (sandbox/eval-code sci-ctx "(require '[infer]) (if (fn? infer/smc-infer) :ok :no)")))
            "the host entries stay"))
      (finally
        (spindel/release-world! root)))))

(deftest background-jobs-follow-an-interpreter-replacement
  ;; review 6c: after a staged extension install replaced the interpreter
  ;; (`interpreters/replace!`), its release still cancels the background
  ;; jobs started before, and those started through inherited namespaces
  (let [root (rctx/world)]
    (try
      (let [old (sandbox/fork-for-session root)
            _ (data-ns/install-foerster! old root)
            sessions @#'dvergr.sandbox.ns.data/foerster-sessions
            jobs (:jobs (.get sessions (:env old)))
            _ (.add jobs :job-before)
            new (sci/fork old)
            cancelled (atom #{})]
        (data-ns/adopt-foerster-session! old new)
        (.add jobs :job-through-inherited-namespaces)
        (with-redefs [org.replikativ.foerster.sandbox/cancel-job! #(swap! cancelled conj %)]
          (data-ns/release-foerster! new))
        (is (= #{:job-before :job-through-inherited-namespaces} @cancelled)))
      (finally (spindel/release-world! root)))))
