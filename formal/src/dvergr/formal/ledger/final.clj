(ns dvergr.formal.ledger.final
  "Stage 0b, decision 7: when a wallet's return is final, and what blocks it.

  T is the wallet's subtree: any account set without the source and the sink (for the
  attenuation reading, one closed under `par`: its reservations and holds). `return-all` checks
  no blockers, as the code checks none; the blockers name what can still change T after it:

    resv d          a record paid from T that is not settled (its release or hold is still to come)
    inbound d slot  a frozen command not yet final that would move value into T from outside
    nested v        another account of T that still holds something
    hold h          a hold wallet of T that still holds something (nothing ever returns a hold)

  `sys-final s T w`: w's return ran, no blocker, T holds nothing. What is proved of it:
  - `sys-final-stable` is a frame: a segment whose commands post no credit into T from outside
    it (`sys-fenced`, a fence on the transfers a step posts, not on what a step creates) leaves an
    empty T empty. It uses only that T is empty; w's return and the blockers play no part.
  - `sys-submit-fenced`: in one state with no inbound blocker, resubmitting an existing frozen
    command is fenced. That this persists under steps that create nothing inbound (so that the
    fence would restrict only what is created later) is not proved.
  - Each blocker kind is shown live by a computed trace from the installation (`sys-late-*`): a
    step allowed in a reachable state credits w after its return ran (resv, inbound, nested), or
    the hold keeps value after it (hold). That is what the blockers are for; no theorem shows
    that their absence is enough."
  (:require [ansatz.core :as a]
            [dvergr.formal.ledger.state :refer :all]
            [dvergr.formal.ledger.step :refer :all]
            [dvergr.formal.ledger.posting :refer :all]
            [dvergr.formal.ledger.inv :refer :all]
            [dvergr.formal.ledger.theorems :refer :all]
            [dvergr.formal.ledger.subtree :refer :all]
            [dvergr.formal.ledger.sys :refer :all]
            [dvergr.formal.ledger.sys-theorems :refer :all]))

(a/inductive Block [] (resv [d Nat]) (nested [w Nat]) (inbound [d Nat] [slot Nat]) (hold [h Nat]))

;; a transfer into T from outside it
(a/defn led-inx [T :- (=> Nat Bool), x :- LedXfer] Bool (Bool.and (T (:dst x)) (Bool.not (T (:src x)))))

(a/defn led-blk-app [xs :- (List Block), ys :- (List Block)] (List Block)
  (match xs nil ys (cons h t) (List.cons Block h (led-blk-app t ys))))

(a/defn led-pos [l :- Led, y :- Nat, us :- (List Nat)] Bool
  (match us nil false (cons u t) (Bool.or (Nat.blt 0 ((:bal l) y u)) (led-pos l y t))))

(a/defn led-blk-accts [l :- Led, T :- (=> Nat Bool), w :- Nat, as :- (List LedAcct)] (List Block)
  (match as nil (List.nil Block)
         (cons a t) (if (Bool.and (Bool.and (T (:id a)) (Bool.not (Nat.beq (:id a) w))) (led-pos l (:id a) (:units l)))
                      (List.cons Block (if (Nat.beq (:purpose a) led-hold) (Block.hold (:id a)) (Block.nested (:id a)))
                                 (led-blk-accts l T w t))
                      (led-blk-accts l T w t))))

(a/defn led-blk-pends [T :- (=> Nat Bool), d :- Nat, rr :- Bool, ps :- (List LedPend)] (List Block)
  (match ps nil (List.nil Block)
         (cons p t) (if (Bool.and (Bool.not (led-pend-final rr p)) (led-inx T (:x p)))
                      (List.cons Block (Block.inbound d (:slot p)) (led-blk-pends T d rr t))
                      (led-blk-pends T d rr t))))

(a/defn led-blk-in [T :- (=> Nat Bool), ds :- (List LedDisp)] (List Block)
  (match ds nil (List.nil Block)
         (cons d t) (led-blk-app (led-blk-pends T (:id d) (led-rr d) (:cmds d)) (led-blk-in T t))))

(a/defn led-blk-resv [T :- (=> Nat Bool), ds :- (List LedDisp)] (List Block)
  (match ds nil (List.nil Block)
         (cons d t) (if (Bool.and (T (:payer d)) (Bool.not (:settled d)))
                      (List.cons Block (Block.resv (:id d)) (led-blk-resv T t))
                      (led-blk-resv T t))))

