## RENAMED Requirements

- FROM: `### Requirement: An enrichment's clearance is not compared with the tables its pipeline reads`
- TO: `### Requirement: An enrichment's column access is not compared with the tables its pipeline reads`

## MODIFIED Requirements

### Requirement: Catalog-configured scan cursor columns

The scan's total-order columns SHALL be resolved from the catalog rather than hardcoded per source.
Each `table_definition` SHALL carry an optional `version_column` and `identity_column`; together they
define the source's unique total order `(version_column, identity_column)` used for keyset paging,
the safety-lag predicate, and the cursor tuple. `dial_usage_log` SHALL be configured with
`(_ingested_at, event_id)`, preserving the originally shipped behaviour exactly, and `rate_analytics`
SHALL be configured with its own `(_ingested_at, event_id)` so ratings are scannable on the same
terms. A source's `identity_column` SHALL also be registered as a column of that source: an
enrichment keyed on it resolves the key's type from the source's catalog columns when its schema is
materialized, so an unregistered identity column would leave every enrichment on that source
unbuildable. A scan of a source
with either column unconfigured SHALL be rejected with HTTP 400 `bad_request` — the same status and
code the hardcoded branch produced — and a message naming the missing scan-metadata configuration
rather than a phase limitation.

The two columns SHALL be **caller-declared** on the table-management API: a source MAY declare both at
`POST /v1/tables/{name}/schema` (see [table-management](../table-management/spec.md)), alongside the
migration-seeded values the built-in sources carry — which is what makes a source created through the API
scannable with no migration. Declaring them SHALL remain optional: a source whose rows have no single
identifying column (a rollup keyed on several columns, whose identity is its whole `ordering_key`) has no
truthful `identity_column` to name, and the scan's rejection above is the correct answer for it. A declared
pair that does not hold is worse than none, because a repeated cursor tuple makes the keyset seek skip rows
silently instead of failing.

The table API SHALL verify that a declared pair is **shaped** for this scan — each name a non-nullable,
non-`sensitive` column of that table, and the `version_column` a `timestamp` (or, on an `upsert_by_key`
table, the engine version `_updated_at`) — because those are exactly the properties the SQL above requires:
a non-temporal version cannot be read as a millisecond timestamp, a `NULL` in either half fails every
cursor comparison, and a sensitive cursor column bars every caller whose effective read-column policy excludes it —
every `non_sensitive` reader of the source — from operating the pipeline.

Those properties SHALL hold for the **life** of the table, not only at declaration: `PATCH .../schema`
SHALL NOT be able to leave a declared pair unusable by the scan. Accordingly it rejects a `drop` of either
column, and rejects an `update` marking either column `sensitive` — the one column attribute the scan
depends on that a metadata patch could otherwise flip after materialization. A **rename** of either column
SHALL be permitted and SHALL repoint the stored name in the same transaction: renaming preserves the
column's type, nullability and sensitivity, so no verified property can change under it, and a scan cursor
carries the tuple's *values* plus the source entity rather than the column names, so no cursor in flight is
invalidated. A rename of the `version_column` SHALL bump the `generation` of every pipeline reading that source
(see [enrichment-registry](../enrichment-registry/spec.md)), because a scan page carries that column under
its own name.

The exactly-once guarantee additionally depends on `version_column` being assigned at ingest, monotonic,
and never backdated, and on `identity_column` being unique per row — physical properties of ingest that no
layer can verify, an operator migration no better than a caller's schema request. Those therefore remain
the **declaring caller's promise**, and the table API SHALL NOT be read as validating them.

#### Scenario: A caller-declared source scans on its own order

- **WHEN** a caller declares `identity_column` and `version_column` for a source at
  `POST /v1/tables/{name}/schema`, and a pipeline over that source is scanned
- **THEN** the scan pages the source on that `(version, identity)` tuple, with no migration in between,
  exactly as it does for a migration-seeded source

#### Scenario: A pair the scan could not page by never reaches the scan

- **WHEN** a caller declares a `version_column` that is not a `timestamp`, or a nullable or `sensitive`
  member, at `POST /v1/tables/{name}/schema`
- **THEN** the schema request is rejected with HTTP 422 (see
  [table-management](../table-management/spec.md)), so the scan never renders SQL that ClickHouse would
  refuse, and never silently omits rows whose cursor value is `NULL`

#### Scenario: A materialized source's pair cannot be made unusable

- **WHEN** `PATCH /v1/tables/{name}/schema` attempts to `drop` a scan-metadata column, or to `update` one
  with `sensitive: true`
- **THEN** the request is rejected with HTTP 422 and the scan of a pipeline over that source keeps working for
  every caller it worked for before

#### Scenario: A renamed cursor column keeps paging, cursors included

- **WHEN** a source renames the column named by its `version_column` or `identity_column` through
  `PATCH /v1/tables/{name}/schema`, and a pipeline over that source is then scanned with a cursor issued
  before the rename
- **THEN** the scan pages on the renamed column and resumes at exactly the position the cursor encodes,
  neither skipping nor repeating a row

#### Scenario: A configured source scans using its catalog-declared order

- **WHEN** `POST /v1/pipelines/{name}/scan` is called for a pipeline whose source declares `version_column` and
  `identity_column`
- **THEN** the scan orders, seeks, safety-lags, and builds its cursor on that `(version, identity)`
  tuple, and `dial_usage_log` behaves exactly as it did before the columns were catalog-driven

#### Scenario: An unconfigured source is rejected with a catalog-driven message

- **WHEN** `POST /v1/pipelines/{name}/scan` is called for a pipeline whose source has no `version_column` or no
  `identity_column` configured
- **THEN** the request is rejected with HTTP 400 `bad_request` and a message identifying the missing
  scan-metadata configuration for that source

### Requirement: Scan projection and version isolation

The scan query SHALL read the base source, joined to **each `ACTIVE` enrichment whose columns the scan's
own clauses reference and to no other** — an enrichment nothing references SHALL contribute no join, so a
declaration naming none renders the statement it rendered before enrichment references were admitted. Each join
SHALL be a single-key `LEFT JOIN` on the shared grain key, which cannot inflate the source's row count,
and SHALL be **keyed on the scan's own cursor predicates** (the safety lag, the `[from, to)` window, the
seek past the cursor and, when present, the freshness clamp — all on source columns), plus the pipeline's
filter when it names source columns only: the enrichment side is a derived table restricted to the
grain keys those predicates select, so a scan tick reads the enrichment rows of its page rather than
hashing the whole enrichment table. The scan SHALL push projection down to `{fields referenced by the pipeline's filter and input bindings} ∪
{grain id} ∪ {cursor columns}`. The scan SHALL read with `final=1` so only the latest version per source
identity is returned, independent of the projected columns.

