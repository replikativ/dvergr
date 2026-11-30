# Upstream changes

The source references are to the Maven artifacts in the Dvergr basis.
`bench.clj` reproduces the cost without the application.

## Datahike reverse schema

`datahike/db/transaction.cljc:169–170` derives the entire reverse schema.
The schema-datom add and retract paths call it at lines 630–643. A
cardinality-one upsert at lines 753–758 and 801–802 can rebuild after its
intermediate removal and again after the addition. An ordinary data-only
transaction avoids these paths. An equal-value assertion also returns early at
lines 1213–1233.

Maintain the reverse contributions for the affected schema entries at the
schema mutation boundary. A change must retire old property memberships and
install new ones before the next datom can use them. Include both identities
on a rename, tuple slots, secondary-index coverage, and entity-key entries
used before an ident exists. Compare against the full
`datahike/db/utils.cljc:418–433` implementation after each step. Preserve
same-transaction schema-then-data behavior and index backfill.

## Datahike schema metadata addresses

`datahike/writing.cljc:322–344` hashes the whole schema metadata map before it
checks the existing per-store durability proof. `commit!` reaches this
projection at lines 1236–1238 for every committed batch. Carry a schema
content key with the immutable DB value. Reuse it when the five metadata
fields are unchanged and compute the same `hasch/uuid` when any input
changes. Install a loaded key at `stored->db` only when the runtime
metadata matches the persisted metadata. The transient secondary-index
status rewrite at lines 697–712 can change the runtime schema. Continue to
check the per-store durability proof and its reassertion interval
independently of computing the address.

## Hasch encoding and digest setup

`hasch/platform.clj:65–69` uses a byte output stream for a tag and a payload.
`hasch/benc.cljc:83–99` also creates an escape-mask array and a byte output
stream for a short payload. Allocate the final array once in each case and
write the tag or escape bits into it. Preserve exact encoded bytes, including
negative bytes, controls, and both sides of the 1024-byte digest threshold.

`hasch/platform.clj:31–32` constructs a SHA-512 digest for every request,
including nested collection hashes in `hasch/benc.cljc:51–67`. The
benchmark tests cloning an empty digest on the campaign JVM. A portable
upstream optimization could instead return a reset digest to a pool on
scope exit, with separate live instances for recursive calls and the
existing behavior for custom factories. Keep the existing digest and
UUID test vectors.

## Datahike index serialization

`datahike/index/persistent_set.cljc:779–784` constructs the canonical Datom
vector from its sequence. `datahike/datom.cljc:138–139` allocates a five-item
list first. Use direct field extraction to build the same vector for Fressian.
Reuse the same projection for `leaf-content-uuid` at lines 362–365 if both
platforms preserve the exact hash input. Verify the canonical bytes and
read-back for adds, retractions, array values and numeric attribute refs.
