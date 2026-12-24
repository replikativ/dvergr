(ns dvergr.sci.fork
  "What a fork of an agent's interpreter does with host values its Vars and
   atoms hold.

   SCI refuses to fork an interpreter that holds a value it cannot copy safely:
   an open file, an iterator, a transient. Agents also leave values around that
   are only memory, like the `StringWriter` of a test report or a date.
   `fork-value` copies those.

   A session that a finished Run leaves behind must not be refused at all, for
   then the Run would lose its files over a leftover of its REPL. `closing`
   lets what cannot be copied end with the Run."
  (:require [sci.core :as sci]
            [sci.fork :as fork])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream ObjectInputStream ObjectOutputStream StringWriter]
           [java.util Date Random]))

(defn- copy-random
  "A generator that continues as `r` would."
  [^Random r]
  (let [out (ByteArrayOutputStream.)]
    (doto (ObjectOutputStream. out) (.writeObject r) (.flush))
    (.readObject (ObjectInputStream. (ByteArrayInputStream. (.toByteArray out))))))

(defn fork-value
  "The `:fork-fn` of agent interpreters: a copy of a value that is only memory,
   else what SCI does."
  [value]
  (condp identical? (class value)
    StringWriter (doto (StringWriter.) (.write (str value)))
    Date (.clone ^Date value)
    Random (copy-random value)
    ((fork/value-forker nil) value)))

(deftype Ended [kind]
  Object
  (toString [_] (str "#<" kind " that ended with the Run that made it>")))

(defmethod print-method Ended [value ^java.io.Writer w] (.write w (str value)))

(defn- closing [value]
  (try (fork-value value)
       (catch clojure.lang.ExceptionInfo e
         (case (:type (ex-data e))
           (::fork/affine-resource ::fork/unmanaged-mutable-value)
           (->Ended (.getSimpleName (class value)))
           (throw e)))))

(defn leave
  "A fork of `interpreter` for whoever continues it after its Run is over. A
   value that cannot be copied is an `Ended` there."
  [interpreter]
  (assoc (sci/fork interpreter {:fork-fn closing}) :fork-fn (:fork-fn interpreter)))
