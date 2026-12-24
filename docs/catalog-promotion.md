# Catalog promotion

Moving user tables, columns and pipelines from one ADAS environment to another (for example staging → production) with
the catalog transfer endpoints. Behaviour is specified in
[`openspec/specs/catalog-export-import/spec.md`](../openspec/specs/catalog-export-import/spec.md); this is the
operator's sequence around it.

## 1. Export on the source environment

```bash
curl -s -X POST localhost:5000/v1/catalog/export/preview -H 'Content-Type: application/json' \
  -d '{"components":[{"type":"table","name":"usage_sentiment"}]}'      # what the closure pulls in, and why
curl -s -X POST localhost:5000/v1/catalog/export -H 'Content-Type: application/json' \
  -d '{"components":[{"type":"table","name":"usage_sentiment"}]}' -o bundle.json
```

An empty body (`{}`) exports everything exportable. System tables the exported closure reaches travel by name only,
under `required_system_tables`, never as tables (a pipeline exported alone lists none; see below). OTLP landing tables and PENDING/FAILED tables are left out and listed
under `skipped`. Access travels only on request (below); otherwise each environment sets its own (step 4).

To carry access too, add `"include_access": true` (this needs `TABLE_GRANT`):

```bash
curl -s -X POST localhost:5000/v1/catalog/export/preview -H 'Content-Type: application/json' \
  -d '{"include_access":true}'                                          # access, and what stays behind
curl -s -X POST localhost:5000/v1/catalog/export -H 'Content-Type: application/json' \
  -d '{"include_access":true}' -o bundle.json
```

The bundle then has an `access` member: every role's entry on each covered table (or only the roles a selection
lists, below), system tables included, in the shape `GET /v1/tables/{name}/access` returns. Exporting everything covers every system table you may get that keeps an
entry once unportable state is left behind; a selection may name a system table to export its access. Only what a `PUT .../access` would accept now travels. Leftover state an
earlier build stored (an enrichment's read side, `write` or `modify` for `*` or on a system table, a role that is now a
bundle or privilege name, an entry naming a skipped enrichment) stays behind. **The export preview's `left_behind` is
the only report of it**: neither the bundle nor the import mentions it, so read it before you promote. A column policy
naming an enrichment (`<enrichment>.<column>`) brings that enrichment, and the pipeline that fills it, into the export,
so the import then also needs the privileges for creating them; an access-only table's policies bring nothing (below).
Handle an access-carrying bundle as access configuration: it says which roles may read what.

### One pipeline, or some roles' access

When the target already has the tables, a component can carry less than its closure:

```bash
# one pipeline alone: no input, target or enrichment it reads, and no access
curl -s -X POST localhost:5000/v1/catalog/export -H 'Content-Type: application/json' \
  -d '{"components":[{"type":"pipeline","name":"sentiment_enrich","dependencies":false}]}' -o bundle.json
# one role's entry on one table, and nothing else
curl -s -X POST localhost:5000/v1/catalog/export -H 'Content-Type: application/json' \
  -d '{"components":[{"type":"table","name":"usage_base","access_only":true,"roles":["analytics-viewers"]}],
       "include_access":true}' -o bundle.json
```

- **`dependencies: false`** (pipeline): the bundle holds the pipeline alone. The import creates it only when every
  table it reads or targets exists here and is ACTIVE; the preview shows a missing, PENDING or FAILED one as `FAIL` on
  the pipeline entry. The table an
  SQL statement's `FROM` reads is the exception: a missing one leaves the pipeline `CREATE`, imported disabled, with
  `armable: false` and an `arm_problems` entry.
- **`access_only: true`** (table, with `include_access`): the bundle holds only the table's entries, under `access`,
  with no definition and nothing connected. The import writes them onto the table this environment has, under either
  resolution policy, since no object travels. A table missing here is a `validation_errors` problem rather than a
  table the import creates, and an entry whose column policy names an enrichment or column this environment lacks is
  `FAIL`: the export does not bring that enrichment along. A table with no entry the export can carry is refused
  (`422 catalog_export_empty`) rather than exported empty. A system table selected this way is also listed under
  `required_system_tables` and checked there like any other: one missing here is a `FAIL` on that entry.
- **`roles`** (table, with `include_access`): only the listed roles' entries travel, whether or not the table does.
  The other roles' entries are neither carried nor reported under `left_behind`, and their column policies bring
  nothing in.

A component that another selection's closure reaches travels as that closure decides. The import still needs
`TABLE_CREATE`, and `TABLE_GRANT` for access.

## 2. Preview on the target environment

```bash
curl -s -X POST 'localhost:5000/v1/catalog/import/preview?resolution_policy=SKIP_IF_EXISTS' \
  -F file=@bundle.json
# with the bundle's access:
curl -s -X POST 'localhost:5000/v1/catalog/import/preview?resolution_policy=SKIP_IF_EXISTS&include_access=true' \
  -F file=@bundle.json
```

The preview runs the same validation pass as the import and writes nothing. Check, in this order:

