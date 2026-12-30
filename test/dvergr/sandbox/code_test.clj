(ns dvergr.sandbox.code-test
  "`code` in the sandbox: questions about the files of the agent's world."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.mounts :as mounts]
            [dvergr.sandbox.ns.code :as code]
            [dvergr.substrate.geschichte :as g]
            [dvergr.substrate.systems :as systems]
            [geschichte.repo :as repo]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.test-world :as tw]
            [yggdrasil.adapters.geschichte :as gy]))

(defn- with-repository
  "Calls `f` with the connection of a new repository, the system `id` of `world`."
  [world id f]
  (let [home (fs/create-temp-dir {:prefix "dvergr-code-"})
        scope (str (fs/path home "store"))
        system (g/create-system :scope scope :system-name id :source (str (fs/path home "absent")))]
    (try
      (systems/register! world system :repo)
      (f (gy/connection system))
      (finally
        (systems/unregister! world id)
        (d/release (gy/connection system))
        (g/delete-repository! scope)
        (fs/delete-tree home)))))

(defn- commit! [conn files]
  (doseq [[path text] files] (repo/write! conn path (.getBytes ^String text "UTF-8")))
  (repo/stage-all! conn)
  (repo/commit! conn {:message "files" :author "test"}))

(def ^:private files
  {"src/shop.clj" "(ns shop)\n(defn tax [x] (* 0.2 x))\n(defn total [x] (+ x (tax x)))"
   "test/shop_test.clj" "(ns shop-test (:require [shop] [clojure.test :refer [deftest is]]))\n(deftest total-test (is (= 12.0 (shop/total 10))))"})

(defn- with-shop [f]
  (let [world (rctx/world)]
    (try
      (with-repository world "own"
        (fn [conn]
          (g/select-workspace! world "own")
          (commit! conn files)
          (f world)))
      (finally
        (spindel/release-world! world)
        (code/close-projects!)))))

(defn- sci [world]
  (spindel/with-world world
    (doto (sandbox/create-base-ctx) (sandbox/setup-agent-namespaces! world))))

(defn- run
  "The value of `form` in the sandbox `ctx`, or the message of its error."
  [world ctx form & options]
  (let [{:keys [success value error]} (spindel/with-world world (apply sandbox/eval-code ctx (pr-str form) options))]
    (if success value (:message error))))

(def ^:private names (partial mapv :name))

