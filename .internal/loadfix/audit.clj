;; Run from the worktree root with bb .internal/loadfix/audit.clj.
;; Optional first arg selects a snapshot root. Pass --inventory to show the
;; original tree's findings without failing on unconverted calls.
(require '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[rewrite-clj.zip :as z])

(def optional
  {'clj-kondo.core "Linting is supplied by the :dev alias."
   'dvergr.intake.mail "Requires alias-only Briefkasten and clojure-mail."
   'dvergr.tui.app "Requires alias-only spindel-tui."
   'dvergr.web.server "Requires alias-only Reitit and Nextjournal Markdown."
   'is.simm.model.morphism "External simmis integration with a built-in fallback."
   'org.replikativ.briefkasten.core "IMAP mirror supplied by mail-enabled aliases."
   'pretrained.asr.moonshine "Optional local ASR provider and model."
   'reitit.swagger-ui "Opt-in Swagger UI, separate from the web aliases."})

(def dynamic
  {['dvergr.principal 'resolve! 'x] "Configured authorizer symbol."
   ['dvergr.sandbox.deps 'require! 'ns-sym] "Allowlisted or approved host library mirrored into SCI."
   ['dvergr.sandbox.extensions 'resolve! 'f] "Registered extension callback captured for an interpreter."
   ['dvergr.sandbox.extensions 'resolve! 'install] "Registered extension installation callback."
   ['dvergr.sandbox.extensions 'resolve! 'release] "Registered extension release callback."})

(defn children [loc]
  (take-while some? (iterate z/right (z/down loc))))

(defn head [loc]
  (when (= :list (z/tag loc))
    (some-> loc z/down z/string symbol)))

(defn executable-forms [loc]
  (let [op (head loc)]
    (when-not (or (#{:quote :syntax-quote :uneval} (z/tag loc))
                  (#{'ns 'comment 'clojure.core/comment 'quote} op))
      (cons loc (mapcat executable-forms (children loc))))))

(defn libspecs [spec]
  (cond
    (symbol? spec) [spec]
    (some #{:as-alias} (rest spec)) []
    (vector? spec) [(first spec)]
    :else (map #(symbol (str (first spec) "." %)) (mapcat libspecs (rest spec)))))

(defn quoted [arg]
  (when (and (seq? arg) (= 'quote (first arg)))
    (second arg)))

(defn read-source [f]
  (let [locs (take-while some? (iterate z/right (z/of-string (slurp f) {:track-position? true})))
        [_ lib & body] (z/sexpr (first (filter #(= 'ns (head %)) locs)))
        specs (mapcat rest (filter #(and (seq? %) (#{:require :use} (first %))) body))
        loader (some (fn [[lib :as spec]]
                       (when (= 'dvergr.substrate.load lib)
                         (second (drop-while #(not= :as %) spec))))
                     (filter vector? specs))
        registrants (when (= 'dvergr.tools lib)
                      (some (fn [loc]
                              (when (and (= 'def (head loc))
                                         (str/includes? (z/string (second (children loc)))
                                                        "self-registering-namespaces"))
                                (quoted (z/sexpr (last (children loc))))))
                            locs))]
    [lib {:file f :deps (into #{} (mapcat libspecs) specs)
          :loader loader :registrants registrants :forms (mapcat executable-forms locs)}]))

(defn path [graph source destination]
  (loop [pending (conj clojure.lang.PersistentQueue/EMPTY [source]), seen #{source}]
    (when-let [chain (peek pending)]
      (if (= (peek chain) destination)
        chain
        (let [next (remove seen (sort (graph (peek chain))))]
          (recur (into (pop pending) (map #(conj chain %) next)) (into seen next)))))))

(defn resolver-target [arg]
  (let [lit (quoted arg)]
    (cond
      (qualified-symbol? lit) (symbol (namespace lit))
      (and (seq? arg) (= 'symbol (first arg)) (string? (second arg)))
      (symbol (second arg)))))

(defn targets [registrants op args]
  (if (= 'resolve! op)
    [(or (resolver-target (first args)) [:dynamic (first args)])]
    (mapcat (fn [arg]
              (cond
                (quoted arg) (libspecs (quoted arg))
                (and (seq registrants) (= arg 'n))
                ;; The one loop over a closed list of self-registering tools.
                registrants
                (keyword? arg) []
                :else [[:dynamic arg]]))
            args)))

(defn calls [lib {:keys [file loader registrants forms]}]
  (for [loc forms
        :let [op (head loc)
              normalized (cond
                           (#{'requiring-resolve 'clojure.core/requiring-resolve} op) 'resolve!
                           (#{'require 'clojure.core/require} op) 'require!
                           (and op (= (namespace op) (some-> loader str))
                                (#{"require!" "resolve!"} (name op)) loader) (symbol (name op)))]
        :when normalized
        :let [args (map z/sexpr (rest (children loc)))
              [line col] (z/position loc)]
        target (targets registrants normalized args)]
    {:ns lib :target target :op normalized :file (str file) :line line :col col
     :unsafe (boolean (#{'require 'clojure.core/require
                        'requiring-resolve 'clojure.core/requiring-resolve} op))}))

(defn classify [graph {:keys [ns target op] :as call}]
  (let [description (cond
                      (vector? target)
                      (if-let [why (dynamic [ns op (second target)])]
                        {:kind :dynamic :reason why}
                        {:kind :unknown-target})

                      ((get graph ns) target) {:kind :already-static}
                      (optional target) {:kind :optional :reason (optional target)}
                      :else (if-let [back (path graph target ns)]
                              {:kind :cycle :path back}
                              {:kind :static-ok}))]
    (merge call description)))

(let [root (or (first (remove #{"--inventory"} *command-line-args*)) ".")
      files (mapcat #(file-seq (io/file root %)) ["src" "src-clients"])
      sources (into {} (map read-source) (filter #(re-find #"\.cljc?$" (.getName %)) files))
      graph (into {} (map (fn [[lib {:keys [deps]}]] [lib deps])) sources)
      sites (vec (for [[lib decl] sources, call (calls lib decl)] (classify graph call)))
      pairs (group-by (juxt :ns :target) sites)
      cycle-libs (filter (fn [[lib deps]] (some #(path graph % lib) deps)) graph)
      pending (remove #(and (not (:unsafe %)) (#{:cycle :optional :dynamic} (:kind %))) sites)]
  (println "Namespaces" (count graph) "with static cycles" (count cycle-libs))
  (doseq [[kind entries] (sort (group-by :kind sites))]
    (println kind "pairs" (count (group-by (juxt :ns :target) entries)) "sites" (count entries)))
  (println "Unsafe calls" (count (filter :unsafe sites)))
  (doseq [[[lib target] entries] (sort-by (comp pr-str first) pairs)
          :let [{:keys [kind path reason]} (first entries)]]
    (println (name kind) lib "->" (pr-str target) (count entries)
             (if path (str/join " -> " path) reason))
    (when-not (#{:cycle :optional :dynamic} kind)
      (doseq [{:keys [file line col]} entries] (println " " (str file ":" line ":" col)))))
  (when (and (not (some #{"--inventory"} *command-line-args*))
             (or (seq cycle-libs) (seq pending)))
    (System/exit 1)))
