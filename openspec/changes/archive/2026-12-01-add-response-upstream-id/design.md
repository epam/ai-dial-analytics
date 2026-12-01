## Context

DIAL Core writes `response.upstream_id` on the analytics record of a pass for which it chose a model upstream with a
non-blank `id`, and writes records for its own error answers and broken streams. `proposal.md` describes the
producer's contract.

`dial_usage_log` is a system-owned, ACTIVE table. Adding a column to it involves four pieces, as in
`2026-10-23-add-route-columns` and `2026-11-18-add-budget-columns`, which this change follows:
- a ClickHouse `ALTER`;
- a PostgreSQL catalog row, which decides what is queryable;
- a mapping entry, which decides what is persisted;
- startup validation (`SchemaValidator`), which refuses a mapping entry whose column is missing or whose type family
  or nullability disagrees with the table.

Error rows need none of the four for `dial_usage_log`: they add no field, and a record that lacks fields ingests through
the fallbacks the mapping already has. `rate_analytics` is the exception: it has no status column, so a failed rate call
would be stored as a rating unless its mapping checks the status.

## Goals / Non-Goals

**Goals:**
- Persist the reported upstream id verbatim on every newly ingested row, and store NULL when it is absent.
- Make the column queryable and discoverable on every query surface, with a description that states its NULL
  semantics.
- State, and pin with tests, how a record for an error answer or a broken stream ingests.
- Keep a failed rate call out of `rate_analytics`.
- Remove the catalog text that says a refused request has no row.

**Non-Goals:**
- Backfilling rows ingested before the column existed.
- Dropping, flagging or filtering error rows at ingest.
- Deriving an upstream id from `response_upstream_uri`, or the reverse.

## Decisions

### One flat column named after its source path

`response.upstream_uri` is `response_upstream_uri`, so `response.upstream_id` is `response_upstream_id`. It sits next to
its sibling in name order and in the `response` tag. **`upstream_id` alone: rejected,** it would read as an attribute
of the request rather than of the answer and would not sort beside `response_upstream_uri`.

**Folding the id into `response_upstream_uri` (`uri#id`): rejected.** A consumer that groups by upstream would have to
split a string, and the uri alone must stay what it was.

### Physical type: `LowCardinality(Nullable(String))`

Upstream ids are operator-chosen labels from a small configured set, so dictionary encoding fits. `route_name`,
`route_type`, `parent_deployment` and `response_upstream_uri` already use this type, so `SchemaValidator` and the
catalog `string` type need no new handling. **`Enum`: rejected,** as for the route columns: the producer's configuration owns the
domain, and a value outside an enum would fail the whole insert batch.

**Non-nullable `String` with `''` for absent: rejected.** Absent is the normal case (a model with no `upstreams`, a
feature call, a router row). NULL says exactly "no upstream id was reported", and `response_upstream_id IS NOT NULL`
filters on it.

### Column position: appended

`ADD COLUMN` without `AFTER` appends after the current last column, `root_deployment`. The mapping YAML follows the
DDL order, and the catalog ordinal continues past the current maximum (46, from `root_deployment`), so it is
**47**. Discovery groups the column with the other `response` columns regardless of ordinal.

### Catalog metadata

- **Tag `response`.** That tag already holds `response_status`, `success` and `response_upstream_uri`. The tag is in
  `dial_usage_log`'s `tag_order`, so no ordering migration is needed.
- **Not sensitive, not heavy.** An upstream id is a configuration label of the model, not a person or a payload, and it
  is short.
- **Display name:** `Response upstream id`.
- **Description** says it is the id of the upstream Core chose, that it is NULL for an upstream with no id, a
  deployment without upstreams, a feature call, a router's own row, a producer without the field and a row ingested
  before the column existed, and that for a request Core sent to a translator it names the upstream Core chose, not
  the one that answered.

### Mapping: direct, nullable, no transform

The entry is `source: response.upstream_id`, `kind: string`, `nullable: true`. `MappingEngine`'s fallback already maps
an absent or blank value of a nullable column to NULL. No deriver or transform is added.

### The translator pass is stored as reported

A pass sent to a translator carries the id of the upstream Core chose although the translator answers, and the
translator's call back to Core writes a child record naming the upstream that answered. ADAS stores both as reported
and does not try to collapse them: it has `core_span_id` and `core_parent_span_id` on every row, so a consumer that
counts requests per upstream can leave out the parent entry, as the producer's documentation says. The column
description tells the reader so.

### Error rows: `dial_usage_log` unchanged, ratings only from a successful call