(a/defn sys-inbound [s :- Sys, T :- (=> Nat Bool)] (List Block) (led-blk-in T (:disps s)))

(a/defn sys-blockers [s :- Sys, T :- (=> Nat Bool), w :- Nat] (List Block)
  (led-blk-app (led-blk-resv T (:disps s))
               (led-blk-app (sys-inbound s T) (led-blk-accts (:led s) T w (:accts (:led s))))))

(a/defn led-tzero [l :- Led, T :- (=> Nat Bool)] Prop
  (forall [y :- Nat, k :- Nat] (=> (= (T y) true) (= ((:bal l) y k) 0))))

(a/defn sys-final [s :- Sys, T :- (=> Nat Bool), w :- Nat] Prop
  (And (= (led-nat-mem w (:done s)) true)
  (And (= (sys-blockers s T w) (List.nil Block)) (led-tzero (:led s) T))))

;; ---------------------------------------------------------------------------
;; The creation fence: no command posts a credit into T from outside it

(a/defn led-cmd-fenced [T :- (=> Nat Bool), c :- LedCmd] Bool
  (match (led-cmd-xfer c) none true (some x) (Bool.not (led-inx T x))))
(a/defn led-cmds-fenced [T :- (=> Nat Bool), cs :- (List LedCmd)] Bool
  (match cs nil true (cons c t) (Bool.and (led-cmd-fenced T c) (led-cmds-fenced T t))))

(a/defn sys-cmd-fenced [T :- (=> Nat Bool), s :- Sys, c :- SysCmd] Bool
  (match c
    (led lc) (led-cmd-fenced T lc)
    (call o k) true
    (reserve d) true
    (admit d x) true
    (plan d hold ps) true
    (submit d slot now ack) (match (led-find-disp (:disps s) d)
                              none true
                              (some r) (match (led-find-pend (:cmds r) slot)
                                         none true
                                         (some p) (Bool.not (led-inx T (:x p)))))
    (settle d) true
    (exit o k) true
    (seal o) true
    (charge w hold u id did cost has gaveup now) true
    (return-all w to rid eff now) (Bool.not (Bool.and (T to) (Bool.not (T w))))))

(a/defn sys-fenced [T :- (=> Nat Bool), s :- Sys, cs :- (List SysCmd)] Bool
  (match cs nil true (cons c t) (Bool.and (sys-cmd-fenced T s c) (sys-fenced T (:sys (sys-step s c)) t))))

;; ---------------------------------------------------------------------------
;; Safety: a fenced segment leaves an empty T empty

(a/theorem led-step-tzero [l :- Led, c :- LedCmd, T :- (=> Nat Bool)]
  (=> (= (T led-source) false) (led-tzero l T) (= (led-cmd-fenced T c) true) (led-tzero (:led (led-step l c)) T))
  (intros hs hz hf)
  (cases hc (Nat.beq (:res (led-step l c)) led-committed))
  (case false (rw [(led-atomic l c (Nat.ne_of_beq_eq_false hc))]) (exact hz))
  (case true
    (have hc2 := (Nat.eq_of_beq_eq_true hc))
    (cases hx (led-cmd-xfer c))
    (case none
      (cases c)
      (case (xfer x now) (simp [led-cmd-xfer] at hx))
      (case (open w)
        (have ok := (led-open-new _ _ hc2))
        (obtain [f e] := ok)
        (rw [e])
        (intros y k ty)
        (simp only [led-add-acct])
        (exact (hz y k ty)))
      (case (alloc w x) (simp [led-cmd-xfer] at hx))
      (case (unit u d)
        (have fr := (led-unit-frame l u d))
        (obtain [b a r] := fr)
        (intros y k ty)
        (rw [b])
        (exact (hz y k ty))))
    (case (some x)
      (simp only [led-cmd-fenced hx] at hf)
      (have dd := (led-step-did _ _ _ hc2 hx))
      (obtain [d1 d2 d3 d4 d5 d6] := dd)
      (simp only [led-did] at d1)
      (obtain [di dm dr] := d1)
      (have sf := (led-shape-facts _ d2))
      (obtain [ne dist] := sf)
      (intros y k ty)
      (have ey := (di y k))
      (have z := (hz y k ty))
      (cases ed (Nat.beq y (:dst x)))
      (case false
        (simp only [led-cr ed] at ey)
        (rw [z] at ey)
        (omega))
      (case true
        (have yd := (Nat.eq_of_beq_eq_true ed))
        (rw [yd] at ty z ey)
        (rw [yd])
        (have tsrc (= (T (:src x)) true))
        (cases ts (T (:src x)))
        (case true (rfl))
        (case false (simp [led-inx ty ts] at hf))
        (have nsrc (Not (= (:src x) led-source)))
        (intro e) (rw [e] at tsrc) (rw [hs] at tsrc) (exact (Bool.noConfusion tsrc))
        (have nd (Not (= (:dst x) (:src x))))
        (intro e) (exact (ne (Eq.symm e)))
        (have es := (di (:src x) k))
        (have zs := (hz (:src x) k tsrc))
        (simp only [led-dr led-cr Nat.beq_refl (led-beq-ne _ _ nsrc) (led-beq-ne _ _ ne) Bool.true_and Bool.not_false] at es)
        (simp only [led-dr led-cr Nat.beq_refl (led-beq-ne _ _ nd) Bool.false_and] at ey)
        (rw [zs] at es)
        (omega)))))

