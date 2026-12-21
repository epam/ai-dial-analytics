# Proposal

## Why

An aggregate refresh's window probe joins every enrichment its `filter` reads, then applies the filter, the window
predicates and `LIMIT aggregate.window-limit`. The join is keyed on the window predicates only: the safety lag and the
seek past the stored cursor. Take a filter that reads only an enrichment column, such as
`length("usage_client_identity.client_session_id") > 0`. Its right-hand side is then every grain key above the cursor.
At cursor zero, after any re-declaration (which resets the cursor), or behind a long backlog, the probe hashes the whole
enrichment to pick one tuple. On an input of millions of rows that exceeds the pipeline memory ceiling, and the refresh
fails on every tick. The `LIMIT` cannot help, because it applies after the join. The refresh write is not affected,
because it is pinned to the probed end. The spec says the probe's join is "keyed on the window predicates", as if
that bounded it by the window. It does not.

## What Changes

- A window probe that joins an enrichment first takes its **candidate span**, in the same statement and over the
  source alone: the first `aggregate.window-limit` input rows past the cursor that the window predicates and the
  filter's source-only conjuncts admit. The span's end bounds the probe and every key sub-select of its grain joins, so
  the join holds at most the window limit's rows' keys, whatever the backlog. Because the probe's end can then be no
  later than the span's end, the write's dirty-key sub-select and bucket bounds are bounded by the same span.
- `has_more` for such a probe is "the candidate span filled the window limit", not "the matching rows filled it".
- A candidate span with rows but no match writes nothing and advances the cursor to the span's end. The move is capped
  at the enrichment clamp's bound, and the cursor stays where it is when that bound is at or below it. Without this, a
  span of non-matching rows longer than the window limit would stall the pipeline.
- A probe that joins no enrichment renders exactly the statement it rendered before.
- Form and SQL declarations alike: the probe reads the same compiled filter in both modes.
- Spec wording corrected where it implied the window predicates bound the probe's join.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `aggregate-pipeline`: a new requirement bounds a joining probe by its candidate span and defines the unmatched-span
  advance and `has_more`. The refresh, probe-cost, entity-read and enrichment-cost requirements are corrected to match.

## Impact

- Code: `AggregateRefreshService` (`probe`, `candidateSpan`, `windowEnd`, `passOver`, the `Window` record).
- Tests: `AggregateRefreshServiceTest`, `AggregateWindowLimitIntegrationTest`, `AggregateSqlDeclarationIntegrationTest`.
- Docs: an operator row in `docs/release-0.25-upgrade.md`.
- No API shape, catalog schema, configuration key or migration change. `aggregate.window-limit` keeps its meaning:
  the most input rows one refresh probes.