- **`validation_errors` and every `problems` list are empty.** Otherwise the import answers `422`.
- **`env_specific`.** Every value that is likely to mean something else here: the deployment binding
  (`transform.preset`, `transform.model`, `transform.route`), every `advanced` member, `trigger.cron`, a `pull`
  pipeline's `source.connection`, `source.as_of.max_age` and `source.confirm_after`, table `ttl`, and
  absolute dates in filters and statements. Each item carries the bundle's `value`, this environment's `target_value`
  on an existing object you may read, and `kept`: whether this environment's value stays (see step 7). **A model must exist on the
  target**: nothing checks `transform.model` at arm time, so a missing deployment shows up only as the runner's
  call failures.
- **`required_system_tables`.** Each must exist here as an ACTIVE system table. Its columns are not compared:
  a pipeline that reads a column missing here reports it under `arm_problems` instead.
- **`differs` on `SKIP` entries.** `SKIP_IF_EXISTS` never changes an existing object's definition, columns or
  pipeline (only its access, with `include_access=true`). Its entry lists under `changes` what `OVERWRITE` would
  change: bring the object to the bundle with `OVERWRITE` (step 7), or fix it through the object's own endpoints
  (`PATCH /v1/tables/{name}/schema`, `PATCH /v1/pipelines/{name}`).
- **`reused_name`.** The target once had a pipeline of this name that was enabled, then deleted. The Enrichment Runner resets the
  scan cursor, group state and queued work of a recreated pipeline, so it scans from the beginning. It keeps the deleted
  pipeline's dead letters and today's spend counters under the name: a requeue of an old dead letter replays the old payload
  into the new target, and the old spend counts toward the new pipeline's daily limit until midnight. Pass
  `acknowledge_reused_names=true` (a query parameter) only when that is acceptable.
- **`armable`.** Whether `PATCH enabled=true` would pass for each pipeline once the import is done, with the bundle's
  access applied when you import it.
