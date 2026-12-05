(ns dvergr.agent.checkpoint-long-document-test
  "Provider-free acceptance of the checkpoint fix: a real Run whose tool
   results (three ~400 KB legal documents, the CUAD contracts of the
   contract-review workflow) and long reasoning total over 1 MB checkpoints
   at every gap, is cancelled, and resumes to exactly the captured
   conversation, with real storage collection before the claim, between the
   claim and the successor's first gap, and after completion. The model turn
   is scripted (`run-agent-turn!` is replaced); nothing calls a provider."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [datahike.api :as d]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.chat.context :as chat-context]
            [dvergr.chat.schema :as chat-schema]
            [dvergr.discourse :as discourse]
            [dvergr.model.providers :as providers]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.runtime.ctx :as rctx]
            [org.replikativ.spindel.core :as spindel])
  (:import [java.util.concurrent CountDownLatch TimeUnit]))

(def ^:private team
  (roster/make-agent
   (roster/make-roster {:id :long-document-team})
   {:id :worker
    :tools #{}
    :model-policy {:provider :codex-subscription :model "codex-subscription-sol"}
    :program {:kind :llm :max-model-steps 8 :auto-compact? false}}))

(def ^:private document-bytes (* 400 1024))

(defn- contracts []
  (->> (file-seq (io/file "examples/workflows/contract-review/cases"))
       (filter #(= "contract.txt" (.getName ^java.io.File %)))
       (sort-by str)
       (mapv slurp)))

(defn legal-document
  "Document `i`: a contract of the contract-review cases repeated to at least
   `document-bytes` UTF-8 bytes, under a header with non-ASCII text."
  [i]
  (let [contracts (contracts)
        contract (nth contracts (mod i (count contracts)))
        header (str "Dokument " i " — Anlage § " i " (übersetzt)\n\n")]
    (loop [sb (StringBuilder. header) part 0]
      (if (>= (alength (.getBytes (str sb) "UTF-8")) document-bytes)
        (str sb)
        (recur (.append sb (str "\n\n=== Part " part " ===\n\n" contract)) (inc part))))))

(defn- reasoning [step]
  (apply str "Reasoning for step " step ": "
         (repeat 600 (str "clause " step " cross-references the indemnity and the term. "))))

(defn with-file-room
  "Call `(f room conn)` with a fresh Room on a fresh FILE Datahike store (the
   real collector needs flushed index addresses), in the Room's world."
  [f]
  (let [cfg {:store {:backend :file :id (random-uuid)
                     :path (str (java.nio.file.Files/createTempDirectory
                                 "checkpoint-long-document-" (make-array java.nio.file.attribute.FileAttribute 0)) "/db")}
             :keep-history? false :schema-flexibility :write
             :writer {:backend :self :writer-ownership :exclusive}}]
    (d/create-database cfg)
    (let [conn (d/connect cfg)]
      (chat-schema/ensure-full-schema! conn)
      (let [room (discourse/make-room {:id (keyword (str "long-document-" (random-uuid)))
                                       :ctx (rctx/world)
                                       :store (datahike-store/make conn)})]
        (try
          (binding [spindel/*world* (:ctx room)]
            (f room conn))
          (finally
            (discourse/close-room! room)
            (d/release conn)
            (d/delete-database cfg)))))))

(defn- roots [conn run-id]
  (into #{} (map :v) (d/datoms @conn :eavt [:run/id run-id] :run/conversation-text-refs)))

(defn- sweep! [conn]
  (set @(d/gc-storage conn (java.util.Date. (inc (System/currentTimeMillis))) {:min-age-ms 0})))

(defn scripted-turn
  "The scripted model: steps 0-2 read one legal document each (an assistant
   tool call with long reasoning, then its tool result); step 3 of the first
   Run signals `entered` with its input and waits to be cancelled; step 3 of
   the resumed Run records its input, calls `between` and completes."
  [phase entered resumed-input between]
  (let [held (CountDownLatch. 1)]
    (fn [chat-ctx opts]
      (let [step (:turn-number opts)]
        (case [@phase step]
          ([:initial 0] [:initial 1] [:initial 2])
          (let [id (str "read-" step)]
            (chat-context/add-message! chat-ctx {:role :assistant :content "" :reasoning (reasoning step)
                                                 :tool-uses [{:tool-use/id id :tool-use/name "read_document"}]})
            (chat-context/add-message! chat-ctx {:role :tool-result :tool-use-id id :content (legal-document step)})
            :continue)
          [:initial 3]
          (do (deliver entered (chat-context/get-messages chat-ctx))
              (when-not (.await held 60 TimeUnit/SECONDS)
                (throw (ex-info "The scripted Run was never cancelled" {})))
              :complete)
          [:resumed 3]
          (do (reset! resumed-input (chat-context/get-messages chat-ctx))
              (between)
              (chat-context/add-message! chat-ctx {:role :assistant :content "resumed after the documents"})
              :complete)
          (throw (ex-info "Unexpected scripted step" {:phase @phase :step step})))))))

(deftest a-run-over-a-megabyte-of-tool-results-checkpoints-and-resumes-exactly
  (let [phase (atom :initial)
        entered (promise)
        resumed-input (atom nil)
        between-swept (atom nil)
        writes (atom [])
        write! checkpoint/write!
        conn-ref (atom nil)
        successor-id (promise)]
    (with-redefs [providers/ensure-initialized! (constantly nil)
                  checkpoint/write! (fn [args] (let [r (write! args)] (swap! writes conj r) r))
                  chat-agent/run-agent-turn!
                  (scripted-turn phase entered resumed-input
                                 #(reset! between-swept {:swept (sweep! @conn-ref)
                                                         :roots (roots @conn-ref @successor-id)}))]
      (with-file-room
        (fn [room conn]
          (reset! conn-ref conn)
          (let [handle (program/hire! room team :worker {:task "review the three contracts"})
                id (program/run-id handle)
                expected (deref entered 120000 ::timeout)]
            (is (vector? expected) "the Run reached its fourth step")
            (program/cancel! handle)
            (is (= :cancelled (:run/status (deref handle 60000 ::timeout))))
            (is (= [:written :written :written] (mapv :status @writes)) (pr-str @writes))
            (let [old (run/run room id)
                  record (checkpoint/run-record old)
                  held (roots conn id)
                  tool-bytes (reduce + (keep #(when (= :tool-result (:message/role %))
                                                (alength (.getBytes ^String (:message/content %) "UTF-8")))
                                             expected))]
              (is (= :cancelled (:run/status old)))
              (is (= 2 (:checkpoint/step record)))
              (is (= 2 (get-in record [:checkpoint/conversation :version])))
              (is (> tool-bytes (* 1000 1000)) "over a megabyte of tool results")
              (is (= 6 (count held)) "three documents and three reasonings")
              (is (empty? (filter held (sweep! conn))) "a sweep before the claim keeps every text")
              (reset! phase :resumed)
              (let [successor (program/resume! room room id)
                    _ (deliver successor-id (program/run-id successor))
                    result (deref successor 120000 ::timeout)]
                (is (= :completed (:run/status result)))
                (is (= expected @resumed-input) "the resumed conversation is exactly the captured one")
                (is (= held (:roots @between-swept)) "the claim moved every text root")
                (is (empty? (filter held (:swept @between-swept)))
                    "a sweep between the claim and the successor's first gap keeps every text")
                (is (empty? (roots conn id)))
                (is (empty? (roots conn @successor-id)) "completion released the roots")
                (is (= held (into #{} (filter held) (sweep! conn))) "after completion they are collected")
                (is (empty? (run/active-runs (:id room))))))))))))
