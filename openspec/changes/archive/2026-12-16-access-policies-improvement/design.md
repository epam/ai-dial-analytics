## Context

See [proposal.md](proposal.md) for motivation. The current implication graph couples row reads to management get/list. HTTP query discovery and translation use lower management bars, while Flight metadata already uses `TABLE_READ`. `RoleBundle` and `RolesMappingParser` expand bundles into privileges; raw provider roles remain available for table grants.

`SensitiveColumnAccess` currently combines an independent clearance with row-aware column policies and is shared by management, queries, snapshots, transfer and pipeline guards. `ColumnPolicyCodec` stores role-to-list JSON, and access DTOs expose lists or null. Policy documents are audited, and access generation tracks role-entry changes. These are existing constraints to preserve rather than replace with a role-name bypass.

## Goals / Non-Goals

**Goals:** Separate management visibility from query entitlement; express every read-column decision through one policy representation; evaluate live selectors and role-local overrides consistently across authentication entry points and query surfaces; preserve row/column pairing and grant-generation semantics.

**Non-Goals:** No new UI, tenant model, endpoint family, data-store credential, dependency, row-policy semantics or admin bypass. No automatic global management entitlement from a per-table grant. Function catalogs remain authentication-only because they describe languages, not table schemas. Heavy-column expansion rules and physical cursor-column invariants remain separate from sensitivity classification.

## Decisions

### 1. Two independent permission families

Remove `TABLE_READ -> TABLE_GET`, and remove the `TABLE_LIST` privilege with its `TABLE_GET -> TABLE_LIST` edge. Retain `TABLE_MODIFY -> TABLE_GET` and the saved-query/settings implications. The management listing filters at `TABLE_GET`: once a read no longer lists a table, nothing needs a rung below get, so `GET /v1/tables` returns the tables the caller may get and an empty `200` listing to a caller that may get none. A `roles-mapping` that names `TABLE_LIST` fails configuration validation like any unknown token. Add `TABLE_GET` explicitly to the readonly-admin bundle; analysts receive no management get from read. The system principal held `TABLE_GET` only through the removed edge, and it resolves a table at that bar when it translates a row policy's `where`, so it now holds `TABLE_READ` and `TABLE_GET` explicitly and reads `all` columns. Query entity listing, schema, translation and validation resolve at `TABLE_READ`, as execution already does. Three internal resolutions that run as the calling identity and asked at `TABLE_GET` are query-family reads and move to `TABLE_READ` with them: sessions-source validation, the portable statement an aggregate preview renders, and the input-table lookup of an aggregate's SQL declaration. Left at `TABLE_GET`, they would fail for a pipeline author or settings writer who reads a table without managing it. Unknown-table and validation-diagnostic response shapes stay surface-specific.

Rejected: keeping `TABLE_LIST` as a name-only rung, which has no consumer once readers leave the management surface; gating `/v1/tables` with a new global admin privilege, which would discard delegated per-table get/modify; retaining get as a second way into query metadata, which would violate strict separation.

### 2. One read-column policy type

Use a value type with three alternatives: live `all`, live `non_sensitive`, or an explicit non-empty list of exposed column names. Preserve the existing list wire shape; add `{ "selector": "all" }` and `{ "selector": "non_sensitive" }` as alternatives for `columns`. An entry that grants `read` must carry `columns` explicitly: a selector or a list. There is no implicit column set for a table grant, so a grant body cannot widen or narrow by omission. An entry without `read` may leave `columns` null, meaning no per-table override of the role's mapped default. A `read` entry without `columns`, unknown selectors and empty lists are `422 validation_error`; malformed shapes and unknown object members are `400 bad_request`. Selection grants no table read by itself.

Store selector intent, not expanded names, in the audited policy document. Extend DTOs, codecs, optimistic-lock comparisons and bundle serialization together. Explicit lists remain case-sensitive, canonical, validated against stored exposed columns and source-qualified enrichment columns, independent of the grant writer's own read visibility. Explicit names continue following rename/drop rules; live selectors need no rewritten list when schema membership changes.

Rejected: a default column set for a `read` entry without `columns` (`all` exposes sensitive columns to a body that hides them today; `non_sensitive` leaves two meanings for null); materializing non-sensitive names at grant/configuration time, which goes stale when columns are added or classified; encoding selectors as magic column names, which collides with real names and makes validation ambiguous.

### 3. Bundle macros carry role-associated defaults

Extend parsed role-mapping results to retain both privileges and a read-column selector for each raw provider role. `FULL_ADMIN` and `READ_ONLY_SENSITIVE_ANALYTIC` expand to `all`; `READ_ONLY_ADMIN` and `READ_ONLY_ANALYTIC` expand to `non_sensitive`. Bundles remain invisible below parsing. Multiple macros on the same provider role combine defaults by union (`all` wins), not mapping order. A mapping with no global read carries no effective read selector.

