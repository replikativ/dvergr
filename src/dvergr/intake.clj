(ns dvergr.intake
  "Optional dependencies of the native intake adapters.")

(def mail-libs
  "Require these in order. A library-only host stops at a missing dependency
   before Clojure compiles the mail adapter or registers its tools."
  '[clojure-mail.message org.replikativ.briefkasten.core dvergr.intake.mail])
