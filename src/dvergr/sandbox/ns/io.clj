(ns dvergr.sandbox.ns.io
  "SCI injectors — the I/O surface (security-sensitive): file, fs (path-safe +
   audited), proc (capability-gated), git (worktree-scoped), env, http
   (domain-policy gated), bash (muschel), process (monitoring). Includes the
   path/domain safety policies. Split out of dvergr.sandbox (Phase 4)."
  (:require [dvergr.runtime.host :as host]
            [dvergr.substrate.load :as load]
            [sci.core :as sci]
            [clojure.string :as str]
            [jsonista.core :as j]
            [babashka.fs :as fs]
            [muschel.fs :as mfs]
            [dvergr.effects :as effects]
            [dvergr.io.acquisition :as acquisition]
            [dvergr.io.binary :as binary]
            [dvergr.io.archive :as archive]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.sandbox.ns.doc :as doc]
            [dvergr.sandbox.ns.fs :as sandbox-fs]
            [dvergr.media.doc :as media-doc]
            [dvergr.media.vision :as vision]
            [dvergr.sandbox.model-grant :as model-grant]
            [dvergr.sandbox.mounts :as mounts]
            [dvergr.substrate.geschichte :as geschichte]
            [dvergr.system.rooms :as sys-rooms]
            [geschichte.ignore :as ignore]
            [geschichte.repo :as repo]
            [babashka.http-client :as http]
            [dvergr.http :as dvergr-http]
            [clojure.walk :as walk])
  (:import [java.io File InputStream]
           [java.net URL URLEncoder]))

(declare fs-safe-resolve parse-porcelain-status parse-git-log git-log-format)

(defn install-http-fixture!
  "Host-only world setup: install an immutable offline capability in world `w`
   before constructing candidate interpreters. Forks inherit it; it is not a
   durable function serialization scheme. Reconstruct via WorldSetup.
   Existing interpreters retain their installed transport. env contains dummy,
   non-secret configuration for the simulated service."
  [w {:keys [id transport env] :as fixture}]
  (when-not (and (uuid? id) (fn? transport) (map? env)
                 (every? string? (concat (keys env) (vals env))))
    (throw (ex-info "Invalid host HTTP fixture" {})))
  (spindel/swap-world! w assoc ::http-fixture fixture)
  id)

(defn- fx
  "Perform one effect through the sandbox's boundary (`dvergr.effects`)."
  ([boundary kind resource f] (effects/perform! boundary {:effect kind :resource resource} f))
  ([boundary kind resource result-of f]
   (effects/perform! boundary {:effect kind :resource resource :result-of result-of} f)))

(defn- sized-write-fx
  "Perform a write of `content`: its size in bytes is part of the effect, what a
   quota counts."
  [boundary resource content f]
  (effects/perform! boundary {:effect :fs/write :resource resource :result-of (constantly (str content))
                              :bytes (alength (.getBytes (str content) "UTF-8"))}
                    f))

(defn sensitive-path-policy
  "Throw if path matches known-sensitive OS path patterns.
   Call this synchronously before opening a file.

   The pattern MUST stay on one line. A Clojure regex literal is NOT
   whitespace-insensitive (no `(?x)`), so a newline+indentation inside the
   alternation becomes part of an alternative: when this was wrapped across
   three lines, `/etc/sudoers` and `~/.gcloud/` silently required a leading
   `\\n<spaces>` to match and so were never blocked at all — a dead branch that
   read as covered. Keep it flat.

   `.git` is on it because a repository's config and hooks are host command
   execution for whoever runs git there next (`diff.external`, a `clean`
   filter, a `pre-commit` hook); a path through `.git` is never workspace
   content. The home's credentials (`local-token`, the legacy
   `mcp/http-token`, `jwt-secret`) and its MCP socket (in the home, or the
   runtime/tmp fallback `…/dvergr[-<uid>]/<hash>.sock`) are on it too: a
   sandbox that reads one acts as the owner."
  [path]
  (when (and path
             (re-find #"(?i)(\.ssh[/\\]|\.gnupg[/\\]|/etc/shadow|/etc/passwd|/etc/sudoers|/proc/|/sys/|\.aws[/\\]|\.azure[/\\]|\.gcloud[/\\]|/run/secrets|\.env$|\.env\.|(^|[/\\])\.git([/\\]|$)|(^|[/\\])local-token$|(^|[/\\])http-token$|(^|[/\\])jwt-secret$|(^|[/\\])mcp\.sock$|[/\\]dvergr(-[^/\\]+)?[/\\][0-9a-f]{16}\.sock$)"
                      path))
    (throw (ex-info "Access denied: sensitive path" {:path path}))))

(defn- domain-allows?
  "True if `url` is exactly an allowed origin or a path under it. Anchored so
   that an allowed `https://api.github.com` does NOT match the look-alike
   `https://api.github.com.attacker.com` (a bare prefix check would)."
  [allowed-domains url]
  (some (fn [d]
          (or (= url d)
              (str/starts-with? url (str d "/"))))
        allowed-domains))

(defn make-domain-policy
  "Return a policy fn that throws when url is not an allowed domain (exact origin
   or a path under it — see `domain-allows?`). An empty or nil allowed-domains
   set permits all domains (open)."
  [allowed-domains]
  (when (seq allowed-domains)
    (fn [url]
      (when-not (domain-allows? allowed-domains url)
        (throw (ex-info "HTTP request to unauthorized domain"
                        {:url url :allowed allowed-domains}))))))

;; ===========================================================================
;; Boundary secret injection (doc/effects.md, section Secrets at the boundary)
;;
;; An agent USES an API key without ever SEEING it: `env/get` returns an opaque
;; PLACEHOLDER; the gated HTTP egress (`do-request`) substitutes the real value
;; only just before the bytes leave — bound to a destination + slot — and scrubs
;; any reflected value out of the response. The real value lives ONLY in this
;; host-side registry (closed over the ns injectors, never an SCI value) and
;; transiently inside `do-request`. Single-point substitution ⇒ single-point
;; scrub is complete (the agent never holds plaintext to leak elsewhere).
;; ===========================================================================

(defn- b64 ^String [^String s]
  (.encodeToString (java.util.Base64/getEncoder) (.getBytes s "UTF-8")))

