(ns dvergr.sandbox.ns.code
  "SCI injector for `code`: what the files that an agent works on define and use,
   what its edits affect, what checks find in them, and queries of its own, as
   `geschichte.code.project` answers them.

   A question is about one repository, the workspace or a mounted one, with what is
   edited and not committed. Its files are read as the file tools read them: a
   mount's `:admit` is asked, and sensitive files are left out. The index is in
   memory, so nothing is written to the repository."
  (:require [clojure.string :as str]
            [dvergr.effects :as effects]
            [dvergr.runtime.host :as host]
            [dvergr.sandbox.mounts :as mounts]
            [dvergr.sandbox.ns.doc :as doc]
            [dvergr.sandbox.ns.io :as io]
            [dvergr.substrate.geschichte :as geschichte]
            [geschichte.code.checks :as checks]
            [geschichte.code.project :as project]
            [geschichte.content :as content]
            [geschichte.git.revision :as revision]
            [geschichte.repo :as repo]
            [muschel.fs :as mfs]
            [sci.core :as sci])
  (:import [java.util.concurrent Callable ExecutionException ExecutorService Executors ThreadFactory TimeUnit TimeoutException]
           [java.util.concurrent.locks ReentrantLock]))

(set! *warn-on-reflection* true)

(defn- refused! [message data]
  (throw (ex-info message (assoc data :type ::refused :muschel/denied true))))

;; ---------------------------------------------------------------------------
;; Which files