(a/theorem led-run-tzero [cs :- (List LedCmd), T :- (=> Nat Bool)]
  (forall [l :- Led] (=> (= (T led-source) false) (led-tzero l T) (= (led-cmds-fenced T cs) true)
                         (led-tzero (led-exec l cs) T)))
  (induction cs)
  (case nil (intros l hs hz hf) (exact hz))
  (case (cons c t ih)
    (intros l hs hz hf)
    (simp only [led-cmds-fenced Bool.and_eq_true] at hf)
    (obtain [f1 f2] := hf)
    (exact (ih _ hs (led-step-tzero l c T hs hz f1) f2))))

(a/theorem led-cmds-cat-fenced [xs :- (List LedCmd), ys :- (List LedCmd), T :- (=> Nat Bool)]
  (=> (= (led-cmds-fenced T xs) true) (= (led-cmds-fenced T ys) true) (= (led-cmds-fenced T (led-cmds-cat xs ys)) true))
  (induction xs)
  (case nil (intros a b) (exact b))
  (case (cons h t ih)
    (intros a b)
    (simp only [led-cmds-fenced Bool.and_eq_true] at a)
    (obtain [a1 a2] := a)
    (simp [led-cmds-cat led-cmds-fenced a1 (ih a2 b)])))

(a/theorem led-one-consume-fenced [b :- Bool, id :- Nat, src :- Nat, u :- Nat, n :- Nat, now :- Nat, T :- (=> Nat Bool)]
  (=> (= (T led-sink) false)
      (= (led-cmds-fenced T (led-one b (LedCmd.xfer (led-consume1 id src u n) now))) true))
  (intro hk)
  (cases b)
  (all_goals (simp [led-one led-cmds-fenced led-cmd-fenced led-cmd-xfer led-consume1 led-inx hk])))

(a/theorem led-charge-fenced [l :- Led, w :- Nat, hold :- Nat, u :- Nat, id :- Nat, did :- Nat, cost :- Nat, has :- Nat,
                              gaveup :- Bool, now :- Nat, T :- (=> Nat Bool)]
  (=> (= (T led-sink) false)
      (= (led-cmds-fenced T (:cmds (led-charge l w hold u id did cost has gaveup now))) true))
  (intro hk)
  (simp only [led-charge])
  (cases ok (led-draw-ok l hold u id did cost has now))
  (case false (simp [led-cmds-fenced]))
  (case true
    (simp only [led-draw-cmds led-debit-cmds])
    (exact (led-cmds-cat-fenced _ _ T (led-one-consume-fenced _ _ _ _ _ _ T hk) (led-one-consume-fenced _ _ _ _ _ _ T hk)))))

(a/theorem led-return-all-fenced [l :- Led, w :- Nat, to :- Nat, rid :- Nat, eff :- (Option Nat), now :- Nat, T :- (=> Nat Bool)]
  (=> (= (Bool.not (Bool.and (T to) (Bool.not (T w)))) true)
      (= (led-cmds-fenced T (:cmds (led-return-all l w to rid eff now))) true))
  (intro hf)
  (simp only [led-return-all])
  (split)
  (all_goals (simp [led-cmds-fenced led-cmd-fenced led-cmd-xfer led-inx]))
  (all_goals (cases ht (T to)))
  (all_goals (cases hw (T w)))
  (all_goals (first (simp [ht hw]) (simp [ht hw] at hf))))