(defn build-secret-registry
  "Host-side secret registry from config `specs` — NEVER exposed to SCI. Each spec:
     {:name  <logical lookup name; what `env/get` is called with>
      :value <literal>      ; OR
      :env   <ENV_VAR>      ; resolved via System/getenv
      :basic-auth <[user pass]>  ; pre-encodes Authorization: Basic base64(user:pass),
                                  ; for intakes that send HTTP Basic (the placeholder
                                  ; then stands for the whole base64 credential, since
                                  ; the agent can't base64 a placeholder usefully)
      :allowed-domains   [..]
      :allowed-locations [:header :query]  ; default [:header :query]; add :body to allow
      :header-names      [\"X-Subscription-Token\"]}
   The CALLER (config/secret-specs) resolves any config-path → :value/:basic-auth
   first, so this fn only sees literals + :env. Skips specs whose value is
   unset/blank. Keyed by `:name` (fallback `:env`). Returns {} for nil/empty specs."
  [specs]
  (into {}
        (for [{:keys [name env value basic-auth allowed-domains allowed-locations header-names]} specs
              ;; KEY = the string the intake passes to `(env/get …)` — the env-var
              ;; name when there is one, else the chosen `:name` (config/basic-auth
              ;; sources still get a stable lookup key).
              :let [k (or env name)
                    v (cond
                        basic-auth (let [[u p] basic-auth]
                                     ;; Basic-auth: the secret may be in either slot
                                     ;; (zulip = email:KEY, companies-house = KEY:).
                                     ;; Encode iff at least one slot is set.
                                     (when (some (complement str/blank?) basic-auth)
                                       (b64 (str u ":" p))))
                        (not (str/blank? value)) value
                        env        (System/getenv env))]
              :when (and k (not (str/blank? v)))]
          [k {:placeholder       (str "@@secret:" k "@@")
              :value             v
              :allowed-domains   (set allowed-domains)
              :allowed-locations (set (map keyword (or (seq allowed-locations) [:header :query])))
              :header-names      (set header-names)}])))

(defn- contains-ph? [placeholder v]
  (and (string? v) (str/includes? v placeholder)))

(defn- substitute-one
  "Replace `spec`'s placeholder with its real value in `opts` (headers/query/body),
   enforcing the secret's domain + slot policy. Throws on ANY violation (never
   strip-and-send). Audits placeholder slots (never values). Returns rewritten opts."
  [effects url opts {:keys [placeholder value allowed-domains allowed-locations header-names]}]
  (let [hit-header (some (fn [[_ v]] (contains-ph? placeholder v)) (:headers opts))
        hit-query  (some (fn [[_ v]] (contains-ph? placeholder v)) (:query-params opts))
        hit-body   (contains-ph? placeholder (:body opts))]
    (if-not (or hit-header hit-query hit-body)
      opts
      (do
        (when (and (seq allowed-domains) (not (domain-allows? allowed-domains url)))
          (effects/note! effects :http/secret-denied {:reason :domain :url url})
          (throw (ex-info "secret not permitted for this destination"
                          {:muschel/denied true :url url :allowed allowed-domains})))
        (cond-> opts
          hit-header
          (update :headers
                  (fn [hs]
                    (reduce-kv
                     (fn [m k v]
                       (if (contains-ph? placeholder v)
                         (do (when-not (and (contains? allowed-locations :header)
                                            (or (empty? header-names) (contains? header-names k)))
                               (throw (ex-info "secret not permitted in this header"
                                               {:muschel/denied true :header k})))
                             (effects/note! effects :http/secret-injected {:slot [:header k]})
                             (assoc m k (str/replace v placeholder value)))
                         (assoc m k v)))
                     {} hs)))
          hit-query
          (update :query-params
                  (fn [qs]
                    (when-not (contains? allowed-locations :query)
                      (throw (ex-info "secret not permitted in query" {:muschel/denied true})))
                    (effects/note! effects :http/secret-injected {:slot :query})
                    (reduce-kv (fn [m k v]
                                 (assoc m k (if (contains-ph? placeholder v)
                                              (str/replace v placeholder value) v)))
                               {} qs)))
          hit-body
          (as-> o
                (do (when-not (contains? allowed-locations :body)
                      (throw (ex-info "secret not permitted in body" {:muschel/denied true})))
                    (effects/note! effects :http/secret-injected {:slot :body})
                    (update o :body str/replace placeholder value))))))))

(defn- substitute-secrets!
  "Apply every registry secret's substitution to `opts`. Throws on policy violation."
  [secrets effects url opts]
  (reduce (fn [o [_ spec]] (substitute-one effects url o spec)) opts (or secrets {})))

(defn- scrub-response
  "Re-mask any real secret value reflected in the response body/headers back to its
   placeholder before it reaches SCI — the only re-entry path for the plaintext."
  [secrets resp]
  (if (empty? secrets)
    resp
    (let [pairs (keep (fn [[_ {:keys [value placeholder]}]] (when value [value placeholder])) secrets)
          scrub (fn [s] (if (string? s)
                          (reduce (fn [s [v ph]] (str/replace s v ph)) s pairs)
                          s))]
      ;; Replacing a reflected value would corrupt an archive. Refuse direct
      ;; byte reflections instead. This does not detect encoded/compressed data.
      (when (and (bytes? (:body resp))
                 (some (fn [[value _]]
                         (binary/contains-bytes? (:body resp) (.getBytes ^String value "UTF-8"))) pairs))
        (throw (ex-info "Binary HTTP response reflects a configured secret"
                        {:type ::binary-secret-reflection})))
      (-> resp
          (update :body scrub)
          (update :headers (fn [hs] (into {} (map (fn [[k v]] [k (scrub v)]) hs))))))))

(defn- internal-address?
  "Loopback, link-local, private, wildcard, multicast — plus the two private
   ranges `InetAddress` does not call site-local: IPv6 unique-local fc00::/7
   (RFC 4193) and IPv4 shared address space 100.64.0.0/10 (RFC 6598, used for
   cloud VPC and pod-network services, e.g. a metadata endpoint at
   100.100.100.200)."
  [^java.net.InetAddress addr]
  (let [b (.getAddress addr)]
    (or (.isLoopbackAddress addr) (.isLinkLocalAddress addr)
        (.isSiteLocalAddress addr) (.isAnyLocalAddress addr)
        (.isMulticastAddress addr)
        (and (instance? java.net.Inet6Address addr)
             (= 0xfc (bit-and (aget b 0) 0xfe)))
        (and (instance? java.net.Inet4Address addr)
             (= 100 (bit-and (aget b 0) 0xff))
             (= 0x40 (bit-and (aget b 1) 0xc0)))
        (let [h (.getHostAddress addr)]
          (or (str/starts-with? h "169.254.")          ; link-local / cloud metadata
              (str/starts-with? h "127.")
              (str/starts-with? h "0."))))))

(defn ssrf-guard!
  "Reject non-http(s) schemes and any URL whose host resolves to a loopback /
   private / link-local / cloud-metadata (169.254.169.254) address — even when
   the per-agent domain allowlist is open. Blocks SSRF to internal services. Public
   hosts pass. (Does NOT re-check across redirects — a residual; see security audit
   H1. For full containment run the daemon network-namespaced.)"
  [url]
  (let [uri    (java.net.URI. (str url))
        scheme (some-> (.getScheme uri) str/lower-case)
        host   (.getHost uri)]
    (when-not (#{"http" "https"} scheme)
      (throw (ex-info "HTTP scheme not allowed (only http/https)" {:url url :scheme scheme})))
    (when (str/blank? host)
      (throw (ex-info "HTTP url has no resolvable host" {:url url})))
    (doseq [^java.net.InetAddress addr (java.net.InetAddress/getAllByName host)]
      (when (internal-address? addr)
        (throw (ex-info "HTTP request to internal/loopback address blocked (SSRF)"
                        {:url url :resolved (.getHostAddress addr)}))))))

(defn- binary-fs-functions
  "Adapter operations below must resolve/check paths on every invocation.
   No streams or host path objects cross into the interpreter."
  [effects {:keys [read! write! mkdir! stat!]}]
  (letfn [(read-bytes [p]
            (fx effects :fs/read {:path (str p) :as :bytes} #(read! p)))
          (stat [p] (fx effects :fs/stat {:path (str p)} #(stat! p)))
          (mkdir [p]
            (fx effects :fs/mkdir {:path (str p)} #(mkdir! p)))
          (write-bytes [p data opts no-overwrite?]
            (when-not (and (bytes? data) (<= (alength ^bytes data) binary/max-bytes))
              (throw (ex-info "write-bytes requires a bounded byte array" {})))
            (when-not (and (or (nil? opts) (map? opts))
                           (every? #{:append} (keys opts))
                           (or (not (contains? opts :append)) (boolean? (:append opts))))
              (throw (ex-info "Unsupported write-bytes options; only :append is supported" {})))
            (let [data (aclone ^bytes data)]
              (effects/perform!
               effects {:effect :fs/write :resource {:path (str p) :as :bytes :append (boolean (:append opts))}
                        :bytes (alength ^bytes data) :result-of (constantly data)}
               #(do
                  (when (and no-overwrite? (stat! p))
                    (throw (ex-info "ZIP destination already exists" {:path (str p)})))
                  (write! p data (boolean (:append opts)))))))
          (unzip [source target opts]
            (let [opts (archive/options opts)
                  ;; read! returns one fresh bounded value. Never reopen source
                  ;; between preflight and extraction, or hand these bytes to SCI.
                  data (read-bytes source)
                  target (str/replace (str target) #"/+$" "")
                  path #(str (if (str/blank? target) "/" (str target "/")) %)
                  check! (fn [name dir?]
                           (let [p (path name) existing (stat p)]
                             (when (and existing
                                        (not (and dir? (= :dir (:type existing))))
                                        (not (and (not dir?) (:replace-existing opts)
                                                  (= :file (:type existing)))))
                               (throw (ex-info "ZIP destination already exists or has wrong type" {:path p})))
                             (doseq [parent (take-while #(not (str/blank? %))
                                                        (rest (iterate #(str/replace % #"/?[^/]+$" "") p)))]
                               (when-let [s (stat parent)]
                                 (when-not (= :dir (:type s))
                                   (throw (ex-info "ZIP destination parent is not a directory" {:path parent})))))))
                  target (if (str/blank? target) "/" target)]
              (archive/with-zip
                data
                (fn [zip]
                  (let [entries (archive/preflight zip opts check!)]
                    (mkdir target)
                    (archive/extract! zip entries #(mkdir (path %))
                                      #(write-bytes (path %1) %2 nil (not (:replace-existing opts))))
                    target)))))]
    (doc/with-docs
      {'read-all-bytes read-bytes
       'write-bytes (fn
                      ([p data] (write-bytes p data nil false))
                      ([p data opts] (write-bytes p data opts false)))
       'unzip (fn
                ([source] (unzip source "." nil))
                ([source target] (unzip source target nil))
                ([source target opts] (unzip source target opts)))}
      '{read-all-bytes [([path]) "Read a file as exact bytes, at most 128 MiB, in the current world. Return a summary, not the bytes, from your tool call."]
        write-bytes [([path bytes] [path bytes opts]) "Write exact bytes in the current world; creates parents. Only {:append boolean} is supported. Governed by file permissions and byte quotas."]
        unzip [([source] [source target] [source target opts]) "Extract a ZIP in the current world. Preflights paths, CRC and expansion limits before writing; refuses existing files unless :replace-existing true. Optional :extract-fn receives {:name string :size int} for files (no host ZipEntry); false excludes a file, but all entries still count toward size/CRC limits. Options :max-entry-bytes (64MiB), :max-total-bytes (512MiB), :max-entries (10000) may lower hard ceilings. An I/O/permission failure during writing may leave partial output; use a proposal for discardable changes."]})))

(defn- add-physical-fs-ns!
  "Expose rich filesystem operations as 'fs namespace in SCI.

   Backed by babashka.fs. All user-supplied paths are canonicalised via
   File.getCanonicalFile before use, which resolves '..' components and follows
   symlinks.  Any path that resolves outside base-path throws immediately.
   Sensitive OS path patterns (/etc/passwd, .ssh/, .env, etc.) are also blocked.

   :base-path  - explicit absolute root for all relative path resolution
   :effects    - boundary fn (`dvergr.effects/boundary-resolver`); every op is an effect
   :check-physical-access! - optional guard called before resolving a host path

   Usage in SCI:
     (require '[fs])
     (fs/ls \"src\")
     ;; => [{:name \"core.clj\" :path \"/abs/src/core.clj\" :type :file :size 1234 :modified \"...\"}]
     (fs/ls \"src\" \"*.clj\")
     (fs/glob \"**/*.clj\")
     (fs/stat \"src/core.clj\")    ; => {:path :type :size :modified}
     (fs/mkdir \"new/nested/dir\")
     (fs/delete \"tmp/scratch.clj\")
     (fs/move \"old.clj\" \"new.clj\")
     (fs/copy \"src.clj\" \"dst.clj\")
     (fs/read \"src/core.clj\")
     (fs/write \"src/out.clj\" content)"
  [sci-ctx & {:keys [base-path effects check-physical-access!]}]
  (let [base-canonical (some-> base-path str java.io.File. .getCanonicalFile)
        ;; Path-clamp every user path: canonical check + sensitive-path guard.
        ;; The policy is checked on the path as written AND on where it
        ;; resolves: a symlink `alias -> .git` must not make `alias/config`
        ;; writable.
        sr             (fn [p]
                         (when-not base-canonical
                           (throw (ex-info "Filesystem operations need a room workspace or a host-provided directory"
                                           {:type ::no-room-workspace
                                            :muschel/denied true})))
                         (when check-physical-access! (check-physical-access!))
                         (let [ps (str p)]
                           (sensitive-path-policy ps)
                           (doto (fs-safe-resolve base-canonical ps)
                             (-> str sensitive-path-policy))))
        ;; Relativize a resolved (absolute) path back to a workspace-relative
        ;; string, so agents never see the real `.dvergr/systems/<uuid>/…`
        ;; location — and get paths they can pass straight back to fs/slurp
        ;; (which re-resolve via sr). The workspace root itself → ".".
        base-str       (some-> base-canonical .getCanonicalPath)
        ;; Anything resolving OUTSIDE the workspace (fs/parent of the root,
        ;; a symlink whose target escapes base) → nil, NEVER the raw host
        ;; path — leaking `.dvergr/systems/<uuid>/…` is the bug this guards,
        ;; and such a path can't be fed back through `sr` anyway. Callers
        ;; drop nils (listings) or propagate them (parent of root → nil).
        rel            (fn [p] (let [pc (.getCanonicalPath (java.io.File. (str p)))]
                                 (cond
                                   (= pc base-str) "."
                                   (.startsWith pc (str base-str java.io.File/separator))
                                   (subs pc (inc (count base-str)))
                                   :else nil)))
        bb-parent      fs/parent
        bb-create-dirs fs/create-dirs
        ;; Receipts name the path as the code gave it, never the host path;
        ;; resolution and containment run inside the effect, so a refused
        ;; path is receipted too.
        mkdir          (fn [p] (fx effects :fs/mkdir {:path (str p)}
                                   #(let [f (sr p)] (bb-create-dirs f) (rel f))))
        del            (fn [bb] (fn [p] (fx effects :fs/delete {:path (str p)} #(bb (sr p)))))
        ;; A tree copy reads and writes every path under its roots, not just
        ;; the roots: a symlink inside the source can point out of the
        ;; workspace, and one inside the destination (`alias -> .git`) can
        ;; redirect a write. Each entry is clamped on both sides; symlinked
        ;; directories are checked, not descended (no cycles).
        check-tree!    (fn [a b]
                         (let [fa (sr a)]
                           (when (.isDirectory fa)
                             (loop [pending (vec (.listFiles fa))]
                               (when-let [^java.io.File f (peek pending)]
                                 (let [r (str (.relativize (.toPath fa) (.toPath f)))]
                                   (sr (str a "/" r))
                                   (sr (str b "/" r))
                                   (recur (into (pop pending)
                                                (when (and (.isDirectory f)
                                                           (not (java.nio.file.Files/isSymbolicLink (.toPath f))))
                                                  (.listFiles f))))))))))
        ;; A recursive delete or a move takes everything under its root along:
        ;; refuse when anything under it is sensitive (`.git`, `.env`, …).
        check-descendants! (fn [a]
                             (let [fa (sr a)]
                               (when (.isDirectory fa)
                                 (loop [pending (vec (.listFiles fa))]
                                   (when-let [^java.io.File f (peek pending)]
                                     (let [p (str a "/" (.relativize (.toPath fa) (.toPath f)))
                                           link? (java.nio.file.Files/isSymbolicLink (.toPath f))]
                                       ;; a symlink is deleted or moved itself, not
                                       ;; its target: judge it by its name
                                       (if link? (sensitive-path-policy p) (sr p))
                                       (recur (into (pop pending)
                                                    (when (and (.isDirectory f) (not link?))
                                                      (.listFiles f))))))))))
        cpmv           (fn [op bb & [tree?]]
                         (fn [a b & m] (fx effects op {:src (str a) :dst (str b)}
                                           #(let [fa (sr a) fb (sr b)]
                                              (case tree?
                                                :copy (check-tree! a b)
                                                :move (do (check-descendants! a) (check-tree! a b))
                                                nil)
                                              (apply bb fa fb m) (rel fb)))))
        pred           (fn [bb] (fn [p] (fx effects :fs/stat {:path (str p)} #(bb (sr p)))))]
    ;; babashka.fs with every path clamped to base-path; `sandbox-fs/complete`
    ;; adds the functions that need no file access of their own.
    (sci/add-namespace! sci-ctx 'babashka.fs
                        (sandbox-fs/complete
                         (merge {'list-dir           (fn [d]
                                                       (fx effects :fs/list {:path (str d)}
                                                           #(into [] (keep rel) (fs/list-dir (sr d)))))
                                 'executable?        (pred fs/executable?)
                                 'writable?          (pred fs/writable?)
                         ;; 1-arg is pattern-only (root = workspace root) — the
                         ;; form an LLM reaches for, `(fs/glob "**/*.clj")`.
                         ;; babashka.fs/glob is root-first, so the raw 1-arg call
                         ;; is an arity error; SCI ≤0.13 silently nil-padded it
                         ;; and ≥0.14 (correctly) rejects it, so spell the arity
                         ;; out rather than rely on that leniency. (The virtual
                         ;; adapter below already carries the same 1-arg form.)
                                 'glob               (fn
                                                       ([pat] (fx effects :fs/list {:path "." :glob (str pat)}
                                                                  #(into [] (keep rel) (fs/glob (sr ".") pat))))
                                                       ([d pat & more] (fx effects :fs/list {:path (str d) :glob (str pat)}
                                                                           #(into [] (keep rel) (apply fs/glob (sr d) pat more)))))
                                 'exists?            (pred fs/exists?)
                                 'directory?         (pred fs/directory?)
                                 'regular-file?      (pred fs/regular-file?)
                                 'sym-link?          (pred fs/sym-link?)
                                 'size               (pred fs/size)
                                 'last-modified-time (fn [p] (fx effects :fs/stat {:path (str p)}
                                                                 #(str (fs/last-modified-time (sr p)))))
                                 'create-dir         mkdir
                                 'create-dirs        mkdir
                                 'delete             (del fs/delete)
                                 'delete-if-exists   (del fs/delete-if-exists)
                                 'delete-tree        (let [d (del fs/delete-tree)]
                                                       (fn [p] (check-descendants! p) (d p)))
                                 'move               (cpmv :fs/move fs/move :move)
                                 'copy               (cpmv :fs/copy fs/copy)
                                 'copy-tree          (cpmv :fs/copy fs/copy-tree :copy)
                                 'parent             (fn [p] (some-> (bb-parent (sr p)) rel))
                                 'file-name          (fn [p] (str (fs/file-name p)))
                                 'absolutize         (fn [p] (rel (sr p)))
                                 'canonicalize       (fn [p] (rel (sr p)))}
                                (binary-fs-functions
                                 effects
                                 {:read! (fn [p]
                                           (with-open [input (java.io.FileInputStream. ^File (sr p))]
                                             (binary/read-bounded input binary/max-bytes)))
                                  :write! (fn [p data append?]
                                            (let [f (sr p)]
                                              (when-let [parent (bb-parent f)] (bb-create-dirs parent))
                                              (fs/write-bytes f data {:append append?})
                                              (rel f)))
                                  :mkdir! (fn [p] (let [f (sr p)] (bb-create-dirs f) (rel f)))
                                  :stat! (fn [p] (let [^File f (sr p)]
                                                   (when (.exists f) {:type (if (.isDirectory f) :dir :file)})))}))
                         {:cwd (fn [] (sr ".") ".")}))
    ;; File CONTENT I/O under the clojure.core names the model reaches for, sandboxed.
    ;; `add-namespace!`, not `merge-opts`: merge-opts re-creates clojure.core's
    ;; `global-hierarchy` and `*loaded-libs*` on every call.
    (sci/add-namespace! sci-ctx 'clojure.core
                        {'slurp (fn [p & opts] (fx effects :fs/read {:path (str p)}
                                                   #(apply clojure.core/slurp (sr p) opts)))
                         'spit  (fn [p content & opts]
                                  (sized-write-fx effects {:path (str p)} content
                                                  #(let [f (sr p)]
                                                     (when-let [par (bb-parent f)] (bb-create-dirs par))
                                                     (apply clojure.core/spit f content opts) (str f))))})))

(defn- virtual-path [filesystem path]
  (let [path (str path)]
    (sensitive-path-policy path)
    (or (mfs/resolve filesystem path)
        (throw (ex-info "Invalid virtual filesystem path" {:path path})))))

(defn- virtual-parent [path]
  (let [i (.lastIndexOf ^String path "/")]
    (cond (<= i 0) "/" :else (subs path 0 i))))

(defn- virtual-mkdirs! [filesystem path]
  (loop [path path pending []]
    (if (mfs/exists? filesystem path)
      (doseq [directory (reverse pending)]
        (mfs/mkdir filesystem directory))
      (recur (virtual-parent path) (conj pending path))))
  path)

(defn- virtual-walk [filesystem root]
  (letfn [(walk [path]
            (let [stat (mfs/stat filesystem path)]
              (cons path
                    (when (= :dir (:type stat))
                      (mapcat #(walk (str (str/replace path #"/$" "")
                                          "/" (:name %)))
                              (mfs/list-dir filesystem path))))))]
    (walk root)))

(defn- virtual-write-bytes!
  ([filesystem path bytes] (virtual-write-bytes! filesystem path bytes false))
  ([filesystem path bytes append?]
   (let [sink (mfs/-open-sink filesystem path append?)]
     (when-not (instance? java.io.OutputStream sink)
       (throw (ex-info "Virtual filesystem sink does not accept binary content" {:path path})))
     (with-open [output ^java.io.OutputStream sink]
       (.write output ^bytes bytes))
     true)))

(defn- world-filesystem
  "A stable Muschel handle whose every operation resolves the ambient world.

   SCI code may retain this value across an interpreter fork.  Delegating at
   the protocol boundary prevents such saved functions from retaining the
   parent's Geschichte workspace."
  [resolver]
  (letfn [(fs! [] (or (resolver)
                      (throw (ex-info "Current world has no filesystem" {}))))]
    (reify mfs/FS
      (-resolve [_ path] (mfs/-resolve (fs!) path))
      (-cwd [_] (mfs/-cwd (fs!)))
      (-cd! [_ path] (mfs/-cd! (fs!) path))
      (-exists? [_ path] (mfs/-exists? (fs!) path))
      (-stat [_ path] (mfs/-stat (fs!) path))
      (-list-dir [_ path] (mfs/-list-dir (fs!) path))
      (-read-file [_ path] (mfs/-read-file (fs!) path))
      (-read-bytes [_ path] (mfs/-read-bytes (fs!) path))
      (-open-source [_ path] (mfs/-open-source (fs!) path))
      (-open-sink [_ path append?] (mfs/-open-sink (fs!) path append?))
      (-mkdir [_ path] (mfs/-mkdir (fs!) path))
      (-delete [_ path] (mfs/-delete (fs!) path))
      (-rename [_ from to] (mfs/-rename (fs!) from to))
      (-touch [_ path] (mfs/-touch (fs!) path))
      (-chmod [_ path mode] (mfs/-chmod (fs!) path mode))
      (-symlink [_ target link-path] (mfs/-symlink (fs!) target link-path))
      (-chown [_ path owner group] (mfs/-chown (fs!) path owner group))
      (-sandbox-relativize [_ path] (mfs/-sandbox-relativize (fs!) path))
      (-physical-path [_ path] (mfs/-physical-path (fs!) path)))))

(defn- add-virtual-fs-ns! [sci-ctx filesystem effects]
  (let [resolve! #(virtual-path filesystem %)
        ;; A recursive copy, move or delete takes everything under its root:
        ;; refuse when any path under it, or where it would land, is sensitive
        ;; (`.ssh` passes, `.ssh/key` does not).
        check-tree! (fn [source target]
                      (doseq [p (virtual-walk filesystem source)]
                        (sensitive-path-policy p)
                        (when target
                          (sensitive-path-policy (str target (subs p (count source)))))))
        ;; Preserve round trips through list-dir, stat and parent. Outside
        ;; the initial directory a returned path must stay absolute.
        relative (fn [path]
                   (let [cwd (mfs/cwd filesystem)
                         prefix (str (str/replace cwd #"/$" "") "/")]
                     (cond
                       (= cwd "/") (str/replace path #"^/+" "")
                       (= cwd path) "."
                       (str/starts-with? path prefix) (subs path (count prefix))
                       :else path)))
        ;; As in babashka.fs, a result is absolute when the path given was.
        like (fn [given path]
               (if (str/starts-with? (str given) "/") path (relative path)))
        stat-map (fn [path]
                   (when-let [stat (mfs/stat filesystem path)]
                     (assoc stat :path (relative path))))
        delete-tree! (fn delete-tree! [path]
                       (doseq [child (reverse (virtual-walk filesystem path))]
                         (mfs/delete filesystem child))
                       true)
        copy-tree! (fn copy-tree! [source target]
                     (let [stat (mfs/stat filesystem source)]
                       (case (:type stat)
                         :dir (do (virtual-mkdirs! filesystem target)
                                  (doseq [entry (mfs/list-dir filesystem source)]
                                    (copy-tree!
                                     (str (str/replace source #"/$" "") "/" (:name entry))
                                     (str (str/replace target #"/$" "") "/" (:name entry)))))
                         :file (do (virtual-mkdirs! filesystem (virtual-parent target))
                                   (virtual-write-bytes!
                                    filesystem target
                                    (mfs/read-bytes filesystem source)))
                         nil)
                       target))]
    (letfn [(stat-fx [f] (fn [p] (fx effects :fs/stat {:path (str p)} #(f p))))
            (write-fx [kind f] (fn [p] (fx effects kind {:path (str p)} #(f p))))
            (existing! [path given]
              (or (mfs/stat filesystem path)
                  (throw (ex-info (str "No such file or directory: " given) {:path (str given)}))))
            (list-paths [directory]
              (let [path (resolve! directory)]
                (when-not (= :dir (:type (existing! path directory)))
                  (throw (ex-info (str "Not a directory: " directory) {:path (str directory)})))
                (map (fn [e] [(str (str/replace path #"/$" "") "/" (:name e)) (= :dir (:type e)) (:name e)])
                     (mfs/list-dir filesystem path))))
            (glob-paths [directory pattern opts]
              (let [root (str/replace (resolve! directory) #"/$" "")
                    pattern (str pattern)]
                (mapv #(like directory (str root "/" %))
                      (sandbox-fs/match-below
                       (fn [below] (map (fn [[_ dir? name]] [name dir?]) (list-paths (str root "/" below))))
                       (str "glob:" pattern) (sandbox-fs/glob-options pattern opts)))))
            ;; Where a move or copy lands, by the library's rules: inside a target
            ;; that is a directory, and over a file only when asked to.
            (destination [source target given {:keys [replace-existing]}]
              (let [target (if (= :dir (:type (mfs/stat filesystem target)))
                             (str (str/replace target #"/$" "") "/" (last (str/split source #"/")))
                             target)]
                (when (and (mfs/stat filesystem target) (not replace-existing))
                  (throw (ex-info (str "File exists: " (relative target)
                                       ". Pass {:replace-existing true} to overwrite it.")
                                  {:path (str given)})))
                target))
            (check-overwrites! [source target {:keys [replace-existing]}]
              (when-not replace-existing
                (doseq [p (virtual-walk filesystem source)
                        :let [q (str target (subs p (count source)))]]
                  (when (= :file (:type (mfs/stat filesystem q)))
                    (throw (ex-info (str "File exists: " (relative q)
                                         ". Pass {:replace-existing true} to overwrite files.")
                                    {:path (relative q)}))))))]
      (sci/add-namespace!
       sci-ctx 'babashka.fs
       (sandbox-fs/complete
        (merge
         {'list-dir (fn [directory]
                      (fx effects :fs/list {:path (str directory)}
                          #(mapv (comp (partial like directory) first) (list-paths directory))))
          'glob (fn glob
                  ([pattern] (glob "." pattern nil))
                  ([directory pattern] (glob directory pattern nil))
                  ([directory pattern opts]
                   (fx effects :fs/list {:path (str directory) :glob (str pattern)}
                       #(glob-paths directory pattern opts))))
          'executable? (stat-fx #(let [{:keys [type perms-mode]} (mfs/stat filesystem (resolve! %))]
                                   (or (= :dir type) (pos? (bit-and (long (or perms-mode 0)) 73)))))
          'exists? (stat-fx #(mfs/exists? filesystem (resolve! %)))
          'directory? (stat-fx #(= :dir (:type (mfs/stat filesystem (resolve! %)))))
          'regular-file? (stat-fx #(= :file (:type (mfs/stat filesystem (resolve! %)))))
          'sym-link? (stat-fx #(= :symlink (:type (mfs/stat filesystem (resolve! %)))))
          'size (stat-fx #(:size (existing! (resolve! %) %)))
          'last-modified-time
          (stat-fx #(let [millis (:mtime-ms (existing! (resolve! %) %))]
                      (if (pos? (long (or millis 0)))
                        (str (java.nio.file.attribute.FileTime/fromMillis millis))
                        (sandbox-fs/unavailable!
                         'last-modified-time
                         "Its files carry no modification time. See when a file last changed with (babashka.process/shell \"git log -1 -- FILE\")."))))
          'create-dir (write-fx :fs/mkdir #(let [path (resolve! %)] (mfs/mkdir filesystem path) (like % path)))
          'create-dirs (write-fx :fs/mkdir #(like % (virtual-mkdirs! filesystem (resolve! %))))
          'delete (write-fx :fs/delete #(let [path (resolve! %)]
                                          (existing! path %)
                                          (mfs/delete filesystem path)))
          'delete-if-exists (write-fx :fs/delete #(let [path (resolve! %)]
                                                    (if (mfs/exists? filesystem path)
                                                      (mfs/delete filesystem path) false)))
          'delete-tree (write-fx :fs/delete #(let [path (resolve! %)]
                                               (check-tree! path nil)
                                               (delete-tree! path)))
          'move (fn [source target & [opts]]
                  (fx effects :fs/move {:src (str source) :dst (str target)}
                      #(let [from (resolve! source)
                             _ (existing! from source)
                             to (destination from (resolve! target) target opts)]
                         (check-tree! from to)
                         (when-not (= from to)
                           (when (mfs/stat filesystem to) (mfs/delete filesystem to))
                           (mfs/rename filesystem from to))
                         (like target to))))
          'copy (fn [source target & [opts]]
                  (fx effects :fs/copy {:src (str source) :dst (str target)}
                      #(let [from (resolve! source)
                             _ (existing! from source)
                             to (destination from (resolve! target) target opts)]
                         (check-tree! from to)
                         (like target (copy-tree! from to)))))
          'copy-tree (fn [source target & [opts]]
                       (fx effects :fs/copy {:src (str source) :dst (str target)}
                           #(let [from (resolve! source) to (resolve! target)]
                              (doseq [[path given] [[from source] [to target]]
                                      :let [stat (if (= path from) (existing! path given) (mfs/stat filesystem path))]]
                                (when (and stat (not= :dir (:type stat)))
                                  (throw (ex-info (str "Not a directory: " given) {:path (str given)}))))
                              (check-tree! from to)
                              (check-overwrites! from to opts)
                              (like target (copy-tree! from to)))))
          'parent (fn [given] (let [path (resolve! given)]
                                (when-not (= path "/") (like given (virtual-parent path)))))
          'file-name #(last (str/split (str %) #"/"))
          'absolutize #(resolve! %)
          'canonicalize #(resolve! %)
          'stat (stat-fx #(stat-map (resolve! %)))}
         (binary-fs-functions
          effects
          {:read! (fn [p]
                    (let [input (mfs/open-source filesystem (resolve! p))]
                      (when-not (instance? InputStream input)
                        (throw (ex-info "No such binary file" {:path (str p)})))
                      (with-open [input ^InputStream input]
                        (binary/read-bounded input binary/max-bytes))))
           :write! (fn [p data append?]
                     (let [path (resolve! p)]
                       (virtual-mkdirs! filesystem (virtual-parent path))
                       (virtual-write-bytes! filesystem path data append?)
                       (like p path)))
           :mkdir! (fn [p] (like p (virtual-mkdirs! filesystem (resolve! p))))
           :stat! (fn [p] (mfs/stat filesystem (resolve! p)))}))
        {:cwd #(mfs/cwd filesystem)}))
      (sci/add-namespace!
       sci-ctx 'clojure.core
       {'slurp (fn [path & _]
                 (fx effects :fs/read {:path (str path)}
                     #(let [path (resolve! path)]
                        (or (mfs/read-file filesystem path)
                            (throw (ex-info "No such virtual file" {:path path}))))))
        'spit (fn [path content & options]
                (sized-write-fx effects {:path (str path)} content
                                #(let [path (resolve! path)
                                       append? (boolean (:append (first options)))]
                                   (virtual-mkdirs! filesystem (virtual-parent path))
                                   (mfs/write-string! filesystem path (str content) append?)
                                   (relative path))))}))))

(defn- workspace-boundary
  "Name what a file effect writes: the mount owning its path (with the room
   system a system mount writes), else the workspace's repository."
  ([boundary workspace-resolver] (workspace-boundary boundary workspace-resolver nil))
  ([boundary workspace-resolver filesystem-resolver]
   (if-not workspace-resolver
     boundary
     (fn []
       (update (when boundary (boundary)) :handlers
               #(into [(fn [effect next]
                         (let [path (get-in effect [:resource :path])
                               owner (when (and path filesystem-resolver)
                                       (some-> (filesystem-resolver) (mounts/owning-mount path)))
                               workspace (when-not owner (workspace-resolver))
                               id (if owner
                                    (some-> (:system owner) sys-rooms/runtime-system-id)
                                    (when workspace
                                      (or (:system-id workspace)
                                          (sys-rooms/connection-system-id (:world workspace) (:conn workspace)))))]
                           (next (cond-> effect
                                   owner (assoc-in [:resource :mount] (:mount owner))
                                   (:system owner) (assoc-in [:resource :system] (:system owner))
                                   id (assoc-in [:resource :system-id] id)))))]
                      %))))))

(defn add-fs-ns!
  "Expose a filesystem namespace backed by Muschel when `:filesystem` is
  supplied. Physical paths require an explicit host-provided `:base-path`."
  [sci-ctx & {:keys [filesystem filesystem-resolver workspace-resolver] :as options}]
  (if (or filesystem filesystem-resolver)
    (add-virtual-fs-ns! sci-ctx
                        (if filesystem-resolver
                          (world-filesystem filesystem-resolver)
                          filesystem)
                        (workspace-boundary (:effects options) workspace-resolver filesystem-resolver))
    (apply add-physical-fs-ns! sci-ctx (mapcat identity options))))

(defn- git-arg-refused! [msg data]
  (throw (ex-info msg (assoc data :type :dvergr/git-arg-refused :muschel/denied true))))

(def ^:private git-diff-flags
  "The `git/diff` options an agent may pass: output shape and whitespace only.
   Anything else is refused; this is the subset the virtual workspace
   implements."
  #{"--cached" "--staged" "--stat" "--shortstat" "--numstat" "--name-only"
    "--name-status" "-p" "-u" "--patch" "-w" "--ignore-all-space" "-b"
    "--ignore-space-change" "--no-color" "--no-renames" "-R"})

(defn- workspace-pathspec!
  "Refuse a git path that names a sensitive file, uses pathspec magic
   (`:(top)x`), or climbs above the repository root (a leading `/` names the
   root)."
  [path]
  (when (str/starts-with? path ":")
    (git-arg-refused! (str "git pathspec magic not allowed: " path) {:path path}))
  (when (try (sensitive-path-policy path) false (catch clojure.lang.ExceptionInfo _ true))
    (git-arg-refused! (str "git path is a sensitive file: " path) {:path path}))
  (when (neg? (reduce (fn [d seg]
                        (case seg
                          ("" ".") d
                          ".." (if (zero? d) (reduced -1) (dec d))
                          (inc d)))
                      0 (str/split (str/replace path #"^/+" "") #"/")))
    (git-arg-refused! (str "git path outside the workspace: " path) {:path path}))
  path)

(defn sensitive-name?
  "Whether the file tools refuse `path` (`sensitive-path-policy`)."
  [path]
  (try (sensitive-path-policy (str path)) false
       (catch clojure.lang.ExceptionInfo _ true)))

(defn git-diff-argv
  "The argv for `(git/diff & args)`: allowlisted options, then `--`, then
   paths, each checked by `workspace-pathspec!`. Operands are always paths,
   never revisions; an argument after a caller's own `--` is a path even if
   it starts with `-`."
  [args]
  (let [[before after] (split-with #(not= "--" %) (map str args))
        options (filter #(str/starts-with? % "-") before)
        paths (concat (remove #(str/starts-with? % "-") before) (rest after))]
    (doseq [o options
            :when (not (or (contains? git-diff-flags o) (re-matches #"-U\d{1,4}" o)))]
      (git-arg-refused! (str "git/diff option not allowed: " o
                             " (allowed: " (str/join " " (sort git-diff-flags)) " -U<n>)")
                        {:option o}))
    (-> ["diff"]
        (into options)
        (conj "--")
        (into (map workspace-pathspec!) paths))))

(defn add-git-ns!
  "Expose structured git operations as 'git namespace in SCI.

   Agents working in yggdrasil worktrees need programmatic git access
   to understand workspace state before committing. This namespace returns
   structured Clojure data rather than raw strings.

   :workspace / :workspace-resolver - the room's Geschichte workspace. Without
                 one every function refuses: agents get no host git.
   :effects   - boundary fn (`dvergr.effects/boundary-resolver`); add/commit are effects

   Usage in SCI:
     (require '[git])

     (git/status)
     ;; => {:branch \"main\" :staged [\"foo.clj\"] :unstaged [] :untracked [\"bar.clj\"]}

     (git/log {:n 5})
     ;; => [{:hash \"abc1234\" :message \"Fix bug\" :author \"Alice\" :date \"2026-04-15...\"}]

     (git/diff)                ; unstaged changes as string
     (git/diff \"src/foo.clj\") ; single file diff

     (git/add \"src/foo.clj\")  ; stage file(s)
     (git/add \".\")            ; stage all

     (git/commit \"Add feature\")
     ;; => \"[main abc1234] Add feature\""
  [sci-ctx & {:keys [effects workspace workspace-resolver]}]
  (let [effects (workspace-boundary effects (or workspace-resolver (when workspace (constantly workspace))))
        resolve-ws (or workspace-resolver (constantly workspace))
        checked! (fn [ws args]
                   (let [result (geschichte/execute-git ws (vec args))]
                     (if (zero? (:exit result))
                       (:stdout result)
                       (throw (ex-info (str/trim (:stderr result)) result)))))
        run!      (if (or workspace workspace-resolver)
                    (fn [& args]
                      (host/refuse-in-body! "git" {})
                      (checked! (resolve-ws) args))
                    ;; No room workspace: agents get no host git. Host git
                    ;; executes repository-configured commands (hooks,
                    ;; filters, diff drivers, transports, gc hooks) from a
                    ;; repository the agent can write to; there is no
                    ;; argument-level confinement of that worth trusting.
                    nil)
        no-room! (fn [& _]
                   (git-arg-refused! "git needs a room workspace; host git is not available to agents"
                                     {:reason :no-room-workspace}))

        status-fn (fn []
                    (fx effects :git/read {:op :status}
                        #(parse-porcelain-status
                          (run! "status" "--porcelain=v1" "--branch"))))

        log-fn    (fn [& [opts]]
                    (let [n (or (:n opts) 10)]
                      ;; `(str "-" n)` with a string :n was any option
                      ;; (`{:n "-output=/x"}` → `--output=/x`).
                      (when-not (and (integer? n) (pos? n))
                        (git-arg-refused! "git/log :n must be a positive integer" {:n n}))
                      (fx effects :git/read {:op :log}
                          #(parse-git-log
                            (run! "log" git-log-format (str "-" n))))))

        ;; Validate before the effect boundary, so a refusal is not audited as
        ;; a read that happened.
        diff-fn   (fn [& args]
                    (let [argv (git-diff-argv args)
                          sep (.indexOf ^java.util.List argv "--")
                          opts (subvec argv 1 sep)
                          paths (subvec argv (inc sep))]
                      (fx effects :git/read {:op :diff :args (vec args)}
                          ;; Which files does this diff cover? A sensitive one
                          ;; (a tracked `.env`) is left out, as the file tools
                          ;; leave it out; the diff then runs on the rest by
                          ;; name. Listed without rename detection, so both
                          ;; sides of a rename are seen, and rerun without it.
                          ;; Names are split on NUL only and passed back as
                          ;; literal pathspecs. (Partial; see #271.)
                          (fn []
                            (host/refuse-in-body! "git" {})
                            (geschichte/read-workspace!
                             (resolve-ws)
                             (fn [conn]
                               (let [run! (fn [& args] (checked! {:conn conn} args))
                                     names (->> (apply run! (concat ["diff"]
                                                                    (filter #{"--cached" "--staged"} opts)
                                                                    ["--no-renames" "--name-only" "-z" "--"] paths))
                                                (re-seq #"[^\u0000]+"))
                                     safe (remove sensitive-name? names)]
                                 (cond
                                   (= (count safe) (count names)) (apply run! argv)
                                   (empty? safe) ""
                                   :else (apply run! (concat ["diff"] opts ["--no-renames" "--"]
                                                             (map (fn [n] (str ":(literal)" n)) safe)))))))))))

        add-fn    (fn [& paths]
                    (let [_ (when (empty? paths)
                              (git-arg-refused! "git/add needs at least one path (\".\" for everything)" {}))
                          paths (mapv #(workspace-pathspec! (str %)) paths)]
                      (fx effects :git/add {:paths paths}
                          ;; Geschichte's status takes no pathspecs, so select
                          ;; its names by path prefix here and stage only the
                          ;; non-sensitive ones; a glob is refused when any
                          ;; sensitive file has changes. Its add reads
                          ;; `-A`/`-u`/`-f` anywhere in argv, even after `--`:
                          ;; a dash-led operand is refused and names go back
                          ;; root-anchored (`/-A` is the file `-A`). Names come
                          ;; from the structured status entries, so a file name
                          ;; with a line break is one name. (Partial; see #271.)
                          (fn []
                            (host/refuse-in-body! "git" {})
                            (doseq [p paths :when (str/starts-with? p "-")]
                              (git-arg-refused! (str "git/add path may not start with -: " p) {:path p}))
                            ;; The sensitive-name check and staging use the same
                            ;; version on each attempt, even on a retry.
                            (geschichte/edit-workspace!
                             (resolve-ws)
                             (fn [conn]
                               (let [run! (fn [& args] (checked! {:conn conn} args))
                                     rules (ignore/rules conn)
                                     ignored? ignore/ignored?
                                     names (->> (repo/status-entries conn)
                                                (remove (fn [{:keys [path worktree index]}]
                                                          (and (= :untracked worktree) (nil? index)
                                                               (ignored? rules path))))
                                                (map :path))
                                     rel (fn [p] (-> (java.nio.file.Paths/get "/" (into-array String [(str p)]))
                                                     .normalize str (str/replace #"^/+|/+$" "")))
                                     anchored (mapv (fn [p] (let [r (rel p)] (if (= "" r) "." (str "/" r)))) paths)
                                     selected? (fn [n] (some (fn [p] (let [p (rel p)]
                                                                       (or (= "" p) (= n p)
                                                                           (str/starts-with? n (str p "/")))))
                                                             paths))
                                     sensitive (filter sensitive-name? names)]
                                 (cond
                                   (empty? sensitive) (apply run! "add" "--" anchored)
                                   (some (fn [p] (re-find #"[*?\[]" p)) paths)
                                   (git-arg-refused! "git/add glob not allowed while a sensitive file has changes"
                                                     {:paths paths})
                                   :else (let [safe (remove sensitive-name? (filter selected? names))]
                                           (when (seq safe)
                                             (apply run! "add" "--" (map (fn [n] (str "/" n)) safe)))))
                                 :ok)))))))

        commit-fn (fn [message & [opts]]
                    (fx effects :git/commit {:message message}
                        #(let [args (cond-> ["commit" "-m" message]
                                      (:author opts) (into ["--author" (:author opts)]))]
                           (str/trim (apply run! args)))))]

    (sci/add-namespace! sci-ctx 'git
                        (doc/with-docs
                          (cond-> {'status status-fn
                                   'log    log-fn
                                   'diff   diff-fn
                                   'add    add-fn
                                   'commit commit-fn}
                            ;; no room workspace: every call refuses, first
                            (nil? run!) (update-vals (constantly no-room!)))
                          '{status [([]) "Working-tree status of YOUR room's repo, PARSED into a map (not porcelain text) — branch plus changed paths."
                                    [:=> :cat [:map [:branch :string] [:staged [:vector :string]]
                                               [:unstaged [:vector :string]] [:untracked [:vector :string]]]]]
                            log    [([] [opts]) "Recent commits as maps of :hash/:message/:author/:date. `opts` takes :n (default 10)."
                                    [:=> [:cat [:? [:maybe [:map [:n {:optional true} :int]]]]]
                                     [:vector [:map [:hash :string] [:message :string] [:author :string] [:date :string]]]]]
                            diff   [([] [& args]) "Unified diff text. No args = unstaged changes. Options: --staged/--cached, --stat, --shortstat, --numstat, --name-only, --name-status, -U<n>, -w, -b, -R, --no-renames; every other argument is a path inside the workspace."
                                    [:=> [:cat [:* :string]] :string]]
                            add    [([& paths]) "Stage paths for commit. Audited. Returns :ok."
                                    [:=> [:cat [:+ :string]] [:= :ok]]]
                            commit [([message] [message opts]) "Commit staged changes with `message`, returning the trimmed git output. `opts` takes :author. Audited."
                                    [:=> [:cat :string [:? [:maybe [:map [:author {:optional true} :string]]]]] :string]]}))))

(defn add-env-ns!
  "Expose config-scoped key access as the 'env namespace in SCI. Resolves ONLY from
   the per-agent `user-config` map — the sandbox has **NO access to the host process
   environment** (`System/getenv`). So the daemon's own secrets (LLM provider keys,
   cloud/DB creds, the Telegram token, …) can never be read from inside SCI, by any
   name. Grant a key to an agent explicitly via `user-config`.

   A key configured as a secret (config `:secrets`) resolves to an opaque placeholder
   that the HTTP primitive substitutes for the real value only at egress to its bound
   domain (doc/effects.md, section Secrets at the boundary); any other granted key is a real value
   the agent can read, so grant narrowly.

   Usage in SCI:
     (require '[env])
     (env/get \"BRAVE_API_KEY\")        ;; => value (or a secret's placeholder) if granted, else nil
     (env/get \"API_KEY\" \"default\")   ;; with fallback
     (env/keys)                        ;; list granted keys (no values)
     (env/set \"KEY\" \"value\")         ;; store in user config (session-local)"
  [sci-ctx & {:keys [user-config config-resolver config-swap! secrets]}]
  (let [config-atom (or user-config (atom {}))
        config      #(if config-resolver (config-resolver) @config-atom)
        ;; A configured boundary-injection SECRET resolves to its opaque
        ;; PLACEHOLDER (never the real value) — the HTTP egress substitutes the
        ;; real value at the destination. Non-secret granted keys still return
        ;; their real config value.
        get-1  (fn [key]
                 (let [k (str key)]
                   (if-let [s (get secrets k)]
                     (:placeholder s)
                     (or (get (config) k) (get (config) (keyword key))))))
        get-fn (fn
                 ([key]         (get-1 key))
                 ([key default] (or (get-1 key) default)))
        set-fn (fn [key value]
                 (if config-swap!
                   (config-swap! assoc (str key) value)
                   (swap! config-atom assoc (str key) value))
                 :ok)
        ;; List names `env/get` resolves: a keyword config key `:foo` is listed
        ;; as "foo" (a namespaced `:a/b` as "a/b"), not ":foo" — `get-1` finds
        ;; it again through `(keyword key)`.
        key-name (fn [k] (if (keyword? k) (subs (str k) 1) (str k)))
        keys-fn (fn [] (vec (distinct (concat (map key-name (keys (config)))
                                              (keys (or secrets {}))))))]
    (sci/add-namespace! sci-ctx 'env
                        (doc/with-docs
                          {'get  get-fn
                           'set  set-fn
                           'keys keys-fn}
                          '{get  [([key] [key default]) "Read a config key granted to YOU. This is NOT the host process environment — System/getenv is unreachable, so the daemon's own secrets are not visible here. A key configured as an injected secret returns an opaque PLACEHOLDER, never the real value; HTTP egress substitutes the real one at the destination."
                                  [:function
                                   [:=> [:cat [:or :string :keyword :symbol]] [:maybe :any]]
                                   [:=> [:cat [:or :string :keyword :symbol] :any] :any]]]
                            set  [([key value]) "Set a config key for this sandbox session. Returns :ok."
                                  [:=> [:cat [:or :string :keyword :symbol] :any] [:= :ok]]]
                            keys [([]) "Every config key readable here, as names `env/get` accepts, including the names of injected secrets (whose values stay placeholders)."
                                  [:=> :cat [:vector :string]]]}))))

(defn- sent-body
  "The body a request sends: `:json` encoded, else `:body` as given. (The
   transport sends no other body.)"
  [{:keys [body json]}]
  (if (some? json) (j/write-value-as-string json) body))

(defn- body-digest
  "A digest of the `body` a request sends, for its receipt: of its bytes as
   transmitted (a string goes out as UTF-8); nil for none or a stream (read
   once, by the transport)."
  [body]
  (cond
    (nil? body) nil
    (instance? java.io.InputStream body) nil
    :else (let [^bytes bs (if (bytes? body) body (.getBytes (str body) "UTF-8"))
                md (java.security.MessageDigest/getInstance "SHA-256")]
            (apply str (map #(format "%02x" %) (take 12 (.digest md bs)))))))

(defn- encoded-query
  "`query-params` as the request sends them: nested maps are flattened
   (`{:a {:b 1}}` is `a[b]=1`), a sequential value is one parameter per
   element, and names and values are form-encoded as UTF-8. This is the
   encoding hato used, so receipts recorded before the switch keep their keys."
  [query-params]
  (let [nested (walk/prewalk
                #(if (and (vector? %) (map? (second %)))
                   (let [[fk m] %]
                     (reduce (fn [acc [sk v]] (assoc acc (str (name fk) "[" (name sk) "]") v))
                             {} m))
                   %)
                query-params)
        encode #(URLEncoder/encode (str %) "UTF-8")]
    (str/join "&" (mapcat (fn [[k v]]
                            (map #(str (encode (name k)) "=" (encode %))
                                 (if (sequential? v) v [v])))
                          nested))))

(def ^:private unexceptional-statuses
  #{200 201 202 203 204 205 206 207 300 301 302 303 304 307})

(defn- encode-illegal-characters
  "Percent-encode what a URI may not hold raw, spaces as %20, leaving
   existing escapes alone: agents write URLs as they read them."
  [path-or-query]
  (when path-or-query
    (-> path-or-query
        (str/replace " " "%20")
        (str/replace #"[^a-zA-Z0-9\.\-\_\~\!\$\&\'\(\)\*\+\,\;\=\:\@\/\%\?]"
                     #(URLEncoder/encode ^String % "UTF-8")))))

(defn- request-url
  "The URL a request goes to: `url` with illegal characters encoded and
   `query-params` appended after any query it already has. The fragment is
   not sent."
  [url query-params]
  (let [u (URL. url)
        own (encode-illegal-characters (.getQuery u))
        extra (when (seq query-params) (encoded-query query-params))
        query (cond (and (seq own) extra) (str own "&" extra)
                    extra extra
                    :else own)]
    (str (.getProtocol u) "://" (.getHost u)
         (when (pos? (.getPort u)) (str ":" (.getPort u)))
         (encode-illegal-characters (.getPath u))
         (when query (str "?" query)))))

(defn- http-response-mode [request]
  (let [as (or (:as request) :string)]
    (when-not (#{:string :bytes :byte-array} as)
      (throw (ex-info "Unsupported HTTP response format; use :string, :bytes or :byte-array" {})))
    (when (#{:bytes :byte-array} as)
      (binary/checked-limit (get request :max-bytes binary/max-bytes) binary/max-bytes))))

(defn- binary-http-body [body limit]
  (cond
    (instance? InputStream body)
    (with-open [input ^InputStream body] (binary/read-bounded input limit))
    (bytes? body) (do (when (> (alength ^bytes body) limit)
                        (throw (ex-info "Binary input exceeds size limit" {:max-bytes limit})))
                      (aclone ^bytes body))
    (nil? body) (byte-array 0)
    :else (throw (ex-info "Binary HTTP body must be bytes, not decoded text" {}))))

(defn http-requester
  "Host constructor shared by SCI and approved room observations. Keep
   the transport, secret registry and effect resolver outside guest code."
  [{:keys [effects allowed-domains secrets fixture-transport]}]
  (let [domain-check (make-domain-policy allowed-domains)
        perform-request
        (fn [{:keys [url method headers json query-params timeout]
              :or {method :get timeout 30000} :as request}]
          ;; The request is already receipted (do-request); a refused
          ;; domain is receipted with its error.
          (when domain-check (domain-check url))
          (ssrf-guard! url)
          (let [limit (http-response-mode request)
                binary? (some? limit)
                opts (cond-> {:url url
                              :method method
                              :as (if binary? :stream :string)
                              :client (dvergr-http/client {:connect-timeout timeout})
                              :timeout timeout
                              ;; thrown below, from the scrubbed response
                              :throw false}
                       headers (assoc :headers headers)
                       (some? (sent-body request)) (assoc :body (sent-body request))
                       json (update :headers merge {"Content-Type" "application/json"})
                       query-params (assoc :query-params query-params))
                ;; Boundary secret injection: substitute placeholders → real values
                ;; AFTER domain/ssrf guards, just before the bytes leave; the agent
                ;; never holds plaintext. (No-op when no secrets configured.)
                opts (substitute-secrets! secrets effects url opts)
                ;; the query is encoded here, as the receipt records it
                opts (-> opts
                         (assoc :url (request-url url (:query-params opts)))
                         (dissoc :query-params))
                resp (http/request opts)
                ;; Read and close inside this same governed acquisition. No
                ;; lazy stream escapes the HTTP effect or enters a fork's heap.
                resp (if binary?
                       (assoc resp :body (binary-http-body (:body resp) limit))
                       resp)
                ;; Scrub any reflected secret value back to its placeholder — the
                ;; only path the plaintext could re-enter the sandbox.
                resp (scrub-response secrets resp)
                ;; No implicit JSON parse, base64 wrapping or lossy binary decode.
                result {:status (:status resp)
                        :headers (into {} (:headers resp))
                        :body (:body resp)}]
            ;; An error status throws, as the client does by default, but with
            ;; the scrubbed response only: the client's own exception carries
            ;; the sent request, secrets included.
            (if (contains? unexceptional-statuses (:status result))
              result
              (throw (ex-info (str "Exceptional status code: " (:status result)) result)))))
        ;; Host-only, namespace-local substitution. Never consult a global
        ;; transport Var: concurrent live and simulated interpreters coexist.
        ;; A fixture does no DNS, secret substitution or network fallback.
        ;; a request blocks on the network: a host operation (Q-6c-6)
        do-request (fn [opts]
                     (host/refuse-in-body! "babashka.http-client" {})
                     (let [limit (http-response-mode opts)
                           method (or (:method opts) :get)]
                       (effects/perform!
                        effects
                        {:effect :http/request
                         ;; the query names what was asked: two searches of one
                         ;; endpoint are different sources
                         :resource (cond-> {:method method :url (:url opts)}
                                     limit
                                     (assoc :as :bytes :max-bytes limit)
                                     (seq (:query-params opts))
                                     (assoc :query (encoded-query (:query-params opts)))
                                     ;; so does a request's body: two POSTed
                                     ;; searches of one endpoint ask different things
                                     (body-digest (sent-body opts))
                                     (assoc :body-digest (body-digest (sent-body opts))))
                         ;; a request that sends data is egress, not only network
                         :class (when-not (#{:get :head} method) #{:egress})
                         :result-of :body}
                        #(acquisition/record-request!
                          opts (fn []
                                 (if fixture-transport
                                   (let [limit (http-response-mode opts)]
                                     (when domain-check (domain-check (:url opts)))
                                     (let [response (fixture-transport opts)]
                                       (when (and (nil? limit) (instance? InputStream (:body response)))
                                         (with-open [input ^InputStream (:body response)]
                                           (throw (ex-info "HTTP fixture must return materialized text" {}))))
                                       (scrub-response secrets
                                                       (if limit
                                                         (update response :body binary-http-body limit)
                                                         response))))
                                   (perform-request opts)))))))]
    do-request))

(defn add-http-ns!
  "Expose the HTTP client as the `babashka.http-client` namespace in SCI.

   Agents can make HTTP requests to build integrations.
   Responses are maps with :status, :headers, :body. Default :as :string returns
   text; :as :bytes or :byte-array preserves binary data. Binary reads are
   bounded by :max-bytes (default and ceiling 128 MiB); streams stay host-side.

   :effects        - boundary fn (`dvergr.effects/boundary-resolver`); every request is
                     an effect (method + URL; the response body by digest only)
   :fixture-transport - trusted host-only offline request function, local to this
                        SCI namespace. Preserves domain checks and acquisition
                        recording; replaces DNS/network and secret injection.
                        Never expose transport installation to candidate code.
   :allowed-domains - set of URL prefix strings; non-empty set restricts outbound requests.
                      Empty or nil permits all domains (open).
                      Example: #{\"https://api.github.com\" \"https://slack.com\"}

   Usage in SCI:
     (require '[babashka.http-client :as http])
     (http/get \"https://api.github.com/repos/clojure/clojure\")
     (http/post \"https://slack.com/api/chat.postMessage\"
       {:headers {\"Authorization\" (str \"Bearer \" (env/get \"MY_SERVICE_TOKEN\"))}
        :json {:channel \"#general\" :text \"Hello from dvergr\"}})
     (http/request {:url \"...\" :method :put :headers {...} :body \"...\"})"
  [sci-ctx & {:as options}]
  (let [do-request (http-requester options)]
    (sci/add-namespace! sci-ctx 'babashka.http-client
                        {'request do-request
                         'get     (fn [url & [opts]] (do-request (merge {:url url :method :get} opts)))
                         'post    (fn [url & [opts]] (do-request (merge {:url url :method :post} opts)))
                         'put     (fn [url & [opts]] (do-request (merge {:url url :method :put} opts)))
                         'patch   (fn [url & [opts]] (do-request (merge {:url url :method :patch} opts)))
                         'head    (fn [url & [opts]] (do-request (merge {:url url :method :head} opts)))
                         'delete  (fn [url & [opts]] (do-request (merge {:url url :method :delete} opts)))})))

(defn add-media-ns!
  "Expose document + vision processing to SCI, bound to a chat-ctx:

     (doc/extract-text \"/drive/telegram/report.pdf\")  ; pdf/text → string
     (vision/describe \"/drive/telegram/photo.jpg\")    ; image → description/OCR
     (vision/estimate path opts)  ; reservation for describe, or nil when unknown
     (vision/describe path {:prompt \"read the receipt total\"})
     ;; structured extraction for business docs (invoice → JSON):
     (vision/extract \"/drive/inbox/invoice.jpg\"
                     {:schema \"invoice_number, date (ISO), vendor, total (number)\"
                      :verify-fields [:total]})

   Paths resolve through the chat-ctx's muschel FS — the same
   filesystem the shell sees, so worktree files AND mounted drives
   (e.g. /drive) both work, and a relative path starts in the same
   directory. Bytes never enter the SCI sandbox; only
   extracted text / parsed data comes back.

   In the Run of a SCI program that declares models (`agent-program-ceiling`
   carries its `:model-grant`, `dvergr.sandbox.model-grant`) a vision call
   names one of the granted models in `:model`, as `llm/call` does: the
   default vision model is not in the Run's inputs. An estimate checks the
   same grant without consuming a call. A model call is the grant's one
   call in flight (`model-grant/call!`), takes the Run's cancellation check
   and room, counts each model call it makes (`vision/extract` with
   `:verify-fields` makes several) and marks the grant faulted when one
   fails on the way to the model. `doc/extract-text` calls no model: over
   budget it is refused, and stops nothing."
  [sci-ctx chat-ctx & [effects agent-program-ceiling]]
  (let [read-bytes (fn [path]
                     (or ((load/resolve! 'dvergr.intake.bash/read-file) chat-ctx path)
                         (throw (ex-info (str "no such file: " path) {:path path}))))
        guess-mime (fn [path]
                     (let [p (str path)]
                       (cond
                         (re-find #"(?i)\.pdf$" p) "application/pdf"
                         (re-find #"(?i)\.(jpe?g)$" p) "image/jpeg"
                         (re-find #"(?i)\.png$" p) "image/png"
                         (re-find #"(?i)\.webp$" p) "image/webp"
                         (re-find #"(?i)\.(md|txt|csv|json|xml|edn|clj|cljs|cljc)$" p) "text/plain"
                         :else "application/octet-stream")))
        ;; Model calls here are the agent's spend: refused over budget, and
        ;; every response charged to the chat, like the llm_call tool.
        grant (:model-grant agent-program-ceiling)
        over-budget? #(boolean (and chat-ctx ((load/resolve! 'dvergr.chat.context/budget-exceeded?) chat-ctx)))
        account! (fn [r] (when chat-ctx
                           ((load/resolve! 'dvergr.tools.llm-call/account-response!) chat-ctx r)))
        charged (fn [f]
                  (effects/perform!
                   effects {:effect :model/call :resource {:model "vision"}}
                   (fn []
                     (when (over-budget?)
                       (throw (ex-info "Budget exceeded — vision/doc call refused" {:type :budget-exceeded})))
                     ;; the Var, not its value (a nil key threw here)
                     (with-bindings {#'vision/*on-response* account!}
                       (f)))))
        ;; A granted program's vision call `(f opts)`: it names a granted
        ;; model, and is the grant's one call in flight. Each model call it
        ;; makes takes the Run's cancellation check and room and counts; one
        ;; that fails on the way to the model faults the grant (a cancelled
        ;; Run's call ends that way too).
        granted-opts (fn [opts]
                       (cond-> (assoc opts :model (model-grant/model! grant (:model opts)))
                         (contains? opts :max-tokens)
                         (update :max-tokens model-grant/bounded-max-tokens)))
        granted-call (fn [opts f]
                       (let [{:keys [model] :as opts} (granted-opts opts)]
                         (model-grant/call!
                          grant over-budget?
                          (fn []
                            (effects/perform!
                             effects {:effect :model/call :resource {:model "vision"}}
                             (fn []
                               (with-bindings {#'vision/*on-response* account!
                                               #'vision/*call*
                                               {:opts (model-grant/call-opts grant model)
                                                :before #(model-grant/provider-call! grant)
                                                :failed (fn [e budget-refused?]
                                                          (cond
                                                            ;; refused before it started: nothing was used
                                                            budget-refused? (model-grant/budget-refused! grant)
                                                            :else
                                                            (do (model-grant/usage-unknown! grant)
                                                                (when-not ((:cancel? grant))
                                                                  (model-grant/fault! grant (ex-message e))))))}}
                                 (f opts))))))))
        extract (fn [path]
                  (charged #(media-doc/extract-text
                             (read-bytes path) (guess-mime path))))
        estimate (fn [path & [opts]]
                   (let [opts (if grant (granted-opts opts) opts)]
                     (vision/estimate (read-bytes path) (guess-mime path) opts)))
        describe (fn [path & [opts]]
                   (if grant
                     (granted-call opts #(vision/describe (read-bytes path) (guess-mime path) %))
                     (charged #(vision/describe (read-bytes path) (guess-mime path) opts))))
        extract-data (fn [path opts]
                       (if grant
                         (granted-call opts #(vision/extract (read-bytes path) (guess-mime path) %))
                         (charged #(vision/extract (read-bytes path) (guess-mime path) opts))))]
    (sci/add-namespace! sci-ctx 'doc {'extract-text (host/host-only "doc/extract-text" extract)})
    (sci/add-namespace! sci-ctx 'vision {'estimate (host/host-only "vision/estimate" estimate)
                                         'describe (host/host-only "vision/describe" describe)
                                         'extract (host/host-only "vision/extract" extract-data)})))

(defn- shell-quote [x]
  (str "'" (str/replace (str x) "'" "'\\''") "'"))

(defn- shell-command
  "The bash source and the options of `dvergr.intake.bash/run` for the arguments
   of `babashka.process/shell`: a command line, or a vector of words, then more
   words, which the shell takes as they are, with a map of options before or
   after them. An option that has no effect here is refused, since a command
   that ran in another directory than asked for looks like one that found
   nothing."
  [args]
  (let [leading? (map? (first args))
        trailing? (and (next args) (map? (last args)))
        opts (merge (when leading? (first args)) (when trailing? (last args)))
        [command & words] (cond-> args leading? rest trailing? butlast)
        refuse! (fn [k advice]
                  (throw (ex-info (str "babashka.process/shell has no " (pr-str k) " here. " advice)
                                  {:type ::unsupported-option :option k})))
        dir (:dir opts)]
    (doseq [[k v] opts]
      (case k
        :dir (when-not (string? v) (refuse! k "Use a directory name as a string."))
        :extra-env (when-not (and (map? v)
                                  (every? #(and (string? %) (re-matches #"[A-Za-z_][A-Za-z0-9_]*" %)) (keys v)))
                     (refuse! k "Use a map from variable names to values."))
        :continue nil
        :in (when-not (string? v) (refuse! k "It takes a string."))
        (:out :err) (when-not (contains? #{nil :string} v)
                      (refuse! k "The result has :out and :err as strings. To write a file use `> file` in the command."))
        (refuse! k "It knows :dir, :extra-env, :in, :out, :err and :continue.")))
    (when (or (not (or (and (string? command) (not (str/blank? command)))
                       (and (sequential? command) (seq command))))
              (some map? words))
      (throw (ex-info "babashka.process/shell needs a command. Put options first or last."
                      {:type ::invalid-command})))
    (let [source (str/join " " (concat (if (sequential? command) (map shell-quote command) [command])
                                       (map shell-quote words)))]
      ;; Keep a temporary cd local. A newline also ends a trailing shell comment.
      [(if dir (str "(cd " (shell-quote dir) " || exit 1\n" source "\n)") source)
       (select-keys opts [:in :extra-env])])))

(defn add-bash-ns!
  "Expose intake.bash (muschel-backed shell) to SCI, bound to a chat-ctx.

   Agents call:
     (require '[intake.bash :as bash])
     (bash/run \"git log --oneline -3\")     ; execute, returns map
     (bash/check \"rm -rf /\")               ; permit-check only
     (bash/builtins)                          ; what Clojure builtins
                                              ;   are dispatched in-host
     (bash/allowlist)                         ; what system binaries
                                              ;   the host will exec

   The `shell` JSON-schema tool wraps the same `run`, so a worker
   picks whichever door fits the call site — direct tool for typical
   ops, SCI fn for pipelines that mix bash and Clojure transforms."
  [sci-ctx chat-ctx & [effects]]
  (let [run-fn       @(load/resolve! 'dvergr.intake.bash/run)
        check-fn     @(load/resolve! 'dvergr.intake.bash/check)
        builtins-fn  @(load/resolve! 'dvergr.intake.bash/builtins)
        allowlist-fn @(load/resolve! 'dvergr.intake.bash/allowlist)
        run          (fn [cmd & opts] ; → {:stdout :stderr :exit …}
                       (effects/perform! effects {:effect :process/run :resource {:cmd (str cmd)}
                                                  :result-of :stdout}
                                         #(apply run-fn chat-ctx cmd opts)))
        ->result     (fn [m] (if (:error m)
                               {:exit (or (:exit m) 1) :out "" :err (:error m)}
                               {:exit (:exit m) :out (or (:stdout m) "") :err (or (:stderr m) "")}))
        ;; babashka.process/shell + sh, muschel-backed, CAPTURE → {:exit :out :err}.
        ;; Muschel parses the bash string in-process (pipes/builtins/redirects) — a
        ;; richer shell than bb's /bin/sh shell-out, and jailed. The advanced
        ;; babashka.process surface (async process objects, real pipelines, streaming)
        ;; is intentionally absent in a sandbox.
        shell        (fn [& args]
                       (let [[command opts] (shell-command args)]
                         (->result (run command opts))))]
    (sci/add-namespace! sci-ctx 'babashka.process
                        {'shell (host/host-only "babashka.process/shell" shell)
                         'sh (host/host-only "babashka.process/sh" shell)})
    ;; muschel-specific introspection (not part of babashka.process). The
    ;; canonical shell surface for RUNNING commands is `babashka.process/shell`
    ;; (its real name — what the stdlib + prompt primitives table teach);
    ;; `dvergr.shell` adds the dvergr-only introspection (check/builtins/allowlist).
    (sci/add-namespace! sci-ctx 'dvergr.shell
                        {'run (host/host-only "dvergr.shell/run" run)
                         'check check-fn 'builtins builtins-fn 'allowlist allowlist-fn})))

(defn add-process-ns!
  "Expose the deliberable-process surface to SCI.

   Bound to a chat-ctx so the wrapper fns operate on the right registry.
   Vár can call these from clojure_eval to see + steer her own long-
   running work:

     (require '[processes])
     (processes/list)                       ; → vector of snapshots
     (processes/snapshot some-pid)          ; → single snapshot
     (processes/directive! pid {:type :abort :reason \"…\"})
     (processes/directive! pid {:type :refocus :hint \"…\"})"
  [sci-ctx chat-ctx & [effects]]
  (let [list-fn @(load/resolve! 'dvergr.agent.process/list-processes)
        snap-fn @(load/resolve! 'dvergr.agent.process/snapshot)
        get-fn  @(load/resolve! 'dvergr.agent.process/get-process)
        dir-fn  @(load/resolve! 'dvergr.agent.process/directive!)]
    (sci/add-namespace! sci-ctx 'processes
                        {'list       (fn [] (list-fn chat-ctx))
                         'snapshot   (fn [pid] (when-let [p (get-fn chat-ctx pid)]
                                                 (snap-fn p)))
                         ;; An agent steers its own work, but a budget is set by
                         ;; whoever gave it: no extending it from inside.
                         'directive! (fn [pid d]
                                       (when (or (= :extend-budget (:type d))
                                                 (some #(= :extend-budget (:op %)) (:effects d)))
                                         (throw (ex-info "A budget is extended by its supervisor or the room's owner, not from the sandbox"
                                                         {:type ::budget-self-extension})))
                                       (effects/perform! effects {:effect :process/directive
                                                                  :resource {:pid (str pid) :type (:type d)}}
                                                         #(dir-fn chat-ctx pid d)))})))

(defn- fs-safe-resolve
  "Resolve user-supplied path against base-dir, canonicalising symlinks and `..`
   via File.getCanonicalFile so that the result is a real path with no traversal
   components.  Throws ex-info if the canonical result would escape base-dir.

   base-canonical must already be canonical (computed once at ns-io/add-fs-ns! time)."
  ^java.io.File [^java.io.File base-canonical user-path]
  (let [resolved (-> (java.io.File. base-canonical (str user-path))
                     .getCanonicalFile)]
    (when-not (.startsWith (.toPath resolved) (.toPath base-canonical))
      (throw (ex-info "Path escape attempt: resolved path is outside sandbox"
                      {:path user-path :base (str base-canonical)})))
    resolved))

(defn- parse-porcelain-status
  "Parse `git status --porcelain=v1 --branch` into a structured map."
  [output]
  (let [lines       (str/split-lines output)
        branch-line (first (filter #(str/starts-with? % "## ") lines))
        branch      (when branch-line
                      (-> (subs branch-line 3)
                          (str/split #"\.\.\.")
                          first
                          str/trim))
        file-lines  (remove #(str/starts-with? % "##") lines)
        entries     (->> file-lines
                         (remove str/blank?)
                         (mapv (fn [line]
                                 (when (>= (count line) 4)
                                   (let [xy   (subs line 0 2)
                                         x    (subs xy 0 1)
                                         y    (subs xy 1 2)
                                         path (str/trim (subs line 3))]
                                     {:path       path
                                      ;; X column: staged change (not untracked/ignored/unmodified)
                                      :staged?    (and (not= " " x) (not= "?" x) (not= "!" x))
                                      ;; Y column: unstaged change (not untracked/ignored/unmodified)
                                      :unstaged?  (and (not= " " y) (not= "?" y) (not= "!" y))
                                      :untracked? (= "??" xy)}))))
                         (remove nil?))]
    {:branch    (or branch "unknown")
     :staged    (mapv :path (filter :staged? entries))
     :unstaged  (mapv :path (filter :unstaged? entries))
     :untracked (mapv :path (filter :untracked? entries))}))

(def ^:private git-log-format
  "`git log --format` for `parse-git-log`: each record STARTS with the ASCII
   record separator (U+001E) and its fields are split by the unit separator
   (U+001F) — control characters that cannot occur in a subject or author name,
   unlike `|`. The separators are passed LITERALLY (not as `%x1e`/`%x1f`) so the
   virtual Geschichte git, which expands only the placeholders themselves,
   emits them unchanged; record-splitting also survives a multi-line message."
  "--format=\u001e%H\u001f%s\u001f%an\u001f%ai")

(defn- parse-git-log
  "Parse `git log` output written with `git-log-format` into a vector of
   {:hash :message :author :date} maps."
  [output]
  (->> (str/split (str output) #"\x1e")
       (remove str/blank?)
       (mapv (fn [record]
               (let [[hash msg author date] (str/split record #"\x1f" 4)]
                 {:hash    (str/trim (str hash))
                  :message (str/trim (str msg))
                  :author  (str/trim (str author))
                  :date    (str/trim (str date))})))))
