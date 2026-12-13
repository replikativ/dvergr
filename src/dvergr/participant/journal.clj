(ns dvergr.participant.journal
  "Optional durable binding and observation journal for local participants.")

(defprotocol Journal
  (snapshot [store room address] "Read the binding and ordered events from one database value.")
  (resolve-policy! [store room address program] "Check host approval and load the exact revision.")
  (transition! [store room address before generation program] "Fence activation or stop against the observed binding and cursor.")
  (append! [store room address generation position event] "Append at the expected generation and position.")
  (current? [store room address generation] "Is this installation still authoritative?"))
