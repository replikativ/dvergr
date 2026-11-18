(ns dvergr.rooms.subsystems
  "One entrypoint a host calls to bring up every per-room subsystem — so a custom
   host (simmis, an embed) can't silently miss one and leave a subsystem dormant.

   Room-level subsystems attach to each room automatically via register-hooks
   (the scheduler and its clock, the message-fold, the facts feed), in the
   room's own world and scope: they end when the room closes. Those hooks
   install simply by LOADING the nses that self-register — which this ns does
   in its `:require`, so requiring `dvergr.rooms.subsystems` is enough to arm
   them. `start-room-subsystems!` then installs the /drive mount + blob store.

   The full daemon calls this; a custom host calls the same fn instead of
   re-deriving the wiring by hand."
  (:require [dvergr.rooms.scheduler]    ; installs the ::scheduler register-hook
            [dvergr.rooms.messages]     ; installs the ::eager-signal / ::drop-room hooks
            [dvergr.rooms.facts]        ; installs the ::facts hooks
            [dvergr.drive.integration :as drive-integration]
            [taoensso.telemere :as tel]))

(defn start-room-subsystems!
  "Bring up per-room subsystems once (idempotent). Room subsystems (scheduler,
   message-fold, facts) auto-attach on room register via the hooks armed by
   loading this ns; here we install the /drive mount + blob store. `config` is
   the host config (`:blob-store` optional)."
  [config]
  (drive-integration/install! config)
  (tel/log! {:id ::room-subsystems-started} "Room subsystems started (drive)"))