;; the ledger commands a fenced 0b command runs are fenced
(a/theorem sys-cmds-fenced [s :- Sys, c :- SysCmd, T :- (=> Nat Bool)]
  (=> (= (T led-sink) false) (= (sys-cmd-fenced T s c) true)
      (= (led-cmds-fenced T (:cmds (sys-eff s c))) true))
  (intros hk hf)
  (cases c)
  (case (led lc)
    (have h2 (= (led-cmd-fenced T lc) true))
    (exact hf)
    (show (= (led-cmds-fenced T (List.cons LedCmd lc (List.nil LedCmd))) true))
    (simp [led-cmds-fenced h2]))
  (case (submit d slot now ack)
    (simp only [sys-cmd-fenced] at hf)
    (simp only [sys-eff sys-submit])
    (cases hd (led-find-disp (:disps s) d))
    (case none (simp [sys-keep led-cmds-fenced]))
    (case (some r)
      (simp only [hd] at hf)
      (simp only [])
      (cases hp (led-find-pend (:cmds r) slot))
      (case none (simp [sys-keep led-cmds-fenced]))
      (case (some p)
        (simp only [hp] at hf)
        (simp only [])
        (cases hc (Bool.and (led-call-has (:calls s) (:owner r) (:call r)) (Bool.not (led-pend-final (led-rr r) p))))
        (case false (simp [hc sys-keep led-cmds-fenced]))
        (case true
          (simp only [hc sys-submit-go])
          (cases ha (Nat.beq ack led-ack-none))
          (case true (simp [ha sys-disps led-cmds-fenced]))
          (case false (simp [ha led-cmds-fenced led-cmd-fenced led-cmd-xfer hf]))))))
  (case (charge w hold u id did cost has gaveup now)
    (simp only [sys-eff sys-ledger])
    (exact (led-charge-fenced _ _ _ _ _ _ _ _ _ _ T hk)))
  (case (return-all w to rid eff now)
    (simp only [sys-cmd-fenced] at hf)
    (simp only [sys-eff sys-ledger])
    (exact (led-return-all-fenced _ _ _ _ _ _ T hf)))
  (case (admit d x)
    (simp only [sys-eff sys-admit])
    (cases hd (led-find-disp (:disps s) d))
    (case none (simp [sys-keep led-cmds-fenced]))
    (case (some r)
      (cases hc (Bool.and (Bool.and (led-call-active (:calls s) (:owner r) (:call r))
                                    (Bool.not (led-nat-mem (:owner r) (:sealed s))))
                          (Bool.and (Bool.not (:planned r)) (led-slot-free (:cmds r) led-slot-admission))))
      (all_goals (simp [hc sys-keep sys-disps led-cmds-fenced]))))
  (case (plan d hold ps)
    (simp only [sys-eff sys-plan])
    (cases hd (led-find-disp (:disps s) d))
    (case none (simp [sys-keep led-cmds-fenced]))
    (case (some r)
      (cases hc (Bool.and (led-call-has (:calls s) (:owner r) (:call r))
                          (Bool.and (Bool.not (:planned r)) (led-plan-ok ps (:cmds r)))))
      (all_goals (simp [hc sys-keep led-cmds-fenced]))))
  (case (settle d)
    (simp only [sys-eff sys-settle])
    (cases hd (led-find-disp (:disps s) d))
    (case none (simp [sys-keep led-cmds-fenced]))
    (case (some r)
      (cases hc (Bool.and (led-call-has (:calls s) (:owner r) (:call r)) (Bool.and (:planned r) (led-disp-final r))))
      (all_goals (simp [hc sys-keep sys-disps led-cmds-fenced]))))
  (all_goals (simp only [sys-eff sys-call sys-reserve sys-exit]))
  (all_goals (repeat (split)))
  (all_goals (simp [sys-keep sys-disps led-cmds-fenced])))

;; A segment that posts no credit into T from outside it leaves an empty T empty
(a/theorem sys-final-stable-run [T :- (=> Nat Bool), cs :- (List SysCmd)]
  (forall [s :- Sys] (=> (= (T led-source) false) (= (T led-sink) false) (led-tzero (:led s) T)
                         (= (sys-fenced T s cs) true) (led-tzero (:led (sys-run s cs)) T)))
  (induction cs)
  (case nil (intros s hs hk hz hf) (exact hz))
  (case (cons c t ih)
    (intros s hs hk hz hf)
    (simp only [sys-fenced Bool.and_eq_true] at hf)
    (obtain [f1 f2] := hf)
    (have z1 := (led-run-tzero (:cmds (sys-eff s c)) T (:led s) hs hz (sys-cmds-fenced s c T hk f1)))
    (exact (ih (:sys (sys-step s c)) hs hk z1 f2))))

