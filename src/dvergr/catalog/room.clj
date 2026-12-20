(ns dvergr.catalog.room
  "Workflows defined in a room (doc/room-workflows.md): a bundle of files in
   the room's repository, `workflows/<name>/`, that the catalog runs like its
   own workflows.

     workflow.edn   {:title :doc :task \"… {param} …\" :params {…} :profile
                     :capture [\"/out\"] :timeout-ms :max-model-steps}
     checker.clj    a namespace defining (check {:files :fetched :judgements
                    :params :gold}), and optionally (judge-requests {…}) →
                    [{:id :prompt}] for the `:judge` model
                    → {:checks {k bool} :reward 0..1}
     gold.edn       optional: the reference facts the checker scores against
     fixtures/…     the files each attempt's world starts with (at the root:
                    fixtures/docs/a.md → /docs/a.md)
     fixture-pack.edn optional: inert versioned path→text fixture map; also
                    supported at cases/<id>/fixture-pack.edn
     calibration.edn optional: {:reference {path text} :fetched {url body}
                    :damaged {name {:files {path text} :fetched {…} :loses
                    [check …]}}}, how the checker earns
                    trust (`calibrate`, `promote!`)
     fake.edn       optional: the script `fake/replay` plays
                    (`dvergr.model.fake/Script`); also, per case,
                    cases/<id>/fake.edn
     cases/<id>/judgements.edn optional: {criterion-id answer}, what
                    `fake/judge` answers for that case (else calibration.edn's
                    :judgements)

   The checker runs in SCI with no effects: it is given the files the attempt
   left under the captured directories and returns a verdict. It cannot read
   the room, the network or its own workspace. An unpromoted bundle's
   verifier is `:ad-hoc` on every receipt."
  (:require [clojure.edn :as edn]
            [dvergr.catalog.checker :as checker]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.sci-program :as sci-program]
            [dvergr.agent.workflow :as workflow]
            [dvergr.catalog.fixture-pack :as fixture-pack]
            [dvergr.catalog.workspace :as ws]
            [dvergr.effects :as effects]
            [dvergr.io.frozen-web :as frozen-web]
            [dvergr.model.fake :as fake]
            [dvergr.resource :as resource]
            [dvergr.sandbox.ns.io :as sandbox-io]
            [hasch.core :as hasch]
            [malli.core :as m]
            [malli.error :as me]
            [dvergr.substrate.load :as load]
            [dvergr.substrate.paths :as paths]
            [dvergr.tools.llm-call :as llm-call]))

