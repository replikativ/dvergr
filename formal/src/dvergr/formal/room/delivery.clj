(ns dvergr.formal.room.delivery
  "One immutable workflow operation, one commodity, serialized host transitions.
   A claim costs one unit. Replacing the current worker returns its remainder.
   The runtime supplies the truth of permission and digest checks."
  (:require [ansatz.core :as a]))

(a/load-init!)

(a/structure RoomDelivery []
  (manager Nat) (worker Nat) (spent Nat)
  (claimed Bool) (answered Bool) (published Bool))

(a/inductive RoomEvent []
  (grant [amount Nat])
  (request [permitted Bool] [matches Bool])
  (answer [matches Bool])
  (publish [current Bool])
  (handoff [successor Nat])
  (resample [copies Nat]))

(a/defn room-start [budget :- Nat] RoomDelivery
  (RoomDelivery.mk budget 0 0 false false false))

(a/defn room-step [s :- RoomDelivery, e :- RoomEvent] RoomDelivery
  (match e
    (grant n)
    (if (Nat.ble n (:manager s))
      (RoomDelivery.mk (- (:manager s) n) (+ (:worker s) n) (:spent s)
                       (:claimed s) (:answered s) (:published s))
      s)
    (request permitted matches)
    (if (Bool.and (Bool.and permitted matches)
                  (Bool.and (Bool.not (:claimed s)) (Nat.ble 1 (:worker s))))
      (RoomDelivery.mk (:manager s) (- (:worker s) 1) (+ (:spent s) 1)
                       true (:answered s) (:published s))
      s)
    (answer matches)
    (if (Bool.and matches (:claimed s))
      (RoomDelivery.mk (:manager s) (:worker s) (:spent s) (:claimed s) true (:published s))
      s)
    (publish current)
    (if (Bool.and current (:answered s))
      (RoomDelivery.mk (:manager s) (:worker s) (:spent s) (:claimed s) (:answered s) true)
      s)
    (handoff successor)
    (RoomDelivery.mk (+ (:manager s) (:worker s)) 0 (:spent s)
                     (:claimed s) (:answered s) (:published s))
    (resample copies) s))

(a/defn room-run [s :- RoomDelivery, events :- (List RoomEvent)] RoomDelivery
  (match events nil s
         (cons head tail) (room-run (room-step s head) tail)))

(a/defn room-total [s :- RoomDelivery] Nat
  (+ (:manager s) (+ (:worker s) (:spent s))))

;; One unclaimed right can become one debit. A replay never restores the right.
(a/defn room-right [s :- RoomDelivery] Nat
  (+ (:spent s) (if (:claimed s) 0 1)))

(a/theorem room-step-accounts [s :- RoomDelivery, e :- RoomEvent]
  (And (= (room-total (room-step s e)) (room-total s))
       (= (room-right (room-step s e)) (room-right s)))
  (cases e)
  (case (grant n)
    (cases h (Nat.ble n (:manager s)))
    (simp [room-step h])
    (have le := (Nat.le_of_ble_eq_true h))
    (simp [room-step h room-total room-right])
    (omega))
  (case (request p m)
    (cases h (Bool.and (Bool.and p m) (Bool.and (Bool.not (:claimed s)) (Nat.ble 1 (:worker s)))))
    (simp [room-step h])
    (simp [room-step h room-total room-right])
    (simp only [Bool.and_eq_true] at h)
    (have le := (Nat.le_of_ble_eq_true (And.right (And.right h))))
    (cases hc (:claimed s))
    (simp [hc])
    (omega)
    (simp [hc] at h))
  (case (answer m)
    (cases h (Bool.and m (:claimed s)))
    (all_goals (simp [room-step h room-total room-right])))
  (case (publish c)
    (cases h (Bool.and c (:answered s)))
    (all_goals (simp [room-step h room-total room-right])))
  (case (handoff w)
    (simp [room-step room-total room-right])
    (omega))
  (case (resample k) (simp [room-step])))

(a/defn room-ordered [s :- RoomDelivery] Prop
  (And (=> (= (:published s) true) (= (:answered s) true))
       (=> (= (:answered s) true) (= (:claimed s) true))))