(defn- version
  "Tree metadata is plain data. Read each immutable content id through a
   fresh, authorized operation when the project actually needs its bytes."
  [workspace tree]
  {:files (into {} (keep (fn [[path {:keys [content mode]}]]
                           (when (and content (#{33188 33261} mode) (not (io/sensitive-name? path)))
                             [path (str content)])))
                tree)
   :read (fn [path]
           (when-let [{:keys [content]} (tree path)]
             (geschichte/read-workspace! workspace #(content/read-by-id % content))))})

(defn- revision-version [{:keys [world sid] :as workspace} revision]
  (if (= "start" revision)
    (if-let [tree (:worktree (geschichte/fork-base world sid))]
      (version workspace tree)
      (revision-version workspace "HEAD"))
    (when-let [tree (geschichte/read-workspace!
                     workspace
                     (fn [conn]
                       (when-let [{:geschichte.commit/keys [id]} (revision/resolve conn revision)]
                         (repo/tree conn id))))]
      (version workspace tree))))

(defn- of-repository [workspace]
  {:key (first (:id workspace))
   :files (delay (version workspace (geschichte/read-workspace! workspace #(repo/tree % :worktree))))
   :revision #(revision-version workspace %)})

(defn- of-filesystem
  "A repository of which only the files may be read, not its history."
  [filesystem sid]
  {:key [::files sid]
   :files (delay {:files (into {} (for [[path {:keys [id]}] (mounts/walked-tree filesystem)
                                        :when (not (io/sensitive-name? path))]
                                    [(subs path 1) id]))
                  :read #(mfs/read-bytes filesystem (str "/" %))})
   :revision (fn [_] (refused! "What this repository was before cannot be read here, so ask without a comparison" {:reason :no-history}))})

(defn- source
  "The repository that `path` of the agent's filesystem is in."
  [{:keys [workspace-resolver filesystem-resolver]} path]
  (let [filesystem (filesystem-resolver)
        path (mfs/resolve filesystem (str (or path ".")))]
    (if-let [{:keys [mount system workspace filesystem check-read!]} (mounts/repository-at filesystem path)]
      (assoc (if workspace (of-repository workspace) (of-filesystem filesystem system))
             :root mount :check-read! check-read!)
      (if-let [{:keys [mount]} (mounts/owning-mount filesystem path)]
        (refused! (str mount " is not a repository") {:path path})
        (assoc (of-repository (workspace-resolver)) :root "/")))))

;; ---------------------------------------------------------------------------
;; Projects, whose indexes are kept for the next question

(def ^:private most-open
  "How many of them. What is read is told from what it was by its content, so all
   worlds of a repository share one, and another one for what follows values, so that a
   short question does not wait for a long one."
  8)

(defonce ^:private open-projects (atom []))

(defn- close! [{:keys [project]}] (.close ^java.io.Closeable project))

(defn- opened! [key]
  (locking open-projects
    (let [{:keys [^ReentrantLock lock] :as found}
          (or (some #(when (= key (:key %)) %) @open-projects)
              (let [now (atom nil)]
                {:key key :lock (ReentrantLock.) :now now
                 :project (project/of-files {:root "files"
                                             :files #(:files @(:files @now))
                                             :read #((:read @(:files @now)) %)
                                             :revision #((:revision @now) %)})}))
          others (remove #(= key (:key %)) @open-projects)
          [kept old] (split-at (dec (long most-open)) others)
          ;; One that answers a question stays until later.
          in-use (into [] (remove (fn [{:keys [^ReentrantLock lock] :as entry}]
                                    (when (.tryLock lock)
                                      (try (close! entry) true (finally (.unlock lock))))))
                       old)]
      (reset! open-projects (vec (concat [found] kept in-use)))
      found)))

(defn close-projects!
  "HOST ONLY: free the indexes that are kept."
  []
  (locking open-projects
    (doseq [{:keys [^ReentrantLock lock] :as entry} @open-projects]
      (.lock lock)
      (try (close! entry) (finally (.unlock lock))))
    (reset! open-projects [])))

(defn- holding [^ReentrantLock lock f]
  (.lock lock)
  (try (f) (finally (.unlock lock))))

;; Questions are answered on threads of the host. What they keep is for all rooms, so no
;; room is charged for it, and they go on when an evaluation gives up: whoever asks again
;; finds what is done by then.

(defn- threads [name]
  (reify ThreadFactory
    (newThread [_ f] (doto (Thread. ^Runnable f (str "dvergr-code-" name)) (.setDaemon true) (.setPriority Thread/MIN_PRIORITY)))))

(defonce ^:private workers
  ;; What follows values takes much memory, so there is one such question at a time.
  {:values (delay (Executors/newSingleThreadExecutor (threads "values")))
   :names (delay (Executors/newCachedThreadPool (threads "names")))})

(def ^:private patience-ms "How long an evaluation waits, which itself has a minute." 45000)
(def ^:private longest-ms (* 5 60 1000))

(defn- limits []
  (let [end (+ (System/currentTimeMillis) (long longest-ms))]
    {:cancel (reify clojure.lang.IDeref (deref [_] (< end (System/currentTimeMillis))))
     :most 60000000 :most-facts 5000000 :most-bytes 16000000}))

(defn- on-host [kind f]
  (let [answer (.submit ^ExecutorService @(workers kind) ^Callable (bound-fn* f))]
    (try (.get answer (long patience-ms) TimeUnit/MILLISECONDS)
         (catch TimeoutException _
           (refused! "This takes longer than an evaluation may. It goes on, so ask the same again in a while." {:reason :still-working}))
         (catch ExecutionException e
           (let [cause (.getCause e)]
             (if (:datahike/canceled (ex-data cause))
               (refused! "This takes too long here" {:reason :too-long})
               (throw cause)))))))

(defn- with-project
  "What `f` returns for the project of `source`."
  [{:keys [key] :as source} values? f]
  (let [kind (if values? :values :names)]
    (on-host kind
             (fn []
               (let [{:keys [lock now project] :as entry} (opened! [key kind])
                     answer (holding lock #(if (some (partial identical? entry) @open-projects)
                                             (try (reset! now source)
                                                  (binding [checks/*limits* (limits)] (f project))
                                                  (finally (reset! now nil)))
                                             ::closed))]
                 ;; It was closed for another one before this got the lock.
                 (if (= ::closed answer) (recur)
                     (do (when-let [check (:check-read! source)] (check)) answer)))))))

;; ---------------------------------------------------------------------------
;; Answers

(def ^:private most-rows 200)
(def ^:private longest-text 400)
(def ^:private longest-definition 8000)

(defn- excerpt [longest text]
  (if (and (string? text) (< (long longest) (count text))) (str (subs text 0 (dec (long longest))) "…") text))

(defn- answer
  "`rows` as plain data for an agent, with what to know about them."
  [{:keys [root]} {:keys [limit]} longest rows more]
  (let [limit (or limit most-rows)
        {:keys [light? unread unknown]} (meta rows)
        row (fn [row] (into {} (keep (fn [[k v]] (when (some? v) [k (if (#{:text :before :after} k) (excerpt longest v) v)]))) row))]
    (cond-> (merge {:root root :rows (mapv row (take limit rows))} more)
      (< (long limit) (count rows)) (assoc :more? true :count (count rows))
      light? (assoc :light? true)
      (seq unread) (assoc :unread (vec (take most-rows unread)))
      (seq unknown) (assoc :unknown (if (coll? unknown) (vec (take most-rows unknown)) unknown)))))

(defn- since-of [{:keys [since] :or {since "start"}}]
  (if (keyword? since) (name since) (str since)))

(defn- changed-files?
  "Whether a repository has other files than its world began with."
  [{:keys [files revision]}]
  (not= (:files @files) (:files (revision "start"))))

(defn- changed-source
  "The repository that questions about changes are about: that of `:in` or of the
   working directory. If nothing changed there but in another one, it is that one."
  [{:keys [filesystem-resolver] :as resolvers} {:keys [in]}]
  (let [here (source resolvers in)]
    (or (when-not (or in (changed-files? here))
          (some (fn [mount]
                  (try (let [there (source resolvers mount)] (when (changed-files? there) there))
                       ;; One that may not be read, or not what it was, has nothing to tell.
                       (catch Exception _ nil)))
                (remove #{(:root here)} (mounts/repositories (filesystem-resolver)))))
        here)))

(defn- questions [resolvers]
  (let [ask-about (fn [opts values? longest f & [more]]
                    (let [source ((if (:changes? opts) changed-source #(source %1 (:in %2))) resolvers opts)]
                      (with-project source values?
                        (fn [project]
                          (let [rows (f project)]
                            (answer source opts longest rows (when more (more rows))))))))
        rows-of (fn [f] (fn [project] (let [rows (f project)] (with-meta (vec rows) (meta rows)))))
        by-name (fn [f longest keys]
                  (fn [name & [opts]]
                    (ask-about opts false longest (rows-of #(with-meta (mapv (fn [row] (select-keys row keys)) (f % (if (keyword? name) name (str name)))) nil)))))
        change (juxt :change :path :name)]
    {'definitions (by-name project/definitions longest-definition [:path :line :kind :name :text])
     'uses (by-name project/uses longest-text [:path :line :kind :name :text])
     'impact (fn [name & [opts]]
               (ask-about opts false longest-text
                          (rows-of #(let [rows (project/impact % (if (keyword? name) name (str name)))]
                                      (with-meta (map (fn [row] (select-keys row [:path :line :kind :name :distance :text])) rows) (meta rows))))))
     'changed (fn [& [opts]]
                (ask-about (assoc opts :changes? true) false longest-text
                           (rows-of #(sort-by (comp vec (partial map str) change)
                                              (map (fn [row] (select-keys row [:change :path :line :from :kind :name :before :after]))
                                                   (project/changed % (since-of opts)))))))
     'affected (fn [& [opts]]
                 (ask-about (assoc opts :changes? true) false longest-text
                            (rows-of #(let [rows (project/affected % (since-of opts) (select-keys opts [:tests?]))]
                                        (with-meta (map (fn [row] (select-keys row [:path :line :kind :name :distance])) rows) (meta rows))))))
     'check (fn [& [opts]]
              (ask-about (assoc opts :changes? (not (:all? opts))) true longest-text
                         #(project/check % (when-not (:all? opts) (since-of opts)) (select-keys opts [:tests? :python?]))
                         (fn [rows] {:checks (into (sorted-map) (map (fn [check] [check (get-in (meta rows) [:checks check :about])])) (set (map :check rows)))})))
     'ask (fn [question & [inputs opts]]
            (ask-about opts true longest-text #(project/ask % question inputs (select-keys opts [:tests? :python?]))))
     'questions (fn [] (update-vals project/questions #(select-keys % [:about :in])))
     'checks (fn [& [opts]]
               (with-project (source resolvers (:in opts)) true
                 #(update-vals (project/checks % (select-keys opts [:python?])) :about)))
     'facts (fn [path & [opts]]
              (let [filesystem ((:filesystem-resolver resolvers))
                    path (mfs/resolve filesystem (str path))
                    {:keys [root] :as source} (source resolvers path)
                    inside (str/replace (subs path (if (= "/" root) 0 (count root))) #"^/+" "")]
                (with-project source true
                  #(let [facts (project/facts % inside) limit (or (:limit opts) 1000)]
                     (cond-> {:root root :rows (vec (take limit facts))}
                       (< (long limit) (count facts)) (assoc :more? true :count (count facts)))))))}))

(defn- question
  "`f` as an effect that reads, on the thread of an evaluation."
  [effects op f]
  (fn [& args]
    (host/refuse-in-body! (str "code/" op) {})
    (effects/perform! effects {:effect :git/read :resource {:op (keyword "code" (str op))}}
                      #(apply f args))))

(defn add-code-ns!
  "Expose the questions about code as `code` in SCI. `:workspace-resolver` and
   `:filesystem-resolver` return the workspace of the selected world and the agent's
   view of its files; without them every question refuses."
  [sci-ctx & {:keys [effects workspace-resolver filesystem-resolver]}]
  (let [resolvers {:workspace-resolver workspace-resolver :filesystem-resolver filesystem-resolver}
        functions (if (and workspace-resolver filesystem-resolver)
                    (into {} (map (fn [[op f]] [op (question effects op f)])) (questions resolvers))
                    (update-vals (questions resolvers)
                                 (constantly (fn [& _] (refused! "code needs a room workspace" {:reason :no-room-workspace})))))]
    (sci/add-namespace!
     sci-ctx 'code
     (doc/with-docs
       functions
       '{definitions [([name] [name {:keys [in limit]}]) "Where a name such as \"shop.price/total\", :order/id or \"README.md#Usage\" is defined, with its text, in YOUR files as they are now. Answers are maps with :rows; :root is where their paths begin. `in` is a path in another repository than the one of the working directory."]
         uses [([name] [name {:keys [in limit]}]) "What refers to a name, in code and documents."]
         impact [([name] [name {:keys [in limit]}]) "What a change of a name may affect, also through others; :distance 1 uses it directly."]
         changed [([] [{:keys [since in limit]}]) "The definitions YOU changed since this world began, in the repository of the working directory or else in the one where you did, see :root; {:since \"HEAD\"} for what is not committed, or another revision."]
         affected [([] [{:keys [tests? since in limit]}]) "What your changes may affect; with {:tests? true} the tests to run."]
         check [([] [{:keys [since all? tests? python? in limit]}]) "What checks find that was not there before your changes. The first time can take minutes: ask again if it says so. Values from outside that reach a shell, a path or a query, wrong arities, unused private definitions, … {:all? true} for everything."]
         checks [([] [{:keys [python? in]}]) "The checks and what each is about. A repository can add its own in lesart.edn."]
         ask [([question] [question inputs] [question inputs {:keys [tests? python? in limit]}]) "One of (code/questions) by its name, as in (code/ask :callers \"shop.price/total\"), or a Datalog query of your own over what the Clojure code does, with `:in $ %` and `inputs`."]
         questions [([]) "The questions that `ask` knows, what each is about and which inputs it takes."]
         facts [([path] [path {:keys [limit]}]) "The facts of one Clojure file, [entity attribute value]: look here before you write a query for `ask`."]}))))
