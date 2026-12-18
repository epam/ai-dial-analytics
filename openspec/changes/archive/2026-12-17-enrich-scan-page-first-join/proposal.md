# Proposal

## Why

A row-grain `enrich` pipeline that binds a heavy enrichment column (a request or response body) reads that
enrichment for the whole span its scan covers, not for the page it returns. The join key sub-select is bounded by
the cursor predicates and the filter's source-only conjuncts, and ClickHouse builds the hash join from all of it
before `LIMIT` applies. So `rows_per_scan` bounds what is returned, never what is read. A first scan (no `cursor`),
a scan whose cursor lags the horizon, or a preview with no `from` reads every body in that span. With a filter
bounded to a few days of traffic, that is several GiB of bodies, and the read is refused with
`pipeline_read_budget_exceeded` / `pipeline_preview_budget_exceeded` (422) on every tick until the backlog shrinks
below the ceiling. Bounding the key sub-select by the filter's time bound helps only while that bound is
narrow. The read has to be bounded by the page.

## What Changes

- A row-grain scan page (`POST /v1/pipelines/{name}/scan`) first selects its page's keys from the source:
  the whole filter, the cursor predicates, ordered by the cursor tuple, `LIMIT rows_per_scan`. It then joins each
  enrichment read only through bound input columns (a **deferred enrichment**) for those keys alone. This is the
  page-keyed shape the query surface already uses for heavy columns ("Projection-only enrichment columns are fetched
  for the returned page only"), applied to the pipeline scan.
- The row-grain dry-run preview sample and the runner's trial-input read take the same shape, newest first.
- Enrichments the filter, the readiness signal, the group key or the partition echo read are joined as they are
  today, inside the page selection, so a filter that reads an enrichment column (such as
  `"usage_client_identity.client_type" != 'chat'`) still decides which rows make the page. No over-fetch and no
  retry loop.
- The page's rows, column names, values, `next_cursor` and `has_more` are unchanged. Only what ClickHouse reads to
  produce them changes. No request or response shape changes, so the runner contract version stays as it is.
- The `structured-query` rule that no pipeline statement is late-materialized is narrowed to exclude the row-grain
  scan page and its preview and trial reads.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `enrichment-runtime`: a new requirement makes the row-grain scan page, its preview sample and the trial-input read
  fetch deferred enrichments for the page's keys only.
- `structured-query`: "Projection-only enrichment columns are fetched for the returned page only" no longer excludes
  every pipeline statement. It names the row-grain scan reads as following the rule in `enrichment-runtime`.

## Impact

- Code: `service/enrichment/ScanService` (scan page, `previewRows`, trial-input read). It reuses the page-keyed join
  `EnrichmentJoins` already emits (`Shaping.pageKeys`). No change to group-pipeline scans, group-input assembly,
  Class-1 materialize or aggregate refresh. None of them pages with a `LIMIT` over bound heavy inputs.
- API: none. Same endpoints, same bodies, same `ErrorView` codes. A read that was refused for budget under a heavy
  bound input now fits.
- Config, catalog schema, migrations, credentials: none.
- Docs: one row in the current release upgrade notes.
