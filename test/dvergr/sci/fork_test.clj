(ns dvergr.sci.fork-test
  "Copies of values that are only memory are independent of the original."
  (:require [clojure.test :refer [deftest is]]
            [dvergr.sci.fork :as fork])
  (:import [java.io StringReader StringWriter]
           [java.util Date Random]))

(deftest copies-go-their-own-way
  (let [w (doto (StringWriter.) (.write "a"))
        copy ^StringWriter (fork/fork-value w)]
    (.write copy "b")
    (is (= ["a" "ab"] [(str w) (str copy)])))
  (let [d (Date. 0)
        copy ^Date (fork/fork-value d)]
    (.setTime copy 5)
    (is (= [0 5] [(.getTime d) (.getTime copy)])))
  (let [r (doto (Random. 7) (.nextInt))
        copy ^Random (fork/fork-value r)
        draws (fn [^Random r] (vec (repeatedly 3 #(.nextInt r))))]
    (is (= (draws copy) (draws r)))))

(deftest open-resources-are-refused
  (is (thrown? clojure.lang.ExceptionInfo (fork/fork-value (StringReader. "a")))))
