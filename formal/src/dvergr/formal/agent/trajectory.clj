(ns dvergr.formal.agent.trajectory
  "Captured observations and event ownership at one binary trajectory fork."
  (:require [ansatz.core :as a]))
(a/load-init!)

(a/structure TrajBranch []
  (observations (=> Nat (Option Nat)))
  (localEvents (List Nat)))

(a/structure TrajFork []
  (prefixEvents (List Nat))
  (left TrajBranch)
  (right TrajBranch))

(a/structure TrajRead []
  (value (Option Nat))
  (branch TrajBranch))

(a/defn traj-fork [events :- (List Nat), observations :- (=> Nat (Option Nat))] TrajFork
  (TrajFork.mk events
               (TrajBranch.mk observations (List.nil Nat))
               (TrajBranch.mk observations (List.nil Nat))))

(a/defn traj-observe [branch :- TrajBranch, key :- Nat] (Option Nat)
  ((:observations branch) key))

(a/defn traj-read [branch :- TrajBranch, key :- Nat] TrajRead
  (TrajRead.mk (traj-observe branch key) branch))

;; The local log is newest first. An extension records a new event and
;; may install a new observation layer for that branch.
(a/defn traj-extend [branch :- TrajBranch, event :- Nat,
                    observations :- (=> Nat (Option Nat))] TrajBranch
  (TrajBranch.mk observations (List.cons Nat event (:localEvents branch))))

(a/defn traj-extend-left [forked :- TrajFork, event :- Nat,
                         observations :- (=> Nat (Option Nat))] TrajFork
  (TrajFork.mk (:prefixEvents forked)
               (traj-extend (:left forked) event observations)
               (:right forked)))

(a/defn traj-extend-right [forked :- TrajFork, event :- Nat,
                          observations :- (=> Nat (Option Nat))] TrajFork
  (TrajFork.mk (:prefixEvents forked)
               (:left forked)
               (traj-extend (:right forked) event observations)))

(a/defn traj-event-count [events :- (List Nat), event :- Nat] Nat
  (match events nil 0
         (cons head tail)
         (+ (if (Nat.beq head event) 1 0) (traj-event-count tail event))))

(a/defn traj-accounted-count [forked :- TrajFork, event :- Nat] Nat
  (+ (traj-event-count (:prefixEvents forked) event)
     (+ (traj-event-count (:localEvents (:left forked)) event)
        (traj-event-count (:localEvents (:right forked)) event))))

(a/theorem traj-children-see-capture
  [events :- (List Nat), observations :- (=> Nat (Option Nat)), key :- Nat]
  (And (= (traj-observe (:left (traj-fork events observations)) key) (observations key))
       (= (traj-observe (:right (traj-fork events observations)) key) (observations key)))
  (exact (And.intro (Eq.refl _) (Eq.refl _))))

(a/theorem traj-read-preserves-branch [branch :- TrajBranch, key :- Nat]
  (And (= (:value (traj-read branch key)) (traj-observe branch key))
       (= (:branch (traj-read branch key)) branch))
  (exact (And.intro (Eq.refl _) (Eq.refl _))))

(a/theorem traj-prefix-accounted
  [forked :- TrajFork, event :- Nat]
  (=> (= (traj-event-count (:localEvents (:left forked)) event) 0)
      (= (traj-event-count (:localEvents (:right forked)) event) 0)
      (= (traj-accounted-count forked event) (traj-event-count (:prefixEvents forked) event)))
  (intro left-fresh right-fresh)
  (simp [traj-accounted-count left-fresh right-fresh]))

(a/theorem traj-prefix-once
  [forked :- TrajFork, event :- Nat]
  (=> (= (traj-event-count (:prefixEvents forked) event) 1)
      (= (traj-event-count (:localEvents (:left forked)) event) 0)
      (= (traj-event-count (:localEvents (:right forked)) event) 0)
      (= (traj-accounted-count forked event) 1))
  (intro prefix-owns left-fresh right-fresh)
  (exact (Eq.trans (traj-prefix-accounted forked event left-fresh right-fresh) prefix-owns)))

(a/theorem traj-left-extension-frame
  [forked :- TrajFork, event :- Nat, observations :- (=> Nat (Option Nat))]
  (And (= (:prefixEvents (traj-extend-left forked event observations)) (:prefixEvents forked))
       (= (:right (traj-extend-left forked event observations)) (:right forked)))
  (exact (And.intro (Eq.refl _) (Eq.refl _))))

(a/theorem traj-right-extension-frame
  [forked :- TrajFork, event :- Nat, observations :- (=> Nat (Option Nat))]
  (And (= (:prefixEvents (traj-extend-right forked event observations)) (:prefixEvents forked))
       (= (:left (traj-extend-right forked event observations)) (:left forked)))
  (exact (And.intro (Eq.refl _) (Eq.refl _))))

(a/theorem traj-sibling-extensions-commute
  [forked :- TrajFork, left-event :- Nat, left-observations :- (=> Nat (Option Nat)),
   right-event :- Nat, right-observations :- (=> Nat (Option Nat))]
  (= (traj-extend-right (traj-extend-left forked left-event left-observations)
                        right-event right-observations)
     (traj-extend-left (traj-extend-right forked right-event right-observations)
                       left-event left-observations))
  (rfl))

(a/theorem traj-fresh-left-event-once
  [forked :- TrajFork, event :- Nat, observations :- (=> Nat (Option Nat))]
  (=> (= (traj-accounted-count forked event) 0)
      (= (traj-accounted-count (traj-extend-left forked event observations) event) 1))
  (intro fresh)
  (simp [traj-accounted-count traj-extend-left traj-extend traj-event-count Nat.beq_refl])
  (simp only [traj-accounted-count] at fresh)
  (omega))

(a/theorem traj-fresh-right-event-once
  [forked :- TrajFork, event :- Nat, observations :- (=> Nat (Option Nat))]
  (=> (= (traj-accounted-count forked event) 0)
      (= (traj-accounted-count (traj-extend-right forked event observations) event) 1))
  (intro fresh)
  (simp [traj-accounted-count traj-extend-right traj-extend traj-event-count Nat.beq_refl])
  (simp only [traj-accounted-count] at fresh)
  (omega))

(a/theorem traj-left-extension-preserves-other-count
  [forked :- TrajFork, event :- Nat, other :- Nat, observations :- (=> Nat (Option Nat))]
  (=> (= (Nat.beq event other) false)
      (= (traj-accounted-count (traj-extend-left forked event observations) other)
         (traj-accounted-count forked other)))
  (intro distinct)
  (simp [traj-accounted-count traj-extend-left traj-extend traj-event-count distinct]))

(a/theorem traj-right-extension-preserves-other-count
  [forked :- TrajFork, event :- Nat, other :- Nat, observations :- (=> Nat (Option Nat))]
  (=> (= (Nat.beq event other) false)
      (= (traj-accounted-count (traj-extend-right forked event observations) other)
         (traj-accounted-count forked other)))
  (intro distinct)
  (simp [traj-accounted-count traj-extend-right traj-extend traj-event-count distinct]))
