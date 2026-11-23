(ns dvergr.formal.ledger.step
  "Stage 0a: the commands of one ledger, its step function and its reachable states.

  The checks run in the order the implementation runs them (re-read for this model, and
  confirmed by the recorded fixtures):

  transfer (Kontor `transfer!`, dvergr's `-transfer-resources!`)
    a receipt with the id exists -> replay: unknown commodity, duplicate coordinate, unknown
      account, then duplicate (the same command) or conflict. Nothing is written.
    otherwise -> shape (kind, source /= destination, a non-empty vector of positive amounts
      with distinct commodities), route (the account kinds the transfer kind needs), posting
      (every wallet coordinate stays non-negative), installed commodities; then commit:
      every coordinate posts and the receipt is added, in one step.
  open (dvergr `open-account!`)
    invalid purpose -> shape. An existing account: a different purpose or a different named
    owner is a conflict, an unknown named owner is unknown, else a duplicate. A new wallet:
    an unknown owner, then a :run wallet that does not name its own Run (shape).
  alloc (dvergr `-allocate-resource-wallet!`: open a Run's wallet and grant into it, together)
    a receipt with the transfer's id exists -> the wallet must exist (route) and re-open as a
      duplicate, then the transfer replays as above.
    otherwise -> shape (purpose and transfer), the wallet must not exist yet, then the transfer
      checks on the ledger with the new wallet, then the transaction guard: the owner is a
      Run, the transfer is a grant into the wallet, the Run is not terminal; commodities; a
      :run wallet names its Run.
  unit (Kontor `install-unit!`): idempotent.

  A refusal or replay returns the ledger it was given (by construction, and `led-atomic`)."
  (:require [ansatz.core :as a]
            [dvergr.formal.ledger.state :refer :all]))

(a/structure LedOut [] (led Led) (res Nat))

(a/inductive LedCmd []
  (xfer [x LedXfer] [now Nat])          ; `now`: the writer's clock, for dates the request omits
  (open [w LedWallet])
  (alloc [w LedWallet] [x LedXfer] [now Nat])
  (unit [c Nat]))

;; the environment: entities appear (a chat, a Run) and Runs end
(a/inductive LedEnv []
  (born [e LedEnt])
  (ends [run Nat]))

;; ---------------------------------------------------------------------------
;; Checks

(a/defn led-purpose-ok [p :- Nat] Bool (Bool.and (Nat.blt 0 p) (Nat.ble p led-hold)))

(a/defn led-shape-ok [x :- LedXfer] Bool
  (Bool.and (Bool.and (Nat.ble (:kind x) led-return) (Bool.not (Nat.beq (:src x) (:dst x))))
            (Bool.and (Nat.blt 0 (led-len (:coords x)))
                      (Bool.and (led-positive (:coords x)) (led-distinct (:coords x))))))

;; Kontor's topology: mint source -> wallet, grant and return wallet -> wallet, consume wallet -> sink
(a/defn led-route-ok [l :- Led, x :- LedXfer] Bool
  (if (Nat.beq (:kind x) led-mint)
    (Bool.and (Nat.beq (led-kind-of l (:src x)) led-source-kind) (Nat.beq (led-kind-of l (:dst x)) led-wallet-kind))
    (Bool.and (Nat.beq (led-kind-of l (:src x)) led-wallet-kind)
              (Nat.beq (led-kind-of l (:dst x))
                       (if (Nat.beq (:kind x) led-consume) led-sink-kind led-wallet-kind)))))

;; ---------------------------------------------------------------------------
;; Posting

;; exact subtraction: none when y > x (the only Nat.sub of the model, behind its guard)
(a/defn led-sub [x :- Nat, y :- Nat] (Option Nat)
  (if (Nat.ble y x) (Option.some Nat (- x y)) (Option.none Nat)))

;; one coordinate: debit the source (the source account mints instead), then credit the destination
(a/defn led-debit [l :- Led, src :- Nat, h :- LedCoord] (Option Led)
  (if (Nat.beq src led-source)
    (Option.some Led (led-set-minted l (led-upd1 (:minted l) (:com h) (+ ((:minted l) (:com h)) (:amt h)))))
    (match (led-sub ((:bal l) src (:com h)) (:amt h))
      [none (Option.none Led)]
      [(some b) (Option.some Led (led-set-bal l (led-upd2 (:bal l) src (:com h) b)))])))

(a/defn led-credit [l :- Led, dst :- Nat, h :- LedCoord] Led
  (led-set-bal l (led-upd2 (:bal l) dst (:com h) (+ ((:bal l) dst (:com h)) (:amt h)))))

(a/defn led-post1 [l :- Led, src :- Nat, dst :- Nat, h :- LedCoord] (Option Led)
  (match (led-debit l src h) [none (Option.none Led)] [(some l1) (Option.some Led (led-credit l1 dst h))]))

;; every coordinate, or none if any would overdraw (Kontor checks the post-state of the whole vector;
;; with distinct commodities that is each coordinate against the balance before)
(a/defn led-post [l :- Led, src :- Nat, dst :- Nat, v :- (List LedCoord)] (Option Led)
  (match v [nil (Option.some Led l)]
         [(cons h t) (match (led-post1 l src dst h) [none (Option.none Led)] [(some l1) (led-post l1 src dst t)])]))

(a/defn led-or [o :- (Option Nat), d :- Nat] Nat (match o [none d] [(some v) v]))

(a/defn led-rcpt-of [x :- LedXfer, now :- Nat] LedRcpt
  (LedRcpt.mk x (led-or (:eff x) now) (led-or (:posted x) now)))

;; the fresh path from the route on: `l` is returned on refusal, `l1` is where the transfer posts
;; (l, or l with an allocation's new wallet) and `g` the check after posting (0 = pass)
(a/defn led-commit [l :- Led, l1 :- Led, x :- LedXfer, now :- Nat, g :- Nat] LedOut
  (if (led-route-ok l1 x)
    (match (led-post l1 (:src x) (:dst x) (:coords x))
      [none (LedOut.mk l led-refused-insufficient)]
      [(some l2) (if (Nat.beq g 0) (LedOut.mk (led-add-rcpt l2 (led-rcpt-of x now)) led-committed) (LedOut.mk l g))])
    (LedOut.mk l led-refused-route)))

;; ---------------------------------------------------------------------------
;; Replay (Kontor `assert-replay!`)

;; an explicit date must equal the receipt's; an omitted one is not compared
(a/defn led-opt-ok [o :- (Option Nat), v :- Nat] Bool (match o [none true] [(some d) (Nat.beq d v)]))

(a/defn led-same [r :- LedRcpt, x :- LedXfer] Bool
  (Bool.and (Bool.and (Bool.and (Nat.beq (:kind x) (:kind (:x r))) (Nat.beq (:src x) (:src (:x r))))
                      (Bool.and (Nat.beq (:dst x) (:dst (:x r))) (led-same-vec (:coords x) (:coords (:x r)))))
            (Bool.and (Nat.beq (:actor x) (:actor (:x r)))
                      (Bool.and (led-opt-ok (:eff x) (:eff r)) (led-opt-ok (:posted x) (:posted r))))))

(a/defn led-replay [l :- Led, x :- LedXfer, r :- LedRcpt] Nat
  (if (led-units-ok l (:coords x))
    (if (led-distinct (:coords x))
      (if (Bool.and (led-has-acct l (:src x)) (led-has-acct l (:dst x)))
        (if (led-same r x) led-duplicate led-conflict)
        led-refused-unknown)
      led-refused-shape)
    led-refused-unknown))

;; ---------------------------------------------------------------------------
;; Wallets

(a/defn led-wallet-acct [w :- LedWallet] LedAcct (LedAcct.mk (:id w) led-wallet-kind (:purpose w) (:owner w)))

;; a :run wallet must be owned by the Run whose id it has (dvergr's purpose guard)
(a/defn led-run-bad [l :- Led, w :- LedWallet] Bool
  (Bool.and (Nat.beq (:purpose w) led-run)
            (Bool.not (Bool.and (Nat.beq (:owner w) (:id w)) (led-ent-run l (:owner w))))))

;; re-opening an existing account (dvergr's purpose check, then Kontor's owner check)
(a/defn led-reopen [l :- Led, w :- LedWallet, r :- LedAcct] Nat
  (if (Nat.beq (:purpose r) (:purpose w))
    (if (Nat.beq (:owner w) 0)
      led-duplicate
      (if (led-ent-exists l (:owner w))
        (if (Nat.beq (:owner w) (:owner r)) led-duplicate led-conflict)
        led-refused-unknown))
    led-conflict))

(a/defn led-open [l :- Led, w :- LedWallet] LedOut
  (if (led-purpose-ok (:purpose w))
    (match (led-find-acct (:accts l) (:id w))
      [(some r) (LedOut.mk l (led-reopen l w r))]
      [none (if (Bool.and (Bool.not (Nat.beq (:owner w) 0)) (Bool.not (led-ent-exists l (:owner w))))
              (LedOut.mk l led-refused-unknown)
              (if (led-run-bad l w)
                (LedOut.mk l led-refused-shape)
                (LedOut.mk (led-add-acct l (led-wallet-acct w)) led-committed)))])
    (LedOut.mk l led-refused-shape)))

;; the allocation's checks after posting: dvergr's transaction guard, then the commodities and
;; the purpose guard (0 = pass)
(a/defn led-alloc-guard [l :- Led, w :- LedWallet, x :- LedXfer] Nat
  (if (Bool.and (led-ent-run l (:owner w))
                (Bool.and (Nat.beq (:kind x) led-grant) (Nat.beq (:dst x) (:id w))))
    (if (led-ent-terminal l (:owner w))
      led-refused-terminal
      (if (led-units-ok l (:coords x))
        (if (led-run-bad l w) led-refused-shape 0)
        led-refused-unknown))
    led-refused-run))

(a/defn led-alloc [l :- Led, w :- LedWallet, x :- LedXfer, now :- Nat] LedOut
  (match (led-find-rcpt (:rcpts l) (:id x))
    [(some r) (if (led-purpose-ok (:purpose w))
                (match (led-find-acct (:accts l) (:id w))
                  [none (LedOut.mk l led-refused-route)]
                  [(some a) (if (Nat.beq (led-reopen l w a) led-duplicate)
                              (LedOut.mk l (led-replay l x r))
                              (LedOut.mk l (led-reopen l w a)))])
                (LedOut.mk l led-refused-shape))]
    [none (if (Bool.and (led-purpose-ok (:purpose w)) (led-shape-ok x))
            (if (led-has-acct l (:id w))
              (LedOut.mk l led-refused-exists)
              (led-commit l (led-add-acct l (led-wallet-acct w)) x now (led-alloc-guard l w x)))
            (LedOut.mk l led-refused-shape))]))

(a/defn led-xfer [l :- Led, x :- LedXfer, now :- Nat] LedOut
  (match (led-find-rcpt (:rcpts l) (:id x))
    [(some r) (LedOut.mk l (led-replay l x r))]
    [none (if (led-shape-ok x)
            (led-commit l l x now (if (led-units-ok l (:coords x)) 0 led-refused-unknown))
            (LedOut.mk l led-refused-shape))]))

(a/defn led-unit [l :- Led, c :- Nat] LedOut
  (if (led-nat-mem c (:units l)) (LedOut.mk l led-duplicate) (LedOut.mk (led-add-unit l c) led-committed)))

;; ---------------------------------------------------------------------------
;; The step

(a/defn led-step [l :- Led, c :- LedCmd] LedOut
  (match c
    [(xfer x now) (led-xfer l x now)]
    [(open w) (led-open l w)]
    [(alloc w x now) (led-alloc l w x now)]
    [(unit u) (led-unit l u)]))

;; the transfer a command carries
(a/defn led-cmd-xfer [c :- LedCmd] (Option LedXfer)
  (match c
    [(xfer x now) (Option.some LedXfer x)]
    [(open w) (Option.none LedXfer)]
    [(alloc w x now) (Option.some LedXfer x)]
    [(unit u) (Option.none LedXfer)]))

(a/defn led-cmd-now [c :- LedCmd] Nat
  (match c [(xfer x now) now] [(open w) 0] [(alloc w x now) now] [(unit u) 0]))

(a/defn led-end-run [r :- Nat, e :- LedEnt] LedEnt
  (if (Nat.beq (:id e) r) (LedEnt.mk (:id e) (:run e) true) e))

(a/defn led-ents-map [r :- Nat, es :- (List LedEnt)] (List LedEnt)
  (match es [nil (List.nil LedEnt)] [(cons h t) (List.cons LedEnt (led-end-run r h) (led-ents-map r t))]))

(a/defn led-env-step [l :- Led, e :- LedEnv] Led
  (match e
    [(born n) (if (led-ent-exists l (:id n)) l (led-set-ents l (List.cons LedEnt n (:ents l))))]
    [(ends r) (led-set-ents l (led-ents-map r (:ents l)))]))

;; the ledgers reachable from Kontor's installation by commands (committed or not) and the
;; environment (entities appear, Runs end)
(a/inductive LReach [] :in Prop :indices [l Led]
  (init [l Led] [e (= l led-init)] :where [l])
  (step [l Led] [c LedCmd] [r (LReach l)] :where [(:led (led-step l c))])
  (env [l Led] [e LedEnv] [r (LReach l)] :where [(led-env-step l e)]))
