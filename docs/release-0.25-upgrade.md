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

## 2. What else is new

This needs no action during the upgrade.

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
    group of rows within ClickHouse's send timeout (30 s by default), or the stream ends with an error. Groups are
    kept to about `QUERY_STREAM_GROUP_MAX_BYTES` (8 MiB by default) where their size can be estimated, and a stream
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

- **The CSV export endpoints can stream an export of any size**, with `QUERY_CSV_STREAMING=true`
  (`POST /v1/queries/execute-csv` and `POST /v1/queries/execute-sql-csv`). The default stays capped mode, unchanged:
  the JSON endpoints' limits of 100 and 1000 rows and the 20 s query budget. A deployment that turns it on gets these,
  on both CSV endpoints and for every client, the UI included:
  - **A request with no limit returns the whole result**, and a stated limit runs as written, above 1000 included. The
    JSON endpoints keep their limits. `include_total` is ignored, and no `X-Total-Count` is sent.
  - **An export runs under `QUERY_CSV_STREAM_TIMEOUT`** (default `1h`) rather than `QUERY_BUDGET_TIMEOUT`, and at
    most `QUERY_CSV_MAX_CONCURRENT_STREAMS` (default `4`) run at once; a request past that is 429
    `csv_stream_limit_reached`. Each export holds a server thread, and up to two ClickHouse connections, for its
    whole length; the read connection pool grows to match.
  - **A failure after the first byte ends the connection without completing the response.** Nothing is appended to
    the rows. Clients must treat a transfer that did not complete as an incomplete export. The request metrics record
    it as a 200, so each one is counted on `query.csv.stream.incomplete`, tagged `reason` `client` or `failure`.
  - **A client that stops reading loses its export.** One that reads nothing for 60 s is cut off, and one that keeps
    reading must take each group of rows within ClickHouse's send timeout (30 s by default), or it is cut off too.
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

---

## 4. Rollback

To stay on 0.25 with the old Flight behaviour, set `FLIGHT_STREAM_TIMEOUT` to your `QUERY_BUDGET_TIMEOUT` value and
leave `FLIGHT_MAX_ROWS` unset or at a positive cap.

To go back to 0.24, remove `FLIGHT_MAX_ROWS=-1` first: 0.24 does not accept `-1` and fails every Flight statement
with it. Nothing is stored, and the grant and the newer ClickHouse can stay.
