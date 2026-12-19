(ns dvergr.sandbox.mounts
  "Filesystems a host mounts into an agent's view of its world.

   An agent reaches files three ways: the file tools (`read_file`,
   `write_file`, `edit_file`), its SCI session's file functions (`slurp`,
   `spit`, `babashka.fs`) and its shell. All three see one filesystem: the
   world's Geschichte workspace at `/`, with every host-registered mount
   union-mounted over it (`muschel.fs.mount`). A host registers a provider
   once; it is asked for each world that resolves a filesystem.

     (mounts/register! ::memories
       (fn [{:keys [world workspace room-id chat-ctx]}]
         {\"/memories/team\" team-fs}))

   A provider answers a map of absolute sandbox path to Muschel filesystem,
   or nil when it has nothing for that world or lacks context it needs
   (`:chat-ctx` is present only for shell and model tool calls). A world
   keeps each provider's non-nil answer for its workspace, so mounts are
   resolved once per world: a fork has its own workspace, so its Run resolves
   its own mounts. A provider that answered nil is asked again, so one that
   needs a chat context is not shadowed by an earlier call without one; one
   that failed mounts nothing in that world and logs a warning.
   A mounted filesystem enforces its own access: the effect boundary records
   a write under a mount with `:mount` and no repository system id."
  (:require [dvergr.substrate.geschichte :as geschichte]
            [muschel.fs.mount :as fs.mount]
            [org.replikativ.spindel.core :as spindel]
            [replikativ.logging :as log]))

(defonce ^:private providers (atom (sorted-map)))

(defn register!
  "Install provider `f` under `id`, replacing an earlier one with that id.
   Worlds that already resolved their mounts keep them; new worlds and forks
   ask `f`. Returns `id`."
  [id f]
  (when-not (fn? f)
    (throw (ex-info "A mount provider is a function" {:type ::invalid-provider :id id})))
  (swap! providers assoc id f)
  id)

(defn unregister!
  "Remove the provider `id`. Its mounts disappear from every filesystem
   composed afterwards."
  [id]
  (swap! providers dissoc id)
  nil)

(defn- valid-mounts? [m]
  (and (map? m)
       (every? (fn [[path child]]
                 (and (string? path) (re-matches #"/[^\s]*[^/]" path) (some? child)))
               m)))

(defn- answer
  "Provider `f`'s mounts for `context`; nil when it has nothing yet. A failing
   or malformed answer mounts nothing in this world and is not asked again."
  [id f context]
  (let [m (try (f context)
               (catch Throwable t
                 (log/warn ::provider-failed {:provider id :error (.getMessage t)})
                 {}))]
    (cond
      (nil? m) nil
      (valid-mounts? m) m
      :else (do (log/warn ::provider-invalid {:provider id})
                {}))))

(def ^:private cache-path [::resolved])

(defn mounts
  "The mounts of `workspace` in world `w`: every registered provider's
   answer, merged in provider-id order. A path two providers claim keeps
   the first and logs a warning. `context` (`:room-id`, `:chat-ctx`) is
   passed to the providers with `:world` and `:workspace`."
  [w workspace context]
  (let [path (conj cache-path (:id workspace))
        registered @providers
        known (spindel/with-world w (spindel/get-in-world w path))
        fresh (into {}
                    (keep (fn [[id f]]
                            (when-not (contains? known id)
                              (when-let [m (answer id f (assoc context :world w :workspace workspace))]
                                [id m]))))
                    registered)
        resolved (if (seq fresh)
                   (spindel/with-world w
                     ;; first answer wins, so concurrent resolutions agree
                     (get-in (spindel/update-in-world! w path #(merge fresh %)) path))
                   known)]
    (reduce (fn [acc [id _]]
              (reduce-kv (fn [acc mount-point child]
                           (if (contains? acc mount-point)
                             (do (when (contains? fresh id)
                                   (log/warn ::mount-conflict {:provider id :path mount-point}))
                                 acc)
                             (assoc acc mount-point child)))
                         acc (get resolved id)))
            {} registered)))

(defn filesystem
  "World `w`'s agent filesystem for `workspace`: its Geschichte filesystem
   with the registered mounts over it, or the Geschichte filesystem alone
   when nothing is mounted. Each call composes a new view with its own
   working directory; the mounted filesystems are shared."
  [w workspace context]
  (let [base (geschichte/filesystem workspace)
        m (mounts w workspace context)]
    (if (seq m) (fs.mount/make base m) base)))

(defn owning-mount
  "The mount point owning `path` in `filesystem`, or nil when the path is
   the workspace's own."
  [filesystem path]
  (when (instance? muschel.fs.mount.MountFS filesystem)
    (first (fs.mount/owning-mount filesystem path))))