- **`access`, with `include_access=true`.** One entry per table and role: `CREATE`, `REPLACE` or `SKIP`, with `prev`
  (this environment's entry) beside `next`. Review every role name and row-policy value: role names are copied as they
  are, and may mean another group, or nobody, on this environment's identity provider; a literal such as a project id
  may mean nothing here (policies on `caller.user_hash` and `caller.project` travel safely). Review every `REPLACE`
  whose `prev` holds something its `next` drops, such as a leftover row policy on an enrichment: replacing it can widen
  reads. Edit the bundle, or skip the access, until each entry is right. Importing access needs `TABLE_GRANT`, and
  still `TABLE_CREATE`, even for a bundle that carries only access.

While a preview with access runs, it holds locks on the covered tables whose access it would change (`CREATE` or
`REPLACE`), system tables included, so do not edit or import access on them at the same time: such a write waits up
to `tables.lock-timeout` and then answers `409 table_busy`. An `OVERWRITE` preview likewise locks the tables it would
update; when one is held by another change it answers `409 table_busy` itself, and is safe to retry.

## 3. Import

```bash
curl -s -X POST 'localhost:5000/v1/catalog/import?resolution_policy=SKIP_IF_EXISTS' \
  -F file=@bundle.json
# with the bundle's access:
curl -s -X POST 'localhost:5000/v1/catalog/import?resolution_policy=SKIP_IF_EXISTS&include_access=true' \
  -F file=@bundle.json
```

`FAIL_IF_EXISTS` refuses (`409`) when any object already exists; `SKIP_IF_EXISTS` keeps those and imports the
rest; `OVERWRITE` updates them where it safely can (step 7) and imports the rest. Add `include_access=true` to import the bundle's access as well (an existing entry never conflicts). Every object
is created as its own committed step; the access is written last, in one transaction, so it lands whole or not at
all. If one fails, what the import created is deleted
again and what it updated reverted (`outcome: rolled_back`, per-entry `status`). That is best effort: with `outcome: rollback_failed`, look at
the entries marked `rollback_failed`. Re-running the same bundle with `SKIP_IF_EXISTS` (or `OVERWRITE`) recreates anything
missing, but refuses a table left behind PENDING or FAILED: publish it or delete it (`DELETE /v1/tables/{name}`) first. Check it
before deleting: a PENDING or FAILED table can also be someone's saved draft, which `GET /v1/tables/{name}` shows.

## 4. Grant access

Imported with `include_access=true` (steps 2 and 3), each role in the bundle has the bundle's entry on each covered
table, system tables included; roles the bundle does not name keep theirs. An import never removes an entry: remove a
role this environment should not keep with `DELETE /v1/tables/{name}/access?role={role}`.

Imported without it, tables have **no grants** of their own: only callers holding the global privileges can see or read
them, except that an imported enrichment of a source this environment already grants is readable at once by
that source's readers. Grant each source on this environment with one `PUT /v1/tables/{name}/access?role={role}` per
role, using this environment's provider role names (see [`row-level-security.md`](row-level-security.md)). An
enrichment follows its source's `get`, `read` and `sensitive`, row policies and column policies, and takes none of its
own (`409 enrichment_follows_source`); grant it only `write` or `modify`.

## 5. Arm the pipelines

Every created pipeline lands **disabled**, whatever `exported_enabled` says, and so does an enabled aggregate or pull pipeline an
`OVERWRITE` import re-declares (step 7).

1. **Enable `pull` pipelines first**, when others read their tables; each needs its source in this environment's
   `pull-sources` setting (see [Pull pipelines](pull-pipelines.md)). **Then the enrichment-producing (`enrich`) pipelines**,
   then the aggregates that read their enrichments: an aggregate's freshness clamp needs the enrichment's pipeline running.
2. **Preview, then arm** each pipeline: `POST /v1/pipelines/{name}/preview` (for a `pull` pipeline, the dry run in the
   Enrichment Runner), then
   `PATCH /v1/pipelines/{name}` with `{"enabled": true}`, which re-runs the arm-time checks.
3. **Expect aggregates to rebuild from zero.** A new aggregate pipeline has no cursor, so its first runs
   rescan the whole input: about `ceil(filter-matching rows / 100,000)` minutes at one window per tick.

## 6. What does not travel

- **Access, unless asked for.** Without `include_access`, neither user-table nor system-table access; with it, only
  what a `PUT` accepts now, and an import never removes an entry; see step 4.
- **Data.** Tables are created empty; source rows, enrichment labels and rollup rows stay where they were.
- **Runner state.** Scan cursors, dead letters and spend counters belong to the Enrichment Runner.
- **Data-sync backfill.** Run any backfill of `dial_usage_log` separately (`POST /v1/data-sync/backfill`).
- **OTLP sinks and saved queries.** Recreate sinks on the target; saved queries are owner-scoped.
- **Instance settings.** `app-routes` and `sessions-source` belong to the instance, not the bundle. An imported
  `dial_app_route` pipeline previews `armable: false` naming `app-routes` until its pair is listed: allow each
  pair on the target with `PUT /v1/settings/app-routes` before arming (step 5), and set `sessions-source` there
  if the target serves sessions.

## 7. Re-promoting a changed bundle

A bundle that evolves after it was first imported — a new column, reworded descriptions, a changed output expression —
reaches an environment that already has its objects with `resolution_policy=OVERWRITE`:

```bash
curl -s -X POST 'localhost:5000/v1/catalog/import/preview?resolution_policy=OVERWRITE' -F file=@bundle.json
curl -s -X POST 'localhost:5000/v1/catalog/import?resolution_policy=OVERWRITE' -F file=@bundle.json
```

An existing object that differs is `UPDATE`, through the services its own endpoints use. Read three lists on each entry:

- **`changes`**: what the import does. `update_table` (description, tag order), `update_schema` (the `version_column` of
  a table that has none), `add_column` (appended after the existing columns), `update_column` (description, display
  name, tag, heavy, and `sensitive` from false to true), `disable` and `redeclare` (a pipeline's declaration, the
  members that change named).
- **`not_applied`**: what it keeps, and why. A column only this environment has (`extra_column`, never dropped), a
  different column order (`column_order`), a `sensitive` flag the bundle would clear (`sensitive_loosening`, never
  widened), and each target-owned field (`target_owned`): every `advanced` member (`input_token_budget` only while both
  triggers are `group`), `trigger.cron`, table `ttl`, and the deployment binding while the preset is the same. A
  changed preset takes the bundle's whole binding.
- **`effects`**: what the change sets off, left to you. `generation_bump` (dependent rollups wait for that pipeline's
  next write; a column change bumps only an `llm` pipeline), `rebuild_from_zero` (an aggregate rescans its input),
  `rearm_required`, `existing_rows_not_rederived` and `scan_start`. **`scan_start` can cost money**: the table becomes
  scannable, so that enabled pipeline starts reading it from the beginning, and an `llm` pipeline calls its model for
  every row. Disable the pipeline before importing if you do not want that.

The bundle is compared in the form this environment stores it: a `nullable` or `write` left out means the default, and
metadata is trimmed, so a hand-edited bundle converges. A preview shows nothing of an object you may not read (a table
without `TABLE_GET`, a pipeline without `REGISTRY_READ`) beyond whether it is refused.

A difference the import cannot apply — a column's type, nullability or enum values, a table's write mode or frozen
keys, a change to a `version_column` this environment already stores, a pipeline's kind or target, a change to a table
with a column hidden from you, a column added under a column policy of yours, an incomplete pipeline draft here — is
`FAIL`, and the import answers `422`: delete the object and import it again, or change it by hand. So is an update
that would stop a running pipeline for good: an enabled aggregate it disables that could not be re-armed, or a table
change that fails the arm gate of an enabled pipeline reading or writing that table, in the bundle or not. An object
whose only differences are kept is `SKIP`, so re-running the bundle with `OVERWRITE` changes nothing. Updating needs
`TABLE_MODIFY` on each updated table, `REGISTRY_ADMIN` for a pipeline, and `TABLE_SENSITIVE` on the table to mark one
of its columns sensitive.

After the import:

1. **Re-arm** each aggregate marked `rearm_required`, in the order of step 5; an `enrich` pipeline keeps its state.
2. **Backfill** an `enrich` pipeline marked `existing_rows_not_rederived` over the period whose rows should be
   recomputed the new way: rows it already wrote keep their earlier values.
