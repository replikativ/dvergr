(ns dvergr.substrate.log-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.substrate.log :as log]
            [replikativ.logging :as rlog]
            [taoensso.trove :as trove])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (java.util.logging Level LogRecord)))

(deftest java-util-logging-reaches-trove
  ;; `to-file!` removes JUL's console handlers; its records (Lucene's) must
  ;; still reach the log file, through Trove
  (let [h (#'log/jul-handler)
        publish (fn [r] (:logs (log/with-logs (.publish h r))))
        [signal] (publish (doto (LogRecord. Level/WARNING "disk {0} is slow")
                            (.setParameters (object-array ["/x"]))
                            (.setLoggerName "org.apache.lucene")))]
    (is (= :warn (:level signal)))
    (is (= "disk /x is slow" (:msg signal)))
    (is (= {:logger "org.apache.lucene"} (:data signal)))
    (is (empty? (publish (LogRecord. Level/FINE "noise"))) "below INFO is dropped")
    (let [e (ex-info "index corrupt" {})
          [signal] (publish (doto (LogRecord. Level/SEVERE "merge failed") (.setThrown e)))]
      (is (= :error (:level signal)))
      (is (identical? e (:error signal)) "the exception comes along"))))

(defn- temp-dir []
  (.toFile (Files/createTempDirectory "dvergr-log" (make-array FileAttribute 0))))

(deftest file-backend
  (let [dir (temp-dir)
        path (io/file dir "sub" "dvergr.log")
        log-fn (log/file-log-fn path {:max-bytes 300 :parts 2})]
    (binding [trove/*log-fn* log-fn]
      (rlog/debug ::dropped "below the minimum level")
      (rlog/info ::started "Started" {:port 1})
      (rlog/error ::failed "Failed" {:error (ex-info "boom" {:cause :disk})}))
    (testing "records at or above :info, with data and stack trace"
      (let [text (slurp path)]
        (is (not (str/includes? text "below the minimum level")))
        (is (re-find #"INFO dvergr\.substrate\.log-test:\d+ :dvergr\.substrate\.log-test/started Started\n  data: \{:port 1\}" text))
        (is (str/includes? text "ERROR"))
        (is (str/includes? text "clojure.lang.ExceptionInfo: boom {:cause :disk}"))))
    (testing "rotates past :max-bytes, keeping :parts old files"
      (binding [trove/*log-fn* log-fn]
        (dotimes [i 40] (rlog/warn ::filler (str "line " i))))
      (is (.exists (io/file (str path ".1"))))
      (is (.exists (io/file (str path ".2"))))
      (is (not (.exists (io/file (str path ".3")))))
      (is (str/includes? (slurp path) "line 39")))))

(deftest capture-traps-errors
  (let [{:keys [value error logs]} (log/with-logs (rlog/warn ::w "w") (throw (ex-info "x" {})))]
    (is (nil? value))
    (is (= "x" (ex-message error)))
    (is (= [::w] (map :id logs)))))

(deftest background-writer
  (testing "records reach the file from the background thread, in order"
    (let [path (io/file (temp-dir) "bg.log")]
      (binding [trove/*log-fn* (log/file-log-fn path {:background? true})]
        (dotimes [i 3] (rlog/info ::bg (str "record " i))))
      (#'log/stop-background!)
      (is (= ["record 0" "record 1" "record 2"] (re-seq #"record \d" (slurp path))))))
  (testing "a full buffer drops records and says how many"
    (let [entered (promise)
          release (promise)
          written (atom [])
          log-fn (#'log/background-log-fn
                  (fn [r]
                    (deliver entered true)
                    @release
                    (swap! written conj (or (:msg r) (str (:id r)))))
                  {:buffer 1})]
      (binding [trove/*log-fn* log-fn]
        (rlog/info ::a "first")
        @entered
        (rlog/info ::b "second")
        (rlog/info ::c "third"))
      (deliver release true)
      (#'log/stop-background!)
      (is (= ["first" "1 log record(s) dropped: the writer fell behind" "second"] @written)))))
