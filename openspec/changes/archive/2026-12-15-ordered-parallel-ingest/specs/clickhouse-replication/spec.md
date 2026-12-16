# Spec Delta

## MODIFIED Requirements

### Requirement: The service runs only on a Replicated database

The service SHALL require its session database (`clickhouse.database`, or `default` when blank) to use
ClickHouse's `Replicated` database engine. This SHALL hold on every deployment, single-replica included, so a
deployment scales from one replica to several without changing any table.

The service SHALL check the database engine first at startup. The check comes before it issues any DDL, writes
any row, or runs the PostgreSQL schema migrations. It SHALL do so whether or not `clickhouse.migrations.enabled`
is set.

The startup storage phase runs in this order: the engine check, replica discovery (which fails startup when
`clickhouse.host` reaches several replicas), the conversion, the ClickHouse migrations with their retention
reconciliation, then the table check. The service SHALL complete the phase before anything in
the instance can write to ClickHouse or serve a request: scheduled ingest, the retry sweep, the aggregate tick,
every `/v1` endpoint, which SHALL answer `503 clickhouse_unavailable` until then, and the Flight SQL endpoint,
which SHALL not accept connections until then. The operational endpoints SHALL keep answering throughout the
phase. Liveness SHALL report the instance alive, and readiness SHALL report it not ready until the phase
completes. A readiness probe that keeps external traffic away is not sufficient on its own, because the
instance's own scheduled jobs do not pass through it.

A scheduled run that fires during the phase SHALL be skipped. A cron-scheduled job (the poll, the daily
data-sync, the aggregate tick) whose fire was skipped SHALL run once when the phase completes, because its next
fire may be a day away; a fixed-delay job simply fires again. A catch-up run and the job's own fires SHALL never
run at the same time: a fire that comes while the catch-up is still running SHALL be skipped, as a cron fire that
falls inside a run is, and a catch-up SHALL be dropped when a fire has already run the job since the phase
completed.

The components that start when the phase completes (the Flight SQL listener, each such catch-up run) SHALL each
be started even when another fails to. A failure SHALL be logged at ERROR, and readiness SHALL then report the
instance not ready, naming it. When the phase completed at startup, the first failure SHALL also fail startup.

When the engine is not `Replicated`, the service SHALL abort startup having changed nothing in ClickHouse or in
the catalog. The log SHALL:

- name the database and its engine;
- state that the service does not change a database's engine itself;
- refer to the manual engine-change procedure in `docs/clickhouse-replication.md`.

A redeploy after the operator has changed the engine SHALL start normally.

When ClickHouse cannot be reached at startup, the engine cannot be checked. With
`clickhouse.migrations.enabled` true the service SHALL fail startup, as the migrations would. With it false
the service SHALL start with the storage phase incomplete and log a WARN: readiness SHALL report it not ready,
every `/v1` endpoint (PostgreSQL-only ones included) SHALL answer `503 clickhouse_unavailable`, scheduled jobs
SHALL be skipped, and Flight SQL SHALL not listen. It SHALL retry the phase in the background every
`clickhouse.replicas.discovery-interval` and complete it once ClickHouse answers and every check passes. A retry
that reaches ClickHouse and fails a check that would have aborted startup SHALL log an ERROR naming it and keep
the phase incomplete; it is retried on the same interval.

Once the startup conversion (see "Plain tables in the database are converted to replicated tables at startup")
and the migrations have run, the service SHALL verify every table it owns before serving any ingest, pipeline
or query traffic. Each such table SHALL use a `Replicated*MergeTree` engine whose definition sets
`replicated_deduplication_window = 0` and `replicated_deduplication_window_for_async_inserts = 0`. The tables
it owns are:

- every table the ClickHouse migrations provision;
- the Flyway history table;
- every catalog table in status `ACTIVE`.

A table the startup conversion gave up on SHALL be checked too, whether or not the service owns it, so a plain
table left behind (a relayout copy, a catalog table not `ACTIVE`) never takes writes that a later start's
conversion would race. A table that still fails the check SHALL abort startup, and the log SHALL name it. This
happens only when the conversion did not run, because `clickhouse.migrations.enabled` is false, or when it
refused the table. A table
the catalog lists but ClickHouse does not have is not this check's concern; the existing reconciliation reports
it.

#### Scenario: A long conversion does not fail liveness

- **GIVEN** a conversion that takes several minutes
- **WHEN** liveness and readiness are probed during it
- **THEN** liveness reports the instance alive, readiness reports it not ready, and `POST /v1/queries/execute`
  answers HTTP 503 `clickhouse_unavailable`

#### Scenario: Scheduled ingest does not run during the conversion

- **GIVEN** a `Replicated` database whose tables are plain, and a poll cron that fires every minute
- **WHEN** the service starts and the conversion takes longer than a minute
- **THEN** no blob is ingested, and no other ClickHouse write is issued by the instance, until the table check
  has passed

#### Scenario: A long catch-up run does not overlap the next fire

- **GIVEN** a poll cron that fires every ten seconds, and a fire skipped during the phase
- **WHEN** the phase completes and the catch-up poll cycle takes longer than ten seconds
- **THEN** no second poll cycle starts until the catch-up cycle has ended, and the poll runs again on a later fire

#### Scenario: An Atomic database is refused without any change

- **WHEN** the service starts against a session database whose engine is `Atomic`
- **THEN** startup fails, naming the database, its engine and the manual procedure
- **AND** no DDL was issued, no migration was recorded and no catalog row was written
- **AND** no ingest, pipeline run or query is served

#### Scenario: An unreachable ClickHouse with migrations disabled starts unready

- **GIVEN** `clickhouse.migrations.enabled` false and no ClickHouse reachable at `clickhouse.host`
- **WHEN** the service starts
- **THEN** it starts, logs a WARN that the storage was not verified, reports liveness up and readiness down,
  and answers `GET /v1/saved-queries` with HTTP 503 `clickhouse_unavailable`
- **AND** no scheduled job runs

#### Scenario: The storage is verified once ClickHouse becomes reachable

- **GIVEN** a service that started while ClickHouse was unreachable, with migrations disabled
- **WHEN** ClickHouse becomes reachable and its database and tables pass the checks
- **THEN** within one `clickhouse.replicas.discovery-interval` the phase completes, readiness reports ready,
  and `/v1`, scheduled jobs and Flight SQL are enabled

#### Scenario: A delayed verification that fails keeps the instance unready

- **GIVEN** a service that started while ClickHouse was unreachable, with migrations disabled
- **WHEN** ClickHouse becomes reachable and a table it owns is plain
- **THEN** an ERROR names the table, readiness stays down and `/v1` keeps answering HTTP 503

#### Scenario: A redeploy after the engine was changed starts

- **GIVEN** a deployment refused for an `Atomic` database
- **WHEN** the operator re-creates the database as `Replicated` with its tables and data, then redeploys
- **THEN** the service starts

#### Scenario: A table the conversion refused fails startup

- **GIVEN** a plain table the startup conversion refused to convert
- **WHEN** startup reaches the table check
- **THEN** startup fails, naming the table and the reason the conversion gave

#### Scenario: A single-replica Replicated database starts

- **GIVEN** one ClickHouse server with embedded Keeper and a `Replicated` session database
- **WHEN** the service starts with migrations enabled on an empty database
- **THEN** every provisioned table is `Replicated*MergeTree` with deduplication disabled and the service starts