(def Candidate
  "A program candidate (workflow.edn `:candidates`, by name): a bounded SCI
   program whose source is a bundle file. `:models` are the models it calls
   (`dvergr.agent.sci-program/validate!`), within `:budget-dollars` and
   `:max-model-calls`; without them it calls none."
  [:map {:closed true}
   [:source [:string {:min 1}]]
   [:entrypoint [:fn {:error/message "a qualified symbol"} qualified-symbol?]]
   [:args {:optional true} [:vector :any]]
   [:models {:optional true} [:vector {:min 1 :max 16} [:string {:min 1}]]]
   [:budget-dollars {:optional true}
    [:and number? [:> 0] [:fn {:error/message "must be finite"} #(Double/isFinite (double %))]]]
   ;; how many model calls one Attempt may make (default 50): the bound
   ;; that holds for a model priced at zero
   [:max-model-calls {:optional true} [:int {:min 1}]]
   [:timeout-ms {:optional true} [:int {:min 1 :max 600000}]]])

(def Definition
  "workflow.edn"
  [:map {:closed true}
   [:title :string]
   [:doc {:optional true} :string]
   [:task :string]
   [:params {:optional true} [:map-of :keyword :any]]
   [:profile {:optional true} :string]
   [:review {:optional true} :map]
   [:workflow/writes {:optional true} :map]
   [:capture {:optional true} [:vector [:re #"^/[^.]*$"]]]
   ;; files the answer must be in: an attempt that ends its turn without them
   ;; is told once and continues
   [:outputs {:optional true} [:vector {:min 1} [:re #"^/.+"]]]
   ;; give the checker the pages the attempt fetched (`:fetched {url body}`)
   [:fetched {:optional true} :boolean]
   ;; a model that answers the checker's `judge-requests` (e.g. is a new find
   ;; relevant?); part of what a score means, so part of the verifier's basis
   [:judge {:optional true} [:map [:model :string] [:max-requests {:optional true} [:int {:min 1 :max 50}]]]]
   ;; hosts the task's answer is published on: requests to them (and their
   ;; subdomains) are refused, and a frozen web leaves them out
   [:blocked-sources {:optional true} [:vector :string]]
   ;; the only hosts the task may read (and their subdomains); nil: any
   [:allowed-sources {:optional true} [:vector :string]]
   ;; :frozen: the attempt's web is web.edn (`freeze`), not the internet
   [:web {:optional true} [:enum :live :frozen]]
   [:timeout-ms {:optional true} [:int {:min 1000}]]
   ;; the candidate's model-step bound (an LLM program's :max-model-steps,
   ;; same range); absent: the program default. A caller's
   ;; :max-model-steps overrides it, as :timeout-ms
   [:max-model-steps {:optional true} [:int {:min 1 :max 256}]]
   ;; each candidate's budget per attempt in USD (an LLM program's
   ;; :budget-dollars: positive and finite); absent: 0.50. A caller's
   ;; :budget-dollars overrides it, as :max-model-steps
   [:budget-dollars {:optional true}
    [:and number? [:> 0] [:fn {:error/message "must be finite"} #(Double/isFinite (double %))]]]
   ;; an attempt stopped by a limit (:timeout-ms, :max-model-steps or its
   ;; budget) is scored on the files it left, not given 0: for tasks whose
   ;; answer is a file kept up to date while the attempt works
   [:score-on-limit {:optional true} :boolean]
   ;; program candidates, by name: `catalog_benchmark`'s `candidates` and
   ;; `room-run --candidates` run them beside the models
   [:candidates {:optional true} [:map-of [:re #"^[a-z0-9][a-z0-9-]*$"] Candidate]]])

(def Verdict
  "What a checker returns."
  [:map [:checks [:map-of :keyword :boolean]] [:reward [:double {:min 0.0 :max 1.0}]]])

;; ---------------------------------------------------------------------------
;; A bundle from files
;; ---------------------------------------------------------------------------

(defn- read-edn [files path]
  (when-let [text (get files path)]
    (try (edn/read-string text)
         (catch Exception e
           (throw (ex-info (str path ": not EDN (" (.getMessage e) ")")
                           {:type ::invalid-bundle :file path}))))))

(def ^:private default-candidate-timeout-ms
  "A program candidate's `:timeout-ms` when its definition names none: the
   longest a SCI program's own timer runs."
  600000)

(defn- candidate-program*
  "The `:sci` program of candidate `name` of workflow.edn `definition`, its
   source read from the bundle's `files`; throws when the definition names
   no such candidate, its source is not a bundle file, or it is not a SCI
   program. `budget-dollars` (a caller's) is over the candidate's own, which
   is over the bundle's; a candidate without `:models` has no budget."
  [files definition name budget-dollars]
  (let [{:keys [source entrypoint args models timeout-ms max-model-calls] :as candidate}
        (or (get-in definition [:candidates name])
            (throw (ex-info (str "The workflow defines no candidate " (pr-str name) " (its :candidates: "
                                 (vec (sort (keys (:candidates definition)))) ")")
                            {:type ::unknown-candidate :candidate name})))
        text (or (get files source)
                 (throw (ex-info (str "Candidate " name ": its :source " (pr-str source) " is not a file of the bundle")
                                 {:type ::invalid-bundle :candidate name :file source})))
        ;; a budget the candidate names without models is the program's to
        ;; refuse (`sci-program/validate!`)
        budget (if models
                 (or budget-dollars (:budget-dollars candidate) (:budget-dollars definition))
                 (:budget-dollars candidate))]
    (try
      (sci-program/validate!
       (cond-> {:kind :sci :source text :entrypoint entrypoint
                :timeout-ms (or timeout-ms default-candidate-timeout-ms)}
         args (assoc :args args)
         models (assoc :models (set models))
         budget (assoc :budget-dollars budget)
         max-model-calls (assoc :max-model-calls max-model-calls)))
      (catch clojure.lang.ExceptionInfo e
        (throw (ex-info (str "Candidate " name ": " (ex-message e))
                        {:type ::invalid-bundle :candidate name}))))))

(defn- candidate-problems
  "Problems with the program candidates of workflow.edn `definition`."
  [files definition]
  (vec (for [name (sort (keys (:candidates definition)))
             :let [problem (try (candidate-program* files definition name nil) nil
                                (catch Exception e (ex-message e)))]
             :when problem]
         problem)))

(defn- fake-problems
  "Problems with the fake scripts and judgements of `files`
   (`dvergr.model.fake`): fake.edn, cases/<id>/fake.edn, cases/<id>/judgements.edn,
   calibration.edn's :judgements."
  [files]
  (vec (concat
        (for [[path schema] (concat (for [path (keys files)
                                          :when (or (= path "fake.edn") (re-matches #"cases/[^/]+/fake\.edn" path))]
                                      [path fake/Script])
                                    (for [path (keys files)
                                          :when (re-matches #"cases/[^/]+/judgements\.edn" path)]
                                      [path fake/Judgements]))
              problem (try (fake/problems path schema (read-edn files path))
                           (catch Exception e [(ex-message e)]))]
          problem)
        (when-let [judgements (try (some-> (read-edn files "calibration.edn") :judgements)
                                   ;; an unreadable calibration.edn is reported by `calibrate`
                                   (catch Exception _ nil))]
          (fake/problems "calibration.edn :judgements" fake/Judgements judgements)))))

(defn check-files
  "Problems with a bundle's files (`{relative-path text}`), as strings; empty
   when it is well formed. Defaults to strict benchmark validation.
   :program validates the same definition without requiring evaluation files."
  ([files] (check-files files :benchmark))
  ([files purpose]
   (when-not (#{:program :benchmark} purpose)
     (throw (ex-info "Unknown workflow validation purpose" {:type ::invalid-purpose})))
   (let [definition (try (read-edn files "workflow.edn") (catch Exception e {::error (ex-message e)}))
         pack-error (try (fixture-pack/decode files) nil (catch Exception e (ex-message e)))]
     (cond-> (fake-problems files)
       pack-error (conj pack-error)
       (not (contains? files "workflow.edn")) (conj "workflow.edn is missing")
       (::error definition) (conj (::error definition))
       (and (contains? files "workflow.edn") (not (::error definition)) (not (m/validate Definition definition)))
       (conj (str "workflow.edn: " (pr-str (me/humanize (m/explain Definition definition)))))
       (and (= :benchmark purpose) (not (contains? files "checker.clj"))) (conj "checker.clj is missing")
       (and (= :benchmark purpose)
            (not (some #(or (= % "fixture-pack.edn") (str/starts-with? % "fixtures/") (str/starts-with? % "cases/")) (keys files))))
       (conj "fixtures/ is empty and there are no cases/: every attempt's world would start with nothing")

       (and (map? definition) (= :frozen (:web definition)) (not (contains? files "web.edn")))
       (conj "workflow.edn says :web :frozen but web.edn is missing")

       (and (map? definition) (not (::error definition)) (m/validate Definition definition))
       (into (candidate-problems files definition))))))

(defn bundle
  "A bundle from its files (`{relative-path text}`), or throws with its
   problems. `:id` is the bundle's content id: any change is a new bundle,
   so a Scorecard never mixes versions. Default validation is :benchmark;
   :program allows ordinary execution without an evaluation pack. Both purposes
   retain identical file-derived identities and neither evaluates checker code."
  ([name files] (bundle name files :benchmark))
  ([name files purpose]
   (when-let [problems (seq (check-files files purpose))]
     (throw (ex-info (str "Workflow bundle " name " is not well formed: " (str/join "; " problems))
                     {:type ::invalid-bundle :problems (vec problems)})))
   (let [definition (read-edn files "workflow.edn")
         packed (fixture-pack/decode files)]
     {:name name
     ;; what it was made of: what travels into a room (`room-run`)
      :files files
      :definition definition
      :checker (get files "checker.clj")
      :gold (read-edn files "gold.edn")
      :calibration (read-edn files "calibration.edn")
      ;; what `fake/replay` plays where a case brings no script of its own
      :fake-script (read-edn files "fake.edn")
     ;; a case pack's: which rows became cases, which could not and why
      :certification (read-edn files "certification.edn")
      :web (when (= :frozen (:web definition)) (read-edn files "web.edn"))
      :fixtures (into (into (sorted-map) (:shared packed))
                      (keep (fn [[path text]]
                              (when (str/starts-with? path "fixtures/")
                                [(subs path (count "fixtures")) text])))
                      files)
     ;; a dataset: cases/<id>/fixtures/… and cases/<id>/gold.edn, one
     ;; environment per case (its fixtures over the shared ones, its gold)
      :cases (reduce (fn [cases [path text]]
                       (if-let [[_ id rest] (re-find #"^cases/([^/]+)/(.+)$" path)]
                         (cond
                           (= rest "gold.edn") (assoc-in cases [id :gold] (read-edn files path))
                           (= rest "fake.edn") (assoc-in cases [id :fake-script] (read-edn files path))
                           (= rest "judgements.edn") (assoc-in cases [id :judgements] (read-edn files path))
                           (str/starts-with? rest "fixtures/")
                           (assoc-in cases [id :fixtures (subs rest (count "fixtures"))] text)
                           :else cases)
                         cases))
                     (into (sorted-map) (for [[id fixtures] (:cases packed)] [id {:fixtures fixtures}])) files)
      :id (hasch/uuid [:dvergr/room-workflow files])})))

(defn case-of
  "The case an environment of bundle `b` runs, from its metadata; nil for a
   bundle without cases."
  [b environment]
  (when-let [id (get-in environment [:environment/metadata :case])]
    (get (:cases b) id)))

(defn gold-of
  "The gold an environment is scored against: its case's, else the bundle's."
  [b environment]
  (or (:gold (case-of b environment)) (:gold b)))

(defn fake-script-of
  "The script `fake/replay` plays in an environment: its case's, else the
   bundle's; nil when there is none."
  [b environment]
  (or (:fake-script (case-of b environment)) (:fake-script b)))

(defn judgements-of
  "The recorded judgements `fake/judge` answers an environment's judge
   requests from: its case's judgements.edn, else calibration.edn's
   :judgements."
  [b environment]
  (or (:judgements (case-of b environment)) (get-in b [:calibration :judgements]) {}))

(defn bundle-files
  "The files of `workflows/<name>/` in `room`'s workspace, by path relative to
   it; throws when there are none."
  [room name]
  (when-not (re-matches #"[a-z0-9][a-z0-9-]*" (str name))
    (throw (ex-info (str "A workflow name is lowercase letters, digits and dashes: " name)
                    {:type ::invalid-name :name name})))
  (let [dir (str "/workflows/" name)
        files (into {} (map (fn [[path text]] [(subs path (inc (count dir))) text]))
                    ;; whole, or refused: a bundle missing some of its
                    ;; cases would still score
                    (ws/read-tree room dir {:strict? true :max-files 20000 :max-bytes (* 256 1024 1024)}))]
    (when (empty? files)
      (throw (ex-info (str "No workflow " name " in this room (expected " dir "/)")
                      {:type ::no-bundle :name name})))
    files))

(defn read-bundle
  "The bundle `workflows/<name>/` in `room`'s workspace."
  [room name]
  (bundle name (bundle-files room name)))

(defn list-bundles
  "The names of the workflow bundles in `room`'s workspace."
  [room]
  (->> (keys (ws/read-tree room "/workflows"))
       (keep #(second (re-find #"^/workflows/([^/]+)/workflow\.edn$" %)))
       sort vec))

;; ---------------------------------------------------------------------------
;; The checker, in SCI with no effects
;; ---------------------------------------------------------------------------

(defn- with-checker-errors [f]
  (try (f)
       (catch clojure.lang.ExceptionInfo e
         (if (= :dvergr.catalog.checker/invalid (:type (ex-data e)))
           (throw (ex-info (ex-message e)
                           {:type (case (:reason (ex-data e))
                                    :missing-check ::no-check
                                    :judge-requests ::invalid-judge-requests
                                    :interrupted ::checker-timeout
                                    :engine-drain ::checker-on-drain
                                    :source ::invalid-checker-source
                                    :options ::invalid-checker-policy
                                    ::invalid-verdict)
                            :reason (:reason (ex-data e))}
                           e))
           (throw e)))))

(defn judge-requests
  "Read bounded eager requests on the calling owned worker. Validate the
   whole vector before truncation. No future is detached on timeout."
  [source input max-requests]
  (with-checker-errors #(checker/judge-requests source input max-requests)))

(defn run-checker
  "Run a bounded, effect-free checker on the calling owned worker. Returns
   only after physical execution exits; cooperative limits are not OS isolation."
  [source input]
  (with-checker-errors #(checker/run-checker source input)))

;; ---------------------------------------------------------------------------
;; Calibration and promotion: how a checker earns trust
;; ---------------------------------------------------------------------------

(defn calibrate
  "Run the checker on the bundle's reference answer and damaged variants. The
   reference must pass every check and score highest; each variant must fail
   the checks it says it damages and score below the reference. Returns
   `{:ok? :reference verdict :damaged {name {:verdict :ok? :kept [check …]}}
   :problems [...]}`."
  [{:keys [checker calibration definition id] :as b}]
  (let [params (:params definition)
        ;; a dataset bundle calibrates against one of its cases' gold
        gold (if-let [c (:case calibration)] (get-in b [:cases c :gold]) (:gold b))
        ;; judgements, like fetched pages, come from calibration.edn: no model
        run (fn [files fetched judgements]
              (run-checker checker {:files files :fetched (or fetched (:fetched calibration) {})
                                    :judgements (or judgements (:judgements calibration) {})
                                    :gold gold :params params}))]
    (if-not (:reference calibration)
      {:ok? false :bundle (str id) :problems ["calibration.edn has no :reference answer"]}
      (let [reference (run (:reference calibration) nil nil)
            damaged (into (sorted-map)
                          (for [[k {:keys [files fetched judgements loses]}] (:damaged calibration)
                                :let [v (run files fetched judgements)
                                      kept (vec (filter #(get-in v [:checks %]) loses))]]
                            [k {:verdict v :kept kept
                                :ok? (boolean (and (empty? kept) (seq loses)
                                                   (< (:reward v) (:reward reference))))}]))
            problems (cond-> []
                       (not-every? true? (vals (:checks reference)))
                       (conj (str "the reference fails " (vec (keep (fn [[k v]] (when-not v k)) (:checks reference)))))
                       (empty? damaged) (conj "calibration.edn has no :damaged variants: nothing shows the checker notices damage")
                       :always (into (for [[k {:keys [ok? kept]}] damaged :when (not ok?)]
                                       (if (seq kept)
                                         (str (name k) " still passes " kept)
                                         (str (name k) " does not score below the reference")))))]
        {:ok? (empty? problems) :bundle (str id) :reference reference :damaged damaged :problems problems}))))

(defn- promotions-file []
  (java.io.File. (str (paths/home)) "workflow-promotions.edn"))

(defn- promotions []
  (let [f (promotions-file)]
    (if (.exists f) (edn/read-string (slurp f)) {})))

(defn promoted?
  "Was bundle `id` calibrated and promoted under the current checker policy?
   Older policy promotions require recalibration; they do not attest new limits."
  [id]
  (= checker/policy-id (:checker-policy (get (promotions) (str id)))))

(def ^:private promotion-lock (Object.))

(defn promote!
  "Promote bundle `b` of `room-slug` on this host: calibrate it now and record
   its content id when calibration holds. Host state under the state root,
   outside every workspace: sandbox code cannot write it. A changed bundle is a
   new id, promoted afresh."
  [b room-slug]
  (let [{:keys [ok?] :as result} (calibrate b)]
    (when ok?
      (locking promotion-lock
        (let [f (promotions-file)]
          (.mkdirs (.getParentFile f))
          (spit f (pr-str (assoc (promotions) (str (:id b))
                                 {:room (str room-slug) :name (:name b) :at (java.util.Date.)
                                  :checker-policy checker/policy-id}))))))
    (assoc result :promoted? (boolean ok?))))

(defn tier
  "The trust tier of `b`'s verifier: `:room` once promoted, else `:ad-hoc`."
  [b]
  (if (promoted? (:id b)) :room :ad-hoc))

;; ---------------------------------------------------------------------------
;; As a catalog workflow: task, world setup, evaluator, environment, plan
;; ---------------------------------------------------------------------------

(defn task
  "The task text: the template with `{param}` filled from `params`."
  [{:keys [definition]} params]
  (reduce-kv (fn [t k v] (str/replace t (str "{" (name k) "}") (str v)))
             (:task definition) (merge (:params definition) params)))

(defn- verifier-id [{:keys [name]}]
  (keyword "room-workflow" name))

(defn world-setup
  "Installs the bundle's fixtures in each attempt's world (a workspace of its
   own, committed) and, for a frozen web, its pages as the world's web: every
   HTTP request in the world is answered from them. Its evidence is their
   digest. The environment's fake script, when the bundle ships one, is
   installed in the Attempt's room for `fake/replay` (`dvergr.model.fake`); the
   bundle's content id, in the basis, covers it."
  [{:keys [fixtures id web] :as b}]
  (let [digest (str (hasch/uuid [fixtures (update-vals (:cases b) :fixtures)]))
        transport (when web (frozen-web/transport web))
        web-id (when web (hasch/uuid [:room-workflow/web web]))]
    (evaluation/make-world-setup
     {:id :room-workflow/fixtures :version 1
      :basis (cond-> {:bundle (str id) :fixtures digest} web (assoc :web (str web-id)))
      :prepare (fn [{world :room environment :environment}]
                 (ws/ensure-workspace! world)
                 (ws/seed! world (merge fixtures (:fixtures (case-of b environment))))
                 (when-let [script (fake-script-of b environment)]
                   (fake/install-script! world script))
                 (when web
                   (sandbox-io/install-http-fixture!
                    (:ctx world)
                    {:id web-id :transport transport :env {"BRAVE_API_KEY" "frozen-web"}}))
                 (cond-> {:fixtures digest :files (count fixtures)}
                   web (assoc :web (str web-id) :pages (count web))))})))

;; ---------------------------------------------------------------------------
;; Freezing: the web a live run saw, as a stable benchmark
;; ---------------------------------------------------------------------------

(defn- page-text
  "A fetched page as text: scripts, styles and tags removed, whitespace folded."
  [body]
  (-> (str body)
      (str/replace #"(?is)<(script|style|noscript)[^>]*>.*?</\1>" " ")
      (str/replace #"(?s)<[^>]+>" " ")
      (str/replace #"&nbsp;|&#160;" " ") (str/replace "&amp;" "&")
      (str/replace #"\s+" " ") str/trim))

(defn- page-title [body url]
  (or (some-> (re-find #"(?is)<title[^>]*>(.*?)</title>" (str body)) second page-text not-empty)
      url))

(defn frozen-pages
  "The web `fetched` maps (`{url body}`, e.g. from Attempts' evidence) show,
   as frozen pages `{url {:title :body}}`: https pages only, not search
   responses (frozen search runs over the pages), each at most 50,000
   characters of text."
  [fetched]
  (into (sorted-map)
        (for [m fetched [url body] m
              :when (and (re-matches #"https://[^\s?#]+" url)
                         (not (str/starts-with? url frozen-web/search-url)))
              :let [text (page-text body)]
              :when (seq text)]
          [url {:title (page-title body url) :body (subs text 0 (min (count text) 50000))}])))

(defn freeze
  "The files of `b`'s frozen variant: the same bundle with `pages` as its web
   (web.edn) and `:web :frozen`, so every attempt meets the same web. A new
   bundle: its own content id, calibrated and promoted on its own."
  [b files pages]
  (let [blocked (set (get-in b [:definition :blocked-sources]))
        pages (into (sorted-map) (remove (fn [[url _]] (effects/blocked-host? blocked (effects/host-of url)))) pages)]
    (when (empty? pages)
      (throw (ex-info "Nothing to freeze: no fetched pages" {:type ::nothing-to-freeze})))
    (let [definition (-> (:definition b)
                         (assoc :web :frozen)
                         (update :title str " (frozen web)"))]
      (assoc files
             "workflow.edn" (pr-str definition)
             "web.edn" (pr-str pages)))))

(def ^:private max-page-chars
  "A fetched page is kept to this many characters as evidence."
  200000)

(defn- bounded-pages
  "At most 40 pages, each as text (a page's markup can be most of it: the
   words a citation quotes may lie past any cut of the raw HTML), cut to
   `max-page-chars`: the evidence is stored with the Attempt."
  [pages]
  (into {} (map (fn [[u b]] (let [t (page-text b)] [u (subs t 0 (min (count t) max-page-chars))])))
        (take 40 pages)))

(defn- model-judge
  "Ask `model` one judge question: its answer as text (at most 500 characters).
   The call is paid from the grant of the Attempt's observation (the
   experiment's judge line, `evaluation/evaluate`'s `:judge-grant`): it
   reserves from that wallet, and its usage is recorded in the bound charge
   scope (`resource/charge-usage!`). A call the grant does not cover, or one
   made without a grant, is refused before it is sent (`::judge-failed`
   with `:budget-refused? true`)."
  [model]
  (fn [prompt]
    (let [{:keys [text error usage] :as answer}
          (llm-call/cheap-llm-call
           "Answer the question exactly as it asks, briefly." prompt
           {:model model :max-tokens 200})]
      (when (or (not error) (:usage-incomplete? answer))
        (resource/charge-usage! (or (:model answer) model) usage
                                {:settled? (:usage-settled answer)
                                 :priced (:priced answer)
                                 :usage-incomplete? (:usage-incomplete? answer)}))
      (when error
        (throw (ex-info (str "The judge failed: " error)
                        (cond-> {:type ::judge-failed}
                          (:budget-refused? answer) (assoc :budget-refused? true)))))
      (let [t (str/trim (str text))] (subs t 0 (min (count t) 500))))))

(defn- fake-judge
  "`fake/judge`: each request's recorded judgement (`judgements-of`), by its
   criterion id; a criterion without one throws. Each answer is recorded as a
   free call of `fake/judge` with synthetic usage. Admitted again at each
   request: the home that answers must enable fake models too."
  [b judge-model]
  (fn [environment {:keys [id prompt]}]
    (fake/admit! judge-model :judge)
    (let [answer (fake/judgement (judgements-of b environment) id)]
      (resource/charge-usage! fake/judge-model (fake/usage prompt answer))
      (let [t (str/trim answer)] (subs t 0 (min (count t) 500))))))

(defn evaluator
  "The bundle's checker as an Evaluator: it captures the files under the
   bundle's `:capture` directories and runs the checker on them. `tier` is
   `:ad-hoc` unless the bundle was promoted. With a `:judge` in workflow.edn,
   the checker's `judge-requests` are answered by that model once, when the
   Attempt is observed, and kept as evidence (`:judgements {id answer}`, given
   to `check`); `judge-fn` replaces the model (tests). The judge `fake/judge`
   answers from recorded judgements (`judgements-of`), and is refused unless
   fake models are enabled (`dvergr.model.fake/admit!`)."
  [{:keys [definition checker id] :as b} {:keys [params tier judge-fn]}]
  (let [dirs (or (:capture definition) ["/out"])
        params (merge (:params definition) params)
        {judge-model :model max-requests :max-requests :or {max-requests 20}} (:judge definition)
        judge (cond
                judge-fn (fn [_ {:keys [prompt]}] (judge-fn prompt))
                (nil? judge-model) nil
                (fake/fake-model? judge-model) (fake-judge b (fake/admit! judge-model :judge))
                :else (let [ask (model-judge judge-model)] (fn [_ {:keys [prompt]}] (ask prompt))))]
    (evaluation/make-evaluator
     {:id (verifier-id b) :version 1 :tier (or tier (dvergr.catalog.room/tier b))
      :basis (cond-> {:bundle (str id) :checker-policy checker/policy-id} judge-model (assoc :judge judge-model))
      :capture (fn [{world :world/room}]
                 (cond-> {:files (into {} (map #(ws/read-tree world %)) dirs)
                          ;; what the world refused the attempt, by who refused it
                          :denials (:denials (effects/receipt-totals (some-> (effects/world-sink (:ctx world)) deref)))}
                   (:fetched definition)
                   (assoc :fetched (bounded-pages (effects/fetched-pages (effects/world-recording (:ctx world)))))))
      :observe (fn [{:keys [default result environment stopped-by] captured :execution/evidence}]
                 (let [input {:files (:files captured) :fetched (:fetched captured {})
                              :params params :gold (gold-of b environment)}
                       requests (when judge (judge-requests checker input max-requests))]
                   (cond-> (assoc default :run-status (:run/status result) :stopped-by stopped-by
                                  :files (:files captured)
                                  :fetched (:fetched captured {}) :denials (:denials captured {}))
                     requests (assoc :judgements (into {} (map (fn [{:keys [id] :as request}]
                                                                 [id (judge environment request)]))
                                                       requests)
                                     :judge-requests requests))))
      :verify (fn [environment {:keys [run-status stopped-by files fetched judgements denials]}]
                (let [{:keys [checks reward]} (run-checker checker {:files files :fetched fetched
                                                                    :judgements (or judgements {})
                                                                    :params params :gold (gold-of b environment)})]
                  {:checks (cond-> (assoc checks :completed? (= :completed run-status))
                             ;; tried to read the answer where it is published
                             (seq (:blocked-sources definition))
                             (assoc :no-blocked-fetch? (zero? (get denials :blocked 0))))
                   :reward (if (or (= :completed run-status)
                                   ;; stopped by a limit, not by its own
                                   ;; failure: the files it left are its answer
                                   (and stopped-by (:score-on-limit definition)))
                             reward
                             0.0)}))})))

(defn candidate-program
  "The `:sci` program of bundle `b`'s program candidate `name` (workflow.edn
   `:candidates`): its source is the bundle file it names, its models, args
   and timeout the definition's. A caller's `budget-dollars` is over the
   candidate's own, which is over the bundle's `:budget-dollars`. Throws
   `::unknown-candidate` for a name the bundle does not define."
  [b name & [budget-dollars]]
  (candidate-program* (:files b) (:definition b) name budget-dollars))

(defn- check-fake-models!
  "Throw unless `models` (the candidates; none is the default provider's
   model, a real one, unless program candidates stand in for them), the
   models the program candidates `programs` call, and the bundle's judge
   keep fake models with fake ones (`dvergr.model.fake`): the candidates
   are all fake or all real, and `fake/judge`, whose recorded judgements say
   nothing of a real model's work, judges only fake candidates. A program
   that calls no model is real work. So a fake score never shares a
   Scorecard, or a judge, with a real one."
  [b models & [programs]]
  (let [models (concat (cond (seq models) models (seq programs) [] :else [nil])
                       (mapcat #(or (seq (sort (:models %))) [nil]) programs))
        fakes (set (map fake/fake-model? models))
        models (remove nil? models)]
    (when (< 1 (count fakes))
      (throw (ex-info (str "Fake and real models in one run (" (str/join ", " models) "): a fake score "
                           "must not share a Scorecard with a real one; run them separately")
                      {:type ::mixed-fake-models :models (vec models)})))
    (when (and (fake/fake-model? (get-in b [:definition :judge :model])) (contains? fakes false))
      (throw (ex-info (str "The judge " (get-in b [:definition :judge :model]) " answers from recorded "
                           "judgements and judges only fake candidates; give the bundle a real judge "
                           "for " (cond (seq models) (str/join ", " models)
                                        (seq programs) "a program candidate that calls no model"
                                        :else "the default model"))
                      {:type ::fake-judge-real-candidates :models (vec models)})))))

(defn plan
  "Options for workflow/start on a user's room, including the bundle's review
   spec. `:models` are the candidates' (`check-fake-models!`)."
  [b opts]
  (check-fake-models! b (:models opts))
  {:task (task b (:params opts))
   :profile (get-in b [:definition :profile] "developer")
   :review (get-in b [:definition :review])
   :workflow/writes (get-in b [:definition :workflow/writes])
   :timeout-ms (or (:timeout-ms opts) (get-in b [:definition :timeout-ms]))
   :max-model-steps (or (:max-model-steps opts) (get-in b [:definition :max-model-steps]))
   :budget-dollars (or (:budget-dollars opts) (get-in b [:definition :budget-dollars]))
   :evaluator (evaluator b opts)
   :environment-id (keyword "room-workflow" (:name b))})

(defn environment
  "The EnvironmentDef of `b` (of one of its cases, `case-id`, when it has
   cases)."
  [{:keys [definition name] :as b} setup ev {:keys [timeout-ms params]} & [case-id]]
  (let [ref (evaluation/evaluator-ref ev)]
    (environment/make-environment
     {:id (keyword "room-workflow" name)
      :task (task b params)
      ;; the basis names the bundle: a changed checker is a different verifier
      :verifier {:id (:verifier/id ref) :version (:verifier/version ref) :basis (:verifier/basis ref)}
      :limits (cond-> {:timeout-ms (or timeout-ms (:timeout-ms definition) (* 10 60 1000))
                       :cancel-timeout-ms 30000 :on-limit :verdict}
                (:outputs definition) (assoc :required-outputs (:outputs definition)))
      :world (let [fx (cond-> {}
                         ;; the checker is given what the attempt fetched: record it
                        (:fetched definition) (assoc :record true)
                        (seq (:blocked-sources definition)) (assoc :deny-hosts (set (:blocked-sources definition)))
                        (:allowed-sources definition) (assoc :allow-hosts (set (:allowed-sources definition))))]
               (cond-> {:isolation :ctx :settlement :discard
                        :setup (evaluation/world-setup-ref setup)}
                 (seq fx) (assoc :effects fx)))
      :metadata (cond-> {:bundle (str (:id b))} case-id (assoc :case case-id))})))

(defn experiment-plan
  "What `dvergr.agent.experiment.runner` needs to benchmark `b` on `models`
   and on its program candidates `candidates` (names of workflow.edn's
   `:candidates`, `candidate-program`): each is a `:sci` AgentDef
   `:candidate/<name>` in the same team, called with the task. The models a
   program candidate calls are admitted as the model candidates are
   (`dvergr.agent.workflow/admit-model!`) and are among the plan's `:models`.
   Without `models`, candidates run alone: no default model joins them."
  [b {:keys [models candidates budget-dollars timeout-ms max-model-steps prompt params tier judge-fn cases] :as opts}]
  (let [setup (world-setup b)
        ;; `:cases`: a number, that many of a dataset's cases (the same
        ;; ones every time), or the case ids
        case-ids (let [all (vec (keys (:cases b)))]
                   (cond
                     (nil? cases) all
                     (number? cases) (let [l (java.util.ArrayList. ^java.util.Collection all)]
                                       (java.util.Collections/shuffle l (java.util.Random. 20261001))
                                       (vec (sort (take cases l))))
                     :else (vec (filter (set cases) all))))
        programs (mapv (fn [name] [name (candidate-program b name budget-dollars)]) (distinct candidates))
        _ (check-fake-models! b models (map second programs))
        ev (evaluator b {:params params :tier tier :judge-fn judge-fn})
        ;; program candidates stand in for the default model when no model
        ;; is named
        {:keys [team ids]} (if (and (empty? models) (seq programs))
                             {:team (roster/make-roster {:id :workflow/candidates}) :ids []}
                             (workflow/candidates {:models models
                                                   :profile (or (get-in b [:definition :profile]) "developer")
                                                   ;; the caller's over the bundle's, as :max-model-steps
                                                   :budget-dollars (or budget-dollars
                                                                       (get-in b [:definition :budget-dollars]))
                                                   :prompt prompt
                                                   ;; the caller's over the bundle's, as :timeout-ms
                                                   :max-model-steps (or max-model-steps
                                                                        (get-in b [:definition :max-model-steps]))}))
        ;; the models the programs call, admitted as a model candidate is
        granted (into [] (comp (mapcat (comp sort :models second)) (distinct)
                               (map #(workflow/admit-model! {} %)))
                      programs)
        team (reduce (fn [team [name program]]
                       (roster/make-agent team {:id (keyword "candidate" name)
                                                :tools #{} :sandbox #{}
                                                :program program}))
                     team programs)]
    {:benchmark :room-workflow
     :capabilities {:world-setup setup :evaluator ev}
     ;; a dataset bundle: one environment per case
     :environments (if (seq (:cases b))
                     (mapv #(environment b setup ev opts %) case-ids)
                     [(environment b setup ev opts)])
     :team team
     :models (into (mapv #(:agent/model-policy (roster/agent team %)) ids) granted)
     ;; the model calls the evaluator makes for one cell, for the
     ;; experiment's funding (`dvergr.agent.experiment.funding/plan`)
     :judge (when-let [{:keys [model max-requests]} (get-in b [:definition :judge])]
              {:model model :requests (or max-requests 20) :max-output-tokens 200})
     :dataset {:id (keyword "room-workflow" (:name b))
               :metadata (cond-> {:bundle (str (:id b))}
                           (seq (:cases b)) (assoc :cases case-ids))}}))

(defn experiment!
  "Benchmark bundle `b` (made by `bundle` or `read-dir`) in the dvergr home
   `:home` the way an MCP client does: the bundle into the room <name> of
   that home and `catalog_benchmark` into it (`dvergr.catalog.room-run/
   benchmark!`, the `room-run` shell's path). Running again on the same home
   resumes. A Claude Code CLI candidate works in the attempt's world through
   the home's daemon's MCP tools."
  [b opts]
  ((load/resolve! 'dvergr.catalog.room-run/benchmark!) b opts))

;; ---------------------------------------------------------------------------
;; Export and import: a bundle travels as its files and a manifest
;; ---------------------------------------------------------------------------

(def manifest-format "dvergr-workflow/1")

(defn- dvergr-version []
  (or (some-> (io/resource "META-INF/maven/org.replikativ/dvergr/pom.properties")
              slurp
              (->> (re-find #"(?m)^version=(.+)$"))
              second)
      "dev"))

(defn export
  "Bundle `name` of `room` as `{:manifest :files}`: the files by path relative
   to the bundle, and a manifest naming its content id, the dvergr version it
   was exported from and its calibration there. Trust does not travel: a
   receiving host promotes the bundle itself."
  [room name]
  (let [files (bundle-files room name)
        b (bundle name files)
        c (when (:calibration b) (calibrate b))]
    {:manifest {:format manifest-format
                :name name
                :bundle (str (:id b))
                :title (get-in b [:definition :title])
                :dvergr-version (dvergr-version)
                :exported-at (java.util.Date.)
                :calibration (if c (select-keys c [:ok? :problems]) {:ok? false :problems ["no calibration.edn"]})}
     :files (into (sorted-map) files)}))

(defn verify-export
  "The bundle an export describes, or throws: the files must be well formed and
   be exactly the bundle its manifest names."
  [{:keys [manifest files]}]
  (when-not (= manifest-format (:format manifest))
    (throw (ex-info (str "Not a workflow export (format " (pr-str (:format manifest)) ")")
                    {:type ::invalid-export})))
  (let [b (bundle (:name manifest) files)]
    (when-not (= (:bundle manifest) (str (:id b)))
      (throw (ex-info "The files are not the bundle the manifest names: changed after export"
                      {:type ::export-mismatch :manifest (:bundle manifest) :files (str (:id b))})))
    b))

(defn import!
  "Install an export in `room` as `workflows/<as>/` (default its own name),
   committed. Returns the bundle."
  [room {:keys [manifest files] :as export} & [as]]
  (let [b (verify-export export)
        name (or as (:name manifest))]
    (when-not (re-matches #"[a-z0-9][a-z0-9-]*" (str name))
      (throw (ex-info (str "A workflow name is lowercase letters, digits and dashes: " name)
                      {:type ::invalid-name :name name})))
    (ws/ensure-workspace! room)
    (ws/seed! room (into {} (map (fn [[p t]] [(str "/workflows/" name "/" p) t])) files))
    (assoc b :name name)))

(defn read-dir
  "A bundle from a local directory (an unpacked export, or one being written)."
  [dir]
  (let [root (.getCanonicalFile (io/file dir))
        base (str (.getPath root) "/")
        files (into {} (for [f (file-seq root) :when (.isFile f)]
                         [(subs (.getPath (.getCanonicalFile f)) (count base)) (slurp f)]))]
    (bundle (.getName root) files)))
