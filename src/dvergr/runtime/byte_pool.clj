(ns dvergr.runtime.byte-pool
  "A host-wide byte budget: work that is about to hold a large transient
   amount of bytes (encoding or restoring a captured conversation) reserves
   it here first, and goes without (skips, or refuses after a bounded wait)
   when the host has none left. Accounting only: it bounds how much such
   work runs at once, not what the JVM allocates."
  (:import [java.util.concurrent Semaphore TimeUnit]))

(def host-bytes
  "The host pool, in bytes (proposed; doc/runs.md)."
  (* 256 1024 1024))

(defonce ^:private ^Semaphore pool (Semaphore. (int host-bytes) true))

(defn try-reserve!
  "Reserve `n` bytes; wait at most `wait-ms` (default: not at all). Returns a
   reservation to `release!`, or nil when the pool has no room for it in time
   (always nil when `n` exceeds the pool)."
  ([n] (try-reserve! n 0))
  ([n wait-ms]
   (let [n (long n)]
     (when-not (<= 0 n) (throw (ex-info "Invalid byte reservation" {:type ::invalid :bytes n})))
     (when (and (<= n host-bytes)
                (.tryAcquire pool (int n) (long wait-ms) TimeUnit/MILLISECONDS))
       {::bytes n ::released (atom false)}))))

(defn release!
  "Return a reservation's bytes to the pool; a second release is a no-op."
  [reservation]
  (when (and reservation (compare-and-set! (::released reservation) false true))
    (.release pool (int (::bytes reservation))))
  nil)

(defn available
  "The bytes the pool has free now."
  []
  (.availablePermits pool))
