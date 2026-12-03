(ns dvergr.intake.shell-retention-test
  "A room whose shell was used is collectable once it closed: what its close
   keeps for review (`systems/retain-world-state!`) is plain data at the
   retained paths, never world state's host objects (a shell session closes
   over its chat context, which reaches the world: a weakly keyed value
   that reaches its own key would keep it forever). The default suite runs
   it, on the production close path."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [dvergr.catalog.workspace :as workspace]
            [dvergr.discourse :as d]
            [dvergr.effects :as effects]
            [dvergr.intake.bash :as b]
            [dvergr.retention-support :as rs]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.substrate.systems :as systems])
  (:import [java.lang.ref WeakReference]))

(defn- closed-shell-room
  "Close a room whose shell ran `ls`; a weak reference to its world."
  []
  (let [room (d/make-room {:ctx (rctx/world) :id (keyword (str "shell-retention-" (random-uuid)))})
        conn (workspace/open-memory-workspace! room)
        cfg (:config @conn)]
    (try
      (workspace/seed! room {"/README" "x"})
      (is (zero? (:exit (b/run {:spindel-ctx (:ctx room) :chat-id (random-uuid) :title "t"} "ls"))))
      (effects/install-world! (:ctx room) [[:deny-hosts #{"example.org"}]])
      (d/close-room! room)
      (testing "what review reads of the closed world is still there"
        (is (= [[:deny-hosts #{"example.org"}]] (effects/world-handlers (:ctx room)))))
      (testing "and nothing else"
        (is (nil? (systems/get-in-world (:ctx room) [:dvergr/bash-session]))))
      (WeakReference. (:ctx room))
      (finally (dh/release conn) (dh/delete-database cfg)))))

(deftest a-closed-room-that-used-its-shell-is-collected
  (let [ref (closed-shell-room)]
    (is (rs/collected? ref)
        (str "still held by " (some-> (.get ^WeakReference ref) rs/world-retainers)))))
