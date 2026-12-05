(ns dvergr.agent.conversation-capture-v2-test
  "Conversation envelope v2: which strings are externalized, the text bounds
   (checked before anything is encoded), the host byte pool, the reads that
   verify every text, and v1 envelopes that are still read."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [datahike.blob :as blob]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.agent.conversation-capture :as capture]
            [dvergr.artifact :as artifact]
            [dvergr.chat.schema :as schema]
            [dvergr.room.store.datahike :as native-store]
            [dvergr.runtime.byte-pool :as byte-pool]
            [konserve.core :as k]))

(defn- message
  ([content] (message :user content))
  ([role content]
   {:message/id (random-uuid) :message/role role :message/content content
    :message/created-at (java.util.Date.) :message/compacted? false}))

(defn- text [tag n]
  (let [head (str "[" tag "] ")]
    (str head (apply str (repeat (- n (count head)) \x)))))

(defn- utf8-bytes [^String s] (alength (.getBytes s java.nio.charset.StandardCharsets/UTF_8)))

(defn- with-artifacts [f]
  (let [cfg {:store {:backend :memory :id (random-uuid)} :keep-history? false :schema-flexibility :write}]
    (d/create-database cfg)
    (let [conn (d/connect cfg)]
      (try (schema/ensure-full-schema! conn)
           (f conn (artifact/datahike-store conn))
           (finally (d/release conn) (d/delete-database cfg))))))

(defn- publish!
  "Publish a prepared capture (its envelope and every text) as a store would."
  [artifacts prepared]
  (artifact/publish-prepared!
   artifacts
   (into [(select-keys prepared [:ref :bytes])]
         (map (fn [{:keys [text]}]
                (artifact/prepare-bytes :utf8-v1 (.getBytes ^String text java.nio.charset.StandardCharsets/UTF_8))))
         (:texts prepared))
   identity)
  (capture/manifest prepared))

(defn- externalized
  "The message indexes and fields whose envelope value is a typed reference."
  [prepared]
  (set (for [[i m] (map-indexed vector (get-in prepared [:value :messages]))
             f [:message/content :message/reasoning]
             :when (capture/text-ref? (get m f))]
         [i f])))

