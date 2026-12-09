(ns dvergr.chat.tool-schema.datahike
  "Atomic database installation for the otherwise pure tool-schema vocabulary."
  (:require [datahike.api :as d]
            [dvergr.chat.tool-schema :as schema]))

(def ^:private durable-schema-keys
  [:db/valueType :db/cardinality :db/isComponent :db/unique])

(defn- durable-attr-shape [attr]
  (select-keys attr durable-schema-keys))

(defn- install-compatible-attrs
  "Datahike transaction function for an atomic schema claim.

   Writer serialization makes the current DB schema authoritative even when
   different processes race the first use of one late-bound tool. Existing
   attributes must have the same durable shape; only absent attributes are
   returned for installation. In particular, do not rely on Datahike rejecting
   a redeclaration: under `:schema-flexibility :write` it may legally rewrite
   an unused attribute before an older serialized message reaches the writer.
   An attribute proposed twice in one claim (two tools installed together)
   must have one shape too; it is installed once."
  [db attrs]
  (let [installed (d/schema db)]
    (:missing
     (reduce
      (fn [{:keys [claimed] :as acc} attr]
        (let [ident (:db/ident attr)
              proposed-shape (durable-attr-shape attr)]
          (if-let [current (or (get installed ident) (get claimed ident))]
            (let [current-shape (durable-attr-shape current)]
              (when-not (= current-shape proposed-shape)
                (throw
                 (ex-info
                  "Incompatible durable tool schema is already installed"
                  {:type :dvergr.chat.tool-schema/incompatible-installed-tool-schema
                   :attribute ident
                   :installed current-shape
                   :proposed proposed-shape})))
              acc)
            (-> acc
                (update :missing conj attr)
                (assoc-in [:claimed ident] attr)))))
      {:missing [] :claimed {}}
      attrs))))

(defn install-compatible-schema! [conn schema]
  (let [installed (d/schema @conn)]
    (when-not (every? (fn [attr]
                        (when-let [current (get installed (:db/ident attr))]
                          (= (durable-attr-shape current) (durable-attr-shape attr))))
                      schema)
      (d/transact conn [[:db.fn/call install-compatible-attrs schema]]))))

(defn install-tool-schema!
  "Install schema for a tool into a Datahike connection.

   Args:
     conn     - Datahike connection
     tool-def - Tool definition map

   Returns:
     Number of attributes installed.

   Note: This function is idempotent - Datahike handles duplicate
   schema installations gracefully. We removed the global tracking
   because each chat context has its own separate Datahike database."
  [conn tool-def]
  (when-let [schema (schema/generate-tool-schema tool-def)]
    (when (seq schema)
      (install-compatible-schema! conn schema)
      (count schema))))

(defn install-all-tool-schemas!
  "Install schemas for all tools in a registry, plus the raw-EDN fallback
   attributes.

   Args:
     conn     - Datahike connection
     registry - Map of tool-name -> tool-def

   Returns:
     Map of tool-name -> count of attributes installed."
  [conn registry]
  ;; Always install the raw-EDN fallback attributes. serialize-tool-use degrades
  ;; a tool input it cannot type into :tool-input.raw/*, so persistence stays
  ;; total — these MUST exist before any such write can land.
  ;; One claim for all of them: a transaction per tool made provisioning a
  ;; room's store cost one durable write per registered tool (seconds).
  (let [schemas (->> registry
                     (keep (fn [[tool-name tool-def]]
                             (when-let [schema (seq (schema/generate-tool-schema tool-def))]
                               [tool-name (vec schema)])))
                     (into {}))]
    (install-compatible-schema! conn (into (vec schema/raw-input-schema) cat (vals schemas)))
    (update-vals schemas count)))
