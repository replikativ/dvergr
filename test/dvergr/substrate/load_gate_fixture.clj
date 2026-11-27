(ns dvergr.substrate.load-gate-fixture
  "Test-only: a namespace whose load stops half way, with `target` interned
   and not yet bound, while `dvergr.substrate.load-test` holds it.")

(declare target)

(when-let [hold! (resolve 'dvergr.substrate.load-test/hold-load!)]
  (hold!))

(defn target [] :loaded)