(defn- error-data [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(deftest externalization-is-by-utf8-size-and-deterministic
  (testing "a small conversation is all inline"
    (let [messages [(message :system "system") (message "hello")]
          prepared (capture/prepare messages)]
      (is (= 2 (get-in prepared [:value :version])))
      (is (empty? (:texts prepared)))
      (is (= messages (get-in prepared [:value :messages])))))
  (testing "content and reasoning of at least 4096 UTF-8 bytes are externalized"
    (let [euro (apply str (repeat 1366 "€"))      ; 1366 chars, 4098 bytes
          below (text "below" 4095)
          messages [(message "short")
                    (message below)
                    (message euro)
                    (assoc (message :assistant "") :message/reasoning (text "reasoning" 5000))]
          prepared (capture/prepare messages)]
      (is (= 4098 (utf8-bytes euro)))
      (is (= #{[2 :message/content] [3 :message/reasoning]} (externalized prepared)))
      (is (= below (get-in prepared [:value :messages 1 :message/content])))
      (is (= {:text/ref (blob/blob-id (.getBytes euro "UTF-8")) :text/bytes 4098}
             (get-in prepared [:value :messages 2 :message/content])))
      (is (= (vec (sort-by (comp str :text/ref) (map #(get-in prepared [:value :messages (first %) (second %)])
                                                     (externalized prepared))))
             (get-in prepared [:value :texts]))
          ":texts lists exactly the refs used, sorted")))
  (testing "the same text twice is one text"
    (let [shared (text "shared" 5000)
          prepared (capture/prepare [(message shared) (message (String. ^String shared))])]
      (is (= 1 (count (:texts prepared))))
      (is (= 2 (count (externalized prepared))))))
  (testing "over the inline budget, strings of at least 256 bytes spill, largest first, ties by order"
    ;; 400 strings below the always-threshold: their 6x charge is far over 2 MiB
    (let [sizes (vec (concat (repeat 200 3000) (map #(+ 3100 %) (range 200))))
          messages (vec (map-indexed (fn [i n] (message (text (str "m" i) n))) sizes))
          prepared (capture/prepare messages)
          spilled (set (map first (externalized prepared)))
          inline (remove spilled (range (count sizes)))]
      (is (seq spilled))
      (is (seq inline))
      (is (every? #(>= (sizes %) 256) spilled))
      (is (<= (apply max (map sizes inline)) (apply min (map sizes spilled))) "largest first")
      (let [tied-inline (sort (filter #(< % 200) inline))]
        (is (seq tied-inline))
        (is (= tied-inline (range (first tied-inline) 200))
            "among equal sizes, the earlier messages spill first"))
      (testing "deterministic, with and without the identity cache"
        (let [cache (capture/text-cache)]
          (is (= (:ref prepared) (:ref (capture/prepare messages))))
          (is (= (:ref prepared) (:ref (capture/prepare messages {} {:cache cache}))))
          (let [hashed (atom 0)
                prepare-bytes artifact/prepare-bytes]
            (with-redefs [artifact/prepare-bytes (fn [& args] (swap! hashed inc) (apply prepare-bytes args))]
              (is (= (:ref prepared) (:ref (capture/prepare messages {} {:cache cache})))))
            (is (zero? @hashed) "an unchanged string is not hashed again"))))))
  (testing "a large tool input stays inline and is refused"
    (let [definition {:name "capture_nested"
                      :parameters {:type "object"
                                   :properties {:request {:type "object" :properties {:code {:type "string"}}}}}}
          registry (atom {"capture_nested" definition})
          messages (with-redefs-fn
                     {#'schema/get-tool-registry-atom (constantly registry)}
                     #(let [chat-id (random-uuid)]
                        [(schema/create-message-entity
                          {:chat-id chat-id :role :assistant :content ""
                           :tool-uses [{:tool-use/id "big" :tool-use/name "capture_nested"
                                        :tool-use/input {:request {:code (text "input" 400000)}}}]})
                         (schema/create-message-entity
                          {:chat-id chat-id :role :tool-result :tool-use-id "big" :content "ok"})]))
          error (error-data #(capture/prepare messages @registry))]
      (is (= {:type ::capture/invalid-conversation :reason :too-large} error)))))

(deftest text-bounds-refuse-before-any-text-is-encoded
  (let [encoded (atom 0)
        prepare-bytes artifact/prepare-bytes
        refused (fn [redefs messages]
                  (reset! encoded 0)
                  (with-redefs-fn (merge {#'artifact/prepare-bytes (fn [& args] (swap! encoded inc) (apply prepare-bytes args))}
                                         redefs)
                    #(error-data (fn [] (capture/prepare messages)))))]
    (testing "a single text over its bound"
      (is (= :too-large (:reason (refused {#'capture/max-single-text-bytes 5000} [(message (text "one" 6000))]))))
      (is (zero? @encoded)))
    (testing "unique text bytes over their bound"
      (is (= :too-large (:reason (refused {#'capture/max-text-bytes 10000}
                                          (mapv #(message (text % 4500)) ["a" "b" "c"])))))
      (is (zero? @encoded)))
    (testing "too many references"
      (is (= :too-large (:reason (refused {#'capture/max-text-refs 2}
                                          (mapv #(message (text % 4500)) ["a" "b" "c"])))))
      (is (zero? @encoded)))
    (testing "hydrated bytes over their bound: the same text, repeated"
      (let [shared (text "shared" 4500)]
        (is (= :too-large (:reason (refused {#'capture/max-hydrated-bytes 10000}
                                            (mapv (fn [_] (message shared)) (range 3))))))
        (is (zero? @encoded))))))

(deftest the-structural-cap-bounds-tool-uses-before-their-names-are-read
  (let [read-names (atom 0)
        error (with-redefs [capture/max-nodes 1000]
                (let [uses (mapv (fn [i] {:tool-use/id (str "u" i) :tool-use/name (str "tool-" i)})
                                 (range (inc capture/max-nodes)))]
                  (error-data #(capture/prepare
                                [(assoc (message :assistant "") :message/tool-uses uses)]
                                (reify clojure.lang.ILookup
                                  (valAt [_ _] (swap! read-names inc) nil)
                                  (valAt [_ _ d] (swap! read-names inc) d))))))]
    (is (= {:type ::capture/invalid-conversation :reason :too-large} error))
    (is (zero? @read-names) "no tool definition was looked up")))

(defn- envelope!
  "Publish a hand-made v2 envelope over `texts` ({:bytes b :declared n}) and
   return its manifest."
  [artifacts texts]
  (let [refs (mapv (fn [{:keys [bytes declared]}]
                     {:text/ref (blob/blob-id bytes) :text/bytes (or declared (alength ^bytes bytes))})
                   texts)
        envelope {:version 2 :messages (mapv #(message %) refs) :tool-schemas {}
                  :texts (vec (sort-by (comp str :text/ref) refs))}
        prepared (artifact/prepare-value envelope)]
    (artifact/publish-prepared! artifacts
                                (into [prepared] (map #(artifact/prepare-bytes :utf8-v1 (:bytes %))) texts)
                                identity)
    {:version 2 :codec :edn-v1 :ref (:ref prepared) :bytes (:size prepared) :messages (count refs)}))

(deftest restore-verifies-every-text
  (with-artifacts
    (fn [conn artifacts]
      (let [t1 (text "verified ü" 6000)
            messages [(message :system "system") (message t1)
                      (assoc (message :assistant "") :message/reasoning (text "reasoning" 9000))]
            prepared (capture/prepare messages)
            m (publish! artifacts prepared)]
        (is (= messages (capture/restore artifacts m)))
        (is (= messages (capture/restore artifacts m {:text-refs (capture/text-refs prepared)})))
        (is (= ::capture/invalid-conversation
               (:type (error-data #(capture/restore artifacts m {:text-refs #{}}))))
            "the holder's roots must be the envelope's texts")
        (testing "a text whose bytes do not hash to its ref"
          (let [{:keys [ref size]} (first (filter #(= t1 (:text %)) (:texts prepared)))]
            (k/bassoc (:store @conn) ref (.getBytes (text "forged ü" 6000) "UTF-8") {:sync? true})
            (is (= size (utf8-bytes (text "forged ü" 6000))))
            (is (= ::artifact/identity-mismatch (:type (error-data #(capture/restore artifacts m)))))))
        (testing "a declared length that is not the text's"
          (let [bytes (.getBytes (text "length" 5000) "UTF-8")]
            (is (= ::artifact/size-mismatch
                   (:type (error-data #(capture/restore artifacts (envelope! artifacts [{:bytes bytes :declared 5001}]))))))
            (is (= ::artifact/too-large
                   (:type (error-data #(capture/restore artifacts (envelope! artifacts [{:bytes bytes :declared 4999}]))))))))
        (testing "bytes that are not UTF-8"
          (let [bytes (byte-array (concat (.getBytes (text "utf" 5000) "UTF-8") [(unchecked-byte 0xC3) (unchecked-byte 0x28)]))]
            (is (= ::artifact/invalid-utf8
                   (:type (error-data #(capture/restore artifacts (envelope! artifacts [{:bytes bytes}]))))))))
        (testing "an oversized declaration is refused before any text is read"
          (let [read (atom 0)
                get-text artifact/get-bounded-text
                bytes (.getBytes (text "small" 5000) "UTF-8")
                m (envelope! artifacts [{:bytes bytes}])]
            (with-redefs [artifact/get-bounded-text (fn [store ref & more]
                                                      (when (= ref (blob/blob-id bytes)) (swap! read inc))
                                                      (apply get-text store ref more))
                          capture/max-single-text-bytes 4999]
              (is (= ::capture/invalid-conversation (:type (error-data #(capture/restore artifacts m))))))
            (is (zero? @read))))
        (testing "a text list with a text the messages do not use"
          (let [used (.getBytes (text "used" 5000) "UTF-8")
                unused (.getBytes (text "unused" 5000) "UTF-8")
                refs (mapv (fn [b] {:text/ref (blob/blob-id b) :text/bytes (alength ^bytes b)}) [used unused])
                prepared (artifact/prepare-value {:version 2 :messages [(message (first refs))] :tool-schemas {}
                                                  :texts (vec (sort-by (comp str :text/ref) refs))})]
            (artifact/publish-prepared! artifacts [prepared] identity)
            (is (= ::capture/invalid-conversation
                   (:type (error-data #(capture/restore artifacts {:version 2 :codec :edn-v1 :ref (:ref prepared)
                                                                   :bytes (:size prepared) :messages 1})))))))))))

(deftest v1-envelopes-are-still-read
  (with-artifacts
    (fn [_ artifacts]
      (let [messages [(message :system "system") (message (text "inline" 6000))]
            v1 (artifact/prepare-value {:version 1 :messages messages :tool-schemas {}})
            m {:version 1 :codec :edn-v1 :ref (:ref v1) :bytes (:size v1) :messages 2}]
        (artifact/publish-prepared! artifacts [v1] identity)
        (is (= m (capture/validate-manifest! m)))
        (is (= messages (capture/restore artifacts m)))
        (is (= messages (capture/restore artifacts m {:text-refs #{}})))
        (is (some? (error-data #(capture/restore artifacts m {:text-refs #{(random-uuid)}}))))
        (testing "a v1 manifest cannot name a v2 envelope or the reverse"
          (let [v2 (capture/prepare messages)
                m2 (publish! artifacts v2)]
            (is (some? (error-data #(capture/restore artifacts (assoc m2 :version 1)))))
            (is (some? (error-data #(capture/restore artifacts (assoc m :version 2)))))))))))

(deftest the-host-pool-skips-a-gap-and-bounds-a-restore
  (with-artifacts
    (fn [conn artifacts]
      (let [control-room {:id :pool-room :store (native-store/make conn)}
            messages [(message (text "pooled" 6000))]
            m (publish! artifacts (capture/prepare messages))
            all (byte-pool/try-reserve! (byte-pool/available))]
        (try
          (is (some? all))
          (is (= {:status :skipped :reason :memory-budget}
                 (checkpoint/write! {:control-room control-room :run-id (random-uuid) :step 0
                                     :messages messages :family-quiescent? (constantly true)})))
          (with-redefs [capture/restore-wait-ms 50]
            (is (= :memory-budget (:reason (error-data #(capture/restore artifacts m))))))
          (finally (byte-pool/release! all)))
        (is (= messages (capture/restore artifacts m)) "budget back, the restore proceeds")
        (testing "a conversation over the bounds skips the gap"
          (is (= {:status :skipped :reason :too-large}
                 (checkpoint/write! {:control-room control-room :run-id (random-uuid) :step 0
                                     :messages [(assoc (message "x") :message/summary (text "summary" 400000))]
                                     :family-quiescent? (constantly true)}))))))))
