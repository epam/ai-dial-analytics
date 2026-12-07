# ADAS 0.25 — upgrade guide

This guide covers moving from **ADAS 0.24** to **0.25**. If you run an older build, first follow
[`release-0.24-upgrade.md`](release-0.24-upgrade.md).

---

## 1. Breaking changes

| # | What changed | What you have to do |
|---|---|---|
| B1 | **The supported ClickHouse floor is 26.3 LTS** (it was 25.3 LTS). ADAS makes no version check, but Flight SQL streaming (`FLIGHT_MAX_ROWS=-1`) is refused on a server that does not send the `X-ClickHouse-Exception-Tag` response header. | Upgrade ClickHouse to 26.3 LTS or newer before ADAS (see [supported versions](clickhouse-server.md#supported-versions)). It is safe on 0.24. Read the one-way data-format note in [`clickhouse-server.md`](clickhouse-server.md#upgrading-past-2510-is-one-way-for-the-data) first. |
| B2 | **Every Flight SQL statement has a new time ceiling**, `FLIGHT_STREAM_TIMEOUT` (default `1h`), in place of `QUERY_BUDGET_TIMEOUT` (default `20s`). A heavy Flight query that was refused at 20 s now runs for up to an hour and holds one of the `FLIGHT_MAX_CONCURRENT_STREAMS` slots meanwhile. | Only with `FLIGHT_ENABLED=true`. To keep the old limit, set `FLIGHT_STREAM_TIMEOUT` to your `QUERY_BUDGET_TIMEOUT` value. |
| B3 | **The ClickHouse read user needs a new grant where Flight SQL is enabled**, `SELECT ON system.processes`. Without it a cancelled Flight statement that is still computing runs on, and keeps its slot, until it answers or reaches `FLIGHT_STREAM_TIMEOUT`. | Add the grant (step P1). |
| B4 | **`dial_usage_log` has two new columns**, `mcp_outcome` and `mcp_error_code`. `SELECT *`, CSV exports and Flight results of the table include them. | Make clients that read result columns by position, or check the result's width or schema, read them by name. With your own mapping file or with migrations disabled, see step P3. |

## 2. What else is new

This needs no action during the upgrade, apart from the pipeline check in step P2 and, with your own mapping file or
migrations disabled, step P3.

- **Flight SQL can stream a result of any size**, with `FLIGHT_MAX_ROWS=-1`. The default stays a cap of `10000`, and
  a later release is planned to make streaming the default. In streaming mode rows go out as ClickHouse produces
  them, and a client that wants a bound writes a `LIMIT`, which runs as written. A deployment that sets it gets these:
  - **A query with no `LIMIT` returns its whole result.** Under the cap it fails once it passes 10 000 rows. A BI
    query on a large table without a `LIMIT` streams the table, and Power BI's `LIMIT 1000001` returns up to that
    many rows.
  - **A query with no `LIMIT` that projects a heavy column can be refused.** Under the cap every such statement is
    read as a page, and only the page's bodies are fetched. With no `LIMIT` there is no page, so the bodies or
    payload documents of the whole window are joined, and a large window fails with the memory-budget error. State
    a `LIMIT`, however large, to get the page read back (see [`heavy-columns.md`](heavy-columns.md)).
  - **A client that stops reading loses its stream.** A streamed result whose client reads nothing for 20 s ends
    with `DEADLINE_EXCEEDED` and frees its slot. A client that keeps a cursor open between pages of a large result
    must read it within that time, or bound the result with a `LIMIT`. A client that keeps reading must take each
    group of rows within ClickHouse's send timeout (30 s by default), less what its rebuild took when the query
    projects a computed field, or the stream ends with an error. Groups are kept to about `QUERY_STREAM_GROUP_MAX_BYTES` (8 MiB by default) where their size can be estimated, and a stream
    projecting `request_body_full` starts with groups of up to `QUERY_STREAM_REBUILT_GROUP_START_ROWS` rows (16 by
    default); both are new and shared with CSV streaming.
  - **A failure partway through arrives after rows.** A client receives the rows already sent and then an error,
    with no completion, where capped mode never sends part of a result. Clients must treat a stream without
    completion as incomplete.
  - **Streamed results travel uncompressed between ClickHouse and ADAS.** A capped-mode result keeps compression.
  - **ClickHouse must send the `X-ClickHouse-Exception-Tag` response header** (B1), and a proxy between ADAS and
    ClickHouse must pass it on. Otherwise every streamed result is refused with `UNAVAILABLE`.

  The behaviour is in [`flight-sql-endpoint`](../openspec/specs/flight-sql-endpoint/spec.md), "A streamed result is
  paced by its client and ends with it".
- **Anthropic Messages and OpenAI Responses calls are `llm_call`.** Calls to `/anthropic/v1/messages` and
  `/openai/v1/responses` (or `/openai/responses`), which Claude Code, Codex and other native-SDK clients make, used
  to ingest with an empty `event_kind`. Two more kinds take other rows out of the empty one: `count_tokens` for
  `/anthropic/v1/messages/count_tokens`, which is not a model call, and `rate` for `/v1/{id}/rate`. No row with a
  non-empty kind changes. What you will see:
  - **`llm_call` totals rise from the deploy onward.** Counts, tokens, cost and cache hit rates scoped to
    `event_kind = 'llm_call'` now include these clients, so a trend steps up on the deploy day. Totals that do not
    filter on the kind are unchanged, and so is `rate_analytics`.
  - **Pipelines that filter on `event_kind = 'llm_call'` take these rows too.** A row-grain pipeline with that filter
    now processes Anthropic Messages and OpenAI Responses rows as they arrive. For an `llm` pipeline, that adds model
    calls of its own (step P2).
  - **`event_kind = 'rate'` is not a rating count.** The kind follows the path alone, so a `GET` or a failed `POST`
    to a rating path is `rate` with no `rate_analytics` row, and a rating whose path contains `/mcp` is `mcp`. Count
    ratings from `rate_analytics`.
  - **Rows ingested earlier keep the empty kind.** To reclassify a range, backfill it with `"includeIngested": true`
    (`POST /v1/data-sync/backfill`). The re-ingested rows replace the stored ones. This re-reads every blob of the
    range and, with `SYNC_REQUEST_BODY_MODE=delta`, re-encodes its payload rows. The re-ingested rows also carry a new
    `_ingested_at`, so every row-grain enrichment over the table processes them again. Limit the backfill to the
    window your dashboards read. Days whose blobs are gone keep the empty kind.

  The rules are in [`data-sync`](../openspec/specs/data-sync/spec.md), "The event kind is classified from the request
  URI".
- **MCP calls keep their outcome, and secured MCP calls their tool name.** DIAL Core now reports an `mcp` object on
  every MCP call whose request has a JSON-RPC method (method, tool, and the outcome it read from the answer). A POST
  carrying a JSON-RPC response or a batch has none, and keeps empty `mcp_*` columns. ADAS stores the object:
  - **Two new columns:** `mcp_outcome` (`success`, `tool_error` or `error`) and `mcp_error_code` (the JSON-RPC
    code of an `error`). A failed tool call often answers `200`, so `success` counts it as a success. Count failed
    tool calls with `mcp_method = 'tools/call' AND (NOT success OR mcp_outcome IN ('tool_error', 'error'))`;
    `mcp_outcome IN (...)` alone leaves out non-`2xx` answers, whose outcome is NULL, and without the `mcp_method`
    filter it counts JSON-RPC errors of other methods too. Both columns are NULL for a row that is not an MCP call, a
    non-`2xx` answer (see `response_status`), a `2xx` answer DIAL Core did not read (no JSON-RPC response, such as a
    `202`; a compressed answer; one over 4 MiB; a row written while its log writer was behind), an alias or router
    row, a row from a DIAL Core without the field, and rows ingested before the upgrade until they are re-ingested.
    A toolset whose origin compresses its answers therefore has NULL outcomes on every call, even on a current
    DIAL Core.
  - **`mcp_method` and `mcp_tool_call_name` are filled for secured calls** (a secured key, subject or deployment),
    which have no request body, once DIAL Core reports the object. Without it they come from the request body, as
    before.
  - **`mcp_tool_call_name` is set for a `tools/call` only.** A row of another method whose request has a
    `params.name`, such as `prompts/get`, used to store that name and now stores `''`. Rows ingested earlier keep
    theirs until they are re-ingested.
  - **Tool counts step on the deploy day.** From the deploy on, `prompts/get`-style rows lose their name and secured
    tool calls gain one, so the Agentic-depth dashboard's "Distinct tools", "Turns using tools" and tool leaderboard,
    and any rollup or alert grouped by `mcp_tool_call_name`, change, and a window across the deploy mixes both rules.
    To apply the new rule to earlier rows, backfill the range with `"includeIngested": true`, as for `event_kind`
    above.
  - **The Agentic-depth dashboard counts failed MCP calls answered `200`.** Its "Failed", "Failed hops" and
    "Failure %" columns count a hop whose `mcp_outcome` is `tool_error` or `error` as well as one with `success`
    false, so they rise from the deploy on. Rows ingested earlier count by `success` alone until they are
    re-ingested.

  The rules are in [`data-sync`](../openspec/specs/data-sync/spec.md), "Reported MCP call is persisted".

- **The ClickHouse read connection pool is larger where Flight is enabled or CSV streaming is on.** Each read
  client's pool, on every ClickHouse server ADAS reads from, grows from 10 by `2 × FLIGHT_MAX_CONCURRENT_STREAMS` with
  `FLIGHT_ENABLED=true`, in either Flight mode, and by `2 × QUERY_CSV_MAX_CONCURRENT_STREAMS` with
  `QUERY_CSV_STREAMING=true`: 26 with both on at the defaults. The pool is a ceiling every read shares, not a
  reservation; each ADAS instance can hold up to that many read connections to each ClickHouse server at once.

- **The CSV export endpoints can stream an export of any size**, with `QUERY_CSV_STREAMING=true`
  (`POST /v1/queries/execute-csv` and `POST /v1/queries/execute-sql-csv`). The default stays capped mode, unchanged:
  the JSON endpoints' limits of 100 and 1000 rows and the 20 s query budget. A deployment that turns it on gets these,
  on both CSV endpoints and for every client, the UI included:
  - **A request with no limit returns the whole result**, and a stated limit runs as written, above 1000 included. The
    JSON endpoints keep their limits. `include_total` is ignored, and no `X-Total-Count` is sent.
  - **A request with no limit that projects a heavy column can be refused.** In capped mode it reads a page of 100
    rows and fetches only that page's bodies. With no limit there is no page, so the bodies or payload documents of
    the whole window are joined, and a large window is refused with 422 `query_budget_exceeded`; a UI export of
    `request_body*` columns with no limit can go from working to that error. State a limit, however large, to get
    the page read back (see [`heavy-columns.md`](heavy-columns.md)).
  - **An export runs under `QUERY_CSV_STREAM_TIMEOUT`** (default `1h`) rather than `QUERY_BUDGET_TIMEOUT`, and at
    most `QUERY_CSV_MAX_CONCURRENT_STREAMS` (default `4`) run at once on each ADAS instance; a request past that is
    429 `csv_stream_limit_reached`. Each export holds a server thread, and up to two ClickHouse connections, for its
    whole length (see the read connection pool above).
  - **A failure after the first byte ends the connection without completing the response.** Nothing is appended to
    the rows. Clients must treat a transfer that did not complete as an incomplete export. The request metrics record
    it as a 200, so each one is counted on `query.csv.stream.incomplete`, tagged `reason` `client` or `failure`.
  - **A restart ends a running export incomplete.** A rolling update or scale-down waits for running requests only
    for the graceful-shutdown window (30 s by default, `spring.lifecycle.timeout-per-shutdown-phase`) or the pod's
    termination grace period, whichever is shorter, then drops the connection mid-response, which the client sees
    as an incomplete export. Clients start the export again.
  - **A client that stops reading loses its export.** One that reads nothing for 60 s is cut off, and one that keeps
    reading must take each group of rows within ClickHouse's send timeout (30 s by default), less what its rebuild
    took when the query projects a computed field, or it is cut off too.
    Groups are kept to about `QUERY_STREAM_GROUP_MAX_BYTES` (8 MiB by default) where their size can be estimated,
    with up to `QUERY_STREAM_REBUILT_GROUP_START_ROWS` rows (16 by default) per group until a rebuilt body has been
    measured, as on Flight.
  - **A client that buffers the whole response holds the whole export.** Pipe the response through, or keep stating
    a limit. A proxy in front of the HTTP port must let a response start late and run long, and must not buffer it
    whole (see [`kubernetes-exposure.md`](kubernetes-exposure.md#request-and-response-sizes)).
  - **The read user's `SELECT ON system.processes` grant is needed** (step P1), so a statement that is computing its
    next rows when its client goes away mid-download is stopped. A client that leaves before the first row is not
    noticed: its export holds its slot until the first row or `QUERY_CSV_STREAM_TIMEOUT`, whatever the grants.

  The behaviour is in [`query-csv-export`](../openspec/specs/query-csv-export/spec.md), "A streamed CSV export is
  paced by its client and ends with it".

- **[`openapi.json`](openapi.json) describes the wire format more closely.** The service does not change; a client
  generated from the document may need a code change when it is regenerated:
  - Body enums list the lower-case values the service writes (`chat_completion`, `llm`, `table`, `asc`), not the
    constant names. The service still reads any case. Enums that pin their own spelling (`import_action`, the audit
    feed) and the enum query parameters (`resolution_policy`, `kind`, `view`, `state`) are unchanged.
  - The query expression (`Expr`) and page (`PageSpec`) discriminators map each `type` value to its schema, on the
    base schema and on every member published as a `oneOf` of the subtypes; each subtype pins its own `type` value.
  - Filter nodes (`filter`, `having`, a `CASE` branch's `when`) offer only the comparison and logical nodes. The
    subquery predicate and the relation schemas behind it are gone: the SQL surface builds them internally, and no
    body carries them.
  - JSON-valued members publish their real type: dashboard `settings` as `object`, `generation` and the layout and
    `row_limit` members as `integer`. The `JsonNode` schema is gone.
  - Request members that take `null` admit it: a saved query chart's `type`, `x_field` and `y_field`, an access
    entry's `privileges` and `columns`, the dashboard and widget `settings`, a column metadata update's text and flag
    members, a table update's `description` and `tag_order`, and a dashboard's `generation`. The catalog import's
    multipart body is `required`.
  - Response members the service writes as `null` admit it: an access entry's `rows` and `columns`, in the table
    access responses and catalog bundles, and an access import entry's `prev`.

  The rules are in [`openapi-document`](../openspec/specs/openapi-document/spec.md), "Published schemas describe the
  wire format".

---

## 3. Before you deploy

### P1. Only with Flight SQL enabled or CSV streaming on: add a grant to the read user

Skip this step if `FLIGHT_ENABLED` and `QUERY_CSV_STREAMING` are both unset or `false`.

`<reader>` is the user in `CLICKHOUSE_USER` (`default` when unset). Add the grant next to the user's existing grants,
wherever the user is defined. Keep the existing grants: the list is replaced, not merged. A user defined in
configuration **without** any grants list already holds every privilege and needs nothing.

**In the ClickHouse Helm values** (a chart that renders a `users.d` file, often under a key such as `users_xml`):

```xml
<adas_reader>   <!-- the read user's name -->
  <grants>
    <!-- keep the existing grants -->
    <query>GRANT SELECT ON system.processes</query>
  </grants>
</adas_reader>
```

**In a `ClickHouseInstallation`** (ClickHouse operator):

```yaml
spec:
  configuration:
    users:
      <reader>/grants/query:
        # existing grants, as they are now
        # new in 0.25:
        - GRANT SELECT ON system.processes
```

**Only if the user was created with SQL** (`CREATE USER`), not in configuration, run instead:

```sql
GRANT SELECT ON system.processes TO <reader>;
```

Roll out the ClickHouse change. It is safe on 0.24.

**Check:** `SHOW GRANTS FOR <reader>` on the ClickHouse server lists it.

With it, cancelling a Flight call kills its ClickHouse statements. ADAS starts without it, but a cancelled statement
that is still computing then runs on until it answers or reaches `FLIGHT_STREAM_TIMEOUT`, and keeps its
`FLIGHT_MAX_CONCURRENT_STREAMS` slot meanwhile, so a few abandoned heavy queries can refuse every other Flight
client. For a CSV export it stops a statement that is computing its next rows when its client leaves mid-download; it
does not free the slot of an export whose client left before the first row. See
[`clickhouse-server.md`](clickhouse-server.md#read-credential).

### P2. Check `llm` pipelines that filter on `event_kind = 'llm_call'`

Skip this step if no `llm` pipeline filters on `event_kind = 'llm_call'`.

From the deploy onward such a pipeline also processes Anthropic Messages and OpenAI Responses rows, and makes one
model call for each. Before the deploy, count the rows it would add over a recent window:

```sql
SELECT count() FROM dial_usage_log
WHERE event_kind = ''
  AND match(request_uri, '^/+(anthropic/v1/messages|openai/(v1/)?responses)(\\?|$)')
  AND request_time >= now() - INTERVAL 1 DAY;
```

If the volume is too high, narrow the pipeline's filter (for example by deployment) before you deploy.

### P3. Only with your own mapping file or with migrations disabled

Skip this step if `SYNC_MAPPING_FILE` is unset and both migration switches are on.

- **Your own `dial-usage-log.yaml`** (`SYNC_MAPPING_FILE`): copy the `mcp_method`, `mcp_tool_call_name`,
  `mcp_outcome` and `mcp_error_code` entries from `mapping/dial-usage-log.yaml`. Without the first two, secured MCP
  rows keep empty `mcp_*` columns; without the last two, the columns stay `NULL`.
- **`POSTGRES_MIGRATIONS_ENABLED=false`**: apply Postgres `V64` to `V66` by hand, but `V65` only once ClickHouse
  `V21` exists: before the deploy if you apply `V21` by hand, otherwise after the new release's first start, which
  applies it. `V65` makes `SELECT *`, DSL queries without a select, and CSV and Flight previews read the two new
  columns, so before `V21` they fail with `UNKNOWN_IDENTIFIER` on the running release. Without `V65` ingest fills the
  new columns, but no query surface knows them (`unknown field`). `V64` re-describes `event_kind`, and `V66`
  `mcp_method` and `mcp_tool_call_name`.
- **`CLICKHOUSE_MIGRATIONS_ENABLED=false`**: apply ClickHouse `V21` (`ALTER ADD COLUMN`, metadata only, no new grant)
  before the deploy. Startup validation refuses a mapping whose columns the table lacks. With
  `SYNC_VALIDATE_SCHEMA=false` as well, nothing stops that start: rows are written without the two values, their
  blobs are recorded as ingested, and a query that reads the columns, a wildcard included, fails until `V21` is
  applied. Then re-ingest the days written before it.

---

## 4. Rollback

To stay on 0.25 with the old Flight behaviour, set `FLIGHT_STREAM_TIMEOUT` to your `QUERY_BUDGET_TIMEOUT` value and
leave `FLIGHT_MAX_ROWS` unset or at a positive cap.

To go back to 0.24, remove `FLIGHT_MAX_ROWS=-1` first: 0.24 does not accept `-1` and fails every Flight statement
with it. Nothing is stored, and the grant and the newer ClickHouse can stay. 0.24 ignores `mcp_outcome` and
`mcp_error_code`, which stay `NULL` on the rows it writes, and fills `mcp_method` and `mcp_tool_call_name` from the
request body again. If Postgres `V65` was applied but ClickHouse `V21` was not, wildcard reads of `dial_usage_log` on
0.24 fail with `UNKNOWN_IDENTIFIER`; apply `V21` by hand, which 0.24 tolerates.