An enrichment field SHALL be projected under its **qualified flat name** (`<enrichment>.<column>`), which
is the name the pipeline declared it under, so a caller reads it back by the name it wrote.

For a pipeline whose `trigger.kind` is `group`, the projection SHALL additionally include the pipeline's
`trigger.group_by` value, so one scan page tells the caller which groups changed. When `trigger.group_by` names an
enrichment column the value SHALL appear **twice**: under that qualified flat name, and again under the
**target enrichment's plain grain key**. Both are required, by different consumers:

- The **qualified** name is the spelling `trigger.group_by` carries on the wire, and a consumer addresses the key
  column by the name the pipeline declares. The Enrichment Runner reads it as `row.get(pipeline.triggerGroupBy())`, and a
  row where that lookup misses is skipped with nothing raised — so omitting this name makes the pipeline scan
  its page, advance its cursor, and mark no group at all, indistinguishable from an idle source.
- The **plain grain key** is what the target enrichment is physically keyed on, and the spelling the key
  round-trips as through the dirty mark, the assembly request and the write-back.

The plain grain key SHALL be an alias over the joined field rather than a projected column of its own: the
read source does not declare it, so naming it would render a column the `FROM` clause does not carry. The
activity timestamp needed to evaluate an idle window requires no addition: the scan already projects the
source's version and identity columns under their own names.

For a pipeline whose `trigger.kind` is `group`, the projection SHALL **exclude the pipeline's bound
input-binding columns**. A group pipeline's page is consumed by a dirty-mark, which needs to know *which
groups changed* and not what they contain; the bound columns exist to render one prompt per group, and
are read by `POST /v1/pipelines/{name}/group-rows`, where the row and byte caps that make reading a body safe
are applied. Projecting them on the scan would put an unbounded volume — a group pipeline may bind
request/response bodies — on the one pipeline-scoped read that has **no byte cap**, and would charge every
page for data the caller discards. This is the same principle the readiness verdict already follows
below: the page carries what the caller must act on, not the evidence behind it. For every other
`trigger.kind` the bound columns SHALL be projected, because a row-grain pipeline's scanned row *is* its
unit of work and its chunk payload is mapped from exactly those columns.

The **sensitive-column re-check SHALL continue to cover a group pipeline's bound input-binding columns**
even though they are no longer projected, and SHALL cover an enrichment column exactly as a source
column. The check governs what a pipeline reads or derives from, not what a response happens to return, and a
pipeline binding a column still reads it — at the assembly endpoint rather than at the scan.
Narrowing the projection SHALL NOT become a way for a caller whose effective read-column policy excludes a bound
column to dirty-mark a pipeline whose groups it would then be refused.

For a group pipeline declaring `trigger.ready_when.signal`, each returned row SHALL additionally carry `__signal`:
the **computed boolean verdict** of that predicate for that row. The predicate SHALL be evaluated
**inside the scan query**, translated from the same parsed form the pipeline's registration validated, and the
raw columns it references SHALL NOT be projected on its behalf — the page carries the verdict, not the
evidence. The verdict exists so a caller can honour `signal` without holding a second implementation of
ADAS's bounded predicate grammar, which would be free to diverge and would then mark the wrong groups
ready rather than failing; it also keeps values the caller has no other use for inside ClickHouse. A
group pipeline declaring no `signal`, and every row-grain pipeline, SHALL carry no `__signal` column at all.

`__signal` SHALL be a JSON boolean on the wire. Because a predicate is answered as an integer — and as a
nullable one when it touches a nullable column — the scan SHALL normalize it, and an unknown (null)
verdict SHALL be reported as `false`: a signal is a positive assertion that a group is complete, so
unknown fails closed and the group is left to its other readiness conditions.

The **sensitive-column re-check SHALL cover the columns a governed predicate derives from**, not only the
columns the response returns: a caller whose effective read-column policy excludes a column SHALL be refused a
scan whose `trigger.ready_when.signal` reads it, exactly as when a binding projects it. Evaluating the predicate
server-side SHALL NOT become a way around that refusal.

Every other aspect of the scan — the keyset predicate, the opaque cursor, the safety-lag, `final=1`,
ordering, and the sensitive-column re-check — SHALL be unchanged for a group pipeline; the dirty-mark read is
the same endpoint with a **differently scoped** projection, not a second endpoint. Its cost is therefore
proportional to **new rows**, not to the number of groups, and not to the size of their bodies.

#### Scenario: Scan omits the enrichments nothing references

- **WHEN** the scanned source has one or more enrichments and the pipeline references no column of any of
  them
- **THEN** the statement emits no join, and the returned rows contain only source/projected columns —
  no auto-joined enrichment columns

#### Scenario: Scan carries an enrichment column the pipeline references

- **WHEN** a pipeline's `filter` or an input binding references a column of an `ACTIVE` enrichment of the
  scanned source
- **THEN** the statement emits a `LEFT JOIN` for that enrichment on the shared grain key, and the value
  is returned under its qualified flat name

#### Scenario: Projection is limited to referenced columns

- **WHEN** a pipeline references only a subset of the source's columns
- **THEN** the scan projects only those columns plus the grain and cursor columns

#### Scenario: A group pipeline's scan projects the group key and the readiness verdict

- **WHEN** `POST /v1/pipelines/{name}/scan` is called for a pipeline whose `trigger.kind` is `group` and whose
  `trigger.ready_when` declares a `signal`
- **THEN** each returned row additionally carries the pipeline's `trigger.group_by` value, the source's version column
  as an activity timestamp, and `__signal` as a boolean — `true` for a row satisfying the predicate and
  `false` for one that does not

#### Scenario: An enrichment-sourced group key is projected under both names

- **WHEN** `POST /v1/pipelines/{name}/scan` is called for a group pipeline whose `trigger.group_by` is
  `"usage_client_identity.client_session_id"` and whose target enrichment is keyed on
  `client_session_id`
- **THEN** each returned row carries the value under `"usage_client_identity.client_session_id"` — the
  name the pipeline declared, which is how a consumer addresses the key column — and under
  `client_session_id`, the spelling that addresses the group in the dirty mark, the assembly request and
  the write-back

#### Scenario: A group pipeline's scan omits its bound input columns

- **WHEN** `POST /v1/pipelines/{name}/scan` is called for a pipeline whose `trigger.kind` is `group` and which
  binds one or more source columns as transform inputs
