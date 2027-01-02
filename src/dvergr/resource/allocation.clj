(ns dvergr.resource.allocation
  "Stable ledger identities shared by the Run allocator and its store.
   The policy lives only in the existing markers, including on old ledgers."
  (:import [java.nio.charset StandardCharsets]
           [java.util UUID]))

(defn stable-id [value]
  (UUID/nameUUIDFromBytes
   (.getBytes (str value) StandardCharsets/UTF_8)))

(defn grant-id [run-id]
  (stable-id (str "dvergr/resource/allocation|" run-id)))

(defn policy-mark
  "The durable marker that Run `run-id`'s allocation opted into dispatch
   policy `k` (`:money-governed?`, `:list-price?`)."
  [run-id k]
  (stable-id [:dvergr/run-dispatch-policy run-id k]))

(defn recorded-policy
  "`policy` as one marker: a list price without governed money is refused
   (`effective-dispatch-policy`), so its marker says both."
  [policy]
  (some #(when (% policy) %) [:list-price? :money-governed?]))

(defn read-policy [run-id marked?]
  (let [list-price? (marked? (policy-mark run-id :list-price?))]
    {:list-price? list-price?
     :money-governed? (or list-price? (marked? (policy-mark run-id :money-governed?)))}))