(deftest questions-about-the-files-as-they-are
  (with-shop
    (fn [world]
      (let [ctx (sci world) ask #(run world ctx %)]
        (is (= {:root "/" :rows [{:path "src/shop.clj" :line 3 :kind :defn :name "total" :text "(defn total [x] (+ x (tax x)))"}]}
               (ask '(code/uses "shop/tax"))))
        (is (= ["tax"] (names (:rows (ask '(code/definitions "shop/tax"))))))
        (is (= [["total" 1] ["total-test" 2]] (map (juxt :name :distance) (:rows (ask '(code/impact "shop/tax"))))))
        (is (= [] (:rows (ask '(code/changed)))))
        (testing "with what was edited"
          (ask '(spit "src/shop.clj" "(ns shop)\n(defn tax [x] (* 0.3 x))\n(defn total [x] (+ x (tax x)))\n(defn- left [] 1)\n(defn show [{:keys [params]}] (slurp (:name params)))"))
          (is (= [[:added "left"] [:added "show"] [:edited "tax"]] (map (juxt :change :name) (:rows (ask '(code/changed))))))
          (is (= ["total-test"] (names (:rows (ask '(code/affected {:tests? true}))))))
          (let [{:keys [rows checks]} (ask '(code/check))]
            (is (= [[:path-from-outside "shop/show"] [:unused-private "shop/left"]] (sort (map (juxt :check :code) rows))))
            (is (= "A private definition that nothing uses." (:unused-private checks)))))
        (testing "what the code does"
          (is (= ["shop/total"] (map :code (:rows (ask '(code/ask :callers "shop/tax"))))))
          (is (= ["shop/show"] (map :code (:rows (ask '(code/ask '[:find ?code :in $ % ?name :where [?l :name ?name] [?site :names ?l] [?site :in ?code]] ["clojure.core/slurp"]))))))
          (is (some #{["shop/show" :line 5]} (:rows (ask '(code/facts "src/shop.clj")))))
          (is (contains? (ask '(code/questions)) :callers))
          (is (contains? (ask '(code/checks)) :unused-private)))
        (testing "long answers"
          (is (= {:more? true :count 2} (select-keys (ask '(code/impact "shop/tax" {:limit 1})) [:more? :count]))))
        (testing "what it refuses"
          (is (str/includes? (ask '(code/ask :who "x")) "unknown question 'who'"))
          (is (str/includes? (ask '(code/ask '[:find ?x :in $ % :where [(slurp "/etc/passwd") ?x]])) "Unknown function"))
          (is (str/includes? (ask '(code/changed {:since "nowhere"})) "nowhere")))))))

(deftest changed-since-the-world-began
  (with-shop
    (fn [world]
      (run world (sci world) '(spit "src/shop.clj" "(ns shop)\n(defn tax [x] (* 0.3 x))\n(defn total [x] (+ x (tax x)))"))
      (tw/with-room! {:ctx world}
        (fn [_]
          (let [scope (tw/fork! world {}) fork (:world scope) ctx (sci fork) changed #(names (:rows (run fork ctx %)))]
            (try
              (is (= [] (changed '(code/changed))) "what the parent edited is not this one's")
              (is (= ["tax"] (changed '(code/changed {:since "HEAD"}))))
              (run fork ctx '(do (spit "src/shop.clj" "(ns shop)\n(defn tax [x] (* 0.3 x))\n(defn total [x] (- x (tax x)))") (git/add ".") (git/commit "in the fork")))
              (is (= ["total"] (changed '(code/changed))) "also when it is committed")
              (is (= [] (changed '(code/changed {:since :HEAD}))))
              (finally (tw/discard! scope)))))))))

(deftest a-mounted-repository
  (with-shop
    (fn [world]
      (with-repository world "other"
        (fn [conn]
          (commit! conn {"src/lib.clj" "(ns lib)\n(defn f [x] x)" "doc/a.txt" "x" ".env" "KEY=1"})
          (repo/write! conn "src/lib.clj" (.getBytes "(ns lib)\n(defn f [x] x)\n(defn g [x] (f x))" "UTF-8"))
          (let [allowed? (atom true) git? (atom true)
                mounted (fn [f]
                          (mounts/register! ::other (fn [_] {"/other" (mounts/repository "other" {:git-read? @git?})}) {:admit (fn [_] @allowed?)})
                          (try (f) (finally (mounts/unregister! ::other))))]
            (mounted
             (fn []
               (let [ctx (sci world) ask #(run world ctx %)]
                 (is (= {:root "/other" :rows [{:path "src/lib.clj" :line 3 :kind :defn :name "g" :text "(defn g [x] (f x))"}]}
                        (ask '(code/uses "lib/f" {:in "/other"}))))
                 (is (= [] (:rows (ask '(code/uses "lib/f")))) "a question is about one repository")
                 (is (= ["g"] (names (:rows (ask '(code/changed {:in "other/src"}))))))
                 (testing "changes are found where they are"
                   (is (= {:root "/other" :rows ["g"]} (update (select-keys (ask '(code/changed)) [:root :rows]) :rows names)))
                   (is (= "/other" (:root (ask '(code/check)))))
                   (is (= "/" (:root (ask '(code/check {:all? true})))))
                   (run world ctx '(spit "src/new.clj" "(ns new)\n(def x 1)"))
                   (is (= {:root "/" :rows ["new" "x"]} (update (select-keys (ask '(code/changed)) [:root :rows]) :rows (comp vec sort names)))))
                 (is (some #{["lib/g" :line 3]} (:rows (ask '(code/facts "/other/src/lib.clj")))))
                 (reset! allowed? false)
                 (is (str/includes? (ask '(code/uses "lib/f" {:in "/other"})) "not readable here"))))))
          (testing "whose history cannot be read"
            (tw/with-room! {:ctx world}
              (fn [_]
                (let [scope (tw/fork! world {}) world (:world scope)]
                  (try
                    (mounts/register! ::files (fn [_] {"/files" (mounts/repository "other")}))
                    (let [ctx (sci world) ask #(run world ctx %)]
                      (is (= ["g"] (names (:rows (ask '(code/uses "lib/f" {:in "/files"}))))))
                      (is (= ["lib/g"] (map :code (:rows (ask '(code/ask :callers "lib/f" {:in "/files"}))))))
                      (is (str/includes? (ask '(code/changed {:in "/files"})) "cannot be read here")))
                    (finally (mounts/unregister! ::files) (tw/discard! scope))))))))))))

(deftest without-a-workspace
  (let [world (rctx/world)]
    (try (is (str/includes? (run world (sci world) '(code/uses "a/b")) "needs a room workspace"))
         (finally (spindel/release-world! world)))))

(deftest a-question-that-takes-too-long
  (with-shop
    (fn [world]
      (let [ctx (sci world) ask geschichte.code.project/ask go-on (promise) asked (atom 0)
            callers #(run world ctx '(code/ask :callers "shop/tax") :timeout-ms %)]
        (with-redefs [geschichte.code.project/ask (fn [& args] (when (= 1 (swap! asked inc)) @go-on) (apply ask args))]
          (is (str/includes? (callers 500) "Timed out"))
          (with-redefs [code/patience-ms 100]
            (is (str/includes? (callers 10000) "ask the same again")))
          (deliver go-on true)
          (is (= ["shop/total"] (map :code (:rows (callers 60000)))))
          (is (= 3 @asked) "the others went on"))))))
