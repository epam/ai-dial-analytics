## Context

DIAL Core writes an `mcp` object (`method`, `tool`, `outcome`, `error_code`) on every MCP record; `proposal.md`
describes the producer's contract. The producer reads `method` and `tool` from the request parse its MCP pass already
makes, so a record without bodies has them too. It reads `outcome` from the answer: for a secured record when the
record is queued, so it does not depend on its log writer's backlog, and for any other record when it is written.

On the ADAS side, `dial_usage_log` already has two non-nullable `LowCardinality(String)` columns, `mcp_method` and
`mcp_tool_call_name` (from `V1`), filled by `json-extract-string` over `request.body` (`method`, `params.name`). Adding
a column follows `2026-12-01-add-response-upstream-id`: a ClickHouse `ALTER`, a catalog row, a mapping entry, and
`SchemaValidator` reconciling the two.

## Goals / Non-Goals

**Goals:**
- Persist the reported outcome and error code on every newly ingested MCP row, NULL when not reported.
- Fill `mcp_method` and `mcp_tool_call_name` for secured MCP rows, which have no request body.
- Keep one meaning for `mcp_tool_call_name` whether the value came from the `mcp` object or from the body.
- Keep rows from a producer without the field as they are today, apart from that alignment.

**Non-Goals:**
- Deriving an outcome from response bodies.
- Changing `success`.
- Backfilling rows ingested before the columns existed.
- Changing `mcp_method` for non-MCP rows, whose request body has a `method` member.

## Decisions

### Two flat columns, named after the existing `mcp_*` columns

`mcp_outcome` and `mcp_error_code` sit beside `mcp_method` and `mcp_tool_call_name` in name order. **A single JSON
column holding the whole `mcp` object: rejected.** The two existing members already have flat columns, a JSON column
needs `JSON` handling on every query surface for two scalars, and a new member of the object would reach the table
without a decision about it. **`mcp_status`: rejected,** it would read as an HTTP status next to `response_status`.

### Physical types

- `mcp_outcome LowCardinality(Nullable(String))`. The domain is three producer-defined values, so dictionary encoding
  fits. **`Enum`: rejected,** as for the route columns: the producer owns the domain, and an unknown value would fail
  the whole insert batch.
- `mcp_error_code Nullable(Int64)`. JSON-RPC codes are signed (`-32602`), and the producer writes them as a 64-bit
  integer, so a narrower type could reject a value the producer accepts. The catalog type is `long`, which
  `SchemaValidator` checks as the integer family. **`Int32`: rejected** for that reason; the saving is negligible on a
  column NULL on almost every row.
- Both nullable: absent is the normal case (non-MCP rows, non-`2xx` answers), and NULL is "not reported". The `''`
  and `0` fallbacks of non-nullable columns would make `0` look like a JSON-RPC code.

Both are appended after `response_upstream_id` with `ADD COLUMN IF NOT EXISTS`, in one migration, `V21`. Catalog
ordinals continue at 48 and 49. Tag `response`: the outcome is read from the answer, and `response` already holds
`response_status` and `success`, which a failure count combines with it. `mcp_method` and `mcp_tool_call_name` stay
under `request`.

### `mcp_method` and `mcp_tool_call_name`: the reported object first, the body for older producers

A new deriver, `mcp-call`, with `sources: [mcp, request.body]` and `args.field` `method` or `tool`:

1. If the record has an `mcp` object, return its `field` member (`method` or `tool`), and stop there, even when the
   member is absent.
2. Otherwise parse `request.body` as today: `method` for `method`, and for `tool`, `params.name` only when `method`
   equals `tools/call` case-insensitively.

Where the object exists it is authoritative, because the producer applies its own rule there: no `tool` for a method
other than `tools/call`. A per-source fallback would let the body fill `mcp_tool_call_name` for a `prompts/get`, giving
an unsecured row a value its secured twin cannot have. The body-side `tools/call` rule gives older records the same
meaning. That changes `mcp_tool_call_name` for a re-ingested record of another method with `params.name`: it now
stores `''`. The column's name and its catalog description already say it is a tool call's name, so the change brings
the data in line with them.

`args.field` is checked when the mapping loads, like an unknown deriver name, so a bad mapping fails at startup rather
than on every row.

