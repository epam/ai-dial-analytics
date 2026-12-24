# audit-trail Specification

## Purpose
Change tracking for the ADAS catalog and declaration registries: every mutation of a table
definition, a table column, a pipeline of either kind, or a saved query is preserved as a full
historical snapshot attributed to the identity that made it, and is exposed as a filtered activity
feed plus point-in-time reads of any tracked resource as it stood at any past revision.
## Requirements
### Requirement: Audited resources

The system SHALL track every insert, update, and delete of the catalog state backing tables, and of
the pipeline registry, the saved query registry and the dashboard registry:

- the **table definition** row in its entirety — its type, status, write discipline, scan metadata,
  partitioning, TTL, ordering key, an enrichment's grain key, and its per-role access entries: each role's
  privileges, row policy and column policy. A column policy SHALL be preserved as stated: a live selector as the
  selector, never as the column names it admits when written, so a change of a column's classification rewrites no
  access entry. Its access `generation`, the optimistic-locking token of its access
  entries, SHALL NOT be part of the preserved state;
- every **column** of a table — its type, element type, nullability, description, display name, tag,
  ordinal, and its `sensitive` and `heavy` flags;
- every **pipeline**, of either kind — its name, kind, target, input table, filter, transform
  declaration, trigger configuration (including a group trigger's key, readiness and membership
  conditions), enabled flag, generation counter, and timestamps. For an `enrich` pipeline the
  **transform declaration** SHALL include the whole `transform` block — its `type`, `model`, `preset`,
  `params`, `request_template`, **`inputs`** and `outputs`, or the `output_vars` and stored
  `response_schema` a stored legacy-shape declaration carries instead — so a change to a prompt, a model,
  an input binding, an output's prose or a stored response schema is a tracked, attributed revision like
  any other declaration change. Its **runtime
  position** is deliberately excluded: the scan cursor, scheduling and last-run state, the clamp
  record, and the Class-1 materialized position are not tracked. Those move on every scheduler tick
  or are written by bulk updates the persistence context never sees, so tracking them would either
  flood the feed with entries no one administered or mirror a value that disagrees with the live row;
- every **saved query** — its identity, name, description, tag, scope, owner, source, its structured
  or SQL body, time intent, result view, chart configuration, generation counter, and timestamps;
