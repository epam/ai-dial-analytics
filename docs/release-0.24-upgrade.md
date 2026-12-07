# ADAS 0.24 — upgrade guide

This guide covers moving from **ADAS 0.23.3** to **0.24**. If you run an older build, first follow
[`release-0.23-upgrade.md`](release-0.23-upgrade.md) up to 0.23.3.

Three components ship together in this release and are deployed in one window:

- **ADAS 0.24**
- **[Enrichment Runner](https://github.com/epam/ai-dial-analytics-enrichment-runner) 0.24**
- **[Admin UI](https://github.com/epam/ai-dial-admin-frontend) 0.24**

Every API-level step in this guide is done in the **Admin UI**. Steps on ClickHouse and Kubernetes are done with
`clickhouse-client` and your deploy configuration.

---

## 1. Breaking changes

| # | What changed | What you have to do |
|---|---|---|
| B1 | **ClickHouse must be replicated.** ADAS needs ClickHouse Keeper and a `Replicated` database, on every deployment, a single server included. It refuses to start on an `Atomic` database. | Check the database engine, and convert it if needed (step P1). |
| B2 | **The first start converts every ADAS table** to its replicated form. API and ingest are down while it runs, and a previous-version pod writing during it can lose rows or fail the conversion. | Stop the old ADAS before the new one starts (step P5, deploy step D2). |
| B3 | **`CLICKHOUSE_HOST` must reach the primary ClickHouse pod only.** A Service over all ClickHouse pods works while there is one pod, and stops ADAS from starting once a second replica appears. | Point it at the pod's own host name (step P3). |
| B4 | **The ClickHouse writer user needs four new grants.** Without two of them ADAS does not start. | Add the grants (step P2). |
| B5 | **ADAS and Enrichment Runner must both be 0.24.** The runner contract moves from `4` to `7`, and each refuses the other's previous release, so enrichment stops until both match. | Upgrade both in the same window (deploy steps D1 and D4). |
| B6 | **Chart `y_field` is now a list** in saved-query and dashboard API responses. An older Admin UI cannot show charts from ADAS 0.24. A string is still accepted on write. | Deploy Admin UI 0.24 right after ADAS (deploy step D5). Move any other client that reads `y_field` to the list. |
| B7 | **Catalog export files are format version 4.** An ADAS 0.23 refuses to import them. | Upgrade an environment before you import an export from 0.24 into it. |
| B8 | **Catalog import accepts `resolution_policy=OVERWRITE`** instead of refusing it with `422`. Its responses add the import action `UPDATE`, the result status `updated`, and the members `changes`, `not_applied` and `effects` on each object. | Move any API client that reads import responses to the new values. |
| B9 | **`dial_usage_log` has four new columns**, `root_deployment`, `response_upstream_id`, `mcp_outcome` and `mcp_error_code`. `SELECT *`, CSV exports and Flight results of the table include them. | Make clients that read result columns by position, or check the result's width or schema, read them by name. With your own mapping files or with migrations disabled, see step P6. |
| B10 | **Failed requests have rows in `dial_usage_log`** when DIAL Core writes them, so row counts over the table rise. `rate_analytics` takes a rating only from a call answered with a 2xx status. | Review the queries and dashboards that count rows (step A7). |
| B11 | **The supported ClickHouse floor is 26.3 LTS** (it was 25.3 LTS). ADAS makes no version check, but Flight SQL streaming (`FLIGHT_MAX_ROWS=-1`) and CSV export streaming (`QUERY_CSV_STREAMING=true`) are refused on a server that does not send the `X-ClickHouse-Exception-Tag` response header. | Upgrade ClickHouse to 26.3 LTS or newer before ADAS (see [supported versions](clickhouse-server.md#supported-versions)). It is safe on 0.23.3. Read the one-way data-format note in [`clickhouse-server.md`](clickhouse-server.md#upgrading-past-2510-is-one-way-for-the-data) first. |
| B12 | **Every Flight SQL statement has a new time ceiling**, `FLIGHT_STREAM_TIMEOUT` (default `1h`), in place of `QUERY_BUDGET_TIMEOUT` (default `20s`). A heavy Flight query that was refused at 20 s now runs for up to an hour and holds one of the `FLIGHT_MAX_CONCURRENT_STREAMS` slots meanwhile. | Only with `FLIGHT_ENABLED=true`. To keep the old limit, set `FLIGHT_STREAM_TIMEOUT` to your `QUERY_BUDGET_TIMEOUT` value. |
| B13 | **The ClickHouse read user needs a new grant where Flight SQL is enabled**, `SELECT ON system.processes`. Without it a cancelled Flight statement that is still computing runs on, and keeps its slot, until it answers or reaches `FLIGHT_STREAM_TIMEOUT`. | Add the grant (step P7). |

## 2. What else is new

None of these need action during the upgrade, apart from the pipeline check in step P8 and, with your own mapping
files or migrations disabled, step P6. They are available once all three components run 0.24.

- **Enrichment pipelines can call a DIAL application route** instead of a model. An administrator first allows the
  route in **System Properties → Enrichment routes**; a pipeline can be enabled only for an allowed route.
- **Dry run of a model pipeline.** The Enrichment Runner can send a sample row or group to a pipeline's model or
  application and show what it answers, before the pipeline is enabled. It runs as the person who asks, who needs
  `REGISTRY_ADMIN`, read access to the source and write access to the target. Each dry run counts towards the
  pipeline's daily spend.
- **Per-pipeline input token budget** for group pipelines, set on the pipeline's page. `0` turns the runner's input
  trimming off for that pipeline.
- **Route pipeline outputs** can fill `object` and `map` columns.
- **Charts** can show several series and a legend.
- **Catalog export and import can carry table access** (role grants, system tables included) when you tick the
  option in **Export Config** / **Import Config**. Both need `TABLE_GRANT`. An API client that reads import
  responses must accept their new `access` list.
- **A catalog export can carry less than a full closure**, for an environment that already has the tables. A
  pipeline can be exported without its dependencies, and a table's access alone, optionally for some roles only.
  The import never creates a missing table for these; its preview reports one a pipeline needs, or an access entry
  names, as a failure. The runbook is [`catalog-promotion.md`](catalog-promotion.md).
- **The deployment or route the client called** is stored in `root_deployment` on `dial_usage_log`, tagged
  `deployment`: an alias, router, application, route or model. Cost under what the user called is
  `sum(deployment_price)` grouped by it; `sum(total_price)` counts nested calls more than once. ADAS never fills it
  from `execution_path`, which starts with the interceptor when there is one.
- **The model upstream DIAL Core chose** is stored by its `id` in `response_upstream_id` on `dial_usage_log`, tagged
  `response` next to `response_upstream_uri`. It tells apart upstreams of one model that have no endpoint or share
  one. A request sent to a translator has two rows: the parent names the upstream Core chose although the translator
  answers, and the child row, whose `core_parent_span_id` is the parent's `core_span_id`, names the upstream that
  answered. Leave the parent out when counting requests per upstream.
- **`root_deployment` and `response_upstream_id` read `NULL`** until DIAL Core reports the field, so deploy order does not matter. They also
  read `NULL` on rows ingested before the upgrade, until their blobs are re-ingested; under `delta`, re-ingest whole
  UTC days. `root_deployment` is `NULL` on a call whose per-request key an older Core pod minted during a Core
  rollout, and `response_upstream_id` is `NULL` for an upstream without an id or a deployment without upstreams.
  The behaviour is in [`data-sync`](../openspec/specs/data-sync/spec.md), "Reported root deployment is persisted"
  and "Reported upstream id is persisted".
- **Catalog import can update existing tables and pipelines** with `resolution_policy=OVERWRITE`. Its preview lists
  under each object what the import changes, what it keeps and why, and what the change sets off. A difference it
  cannot apply, such as a column's type, is refused. The runbook is [`catalog-promotion.md`](catalog-promotion.md).
- **A catalog export imports back unchanged** into the environment that wrote it: with `OVERWRITE`, every object of
  an unchanged bundle is skipped. An export from an earlier release still imports. It may still claim `nullable: true`
  for an `object`, `array` or `map` column. A table that already exists is updated from it, but a new table is
  refused, so export it again from 0.24. Postgres migration `V63` corrects such columns in the catalog to
  `nullable: false`; nothing changes in ClickHouse.
- **While Keeper is down**, queries keep working. Row writes, pipeline runs and data-sync requeues fail with `503`
  in about ten seconds rather than waiting out ClickHouse's default two-minute Keeper retry. Data-sync ingest itself
  waits out a short outage.
- **Smaller payload storage under `SYNC_REQUEST_BODY_MODE=delta`.** A large request body that is not JSON (for
  example a chat body cut at the size limit) and repeats an earlier one exactly is stored once. Later rows that
  repeat it have an empty `request_body`; the full body is in `request_body_full`. This matters to SQL and to
  pipelines that read `request_body` as text (`length`, `LIKE`, regular expressions); `json_extract_*` reads as
  before. Once you run `delta` on 0.24, two rules apply:
  - **Re-ingest a UTC day whole, on one release and one configuration.** Re-ingesting part of a day on 0.23,
    under `whole`, with `request_body` left out of ingest, or after changing `SYNC_INLINE_FILES_DROP_TRUNCATED` or
    `SYNC_INLINE_FILES_MAX_SIZE` leaves the empty rows of that day reading `partial` with an empty body until the
    whole day is re-ingested.
  - **To roll back, switch to `whole-with-path` on 0.24, do not go back to 0.23.** 0.23 reads every such row as
    `partial` with an empty body.
- **The recommended catalog** detects the DIAL CLI harness from the new `X-DIAL-CLI-Harness` header (post-deploy
  step A4).
- **A pipeline whose outputs cannot be turned into a model response schema is refused when you enable it**, or
  change it while enabled, with a message naming the output. Before, it was accepted and then silently never ran
  (post-deploy step A3).
- **With `CLICKHOUSE_MIGRATIONS_ENABLED=false`, an ADAS that cannot reach ClickHouse at startup** no longer serves
  unverified: it stays not Ready and answers `503` until a background retry, every
  `CLICKHOUSE_REPLICAS_DISCOVERY_INTERVAL`, has checked the storage.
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
  - **ClickHouse must send the `X-ClickHouse-Exception-Tag` response header** (B11), and a proxy between ADAS and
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
    calls of its own (step P8).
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
  - **The shipped Grafana dashboard `adas-agentic-depth.json` counts failed MCP calls answered `200`** once you
    import its 0.24 version. Its "Failed", "Failed hops" and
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
  - **The read user's `SELECT ON system.processes` grant is needed** (step P7), so a statement that is computing its
    next rows when its client goes away mid-download is stopped. A client that leaves before the first row is not
    noticed: its export holds its slot until the first row or `QUERY_CSV_STREAM_TIMEOUT`, whatever the grants.
  - **ClickHouse must send the `X-ClickHouse-Exception-Tag` response header** (B11), as for Flight. Otherwise every
    streamed export is refused with 503 `clickhouse_unavailable`.

  The behaviour is in [`query-csv-export`](../openspec/specs/query-csv-export/spec.md), "A streamed CSV export is
  paced by its client and ends with it".

- **The OpenAPI document is committed as [`openapi.json`](openapi.json)**, the same document `/v3/api-docs` serves,
  and it describes the wire format more closely. The service does not change; a client generated from the 0.23.3
  `/v3/api-docs` may need a code change when it is regenerated:
  - Every operation has an explicit, unique `operationId`, so operations whose generated name had a `_N` suffix are
    renamed, and the `/v1/queries` operations move to the one tag `Queries`. `x-preview` marks the experimental
    `/v1/queries` operations, and `x-internal` those that are not for API clients.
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

Do these on the running 0.23.3 deployment. Apart from the Appendix A conversion, which needs ADAS stopped, the
P6 changes that go with the deploy and a P8 filter change, none of them changes how 0.23.3 behaves, so they can be
done days ahead. In the commands below, `<db>` is the ADAS ClickHouse database (`default` unless `CLICKHOUSE_DATABASE` is set) and `<writer>` is the user in
`CLICKHOUSE_WRITER_USER` (`default` when unset), not the read-only `CLICKHOUSE_USER`.

**Where each change goes.** In a Kubernetes deployment, configuration changes are made in the deployment's Helm
values (or the ClickHouse operator's `ClickHouseInstallation` resource), not inside a running server or pod. A change
made only inside ClickHouse or with `kubectl edit` is lost on the next redeploy.

| Step | Where |
|---|---|
| P1 checks, P8 count | Read-only SQL on the ClickHouse server, nothing changes. P1 fixes go to the ClickHouse values; a P8 filter change is made in the Admin UI. |
| B11 ClickHouse version, P2 and P7 grants, A5 server settings | The ClickHouse values: the server image, the chart's users and server configuration, or the operator resource. |
| P3 host, P4 probes, P5 strategy, P6 mapping files | The ADAS values (for example the `dial-extension` chart release that deploys ADAS). |
| P6 migrations by hand | SQL on PostgreSQL and on the ClickHouse server. |

### P1. Check ClickHouse: Keeper, macros, database engine

Run on the ClickHouse server, as an administrator:

```sql
SELECT engine FROM system.databases WHERE name = '<db>';                      -- 1
SELECT * FROM system.macros;                                                  -- 2
SELECT count() FROM system.zookeeper WHERE path = '/';                        -- 3
SELECT count() FROM system.clusters WHERE cluster = '<db>';                   -- 4
SELECT name FROM system.tables WHERE database = '<db>' AND name LIKE '\_adas\_replicate\_%';   -- 5
```

| Query | Expected | If not |
|---|---|---|
| 1 | `Replicated` | `Atomic`: convert the database by hand, see [Appendix A](#appendix-a-convert-an-atomic-database-to-replicated). This is the only manual data step. |
| 2 | rows for `shard` and `replica` | Add both macros to the ClickHouse server configuration in its values. The ClickHouse operator sets them by itself. |
| 3 | a number, no error | Keeper is not configured. Add it in the ClickHouse values: embedded in the server on a single node, or a three-member ensemble. |
| 4 | `1` | More than one replica is registered. Make sure only one of them holds ADAS data, and drop the others with `SYSTEM DROP DATABASE REPLICA`. Otherwise the conversion refuses to start, naming each table and replica. |
| 5 | no rows | A conversion was started before. It resumes on the next start, nothing to do. |

A deployment managed by the ClickHouse Kubernetes operator usually already passes all five.

The conversion moves data by hardlink and needs no extra disk space for the data itself. Keep the clocks of the
ClickHouse server and the ADAS pods in sync (NTP): the pipeline safety lag covers only a small skew between them.

### P2. Add four grants to the writer user

Add them next to the user's existing grants, wherever the user is defined. Keep the existing grants: the list is
replaced, not merged. A user defined in configuration **without** any grants list already holds every privilege
and needs nothing; adding a list of only these four would take everything else away.

**In the ClickHouse Helm values** (a chart that renders a `users.d` file, often under a key such as `users_xml`):

```xml
<adas_writer>   <!-- the writer user's name -->
  <grants>
    <!-- keep the existing grants -->
    <query>GRANT SYSTEM SYNC REPLICA ON <db>.*</query>
    <query>GRANT SYSTEM SYNC DATABASE REPLICA ON <db>.*</query>
    <query>GRANT SELECT ON system.clusters</query>
    <query>GRANT SYSTEM MERGES ON <db>.*</query>
  </grants>
</adas_writer>
```

**In a `ClickHouseInstallation`** (ClickHouse operator):

```yaml
spec:
  configuration:
    users:
      <writer>/grants/query:
        # existing grants, as they are now, for example:
        - GRANT SELECT, INSERT, ALTER, CREATE TABLE, DROP TABLE ON <db>.*
        - GRANT SELECT ON system.parts
        - GRANT SELECT ON system.data_skipping_indices
        # new in 0.24:
        - GRANT SYSTEM SYNC REPLICA ON <db>.*
        - GRANT SYSTEM SYNC DATABASE REPLICA ON <db>.*
        - GRANT SELECT ON system.clusters
        - GRANT SYSTEM MERGES ON <db>.*
```

**Only if the user was created with SQL** (`CREATE USER`), not in configuration, run instead:

```sql
GRANT SYSTEM SYNC REPLICA ON <db>.* TO <writer>;
GRANT SYSTEM SYNC DATABASE REPLICA ON <db>.* TO <writer>;
GRANT SELECT ON system.clusters TO <writer>;
GRANT SYSTEM MERGES ON <db>.* TO <writer>;
```

Roll out the ClickHouse change. It is safe on 0.23.3. The full grant list per surface is in
[`clickhouse-server.md`](clickhouse-server.md#writer-credential).

**Check:** `SHOW GRANTS FOR <writer>` on the ClickHouse server lists all four.

| Missing grant | What happens |
|---|---|
| `SYSTEM SYNC REPLICA`, `SYSTEM SYNC DATABASE REPLICA` | ADAS refuses to start and names the grant. Nothing is changed in ClickHouse. |
| `SELECT ON system.clusters` | ADAS starts, logs a WARN every discovery cycle and sends every query to the primary. |
| `SYSTEM MERGES` | The table conversion can give up on a table and fail startup. A restart retries. |

**Only if** the writer user's settings profile has `<constraints>` in the ClickHouse values, allow:

- `insert_keeper_max_retries` (value `8`) and `insert_keeper_retry_max_backoff_ms` (value `2000`). Without that,
  row writes and pipeline runs fail.
- `max_table_size_to_drop` (value `0`), if any ADAS table is larger than the server's limit (50 GB by default).
  Without that, the conversion cannot drop that table's old copy and startup fails.

A profile with no constraints needs nothing.

### P3. Point `CLICKHOUSE_HOST` at the ClickHouse pod

In the ADAS Helm values, set it to a name that reaches only the primary ClickHouse pod: the pod's own DNS name, or
a Service that selects only that pod (such as the operator's per-replica Service). Not a Service over all
ClickHouse pods. For a StatefulSet behind a headless Service the pod name looks like:

```yaml
- name: CLICKHOUSE_HOST
  value: <clickhouse-pod>.<headless-service>.<namespace>.svc.cluster.local
```

`SELECT host_name FROM system.clusters WHERE cluster = '<db>'` shows the name the server reports for itself.

**Check** from the ADAS pod; exactly one address must be printed:

```bash
kubectl exec deploy/<adas-deployment> -- getent hosts <the host name above>
```

One address is not proof on its own: a ClusterIP Service over several pods also prints one. Make sure the name
belongs to a single pod.

This change is safe on 0.23.3 and can be rolled out ahead of the upgrade.

### P4. Split the ADAS health probes

While the conversion runs, the general `/actuator/health` reports DOWN. A startup or liveness probe on it kills the
pod in the middle of the conversion. In the ADAS Helm values, use the dedicated endpoints, and keep the existing
delays and thresholds:

```yaml
startupProbe:
  httpGet: { path: /actuator/health/liveness, port: http }
livenessProbe:
  httpGet: { path: /actuator/health/liveness, port: http }
readinessProbe:
  httpGet: { path: /actuator/health/readiness, port: http }
```

When `MANAGEMENT_SERVER_PORT` is set, use that port instead of `http`. Safe on 0.23.3, and the right setup long
term.

### P5. Set the ADAS deploy strategy to `Recreate`

A rolling update keeps the old pod writing while the new one converts tables. In the ADAS Helm values, set
`strategy.type: Recreate` for this deploy, or plan to scale ADAS to 0 by hand in deploy step D2.

### Do not change the ClickHouse server settings yet

0.24 recommends three server settings (step A5), but ADAS starts without them, and the first one makes 0.23.3 fail
to create tables. Add them after the upgrade.

### P6. Only with your own mapping files or with migrations disabled

Skip this step if `SYNC_MAPPING_FILE` and `SYNC_RATE_MAPPING_FILE` are unset and both migration switches are on.

- **Your own `dial-usage-log.yaml`** (`SYNC_MAPPING_FILE`): copy the `root_deployment`, `response_upstream_id`,
  `mcp_outcome` and `mcp_error_code` entries from `mapping/dial-usage-log.yaml`, and replace your `mcp_method` and
  `mcp_tool_call_name` entries with the file's (`derive: mcp-call`). Without the replaced entries, secured MCP rows
  keep both columns empty; without the new ones, their columns stay `NULL`.
- **Your own `rate-analytics.yaml`** (`SYNC_RATE_MAPPING_FILE`): copy the `response.status` condition (`op: starts-with`, `value: "2"`) from
  `mapping/rate-analytics.yaml`. Without it a failed or refused rate call lands in `rate_analytics`.
- Roll out the changed mapping files together with ADAS 0.24 in step D3, not before: 0.23.3 cannot load the
  `mcp-call` deriver or the `starts-with` condition, and its tables lack the new columns.
- **`POSTGRES_MIGRATIONS_ENABLED=false`**: apply Postgres `V60` to `V66` by hand. `V60`, `V61` and `V65` register the
  columns ClickHouse `V19`, `V20` and `V21` add, so apply each only once its ClickHouse migration exists: before the
  deploy if you apply the ClickHouse migrations by hand, otherwise after the new release's first start, which
  applies them. Applied earlier, they make `SELECT *`, DSL queries without a select, and CSV and Flight previews of
  `dial_usage_log` fail with `UNKNOWN_IDENTIFIER`. Left out, ingest fills the new columns, but no query surface knows
  them (`unknown field`), and nothing warns at startup. The others can go before the deploy: `V62` corrects the
  `budget_outcome` description, `V64` re-describes `event_kind`, and `V66` `mcp_method` and `mcp_tool_call_name`.
  `V63` sets `nullable = false` on `object`, `array` and `map` columns of the catalog, as their ClickHouse columns
  already are; without it an `OVERWRITE` import refuses the table's own bundle because the column's `nullable`
  differs.
- **`CLICKHOUSE_MIGRATIONS_ENABLED=false`**: the first start needs migrations on to convert the tables (see
  Troubleshooting), and that start also applies ClickHouse `V19` to `V21`, which add the four columns with
  `ALTER ADD COLUMN`, a metadata-only change that needs no new grant. If you apply them by hand instead, do it before
  the deploy: startup validation refuses a mapping whose columns the table lacks. With `SYNC_VALIDATE_SCHEMA=false`
  as well, nothing stops that start: rows are written without the values, their blobs are recorded as ingested, and a
  query that reads the columns, a wildcard included, fails until the migrations are applied. Then re-ingest the days
  written before them.

### P7. Only with Flight SQL enabled or CSV streaming on: add a grant to the read user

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
        # new in 0.24:
        - GRANT SELECT ON system.processes
```

**Only if the user was created with SQL** (`CREATE USER`), not in configuration, run instead:

```sql
GRANT SELECT ON system.processes TO <reader>;
```

Roll out the ClickHouse change. It is safe on 0.23.3.

**Check:** `SHOW GRANTS FOR <reader>` on the ClickHouse server lists it.

With it, cancelling a Flight call kills its ClickHouse statements. ADAS starts without it, but a cancelled statement
that is still computing then runs on until it answers or reaches `FLIGHT_STREAM_TIMEOUT`, and keeps its
`FLIGHT_MAX_CONCURRENT_STREAMS` slot meanwhile, so a few abandoned heavy queries can refuse every other Flight
client. For a CSV export it stops a statement that is computing its next rows when its client leaves mid-download; it
does not free the slot of an export whose client left before the first row. See
[`clickhouse-server.md`](clickhouse-server.md#read-credential).

### P8. Check `llm` pipelines that filter on `event_kind = 'llm_call'`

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

### Optional configuration

Five new ADAS keys tune replica routing (`CLICKHOUSE_ROUTING_QUERIES`, `CLICKHOUSE_ROUTING_PIPELINES`,
`CLICKHOUSE_REPLICAS_DISCOVERY_INTERVAL`, `CLICKHOUSE_REPLICAS_SYNC_TIMEOUT`, `CLICKHOUSE_DDL_TASK_TIMEOUT`), see
[`configuration.md`](configuration.md#clickhouse-replicas-and-routing). The defaults fit a single ClickHouse
server; leave them unset. Streaming adds opt-in keys: `FLIGHT_MAX_ROWS=-1` with `FLIGHT_STREAM_TIMEOUT` (see
[`configuration.md`](configuration.md#arrow-flight-sql-endpoint)), `QUERY_CSV_STREAMING` with its timeout and
concurrency cap (see [`configuration.md`](configuration.md#csv-export-streaming)), and the group sizes both share
(see [`configuration.md`](configuration.md#streamed-read-groups)). The runner has no required configuration changes.

---

## 4. Deploy

Expect an outage of ingest, the analytics API and the Admin UI analytics pages for as long as the conversion takes.
The data moves by hardlink, so this is usually short. Ingest catches up on its own afterwards: the poll re-scans the
last `POLL_RESTART_LOOKBACK` (1 hour by default) on start, and blobs older than that are picked up by the next
daily run (`SYNC_CRON`). No usage data is lost.

**D1. Scale the Enrichment Runner to 0** and wait until its pod is gone.

**D2. Stop ADAS 0.23.3.** With `Recreate` this happens by itself in D3. Otherwise scale ADAS to 0 and wait until
every pod is gone. No old ADAS pod may run while 0.24 starts.

**D3. Deploy ADAS 0.24** with the P3–P5 changes and any P6 mapping files, and follow its log:

```bash
kubectl logs -f deploy/<adas-deployment> | grep -iE "convert|replicat|ERROR"
```

You should see a pair of lines per table:

```
Converting plain table '<table>' (<engine>) to its replicated form
Converted '<table>' to its replicated form: <N> rows in <M> ms
```

The pod turns Ready once every table is converted. If it does not, see [Troubleshooting](#6-troubleshooting).
`omitting pipeline '…' from the enrich feed` ERRORs are not part of the conversion; handle them in step A3.

**D4. Deploy Enrichment Runner 0.24 and scale it back** to its previous replica count, once ADAS is Ready. Its pod
becomes Ready only after it has synced pipelines from ADAS, so a Ready runner confirms both sides match.

**D5. Deploy Admin UI 0.24.**

---

## 5. After the deploy

### A1. Check the ClickHouse tables

```sql
SELECT engine, count() FROM system.tables WHERE database = '<db>' GROUP BY engine;   -- only Replicated… engines
SELECT name FROM system.tables WHERE database = '<db>' AND name LIKE '\_adas\_replicate\_%';  -- no rows
```

A materialized view's own storage table (`.inner…`) stays plain; ADAS creates none.

### A2. Check the service in the Admin UI

- **Table 'dial_usage_log'** contains logs from the last few minutes: ingest is running.
- **Pipelines**: the last runs of your scheduled pipelines are successful, and a manual refresh of one succeeds.
- **Tables → Ingest failures** does not grow, and the pipelines' **Failures** do not grow.
- **Dashboards** and **Queries** open, and their charts render.

In the ADAS log there is no WARN about `system.clusters`.

### A3. Find enrichment pipelines that never ran

Search the ADAS log for:

```
omitting pipeline '<name>' from the enrich feed
```

Each name is an enabled pipeline that the runner never receives: its declaration is incomplete, or its outputs do
not compose to a response schema against its target columns. 0.23.3 logged the same ERROR, so you can also run
this search before the upgrade. For each one, open it in **Pipelines**, run **Preview** — it names the output and
column at fault — and fix the declaration, or disable the pipeline. ADAS 0.24 refuses any change to such a
pipeline while it is enabled until the change fixes it, and a catalog import preview reports it as not armable.

### A4. Update `usage-client-identity-live` (only if you imported the recommended catalog)

Skip this if the pipeline does not exist, or if your DIAL CLI does not send the `X-DIAL-CLI-Harness` header.
Re-importing the catalog does not update an existing pipeline, so this is done by hand:

1. **Pipelines → `usage-client-identity-live`**, edit the outputs `client_type` and `dial_cli_harness_name`. Copy
   both expressions from the pipeline of the same name in
   [`recommended-catalog/adas-catalog.json`](recommended-catalog/adas-catalog.json). Save.
2. **Tables → `usage_client_identity`**, update the descriptions of the columns `client_type`, `dial_cli_version`
   and `dial_cli_harness_name` from the same file. Descriptions only; no data changes.
3. Optionally, **Pipelines → `usage-client-identity-live` → Backfill**, over the period since the DIAL CLI started
   sending the header. Rows older than the payload retention keep an empty harness.

After a backfill, `sessions_rollup`, which reads this table, may show **Rebuild needed** on its pipeline page.

### A5. ClickHouse server settings

After some time of stable work, add three settings to the ClickHouse values and roll them out:

| Setting | Where | Value |
|---|---|---|
| `database_replicated_allow_only_replicated_engine` | default profile (`users.d`) | `1` |
| `execute_merges_on_single_replica_time_threshold` | `<merge_tree>` (`config.d`) | `1800` |
| `wait_for_unique_parts_send_before_shutdown_ms` | `<merge_tree>` (`config.d`) | `60000` |

In a chart that renders configuration files:

```xml
<!-- users.d -->
<clickhouse><profiles><default>
  <database_replicated_allow_only_replicated_engine>1</database_replicated_allow_only_replicated_engine>
</default></profiles></clickhouse>

<!-- config.d -->
<clickhouse><merge_tree>
  <execute_merges_on_single_replica_time_threshold>1800</execute_merges_on_single_replica_time_threshold>
  <wait_for_unique_parts_send_before_shutdown_ms>60000</wait_for_unique_parts_send_before_shutdown_ms>
</merge_tree></clickhouse>
```

In a `ClickHouseInstallation`:

```yaml
spec:
  configuration:
    profiles:
      default/database_replicated_allow_only_replicated_engine: 1
    settings:
      merge_tree/execute_merges_on_single_replica_time_threshold: 1800
      merge_tree/wait_for_unique_parts_send_before_shutdown_ms: 60000
```

The last two matter once a second replica is added. The reasons are in
[`clickhouse-replication.md`](clickhouse-replication.md#clickhouse-requirements).

### A6. Optional

- **Deploy strategy.** You may switch ADAS back to `RollingUpdate`. The conversion runs only once, and later starts
  take a lock so two pods never set up storage at the same time.
- **Before adding a second ClickHouse replica**, keep `CLICKHOUSE_HOST` on the primary pod (P3), make sure both ADAS
  users (`CLICKHOUSE_USER` and `CLICKHOUSE_WRITER_USER`) and their grants exist on the new replica too, and that the
  `host_name` each replica reports resolves from the ADAS pod: ADAS reaches the other replicas by that name.

### A7. Review row counts over `dial_usage_log`

A DIAL Core that writes error rows (its `analytics.collectFailedRequests` setting, on by default) adds a row for each
error answer it gives itself (no upstream left, a refusal, a body it cannot parse) and for a stream that breaks after
its headers. ADAS ingests them with its existing mapping. Such a row has no tokens (`total_tokens` and the other token
and price columns are `NULL`, `reasoning_tokens` is `0`), an empty `deployment` when Core answered before it resolved
the deployment, and `success` derived from the status. An enforce-mode refusal by spending limits is a row too, with
`budget_outcome` `exhausted` or `no_budget`.

- **Counts include failed requests**, during an outage one row per request. Filter on `success` to count answered
  requests. Dashboards and saved queries that use `count(*)` over `dial_usage_log` change their numbers, and so do the
  shipped Grafana dashboards in `grafana/dashboards/` that count calls or take latency percentiles without a `success`
  filter, for example the `calls` and `p95_ms` columns of the edge table in `adas-ai-supply-chain.json`: during an
  outage they show more, faster calls.
- **A stream that breaks after its headers** is the one failure that keeps a successful status: it reads `200` and
  `success` true, and only a model call (`event_kind` `llm_call`) with `total_tokens IS NULL` gives it away. An
  answered call whose upstream reported no usage has no `total_tokens` either.
- **`rate_analytics`** takes a rating only from a call answered with a 2xx status, so a failed or refused rate call has
  a row in `dial_usage_log` only. Rows written for failed rate calls before the upgrade stay in `rate_analytics`.

To stop the rows, turn the setting off in DIAL Core.

---

## 6. Troubleshooting

| Symptom | Cause | Action |
|---|---|---|
| Startup fails naming a database engine `Atomic` | P1 | Follow [Appendix A](#appendix-a-convert-an-atomic-database-to-replicated), then redeploy. Nothing was changed. |
| Startup fails: database `<db>` does not exist | The database was never created | Create it with the `Replicated` engine, as in Appendix A step 1 but under its final name. |
| Startup fails naming a `SYSTEM SYNC` grant | P2 not applied | Add the grants and restart. Nothing was changed in ClickHouse. |
| Startup fails: `clickhouse.host … resolves to several addresses`, or `is answered by different replicas` | P3 not applied | Use the pod host name from P3. |
| Startup fails: `Refusing to convert plain tables …` naming replicas | P1 query 4 | Drop the stale replicas with `SYSTEM DROP DATABASE REPLICA`, or empty their copies, then restart. Nothing was changed. |
| The pod restarts during the conversion | P4 not applied | Split the probes. The next start resumes the conversion. |
| Startup fails naming `_adas_replicate_<table>` | The conversion was interrupted | Restart. It resumes and finishes. |
| Startup fails: a row count differed twice for a table | Something wrote during the conversion, or `SYSTEM MERGES` is missing | Make sure only one ADAS pod runs, check P2, restart. |
| Startup fails dropping a twin over `max_table_size_to_drop` | A profile constraint, see P2 | Allow the setting, restart. |
| ERROR `Could not restart merges on '<table>'` | ClickHouse refused to restart merges | Run `SYSTEM START MERGES <db>.<table>` on ClickHouse, then restart ADAS. |
| Startup fails listing plain tables | `CLICKHOUSE_MIGRATIONS_ENABLED=false` | Enable migrations for the first start, so the tables are converted. |
| Startup fails: `Data-sync mapping does not reconcile with table 'dial_usage_log'` | ClickHouse `V19`–`V21` missing, see P6 | Apply them, or enable ClickHouse migrations for the start. |
| `SELECT *` or a query without a select on `dial_usage_log` fails with `UNKNOWN_IDENTIFIER` | Postgres `V60`, `V61` or `V65` applied before its ClickHouse migration, see P6 | Apply ClickHouse `V19`–`V21`. |
| Every Flight stream fails with `UNAVAILABLE`, or every streamed CSV export with 503 `clickhouse_unavailable`, before any row | ClickHouse older than 26.3, or a proxy drops `X-ClickHouse-Exception-Tag` (B11) | Upgrade ClickHouse or fix the proxy, or turn streaming off. |
| WARN `Could not kill statement …: the read user needs SELECT ON system.processes` | P7 not applied | Add the grant. |
| Runner stays not Ready | The runner or ADAS is not 0.24 | Check both image versions. |
| Charts do not render | The Admin UI is older than ADAS 0.24 | Deploy Admin UI 0.24 (D5). |

---

## Appendix A. Convert an `Atomic` database to `Replicated`

Only when step P1 query 1 returned `Atomic`. ADAS never changes a database engine itself. Do this with **ADAS
stopped**, on the ClickHouse server, after Keeper and the macros are in place. Either do it in its own short window
and start 0.23.3 again afterwards (it runs on a `Replicated` database), or do it in the deploy window between D2
and D3.

1. Create a `Replicated` database beside the current one:

   ```sql
   CREATE DATABASE <db>_replicated ENGINE = Replicated('/clickhouse/databases/<db>', '{shard}', '{replica}');
   ```

2. Copy every table into it. The data is attached by hardlink, not copied. This loop creates each table's
   replicated twin, attaches its data and prints both row counts, which must match:

   ```bash
   q() { clickhouse-client -q "$1"; }
   for t in $(q "SELECT name FROM system.tables WHERE database = '<db>' AND engine LIKE '%MergeTree' AND engine NOT LIKE 'Replicated%'"); do
     ddl=$(q "SELECT create_table_query FROM system.tables WHERE database = '<db>' AND name = '$t' FORMAT TSVRaw" \
       | sed -E "s/^CREATE TABLE <db>\./CREATE TABLE <db>_replicated./; s/ENGINE = ([A-Za-z]*)MergeTree/ENGINE = Replicated\1MergeTree/; \
                 s/ SETTINGS / SETTINGS replicated_deduplication_window = 0, replicated_deduplication_window_for_async_inserts = 0, /")
     case "$ddl" in *SETTINGS*) ;; *) ddl="$ddl SETTINGS replicated_deduplication_window = 0, replicated_deduplication_window_for_async_inserts = 0";; esac
     q "$ddl"
     q "ALTER TABLE <db>_replicated.\`$t\` ATTACH PARTITION ALL FROM <db>.\`$t\`"
     echo "$t: $(q "SELECT count() FROM <db>.\`$t\`") -> $(q "SELECT count() FROM <db>_replicated.\`$t\`")"
   done
   ```

   Then check that nothing was left behind; this must return no rows:

   ```sql
   SELECT name, engine FROM system.tables WHERE database = '<db>'
     AND name NOT IN (SELECT name FROM system.tables WHERE database = '<db>_replicated');
   ```

3. Swap the names:

   ```sql
   RENAME DATABASE <db> TO <db>_atomic;
   RENAME DATABASE <db>_replicated TO <db>;
   ```

4. Continue with step P2, or with D3 if you are in the deploy window. Drop `<db>_atomic` once the upgrade is
   verified.

Background on replicated storage: [`clickhouse-replication.md`](clickhouse-replication.md). Exact behaviour of each
change: the specs under [`openspec/specs/`](../openspec/specs/).