The columns stay non-nullable `LowCardinality(String)`, with `''` for absent. **Making them nullable: rejected.** It
would be a type change of an existing column, with an `ALTER … MODIFY COLUMN` rewriting every part, and queries and
dashboards that filter `mcp_tool_call_name != ''` would change meaning.

Alternatives rejected:
- **Extending `json-extract-string` with a path per source** (`paths: [tool, params.name]`). It keeps per-source
  fallback, which is the `prompts/get` problem above, and cannot express the `tools/call` rule.
- **Two mapped columns `source: mcp.method` / `mcp.tool` with no fallback.** It is the simplest mapping, but rows from a
  producer without the field, and every re-ingest of older blobs, would lose a value they have today.
- **New columns `mcp_reported_method` / `mcp_reported_tool`.** Two columns with the same meaning, and every consumer
  would coalesce them.

The producer cuts `tool` at 256 characters; the body fallback does not. Only names longer than 256 characters differ,
and only between producer versions, so the fallback stores the body's value as it does today.

### Outcome only as reported

`mcp_outcome` and `mcp_error_code` are plain mapped columns (`source: mcp.outcome`, `kind: string`; `source:
mcp.error_code`, `kind: long`), nullable, with no deriver. **Deriving an outcome from `response.body` when `mcp` has
none: rejected.** The `data-sync` deriver requirement already says a value the producer reports outside the payload
is mapped from that report. Deriving would mean a second JSON-RPC and event-stream parser in ADAS that has to agree
with the producer's (the last message with `result` or `error`, `isError`), for rows the producer left without an
outcome on purpose (non-`2xx`, an answer it did not read) or for older producers. A secured row has no body to read
anyway.

### `success` is unchanged

**Setting `success` false for an `error` or `tool_error` outcome: rejected.** `success` is the HTTP result across all
event kinds, and existing dashboards and pipelines read it that way. The two are combined in a query instead
(`success AND coalesce(mcp_outcome, 'success') = 'success'`); the catalog description and the upgrade guide say so.

### Catalog descriptions of `mcp_method` and `mcp_tool_call_name`

`V6` seeded them, and it is applied and checksummed, so it is not edited. `V66` updates each description only where
it still holds the `V6` text, as `V62` did for `budget_outcome`, so an operator's edit stays.

### Migrations

ClickHouse `V21__dial_usage_log_mcp_outcome.sql`; PostgreSQL `V65__seed_mcp_outcome_columns.sql` and
`V66__mcp_call_descriptions.sql`. Each has a header of at most one line that points at its spec. No new credential and
no configuration property; the writer credential already holds `ALTER ADD COLUMN` on `dial_usage_log`.

## Risks / Trade-offs

- [An operator runs with migrations disabled] → `SchemaValidator` refuses to start until `V21` is applied, as stated
  in the `data-sync` provisioning requirement; the upgrade guide names the migration.
- [ADAS is upgraded before DIAL Core] → The new columns stay NULL and `mcp_*` come from the body as before; the rows
  fill once Core is upgraded.
- [A custom mapping (`SYNC_MAPPING_FILE`) keeps the old `json-extract-string` entries] → It keeps working, with
  today's behavior; secured rows still have empty `mcp_*` there. The upgrade guide shows the new entries.
- [Re-ingesting an older blob changes `mcp_tool_call_name` of non-`tools/call` rows to `''`] → Intended; stated in
  the upgrade guide.
- [A tool name can itself be telling] → The producer writes it on secured rows by design and documents it. ADAS keeps
  `mcp_tool_call_name` not sensitive, as today.
- [`mcp_outcome` is NULL for an unsecured row the producer wrote while its log writer was behind] → The producer's
  documented limit; `response_status` still says what happened.

## Migration Plan

1. Deploy the release. Flyway applies `clickhouse/V21` (metadata only) and `postgres/V65`, `V66` at startup, then
   `SchemaValidator` reconciles the mapping.
2. With migrations disabled, the operator applies `V21`'s `ALTER` before rolling out the new image.
3. Rollback: an older image ignores the extra columns (its mapping does not declare them, and the validator checks
   declared columns only); ClickHouse fills them with NULL on insert. Flyway's `*:future` ignore pattern tolerates
   the applied versions. The older image derives `mcp_*` from the body again.

## Open Questions

- None blocking. The `tools/call`-only rule for the body fallback is a behavior change for rows of other methods; it
  is the recommended choice above, and the alternative is to keep `params.name` for any method on the fallback path
  only.
