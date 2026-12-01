(ns dvergr.model.startup-test
  "Model clients do not initialize a database merely by loading provider code."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]])
  (:import [java.lang.reflect InvocationTargetException]
           [java.net URL URLClassLoader]))

(defn- cold-load-models []
  (let [urls (->> (str/split (System/getProperty "java.class.path")
                             (re-pattern (java.util.regex.Pattern/quote java.io.File/pathSeparator)))
                  (map #(.toURL (.toURI (.getAbsoluteFile (io/file %)))))
                  (into-array URL))
        thread (Thread/currentThread)
        original (.getContextClassLoader thread)]
    ;; The suite has already loaded product namespaces. Loading Clojure itself
    ;; in this child loader gives the probe a fresh namespace registry.
    (with-open [loader (URLClassLoader. urls (ClassLoader/getPlatformClassLoader))]
      (try
        (.setContextClassLoader thread loader)
        (let [api (Class/forName "clojure.java.api.Clojure" true loader)
              var-method (.getMethod api "var" (into-array Class [Object Object]))
              load-string (.invoke var-method nil (object-array ["clojure.core" "load-string"]))
              invoke (.getMethod (class load-string) "invoke" (into-array Class [Object]))]
          (.invoke invoke load-string
                   (object-array
                    ["(try
                       (require 'dvergr.model.gateway 'dvergr.model.chat 'dvergr.model.providers)
                       (doseq [n '[datahike.api kontor.resource dvergr.resource.datahike
                                   dvergr.agent.attempt.governance dvergr.chat.tool-schema.datahike
                                   sci.core org.replikativ.spindel.sci org.replikativ.spindel.yggdrasil]]
                         (assert (nil? (find-ns n)) (str \"Unexpected model dependency: \" n)))
                       \"model-clients-ready\"
                       (finally (shutdown-agents)))"])))
        (catch InvocationTargetException error
          (throw (.getCause error)))
        (finally (.setContextClassLoader thread original))))))

(deftest model-clients-load-without-database-or-agent-runtime
  (let [probe (future (cold-load-models))]
    (try
      (is (= "model-clients-ready" (deref probe 60000 ::timeout))
          "Model loading completes within its bound without constructing a provider")
      (finally (future-cancel probe)))))
