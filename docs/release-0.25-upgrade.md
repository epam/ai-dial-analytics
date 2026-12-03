# ADAS 0.25 — upgrade notes

What an environment has to do to move from **0.24** to **0.25**. An environment on an earlier build first
follows [`release-0.24-upgrade.md`](release-0.24-upgrade.md).

## Root deployment on `dial_usage_log`

DIAL Core reports, on every analytics record of a request, the deployment or route the client called: an alias,
router, application, route or model. ADAS stores it in the nullable column `root_deployment` of `dial_usage_log`,
tagged `deployment` (see [`data-sync`](../openspec/specs/data-sync/spec.md), "Reported root deployment is
persisted"). Cost under what the user called is `sum(deployment_price)` grouped by it; `sum(total_price)` counts
nested calls more than once.

- **Migrations.** ClickHouse `V19` adds the column with `ALTER ADD COLUMN`, a metadata-only change that needs no new
  grant. Postgres `V60` adds its catalog row. With `CLICKHOUSE_MIGRATIONS_ENABLED=false`, apply `V19` by hand
  **before** starting the new build: startup validation refuses a mapping whose columns the table lacks. With
  `SYNC_VALIDATE_SCHEMA=false` as well, nothing stops that start: rows are then written without the value, their
  blobs are recorded as ingested, and a query that reads the column, a wildcard included, fails until `V19` is
  applied. Re-ingest the days written before it. With `POSTGRES_MIGRATIONS_ENABLED=false`, apply `V60` by hand too:
  without it ingest fills the column, but no query surface knows it (`unknown field`), and nothing warns at startup.
- **Wildcard results gain a column.** `SELECT *` and CSV exports of `dial_usage_log` now include `root_deployment`;
  a client that reads columns by position must read them by name.
- **A custom mapping file needs the entry.** With `SYNC_MAPPING_FILE` set to your own copy, copy the
  `root_deployment` entry from `mapping/dial-usage-log.yaml`. Without it the column stays `NULL`.
- **Deploy order does not matter.** Until DIAL Core reports the field, the column reads `NULL`. During a DIAL Core
  rollout, a call whose per-request key an older Core pod minted also reads `NULL`.
- **Rows ingested earlier read `NULL`** until their blobs are re-ingested. ADAS never fills the column from
  `execution_path`: with an interceptor the path starts with the interceptor.
- **Rollback.** 0.24 does not declare the column, so it ignores it, and the column reads `NULL` on the rows 0.24
  ingests.

| Change | Effect | Action |
|---|---|---|
| `root_deployment` on `dial_usage_log` (ClickHouse `V19`, Postgres `V60`) | New nullable `deployment` column holds the deployment or route the client called; earlier rows read `NULL` | With ClickHouse migrations disabled, apply `V19` before starting the new build; with Postgres migrations disabled, apply `V60`; copy the entry into a custom mapping file |

## Upstream id and error rows on `dial_usage_log`

DIAL Core reports the `id` of the model upstream it chose for a request as `response.upstream_id`. ADAS stores it in
the nullable column `response_upstream_id` of `dial_usage_log`, tagged `response` next to `response_upstream_uri`
(see [`data-sync`](../openspec/specs/data-sync/spec.md), "Reported upstream id is persisted"). Use it to tell apart
upstreams of one model that have no endpoint or share one.

- **Migrations.** ClickHouse `V20` adds the column with `ALTER ADD COLUMN`, a metadata-only change that needs no new
  grant. Postgres `V61` adds its catalog row and `V62` corrects the `budget_outcome` description. With
  `CLICKHOUSE_MIGRATIONS_ENABLED=false`, apply `V20` by hand **before** starting the new build; with
  `POSTGRES_MIGRATIONS_ENABLED=false`, apply `V61` and `V62` too. The consequences of skipping them are those of
  `root_deployment` above.
- **Wildcard results gain a column.** `SELECT *` and CSV exports of `dial_usage_log` now include
  `response_upstream_id`.
- **A custom mapping file needs the entry.** With `SYNC_MAPPING_FILE` set to your own copy, copy the
  `response_upstream_id` entry from `mapping/dial-usage-log.yaml`. Without it the column stays `NULL`.
- **Deploy order does not matter.** The column reads `NULL` until DIAL Core reports the field, for an upstream that has
  no id, for a deployment without upstreams, and on rows ingested earlier until their blobs are re-ingested.
- **A request sent to a translator has two rows.** One names the upstream Core chose for it, although the translator
  answers; the child row, whose `core_parent_span_id` is that row's `core_span_id`, names the upstream that answered.
  Leave the parent out when counting requests per upstream.
- **Rollback.** 0.24 does not declare the column, so it ignores it.

### Rows for failed requests

A DIAL Core that writes error rows (its `analytics.collectFailedRequests` setting, on by default) adds a row for each
error answer it gives itself (no upstream left, a refusal, a body it cannot parse) and for a stream that breaks after
its headers. ADAS ingests them with its existing mapping: such a row has no tokens (`total_tokens` and the other token and price
columns are `NULL`, `reasoning_tokens` is `0`), an empty `deployment` when Core answered before it resolved the
deployment, and `success` derived from the status. An enforce-mode refusal by spending limits is a row too, with
`budget_outcome` `exhausted` or `no_budget`.

A count of rows now includes failed requests, during an outage one row per request. Filter on `success` to count
answered requests. A stream that breaks after its headers is the one failure that keeps a successful status: it reads
`200` and `success` true, and only a model call (`event_kind` `llm_call`) with `total_tokens IS NULL` gives it away; an
answered call whose upstream reported no usage has no `total_tokens` either. Dashboards and saved queries that use
`count(*)` over `dial_usage_log` change their numbers, and so do the shipped Grafana dashboards in `grafana/dashboards/`
that count calls or take latency percentiles without a `success` filter, for example the `calls` and `p95_ms` columns
of the edge table in `adas-ai-supply-chain.json`: during an outage they show more, faster calls. To stop the rows, turn
the setting off in DIAL Core.

`rate_analytics` is not affected: a rate call that failed or was refused has a row in `dial_usage_log` only, because that
table now takes a rating only from a call answered with a 2xx status. A custom `rate-analytics.yaml` needs the same
`response.status` condition (`op: starts-with`, `value: "2"`) from `mapping/rate-analytics.yaml`. Rows written for
failed rate calls before the upgrade stay in `rate_analytics`.

| Change | Effect | Action |
|---|---|---|
| `response_upstream_id` on `dial_usage_log` (ClickHouse `V20`, Postgres `V61`, `V62`) | New nullable `response` column holds the id of the upstream Core chose; earlier rows read `NULL` | With ClickHouse migrations disabled, apply `V20` before starting the new build; with Postgres migrations disabled, apply `V61` and `V62`; copy the entry into a custom mapping file |
| Error rows from DIAL Core | Failed requests have rows with no tokens; request counts rise; `rate_analytics` takes a rating only from a 2xx call | Filter on `success` where answered requests are meant, and on `total_tokens IS NOT NULL` among model calls to leave out a broken stream; copy the `response.status` condition into a custom `rate-analytics.yaml` |

## ClickHouse 26.3 LTS or newer

The supported floor moves from 25.3 LTS to **26.3 LTS** (see [`clickhouse-server.md`](clickhouse-server.md#supported-versions)).
Flight SQL streaming (`FLIGHT_MAX_ROWS=-1`) needs a response header ClickHouse sends from 25.11: without it, an error
ClickHouse reports partway through a streamed result cannot be told from rows. ADAS performs no version check; it
refuses a streamed result whose response lacks the header. Upgrade ClickHouse before ADAS, and read the
one-way data-format note in `clickhouse-server.md` first.

| Change | Effect | Action |
|---|---|---|
| ClickHouse floor 26.3 LTS (was 25.3 LTS) | On a server too old to send the header every streamed Flight result (`FLIGHT_MAX_ROWS=-1`) is refused with `UNAVAILABLE` | Upgrade ClickHouse to 26.3 LTS or newer; until then keep `FLIGHT_MAX_ROWS` at a positive cap |

## Flight SQL streaming and its own time ceiling

Flight SQL can now stream a result of any size (see [`flight-sql-endpoint`](../openspec/specs/flight-sql-endpoint/spec.md),
"A streamed result is paced by its client and ends with it"). **Streaming mode is opt-in: set `FLIGHT_MAX_ROWS=-1`.**
The default stays a cap of `10000`, and a later release is planned to make streaming the default. In streaming mode
rows go out as ClickHouse produces them, a statement with no `LIMIT` returns every row, and a stream that fails partway
ends with an error after the rows already sent, never with completion. A client that wants a bound writes a `LIMIT`,
which runs as written.

Every deployment with Flight enabled gets these on upgrade, in either mode:

- **Every Flight statement has a new time ceiling.** `FLIGHT_STREAM_TIMEOUT` (default `1h`) replaces
  `QUERY_BUDGET_TIMEOUT` (`20s`) on Flight, in either mode. A heavy query that used to be refused at 20 s now runs for up
  to an hour and holds one of the `FLIGHT_MAX_CONCURRENT_STREAMS` slots meanwhile. To keep the old behaviour, set
  `FLIGHT_STREAM_TIMEOUT` to the old `QUERY_BUDGET_TIMEOUT` value.
- **The read user needs a new grant where Flight is enabled:** `GRANT SELECT ON system.processes TO <reader>` (see
  [`clickhouse-server.md`](clickhouse-server.md#read-credential)). With it, cancelling a Flight call kills its
  ClickHouse statements, in either mode. ADAS starts without it, but a cancelled statement that is still computing
  then runs on until it answers or reaches `FLIGHT_STREAM_TIMEOUT`, and keeps its `FLIGHT_MAX_CONCURRENT_STREAMS` slot
  meanwhile, so a few abandoned heavy queries can refuse every other Flight client.

A deployment that sets `FLIGHT_MAX_ROWS=-1` also gets these:

- **A Flight query with no `LIMIT` returns its whole result.** Under the cap it fails once it passes 10 000 rows. A BI
  query on a large table without a `LIMIT` streams the table, and Power BI's `LIMIT 1000001` returns up to that many
  rows.
- **A query with no `LIMIT` that projects a heavy column can be refused.** Under the cap every such statement is read
  as a page, and only the page's bodies are fetched. With no `LIMIT` there is no page, so the bodies or payload
  documents of the whole window are joined, and a large window fails with the memory-budget error. State a `LIMIT`,
  however large, to get the page read back (see [`heavy-columns.md`](heavy-columns.md)).
- **A client that stops reading loses its stream.** A streamed result whose client reads nothing for 20 s ends with
  `DEADLINE_EXCEEDED` and frees its slot. A client that keeps a cursor open between pages of a large result must read
  it within that time, or bound the result with a `LIMIT`.
- **A failure partway through arrives after rows.** A client receives the rows already sent and then an error, with
  no completion, where capped mode never sends part of a result. Clients must treat a stream without completion as
  incomplete.
- **Streamed results travel uncompressed between ClickHouse and ADAS.** A capped-mode result keeps compression.
- **ClickHouse must be 26.3 LTS or newer**, reached without a proxy that drops response headers (see above).
  Otherwise every streamed result is refused with `UNAVAILABLE`.

**Rollback.** Set `FLIGHT_STREAM_TIMEOUT` to the old `QUERY_BUDGET_TIMEOUT` value and leave `FLIGHT_MAX_ROWS` unset, or
deploy 0.24. Nothing is stored.

| Change | Effect | Action |
|---|---|---|
| `FLIGHT_MAX_ROWS=-1` (new, opt-in; the default stays `10000`) | Flight results stream with no row cap; a query with no `LIMIT` returns every row; a failure arrives after the rows sent | Set it to use streaming mode |
| New read-user grant `SELECT ON system.processes` | A cancelled Flight call kills its statements; without the grant a computing one keeps its slot for up to `FLIGHT_STREAM_TIMEOUT` | Run `GRANT SELECT ON system.processes TO <reader>` wherever Flight is enabled |
| `FLIGHT_STREAM_TIMEOUT` (default `1h`) | Flight statements run up to it instead of `QUERY_BUDGET_TIMEOUT` | Set it to the old `QUERY_BUDGET_TIMEOUT` value to keep Flight queries short |
