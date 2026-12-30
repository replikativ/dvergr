# Controlled room qualification

Run with a Spindel checkout supporting preparation, adoption and activation.
The local override comes last, after any transitive or guarded aliases.

```sh
clojure -J-Xmx1400m -Sdeps '{:aliases {:candidate {:override-deps {org.replikativ/spindel {:local/root "../spindel"}}}}}' \
  -M:world-candidate:guarded-writer:candidate:world-candidate-test
```

The suite uses the production Datahike control store and registry schema,
Run lifecycle, scheduler receipts and Kontor wallet. It owns disposable
databases. The default daemon is still isolated on its previous Spindel pin.
Qualification also requires a cold copy of a real room, the external policy
fence and a released-artifact run before enabling a consumer.
