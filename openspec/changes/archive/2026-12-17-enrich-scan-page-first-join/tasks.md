# Tasks

## 1. Deferred-enrichment plan

- [x] 1.1 In `ScanService.plan`, derive the deferred enrichments: keyable, referenced only by bound input columns, not
  by the filter, the readiness signal, the group key or the partition echo, on the key join's source keys (the first
  by table name binding a `heavy` column, else the first by table name). Keep them on `ScanPlan`. Verify with `ScanServiceTest` cases: payload bound and filter on
  `usage_client_identity` → payload deferred; filter reads payload → none; group trigger → none.

## 2. Page-keyed scan page

- [x] 2.1 In `buildScan`, when the plan has deferred enrichments, render the page selection through `base()` over the
  filter's columns only. It carries the whole filter and the source predicates,
  orders by the cursor tuple ascending, has the scan's `LIMIT`, and projects the source grain key (plus the aligned
  partition column). Join each deferred enrichment through `EnrichmentJoins.addReferenced` with
  `Shaping.pageKeyed(K)`, sharing `EnrichmentJoins.pageKeys` / `onPage` with the query path, and add `(key, part) IN (K)` with the `IS NULL` arms to the outer `WHERE`. Verify with a
  `ScanServiceTest` render assertion matching the first scenario of the `enrichment-runtime` delta: the bare
  payload join, `IN (K)` in its `ON` and the outer `WHERE`, the same `K` text, and a page selection with no
  payload column and `LIMIT 10`.
- [x] 2.2 Add `EnrichScanPageKeyedIntegrationTest` (ClickHouse). Cover the enrichment-conjunct page, the
  unshaped-equality run (no payload row, unmerged versions, ties on version, a body over 1 MB, paged to the end
  with `next_cursor`/`has_more` compared page by page), and the budget case (a lowered `pipeline.budget.*` memory
  ceiling the unshaped first scan exceeds and the page-keyed one fits). Add a page-keys-evaluated-once case with a
  random-order page. Verify with `./gradlew test --tests '*EnrichScanPageKeyedIntegrationTest'`.
- [x] 2.3 Check that `EnrichScanFilterKeyingIntegrationTest` and `EnrichmentScanIntegrationTest` still pass unchanged.
  For a test that asserts the old derived-table text for a bound payload join, update the assertion to the
  page-keyed shape, keeping its row assertions as they are. Verify with
  `./gradlew test --tests '*EnrichScan*' --tests '*EnrichmentScan*'`.

## 3. Page-keyed preview sample and trial-input read

- [x] 3.1 Apply the same shape in `newestFirst` (newest first, the read's own `LIMIT`) so `previewRows` and
  `trialScanRows` page-key their deferred enrichments. Leave `newestAbove` as it is (it projects no bound column).
  Verify in `EnrichScanPageKeyedIntegrationTest`, whose lowered memory ceiling these cases need (a separate class would
  fork another context for it). A preview with no `from` samples the newest rows where its statement rendered unshaped
  is refused, and the trial-input read returns its newest row with the whole body from a page-keyed statement.

## 4. Specs and docs

- [x] 4.1 Confirm the shipped behaviour matches the `enrichment-runtime` and `structured-query` deltas, and that
  every contract a new test pins has a scenario. Verify with
  `perl .claude/skills/pr-ready/openspec-validate.pl enrich-scan-page-first-join`.
- [x] 4.2 Add one row to `docs/release-0.25-upgrade.md` (or the release doc current at merge): a row-grain enrich
  scan, preview and trial-input read fetch bound enrichment columns for the page's rows only, so a scan or preview
  refused with `pipeline_read_budget_exceeded` / `pipeline_preview_budget_exceeded` over a heavy bound input can be
  retried. Operator action: none. Verify the row links the `enrichment-runtime` spec. No `docs/configuration.md`
  change, since no property is added.

## 5. Verification

- [x] 5.1 Run `./gradlew clean build` and verify it passes (compile, checkstyle, tests).

## Workflow follow-up

- Run `pr-ready` before opening the PR.
- Archive the change after review.
