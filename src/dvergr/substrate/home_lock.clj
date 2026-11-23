(ns dvergr.substrate.home-lock
  "One writer per home (design v4, decision 1): an exclusive lock on
   `<home>/dvergr.lock`, held by the process that writes the home's stores.

   The first writable open of one of the home's stores takes it
   (`hold!`), as does `dvergr.system.home/claim!` at daemon start; another
   process holding it refuses the open, naming its pid. The lock is held for
   the process, until `release!` (daemon stop, lite client stop), so a
   same-process restart can take it again. Opening a store read-only does not
   take it."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [dvergr.substrate.paths :as paths])
  (:import [java.nio ByteBuffer]
           [java.nio.channels FileChannel OverlappingFileLockException]
           [java.nio.charset StandardCharsets]
           [java.nio.file OpenOption StandardOpenOption]))

(defonce ^:private held (atom {}))   ; canonical home -> {:channel :lock}
(def ^:private guard (Object.))

(defn- here [] (.getCanonicalPath (io/file (paths/home))))

(defn lock-file ^java.io.File [home] (io/file home "dvergr.lock"))

(defn held?
  "Does this process hold the current home's lock?"
  []
  (contains? @held (here)))

(defn hold!
  "Take the current home's exclusive lock for this process, unless it holds
   it already. Throws `::home-locked`, naming the holder's pid, when another
   process (or another channel of this one) holds it. Returns the home."
  []
  (let [home (here)]
    (locking guard
      (if (contains? @held home)
        home
        (let [f (lock-file home)
              ch (FileChannel/open (.toPath f)
                                   (into-array OpenOption [StandardOpenOption/CREATE
                                                           StandardOpenOption/READ
                                                           StandardOpenOption/WRITE]))
              lk (try (.tryLock ch) (catch OverlappingFileLockException _ nil))]
          (if lk
            (do (.truncate ch 0)
                (.write ch (ByteBuffer/wrap (.getBytes (str (.pid (java.lang.ProcessHandle/current)))
                                                       StandardCharsets/UTF_8))
                        0)
                (.force ch false)
                (swap! held assoc home {:channel ch :lock lk})
                home)
            (let [holder (try (str/trim (slurp f)) (catch Exception _ "unknown"))]
              (.close ch)
              (throw (ex-info (str "The home " home " is in use by process " holder
                                   ": one process writes a home's stores")
                              {:type ::home-locked :home home :pid holder})))))))))

(defn release!
  "Release this process's lock on the current home (idempotent)."
  []
  (let [home (here)]
    (locking guard
      (when-let [{:keys [^FileChannel channel lock]} (get @held home)]
        (try (.release ^java.nio.channels.FileLock lock) (finally (.close channel)))
        (swap! held dissoc home))))
  nil)
