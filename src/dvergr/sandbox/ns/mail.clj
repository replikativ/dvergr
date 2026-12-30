(ns dvergr.sandbox.ns.mail
  "Mount the room's attached mailbox datahike conn for the SCI sandbox.
   `(dvergr.mail/inbox)` resolves it LIVE in the world the sandbox's
   capabilities select (`dvergr.substrate.systems`; fork-aware, sees a mailbox
   attached after this ctx was built); nil when none is attached. `*inbox*`
   is the same handle (kept for the seed's usage). A system handle is host
   only on Spindel: use them at the top level of an evaluation. Read
   helpers (recent/search/unread) are agent-readable stdlib SOURCE in
   dvergr/mail/inbox.clj."
  (:require [sci.core :as sci]
            [dvergr.substrate.systems :as systems]
            [dvergr.substrate.datahike :as sdh]
            [dvergr.runtime.ctx :as runtime-ctx]
            [dvergr.sandbox.ns.datahike :as ns-datahike]
            [dvergr.sandbox.ns.doc :as doc]))

(defn- mailbox [w]
  (when w
    (if (systems/versioned? w)
      (let [ids (for [[sid m] (systems/metas w) :when (= :mail (:type m))] sid)]
        (when (> (count ids) 1)
          (throw (ex-info "Multiple mailboxes in one room" {:type ::ambiguous})))
        (when-let [sid (first ids)] (sdh/room-database w sid)))
      (:conn (systems/system w "mail")))))

(defn add-mail-ns!
  "Mount dvergr.mail into the SCI ctx. `inbox` is a 0-arg LIVE resolver — call it
   per-access so a mailbox attached later is reflected (nil while none is);
   `*inbox*` is the same handle, mounted always. Both are connection handles
   (`dvergr.sandbox.ns.datahike/world-connection`) that resolve the mailbox at
   each use in the world the sandbox capabilities select
   (`runtime-ctx/selected-world` of `spindel-ctx`: a fork of it is reached, a
   fresh inference world is refused), so one kept across a fork reaches the
   fork's mailbox. The mirrored Datahike API takes them; the connection stays
   with the host."
  [sci-ctx spindel-ctx]
  (let [mailbox-conn #(mailbox (runtime-ctx/selected-world spindel-ctx))
        conn (ns-datahike/world-connection mailbox-conn)
        handle (fn [] (when (mailbox-conn) conn))]
    (sci/add-namespace! sci-ctx 'dvergr.mail
                        (doc/with-docs
                          {'inbox   handle
                           '*inbox* conn}
                          ;; `*inbox*` is a conn (or nil) — a value with no
                          ;; signature to state, so it carries no entry here; the
                          ;; ns-guide overview describes it.
                          '{inbox [([]) "The datahike conn for YOUR room's attached mailbox, resolved LIVE — call it per access so a fork, or a mailbox attached after this sandbox was built, is reflected. nil when no mailbox is attached. Read helpers (recent/search/unread) are readable source: (require '[dvergr.mail.inbox])."
                                   [:=> :cat :any]]})))
  sci-ctx)