- **THEN** those columns are absent from the returned rows, while the `trigger.group_by` value, the cursor
  columns, and any column the pipeline's `filter` references are present

#### Scenario: A row-grain pipeline's scan still projects its bound input columns

- **WHEN** the same bindings are declared on a pipeline whose `trigger.kind` is `schedule`
- **THEN** the bound columns are projected, because the scanned row is the unit of work

#### Scenario: A non-entitled caller cannot scan a group pipeline that binds a sensitive column

- **WHEN** a caller whose effective read-column policy on the read source is `non_sensitive` scans a group pipeline
  that binds a `sensitive` source column which nothing else references
- **THEN** the request is rejected with HTTP 403 `column_not_entitled`, even though that column
  is no longer part of the group pipeline's projection

#### Scenario: A non-entitled caller cannot scan a pipeline that reads a sensitive enrichment column

- **WHEN** a caller whose effective read-column policy on the read source is `non_sensitive` scans a pipeline
  referencing a `sensitive` column of an `ACTIVE` enrichment of its read source
- **THEN** the request is rejected with HTTP 403 `column_not_entitled`

#### Scenario: The signal's raw columns are not projected

- **WHEN** the same pipeline is scanned and its `trigger.ready_when.signal` references a column that no input binding
  and no filter reads
- **THEN** that column is absent from the returned rows and only the `__signal` verdict is returned

#### Scenario: A group pipeline without a signal carries no verdict

- **WHEN** a group pipeline whose `trigger.ready_when` declares only `idle` and/or `max_staleness` is scanned
- **THEN** the returned rows carry no `__signal` column

#### Scenario: A non-entitled caller cannot scan a pipeline whose signal reads a sensitive column

- **WHEN** a caller whose effective read-column policy on the read source is `non_sensitive` scans a group pipeline
  whose `trigger.ready_when.signal` references a `sensitive` source column that nothing else projects
- **THEN** the request is rejected with HTTP 403 `column_not_entitled` — computing the verdict
  server-side does not make the read permissible

#### Scenario: A group pipeline's scan keeps row-scan semantics

- **WHEN** a group pipeline is scanned across pages
- **THEN** paging, cursor advance, safety-lag, `final=1`, and the sensitive-column re-check behave
  exactly as for a row-grain pipeline

### Requirement: Sensitive-column re-check on scan

Independently of the target-enrichment access grant, the scan SHALL re-apply the sensitive-column
declaration (see [enrichment-registry](../enrichment-registry/spec.md)) against the **scanning caller's**
identity: if the scan's projection includes a column of the pipeline's **read source**, or of one of its active
enrichments, that the caller's effective read-column policy on the table that owns it excludes (see
[table-access-control](../table-access-control/spec.md), "Column visibility by caller role"), and
`security.mode` is not `none`, the
scan SHALL be rejected with HTTP 403 `column_not_entitled`, naming the column. This holds even though the stored
declaration was registered by an entitled author, so a runner without that entitlement cannot read
the column,
and it holds whether the read source is the target enrichment's `source_table` or a declared one. A `sensitive`
column a `non_sensitive` selector excludes and a column an explicit list omits are judged by this one check, under
this one code; there is no separate sensitivity clearance and no separate code for a `sensitive` column.

The projection judged SHALL include every column the scan's page returns (see
[table-access-control](../table-access-control/spec.md), "Pipeline paths refuse a hidden column"): besides
the bound columns, the read source's `identity_column` and `version_column`, the target's grain key, a group
pipeline's group key and, for a row-trigger pipeline whose target is aligned with the source it reads, the source's
partition column, whose value every row returns as `__partition_v`. A source may declare its `partition_by` column
`sensitive`, so a `non_sensitive` reader of such a source is refused `column_not_entitled` when it scans
for a target aligned with it, even when no binding projects that column.

The refusal SHALL carry that code **however the excluded column is reached** — projected directly via a
bound column, or referenced by the pipeline's `filter` or `trigger.ready_when.signal`. A non-entitled caller
cannot even parse the stored predicate, because the SQL front end validates against a schema from which
the columns its effective read-column policy excludes are hidden for that caller; such a parse failure SHALL be
re-attributed to `column_not_entitled` rather than reported as a malformed declaration (422), which would both mislead
and misstate whose problem it is.

