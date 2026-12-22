# Design

## Context

`mapping/dial-usage-log.yaml` already copies five members of the producer's `spending_limits` object into
`dial_usage_log`. The producer adds a sixth, `package`, between `outcome` and `policy`: a single string, the package
name without `@`. When several packages of the budget hold the deployment, the producer reports the first by name, so
the value is never a list. See `proposal.md` for the motivation and the delta specs for when it is set.

The other changes in the producer's row are in meaning, not shape. `outcome` `exhausted` also covers a used-up cap, and a
cap not attached to a budget sets it in `enforce` mode only: in `shadow` the producer just logs and counts it.
`no_budget` also covers a named or default budget that doesn't apply, and a call that names none where one is required.

## Goals / Non-Goals

**Goals:**
- Store the reported package verbatim, queryable through the existing surfaces.

**Non-Goals:**
- Adding the package to the recommended catalog's `user_usage_hourly` and `user_sessions_daily`. It would become part
  of their group key, and a sort key can't change in place, so installations would have to delete and re-import both
  tables. That needs its own change if usage pages ever break spend down by package.
- Telling a budget's refusal from a cap's. The producer doesn't report which of the two decided.
- Ingesting package definitions (their member deployments).

## Decisions

### D1. The column is named `budget_package`

It follows `budget_outcome`, `budget_policy` and `budget_assignment`, which hold the members next to it.
Rejected: `spending_limits_package`. Only the mode, a setting of the whole check, carries that prefix.

### D2. `LowCardinality(Nullable(String))`, kind `string`

Packages are few and administrator-defined, as policies are, so the type matches `budget_policy`. NULL is "no package
reported". It doesn't say why: a budget over every deployment, a deployment listed by name and an older producer all
read NULL. Rejected: storing a marker such as `*` for the first case, which would be derived rather than copied.

### D3. The column is visible, unlike `budget_policy`

`budget_policy` and `budget_assignment` are sensitive because their paths are commonly scoped to a cost object or a
user. A package is global: its name is one segment with no folder, and it names a set of deployments. That is the same
kind of value as `selection_router` and `deployment`, which are visible. A visible column also lets a reader without
the clearance split spend by package, and `SYNC_SENSITIVE_COLUMNS` never leaves it out.

Rejected: seeding it sensitive because an administrator chooses the name. By that rule every deployment and router
name would be sensitive too. The flag can only be changed by a migration on a `system` table, so an administrator who
names a package after a person exposes that name to every reader of the table; the upgrade guide says so.

### D4. The `budget_outcome` description is corrected in the same change

`budget_package` can name a cap's package, which contradicts a neighbouring description saying `exhausted` means every
budget was used up. The same text explains `no_budget` too narrowly, so one update corrects both. It is guarded by the
current text, as the earlier description corrections are, so an operator's edit stays.

### D5. Migrations

| Root | File | Content |
|---|---|---|
| ClickHouse | `V24__dial_usage_log_budget_package.sql` | `ADD COLUMN IF NOT EXISTS budget_package` |
| PostgreSQL | `V71__seed_budget_package_column.sql` | the `column_mapping` row, ordinal 57 |
| PostgreSQL | `V72__budget_outcome_cap_description.sql` | the guarded description update |

The description update has its own file so that its test can migrate to the version before it. The numbers are the next
free ones and are re-checked before implementation, because Flyway refuses a version lower than one already applied.

The column goes last in the physical order, the mapping and the catalog ordinals. `ADD COLUMN … AFTER` would place it
beside its siblings, but every earlier column was appended, and the tag already groups them in discovery.

## Risks / Trade-offs

- [The producer renames the field before its release] → Re-check the path against the producer's released spec before
  archiving.
- [A consumer reads NULL as "no package exists"] → The description lists the cases that read NULL.
- [A consumer sums spend by `budget_package` and expects the total] → Rows with NULL hold the rest. The upgrade guide
  says to keep the NULL group.
- [A custom `SYNC_MAPPING_FILE` lacks the entry] → The column stays NULL. The upgrade guide names the entry to copy.

## Migration Plan

1. With migrations on, deploy: `V24`, `V71` and `V72` run at startup.
2. With ClickHouse migrations off, apply `V24` before the deploy, or startup validation refuses the mapping. With
   PostgreSQL migrations off, apply `V71` only after `V24`, because a catalog row for a missing column breaks
   `SELECT *`. `V72` has no ordering constraint against `V24`.
3. Rollback: the previous build ignores the extra column, which can stay.
4. Blobs written by a producer that already reports the field, ingested before this change, gain the value when their
   days are re-ingested.