A record written for an error answer or a broken stream has every member the mapping reads from a usual record except
those it omits by design. Walking the mapping:

- `trace.trace_id`, `trace.core_span_id`, `request.time`, `request.method`, `request.uri`, `response.status`,
  `project.id`, `user.id` and `chat.id` are present, so the ingest checks on the dedup key (blank `trace_id` or
  `core_span_id`, absent `request.time`) pass as for any record.
- `deployment` is absent when Core answered before it resolved the deployment. The column is non-nullable, so it
  stores `''`, the kind's zero value. `execution_path` stores an empty array. `parent_deployment` stays NULL.
- `token_usage` is absent, so `prompt_tokens`, `completion_tokens`, `total_tokens`, `cached_prompt_tokens`,
  `cache_creation_tokens`, `total_price` and `deployment_price` are NULL, while `reasoning_tokens`, a non-nullable
  derived column, reads 0. `success` is derived from the status, so it is false for every `4xx` and `5xx`, and true
  for a broken stream, which keeps the `200` Core had set.
- `response.body` is empty and `request.body` is present only for some statuses; the payload mapping already stores a
  record without bodies (a `secured` key writes one).

**Mapping `deployment` as nullable: rejected.** The column is part of the sort key. Changing a sort-key column's type
is a table rewrite, and `''` already means "not known" for the other non-nullable string columns.

**Dropping error rows at ingest: rejected.** The producer writes them on purpose, on by default, and counting failed
requests is a use the table now serves. A deployment that does not want them turns the producer setting off.

The consequence for consumers is that a count of rows is no longer a count of answered requests. `success` separates
them, except for a broken stream, which keeps a successful status; a model call with no `total_tokens` gives it away,
as does an answered call whose upstream reported no usage. The column documentation and the upgrade guide say so.

### Ratings only from a 2xx call

The producer writes error rows for a deployment's feature calls, `rate` included. `rate_analytics` matched a record on
`request.uri` and `request.method` alone and has no status column, so a rate call that failed or was refused, whose body
can still carry a `rate`, would count as a rating. The mapping's `match` block gains a condition on `response.status`.
The predicate has no "status class" operator, so the condition is `starts-with` `2`: a status is three digits, so a
leading 2 is the 2xx class. The operator is added to the closed set, with the same load-time rejection of unknown
ones.

**`equals` `200`: rejected.** An application may answer a rating with another 2xx status, and the ratings it sent would
be dropped without a trace.

**A status column on `rate_analytics`: rejected.** It is a table migration and a catalog change for a value a
consumer would only ever filter on, and a failed call is not a rating.

A record that reports no status never matches, as for any condition on an absent path; the producer always reports it.
Rows already written for failed calls stay, because ingest never deletes a row.

### `budget_outcome` description

The seeding migration `V59` is applied and checksummed, so it is not edited. A new migration updates the description
where it still holds the seeded text, so an operator's own edit stays. It says that a refused request has a row when the
producer writes error rows, so `no_budget` and `exhausted` also appear in `enforce` mode, and that otherwise they appear
in `shadow` mode only.

### Migrations

The ClickHouse migration is `V20__dial_usage_log_response_upstream_id.sql`, and the catalog migrations are
`V61__seed_response_upstream_id_column.sql` and `V62__budget_outcome_description.sql`. Each carries a header of at most
one line that points at the spec.

## Risks / Trade-offs

- **An operator runs with migrations disabled.** `SchemaValidator` refuses to start until `V20` is applied. → Intended
  fail-fast behavior, stated in the `data-sync` provisioning requirement.
- **ADAS is upgraded before DIAL Core.** → The column stays NULL, which is indistinguishable from "no id reported", and
  corrects itself when Core is upgraded.
- **Request counts grow.** → With producer error rows on, every failed request is a row, and during an outage that is
  one row per request. `success` and `response_status` separate them; the upgrade guide says so.
- **A translator pass and its child record both name an upstream.** → Stored as reported; the description and the guide
  say how to count.

## Migration Plan

1. Deploy the release. Flyway applies `clickhouse/V20` (metadata only) and `postgres/V61`, `V62` at startup, then
   `SchemaValidator` reconciles the mapping.
2. With migrations disabled, an operator applies `V20`'s `ALTER` before rolling out the new image.
3. Rollback: an older image ignores the extra column, because its mapping doesn't declare it and the validator checks
   only declared columns. ClickHouse fills the column with NULL on insert. Flyway's default `ignoreMigrationPatterns`
   (`*:future`) tolerates the already-applied versions.
