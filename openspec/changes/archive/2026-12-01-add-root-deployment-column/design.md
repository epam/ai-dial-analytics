## Context

DIAL Core writes a top-level `root_deployment` string on every analytics record of a request and omits it when it
has no root. `proposal.md` describes the producer's contract.

`dial_usage_log` is a system-owned, ACTIVE table. Adding a column to it involves four pieces, as in
`2026-10-23-add-route-columns` and `2026-11-18-add-budget-columns`, which this change follows:
- a ClickHouse `ALTER`;
- a PostgreSQL catalog row, which decides what is queryable;
- a mapping entry, which decides what is persisted;
- startup validation (`SchemaValidator`), which refuses a mapping entry whose column is missing or whose type
  family or nullability disagrees with the table.

## Goals / Non-Goals

**Goals:**
- Persist the field verbatim on every newly ingested row, and store NULL when it is absent or blank.
- Make the column queryable and discoverable on every query surface, with a description that states its NULL
  semantics and how to sum cost under it.

**Non-Goals:**
- Filling the column from `execution_path` for rows without it, at ingest or by a migration.
- Backfilling rows ingested before the column existed.
- Root-deployment dimensions in the recommended catalog or Grafana dashboards.

## Decisions

### Store the producer's value; never derive it

The root is decided by Core, which knows which deployments are interceptors and carries the root down the chain on
the per-request key. ADAS sees only the record. **Taking the first entry of `execution_path`: rejected.** With a
global or per-deployment interceptor the first entry is the interceptor, and a call an interceptor makes has a path
that does not contain the root at all, so the column would credit interceptor traffic to the interceptor. **Core's
value with an `execution_path` fallback for older records: rejected.** It mixes exact and guessed values in one
column, with nothing to tell them apart. NULL says exactly "the producer reported no root".

### One flat column, named as the producer names it

A consumer groups and filters spend by the root, so a flat string groups directly. The producer's name
`root_deployment` already reads well next to `deployment` and `parent_deployment`, and keeping it means a custom
mapping copies one line. **Reading it from a stored JSON document: not available.** ADAS keeps no copy of the whole
record (the payload table holds bodies, claims and tags only), so an unmapped top-level field is lost on ingest.

### Physical type: `LowCardinality(Nullable(String))`

Root values are deployment, application and route names from configuration, a small set, so dictionary encoding
fits. `parent_deployment`, `route_name` and `route_type` already use this type, so `SchemaValidator` and the catalog
`string` type need no new handling. **Non-nullable `String` with `''` for absent: rejected.** Absent is expected
for refused calls and for records from an older Core; NULL keeps "no root reported" distinct, and
`root_deployment IS NOT NULL` filters on it.

### Column position: appended

`ADD COLUMN` without `AFTER` appends after `budget_assignment`. The producer writes the field between
`parent_deployment` and `execution_path`, but physical order carries no meaning and `AFTER` would only make the DDL
and the mapping disagree with the append-only history of the earlier column changes. The mapping YAML follows the
DDL order, and the catalog ordinal continues past the current maximum (45, from the budget columns), so it is
**46**. Tag-ordered discovery groups the column with the other `deployment` columns regardless of ordinal.

### Catalog metadata

- **Tag `deployment`.** That subject tag answers "what did they call?" and already holds `deployment`,
  `parent_deployment`, `execution_path`, `route_name` and `route_type`. The tag is already in `dial_usage_log`'s
  `tag_order`, so no ordering migration is needed. **Tag `identifier`: rejected.** `identifier` holds the
  correlation keys that link records (`trace_id`, span ids); the root is a name a consumer groups by.
- **Not sensitive.** It holds a deployment, application or route name, like `deployment`, which is not sensitive.
- **Not heavy.** The value is short.
- **Display name:** `Root deployment`.
- **Description** says what the value is, that every row of one request carries it, that cost under it is
  `sum(deployment_price)` and not `sum(total_price)`, when it is NULL, and that rows from before the column existed
  read NULL.

### Mapping: direct, nullable, no transform

The entry is `source: root_deployment`, `kind: string`, `nullable: true`. `MappingEngine`'s fallback already maps an
absent or blank value of a nullable column to NULL. No deriver or transform is added.

### Two migrations, one release

The ClickHouse migration is `V19__dial_usage_log_root_deployment.sql`, and the catalog migration is
`V60__seed_root_deployment_column.sql`, the next free number in each folder. Each carries a one-line header that points at the owning spec. No credential, grant
or configuration key is added: the writer already holds `ALTER ADD COLUMN` on `dial_usage_log`.

## Risks / Trade-offs

- **An operator runs with migrations disabled.** → `SchemaValidator` refuses to start until `V19` is applied:
  intended fail-fast behavior, stated in the `data-sync` provisioning requirement.
- **ADAS is upgraded before DIAL Core, or Core is mid-rollout.** → The column stays NULL for those records, which is
  indistinguishable from "Core answered before resolving the deployment", and corrects itself once every Core pod
  writes the field.
- **A consumer sums `total_price` by root.** → Alias, router and application rows already include the calls below
  them, so the sum double-counts. The column description says to sum `deployment_price`.
- **A deployment uses a custom mapping file.** → It keeps working and stores NULL until the entry is copied into it;
  `docs/release-0.25-upgrade.md` names the entry.
- **An operator runs with migrations and schema validation both off and skips `V19`.** → Nothing stops the start:
  ClickHouse drops the field, so rows are written without the value and their blobs recorded as ingested, and a
  query reading the column fails until `V19` is applied. This is the existing behaviour for every appended column,
  and a known exception to the rule that a disabled check never writes incomplete data; the `data-sync` spec and
  `docs/release-0.25-upgrade.md` state it, and the operator re-ingests those days. Making
  the insert refuse an unknown field was rejected here: a payload table without the request-delta columns is
  specified to keep ingesting under validation off, a writer settings-profile constraint on the setting would stop
  all ingest, and a missing column would send every flush through the full blob split.

## Migration Plan

1. Deploy the release. Flyway applies `clickhouse/V19` (metadata only) and `postgres/V60` at startup, then
   `SchemaValidator` reconciles the mapping.
2. With ClickHouse migrations disabled, an operator applies `V19`'s `ALTER` before rolling out the new image. With
   Postgres migrations disabled, an operator applies `V60` too, or ingest fills the column while no query surface
   knows it.
3. Rollback: an older image ignores the extra column, because its mapping doesn't declare it and the validator
   checks only declared columns. ClickHouse fills the column with NULL on insert. Flyway's default
   `ignoreMigrationPatterns` (`*:future`) tolerates the already-applied `V19`/`V60`.