- every **dashboard** — its identity, name, description, visibility, owner, time intent, comparison, its
  widgets in full (each widget's query reference or inline body, rendering members and layout), and
  timestamps. Its `generation`, the optimistic-locking token, SHALL NOT be part of the preserved state,
  and neither SHALL the per-caller `permissions` a dashboard response carries, which are computed, not
  stored.

For each tracked change the system SHALL preserve the complete state of the changed entity at that
point, so the resource can be read back as it stood at that revision. A delete SHALL preserve the
entity's final state rather than a row of nulls.

Analytics row writes (`POST /v1/tables/{name}/rows`) are data-plane writes to ClickHouse and SHALL
NOT be audited.

Two **known and accepted limitations** SHALL be stated rather than discovered.

First, a `Pipeline` revision recorded **before** the transform became part of the pipeline's
declaration (a pre-fold revision) carries no transform. A snapshot at such a revision SHALL return the
stored declaration re-serialised **in the current shape** — without `transform` — (see
[pipeline-registry](../pipeline-registry/spec.md), "Pipeline registry object"), rather than
synthesising a transform for it. Which evaluator version such a revision resolved to is not
recoverable from the service.

Second, **the fold migration itself records no revision**. It rewrites `spec` in raw SQL, outside the
persistence context, and deliberately bumps neither `generation` nor `updated_at` — bumping would
re-sync every runner lane and discard every Class-1 materialized position for a change no consumer can
observe. The trail therefore shows a pipeline whose transform appears between two revisions with no
revision in between. This is the correct trade: the alternative is a revision attributed to no
identity, describing an administrative act nobody performed.

#### Scenario: A scheduled refresh creates no revision

- **WHEN** an enabled aggregate pipeline's scheduled refresh advances its cursor, records its last run and
  sets its next run
- **THEN** no revision and no activity are recorded for it, because every field written is runtime position

This scenario is the exclusion above stated as an observable, because the exclusion is defeasible by a
single line elsewhere: it holds only while the runtime writers leave the pipeline's **audited** columns
alone. `updated_at` is audited, so a state write that stamped it produced one revision per write — two per
fire — whose audited columns were byte-identical to the previous revision's. `updated_at` therefore means
*the declaration last changed*, which is also what the enrichment runner's incremental sync needs it to
mean; run state is carried by `last_run_at` and `next_run_at`, which are not audited.

#### Scenario: Table creation is tracked

- **WHEN** a table is created through `POST /v1/tables`
- **THEN** a `Create` activity for resource type `Table` with that table's name is recorded

#### Scenario: Schema definition is tracked

- **WHEN** a table's schema is defined and materialized through `POST /v1/tables/{name}/schema`
- **THEN** an `Update` activity for the `Table` and a `Create` activity for each declared
  `TableColumn` are recorded, and the resulting snapshot carries the persisted columns, ordering key,
  and status

#### Scenario: Access-list change is tracked

- **WHEN** a caller holding `TABLE_GRANT` creates, replaces or removes a role's entry through
  `PUT` or `DELETE /v1/tables/{name}/access?role=<role>`
- **THEN** one `Update` activity for that table is recorded, and the snapshot read by a caller holding
  `TABLE_GRANT` carries the resulting entries under `roles` while the preceding revision's snapshot carries the
  previous ones

#### Scenario: Row-policy change is tracked

- **WHEN** a caller holding `TABLE_GRANT` `PUT`s for role `X` an entry whose `rows` differs from the stored one, or
  `null` where one was stored
- **THEN** one `Update` activity for that table is recorded, and the snapshot read by a caller holding
  `TABLE_GRANT` carries the resulting policy under `roles.X.rows` while the preceding revision's snapshot carries the
  previous one

#### Scenario: A PUT for one role leaves other entries unchanged in the revision

- **WHEN** a caller `PUT`s a changed entry for role `X` on a table that also has entries for other roles
- **THEN** one `Update` activity is recorded, and the new revision's `roles` differs from the previous revision's
  only in `X`'s entry

#### Scenario: Sensitivity change is tracked

- **WHEN** a schema patch marks a column `sensitive`
- **THEN** an `Update` activity for that `TableColumn` is recorded, and every caller allowed the snapshot sees the
  column in both the before and after snapshots, without the flag before the change and with it after

#### Scenario: A selector is recorded as stated

- **GIVEN** a caller holding `TABLE_GRANT` `PUT`s for role `X` an entry with `read` and `columns`
  `{"selector": "non_sensitive"}`
- **WHEN** a later schema patch marks one of the table's columns `sensitive`
- **THEN** the revision of the `PUT` carries `roles.X.columns` `{"selector": "non_sensitive"}`, and the patch records
  an `Update` of the `TableColumn` and no change to `X`'s entry

#### Scenario: Re-ordering an entry's privileges or columns records nothing

- **WHEN** a caller `PUT`s for a role the privileges and columns its entry already has, in a different order
- **THEN** no revision and no activity are recorded, and both the `PUT` response and `GET /v1/tables/{name}/access`
  carry the entry in its stored order

#### Scenario: Re-saving an identical row policy records nothing

- **WHEN** a caller `PUT`s for a role exactly the entry, row policy included, that role already has on the table
- **THEN** the entry is returned as on any `PUT`, the access `generation` does not move, and no revision and no
  activity are recorded

#### Scenario: A concurrent edit records the committed access entries

- **WHEN** a description update of a table runs while a `PUT .../access?role=<role>` on it commits
- **THEN** whichever commits second records a revision whose `roles` carry the entries the `PUT` stored, and the
  description of the description update; neither revision restores the other's previous state

#### Scenario: A rename that rewrites a column policy is one revision

- **WHEN** a schema patch renames a column that a role's `columns` lists
- **THEN** the table's `Update` activity recorded for the patch carries the rewritten entry in its snapshot, and no
  separate activity is recorded for it

#### Scenario: An enrichment column rename records an update of its source

- **GIVEN** a source on which role `X`'s `columns` lists `e.label`, a column of its enrichment `e`
- **WHEN** a schema patch of `e` renames `label` to `title`
- **THEN** the patch's revision records, besides `e`'s own activities, an `Update` activity for the source, whose
  snapshot read by a caller holding `TABLE_GRANT` carries `roles.X.columns` naming `e.title`

#### Scenario: Deletion preserves final state

- **WHEN** an audited resource is deleted
- **THEN** the preserved state for that change is the resource's state immediately before deletion

#### Scenario: Row writes are not tracked

- **WHEN** rows are written through `POST /v1/tables/{name}/rows`
- **THEN** no activity is recorded

#### Scenario: A prompt change is a tracked, attributed revision

- **WHEN** `PATCH /v1/pipelines/{name}` changes an `enrich` pipeline's `transform.request_template`,
  `transform.model` or an output's prose
- **THEN** an `Update` activity for resource type `Pipeline` is recorded, attributed to the calling
  identity, and its preserved state carries the new transform in full

#### Scenario: A pre-fold pipeline revision carries no transform

- **WHEN** a caller requests a `Pipeline` snapshot at a revision recorded before the fold
- **THEN** the snapshot returns the declaration as it was stored at that revision, without a
  `transform`, rather than a synthesised one

#### Scenario: The fold migration records no revision

- **WHEN** the fold migration rewrites every `enrich` pipeline's `spec` with its resolved transform
- **THEN** no `Pipeline` revision and no activity are recorded, and no pipeline's `generation` or
  `updated_at` changes

#### Scenario: Pipeline mutations are tracked

- **WHEN** a pipeline of either kind is created through `POST /v1/pipelines`, changed through
  `PATCH /v1/pipelines/{name}`, or removed through `DELETE /v1/pipelines/{name}`
- **THEN** a `Create`, `Update`, or `Delete` activity respectively is recorded for resource type
  `Pipeline`, and its preserved state carries the pipeline's full configuration at that point

#### Scenario: A scheduler tick records no activity

- **WHEN** an aggregate pipeline's scheduled refresh advances its cursor and last-run state, or a
  Class-1 materialize advances its materialized position
- **THEN** no activity is recorded — nothing an administrator did changed

#### Scenario: Saved query mutations are tracked

- **WHEN** a saved query is created through `POST /v1/saved-queries`, changed through
  `PUT /v1/saved-queries/{id}`, or removed through `DELETE /v1/saved-queries/{id}`
- **THEN** a `Create`, `Update`, or `Delete` activity respectively is recorded for resource type
  `SavedQuery`, and its preserved state carries the saved query's full configuration at that point

#### Scenario: Dashboard mutations are tracked

- **WHEN** a dashboard is created through `POST /v1/dashboards`, replaced through
  `PUT /v1/dashboards/{id}`, or removed through `DELETE /v1/dashboards/{id}`
- **THEN** a `Create`, `Update`, or `Delete` activity respectively is recorded for resource type
  `Dashboard`, and its preserved state carries the dashboard's full configuration at that point

### Requirement: Dependent removals are recorded

When deleting a resource also removes audited state that belongs to it, the system SHALL record a
`Delete` activity, and preserve the final state, for **every** audited entity that ceases to exist —
not only for the resource the caller named.

Deleting a table SHALL therefore record a `Delete` for the table and for each of its columns, all
sharing the one revision of the deleting transaction. An enrichment's grain and a table's ordering key
are properties of the definition row, so they are preserved by that row's own `Delete` and need no
record of their own.

A table that is a pipeline's `target` exists only to be filled by it, so deleting the table deletes
that pipeline. That removal SHALL go through the registry's own repository, in the same transaction as
the table's deletion and before the table is removed, rather than being left to the schema's
`ON DELETE CASCADE` — a database cascade fires no persistence event and the removal would be absent
from the trail. Deleting such a table SHALL therefore also record a `Delete` for its dependent
pipeline, sharing the same revision as the table's own `Delete`.

This is one rule for both kinds, not two: a target is unique across the registry, an aggregate
pipeline's target being a source table and an enrich pipeline's an enrichment table.

This is a correctness requirement for the historical read surface as much as for the feed: an entity
whose removal is not recorded would continue to appear in snapshots taken at revisions after it
ceased to exist.

#### Scenario: Deleting a table records its columns

- **WHEN** a table with columns is deleted
- **THEN** a `Delete` activity is recorded for the table and for each of its columns, all sharing one
  revision

#### Scenario: Deleting an enrichment preserves its grain

- **WHEN** an enrichment table that has a grain is deleted
- **THEN** `Delete` activities are recorded for the table and for each of its columns, and the table's
  preserved final state carries the grain key it had

#### Scenario: A deleted table's columns do not appear in later snapshots

- **WHEN** a table is deleted and a snapshot is requested at a revision after the deletion
- **THEN** the resource is reported as not existing at that revision, and none of its columns are
  returned at any later revision

#### Scenario: Deleting a pipeline's target table records the pipeline

- **WHEN** a table that is a pipeline's target is deleted — a source table targeted by an aggregate
  pipeline, or an enrichment table targeted by an enrich pipeline
- **THEN** a `Delete` activity is recorded for the table, for each of its columns, and for the
  pipeline that named it as target, all sharing one revision

### Requirement: Every changed entity is its own activity

The system SHALL record one activity per changed entity, naming the entity that changed rather than
a parent it belongs to. The resource types SHALL be `Table`, `TableColumn`, `Pipeline`, `SavedQuery`,
`Dashboard` and `Setting`, and the activity types `Create`, `Update`, and `Delete`. All SHALL be
represented on the wire exactly as spelled here.

A resource id SHALL identify the entity uniquely within its resource type. Because a column is
identified by its table together with its physical name, a `TableColumn` resource id SHALL be those
two joined by a colon, and SHALL be treated as one opaque string. A `Pipeline` resource id SHALL be
its name, a `SavedQuery` or `Dashboard` resource id SHALL be its identifier, and a `Setting` resource id SHALL be the
setting name (for example `sessions-source`).

The enrichment control plane's declarations were tracked under a resource type of their own, keyed by
a UUID, before the two registries merged into one. Activities recorded then SHALL be readable in the
feed under resource type `Pipeline` and, where the declaration is still present, under its
name — the identity the merged registry gave it. An activity for a declaration that had already been
deleted before the merge cannot be re-identified and SHALL keep its former identifier as an opaque
resource id, like any other activity naming a resource that no longer exists. No activity SHALL be
discarded to achieve this.

The point-in-time read is the part the merge does not carry over: a merged declaration's preserved
state was recorded against its former identity, so its reconstructable history SHALL begin at the
merge, and a snapshot requested at an earlier revision SHALL be answered as a resource whose creation
is not recorded in the trail.

A change to a table's ordering key or to an enrichment's grain key SHALL be recorded as an `Update` on
the owning `Table`: both are properties of the definition row and have no identity apart from it.

An ordinary update SHALL record an activity only for the entities it actually changes: a schema patch
naming three columns records three column activities and nothing for the table's other columns.
Likewise, repointing a source table's `version_column` and thereby bumping every enrich pipeline that
reads it SHALL record one `Update` activity per pipeline actually bumped, and nothing for pipelines
that read a different source.

One limit is stated rather than promised away. Defining the schema of a table that is not yet
materialized replaces its column rows wholesale, so re-posting such a schema SHALL record an `Update`
for every column it re-states, including those whose values are unchanged. The trail stays truthful —
those rows were rewritten — but it is coarser than a minimal diff on that one path.

#### Scenario: Column change names the column

- **WHEN** a schema patch adds one column to a table
- **THEN** the feed shows a `Create` activity whose resource type is `TableColumn` and whose
  resource id identifies both the table and that column

#### Scenario: Multi-column patch records every column

- **WHEN** one schema patch adds, drops, and renames different columns of a table
- **THEN** the feed shows a separate activity for each affected column, each naming that column

#### Scenario: A rename ends one column resource and starts another

- **WHEN** a schema patch renames a column
- **THEN** a `Delete` activity is recorded for the resource id carrying its former physical name and a
  `Create` activity for the resource id carrying its new one, in the same revision

#### Scenario: A patch records only the columns it names

- **WHEN** a schema patch changes one column of a table that has several
- **THEN** an activity is recorded for that column and for none of the others

#### Scenario: Re-posting a schema records every column it re-states

- **WHEN** the schema of a not-yet-materialized table is re-posted with one column changed and the rest
  declared exactly as they already are
- **THEN** an `Update` is recorded for every re-stated column, and the request succeeds

#### Scenario: Ordering-key change is an activity on the table

- **WHEN** a table's ordering key changes
- **THEN** an `Update` activity for resource type `Table` is recorded, and no separate resource type
  is used for the ordering key

#### Scenario: Grain is recorded on the table

- **WHEN** an enrichment's schema is defined and it acquires its grain key
- **THEN** an `Update` activity for resource type `Table` is recorded whose preserved state carries
  the grain key, and no separate resource type is used for the grain

#### Scenario: Bulk generation bump records every affected pipeline

- **WHEN** repointing a source table's `version_column` bumps the generation of three enrich pipelines
  that read that source, and a fourth pipeline reading a different source is unaffected
- **THEN** three `Update` activities for resource type `Pipeline` are recorded, one per bumped
  pipeline, and none is recorded for the unaffected one

#### Scenario: A widget change is an activity on the dashboard

- **WHEN** a dashboard is replaced with one widget's layout changed
- **THEN** one `Update` activity for resource type `Dashboard` is recorded, and no separate resource type
  is used for the widget

### Requirement: Author identity captured from the security context

The system SHALL record, on every revision and every activity, the principal name and email of the
identity that initiated the change, read from the authenticated security context at the time of the
change. When the security context holds no authentication — which is always the case in `none`
security mode — the system SHALL record the author `unknown` and a null email. Work ADAS runs on its
own behalf already authenticates as its system principal and SHALL therefore be attributed to that
principal rather than to `unknown`.

A failure to read the identity SHALL degrade the recorded author to `unknown` and SHALL NOT fail the
operation being audited.

Author identity is recorded for attribution only; it SHALL never be used to authorize a request.

#### Scenario: Authenticated caller attributed

- **WHEN** an authenticated administrator changes a table in `oidc` mode
- **THEN** the resulting activity records that caller's principal name and, when the token carries
  one, their email

#### Scenario: Unauthenticated caller attributed as unknown

- **WHEN** a catalog change is made with no authentication present (for example in `none` security
  mode)
- **THEN** the activity records author `unknown` and no email

#### Scenario: Background work attributed to the system principal

- **WHEN** ADAS's own scheduled work changes an audited resource
- **THEN** the activity records the system principal rather than `unknown`

#### Scenario: Identity failure does not break the operation

- **WHEN** reading the caller's identity fails while an audited change is being made
- **THEN** the change succeeds and the activity records author `unknown`

### Requirement: Transaction-consistent revisions

The system SHALL group every audited change made within one transaction under a single revision
carrying one identifier and one timestamp, and SHALL persist audit records in that same transaction.
The activity feed SHALL be filterable by revision, so the several entity-level activities caused by
one administrative act can be retrieved as that act.

The unit is the transaction, not the request. One endpoint call MAY therefore produce more than one
revision where it deliberately commits in stages: defining a schema commits the catalog before issuing
the ClickHouse DDL, so that a failure can leave neither a materialized table without a definition nor a
definition claiming a table that was never created. The trail SHALL reflect those as the separate acts
they are rather than merging them, because a snapshot between them describes a state the system really
passed through.

#### Scenario: One transaction is one revision

- **WHEN** a single request changes several audited entities
- **THEN** all resulting audit records and activities share one revision identifier and one timestamp

#### Scenario: No audit record on rollback

- **WHEN** a transaction that changed audited entities is rolled back
- **THEN** no revision, snapshot, or activity is persisted for it

#### Scenario: One schema patch is retrievable as one act

- **WHEN** a schema patch changes several columns and the feed is then filtered by the revision of
  any one of the resulting activities
- **THEN** every activity produced by that patch is returned, and no activity from any other
  transaction

#### Scenario: Materialization is its own revision

- **WHEN** a table's schema is defined and the table is materialized through
  `POST /v1/tables/{name}/schema`
- **THEN** the catalog write and the confirmation of materialization are recorded as two revisions, and
  a snapshot at the first reports the table as not yet materialized

### Requirement: Child activities link to their parent

An activity for an entity that belongs to another audited entity SHALL carry the activity identifier
of that owning entity's activity in the same revision, when one exists, so a client can present the
children collapsed under the act that caused them. When no such owning activity exists in that
revision, the child's parent identifier SHALL be absent — this is a normal outcome, not an error.

This applies to two parent/child shapes: a `TableColumn` activity's parent is the `Table` activity
for its own table; and, for a `Pipeline` activity produced by a bulk generation bump, its parent is
the `Table` activity of the source table whose `version_column` repoint caused the bump —
`version_column` is a property of the table definition row itself, so the driving change is always a
`Table` activity, never a `TableColumn` one. The bumped pipeline's parent is resolved from its
**effective** read source: its declared input table, or, when it declares none, its target
enrichment's source table, which is the half of the bump whose parent cannot be read off the
resource id.

A `Pipeline` activity produced by a direct create, update, or delete through the pipeline endpoints
has no owning entity in the same revision and therefore no parent. A `Pipeline` activity produced by
the deletion of its target table likewise carries no parent: a pipeline's owner for this purpose is
the table it reads, not the table it writes. A `SavedQuery` activity has no parent at all — it
belongs to no other audited entity.

A `Table` activity SHALL have no parent.

#### Scenario: Columns link to their table's activity

- **WHEN** a schema patch changes both the table definition and several of its columns
- **THEN** each resulting `TableColumn` activity carries the identifier of that revision's `Table`
  activity

#### Scenario: Parent link is order-independent

- **WHEN** a column change is recorded before the table-definition change within the same revision
- **THEN** the column's activity still carries the `Table` activity's identifier

#### Scenario: A column change with no table change has no parent

- **WHEN** a revision changes a column but not its table definition row
- **THEN** the resulting `TableColumn` activity carries no parent identifier and is returned normally

#### Scenario: A directly-mutated pipeline has no parent

- **WHEN** a pipeline is created, changed, or deleted through the pipeline endpoints
- **THEN** the resulting `Pipeline` activity carries no parent identifier

#### Scenario: Bulk-bumped pipelines link to their source table's activity

- **WHEN** repointing a source table's `version_column` bumps an enrich pipeline's generation in the
  same revision as the `Table` activity for that source change, the pipeline declaring no input table
  of its own so that its read source derives through its target enrichment
- **THEN** the resulting `Pipeline` activity carries the identifier of that source's `Table` activity
  in the same revision

### Requirement: Activity deduplication within a revision

When the same entity is affected more than once within one revision, the system SHALL retain exactly
one activity for it. `Create` and `Delete` SHALL take precedence over `Update`.

#### Scenario: Repeated update collapses

- **WHEN** the same entity is updated twice within one transaction
- **THEN** exactly one `Update` activity exists for it in that revision

#### Scenario: Create then update collapses to create

- **WHEN** an entity is created and further modified within the same transaction
- **THEN** only the `Create` activity is retained for that entity

#### Scenario: Distinct entities in one revision stay distinct

- **WHEN** one transaction changes a table definition and two of its columns
- **THEN** three activities are recorded — one `Table` and two `TableColumn` — sharing one revision

### Requirement: Activity feed listing

The system SHALL expose `POST /v1/activities` taking a request of
`{pageNumber, pageSize, sorts, filters}` and returning `{total, totalPages, data}`, where `total` is
the count of all matches and `totalPages` the number of pages at the requested page size.

- `pageNumber` SHALL be zero-based and default to `0`; `pageSize` SHALL default to `20` and be
  bounded, with an out-of-range value rejected as HTTP 400.
- `sorts` SHALL be an ordered list of `{column, direction}` where `direction` is `ASC` or `DESC`, the
  first entry primary and the rest tie-breakers. When `sorts` is empty the system SHALL order by
  timestamp descending, so that paging over an unsorted request is stable.
- `filters` SHALL be a flat list of `{column, operator, value}` combined conjunctively, with `value`
  always carried as a string. The operators SHALL be `eq`, `ne`, `co` (contains), `nc` (not
  contains), `lt`, `gt`, `le`, `ge`, and `in` (comma-separated set membership). A range SHALL be
  expressed as two filters on the same column.
- An operator SHALL be rejected on a column where it asks no meaningful question: `co`/`nc` apply only
  to text, and `lt`/`gt`/`le`/`ge` only to text and numbers. Ordering an enum or an identifier would
  compare how its values are spelled rather than anything about the resources, so it is refused rather
  than answered misleadingly.
- `ne` and `nc` SHALL match rows that have no value in that column. "Not equal to x" includes "has no
  value", which is what a reader means by it; the alternative silently hides those rows, and for a
  column like the parent activity identifier that would conceal every top-level activity.

Each returned activity SHALL carry its identifier, activity type, resource type, resource id,
revision, timestamp, initiating author, initiating author email, and its parent activity identifier
when it has one.

Filtering and sorting SHALL be restricted to an allow-listed set of columns. A column outside that
set SHALL be rejected with HTTP 400 and the error code `invalid_filter_column`. A value that cannot
be interpreted for its column — a non-numeric value for a numeric column, an absent value — SHALL be
rejected with HTTP 400 and the error code `invalid_filter_value`. Neither response SHALL echo an
underlying exception message.

A `co` or `nc` value SHALL be matched literally: wildcard characters in the value SHALL NOT act as
wildcards.

#### Scenario: Filter by resource

- **WHEN** the feed is requested filtering `resourceType` `eq` `Table` and `resourceId` `eq` a table
  name
- **THEN** only activities for that table definition are returned, and none for its columns

#### Scenario: Filter by activity type

- **WHEN** the feed is requested filtering `activityType` `eq` `Delete`
- **THEN** only delete activities are returned

#### Scenario: Filter by author email

- **WHEN** the feed is requested filtering `initiatedEmail` `eq` an email, or `co` a part of one
- **THEN** only activities whose initiating author carried that email are returned

#### Scenario: Time range as two filters

- **WHEN** the feed is requested with a `ge` and a `le` filter on the timestamp column
- **THEN** only activities within that window are returned

#### Scenario: Set membership

- **WHEN** the feed is requested filtering the parent activity identifier with `in` and a
  comma-separated list
- **THEN** activities whose parent is any of those identifiers are returned

#### Scenario: Default ordering is newest first

- **WHEN** the feed is requested with no `sorts`
- **THEN** results are ordered by timestamp descending

#### Scenario: Total and page count returned

- **WHEN** the feed is requested with a `pageSize` smaller than the number of matches
- **THEN** one page of results is returned together with the total match count and the total number
  of pages

#### Scenario: Unknown filter column rejected

- **WHEN** the feed is requested with a filter on a column outside the allow-list
- **THEN** the request is rejected with HTTP 400, the error code `invalid_filter_column`, and an
  `ErrorView` body

#### Scenario: Unparseable filter value rejected

- **WHEN** the feed is requested with a non-numeric value for a numeric column
- **THEN** the request is rejected with HTTP 400, the error code `invalid_filter_value`, and an
  `ErrorView` body

#### Scenario: Out-of-range numeric filter value rejected

- **WHEN** the feed is filtered on the revision with a number too large for a revision identifier
- **THEN** the request is rejected with HTTP 400 and the error code `invalid_filter_value`, rather
  than failing as a server or database error

#### Scenario: An operator that does not apply to its column is rejected

- **WHEN** the feed is requested ordering an activity type or an identifier with `lt`, `gt`, `le` or
  `ge`
- **THEN** the request is rejected with HTTP 400 and the error code `invalid_filter_value`

#### Scenario: Not-equal includes rows with no value

- **WHEN** the feed is filtered with `ne` on the parent activity identifier
- **THEN** activities that have no parent are returned, alongside those whose parent differs

#### Scenario: Wildcards in a contains value are literal

- **WHEN** a `co` filter value contains a wildcard character
- **THEN** it matches that character literally rather than acting as a wildcard

### Requirement: Single activity retrieval

The system SHALL expose `GET /v1/activities/{activity_id}` returning that one activity. An unknown
identifier SHALL be answered with HTTP 404 and the error code `activity_not_found`.

#### Scenario: Known activity returned

- **WHEN** a caller requests an activity by an identifier taken from the feed
- **THEN** that activity is returned

#### Scenario: Unknown activity

- **WHEN** a caller requests an activity by an unknown identifier
- **THEN** the system returns HTTP 404 with error code `activity_not_found`

### Requirement: Activities carry the import that produced them

Every activity of a revision written while a catalog import (`POST /v1/catalog/import`) applies a bundle SHALL carry an
`importId` equal to the `import_id` that import returns in its `ImportResult`. Every other activity SHALL carry no `importId`.
Presence of the field is what marks an activity as part of an import; its value is what correlates the activities of one
import.

The tag SHALL follow the revision, not the resource type: it covers every activity of such a revision — the `Table` create, the
schema's `Table` update and `TableColumn` creates, each `Pipeline` create, every compensation delete, and any dependent removal a
compensation delete records. It SHALL NOT replace or alter the parent links of "Child activities link to their parent": an
imported `TableColumn` activity still points at its own `Table` activity, and no activity is created to stand for the import
itself.

A revision committed by any other request, or by background work, SHALL NOT carry an `importId`, even while an import is
running at the same time. An import preview writes no revision and therefore tags nothing. Activities recorded before this
field existed SHALL carry no `importId`.

The feed SHALL return `importId` on each activity that has one, from both the listing and single-activity retrieval, and SHALL
accept `importId` as an allow-listed filter and sort column under the same rules as the parent activity identifier: `eq`, `ne`
and `in` apply, the ordering operators and `co`/`nc` are rejected with `invalid_filter_value`, a value that is not an
identifier is rejected with `invalid_filter_value`, and `ne` matches activities that carry no `importId`.

#### Scenario: A completed import is listed by its id

- **WHEN** an import of a bundle with one source table and one pipeline returns `outcome` `completed` and `import_id` `X`, and
  the feed is then requested filtering `importId` `eq` `X`
- **THEN** the result holds the `Table` create, the `Table` update and every `TableColumn` create of the schema, and the
  `Pipeline` create, each carrying `importId` `X`, and nothing else

#### Scenario: Compensation deletes carry the import id

- **WHEN** an import creates its first table and then fails on its second, and the first table is rolled back
- **THEN** the `Delete` activity of the rolled-back table carries the same `importId` as its `Create` activity

#### Scenario: Parent links are unchanged under an import

- **WHEN** an import defines a table's schema
- **THEN** each resulting `TableColumn` activity carries both the import's `importId` and, as its parent, the `Table` activity of
  the same revision

#### Scenario: A hand-made change carries no import id

- **WHEN** a table is created through `POST /v1/tables` while an import is running on another request
- **THEN** that table's activities carry no `importId`

#### Scenario: Activities outside any import are found with ne

- **WHEN** the feed is requested filtering `importId` `ne` an import's id
- **THEN** activities that carry no `importId` are returned, alongside those of other imports

#### Scenario: Ordering an import id is rejected

- **WHEN** the feed is requested filtering `importId` with `lt`
- **THEN** the request is rejected with HTTP 400 and the error code `invalid_filter_value`

### Requirement: Historical table snapshots

The system SHALL expose `GET /v1/tables/{name}/revision/{revision}` returning the table as it stood
at the end of the given revision, in the same response shape as the current-state read
(`GET /v1/tables/{name}`) plus the access member below. The snapshot SHALL include the columns, ordering key, and grain that
belonged to the table at that revision, and SHALL exclude a column that had been dropped by then. A system table's
snapshot is the one exception: it carries no columns, and its definition is the one last recorded at or before the
revision (below).

Every member of that response describes the table **as of the requested revision**, including the
caller's effective permissions, which are resolved from the access entries the table had then. A snapshot is a
management representation, like the current-state read (see [table-management](../table-management/spec.md)): it
SHALL show every column the table had at that revision, sensitive ones included, to every caller it is served to, and
no read-column policy, the revision's or the current one, and no column classification SHALL hide one. Its
`permissions` SHALL carry the seven flags of the live read, `get`, `read`, `write`, `modify`, `grant`,
`rows_restricted` and `columns_restricted` (see `table-access-control`, "Caller-effective privilege reporting"), and
no `sensitive` flag; a retired `sensitive` privilege key recorded in an entry of the revision SHALL set no flag. Its
`permissions.columns_restricted` is the exception that fails closed: it SHALL be `true` when either the read-column
policies the table had then or those it has now would exclude one of the revision's columns from the caller's
queries, matched by the name the column had at that revision. It reports a restriction and hides nothing. "Now"
means the life of the table that contains the revision: the live table while that life has not ended, otherwise its
state as recorded at the deletion that ended it, so a later table of the same name never judges it (see
`table-access-control`, "Hidden columns are absent from every query surface"). An
enrichment is the
one exception: its read-side access is its source's (see `table-access-control`), and the source's entries at that
revision are not part of the enrichment's history, so an enrichment snapshot's `read` SHALL be resolved from its
source's current state, its `columns_restricted` from its source's policies now (its source's life containing the
revision, resolved as above), its `rows_restricted` from the source's current
state or a policy the enrichment had at that revision, its `write` and `modify` from the grants the
enrichment had then, and its `get` from either: the source's current state, or the `modify` grants the enrichment had
then. For an enrichment whose source no longer exists, the source's entries SHALL be taken as empty, so only a global
privilege — or, for `get`, the enrichment's `modify` grants at that revision — sets a read-side flag. A snapshot
therefore answers "what could this caller have done then", not "what may they do now", and SHALL NOT be
used to decide whether an action is currently permitted — the live read answers that. Column policies are judged
both ways because a column restricted today would otherwise be reported unrestricted in every revision recorded
before the restriction, those recorded before column policies existed included; a column renamed since the revision
counts as excluded when the current list names only its new name. A `non_sensitive` selector SHALL be judged over the
revision's columns by the classification each had at that revision, and an entry recorded with `read` and no
`columns`, as entries were before selectors existed, SHALL be judged as the conversion reads it: `all` when the
revision records the retired `sensitive` key for the role, otherwise `non_sensitive`. The snapshot's
`permissions.columns_restricted` is judged over the revision's own columns; a system table's, which has none, is judged as below. A column's `sensitive` flag is
still resolved as of the revision.

The snapshot SHALL additionally carry the table's access entries as of the revision as `roles`, in the shape of the
`roles` member of `GET /v1/tables/{name}/access` — each role's `privileges`, `rows` and `columns` — to a caller holding
`TABLE_GRANT`, and in `none` security mode. That is exactly what reading them live requires, so a past grant is never
more visible than the present one. For every other caller the member SHALL be absent, not empty: an empty object would
assert that the table had no entries. When served, it is always present, an empty one being `{}`, including at a
revision recorded before row or column policies existed, where `rows` and `columns` read `null` (its columns are
not filtered, and its `permissions.columns_restricted` is still judged by the policies the table has now, as above).
Entries SHALL be returned as recorded at the revision, never in a form a later conversion gave the live entries: an
entry recorded with the retired `sensitive` privilege key carries it (see `table-access-control`, "Read policy
transition never silently widens legacy access"). The snapshot SHALL
NOT carry the access `generation`. The live read, the table list and every mutation response SHALL NOT carry `roles`,
so in `none` mode the snapshot is a superset of the live shape.

Because the member is read from the recorded state, an access revision recorded before it was served becomes readable
too. A write that changes no entry — a re-save of an identical entry — SHALL record no revision; revisions recorded
before this rule that changed nothing remain in the trail unchanged.

A request for a revision at which the table did not exist — before its creation or at or after its
deletion — SHALL be answered with HTTP 404 and the error code `revision_not_found`, as SHALL a
revision identifier that does not exist at all, including one beyond the newest revision. A revision
number is not evidence that a state existed at it.

A snapshot SHALL be returned only for a table whose **creation** is itself recorded in the trail. A
table that already existed when tracking began SHALL be answered with HTTP 404 at every revision, for
the same reason: its columns acquire history only as they are individually changed, so any state
reconstructed for it would omit every column nobody has touched since. Answering "no tracked state"
is correct where answering with a partial one would assert that the missing columns were absent.

A **system** table, one whose definition the revision records as `system`, is exempt from that rule.
It is created by a migration, and its definition update, schema definition, schema patch and
deletion are refused (see `table-management`). So its trail can hold only changes to its definition row, its access
entries above all, and never a change to one of its columns. Its snapshot SHALL be returned at every revision at or after
the first recorded state of its definition, with every member described above except `columns`, which SHALL be
absent, not empty. An empty list would assert that the table had no columns, while a list built from the current
schema would assert a past state the trail never recorded. Its `ordering_key`, partitioning, TTL and grain SHALL be
those last recorded at or before the revision. Its `roles` SHALL be served under the same bar as any table's. Its
`permissions.columns_restricted` SHALL be `true` exactly when a column policy, the revision's or the current one,
confines the caller, because no column list exists to judge it over; an explicit list and the `non_sensitive`
selector each count as confining, the `all` selector does not. A revision before the first recorded state of
its definition SHALL be answered with HTTP 404 and `revision_not_found`, like a revision before any table's creation.
A change a migration makes to a system table's definition is written outside the trail and records no revision. So no
snapshot shows it until the table's next recorded change, whose recorded state carries it, and a comparison across that
recorded change shows the migration's edit as part of it.

#### Scenario: Table snapshot at a past revision

- **WHEN** a table's description is changed and a caller requests the table's snapshot at the
  revision preceding that change
- **THEN** the previous description is returned in the same shape as the current-state table read

#### Scenario: Grant members are served to a TABLE_GRANT holder

- **WHEN** a caller holding `TABLE_GRANT` and `TABLE_GET` requests a table snapshot in `oidc` mode
- **THEN** the snapshot carries `roles` as it stood at that revision, present even when empty, and no `generation`

#### Scenario: Grant members are omitted without TABLE_GRANT

- **WHEN** a caller holding `TABLE_GET` but not `TABLE_GRANT` — such as the `READ_ONLY_ADMIN` bundle —
  requests the snapshot at an access change in `oidc` mode
- **THEN** the snapshot carries no `roles`, and its other members are those it would carry without this requirement

#### Scenario: Grant members are served in none mode

- **WHEN** any caller requests a table snapshot in `none` security mode
- **THEN** the snapshot carries `roles`

#### Scenario: The live read carries no grant members

- **WHEN** any caller, in either security mode, reads `GET /v1/tables/{name}` or lists tables
- **THEN** no `roles` member is present in the response

#### Scenario: A revision before column policies existed

- **WHEN** a caller holding `TABLE_GRANT` requests the snapshot at a revision recorded before column policies existed,
  at which role `X` held `read` and a row policy
- **THEN** `roles.X` carries `["read"]`, that `rows`, and `columns` `null`

#### Scenario: A revision before column policies existed is filtered by the current ones

- **GIVEN** a revision recorded before column policies existed, and a current entry for the caller's only role with
  `read` and `columns` `["k"]`, the caller holding `TABLE_GET`
- **WHEN** the caller requests the snapshot at that revision
- **THEN** it shows every column the table had at that revision and `permissions.columns_restricted = true`
- **AND WHEN** the current entry's `columns` becomes `{"selector": "all"}`
- **THEN** the same snapshot shows every column and `permissions.columns_restricted = false`

#### Scenario: A revision older than a column policy hides the column it now restricts

- **GIVEN** a revision at which the caller's only role had no column policy on the table, and a later change that gave
  it `columns` `["k"]`, the caller holding `TABLE_GET`
- **WHEN** the caller requests the snapshot at that revision
- **THEN** it shows every column the table had at that revision and `permissions.columns_restricted = true`, while a
  caller holding `TABLE_GRANT` reads `columns` `null` for that role in the snapshot's `roles`

#### Scenario: A column renamed since the revision is matched by its old name

- **GIVEN** a revision at which columns `k` and `project` existed, and a current entry for the caller's only role
  whose `columns` list `k` and `proj`, the name `project` was renamed to
- **WHEN** the caller requests the snapshot at that revision
- **THEN** column `project` is shown under that name, and `permissions.columns_restricted = true`, because the
  current list does not name `project`

#### Scenario: A snapshot hides columns by the policies of its revision

- **GIVEN** a revision at which the caller's only role had `columns` `["a"]` on the table, and a later change that
  replaced that list with `{"selector": "all"}`
- **WHEN** the caller requests the snapshot at that revision
- **THEN** it shows every column the table had at that revision and `permissions.columns_restricted = true`

#### Scenario: A snapshot shows sensitive columns to a get-only caller

- **GIVEN** a revision at which column `c` was classified `sensitive`, and a caller holding `TABLE_GET` globally and no
  `TABLE_READ`
- **WHEN** the caller requests the snapshot at that revision
- **THEN** `c` is listed with `sensitive: true`, and `permissions` carries `get` `true` and `read` `false`

#### Scenario: A snapshot reports the seven permission flags

- **WHEN** a caller holding `TABLE_GET` requests any table snapshot
- **THEN** its `permissions` carries exactly `get`, `read`, `write`, `modify`, `grant`, `rows_restricted` and
  `columns_restricted`, and no `sensitive` member

#### Scenario: A revision recorded before the conversion returns its entries as recorded

- **GIVEN** a revision recorded when role `X`'s entry carried `privileges` `["read", "sensitive"]` and `columns`
  `null`, the stored entry having since been converted
- **WHEN** a caller holding `TABLE_GRANT` and `TABLE_GET` requests the snapshot at that revision
- **THEN** `roles.X` carries `["read", "sensitive"]` and `columns` `null`, while `GET /v1/tables/{name}/access`
  carries `X`'s converted entry, and the snapshot's `permissions` carries no `sensitive` member

#### Scenario: Snapshot reflects the columns of that revision

- **WHEN** a column is dropped from a table and a caller requests the snapshot at the revision
  preceding the drop
- **THEN** the dropped column is present in the returned schema

#### Scenario: Snapshot excludes a column dropped earlier

- **WHEN** a caller requests a table snapshot at a revision after a column was dropped
- **THEN** the dropped column is absent from the returned schema

#### Scenario: Snapshot before the table existed

- **WHEN** a caller requests a table's snapshot at a revision earlier than its creation
- **THEN** the system returns HTTP 404 with error code `revision_not_found`

#### Scenario: Snapshot at a revision that never happened

- **WHEN** a caller requests a snapshot at a revision number beyond the newest revision
- **THEN** the system returns HTTP 404 with error code `revision_not_found`, rather than the table's
  current state

#### Scenario: Snapshot of a table older than the trail

- **WHEN** a caller requests a snapshot of a non-system table that existed before change tracking began, at a
  revision in which only its definition row was changed
- **THEN** the system returns HTTP 404 with error code `revision_not_found`, rather than a state whose
  column list is empty because those columns have no recorded history

#### Scenario: A system table's access change is readable at its revision

- **GIVEN** the system table `dial_usage_log`, on which a caller holding `TABLE_GRANT` `PUT`s an entry for role `Y`
  with `read`, recording revision `R0`, and then an entry for role `X` with `read` and a row policy, recording
  revision `R`
- **WHEN** that caller requests `GET /v1/tables/dial_usage_log/revision/R0` and
  `GET /v1/tables/dial_usage_log/revision/R`
- **THEN** both return HTTP 200 with `system` `true`, the snapshot at `R` carries `roles.X` with `["read"]` and that
  policy, and the one at `R0` carries `roles.Y` and no entry for `X`

#### Scenario: A system table's snapshot carries no columns

- **WHEN** any caller holding `TABLE_GET` on the table requests a system table's snapshot at a revision at or after the
  first recorded state of its definition
- **THEN** the response carries no `columns` member, and carries `ordering_key` as last recorded at or before that
  revision

#### Scenario: A system table's snapshot without TABLE_GRANT

- **WHEN** a caller holding `TABLE_GET` but not `TABLE_GRANT` requests a system table's snapshot at an access change
- **THEN** it returns HTTP 200 with neither `roles` nor `columns`

#### Scenario: Columns restricted on a system table's snapshot

- **GIVEN** a system table revision at which the caller's only role had `read` and `columns` `["event_id"]`
- **WHEN** the caller requests the snapshot at that revision
- **THEN** `permissions.columns_restricted` is `true`
- **AND WHEN** a caller confined by no column policy requests the same snapshot
- **THEN** `permissions.columns_restricted` is `false`

#### Scenario: Before a system table's first recorded state

- **WHEN** a caller requests a system table's snapshot at a revision that exists but precedes every recorded state of
  its definition
- **THEN** the system returns HTTP 404 with error code `revision_not_found`

#### Scenario: A migration's change to a system table appears at its next recorded change

- **GIVEN** a system table whose definition is recorded at revision `R` with `ordering_key` `["k"]`, after which a
  migration sets its `ordering_key` to `["m"]` and an access change then records revision `R2`
- **WHEN** a caller requests the snapshots at `R` and `R2`
- **THEN** the one at `R` still carries `ordering_key` `["k"]`, and the one at `R2` carries `["m"]`

#### Scenario: An enrichment snapshot reports its source's current read-side flags

- **GIVEN** an enrichment snapshot recorded when the enrichment's own `read` grant named the caller's role, and a source
  that does not grant that role now
- **WHEN** the caller, holding `TABLE_GET` globally, requests the snapshot
- **THEN** the snapshot's `permissions.read` is `false`, and its `permissions.write` reflects the enrichment's `write`
  grants at that revision

#### Scenario: A deleted table's revision is still filtered

- **GIVEN** a table whose revision `R` was recorded before column policies existed, which later gave the caller's only
  role `columns` `["k"]` and was then deleted
- **WHEN** the caller, holding `TABLE_GET` globally, requests the snapshot at `R`
- **THEN** it shows every column the table had at `R`, and `permissions.columns_restricted = true`, judged by the
  policies the table had when it was deleted

### Requirement: Point-in-time reads for pipeline and saved query

The system SHALL expose `GET /v1/pipelines/{name}/revision/{revision}` and
`GET /v1/saved-queries/{id}/revision/{revision}`, each returning that resource's own stored fields —
not a resolved view — as they stood at the end of the given revision.

Unlike the live reads of the same resources, these SHALL NOT resolve state belonging to another
entity as of that revision: an enrich pipeline's snapshot SHALL NOT resolve its derived grain key or
its read source's version column, since reconstructing those would require historical catalog state
this capability does not track. A resource whose own history reconstructs correctly but names another
entity SHALL still return successfully, carrying that other entity's identifier verbatim rather than
its resolved current or historical state.

**The transform is not in that category**: it is a member of the pipeline's own declaration, stored in
`spec`, which `pipeline_aud` mirrors, so a snapshot SHALL carry it. A **pre-fold** revision, recorded
before the transform was part of the declaration, SHALL be returned without a `transform` rather than
refused or synthesised (see "Audited resources").

A request for a revision at which the resource did not exist — before its creation, at or after its
deletion, or naming a revision that was never issued — SHALL be answered with HTTP 404 and the error
code `revision_not_found`, matching `GET /v1/tables/{name}/revision/{revision}`'s existing behavior.
A resource whose creation is not itself recorded in the trail SHALL be answered the same way.

#### Scenario: Pipeline snapshot returns the pipeline as it stood at that revision

- **WHEN** a pipeline's declaration is changed and a caller requests its snapshot at the revision
  preceding the change
- **THEN** the previous declaration is returned

#### Scenario: Enrich pipeline snapshot returns its own stored fields only

- **WHEN** an enrich pipeline is created, then updated, and a caller requests its snapshot at the
  revision preceding the update
- **THEN** its fields as they stood before the update are returned, including the `transform` it
  declared at that revision, and the derived grain key and resolved read source present on the live
  read are absent from the snapshot

#### Scenario: A pre-fold revision answers with no transform

- **WHEN** a caller requests the snapshot of a revision recorded before the transform was part of the
  pipeline's declaration
- **THEN** the response is returned successfully and carries no `transform`, rather than being refused
  or answered with a reconstructed transform

#### Scenario: Saved query snapshot returns the saved query as it stood at that revision

- **WHEN** a saved query's body is changed and a caller requests its snapshot at the revision
  preceding the change
- **THEN** the previous body is returned

#### Scenario: Snapshot of a resource whose creation predates the trail is not found

- **WHEN** a caller requests a pipeline or saved query snapshot at a revision, and that resource's own
  creation is not recorded in the trail
- **THEN** the system returns HTTP 404 with error code `revision_not_found`

### Requirement: Audit surface authorization and immutability

In `oidc` security mode the activity endpoints SHALL require `AUDIT_READ`. An unauthenticated caller
SHALL be answered `401`, and an authenticated caller without that privilege `403`, both as the standard
error contract.

`AUDIT_READ` replaces "a caller holding a mapped application role". The derivation that reasoning rested
on — gate the description exactly as the thing it describes — no longer yields a single bar, because
the resources the feed names are read under different privileges, a table under two independent ones and per table:
`TABLE_GET` for its definition and `TABLE_READ` for its rows. A feed entry names a
resource and an author and carries no column value, so it is its own disclosure and gets its own
privilege. The `READ_ONLY_ADMIN` bundle holds `AUDIT_READ`, so an unmodified `roles-mapping` keeps
exactly the reach it has today; the two analyst bundles deliberately do not.

The **table** snapshot endpoint SHALL require `TABLE_GET` on the named table, held globally or granted
on it, directly or through `TABLE_MODIFY` — which is exactly what the current-state read of that table requires, so a
past state is never more accessible than the present one. `TABLE_READ` SHALL NOT open it: a snapshot is a management
representation of the table's definition, and reading a table's rows confers no read of its definition, past or
present. Naming the privilege rather than deriving it is the point: the
derivation is withdrawn as a general rule (see **Resource-specific narrowing of the audit surface**)
because a resource's live read is no longer a single authority, and this endpoint is the one place it
still lands on one.

The system SHALL expose no endpoint that creates, edits, or deletes an audit record, revision, or
snapshot.

#### Scenario: Unauthenticated refused

- **WHEN** an unauthenticated caller requests the activity feed in `oidc` mode
- **THEN** the request is refused with HTTP 401 and an `ErrorView` body

#### Scenario: Read-only admin permitted

- **WHEN** an authenticated caller holding the `READ_ONLY_ADMIN` bundle, rather than every privilege,
  requests the activity feed in `oidc` mode
- **THEN** the feed is returned, because that bundle holds `AUDIT_READ`

#### Scenario: Authenticated caller with no application role refused

- **WHEN** an authenticated caller holding no `AUDIT_READ` requests the activity feed in `oidc` mode
- **THEN** the request is refused with HTTP 403 and an `ErrorView` body. A table privilege does not
  confer it: a caller holding `TABLE_READ` on every table is still refused the feed

#### Scenario: Snapshot matches the live read's authorization

- **WHEN** a caller who may read a table's current state requests that table's snapshot at a past
  revision
- **THEN** the snapshot is returned

#### Scenario: A reader without get is refused the snapshot

- **GIVEN** a table on which the caller's provider role's entry carries `privileges` `["read"]` and `columns`
  `{"selector": "all"}`, the caller holding no global privilege
- **WHEN** the caller requests that table's snapshot at a past revision
- **THEN** the request is refused exactly as `GET /v1/tables/{name}` refuses that caller

#### Scenario: A modify grant opens the snapshot

- **GIVEN** a table on which the caller's provider role's entry carries `privileges` `["modify"]`, the caller holding
  no global privilege
- **WHEN** the caller requests that table's snapshot at a past revision
- **THEN** the snapshot is returned

#### Scenario: No mutating audit endpoint exists

- **WHEN** a caller attempts to write to an activity record
- **THEN** no such route exists and the request is answered with the standard error contract

### Requirement: Resource-specific narrowing of the audit surface

The feed itself SHALL be gated once, at `AUDIT_READ`. Content narrowing within an
otherwise-successful response SHALL then be applied per resource type, for any resource whose own read
authorization is narrower than `AUDIT_READ`.

**The derivation this requirement declared normative is withdrawn, deliberately.** It said the audit
surface for a resource requires exactly what reading that resource's current state requires, so that a
future change to the live read would move this surface with it. That rule cannot survive per-table
authorization: a `Table` activity's live read now rests on one of two independent privileges *on a named table*, and a
`Pipeline`'s is `REGISTRY_READ` — so "exactly what the live read requires" is no longer one authority
the feed could be gated at, and a feed that pages in SQL cannot apply a per-row authorization predicate
unless the predicate is part of the query. `AUDIT_READ` is therefore the feed's own bar, and the
trade-off is stated rather than derived: a caller holding `AUDIT_READ` sees that a table it cannot read
changed, and sees the resource name and author with it. Adding the per-table visibility predicate to the
feed's SQL is named as out of scope for the change that introduced privileges, with the reason recorded
there.

`Pipeline` resource type activities SHALL appear in the activity feed for any caller holding
`AUDIT_READ`, SHALL be directly readable by activity id by that caller, and the pipeline snapshot
endpoint SHALL require `REGISTRY_READ` — matching its live read, which is the one place the old
derivation still lands on a single authority. No `Pipeline`-specific content narrowing SHALL be applied
to the feed.

A pipeline snapshot SHALL disclose no more than the live read does. It reconstructs a pipeline's own
stored fields from the audit trail, and the runtime-position fields are `@NotAudited` — excluded from
the trail precisely so a per-tick cursor write raises no revision — so a snapshot carries no scan
position at all. Widening it therefore adds no field beyond the declaration, and requires no
per-caller filtering; see the `pipeline-registry` capability's **A pipeline read carries no row
values** for why the live read needs none either.

A saved query's own reads are owner-scoped: a `common`-scope saved query is visible to any caller
holding `SAVED_QUERY_READ`, while a `personal`-scope saved query is visible only to its owner
(`SavedQueryRepository.findVisible`), with `common` readable by any caller holding `SAVED_QUERY_READ`.
The activity feed and the saved query snapshot endpoint SHALL
apply the same rule to `SavedQuery` resource type activities and snapshots: visible to any caller when
the saved query's current scope is `common`, and otherwise only to the caller recorded as the saved
query's owner. No privilege SHALL widen it, `SAVED_QUERY_PUBLISH` and the `FULL_ADMIN` bundle included:
a `personal` saved query is its owner's alone. This is content narrowing within an otherwise-successful
feed response, not a denial.

This visibility is resolved against the saved query's **current** stored state. A saved query that
has since been deleted has no current state to resolve ownership or scope from, so its historical
activity and snapshot SHALL be visible to no caller in `oidc` mode — including the caller who was its
owner before deletion, and whatever its scope was. This is a deliberate, stated narrowing:
reconstructing whom a deleted saved query was visible to at each point in its history is out of scope
for this capability.

#### Scenario: Read-only admin sees pipeline activities in the feed

- **WHEN** an authenticated caller holding the `READ_ONLY_ADMIN` bundle requests the activity feed with
  no resource-type filter, and a pipeline was recently created
- **THEN** the feed is returned successfully and that `Pipeline` activity appears in it

#### Scenario: Read-only admin may filter the feed to pipeline activities

- **WHEN** an authenticated caller holding the read-only catalog role requests the activity feed
  filtered to resource type `Pipeline`
- **THEN** the feed is returned with the matching pipeline activities, rather than empty or refused

#### Scenario: Full admin sees pipeline activities

- **WHEN** an authenticated caller holding the full administrative role requests the activity feed
  filtered to resource type `Pipeline`
- **THEN** the feed is returned, including that caller's own pipeline activities

#### Scenario: A single pipeline activity is directly readable by a read-only admin

- **WHEN** an authenticated caller holding the read-only catalog role requests a `Pipeline` activity
  by its activity id
- **THEN** the activity is returned with `resourceType` `Pipeline`, rather than the
  `activity_not_found` no-disclosure response

#### Scenario: Pipeline snapshot needs only an application role

- **WHEN** an authenticated caller holding the read-only catalog role, rather than the full
  administrative role, requests a pipeline snapshot at a past revision
- **THEN** the snapshot is returned

#### Scenario: A caller with no application role still cannot read a pipeline activity

- **WHEN** a caller holding no `AUDIT_READ` requests the activity feed or a `Pipeline` activity by id
  in `oidc` mode
- **THEN** the request is refused with HTTP 403 and an `ErrorView` body, unchanged by this widening

#### Scenario: A saved query owner sees their own personal saved query's activity

- **WHEN** the owner of a `personal`-scope saved query requests the activity feed filtered to that
  saved query's resource id
- **THEN** the feed returns that saved query's activity

#### Scenario: A non-owner does not see another caller's personal saved query activity

- **WHEN** an authenticated caller holding `AUDIT_READ`, who is not the owner of a `personal`-scope saved
  query, requests the activity feed filtered to that saved query's resource id — whatever else it holds,
  the full administrative role included
- **THEN** the feed is returned successfully with that saved query's activity absent from it

#### Scenario: Any role-holding caller sees a common saved query's activity

- **WHEN** an authenticated caller holding the read-only catalog role requests the activity feed
  filtered to a `common`-scope saved query's resource id
- **THEN** the feed returns that saved query's activity

#### Scenario: A deleted saved query's activity is visible to no one

- **WHEN** a saved query of either scope is deleted and any caller holding `AUDIT_READ` — its former owner
  or a holder of every privilege — requests the activity feed filtered to that saved query's resource id
- **THEN** the feed is returned successfully with that saved query's activity absent from it

### Requirement: Dashboard activities have no parent and no snapshot endpoint

A dashboard activity SHALL have resource type `Dashboard`, its resource id SHALL be the dashboard's
identifier, and it SHALL have no parent: a dashboard belongs to no other audited entity, and a widget is
part of its dashboard's state rather than an entity of its own, so a change to one widget SHALL be recorded
as an `Update` of the dashboard.

The preserved state SHALL NOT include `generation`. It is the dashboard's optimistic-locking token, not
authored state, and a past value is of no use to a client, since a replace must carry the current one.
It is also redundant: every mutation increments it by one and records a revision, so the trail's own
revision order already gives it.

A point-in-time read of a dashboard is not part of this capability's surface: the trail preserves the
state, but no snapshot endpoint for `Dashboard` is exposed.

#### Scenario: A dashboard activity has no parent

- **WHEN** a dashboard is created
- **THEN** its `Create` activity has the dashboard's identifier as resource id and no parent

#### Scenario: A refused replace records nothing

- **WHEN** a dashboard replace is refused with `409 dashboard_conflict`
- **THEN** no activity is recorded

#### Scenario: Reading a dashboard records nothing

- **WHEN** a caller lists dashboards or reads one by id
- **THEN** no activity is recorded

### Requirement: Dashboard activities are narrowed by dashboard visibility

`Dashboard` resource type activities SHALL be narrowed exactly as `SavedQuery` activities are, in the
activity feed and in single-activity retrieval: visible to any caller holding `AUDIT_READ` when the
dashboard's **current** visibility is `public`, and otherwise only to the caller recorded as the
dashboard's owner, whatever privileges another caller holds. A dashboard that has since been deleted SHALL
have its activities visible to no caller in `oidc` mode, including its former owner. This is
content narrowing within an otherwise-successful response, not a denial: a single `Dashboard` activity the
caller may not see SHALL be answered as an activity that does not exist.

The rule is the saved-query one because dashboards take their visibility and their privileges from the
saved-query model, and a `private` dashboard's name and author are as personal as a `personal` saved
query's.

#### Scenario: An owner sees their private dashboard's activity

- **WHEN** the owner of a `private` dashboard, holding `AUDIT_READ`, requests the activity feed filtered
  to that dashboard's resource id
- **THEN** the feed returns that dashboard's activity

#### Scenario: A non-owner does not see another caller's private dashboard activity

- **WHEN** a caller holding `AUDIT_READ`, who is not the owner of a `private` dashboard, requests the
  activity feed filtered to that dashboard's resource id — whatever else it holds, the full
  administrative role included
- **THEN** the feed is returned successfully with that dashboard's activity absent from it

#### Scenario: A public dashboard's activity is visible to any audit reader

- **WHEN** a caller holding `AUDIT_READ` requests the activity feed filtered to a `public` dashboard's
  resource id
- **THEN** the feed returns that dashboard's activity

#### Scenario: A deleted dashboard's activity is visible to no one

- **WHEN** a dashboard of either visibility is deleted and any caller holding `AUDIT_READ` — its former
  owner or a holder of every privilege — requests the activity feed filtered to its resource id
- **THEN** the feed is returned successfully with that activity absent from it

### Requirement: Instance setting activities

The system SHALL track every write of an instance setting (see `instance-settings`) as an audited resource
of type `Setting`, whose resource id is the setting name. The first successful write of a setting SHALL
record a `Create`, and each later successful write an `Update`, attributed to the writing identity like any
other activity. A `Setting` activity SHALL have no parent: a setting belongs to no other audited entity.

The preserved state SHALL be the setting's stored body together with its `updated_at` and `updated_by`. A
refused write (`403`, `400` or `422`) and a read SHALL record nothing. A write whose body equals the stored
value SHALL still record an `Update`, because it refreshes `updated_at` and `updated_by`, which are part of
the preserved state.

`Setting` activities SHALL appear in the feed, and be readable by activity id, for any caller holding
`AUDIT_READ`, with no `Setting`-specific content narrowing: the setting's own read is the single global
privilege `SETTINGS_READ`, and the trail discloses no more than the stored setting itself does. A
point-in-time read of a setting is not part of this capability's surface: the trail preserves the state, but
no snapshot endpoint for `Setting` is exposed.

#### Scenario: The first write is a create

- **WHEN** `PUT /v1/settings/sessions-source` succeeds on an instance where the setting was never stored
- **THEN** a `Create` activity is recorded with resource type `Setting`, resource id `sessions-source`, no
  parent, and the writing identity as its author

#### Scenario: A replace is an update

- **WHEN** a later `PUT /v1/settings/sessions-source` succeeds
- **THEN** an `Update` activity is recorded for resource type `Setting` and resource id `sessions-source`

#### Scenario: A refused write records nothing

- **WHEN** `PUT /v1/settings/sessions-source` is refused with `422 validation_error`
- **THEN** no activity is recorded

#### Scenario: Filtering the feed by the setting resource type

- **WHEN** a caller holding `AUDIT_READ` requests the feed filtering `resourceType` `eq` `Setting`
- **THEN** only setting activities are returned

### Requirement: The enrichment access clean-up records no revision

It SHALL be stated as a known limitation, in addition to those under "Audited resources", that the catalog migration
that removes the `get`, `read` and `sensitive` grants and the row policies stored on enrichments (see
`table-access-control`, "An enrichment's read-side access is its source's") records **no revision**. It rewrites the
rows in raw SQL, outside
the persistence context, so an enrichment's latest revision snapshot keeps showing the removed grants and policies until
the next change that rewrites its table definition (its description or access entries, not a column-only
schema change) records a new one. The history of earlier revisions SHALL be left as it was,
because it records what was stored then. A snapshot carrying such grants does not describe access that was in force
after the upgrade: from then on an enrichment's read-side access is its source's whatever its stored entries say. The
next such change of an enrichment, whatever it is for, records the emptied grants, so its diff against the previous
revision shows them removed under that change's author.

#### Scenario: The snapshot lags the clean-up

- **GIVEN** an enrichment whose stored `read` grant named role `R` before the upgrade
- **WHEN** a caller holding `TABLE_GRANT`, and `TABLE_GET` on the enrichment, reads the enrichment's latest revision snapshot after the upgrade, before any
  later change of the table
- **THEN** the snapshot's `roles.R` still carries `read`, while `GET /v1/tables/{name}/access` shows no `read` for `R`
- **AND WHEN** the enrichment's description is then updated
- **THEN** the new revision's snapshot carries no `get`, `read`, `sensitive` or `rows` in any entry

