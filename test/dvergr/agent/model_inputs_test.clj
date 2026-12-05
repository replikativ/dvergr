(ns dvergr.agent.model-inputs-test
  "What of a model's registry entry a Run's inputs take (`program/model-inputs`,
   part of `inputs-id`): an allowlist of the fields that shape its requests.
   The built-in models' inputs ids are what they were under the old denylist,
   so no resumed experiment re-runs a cell for it."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [dvergr.agent.program :as program]
            [dvergr.model.registry :as registry]
            [hasch.core]))

(defn- denylist-model-inputs
  "`model-inputs` as it was before the allowlist: the registry entry less its
   id, name, prices and list-price model. The built-in inputs ids were
   computed with it."
  [{:keys [provider model]}]
  (registry/ensure-models-loaded!)
  (let [id (when model (registry/resolve-alias model))
        definition (when id (registry/get-model id))]
    (merge (dissoc definition :id :name :pricing :list-price-of)
           {:provider (or provider (:provider definition))
            :model id})))

(defn- built-in-ids
  "Every model Dvergr ships (`registry/default-models`, resources/models.edn),
   each also at every reasoning effort it accepts (`model@effort`), and every
   built-in alias."
  []
  (registry/ensure-models-loaded!)
  (let [shipped (concat (keys registry/default-models)
                        (keys (:models (edn/read-string (slurp (io/resource "models.edn"))))))
        resource-aliases (keys (:aliases (edn/read-string (slurp (io/resource "models.edn")))))]
    (distinct
     (concat (for [id shipped
                   :let [m (registry/get-model id)]
                   :when (and m (not (:retired m)))
                   candidate (cons id (map #(str id "@" %) (:reasoning-efforts m)))]
               candidate)
             ;; a retired id resolves to its successor
             (filter #(:retired (registry/get-model %)) shipped)
             (keys @registry/aliases)
             resource-aliases))))

(deftest built-in-models-keep-their-inputs
  (let [model-inputs @#'program/model-inputs
        ids (built-in-ids)]
    (is (< 40 (count ids)) "the built-in models, their efforts and aliases")
    (doseq [id ids
            spec [{:model id} {:model id :provider :fireworks}]]
      (is (= (denylist-model-inputs spec) (model-inputs spec)) (pr-str spec))
      (is (= (hasch.core/uuid [:dvergr/run-inputs {:model (denylist-model-inputs spec)}])
             (hasch.core/uuid [:dvergr/run-inputs {:model (model-inputs spec)}]))
          (pr-str spec)))
    (testing "a model with no entry resolves to its id and provider alone"
      (is (= {:provider :test :model "no-such-model"}
             (model-inputs {:provider :test :model "no-such-model"})
             (denylist-model-inputs {:provider :test :model "no-such-model"}))))))

(deftest only-request-shaping-fields-reach-the-inputs
  (let [model-inputs @#'program/model-inputs
        entry {:id "model-inputs-test/extra"
               :name "Extra"
               :provider :fireworks
               :api-type :openai-chat
               :capabilities #{:tools}
               :context 1000
               :max-output 100
               :quirks {:default-temperature 0.6}
               :pricing {:input 1.0 :output 1.0}
               :api-token "sk-must-not-leak"
               :base-url "https://example.invalid/v1"
               :notes "anything else a host adds"}]
    (registry/register-model! entry)
    (try
      (is (= {:provider :fireworks :model "model-inputs-test/extra" :api-type :openai-chat
              :capabilities #{:tools} :context 1000 :max-output 100
              :quirks {:default-temperature 0.6}}
             (model-inputs {:model "model-inputs-test/extra"})))
      (finally (registry/unregister-model! "model-inputs-test/extra")))))
