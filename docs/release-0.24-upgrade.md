# ADAS 0.24 — upgrade guide

From **ADAS 0.23.3** to **0.24**. On an older build, first follow [`release-0.23-upgrade.md`](release-0.23-upgrade.md)
up to 0.23.3.

Deploy these three together, in one window. Each refuses the other's previous release:

- **ADAS 0.24**
- **[Enrichment Runner](https://github.com/epam/ai-dial-analytics-enrichment-runner) 0.24** 
- **[Admin UI](https://github.com/epam/ai-dial-admin-frontend) 0.24** 

**Downtime.** On first start ADAS converts every table to a replicated form. Ingest, the analytics API and the Admin UI
analytics pages are down until it finishes. Data moves by hardlink, so this is usually short. No usage data is lost:
ingest catches up by itself.

**Where changes go.** Make every change in the deployment's Helm values (or the ClickHouse operator's
`ClickHouseInstallation`), not inside a running pod. A change made with `kubectl edit` or only inside ClickHouse is
lost on the next redeploy.

**Placeholders.** `<db>` is the ADAS ClickHouse database (`CLICKHOUSE_DATABASE`, default `default`). `<writer>` is
the user in `CLICKHOUSE_WRITER_USER` and `<reader>` the user in `CLICKHOUSE_USER` (both `default` when unset). `<adas>`
is the base URL of the ADAS API.

---

## Checklist

Steps 1–6 are safe on 0.23.3 and can be done days ahead.

| # | Step | Required |
|---|---|---|
| 1 | [Upgrade ClickHouse to 26.3 LTS or newer](#1-upgrade-clickhouse-to-263-lts-or-newer) | Yes |
| 2 | [Check Keeper, macros and the database engine](#2-check-keeper-macros-and-the-database-engine) | Yes |
| 3 | [Add four grants to the writer user](#3-add-four-grants-to-the-writer-user) | Yes |
| 4 | [Point `CLICKHOUSE_HOST` at the primary ClickHouse pod](#4-point-clickhouse_host-at-the-primary-clickhouse-pod) | Yes |
| 5 | [Split the ADAS health probes](#5-split-the-adas-health-probes) | Yes |
| 6 | [Set the ADAS deploy strategy to `Recreate`](#6-set-the-adas-deploy-strategy-to-recreate) | Yes |
| 7 | [Add a grant to the read user](#7-add-a-grant-to-the-read-user) | With `FLIGHT_ENABLED=true` or `QUERY_CSV_STREAMING=true` |
| 8 | [Check `llm` pipelines that filter on `event_kind = 'llm_call'`](#8-check-llm-pipelines-that-filter-on-event_kind--llm_call) | If such pipelines exist |
| 9 | [Prepare mapping files and manual migrations](#9-prepare-mapping-files-and-manual-migrations) | With your own mapping files or migrations disabled |
| 10 | [Deploy](#10-deploy) (runner down → ADAS → runner → Admin UI) | Yes |
| 11 | [Verify](#11-verify) | Yes |
| 12 | [Fix pipelines that never ran](#12-fix-pipelines-that-never-ran) | If the log names any |
| 13 | [Add ClickHouse server settings](#13-add-clickhouse-server-settings) | Yes, after some stable days |
| 14 | [Re-import the recommended catalog](#14-re-import-the-recommended-catalog) | If you imported it earlier |
| 15 | [Switch the log shipper to zstd](#15-switch-the-log-shipper-to-zstd) | Optional, after step 10 |
| 16 | [Tell API clients, dashboard owners and failure-ledger operators](#changes-for-api-clients-and-data-users) | Yes |

Do **not** add the ClickHouse server settings of step 13 before the upgrade: 0.23.3 then fails to create tables.

---

## Before the deploy

### 1. Upgrade ClickHouse to 26.3 LTS or newer

Where: ClickHouse values (server image). The supported floor moves from 25.3 LTS to 26.3 LTS. ADAS does not check the
version, but Flight SQL and CSV streaming are refused on an older server. Read the
[one-way data-format note](clickhouse-server.md#upgrading-past-2510-is-one-way-for-the-data) first. See
[supported versions](clickhouse-server.md#supported-versions).

### 2. Check Keeper, macros and the database engine

ADAS 0.24 needs ClickHouse Keeper and a `Replicated` database on every deployment, a single server included. Run on
the ClickHouse server as an administrator (read-only):

```sql
SELECT engine FROM system.databases WHERE name = '<db>';                      -- 1
SELECT * FROM system.macros;                                                  -- 2
SELECT count() FROM system.zookeeper WHERE path = '/';                        -- 3
SELECT count() FROM system.clusters WHERE cluster = '<db>';                   -- 4
SELECT name FROM system.tables WHERE database = '<db>' AND name LIKE '\_adas\_replicate\_%';   -- 5
```

| Query | Expected | If not |
|---|---|---|
| 1 | `Replicated` | `Atomic`: convert it by hand, see [Appendix A](#appendix-a-convert-an-atomic-database-to-replicated). |
| 2 | rows for `shard` and `replica` | Add both macros to the ClickHouse server configuration. |
| 3 | a number, no error | Configure Keeper: embedded on a single node, or a three-member ensemble. |
| 4 | `1` | Keep only the replica that holds ADAS data; drop the others with `SYSTEM DROP DATABASE REPLICA`. |
| 5 | no rows | An earlier conversion was interrupted. It resumes on the next start; nothing to do. |

A deployment managed by the ClickHouse operator usually passes all five. Keep the clocks of ClickHouse and the ADAS
pods in sync (NTP).

### 3. Add four grants to the writer user

Where: ClickHouse values. **Keep the existing grants** — the list is replaced, not merged. A user defined in
configuration with **no** grants list already holds every privilege: change nothing, or you take everything else away.

`users.d` file in a Helm chart (often under a key such as `users_xml`):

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

`ClickHouseInstallation`:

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

User created with SQL (`CREATE USER`) instead:

```sql
GRANT SYSTEM SYNC REPLICA ON <db>.* TO <writer>;
GRANT SYSTEM SYNC DATABASE REPLICA ON <db>.* TO <writer>;
GRANT SELECT ON system.clusters TO <writer>;
GRANT SYSTEM MERGES ON <db>.* TO <writer>;
```

**Check:** `SHOW GRANTS FOR <writer>` lists all four.

**Only if** the writer's settings profile has `<constraints>`, allow `insert_keeper_max_retries` (`8`) and
`insert_keeper_retry_max_backoff_ms` (`2000`), and, if any ADAS table is over the server's drop limit (50 GB by
default), `max_table_size_to_drop` (`0`).

Full grant list: [`clickhouse-server.md`](clickhouse-server.md#writer-credential).

### 4. Point `CLICKHOUSE_HOST` at the primary ClickHouse pod

Where: ADAS values. Use the pod's own DNS name, or a Service that selects only that pod — **not** a Service over all
ClickHouse pods (ADAS refuses to start once a second replica appears behind it).

```yaml
- name: CLICKHOUSE_HOST
  value: <clickhouse-pod>.<headless-service>.<namespace>.svc.cluster.local
```

`SELECT host_name FROM system.clusters WHERE cluster = '<db>'` shows the name the server reports for itself.

**Check:** `kubectl exec deploy/<adas-deployment> -- getent hosts <host>` prints exactly one address, and the name
belongs to a single pod (a ClusterIP Service over several pods also prints one address).

### 5. Split the ADAS health probes

Where: ADAS values. `/actuator/health` reports DOWN during the conversion, so a probe on it kills the pod mid-way.
Keep the existing delays and thresholds:

```yaml
startupProbe:
  httpGet: { path: /actuator/health/liveness, port: http }
livenessProbe:
  httpGet: { path: /actuator/health/liveness, port: http }
readinessProbe:
  httpGet: { path: /actuator/health/readiness, port: http }
```

With `MANAGEMENT_SERVER_PORT` set, use that port instead of `http`.

### 6. Set the ADAS deploy strategy to `Recreate`

Where: ADAS values, `strategy.type: Recreate`. A rolling update keeps the old pod writing during the conversion,
which can lose rows or fail it. Alternatively, scale ADAS to 0 by hand in step 10.

### 7. Add a grant to the read user

Only with `FLIGHT_ENABLED=true` or `QUERY_CSV_STREAMING=true`. Where: ClickHouse values. Same rules as step 3: keep
the existing grants; a user with no grants list needs nothing.

```xml
<adas_reader>   <!-- the read user's name -->
  <grants>
    <!-- keep the existing grants -->
    <query>GRANT SELECT ON system.processes</query>
  </grants>
</adas_reader>
```

```yaml
# ClickHouseInstallation
spec:
  configuration:
    users:
      <reader>/grants/query:
        # existing grants, as they are now
        - GRANT SELECT ON system.processes
```

Or with SQL: `GRANT SELECT ON system.processes TO <reader>;`

**Check:** `SHOW GRANTS FOR <reader>` lists it. Without it, a cancelled Flight query or abandoned CSV export keeps
running and holds its concurrency slot until it finishes or times out. See
[`clickhouse-server.md`](clickhouse-server.md#read-credential).

### 8. Check `llm` pipelines that filter on `event_kind = 'llm_call'`

From 0.24, Anthropic Messages and OpenAI Responses calls are classified `llm_call`, so such a pipeline makes one extra
model call per such row. Count what it would add:

```sql
SELECT count() FROM dial_usage_log
WHERE event_kind = ''
  AND match(request_uri, '^/+(anthropic/v1/messages|openai/(v1/)?responses)(\\?|$)')
  AND request_time >= now() - INTERVAL 1 DAY;
```

If that is too many, narrow the pipeline's filter in the Admin UI (for example by deployment) before deploying.

### 9. Prepare mapping files and manual migrations

Skip if `SYNC_MAPPING_FILE` and `SYNC_RATE_MAPPING_FILE` are unset and both migration switches are on.

- **Own `dial-usage-log.yaml`:** copy the `root_deployment`, `response_upstream_id`, `mcp_outcome` and
  `mcp_error_code` entries from `mapping/dial-usage-log.yaml`, and replace your `mcp_method` and `mcp_tool_call_name`
  entries with the file's (`derive: mcp-call`).
- **Own `rate-analytics.yaml`:** copy the `response.status` condition (`op: starts-with`, `value: "2"`) from
  `mapping/rate-analytics.yaml`.
- Roll out changed mapping files **together with ADAS 0.24**, not before: 0.23.3 cannot load them.
- **`CLICKHOUSE_MIGRATIONS_ENABLED=false`:** turn it on for the first 0.24 start. That start converts the tables and
  applies ClickHouse `V19`–`V21` (four new `dial_usage_log` columns, metadata-only). If you apply `V19`–`V21` by hand,
  do it before the deploy.
- **`POSTGRES_MIGRATIONS_ENABLED=false`:** apply Postgres `V60`–`V66` by hand. Apply `V60`, `V61` and `V65` only
  **after** ClickHouse `V19`, `V20` and `V21` respectively exist; too early, `SELECT *` on `dial_usage_log` fails with
  `UNKNOWN_IDENTIFIER`; left out, no query can read the new columns. `V62`, `V63`, `V64` and `V66` can go before the
  deploy.

---

## 10. Deploy

1. **Scale the Enrichment Runner to 0** and wait until its pod is gone.
2. **Stop ADAS 0.23.3.** With `Recreate` this happens by itself. Otherwise scale to 0 and wait until every pod is gone.
   No old pod may run while 0.24 starts.
3. **Deploy ADAS 0.24** (with steps 4–6 and any step 9 mapping files) and follow the log:

   ```bash
   kubectl logs -f deploy/<adas-deployment> | grep -iE "convert|replicat|ERROR"
   ```

   Expect a pair of lines per table:

   ```
   Converting plain table '<table>' (<engine>) to its replicated form
   Converted '<table>' to its replicated form: <N> rows in <M> ms
   ```

   The pod turns Ready once every table is converted. If not, see [Troubleshooting](#troubleshooting).
4. **Deploy Enrichment Runner 0.24** and scale it back to its previous replica count once ADAS is Ready. A Ready
   runner confirms ADAS and the runner match.
5. **Deploy Admin UI 0.24.**

---

## After the deploy

### 11. Verify

On ClickHouse:

```sql
SELECT engine, count() FROM system.tables WHERE database = '<db>' GROUP BY engine;   -- only Replicated… engines
SELECT name FROM system.tables WHERE database = '<db>' AND name LIKE '\_adas\_replicate\_%';  -- no rows
```

A materialized view's `.inner…` table stays plain; that is expected.

In the Admin UI:

- **Table `dial_usage_log`** has logs from the last few minutes.
- **Pipelines:** recent scheduled runs succeeded; a manual refresh succeeds.
- **Tables → Ingest failures** and pipeline **Failures** do not grow.
- **Dashboards** and **Queries** open and their charts render.

In the ADAS log: no WARN about `system.clusters`.

### 12. Fix pipelines that never ran

Search the ADAS log for `omitting pipeline '<name>' from the enrich feed`. Each name is an enabled pipeline the runner
never received (0.23.3 logged the same ERROR). Open it in **Pipelines**, run **Preview** (it names the faulty output),
and fix it or disable it. 0.24 refuses other changes to such a pipeline while it is enabled.

### 13. Add ClickHouse server settings

After some days of stable work, add to the ClickHouse values and roll out:

| Setting | Where | Value |
|---|---|---|
| `database_replicated_allow_only_replicated_engine` | default profile (`users.d`) | `1` |
| `execute_merges_on_single_replica_time_threshold` | `<merge_tree>` (`config.d`) | `1800` |
| `wait_for_unique_parts_send_before_shutdown_ms` | `<merge_tree>` (`config.d`) | `60000` |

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

```yaml
# ClickHouseInstallation
spec:
  configuration:
    profiles:
      default/database_replicated_allow_only_replicated_engine: 1
    settings:
      merge_tree/execute_merges_on_single_replica_time_threshold: 1800
      merge_tree/wait_for_unique_parts_send_before_shutdown_ms: 60000
```

Reasons: [`clickhouse-replication.md`](clickhouse-replication.md#clickhouse-requirements).

You may also switch ADAS back to `RollingUpdate`: the conversion runs once, and later starts take a lock.

### 14. Re-import the recommended catalog

Only if you imported the [recommended catalog](recommended-catalog/README.md) earlier. The 0.24 bundle detects the DIAL
CLI harness from the `X-DIAL-CLI-Harness` header (new `usage-client-identity-live` expressions and
`usage_client_identity` column descriptions). In the Admin UI, open **Import Config**, choose
[`recommended-catalog/adas-catalog.json`](recommended-catalog/adas-catalog.json) and the **Overwrite** policy:

1. **Preview first.** Each changed object shows as `UPDATE`, with what the import changes. Overwrite brings every
   catalog object to the bundle, so a local edit to a catalog pipeline's expressions or a column's description is
   replaced. Columns you added, cron triggers, TTLs and columns you marked `sensitive` are kept. An object it cannot
   update shows as `FAIL` with the reason.
2. **Import.** Needs `TABLE_MODIFY` on each updated table and `REGISTRY_ADMIN`. Importing again changes nothing.
3. **Re-arm `sessions_rollup`** if its entry has `rearm_required`. It rebuilds from zero once armed.
4. Optional: **Backfill `usage-client-identity-live`** if its entry has `existing_rows_not_rederived`, over the period
   since the DIAL CLI started sending the header. Rows past the payload retention keep an empty harness.

Details: [`catalog-promotion.md`](catalog-promotion.md), step 7.

### 15. Switch the log shipper to zstd

ADAS 0.24 reads usage-log blobs compressed with **gzip or zstd**. It detects the format from each blob's leading bytes,
not its name, so blobs of both formats can sit under the same prefix. A shipper writing zstd spends far less CPU on
compression than one writing gzip, and its blobs are smaller.

1. **Deploy ADAS 0.24 first** (step 10). An older ADAS parks every zstd blob as `corrupt_gzip`.
2. Set the shipper's blob sink to zstd, for example `compression: zstd` on a Vector `azure_blob`, `aws_s3` or
   `gcp_cloud_storage` sink. Every other reader of the blob prefix must also read zstd.
   **Keep the zstd level at 19 or below** (the default, 3, balances CPU and ratio well), and leave long-distance
   matching off. ADAS reads a zstd window of up to 8 MiB; levels 20 and above, and long-distance matching, use larger
   windows, and ADAS parks a blob with such a window as `unsupported_format`.
3. Watch the switch on the `sync.blobs.format` counter: the `format=zstd` series rises as `format=gzip` falls. The
   `format=unsupported` series stays at zero; it also counts zstd blobs refused for a window over 8 MiB.
4. Check that the failure ledger has no `corrupt_zstd` or `unsupported_format` entries:

   ```bash
   curl -s "<adas>/v1/data-sync/failures?reason=corrupt_zstd"
   curl -s "<adas>/v1/data-sync/failures?reason=unsupported_format"
   ```

### Adding a second ClickHouse replica later

Keep `CLICKHOUSE_HOST` on the primary pod (step 4), create both ADAS users and their grants on the new replica, and
make sure the `host_name` each replica reports resolves from the ADAS pod.

---

## Troubleshooting

| Symptom | Fix |
|---|---|
| Startup fails naming database engine `Atomic` | [Appendix A](#appendix-a-convert-an-atomic-database-to-replicated), then redeploy. Nothing was changed. |
| Startup fails: database `<db>` does not exist | Create it with the `Replicated` engine (Appendix A step 1, under its final name). |
| Startup fails naming a `SYSTEM SYNC` grant | Step 3, restart. Nothing was changed. |
| Startup fails: `clickhouse.host … resolves to several addresses` or `is answered by different replicas` | Step 4. |
| Startup fails: `Refusing to convert plain tables …` naming replicas | Step 2 query 4: drop stale replicas with `SYSTEM DROP DATABASE REPLICA`, restart. |
| Pod restarts during the conversion | Step 5. The next start resumes the conversion. |
| Startup fails naming `_adas_replicate_<table>` | Interrupted conversion. Restart; it resumes. |
| Startup fails: a row count differed twice for a table | Something wrote during the conversion, or `SYSTEM MERGES` is missing. Ensure one ADAS pod, check step 3, restart. |
| Startup fails dropping a table over `max_table_size_to_drop` | Allow the setting in the profile constraints (step 3), restart. |
| ERROR `Could not restart merges on '<table>'` | `SYSTEM START MERGES <db>.<table>` on ClickHouse, restart ADAS. |
| Startup fails listing plain tables | `CLICKHOUSE_MIGRATIONS_ENABLED=false`: enable it for the first start (step 9). |
| Startup fails: `Data-sync mapping does not reconcile with table 'dial_usage_log'` | ClickHouse `V19`–`V21` missing: apply them or enable ClickHouse migrations (step 9). |
| `SELECT *` on `dial_usage_log` fails with `UNKNOWN_IDENTIFIER` | Postgres `V60`/`V61`/`V65` applied too early: apply ClickHouse `V19`–`V21` (step 9). |
| Every Flight stream fails `UNAVAILABLE`, or every streamed CSV export 503 `clickhouse_unavailable` | ClickHouse older than 26.3 (step 1), or a proxy drops the `X-ClickHouse-Exception-Tag` header. Fix it, or turn streaming off. |
| WARN `Could not kill statement …: the read user needs SELECT ON system.processes` | Step 7. |
| WARN about `system.clusters` every discovery cycle | `SELECT ON system.clusters` missing (step 3). ADAS sends every query to the primary meanwhile. |
| Failure ledger fills with `unsupported_format` after the zstd switch | zstd level 20 or above, or long-distance matching, on the shipper (step 15). Fix the shipper; the parked blobs stay unreadable. |
| Runner stays not Ready | ADAS or the runner is not 0.24. |
| Charts do not render | Admin UI is older than 0.24. |

### Rollback notes

- 0.23.3 runs on the converted `Replicated` database.
- A catalog export written by 0.24 (format version 4) cannot be imported into 0.23.
- With `SYNC_REQUEST_BODY_MODE=delta`, do not go back to 0.23: switch to `whole-with-path` on 0.24 instead. 0.23 reads
  deduplicated rows as `partial` with an empty body.
- After the zstd switch (step 15), switch the shipper back to gzip **before** rolling back to 0.23, and roll back only
  once no zstd blob is left to read. If 0.23 has already parked zstd blobs as `corrupt_gzip`, upgrade again and
  requeue them:

  ```bash
  curl -s -X POST "<adas>/v1/data-sync/failures/retry" -H 'Content-Type: application/json' \
    -d '{"state": "parked", "reason": "corrupt_gzip"}'
  ```

---

## Changes for API clients and data users

No operator action, but forward these to the owners of API clients, dashboards, saved queries and pipelines, and
[the failure-ledger changes](#changes-for-operators-of-the-failure-ledger) to whoever alerts on or requeues ingest
failures.

| Change | What they must do |
|---|---|
| Chart `y_field` is a **list** in saved-query and dashboard responses (a string is still accepted on write). | Clients that read `y_field` read a list. |
| `dial_usage_log` has four new columns: `root_deployment`, `response_upstream_id`, `mcp_outcome`, `mcp_error_code`. They appear in `SELECT *`, CSV and Flight results. | Read result columns by name, not position. |
| **Failed requests have rows** in `dial_usage_log` when DIAL Core writes them (`analytics.collectFailedRequests`, on by default). Row counts and latency percentiles without a `success` filter change, the shipped Grafana dashboards included. `rate_analytics` takes ratings from 2xx calls only. | Filter on `success` to count answered requests. |
| **Anthropic Messages and OpenAI Responses calls are `llm_call`** (before: empty `event_kind`). New kinds `count_tokens` and `rate`. `llm_call` totals step up on the deploy day. | Count ratings from `rate_analytics`, not `event_kind = 'rate'`. To reclassify old rows, backfill with `"includeIngested": true` (re-reads blobs and re-runs row-grain enrichments; keep the range small). |
| **MCP:** `mcp_outcome` / `mcp_error_code` added; secured calls now get `mcp_method` and `mcp_tool_call_name`; `mcp_tool_call_name` is set for `tools/call` only. Tool counts step on the deploy day; `adas-agentic-depth.json` (0.24 version) counts `200`-answered failures. | Count failed tool calls with `mcp_method = 'tools/call' AND (NOT success OR mcp_outcome IN ('tool_error', 'error'))`. |
| `root_deployment` and `response_upstream_id` read `NULL` until DIAL Core reports them, and on rows ingested before the upgrade until re-ingested. | Cost under what the user called: `sum(deployment_price)` grouped by `root_deployment`. |
| Under `SYNC_REQUEST_BODY_MODE=delta`, a repeated large non-JSON request body is stored once; later rows have an empty `request_body`. Re-ingest a UTC day whole, on one release and configuration. | Read such bodies from `request_body_full`. |
| Catalog export is **format version 4**; import accepts `resolution_policy=OVERWRITE` and adds action `UPDATE`, status `updated`, members `changes`, `not_applied`, `effects` and an `access` list. | Upgrade the target environment before importing; update clients that parse import responses. See [`catalog-promotion.md`](catalog-promotion.md). |
| An `llm` pipeline whose outputs do not form a model response schema is **refused on enable** (before: accepted, never ran). | Fix it as in step 12. |
| Flight SQL statements run under `FLIGHT_STREAM_TIMEOUT` (default `1h`) instead of `QUERY_BUDGET_TIMEOUT` (`20s`). | To keep the old limit, set `FLIGHT_STREAM_TIMEOUT` to the `QUERY_BUDGET_TIMEOUT` value. |
| The OpenAPI document is committed as [`openapi.json`](openapi.json): unique `operationId`s (some renamed), lower-case enum values, typed JSON members, explicit nullables. The wire format does not change. | Regenerated clients may need code changes. See [`openapi-document`](../openspec/specs/openapi-document/spec.md). |
| In [`openapi.json`](openapi.json), these request members admit `null`: a query literal's `value` (sent with `value_type` `null`), an access entry's `rows` (`PUT /v1/tables/{name}/access`), a schema patch's `ttl`, and the `time` of a saved query and a dashboard. Each reference member is published as `oneOf` its schema and `null`. | Regenerate; code that builds these members may now pass `null`. |
| Free-form objects publish `additionalProperties: true`: the dashboard and widget `settings`, in requests and responses, and the OTLP export request bodies. Generated clients typed them as objects with no members. | Regenerate; drop casts or workarounds that sent settings past the old type. |

Exact rules: [`data-sync`](../openspec/specs/data-sync/spec.md),
[`flight-sql-endpoint`](../openspec/specs/flight-sql-endpoint/spec.md),
[`query-csv-export`](../openspec/specs/query-csv-export/spec.md),
[`openapi-document`](../openspec/specs/openapi-document/spec.md) ("Published schemas describe the wire format").

### Changes for operators of the failure ledger

| Change | What they must do |
|---|---|
| New reason `corrupt_zstd` (deterministic): a zstd blob whose stream is invalid. | Include it in alerts and dashboards on parked failures. |
| New reason `unsupported_format` (deterministic): a blob whose leading bytes are neither gzip nor zstd, or a zstd blob whose window is over 8 MiB (zstd level 20 or above, or long-distance matching). **A blob with no gzip header was `corrupt_gzip` before**; it is now `unsupported_format`. Entries already recorded keep their code. | Filters and requeues by `reason=corrupt_gzip` no longer match such blobs; use `unsupported_format`. |
| A zstd stream that ends early is `read_error` (transient), like a gzip stream that ends early. | None. |

Exact rules: [`data-sync`](../openspec/specs/data-sync/spec.md),
[`data-sync-failures`](../openspec/specs/data-sync-failures/spec.md).

### New, opt-in streaming

Both are off by default. Before turning either on: ClickHouse 26.3+ (step 1), the read grant (step 7), and any proxy
between ADAS and ClickHouse passes the `X-ClickHouse-Exception-Tag` header.

- **Flight SQL** (`FLIGHT_MAX_ROWS=-1`): results of any size; a query without `LIMIT` returns everything.
- **CSV export** (`QUERY_CSV_STREAMING=true`): exports of any size from `execute-csv` / `execute-sql-csv`, under
  `QUERY_CSV_STREAM_TIMEOUT` (default `1h`), at most `QUERY_CSV_MAX_CONCURRENT_STREAMS` (default `4`) per instance,
  above that `429`. A proxy in front of ADAS must not buffer the response whole and must allow long responses (see
  [`kubernetes-exposure.md`](kubernetes-exposure.md#request-and-response-sizes)). A pod restart ends running exports.
- In both, a query without a limit that projects a heavy column can be refused for memory (see
  [`heavy-columns.md`](heavy-columns.md)), a client that stops reading is cut off, and a failure mid-way arrives
  after rows, so clients must treat a stream without completion as incomplete.
- The ClickHouse read pool per ADAS instance and ClickHouse server grows from 10 by `2 × FLIGHT_MAX_CONCURRENT_STREAMS`
  (with `FLIGHT_ENABLED=true`) and `2 × QUERY_CSV_MAX_CONCURRENT_STREAMS` (with CSV streaming): 26 with both at
  defaults.

Keys: [`configuration.md`](configuration.md#arrow-flight-sql-endpoint),
[CSV export streaming](configuration.md#csv-export-streaming), [streamed read groups](configuration.md#streamed-read-groups).
New replica-routing keys ([`configuration.md`](configuration.md#clickhouse-replicas-and-routing)) fit a single server
by default; leave them unset.

### Other behaviour worth knowing

- **Keeper down:** queries keep working; row writes, pipeline runs and data-sync requeues fail with `503` in about 10 s.
- **`CLICKHOUSE_MIGRATIONS_ENABLED=false` and ClickHouse unreachable at startup:** ADAS stays not Ready and answers
  `503` until a background retry verifies the storage.

### New features

Available once all three components run 0.24: enrichment pipelines calling a DIAL application route (allowed in
**System Properties → Enrichment routes**); dry run of a model pipeline; per-pipeline input token budget; route
outputs filling `object` and `map` columns; multi-series charts with a legend; catalog export/import of table access
and of partial closures ([`catalog-promotion.md`](catalog-promotion.md)); the recommended catalog detecting the DIAL
CLI harness (step 14).

---

## Appendix A. Convert an `Atomic` database to `Replicated`

Only if step 2 query 1 returned `Atomic`. ADAS never changes a database engine. Do this with **ADAS stopped**, after
Keeper and the macros are in place: either in its own short window (then start 0.23.3 again; it runs on a
`Replicated` database), or in the deploy window between steps 10.2 and 10.3.

1. Create a `Replicated` database beside the current one:

   ```sql
   CREATE DATABASE <db>_replicated ENGINE = Replicated('/clickhouse/databases/<db>', '{shard}', '{replica}');
   ```

2. Copy every table into it. Data is attached by hardlink, not copied. The loop prints both row counts, which must
   match:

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

   Then check nothing was left behind (must return no rows):

   ```sql
   SELECT name, engine FROM system.tables WHERE database = '<db>'
     AND name NOT IN (SELECT name FROM system.tables WHERE database = '<db>_replicated');
   ```

3. Swap the names:

   ```sql
   RENAME DATABASE <db> TO <db>_atomic;
   RENAME DATABASE <db>_replicated TO <db>;
   ```

4. Continue with step 3, or with step 10.3 in the deploy window. Drop `<db>_atomic` once the upgrade is verified.

Background: [`clickhouse-replication.md`](clickhouse-replication.md). Exact behaviour of each change: the specs under
[`openspec/specs/`](../openspec/specs/).
