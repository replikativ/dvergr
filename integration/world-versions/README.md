# Room reviews in Spindel forks

Run the private room review tests from this checkout.

```sh
clojure -M:world-versions
clojure -M:world-versions:world-versions-test
```

The aliases isolate this experiment from dvergr's production dependencies.
The code exercises the room fields needed for review. The full Room runtime,
wallet, boot recovery and canonical publication remain on the existing path.

For approved publication from a canonical root see [the journal and
recovery contract](PUBLICATION.md). The private workflow below targets
a working fork.

## Host contract for private changes

1. Register each physical system once on a root world with
   `stores/register!` and `yggdrasil/world-store`. Supply the root room's
   `:id`, `:incarnation` and `:ctx`. Use `dvergr.rooms.world-review/fork!`
   to create a working room, then fork the working room for a contributor.
   The working room is the landing target. A root cannot receive changes.
2. Call `(review/retain! parent fork #{"files"} #{"grants"})` to review
   exactly the files, conditional on the unchanged grants. The trusted host
   supplies the full read set. Include every store used to authorize the
   decision. A changed dependency must be reviewed with the writes. Grants
   outside the store map require separate enforcement.
3. Wait for `:retention` to report `:retained` before releasing the source.
   Inspect both sides through `stores/view-change` on the returned `:changes`.
   Approve the exact `:state` of that review. Its entry IDs and room identities
   are process-local. The host owns authorization and retains the approval.
4. Call `((:land! review) current-parent approved-state)`. Wait for the returned
   promise. A conflict requires a fresh review. A failed operation reports its
   error. A timeout leaves the outcome unknown, so keep the original promise
   and await it before deciding what to do next.
5. Close the retained `:holder` and each room's `:ctx` with `stores/close!`.
   Wait for `:deleted` using `stores/await-closed` before releasing the backing
   stores. Keep failed cleanup handles for `stores/retry!`.

See [the integration tests](dvergr/rooms/world_review_test.clj) for a dirty
Geschichte workspace and a review spanning multiple memory stores.
