(ns dvergr.room.evidence
  "The evidence plane (doc/worlds-and-forks.md, Two planes).

   Worlds fork, merge and are discarded; what happened in them is recorded
   outside them, on the main line of their control room's store: Run
   records, the conserved-resource ledger (wallets, grants, transfers,
   receipts, seals), Attempts, Scorecards and Reviews. That record is never
   forked or merged, only appended to.

   - `control-room`: control(world), the room whose store holds the
     evidence of a room's world: the room itself, or for a fork (of any
     depth, Run worlds and workspaces included) the room its fork chain
     started from.
   - `store`: the evidence store of a control room.
   - `in-view?`: the Runs a room's view shows.
   The evidence attributes, which a world's settlement delta never carries
   (A4), are `dvergr.room.evidence.attributes`."
  (:require [clojure.string :as str]
            [dvergr.room.registry :as rreg]
            [dvergr.room.store :as rstore]))

(defn- fork-meta [room]
  (let [m (some-> (:meta room) deref)]
    (when (:forked-from m) m)))

(defn control-room
  "control(world): the room whose store holds the evidence of `room`'s
   world. A room that is no fork is its own. A fork's is the room its fork
   chain started from (`:origin-slug`), while it is registered and has a
   store; otherwise (a fork of a room with no store, or whose origin left
   the registry) the fork is its own control room and keeps what it records
   in its own store, if it has one."
  [room]
  (if-let [slug (:origin-slug (fork-meta room))]
    (let [origin (rreg/lookup (rstore/slug->room-id slug))]
      (if (and origin (:store origin)) origin room))
    room))

(defn store
  "The evidence store of control room `control` (`control-room`): where its
   Runs, ledger, Attempts, Scorecards and Reviews are kept, under its
   conversation (`dvergr.room.store/conversation-id`)."
  [control]
  (:store control))

(defn store-of
  "The evidence store of `room`'s control room."
  [room]
  (store (control-room room)))

(defn conversation-id
  "The conversation `room`'s evidence is kept under, in `store-of`."
  [room]
  (rstore/conversation-id (control-room room)))

(defn within?
  "Is room id `room-id` the room `world-id` or a fork below it? A fork's id
   extends its parent's (`dvergr.room.store/slug->room-id`)."
  [world-id room-id]
  (and (keyword? world-id) (keyword? room-id)
       (or (= world-id room-id)
           (str/starts-with? (name room-id) (str (name world-id) "_fork_")))))

(defn in-view?
  "Does `room`'s view show durable Run `run`? A control room's shows every
   Run of its evidence plane, its forks' included, each tagged with its
   world (`:run/world`); a fork's only those whose world is a fork below
   it, or that were admitted in it (`:run/room`)."
  [room run]
  (let [control (control-room room)]
    (or (= (:id control) (:id room))
        (within? (:id room) (:run/world run))
        (within? (:id room) (:run/room run)))))
