(ns dvergr.agent.working-context-test
  "An agent's working context on engine v2 (port step 6b): the sandbox
   surface installs into a fresh registered interpreter of the room's world,
   `clojure_eval` evaluates there, and closing the context retires it."
  (:require [clojure.test :refer [deftest is]]
            [dvergr.agent.turn :as turn]
            [dvergr.chat.context :as cc]
            [dvergr.discourse :as d]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox.interpreters :as interpreters]
            [dvergr.tools :as tools]))

(defn- eval-tool [cctx room code]
  ((:execute (tools/get-tool "clojure_eval"))
   {:code code}
   {:sci-ctx (cc/sci-context-in cctx (:ctx room)) :chat-ctx cctx :isolation :sci
    :execution-ctx (:ctx room)}))

(deftest a-working-context-builds-evaluates-and-retires-in-a-room-world
  (let [room (d/make-room {:id (keyword (str "working-" (random-uuid))) :ctx (rctx/world)
                           :store (memory/make)})
        cctx (turn/new-working-ctx {:execution-ctx (:ctx room) :agent-id :probe
                                    :room-runtime-id (:id room) :durable? false})
        k (:sci-component cctx)]
    (try
      (is (some? (interpreters/own k (:ctx room))) "its interpreter is the room world's")
      (is (= (str "=> " (:id room)) (:content (eval-tool cctx room "(dvergr.agent/room-id)"))))
      (is (= "=> :ok"
             (:content (eval-tool cctx room
                                  (str "(require '[dvergr.agent :as agent] "
                                       "'[org.replikativ.spindel.spin.cps :refer [spin]] "
                                       "'[org.replikativ.spindel.effects.await :refer [await]]) "
                                       "(let [team (-> (agent/roster) (agent/make-agent {:id :child :program {:kind :scripted :reply :ok}})) "
                                       "      child (agent/hire! team :child {:task :work})] "
                                       "  @(spin (-> (await (agent/result-spin child)) :run/value)))")))))
      (cc/close-chat! cctx)
      (is (nil? (interpreters/own k (:ctx room))) "closing the context retires its interpreter")
      (finally
        (d/close-room! room)))))