Keep the array-valued mapping syntax for bundles and raw privileges. Add an object form `{ "privileges": [...], "columns": { "selector": "all" } }` whose optional `columns` is a selector object, `all` or `non_sensitive`. A mapping that names `TABLE_READ` with no bundle and no `columns` defaults to `non_sensitive`, which is what that mapping reads without the retired clearance, so existing mappings keep loading with the same reach. A local read grant has no default: its entry states its columns (Decision 2).

A mapping takes no column list: a list names the columns of one table, cannot be validated against a catalog at startup and would not follow a rename or drop. An explicit list belongs on the table's access entry. Retired clearance tokens fail configuration validation with a migration hint.

JWT, opaque token, API-key HTTP and Flight paths must carry role-associated defaults identically. Never reconstruct a selector from a flat authority set: that would combine a default from one role with a read granted to another. Resolve the authenticated provider's own mapping; identical raw role names in different providers do not borrow defaults from each other.

### 4. Resolve each role, then combine roles

For a role that independently confers read on the governing source, its per-table list or selector replaces its mapped selector on that source. Otherwise use its mapped default; a role that reads only through its table entry always has one stated there. A `columns` entry without a read path grants no read, but can override a global reader's default. `*` follows the same rule for authenticated callers and gains no global mapping privilege. An explicit override never changes another role's policy.

Row-policy evaluation credits a role as a global reader when any configured provider maps its name to `TABLE_READ` and the caller holds `TABLE_READ` globally. Such a role can govern while the caller's own provider gives it no selector; it then resolves to `non_sensitive` and never borrows another provider's selector. A caller with no read-governing role on a table that a pipeline reads, such as a registry-only author, is judged the same way.

The access response carries `sensitive_columns`, the sorted exposed names of the table's columns classified sensitive, once at its top level beside `generation`. It is informational, the same for every role, and never part of an entry, so the three-member entry shape that snapshots and bundles reuse is unchanged. Classifying a column does not edit an explicit list that names it: the list is a deliberate grant, and this member is where a grantor sees that it names a sensitive column. An entry is then the whole truth of what its role reads, where a flag that hid a listed column made a stated grant do nothing. Rejected: pruning the column from lists when it is classified, which lets a schema edit rewrite data grants and cannot be undone, since clearing the flag would not restore the pruned names.

After role-local resolution, keep the current safe visibility formula: a column is visible if a row-unrestricted read-governing role allows it, or every read-governing role allows it. Unrelated roles and get-only roles do not widen a reader's columns. Existing rows-only entries still add their rows without adding column permissions. Computed fields require every underlying returned-value column. `non_sensitive` is evaluated on the owning column's current classification; enrichment columns are selected through the source's policy and their own metadata.

Rejected: a blanket union of every role's columns for confined callers, which pairs columns from one role with rows only another role admits; intersecting a role's explicit list with its macro, which makes deliberate sensitive-column grants impossible.

### 5. Management visibility is not query visibility

Table definitions, column counts, schema mutation and historical definition snapshots serve the complete stored column inventory once their existing management privilege is established. Management representation still follows existing physical/system-column exposure conventions. They do not consult read selectors, row policies or sensitivity clearance. `permissions.columns_restricted` describes the caller's query access, not missing columns in the definition; remove `permissions.sensitive`.

Catalog definition export and import `prev` are management representations and follow the same rule, retaining registry/get/create/modify/grant gates. Definition transfer continues carrying sensitivity metadata and its existing safe refusal to clear classification through an additive import; declassification remains a PATCH operation because a live selector would widen. Access transfer preserves live intent and explicit overrides.

Pipeline authoring and runner paths are not management definition reads. Replace clearance-based checks with the common read-column entitlement decision for every input returned or derived from, preserving each path's existing table-read, registry, row-policy and system-identity rules. Retire sensitivity-specific authorization errors in favor of `column_not_entitled` for an excluded read column; no rejected read is re-enabled simply because the old helper disappeared.

### 6. Treat the wire and policy transition as a breaking release

Remove `TABLE_SENSITIVE`, `read_sensitive`/`sensitive` grant vocabulary and permission-reporting clearance. Keep the column flag and sensitive-analyst bundle name as a macro. New writes naming retired privileges are refused rather than ignored.

Raise the catalog bundle `format_version` to `5` for selector-bearing access. A bundle of an earlier version still imports its tables and pipelines when `include_access` is false, its `access` member left unbound. That member is not converted: with `include_access` true the import and its preview answer `422 validation_error` naming the version and write nothing, because the importing side cannot see the exporting side's column classification or role mappings and so cannot tell which reads were cleared. A version-4 `read` entry also carries no `columns`, which the new entry rule refuses anyway.

