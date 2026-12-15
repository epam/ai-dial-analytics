# Design

## Context

`dial_usage_log` is filled by the declarative mapping `mapping/dial-usage-log.yaml`: each column names a dotted
source path and an extraction kind (`string`, `long`, `double`, `bool`, `array<string>`, `object`), and rows go to
ClickHouse as `JSONEachRow`. Every producer field added so far has been one or two scalar columns, an
`ALTER TABLE … ADD COLUMN` migration and a matching `column_mapping` seed row. The cost object columns are the latest
example. Startup schema validation refuses a mapping whose columns the table lacks.

DIAL Core reports the API key, its uid, the router pick and the per-TTL cache writes as described in the proposal. Its
uid is added after the other three fields and depends on them, so the work lands in two steps.

The catalog's `map` type is fixed `Map(String, String)` and `map_value` always returns text. The `object` type is
ClickHouse `JSON`, and `json_extract_long` over an `object` field already returns a typed `long` (the type default `0`
for an absent key) and is usable in filters, group keys and aggregates (`structured-query`).

## Goals / Non-Goals

**Goals:**
- Store all four producer fields in `dial_usage_log` verbatim, queryable through the existing DSL, SQL and Flight
  surfaces.
- A cache TTL the producer adds later needs no ADAS migration, mapping change or release.

**Non-Goals:**
- Ingesting the router's own `decision` object. It exists already and is a separate piece of work.
- Grouping by TTL without naming one. `json_extract_*` takes literal path keys, so a query names each TTL it reads.
- Typed `map` value types in the catalog.
- Backfill. Older blobs do not carry the fields, so re-ingesting them changes nothing.

## Decisions

### D1. Cache writes per TTL go in one `JSON` column of catalog type `object`

`cache_creation_tokens_by_ttl JSON`, mapped from `token_usage.prompt_tokens_details.cache_write_tokens_by_ttl` with
the existing `object` kind. It is read as `json_extract_long(cache_creation_tokens_by_ttl, '1h')`.

Alternatives rejected:
- **One column per TTL** (`cache_creation_5m_tokens`, `cache_creation_1h_tokens`). The producer's object is keyed
  openly, so every new TTL would need a migration, a mapping entry and a release. Until then the new TTL's tokens
  would be silently dropped.
- **`Map(String, Int64)`**. The cleanest storage, but the catalog `map` type has no value type and `map_value`
  returns text. Typing it means a cross-cutting change to catalog validation, DSL and SQL typing, Arrow result kinds
  and discovery, all for one column.
- **`Map(String, String)` with counts as text**. It fits the existing type, but needs a new map ingest kind and
  schema-validator family, and every sum needs a cast.

`JSON` was on `dial_usage_log` until `V11` moved the content documents out for their size and sensitivity, not their
type, and this document holds a handful of small integers. It is non-nullable (ClickHouse has no `Nullable(JSON)`):
`{}` is "no split reported", which `json_extract_long` reads as `0`, the same as a TTL with no writes.

### D2. A non-object value for an `object` column is a coercion failure; unreadable values get an alert, not a ledger entry

ClickHouse refuses a scalar or an array for a `JSON` column (`INCORRECT_DATA`). Carried as it is, such a value fails
the insert, and the batch split parks the whole blob as `rejected_by_server`, cost and token rows included, for one
field. A requeue under the shipped mapping is refused again, so the blob stays parked until the mapping stops reading
the field. The `object` kind therefore reads only a JSON object. Anything else is a coercion failure: it takes the
column's fallback (`{}` for these non-nullable columns), increments `sync.values.coercion.failures` and is logged at
WARN, like an unreadable value of any other kind. Blank text is absent, as for the numeric kinds. The rule covers every
`object` column, `jwt_claims` and `request_tags` included, which ClickHouse would refuse the same way.

Rejected: carrying the value as it is and letting ClickHouse park the blob. A failure-ledger entry is durable where the
counter resets on restart, but it buys that at the cost of every other row of the blob, and the shipped product offers
no way to recover the blob.

That loss exists for every kind: an unreadable `long`, `double`, `bool`, `array<string>` or `object` value is
replaced with its fallback before the insert, so ClickHouse accepts the row and nothing reaches the failure ledger.
This change does not alter that. It states `sync.values.coercion.failures` as the alerting signal and documents the rule
(`increase(...) > 0` over a window, since the counter resets on restart). Rejected for this change: recording such
values on the blob's `records` subject. That subject means rows that were not written; one parked subject per affected
blob would flood the parked list on a systematic producer quirk, and the ledger assumes it stays small. A durable record
needs its own design (a non-parking subject aggregated per day, table and column, repaired by a backfill).