;; Theorem (frame): from any state where T is empty (a final state's third fact, the only one it
;; needs), a segment fenced on its postings into T leaves T empty
(a/theorem sys-final-stable [s :- Sys, T :- (=> Nat Bool), cs :- (List SysCmd)]
  (=> (= (T led-source) false) (= (T led-sink) false) (led-tzero (:led s) T) (= (sys-fenced T s cs) true)
      (led-tzero (:led (sys-run s cs)) T))
  (intros hs hk hz hf)
  (exact (sys-final-stable-run T cs s hs hk hz hf)))

;; with no inbound blocker, submitting any frozen command is fenced already
(a/theorem led-blk-pends-nil [T :- (=> Nat Bool), d :- Nat, rr :- Bool, ps :- (List LedPend), slot :- Nat, p :- LedPend]
  (=> (= (led-blk-pends T d rr ps) (List.nil Block)) (= (led-find-pend ps slot) (Option.some LedPend p))
      (= (led-pend-final rr p) false) (= (led-inx T (:x p)) false))
  (induction ps)
  (case nil (intros h f n) (simp [led-find-pend] at f))
  (case (cons h t ih)
    (intros hb f n)
    (cases c1 (Bool.and (Bool.not (led-pend-final rr h)) (led-inx T (:x h))))
    (case true (simp [led-blk-pends c1] at hb))
    (case false
      (simp only [led-blk-pends c1] at hb)
      (cases e (Nat.beq (:slot h) slot))
      (case true
        (simp only [led-find-pend e Option.some.injEq] at f)
        (rw [f] at c1)
        (simp [n] at c1)
        (exact c1))
      (case false (simp only [led-find-pend e] at f) (exact (ih hb f n))))))

(a/theorem led-blk-app-nil [xs :- (List Block), ys :- (List Block)]
  (=> (= (led-blk-app xs ys) (List.nil Block)) (And (= xs (List.nil Block)) (= ys (List.nil Block))))
  (cases xs)
  (case nil (intro h) (simp [led-blk-app] at h) (exact (And.intro rfl h)))
  (case (cons h t) (intro e) (simp [led-blk-app] at e)))

(a/theorem led-blk-in-nil [T :- (=> Nat Bool), ds :- (List LedDisp), d :- Nat, r :- LedDisp]
  (=> (= (led-blk-in T ds) (List.nil Block)) (= (led-find-disp ds d) (Option.some LedDisp r))
      (= (led-blk-pends T (:id r) (led-rr r) (:cmds r)) (List.nil Block)))
  (induction ds)
  (case nil (intros h f) (simp [led-find-disp] at f))
  (case (cons h t ih)
    (intros hb f)
    (simp only [led-blk-in] at hb)
    (have sp := (led-blk-app-nil _ _ hb))
    (obtain [s1 s2] := sp)
    (cases e (Nat.beq (:id h) d))
    (case true (simp only [led-find-disp e Option.some.injEq] at f) (rw [(Eq.symm f)]) (exact s1))
    (case false (simp only [led-find-disp e] at f) (exact (ih s2 f)))))

(a/theorem sys-submit-fenced [s :- Sys, T :- (=> Nat Bool), d :- Nat, slot :- Nat, now :- Nat, ack :- Nat,
                              r :- LedDisp, p :- LedPend]
  (=> (= (sys-inbound s T) (List.nil Block))
      (= (led-find-disp (:disps s) d) (Option.some LedDisp r)) (= (led-find-pend (:cmds r) slot) (Option.some LedPend p))
      (= (led-pend-final (led-rr r) p) false)
      (= (sys-cmd-fenced T s (SysCmd.submit d slot now ack)) true))
  (intros hb hd hp hn)
  (simp only [sys-inbound] at hb)
  (have bp := (led-blk-in-nil _ _ _ _ hb hd))
  (have ni := (led-blk-pends-nil _ _ _ _ _ _ bp hp hn))
  (simp [sys-cmd-fenced hd hp ni]))