Stored access entries are converted once, by a PostgreSQL migration that runs when the first instance of the new version starts, before any request is served. It is one transaction and follows a fixed rule that never widens a role's columns:

| Stored entry | Converted entry |
|---|---|
| `sensitive` key, `columns` null | `sensitive` removed; `columns` `{"selector":"all"}` |
| `sensitive` key, `columns` a list | `sensitive` removed; the list kept |
| `read` without `sensitive`, `columns` null | `columns` `{"selector":"non_sensitive"}` |
| No `sensitive`, `columns` a list | Names of columns classified sensitive at conversion removed from the list |
| No `read`, no `sensitive`, `columns` null | Unchanged |

An entry holding only the `sensitive` key becomes a privilege-less entry with `columns` `all`. That keeps a role that reads through a global mapping and was cleared on this table reading the same columns, and grants nothing to a role with no read path. A list that would end empty cannot be stored and has no faithful conversion: the migration fails, naming the table and role, converts nothing, and the service does not start until that entry is changed on the previous version.

The conversion can narrow in two cases it cannot see, and the upgrade documentation lists both for a manual re-grant: a clearance that came from `TABLE_SENSITIVE` in a role mapping, and a clearance held through a different role than the one that reads. It raises the `generation` of each table whose entries it rewrites, records no audit activity, and leaves recorded revisions as they are, so a snapshot of an earlier revision returns its entries as recorded, the retired key included.

Rejected: a preflight with a preview mode, a recorded review and a refusal to activate, which needs an endpoint or startup mode, a configuration key and its own error codes to protect two cases an operator can re-grant in one request each; converting a version-4 `access` member on import; silently deleting old sensitive grants; treating an old null as unrestricted sensitive read; supporting old and new policy meanings concurrently during a rolling upgrade.

## Risks / Trade-offs

- Live classification affects authorization immediately -> use current metadata for every request; do not cache expanded selectors across callers or schema changes. An already-running stream keeps its admitted schema; subsequent requests use the new classification.
- Complete management schemas expose more metadata -> this is intentional for get/modify; read-only identities lose management implication and snapshots remain get-gated.
- Explicit lists can deliberately expose sensitive data -> retain the column classification in visible schemas and access-management metadata so clients can present notices, without a warning-as-clearance gate.
- `TABLE_MODIFY` alone clears a `sensitive` flag, which widens every `non_sensitive` reader of the table, the modifier included -> accepted: schema authority is administrative. A modify holder already adds, redefines and drops columns, irreversibly, and is trusted with the table's metadata, classification included. Read-column policies govern users, not administrators, and an administrator who manages a table except its sensitive columns has no practical use. A `modify` grant makes its role that table's administrator, and only a global `TABLE_GRANT` holder can make one. Explicit lists and `all` do not depend on the flag.
- Restricted full-admin reads can still result from an explicit role override or row policies -> `all` is a default, not an unconditional admin bypass.
- Legacy mappings and policies have cross-role clearance the per-role model cannot express -> the conversion narrows those reads instead of guessing, and the upgrade documentation tells the operator which entries to re-grant.
- Many consumers share old visibility helpers -> audit all call sites, including snapshots, import/export and runner guards, and test data-plane and management behavior independently.

## Migration Plan

1. Back up the catalog (audited policy documents included) and the role mappings. Re-export any access bundle that must outlive the upgrade after it, since an earlier-version `access` member no longer imports.
2. Rewrite role mappings that name `TABLE_SENSITIVE` or `TABLE_LIST`: a role that should read sensitive columns takes `READ_ONLY_SENSITIVE_ANALYTIC` or the object form with `all`. On the previous version, change any entry whose list names only sensitive columns for a role without the clearance.
3. Stop old API and Flight instances, then start the new version. Its PostgreSQL migration converts the stored entries (Decision 6); a mapping that does not parse or an entry that cannot be converted stops the start. No ClickHouse DDL or new credential is needed for authorization.
4. Re-grant the sensitive reads the conversion could not see: entries of roles that were cleared through a mapping or through another role take `columns` `all` or a list.
5. Verify management/query isolation, selector changes, explicit overrides, multi-role row/column pairing, all authentication paths, catalog transfer, snapshots and system-table protection. The implementation completion gate is `./gradlew clean build` after focused tests.
6. Rollback requires stopping new instances and restoring the backed-up policy/configuration state before starting the old binary. Old code must not read selector objects it interprets as legacy lists. Document any intentionally changed grants that must be reapplied after restoration.
