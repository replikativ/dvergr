(ns dvergr.participant.workspace
  "Host-approved single-file resident programs from a registered Geschichte
   store. Read only committed bytes. The review policy belongs to the host."
  (:require [dvergr.substrate.geschichte :as workspace]
            [geschichte.repo :as repo]
            [sci.core :as sci])
  (:import [java.nio ByteBuffer]
           [java.nio.charset StandardCharsets]
           [java.security MessageDigest]
           [java.util HexFormat]))

(defn- ensure! [ok reason]
  (when-not ok (throw (ex-info (name reason) {:type reason}))))

(defn- source [conn commit path]
  (ensure! (and (uuid? commit) (string? path)
                (re-matches #"(?:[A-Za-z0-9_-]+/)*[A-Za-z0-9_-]+\.clj" path)) ::invalid-location)
  (let [bytes (repo/read-at conn commit path)]
    (ensure! bytes ::missing-source)
    {:sha256 (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") ^bytes bytes))
     :source (str (.decode (.newDecoder StandardCharsets/UTF_8) (ByteBuffer/wrap bytes)))}))

(defn describe
  "Return inert data for review. No checkout, evaluation or pinning."
  [room repository commit path]
  (ensure! (string? repository) ::invalid-repository)
  (let [{:keys [source sha256]} (workspace/read-workspace!
                                 (workspace/workspace-by-id! (:ctx room) repository)
                                 #(source % commit path))]
    {:program {:repository repository :commit commit :path path :sha256 sha256}
     :source source}))

(defn load-policy!
  "Resolve approved code from the exact logical commit and retain it by ref.
   Only use with reviewed, pure code. SCI is not a resource limit."
  [room {:keys [repository commit path sha256] :as program}]
  (ensure! (string? repository) ::invalid-repository)
  (ensure! (= #{:repository :commit :path :sha256} (set (keys program))) ::invalid-program)
  (let [ws (workspace/workspace-by-id! (:ctx room) repository)
        pin (str "refs/dvergr-residents/" commit)
        ;; Only the owning host may retain code. Verify the reviewed bytes
        ;; again under the grant and release the fence before evaluating them.
        contents (workspace/with-canonical!
                   ws
                   (fn [{:keys [conn]}]
                     (let [contents (source conn commit path)]
                       (ensure! (= sha256 (:sha256 contents)) ::digest-mismatch)
                       (locking conn
                         (when-not (contains? (repo/refs conn) pin)
                           (repo/create-ref! conn pin {:geschichte.commit/id commit}))
                         (ensure! (= commit (get (repo/refs conn) pin)) ::wrong-pin))
                       contents)))]
    (sci/eval-string (:source contents)
                     {:allow '[fn fn* let let* seq-to-map-for-destructuring if do and or not = not= < > <= >= + - * inc dec
                               assoc assoc-in update update-in get get-in dissoc select-keys
                               conj count first second rest last empty? nil? some? contains?
                               keyword? number? pos-int? vector? map? max min]})))
