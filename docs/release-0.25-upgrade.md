# ADAS 0.25 — upgrade guide

From **ADAS 0.24** to **0.25**. On an older build, first follow [`release-0.24-upgrade.md`](release-0.24-upgrade.md).

0.25 replaces the sensitive-column clearance with **read-column policies** and separates the management surface from
the query surface. The rules are in [`authentication`](../openspec/specs/authentication/spec.md) and
[`table-access-control`](../openspec/specs/table-access-control/spec.md); the operator view is in
[`row-level-security.md`](row-level-security.md) and [`configuration.md`](configuration.md#security).

`<adas>` is the base URL of the ADAS API.

---

## Checklist

| # | Step | Required |
|---|---|---|
| 1 | [Back up the catalog and the role mappings](#1-back-up-the-catalog-and-the-role-mappings) | Yes |
| 2 | [Rewrite role mappings that name a retired privilege](#2-rewrite-role-mappings-that-name-a-retired-privilege) | If any does |
| 3 | [Give `TABLE_GET` to roles that manage tables](#3-give-table_get-to-roles-that-manage-tables) | If such roles hold only `TABLE_READ` |
| 4 | [Fix entries that would stop the conversion](#4-fix-entries-that-would-stop-the-conversion) | If any exists |
| 5 | [Deploy](#5-deploy) | Yes |
| 6 | [Re-grant the reads the conversion narrows](#6-re-grant-the-reads-the-conversion-narrows) | If any |
| 7 | [Tell API clients](#changes-for-api-clients) | Yes |

---

## Before the deploy

### 1. Back up the catalog and the role mappings

Back up the ADAS PostgreSQL database (the catalog, with its access entries and their audit history) and the values
that carry `SECURITY_ROLES_MAPPING`, `providers.<name>.roles-mapping` and `API_KEY_ROLES_MAPPING`. Rolling back needs
both (see [Rollback](#rollback)).

A catalog bundle exported with `include_access` by 0.24 (format version 4) no longer imports its access into 0.25 (see
[Changes for API clients](#changes-for-api-clients)). Keep it for its tables and pipelines; re-export the access from
0.25 after the upgrade.

### 2. Rewrite role mappings that name a retired privilege

`TABLE_LIST`, `TABLE_SENSITIVE` and `TABLE_READ_SENSITIVE` are gone, and a mapping that names one **fails startup**,
naming the property and the value. Replace them before the deploy:

| Before | After |
|---|---|
| `["TABLE_READ", "TABLE_SENSITIVE"]` | `{"privileges": ["TABLE_READ"], "columns": {"selector": "all"}}`, or `["READ_ONLY_SENSITIVE_ANALYTIC"]` |
| `["TABLE_LIST"]` | `["TABLE_GET"]`, or drop it |
| a bundle plus `TABLE_SENSITIVE` | the bundle in the object form with `"columns": {"selector": "all"}` |

A role's default read columns now come from its mapping: `FULL_ADMIN` and `READ_ONLY_SENSITIVE_ANALYTIC` read `all`
columns; `READ_ONLY_ADMIN`, `READ_ONLY_ANALYTIC` and a bare `TABLE_READ` read `non_sensitive` ones. `columns` in a
mapping is a selector only; a column list there fails startup.

### 3. Give `TABLE_GET` to roles that manage tables

`TABLE_READ` no longer implies `TABLE_GET`. `READ_ONLY_ANALYTIC`, `READ_ONLY_SENSITIVE_ANALYTIC` and a mapping that
names `TABLE_READ` alone still query every table they read, but no longer see `/v1/tables` or catalog export: their
`GET /v1/tables` answers an empty list. `READ_ONLY_ADMIN` now declares `TABLE_GET` and keeps it. Add `TABLE_GET` to a
mapping, or a `get` grant to a table entry, for a role that must still browse table definitions.

`TABLE_GET` alone no longer opens schema discovery, translation or SQL validation: those are query endpoints and need
`TABLE_READ`.

### 4. Fix entries that would stop the conversion

On first start, a PostgreSQL migration converts every stored access entry in one transaction:

| Stored entry | Converted entry |
|---|---|
| `sensitive` grant, no `columns` | `sensitive` removed; `columns` `{"selector": "all"}` |
| `sensitive` grant, a `columns` list | `sensitive` removed; the list kept |
| `read` without `sensitive`, no `columns` | `columns` `{"selector": "non_sensitive"}` |
| no `sensitive`, a `columns` list | the names of columns marked `sensitive` removed from the list |
| no `read`, no `sensitive`, no `columns` | unchanged |

It never widens what a role reads. A list that names **only** sensitive columns, on a role without the `sensitive`
grant on that table, would end empty and has no faithful conversion: the migration fails with
`cannot convert the access entry of role '<role>' on table '<table>'`, converts nothing, and 0.25 does not start.
Before the deploy, on 0.24, give each such role a list that names a non-sensitive column, or remove the entry. To find
them, read `GET <adas>/v1/tables/{name}/access` for each table and compare each role's `columns` with the table's
sensitive columns.

The conversion raises the `generation` of each table it rewrites (a client holding an older generation reads again)
and records no audit activity. Revision snapshots recorded before it still show the entries as they were, the
`sensitive` grant included.

---

## 5. Deploy

Stop every 0.24 instance, API and Flight, then start 0.25: the two do not read each other's access entries. The
conversion runs before the first request is served. A start that fails on a role mapping (step 2) or an entry (step 4)
changes nothing; fix it and start again.

---

## After the deploy

### 6. Re-grant the reads the conversion narrows

The conversion sees one entry at a time, so two kinds of sensitive read are lost and must be re-granted by hand:

- **A clearance from a role mapping.** A role that read sensitive columns through `TABLE_SENSITIVE` in its mapping now
  reads what its rewritten mapping (step 2) gives it. Check that each such role has `all`, in its mapping or on its
  entries.
- **A clearance held through another role.** A caller who read through role `A` and was cleared through role `B` now
  reads `A`'s columns only. Give `A`'s entry `"columns": {"selector": "all"}` or a list naming the sensitive columns:

  ```bash
  GEN=$(curl -s "<adas>/v1/tables/<table>/access" -H "Authorization: Bearer $TOKEN" | jq .generation)
  curl -X PUT "<adas>/v1/tables/<table>/access?role=<role>" \
    -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
    -d "{\"generation\": $GEN, \"privileges\": [\"read\"], \"columns\": {\"selector\": \"all\"}}"
  ```

Send the rest of the entry (`rows`, other privileges) as you read it: a `PUT` replaces the whole entry.

### What changes for administrators

- **Classification is live.** Marking a column `sensitive` (now `TABLE_MODIFY` alone) hides it at once from every
  `non_sensitive` reader; clearing the flag shows it to them. A list or `all` is not affected by the flag.
- **A list is an explicit grant.** A list naming a sensitive column lets its role read that column. The access response
  carries `sensitive_columns`, the table's sensitive names, so a client can warn about it.
- **An entry that grants `read` must carry `columns`** (`422 validation_error` otherwise). An entry without `read` may
  leave `columns` `null`; the role's mapped default then applies on that table.
- **The management surface shows every column**, sensitive ones included, to any caller holding `TABLE_GET`, in table
  reads, revision snapshots and catalog export. Schema changes no longer need a clearance for a sensitive column.

---

## Changes for API clients

| Change | What they must do |
|---|---|
| A table access entry's `columns` is `{"selector": "all"}`, `{"selector": "non_sensitive"}` or a non-empty list, and is required on an entry that grants `read`. | Send `columns` with every `read`; read `columns` as either shape. |
| The `sensitive` privilege key is gone from access entries; a `PUT` or import naming it is refused `422 validation_error`. | Use `"columns": {"selector": "all"}` instead. |
| The access response gains a top-level `sensitive_columns` array; the `sensitive_without_verb` warning is gone. | Show `sensitive_columns` where a grantor edits a list or `all`. |
| `permissions` on a table read and a revision snapshot has seven flags; `sensitive` is gone. | Stop reading `permissions.sensitive`. |
| Error code `sensitive_column_not_entitled` is gone: pipeline authoring and runner checks answer `403 column_not_entitled` for any column the caller's read-column policy excludes. | Handle `column_not_entitled` only. |
| `GET /v1/tables` and catalog export are gated by `TABLE_GET` and list every column; schema discovery, translation and SQL validation are gated by `TABLE_READ` and the read-column policy. | A client that only queries needs `TABLE_READ`; one that browses definitions needs `TABLE_GET`. |
| Catalog export is **format version 5**. A version 1–4 bundle that carries `access` answers `422 validation_error` with `include_access=true` and writes nothing; without it, its tables and pipelines import. | Re-export access from 0.25. |

---

## Rollback

0.24 does not read selector policies. To roll back: stop every 0.25 instance, restore the PostgreSQL backup and the
role mappings taken in step 1, and start 0.24. Access changes made on 0.25 after the backup are lost; note them before
restoring and reapply them on 0.24 in its terms.
