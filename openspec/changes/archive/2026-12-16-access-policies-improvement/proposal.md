## Why

Query consumers need governed discovery and data access, not access to table-management definitions and revisions. A separate sensitivity clearance duplicates column-policy authorization and makes deliberate access to selected sensitive columns unnecessarily complex.

## What Changes

- **BREAKING** Separate the management and query permission families: remove `TABLE_READ -> TABLE_GET`, retain `TABLE_MODIFY -> TABLE_GET`, and require per-table `TABLE_READ` for query entity listing, schema discovery, translation and validation as well as execution, CSV and Flight SQL. Get-only administrators cannot inspect or validate queries.
- **BREAKING** Remove the `TABLE_LIST` privilege. `GET /v1/tables` returns the tables the caller may get, and an empty list to a caller that may get none.
- **BREAKING** Remove `TABLE_SENSITIVE`, the `sensitive` grant key and caller-permission flag. Retain column `sensitive` metadata as classification, including in management and query schemas where the column is visible.
- **BREAKING** Make column restrictions read-only: callers holding management `get` or `modify` see every column on the tables those privileges authorize, and may edit sensitive columns and sensitivity without a clearance. Row insertion remains unrestricted by column policies or sensitivity. This does not grant management privileges on additional tables.
- Add live `all` and `non_sensitive` read-column selectors to the policy vocabulary and bundle expansion. Full administrators and sensitive analysts default to `all`; readonly administrators and ordinary analysts default to `non_sensitive`. Marking or unmarking a column changes selector access on the next request.
- An explicit per-table column list replaces that provider role's bundle selector on that table; it may both narrow access and deliberately include sensitive columns. Other roles are combined under the existing row-aware, fail-closed column-policy rules.
- Preserve source-governed enrichment access, row policies, system-table protections and fail-closed authorization. Reconcile legacy mappings and persisted access before removing the clearance, with an explicit migration and rollout contract.
- Keep informational sensitivity metadata available for grant notices without adding a second authorization gate or a new frontend in this change.

## Capabilities

### New Capabilities

None. Extend the existing authorization and table-access capabilities.

### Modified Capabilities

- `authentication`: Independent privilege families, removal of clearance and bundle read-selector expansion.
- `table-access-control`: Live selectors, role-local overrides, read-only column restrictions, reporting and legacy access transition.
- `table-management`: Complete management schema visibility and sensitivity edits without clearance.
- `query-schema-discovery`: Discovery uses read authorization and the same columns as execution.
- `query-translation-endpoint`: Translation requires read rather than get.
- `rest-sql-endpoint`: SQL validation requires read rather than get.
- `audit-trail`: Management snapshots expose complete column definitions while access entries retain their grant gate.
- `catalog-export-import`: Management definition export/import no longer applies sensitive/read-column gates; access-policy promotion preserves selectors; bundle `format_version` 5, with the `access` member of an earlier version refused.
- `enrichment-registry`, `enrichment-runtime`, `class1-enrichment`, `aggregate-pipeline`, `pipeline-registry`: One read-column judgement and one `column_not_entitled` code on authoring, preview, refresh and runner paths; the system identity holds read and get explicitly.
- `structured-query`, `sql-query-translation`, `flight-sql-endpoint`, `query-csv-export`, `saved-queries`, `dashboards`: A sensitive column resolves by the caller's read-column policy instead of the clearance, and query metadata follows the read bar.
- `instance-settings`: Sessions-source validation resolves at the read bar under the writer's read-column policy.
- `otel-sink`: The sensitive landing column follows the read-column policy and is reclassified with modify alone.

## Impact

Changes affect role mapping and authority extraction, `PrivilegeImplications`, `RoleBundle`, `TableAccessService`, column-policy codecs and matching, `SensitiveColumnAccess`, `CatalogQueryService`, query controllers/front ends, table catalog/schema services, snapshots and catalog transfer. Pipeline authoring and runner guards must consume read-column entitlement instead of a removed clearance; their existing privilege, row-policy and system-identity rules remain.

The catalog's audited policy documents, access DTOs, configuration mapping representation, catalog bundle compatibility, OpenAPI document and related tests need coordinated updates. No new dependency or runtime service is proposed. Authorization migration is a breaking release transition, not a mixed-version rolling change; implementation must update affected cross-capability references and operator documentation consistently.
