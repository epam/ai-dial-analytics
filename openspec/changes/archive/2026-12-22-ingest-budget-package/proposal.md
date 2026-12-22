# Proposal

## Why

DIAL Core now reports, in the `spending_limits` object of its analytics row, the package through which the budget that
decided covers the call (`spending_limits.package`). `dial_usage_log` drops it today. Without it, budget spend and
refusals can't be split by package: `budget_policy` is NULL on a refused call, and a policy path doesn't say which of
its packages covered the call.

## What Changes

- `dial_usage_log` gains one nullable column, `budget_package`, copied as reported from `spending_limits.package` and
  never derived. It is set when `budget_outcome` is `paid` (the package of the budget that paid) or `exhausted` (the
  package of the budget or cap behind the refusal). It is NULL when that budget covers every deployment, names the
  deployment directly or has no package holding it, when the outcome is `no_budget`, and on rows from a producer
  without the field.
- The catalog registers `budget_package`: type `string`, tag `cost`, **not sensitive**. A package is a platform-wide
  named set of deployments, like the router name in `selection_router`, and carries no caller, project or key.
- The catalog description of `budget_outcome` is corrected. It says `exhausted` means that every covering budget was
  used up; DIAL Core also reports `exhausted` when a spending cap is, for a cap not attached to a budget in `enforce`
  mode only. It says that `no_budget` means no budget covers the call; DIAL Core also reports it when the named or default
  budget doesn't apply, or none was named where one is required. An operator's own description is kept.
- The shipped mapping file declares the column. A deployment with its own `SYNC_MAPPING_FILE` must copy the entry, or
  the column stays NULL.
- With an older DIAL Core the column reads NULL, so the change can ship before Core does. **Not breaking.**

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `data-sync`: a new requirement persists the reported budget package. The spending-limit columns grow from five to
  six, in the persisted set, the NULL rules, the provisioned column set and the missed-migration scenarios.
- `table-management`: catalog registration of `budget_package`, its place in the seeded nullability list and among the
  columns that stay visible, and the corrected `budget_outcome` description.

## Impact

- **ClickHouse migration**: one `ALTER TABLE dial_usage_log ADD COLUMN`, metadata-only. The sort key, partitioning and
  TTL don't change.
- **PostgreSQL migrations**: the `column_mapping` row, and the guarded `budget_outcome` description update.
- **Ingest**: `mapping/dial-usage-log.yaml` only. No Java code changes.
- **Query surface**: none. The column is an ordinary `string` field, read through the existing DSL, SQL and Flight
  paths.
- **No `/v1` endpoint and no configuration property** is added or changed.
- **Not changed**: `rate_analytics` and `dial_usage_log_payload`, which hold no spending-limit columns, and the
  recommended catalog's usage rollups, which keep their current budget key.
- **Docs**: `docs/column-tags.md` and the release upgrade guide (`docs/release-0.25-upgrade.md` if it ships in 0.25).
- **Local seed**: `local_env/seed/seed_dial_usage_log.py`.
