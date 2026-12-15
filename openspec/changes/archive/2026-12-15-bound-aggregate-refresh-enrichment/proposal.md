# Proposal

## Why

An aggregate refresh is meant to cost what its window dirtied, not what the input holds. A bucketed declaration that
reads an aligned enrichment beside source keys breaks that. An example is an hourly per-user rollup that takes
`client_type` from `usage_client_identity`. The recompute joins the enrichment through a derived table keyed on the
membership filter alone: `event_id IN (SELECT event_id FROM dial_usage_log WHERE <filter>)` and the same for
`request_time`. When the filter admits most of the input, each set is a sub-select over the whole source. So every
refresh reads the whole input twice, even when the window dirtied a single hour, and its cost grows with history.

## What Changes

- When a declaration buckets the source's partition column, the refresh recompute restricts every enrichment aligned on
  that column by the dirty buckets' span. The span is the same two scalar sub-queries that already bound the source,
  placed on the enrichment's own alignment column. These bounds replace the enrichment's two key sets.
- It applies to form and SQL declarations alike. It does not apply to an enrichment the whole grain reads, which keeps
  its dirty-key restriction. It also does not apply to unbucketed declarations, buckets over another column, joins with
  no aligned pair, the window-keyed sub-selects, or the preview.
- The restriction is exact: an aligned join compares the partition pair, so every source row the recompute admits has
  its enrichment row inside the span. The refresh writes the same rows.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `aggregate-pipeline`: a new requirement bounding an aligned enrichment by the dirty buckets' span. The enrichment-join
  cost requirement gains that case.
- `structured-query`: the window-transfer requirement no longer says the aggregate refresh renders as before. It points
  to the new bound, and the preview keeps the key sets.

## Impact

- Code: `AggregateCompiler` (the `BucketSpan` record and `spanRestrictions`), `AggregateSqlCompiler.compileRefresh`.
- Tests: `AggregateCompilerTest`, `AggregateSqlCompilerTest`, `AlignedEnrichmentIntegrationTest`.
- Docs: a row in the 0.25 upgrade guide's operator changes.
- No API, schema, configuration or migration change.
