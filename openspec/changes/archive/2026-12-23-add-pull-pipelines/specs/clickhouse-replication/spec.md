# Spec Delta

## MODIFIED Requirements

### Requirement: Writes run on the primary

The following SHALL execute on the primary, `clickhouse.host`, whatever the routing configuration:

- data-sync ingest inserts;
- the ingest ledger's and the failure ledger's reads and writes;
- the payload parent lookup;
- `POST /v1/tables/{name}/rows`, `POST /v1/pipelines/{name}/rows` and the OTel sink writes;
- every read and write of a `pull` pipeline's snapshot run and of its dry run;
- every runtime DDL;
- the startup engine check, the table conversion and the table check;
- the ClickHouse migrations and the retention reconciliation that follows them;
- startup schema validation;
- every statement of an enrichment relayout.

A pipeline's own `INSERT … SELECT` is not covered here; it runs on the pipeline's home replica. Any statement
that no routing rule in this specification names SHALL also execute on the primary.

Each ingest cycle SHALL first issue `SYSTEM SYNC REPLICA … LIGHTWEIGHT` on the primary for the ingest ledger and
for the failure ledger. A replica that has just become the primary may not have fetched every ledger entry yet,
and without the sync it would re-ingest blobs already recorded. A cycle whose ledger sync fails SHALL be skipped
and count as a failed cycle, like any other ClickHouse failure of the cycle. The failure retry sweep SHALL issue the
same syncs before it reads the ledgers, and skip the sweep when they fail. The sync is bounded by
`clickhouse.replicas.sync-timeout`.

A snapshot run SHALL likewise sync the pipeline's target on the primary before it reads it, with the same bound. When that
sync fails, the run SHALL write nothing and answer `503 clickhouse_unavailable`.

After replica discovery and before any DDL, the storage phase SHALL issue `SYSTEM SYNC DATABASE REPLICA` and one
`SYSTEM SYNC REPLICA … LIGHTWEIGHT` on the primary, and SHALL fail startup, naming the missing grant, when the
writer credential is denied either. A deploy missing a grant therefore fails having changed nothing. Any other
failure of these checks (a table not yet replicated or not yet created) is logged and startup continues.

Skipping is deliberate, even when the previous primary is down holding ledger entries no other replica has: ingest
then stays stopped until that replica returns or an operator drops it from the database. A re-ingested row would
carry a new `_ingested_at`, so every cursor over the table would deliver it again. The failover runbook in the
operator documentation SHALL name both remedies, and for a replica dropped for good the backfill that restores
the rows only it held.

#### Scenario: A new primary does not re-ingest recorded blobs

- **GIVEN** the primary role moved to a replica that has not yet fetched the latest ingest-ledger entries
- **WHEN** the next ingest cycle runs on it
- **THEN** the cycle syncs the ledger first and skips every blob the ledger records

#### Scenario: A new primary does not repeat a snapshot change

- **GIVEN** the primary role moved to a replica that has not yet fetched the last rows of a `pull` pipeline's target
- **WHEN** the next snapshot run executes
- **THEN** it syncs the target first, and an unchanged snapshot writes no row

#### Scenario: Ingest parts originate on the primary

- **GIVEN** replicas `chi-0` (primary), `chi-1` and `chi-2`
- **WHEN** a data-sync poll ingests a blob
- **THEN** every new part of `dial_usage_log` and `dial_usage_log_payload` is created on `chi-0` and fetched by
  the other replicas
