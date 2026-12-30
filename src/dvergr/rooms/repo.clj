(ns dvergr.rooms.repo
  "A room's workspace from, and back to, a Git repository: how a client offloads
   work on its own code. `import!` fills an empty room workspace from a local
   checkout or a remote (https, ssh) with its history; the room's agents then
   work on it in forks, reviewed and merged as usual; `export` returns the
   room's changes since the import as a patch the client applies with
   `git apply`.

   Remote transport is available here, in these host operations, and nowhere
   else: a room's sandbox runs Git without it, so agent code cannot fetch from
   or push to arbitrary URLs with the daemon's credentials."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [dvergr.catalog.workspace :as ws]
            [dvergr.room.registry :as rreg]
            [dvergr.room.store :as rstore]
            [dvergr.rooms :as rooms]
            [dvergr.rooms.forks :as forks]
            [dvergr.effects :as effects]
            [dvergr.system.rooms :as srooms]
            [dvergr.substrate.geschichte :as gs]
            [geschichte.git.command :as command]
            [geschichte.git.local :as glocal]
            [geschichte.git.transport :as transport]))

(def import-tag
  "The tag marking the imported commit: what `export` diffs against."
  "dvergr-import")

(defn- workspace! [room]
  (ws/ensure-workspace! room)
  (or (gs/current-workspace (:ctx room))
      (throw (ex-info "Room has no workspace" {:type ::no-workspace :room (:id room)}))))

(defn- git-at [conn argv remote?]
  (command/execute (cond-> {:conn conn :root "/" :config (atom {})
                            :repo-relative #(let [p (str %)]
                                              (if (contains? #{"." "/"} p) "" (str/replace p #"^/+" "")))}
                     remote? (assoc :remote-ops transport/operations))
                   (vec argv)))

(defn- git [room argv]
  (let [ws (gs/current-workspace (:ctx room))]
    (if (= "tag" (first argv))
      (gs/with-canonical! ws #(git-at (:conn %) argv false))
      (gs/read-workspace! ws #(git-at % argv false)))))

(defn- checked [argv {:keys [exit stdout stderr] :as r}]
  (when-not (zero? exit)
    (throw (ex-info (str "git " (first argv) " failed: " (str/trim (str stderr)))
                    {:type ::git-failed :argv argv :exit exit})))
  (assoc r :stdout (str stdout)))

(defn- git! [room argv] (checked argv (git room argv)))

(defn- head-of [{:keys [exit stdout]}]
  (when (zero? exit) (str/trim (str stdout))))

(defn- head [room]
  (head-of (git room ["rev-parse" "HEAD"])))

(defn- local-source [source]
  (let [path (str/replace (str source) #"^file://" "")
        f (io/file path)]
    (when (.isDirectory f) (.getCanonicalPath f))))

(defn import!
  "Fill `room`'s empty workspace from `source`: a local Git checkout (its path,
   or a file:// URL) or a remote URL (https, ssh). A local import takes the
   checkout's current branch, or `:branch`, with its committed history
   (uncommitted changes in the checkout are not imported); a remote one takes
   the remote's default branch. Tags the imported commit `import-tag`. Returns
   `{:source :commit :files n}`."
  [room source & {:keys [branch]}]
  (gs/with-canonical!
    (workspace! room)
    (fn [{:keys [conn]}]
      (let [current-head #(head-of (git-at conn ["rev-parse" "HEAD"] false))
            command! (fn [args] (checked args (git-at conn args (= "pull" (first args)))))]
        (when (current-head)
          (throw (ex-info "The room's workspace already has history; import into a new room"
                          {:type ::not-empty :room (:id room)})))
        (if-let [path (local-source source)]
          (glocal/import! conn path (cond-> {:clone? true} branch (assoc :branch branch)))
          (do
            (when branch
              (throw (ex-info "A remote import takes the remote's default branch"
                              {:type ::remote-branch-unsupported :branch branch})))
            (when-not (re-find #"^(https?://|ssh://|[\w.-]+@[\w.-]+:)" (str source))
              (throw (ex-info (str "Not a local Git checkout or a remote URL: " source)
                              {:type ::unknown-source :source source})))
            (command! ["remote" "add" "origin" (str source)])
            (command! ["pull" "origin"])))
        (let [commit (or (current-head)
                         (throw (ex-info "The source has no commit to import"
                                         {:type ::empty-source :source source})))]
          (command! ["tag" import-tag])
          {:source (str source)
           :commit commit
           :files (count (str/split-lines (:stdout (command! ["ls-files"]))))})))))

(defn- check-source! [source]
  (when-not (or (local-source source)
                (re-find #"^(https?://|ssh://|[\w.-]+@[\w.-]+:)" (str source)))
    (throw (ex-info (str "Not a local Git checkout or a remote URL: " source)
                    {:type ::unknown-source :source source}))))

(defn import-room!
  "Create the room `slug` (titled `title`) with its workspace cloned from
   `source`, a local checkout (with `:branch`) or a remote URL, instead of the
   sandbox stdlib a new room starts from; tag the imported commit. Returns
   `{:room :source :commit :files n}`."
  [{:keys [slug title source branch]}]
  (check-source! source)
  (when (rreg/lookup (rstore/slug->room-id slug))
    (throw (ex-info (str "Room " slug " exists; import creates a new room")
                    {:type ::room-exists :room slug})))
  (let [source (or (local-source source) (str source))
        room-id (rooms/create-room! (cond-> {:slug slug :title (or title slug) :repo-source source}
                                      branch (assoc :repo-branch branch)))
        room (or (rreg/lookup room-id)
                 (throw (ex-info "The imported room was not created" {:type ::not-created :room slug})))
        commit (or (head room)
                   (throw (ex-info "The source has no commit to import" {:type ::empty-source :source source})))]
    (git! room ["tag" import-tag])
    {:room (name room-id)
     :source source
     :commit commit
     :files (count (str/split-lines (:stdout (git! room ["ls-files"]))))}))

(defn export
  "The room's changes since its import, as a patch: commits the workspace's
   pending work first (a merge adopts commits, and so does this), then diffs
   the imported commit against the room's head. Apply it in the source
   checkout with `git apply`. Returns `{:base :head :patch :stat :files}`."
  [room]
  (workspace! room)
  (let [base (:exit (git room ["rev-parse" import-tag]))]
    (when-not (zero? base)
      (throw (ex-info "The room was not imported from a repository (no import tag)"
                      {:type ::not-imported :room (:id room)}))))
  (let [w (:ctx room)
        workspace (gs/current-workspace w)
        effect {:effect :git/commit
                :resource {:system-id (or (:system-id workspace) (srooms/connection-system-id w (:conn workspace)))
                           :message "Changes for export"}}]
    (when-let [reason (srooms/room-effect-write-refusal w room effect)]
      (effects/deny! effect :trunk-write-policy reason))
    (forks/commit-workspace! room "Changes for export"))
  (let [patch (:stdout (git! room ["diff" import-tag "HEAD"]))
        names (->> (str/split-lines (:stdout (git! room ["diff" "--name-status" import-tag "HEAD"])))
                   (remove str/blank?)
                   (mapv (fn [line] (let [[status path] (str/split line #"\s+" 2)]
                                      {:status status :path path}))))]
    {:base (str/trim (:stdout (git! room ["rev-parse" import-tag])))
     :head (head room)
     :patch patch
     :stat (:stdout (git! room ["diff" "--stat" import-tag "HEAD"]))
     :files names}))
