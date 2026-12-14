# Output limits and reservation pressure

Run the [offline replay](../dev/dvergr/reservation_replay.clj) from Dvergr
with OpenCode checked out alongside it at `d58ab5d78c49caef4aa27b64f48f6cb85b2e1510`.
Pass a different recordings directory as the optional first argument.

```sh
clojure -M:dev -m dvergr.reservation-replay
```

This reads the HTTP request sizes, output limits and recorded SSE events
from 12 OpenCode fixtures in `packages/ai/test/fixtures/recordings`.
The four groups cover OpenAI Responses, asynchronous tools, OpenAI cache
and Anthropic cache. No credentials, live calls or ledger transfers are
needed. Only aggregate results and token counts are printed.

## Method

Treat each request independently. Hold its body fixed except for the
digits in the output limit. Use Dvergr's `dispatch-bound` and registry
prices. Map the dated Haiku 4.5 ID to its registry family and resolve
`gpt-5.6` using Dvergr's alias. Of 25 calls, four have no matching price
(two each for GPT-4.1 mini and GPT-6.2 Sol). Retain their cache counts
and exclude them from monetary comparisons.

The fixed policies lower the original limit to at most 32 or 128.
The adaptive policy searches for the largest limit affordable with
the available balance. It refuses to go below 128 or the original
limit if lower. It sees only the request and the budget. Cache hits and
actual output length are visible only when scoring the result.

## Results for the 21 priced requests

With 2,500 microdollars available per call, the recorded limits denied
all requests. The fixed 128 and adaptive policies each admitted the
same ten by construction. All ten recorded outputs fit. The sum of
their limits was 1,280 tokens with fixed 128 and 11,329 with adaptive.
The respective holds summed to 14,946 and 25,000 microdollars. These
sums measure potential exposure across independent calls. A shared
wallet would also need a scheduling policy for competing calls.

With one dollar available per request, every policy admitted all 21.
One recorded answer already ended at its output cap. Of the 20 completed
answers, 13 fit under fixed 32, including three of five tool calls.
All 20 fit under fixed 128 and adaptive. The total holds were 1,475,634
microdollars at the recorded limits and 1,379,618 under fixed 128.
The adaptive policy retained the original limits at this balance.

The catalog price of the recorded usage was 33,121 microdollars.
For one Haiku call with 5,752 cached tokens out of 5,761 input tokens,
the catalog price was 609 microdollars. Charging those reads as normal
input would give 5,786. The reservation was 115,468 either way.

## Decision

Keep the current defaults. A host can choose a smaller enforced limit
for a known task class. A policy that fills the wallet on each call
can starve sibling work. Reducing output headroom also does little for
a large prompt whose input dominates the hold. A cache discount should
enter settlement only when the provider reports it.

Length fit is a necessary condition for reproducing the recorded output.
It cannot establish semantic quality, whether a model would adjust its
reasoning, or whether the next tool call would still happen. Test those
with paired generations on held-out tasks, grading tool arguments,
completion and answer quality alongside truncation, denials and spend.
