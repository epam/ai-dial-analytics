# Row- and column-level security

For administrators who limit which rows and columns a role sees, and for developers of clients that manage table
access. The full contract, with every rule and error code, is
[`openspec/specs/table-access-control/spec.md`](../openspec/specs/table-access-control/spec.md).

## Concepts

- **One entry per role.** A table's access is one entry per raw provider role:
  `{"privileges": [...], "rows": ..., "columns": ...}`. `privileges` are the per-table grants (`get`, `read`,
  `write`, `modify`), `rows` is a **row policy** and `columns` the role's **read-column policy**.
- **Two families.** `get` and `modify` open the management surface (`/v1/tables...`, catalog export), which always
  shows every column, sensitive ones included. `read` opens the query surface (schema discovery, translation,
  validation, queries, CSV, Flight), where the read-column policy decides the columns. Neither implies the other.
- **Who manages it:** a caller holding `TABLE_GRANT`. `permissions.grant` on `GET /v1/tables/{name}` says whether the
  caller holds it.
- **A policy narrows, it never grants.** The role still needs a read path (a global `TABLE_READ`, a bundle or a `read`
  grant). To narrow a role that reads through a global mapping, store an entry with `"privileges": []` and the policy.
- **`*`** stands for every authenticated caller (see [Everyone](#everyone-the--grantee)).
- **Enrichments follow their source.** The source's entries decide an enrichment's rows and columns. An enrichment's
  own entry holds only `write` and `modify`.
- **Aggregate targets need their own entries.** Their pipelines read the whole source, so no policy carries over.
- **Not narrowed:** row inserts, pipelines' own background reads, and everything in `none` security mode.

## The API

| Call | Does |
|---|---|
| `GET /v1/tables/{name}/access` | Every role's entry, the table's `generation`, `sensitive_columns` and `ineffective_grants` |
| `GET /v1/tables/{name}/access?role={role}` | One role's entry; `404` when it has none |
| `PUT /v1/tables/{name}/access?role={role}` | Replaces the role's **whole** entry: `{"generation", "privileges", "rows", "columns"}` |
| `DELETE /v1/tables/{name}/access?role={role}` | Removes the entry; optional `&generation=<n>` makes it conditional |

- **URL-encode the role:** group `/analytics/viewers` is `?role=%2Fanalytics%2Fviewers`.
- **A `PUT` replaces the whole entry.** Send the parts you do not change as you read them. An empty entry is removed.
- **Send the `generation` you read.** The `PUT` is refused `409 access_conflict` only when that role changed since your
  read; read again and reapply. An unchanged `PUT` answers `200`, so a retry is safe.
- **Writes to one table take turns.** One that waits past `TABLES_LOCK_TIMEOUT` (default `10s`) gets
  `409 table_busy`; retry it.

## Example: role `team-x` sees project `X-PRJ-1`

```bash
GEN=$(curl -s "$ADAS/v1/tables/dial_usage_log/access" -H "Authorization: Bearer $TOKEN" | jq .generation)
curl -X PUT "$ADAS/v1/tables/dial_usage_log/access?role=team-x" \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d "{\"generation\": $GEN, \"privileges\": [\"read\"], \"columns\": {\"selector\": \"non_sensitive\"}, \"rows\": {\"where\": \"project_id IN ('X-PRJ-1')\"}}"
```

`where` is what you would write after `WHERE`; it is stored and returned as the equivalent structured `filter`.
Readers carrying `team-x` now see only `X-PRJ-1` rows on every query surface, and `GET /v1/tables/dial_usage_log`
reports `permissions.rows_restricted: true` to them. A policy may use the table's own columns, scalar functions and
relative time, but no aggregates, subqueries or enrichment fields. Prefer ordering-key columns: the predicate runs on
every read.

**Several roles combine with OR.** A caller in `team-x` and `team-y` sees both teams' rows. A caller who also holds a
role that reads the table with **no** policy sees every row, so give that role a policy too.

## Read-column policies

`columns` is one of `{"selector": "all"}`, `{"selector": "non_sensitive"}` or a non-empty list of column names. An
entry that grants `read` must carry one (`422 validation_error` otherwise); an entry without `read` may leave it
`null`, and the role's mapped default then applies.

```json
{"generation": 7, "privileges": ["read"], "columns": ["model", "project_id", "dial_usage_log_payload.request_body"]}
```

- **Defaults come from the mapping.** `FULL_ADMIN` and `READ_ONLY_SENSITIVE_ANALYTIC` read `all`, `READ_ONLY_ADMIN`
  and `READ_ONLY_ANALYTIC` read `non_sensitive`, a bare `TABLE_READ` reads `non_sensitive`, and the object form of a
  `roles-mapping` value sets the selector (see [`configuration.md`](configuration.md)). An entry's `columns` replaces
  that default for its role on its table only.
- **Selectors follow the classification live.** `non_sensitive` admits the columns not marked `sensitive` when the
  request runs, so marking a column `sensitive` (needs `TABLE_MODIFY`) hides it from every `non_sensitive` reader.
- **A list is an explicit grant.** It admits exactly the names it lists, sensitive or not. `sensitive_columns` in the
  access response lists the table's sensitive names, so a client can warn when a list or `all` reaches one.
- Names are the exposed column names, case-sensitive. Enrichment columns are listed on the source as
  `<enrichment>.<column>`.
- A column the policy excludes is absent from the query surface, and referencing it there fails as an unknown field.
  The management surface still lists it.
- A rename updates every list. A drop that would empty a list is refused `409 column_in_column_policy`.
- `permissions.columns_restricted` is `true` when the caller's policy excludes at least one column from its queries.
  A system table's revision snapshot carries no columns to judge, so there it is `true` whenever a list or
  `non_sensitive` confines the caller (see [`audit-trail`](../openspec/specs/audit-trail/spec.md), "Historical table
  snapshots").

**Gaining a column-restricted role can hide columns.** A column shows when a role with no row policy allows it, or
when every role the caller reads through allows it. So a caller with role `A` (rows of project `P1`, all columns) who
gains role `B` (all rows, `"columns": ["x"]`) sees only `x`. List `A`'s columns on `B`, or give `B` the selector `A`
reads with; giving `B` a row policy does not help.

### Pipelines and export

Pipeline authoring and the runner refuse an excluded column with `403 column_not_entitled`; catalog export, a
management read, carries every column. A restricted
runner's list must also name the columns it reads back: on `dial_usage_log`, `event_id`, `_ingested_at` and, for an
aligned target, `request_time`.

## Own rows: comparing a column with the caller

A policy may compare a `string` column with `caller.user_hash()` (needs the `logging-*` settings in
[`configuration.md`](configuration.md)) or `caller.project()` (the project of a project API key), using `=` or `!=`:

```json
{"generation": 7, "privileges": ["read"], "columns": {"selector": "non_sensitive"}, "rows": {"where": "user_hash = caller.user_hash()"}}
```

A caller without the value matches no row. The older spelling without the parentheses, `caller.user_hash`, is still
accepted in a policy and stores the same filter.

### Your own rows in a query

A role that reads the table with no policy lifts the own-rows policy, so an administrator, whom an own-rows policy on
`*` also matches, reads every row. To see only its own, the query asks for them with the same value:

```sql
SELECT * FROM dial_usage_log WHERE user_hash = caller.user_hash()
```

The value is filled in for whoever runs the query, so one saved query or dashboard widget shows each viewer its own
rows. See [`sql-reference.md`](sql-reference.md), "Your own rows: caller values".

## Everyone: the `*` grantee

`*` may hold `get` and `read` (`write` and `modify` are `422`), with `rows` and `columns`. Storing the
own-rows entry above for `*` gives every user their own rows, while administrators, whose global read has no policy,
still see everything. Keep the `rows` on it: a `read` for `*` without `rows` lets every caller read every row and lifts
every other role's row policies.

`ineffective_grants`, in the `PUT` response and both `GET`s, warns without failing:

| Reason | Means |
|---|---|
| `already_global` | The role already holds this privilege globally; for `read`, its `columns` are the mapped default and its `rows` still apply on this table |
| `overrides_mapped_columns` | A `read` for a role that already reads every table, whose `columns` replace its mapped default on this table: removing it changes what the role reads |
| `lifts_row_policies` | `read` for `*` without `rows` while another role has `rows`: those policies confine no one |
| `lifts_column_policies` | `read` for `*` without `rows` whose `columns` admit a column another role's `columns` leave out |
| `everyone_reads_all_rows` | `read` for `*` without `rows`: every caller reads every row (shown while the entry stays) |
| `everyone_reads_sensitive_columns` | `read` for `*` without `rows` whose `columns` admit a sensitive column: every caller reads its values (shown while the entry stays) |

## Watch out for

- **Aggregate targets.** A role confined on `dial_usage_log` that can read an aggregate of it sees every project's
  totals there, unless the aggregate has its own entry for the role.
- **Derived values.** An enrichment value computed from other rows may summarise rows the caller cannot read.
- **Checking a policy.** Read `GET /v1/tables/{name}` as the caller: `permissions.rows_restricted`,
  `columns_restricted` and the listed columns show what applies. In ClickHouse, row policies appear as the
  `additional_table_filters` setting in `system.query_log`.
- **Rollback.** An older build does not read selector policies. Roll back only by restoring the catalog backup taken
  before the upgrade (see the upgrade guide).
