# Proposal

## Why

DIAL Core is adding four fields to its analytics row, and `dial_usage_log` drops them today:
- the API key that started the call chain (`api_key.id`);
- the key's stable uid (`api_key.uid`), which tells apart two keys created under the same name;
- the router pick that served a decided router request (`selection.router`, `selection.attempt`);
- the split of a model call's cache writes by cache TTL (`token_usage.prompt_tokens_details.cache_write_tokens_by_ttl`).

Without them, spend can't be attributed to an API key while spending limits are off, a router's first-pick rate and
fallbacks can't be measured from the serving row, and cache-write spend can't be priced per TTL, even though Core
already prices it that way.

## What Changes

- `dial_usage_log` gains five columns, each copied as reported from the producer's record and never derived:
  - `api_key_id`: `api_key.id`, the key's id (`keys/platform/<name>`). NULL for a token caller, for a file key that
    declares no id, and on rows from a producer without the field.
  - `api_key_uid`: `api_key.uid`, set only for a key managed through Core's API. An update keeps it; deleting the key
    and creating it again gives a new one.
  - `selection_router` and `selection_attempt`: `selection.router` and `selection.attempt`, set only on the row of the
    deployment that served a decided router request. Attempt `1` is the router's first pick; a higher number means a
    fallback served it.
  - `cache_creation_tokens_by_ttl`: the producer's `cache_write_tokens_by_ttl` object (TTL to tokens, such as
    `{"1h": 300, "5m": 200}`), stored as a ClickHouse `JSON` column of catalog type `object`. A TTL the producer adds
    later needs no schema or mapping change. It reads as `json_extract_long(cache_creation_tokens_by_ttl, '1h')`, and
    `{}` means the producer reported no split.
- The catalog registers the five columns. `api_key_id` and `api_key_uid` are seeded **sensitive**: a key name is chosen
  by an administrator and can name a person, and a uid is derived from the key name and its creation time, so it can be
  linked back to the key.
- The `object` ingest kind reads only a JSON object. A TTL split that is a scalar or an array is a coercion failure of
  that field: it is stored as `{}` and counted, and the rest of the blob is written. Carried as it is, ClickHouse would
  refuse it for the `JSON` column and hold back every row of its blob, cost rows included. The same rule applies to the
  payload table's `jwt_claims` and `request_tags`.
- `sync.values.coercion.failures` is stated as the alerting signal for values replaced with a fallback (a value that
  cannot be read as its column's kind), since those are not recorded in the failure ledger. The docs give the alert
  rule. Recording them durably is a separate piece of work.
- Under `sync.sensitive-columns` set to a list or `none`, `api_key_id` and `api_key_uid` are left out like every
  other sensitive column unless an entry names them. The upgrade guide says so.
- The shipped mapping file declares the five columns. A deployment with its own `SYNC_MAPPING_FILE` must copy the
  entries, or the columns stay NULL or `{}`.
- With an older Core, the new columns read NULL or `{}`, so the change can ship before Core does. **Not breaking.**

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `data-sync`: new requirements persisting the reported API key, the reported router pick and the reported cache
  writes per TTL. The `dial_usage_log` column set and its nullable set grow, there are new scenarios for a missed
  migration, and the coercion requirement names its counter as the alerting signal for values lost to a fallback.
  The `object` kind reads only a JSON object, so the coercion requirement and the claims-and-headers requirement
  store a non-object as `{}` and count it.
  The `sync.sensitive-columns` requirement names the `dial_usage_log` columns a setting other than `*` leaves out,
  the new key columns among them, in place of its outdated claim that the table has no sensitive column.
- `table-management`: catalog registration of the five columns (type, nullability, tag, display name, description),
  `api_key_id` and `api_key_uid` added to the seeded sensitive set, and the seeded nullability list extended.

## Impact

- **ClickHouse migration**: one `ALTER TABLE dial_usage_log ADD COLUMN` for `api_key_id`, `api_key_uid`,
  `selection_router`, `selection_attempt` and `cache_creation_tokens_by_ttl`. It is metadata-only, with no change to the
  sort key, partitioning or TTL.
- **PostgreSQL migration**: the matching `column_mapping` rows.
- **Ingest**: `mapping/dial-usage-log.yaml` only. No new ingest kind, transform or deriver, and no change to how a
  value is read.
- **Query surface**: none. The new columns are ordinary `string`, `long` and `object` fields, read through the existing
  DSL, SQL and Flight paths, and the sensitive ones are filtered by the existing chokepoint.
- **No `/v1` endpoint and no configuration property** is added or changed.
- **Docs**: `docs/column-tags.md` and the release upgrade guide (`docs/release-0.25-upgrade.md` if it ships in 0.25).
- **Local seed**: `local_env/seed/seed_dial_usage_log.py`.
