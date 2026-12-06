(ns dvergr.model.fake
  "Deterministic fake models, so a workflow bundle runs end to end at no cost
   and the same way every time (CI, harness tests). Two registry models of the
   provider `:fake`, both priced 0 and marked `:fake? true`:

   - `fake/replay`, a candidate: plays the script installed in the room it
     works in (`install-script!`; a room workflow installs its case's
     `cases/<id>/fake.edn`, else the bundle's `fake.edn`). A script is a
     vector of assistant turns, each text and tool calls with exact inputs;
     the turn played is the one whose predecessors' tool calls are the ones
     the conversation holds results of. A conversation the script does not
     fit fails the turn as `{:kind :fake-script}`, never a hang.
   - `fake/judge`, a bundle's `:judge`: answers each judge request by its
     criterion id from recorded judgements (`judgement`); a criterion
     without one is an error, not a pass.

   Neither runs unless enabled (`enabled?`): `:fake-models? true` in the
   process config (`dvergr.substrate.config`), or in the home
   (`dvergr.system.home/enable-fake-models!`). Admission (`admit!`) refuses
   them otherwise, and each in the other's role. The model id is part of an
   experiment's identity, a bundle runs fakes only with fakes
   (`dvergr.catalog.room`), so a fake score never mixes with a real one, and
   reports say when fakes ran.

   A model client: it loads neither the engine nor a database
   (`dvergr.model.startup-test`); a script lives with the host Room record."
  (:require [clojure.string :as str]
            [dvergr.model.provider :as p]
            [dvergr.model.registry :as registry]
            [dvergr.room.registry :as rreg]
            [dvergr.substrate.config :as cfg]
            [dvergr.system.home :as home]
            [malli.core :as m]
            [malli.error :as me]))

(def replay-model "The scripted candidate." "fake/replay")
(def judge-model "The judge answering from recorded judgements." "fake/judge")

(defn fake-model?
  "Is `model-id` (or the model an alias names) a fake model?"
  [model-id]
  (boolean (some-> model-id registry/resolve-alias registry/get-model :fake?)))

;; ---------------------------------------------------------------------------
;; Enabling and admission
;; ---------------------------------------------------------------------------

(defn enabled?
  "Do the process config or the current home enable the fake models?"
  []
  (or (true? (:fake-models? (cfg/config)))
      (true? (:home/fake-models? (home/settings)))))

(defn admit!
  "Refuse `model-id` when it is a fake model and fakes are not enabled, or
   when it is not the fake of `role`: `:candidate` (a chat model, also a
   reviewer) is `fake/replay`, `:judge` is `fake/judge`. Returns `model-id`."
  [model-id role]
  (when (fake-model? model-id)
    (when-not (enabled?)
      (throw (ex-info (str "Model " model-id " is a fake model and fake models are not enabled here: set "
                           ":fake-models? true in the config, or enable them on the home "
                           "(dvergr.system.home/enable-fake-models!, room-run --fake-models)")
                      {:type ::not-enabled :model model-id})))
    (let [fake (registry/resolve-alias model-id)
          wanted (case role :candidate replay-model :judge judge-model)]
      (when (not= wanted fake)
        (throw (ex-info (str "Model " model-id " is the fake " fake ", which cannot be a " (name role)
                             "; the fake " (name role) " is " wanted)
                        {:type ::wrong-role :model model-id :role role})))))
  model-id)

;; ---------------------------------------------------------------------------
;; Scripts and judgements
;; ---------------------------------------------------------------------------

(def ToolCall
  [:map {:closed true} [:name :string] [:input [:map-of :keyword :any]]])

(def Turn
  "One assistant turn: text, tool calls, or both; `:usage` overrides the
   synthetic token counts."
  [:and
   [:map {:closed true}
    [:text {:optional true} :string]
    [:tool-calls {:optional true} [:vector ToolCall]]
    [:usage {:optional true} [:map {:closed true} [:input-tokens nat-int?] [:output-tokens nat-int?]]]]
   [:fn {:error/message "a turn needs :text or :tool-calls"}
    (fn [{:keys [text tool-calls]}] (or (not (str/blank? text)) (seq tool-calls)))]])

(def Script
  "`fake.edn`: `{:turns [turn …]}`."
  [:map {:closed true} [:turns [:vector {:min 1} Turn]]])

(def Judgements
  "`judgements.edn` (and calibration.edn's `:judgements`): criterion id → answer."
  [:map-of :string :string])

(defn problems
  "Why `value` read from `file` is not a `schema` (Script or Judgements), as
   strings; empty when it is."
  [file schema value]
  (if (m/validate schema value)
    []
    [(str file ": " (pr-str (me/humanize (m/explain schema value))))]))

(defn install-script!
  "Install `script` in `room` (a host Room record, kept in its `:meta`):
   `fake/replay` working in that room plays it. An Attempt's world setup
   installs it in the room the Run works in. It is that room's own: a fork of
   the room copies its `:meta`, and the fork (another id) has no script."
  [room script]
  (when-let [ps (seq (problems "fake script" Script script))]
    (throw (ex-info (first ps) {:type ::invalid-script})))
  (swap! (:meta room) assoc ::script {:room (:id room) :script script}))

(defn judgement
  "The recorded answer of criterion `id` in `judgements`, or throws."
  [judgements id]
  (or (get judgements id)
      (throw (ex-info (str "fake/judge has no judgement for criterion " (pr-str id)
                           " (cases/<id>/judgements.edn or calibration.edn :judgements)")
                      {:type ::missing-judgement :criterion id}))))

(defn usage
  "Synthetic, deterministic token counts: a quarter of the characters, at
   least 1."
  [in out]
  {:input-tokens (max 1 (quot (count (str in)) 4))
   :output-tokens (max 1 (quot (count (str out)) 4))})

;; ---------------------------------------------------------------------------
;; The replay provider
;; ---------------------------------------------------------------------------

(defn diagnostic
  "What a fake model says when it cannot answer, `reason` with its checked
   `fields`: fixed text and counts, and the call ids the script itself
   generates (`call-id`), never what the conversation or a script names (a
   room, a tool, another call's id). A Run retains it as the failure's
   cause (`dvergr.chat.outcome/harness-causes` matches each)."
  [reason {:keys [turns turn results expected answered tools]}]
  (case reason
    :exhausted (str "the script has " (long turns) " turns; the model was asked for turn "
                    (inc (long turn)) " (" (long results) " tool results seen)")
    :result-count (str "turn " (inc (long turn)) " expects " (count expected)
                       " tool results before it; the conversation has " (long results))
    :other-results (str "turn " (inc (long turn)) " expects the results of the calls "
                        (pr-str (vec expected)) "; the conversation answered "
                        (count answered) " others")
    :not-offered (str "turn " (inc (long turn)) " calls " (count tools) " tools that are not offered")
    :no-script "no script is installed in the room (a bundle ships it as cases/<id>/fake.edn or fake.edn)"
    :no-room "no work room to read the script from"
    :not-enabled "fake models are not enabled here"
    :judge-not-chat "fake/judge answers a bundle's judge requests, not chat"))

(defn- script-failure
  "A turn the script cannot answer: the turn fails as `{:kind :fake-script}`
   (`dvergr.chat.agent/failure` in the ex-data), its cause the `diagnostic`
   of `reason` and `fields`; `data`, what was observed, stays in the
   ex-data for the log."
  [reason fields data]
  (let [cause (diagnostic reason fields)]
    (ex-info (str "Fake script: " cause)
             (assoc data :type ::script-mismatch :reason reason
                    :dvergr.chat.agent/failure {:kind :fake-script :cause cause}))))

(defn- room-script*
  "The script installed in `room` (`install-script!`) for it, or throws."
  [room]
  (or (let [{owner :room script :script} (get @(:meta room) ::script)]
        (when (= owner (:id room)) script))
      (throw (script-failure :no-script {} {:room (:id room)}))))

(defn- room-script [room-id]
  (let [room (when room-id (or (rreg/lookup (keyword room-id)) (rreg/lookup (str room-id))))]
    (when-not room
      (throw (script-failure :no-room {} {:room room-id})))
    (room-script* room)))

(defn- call-id
  "The id of tool call `j` of turn `i`."
  [i j]
  (str "fake-" i "-" j))

(defn- called-ids
  "The ids of the tool calls of the first `n` turns of `turns`."
  [turns n]
  (vec (for [[i turn] (map-indexed vector (take n turns))
             j (range (count (:tool-calls turn)))]
         (call-id i j))))

(defn replay
  "The response `script` gives for `messages` (`format-messages` output):
   turn i, i the assistant turns already played, when the conversation holds
   the results of exactly the tool calls of turns 0..i-1 (by id). Tool calls
   must name a tool in `tools` (the definitions offered)."
  [script messages tools]
  (let [turns (:turns script)
        played (count (filter #(= :assistant (:role %)) messages))
        answered (vec (keep #(when (= :tool-result (:role %)) (:tool-use-id %)) messages))
        results (count (filter #(= :tool-result (:role %)) messages))
        offered (set (map :name tools))]
    (when (>= played (count turns))
      (throw (script-failure :exhausted {:turns (count turns) :turn played :results results}
                             {:turn played :tool-results results})))
    (let [expected (called-ids turns played)
          {:keys [text tool-calls] :as turn} (nth turns played)]
      (when (not= (count expected) results)
        (throw (script-failure :result-count {:turn played :expected expected :results results}
                               {:turn played :tool-results results :expected (count expected)})))
      (when (not= (sort expected) (sort answered))
        (throw (script-failure :other-results {:turn played :expected expected :answered answered}
                               {:turn played :answered answered :expected expected})))
      (when-let [missing (seq (remove offered (map :name tool-calls)))]
        (throw (script-failure :not-offered {:turn played :tools missing}
                               {:turn played :tools (vec missing) :offered (vec (sort offered))})))
      {:content (or text "")
       :tool-calls (when (seq tool-calls)
                     (vec (map-indexed (fn [j {:keys [name input]}]
                                         {:id (call-id played j) :name name :input input})
                                       tool-calls)))
       :usage (or (:usage turn)
                  (usage (str/join (map :content messages)) (pr-str (select-keys turn [:text :tool-calls]))))
       :usage-final? true
       :stop-reason (if (seq tool-calls) :tool-use :end-turn)})))

(defn- role-of [m]
  (let [r (or (:message/role m) (:role m))] (if (string? r) (keyword r) r)))

(defrecord FakeProvider []
  p/LLMProvider
  (provider-id [_] :fake)
  (api-type [_] :fake)
  (build-request [_ _ _]
    (throw (ex-info "The fake provider makes no HTTP requests" {:type ::no-http})))
  (create-accumulator [_ _] {})
  (accumulate-event [_ state _ _ _] state)
  (extract-response [_ state] state)

  p/MessageFormatter
  (format-messages [_ messages _]
    (mapv (fn [m] (cond-> {:role (role-of m)
                           :content (str (or (:message/content m) (:content m)))}
                    (:message/tool-use-id m) (assoc :tool-use-id (:message/tool-use-id m))))
          messages))

  p/DirectChat
  (direct-chat [_ messages opts]
    (when-not (enabled?)
      (throw (script-failure :not-enabled {} {})))
    (if (fake-model? (:model opts))
      (if (= judge-model (:model opts))
        (throw (script-failure :judge-not-chat {} {}))
        (let [script (room-script (:room-id opts))]
          ;; the script stands for the transport: a Run acknowledges the
          ;; candidate's entry here (`p/before-dispatch!`), as at an HTTP send
          (p/before-dispatch!)
          (replay script messages (:tools opts))))
      (throw (ex-info "Not a fake model" {:type ::not-fake :model (:model opts)})))))

(def provider "The `:fake` provider instance." (->FakeProvider))
