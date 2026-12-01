## Why

DIAL Core writes one analytics record per pass. Two changes in the producer affect what ADAS receives.

**1. The upstream id.** When Core chose an entry of a model's `upstreams` for a pass and that entry has a non-blank
`id`, the record carries the id in the `response` object, after `upstream_uri`:

```json
"response": {"status": "200", "upstream_uri": "http://up-a/v1", "upstream_id": "a", "body": "..."}
```

These properties come from the producer's code and tests:

- **`upstream_id`** is the `id` of the upstream entry. It is omitted when the id is missing or blank, when the
  deployment declares no `upstreams`, on the router's own record of a decided request, and on a `rate`, `tokenize`,
  `truncate_prompt` or `configuration` call. A background Responses job's record carries the id of the request that
  started the job.
- **`upstream_uri`** stays the upstream's `endpoint`, and is omitted when the upstream has none. Two upstreams that
  have no `endpoint`, or differ only in `extraData`, are therefore told apart by `upstream_id` alone.
- **A translator pass** carries the id of the upstream Core chose for it, although the translator, not that upstream,
  answers. The translator calls Core back, and the child record of that call names the upstream that answered.

ADAS persists only the columns its mapping declares, and it declares `response.upstream_uri` only, so it drops
`upstream_id` during ingest. A consumer cannot break requests, latency or cost down by upstream when upstreams share
a model and have no endpoint.

**2. Error rows.** With the producer setting `analytics.collectFailedRequests`, which is on by default, Core also
writes a record for an error answer it gives itself (no upstream left, an origin it cannot reach, its own rate limit,
a refusal such as `403`, `404` or `415`, a body it cannot parse) and for a stream that breaks after its headers. These
records add no field. They differ from the usual record in what they leave out:

- `response.status` is what the client got: `502` or `503` when no upstream is left, `4xx` for a refusal. A broken
  stream keeps the `200` Core had set.
- `token_usage` is absent. `deployment` and `execution_path` are absent when Core answered
  before it resolved the deployment.
- `response.body` is empty, and `request.body` is kept only for a `400`, `422` or `500` and for a broken stream.
- An enforce-mode refusal by spending limits now has a record too, with `spending_limits.outcome` `exhausted`
  (or `no_budget`), which the budget columns' documentation says cannot happen.

ADAS ingests such a record with the mapping it has: each record carries `trace`, `request`, `project`, `user` and
`chat`, so none is dropped, and an absent field takes the column's existing nullable or non-nullable fallback. Nothing
in the specs or the tests states that, and the catalog description of `budget_outcome` is now wrong.

## What Changes

- Add a physical column `response_upstream_id` to `dial_usage_log` with a new ClickHouse migration: `Nullable(String)`,
  dictionary-encoded (`LowCardinality`). NULL means "no upstream id reported". Rows ingested before this change read
  NULL until they are re-ingested.
- Register the column in the PostgreSQL catalog with a new catalog migration: type `string`, nullable, tag
  `response` (next to `response_upstream_uri`), not sensitive, not heavy, ordinal after the current maximum.
- Map it in `mapping/dial-usage-log.yaml` as a direct, nullable string source `response.upstream_id`. The change needs
  no new transform or deriver and no configuration. `response_upstream_uri` is unchanged.
- State and test how error rows ingest into `dial_usage_log`: a requirement and scenarios in `data-sync`, a mapping-level
  test and an end-to-end ingest test. That table needs no ingest change.
- Keep a failed rate call out of `rate_analytics`, which has no status column: its mapping takes a rating only from a
  record whose `response.status` is a 2xx, through a new `starts-with` operator of the `match` predicate.
- Re-describe `budget_outcome` in the catalog with a new PostgreSQL migration, because the migration that seeded it is
  already applied and its text says a refused request has no row.
- Document the new column and the failed-request rows in `docs/column-tags.md` and the 0.25 upgrade guide.

No breaking change:
- The column is additive and nullable.
- Existing queries, pipelines and dashboards keep working. A query that counts requests now also counts the failed
  ones when the producer writes error rows; `success` separates them, and the upgrade guide says how to spot a broken stream. A failed rate call no longer
  lands in `rate_analytics`.
- An ADAS upgraded ahead of DIAL Core stores NULL in the new column.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `data-sync`:
  - Gains a requirement that the producer-reported upstream id is persisted, and that a record without it stores
    NULL.
  - Gains a requirement that a record the producer writes for an error answer or a broken stream ingests like any
    other record.
  - The table-provisioning requirement's column inventory adds the column to the producer-reported direct set.
  - The match-predicate requirement lists the new `starts-with` operator.- `rate-analytics`: a rating is taken only from a `/rate` `POST` that was answered with a 2xx status.
- `table-management`:
  - The "Seeded column nullability matches the physical table" requirement's list of nullable `dial_usage_log`
    columns adds the column.
  - Gains a requirement for the seeded column's catalog metadata, and for the `budget_outcome` description.

## Impact

- **ClickHouse:** a new migration `src/main/resources/db/migration/clickhouse/V20__dial_usage_log_response_upstream_id.sql`.
  It runs `ALTER TABLE … ADD COLUMN`, which changes metadata only. It doesn't touch the sort key or the partitioning.
- **Catalog:** new migrations `postgres/V61__seed_response_upstream_id_column.sql` and
  `postgres/V62__budget_outcome_description.sql`. The column shows up through `/v1/queries` schema discovery,
  `/v1/tables/dial_usage_log`, SQL, Flight SQL and CSV export. No `/v1` endpoint contract changes.
- **Mapping:** one entry in `src/main/resources/mapping/dial-usage-log.yaml`, and a `response.status` condition in
  `rate-analytics.yaml`. A custom copy of `rate-analytics.yaml` needs the same condition.
- **Code:** a `starts-with` operator in `RecordMatcher`; nothing else in ingest changes.
- **Startup validation:** `SchemaValidator` refuses the mapping until the DDL is applied. Operators who run with
  `clickhouse.migrations.enabled=false` must apply `V20` before they upgrade.
- **Tests:** updated column counts and lists in the mapping, schema-validator, query-model, discovery and
  table-management tests; mapping tests for the upstream id and error rows; matcher and ingest tests for failed rate calls; two end-to-end ingest
  tests.
- **Docs and local tooling:** `docs/column-tags.md`, `docs/release-0.25-upgrade.md` and
  `local_env/seed/seed_dial_usage_log.py`.
- **Not in scope:**
  - A backfill of historical rows.
  - Removing `rate_analytics` rows written for failed rate calls before this change.  - Filtering error rows out of ingest, or a setting to do so.
  - Upstream dimensions in the recommended catalog's rollups or in Grafana dashboards.
  - Producer fields that no ADAS column holds and that neither change introduced.