(a/theorem room-step-ordered [s :- RoomDelivery, e :- RoomEvent]
  (=> (room-ordered s) (room-ordered (room-step s e)))
  (intro valid)
  (cases e)
  (case (grant n)
    (cases h (Nat.ble n (:manager s)))
    (all_goals (simp [room-step h room-ordered]))
    (all_goals (exact valid)))
  (case (request p m)
    (cases h (Bool.and (Bool.and p m) (Bool.and (Bool.not (:claimed s)) (Nat.ble 1 (:worker s)))))
    (simp [room-step h])
    (exact valid)
    (simp [room-step h room-ordered])
    (exact (And.left valid)))
  (case (answer m)
    (cases h (Bool.and m (:claimed s)))
    (simp [room-step h])
    (exact valid)
    (simp [room-step h room-ordered])
    (simp only [Bool.and_eq_true] at h)
    (exact (And.right h)))
  (case (publish c)
    (cases h (Bool.and c (:answered s)))
    (simp [room-step h])
    (exact valid)
    (simp [room-step h room-ordered])
    (simp only [Bool.and_eq_true] at h)
    (exact (And.intro (And.right h) (And.right valid))))
  (case (handoff w) (exact valid))
  (case (resample k) (exact valid)))

(a/theorem room-trace [s :- RoomDelivery, events :- (List RoomEvent)]
  (=> (room-ordered s)
      (And (room-ordered (room-run s events))
           (And (= (room-total (room-run s events)) (room-total s))
                (= (room-right (room-run s events)) (room-right s)))))
  (induction events generalizing s)
  (case nil (intro h) (simp [room-run h]))
  (case (cons e es ih)
    (intro h)
    (have step := (room-step-accounts s e))
    (have rest := (ih (room-step s e) (room-step-ordered s e h)))
    (simp only [room-run])
    (exact (And.intro (And.left rest)
                      (And.intro (Eq.trans (And.left (And.right rest)) (And.left step))
                                 (Eq.trans (And.right (And.right rest)) (And.right step)))))))

(a/theorem room-safe [budget :- Nat, events :- (List RoomEvent)]
  (And (= (room-total (room-run (room-start budget) events)) budget)
       (And (<= (:spent (room-run (room-start budget) events)) 1)
            (room-ordered (room-run (room-start budget) events))))
  (have init (room-ordered (room-start budget))) (simp [room-ordered room-start])
  (have trace := (room-trace (room-start budget) events init))
  (apply And.intro)
  (exact (Eq.trans (And.left (And.right trace)) (Eq.refl _)))
  (apply And.intro)
  (have bound := (And.right (And.right trace)))
  (simp only [room-right] at bound)
  (omega)
  (exact (And.left trace)))

(a/theorem room-replay [s :- RoomDelivery, permitted :- Bool, matches :- Bool]
  (=> (= (:claimed s) true)
      (= (room-step s (RoomEvent.request permitted matches)) s))
  (intro h) (simp [room-step h]))

(a/theorem room-refusal [s :- RoomDelivery, b :- Bool]
  (And (= (room-step s (RoomEvent.request false b)) s)
       (And (= (room-step s (RoomEvent.request b false)) s)
            (= (room-step s (RoomEvent.publish false)) s)))
  (simp [room-step]))

(a/theorem room-no-evidence [s :- RoomDelivery]
  (=> (= (:answered s) false)
      (= (room-step s (RoomEvent.publish true)) s))
  (intro h) (simp [room-step h]))

(a/theorem room-no-overdraft [s :- RoomDelivery, n :- Nat]
  (=> (= (Nat.ble n (:manager s)) false)
      (= (room-step s (RoomEvent.grant n)) s))
  (intro h) (simp [room-step h]))

(a/theorem room-handoff-unfunded [s :- RoomDelivery, next :- Nat]
  (= (room-step (room-step s (RoomEvent.handoff next)) (RoomEvent.request true true))
     (room-step s (RoomEvent.handoff next)))
  (simp [room-step]))
