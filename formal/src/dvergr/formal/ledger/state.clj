(ns dvergr.formal.ledger.state
  "Stage 0a: the state of one conserved-resource ledger (Kontor 0.1.40's resource ledger in one
  Datahike store, as dvergr uses it).

  Encodings (formal/README.md has the trust boundary):
  - Ids are trace-local Nats. Accounts, transfers, chats and Runs share one id space, so a Run's
    wallet (whose UUID is the Run's) has the Run's id. Kontor's source account is 0, its sink 1;
    an owner or actor 0 means none.
  - Amounts are natural coefficients at one decimal scale per trace (a coefficient c at scale s
    is c * 10^-s); a request's non-positive amount is encoded 0, which every check treats as
    Kontor treats any non-positive amount.
  - A commodity is a Nat (an installed unit symbol); a vector is a list of coordinates. A unit's
    definition (its name and precision) is a trace-local Nat, as is a wallet's name (0: none).
  - Dates are Nats (epoch milliseconds in the fixtures).
  - Balances are a function account -> commodity -> coefficient, never negative: the source
    account is not debited; what it issued is `minted` (Kontor's source balance is -minted).

  Every kernel name starts with `led-` or `Led` (or is LReach), so this model can be loaded beside
  spindel's."
  (:require [ansatz.core :as a]))

(a/load-init!)

(defmacro ^:private defcodes [& pairs]
  `(do ~@(for [[n v] (partition 2 pairs)] `(a/defn ~n [] ~'Nat ~v))))

(defcodes
  ;; transfer kinds (Kontor `#{:mint :grant :consume :return}`; any other code is malformed)
  led-mint 0  led-grant 1  led-consume 2  led-return 3
  ;; account kinds
  led-source-kind 0  led-sink-kind 1  led-wallet-kind 2
  ;; the two accounts Kontor installs
  led-source 0  led-sink 1
  ;; wallet purposes (dvergr.resource.ledger/purposes); 0 = none (Kontor's own accounts)
  led-room 1  led-run 2  led-world 3  led-escrow 4  led-reservation 5  led-hold 6
  ;; outcomes: what the caller of the store sees
  led-committed 0             ; written
  led-duplicate 1             ; nothing written: the same command was already committed
  led-conflict 2              ; nothing written: the id (or wallet) exists with a different command
  led-refused-shape 3         ; malformed request (kind, route, vector, purpose)
  led-refused-route 4         ; source or destination missing or of the wrong kind for the transfer kind
  led-refused-insufficient 5  ; a wallet coordinate would go below zero
  led-refused-unknown 6       ; a referenced commodity, account or owner does not exist
  led-refused-exists 7        ; immutable history: an allocation's wallet exists and differs, or a used unit is redefined
  led-refused-run 8           ; a Run allocation that is not a grant from a Run's owner into its wallet
  led-refused-terminal 9)     ; a Run allocation's grant to a terminal Run

;; ---------------------------------------------------------------------------
;; Rows

(a/structure LedCoord [] (com Nat) (amt Nat))
;; a transfer request; `eff` and `posted` are present only when the caller supplies them
(a/structure LedXfer []
  (id Nat) (kind Nat) (src Nat) (dst Nat) (coords (List LedCoord)) (actor Nat)
  (eff (Option Nat)) (posted (Option Nat)))
;; a receipt: the request with its dates filled in by the writer's clock
(a/structure LedRcpt [] (x LedXfer) (eff Nat) (posted Nat))
(a/structure LedAcct [] (id Nat) (kind Nat) (purpose Nat) (owner Nat) (name Nat))
;; an entity that can own a wallet (a chat or a Run), outside the ledger
(a/structure LedEnt [] (id Nat) (run Bool) (terminal Bool))
;; a wallet request (dvergr's `open-account!` spec)
(a/structure LedWallet [] (id Nat) (purpose Nat) (owner Nat) (name Nat))

;; `udef`: each installed unit's definition (its name and precision)
(a/structure Led []
  (accts (List LedAcct)) (bal (=> Nat Nat Nat)) (minted (=> Nat Nat))
  (rcpts (List LedRcpt)) (units (List Nat)) (ents (List LedEnt)) (udef (=> Nat Nat)))

;; ---------------------------------------------------------------------------
;; Vectors

;; the amount at commodity c (the sum of c's coordinates; with distinct commodities, c's amount)
(a/defn led-amount [v :- (List LedCoord), c :- Nat] Nat
  (match v nil 0
         (cons h t) (+ (if (Nat.beq (:com h) c) (:amt h) 0) (led-amount t c))))

(a/defn led-has-com [v :- (List LedCoord), c :- Nat] Bool
  (match v nil false (cons h t) (Bool.or (Nat.beq (:com h) c) (led-has-com t c))))

;; no commodity twice
(a/defn led-distinct [v :- (List LedCoord)] Bool
  (match v nil true (cons h t) (Bool.and (Bool.not (led-has-com t (:com h))) (led-distinct t))))

(a/defn led-positive [v :- (List LedCoord)] Bool
  (match v nil true (cons h t) (Bool.and (Nat.blt 0 (:amt h)) (led-positive t))))

(a/defn led-len [v :- (List LedCoord)] Nat
  (match v nil 0 (cons h t) (+ (led-len t) 1)))

;; v is contained in w: each coordinate of v is w's amount at its commodity
(a/defn led-within [v :- (List LedCoord), w :- (List LedCoord)] Bool
  (match v nil true
         (cons h t) (Bool.and (Bool.and (led-has-com w (:com h)) (Nat.beq (led-amount w (:com h)) (:amt h)))
                              (led-within t w))))

;; equal as maps commodity -> amount (both distinct): Kontor compares `(into {} coordinates)`
(a/defn led-same-vec [v :- (List LedCoord), w :- (List LedCoord)] Bool
  (Bool.and (Nat.beq (led-len v) (led-len w)) (led-within v w)))

;; ---------------------------------------------------------------------------
;; Tables

(a/defn led-nat-mem [x :- Nat, xs :- (List Nat)] Bool
  (match xs nil false (cons h t) (Bool.or (Nat.beq h x) (led-nat-mem x t))))

(a/defn led-nat-nodup [xs :- (List Nat)] Bool
  (match xs nil true (cons h t) (Bool.and (Bool.not (led-nat-mem h t)) (led-nat-nodup t))))

(a/defn led-find-acct [as :- (List LedAcct), x :- Nat] (Option LedAcct)
  (match as nil (Option.none LedAcct)
         (cons h t) (if (Nat.beq (:id h) x) (Option.some LedAcct h) (led-find-acct t x))))

(a/defn led-acct-ids [as :- (List LedAcct)] (List Nat)
  (match as nil (List.nil Nat) (cons h t) (List.cons Nat (:id h) (led-acct-ids t))))

(a/defn led-find-rcpt [rs :- (List LedRcpt), x :- Nat] (Option LedRcpt)
  (match rs nil (Option.none LedRcpt)
         (cons h t) (if (Nat.beq (:id (:x h)) x) (Option.some LedRcpt h) (led-find-rcpt t x))))

(a/defn led-rcpt-ids [rs :- (List LedRcpt)] (List Nat)
  (match rs nil (List.nil Nat) (cons h t) (List.cons Nat (:id (:x h)) (led-rcpt-ids t))))

(a/defn led-find-ent [es :- (List LedEnt), x :- Nat] (Option LedEnt)
  (match es nil (Option.none LedEnt)
         (cons h t) (if (Nat.beq (:id h) x) (Option.some LedEnt h) (led-find-ent t x))))

;; account kind, 3 for a missing account
(a/defn led-kind-of [l :- Led, x :- Nat] Nat
  (match (led-find-acct (:accts l) x) none 3 (some r) (:kind r)))

(a/defn led-has-acct [l :- Led, x :- Nat] Bool
  (match (led-find-acct (:accts l) x) none false (some r) true))

(a/defn led-ent-exists [l :- Led, x :- Nat] Bool
  (match (led-find-ent (:ents l) x) none false (some e) true))

(a/defn led-ent-run [l :- Led, x :- Nat] Bool
  (match (led-find-ent (:ents l) x) none false (some e) (:run e)))

(a/defn led-ent-terminal [l :- Led, x :- Nat] Bool
  (match (led-find-ent (:ents l) x) none false (some e) (:terminal e)))

;; every commodity of v is installed
(a/defn led-units-ok [l :- Led, v :- (List LedCoord)] Bool
  (match v nil true (cons h t) (Bool.and (led-nat-mem (:com h) (:units l)) (led-units-ok l t))))

;; ---------------------------------------------------------------------------
;; Updates

(a/defn led-upd2 [f :- (=> Nat Nat Nat), x :- Nat, c :- Nat, v :- Nat] (=> Nat Nat Nat)
  (fn [y :- Nat] (fn [k :- Nat] (if (Bool.and (Nat.beq y x) (Nat.beq c k)) v (f y k)))))

(a/defn led-upd1 [f :- (=> Nat Nat), c :- Nat, v :- Nat] (=> Nat Nat)
  (fn [k :- Nat] (if (Nat.beq c k) v (f k))))

(a/defn led-set-bal [l :- Led, b :- (=> Nat Nat Nat)] Led
  (Led.mk (:accts l) b (:minted l) (:rcpts l) (:units l) (:ents l) (:udef l)))
(a/defn led-set-minted [l :- Led, m :- (=> Nat Nat)] Led
  (Led.mk (:accts l) (:bal l) m (:rcpts l) (:units l) (:ents l) (:udef l)))
(a/defn led-add-acct [l :- Led, r :- LedAcct] Led
  (Led.mk (List.cons LedAcct r (:accts l)) (:bal l) (:minted l) (:rcpts l) (:units l) (:ents l) (:udef l)))
(a/defn led-add-rcpt [l :- Led, r :- LedRcpt] Led
  (Led.mk (:accts l) (:bal l) (:minted l) (List.cons LedRcpt r (:rcpts l)) (:units l) (:ents l) (:udef l)))
(a/defn led-add-unit [l :- Led, c :- Nat] Led
  (Led.mk (:accts l) (:bal l) (:minted l) (:rcpts l) (List.cons Nat c (:units l)) (:ents l) (:udef l)))
(a/defn led-set-ents [l :- Led, es :- (List LedEnt)] Led
  (Led.mk (:accts l) (:bal l) (:minted l) (:rcpts l) (:units l) es (:udef l)))
(a/defn led-set-udef [l :- Led, d :- (=> Nat Nat)] Led
  (Led.mk (:accts l) (:bal l) (:minted l) (:rcpts l) (:units l) (:ents l) d))

;; ---------------------------------------------------------------------------
;; The initial ledger: Kontor's installation (source and sink, no units, nothing posted)

(a/defn led-zero2 [] (=> Nat Nat Nat) (fn [x :- Nat] (fn [k :- Nat] 0)))
(a/defn led-zero1 [] (=> Nat Nat) (fn [k :- Nat] 0))

(a/defn led-init [] Led
  (Led.mk (List.cons LedAcct (LedAcct.mk led-source led-source-kind 0 0 0)
                     (List.cons LedAcct (LedAcct.mk led-sink led-sink-kind 0 0 0) (List.nil LedAcct)))
          led-zero2 led-zero1 (List.nil LedRcpt) (List.nil Nat) (List.nil LedEnt) led-zero1))
