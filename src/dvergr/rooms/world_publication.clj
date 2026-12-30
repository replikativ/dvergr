(ns dvergr.rooms.world-publication
  "Single-host journal for approved canonical room changes. See PUBLICATION.md."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [dvergr.rooms.completion :as completion]
            [org.replikativ.spindel.core :as sp]
            [org.replikativ.spindel.stores :as stores])
  (:import [java.io PushbackReader StringReader]
           [java.nio ByteBuffer]
           [java.nio.channels FileChannel OverlappingFileLockException]
           [java.nio.charset StandardCharsets]
           [java.nio.file CopyOption Files LinkOption NoSuchFileException OpenOption Path StandardCopyOption StandardOpenOption]
           [java.nio.file.attribute FileAttribute]))

(defn- refuse! [type message]
  (throw (ex-info message {:type type})))

(defonce ^:private active (atom #{}))

(defn- busy! []
  (refuse! ::busy "Another operation holds the publication journal"))

(defn- exclusive* [directory f]
  ;; Some filesystems release every process lock for a file when a second
  ;; channel to that file closes. Refuse competing local opens first.
  (let [dir (.toRealPath (.toPath (io/file directory)) (make-array LinkOption 0))]
    (when (contains? (first (swap-vals! active conj dir)) dir) (busy!))
    (try
      (with-open [ch (FileChannel/open (.resolve dir "publication.lock")
                                       (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE]))]
        (let [lock (try (.tryLock ch) (catch OverlappingFileLockException _ nil))]
          (when-not lock (busy!))
          (with-open [_held lock] (f dir))))
      (finally (swap! active disj dir)))))

(defn- exclusive [directory f]
  (completion/call! #(exclusive* directory f)))

(defn- path ^Path [^Path dir id]
  (when-not (uuid? id) (refuse! ::invalid-id "A publication requires a UUID"))
  (.resolve dir (str id ".edn")))

(defn- decode [text]
  (with-open [r (PushbackReader. (StringReader. text))]
    (let [value (edn/read r)
          end (Object.)]
      (when-not (identical? end (edn/read {:eof end} r))
        (refuse! ::corrupt "Unexpected trailing journal data"))
      value)))

(defn- write-file! [^Path dir ^Path target record]
  (let [text (binding [*print-length* nil *print-level* nil *print-dup* false
                       *print-readably* true *print-namespace-maps* false]
               (prn-str record))]
    (when-not (= record (decode text))
      (refuse! ::unreadable "The approval must round-trip as EDN"))
    (let [tmp (Files/createTempFile dir ".publication-" ".tmp" (make-array FileAttribute 0))]
      (try
        (with-open [out (FileChannel/open tmp (into-array OpenOption [StandardOpenOption/WRITE]))]
          (let [bytes (ByteBuffer/wrap (.getBytes ^String text StandardCharsets/UTF_8))]
            (while (.hasRemaining bytes) (.write out bytes)))
          (.force out true))
        (Files/move tmp target (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE
                                                       StandardCopyOption/REPLACE_EXISTING]))
        (with-open [parent (FileChannel/open dir (into-array OpenOption [StandardOpenOption/READ]))]
          (.force parent true))
        record
        (finally (Files/deleteIfExists tmp))))))

(defn- persist! [dir record]
  (write-file! dir (path dir (get-in record [:approval :id])) record))

(defn room-state
  "Read durable membership, publication obligations and retirement progress."
  [directory]
  (exclusive directory
             (fn [^Path dir]
               (try (decode (Files/readString (.resolve dir "room.state")))
                    (catch NoSuchFileException _ nil)))))

(defn save-room!
  "Replace a known revision. On an uncertain write, reopen before doing more work."
  [directory expected next-state]
  (exclusive directory
             (fn [^Path dir]
               (let [target (.resolve dir "room.state")
                     current (try (decode (Files/readString target))
                                  (catch NoSuchFileException _ nil))]
                 (when-not (= expected current)
                   (refuse! ::stale "A different owner advanced the room journal"))
                 (write-file! dir target (assoc next-state :revision (random-uuid)))))))

(defn- read-record [dir id]
  (let [record (decode (Files/readString (path dir id)))]
    (when-not (and (= 1 (:format record)) (= id (get-in record [:approval :id]))
                   (map? (get-in record [:approval :plan :entries]))
                   (vector? (:recoveries record)))
      (refuse! ::corrupt "Invalid publication record"))
    record))

(defn records
  "All recorded decisions, including interrupted work. Fails on unreadable records."
  [directory]
  (exclusive directory
             (fn [dir]
               (with-open [files (Files/newDirectoryStream dir "*.edn")]
                 (mapv (fn [^Path file]
                         (let [name (str (.getFileName file))]
                           (read-record dir (parse-uuid (subs name 0 (- (count name) 4))))))
                       files)))))

(defn- retained [{:keys [retention]}]
  (let [{:keys [status error changes]} (deref retention 0 nil)]
    (case status
      :retained changes
      :failed (throw error)
      (refuse! ::not-retained "Wait for review retention before approval"))))

(defn- decision
  [id {:keys [ctx incarnation] :as room} {:keys [state] :as review} order]
  (let [{:keys [parent fork writes reads entries]} state
        plan (stores/publication-plan (retained review) order)]
    (when-not (and (uuid? id) (:id room) incarnation
                   (= parent [(:id room) incarnation (sp/world-id ctx)])
                   (= entries (:entries plan))
                   (= writes (set (for [[sid {:keys [before after]}] entries
                                        :when (not= before after)] sid)))
                   (= reads (apply disj (set (keys entries)) writes)))
      (refuse! ::invalid-review "The room, retained entries or guards do not match the review"))
    (cond-> {:id id :parent parent :fork fork :writes writes :reads reads :plan plan}
      (seq (:excluded state)) (assoc :excluded (:excluded state))
      (:authority state) (assoc :authority (:authority state)))))

(defn proposal
  "Authorize the exact :state of this proposal. Keep the original proposal
   separate from the host's returned approval until publication."
  [id room review order]
  {:state (decision id room review order) :review review :ctx (:ctx room)})

(defn- outcomes [{:keys [writes reads]} {:keys [published remaining unknown]}]
  (merge (zipmap reads (repeat :guard))
         (zipmap writes (repeat :unknown))
         (zipmap published (repeat :acknowledged))
         (zipmap remaining (repeat :outstanding))
         (when unknown {unknown :unknown})))

(defn publish!
  "Record approval, dispatch once and persist physical outcomes. The caller
   must exclude changes to guards and retain the holder through settlement."
  [directory room {:keys [state review ctx completed!]} {:keys [id plan] :as approved}]
  (exclusive
   directory
   (fn [dir]
     (when-not (and (identical? ctx (:ctx room)) (= state approved (decision id room review (:order plan))))
       (refuse! ::unapproved "Approval does not match this room review"))
     (try (read-record dir id)
          (refuse! ::duplicate "Decision already recorded. Reconcile before continuing.")
          (catch NoSuchFileException _ nil))
     (let [intent (persist! dir {:format 1 :approval approved :status :dispatching
                                 :outcomes (outcomes approved nil) :recoveries []})
           result (completion/wait!
                   (if (seq (:bindings review))
                     (stores/publish! (:ctx room) (retained review) plan {:bindings (:bindings review)})
                     (stores/publish! (:ctx room) (retained review) plan)))]
       (when completed! (completed!))
       (persist! dir (assoc intent :status (:status result)
                            :outcomes (outcomes approved result)
                            :refresh-failed? (boolean (:refresh-error result))))
       result))))

(defn recover!
  "Reprotect and observe only. quiescent? must positively verify the recorded
   sessions and backend operations can no longer publish or lose their roots."
  ([directory room id quiescent?] (recover! directory room id quiescent? {}))
  ([directory {:keys [ctx incarnation] :as room} id quiescent? bindings]
   (exclusive
    directory
    (fn [dir]
      (let [{:keys [approval recoveries] :as row} (read-record dir id)
            {:keys [parent plan]} approval]
        (when-not (and (:id room) incarnation (= [(:id room) incarnation] (vec (take 2 parent))))
          (refuse! ::wrong-room "The durable room identity changed"))
        (when-not (true? (quiescent? row))
          (refuse! ::unsettled "Prior physical operations must end before reconciliation"))
        (let [started (update row :recoveries conj {:session stores/session :status :retaining})
              _ (persist! dir started)
              protection (last (filter #(= :recovered (:status %)) recoveries))
              prior (merge plan (select-keys protection [:session :roots]))
              result (completion/wait!
                      (if (seq bindings)
                        (stores/recover! ctx prior {:bindings bindings})
                        (stores/recover! ctx prior)))
              report (assoc (select-keys result [:status :observations :roots]) :session stores/session)]
         ;; On a lost journal acknowledgment, both the old and new holds
         ;; may be needed. Give the host the new holder even on failure.
          (try (persist! dir (assoc row :recoveries (conj recoveries report)))
               (catch Exception e
                 (throw (ex-info "Recovery journal write failed"
                                 {:type ::uncertain :id id :recovery result} e))))
          result))))))
