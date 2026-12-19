(ns dvergr.sandbox.mounts
  "Filesystems a host mounts into an agent's view of its world.

   An agent reaches files three ways: the file tools (`read_file`,
   `write_file`, `edit_file`), its SCI session's file functions (`slurp`,
   `spit`, `babashka.fs`) and its shell. All three see one filesystem: the
   world's Geschichte workspace at `/`, with the mounts of the room
   union-mounted over it (`muschel.fs.mount`).

   A mount is a path where something durable appears, and what it names
   decides what a write there means:

   - a **room system**: the Yggdrasil id of a system the world holds, a
     drive-format tree (`dvergr.drive.core`: a Datahike fs.node tree and
     content-addressed blobs). The filesystem is built from the asking
     world's handle of the system, so it has the world's semantics: a
     fork's write lands on the fork's branch, a merge carries it over, a
     discard drops it. A write under it names the system (`:system-id`), so
     the room's trunk policy applies as to any of its stores. The room
     drive at `/drive` and a host's attached Memories are mounted this way.
   - a **shared** filesystem (`shared`): a host object outside the world.
     It is not forked, so a fork's writes reach it at once and a discard
     does not undo them; it enforces its own access. Use it for what is
     read-only or world-independent, and declare it as such.

   A host registers providers; each answers `{absolute-path mount}` for a
   room, or nil when it has nothing yet:

     (mounts/register! ::memories
       (fn [{:keys [world room-id]}] {\"/memories/team\" team-system-id}))

   A provider is asked with `:world` and `:room-id`. Its non-nil answer is
   kept in the world (plain data: system ids), so a room's mounts resolve
   once, and a fork inherits them and resolves each system in its own world.
   A provider registered with `{:per :chat}` is asked with `:chat-ctx` too,
   only where a chat is known (shell and model tool calls), and on every
   composition: what one chat may see is never kept for another. A failing
   or malformed answer mounts nothing for that room and logs a warning."
  (:require [datahike.api :as d]
            [dvergr.drive.fs :as dfs]
            [dvergr.substrate.geschichte :as geschichte]
            [dvergr.substrate.systems :as systems]
            [muschel.fs.mount :as fs.mount]
            [org.replikativ.spindel.core :as spindel]
            [replikativ.logging :as log]
            [yggdrasil.protocols :as yp]))

(defonce ^:private providers (atom (sorted-map)))

(defn register!
  "Install provider `f` under `id`, replacing an earlier one with that id.
   `opts` `{:per :chat}` makes it chat-scoped (see the namespace doc); the
   default, `{:per :room}`, asks it once per room and world. Rooms that
   already resolved their mounts keep them. Returns `id`."
  ([id f] (register! id f {}))
  ([id f {:keys [per] :or {per :room}}]
   (when-not (fn? f)
     (throw (ex-info "A mount provider is a function" {:type ::invalid-provider :id id})))
   (when-not (#{:room :chat} per)
     (throw (ex-info "A mount provider is per :room or per :chat"
                     {:type ::invalid-provider :id id :per per})))
   (swap! providers assoc id {:f f :per per})
   id))

(defn unregister!
  "Remove the provider `id`. Its mounts disappear from every filesystem
   composed afterwards."
  [id]
  (swap! providers dissoc id)
  nil)

(defn shared
  "Declare `filesystem` a shared mount: a host filesystem outside the world,
   not forked with it (see the namespace doc)."
  [filesystem]
  (when-not (some? filesystem)
    (throw (ex-info "A shared mount needs a filesystem" {:type ::invalid-mount})))
  {::shared filesystem})

(defn system-id-of
  "The Yggdrasil id of the system world `w` holds whose connection is `conn`,
   or nil when `w` holds none: a host connection outside the world."
  [w conn]
  (some (fn [[sid handle]]
          (when (identical? conn (if (= :geschichte (yp/system-type handle))
                                   (geschichte/gy-connection handle)
                                   (:conn handle)))
            sid))
        (systems/held w)))

(defn- valid-mounts? [m]
  (and (map? m)
       (every? (fn [[path mount]]
                 (and (string? path) (re-matches #"/[^\s]*[^/]" path)
                      (or (and (string? mount) (seq mount))
                          (and (map? mount) (some? (::shared mount))))))
               m)))

(defn- answer
  "Provider `id`'s mounts for `context`; nil when it has nothing yet. A
   failing or malformed answer is `{}`: nothing mounted."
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

(defn- room-answers
  "The per-room providers' answers for `room-id` in world `w`, asking those
   that have not answered yet. A fork inherits its parent's answers."
  [w room-id registered]
  (let [path (conj cache-path room-id)
        known (spindel/with-world w (spindel/get-in-world w path))
        fresh (into {}
                    (keep (fn [[id {:keys [f per]}]]
                            (when (and (= :room per) (not (contains? known id)))
                              (when-let [m (answer id f {:world w :room-id room-id})]
                                [id m]))))
                    registered)]
    (if (seq fresh)
      (spindel/with-world w
        ;; first answer wins, so concurrent resolutions agree
        (get-in (spindel/update-in-world! w path #(merge fresh %)) path))
      known)))

(defn- system-filesystem
  "The filesystem of system `sid` in world `w` (the world's handle: in a fork
   the first use branches it), tagged with the system it writes; nil, with a
   warning, when `w` does not hold it or it is not a drive-format tree."
  [w sid mount-point]
  (let [handle (when (systems/has? w sid) (systems/system w sid))
        conn (when (and handle (not= :geschichte (yp/system-type handle))) (:conn handle))]
    (cond
      (nil? handle)
      (log/warn ::system-not-held {:system sid :path mount-point})

      (not (and conn (contains? (d/schema @conn) :fs.node/id)))
      ;; A repository's writes stay uncommitted until a settlement commits
      ;; them, and settlement commits only the world's own workspace.
      (log/warn ::system-not-mountable {:system sid :path mount-point})

      :else (assoc (dfs/make conn) ::system sid))))

(defn mounts
  "The mounts of room `:room-id` in world `w`: every registered provider's
   answer, merged in provider-id order, as `{mount-point filesystem}`. A path
   two providers claim keeps the first and logs a warning. `context` holds
   `:room-id` and, where a chat is known, `:chat-ctx`."
  [w {:keys [room-id chat-ctx]}]
  (let [registered @providers
        per-room (room-answers w room-id registered)]
    (reduce (fn [acc [id {:keys [f per]}]]
              (let [m (if (= :chat per)
                        (when chat-ctx (answer id f {:world w :room-id room-id :chat-ctx chat-ctx}))
                        (get per-room id))]
                (reduce-kv (fn [acc mount-point mount]
                             (cond
                               (contains? acc mount-point)
                               (do (log/warn ::mount-conflict {:provider id :path mount-point}) acc)

                               (string? mount)
                               (if-let [fs (system-filesystem w mount mount-point)]
                                 (assoc acc mount-point fs)
                                 acc)

                               :else (assoc acc mount-point (::shared mount))))
                           acc m)))
            {} registered)))

(defn filesystem
  "World `w`'s agent filesystem for `workspace`: its Geschichte filesystem
   with the room's mounts over it, or the Geschichte filesystem alone when
   nothing is mounted. Each call composes a new view with its own working
   directory."
  [w workspace context]
  (let [base (geschichte/filesystem workspace)
        m (mounts w context)]
    (if (seq m) (fs.mount/make base m) base)))

(defn owning-mount
  "`{:mount mount-point}` for the mount owning `path` in `filesystem`, with
   `:system`, the Yggdrasil id of the room system it writes, for a system
   mount; nil when the path is the workspace's own."
  [filesystem path]
  (when (instance? muschel.fs.mount.MountFS filesystem)
    (when-let [[mount-point child] (fs.mount/owning-mount filesystem path)]
      (cond-> {:mount mount-point}
        (::system child) (assoc :system (::system child))))))