### D3. Scalar columns copied verbatim

- `api_key_id`, `api_key_uid` and `selection_router` are `LowCardinality(Nullable(String))` with kind `string`. The
  number of keys and routers is small.
- `api_key_uid` is a string rather than `UUID`. It is copied as reported, and a malformed value can't fail the
  insert.
- `selection_attempt` is `Nullable(Int64)` with kind `long`, the same as `mcp_error_code`.

None of them is derived, and blank values read NULL. The columns mirror the producer's paths (`api_key.*`,
`selection.*`), the way `cost_object_*` does.

### D4. Sensitivity and tags

- `api_key_id` and `api_key_uid` are seeded sensitive with tag `principal`. The reasons are in the
  `table-management` delta. Under `sync.sensitive-columns` set to a list or `none`, ingest therefore leaves them out
  unless an entry names them, as it does every sensitive column; the `data-sync` delta corrects that requirement's
  claim that `dial_usage_log` has no sensitive column.
- `selection_*` are visible with tag `deployment`.
- `cache_creation_tokens_by_ttl` is visible with tag `token-usage`, next to `cache_creation_tokens`.
- Ordinals continue after `cost_object_source` (51): 52 `api_key_id`, 53 `api_key_uid`, 54 `selection_router`,
  55 `selection_attempt`, 56 `cache_creation_tokens_by_ttl`.

### D5. One migration pair for all five columns

| ClickHouse | PostgreSQL |
|---|---|
| `V23__dial_usage_log_api_key_selection_cache_ttl.sql` adds `api_key_id`, `api_key_uid`, `selection_router`, `selection_attempt` and `cache_creation_tokens_by_ttl` | `V70__seed_api_key_selection_cache_ttl_columns.sql` |

The columns ship in one release, so a second pair for the key uid would only add a version to apply. `api_key_uid`
follows `api_key_id` in the `ADD COLUMN` list, the mapping and the catalog (ordinal 53), so the two key columns stay
together in the physical order and in `SELECT *`. Each migration's header is one line linking the owning spec.
`ADD COLUMN IF NOT EXISTS` is metadata-only and needs no grant beyond the `ALTER ADD COLUMN` already provisioned. The
`JSON` column needs no experimental setting on the supported server range. The version numbers are the next free ones
after the base branch's `V22` and `V69`; renumber them if another change lands first.

## Risks / Trade-offs

- [The producer renames a field before it ships] → The fields are not final until the DIAL Core change merges. Hold
  archiving until then, and re-check the paths against the merged producer spec.
- [A `JSON` column on the hot table costs more per row than scalars] → The document is a few small integer paths,
  stored as typed subcolumns. A `SELECT *` returns it as a small JSON text.
- [`json_extract_long` can't tell an absent TTL from a zero] → Neither can the producer's own pricing. `{}` and an
  absent key both mean "no tokens written with that TTL". A row-level "was a split reported" test is
  `cache_creation_tokens_by_ttl` compared with `{}`, which the `object` document carve-out admits.
- [A non-object TTL split is replaced with `{}`] → It is counted and logged, like any coercion failure, and the
  producer is not expected to send one. The value itself cannot be recovered: a `JSON` column cannot hold it, so a
  backfill of the stored blobs stores `{}` again, and a fixed producer only helps later blobs.
- [An alert on the coercion counter is only as good as the operator's monitoring] → The rule is documented; the
  durable record is left to a separate change.
- [A custom `SYNC_MAPPING_FILE` lacks the entries] → The columns stay NULL or `{}`. The upgrade guide names the
  entries to copy.

## Migration Plan

1. With migrations on, deploy: `V23` and `V70` run at startup.
2. With migrations off, apply ClickHouse `V23` before the deploy (startup validation refuses the mapping
   otherwise). Apply Postgres `V70` after it, because a catalog row for a missing column breaks
   `SELECT *`.
3. Rollback: the previous build ignores the extra columns. Its mapping doesn't fill them and its startup validation
   checks only the columns it maps. The added columns can stay.
4. The release upgrade guide gets the steps above and a note for cost consumers on `api_key_id`, the router pick and
   reading TTLs. That's `docs/release-0.25-upgrade.md` if the change ships in 0.25, otherwise the next release's guide.