Because the parse failure does not say which column caused it, it SHALL be re-attributed to `column_not_entitled`
whenever the read source or one of its active enrichments has a column hidden from the caller by its effective
read-column policy (see
[table-access-control](../table-access-control/spec.md), "Column visibility by caller role" and "Pipeline paths
refuse a hidden column"), independent of the order those tables are visited in. Only a caller from whom no
column of those tables is hidden SHALL have its parse failure reported unchanged, so a genuinely broken declaration
still reports accurately to the caller who can fix it.

#### Scenario: Non-entitled runner scanning a sensitive-referencing pipeline is rejected

- **WHEN** a caller whose effective read-column policy on the read source is `non_sensitive` calls
  `POST /v1/pipelines/{name}/scan` for a pipeline whose projection includes a `sensitive`-flagged column of the
  pipeline's read source
- **THEN** the request is rejected with HTTP 403 and error code `column_not_entitled`

#### Scenario: The refusal holds for a sensitive column referenced only by the pipeline's filter

- **WHEN** the same caller scans a pipeline whose `filter` (or `trigger.ready_when.signal`) references a
  `sensitive` column of the read source that no binding projects
- **THEN** the request is rejected with HTTP 403 and error code `column_not_entitled`, not with
  a validation error

#### Scenario: A sensitive partition column of an aligned target's source is judged

- **GIVEN** a source whose `partition_by` column `event_day` is `sensitive`, and a row-grain pipeline reading it whose
  target is aligned with it and whose bindings, `filter` and grain key name no sensitive column
- **WHEN** a caller whose only role reading the source carries `read` and `columns` `{"selector": "non_sensitive"}`
  calls `POST /v1/pipelines/{name}/scan`
- **THEN** the request is rejected with HTTP 403 and error code `column_not_entitled`, and no row is read
- **AND WHEN** a caller whose only role reading the source carries `read` and `columns` `{"selector": "all"}` calls
  the same scan
- **THEN** the scan proceeds and every row carries `__partition_v`

#### Scenario: FULL_ADMIN runner scanning a sensitive-referencing pipeline is allowed

- **WHEN** a caller whose effective read-column policy on the read source admits the column — the `all` selector, or
  an explicit list naming it — (or any caller in `none` mode) calls the same scan
- **THEN** the sensitive column is projected and the scan proceeds normally

#### Scenario: A column-restricted runner's parse failure is re-attributed

- **GIVEN** a runner holding `TABLE_READ` on the read source, from which its effective read-column policy hides
  column `c`
- **WHEN** it scans a pipeline whose `filter` references `c`, and then a pipeline whose `filter` references a column
  the source no longer has
- **THEN** both scans are rejected with HTTP 403 and error code `column_not_entitled`, not with a validation error
- **AND WHEN** a runner from which no column of the source or its enrichments is hidden scans the second pipeline
- **THEN** the parse failure is reported unchanged

### Requirement: Declarable group member selection

A `group` pipeline SHALL be able to declare **which** of a group's members bear on its label, through an
optional `trigger.member_select` object carrying an optional `prefer_sql`, an optional `order_by`, and a `limit`.
Without it the endpoint's existing policy applies unchanged: the newest members by the source's total
order, bounded by the configured caps.

The three fields SHALL compose as one selection policy, evaluated over the group's members after the
membership `filter` and the safety lag:

- `prefer_sql` — a boolean predicate over the read source's **entity fields**, validated by the same
  closed grammar and field resolution as `filter`. Members satisfying it are the **candidate set**.
  When **no** member satisfies it, the candidate set SHALL fall back to **all** members of the group, so a
  declaration declaring a preference still produces a label for a group that cannot satisfy it.
- `order_by` — an ordered list of `{column, direction}` over the read source's **entity fields**, applied
  to the candidate set. It SHALL be followed by the source's total order descending as a deterministic
  tiebreak, so selection is stable across re-assembly of an unchanged group.
- `limit` — the number of candidates retained, at least 1 and at most the configured group-fetch maximum
  row count.

`trigger.member_select` SHALL be valid only for a pipeline whose `trigger.kind` is `group`; declaring it on any other
trigger kind SHALL be rejected with HTTP 422 `pipeline_validation_failed`. **This one SHALL be refused
on every write, armed or not**, unlike the checks below: a `member_select` beside a `schedule` trigger
is a contradiction inside the declaration the author just sent, legible with nothing else resolved and
meaning nothing at any later stage, and the storage guard that refuses the pair is kept unconditional —
so a service-layer refusal is what turns it into a `pipeline_validation_failed` naming the field rather
than a database-integrity failure reported as something else. A `member_select` on a declaration that
does **not name a trigger kind yet** is not that contradiction and SHALL be storable.

The remaining checks are part of the declaration gate and SHALL run **where the gate runs** — on a
write that arms the pipeline and on `POST /v1/pipelines/{name}/preview` of a disabled one — rather
than at registration, and SHALL NOT be re-asked at the group-assembly endpoint, which runs no part of
this gate (see "The governed data plane refuses an absent declaration, and materialize re-checks two
rules"): a `prefer_sql`
that fails the grammar, either field naming a field reachable on neither the read source nor its
`ACTIVE` enrichments, or a `limit` outside its range SHALL each be rejected with HTTP 422 `pipeline_validation_failed`. An
`order_by` direction SHALL be `asc` or `desc`; any other value is rejected as a malformed request body
(HTTP 400) **on every write including a draft save**, as every other enum-valued field of the API is —
that refusal is request binding, not the gate, and deferring it would mean storing bytes no member of
the model can hold. A `trigger.member_select` referencing a `sensitive`
column — of the read source or of one of its `ACTIVE` enrichments — SHALL be treated exactly as
`filter` is: group assembly by a caller whose effective read-column policy excludes that column — every
`non_sensitive` reader of the source — SHALL be rejected with HTTP 403 `column_not_entitled`, and the check runs
against the calling identity on every call. A `trigger.member_select` referencing any other column the caller's
effective read-column policy excludes is refused the same way. On the authoring surfaces, which require
`REGISTRY_ADMIN`, the in-gate half of that check refuses an author the same way when it arms or previews the
declaration (see [enrichment-registry](../enrichment-registry/spec.md), "Static governance gate on arming and
execution").

Selection is a statement about **which members qualify** and SHALL NOT change the order members are
returned in: the response ordering remains the source's total order, ascending.

#### Scenario: A preference narrows the candidate set

- **WHEN** a group pipeline declaring `trigger.member_select.prefer_sql` assembles a group in which some members
  satisfy that predicate
- **THEN** only members satisfying it are candidates, and the members that do not are excluded from the
  response

#### Scenario: A preference no member satisfies falls back to the whole group

- **WHEN** the same pipeline assembles a group in which **no** member satisfies `prefer_sql`
- **THEN** all members of the group become candidates and a label is still produced, rather than the group
  returning empty

#### Scenario: Candidates are ordered by the declared ordering

- **WHEN** a group pipeline declares `trigger.member_select.order_by` over a source column and its candidate set is
  larger than `limit`
- **THEN** the retained members are those ranking first by that ordering, with the source's total order
  descending breaking ties, and re-assembling the same unchanged group retains the same members

#### Scenario: A selection policy over an enrichment column is accepted

- **WHEN** a group pipeline declares a `trigger.member_select.prefer_sql` or `order_by` naming a column of an
  `ACTIVE` enrichment of its read source
- **THEN** the pipeline is accepted, and the selection phase emits the grain join for that enrichment so the
  predicate and the ordering resolve

#### Scenario: A ranked selection is still returned in the source's total order

- **WHEN** a pipeline's `order_by` ranks an older member above a newer one and both are retained
- **THEN** the response returns them ascending in the source's total order, not in the order the ranking put
  them in

#### Scenario: A limit smaller than the group retains exactly that many members

- **WHEN** a group has more candidates than `trigger.member_select.limit`
- **THEN** exactly `limit` members are returned

#### Scenario: Member selection is rejected on a non-group pipeline

- **WHEN** a pipeline whose `trigger.kind` is not `group` is created or updated with `trigger.member_select`,
  whether or not the write leaves it enabled
- **THEN** the request is rejected with HTTP 422 and error code `pipeline_validation_failed`, and
  nothing is stored

#### Scenario: A member selection on a declaration with no trigger kind yet is stored

- **WHEN** a disabled pipeline is patched with a `trigger.member_select` and no `trigger.kind`
- **THEN** the write is accepted, because the contradiction above is not present and the author has
  not yet said what the trigger is

#### Scenario: An invalid member selection is rejected when the pipeline arms

- **WHEN** a write arms a group pipeline, or a disabled one is previewed, whose `trigger.member_select` has a
  `prefer_sql` that fails the closed grammar, a
  `prefer_sql` or `order_by` naming a field reachable on neither the read source nor its `ACTIVE`
  enrichments, or a `limit` below 1 or above the configured maximum row count
- **THEN** the request is rejected with HTTP 422 and error code `pipeline_validation_failed`

#### Scenario: The same invalid selection is storable while the pipeline stays disabled

- **WHEN** that declaration is saved on a pipeline that stays disabled
- **THEN** the write is accepted, no schedule or sync feed picks the pipeline up, and the refusal
  arrives the moment the author arms or previews it rather than at the save

#### Scenario: A malformed order_by direction is rejected on any write

- **WHEN** a `trigger.member_select.order_by` entry declares a `direction` outside `{asc, desc}`, on a
  draft save as much as on an arming write
- **THEN** the request is rejected with HTTP 400 as a malformed request body, because that is request
  binding rather than the declaration gate

#### Scenario: A non-entitled caller cannot use a selection over a sensitive column

- **WHEN** a caller whose effective read-column policy on the read source is `non_sensitive`, holding the target
  enrichment's WRITE grant, assembles a group for a pipeline whose `trigger.member_select` references a `sensitive`
  column of the read source or of one of its `ACTIVE` enrichments
- **THEN** the request is rejected with HTTP 403 and error code `column_not_entitled`

#### Scenario: A pipeline declaring no member selection is unchanged

- **WHEN** a group pipeline carrying no `trigger.member_select` assembles a group
- **THEN** the members retained are the most recent ones by the source's total order, bounded by the
  configured caps, exactly as before

### Requirement: Sensitive-column re-check on group assembly

The group assembly endpoint SHALL re-apply the sensitive-column rule against the **calling** identity,
exactly as the scan does, and SHALL bind the check to the columns the **declaration declares** — its bound
input bindings, its membership filter, its `trigger.member_select` and its group key — and to the read source's
`version_column` and `identity_column`, which every member row returns, rather than to the columns a given read
phase happens to project. If any of those is a column of the read source's
entity — a source column or an enrichment column reached through the grain join, the two governed
alike — that the caller's effective read-column policy excludes (a `sensitive` column a `non_sensitive` selector
excludes, or a column an explicit list omits), and `security.mode` is not
`none`, the request SHALL be rejected with HTTP 403 `column_not_entitled`, naming it, **before** either phase reads
anything. Excluded columns
SHALL NOT be silently stripped from the projection — a group input missing the very column the pipeline was
written to read would yield a quietly wrong label, so the misconfiguration fails loudly instead. The scan
and the group assembly SHALL share one implementation of this check so their behaviour cannot diverge.

Naming the owning table SHALL NOT be a way around the check: a declaration that reads
`"dial_usage_log_payload.request_body"` is refused for an unentitled caller on the same terms as one
reading a `sensitive` column of the source itself, and the refusal SHALL carry
`column_not_entitled` rather than an unknown-field error, so the operator sees why the
declaration was refused rather than being told the column does not exist.

The columns judged SHALL include the read source's `version_column` and `identity_column`, each judged by the exposed
name of the catalog column it maps to (see [table-access-control](../table-access-control/spec.md), "Column visibility
by caller role" and "Pipeline paths refuse a hidden column"). A
parse failure of the membership filter or of `trigger.member_select` SHALL be re-attributed as on the scan: to
`column_not_entitled` when the read source or one of its active enrichments has a column hidden from the caller by its
effective read-column policy, independent of the order those tables are visited in, and otherwise reported unchanged.

#### Scenario: A column-restricted caller is refused a group whose member rows return a hidden version column

- **GIVEN** a group pipeline reading `dial_usage_log`, and a caller holding `TABLE_READ` on
  `dial_usage_log` whose only governing role's `columns` name every column the declaration declares, its group key
  and the identity column `event_id`, but not the version column `_ingested_at`
- **WHEN** it calls `POST /v1/pipelines/{name}/group-rows` for a group
- **THEN** the request is rejected with HTTP 403 and error code `column_not_entitled` naming `_ingested_at`, and
  neither phase issues a read
- **AND WHEN** the list also names `_ingested_at`
- **THEN** the group is returned

#### Scenario: An entitled caller receives body columns

- **WHEN** an entitled caller (or any caller in `none` mode) assembles a group for a pipeline whose
  projection includes `"dial_usage_log_payload.request_body"` or
  `"dial_usage_log_payload.response_body"`
- **THEN** those columns are present in the returned member rows, joined from the payload table by the
  grain key

#### Scenario: A non-entitled caller is rejected rather than served a stripped group

- **WHEN** a caller whose effective read-column policy on `dial_usage_log` is `non_sensitive`, where those body
  columns are `sensitive`, assembles the same group
- **THEN** the request is rejected with HTTP 403 and error code `column_not_entitled`, and no
  partially-projected group is returned

#### Scenario: Entitlement is enforced before the selection phase reads

- **WHEN** a caller whose effective read-column policy on the read source is `non_sensitive` assembles a group for
  a pipeline that binds a sensitive column, even though the selection phase would not project it
- **THEN** the request is rejected with HTTP 403 and error code `column_not_entitled`, and
  neither phase issues a read

#### Scenario: A member row whose payload has expired carries nulls

- **WHEN** an entitled caller assembles a group whose members include an event older than the payload
  table's retention
- **THEN** the member row is returned with its body columns null, and the assembly does not fail

### Requirement: A schema edit may not repoint what a stored declaration reads

A column any stored declaration reads SHALL NOT be dropped, renamed, or **renamed onto** — on an
enrichment, where a declaration addresses it as `"<enrichment>.<column>"`, and equally on a **source**,
where it is addressed by its bare name. Refused `409 conflict`, naming the declarations.

**The source half is a security control, not only an availability one.** A rename preserves the
`sensitive` flag and changes only the name, so on a source a holder of `TABLE_MODIFY` — which confers no
`TABLE_READ`, yet sees and may rename every column of the table, `sensitive` ones included (see
[table-management](../table-management/spec.md)) — could free the name an expression reads and
move a protected column into it. The
declaration is untouched and the flag is untouched, so nothing that governs reads of the protected column itself
changes; the pipeline's elevated runner then copies the protected values into an
unflagged enrichment column that a reader excluded from the protected column — a `non_sensitive` reader of the
source, say — still reads. Before privileges existed this was
unreachable, because `PATCH .../schema` required the full administrative role, which conferred global
sensitive read; letting schema authority over sensitive columns be held without `TABLE_READ` is what
opened it.

**Both halves of a rename SHALL be asked**, because freeing a read name and occupying one are the two
ways to repoint a reference, and only the second carries the values.

A source column counts as read when **any** SQL fragment of the declaration names it as a bare
identifier — the filter, the `ready_when` signal, the member-selection `prefer_sql`, and each `sql`
output expression — as well as through the declaration's structured members. On an `aggregate`
pipeline declared by `sql`, the statement text counts as one such fragment, read by the same token scan
with the leading `INSERT INTO <target> (<columns>)` prefix excluded: those names are target columns, not
reads. When the prefix is not recognised, the whole text is scanned. The statement's bare reads pin the
columns of its input table only once that table has been derived, so a draft whose `sql` cannot be planned
pins no source column; arming re-validates it against the schema as it stands then. A scan for qualified
`table.column` tokens is not enough: a source column has no qualified spelling, so an expression reading
`length(nick)` would be invisible to it, and that is exactly the shape a rename-repoint uses. Every
identifier SHALL count, keywords and string contents included; a false positive refuses a rename of a
column nobody reads, and a false negative is impossible.

#### Scenario: Renaming a source column a pipeline reads is refused

- **GIVEN** an enabled `sql` pipeline whose expression reads the source column `nick`
- **WHEN** a caller holding `TABLE_MODIFY` on that source renames `nick`
- **THEN** the request is refused `409 conflict`, naming the pipeline, and no column changes

#### Scenario: Renaming a sensitive column onto a read name is refused

- **GIVEN** the same pipeline, and a `sensitive` column `user_email` on the same source
- **WHEN** a caller holding `TABLE_MODIFY`, and no `TABLE_READ`, on that source renames `user_email`
  to `nick`
- **THEN** the request is refused `409 conflict` — the rename would repoint the expression at a
  protected column without touching the declaration, the flag, or any grant list

#### Scenario: Renaming a source column an SQL-declared aggregate reads bare is refused

- **WHEN** an `aggregate` pipeline is declared by `sql` whose block reads `deployment` as a bare
  identifier only, and a caller renames the input's `deployment` column
- **THEN** the request is refused `409 conflict`, naming the pipeline

#### Scenario: A target column-list name does not block a source rename

- **WHEN** an `aggregate` pipeline's `sql` names `user_id` only in its `INSERT INTO <target> (user_id, …)`
  column list and nowhere in the `SELECT`, and a caller renames the input's `user_id` column
- **THEN** the rename is not refused on that pipeline's account

### Requirement: The pipeline data plane completes a bound computed field

Every pipeline read that projects an ENRICH pipeline's bound columns SHALL return a bound computed field's completed
value under its qualified name. A computed field — `dial_usage_log_payload.request_body_full` or
`dial_usage_log_payload.request_body_rebuild` (see the data-sync capability, "A rebuilt request body is readable
beside the stored one") — is bound when the pipeline's `transform.inputs` names it. The reads are: the row-grain scan page (`POST /v1/pipelines/{name}/scan`), the projection phase of
group assembly (`POST /v1/pipelines/{name}/group-rows`), and the dry-run preview's row and member samples. No read
SHALL return a stored delta in a computed field's place without marking it `partial`.

- **Where it is computed.** In group assembly a computed field SHALL be computed in the projection phase only, for
  the qualifying members only. The computed fields an enrichment's declaration binds SHALL together count as one heavy
  column for "The group projection reads one heavy column per statement": they SHALL be read and completed by one
  statement, so a bound `request_body_rebuild` always agrees with the bound `request_body_full`. The selection phase SHALL NOT read it. A group pipeline's scan page SHALL NOT carry it, as it
  carries no bound column.
- **Budget.** The rebuild statements SHALL run under the pipeline read budget of the read that asked for them,
  sharing what is left of its wall-clock ceiling, and under the bounds of the data-sync capability; a rebuild that
  cannot complete SHALL yield `partial` values and SHALL NOT fail the read.
- **Caps.** The group-input byte cap SHALL measure the completed value, which is what the response carries. A
  `partial` value SHALL NOT by itself set `truncated`: it is the stored body, returned whole, and a pipeline that
  needs to tell the two apart SHALL bind `request_body_rebuild` as well.
- **Counting.** Values completed on these reads SHALL be counted under `surface=pipeline`.
- **Query ids.** Each rebuild statement of these reads is a pipeline statement (see the observability capability,
  "Every pipeline ClickHouse statement carries a traceable query id") and SHALL carry a fresh
  `adas-{pipeline}-{stage}-rebuild-{uuid}` id, `stage` being the triggering read's; the call's outcome line SHALL keep
  the triggering read's id.
- **Access.** The data-plane sensitive-column check of these reads SHALL judge a bound computed field by every stored
  column whose values it returns, `dial_usage_log_payload.request_body` and
  `dial_usage_log_payload.request_cache_control`, as it judges a catalog column: a caller whose effective read-column
  policy excludes either SHALL be refused with HTTP 403 `column_not_entitled` naming the field, exactly as when the
  pipeline binds `request_body`.

#### Scenario: A group member is assembled with its whole request

- **WHEN** a group pipeline binding `dial_usage_log_payload.request_body_full` assembles a group whose selected member
  was stored in delta form
- **THEN** the member's row carries the rebuilt request under `dial_usage_log_payload.request_body_full`, and the
  selection phase read no body

#### Scenario: A partial member is fed as stored

- **WHEN** a selected member's chain cannot be completed
- **THEN** the member's row carries its stored body, a bound `dial_usage_log_payload.request_body_rebuild` reads
  `partial`, and `truncated` is unaffected by it

#### Scenario: A caller without the clearance is refused as for the stored body

- **WHEN** a caller whose effective read-column policy on `dial_usage_log` is `non_sensitive`, where
  `dial_usage_log_payload.request_body` is `sensitive`, scans or assembles groups of a pipeline
  binding `dial_usage_log_payload.request_body_full`
- **THEN** the request is rejected with HTTP 403 `column_not_entitled` naming the field

#### Scenario: Both bound fields agree

- **WHEN** a group pipeline binds both computed fields and a member's chain reaches a root the rebuild cannot use (for
  example, one that is not a chat request)
- **THEN** the member's `dial_usage_log_payload.request_body_full` carries its stored body and its
  `dial_usage_log_payload.request_body_rebuild` reads `partial`, from one projection statement

#### Scenario: The byte cap counts the rebuilt body

- **WHEN** a group's rebuilt bodies exceed the response byte cap although their stored deltas would not
- **THEN** the group is trimmed by the cap on the rebuilt size and the response sets `truncated: true`

#### Scenario: A row-grain scan page carries the rebuilt body

- **WHEN** a row-grain pipeline binding `dial_usage_log_payload.request_body_full` is scanned
- **THEN** every page row carries the completed value, and the cursor and `has_more` are those the page would have
  without the field

#### Scenario: A rebuild statement is attributable to its pipeline

- **WHEN** the group projection of pipeline `p1` completes `dial_usage_log_payload.request_body_full` for a delta member
- **THEN** every rebuild statement it issues carries its own query id beginning `adas-p1-group-project-rebuild-`, and
  the projection statement keeps its own id

#### Scenario: The preview shows what the runner would receive

- **WHEN** an ENRICH declaration binding `dial_usage_log_payload.request_body_full` is previewed
- **THEN** the sampled rows carry the completed value, as the runner's reads would

### Requirement: An enrichment's column access is not compared with the tables its pipeline reads

Who may read an enrichment and which of its columns, its `sensitive` columns included, SHALL be decided by its
source's access entries and read-column policies alone (see
`table-access-control`, "An enrichment's read-side access is its source's"). Registration, enable and armed patches of
an `enrich` pipeline, access edits on the source and schema edits that mark a column `sensitive` SHALL NOT compare
those entries and policies with the access of any table the pipeline reads. The pipeline's author SHALL still be
entitled, by its effective read-column policy, to every column it reads (see `enrichment-registry`, "Sensitive-column
entitlement").

#### Scenario: A source may clear a role its enrichment's pipeline input does not

- **GIVEN** an enabled `enrich` pipeline that reads table `T` and writes an enrichment, carrying a `sensitive` column,
  of a different source `S`, and a `T` on which the entry of `analysts` carries `read` and `columns`
  `{"selector": "non_sensitive"}`
- **WHEN** an operator sets the entry of `analysts` on `S` to `read` with `columns` `{"selector": "all"}`
- **THEN** the request succeeds
- **AND WHEN** a caller entitled to every column the pipeline reads disables it and enables it again
- **THEN** the enable succeeds

### Requirement: A runner-only trial-input read serves the runner's dry run

The system SHALL expose `POST /v1/pipelines/{name}/trial-input` for `enrich` pipelines whose transform is
`llm`, whatever its preset. It is the read the Enrichment Runner's model-calling dry run is built on, and it
SHALL answer with everything that dry run needs in one response:

- `preview`: the response `POST /v1/pipelines/{name}/preview` would give for the same body, in the shared
  preview shape, values capped as there;
- `pipeline`: the compiled projection of the declaration the sample was read through, in the shape the
  single compiled read of an `enrich` pipeline serves. For a **disabled** pipeline it SHALL be built from the
  declaration as the gate derived it in memory, not from the stored mapping, so a draft whose stored mapping
  is stale is served the mapping arming would store. For an **enabled** pipeline it SHALL be the stored
  declaration's compiled projection;
- `input_rows`: the rows the runner would receive for that sample, keyed as the runner's own reads key them
  and with **no value cap**;
- `truncated`: for a `group` pipeline, whether the group fetch's row or byte cap cut the group, as
  `/group-rows` reports it; absent otherwise.

The body MAY carry `group_key`, `from`, `to` and `limit`, and SHALL be refused with HTTP 400 `bad_request`
for any other member. `group_key`, `from` and `to` mean what they mean on the preview, and SHALL be refused
where the preview refuses them. `limit` is the number of row-grain input rows to return: it SHALL default to
`1`, SHALL be between `1` and `5`, and SHALL be refused with HTTP 422 `pipeline_validation_failed` outside
that range or on a `group` pipeline.

**What `input_rows` holds SHALL depend on the trigger:**

- For a **row-grain** pipeline, `input_rows` SHALL be the first `limit` rows of the preview's newest-first
  sample, in that order, each keyed as a `POST /v1/pipelines/{name}/scan` row of the same pipeline is keyed,
  and `preview.rows` SHALL describe the same rows by their grain key. The sample SHALL be read with the
  preview's own select list, so it costs what the preview's costs; the scan's further columns (the filter's,
  the version and identity columns, an aligned target's partition echo) SHALL be read in a second read of only
  those `limit` rows, under the same predicates and bounded above by the newest sampled row's cursor tuple, so
  a row ingested between the two reads is not taken.
- For a **group** pipeline, `input_rows` SHALL be what `POST /v1/pipelines/{name}/group-rows` returns for the
  group the preview chose or was named, under the same membership filter, member selection, ordering, row cap
  and byte cap. `preview.rows` SHALL be the preview's own member sample of that group. It is not required to
  be the head of `input_rows`: the sample takes the members the declaration's `member_select` ranks highest,
  while the fetch returns its members in the source's order. The fetch SHALL be issued whenever a group was
  chosen or named, even when the preview's sample of it came back empty. It is a read separate from the
  sample, so a group still growing MAY hold members in `input_rows` that the preview's member count and its
  `group_cut_by_fetch_limit` note did not see.

**Checks and refusals SHALL be the preview's, in the preview's order.** A disabled pipeline SHALL be refused
exactly as arming it would be refused, which includes the `app-routes` allowlist check of a
`dial_app_route` transform; an enabled pipeline SHALL run only the checks the preview runs on one. A
pipeline of kind `aggregate`, and an `enrich` pipeline whose transform is `sql`, SHALL be refused with HTTP
422 `pipeline_validation_failed`, because no model is called for either. An unknown pipeline SHALL be HTTP
404 `unknown_pipeline`. The reads trial input issues beyond the preview's (the row-grain rows read
scan-shaped, and a group's fetch) carry columns or rows the preview's do not, so they MAY be refused over
budget where the preview is not.

**It SHALL be authorized as the preview is, against the calling identity:** the `REGISTRY_ADMIN`
privilege, the target's grant, the read-column entitlement of the caller's effective read-column policy over every
column the declaration reads, and the refusal of a row-confined caller, each with the preview's error code. The runner
calls it with the credential of the person who asked for the dry run, so what it returns is what that
person's preview would show, uncapped. It SHALL NOT be authorized by the data-plane rule of `TABLE_READ` on
the source and `TABLE_WRITE` on the target alone: that rule is what the runner's service identity holds, and
admitting it here would let a dry run read what its author may not.

Every read it issues SHALL run under the pipeline read budget, and a read it refuses SHALL be HTTP 422
`pipeline_preview_budget_exceeded`, as the preview's reads are. A refused scan-shaped read of the row-grain rows
SHALL name a smaller `limit` and fewer heavy columns in the `filter` or the bindings as its remedy. A sample that is empty (a
`no_group_found`, `held_by_enrichment` or `no_matching_rows` note) SHALL be answered HTTP 200 with an empty
`input_rows` and the preview's notes, not refused.

It SHALL write nothing, SHALL advance no cursor, SHALL be served for a disabled pipeline, and SHALL NOT be
recorded as the runner's contact or attempt: it is called on an author's request, and counting it would make
a stalled runner look alive.

#### Scenario: A row-grain trial input returns the sampled row uncapped

- **GIVEN** an enabled row-grain `llm` pipeline binding `dial_usage_log_payload.request_body_full`, whose
  newest matching row carries a value of tens of KiB in that column
- **WHEN** `POST /v1/pipelines/{name}/trial-input` is called with the matching contract header and no body
- **THEN** the response is HTTP 200 with one entry in `input_rows`, keyed as that pipeline's scan rows are,
  whose value is the full value
- **AND** `preview.rows` carries the same row by its grain key, with the value capped and a
  `values_truncated` note

#### Scenario: A row-grain input row carries what a scan row carries

- **GIVEN** a row-grain `llm` pipeline with the filter `event_kind = 'chat'` that binds `deployment` only
- **WHEN** `POST /v1/pipelines/{name}/trial-input` is called
- **THEN** each entry of `input_rows` has the members a `POST /v1/pipelines/{name}/scan` row of that source row
  has, `event_kind` and the version and identity columns included, so a JSONata input reads the same row a worker reads
- **AND** `preview.rows` carries only the grain key and `deployment`, as `/preview` does

#### Scenario: A heavy filter column is read only for the rows returned

- **GIVEN** a row-grain `llm` pipeline whose `filter` reads a heavy body column no binding names
- **WHEN** `trial-input` is called with no `limit`
- **THEN** the sample of up to five rows projects only the grain key and the bound inputs, as `/preview`'s
  does, and the body column is read for the one row returned in `input_rows`

#### Scenario: A row-grain limit returns that many newest rows

- **WHEN** a row-grain `llm` pipeline with at least three matching rows is called with `{"limit": 3}`
- **THEN** `input_rows` holds the three newest matching rows, newest first, in the order of `preview.rows`

#### Scenario: A limit outside its range or on a group pipeline is refused

- **WHEN** a row-grain pipeline is called with `{"limit": 6}`, or a `group` pipeline with `{"limit": 1}`
- **THEN** the response is HTTP 422 `pipeline_validation_failed` and nothing is read

#### Scenario: A group trial input returns the whole group as the runner fetches it

- **GIVEN** a `group` `llm` pipeline whose newest group has twelve members and a fetch cap above twelve
- **WHEN** `trial-input` is called with no `group_key`
- **THEN** `preview.group_key` names that group, `input_rows` holds all twelve members in the order
  `/group-rows` returns them, `truncated` is `false`, and `preview.rows` holds five of them

#### Scenario: A group whose sampled members were not read back is still fetched

- **GIVEN** a `group` pipeline and a named group whose members the preview selected but could not read back
- **WHEN** `trial-input` is called with that `group_key`
- **THEN** `preview.rows` is empty and `input_rows` is what `/group-rows` returns for that group

#### Scenario: A named group is used as named

- **WHEN** a `group` pipeline is called with `{"group_key": "chat-42"}`
- **THEN** `input_rows` is what `/group-rows` returns for `chat-42` and `preview.group_key` is `chat-42`

#### Scenario: A disabled draft is served its gated declaration

- **GIVEN** a disabled `llm` pipeline saved before its target's columns were defined, so its stored output
  mapping is empty, which arming would accept now
- **WHEN** `trial-input` is called
- **THEN** `pipeline` carries the outputs and response schema the gate derived, not the empty stored mapping

#### Scenario: A route the allowlist does not name is refused before anything is read

- **GIVEN** a disabled `dial_app_route` pipeline whose `(model, route)` pair is not in the `app-routes`
  setting
- **WHEN** `trial-input` is called
- **THEN** the response is HTTP 422 `pipeline_validation_failed` naming the pair and the setting, exactly as
  arming would refuse it, and no row is read

#### Scenario: The author's entitlement governs, not the runner's

- **GIVEN** a pipeline binding a `sensitive` column, and a caller holding `REGISTRY_ADMIN` and the target's
  grant whose effective read-column policy on the read source is `non_sensitive`
- **WHEN** that caller calls `trial-input`
- **THEN** the response is HTTP 403 `column_not_entitled`, as the caller's preview would be

#### Scenario: The data-plane grants alone do not admit a trial input

- **WHEN** a caller holding `read` on the read source and `write` on the target, but not `REGISTRY_ADMIN`,
  calls `trial-input`
- **THEN** the response is HTTP 403 `forbidden`

#### Scenario: A pipeline with no model call is refused

- **WHEN** `trial-input` is called for an `aggregate` pipeline or a Class-1 `sql` enrich pipeline
- **THEN** the response is HTTP 422 `pipeline_validation_failed`

#### Scenario: An empty sample is answered, not refused

- **WHEN** `trial-input` is called for a `group` pipeline with no group to sample
- **THEN** the response is HTTP 200 with an empty `input_rows`, no `truncated` claim of a cut, and a
  `no_group_found` note in `preview.notes`

#### Scenario: A body member trial input does not know is refused

- **WHEN** `trial-input` is called with a body carrying a member other than `group_key`, `from`, `to` and `limit`
- **THEN** the response is HTTP 400 `bad_request` and nothing is read

#### Scenario: An unknown pipeline is not found

- **WHEN** `trial-input` is called for a name no pipeline carries
- **THEN** the response is HTTP 404 `unknown_pipeline`

#### Scenario: A trial input without the contract header is refused before any lookup

- **WHEN** `trial-input` is called with no `Adas-Contract-Version` header, for a name no pipeline carries
- **THEN** the response is HTTP 409 `runner_contract_required`, not 404, and nothing is read

#### Scenario: A trial-input read over its budget refuses under the preview code

- **WHEN** a read `trial-input` issues exceeds a `pipeline.budget.*` ceiling
- **THEN** the response is HTTP 422 `pipeline_preview_budget_exceeded` naming the read and the ceiling
- **AND** when the refused read is the scan-shaped read of the row-grain rows, its remedy names a smaller
  `limit` and the `filter`'s columns

#### Scenario: A trial input writes nothing and is not runner contact

- **WHEN** `trial-input` is served for an enabled pipeline
- **THEN** the target, the pipeline's stored declaration and every cursor are unchanged, and the
  pipeline's runner contact and attempt series are not advanced
