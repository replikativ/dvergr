(ns dvergr.model.registry-load-test
  (:require [clojure.test :refer [deftest is]]
            [dvergr.model.registry :as registry]))

(deftest a-model-from-models-edn-is-found-without-loading-it-first
  ;; a benchmark naming a Fireworks model looked it up before anything loaded
  ;; models.edn, and failed with "Model not found in registry"
  (with-redefs [registry/registry (atom registry/default-models)]
    (is (false? (registry/models-loaded?)))
    (is (= :fireworks (:provider (registry/get-model! "accounts/fireworks/models/glm-5p3-flash"))))
    (is (true? (registry/models-loaded?)))))

(deftest the-loaded-mark-travels-with-the-models
  ;; CI flake: the first load in the JVM ran inside a test's copy of the
  ;; still cold registry (dvergr.test-model's scripted-model fixture). The
  ;; loaded flag, kept apart from the models, then marked the real registry
  ;; loaded without them, and every later lookup of a models.edn model failed.
  (let [kimi "accounts/fireworks/models/kimi-k3"]
    (with-redefs [registry/registry (atom registry/default-models)]
      (let [copy (atom @registry/registry)]
        (with-redefs [registry/registry copy]
          (registry/ensure-models-loaded!)
          (is (true? (registry/models-loaded?))))
        (is (some? (get @copy kimi)) "the copy took the load")
        (is (false? (registry/models-loaded?)) "the outer registry is still cold")
        (is (nil? (get @registry/registry kimi)))
        (is (= :fireworks (:provider (registry/get-model! kimi)))
            "and loads models.edn when asked for one of its models")))))
