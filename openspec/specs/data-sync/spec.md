# data-sync Specification

## Purpose

Ingest DIAL usage logs from blob storage into ClickHouse on a daily schedule. The service
discovers the previous day's log files by a date-derived blob prefix, parses each gzip or zstd
NDJSON file, maps each record to columns via a configurable mapping, and writes the resulting rows into
the `dial_usage_log` table in batches using a dedicated writer credential —
keeping the read/discovery path read-only. Each fully ingested blob is recorded in a persisted ingest
ledger in ClickHouse, and every ingest path skips the blobs the ledger records, so a blob is normally
written once; the duplicates that remain (a blob re-ingested after a crash between its rows and its
ledger entry, a backfill that includes already-ingested blobs) are collapsed at the row level by the
table's `ReplacingMergeTree` engine, which collapses records sharing its sort key.

## Requirements

### Requirement: Scheduled daily ingestion

The service SHALL run a data-sync job automatically on a daily schedule driven by a configurable
cron expression. This scheduled run serves as a **reconciliation safety net** that complements the
near-real-time polling path: it lists the target prefix once a day, ingests the blobs the ingest ledger
does not record — those the poller missed (e.g. during downtime longer than the poller's restart lookback
window, or finalization beyond the poller's band) — and skips, and counts, the blobs it does record. It
records each blob it ingests as soon as that blob's rows are written. The job MUST run in-process and MUST
NOT be triggerable via an HTTP endpoint in this phase. The scheduler MUST be configured such that a new run
cannot start while a previous run is still in progress.

A failure to ingest a single blob SHALL NOT abort the run. Such failures include:
- the blob cannot be opened or read;
- its compressed stream is invalid, or it is compressed in neither gzip nor zstd;
- mapping one of its records raises an error.

The run SHALL record the blob's failure in the failure ledger (see `data-sync-failures`), count it, and continue
with the day's remaining blobs. Rows that the failing blob still had buffered SHALL be discarded, unwritten.
Rows of it that an earlier batch already wrote, because a batch filled while the blob was read, stay written: the
blob is not recorded in the ingest ledger, and they are collapsed only if the blob is ingested again. A blob whose
failure is deterministic is parked rather than retried, so until an operator requeues it those rows stay as written.

The run SHALL fail its day only on a day-level fault:
- listing the prefix fails;
- preparing the day fails;
- a batch insert or ingest-ledger write fails;
- writing a blob's failure event fails.

The run's outcome SHALL be reported as a failure when the day failed or when any of its blobs failed. A day
that failed SHALL be recorded in the failure ledger. A later scheduled run does not retry it, since that run
targets its own day. Instead the retry sweep retries the failed day, and an operator backfill can also recover
it; either way only the blobs the failed run did not finish are ingested.

#### Scenario: Job runs on schedule

- **WHEN** the configured cron time is reached and no sync is currently running
- **THEN** the service starts a reconciliation sync run without any external trigger

#### Scenario: Overlapping runs are prevented

- **WHEN** the cron time is reached while a previous sync run is still in progress
- **THEN** the service does not start a second concurrent run

#### Scenario: Reconciliation skips what the poller already ingested

- **WHEN** the daily run lists the target prefix and the ledger records some of its blobs
- **THEN** the run does not read or insert those blobs, counts them as skipped, and ingests only the
  remaining blobs

#### Scenario: Reconciliation re-ingests what the poller missed

- **WHEN** the daily run lists a blob the ledger does not record, for example one finalized beyond the
  poller's band or written while the service was down
- **THEN** the run ingests it and records it, so no blob is lost to a poller gap

#### Scenario: A failed run keeps what it wrote

- **WHEN** a reconciliation run fails after some of its writes succeeded
- **THEN** the blobs whose rows were all written are recorded and the rest are not

#### Scenario: A bad blob does not stop the day

- **WHEN** the third of five blobs under the day's prefix has a corrupt gzip or zstd stream
- **THEN** the run records that blob's failure, ingests and records the other four blobs, reports its outcome
  as a failure, and does not record a day failure

#### Scenario: A failed day is recorded for retry

- **WHEN** the run cannot list the day's prefix because the store is unreachable
- **THEN** the day fails and is recorded in the failure ledger as a pending day failure, which the retry sweep
  attempts once its backoff has elapsed

### Requirement: Near-real-time polling ingestion

The service SHALL ingest new log blobs in near-real-time by polling blob storage on a short,
configurable interval, using ONLY the provider-agnostic blob-listing abstraction and WITHOUT
depending on any cloud-provider-specific notification service (e.g. Azure Event Grid, AWS S3 event
notifications, GCS Pub/Sub) or any externally provisioned infrastructure. On each poll cycle the
service SHALL list the active date-derived prefix(es) — the current day, and within a configurable
post-midnight grace window also the previous day — and SHALL select for ingestion every blob whose
last-modified time is at or after a moving watermark less a configurable overlap, and that the ingest
ledger does not record.

To bound listing cost, the service SHALL by default restrict each listed prefix to a recent time band
derived from the blob key's leading (start) timestamp instead of listing the full day, and SHALL
offer a configurable fallback that lists the full active day prefix(es). Because the blob key orders
lexicographically by its embedded start time while the selection watermark tracks the blob's
last-modified (finalization) time — and finalization can lag the start time by the request/stream
duration — a bounded band SHALL extend its lower bound back from the cutoff (watermark less overlap)
by at least a configurable **finalization lag**, so that the band still lists every blob whose
last-modified time is at or after the cutoff. Because a band is a time slice while a prefix is bound
to one date directory, a band spanning a UTC date boundary SHALL be listed under every date directory
it spans, so that narrowing the listing never narrows what is discoverable within the requested range.
A blob whose finalization lags beyond the configured finalization lag MAY be missed by the poller and
SHALL remain recoverable by the scheduled reconciliation path. The selection of blobs from whatever
is listed SHALL be identical regardless of which listing mode is in effect.

Each selected blob
SHALL be ingested through the same parse → map → batch-insert pipeline used by the scheduled path,
and the watermark SHALL then advance to the greatest last-modified time observed. The service MUST
read each blob's last-modified time from the listing itself and MUST NOT require a per-blob metadata
fetch. The poller SHALL record each blob it ingested in the ledger as soon as that blob's rows are written —
normally at the cycle's final flush, earlier when a batch fills during the cycle. The service SHALL keep an
in-memory watermark (initialized on startup to the current time less a configurable lookback) and an
in-memory set of the blobs, within the overlap window, that it ingested or found recorded, and MUST NOT
require a persisted cursor: the ledger, not a cursor, is what stops a restart from re-ingesting the lookback
window, and where the ledger has no entry for a blob, correctness under overlap, last-modified ties, clock
skew, and restarts SHALL still rest on the target table's primary-key deduplication. A failure to ingest a
single blob (e.g. a corrupt
file) MUST NOT abort the poll cycle or hold back the watermark: the service SHALL count and skip that
blob, record its failure in the failure ledger (see `data-sync-failures`), continue ingesting the remaining
blobs, and still advance the watermark, so that one bad blob cannot wedge the poller. The skipped blob is not
recorded in the ingest ledger. It stays eligible for retry within the overlap window, and is otherwise
recovered by the reconciliation path or by the retry sweep, which keeps retrying it after both of those. A
failure to write the blob's failure event SHALL fail the cycle like a failed ingest-ledger write, so the
watermark holds. A failure to list blobs (e.g. the store is
unreachable) SHALL instead leave the watermark unchanged so the next cycle re-covers the window. The
poller MUST be controlled by an enable flag, MUST run in-process with no HTTP trigger, and MUST NOT
allow a new poll cycle to start while a previous one is still in progress.

#### Scenario: New blob within the window is ingested

- **WHEN** the poller is enabled and a not-yet-ingested log blob under the active prefix has a
  last-modified time at or after the watermark
- **THEN** the service ingests that blob's rows, records the blob in the ledger, and advances the
  watermark to that blob's last-modified time

#### Scenario: Blob older than the watermark is not ingested

- **WHEN** a blob under the active prefix has a last-modified time before the watermark less the
  configured overlap
- **THEN** the service does not ingest that blob

#### Scenario: Re-observed blob does not duplicate rows

- **WHEN** a blob that was ingested is observed again within the watermark overlap, on a clock-skew
  boundary, or after a restart re-scans the lookback window, and the ledger records it
- **THEN** the service does not read or insert it again; a blob skipped because the ledger records it is
  counted as skipped by the ledger, and one skipped because the in-memory set already holds it is not counted

#### Scenario: Re-observed blob without a ledger entry collapses in the table

- **WHEN** a blob that was ingested is observed again and the ledger has no entry for it, because the
  service stopped, or the ledger write failed, between the write of its rows and the entry
- **THEN** the blob is re-inserted at most as duplicate rows that the target table's `ReplacingMergeTree`
  engine collapses on merge, so no duplicate row survives

#### Scenario: A bad blob does not wedge the poller

- **WHEN** one blob in the active prefix fails to ingest (e.g. it is corrupt) while other newer blobs
  are present
- **THEN** the service counts and skips the failing blob without recording it in the ingest ledger, records
  its failure in the failure ledger, ingests the other blobs, and advances the watermark, so the failing blob
  does not block subsequent ingestion

#### Scenario: A blob that keeps failing outlives the overlap window

- **WHEN** a blob fails on the poller with a transient error on every cycle until it leaves the overlap
  window
- **THEN** the failure ledger holds it as pending, and the retry sweep keeps attempting it with backoff
  after the poller has stopped considering it

#### Scenario: A listing failure holds the watermark

- **WHEN** a poll cycle cannot list the active prefix (e.g. the store is unreachable)
- **THEN** the service leaves the watermark unchanged so the next cycle re-covers the same window

#### Scenario: A failed write holds the ledger

- **WHEN** the cycle's final flush of rows to a target table fails
- **THEN** the cycle's blobs whose rows were not all written are not recorded in the ledger, the watermark
  holds, and the next cycle ingests them again

#### Scenario: Poller disabled

- **WHEN** the poller enable flag is not set
- **THEN** the service does not poll for new blobs and ingestion proceeds only via the scheduled
  reconciliation path

#### Scenario: Bounded listing discovers a blob finalized within the finalization lag

- **WHEN** bounded (band) listing is in effect (the default) and a freshly written blob has a
  last-modified time at or after the cutoff but an embedded start time older than the cutoff by no more
  than the configured finalization lag
- **THEN** the narrowed prefix band still lists that blob and the service ingests it

#### Scenario: A blob finalizing beyond the finalization lag is left to reconciliation

- **WHEN** bounded (band) listing is in effect and a blob's last-modified time is at or after the
  cutoff but its embedded start time precedes the cutoff by more than the configured finalization lag
- **THEN** the narrowed poll cycle MAY not list that blob, and the blob is recovered by the scheduled
  reconciliation path

#### Scenario: Full-day fallback lists the full day

- **WHEN** the operator selects the full-day (`day`) listing fallback
- **THEN** the poller lists the full active day prefix(es) and selects blobs exactly as it did before
  bounded listing existed

### Requirement: Ingest spreads its CPU work over threads without changing what it writes

`sync.ingest-threads` (default `1`, between `1` and `32`) SHALL set how many threads ingest uses for work that
touches one blob or one row by itself. A value outside the range SHALL fail startup with an error naming the
property.

With more than one thread, the poller SHALL read, decompress, parse and map up to that many of a cycle's selected
blobs at a time, each blob on one thread. It SHALL still ingest the blobs into the cycle's one sink in their listed
order, and each blob's records in line order. The request-delta stage SHALL hash each row's history and rewrite each
row's body on the same threads. It SHALL choose each row's parent one row at a time, in request-time order.

What a cycle writes SHALL NOT depend on the setting: the same rows, with the same values apart from the
server-assigned `_ingested_at`, in the same order, through the same batch inserts. The same blobs SHALL be recorded in
the ingest ledger and the failure ledger, with one exception below: a read ahead whose download failed after it
waited may succeed when the blob is opened again.

`sync.ingest-read-ahead-bytes` (default `64MB`, between `8MB` and `1GB`) SHALL bound, per reading thread and whatever
the size of a blob, the records held ahead of the ingesting thread to about that many bytes of decompressed lines:
rounded down to whole chunks of about 4 MiB, each of which may run over by one record. The mapped rows held are of
the order of those bytes, so the memory read-ahead adds is about `sync.ingest-threads` times the budget. A thread that
holds its budget SHALL wait until the ingesting thread takes some of it, and one whose blob fits the budget SHALL read
that blob to its end. A value outside the range, or an empty one, SHALL fail startup with an error naming the
property.

A reading thread that ends without handing over how its read ended SHALL fail its blob, or the cycle for an error,
as the same failure would on one thread; the cycle SHALL NOT wait for it. A read that waited for room holds its
download open until the ingesting thread catches up. When such a read then fails with an I/O error, the thread SHALL
open the blob again and hand over only the records after the last one it took, up to three times and only while each
open gets further than the one before. A read that fails without having waited, or without getting further, or on a
corrupt or unreadable stream, SHALL fail its blob as on one thread. A thread cancelled because its cycle stopped
SHALL stop at its next hand-over.

The poller SHALL record, per cycle, the time its ingesting thread waited for records not read yet, as the timer
`poll.read.wait`.

#### Scenario: One thread ingests as before

- **WHEN** `sync.ingest-threads` is `1`, or the property is absent, and a cycle selects three blobs
- **THEN** the poller reads and ingests them one after another on the cycle's thread

#### Scenario: Several threads write what one thread writes

- **WHEN** `sync.ingest-threads` is `4`, `sync.request-body-mode` is `delta`, and a cycle selects fourteen blobs of
  interleaved conversations whose batches fill part-way through blobs
- **THEN** the cycle issues the same batch inserts with the same rows, in the same order, as it does with one thread,
  and every follow-up turn links to the same parent

#### Scenario: A blob that fails part-way is abandoned as with one thread

- **WHEN** `sync.ingest-threads` is `4` and one of a cycle's blobs is cut off part-way through
- **THEN** that blob is counted, recorded in the failure ledger and skipped, the records read before the cut are not
  written with the next batch, the blobs listed after it are ingested, and the watermark advances

#### Scenario: A failed write stops the read-ahead

- **WHEN** `sync.ingest-threads` is `4` and a batch insert fails because ClickHouse is unavailable
- **THEN** the cycle fails, the threads still reading stop, the watermark holds, and the blobs whose rows were not all
  written are not recorded in the ingest ledger

#### Scenario: A stopped cycle blames no blob

- **WHEN** `sync.ingest-threads` is `4` and the cycle's thread is interrupted while it waits for a blob read ahead
- **THEN** the cycle fails, the watermark holds, and no blob is recorded in the failure ledger or counted as failed

#### Scenario: A follow-up in the same flush links as with one thread

- **WHEN** `sync.ingest-threads` is `4`, `sync.request-body-mode` is `delta`, and one payload flush holds a request and
  its follow-up turn
- **THEN** the follow-up's `request_parent_hash` is the request's path, as with one thread

#### Scenario: A reading thread stops at its read-ahead budget

- **WHEN** `sync.ingest-read-ahead-bytes` is `12MB` and a blob read ahead holds twenty records of about 1 MiB each,
  none of them ingested yet
- **THEN** its reading thread stops after about 12 MiB of records and waits

#### Scenario: A blob that fits the budget is read to its end

- **WHEN** `sync.ingest-read-ahead-bytes` is `32MB` and a blob read ahead holds twenty records of about 1 MiB each,
  none of them ingested yet
- **THEN** its reading thread reads all twenty records

#### Scenario: A download dropped while its read waited is resumed

- **WHEN** `sync.ingest-threads` is `2`, a blob's read ahead waits for room after twelve records, and its download then
  fails on record sixteen
- **THEN** the thread opens the blob again and hands over records sixteen to the last, the cycle writes what one
  thread writes, the blob reports the same skipped lines, and no blob fails

#### Scenario: A read that fails before it waited fails its blob

- **WHEN** `sync.ingest-threads` is `2` and a blob's read ahead fails on record three, before it waited for room
- **THEN** the blob is opened once and fails, as with one thread

#### Scenario: A blob that fails at the same place again fails after one extra open

- **WHEN** `sync.ingest-threads` is `2`, a blob's read ahead waits for room after twelve records, and every open of it
  fails on record sixteen
- **THEN** the blob is opened twice and fails

#### Scenario: A cancelled reading thread stops at its next hand-over

- **WHEN** a cycle stops while a reading thread has room left in its read-ahead budget
- **THEN** the thread stops at its next hand-over of records instead of reading its blob to the end

#### Scenario: A reading thread that ends without its end fails the blob

- **WHEN** `sync.ingest-threads` is `2` and a reading thread ends by an exception it does not hand over
- **THEN** the ingesting thread fails that blob within seconds instead of waiting for it

#### Scenario: An out-of-range read-ahead fails startup

- **WHEN** `sync.ingest-read-ahead-bytes` is `4MB`, `2GB` or empty
- **THEN** the service fails to start, and the error names `sync.ingest-read-ahead-bytes`

#### Scenario: An out-of-range thread count fails startup

- **WHEN** `sync.ingest-threads` is `0` or `33`
- **THEN** the service fails to start, and the error names `sync.ingest-threads`

#### Scenario: Waiting for reads is observable

- **WHEN** a cycle with `sync.ingest-threads` set to `4` ingests several blobs
- **THEN** `poll.read.wait` records the time the cycle's ingesting thread spent waiting for records, beside
  `poll.duration`

### Requirement: Workload-identity credentials for an S3 blob source

The service SHALL authenticate to an `aws-s3` blob source with **workload-identity** credentials whenever
the configured blob identity and blob credential are **both blank**, and with the configured access-key
pair whenever both are present — the same rule the `azureblob` provider already applies to decide
shared-key versus managed identity.

The trigger SHALL be the blank pair itself, not a new property. A deployment that already supplies an S3
access key pair SHALL be unaffected, because a present pair continues to win; a deployment that supplies
neither is today authenticated with inert placeholder values that no bucket accepts, so the blank pair
carries no meaning that this requirement takes away. Confining the placeholder defaults to the providers
that still need them (`filesystem` in tests) is part of the same rule: an `aws-s3` source SHALL NOT be
handed a placeholder credential, because the resulting `403` describes neither what is missing nor where.
The same confinement applies to `google-cloud-storage` (see `Google Cloud Storage blob source`).

Selecting workload identity SHALL require nothing of the deployment beyond the blob source's own settings
and what the cluster injects into the pod — no key material in configuration, no secret to rotate, and no
provider-specific override to set.

#### Scenario: A blank credential pair on an S3 source selects workload identity

- **WHEN** the blob provider is `aws-s3` and both the blob identity and the blob credential are unset or blank
- **THEN** the source is authenticated with workload-identity credentials obtained at runtime, and no
  operator-supplied key material is required

#### Scenario: A configured key pair still wins

- **WHEN** the blob provider is `aws-s3` and both the blob identity and the blob credential are set
- **THEN** that access-key pair is used exactly as before, and no workload-identity resolution is attempted

#### Scenario: Other providers keep their existing credential handling

- **WHEN** the blob provider is anything other than `aws-s3`, `azureblob` or `google-cloud-storage`
- **THEN** its credential handling is unchanged, including the placeholder defaults used when no pair is
  configured

### Requirement: S3 workload identity resolves from the projected web-identity token only

The service SHALL resolve S3 workload-identity credentials **exclusively** by exchanging the projected
web-identity token for a role session, reading the role ARN and the token-file path the cluster injects
into the pod's environment, and SHALL NOT fall back to any other credential source — not the instance
metadata service, not an instance profile or node role, not environment-variable keys, and not a shared
credentials profile.

The absence of a fallback chain is the point of the requirement, not an omission. A chain that reaches the
instance metadata service turns a pod whose role association was removed or mis-annotated into a pod that
**still reads the bucket**, under the node's identity rather than the one the deployment was granted:
the read succeeds, the audit trail names the wrong principal, and nothing in the service reports a
problem. A missing association SHALL therefore be a failure, never a silent downgrade to whatever identity
the host happens to carry.

The exchange itself SHALL be performed unauthenticated, as the API it calls requires no caller credentials.
This SHALL NOT be treated as an implementation detail: giving the exchange no credentials of its own is
what makes the no-fallback rule hold in every path, since a credential resolver attached to it would
reintroduce exactly the metadata-service lookup the previous paragraph forbids.

Support for other workload-identity mechanisms is out of scope here and SHALL remain an additive change —
resolving through an ordered set of sources is compatible with this requirement only if every source in it
is a workload identity, never a host identity.

#### Scenario: Credentials come from the projected token

- **WHEN** an `aws-s3` source in workload-identity mode authenticates, and the role ARN and token-file path
  are present in the pod's environment
- **THEN** the role session obtained by exchanging that token is what signs the bucket requests

#### Scenario: A pod without a role association fails rather than using the node identity

- **WHEN** the role ARN or the token-file path is absent — for example because the pod lost its
  workload-identity association
- **THEN** credential resolution fails, and no request is signed with an instance profile, node role, or
  any other ambient host identity

#### Scenario: The credential exchange never consults the metadata service

- **WHEN** credentials are resolved in workload-identity mode
- **THEN** the exchange itself is performed without credentials, so no metadata-service lookup is made for
  the exchange, for a region, or for anything else

### Requirement: Temporary S3 credentials carry a session token and refresh for the process lifetime

The service SHALL sign S3 requests in workload-identity mode with **temporary** credentials — an access key
id, a secret key and a **session token**, presented together — and SHALL keep them valid for as long as the
process runs, renewing them before they expire **without a restart**.

Renewal SHALL re-read the projected token file rather than caching its contents, so a token re-projected by
the cluster on its own schedule is picked up by the next renewal. A deployment SHALL NOT need to restart
the service, cycle the pod, or change any setting when either the session or the projected token rolls
over.

Renewal SHALL be driven by the credentials' own expiry, not by a fixed interval, and SHALL happen ahead of
it, so an ordinary sync cycle never waits on an expired session and a brief failure of the exchange inside
that margin is absorbed rather than surfaced. Renewal SHALL NOT require a background thread that outlives
the service's shutdown: the credential resolver and anything it owns SHALL be released when the service
stops.

Resolved credentials SHALL NOT be logged. The access key id and the session token are sufficient, with the
secret, to impersonate the role for the session's remaining life, and a log line is the one place they
would otherwise outlive the session's expiry.

#### Scenario: Requests carry the session token

- **WHEN** a listing or read is signed with workload-identity credentials
- **THEN** the request carries the session token alongside the signature, and the bucket accepts it

#### Scenario: An expiring session is renewed in place

- **WHEN** a sync cycle runs after the current session has reached its renewal margin
- **THEN** a new session is obtained and the cycle proceeds, with no restart and no operator action

#### Scenario: A re-projected token file is picked up

- **WHEN** the cluster replaces the projected token file while the service is running
- **THEN** the next renewal reads the new file, and the service keeps authenticating

#### Scenario: Credentials are not written to the log

- **WHEN** credentials are resolved, renewed, or fail to resolve
- **THEN** no log record contains the access key id, the secret key, or the session token

### Requirement: The STS region is derived from the effective S3 endpoint

The service SHALL derive the region used for the credential exchange from the **effective S3 endpoint** —
the configured blob endpoint, or the provider's default endpoint when none is configured — using the same
host-parsing rule that determines the region the S3 requests are signed for.

Deriving it from that one source is what makes the two regions agree **by construction**. A session issued
for one region and a signature computed for another is a `403` whose message names neither setting, and a
region taken from any independent source — an added property, an environment variable, or a lookup — is a
second value that a deployment can set to something the signer does not use. There SHALL be no such second
source and no separate region property.

The derivation SHALL NOT have a failure branch: a host the rule does not recognise SHALL resolve to the
same default the signer itself uses, so an unusual endpoint produces a request that is merely signed for
the default region rather than a startup or cycle failure with no region at all. This SHALL hold for an
endpoint the derivation cannot read at all — one with no scheme, a host the URI parser rejects, or
surrounding whitespace — which SHALL also resolve to the default region and SHALL be reported as a warning
naming the endpoint setting. Such a value is rejected later by the blob provider on its own terms; the
region derivation must not be what fails first, because its failure names neither the setting nor a region.
In particular the service SHALL NOT consult an ambient region source — a metadata-service lookup, a
profile, or an environment variable — for this value.

Because a blank endpoint resolves to the provider's global default and therefore to its default region, a
bucket outside that region SHALL require the blob endpoint to be set to the bucket's regional endpoint.
This is the same requirement the access-key path already has; workload identity neither adds it nor
removes it. Since a blank endpoint is otherwise indistinguishable from a correct one until the store
returns a signature error, an S3 source configured without an endpoint SHALL warn at context build, as the
keyless Azure path already does for its own endpoint requirement.

#### Scenario: A regional endpoint selects its own region

- **WHEN** the blob endpoint names a regional S3 host
- **THEN** the credential exchange is performed for that region, and the bucket requests are signed for the
  same region

#### Scenario: A blank endpoint uses the provider's default region

- **WHEN** no blob endpoint is configured
- **THEN** both the credential exchange and the request signature use the provider's default region, and
  the two still agree

#### Scenario: An unrecognised host does not fail

- **WHEN** the blob endpoint names a host the region rule does not recognise
- **THEN** the default region is used for both the exchange and the signature, and no startup or sync
  failure is raised for the region alone

#### Scenario: An endpoint the derivation cannot read does not fail

- **WHEN** the blob endpoint has no scheme, carries a host the URI parser rejects, or is surrounded by
  whitespace
- **THEN** the default region is used, a warning names the endpoint setting and the region it fell back to,
  and the cycle fails only if the blob provider itself rejects the endpoint

#### Scenario: An S3 source with no endpoint is warned about

- **WHEN** an `aws-s3` blob source is configured without a blob endpoint
- **THEN** a warning states that requests will be signed for the default region and names the endpoint
  setting and the regional endpoint form
- **AND** the source still operates, because a bucket in that default region is a valid configuration

### Requirement: A credential failure fails the sync cycle, not startup

The service SHALL treat a failure to obtain S3 workload-identity credentials as a **failure of the sync
cycle that needed them**, and SHALL NOT refuse to start because of one. A missing role ARN, a missing
token-file path, or a path pointing at a file that does not exist SHALL fail that cycle whole, leave the
ingest watermark where it was, and be retried by the next scheduled cycle with no operator action.

Deferring the failure to the cycle is deliberate. The blob source is one of several things the service
does; a credential fault that is fixed by the cluster re-associating the role resolves without a deploy,
and a service that refused to start would stay down after the fault had cleared, taking the query surface
with it for a reason unrelated to it. The retry loop therefore SHALL be the ordinary sync cadence, and the
failure SHALL be visible through the existing sync failure reporting — the cycle's failure outcome, the
held watermark and its growing lag — rather than through a new health indicator or metric.

The credential resolver SHALL be created **once** and reused across cycles, including cycles that failed
after it was created, and SHALL be released when the service shuts down. A resolver built afresh by every
failing cycle would leak the client it owns once per cycle, which is a slow failure introduced by the
error path rather than by the error.

#### Scenario: A missing role association fails the cycle and is retried

- **WHEN** a sync cycle needs S3 credentials and the role ARN or token-file path is absent
- **THEN** that cycle fails as a whole with the ingest watermark held, the failure is reported through the
  existing sync failure outcome, and the next scheduled cycle attempts it again

#### Scenario: A token file that does not exist behaves the same way

- **WHEN** the token-file path is set but names a file that does not exist
- **THEN** the cycle fails and is retried on the next cadence, exactly as for an absent setting

#### Scenario: Startup is unaffected by a credential fault

- **WHEN** the service starts with an `aws-s3` blob source whose workload identity cannot be resolved
- **THEN** startup completes and the query surface serves normally; only the sync cycles fail

#### Scenario: A failing cycle does not accumulate credential clients

- **WHEN** many consecutive sync cycles fail to obtain credentials
- **THEN** the credential resolver and the client it owns are created once and reused, and they are
  released at shutdown

### Requirement: Google Cloud Storage blob source

The service SHALL support a Google Cloud Storage bucket as the `data-sync` blob source, selected by the blob
provider `google-cloud-storage`, alongside `azureblob` and `aws-s3`. Every path that reads the blob source
reads it the same way it reads the other two providers: the daily scheduled run, the near-real-time poller
(both listing modes), backfill, and the failure retry sweep. Ingestion semantics SHALL NOT depend on the
provider. That covers prefix listing followed to completion across pages, the last-modified time the
poller's watermark compares against (the object's update time), and per-blob streaming of the raw bytes.

The service SHALL choose the credential mode from the blob identity and blob credential, the same rule the
other providers apply:

- **both set**: the identity is a service-account client email and the credential is that account's
  private key in PEM form. The service SHALL authenticate with the service-account token flow built into
  the provider and SHALL NOT resolve any ambient credential.
- **either blank**: the service SHALL authenticate keylessly, with a short-lived access token resolved at
  runtime (see `Keyless Google Cloud Storage credentials resolve through Application Default
  Credentials`). No key material is required in configuration.

The trigger SHALL be the blank pair itself, not a new property. A `google-cloud-storage` source SHALL NOT be
handed the placeholder credentials used for providers that ignore credentials. The resulting OAuth
failure names neither what is missing nor where.

The blob endpoint SHALL be optional for this provider. When blank, the provider's public JSON API endpoint
is used. When set, it replaces that endpoint for every data-plane request, for example a private-access
endpoint for the same API. The bucket SHALL be addressed by name in the request path, so no bucket-naming
rule beyond Cloud Storage's own applies.

#### Scenario: A GCS source ingests through every read path

- **WHEN** the blob provider is `google-cloud-storage` and the bucket holds blobs under the active
  date-derived prefix
- **THEN** the poller, the daily run, backfill and the retry sweep list and read them exactly as they do for
  the other providers, and the poller selects them by the objects' update time

#### Scenario: A listing larger than one page is followed to completion

- **WHEN** a listed prefix holds more objects than the provider returns in one page
- **THEN** the service follows the continuation token until no token is returned, and every object under the
  prefix is listed exactly once

#### Scenario: A configured service-account key pair is used as given

- **WHEN** the blob provider is `google-cloud-storage` and both the blob identity (a service-account client
  email) and the blob credential (its PEM private key) are set
- **THEN** requests are authorized with tokens obtained from that key, and no Application Default
  Credentials lookup is made

#### Scenario: A blank pair on a GCS source selects keyless access

- **WHEN** the blob provider is `google-cloud-storage` and the blob identity or the blob credential is unset
  or blank
- **THEN** requests are authorized with a runtime-resolved access token, and no placeholder credential is
  sent

#### Scenario: A blank endpoint uses the public API endpoint

- **WHEN** the blob provider is `google-cloud-storage` and no blob endpoint is configured
- **THEN** data-plane requests go to the provider's public Cloud Storage JSON API endpoint, and no warning is
  raised for the blank endpoint

#### Scenario: A configured endpoint replaces the public one

- **WHEN** the blob endpoint is set for a `google-cloud-storage` source
- **THEN** every listing and read is sent to that endpoint with the same bucket path and authorization

### Requirement: Keyless Google Cloud Storage credentials resolve through Application Default Credentials

In keyless mode the service SHALL resolve an OAuth access token through Google **Application Default
Credentials**. That is the credentials file named by `GOOGLE_APPLICATION_CREDENTIALS` when set (a
service-account key, or a workload-identity-federation configuration), then gcloud's application-default
credentials file when it exists, and otherwise the metadata server of the environment the pod runs in, which
on GKE with Workload Identity is the pod's bound service account. The service SHALL present the token as a
bearer credential on every data-plane request.

Each resolution attempt SHALL look the sources up afresh. Nothing from a failed attempt is cached: a
credentials file replaced since is read again, and a metadata server that did not answer is asked again. A
resolved credential whose renewal fails SHALL be dropped the same way, so the next attempt resolves from
scratch and a rotated key or a replaced federation configuration takes effect without a restart. So
the service does its own lookup rather than use the Google library's process-wide default, which keeps the
first credential it loads and probes for a metadata server only once.

The service SHALL request a **read-only** Cloud Storage scope for any credential type that accepts a
requested scope. `data-sync` only lists and reads, so a credential with write capability SHALL NOT be
needed or requested. IAM on the bucket remains the effective boundary.

Tokens SHALL be refreshed before they expire, driven by the token's own expiry rather than a fixed
interval. Refresh SHALL happen on the calling thread when a request needs a token, so no background
thread outlives shutdown. A sync cycle SHALL never send an expired token while a refresh is possible, and
neither token expiry nor its renewal SHALL require a restart, a pod cycle or a configuration change. A
token SHALL be requested at most once per renewal window, even when several sync threads need one at the
same time.

#### Scenario: GKE Workload Identity supplies the token

- **WHEN** a keyless `google-cloud-storage` source runs in a pod whose Kubernetes service account is bound
  to a Google service account through Workload Identity, and `GOOGLE_APPLICATION_CREDENTIALS` is unset
- **THEN** the token issued for the bound service account authorizes the bucket requests

#### Scenario: A credentials file supplies the token

- **WHEN** `GOOGLE_APPLICATION_CREDENTIALS` names a readable service-account key or workload-identity
  federation configuration
- **THEN** the token is obtained from that file's credential, and the metadata server is not consulted

#### Scenario: A replaced credentials file is read again

- **WHEN** the file `GOOGLE_APPLICATION_CREDENTIALS` names is replaced after a resolution attempt
- **THEN** the next attempt reads the new file

#### Scenario: A failed renewal resolves the credential again

- **WHEN** a credential resolved earlier can no longer renew its token, for example because its key was
  rotated and disabled
- **THEN** that cycle fails, and the next attempt resolves the credential from its sources again

#### Scenario: The requested scope is read-only

- **WHEN** a token is requested in keyless mode from a credential type that accepts a scope
- **THEN** the only scope requested is Cloud Storage read-only

#### Scenario: An expiring token is renewed in place

- **WHEN** a sync cycle runs after the current token has reached its renewal margin
- **THEN** a new token is obtained and the cycle proceeds, with no restart and no operator action

#### Scenario: Concurrent first use requests one token

- **WHEN** several sync threads need a token at the same moment and none is cached
- **THEN** a single token request is made and every thread uses its result

### Requirement: The resolved Google principal is reported, its credentials never are

When a keyless `google-cloud-storage` source first resolves a token, the service SHALL log, once at info
level, the principal the token was issued for (the service-account email) when the credential type
exposes it, and the credential source it came from (credentials file or metadata server). When the
principal cannot be determined, the service SHALL log the credential source and state that the principal
is unknown.

This is how a misconfiguration becomes visible. On GCP the metadata server answers whether or not
Workload Identity is in effect. A pod scheduled where it is not enabled therefore gets the **node's**
service account, not the bound one. If that account can read the bucket, ingest succeeds under an
identity nobody granted for this purpose. Naming the principal at first resolution lets an operator see
the substitution without a new property.

The service SHALL NOT log an access token, a refresh token, a private key, or the contents of a credentials
file, whether resolution succeeds, renews or fails.

#### Scenario: The principal is named at first resolution

- **WHEN** a keyless GCS source resolves its first token from a credential that exposes its account email
- **THEN** one info-level log record names that email and the credential source

#### Scenario: A node service account is visible as such

- **WHEN** the metadata server resolves the node's default service account instead of a bound one
- **THEN** the logged principal is the node's service account, distinguishable from the intended one

#### Scenario: Token material is never logged

- **WHEN** credentials are resolved, renewed, or fail to resolve, in either credential mode
- **THEN** no log record contains an access token, a refresh token, a private key or credentials-file
  contents

### Requirement: A Google credential failure fails the sync cycle, not startup

The service SHALL treat a failure to obtain Google Cloud Storage credentials as a **failure of the sync
cycle that needed them**, and SHALL NOT refuse to start because of one. Such failures include no
Application Default Credentials available, an unreadable or malformed credentials file, a metadata server
that refuses or times out, and a key pair the token endpoint rejects. Each SHALL fail that cycle whole,
leave the ingest watermark where it was, and be retried by the next scheduled cycle with no operator
action. The failure SHALL be visible through the existing sync failure reporting: the cycle's failure
outcome, the held watermark and its growing lag, and failure records for the daily run and backfill.

A credential that cannot be found or read and a credential whose token request fails SHALL be reported
with different messages. The second SHALL name the credential source and carry the token endpoint's answer
as its cause, because the fix differs: a missing file or binding, against a refused or unreachable token
request.

The credential resolver SHALL be created **once** and reused across cycles, including cycles that failed
after it was created. It SHALL own no client, pool or thread, so nothing of it outlives shutdown.

#### Scenario: No available credential fails the cycle and is retried

- **WHEN** a sync cycle needs a GCS token and Application Default Credentials cannot resolve one
- **THEN** that cycle fails as a whole with the ingest watermark held, the failure is reported through the
  existing sync failure outcome, and the next scheduled cycle attempts it again

#### Scenario: A refused token request is told apart from a missing credential

- **WHEN** a credential is found but its token request fails
- **THEN** the failure names the credential source and carries the token endpoint's answer, and does not
  report the credential as missing

#### Scenario: Startup is unaffected by a credential fault

- **WHEN** the service starts with a `google-cloud-storage` blob source whose credentials cannot be resolved
- **THEN** startup completes and the query surface serves normally; only the sync cycles fail

#### Scenario: A failing cycle does not rebuild the resolver

- **WHEN** many consecutive sync cycles fail to obtain a token
- **THEN** the credential resolver is created once and reused

### Requirement: Date-derived prefix file discovery

The service SHALL determine which files to ingest by resolving a date-derived blob prefix and listing
all blobs under that prefix. The prefix SHALL take the form `<path-prefix>/<date-path>/`, where
`<path-prefix>` is the configurable base path within the container and `<date-path>` is the target date
rendered through a **configurable date-directory layout** whose default is `{yyyy}/{MM}/{dd}`. The
layout SHALL be expressible as a single value covering both the three-segment form
(`{yyyy}/{MM}/{dd}`, e.g. `2026/06/18`) and a single-segment form (e.g. `2026-06-18`), since different
DIAL deployments bucket their log blobs by either.

The date-directory layout SHALL additionally be permitted to be **blank**, which SHALL mean the
deployment stores no date directory at all. In that mode the whole-day prefix SHALL absorb the
configured file-name head and SHALL take the form `<path-prefix>/<file-name-head>` — the head rendered
for the target date, with **no trailing separator** — e.g. `logs/date=2025-10-22` for a base path of
`logs` and a head layout of `'date='yyyy-MM-dd`. The head is what pins the day in that mode, so the
prefix remains date-derived and each whole-day listing still covers exactly one date. A blank layout
SHALL be admitted only where that holds; see *Date-directory layout is validated at startup*.

An empty date segment SHALL NOT be read as "a date directory rendering to nothing", i.e. the prefix
SHALL NOT degrade to `<path-prefix>/`. Such a prefix is independent of the date, so every whole-day
listing — the scheduled run, the operator backfill and the poller's full-day fallback alike — would
cover the entire base path and re-ingest every day it holds.

The target date SHALL be the current date minus a configurable day offset (default 1, i.e. the previous
day). The service MUST NOT require an exact blob key, since blob names contain an unpredictable suffix.
Every blob listed under the prefix SHALL be considered; which of them are then ingested is decided by the
ingest ledger (see "Ingested blobs are recorded in a persisted ledger").

#### Scenario: Prefix is resolved from the day offset

- **WHEN** a sync run starts with day offset 1 on 2026-06-19, with base path `logs` and the default
  date-directory layout
- **THEN** the service lists blobs under the prefix `logs/2026/06/18/`

#### Scenario: Prefix is resolved with a single-segment date layout

- **WHEN** a sync run starts with day offset 1 on 2026-06-19, with base path `your_dir` and a
  date-directory layout of `yyyy-MM-dd`
- **THEN** the service lists blobs under the prefix `your_dir/2026-06-18/`

#### Scenario: Prefix is resolved with no date directory

- **WHEN** a sync run starts with day offset 1 on 2025-10-23, with base path `logs`, a blank
  date-directory layout and a file-name head layout of `'date='yyyy-MM-dd`
- **THEN** the service lists blobs under the prefix `logs/date=2025-10-22`, carrying no trailing
  separator, and ingests the flat keys `logs/date=2025-10-22<epoch>-<uuid>.log.gz`

#### Scenario: A blank date layout does not widen the listing to the base path

- **WHEN** the date-directory layout is blank
- **THEN** no discovery path lists `<path-prefix>/` on its own, and a whole-day listing for one date
  does not return the keys of another date stored under the same base path

#### Scenario: All files under the prefix are processed

- **WHEN** the resolved prefix contains multiple blobs
- **THEN** the service considers every blob found under that prefix, ingesting each one the ledger does not
  record and skipping each one it does

#### Scenario: Empty prefix completes cleanly

- **WHEN** the resolved prefix contains no blobs
- **THEN** the run completes successfully having ingested zero rows and reports zero files processed

### Requirement: Uniform date-directory layout across discovery paths

Every ingestion path SHALL resolve its blob prefix through the configured date-directory layout, so
that the scheduled reconciliation run, both poller listing modes (`band` and the full-day fallback),
and the operator-triggered backfill agree on which keys belong to a given UTC date. A deployment
SHALL therefore become ingestible by configuration alone when its log blobs differ from the default
layout only in their date directory — **or carry no date directory at all** — with no code change and
no path left on the default.

The configured date-directory layout SHALL apply only to the date directory. The portion of the blob
**file name** that precedes the embedded timestamp is governed separately, by its own configured
layout (see *Configurable file-name head preceding the embedded timestamp*), because it too differs
between producers. Where the date-directory layout is **blank** the two compose differently but SHALL
NOT diverge: the file-name head is then the only date-bearing text there is, so the whole-day paths
carry it, and bounded (`band`) listing SHALL resolve to that same whole-day prefix extended by the
embedded-timestamp digits — never to the head twice.

Where a date directory **is** configured, bounded listing, the whole-day paths and the band-shape
check SHALL produce byte-identical prefixes to the ones they produced before a blank layout became
legal. Admitting the flat form SHALL be a widening of what is configurable, not a change to any
already-working deployment.

The embedded **timestamp** itself — its unit, its width and its position immediately after that head —
is produced by the log producer and SHALL NOT be governed by configuration; an environment whose file
names carry no such timestamp SHALL remain served by the full-day (`day`) listing fallback.

#### Scenario: Poller band listing uses the configured layout

- **WHEN** bounded (`band`) listing is in effect and the date-directory layout is `yyyy-MM-dd`
- **THEN** each listed band prefix places the date directory in the configured form, follows it with
  the configured file-name head (e.g. `your_dir/2026-06-18/date=2026-06-18…`), and leaves the
  embedded-timestamp digits of the key unchanged

#### Scenario: Poller full-day fallback uses the configured layout

- **WHEN** the full-day (`day`) listing fallback is in effect and the date-directory layout is
  `yyyy-MM-dd`
- **THEN** the poller lists the active day (and, within the grace window, the previous day) under
  prefixes carrying the configured date directory

#### Scenario: Default layout preserves existing prefixes

- **WHEN** no date-directory layout is configured
- **THEN** every path resolves exactly the prefixes it resolved before the layout was configurable,
  on the scheduled, poller and backfill paths alike

#### Scenario: Every path agrees under a blank date layout

- **WHEN** the date-directory layout is blank, the base path is `logs` and the file-name head layout
  is `'date='yyyy-MM-dd`
- **THEN** the scheduled run, the operator backfill and the poller's full-day fallback all list
  `logs/date=<date>`, each band prefix reads `logs/date=<date><band digits>` with the head appearing
  exactly once, and the band-shape check expects that same `logs/date=<date>` followed by a digit

### Requirement: Date-directory layout is validated at startup

The service SHALL validate the configured date-directory layout at startup and SHALL abort startup
when it is unusable, rather than starting and listing a prefix that matches no blob — or one that
matches far more than its target date. A layout is unusable when:

- it cannot be interpreted as a date layout;
- it cannot render a date — for example because it names a time-of-day field no date can supply;
- the **whole-day prefix** it produces renders any two distinct dates of a multi-year window
  identically. Such a layout collapses distinct dates onto one prefix, so each run lists far more than
  its target date while reporting success. The sweep SHALL be made over the rendered whole-day prefix
  rather than over the date segment alone, because the date segment is not always what pins the day:
  where the layout is blank the whole-day prefix is the rendered file-name head, and where a date
  directory is configured the head is not part of the whole-day prefix at all — so the same sweep
  keeps refusing `yyyy/MM` in the ordinary case and admits a blank layout exactly when the head pins
  the day. The check SHALL be made by rendering every date of the window, not a handful of probe
  dates: probes isolating the year, the month and the day catch a layout that omits a field (`MM/dd`
  collides across years) but admit one that merely weakens it (`yyyy/MM/E` carries a weekday where a
  day of the month belongs, and collides four times a month). The failure SHALL name a colliding pair
  of dates. The window SHALL span years rather than centuries, so a two-digit year stays a usable
  layout;
- one day's whole-day prefix is a **proper prefix of another day's**. A whole-day prefix that ends in
  a path separator cannot be, which is what rules this out wherever a date directory is configured; a
  blank date layout produces one that does not, and a variable-width head then collides —
  `'d='yyyy-M-d` renders `d=2025-1-1`, which prefix-matches `d=2025-1-10` … `d=2025-1-19`, so one
  whole-day listing would silently pull in ten other days while reporting success. Distinctness does
  not catch this, because the strings differ. The service SHALL sort the swept whole-day prefixes and
  SHALL refuse the layout when any entry is a proper prefix of its successor, naming the two days. A
  fixed-width head such as `'date='yyyy-MM-dd` passes.

A blank date-directory layout SHALL NOT be refused for being blank. It SHALL mean "no date directory",
and SHALL be admitted exactly when the checks above pass — that is, when the file-name head alone pins
the day and is prefix-free across days. A blank layout paired with a blank or non-date head therefore
still aborts startup, through the same whole-day sweep rather than through a rule of its own: both
days render `<path-prefix>/`, so they collide on the second date swept. `null` and blank SHALL be
treated alike, as the file-name head already treats them.

Every refusal SHALL name the text the operator actually configures — the rendered **date segment**,
or, where the date layout is blank, the rendered **file-name head** — rather than the whole prefix,
together with the offending configuration property and its environment variable.

The service SHALL log the resolved discovery prefix template once at startup, and that log SHALL
reflect the layout actually in effect — including the head-absorbed form where the date layout is
blank — so an operator can confirm what will be listed without waiting for a run.

#### Scenario: Unparsable layout aborts startup

- **WHEN** the configured date-directory layout is not a valid date layout
- **THEN** startup fails with an error naming the configuration property and its environment
  variable, and the service does not begin ingesting

#### Scenario: Layout naming a time field aborts startup

- **WHEN** the configured date-directory layout names a field a calendar date cannot supply (e.g. an
  hour field)
- **THEN** startup fails with an error naming the configuration property and its environment
  variable

#### Scenario: Layout omitting a date field aborts startup

- **WHEN** the configured date-directory layout omits a date field, so that two dates differing only
  in that field render the same text (e.g. a layout carrying month and day but no year)
- **THEN** startup fails with an error naming the configuration property and its environment
  variable

#### Scenario: Layout with a too-coarse date field aborts startup

- **WHEN** the configured date-directory layout names every date field but one of them is too coarse
  to separate days (e.g. a weekday in place of the day of the month, or a quarter in place of the
  month)
- **THEN** startup fails with an error naming the configuration property, its environment variable,
  and two dates the layout renders identically

#### Scenario: Blank layout whose head cannot pin the day aborts startup

- **WHEN** the configured date-directory layout is blank and the file-name head layout is blank too
  (or names no date field)
- **THEN** startup fails with an error naming the configuration property and its environment
  variable, and two dates whose whole-day prefixes are identical, rather than resolving a prefix that
  lists the entire base path

#### Scenario: Blank layout whose head pins the day is accepted

- **WHEN** the configured date-directory layout is blank and the file-name head layout is
  `'date='yyyy-MM-dd`
- **THEN** startup succeeds and the logged discovery prefix template shows the head-absorbed form
  (e.g. `logs/date=<date>`) with no empty date segment and no trailing separator

#### Scenario: A whole-day prefix that is a proper prefix of another day's aborts startup

- **WHEN** the configured date-directory layout is blank and the file-name head layout renders
  variable-width dates (e.g. `'d='yyyy-M-d`, which renders `d=2025-1-1` and `d=2025-1-10`)
- **THEN** startup fails with an error naming the configuration property, its environment variable,
  and the two days whose prefixes nest, rather than starting and listing ten days as one

#### Scenario: Refusal names the configured text, not the whole prefix

- **WHEN** a layout is refused for not distinguishing dates
- **THEN** the message quotes the rendered date segment — or, where the date layout is blank, the
  rendered file-name head — and the pair of dates it renders identically, so the operator reads back
  the value they set

#### Scenario: Valid layout is reported at startup

- **WHEN** the configured date-directory layout is valid
- **THEN** the service starts and logs the resolved discovery prefix template it will list under

### Requirement: Configurable file-name head preceding the embedded timestamp

The service SHALL resolve the text between the date directory and the blob file name's embedded
timestamp from a configured layout, so that a deployment whose producer names files differently
becomes ingestible on bounded (`band`) listing by configuration alone. The layout SHALL be
interpreted as a date layout rendered for the day the prefix covers, because a producer may embed the
date in that text (the default does). It SHALL default to the form the service resolved before it was
configurable, so no existing deployment's prefixes change.

A blank layout SHALL be accepted **where a date directory is configured**, and SHALL mean the embedded
timestamp begins the file name: an absent file-name head does not widen any listing there, because the
date directory still bounds it. Where the date-directory layout is itself blank the head is the only
text that can pin the day, so a blank head SHALL NOT be accepted in that combination — not by a rule of
its own, but because the whole-day distinctness sweep refuses it (see *Date-directory layout is
validated at startup*).

The head's reach SHALL likewise depend on the date-directory layout. Where a date directory is
configured, the head SHALL narrow bounded (`band`) listing only, and the whole-day prefixes used by the
scheduled reconciliation run, the operator backfill and the poller's full-day fallback SHALL be
unaffected by it. Where the date-directory layout is blank, the head is part of the whole-day prefix by
construction, so it SHALL govern every discovery path, and it SHALL still appear exactly once in a band
prefix.

The layout SHALL govern only that text. The digits of the embedded timestamp SHALL continue to be
derived from the requested time range, never configured.

#### Scenario: Default head preserves existing band prefixes

- **WHEN** no file-name head layout is configured
- **THEN** each band prefix carries the `date=<ISO date>` head it carried before the head was
  configurable (e.g. `logs/2026/06/24/date=2026-06-241782297`), on every band the range touches

#### Scenario: Blank head places the timestamp directly after the date directory

- **WHEN** the file-name head layout is blank, the base path is `your_dir` and the date-directory
  layout is `yyyy-MM-dd`
- **THEN** each band prefix reads `your_dir/<date directory>/<timestamp digits>` with no head between
  them (e.g. `your_dir/2026-06-24/1782297`)

#### Scenario: Head and date directory compose

- **WHEN** a blob whose file name begins with the embedded timestamp is stored under a
  single-segment date directory, the date-directory layout is `yyyy-MM-dd` and the file-name head
  layout is blank
- **THEN** bounded (`band`) listing discovers that blob and it is ingested

#### Scenario: Head applies to bounded listing only under a date directory

- **WHEN** a file-name head layout is configured and the date-directory layout is not blank
- **THEN** the whole-day prefixes used by the scheduled reconciliation run, the operator backfill and
  the poller's full-day fallback are unaffected by it

#### Scenario: Head governs every path under a blank date layout

- **WHEN** the date-directory layout is blank and the file-name head layout is `'data='yyyy-MM-dd`
- **THEN** the whole-day prefixes of the scheduled run, the backfill and the poller's full-day
  fallback all read `<path-prefix>/data=<date>`, and each band prefix reads
  `<path-prefix>/data=<date><band digits>` with the head appearing once, not twice

#### Scenario: A head rendering a leading separator does not double it

- **WHEN** the configured file-name head layout renders text beginning with a path separator
- **THEN** the resolved band prefix carries a single separator after the date directory

### Requirement: File-name head layout is validated at startup

The service SHALL validate the configured file-name head layout at startup and SHALL abort startup
when it is unusable, rather than starting and listing a prefix that matches no blob. A layout is
unusable when it cannot be interpreted as a date layout, or when it cannot render a date — for
example because it names a time-of-day field no date can supply, which is accepted as a layout and
fails only when a prefix is first resolved, i.e. on the first poll cycle.

Whether the head must **distinguish dates** SHALL depend on the date-directory layout, and SHALL NOT
be decided by this layout alone. Where a date directory is configured, the validation SHALL NOT
require the head to distinguish dates, and SHALL NOT refuse a blank or purely literal head: it is the
date directory, not this text, that must separate days, and refusing otherwise would refuse exactly
the value a producer writing `<epoch>-<uuid>.log.gz` needs. Where the date-directory layout is blank,
the head is the only text that can separate days, so it SHALL be required both to distinguish every
pair of dates and to be prefix-free across them — enforced by the whole-day checks in *Date-directory
layout is validated at startup*, whose failures name the rendered head.

The failure SHALL name the offending configuration property and its environment variable.

The service SHALL log a resolved band-prefix example once at startup, alongside the whole-day prefix
template, so an operator can confirm both assumptions against a real blob key without waiting for a
poll cycle.

#### Scenario: Unparsable head aborts startup

- **WHEN** the configured file-name head layout is not a valid date layout
- **THEN** startup fails with an error naming the configuration property and its environment
  variable, and the service does not begin ingesting

#### Scenario: Head naming a time field aborts startup

- **WHEN** the configured file-name head layout names a field a calendar date cannot supply (e.g. an
  hour field)
- **THEN** startup fails with an error naming the configuration property and its environment
  variable

#### Scenario: Blank head is accepted under a date directory

- **WHEN** the configured file-name head layout is blank and a date-directory layout is configured
- **THEN** startup succeeds and band prefixes place the embedded timestamp directly after the date
  directory

#### Scenario: Purely literal head is accepted under a date directory

- **WHEN** the configured file-name head layout names no date field at all and a date-directory
  layout is configured
- **THEN** startup succeeds and every band prefix carries that literal text

#### Scenario: A head that cannot separate days is refused under a blank date layout

- **WHEN** the date-directory layout is blank and the configured file-name head layout renders the
  same text for every date (blank, or purely literal)
- **THEN** startup fails with an error naming the configuration property, its environment variable
  and a colliding pair of dates, because nothing else in the prefix pins the day

#### Scenario: Resolved band prefix is reported at startup

- **WHEN** the service starts with a valid configuration
- **THEN** it logs a rendered band-prefix example reflecting the layouts actually in effect

### Requirement: A file name bounded listing cannot match is reported

The service SHALL report blob file names that the configured file-name head cannot match, rather than
leaving a misconfigured bounded (`band`) listing to report healthy cycles that discover nothing. On
every whole-day listing it already performs, the service SHALL check each listed key's file name
against the configured head followed by at least one digit, SHALL count each key that does not match,
and SHALL log a warning identifying a non-matching key, the shape expected, and the remedies
available.

The check SHALL NOT perform any additional listing: it is an assertion over keys already retrieved,
not a probe of the container. It SHALL NOT change which blobs are ingested — a non-matching key is
still ingested by the whole-day paths exactly as before — because a mismatch is a discovery-narrowing
defect, not a data defect.

The warning SHALL be logged at most once per process, while the count SHALL be recorded on every run,
so the condition is visible to monitoring for as long as it persists without the log repeating it.

Where the date-directory layout is **blank** the check SHALL remain in force but is necessarily weaker,
and the service SHALL NOT claim otherwise. The whole-day prefix there already carries the head, so a key
the listing returned cannot fail the head comparison and only the trailing-digit test still applies; a
*wrong* head makes the whole-day listing itself return nothing, which no assertion over its results can
distinguish from an idle day. The remedy the warning names SHALL therefore differ by mode: falling back to
whole-day listing SHALL be offered only where a date directory exists, since without one the whole-day
paths list under that same head and no fallback exists. The rendered prefix logged at startup — which an
operator can hold against a real key — SHALL be what covers the wrong-head case in that mode.

#### Scenario: Matching file names are not reported

- **WHEN** a whole-day run lists blobs whose file names all begin with the configured head followed by
  the embedded timestamp
- **THEN** nothing is counted and no warning is logged

#### Scenario: A non-matching file name is counted and warned

- **WHEN** a whole-day run lists a blob whose file name does not begin with the configured head
  followed by a digit
- **THEN** the run counts it, logs a warning naming the offending key and the expected shape, and
  still ingests the blob

#### Scenario: The warning does not repeat

- **WHEN** a second whole-day run in the same process again lists non-matching file names
- **THEN** the count increases again and no further warning is logged

#### Scenario: The remedy offered depends on whether a date directory exists

- **WHEN** the warning is logged and the date-directory layout is blank
- **THEN** it does not offer full-day listing as an unaffected fallback, and states instead that the
  file-name head is what every discovery path lists under
- **AND** with a date-directory layout configured it offers that fallback as before

### Requirement: Blob compression format is detected from the leading bytes

The service SHALL accept a usage-log blob compressed with either gzip or zstd. It SHALL pick the decoder from the
blob's leading bytes, never from its name:

| Leading bytes  | Format |
|----------------|--------|
| `1F 8B`        | gzip   |
| `28 B5 2F FD`  | zstd   |

Blobs of both formats MAY be listed under one prefix, including within one day. Each SHALL be decoded by its own
leading bytes. Every ingest path SHALL apply the same detection: the poller, the scheduled reconciliation run,
the operator backfill and the retry sweep.

A gzip blob MAY hold several concatenated gzip members, and a zstd blob several concatenated zstd frames. The
service SHALL read each as one continuous stream.

Each blob's format SHALL be decided before any of its lines is parsed:

- A blob whose leading bytes match neither format SHALL fail without any of its records being mapped, and SHALL be
  recorded in the failure ledger with the reason `unsupported_format` (see `data-sync-failures`). Its day continues
  with the remaining blobs.
- A blob that ends before its leading bytes decide its format, an empty blob included, SHALL fail with the
  transient reason `read_error`. It cannot be told apart from a read that was cut short.

The service SHALL read a zstd frame whose window is at most 8 MiB, the size the zstd format recommends every decoder
support. A frame whose window is larger SHALL fail the blob with the deterministic reason `unsupported_format`, not
`corrupt_zstd`: the stream is valid, but the service cannot read it. A frame whose content size is known up front (a
single-segment frame) declares no window, and its whole content is its window: one whose content size is over 8 MiB
SHALL fail the same way. The service SHALL check each frame's header before decoding any of its blocks, so a refused
frame never has its content buffered. zstd levels 1 to 19 without long-distance matching stay within 8 MiB; levels 20
and above, and long-distance matching, may not.

`sync.max-line-bytes` SHALL bound each decompressed line in either format alike.

The service SHALL expose a counter, `sync.blobs.format`, tagged `format` with `gzip`, `zstd` or `unsupported`. It
SHALL be incremented once for each blob read whose format was decided, on every ingest path. A zstd blob's format is
decided by its first frame header: when that frame's window is over 8 MiB, the blob SHALL be counted as
`unsupported`, not `zstd`. A blob that ended before its format was decided SHALL NOT be counted.

#### Scenario: A zstd blob is ingested

- **WHEN** a blob named `logs/a.log.zst` starts with `28 B5 2F FD` and holds three valid NDJSON records
- **THEN** its three records are mapped and written, the blob is recorded in the ingest ledger, and
  `sync.blobs.format{format=zstd}` grows by one

#### Scenario: A gzip blob is ingested as before

- **WHEN** a blob named `logs/b.log.gz` starts with `1F 8B` and holds valid NDJSON records
- **THEN** its records are mapped and written as before, and `sync.blobs.format{format=gzip}` grows by one

#### Scenario: Both formats are ingested from one prefix

- **WHEN** a day's prefix lists one gzip blob and one zstd blob
- **THEN** both are ingested in the same run, each decoded by its own leading bytes

#### Scenario: The format follows the bytes, not the name

- **WHEN** a blob named `logs/c.log.gz` starts with the zstd magic
- **THEN** it is decoded as zstd and ingested

#### Scenario: Concatenated gzip members are read as one stream

- **WHEN** a gzip blob holds two gzip members written one after the other, each with records
- **THEN** the records of both members are ingested

#### Scenario: Concatenated zstd frames are read as one stream

- **WHEN** a zstd blob holds two zstd frames written one after the other, each with records
- **THEN** the records of both frames are ingested, and line numbers continue across the frame boundary

#### Scenario: A blob in neither format is parked

- **WHEN** a blob starts with `{"` because it holds uncompressed NDJSON
- **THEN** none of its records is written, the blob's failure is recorded with the class `deterministic` and the
  reason `unsupported_format`, `sync.blobs.format{format=unsupported}` grows by one, and the day's other blobs are
  ingested

#### Scenario: A zstd window over 8 MiB is unsupported

- **WHEN** a zstd blob was streamed with long-distance matching, so its frame header declares a 16 MiB window
- **THEN** none of its records is written, the blob's failure is recorded with the class `deterministic` and the
  reason `unsupported_format`, and `sync.blobs.format{format=unsupported}` grows by one, not `format=zstd`

#### Scenario: A single-segment zstd frame over 8 MiB is unsupported

- **WHEN** a zstd blob's first frame is single-segment, declaring no window and a content size of 8 MiB plus one byte
- **THEN** none of its records is written, its content is not buffered, and the blob's failure is recorded with the
  class `deterministic` and the reason `unsupported_format`

#### Scenario: A zstd window of exactly 8 MiB is read

- **WHEN** a zstd blob's frame header declares an 8 MiB window
- **THEN** its records are ingested

#### Scenario: A short blob agreeing with neither magic is unsupported, not an early end

- **WHEN** a blob holds only the two bytes `1F 00`
- **THEN** its failure is recorded with the class `deterministic` and the reason `unsupported_format`, not the
  transient `read_error`: its leading bytes already rule out both formats

#### Scenario: An empty blob is a transient read failure

- **WHEN** a listed blob has zero bytes
- **THEN** its failure is recorded with the class `transient` and the reason `read_error`, and
  `sync.blobs.format` does not change

#### Scenario: The line cap applies to zstd lines

- **WHEN** a zstd blob holds a line whose decompressed length exceeds `sync.max-line-bytes`
- **THEN** that line is skipped and counted on `sync.lines.oversized`, and the lines after it are parsed

### Requirement: Log parsing and transformation

The service SHALL read each blob as a newline-delimited JSON (NDJSON) stream compressed with gzip or zstd
(see "Blob compression format is detected from the leading bytes") and transform each record into a ClickHouse
row according to an external column mapping (see "Configurable column mapping").
For each declared **mapped** column the service SHALL resolve the configured source —
a dotted JSON path within the record, or the `$sourceFile` synthetic token — coerce the resolved value
to the column's declared extraction kind, apply the configured transform (if any), and resolve absent
or blank source values as follows: if the column declares a default, the service SHALL use that
default; otherwise, if the column is declared `nullable`, the service SHALL emit a JSON `null` for that
column; otherwise the service SHALL fall back to the kind's zero value (so a non-nullable column
without a producer value still inserts safely). For a declared **derived** column the service SHALL
instead resolve each path in the column's `sources` list to a node and compute the value via the named
deriver (see "Closed named deriver registry"), then apply the same absent/blank fallback. The merged
streaming `assembled_response` field MAY be read as a deriver source (e.g. for `response_id` and
body-derived token counts) and MAY additionally be persisted as a column of its own (see "The merged
assembled response is persisted"); the two uses are independent. Columns whose source is a JSON
array SHALL be mapped using the `string-array` transform with the `array<string>` kind. The transform
that converts an ISO-like timestamp to a ClickHouse `DateTime64` literal (replacing `T` with a space)
SHALL be available as a named transform. Monetary columns (`total_price`, `deployment_price`) SHALL be
coerced so the producer's decimal value is preserved exactly (passed through without lossy binary
floating-point conversion). `response.status` SHALL be mapped with the numeric (long) kind so it is
stored as an integer.

#### Scenario: NDJSON record is mapped via the configured mapping

- **WHEN** a blob contains a valid NDJSON usage-log record
- **THEN** the service produces a row whose keys are exactly the configured column names, each value
  resolved from its configured source path (or computed by its configured deriver), coerced to its
  declared kind, and passed through its configured transform

#### Scenario: Derived column is computed at ingest

- **WHEN** a declared column specifies a `derive` name with `sources` instead of a single `source`
- **THEN** the service computes its value with the named deriver from the resolved source nodes and
  applies the column's absent/blank fallback

#### Scenario: Response status is stored as a number

- **WHEN** a record's `response.status` is mapped with the numeric kind
- **THEN** the inserted value is the status as an integer suitable for a `UInt16` column

#### Scenario: Absent value in a nullable column becomes null

- **WHEN** a declared column is nullable, has no configured default, and its source value is absent or
  blank in the record
- **THEN** the row emits a JSON `null` for that column rather than a zero or empty value

#### Scenario: Absent value in a non-nullable column without a default falls back to zero

- **WHEN** a declared column is not nullable, has no configured default, and its source value is absent
  or blank
- **THEN** the row uses the extraction kind's zero value so the insert remains valid

#### Scenario: Missing source falls back to the configured default

- **WHEN** a declared column's source value is absent or blank in the record and the column declares a
  default
- **THEN** the row uses the configured default for that column

#### Scenario: Monetary value is preserved exactly

- **WHEN** a record carries a `token_usage.price` or `token_usage.deployment_price` decimal value
- **THEN** the inserted value preserves the producer's decimal precision without binary
  floating-point rounding

### Requirement: Reported cache write tokens are persisted

The service SHALL persist a producer-reported cache-write token count (nested under `token_usage` as
the provider's prompt-tokens-details cache-write count) to the `cache_creation_tokens` column, and
SHALL NOT store `0` for a record that reports a non-zero count. When the producer does not report the
count, the column SHALL be NULL per the nullable-column absent/blank fallback, so "not reported" stays
distinguishable from a reported zero.

The guarantee SHALL hold independently of the response's transport and upstream API shape — a streamed
response, whose body and merged response are an SSE transcript rather than a JSON document, SHALL
persist the count exactly as a non-streamed one does. Deriving the value from the response payload
cannot meet this, since an SSE transcript does not parse as JSON and normalized/native payloads spell
the count differently; the count is therefore read from the record's own `token_usage` accounting,
which the producer populates for every shape.

This is a behavioral guarantee about the ingested value; the specific JSON source path remains an
implementation detail of the (overridable) default column mapping and is not pinned here.

#### Scenario: Reported cache-write token count is stored

- **WHEN** a record's `token_usage` reports a cache-write token count of N (including 0)
- **THEN** the ingested row's `cache_creation_tokens` equals N

#### Scenario: Streamed response reports a cache write

- **WHEN** a record for a streamed response carries an SSE transcript in `response.body` and
  `assembled_response`, and its `token_usage` reports a cache-write token count of N
- **THEN** the ingested row's `cache_creation_tokens` equals N, not `0`

#### Scenario: Absent cache-write token count is null

- **WHEN** a record's `token_usage` does not report a cache-write token count (including when it
  carries no prompt-tokens-details object at all)
- **THEN** the ingested row's `cache_creation_tokens` is NULL

### Requirement: Reported operation duration is persisted

The service SHALL persist a producer-reported operation duration, in milliseconds, to the
`operation_duration_ms` column of `dial_usage_log`, and SHALL NOT store `0` for a record that reports a
non-zero duration. The value SHALL be stored as reported, without re-derivation from the record's
timestamps: the producer measures the interval it alone can see (from accepting the request to having the
full response body for a live request; from accepting it to emitting the log entry for a background job,
which includes the producer's own detection lag), and a duration recomputed here from `request.time` and
ingest time would describe a different interval.

A reported duration of `0` SHALL be stored as `0`, because the producer clamps the measurement at zero and
an operation rejected before any upstream work legitimately completes inside a millisecond.

The producer reports whole milliseconds. A reported value that is not a whole number of milliseconds, or is not
a number at all, is a coercion failure rather than a reported duration (see "A value that fails to coerce to its
column's kind is counted and falls back like an absent one"). It is stored as `0`, like a duration that was not
reported, and it is counted, so a producer that changed its unit or format shows on the coercion-failure counter
instead of being silently truncated.

The column is not nullable. When a record carries no duration — which for this field means it was produced
by a DIAL Core older than the release that introduced it, since the producer emits it unconditionally
otherwise — the column SHALL take the non-nullable absent/blank fallback and store `0`. "Not reported" is
therefore indistinguishable from a measured zero on this column, by decision: the distinction identifies a
producer version rather than a property of the request, and the correction is to upgrade the producer.

This is a behavioral guarantee about the ingested value; the specific JSON source path remains an
implementation detail of the (overridable) default column mapping and is not pinned here.

#### Scenario: Reported operation duration is stored

- **WHEN** a record reports an operation duration of N milliseconds
- **THEN** the ingested row's `operation_duration_ms` equals N

#### Scenario: A reported zero duration stays zero

- **WHEN** a record reports an operation duration of `0`
- **THEN** the ingested row's `operation_duration_ms` is `0`, not treated as an absent value

#### Scenario: A fractional duration is a counted failure

- **WHEN** a record reports an operation duration of `12.7`
- **THEN** the ingested row's `operation_duration_ms` is `0`, and the coercion failure is counted for that
  column

#### Scenario: A record from a producer that does not report the duration

- **WHEN** a record carries no operation duration field
- **THEN** the ingested row's `operation_duration_ms` is `0` (the non-nullable fallback), and the record is
  ingested normally rather than dropped

### Requirement: Reported route is persisted

The service SHALL persist the route a producer reports as having served a request in two columns of
`dial_usage_log`:

- `route_name` holds the route's name as reported. The service SHALL store it verbatim and SHALL NOT
  normalize, lower-case or resolve it against any configuration.
- `route_type` holds the kind of route as reported. The current producer reports `global` (a route
  configured in its `routes` section) or `application` (a route configured under an application). The
  service SHALL store the reported value verbatim and SHALL NOT reject a value outside that pair, so that
  a new route kind ingests without a service change.

Both columns are `Nullable`. A record that carries neither field, which the producer emits for every
request that no route served, SHALL store NULL in both columns and SHALL be ingested normally rather than
dropped. The two fields are independent: a record that reports one and omits the other SHALL store the
reported value and NULL for the other. A blank value is stored as NULL, like an absent one. NULL is
therefore the "not served by a route" signal, so it never collides with a reported value.

A route name is unique only within its kind and, for an application route, within its application. The
service SHALL NOT combine the two columns, or the route columns with `deployment`, into a derived key; a
consumer that needs a unique route identity groups on the columns it needs.

The route columns SHALL NOT change how `event_kind` is classified. `event_kind` stays derived from the
request URI.

This is a behavioral guarantee about the ingested values. The specific JSON source paths remain an
implementation detail of the (overridable) default column mapping and are not pinned here.

#### Scenario: A request served by a global route

- **WHEN** a record reports `route_name` `vector-store` and `route_type` `global`
- **THEN** the ingested row's `route_name` is `vector-store` and its `route_type` is `global`

#### Scenario: A request served by an application route

- **WHEN** a record reports `deployment` `my-app`, `route_name` `index-search` and `route_type`
  `application`
- **THEN** the ingested row's `deployment` is `my-app`, its `route_name` is `index-search` and its
  `route_type` is `application`

#### Scenario: A request no route served

- **WHEN** a record carries neither `route_name` nor `route_type`
- **THEN** the ingested row's `route_name` and `route_type` are both NULL, and the row is ingested
  normally

#### Scenario: Only one of the two fields is reported

- **WHEN** a record reports `route_name` `vector-store` and carries no `route_type`
- **THEN** the ingested row's `route_name` is `vector-store` and its `route_type` is NULL

#### Scenario: A blank route field reads as absent

- **WHEN** a record reports `route_name` as an empty string
- **THEN** the ingested row's `route_name` is NULL

#### Scenario: An unrecognized route kind

- **WHEN** a record reports a `route_type` other than `global` or `application`
- **THEN** the ingested row stores that value as reported, and the record is not rejected

#### Scenario: Rows ingested before the columns existed

- **WHEN** the route columns are added to a table that already holds rows
- **THEN** those rows read NULL in both columns until their source blobs are re-ingested

#### Scenario: Route columns do not reclassify the event

- **WHEN** a record reports `route_type` `global` for a request URI that the `event_kind` classifier does
  not recognize as a route
- **THEN** the ingested row's `event_kind` is whatever the URI classifier yields, regardless of the route
  columns

### Requirement: The merged assembled response is persisted

The service SHALL persist the producer's merged streaming response, `assembled_response`, to a column
of `dial_usage_log_payload` when the configured mapping declares one, storing the producer's value
verbatim with no reassembly, parsing, or normalization of its own. There is one exception: when
`sync.inline-files-max-size` is set, the payloads of inline files longer than it are removed from the value,
and when `sync.inline-files-drop-truncated` is on, a value DIAL Core cut at 4 MiB inside a file is cut back to
before that file (see "Inline files are removed from payload bodies in drop mode"). That parse locates files only and never validates,
rejects or repairs the value. A value that does not parse is handled by that requirement's "Body formats" and
"Truncated bodies" rules: removals found before the parse error are kept, and a truncated body is cut back to
before the file the cut landed in; nothing else in such a value is changed. The column SHALL be nullable, so a
record that carries no `assembled_response` stores `NULL` rather than an empty string and "the producer
sent nothing" stays distinguishable from "the producer sent an empty response".

The expected value is a **merged JSON response message**, for a streamed and a non-streamed call
alike — that is what makes the column readable as an answer where `response.body` on a streamed call is
a raw chunk transcript. The service SHALL nonetheless store the value as reported **whatever its
shape**, and SHALL NOT validate, parse, or reject it on shape: deciding what arrived would mean parsing
a payload the service otherwise never reads, and a row rejected or emptied on that basis would report
"no response" for a request that had one.

A stored value that does not parse as JSON therefore SHALL NOT be treated as an ingest failure, and a
consumer that needs a message SHALL parse the column defensively. A minority of records — including
current ones, not only historical ones — carry a value that does not parse, some of them an SSE
transcript in place of the merged message. The persisted shape is the producer's contract, not this
service's: ADAS neither guarantees JSON nor repairs a payload that is not, so a consumer that assumes
JSON will fail on that minority rather than on nothing.

Persisting the merged response SHALL NOT change how it feeds derived columns: it remains available as
a deriver source for the `dial_usage_log` mapping, and a column derived from it is unaffected by
whether it is also stored, or by which table stores it. `response_id` and `reasoning_tokens` therefore
remain columns of `dial_usage_log` while their source is stored on `dial_usage_log_payload`, because a
deriver reads the parsed record rather than a stored column.

#### Scenario: The assembled response is stored when the mapping declares it

- **WHEN** a record carries `assembled_response`, the payload mapping declares the corresponding column,
  `sync.inline-files-drop-truncated` is off and `sync.inline-files-max-size` is unset
- **THEN** the inserted `dial_usage_log_payload` row stores the producer's value verbatim

#### Scenario: Drop mode removes files from the assembled response

- **WHEN** `sync.inline-files-max-size` is `0` and a chat record's `assembled_response` carries
  `choices[0].message.audio.data`
- **THEN** the stored `assembled_response` carries that value as `""` and is otherwise the producer's
  value verbatim

#### Scenario: A record without an assembled response stores null

- **WHEN** a record carries no `assembled_response` and the mapping declares the column as nullable
- **THEN** the inserted row stores `NULL` for it, and the record is ingested normally

#### Scenario: A value that is not JSON is stored unchanged

- **WHEN** a record's `assembled_response` is not a JSON document (for example an SSE transcript), and
  neither inline-files setting is in effect, or DIAL Core did not cut the value and no size limit is set,
  or the value holds no inline file longer than the limit at a location of the record's API
- **THEN** the inserted row stores that value verbatim, and ingest neither fails, skips, nor empties the
  column (otherwise an SSE transcript is scanned event by event, as the inline-files requirement says)

#### Scenario: Deriving from the assembled response is unchanged

- **WHEN** a `dial_usage_log` column derives its value from `assembled_response` and the payload mapping
  also declares `assembled_response` as a stored column
- **THEN** the derived column's value is exactly what it would be were the column not stored, and it is
  unaffected by the payload column living in a different table

### Requirement: Persisted columns are governed by the mapping (allowlist)

The service SHALL persist only the columns declared in the configured mapping (allowlist semantics):
a field that is not declared MUST NOT be written, regardless of its presence in the source record.
The shipped **payload** mapping declares the heavy body columns `request_body`, `response_body`, and
`assembled_response`, so raw prompt content, raw response content, and the producer's merged response
all ARE persisted to ClickHouse. Whether heavy content is captured is therefore controlled entirely by
that mapping (removing those columns from it, or removing the payload target itself, stops capturing
them). When captured, access to those columns and their retention MUST be governed
operationally — column-level access controls plus a retention/TTL policy — because the service applies
no masking or redaction of its own. Removing inline files under `sync.inline-files-max-size` or
`sync.inline-files-drop-truncated` (see "Inline files are removed from payload bodies in drop mode") is not redaction:
it removes file payloads at fixed locations only, and every text value is still stored as captured.
Personal data in prompt text or file names, and in any file kept because it is within the limit or no limit
is set, remains covered only by those operational controls.

`assembled_response` is captured **in addition to** `response_body` rather than instead of it, and the
two overlap: for a streamed call the raw body is a chunk transcript while the merged response is the
same content assembled. Capturing both is a deliberate cost — one more unbounded-size column of
verbatim user-visible content per row — accepted because the merged response is the only form in which
a consumer can read an answer without reassembling a stream, and because dropping the raw body would
lose the transport-level detail an operator needs to diagnose a malformed stream. An installation that
does not want the merged response captured removes its column from the payload mapping, exactly as for
the other two.

#### Scenario: Declared heavy payload columns are captured

- **WHEN** a record contains `request.body`, `response.body`, and/or `assembled_response` and the
  payload mapping declares the corresponding columns
- **THEN** the inserted `dial_usage_log_payload` row contains those fields' values, less the payloads of
  inline files longer than `sync.inline-files-max-size` when it is set, and cut back before the file the
  cut landed in for a body DIAL Core cut at 4 MiB when `sync.inline-files-drop-truncated` is on

#### Scenario: An undeclared payload column is not captured

- **WHEN** a record contains `assembled_response` and no mapping declares a column for it
- **THEN** no inserted row contains an `assembled_response` column, though its value MAY still feed
  derived columns such as `response_id`

#### Scenario: Removing the payload target stops capturing content

- **WHEN** the payload target is removed from the configured target list
- **THEN** ingestion continues to write `dial_usage_log` rows and writes no verbatim body content
  anywhere, and the derived columns computed from the record's bodies are unaffected

#### Scenario: Only declared columns are written

- **WHEN** a record contains fields that are not declared as columns in the mapping
- **THEN** the inserted row contains only the declared columns and none of the undeclared fields

### Requirement: Malformed lines are skipped

The service SHALL skip any NDJSON line that cannot be parsed, log a warning for it, and count it,
without failing the rest of the run. A malformed line MUST NOT abort ingestion of the remaining
lines in the file or the remaining files in the run.

A line whose decompressed length exceeds `sync.max-line-bytes` SHALL be skipped and counted the same
way, and the service MUST NOT hold more than that many bytes of it in memory while reading past it, so
a blob consisting of one enormous line cannot exhaust the heap or make every poll cycle fail on the
same blob. The warning SHALL state the line's length and the configured cap. Each such line SHALL also
increment the `sync.lines.oversized` counter (scheduled sync and backfill alike), so oversized skips
can be told apart from malformed ones; both remain part of the skipped-rows count.

A blob with any skipped line SHALL also be recorded in the failure ledger as a `records` subject with the reason
`skipped_records`, naming the count and the first line numbers of each cause (`data-sync-failures`). Line numbers
count every line of the decompressed stream from 1, blank lines included.

The cap bounds the raw line buffer, not the memory a line costs. A line just under the cap is held at
once as its bytes, its decoded string (up to twice the byte count for non-Latin-1 text), its JSON tree,
its mapped row and its share of the open batch, so one parsing thread needs a small multiple of the
cap, and the scheduled sync and a backfill can each be parsing at the same time. The cap SHALL be
between 1 KiB and 1 GiB. A line buffer grown well past the read chunk by one long line SHALL be
released once that line is consumed rather than kept for the rest of the blob.

Lines SHALL be split on LF only. A CR SHALL be stripped only when it directly precedes the LF (CRLF);
a lone CR does not end a line and stays part of it.

#### Scenario: A bad line does not abort the run

- **WHEN** a blob contains a line that cannot be parsed as a valid record
- **THEN** the service logs a warning, increments the skipped-rows count, and continues processing
  the remaining lines and files

#### Scenario: A blob with a bad line is recorded in the failure ledger

- **WHEN** the third line of a blob, after a blank second line, cannot be parsed, and the blob's other records are
  written
- **THEN** the blob is recorded in the ingest ledger, and the failure ledger holds a `records` failure for it with
  the reason `skipped_records` and a message naming one `malformed_line` at line 3

#### Scenario: An oversized line is skipped without being buffered

- **WHEN** a blob contains a line longer than `sync.max-line-bytes`, with or without a trailing newline
- **THEN** the service logs a warning naming the line's length and the cap, increments the skipped-rows
  count, and parses the lines after it

#### Scenario: Oversized skips are counted apart from malformed ones

- **WHEN** a blob contains two lines longer than `sync.max-line-bytes` and one line that is not valid JSON
- **THEN** the skipped-rows count grows by three and the `sync.lines.oversized` counter by two

#### Scenario: A CRLF line ending is accepted

- **WHEN** a blob's lines end with CRLF
- **THEN** each line is parsed without its trailing CR, and a line exactly at the cap is not skipped

### Requirement: Batched inserts via a dedicated writer credential

The service SHALL insert rows into ClickHouse in batches, using a ClickHouse credential that is
separate from the read-only credential used by the query/discovery path. The read path's ClickHouse
access MUST remain read-only.

Within a single ingestion run (a poll cycle or a scheduled reconciliation run), the service SHALL
accumulate mapped rows across the run's blobs into shared batches and flush a batch when it reaches
**either** the configured row count (`sync.batch-size`) **or** a configured accumulated serialized-byte
size (`sync.max-batch-bytes`), whichever is reached first, and once more at the end of the run — rather
than flushing a separate partial batch per blob — so that a run of many small blobs produces few large
inserts rather than one insert per blob. The byte-size bound SHALL ensure that accumulating rows across
a run's blobs cannot, on its own, grow a batch's in-memory serialized payload past the JVM's maximum
array length — the bound caps the multi-row buffer, not a single row, so a lone row whose own serialized
form exceeds the array length remains an inherent limit it cannot guard against. The accumulated-byte
estimate SHALL approximate each row's **escaped UTF-8** serialized size — accounting for JSON string
escaping and multi-byte characters — so that the bound reflects the payload actually produced at flush
rather than an undercount, while remaining a cheap estimate rather than a real serialization.

When the writer serializes a batch for insertion it MUST NOT first materialize the entire batch as a
single in-memory buffer (neither one `String` nor one `byte[]`); it SHALL stream the batch to ClickHouse
row by row, so the peak insert memory beyond the retained row buffer is bounded by roughly a single
row's serialized form regardless of batch size. The shipped default byte bound (`sync.max-batch-bytes`)
SHALL be heap-relative — small enough that a full batch flushes safely under a typical container heap —
while remaining operator-overridable within the validated range.

The isolation of a single blob's ingest failure (counted and skipped, the run continuing and the
watermark still advancing) SHALL be preserved, and such a failure MUST NOT discard rows already
accumulated from other blobs in the same run.

#### Scenario: Rows are inserted in batches

- **WHEN** a file yields more rows than the configured batch size
- **THEN** the service inserts the rows in multiple batches of at most the configured size

#### Scenario: A run's small blobs share batches

- **WHEN** an ingestion run processes many blobs that each yield fewer rows than the configured batch
  size
- **THEN** their rows accumulate into shared batches flushed when the configured size is reached and
  once at the end of the run, rather than one insert per blob

#### Scenario: A large-row batch flushes on the byte bound before the row count

- **WHEN** the rows accumulated in the shared buffer reach the configured serialized-byte size before
  the buffer reaches the configured row count
- **THEN** the service flushes the buffered rows as a batch at that point, so the in-memory payload
  stays bounded regardless of individual row size

#### Scenario: A batch is streamed to ClickHouse without a whole-batch buffer

- **WHEN** the writer flushes a batch to ClickHouse
- **THEN** it serializes and sends the rows incrementally rather than first assembling the entire batch
  as one in-memory `byte[]` or `String`, so peak insert memory beyond the retained row buffer does not
  scale with the batch's total serialized size

#### Scenario: A failed blob does not discard the run's buffered rows

- **WHEN** one blob fails to ingest after earlier blobs in the same run have already contributed rows
  to the shared batch
- **THEN** the service counts and skips the failing blob and retains the rows already accumulated from
  the other blobs

#### Scenario: Writer credential is isolated from the read path

- **WHEN** the sync job writes to ClickHouse
- **THEN** it uses the dedicated writer credential, and the read/discovery path continues to use its
  own read-only credential

### Requirement: An insert refused for lack of disk space is classified distinctly

The service SHALL recognise a ClickHouse write refused for lack of disk space (server error code 243,
`NOT_ENOUGH_SPACE`) as its own failure mode, distinct from an otherwise-failed insert, and SHALL report
it as such in logs and metrics, naming the target table. Recognition SHALL be by the numeric server
error code rather than by matching message text.

A failed batch insert is a **run-level** fault, not the blob-scoped failure the poller isolates (a
corrupt blob is counted, skipped, and does not hold the watermark). The one exception is a data-class refusal, which
is split by blob ("A batch ClickHouse refuses for its data is split by blob"). For any other failure, disk exhaustion
included, the run stops writing. A poll cycle then leaves its watermark unchanged and records in the ingest ledger
only the blobs whose rows were all written before the failure. Every other blob it read stays eligible for
re-ingest, and the next cycle retries. Daily ingest therefore resumes on
its own once space is available, with no operator action and no rows lost. Rows an earlier attempt
already flushed and a retry writes again SHALL collapse on the table's deduplication key rather than
double-count, exactly as any other re-ingest does.

A failure the service cannot attribute to disk exhaustion SHALL keep its existing generic treatment, so
a driver or server change that stops surfacing code 243 costs the specific classification and nothing
more.

#### Scenario: A disk-full insert is named in logs and metrics

- **WHEN** ClickHouse refuses a batch insert with error code 243 (`NOT_ENOUGH_SPACE`)
- **THEN** the service logs the failure as disk exhaustion, naming the target table, and increments the
  insert-failure metric with a reason distinguishing it from other insert failures

#### Scenario: The poller holds its watermark and recovers unattended

- **WHEN** a poll cycle's batch insert fails after one or more blobs have contributed rows, whether ClickHouse
  refused it for lack of disk space or for any other reason that is not a data-class refusal
- **THEN** the cycle fails without advancing the watermark, the blobs whose rows the failed insert carried
  are not recorded in the ledger, and a later cycle re-ingests them successfully once the write path is
  healthy again

#### Scenario: Another insert failure keeps its generic treatment

- **WHEN** a batch insert fails for a reason other than error code 243
- **THEN** the failure is surfaced as an ordinary run-level insert failure, not as disk exhaustion, unless it is a
  data-class refusal, which is split by blob

### Requirement: A batch ClickHouse refuses for its data is split by blob

When ClickHouse refuses a batch insert with a **data-class** error, the service SHALL split the batch by blob rather
than fail the flush. A data-class error is one whose numeric server error code is in this closed set:

| Code | Name |
|------|------|
| 6    | `CANNOT_PARSE_TEXT` |
| 25   | `CANNOT_PARSE_ESCAPE_SEQUENCE` |
| 26   | `CANNOT_PARSE_QUOTED_STRING` |
| 27   | `CANNOT_PARSE_INPUT_ASSERTION_FAILED` |
| 38   | `CANNOT_PARSE_DATE` |
| 41   | `CANNOT_PARSE_DATETIME` |
| 53   | `TYPE_MISMATCH` |
| 69   | `ARGUMENT_OUT_OF_BOUND` |
| 70   | `CANNOT_CONVERT_TYPE` |
| 72   | `CANNOT_PARSE_NUMBER` |
| 117  | `INCORRECT_DATA` |
| 128  | `TOO_LARGE_ARRAY_SIZE` |
| 130  | `CANNOT_READ_ARRAY_FROM_TEXT` |
| 131  | `TOO_LARGE_STRING_SIZE` |
| 321  | `VALUE_IS_OUT_OF_RANGE_OF_DATA_TYPE` |
| 349  | `CANNOT_INSERT_NULL_IN_ORDINARY_COLUMN` |
| 376  | `CANNOT_PARSE_UUID` |
| 407  | `DECIMAL_OVERFLOW` |
| 441  | `CANNOT_PARSE_DOMAIN_VALUE_FROM_STRING` |
| 467  | `CANNOT_PARSE_BOOL` |
| 469  | `VIOLATED_CONSTRAINT` |
| 563  | `CANNOT_READ_MAP_FROM_TEXT` |
| 675  | `CANNOT_PARSE_IPV4` |
| 676  | `CANNOT_PARSE_IPV6` |
| 691  | `UNKNOWN_ELEMENT_OF_ENUM` |

Recognition SHALL be by the code, never by message text. Every other failure SHALL fail the flush as before,
including:
- a transport fault or an unavailable server;
- a memory limit;
- too many parts;
- disk exhaustion.

The split works as follows:
- The service groups the refused batch's rows by the blob they came from, and splits the set of blobs in halves.
- It inserts the rows of each half. A half that is accepted is written. A half refused with a data-class error is
  split again.
- A single blob whose rows are still refused with a data-class error is **refused**:
  - its rows are not written;
  - it is not recorded in the ingest ledger;
  - its failure is recorded in the failure ledger with the reason `rejected_by_server` (`data-sync-failures`). The
    message names the target table and the error code and name, and holds no row content.
- A sub-insert that fails with any error outside the set fails the flush.

A refused blob's rows that the run still holds unwritten, in this table or any other, SHALL be dropped and not
written. Any further rows read from it SHALL be dropped too. A source row, such as a usage-log row, is therefore
not written in this run for a blob whose enrichment rows, such as its payload rows, were refused. Rows of the blob
that earlier batches already wrote stay written, as for any blob that fails part-way. They collapse on the
deduplication key only if the blob is ingested again; a refused blob is parked, so until an operator requeues it
those rows stay as written.

The rows a flush stage rewrote, such as a request-delta rewrite, SHALL be split and inserted as rewritten. They
SHALL NOT be prepared a second time. Before the first sub-insert, though, the stage SHALL be told which blob each row
belongs to, and every request-delta row whose parent is the row of another blob of the same batch SHALL be re-rooted:
stored as a chain root, its whole request in canonical form with an all-zero parent and no ancestors. A row linked
to a row of its own blob keeps that link, since the two are stored or refused together, and its ancestors hint
follows any re-rooting above it. A row linked to a parent that an earlier flush, the path cache or the payload table
supplied keeps that link, since its parent is already stored. So no stored row ever names a refused row as its
parent, whether or not the refused blob is ever ingested again. Re-rooting costs space only, and only on a batch
ClickHouse refused. The flush stage SHALL also learn which rows were not stored, so the request path of a refused row
never becomes a parent candidate for later flushes.

Rows that a refused insert partly committed, and that a later sub-insert or retry writes again, collapse on the
table's deduplication key like any other re-ingest.

#### Scenario: A refused row does not take its batch with it

- **WHEN** a poll cycle flushes a batch holding the rows of 40 blobs, and ClickHouse refuses it with
  `CANNOT_PARSE_DATETIME` because of one row of one blob
- **THEN** the rows of the other 39 blobs are written and those blobs are recorded in the ingest ledger, the one
  blob is parked with the reason `rejected_by_server`, the cycle succeeds, and the watermark advances

#### Scenario: A child is never stored linked to a refused blob's row

- **WHEN** under `sync.request-body-mode=delta` one payload batch holds request A from blob 1 and its follow-up B from
  blob 2, B is linked to A within the flush, and ClickHouse refuses the batch because of a row of blob 1
- **THEN** blob 1 is refused, B is stored as a chain root carrying its whole request in canonical form, and no stored
  row names A's path as its parent

#### Scenario: A refused payload row withholds its blob's usage-log rows

- **WHEN** the payload batch is refused because of one blob's payload row, and that blob's usage-log rows are still
  buffered
- **THEN** none of that blob's buffered rows is written in either table, and the blob is parked with the reason
  `rejected_by_server`

#### Scenario: A non-data failure is not split

- **WHEN** a batch insert fails because the connection to ClickHouse is refused
- **THEN** the batch is not split, and the flush fails as a run-level fault

#### Scenario: A refused row's request path is not cached

- **WHEN** `sync.request-body-mode` is `delta` and a blob's payload rows are refused
- **THEN** the request paths of those rows are not offered as parents to the requests of later flushes

### Requirement: Ingest observability

The service SHALL expose ingest observability through logs and Micrometer metrics, including counts
of files processed, rows inserted, rows skipped (unparseable or oversized lines), rows dropped (records lacking the
deduplication key), run outcome, run duration, and the timestamp of the last successful run. The
service SHALL additionally expose poller metrics: poll cycles executed, blobs discovered and ingested
per cycle, poll failures, and the current watermark lag (how far the watermark trails the current
time). It SHALL expose, for each ingest path (reconciliation run, poller and backfill), the number of blobs
skipped because the ingest ledger records them. The files-processed count and the poller's blobs-discovered
count SHALL count only blobs selected for ingestion, never blobs skipped by the ledger. No HTTP status
endpoint is provided in this phase.

The ingest write path SHALL additionally expose, per target table, the number of batch inserts it
issued and the number that failed, the latter tagged by reason so that a write refused for lack of disk
space is countable separately from other insert failures. One batch insert creates one part per
partition it touches, so the insert count is the service's own measure of the part pressure it imposes
on the store — a number it cannot obtain by querying, because the query surface reaches only
catalog-registered tables and ClickHouse's parts metadata is not among them. These two counts are
attributed to the target table rather than to the ingest path that produced them, unlike the per-path
row counts above: the store's part pressure is a property of the table, and every ingest path writes
through the same write path. The ledger's own inserts SHALL be counted the same way, under the ledger
table's name, so the parts the ledger adds are observable beside those of the target tables.

When `sync.inline-files-drop-truncated` is on or `sync.inline-files-max-size` is set, the service SHALL
additionally expose four counters, each tagged by target table and column:
- the inline files it removed;
- the bytes of file payload it removed;
- the truncated bodies it shortened at the cut, by cutting back before a file or by removing the payload
  of the half file the cut left;
- the bodies, or SSE events, it could not scan because they do not parse.

A truncated body that fails to parse at its cut counts as a scanned body, not as an unscannable one.
These counters are attributed to the table and column rather than to the ingest path, like the
batch-insert counts, because every ingest path writes through the same mapping. With the truncated repair
off and no size limit they SHALL NOT be incremented. The removed-files count covers complete files only, so
with no size limit it SHALL stay at zero; the removed bytes include those of the half files at the cut.

#### Scenario: Removed inline files are counted

- **WHEN** a run with `sync.inline-files-max-size=0` ingests a record whose `request_body` holds two inline
  images totalling 1 MB of payload
- **THEN** the removed-files count for `dial_usage_log_payload` / `request_body` is incremented by 2, and
  its removed-bytes count by the size of the two removed payloads

#### Scenario: An unscannable body is counted and stored unchanged

- **WHEN** a run with `sync.inline-files-max-size=0` ingests a record whose `response_body` is not JSON and
  has no `data:` events
- **THEN** the unscannable-bodies count for that table and column is incremented by 1, and the body is
  stored unchanged

#### Scenario: Metrics reflect a completed run

- **WHEN** a sync run or poll cycle completes
- **THEN** the corresponding metrics (files processed, rows inserted/skipped/dropped, run/poll
  outcome, duration, last-success timestamp, and poller discovery/lag counters) are updated to
  reflect that run

#### Scenario: Ledger skips are counted per path

- **WHEN** a reconciliation run, poll cycle or backfill skips blobs because the ledger records them
- **THEN** that path's skipped-by-ledger count is incremented by the number of such blobs, and neither its
  files-processed nor its blobs-discovered count is

#### Scenario: Ledger inserts are counted under the ledger table

- **WHEN** a path records blobs in the ledger
- **THEN** the per-table batch-insert count for the ledger table is incremented, separately from the target
  tables' counts

#### Scenario: Dropped records are counted

- **WHEN** a run encounters records lacking a deduplication key
- **THEN** the dropped-rows metric is incremented by the number of such records

#### Scenario: Batch inserts are counted per table

- **WHEN** an ingestion run flushes batches to more than one target table
- **THEN** each table's insert count reflects the batch inserts issued for that table, so the
  part-creation rate per table is observable independently of the row counts

#### Scenario: A refused insert is counted by reason

- **WHEN** a batch insert fails because ClickHouse refused it for lack of disk space
- **THEN** the insert-failure metric for that table is incremented with a reason distinguishing disk
  exhaustion from other insert failures

### Requirement: Supported ClickHouse server version

The service SHALL run against ClickHouse **26.3 LTS or newer** and SHALL be verified through
**26.8 LTS**.

The floor is 26.3 because it is the oldest LTS line that meets the service's hard server requirements. The
`JSON` type used by `jwt_claims`/`request_tags` is generally available from 25.3. The response header that
names the tag of an error ClickHouse writes partway through a response (`X-ClickHouse-Exception-Tag`) is sent
from 25.11, and a streamed Flight result or a streamed CSV export (see the query-csv-export capability, "A streamed
CSV export is paced by its client and ends with it") is refused without it, because a failure partway through could not be told
from rows. Both streaming modes are off by default, but the floor is set for them all the same, so that they work on every
supported server before a later release makes Flight's the default (see
the flight-sql-endpoint capability, "A streamed result is paced by its client and ends with it"). The floor
SHALL NOT be raised merely because a newer line has been verified. The upper bound
names the newest version the ClickHouse-backed integration suite is run against; a deployment inside
the range SHALL require no service configuration change, and no migration, to move between versions.

An optional capability MAY require a server newer than the floor without raising it, provided the
capability is off by default and its own spec names the version it needs, so that a deployment on the
floor loses nothing it has not turned on. The AI query functions are the one such capability: they
render onto ClickHouse's native AI functions, which the server ships from **26.8** and not at all on
26.3, so enabling them requires 26.8 while every other surface keeps the 26.3 floor.

The service SHALL NOT inspect or gate on the server version. There is no version check and none is to
be added: a server that lacks a feature the service needs SHALL fail at that feature — a `CREATE TABLE`
that cannot be provisioned aborts startup by the existing migration-failure path — rather than at a
version comparison, which would refuse a working server for a version string.

Where a server default changes inside the supported range, the service SHALL pin the setting when a
shipped guarantee depends on its value, and SHALL otherwise follow the server rather than tracking
ClickHouse defaults. `async_insert` — which the server defaults to `1` from 26.2 — SHALL be pinned to
`0` on every client that inserts rows, because the deduplication version columns
(`dial_usage_log._ingested_at`, and `_updated_at` on a catalog table) are server-evaluated
`DEFAULT now64(3)` values that no client supplies, and the async buffer evaluates a column default once
per flush rather than once per insert. Writes coalesced into one flush would therefore share a single
version stamp, leaving `ReplacingMergeTree` no ordering to collapse by, whereas one insert per request
orders duplicate writes of a key by the millisecond they arrived in. The ordering the pin restores is
that of the version column's own resolution and no finer: writes of the same key inside one millisecond
tie whether or not the buffer is in play, and on a tie the surviving row is unspecified — so
`table-management`'s version contract holds per writer at millisecond granularity, not for arbitrarily
concurrent writers. Pinning has no effect on a server older than 26.2, so ingest semantics SHALL be
identical across the supported range. `INSERT … SELECT` and DDL are not routed through the buffer and
SHALL need no pin.

The documentation SHALL state the rollback constraint: a part written by 25.11 or newer cannot be read
by a server older than 25.10, and a `JSON` column written by 25.12 or newer cannot be read below 25.12,
so an operator who must preserve the ability to roll back SHALL set the server's `compatibility`
profile — naming the version to roll back to — before starting the newer version. These are MergeTree
settings rather than query settings, so the service cannot set them per statement, and nothing can
retrofit a part already written; that is why it is a documented operator obligation and not a runtime
check. The documentation SHALL also state that the profile reverts every server default changed after
the version it names, not only the part format, so that the operator sees what else the choice costs.

The documentation SHALL also state the softer constraint 26.8 adds: from 26.8 the server writes a part's
skip indexes into one packed file (`packed_skip_index_max_bytes`, `0` before 26.8), which an older server
reads past rather than refuses, so after a rollback to 26.3 every index on a part written by 26.8 is
inert until that part is re-merged — a cost in read work, not in data. It SHALL name the two ways to keep
the classic layout while on 26.8 — the `compatibility` profile, or `packed_skip_index_max_bytes = 0` in
the server's `merge_tree` configuration — and SHALL warn against carrying that setting in a table's own
definition, which the older server cannot load. No serialization-format default moved between 26.3 and
26.8, so the 25.10 / 25.12 floors above are the only data-level doors in the supported range.

#### Scenario: Provisioning and querying on the newest verified version

- **WHEN** the service starts against ClickHouse 26.8 LTS with migrations enabled and a server-side
  encryption key configured
- **THEN** Flyway provisions `dial_usage_log` — including the `AES_256_GCM_SIV` body columns and the
  `jwt_claims`/`request_tags` `JSON` columns — and the query, ingest and enrichment paths serve
  requests, with no service configuration that names a server version

#### Scenario: Provisioning and querying on the floor version

- **WHEN** the service starts against ClickHouse 26.3 LTS
- **THEN** provisioning and the query, ingest and enrichment paths return the same results, because the
  supported contract is a range and not a single pinned version; the default integration suite runs against
  the newest verified version only, and the multi-replica suite also runs the floor after a merge

#### Scenario: An optional capability above the floor costs the floor nothing

- **WHEN** the service starts against ClickHouse 26.3 with the AI query functions left disabled
- **THEN** every other surface works as on 26.8, and nothing the service runs on that server refers to
  an AI function; enabling the capability is what requires 26.8

#### Scenario: No version gate refuses a working server

- **WHEN** the service starts against any ClickHouse server in the supported range
- **THEN** the service performs no server-version comparison, and a server missing a required feature
  fails at the DDL or query that needs it rather than at a version check

#### Scenario: A row insert is one server-side insert whatever the server default

- **WHEN** the server defaults `async_insert` to `1` and the service inserts a `JSONEachRow` batch
- **THEN** the batch is not routed through the server's async-insert buffer, so it carries its own
  evaluation of the target's version-column default rather than sharing one with every other batch in
  the same flush window, and a re-ingested batch written a millisecond or more later collapses to the
  newer version

#### Scenario: The rollback constraint is documented for operators

- **WHEN** an operator reads the ClickHouse server requirements before moving a deployment onto 26.x
- **THEN** it states that a part written by 25.11 or newer cannot be read below 25.10 (25.12 for the
  `JSON` columns), that the `compatibility` profile must name the rollback target and be set before the
  upgrade, what else that profile reverts, and that staging through an intermediate LTS does not avoid
  the constraint

#### Scenario: The packed-skip-index rollback cost is documented for operators

- **WHEN** an operator reads the ClickHouse server requirements before moving a deployment from 26.3 to
  26.8
- **THEN** it states that 26.3 reads parts written by 26.8 but ignores their packed skip indexes until the
  parts are re-merged, names the `compatibility` profile and the server-level
  `packed_skip_index_max_bytes = 0` as the two ways to keep the classic layout, and warns that the setting
  must not be written into a table definition that the older server would have to load

### Requirement: Target tables are provisioned by versioned ClickHouse migrations

By default the service SHALL provision the target ClickHouse tables (`dial_usage_log` and
`dial_usage_log_payload`) and the ingest ledger table (`_dial_internal_ingested_blob`) on startup by running Flyway migrations under `classpath:db/migration` over
the ClickHouse JDBC driver, using the writer credential (which must therefore additionally hold
`CREATE TABLE` grants, and `ALTER ADD COLUMN` and `ALTER DROP COLUMN` on `dial_usage_log`, among the `ALTER`
sub-privileges `docs/clickhouse-server.md` lists). Provisioning SHALL be gated by
`clickhouse.migrations.enabled` (default true) and SHALL run before any sync run or startup schema
validation; a migration failure SHALL abort startup.

The migrations SHALL provision **replicated** tables in the session database, which is a `Replicated` database
(see the `clickhouse-replication` spec). Every table a migration creates SHALL use the `Replicated` counterpart
of the engine the migration declares (`MergeTree` → `ReplicatedMergeTree`, `ReplacingMergeTree(v)` →
`ReplicatedReplacingMergeTree(v)`), with no Keeper path or replica arguments, and SHALL set
`replicated_deduplication_window = 0` and `replicated_deduplication_window_for_async_inserts = 0`.

Applied migrations are checksummed, so their files SHALL NOT be edited to achieve this. Instead the service SHALL
act immediately before Flyway applies a pending migration that declares
`CREATE TABLE IF NOT EXISTS <table> … ENGINE = <engine>`. At that point the service SHALL create `<table>` itself
from that statement, with the engine replaced by its `Replicated` counterpart and the two deduplication settings
added to the statement's own settings. The migration's statement then finds the table and does nothing. The
Flyway history table SHALL likewise be created as a `ReplicatedMergeTree` with the same settings before Flyway
first reads it, so every replica sees one migration history. It SHALL be pre-created only into a database that is
empty or already holds it: a database holding other tables but no history table keeps Flyway's own refusal to
migrate a non-empty schema, instead of replaying every migration over tables provisioned some other way.

A migration written after this requirement SHALL declare its `Replicated*MergeTree` engine and the two
deduplication settings itself. The migrations SHALL run once for the database: a replica that joins later
receives every table, and their current definitions, from the `Replicated` database rather than by running
migrations.

When migrations are disabled, the service SHALL issue no DDL and the operator SHALL provision the tables out of
band by applying the replicated form of the same migration DDL, in version order: the `CREATE TABLE`
(`src/main/resources/db/migration/clickhouse/V1__create_dial_usage_log.sql`) followed by every later
migration that alters it or creates a sibling table. An operator who skips a later migration SHALL be
stopped by startup schema validation rather than ingesting against a stale table. The ingest ledger table is
not an ingest target, but startup schema validation SHALL cover it as well, so a deployment that skipped its
migration does not start.

Whether applied by Flyway or by an operator, the `dial_usage_log` definition SHALL declare the `events`
column set: a synthetic `event_id UUID` and an `event_kind` classifier; the direct columns carried from
the source (timestamps, ids, `user_hash`, tokens — including the producer's reported cache-write count
in `cache_creation_tokens` — prices, the producer's reported `operation_duration_ms`, the producer's
reported route in `route_name` and `route_type`, the producer's reported spending-limits check in
`spending_limits_mode`, `budget_cost_object`, `budget_outcome`, `budget_policy`, `budget_assignment` and
`budget_package`, the producer's reported root deployment in `root_deployment`, the id of the upstream the producer chose in `response_upstream_id`, the producer's reported MCP outcome in
`mcp_outcome` and `mcp_error_code`, the producer's reported cost object in `cost_object_id` and `cost_object_source`,
the producer's reported API key in `api_key_id` and `api_key_uid`, the producer's reported router pick in
`selection_router` and `selection_attempt`, the producer's reported cache writes per TTL in
`cache_creation_tokens_by_ttl`, etc.); and the calculated columns (`response_id`,
`reasoning_tokens`, `number_request_messages`, `success`, `mcp_method` and `mcp_tool_call_name` (from the producer's
reported MCP call, else from the request body), `request_body_bytes`, `response_body_bytes`). It SHALL NOT declare the five verbatim-content columns — the three bodies and the two JSON documents. They were created by
`V1`/`V7`, moved to `dial_usage_log_payload` by `V10` and the mapping cutover, and dropped from
`dial_usage_log` by `V11`; the migration set as a whole therefore leaves them on the payload table
only. The two `*_bytes` columns SHALL survive that drop, because they size a payload without holding
one and must remain answerable past the payload table's retention.

On `dial_usage_log_payload`, the JSON columns, and on `dial_usage_log`, `cache_creation_tokens_by_ttl`, use
ClickHouse's `JSON` type, which is generally
available across the supported server range (ClickHouse **26.3 LTS or newer**, verified through
**26.8 LTS**) and SHALL require no experimental enablement setting; the body columns use the
`AES_256_GCM_SIV` codec, which requires a server-side encryption key or `CREATE TABLE` fails. That key
SHALL also be required to provision `dial_usage_log` from scratch, because `V1` creates its body
columns under the same codec before `V11` drops them. For record-level deduplication to function,
`dial_usage_log` SHALL use the `ReplicatedReplacingMergeTree` engine versioned by `_ingested_at`, with a sort key
(`ORDER BY`) ending in the deduplication key columns `trace_id` and `core_span_id`, partitioned by
`toYYYYMMDD(request_time)`. The definition SHALL also pin UTC on its timestamp columns, store monetary
columns as `Decimal`, store `response_status` as `UInt16`, declare the producer-optional columns as
`Nullable` — including every producer-reported token count, the two route columns, the six spending-limit columns,
`root_deployment`, `mcp_outcome`, `mcp_error_code`, `cost_object_id`, `cost_object_source`, `api_key_id`, `api_key_uid`,
`selection_router` and `selection_attempt` — and apply a row-level retention `TTL`. `cache_creation_tokens_by_ttl`
SHALL be a non-nullable `JSON` column, because ClickHouse has no `Nullable(JSON)`; the empty object `{}` is its
absent value.

Each table SHALL leave exactly one column to a table-side `DEFAULT` and populate every other column its
mapping declares: `_ingested_at` on `dial_usage_log`, `_updated_at` on `dial_usage_log_payload`.

#### Scenario: Service provisions the table on startup

- **WHEN** migrations are enabled (the default) and the service starts
- **THEN** Flyway applies the `db/migration` DDL with the writer credential, creating `dial_usage_log`,
  `dial_usage_log_payload` and `_dial_internal_ingested_blob` if they do not exist, before any sync run or schema
  validation
- **AND** each of them is a `Replicated*MergeTree` table with insert deduplication disabled

#### Scenario: JSON columns provision without an experimental flag

- **WHEN** the table is provisioned on a supported server version (ClickHouse 26.3 LTS or newer,
  verified through 26.8 LTS) with no `allow_experimental_json_type` setting configured
- **THEN** the `CREATE TABLE` for the `jwt_claims`/`request_tags` `JSON` columns succeeds, because the
  `JSON` type is generally available on that version

#### Scenario: Migration failure aborts startup

- **WHEN** a startup migration fails (e.g. the writer credential lacks `CREATE TABLE` or a required
  server-side feature is unavailable)
- **THEN** the service fails to start rather than proceeding to run sync against an unprovisioned table

#### Scenario: Migrations disabled — operator provisions out of band

- **WHEN** `clickhouse.migrations.enabled` is false
- **THEN** the service issues no DDL and inserts into the tables the operator provisioned out of band
  from the replicated form of the same migration DDL

#### Scenario: Operator misses a later migration

- **WHEN** `clickhouse.migrations.enabled` is false and the operator provisioned `dial_usage_log` from
  the `CREATE TABLE` alone, omitting the later migration that creates `dial_usage_log_payload`
- **THEN** startup schema validation fails, because the payload mapping cannot be reconciled against a
  table that does not exist, and the service does not start

#### Scenario: Table definition supports record-level dedup

- **WHEN** the tables are provisioned (by Flyway or by an operator) from the migration DDL
- **THEN** `dial_usage_log` is a `ReplicatedReplacingMergeTree` whose sort key ends in `trace_id` and
  `core_span_id`, and `dial_usage_log_payload` is a `ReplicatedReplacingMergeTree` ordered by `event_id`, so
  re-ingested rows for the same span collapse on merge in both

#### Scenario: Every user column is populated

- **WHEN** the tables are provisioned and ingestion runs with the shipped mappings
- **THEN** every column of each table that its mapping declares is populated by that mapping, and the
  only columns left to a value the mapping did not supply are the two table-side defaults
  (`_ingested_at`, `_updated_at`)

#### Scenario: Operator misses the ledger migration

- **WHEN** `clickhouse.migrations.enabled` is false, schema validation is enabled, and the operator
  provisioned every ingest table but not `_dial_internal_ingested_blob`
- **THEN** startup schema validation fails and the service does not start

#### Scenario: A pending CREATE migration provisions a replicated table

- **GIVEN** an empty `Replicated` session database
- **WHEN** the service starts and Flyway reaches a pending migration that declares
  `CREATE TABLE IF NOT EXISTS _dial_internal_ingested_blob … ENGINE = ReplacingMergeTree(ingested_at)`
- **THEN** `_dial_internal_ingested_blob` exists as `ReplicatedReplacingMergeTree(ingested_at)` with insert
  deduplication disabled, and the migration is recorded as applied with its unchanged checksum

#### Scenario: Every replica sees one migration history

- **GIVEN** a `Replicated` database with two replicas, migrated through the first
- **WHEN** the service later starts with `clickhouse.host` pointing at the second replica
- **THEN** Flyway finds every migration already applied and runs none of them again

#### Scenario: A replica that joins later needs no migration run

- **GIVEN** a migrated `Replicated` database with one replica
- **WHEN** a second replica joins the database
- **THEN** it holds every provisioned table, at its current definition, without the service running a migration

#### Scenario: Operator misses the root-deployment migration

- **WHEN** `clickhouse.migrations.enabled` is false, schema validation is enabled, and the operator upgrades
  without applying the migration that adds `root_deployment` to `dial_usage_log`
- **THEN** startup schema validation fails, because the shipped mapping declares a column the table lacks, and the
  service does not start

#### Scenario: Operator misses the MCP outcome migration

- **WHEN** `clickhouse.migrations.enabled` is false, schema validation is enabled, and the operator upgrades
  without applying the migration that adds `mcp_outcome` and `mcp_error_code` to `dial_usage_log`
- **THEN** startup schema validation fails, because the shipped mapping declares columns the table lacks, and the
  service does not start

#### Scenario: Operator misses the cost object migration

- **WHEN** `clickhouse.migrations.enabled` is false, schema validation is enabled, and the operator upgrades
  without applying the migration that adds `cost_object_id` and `cost_object_source` to `dial_usage_log`
- **THEN** startup schema validation fails, because the shipped mapping declares columns the table lacks, and the
  service does not start

#### Scenario: Operator misses the API key, router pick and cache TTL migration

- **WHEN** `clickhouse.migrations.enabled` is false, schema validation is enabled, and the operator upgrades
  without applying the migration that adds `api_key_id`, `api_key_uid`, `selection_router`, `selection_attempt` and
  `cache_creation_tokens_by_ttl` to `dial_usage_log`
- **THEN** startup schema validation fails, because the shipped mapping declares columns the table lacks, and the
  service does not start

#### Scenario: Operator misses the budget package migration

- **WHEN** `clickhouse.migrations.enabled` is false, schema validation is enabled, and the operator upgrades
  without applying the migration that adds `budget_package` to `dial_usage_log`
- **THEN** startup schema validation fails, because the shipped mapping declares a column the table lacks, and the
  service does not start

### Requirement: Retention expiry drops whole daily partitions

Every ingest target's `TTL` expiry SHALL drop whole parts rather than rewrite them
(`ttl_only_drop_parts = 1`), so that deleting expired rows requires no free disk space. A row-level TTL
rewrite writes its output before releasing its input, so it needs headroom equal to the part it
rewrites — on a volume that has filled up, the mechanism meant to reclaim space is the one thing that
cannot run.

Because every such table is partitioned by `toYYYYMMDD(request_time)` and expresses its `TTL` on
`request_time`, a part holds one day's rows and they expire within the same day of each other. Expiry is
therefore quantized to a part rather than exact to the row: a part is dropped once its newest row has
expired, so a row MAY outlive its `TTL` by up to the span its part covers (at most one day). Against a
one-year retention, and against the payload table's ninety days, this is immaterial, and it is the
deliberate trade for expiry that can run on a full volume.

The setting SHALL be applied by a versioned ClickHouse migration — in the `CREATE TABLE` for a table
that declares it from the outset, or by a `MODIFY SETTING` migration for one provisioned before the rule
existed — so that it is provisioned identically whether Flyway applies it or an operator applies the DDL
out of band in version order.

#### Scenario: Provisioned table declares whole-part expiry

- **WHEN** the ingest target tables are provisioned (by Flyway or by an operator applying the migrations
  in version order)
- **THEN** each declaration carries `ttl_only_drop_parts = 1`, so a later `TTL` expiry drops expired
  daily parts instead of rewriting them

#### Scenario: Expiry needs no free space

- **WHEN** a retention `TTL` becomes due for a day's partition while the volume has no headroom for a
  part rewrite
- **THEN** the expired parts are dropped rather than rewritten, so expiry proceeds and returns space
  instead of failing for lack of it

### Requirement: Authentication claims and request headers are captured

The service SHALL populate the `jwt_claims` column from the record's top-level `claims` object and the
`request_tags` column from the record's top-level `headers` object, storing each as a JSON object that
preserves the source subtree verbatim. `request_tags` SHALL capture the headers as emitted by the
producer without any allowlist or denylist filtering in this service; excluding transport/SDK-noise
headers is a producer-side (DIAL Core) responsibility. When the corresponding source object is absent
from the record, the column SHALL store the empty JSON object (the ClickHouse `JSON` column's default),
because these columns are not nullable. A `claims` or `headers` value that is not a JSON object SHALL be a coercion
failure of that column alone: it stores `{}`, and the rest of the record and of its blob is written.

#### Scenario: JWT claims are captured verbatim

- **WHEN** a record carries a top-level `claims` object
- **THEN** the ingested row's `jwt_claims` is a JSON object equal to that `claims` subtree

#### Scenario: Request headers are captured verbatim

- **WHEN** a record carries a top-level `headers` object
- **THEN** the ingested row's `request_tags` is a JSON object equal to that `headers` subtree, with no
  headers dropped or filtered by the service

#### Scenario: Absent claims or headers store an empty object

- **WHEN** a record has no top-level `claims` (or no `headers`) object
- **THEN** the corresponding column stores the empty JSON object `{}`

#### Scenario: Claims or headers that are not an object store an empty object

- **WHEN** a record's top-level `headers` is the array `[]`, or its `claims` is the text `"{\"sub\":\"u\"}"`
- **THEN** the corresponding column stores `{}`, `sync.values.coercion.failures{table=dial_usage_log_payload}` is
  incremented for that column with `kind=object`, the record's other payload columns and its `dial_usage_log` row are
  written, and nothing is recorded in the failure ledger

### Requirement: Configurable column mapping

The service SHALL load each ingest target's column structure from an external mapping file whose path
is configured per target (via `sync.targets[*].mapping-file`; the first target's location is
overridable through the `SYNC_MAPPING_FILE` environment-driven property). The mapping SHALL declare an
ordered list of columns. A **mapped** column entry SHALL specify a ClickHouse column name, a `source`
(a dotted JSON path or the `$sourceFile` synthetic token), and an extraction kind, and MAY specify a
named transform and a default value. A **derived** column entry SHALL instead specify a `derive` name
and an ordered non-empty `sources` list (and MAY specify an `args` map and a default), and MUST NOT
specify a `source`. The service MUST NOT hard-code column names, source paths, or types in code —
derived columns keep their column name and source paths in the mapping, with only the reusable
derivation logic in code (see "Closed named deriver registry"). The `$sourceFile` token SHALL resolve
to the originating blob name; any other `$`-prefixed source token MUST be rejected as a configuration
error at load time. The shipped default mapping SHALL produce the `events` column set.

A mapped column of kind `string` MAY declare an `inline-files` attribute, which marks the column as a
body whose inline files `sync.inline-files-drop-truncated` and `sync.inline-files-max-size` govern (see
"Inline files are removed from payload bodies in drop mode"). The attribute SHALL carry:
- `body`, either `request` or `response`, which selects the location set the column is scanned against;
- `uri`, the dotted source path of the record's request URI, from which the API is inferred.

The service SHALL reject a mapping at load time when any of these holds:
- the attribute sits on a derived column, a `$sourceFile` column or a non-`string` column;
- the attribute sits on a column that also declares a `transform`;
- `body` is missing or is not `request` or `response`;
- `uri` is missing, blank or a `$`-prefixed token.

The attribute changes nothing about how the column's value is resolved, coerced or defaulted: the removal
applies to the resolved value, and the absent/blank fallback applies as for any column. The shipped payload
mapping SHALL declare `inline-files` on `request_body` (`body: request`) and on `response_body` and
`assembled_response` (`body: response`), each with `uri: request.uri`.

#### Scenario: Columns come from the mapping file

- **WHEN** the service starts with a mapping file declaring a set of columns
- **THEN** the inserted rows contain exactly those columns, sourced (or derived) and typed as the
  mapping declares

#### Scenario: Derived column entry is loaded

- **WHEN** a column entry declares a `derive` name with a `sources` list
- **THEN** the service loads it as a derived column populated at ingest by the named deriver

#### Scenario: Source file token is injected

- **WHEN** a column declares `$sourceFile` as its source
- **THEN** that column is populated with the originating blob name for every row

#### Scenario: Unknown synthetic token is rejected

- **WHEN** the mapping declares a `$`-prefixed source other than `$sourceFile`
- **THEN** the service rejects the mapping at load time as a configuration error

#### Scenario: An inline-files body column is loaded

- **WHEN** a mapped `string` column declares `inline-files: { body: request, uri: request.uri }`
- **THEN** the service loads it as a request body column whose inline files the configured inline-files
  settings govern

#### Scenario: A misplaced inline-files attribute is rejected

- **WHEN** a derived column, a non-`string` column, or a column that also declares a `transform` declares
  `inline-files`, or the attribute's `body` is neither `request` nor `response`
- **THEN** the service rejects the mapping at load time as a configuration error

### Requirement: Multiple ingest targets

The service SHALL support a configurable list of ingest **targets**, where each target pairs a
ClickHouse table name with its own column mapping (see "Configurable column mapping") and an optional
match predicate (see "Conditional row emission via a match predicate"). During a run, each parsed
record SHALL be offered to every configured target; a target that emits for the record (its predicate
matches, or it declares none) produces one row from that target's mapping, so a single record MAY
produce rows in more than one target table. Each target SHALL batch and insert into its own table via
the dedicated writer credential, and the fail-fast startup schema validation SHALL be applied to each
target independently. The default configuration SHALL include three targets — `dial_usage_log` and
`dial_usage_log_payload` with no match predicate, and `rate_analytics` with one — and the configuration
SHALL be environment-driven, each target's table name and mapping file independently overridable.

The deduplication-key drop rule (see "Records without a deduplication key are dropped") SHALL apply
per target: a record lacking the key columns a target relies on is dropped for that target and counted,
independently of other targets.

#### Scenario: A record fans out to multiple targets

- **WHEN** a run has two configured targets and a parsed record satisfies both targets' emission rules
- **THEN** the service writes one row into each target's table from that target's mapping

#### Scenario: Default single target preserves existing behavior

- **WHEN** only the `dial_usage_log` target is configured
- **THEN** every parsed record is mapped and written to `dial_usage_log` exactly as before, and no
  other table is written

#### Scenario: The shipped configuration writes the log and its payload

- **WHEN** the default target list is configured and a record is parsed
- **THEN** the service writes a `dial_usage_log` row and a `dial_usage_log_payload` row for it, and a
  `rate_analytics` row as well when the record matches that target's predicate

#### Scenario: Per-target startup validation

- **WHEN** the service starts with multiple targets configured
- **THEN** it validates each target's mapping against its own table schema and fails startup if any
  target's mapping diverges from its table

### Requirement: Conditional row emission via a match predicate

The service SHALL emit a target's row conditionally based on an optional `match` block that the
target's mapping MAY declare: an ordered list of conditions, each naming a dotted source path within
the record, a comparison operator (at least `ends-with`, `starts-with`, `equals`, and `contains`), a value, and an
optional case-insensitivity flag (`ignore-case`, default false) that folds case on both sides of the
comparison. The service SHALL emit a row for that target only when ALL declared conditions hold
(logical AND) for the record. A mapping that declares no `match` block SHALL emit a row for every
record. Unknown operators SHALL be rejected at load time (fail-fast), consistent with the closed
transform and deriver registries.

#### Scenario: Record matches the predicate

- **WHEN** a target mapping declares `match` requiring `request.uri` ends-with `/rate` and
  `request.method` equals `POST`, and a record satisfies both
- **THEN** the target emits a row for that record

#### Scenario: Record fails the predicate

- **WHEN** a record fails any one of a target's `match` conditions
- **THEN** the target emits no row for that record

#### Scenario: Case-insensitive condition matches regardless of case

- **WHEN** a target's `match` condition sets `ignore-case: true` (e.g. `request.method` equals `POST`)
  and a record's value differs only in case (e.g. `post`)
- **THEN** the condition holds and the target emits a row for that record

#### Scenario: No predicate emits for all records

- **WHEN** a target mapping declares no `match` block
- **THEN** the target emits a row for every parsed record

#### Scenario: Unknown operator fails startup

- **WHEN** a mapping's `match` block uses an operator that is not registered
- **THEN** the service fails fast at startup rather than loading the mapping


#### Scenario: A condition on the leading characters of a value

- **WHEN** a target's `match` condition requires `response.status` starts-with `2`, and a record reports status `204`
- **THEN** the condition holds, and it does not hold for a record that reports `404` or no status

### Requirement: Closed named transform registry

The service SHALL support a fixed, named set of transforms referenced by columns in the mapping, and
SHALL NOT support arbitrary user-supplied expressions or code. The registry SHALL include at least
`iso-to-ch-datetime` (convert an ISO-like timestamp to a ClickHouse `DateTime64` literal),
`string-array` (coerce a JSON array to a list of strings), and `lowercase-json-keys` (lower-case the
keys of a JSON object). A column referencing a transform name that
is not in the registry SHALL cause a fatal configuration error at load time.

`lowercase-json-keys` SHALL apply to a column of `object` kind and SHALL lower-case the object's
**top-level member names** only, leaving every value byte-for-byte unchanged and leaving nested
objects untouched. Where two source members differ only in key case, which one survives SHALL be
unspecified — the mapping is for header maps, where a producer sends one spelling per request. The
`dial_usage_log` mapping SHALL apply it to `request_tags`, so that header keys are stored in a single
case going forward.

This transform applies at ingest and therefore to newly ingested rows only. Rows stored before it is
deployed keep their original key case, so `request_tags` carries mixed key case across the cutover.
Readers that must span both sides SHALL use the case-insensitive extraction function rather than
assume a single spelling (see [structured-query](../structured-query/spec.md),
`json_extract_string_ci`). Reconciling the stored history is explicitly out of scope: no re-ingest and
no in-place rewrite is implied by this transform.

#### Scenario: Known transform is applied

- **WHEN** a column declares the `iso-to-ch-datetime` transform and its source value is an ISO-like
  timestamp
- **THEN** the inserted value is the timestamp rendered as a ClickHouse `DateTime64` literal

#### Scenario: Unknown transform is rejected

- **WHEN** a column references a transform name that is not in the registry
- **THEN** the service fails to load the mapping with a configuration error

#### Scenario: Header keys are lower-cased at ingest

- **WHEN** a record's headers object carries `X-Claude-Code-Session-Id` and the `request_tags` column
  declares the `lowercase-json-keys` transform
- **THEN** the stored document carries the member under `x-claude-code-session-id`, and its value is
  unchanged

#### Scenario: Only keys are lower-cased, never values

- **WHEN** the same transform is applied to a document whose values carry upper-case characters — a
  mixed-case user agent, an e-mail address
- **THEN** every value is stored byte-for-byte as received

#### Scenario: History is unaffected

- **WHEN** the transform is deployed
- **THEN** rows ingested before the deploy keep their original key case, and no re-ingest or in-place
  rewrite is triggered

### Requirement: Closed named deriver registry

The service SHALL support a fixed, named set of **derivers** — derivation functions that compute a
column value from one or more source nodes of the parsed record — referenced by columns in the
mapping, and SHALL NOT support arbitrary user-supplied expressions or code. A derived column entry
SHALL declare a `derive` name, an ordered non-empty `sources` list of dotted JSON paths, and MAY
declare an `args` map of static parameters; it MUST NOT also declare a `source`. The registry SHALL
include derivers sufficient to populate the calculated `events` columns: a deterministic UUID hash
over its concatenated sources (for `event_id`); a request-URI classifier (for `event_kind`); JSON
sub-document field extractors that re-parse a source value that is itself a JSON string (or read it
directly when already an object) and read a dotted `args.path` as a string or as an unsigned integer
(for `response_id`, `reasoning_tokens`, `rate_analytics.rate_raw`);
an **MCP call reader** that reads a member of the producer's reported `mcp` object and, only for a record without
one, derives it from the request body (for `mcp_method` and `mcp_tool_call_name`);
a JSON array length (for `number_request_messages`); a byte length of a source string (for
`request_body_bytes`, `response_body_bytes`); an HTTP-success predicate over `response.status`
(for `success`); and a **rate normalizer** that reads a JSON `rate` value at `args.path` and
normalizes it to a signed integer (for `rate_analytics.rate`) — a numeric value passes through as its
integer value, boolean `true` maps to `1` and `false` maps to `0`, and an absent or blank value yields
null (subject to the column's nullability fallback). A column referencing a deriver name that is not
in the registry, a derived column missing its `sources` list, a JSON-extraction column without
`args.path`, or an MCP call reader column whose `sources` are not exactly `mcp` then the request body,
SHALL cause a fatal configuration error at load time.

The **string extractor** reads whatever scalar the path resolves to, not only a JSON string: a boolean
member SHALL yield the text `true` or `false`, a numeric member SHALL yield its literal text, and a
string member SHALL yield its unquoted content. A member that is an object or an array SHALL yield no
value, so the column takes its absent/blank fallback rather than a serialized document. This is a
statement of shipped behavior, made explicit because a column may depend on it to preserve the
submitted form of a polymorphic field (`rate_analytics.rate_raw`) rather than merely to read text.

A JSON-extraction deriver reads only sources that parse as a JSON document; a source that does not
(such as an SSE transcript) SHALL be skipped as if absent. A value the producer also reports outside
the response payload SHALL therefore be mapped from that report rather than derived from the payload,
so that its column does not depend on the response being a parseable document.

#### Scenario: Derived column is computed by its named deriver

- **WHEN** a column declares a `derive` name with a `sources` list (and optional `args`)
- **THEN** the inserted value is computed by the named deriver from the resolved source nodes, then
  subjected to the same absent/blank fallback (default, else null if nullable, else the kind's zero
  value) as a mapped column

#### Scenario: event_id is deterministic across re-ingests

- **WHEN** two records share the same `trace_id` and `core_span_id`
- **THEN** the configured `event_id` deriver produces the identical UUID for both, so it is a stable
  proxy for the natural `(trace_id, core_span_id)` deduplication key

#### Scenario: Embedded-JSON extraction reads a nested field

- **WHEN** a JSON-extraction deriver is configured with ordered `sources` and an `args.path`, and the
  first source whose value is present parses as a JSON document
- **THEN** the deriver returns that document's value at `args.path`, falling through to the next source
  when an earlier source is absent or lacks the path

#### Scenario: Unparseable source is skipped

- **WHEN** every source of a JSON-extraction deriver holds text that is not a JSON document (such as an
  SSE event stream)
- **THEN** the deriver yields no value and the column takes its absent/blank fallback, rather than the
  ingest failing

#### Scenario: rate normalizer maps booleans and numbers

- **WHEN** the rate-normalizer deriver reads a `rate` value at its `args.path` that is `true`, `false`,
  or a number
- **THEN** it yields `1`, `0`, or the number's integer value respectively, and null when the value is
  absent or blank

#### Scenario: String extractor preserves a non-string scalar's submitted form

- **WHEN** the string-extractor deriver reads a value at its `args.path` that is `true`, `false`, or a
  number
- **THEN** it yields the text `true`, `false`, or the number's literal text respectively, so that a
  boolean submission stays distinguishable from the numeric value the rate normalizer maps it to

#### Scenario: String extractor yields no value for a non-scalar

- **WHEN** the string-extractor deriver reads a value at its `args.path` that is an object or an array
- **THEN** it yields no value and the column takes its absent/blank fallback, rather than serializing
  the document or failing the ingest

#### Scenario: Unknown or malformed deriver entry is rejected

- **WHEN** a column references a deriver name that is not in the registry, or declares `derive` without
  a non-empty `sources` list, or declares both `source` and `derive`
- **THEN** the service fails to load the mapping with a configuration error

#### Scenario: The MCP call reader prefers the reported object

- **WHEN** a column declares the MCP call reader with sources `mcp` and `request.body`, and the record has an `mcp`
  object
- **THEN** the value is read from that object alone, and the request body is not read even when the object lacks
  the member

#### Scenario: Unknown MCP call field is rejected

- **WHEN** a column declares the MCP call reader with an `args.field` other than `method` or `tool`, or with none
- **THEN** the service fails to load the mapping with a configuration error

#### Scenario: MCP call reader with other sources is rejected

- **WHEN** a column declares the MCP call reader with `sources` other than exactly `[mcp, request.body]`, such as
  `[request.body]` alone or the two in the other order
- **THEN** the service fails to load the mapping with a configuration error, rather than storing an empty value on
  every row

#### Scenario: JSON-extraction column without a path is rejected

- **WHEN** a column declares a JSON-extraction deriver (`json-extract-string`, `json-extract-uint`,
  `json-extract-rate` or `json-array-length`) without `args.path`
- **THEN** the service fails to load the mapping with a configuration error, rather than failing every record

### Requirement: The event kind is classified from the request URI

The default `dial_usage_log` mapping SHALL derive `event_kind` from the record's request URI alone, with the
`classify-event-kind` deriver. The deriver SHALL apply the rules below in order, and the first rule that matches
SHALL decide the kind. A URI that matches no rule, and an absent or blank URI, SHALL yield the empty string.

**Substring rules.** These are tested against the whole URI in lower case, so they also see its query string:

| # | The URI contains | `event_kind` |
|---|---|---|
| 1 | `/chat/completions` | `llm_call` |
| 2 | `/embeddings` | `embedding` |
| 3 | `/mcp` | `mcp` |
| 4 | `/route/` | `route` |

That they see the query string is a known quirk, kept so that no stored kind changes:
`/openai/v1/responses?callback=/mcp/x` is `mcp`, not `llm_call`.

**Path rules.** These SHALL be tried only when no substring rule matched. Each one SHALL match the whole path of the
URI, which is the URI with everything from the first `?` removed. They are the paths on which DIAL Core serves each
API. One or more leading `/` SHALL be accepted, and matching SHALL be case-sensitive on the raw path, so
percent-encoding is kept. `{id}` is one or more characters and MAY contain `/`.

| # | The path is | `event_kind` |
|---|---|---|
| 5 | `/anthropic/v1/messages/count_tokens` | `count_tokens` |
| 6 | `/anthropic/v1/messages` | `llm_call` |
| 7 | `/openai/v1/responses`, `/openai/responses` | `llm_call` |
| 8 | `/v1/{id}/rate` | `rate` |

A `count_tokens` call counts tokens but generates nothing and is not priced, so it SHALL NOT be classified as
`llm_call`. The deriver SHALL NOT infer a kind from the request method, the response, the token counts or the route
columns, and SHALL NOT guess a kind from a path's last segments beyond the rules above. A global route with an
operator-chosen path, such as `/claude_code_router/v1/messages`, therefore yields the empty string. The other
Responses endpoints, `/openai/v1/responses/{id}` and `/openai/v1/responses/{id}/cancel`, also yield the empty
string, and so do legacy text completions, `/openai/deployments/{id}/completions`. That deprecated API is outside
these rules, which add the native APIs only; labelling it is a change of its own.

A record whose URI a substring rule matches SHALL keep the kind that rule yields, even when a path rule would also
match it. For example, `/v1/deployments/app/route/x/rate` stays `route`. The path rules therefore change no row
whose `event_kind` was not blank before them.

**History.** The classification applies to a record when it is ingested. Rows ingested earlier keep the kind they
were stored with. The service SHALL NOT rewrite them in place, in a migration or at query time. To reclassify a
range, an operator runs a `data-sync` backfill over it with `includeIngested: true`. The re-ingested rows collapse
onto the stored ones on the table's deduplication key, and the latest copy is kept. Days whose source blobs no longer
exist keep their stored kinds.

The `rate_analytics` emit predicate SHALL NOT read `event_kind`, so these rules do not change which records produce
a rating row. `rate` is therefore not a rating count: the kind follows the path alone, so a `GET` or a failed `POST`
to a rating path is `rate` with no rating row, and a rating whose path contains `/mcp`, such as
`/v1/applications/public/mcp-app__1.0.0/rate`, is `mcp` and does produce one.

#### Scenario: A chat completion is an LLM call

- **WHEN** a record's request URI is `/openai/deployments/gpt-x/chat/completions?api-version=2024-10-21`
- **THEN** the ingested row's `event_kind` is `llm_call`

#### Scenario: An Anthropic Messages call is an LLM call

- **WHEN** a record's request URI is `/anthropic/v1/messages`, or `/anthropic/v1/messages?beta=true`
- **THEN** the ingested row's `event_kind` is `llm_call`

#### Scenario: An OpenAI Responses call is an LLM call

- **WHEN** a record's request URI is `/openai/v1/responses`, `/openai/v1/responses?api-version=2025-01-01-preview`
  or `/openai/responses`
- **THEN** the ingested row's `event_kind` is `llm_call`

#### Scenario: A token-counting call is not an LLM call

- **WHEN** a record's request URI is `/anthropic/v1/messages/count_tokens`, or
  `/anthropic/v1/messages/count_tokens?beta=true`
- **THEN** the ingested row's `event_kind` is `count_tokens`

#### Scenario: A rating call has its own kind

- **WHEN** a record's request URI is `/v1/applications/public/app-a__1.0.0/rate` or `/v1/deployments/model-a/rate`
- **THEN** the ingested row's `event_kind` is `rate`

#### Scenario: An embedding call

- **WHEN** a record's request URI is `/openai/deployments/embed-a/embeddings`
- **THEN** the ingested row's `event_kind` is `embedding`

#### Scenario: An MCP call

- **WHEN** a record's request URI is `/v1/deployments/server-a/mcp` or `/v1/toolset/toolsets/public/set-a__1.0.0/mcp`
- **THEN** the ingested row's `event_kind` is `mcp`

#### Scenario: An application route

- **WHEN** a record's request URI is `/v1/deployments/app-a/route/search`
- **THEN** the ingested row's `event_kind` is `route`

#### Scenario: A substring rule wins over a path rule

- **WHEN** a record's request URI is `/v1/deployments/app-a/route/x/rate`
- **THEN** the ingested row's `event_kind` is `route`, not `rate`

#### Scenario: A substring rule matches anywhere in the URI

- **WHEN** a record's request URI is `/v1/deployments/app-a/route/x/chat/completions`, or
  `/v1/applications/public/mcp-app__1.0.0/rate`
- **THEN** the ingested row's `event_kind` is `llm_call` for the first and `mcp` for the second, because the
  substring rules run first and do not match whole path segments

#### Scenario: A global route is not classified by its path's look

- **WHEN** a record's request URI is `/claude_code_router/v1/messages?beta=true` or
  `/claude_code_router/v1/messages/count_tokens`
- **THEN** the ingested row's `event_kind` is the empty string

#### Scenario: A path rule matches the whole path only

- **WHEN** a record's request URI is `/openai/v1/responses/resp_1`, `/openai/v1/responses/resp_1/cancel`,
  `/anthropic/v1/messages/extra` or `/ANTHROPIC/v1/messages`
- **THEN** the ingested row's `event_kind` is the empty string

#### Scenario: A path rule accepts repeated leading slashes and keeps percent-encoding

- **WHEN** a record's request URI is `//anthropic/v1/messages`, or `/v1/applications/public/app%20a__1.0.0/rate`
- **THEN** the ingested row's `event_kind` is `llm_call` for the first and `rate` for the second

#### Scenario: A substring rule sees the query string

- **WHEN** a record's request URI is `/openai/v1/responses?callback=/mcp/x`
- **THEN** the ingested row's `event_kind` is `mcp`, not `llm_call`

#### Scenario: A legacy text completion is not classified

- **WHEN** a record's request URI is `/openai/deployments/gpt-x/completions`
- **THEN** the ingested row's `event_kind` is the empty string

#### Scenario: An unrecognized or absent URI

- **WHEN** a record's request URI is `/v1/health`, is blank, or is absent
- **THEN** the ingested row's `event_kind` is the empty string

#### Scenario: Stored rows keep their kind until re-ingested

- **WHEN** rows of Anthropic Messages calls were ingested with an empty `event_kind` before the path rules existed
- **THEN** they read the empty string until their blobs are re-ingested, and after a backfill of their days with
  `includeIngested: true` they read `llm_call`

#### Scenario: A rating row does not depend on the kind

- **WHEN** a successful `POST` to `/v1/applications/public/app-a__1.0.0/rate` is ingested
- **THEN** it produces a `rate_analytics` row exactly as before, and its `dial_usage_log` row's `event_kind` is
  `rate`

### Requirement: Object extraction kind for JSON columns

The mapping engine SHALL provide an **object** extraction kind that resolves a source JSON object node
and carries it through unchanged as the column value, so it serializes into a ClickHouse `JSON` column.
For a column of this kind whose source is absent or blank, the service SHALL apply the standard
absent/blank fallback: the configured default if present; otherwise `null` if the column is declared
`nullable`; otherwise the kind's zero value, which for the object kind SHALL be the empty JSON object.

#### Scenario: Object source is carried through to a JSON column

- **WHEN** a column declares the object kind over a source path that resolves to a JSON object
- **THEN** the inserted value is that object, serialized as JSON into the target `JSON` column

#### Scenario: Object kind reconciles with a JSON table column

- **WHEN** a column declared with the object kind is validated against a table column of ClickHouse
  type `JSON`
- **THEN** startup schema validation treats the types as compatible

### Requirement: Fail-fast startup validation against the table schema

On startup, before any sync run can execute, the service SHALL introspect the target table's actual
columns and types (via `DESCRIBE TABLE`) and reconcile them with the configured mapping. Every
configured column MUST exist in the table, and each configured extraction kind MUST be compatible with
the table column's declared type, normalizing `Nullable(...)`, `LowCardinality(...)`, `Decimal`,
unsigned-integer, `UUID`, `Bool`, `JSON`, and timezone-qualified `DateTime` spellings before comparison.
A column declared `nullable` in the mapping MUST be backed by a `Nullable(...)` table column, and a
column not declared nullable MUST NOT be. If reconciliation fails, the service SHALL refuse to start
and SHALL report the offending column(s). Schema validation itself SHALL issue no DDL — it only
introspects via `DESCRIBE TABLE`; table provisioning, when enabled, has already run in the earlier
Flyway migration step. Table columns that the mapping does not populate — a column with a table-side
default (e.g. `_ingested_at`), or any column an operator's overridden mapping chooses to omit — MAY be
absent from the mapping.

With validation off (`sync.validate-schema=false`), nothing reconciles the mapping with the table, and the ingest
insert leaves a row key the table has no column for to the writer's `input_format_skip_unknown_fields`. Under the
server default the key is dropped: the rows of a configured column the table lacks are written without its value,
and their blobs are recorded as ingested until the missing migration is applied and they are re-ingested. This is a
known exception to the rule that a disabled check fails the dependent operation and never writes incomplete data. It
is stated so that an operator applies every migration before starting with validation off, not as behaviour to
rely on.

#### Scenario: Matching mapping starts cleanly

- **WHEN** every configured column exists in the target table with a compatible type and matching
  nullability
- **THEN** the service starts and the scheduled sync job is allowed to run

#### Scenario: Mismatched mapping prevents startup

- **WHEN** a configured column is missing from the target table, its kind is incompatible with the
  table column's type, or its declared nullability disagrees with the table column
- **THEN** the service fails to start and reports the offending column(s)

#### Scenario: Unmapped table-default column is permitted

- **WHEN** the table declares a column populated by a table-side default (`_ingested_at`) and the
  mapping does not declare it
- **THEN** reconciliation succeeds, because the mapping need not populate every table column

### Requirement: Primary-key deduplication

The service SHALL rely on the target table's `ReplacingMergeTree` engine to deduplicate records by
their primary key, the combination of `trace_id` and `core_span_id` (one proxy request maps to one
span and one log record). The engine is the correctness guarantee: the service SHALL NOT assume that a
blob is ingested only once, and SHALL NOT delete or update rows to remove duplicates. To avoid writing
duplicates in the first place, every ingest path SHALL skip a blob the ingest ledger records — except an
operator backfill that asks to include already-ingested blobs; no path SHALL pre-check individual rows or
query the target tables for existing files. A blob without a matching ledger entry — and every blob such a
backfill ingests — is re-parsed and re-inserted, and the engine collapses duplicate spans on merge,
retaining the copy with the greatest `_ingested_at`. Each ingested row SHALL continue to record the
originating blob name in `_source_file` as provenance. Because engine deduplication is eventual,
documentation SHALL state that reads requiring exact, duplicate-free results use `FINAL` or
`GROUP BY`/`argMax`.

#### Scenario: Re-ingested span collapses to one row

- **WHEN** the same usage record (identical `trace_id` and `core_span_id`) is ingested more than once
- **THEN** after merge the table retains a single row for that span, keeping the latest-ingested copy

#### Scenario: A blob recorded in the ledger is not re-inserted

- **WHEN** a reconciliation run, a poll cycle or a default backfill meets a blob the ledger records
- **THEN** the service neither parses nor inserts it, without querying any target table

#### Scenario: No file or row is skipped as already-ingested

- **WHEN** a sync run processes a blob whose records were ingested earlier but which the ledger does not
  record
- **THEN** the service re-parses and re-inserts the records without an existence pre-check of rows or
  files, and the engine collapses the duplicates

#### Scenario: Provenance is still recorded

- **WHEN** a record is ingested
- **THEN** its row records the originating blob name in `_source_file`, even though that column is not
  the deduplication key

### Requirement: Records without a deduplication key are dropped

The service SHALL exclude from ingestion any record whose `trace_id` or `core_span_id` is absent or
blank, because such records would otherwise collapse together under the deduplication key and lose
data. Each excluded record SHALL be logged and counted in a dropped-rows metric, and its exclusion
MUST NOT abort ingestion of the remaining records or files. A blob with any excluded record SHALL also be recorded
in the failure ledger as a `records` subject with the reason `skipped_records`. Its message counts such records under
`missing_dedup_key`, once per record and not once per target, and names their first line numbers
(`data-sync-failures`).

#### Scenario: Record missing the dedup key is dropped

- **WHEN** a record has an absent or blank `trace_id` or `core_span_id`
- **THEN** the service does not insert that record, logs it, increments the dropped-rows metric, and
  continues processing the remaining records and files

#### Scenario: A blob with a dropped record is recorded in the failure ledger

- **WHEN** the record on line 12 of a blob has a blank `core_span_id` and two targets match it
- **THEN** the failure ledger holds a `records` failure for the blob whose message names one `missing_dedup_key` at
  line 12

### Requirement: Body columns are captured only by the payload table's mapping

The three unbounded body columns — `request_body`, `response_body`, `assembled_response` — SHALL be
persisted to their own ClickHouse table, `dial_usage_log_payload`, and SHALL NOT be persisted to
`dial_usage_log`. This is enforced at both levels: no mapping targeting `dial_usage_log` captures a
value for any of them, and `V11` has dropped the columns from that table, so there is nothing there to
write to. The bodies are stored as the producer sent them, except that `sync.inline-files-max-size`
removes the payloads of their inline files longer than it and `sync.inline-files-drop-truncated` cuts a body
truncated inside a file back to before it (see "Inline files are removed from payload bodies in drop mode"), and that under
`sync.request-body-mode=delta` a chat request body is stored as its new history and a parent link instead
(see "A chat request body is stored as its new history and a parent link").

The table SHALL be provisioned by a versioned ClickHouse migration (never by the `/v1/tables` API) and
SHALL declare:

- the grain column `event_id UUID`, which is also its sole `ORDER BY` column and therefore its unique
  key;
- `request_time`, which drives both `PARTITION BY toYYYYMMDD(request_time)` and the retention `TTL`;
- `trace_id` and `core_span_id`, so the deduplication-key drop rule is decidable on a payload row;
- the three body columns as `Nullable(String)` under the `AES_256_GCM_SIV` codec (which requires a
  server-side encryption key, or `CREATE TABLE` fails);
- the claim and header documents `jwt_claims` and `request_tags` as `JSON`, carried across verbatim
  from `dial_usage_log` — same type, no codec. They are necessarily NON-nullable, because ClickHouse
  has no `Nullable(JSON)`;
- the request-delta columns, added by a later migration with defaults so rows written before it read
  them as empty: `request_cache_control` as `Nullable(String)` under the same `AES_256_GCM_SIV` codec as the
  bodies; the identity columns `project_id` (`LowCardinality(String)`) and `user_hash` (`String`), written by the
  mapping on every row with the values the record's `dial_usage_log` row carries, because they are the chain scope (see
  "A parent never crosses a UTC day or a user scope"); the chain columns `request_hash` and
  `request_parent_hash` (128-bit hashes, all-zero when absent), `request_ancestor_hashes` (an array of path hashes, empty when absent); and a
  skip index on `request_hash` (a low false-positive bloom filter), so a parent lookup asking about a few paths
  within one daily partition can skip granules instead of reading the partition's `request_hash` whole;
- the `ReplacingMergeTree` engine versioned by a table-side `_updated_at` default, so a re-ingested
  record replaces its predecessor for the same `event_id` in the same daily partition.

`_updated_at` SHALL be the only column of this table left to its ClickHouse default on every row. The
request-delta columns other than the identity columns are filled by ingest's request-body stage, not by the mapping;
under `sync.request-body-mode=whole` none is set, under `whole-with-path` only a chat request's `request_hash`, and
for a body that is not a chat request every one keeps its default.

One parsed record SHALL produce a `dial_usage_log` row **and** a `dial_usage_log_payload` row, from two
mappings evaluated over the same record under the same match-all predicate, carrying the same
`event_id`. Because both targets apply the same deduplication-key drop rule to the same record, the two
rows SHALL be either both emitted or both dropped — so an ingested `dial_usage_log` row SHALL never
lack its payload row for a reason internal to ingest.

**The payload row SHALL become visible no later than its `dial_usage_log` row.** The two targets batch
independently, so the run sink SHALL flush in dependency order: when the `dial_usage_log` sink reaches
its threshold, or at end of run, the sinks holding its enrichments (the payload sink) SHALL be written
first and the source sink after; the payload sink reaching its own threshold MAY flush alone. A failed
payload flush SHALL propagate before the source rows of the same batch are written, so a run faults
with both tables equally behind rather than with usage-log rows whose payloads never arrive. Which
targets enrich which SHALL be read from the catalog (`table_definition.type = ENRICHMENT` and
`source_table`), once per run. The reason is the read side: every consumer of the grain join — a
query, an enrichment scan, an aggregate refresh — treats an unmatched payload as absent and final, and
a scan that read a source row while its payload row was still buffered would derive a value from a
`NULL` body and never revisit the row. The freshness classification for such an enrichment is
`ingest_written` (see the pipeline-registry capability), not `no_pipeline`.

`jwt_claims` and `request_tags` SHALL move with the bodies. They are small, so storage is not the
argument; they can carry bearer tokens, cookies and forwarded client IPs, so disclosure is. Because
they are non-nullable, an unmatched grain join renders them as the empty document rather than as
`NULL` — which the `enrichment-runtime` capability's nullability rule permits for `object` columns
specifically, since no accessor can distinguish `{}` from a present document lacking the key.

#### Scenario: One record produces a row in both tables

- **WHEN** a run ingests a record carrying `request.body`, `response.body`, `assembled_response`,
  `claims` and `headers`
- **THEN** `dial_usage_log` receives a row with the analytic columns, and `dial_usage_log_payload`
  receives a row keyed on the same `event_id` carrying all five verbatim values (under
  `sync.request-body-mode=whole`). With
  `sync.inline-files-max-size` set the three bodies lack the payloads of their inline files longer than it,
  and with `sync.inline-files-drop-truncated` on a body DIAL Core cut inside a file is cut back before it;
  they are otherwise verbatim.

#### Scenario: The payload row keys on the parent's event id

- **WHEN** a payload row is written for a record
- **THEN** its `event_id` is the same deterministic hash of (`trace_id`, `core_span_id`) that the
  record's `dial_usage_log` row carries, so the two rows join one-to-one

#### Scenario: A re-ingested record replaces its payload row

- **WHEN** the same record is ingested more than once
- **THEN** a deduplicated read of `dial_usage_log_payload` returns a single row for that `event_id`,
  the latest-written copy

#### Scenario: The payload batch is written before the usage-log batch

- **WHEN** the `dial_usage_log` sink reaches its batch threshold while payload rows for the same records
  are buffered, or the run ends with rows buffered in both sinks
- **THEN** the payload sink is flushed first and the `dial_usage_log` sink after, so no usage-log row is
  visible before its payload row

#### Scenario: A failed payload flush withholds the usage-log rows of the same batch

- **WHEN** writing the payload batch fails
- **THEN** the run faults before the `dial_usage_log` batch is written, and neither table receives the
  batch's rows until a later run re-ingests them

#### Scenario: The payload sink filling on its own flushes alone

- **WHEN** the payload sink reaches its threshold before the `dial_usage_log` sink does
- **THEN** only the payload batch is written; the usage-log sink keeps batching to its own threshold

#### Scenario: A record without a dedup key is dropped from both tables

- **WHEN** a record's `trace_id` or `core_span_id` is absent or blank
- **THEN** neither a `dial_usage_log` row nor a `dial_usage_log_payload` row is inserted for it, and the
  drop is logged and counted for each target independently

#### Scenario: The body columns are unpopulated on dial_usage_log

- **WHEN** the shipped mapping ingests a record
- **THEN** the inserted `dial_usage_log` row carries no value for `request_body`, `response_body`,
  `assembled_response`, `jwt_claims` or `request_tags`, because the mapping for that table does not
  capture them and the physical table no longer declares them

#### Scenario: The claim and header documents move with the bodies

- **WHEN** a record carrying `claims` and `headers` is ingested
- **THEN** the `dial_usage_log_payload` row carries `jwt_claims` and `request_tags`, and the
  `dial_usage_log` row carries neither

### Requirement: The verbatim-content columns are dropped from dial_usage_log

A versioned ClickHouse migration (`V11__drop_dial_usage_log_payload_columns.sql`) SHALL drop
`jwt_claims`, `request_tags`, `request_body`, `response_body` and `assembled_response` from
`dial_usage_log`, so that the five verbatim-content columns exist on `dial_usage_log_payload` alone.
Every clause SHALL use `IF EXISTS`, so re-running the migration, or applying it to an environment that
already performed the equivalent DDL out of band, SHALL be a no-op rather than an error.

**No backfill SHALL precede the drop.** The body, claim and header content of rows ingested before the
mapping cutover is deleted with the columns and SHALL NOT be recoverable from the database. This is a
deliberate acceptance, not an oversight: since the catalog re-pointed those five column names at
`dial_usage_log_payload`, that content has resolved on no query surface the service exposes, so the
drop removes storage the service could not read. An operator who requires the history SHALL copy it out
of ClickHouse before deploying; the service SHALL NOT offer a migration that preserves it.

`request_body_bytes` and `response_body_bytes` SHALL NOT be dropped. They are four bytes each, they are
the only way to size a payload before fetching it, and they must outlive the payload they describe so
that questions about historical body sizes remain answerable past the payload table's retention.

The drop SHALL disturb nothing else about the table: none of the five columns appears in
`dial_usage_log`'s sort key, carries a `DEFAULT` expression, or backs a skip index, so deduplication
and every indexed scan SHALL behave identically after the migration.

Because the shipped mapping stopped capturing these columns before this migration existed, a rolling
deploy across it SHALL be safe in both directions for any build at or after the mapping cutover: a
replica that has not yet been replaced writes neither the dropped columns nor anything that depends on
them. Rolling back to a build from before the cutover SHALL require restoring the column shape with
`ALTER TABLE ... ADD COLUMN` first, and SHALL restore them empty.

#### Scenario: The columns are absent from dial_usage_log after provisioning

- **WHEN** the ClickHouse migrations have been applied, by Flyway at startup or by an operator out of
  band
- **THEN** `dial_usage_log`'s physical schema declares none of `jwt_claims`, `request_tags`,
  `request_body`, `response_body` or `assembled_response`, while `dial_usage_log_payload` declares all
  five

#### Scenario: The body size columns survive the drop

- **WHEN** the drop migration has been applied
- **THEN** `dial_usage_log` still declares `request_body_bytes` and `response_body_bytes`, and rows
  written before the drop retain their values for both

#### Scenario: Re-applying the drop is a no-op

- **WHEN** the migration is applied to a `dial_usage_log` that no longer has the five columns
- **THEN** it succeeds without error and changes nothing, because every clause is guarded by
  `IF EXISTS`

#### Scenario: Pre-split content is not preserved

- **WHEN** `dial_usage_log` holds rows ingested before the mapping cutover, still carrying body, claim
  and header content
- **THEN** applying the drop deletes that content permanently, and no migration in the shipped set
  copies it to `dial_usage_log_payload` first

### Requirement: The ingest tables' retention follows only explicitly set properties

`dial_usage_log_payload` SHALL be provisioned with `TTL toDateTime(request_time) + INTERVAL 90 DAY` together
with `ttl_only_drop_parts = 1`, and `dial_usage_log` with `TTL toDateTime(request_time) + INTERVAL 1 YEAR`
together with `ttl_only_drop_parts = 1`. Each provisioned retention SHALL be declared by the table's own
migrations so that Flyway and an out-of-band operator provision it identically.

Each retention SHALL be changeable through an environment property, both unset by default:

- `SYNC_USAGE_LOG_TTL_DAYS` (`sync.usage-log.ttl-days`) for `dial_usage_log`;
- `SYNC_PAYLOAD_TTL_DAYS` (`sync.payload.ttl-days`) for `dial_usage_log_payload`.

For either property:

- unset SHALL mean the service leaves the table's live `TTL` as it is, whatever it is — provisioned, set by
  an earlier start, or changed by hand. Removing a property SHALL keep the `TTL` it last applied, and SHALL
  NOT restore the provisioned retention;
- a value of `1` or more SHALL mean `TTL toDateTime(request_time) + INTERVAL <value> DAY`;
- `-1` SHALL mean the table carries no `TTL`, so its rows are kept until removed by other means;
- `0`, any value below `-1`, and any value that is not a whole number SHALL fail startup, naming the
  property, before the service accepts requests.

At startup, after the ClickHouse migrations have run and before the service accepts requests, the service
SHALL compare the live `TTL` of each table whose property is set with that value and, when they differ,
alter the table so its `TTL` equals it — `MODIFY TTL` for a number of days, `REMOVE TTL` for `-1`. A live
`TTL` in any other shape (another column, another unit or interval, several rules) SHALL count as differing
and be replaced; in particular `INTERVAL 365 DAY` and `INTERVAL 1 YEAR` are different retentions. A
matching `TTL` SHALL be left untouched and no `ALTER` issued. Each alteration SHALL be logged at `WARN`,
stating the table, the previous retention and the new one. For a table whose property is unset, the service
SHALL log its live `TTL` at `INFO` and issue no statement.

The alteration SHALL NOT rewrite the table's existing parts and SHALL need no free-disk headroom beyond the
table's metadata. A shortened retention SHALL apply to rows already stored: a day partition whose newest row
is past the new limit SHALL be dropped whole, exactly as an expiry under the old retention would have been.
`ttl_only_drop_parts = 1` SHALL be unaffected by the alteration.

The payload retention SHALL NOT exceed the usage-log retention, because a payload row is reached only
through its `dial_usage_log` row and one that outlives it is kept with no way to read it alongside its
event. The bound SHALL be judged on each table's effective retention: its set value, or else its live
`TTL`. `-1`, or a live table without a `TTL`, SHALL count as unlimited. A live `TTL` SHALL be read in whole
days as the widest reading for the payload and the narrowest for the usage log: a `DAY` or `WEEK` interval
exactly, a `MONTH` as 28 to 31 days per month, a `YEAR` as 365 to 366 days per year, and an `HOUR` interval
rounded up to whole days for the payload and down for the usage log. Two `TTL`s in the same unit SHALL instead
compare their intervals directly. Equal retentions SHALL be accepted. A
payload retention longer than the usage-log retention SHALL fail startup, naming both properties, before any
table is altered:

- when both properties are set, from their values alone, before the service accepts requests and whatever
  the migrations setting;
- when exactly one is set, during the startup reconciliation, against the other table's live `TTL`;
- when neither is set, the service alters nothing and SHALL NOT fail startup; a live payload `TTL` longer
  than the live usage-log `TTL` SHALL be logged at `WARN`.

When at least one property is unset and either table does not exist, the bound against the live `TTL` SHALL be
skipped, since no payload row can then outlive an event row. When the unset side's live `TTL` has a shape the service cannot read as a single interval over
`request_time`, the bound SHALL be skipped with a `WARN`. In both cases the set side, if its table exists, is still
reconciled.

When both tables are altered, the order SHALL be chosen by the state it leaves between the two `ALTER`s —
the live payload `TTL` under the new usage-log retention if the usage log goes first, the new payload
retention under the live usage-log `TTL` if the payload table goes first — judged by the reading above. The
usage log SHALL go first when that state provably honours the bound (always so when its new retention is
`-1`); otherwise the payload table SHALL go first when its state provably does; where neither does, the
order whose state is not known to break the bound SHALL go first, and the payload table where both or neither
are. Whenever some order provably keeps the state within the bound, a failed second `ALTER` therefore leaves
no payload row outliving its event. No order provably does, for example, with live `INTERVAL 1 MONTH` on both
tables and both properties `30`, or with a live payload of 90 days under a live 30-day usage log and both
properties `60`.

The reconciliation SHALL run only when the service runs the ClickHouse migrations
(`CLICKHOUSE_MIGRATIONS_ENABLED=true`). When migrations are disabled the service SHALL NOT alter either
table and SHALL NOT apply either property; each set value is still validated, and two set values are
still checked against each other. When a table does not exist, the service SHALL log that its
reconciliation was skipped and start normally. A failed alteration SHALL fail startup, as a failed migration
does. The tables reconciled are the ones the ingest targets write: `SYNC_TABLE` names the usage log,
`SYNC_PAYLOAD_TABLE` the payload table.

Neither retention SHALL be a `/v1/tables` field, and the catalog SHALL NOT mirror either. They cover these
two tables only; `rate_analytics`'s `TTL` SHALL remain migration-defined.

Expiry SHALL be quantized to a daily part on both tables: a part is dropped once its newest row has
expired, so a row MAY outlive its `TTL` by at most the rest of its day.

A payload row SHALL expire independently of the `dial_usage_log` row it belongs to. A query naming a
body column for an event older than the payload retention SHALL return the parent's columns with the
body columns `NULL` — the outcome of a grain `LEFT JOIN` that finds no row — and SHALL NOT fail. The
two document columns (`jwt_claims`, `request_tags`) are non-nullable `JSON` and SHALL read as the empty
document `{}` for such an event — indistinguishable from a request that carried no claims or headers —
so a consumer distinguishing "expired" from "empty" SHALL test a body column's nullness or bound the
query to the payload window; the query surface documents this asymmetry rather than papering over it.

#### Scenario: Provisioned tables declare their retention

- **WHEN** the ingest tables are provisioned (by Flyway or by an operator applying the migrations in
  version order)
- **THEN** `dial_usage_log_payload` carries `TTL toDateTime(request_time) + INTERVAL 90 DAY` and
  `dial_usage_log` carries `TTL toDateTime(request_time) + INTERVAL 1 YEAR`, each with
  `ttl_only_drop_parts = 1`

#### Scenario: Unset properties leave both tables untouched

- **WHEN** the service starts with `SYNC_USAGE_LOG_TTL_DAYS` and `SYNC_PAYLOAD_TTL_DAYS` unset
- **THEN** no `ALTER` is issued, each table keeps its `TTL`, and each live `TTL` is logged at `INFO`

#### Scenario: A hand-set retention survives with the property unset

- **WHEN** an operator has altered `dial_usage_log`'s `TTL` to 500 days by hand and the service restarts
  with `SYNC_USAGE_LOG_TTL_DAYS` unset
- **THEN** the table still carries the 500-day `TTL` and no `ALTER` is issued

#### Scenario: Removing a property keeps the retention it applied

- **WHEN** the service has applied `SYNC_PAYLOAD_TTL_DAYS=30`, and restarts with the property removed
- **THEN** the payload table still carries `TTL toDateTime(request_time) + INTERVAL 30 DAY`

#### Scenario: A set retention replaces a differing one

- **WHEN** the service starts with `SYNC_USAGE_LOG_TTL_DAYS=180` and `SYNC_PAYLOAD_TTL_DAYS=30` while the
  tables carry one year and 90 days
- **THEN** their `TTL`s become `INTERVAL 180 DAY` and `INTERVAL 30 DAY`, `ttl_only_drop_parts = 1` is still
  set on both, and a `WARN` log names each table with its previous and new retention

#### Scenario: A set retention reverts a hand-set one

- **WHEN** an operator has altered the payload table's `TTL` to 45 days by hand and the service restarts
  with `SYNC_PAYLOAD_TTL_DAYS=90`
- **THEN** the table's `TTL` is set back to 90 days and the change is logged at `WARN`

#### Scenario: 365 days is not the provisioned year

- **WHEN** the service starts with `SYNC_USAGE_LOG_TTL_DAYS=365` and `dial_usage_log` carries its one-year
  `TTL`
- **THEN** its `TTL` becomes `toDateTime(request_time) + INTERVAL 365 DAY` and the change is logged at
  `WARN`

#### Scenario: Shortening the retention drops stored partitions past the new limit

- **WHEN** the payload table holds a day partition older than 30 days but newer than 90, and the service
  starts with `SYNC_PAYLOAD_TTL_DAYS=30`
- **THEN** that partition is dropped whole once ClickHouse applies the new `TTL`, and the table's other
  parts are not rewritten

#### Scenario: Minus one removes the retention

- **WHEN** the service starts with `SYNC_PAYLOAD_TTL_DAYS=-1` and `SYNC_USAGE_LOG_TTL_DAYS=-1`, and both
  tables carry a `TTL`
- **THEN** neither table carries a `TTL` afterwards, and a `WARN` log names each removed retention

#### Scenario: An invalid retention fails startup

- **WHEN** the service starts with `SYNC_PAYLOAD_TTL_DAYS` or `SYNC_USAGE_LOG_TTL_DAYS` set to `0`, `-2`
  or `30d`
- **THEN** startup fails with an error naming that property, and no `ALTER` is issued

#### Scenario: Two set retentions with the payload longer fail startup

- **WHEN** the service starts with `SYNC_USAGE_LOG_TTL_DAYS=60` and `SYNC_PAYLOAD_TTL_DAYS=90`, or with
  `SYNC_USAGE_LOG_TTL_DAYS=500` and `SYNC_PAYLOAD_TTL_DAYS=-1`, with migrations enabled or disabled
- **THEN** startup fails with an error naming both properties, and no `ALTER` is issued

#### Scenario: A set retention is bounded by the other table's live TTL

- **WHEN** the service starts with `SYNC_USAGE_LOG_TTL_DAYS=60`, `SYNC_PAYLOAD_TTL_DAYS` unset, and the
  payload table carries 90 days; or with `SYNC_PAYLOAD_TTL_DAYS=366`, `SYNC_USAGE_LOG_TTL_DAYS` unset, and
  `dial_usage_log` carries `INTERVAL 1 YEAR`
- **THEN** startup fails with an error naming both properties, and no `ALTER` is issued on either table

#### Scenario: Equal retentions are accepted

- **WHEN** the service starts with `SYNC_USAGE_LOG_TTL_DAYS=60` and `SYNC_PAYLOAD_TTL_DAYS=60`, or with
  `SYNC_PAYLOAD_TTL_DAYS=365`, `SYNC_USAGE_LOG_TTL_DAYS` unset and `dial_usage_log` carrying
  `INTERVAL 1 YEAR`
- **THEN** startup proceeds

#### Scenario: A payload that does not fit the new usage-log retention is altered first

- **WHEN** the service starts with `SYNC_USAGE_LOG_TTL_DAYS=30` and `SYNC_PAYLOAD_TTL_DAYS=30` while the
  tables carry one year and 90 days, and the payload `ALTER` is refused
- **THEN** startup fails and `dial_usage_log` still carries its one-year `TTL`

#### Scenario: A payload that already fits lets the usage log go first

- **WHEN** the service starts with `SYNC_USAGE_LOG_TTL_DAYS=30` and `SYNC_PAYLOAD_TTL_DAYS=30` while
  `dial_usage_log` carries `INTERVAL 1 MONTH` and the payload table 7 days
- **THEN** `dial_usage_log` is altered first, then the payload table

#### Scenario: Live TTLs out of bound with both properties unset are only reported

- **WHEN** both properties are unset and the payload table's live `TTL` is longer than `dial_usage_log`'s
- **THEN** the service logs a `WARN` naming both tables, alters nothing and starts normally

#### Scenario: Disabled migrations leave the retention alone

- **WHEN** the service starts with `CLICKHOUSE_MIGRATIONS_ENABLED=false`, `SYNC_PAYLOAD_TTL_DAYS=30` and
  `SYNC_USAGE_LOG_TTL_DAYS=180`
- **THEN** neither table's `TTL` is altered, while an invalid value such as `0`, or two set values with the
  payload longer, still fail startup

#### Scenario: A missing table is skipped

- **WHEN** a configured table does not exist at startup
- **THEN** the service logs that its retention reconciliation was skipped, still reconciles the other
  table, and starts normally

#### Scenario: An expired payload leaves its parent row intact

- **WHEN** a day's payload partition expires and is dropped
- **THEN** the corresponding `dial_usage_log` rows remain, with every analytic column intact —
  including `request_body_bytes` and `response_body_bytes`, which outlive the bodies they measure

#### Scenario: Querying a body column past its retention yields null

- **WHEN** a query names a body column for an event whose payload partition has been dropped
- **THEN** the row is returned with that column `NULL`, and the query does not fail

#### Scenario: Querying a document column past its retention yields the empty document

- **WHEN** a query names `jwt_claims` or `request_tags` for an event whose payload partition has been
  dropped
- **THEN** the row is returned with that column `{}`, the same value a request with no claims or headers
  carries, and the query does not fail

### Requirement: Settled ingest day partitions are force-merged so their duplicates collapse

`dial_usage_log_payload`, `dial_usage_log` and `rate_analytics` — every ingest target — SHALL each carry
`min_age_to_force_merge_seconds = 172800` (2 days) together with `min_age_to_force_merge_on_partition_only = 1`.
Once every active part of a day partition is older than that interval, ClickHouse SHALL merge the partition into
a single part, and because all three are `ReplacingMergeTree` tables that merge SHALL leave exactly one row per
key — for `dial_usage_log_payload` the row for each `event_id` with the greatest `_updated_at`, and for
`dial_usage_log` and `rate_analytics` the row for each full sort key with the greatest `_ingested_at`. For
`rate_analytics` the sort key carries the span identity, so distinct rate events stay separate rows (see
[rate-analytics](../rate-analytics/spec.md) "Keep-all-ratings with idempotent re-ingest"). A partition with any part younger than the
interval SHALL NOT be force-merged, and the settings SHALL NOT alter which merges the automatic selector
already performs on it.

The settings exist because a settled day can still hold more than one version of a row — a blob re-ingested
because the service stopped, or the ledger write failed, between writing its rows and recording it; a blob
rewritten by its producer; or an operator backfill that includes already-ingested blobs — and a settled day is
otherwise never merged into one part: the automatic selector stops picking a partition once it is down to a
few similar-sized parts, so the stale versions stay until the partition expires. `rate_analytics` shows it
most plainly: its days hold a few dozen rows, and a day written twice before the ledger existed kept both
copies as two equal parts for months. Since the ingest ledger stops
the reconciliation run from re-writing what the poller already wrote, these duplicates are the exception
rather than half the partition; the force-merge remains the backstop that collapses them. `min_age_to_force_merge_on_partition_only`
is what makes the result one part: without it a partition holding a newer part could be merged piecemeal and
still be left with several.

`dial_usage_log_payload` SHALL additionally carry `vertical_merge_algorithm_min_columns_to_activate = 1` and
`vertical_merge_algorithm_min_rows_to_activate = 1`, so every merge of it that writes a wide part, forced or
chosen by the automatic selector, runs with the vertical algorithm. ClickHouse merges vertically only into a
wide part (one above `min_bytes_for_wide_part`, 10 MiB by default), which on these rows is any merge of more
than a few dozen of them; a merge of tiny parts into a compact part stays horizontal and is cheap either
way. Its rows are heavy: on the order of a hundred KiB of bodies per row, with single bodies of several
MiB, plus two JSON documents with around a hundred paths between them.
ClickHouse picks the algorithm by column count, not width, and with 8 columns outside the sort key and version
against the default threshold of 11 every merge would otherwise be horizontal, reading every column of every
source part at once. The vertical algorithm merges the key columns first and then streams the other columns one
at a time, so a merge's memory follows its widest column. On a whole-partition merge of a day's worth of
heavy rows, the vertical merge peaks at roughly a third of the horizontal merge's memory, keeps that ratio as
the row count grows, and runs faster; the extra pass reads only the key columns, a UUID and a timestamp. `dial_usage_log` SHALL NOT carry
them: its rows are light and it already reaches the default column threshold. Neither SHALL
`rate_analytics`, whose rows are lighter still.

The interval SHALL exceed the gaps between writes that the routine writers produce into one partition — the
poller during the day, the reconciliation run early on the day after for the blobs the poller missed, and a
rare straggler a day later — so a partition is not collapsed and then reopened by them. Each write restarts the partition's age. A write into a
collapsed partition, for example an operator-triggered backfill of an older day or a reconciliation run
delayed by more than the interval, is not an error; it restarts the interval, and the partition is merged
again once it has settled.

The settings SHALL be provisioned by a ClickHouse migration, in the tables' own settings so that Flyway and an
operator applying the migrations out of band provision them identically; the migration has no dependency on
the build, so an out-of-band operator MAY apply it before or after. They SHALL NOT be configurable through the
service: neither an environment property nor a `/v1/tables` field sets them, the catalog does not mirror
them, and an operator changes or removes them with `ALTER TABLE … MODIFY SETTING …` or `RESET SETTING …`.
Applying them SHALL be metadata-only — no mutation is scheduled and no part is rewritten by the migration
itself — and re-applying the migration SHALL succeed and change nothing.

Applying the settings requires the `ALTER SETTINGS` privilege on each table. `dial_usage_log` and
`rate_analytics` already needed it for their retention setting; `dial_usage_log_payload` needs it newly, so a writer credential granted `ALTER`
sub-privileges individually fails startup at this migration until it is granted — by design, a migration
failure aborts startup rather than serving against a half-provisioned table. A wholesale `ALTER` grant is
unaffected.

The settings SHALL take effect on parts that already exist. On the deployment that first applies the
migration, every existing partition whose parts are all older than the interval becomes a merge candidate at
once. Such merges run on the shared background pool, need free disk of about twice the partition's size while
they write the new part, and are bounded by the server's merge memory share; a merge that exceeds the memory
share fails and is retried. `dial_usage_log`'s and `rate_analytics`'s partitions are small, so the cost is concentrated in
`dial_usage_log_payload`, whose partitions reach tens of GiB. A deployment short of disk or memory MAY stage
the rollout by applying a longer interval by hand, with migrations disabled, and lowering it step by step to
the shipped value.

Deduplicating on disk SHALL NOT change the result of any final read. A final read — every pipeline read, which runs under `final = 1`, and every user-facing read that is read final (see
[structured-query](../structured-query/spec.md) "Read result deduplication") — continues to deduplicate at query time,
so it returns one row per key whether or not the partition has been merged; a raw user-facing read sees
exactly the rows the parts hold, fewer once a force-merge has collapsed them. Row expiry
is unaffected: each table's `TTL` and `ttl_only_drop_parts = 1` are unchanged, and a force-merged partition is
dropped as a whole exactly as before.

#### Scenario: A settled multi-part payload partition collapses to one part

- **WHEN** a day partition of `dial_usage_log_payload` holds several parts containing several versions of the
  same `event_id`, and every part is older than 2 days
- **THEN** the partition is merged into one part holding one row per `event_id`, the row with the greatest
  `_updated_at`

#### Scenario: A settled multi-part usage-log partition collapses to one part

- **WHEN** a day partition of `dial_usage_log` holds several parts containing several versions of the same
  sort key, and every part is older than 2 days
- **THEN** the partition is merged into one part holding one row per sort key, the row with the greatest
  `_ingested_at`

#### Scenario: A settled multi-part rate partition collapses to one part

- **WHEN** a day partition of `rate_analytics` holds several parts containing several copies of the same rate
  event, and every part is older than 2 days
- **THEN** the partition is merged into one part holding one row per sort key, the row with the greatest
  `_ingested_at`, and distinct rate events of the same response remain separate rows

#### Scenario: A partition with a recent part is left to the automatic selector

- **WHEN** a day partition holds parts older than 2 days and one part younger than 2 days
- **THEN** the force-merge does not select the partition, and the partition keeps its parts until either the
  automatic selector merges them or the youngest part reaches 2 days

#### Scenario: A late write into a collapsed partition restarts the interval

- **WHEN** a backfill inserts rows into a day partition that was already collapsed to one part
- **THEN** the insert succeeds, the partition now holds the old part and the new one, and it is force-merged
  again only after both are older than 2 days

#### Scenario: The migrations provision the settings on every ingest target without rewriting data

- **WHEN** the migrations are applied to `dial_usage_log_payload`, `dial_usage_log` and `rate_analytics` holding data
- **THEN** each table's declaration lists `min_age_to_force_merge_seconds = 172800` and
  `min_age_to_force_merge_on_partition_only = 1` among its settings, `dial_usage_log_payload`'s also lists
  `vertical_merge_algorithm_min_columns_to_activate = 1` and `vertical_merge_algorithm_min_rows_to_activate = 1`
  while `dial_usage_log`'s and `rate_analytics`'s list neither, no part is rewritten by the statements themselves, and each table's
  sort key, partitioning, `TTL` and `ttl_only_drop_parts = 1` are unchanged

#### Scenario: A payload merge runs with the vertical algorithm

- **WHEN** a day partition of `dial_usage_log_payload` is merged into a wide part, by the force merge or the
  automatic selector
- **THEN** `system.part_log` records the merge with `merge_algorithm = 'Vertical'`

#### Scenario: Re-applying the migration is harmless

- **WHEN** the migration statements are run again against tables that already carry the settings
- **THEN** they succeed and the settings are unchanged

#### Scenario: Removing the settings restores the previous behaviour

- **WHEN** an operator runs `ALTER TABLE <table> RESET SETTING min_age_to_force_merge_seconds,
  min_age_to_force_merge_on_partition_only` on `dial_usage_log_payload` or on `dial_usage_log`
- **THEN** the statement succeeds, that table's declaration no longer lists either setting, and its merges
  return to the automatic selector alone

#### Scenario: A read is identical before and after the collapse

- **WHEN** the same final read naming a column of either table is run before and after a partition is
  force-merged
- **THEN** both return one row per key with the same values

#### Scenario: A writer without the settings grant fails startup at the migration

- **WHEN** migrations are enabled and the writer credential lacks the privilege to alter the settings of one of
  the two tables
- **THEN** startup fails at this migration rather than serving against a table that lacks the settings

### Requirement: Ingested blobs are recorded in a persisted ledger

The service SHALL keep a ledger of the log blobs it has fully ingested, so that the scheduled reconciliation
run, the poller and — unless the operator asks otherwise — the backfill do not ingest a blob a second time.
The ledger SHALL live in ClickHouse, in the same database as the ingest tables, so that it shares their
failure domain: a restore or re-creation of that database cannot leave the ledger claiming rows the tables no
longer hold. It SHALL be a table `_dial_internal_ingested_blob` with one row per recorded blob, keyed and ordered by
`blob_key` (the blob's full key inside the container — the same string the ingested rows carry in
`_source_file`), holding `blob_last_modified` (the blob's last-modified time as listed by the store,
millisecond precision, UTC) and `ingested_at` (the time the entry was written, a table-side default).
Recording a blob again SHALL supersede its earlier entry: the entry a reader sees for a key is the one with
the greatest `ingested_at`, whether or not older entries have been merged away.

A blob SHALL count as **recorded** only while its entry's `blob_last_modified` equals, to the millisecond, the
last-modified time the store currently lists for it. Log blobs are expected to be write-once, but that is a
property of the producer that the service cannot enforce: a blob rewritten under the same key carries a newer
last-modified time, so its entry stops matching and the next reconciliation run, backfill or poll cycle that
consults the ledger for it ingests it again, the overlap collapsed by the target table's engine. (Within its
overlap window the poller skips a blob it ingested itself by name, before consulting the ledger, so a rewrite
inside that window is caught by the next reconciliation run instead.) A blob the store lists without a
last-modified time SHALL never be recorded. The ledger does not track the ingest configuration: a change to a
target or a mapping applies to blobs ingested from then on, and applying it to earlier blobs is done by an
operator backfill that includes already-ingested blobs.

A blob SHALL be recorded as soon as every row it produced has been written to its target tables — at the
write that carries its last buffered row, or as soon as it has been read if none of its rows is still
buffered — not at the end of the poll cycle or the day, so that a run that stops part-way leaves every blob it
finished recorded, and a re-triggered backfill of the same range ingests only the rest. Rows are written in
batches that span blobs, so a blob is not recorded merely because it has been read while its rows are still
buffered. A blob whose ingest failed, or whose rows were not all written, SHALL NOT be recorded. A blob that
was read successfully but produced no rows (every record malformed, dropped, or matched by no target) SHALL
be recorded, since reading it again would produce nothing.

Recording happens after the write to the target tables, and the two are not atomic. If the service stops, or
the ledger write fails, after the rows are written but before the entry is, the blob is not recorded; a later
poll cycle, reconciliation run or backfill that lists it ingests it again and the target table's engine
collapses the copy. The ledger therefore reduces duplicates to that window rather than guaranteeing
exactly-once ingestion.

Reading and writing the ledger are ClickHouse statements on the ingest path like the inserts into the target
tables, and SHALL fail the same way: a ledger read or write that fails SHALL fail the poll cycle (the
watermark holds and the next cycle retries) or the day of a reconciliation run or backfill, exactly as a
failed insert does. A ledger write failure SHALL be treated as a fault of the cycle or day, not of the blob
being read when it occurred.

Entries SHALL be kept for 13 months after their blob's last-modified time and then expire, so the ledger does
not grow without bound; removal MAY lag the 13 months by up to one month, because entries expire a month at a
time. A blob older than that has no entry, so a backfill reaching back further ingests it as before the ledger
existed. The ledger SHALL NOT be registered in the query catalog and SHALL NOT be reachable through any query
surface.

#### Scenario: A fully ingested blob is recorded

- **WHEN** a blob has been parsed and all rows it produced have been written to their target tables
- **THEN** the ledger holds an entry for that blob with its key, its listed last-modified time and the ingest
  time

#### Scenario: A blob is recorded when its rows are written, not when it is read

- **WHEN** a day's run has read a blob whose rows are still buffered, and a later write carries the last of
  them
- **THEN** the blob is not recorded before that write and is recorded right after it, while the run goes on

#### Scenario: A run that stops part-way keeps what it wrote

- **WHEN** a reconciliation run or backfill day fails after some of its writes succeeded
- **THEN** every blob whose rows were all written by then is recorded, the blobs whose rows were not are
  not, and a backfill of that day afterwards ingests only the unrecorded ones

#### Scenario: A blob that failed to ingest is not recorded

- **WHEN** reading or parsing a blob fails, or a write of rows from the same cycle or day fails before the
  blob's rows are all written
- **THEN** the ledger holds no entry for that blob. The poller retries it while it stays within its overlap
  window, and a reconciliation run that lists it ingests it. If reading or parsing failed, the failure ledger
  holds the blob's failure, and the retry sweep retries it or parks it for an operator (see
  `data-sync-failures`). An operator backfill can also recover it

#### Scenario: An empty blob is recorded

- **WHEN** a blob is read successfully but every record in it is malformed, dropped for lacking a
  deduplication key, or matched by no target — including when it is the last blob of the cycle or day
- **THEN** the blob is recorded and is not read again by the reconciliation run, the poller or a default
  backfill

#### Scenario: A blob listed without a last-modified time is never recorded

- **WHEN** the store lists a blob without a last-modified time and a reconciliation run or backfill ingests it
- **THEN** no ledger entry is written for it, so the next reconciliation run or backfill that lists it
  ingests it again

#### Scenario: A rewritten blob is ingested again

- **WHEN** a blob has a ledger entry and the reconciliation run lists it with a different last-modified time
  than the entry recorded
- **THEN** the entry does not count as recorded, the blob is ingested again, and a new entry with the new
  last-modified time supersedes the old one

#### Scenario: A newer entry supersedes an older one before any merge

- **WHEN** a blob is recorded twice with different last-modified times and the two entries have not been
  merged
- **THEN** a reader sees only the entry recorded last

#### Scenario: A changed mapping does not re-ingest earlier blobs

- **WHEN** the contents of a target's mapping file, or the set of target tables, changes between two
  deployments
- **THEN** blobs the ledger already records are still skipped by every ingest path, the new mapping applies to
  blobs ingested from then on, and an operator backfill of a date range that includes already-ingested blobs
  applies it to that range

#### Scenario: A ledger failure fails the cycle like an insert failure

- **WHEN** a ledger read or write fails during a poll cycle
- **THEN** the cycle fails, the watermark holds, and the next cycle ingests the blobs it did not record, their
  duplicate rows collapsed by the target table's engine

#### Scenario: A ledger failure fails the day like an insert failure

- **WHEN** a ledger read or write fails during a reconciliation run or a backfill day
- **THEN** that day fails as it would on a failed insert, and the blobs recorded before the failure stay
  recorded

#### Scenario: Old entries expire

- **WHEN** an entry's blob was last modified more than 13 months ago
- **THEN** the entry is removed within one further month, and entries younger than 13 months are kept

#### Scenario: The ledger is not queryable

- **WHEN** a caller lists entities or runs a query through any query surface
- **THEN** `_dial_internal_ingested_blob` is neither listed nor readable

### Requirement: Inline files are removed from payload bodies in drop mode

The service SHALL accept two independent ingest settings:
- `sync.inline-files-drop-truncated` (`SYNC_INLINE_FILES_DROP_TRUNCATED`), a boolean with default `true`.
  When on, a truncated body (see below) SHALL be cut back to before the inline file the cut landed in. That
  half file cannot be decoded, so removing it loses nothing a reader could use.
- `sync.inline-files-max-size` (`SYNC_INLINE_FILES_MAX_SIZE`), a data size with a unit (`B`, `KB`, `MB`,
  `GB`, binary multiples, so `1KB` is 1,024 bytes); a bare number is bytes. It is unset by default. When
  set, the payload of every **inline file** whose size (see "Size" below) is greater than the limit SHALL be
  removed; a file whose size is at or under the limit SHALL be kept. `0` therefore removes every non-empty
  file. A negative value, or one that is not a data size, SHALL fail startup.

The previous setting `sync.inline-files-mode` (`SYNC_INLINE_FILES_MODE`) no longer exists, and a value
left in the environment for it SHALL have no effect. Its values map onto the two settings: `keep` is the
repair off with no limit, `drop-truncated` is the defaults, and `drop` is the repair on with a limit of `0`.

The settings apply only to the columns whose mapping entry declares the `inline-files` attribute (see
"Configurable column mapping"). The shipped payload mapping declares it on `request_body` as a request
body, and on `response_body` and `assembled_response` as response bodies.
- **With the repair off and no limit,** such a column SHALL be stored exactly as it is without the
  attribute: the body is not parsed, and the value is byte for byte what the producer sent.
- **With the repair on and no limit** (the defaults), only a column value that is a truncated body SHALL be
  scanned, and every complete inline file SHALL be kept. Any other value SHALL be stored byte for byte as
  sent, without being parsed.
- **With a limit,** the service SHALL remove the payload of every inline file over the limit in the
  column's value before the row is written, and leave every other character of the value unchanged. A
  value whose length in characters is not greater than the limit SHALL be stored unchanged without being
  parsed, unless it is a truncated body and the repair is on, since no file inside it can exceed the limit.

**Size.** The size of an inline file SHALL be the number of characters of its payload, which is its raw
text between the quotes as it stands in the body, without a data URL's `data:...;base64,` prefix. Base64
text is ASCII, so for a base64 file this is its stored size in bytes; the decoded file is about three
quarters of it. A JSON escape counts with its backslash, so `\/` is two characters. The size SHALL be
read off the positions the scan already found, without decoding or re-reading the payload.

**The API of a record** SHALL be inferred from the path of its request URI, read from the source path that
the attribute names, with the query string ignored. The whole path SHALL match one of the patterns below,
which are the fixed paths on which DIAL Core serves each API. `{id}` is one or more characters and may
contain `/`. One or more leading `/` are accepted, except on the two MCP paths, which take exactly one, as
in Core. Matching is case-sensitive and on the raw path, so percent-encoding is kept. The patterns SHALL be
tried in this order, and the first match wins:

| Path | API |
|---|---|
| `/openai/deployments/{id}/chat/completions`, `/openai/v1/chat/completions` | Chat Completions |
| `/openai/deployments/{id}/embeddings` | Embeddings |
| `/openai/v1/responses`, `/openai/responses` | Responses |
| `/anthropic/v1/messages/count_tokens`, `/anthropic/v1/messages` | Anthropic Messages |
| `/v1/toolset/{id}/mcp`, `/v1/deployments/{id}/mcp` | MCP |

The service SHALL NOT infer an API from any other path, and it never guesses one from a path's last
segments. That covers in particular:
- a route with an operator-chosen path (DIAL global routes such as `/claude_code_router/v1/messages`);
- an application route `/v1/deployments/{id}/route/...`, even one that ends with `/messages` or
  `/chat/completions`.

Either may proxy any upstream, so a location carries no meaning there. A record whose path matches none of
the patterns, or whose request URI is absent, SHALL have no inline files: its bodies are stored unchanged.

**What counts as an inline file.** A value is an inline file only when all of the following hold. The
shape of the string SHALL NOT matter: text anywhere else is stored as it is, however it is encoded.
- It is a JSON string.
- It sits at one of the locations below for the record's API and for the column's side (request or
  response).
- Its condition holds.

Locations are matched from the root of a JSON body, or the root of each event of an SSE body. `*` matches
any array index or object key.

| API | Side | Location | Condition |
|---|---|---|---|
| Chat Completions | request | `messages/*/content/*/image_url/url` | data URL |
| Chat Completions | request | `messages/*/content/*/input_audio/data` | none |
| Chat Completions | request | `messages/*/content/*/file/file_data` | data URL |
| Chat Completions | request | `messages/*/custom_content/attachments/*/data`, `messages/*/custom_content/stages/*/attachments/*/data` | DIAL binary attachment |
| Chat Completions | response | `choices/*/message/audio/data`, `choices/*/delta/audio/data` | none |
| Chat Completions | response | `choices/*/message/custom_content/attachments/*/data`, `choices/*/message/custom_content/stages/*/attachments/*/data`, and the same two under `choices/*/delta/` | DIAL binary attachment |
| Responses | request | `input/*/content/*/image_url`, `input/*/content/*/file_data`, `input/*/output/image_url`, `input/*/output/*/image_url`, `input/*/output/*/file_data` | data URL |
| Responses | request | `input/*/result` | none |
| Responses | response | `output/*/result`, `item/result`, `response/output/*/result`, `partial_image_b64` | none |
| Anthropic Messages | request | `messages/*/content/*/source/data`, `messages/*/content/*/content/*/source/data`, `messages/*/content/*/content/content/source/data` | base64 source |
| MCP | response | `result/content/*/data` | sibling `type` is `image` or `audio` |
| MCP | response | `result/content/*/resource/blob` | sibling `mimeType` is a binary type |
| Embeddings | response | `data/*/embedding` | none |

Conditions:
- **data URL:** the value starts with `data:`, and the part before its first `,` ends with `;base64`
  (case-insensitive). Parameters are allowed, for example `data:image/png;name=a.png;base64,`. A JSON
  escape inside that prefix, such as `data:image\/png;base64,`, SHALL be unescaped before this check.
- **binary type:** after removing any `;` parameters and ignoring case, the type is one of:
  - `image/*` except `image/svg+xml`;
  - `audio/*`, `video/*`;
  - `application/pdf`, `application/octet-stream`, `application/zip`, `application/msword`;
  - `application/vnd.ms-*`, `application/vnd.openxmlformats-officedocument.*`.
- **DIAL binary attachment:** the sibling `type` is a binary type; or the value is a data URL and the
  sibling `type` is missing or a binary type.
- **base64 source:** the sibling `type` is `base64`.

A sibling MAY come after the value in its object. The decision SHALL be made once the whole object has
been read. For an object the body or event ends inside, whether cut or malformed, a sibling not read by
then is unknown, not missing: a DIAL attachment there SHALL count as an inline file only when a `type`
read before the end is a binary type.

**Removal.** The removed span SHALL be the value's raw text between its quotes, as it stands in the body:
- a data URL becomes its prefix, for example `"data:image/png;base64,"`, so the media type stays
  visible;
- any other inline file becomes `""`.

The rest of the body, its JSON escapes included, SHALL stay as it was.

**Body formats.**
- A body whose first non-whitespace character is `{` or `[` SHALL be read as one JSON document.
- Any other body SHALL be read as SSE:
  - each line that starts with `data:` and holds a JSON object is one event, and an optional space after
    the colon is not part of it;
  - an event spread over several `data:` lines SHALL NOT be scanned;
  - every non-`data:` line SHALL be kept as it is.
- A body or event that does not parse SHALL keep the removals found before the parse error. Nothing
  after the error is changed. This SHALL NOT fail, skip or empty the column.

**Truncated bodies.** A value is a truncated body when it ends with `>>` and its UTF-8 length is at least
4,194,306 bytes: DIAL Core cut it at 4 MiB and appended that marker.

When either setting is in effect, a truncated body SHALL be handled as follows:
- every inline file that ends before the cut SHALL be removed when it is over the limit, and kept
  otherwise;
- when the value that is open at the cut is an inline file and the repair is on, the body SHALL be cut
  back to just before that value's opening quote and the `>>` marker kept;
- when the open value is an inline file and the repair is off, it SHALL be treated like any other inline
  file: its size is that of its payload up to the cut, and when that is over the limit its payload SHALL be
  removed, leaving the body to end with the value's opening quote (and a data URL's prefix) followed by
  `>>`; otherwise the body SHALL be left as cut;
- when the open value is not an inline file, the body SHALL be left as it is at the cut. That includes a
  value whose condition sibling lies after the cut, and a data URL whose prefix was itself cut.

**Isolation from other columns.** The removal SHALL apply to the value written to the declaring column
only. Every other column of every target, derived columns reading the same source path included, SHALL
see the record as the producer sent it. `request_body_bytes` and `response_body_bytes` on
`dial_usage_log` therefore keep recording the original sizes.

**Determinism.** The output SHALL depend only on the value, the request URI and the two settings. So
ingesting a record again under the same settings writes an identical row, while ingesting it again under
different settings replaces the stored row with their result.

#### Scenario: Keep mode stores bodies unchanged

- **WHEN** `sync.inline-files-drop-truncated` is `false`, `sync.inline-files-max-size` is unset, and a
  record's request body holds an image data URL, or is a truncated body cut inside one
- **THEN** `request_body` is stored byte for byte as the producer sent it, and the body is not parsed

#### Scenario: Files over the limit are removed and files within it kept

- **WHEN** `sync.inline-files-max-size` is `1KB` and a chat request carries one `image_url` data URL whose
  payload after `data:image/png;base64,` is 1,025 characters and a second whose payload is 1,024
- **THEN** the stored `request_body` carries `"url":"data:image/png;base64,"` for the first and the
  second byte for byte

#### Scenario: A body no longer than the limit is not parsed

- **WHEN** `sync.inline-files-max-size` is `1MB` and a request body of 900,000 characters that is not a
  truncated body holds inline files
- **THEN** `request_body` is stored byte for byte as the producer sent it, without being parsed

#### Scenario: A bare number is bytes

- **WHEN** `SYNC_INLINE_FILES_MAX_SIZE` is `2048`
- **THEN** the limit is 2,048 bytes, the same as `2KB`

#### Scenario: A negative limit fails startup

- **WHEN** `SYNC_INLINE_FILES_MAX_SIZE` is `-1`, or is not a data size
- **THEN** the service fails to start

#### Scenario: The removed setting has no effect

- **WHEN** `SYNC_INLINE_FILES_MODE` is `drop` and neither new setting is set
- **THEN** ingest behaves as under the defaults: complete inline files are kept and only truncated bodies
  are cut back

#### Scenario: A chat image is removed and its media type kept

- **WHEN** the size limit is `0` and a record to `/openai/deployments/m/chat/completions` carries
  `messages[0].content[1].image_url.url = "data:image/png;base64,iVBOR..."`
- **THEN** the stored `request_body` carries `"url":"data:image/png;base64,"` at that position and every
  other character of the body unchanged

#### Scenario: Base64 text outside a file location is kept

- **WHEN** the size limit is `0` and a chat request carries a 10 KB base64 string as a text `content` part
- **THEN** that string is stored unchanged

#### Scenario: A DIAL attachment of a text type is kept

- **WHEN** the size limit is `0` and a chat message carries `custom_content.attachments[0]` with
  `type: "text/markdown"` and inline `data`
- **THEN** the attachment's `data` is stored unchanged

#### Scenario: A DIAL attachment of a binary type is removed even when its type follows the data

- **WHEN** the size limit is `0` and a chat message carries an attachment object whose `data` comes before
  `"type": "application/pdf"`
- **THEN** the attachment's `data` is stored as `""`

#### Scenario: An Anthropic text document is kept

- **WHEN** the size limit is `0` and an Anthropic Messages request carries a document block whose
  `source.type` is `text`
- **THEN** its `source.data` is stored unchanged, while a block whose `source.type` is `base64` has its
  `source.data` stored as `""`

#### Scenario: An MCP image and a binary resource are removed

- **WHEN** the size limit is `0` and an MCP response carries `result.content[0]` with `type: "image"` and
  `data`, and `result.content[1].resource` with `mimeType: "application/pdf"` and `blob`
- **THEN** both values are stored as `""`

#### Scenario: An MCP text resource is kept

- **WHEN** the size limit is `0` and an MCP response carries `result.content[0].resource` with
  `mimeType: "text/plain"` and `blob`
- **THEN** the `blob` is stored unchanged

#### Scenario: A base64 embedding vector is removed

- **WHEN** the size limit is `0` and an embeddings response carries `data[0].embedding` as a string
- **THEN** that value is stored as `""`, while an embedding given as a number array is stored unchanged

#### Scenario: A route with an API-like path is never scanned

- **WHEN** the size limit is `0` and a record's request URI is `/claude_code_router/v1/messages?beta=true`,
  or `/v1/deployments/app/route/v1/messages`, and its request body is shaped like an Anthropic Messages
  request with a `base64` image source
- **THEN** its bodies are stored unchanged, because neither path is one on which DIAL Core serves an API

#### Scenario: An application's chat path is scanned whatever its name

- **WHEN** the size limit is `0` and a record's request URI is
  `/openai/deployments/public/pg/test/agent__1.0.0/chat/completions?api-version=2024-10-21`
- **THEN** its bodies are scanned against the Chat Completions locations

#### Scenario: A streamed response has its files removed event by event

- **WHEN** the size limit is `0` and a streamed chat response body holds `data:` events whose
  `choices[0].delta.custom_content.attachments[0]` carries a binary `type` and `data`
- **THEN** each such `data` value is stored as `""`, and every other line of the transcript is stored
  unchanged

#### Scenario: A body cut inside a file is cut back before it

- **WHEN** the repair is on, the size limit is `0`, and a request body ends with `>>`, is 4,194,306 bytes
  long, and was cut inside a `messages/*/content/*/image_url/url` data URL
- **THEN** the stored `request_body` ends just before that value's opening quote followed by `>>`, and
  every complete inline file before it is removed

#### Scenario: Drop-truncated cuts back the half file and keeps the complete ones

- **WHEN** the settings are the defaults and a request body ends with `>>`, is 4,194,306 bytes long, holds
  one complete `image_url` data URL, and was cut inside a second one
- **THEN** the stored `request_body` keeps the first image byte for byte and ends just before the second
  value's opening quote followed by `>>`

#### Scenario: Drop-truncated leaves a body that was not cut untouched

- **WHEN** the settings are the defaults and a request body under 4 MiB holds an image data URL
- **THEN** `request_body` is stored byte for byte as the producer sent it, and the body is not parsed

#### Scenario: With the repair off, the half file is measured against the limit

- **WHEN** `sync.inline-files-drop-truncated` is `false`, `sync.inline-files-max-size` is `1MB`, and a
  truncated request body was cut inside an `image_url` data URL 3 MB into its payload
- **THEN** the stored `request_body` ends with that value's opening quote and `data:image/png;base64,`
  prefix followed by `>>`, and the half file counts toward the removed bytes but not the removed files

#### Scenario: With the repair off, a half file within the limit is left as cut

- **WHEN** `sync.inline-files-drop-truncated` is `false`, `sync.inline-files-max-size` is `8MB`, and a
  truncated request body was cut inside an `image_url` data URL
- **THEN** the stored `request_body` keeps the half file as cut, followed by `>>`

#### Scenario: A body cut inside text is left as cut

- **WHEN** the size limit is `0` and a truncated request body was cut inside a text `content` string
- **THEN** the body keeps its cut text and the `>>` marker, with only the complete inline files before
  the cut removed

#### Scenario: A body that does not parse is stored unchanged

- **WHEN** the size limit is `0` and a response body is neither JSON nor SSE with `data:` events
- **THEN** the body is stored unchanged and the record is ingested normally

#### Scenario: Body sizes on the usage log are unaffected

- **WHEN** the size limit is `0` and a record's request body holds a 2 MB image
- **THEN** the record's `dial_usage_log.request_body_bytes` is the size of the body as the producer sent
  it, not the size stored in `request_body`

#### Scenario: Re-ingesting under the same mode gives the same row

- **WHEN** the same record is ingested twice with `sync.inline-files-max-size=0`
- **THEN** both writes carry identical body values

### Requirement: A record is written for all of its targets or for none

Each parsed record SHALL be mapped by every target before any of its rows is handed to the write path. When the
match predicate, a transform or a deriver of any target raises an error, no row of that record SHALL be
written, and the blob fails with a mapping fault.

Writing the rows of the targets mapped before the fault would write a source row without the enrichment row its
target maps after it. Every reader of the grain join treats the missing row as final. Records of the same blob
that were mapped before the failing one are complete, and are written as usual.

#### Scenario: A payload mapping fault writes no usage-log row for the record

- **WHEN** the usage-log target maps a record and the payload target's transform then raises an error on it
- **THEN** neither the usage-log row nor the payload row of that record is written, and the blob's failure is
  recorded with the reason `mapping_error`

### Requirement: Sensitive columns can be excluded from ingest

The service SHALL accept an ingest setting `sync.sensitive-columns` (`SYNC_SENSITIVE_COLUMNS`): a comma-separated
list naming the columns the catalog flags `sensitive` that ingest writes. Its default is `*`.
Whitespace around an entry SHALL be ignored, as SHALL a blank entry and a repeated one. The setting takes one of
three forms:

- **`*`:** every sensitive column is written. Ingest SHALL behave exactly as it would without the
  setting, and the catalog SHALL NOT be read for it.
- **`none`, or an empty value:** no sensitive column is written.
- **A list of column entries:** only the sensitive columns the entries name are written. A bare entry `column`
  SHALL name that column on every ingest target table. An entry `table.column` SHALL name it on that table only.
  Table and column names SHALL be matched exactly, case-sensitive, against the target's configured table and the
  column's physical name, `column_mapping.source_name`.

Under any setting other than `*`, each ingest target SHALL leave out of every row it writes each column that its
mapping declares, or that ingest writes beyond the mapping, when the catalog flags that column `sensitive` on the
target's table and no entry names it there. A left-out column SHALL take its ClickHouse default on the stored row:
`NULL` for a `Nullable` column, `{}` for a `JSON` column, and the type's zero value otherwise. The service SHALL NOT
read, transform, rewrite or count that column's source value for the row. A sensitive column that an entry names,
every column the catalog does not flag `sensitive`, the row itself and the target's emit predicate SHALL be
unaffected. A record SHALL still produce a row in every target it produced one in before, so the all-or-none rule
(see "A record is written for all of its targets or for none") and the grain join between `dial_usage_log` and
`dial_usage_log_payload` hold.

The excluded set SHALL be resolved once per target at startup, from the catalog as it stands after the catalog
migrations have run. A column flagged `sensitive` by a later migration is therefore excluded, unless an entry names
it, without a code or mapping change once the service restarts. With the seeded catalog, `none` excludes
`jwt_claims`, `request_tags`, `request_body`, `response_body`, `assembled_response` and `request_cache_control` from
`dial_usage_log_payload`, `comment` from `rate_analytics`, and `budget_policy`, `budget_assignment`,
`budget_cost_object`, `cost_object_id`, `api_key_id` and `api_key_uid` from `dial_usage_log`, whose row is still
written with every other column.

Startup SHALL fail, naming the setting and the offending entry, when:

- `*` or `none` appears together with any other entry;
- an entry has more than one `.`, or an empty table or column part (`.comment`, `rate_analytics.`);
- a bare entry names no column of any ingest target table;
- a qualified entry names a table that is not an ingest target, or no column of that table.

An entry that names no column is a typo. Starting anyway would silently leave out the column the operator meant to
keep. An entry that names only columns the catalog does not flag `sensitive` SHALL instead be logged at `WARN`,
naming the setting and the entry, and startup SHALL go on: ingest writes such a column anyway, so the entry has no
effect. The flag can be cleared by a migration, by `PATCH /v1/tables/{name}/schema` or by a catalog import, none of
which is the operator's, and none SHALL stop the next startup.

The boolean setting this one replaces, `sync.sensitive-columns-enabled` (`SYNC_SENSITIVE_COLUMNS_ENABLED`), SHALL
NOT be honoured. When it is set to any value, startup SHALL fail, naming it and `sync.sensitive-columns`. Ignoring
it instead would make a deployment that set it to `false` write every sensitive column again after an upgrade.

Under any setting other than `*`, startup SHALL fail, naming the target table and the column, when a column the
setting leaves out is one the ingest cannot do without for that target:

- the deduplication-key columns `trace_id`, `core_span_id` and `request_time` (see "Records without a
  deduplication key are dropped");
- the table's grain key, identity column, ordering-key columns, partition column, version column or TTL column as
  the catalog's table definition records them.

Leaving one of these out would drop every row, collapse rows that do not belong together, or put rows in the epoch
partition where retention drops them. A sensitive column of this kind that an entry names is written, so the
setting does not refuse it.

Under any setting other than `*`, startup SHALL also fail, naming the table, when a target's table has no catalog
definition: its sensitivity cannot be known, and writing it as mapped could store exactly what the setting is
meant to keep out. The operator defines the table in the catalog or points the target at a table the catalog
defines.

Under any setting other than `*`, startup SHALL log, at `INFO`, each target table with the sensitive columns
excluded from it and the sensitive columns written to it.

The setting SHALL apply only to rows written while it is in effect. It SHALL NOT change rows already stored, the
catalog's `sensitive` flags, read-side masking, or the physical table schema. When a column is written again after a
change of the setting, new rows SHALL carry it. Rows written while it was left out keep their defaults. A record
re-ingested later is written under the setting in effect at that time, and the row it writes replaces the earlier
one as any re-ingested row does (see "Primary-key deduplication"). Under `delta` this includes a parent: a
parent re-ingested with `request_body` left out is rewritten with no body and no path, so a delta child stored from
another blob and not re-ingested with it names a path no row carries and can no longer be rebuilt, as for a parent
re-ingested under `whole` (see "The request body storage mode is configurable").

#### Scenario: The default writes sensitive columns

- **WHEN** the service starts without `SYNC_SENSITIVE_COLUMNS` and ingests a chat completion record
  carrying claims, headers, a request body and a response body
- **THEN** the `dial_usage_log_payload` row carries `jwt_claims`, `request_tags`, `request_body`, `response_body`
  and `assembled_response` as captured today

#### Scenario: The removed boolean switch fails startup

- **WHEN** the service starts with `SYNC_SENSITIVE_COLUMNS_ENABLED=false`, or with
  `SYNC_SENSITIVE_COLUMNS_ENABLED=true`, whatever `SYNC_SENSITIVE_COLUMNS` holds
- **THEN** startup fails, naming `sync.sensitive-columns-enabled` and `sync.sensitive-columns`

#### Scenario: none leaves the payload content columns at their defaults

- **WHEN** the service runs with `SYNC_SENSITIVE_COLUMNS=none` and ingests the same record
- **THEN** the `dial_usage_log_payload` row exists with the same `event_id`, `request_time`, `trace_id`,
  `core_span_id`, `project_id` and `user_hash` it would otherwise carry, `request_body`, `response_body`,
  `assembled_response` and `request_cache_control` are `NULL`, and `jwt_claims` and `request_tags` are `{}`

#### Scenario: An empty value writes no sensitive column

- **WHEN** the service runs with `SYNC_SENSITIVE_COLUMNS` set to the empty string and ingests the same
  record
- **THEN** the rows are the ones `none` writes

#### Scenario: A list writes only the named sensitive columns

- **WHEN** the service runs with `SYNC_SENSITIVE_COLUMNS=request_tags,jwt_claims` and ingests the same
  record
- **THEN** the `dial_usage_log_payload` row carries `jwt_claims` and `request_tags` as captured today,
  `request_body`, `response_body`, `assembled_response` and `request_cache_control` are `NULL`, and the startup log
  lists `jwt_claims` and `request_tags` as written and the other four as excluded for that table

#### Scenario: A qualified entry applies to its table only

- **WHEN** the service runs with `SYNC_SENSITIVE_COLUMNS=rate_analytics.comment` and ingests a chat
  completion record and a `/rate` record with a comment
- **THEN** the `rate_analytics` row carries its `comment`, and the `dial_usage_log_payload` row has every
  sensitive column at its default, as under `none`

#### Scenario: none keeps the usage-log row whole

- **WHEN** the service runs with `SYNC_SENSITIVE_COLUMNS=none` and ingests a record reporting `api_key` and
  `cost_object`
- **THEN** its `dial_usage_log` row is written with `api_key_id`, `api_key_uid` and `cost_object_id` NULL and every
  column the catalog does not flag `sensitive` as it would carry under `*`, and a query joining the payload table on
  `event_id` still finds the payload row

#### Scenario: A qualified entry writes one usage-log sensitive column

- **WHEN** the service runs with `SYNC_SENSITIVE_COLUMNS=dial_usage_log.api_key_id` and ingests a record reporting
  `api_key` with `id` and `uid`, and `cost_object`
- **THEN** its `dial_usage_log` row carries `api_key_id`, while `api_key_uid` and `cost_object_id` are NULL

#### Scenario: Newly seeded sensitive columns are left out after an upgrade

- **WHEN** a deployment running with `SYNC_SENSITIVE_COLUMNS` set to a list that names neither `api_key_id` nor
  `api_key_uid` upgrades to the release whose migrations add them
- **THEN** both columns read NULL on every row ingested after the upgrade, and the startup log lists them among
  the excluded columns of `dial_usage_log`

#### Scenario: none leaves the rating comment at its default

- **WHEN** the service runs with `SYNC_SENSITIVE_COLUMNS=none` and ingests a `/rate` record with a
  comment
- **THEN** the `rate_analytics` row is written with its `rate`, `rate_raw` and `event_id`, and `comment` is `NULL`

#### Scenario: The excluded set follows the catalog flag

- **WHEN** a catalog migration flags a further mapped column of an ingest target `sensitive` and the service
  restarts with `SYNC_SENSITIVE_COLUMNS=request_tags`
- **THEN** that column is left out of the target's new rows, and the startup log lists it among the target's
  excluded columns

#### Scenario: An entry that names no column fails startup

- **WHEN** the service starts with `SYNC_SENSITIVE_COLUMNS=request_tag`, or with
  `SYNC_SENSITIVE_COLUMNS=dial_usage_log.request_tags` and `dial_usage_log` has no `request_tags` column
- **THEN** startup fails, naming `sync.sensitive-columns` and the entry

#### Scenario: Matching is case-sensitive

- **WHEN** the service starts with `SYNC_SENSITIVE_COLUMNS=Request_Tags` and the catalog names the column
  `request_tags`
- **THEN** startup fails, naming `sync.sensitive-columns` and the entry

#### Scenario: An entry that names only a column that is not sensitive warns

- **WHEN** the service starts with `SYNC_SENSITIVE_COLUMNS=event_id`, a column the catalog does not flag
  `sensitive`
- **THEN** startup succeeds, logs a warning naming `sync.sensitive-columns` and the entry, and every sensitive
  column is left out as under `none`

#### Scenario: Clearing the flag of a named column does not stop startup

- **WHEN** the service runs with `SYNC_SENSITIVE_COLUMNS=rate_analytics.comment`, the table's owner clears the
  `sensitive` flag of `comment` through `PATCH /v1/tables/rate_analytics/schema`, and the service restarts
- **THEN** startup succeeds, logs a warning naming the entry, and `rate_analytics` rows carry their `comment`

#### Scenario: A bare entry applies on every target table

- **WHEN** the catalog flags `comment` `sensitive` on both `rate_analytics` and `dial_usage_log_payload`, and the
  service starts with `SYNC_SENSITIVE_COLUMNS=comment`
- **THEN** both tables' rows carry their `comment`

#### Scenario: Whitespace, blank and repeated entries are ignored

- **WHEN** the service starts with `SYNC_SENSITIVE_COLUMNS= request_tags ,,request_tags`
- **THEN** it behaves as with `SYNC_SENSITIVE_COLUMNS=request_tags`

#### Scenario: A qualified entry on a table that is not a target fails startup

- **WHEN** the service starts with `SYNC_SENSITIVE_COLUMNS=sessions.comment` and no ingest target writes
  `sessions`
- **THEN** startup fails, naming `sync.sensitive-columns` and the entry

#### Scenario: A keyword mixed with column entries fails startup

- **WHEN** the service starts with `SYNC_SENSITIVE_COLUMNS=*,request_body` or
  `SYNC_SENSITIVE_COLUMNS=none,request_tags`
- **THEN** startup fails, naming `sync.sensitive-columns` and the keyword

#### Scenario: A malformed entry fails startup

- **WHEN** the service starts with `SYNC_SENSITIVE_COLUMNS=.comment`, `SYNC_SENSITIVE_COLUMNS=rate_analytics.` or
  `SYNC_SENSITIVE_COLUMNS=a.b.c`
- **THEN** startup fails, naming `sync.sensitive-columns` and the entry

#### Scenario: A sensitive key column fails startup

- **WHEN** the service starts with `SYNC_SENSITIVE_COLUMNS=none` and the catalog flags `trace_id`, or
  the target table's grain key, `sensitive` on an ingest target's table
- **THEN** startup fails, naming the table and the column

#### Scenario: A sensitive key column that an entry names is written

- **WHEN** the catalog flags `trace_id` `sensitive` on an ingest target's table and the service starts with
  `SYNC_SENSITIVE_COLUMNS=trace_id`
- **THEN** startup succeeds and the target's rows carry `trace_id`

#### Scenario: A target without a catalog definition fails startup

- **WHEN** the service starts with `SYNC_SENSITIVE_COLUMNS=none`, or with a list of column entries, and a
  configured target names a table the catalog does not define
- **THEN** startup fails, naming the table

#### Scenario: Rows stored before a change of the setting are unchanged

- **WHEN** rows were ingested under `*` and the service restarts under `none` or under a list
- **THEN** the rows already stored still carry their sensitive values, and only rows written after the restart
  carry the defaults in the columns now left out

### Requirement: The request body storage mode is configurable

The service SHALL accept an ingest setting `sync.request-body-mode` (`SYNC_REQUEST_BODY_MODE`), set to
`whole`, `whole-with-path` or `delta`, with default `whole`. Any other value SHALL fail startup.

- **Under `whole`,** `request_body` SHALL be stored as it is today, and no request body SHALL be parsed for this
  setting: every request-delta column except the identity columns SHALL keep its default. A deployment that never
  opts in pays nothing for request-delta storage on its ingest path.
- **Under `whole-with-path`,** `request_body` SHALL be stored as under `whole`, and a chat request's row SHALL also
  carry its `request_hash`, so that a row stored whole can be a parent (see "Rebuild equivalence"), and the row of a
  body eligible for a body hash SHALL carry that hash for the same reason (see "A large request body equal to an
  earlier one is stored once"); every other request-delta column except the identity columns SHALL keep its default.
- **Under `delta`,** a chat request body (see "A chat request body is stored as its new history and a parent
  link") SHALL be stored in `request_body` cut to what its parent does not supply, and every other body SHALL be
  stored whole (see "A request body that is not a chat request is stored whole"), except one that "A large
  request body equal to an earlier one is stored once" makes a copy.

The setting SHALL apply to rows written after it takes effect only; it SHALL NOT rewrite, convert or
re-read rows already stored. Switching from `delta` to either whole mode SHALL leave rows already written in
delta form as they are. Rolling back from `delta` SHALL go to `whole-with-path`: a parent re-ingested under it keeps
its path, so its delta children stay rebuildable. A parent re-ingested under `whole` loses its path, and a delta
child not re-ingested with it then names a path no row carries; avoiding that is the operator's, as for the other
re-ingest cases under "Rebuild equivalence". Switching from `whole-with-path` to `delta` SHALL let new requests link
to rows stored before the switch; rows stored under `whole` carry no path and are never parents.

The mode SHALL apply after the inline-file rewrite (see "Inline files are removed from payload bodies in
drop mode"), so a file removed by that rewrite is absent from the stored body.

The mode SHALL apply to an ingest target whose mapping maps `request_body`, `project_id` and `user_hash` and
whose table has the request-delta columns. The table SHALL be checked once, on the target's first flush, whether or
not startup schema validation is on: a body cut on a table that lacks the chain columns could never be rebuilt, and
validation off is an ordinary setting, not a sign that no table exists. A target whose table lacks the columns SHALL
have its bodies stored as mapped, with a warning. A check that fails SHALL fail that flush before any body is cut,
like any other ClickHouse error. Under `delta` with no target qualifying, startup SHALL log a warning that the
setting has no effect.

A target's mapping is taken here after sensitive-column exclusion (see "Sensitive columns can be excluded from
ingest"). A target whose `request_body` is excluded SHALL therefore not qualify, and SHALL get no request-delta
processing: no body is parsed, and its rows keep every request-delta column except the identity columns at its
default, `request_cache_control` included. The same holds for a target whose `project_id` or `user_hash` is
excluded, for example after a migration flags it `sensitive`. Under `whole-with-path` or `delta` with no target
qualifying while `sync.sensitive-columns` leaves `request_body`, `project_id` or `user_hash` out of at least one
target, startup SHALL log one warning that the mode has no effect, naming the setting and the columns it leaves out,
in place of the `delta` warning above, whose advice to check the mappings would mislead.

Under `delta`, startup SHALL fail, naming the target table, `sync.sensitive-columns` and
`request_cache_control`, when a target qualifies while the setting leaves `request_cache_control` out of it. Under
`delta` a qualifying target moves a chat request's cache markers out of `request_body` into `request_cache_control`
(see "Cache markers are kept per event"). Leaving that column out would store a body whose rebuild has lost its
markers, and keeping the markers in the body would break rebuild equivalence. The operator either names
`request_cache_control` alongside `request_body`, leaves both out, or runs under `whole` or `whole-with-path`, which
keep `request_cache_control` at its default whatever the setting says.

#### Scenario: The default stores request bodies whole

- **WHEN** the service starts without `SYNC_REQUEST_BODY_MODE` and ingests a chat request
- **THEN** the payload row carries the body as received in `request_body`, an all-zero `request_hash` and
  `request_parent_hash`, an empty `request_ancestor_hashes`, and a `NULL` `request_cache_control`

#### Scenario: whole-with-path stamps a chat request with its path

- **WHEN** the service runs with `SYNC_REQUEST_BODY_MODE=whole-with-path` and ingests a chat request
- **THEN** the payload row carries the body as received in `request_body` and its `request_hash`,
  an all-zero `request_parent_hash`, an empty `request_ancestor_hashes`, and a `NULL` `request_cache_control`

#### Scenario: The table is checked with schema validation off

- **WHEN** the service runs under `delta` with `sync.validate-schema=false` and the payload table lacks the
  request-delta columns
- **THEN** its rows carry `request_body` as mapped and a warning names the table

#### Scenario: A table without the request-delta columns keeps its bodies

- **WHEN** a custom target maps `request_body`, `project_id` and `user_hash` onto a table without the
  request-delta columns, under `delta`
- **THEN** its rows carry `request_body` as mapped and a warning names the table

#### Scenario: An unknown mode fails startup

- **WHEN** the service starts with `SYNC_REQUEST_BODY_MODE=compact`
- **THEN** startup fails, naming the setting and the rejected value

#### Scenario: Switching back to a whole mode leaves delta rows unchanged

- **WHEN** rows were ingested under `delta` and the service is restarted under `whole` or `whole-with-path`
- **THEN** new rows carry their whole body, and the rows written under `delta` still carry their cut
  `request_body` and their chain columns

#### Scenario: A parent re-ingested under whole-with-path keeps its child rebuildable

- **WHEN** A and its child B were stored under `delta`, the service switches to `whole-with-path`, and A's event is
  re-ingested
- **THEN** the surviving A row holds its body whole and carries A's path, and B still rebuilds to its history
  through it

#### Scenario: A switch to delta links onto rows stored with their path

- **WHEN** request A was stored under `whole-with-path`, the service switches to `delta`, and A's follow-up B is
  ingested
- **THEN** B's parent is A's path, and B rebuilds through A's whole body

#### Scenario: An excluded request body gets no request-delta processing

- **WHEN** the service starts with `SYNC_SENSITIVE_COLUMNS=none` and `SYNC_REQUEST_BODY_MODE=delta`, and
  ingests a chat request
- **THEN** startup logs one warning that the mode has no effect, naming `sync.sensitive-columns` and
  `request_body`, and the payload row carries a `NULL` `request_body` and `request_cache_control`, an all-zero `request_hash` and
  `request_parent_hash`, and an empty `request_ancestor_hashes`

#### Scenario: An excluded user hash names itself in the warning

- **WHEN** the catalog flags `user_hash` `sensitive` on `dial_usage_log_payload`, and the service starts with
  `SYNC_REQUEST_BODY_MODE=delta` and `SYNC_SENSITIVE_COLUMNS=request_body,request_cache_control`
- **THEN** startup logs one warning that the mode has no effect, naming `sync.sensitive-columns` and `user_hash`,
  and request bodies are stored whole

#### Scenario: A delta body without its cache markers fails startup

- **WHEN** the service starts with `SYNC_REQUEST_BODY_MODE=delta` and
  `SYNC_SENSITIVE_COLUMNS=request_body`
- **THEN** startup fails, naming `dial_usage_log_payload`, `sync.sensitive-columns` and
  `request_cache_control`

#### Scenario: A delta body with its cache markers is cut

- **WHEN** the service runs with `SYNC_REQUEST_BODY_MODE=delta` and
  `SYNC_SENSITIVE_COLUMNS=request_body,request_cache_control`, and ingests a follow-up chat request
- **THEN** its payload row carries the cut `request_body`, its chain columns and its `request_cache_control`, and
  `jwt_claims`, `request_tags`, `response_body` and `assembled_response` are at their defaults

#### Scenario: whole-with-path keeps a body without its cache-marker column

- **WHEN** the service runs with `SYNC_REQUEST_BODY_MODE=whole-with-path` and
  `SYNC_SENSITIVE_COLUMNS=request_body`, and ingests a chat request
- **THEN** startup succeeds, and the payload row carries the body as received, its `request_hash` and a `NULL`
  `request_cache_control`

### Requirement: A chat request body is stored as its new history and a parent link

A request body SHALL be a **chat request** when it parses as a JSON object carrying a **message array** — an
array whose elements are all JSON objects — under the first of `messages`, `input` or `contents` whose value is
an array. An `input` of strings or token arrays (an embeddings request) is therefore not a message array. Its
**history** SHALL be, in order: the value of each present **top-level system key** — `system`,
`instructions`, `system_instruction`, `systemInstruction`, in that order — then the elements of the message
array. No other key SHALL be treated as history. Each history element SHALL be normalized by removing every `cache_control` member at any depth
(see "Cache markers are kept per event") and canonicalized as JSON with object keys sorted and no
insignificant whitespace.

For a history `h1..hn`, ingest SHALL compute the **prefix hashes**
`p0 = H(project_id, user_hash, UTC day of request_time, tools)` and `pk = H(p(k-1), e(hk))`. `H` is a 128-bit hash;
`e(hk)` is the canonical JSON of `hk`, preceded for a system element by its key name (`"system":…`), so a system
element never matches a message element or the same value under another system key. A message element whose
`content` is an array of exactly one object with exactly the members `type` = `"text"` and a string `text` — a
**bare text block** — SHALL be hashed as if its `content` were that string: a client sends the message carrying
the newest cache marker as such a block and, once the marker has moved on, the same message as the plain string, so
the two shapes are one message to the hashes. Only `e(hk)` reads it that way; the stored body keeps the shape the
request was sent in. The two scope values are those
the record's `dial_usage_log` row carries, and `tools` is the canonical JSON of the request's top-level `tools`,
hashed apart from every value when the request carries none, so `null`, `[]` and an absent `tools` never match. `pn`
is the request's **path**. Because each prefix hash folds in every element before it, the scope and the tools, two
requests SHALL have an equal `pk` only when their first `k` history elements are identical, system key names
included and a bare text block read as its string, and they share project, user, UTC day and `tools`. Equal message text under a different history or scope
SHALL never yield an equal hash.

The request's **parent** SHALL be a stored or same-flush chat request whose path equals the deepest `pk`
of this request with `max(1, s) ≤ k < n`, where `s` is the number of its top-level system keys, among the sources
resolution consults (see "A parent never crosses a UTC day
or a user scope"); a deeper match that only another instance's rows hold MAY be missed, which costs storage only. A request is therefore never its own parent: a parent's history is always
strictly shorter than its child's, and it always covers the child's whole system part, so a stored body either
carries all of its system keys or inherits all of them, and every request on a chain has the same system keys, names
and values. The stored row SHALL carry:

- `request_hash` = `pn`;
- `request_parent_hash` = the parent's path, or all-zero when no parent was found (the request is a **root**);
- `request_ancestor_hashes` = up to the 128 nearest paths of the requests on the chain when the row was written,
  root side first, ending with the parent's path; empty for a root. It is a read hint, not the chain itself
  (see rebuild below);
- `request_body` = the canonical JSON of the body with its `cache_control` markers removed from the history,
  its message array holding only the elements of `h(k+1)..hn` that are messages, and, when it has a parent, without
  its top-level system keys (their values are `h1..hs`, within the parent's history) and without
  `tools` (see "A request inherits its parent's tools"). A root's `request_body` is therefore the whole request, in
  canonical form and without its history's markers like every other chat row: under `delta` no chat request, the
  first turn of a conversation included, is stored as the text it was sent as.

**Rebuild equivalence.** A row's history SHALL be its parent path's history followed by the message array
elements of its own `request_body`, where a path's history is that of **any** stored row carrying that path, and
a row with an all-zero parent — a root, or a row stored whole — supplies its history from `request_body`,
normalized and canonicalized as above.
Rows carrying the same path MAY differ in parent and stored body (a re-ingested event can link differently, and an
event stored as a root can share its path with one stored as a child), yet every one of them yields the same
history, so following `request_parent_hash` through whichever row is found always terminates — each parent is
strictly shallower — and always yields the row's exact canonical history, once each inherited message is put in
the shape the row sent it in: a bare text block and its plain string are one message to the hashes, so the row
that stores a message MAY have sent the other shape, and "the same history" in this capability means equal up to
that shape, which the rebuilt row's own record settles (see "Cache markers are kept per event"). While a row exists, a row carrying
its parent's path SHALL exist: a path depends only on the stored history and tools, so replacing a row under the
`ReplacingMergeTree` keeps it whichever mode wrote the copy, and parent and child share a daily partition, so
they expire together — up to the part granularity of the TTL: with `ttl_only_drop_parts`, a day still split
across parts can lose an earlier part before a later one, so in the last day of a day's retention a child MAY
name a parent already dropped, and its rebuild then fails as an expired row would. One more case breaks that, and it is an operator's to avoid: a path is computed from the
history as ingest stores it, so re-ingesting an event after changing `sync.inline-files-drop-truncated` or `sync.inline-files-max-size`, or after a
release that changes the canonical form or how an element is hashed, gives its new copy a different path. A child that is not re-ingested
with it then names a path no row carries any more. Re-ingesting whole UTC days after such a change avoids it,
since a parent and its children always share one.
`request_ancestor_hashes` lets a rebuild read the whole chain in one query in the common case, and read further
only where a row found links through a path that list lacks. Putting back into the row's `request_body` its full
message array (under the key the classification above chose: the first of `messages`, `input` or `contents` whose
value is an array), then, for a row with a parent, each system key that its chain's root carries, in the order listed
above, valued with its history element (`h1..hs`), and the root's `tools` member when the root has one, and finally
the row's own cache markers, SHALL yield a JSON document equal to the received body
(same members and values; key order and whitespace are not preserved). Before the markers are restored, each
message the row inherits SHALL be put in the shape the row sent it in: a bare text block where the row's record
lists it, the plain string otherwise, whichever of the two the row that stores the message sent. A row that
carries no such record was stored before shapes were recorded, when only equal shapes linked, and SHALL inherit
its messages as stored. That is the shape it sent unless a row stored since, on the same UTC day, carries one of
its ancestors' paths with a message in the other shape and is the row the rebuild finds; such a row's rebuild MAY
then differ from the request in that shape, and only there. Ingest SHALL store everything a rebuild needs,
and the read surfaces SHALL expose the rebuilt body as `dial_usage_log_payload.request_body_full` (see "A rebuilt
request body is readable beside the stored one"); `request_body` itself SHALL keep returning the stored body.

#### Scenario: A follow-up turn stores only its new messages

- **WHEN** request A with history `[system s, user u1]` is stored, and later request B with history
  `[system s, user u1, assistant a1, user u2]` by the same user on the same UTC day is ingested
- **THEN** B's row carries `request_parent_hash` = A's path and a `request_body` whose message
  array holds only `[a1, u2]`

#### Scenario: Equal messages under a different history are not linked

- **WHEN** a stored request has history `[u0, r0, u1, r1]`, and a request in the same scope arrives with
  history `[u1, r1, u2]`
- **THEN** the new request is a root, and its `request_body` holds all three elements

#### Scenario: A first request is a root

- **WHEN** a chat request has no stored or same-flush request whose path matches any of its prefixes
- **THEN** its row carries an all-zero `request_parent_hash`, an empty `request_ancestor_hashes`, and the whole request
  in `request_body`

#### Scenario: An identical retry is linked like the original

- **WHEN** a request with the same history and scope as a stored request R is ingested as another event
- **THEN** its row carries R's path, and its parent is the deepest stored request R's history extends —
  never R itself

#### Scenario: Top-level fields stay readable

- **WHEN** a chat request carrying `model` and `temperature` is stored in delta form
- **THEN** `json_extract_string("dial_usage_log_payload.request_body", 'model')` returns its model, and
  `request_body` carries `temperature` unchanged

#### Scenario: An Anthropic system prompt is part of the history

- **WHEN** two consecutive Anthropic Messages requests of a conversation carry the same top-level `system`
  and the second extends the first's `messages`
- **THEN** the second's `request_body` holds only the messages it added and no `system` member, and its rebuild
  carries the first's `system`

#### Scenario: A system prompt under another key is another history

- **WHEN** a stored request carries `"system": "s"`, and a request in the same scope carries `"instructions": "s"`
  and extends the stored request's messages
- **THEN** the second request is a root, and its `request_body` holds `instructions` and all its messages

#### Scenario: A Gemini-style body is a chat request

- **WHEN** a request body carries `system_instruction` and a `contents` array
- **THEN** it is stored in delta form, with `system_instruction` as the first history element and the
  `contents` elements after it

#### Scenario: A message sent as a text block and then as a plain string stays on the chain

- **WHEN** turn 1 ends with a user message whose `content` is `[{"type":"text","text":"u1"}]` carrying a
  `cache_control` marker, and turn 2 repeats that message as `"content":"u1"` and adds two messages
- **THEN** turn 2's parent is turn 1, its `request_body` holds only the two added messages, its
  `request_cache_control` lists no inherited text block, and its rebuild equals the request it was sent as, with
  `"content":"u1"`

#### Scenario: A message sent as a plain string and then as a marked text block rebuilds as sent

- **WHEN** turn 1 holds a user message `"content":"u1"`, and turn 2 repeats it as
  `[{"type":"text","text":"u1","cache_control":{"type":"ephemeral"}}]` and adds two messages
- **THEN** turn 2's parent is turn 1, its `request_cache_control` lists that message as a text block, and its
  rebuild equals the request it was sent as, marker included

#### Scenario: Content that is not one bare text block is another message

- **WHEN** a stored request holds a user message `"content":"u1"`, and a request in the same scope opens with
  that text as one of two blocks, as a text block carrying a further member, or as a block of another `type`
- **THEN** the new request is a root

#### Scenario: The history rebuilds exactly

- **WHEN** a chain root A and its descendants B and C are stored, and C is rebuilt by following
  `request_parent_hash` from C through stored rows to the root, concatenating their history elements root first
  and putting each inherited message in the shape C recorded
- **THEN** the result equals C's normalized, canonical history element for element

#### Scenario: A rebuild survives a parent re-linked by re-ingest

- **WHEN** B was stored as a root, C was stored as B's child, and B is then re-ingested after A was stored,
  so the surviving B row is A's child with a shorter stored body
- **THEN** rebuilding C by following `request_parent_hash` through the surviving rows still yields C's exact
  history

### Requirement: A request inherits its parent's tools

Under `sync.request-body-mode=delta`, a chat request with a parent SHALL leave `tools` out of its stored body.
Because `tools` is part of `p0`, every row carrying the parent's path has the child's `tools`, as equal JSON or
absent in both, so nothing is compared at ingest. A request whose `tools` differ from those of every stored request
its history extends finds no parent and SHALL be a root, storing its whole history and its `tools`: a change of
tools mid-conversation costs one full history, and the turns after it link to that root. A `tools` member that is
`null` or an empty array is a value like any other.

A rebuild SHALL take `tools` from the root its `request_parent_hash` chain ends at, which stores the request whole: the
row carries `tools` exactly when that root does. Every row on the chain has the same `tools`, so the chain supplies
them under the same exceptions as its history (see "Rebuild equivalence").

#### Scenario: Unchanged tools are stored once

- **WHEN** turns 1, 2 and 3 of a conversation carry the same `tools`, each extending the one before
- **THEN** turn 1's `request_body` carries `tools`, and turns 2 and 3 leave it out

#### Scenario: Changed tools start a new chain

- **WHEN** turn 2 extends turn 1's history but carries different `tools`
- **THEN** turn 2 is a root whose `request_body` carries its whole history and its own `tools`, and a turn 3 with
  those tools links to turn 2 and inherits them

#### Scenario: Explicit null tools are not taken for inherited ones

- **WHEN** turn 1 carries `"tools": [...]` and turn 2 carries `"tools": null`
- **THEN** turn 2 is a root that stores `"tools": null`, and its rebuild yields `null`, not turn 1's tools

#### Scenario: Inherited tools rebuild exactly

- **WHEN** a row that inherited `tools` is rebuilt
- **THEN** the rebuilt body's `tools` equal the ones the request was sent with

### Requirement: A parent never crosses a UTC day or a user scope

A parent SHALL be in the same daily partition (`toYYYYMMDD(request_time)`, UTC) as its child and in the same
`(project_id, user_hash)` scope. Because the scope and the day are part of `p0`, a request in
another scope or on another day can never match. The first request of a conversation on a new UTC day SHALL be a
root, so a child never outlives a parent under the daily partition TTL, and rebuilding a request never
reads another user's rows. Deployment is not part of the scope, so a user who switches deployment mid-conversation
keeps one chain; the history hash alone decides what links. Nor is the client session: it is a client-supplied
value that can be absent, change or vanish mid-conversation, and in the scope it would only cut links. Two
conversations of one user with an identical history MAY share rows, which rebuilds correctly.

A row whose `project_id` and `user_hash` are both empty has no scope: it SHALL be stored whole with no path, as a
body that is not a chat request is (see "A request body that is not a chat request is stored whole"), so such rows
of different tenants never share a chain. One of the two is enough for a scope; API-key traffic, which carries a
project and no user, chains within its project.

A rebuild reads only rows whose path equals a prefix of the rebuilt row's own history, and takes from them only
their history elements, system keys and `tools`, which the prefix hashes prove equal to the rebuilt request's own. A
rebuilt body therefore never carries another request's content, though the rows read to assemble it hold their own
top-level members (`model`, sampling parameters) and cache markers, which a rebuilding surface SHALL NOT return. A
rebuild does need every row of the chain, and a chain MAY span rows that differ in anything outside the scope and the
history, deployment included. A surface that rebuilds bodies SHALL read the chain under the reader's own access, and
SHALL report a row whose chain it cannot read in full as incomplete rather than fail the read or widen the reader's
access. A copy (see "A large request body equal to an earlier one is stored once") is read differently and to the
same effect: its rebuild reads one row carrying its body hash and returns that row's `request_body` whole, which
the hash proves equal to the copy's own body, so it too never carries another request's content.

Parent resolution SHALL consider, in order: earlier chat requests of the same flush (ordered by
`request_time`), paths this service instance has already written successfully on the current or the previous UTC
day (older paths can never be the parent of live traffic, so a backfill of past days does not displace the live
ones), then the payload table — asked once per flush, about the requests not yet resolved, and about a bounded
number of their prefixes in all, each query bounded in execution time; a request beyond that bound is a root. A path SHALL become a parent candidate only
once its row is written or is in the same insert, so a row never names a parent that was never stored.

A missing parent SHALL NOT be an error. A request whose parent was not found — it arrived before its
parent, another instance is ingesting the parent at the same time, the parent is in an unflushed batch, or
the payload-table lookup failed — SHALL be stored as a root. A failed lookup SHALL be logged and counted and
SHALL NOT fail the flush. This costs storage, never correctness.

#### Scenario: A failed lookup stores roots and keeps ingesting

- **WHEN** the payload-table lookup fails or times out during a flush
- **THEN** the requests it would have resolved are stored as roots, the batch is written, and the failure is
  counted

#### Scenario: A backfill does not displace live paths

- **WHEN** a backfill ingests chat requests of a day older than the previous UTC day
- **THEN** their paths are not remembered by the instance, and their follow-ups still link through the payload
  table

#### Scenario: A request with neither project nor user is stored whole

- **WHEN** two consecutive turns of a conversation arrive with an empty `project_id` and an empty `user_hash`
- **THEN** both rows carry their bodies as received and an all-zero `request_hash`, and neither is a parent

A re-ingested event MAY resolve a different parent than its earlier copy did (for example, its parent has
been stored in the meantime). Both copies carry the same path and rebuild to the same history, so the
`ReplacingMergeTree` collapse keeping either one is correct — for the event itself and for every row that
names its path as parent (see "Rebuild equivalence").

#### Scenario: A conversation crossing midnight starts a new chain

- **WHEN** a user's requests at 23:58 and 00:03 UTC on consecutive days are ingested, and the second
  extends the first's history
- **THEN** the second request is a root, stored complete in `request_body`

#### Scenario: A deployment switch keeps the chain

- **WHEN** a user's follow-up request goes to a different deployment than the turn before it, with the same history
  format
- **THEN** the follow-up's parent is the earlier turn

#### Scenario: Another project's identical history is not a parent

- **WHEN** two requests with identical histories and the same user hash belong to different projects
- **THEN** neither is the other's parent

#### Scenario: A changed session id keeps the chain

- **WHEN** a user's follow-up request carries a different `session.id` than the turn before it, or none
- **THEN** the follow-up's parent is still the earlier turn, since the session is not part of the scope

#### Scenario: Another user's identical history is not a parent

- **WHEN** two users of the same deployment send requests with identical histories
- **THEN** neither request is the other's parent, and each user's chain contains only that user's rows

#### Scenario: A parent in the same flush is found

- **WHEN** one flush holds two consecutive turns of a conversation, neither previously stored
- **THEN** the later turn's parent is the earlier one, and both rows are written in that flush

#### Scenario: A child ingested before its parent is a root

- **WHEN** a conversation's later turn is ingested in a flush before its earlier turn has been stored
- **THEN** the later turn is stored as a root, and storing the earlier turn afterwards does not change
  the later row

#### Scenario: A re-ingested event keeps a correct row

- **WHEN** an event first stored as a root is re-ingested after its parent has been stored
- **THEN** a deduplicated read returns one row for that `event_id`, and whichever copy it is, following
  `request_parent_hash` from it yields its history

### Requirement: Cache markers are kept per event

The service SHALL record, under `sync.request-body-mode=delta`, every `cache_control` member removed from a
chat request's history in that row's `request_cache_control`, as a JSON array of entries, each giving the index
of the history element, the location of the member inside that element, and its value verbatim.
A chat request's row with a parent SHALL carry one further entry, `{"text_blocks":[…]}`, listing the indices of the message
elements it inherits that it sent as a bare text block, empty when it sent none: the row storing such a message
MAY have sent it as the plain string, and the entry is what lets a rebuild return the shape this request sent.
`request_cache_control` SHALL be `NULL` for a request with no parent that carried no marker, and for a copy (see
"A large request body equal to an earlier one is stored once"), whose body is not a chat request. Markers SHALL belong only to
the event that carried them and SHALL NOT be inherited along a chain: a rebuild restores the row's own
markers into the assembled history and no others. `cache_control` members outside the history (for
example on `tools`) SHALL stay where they are, in the stored body or in the stored `tools` a request inherits.

Removing the markers from the hash is what lets consecutive turns link: clients move the marker to the
newest message on each turn, so the same earlier message would otherwise hash differently on every turn.

#### Scenario: A moved marker does not break the chain

- **WHEN** turn 1 carries `cache_control` on its last user message, and turn 2 repeats that message
  without it and adds two messages carrying `cache_control` on the newest
- **THEN** turn 2's parent is turn 1, its `request_body` holds only the two added messages without markers, and
  its `request_cache_control` records the one marker on its newest message, beside its text-block entry

#### Scenario: Markers are not inherited

- **WHEN** turn 2's markers are restored during a rebuild
- **THEN** the assembled request carries turn 2's own markers only, not turn 1's

#### Scenario: A root without markers stores null

- **WHEN** a chat request carrying no `cache_control` member is stored in delta form with no parent
- **THEN** its `request_cache_control` is `NULL`

#### Scenario: A row with a parent records the text blocks it inherits

- **WHEN** a chat request carrying no `cache_control` member is stored in delta form with a parent, and the
  second of its three inherited history elements is a message it sent as a bare text block
- **THEN** its `request_cache_control` is `[{"text_blocks":[1]}]`

#### Scenario: A row stored before shapes were recorded inherits its messages as stored

- **WHEN** a row with a parent carries no `text_blocks` entry and its root stored a message as a bare text block
- **THEN** its rebuild returns that message as the stored block

### Requirement: A request body that is not a chat request is stored whole

The service SHALL store a request body that is not a chat request in `request_body` exactly as it is stored
under `whole`, under every mode, with every request-delta column other than the identity columns at its default,
unless, under `whole-with-path` or `delta`, it is eligible for a body hash (see "A large request body equal to an
earlier one is stored once"). Such a
body is an MCP JSON-RPC body, an embeddings request (an `input` of strings or token arrays included), a value
that does not parse as JSON (including a body truncated at 4 MiB), a JSON object naming one member twice, a
request whose `request_time` is written with a numeric UTC offset, `+00:00` included (its text day need not be its
partition day),
or a JSON value of any other shape. Such a request SHALL never be the parent of a chat request. A record with no request body SHALL store `NULL` in `request_body` and in every request-delta
content column.

#### Scenario: An MCP body is stored whole

- **WHEN** an MCP `tools/call` request is ingested under `delta`
- **THEN** its row carries the body as received in `request_body`, and its `request_hash` is all-zero

#### Scenario: A batched embeddings request is stored whole

- **WHEN** a request body `{"model":"e","input":["chunk a","chunk b"]}` is ingested under `delta`
- **THEN** its row carries the body in `request_body`, and no request-delta column is set

#### Scenario: A truncated chat body is stored whole

- **WHEN** a chat request body cut at 4 MiB, and therefore not valid JSON, is ingested under `delta`, it holds at
  least 65,536 UTF-16 code units as stored, and no earlier request of its project, user and UTC day carried the
  same body
- **THEN** its row carries the body in `request_body` as the inline-file mode leaves it, its body hash in
  `request_hash`, and an all-zero `request_parent_hash`

### Requirement: A rebuilt request body is readable beside the stored one

The payload enrichment SHALL expose two read-only fields computed on read, beside `request_body`, under the qualified
names `dial_usage_log_payload.request_body_full` and `dial_usage_log_payload.request_body_rebuild`. They SHALL NOT be
stored: no column, ingest stage or migration is added for them, and ingest SHALL be unchanged by them.

- **`request_body_full`** (`string`, nullable) SHALL hold the row's request body as the request carried it, rebuilt
  by the rebuild equivalence of "A chat request body is stored as its new history and a parent link": the history its
  `request_parent_hash` chain supplies followed by its own message array elements, put back under the key the
  classification chose; for a row with a parent, each system key and the `tools` member of the root the chain ends
  at; and the row's own cache markers. A rebuilt body SHALL be the same JSON document the request carried — same
  members and values; key order and whitespace are not preserved — written as compact JSON. For a copy (see "A
  large request body equal to an earlier one is stored once") it SHALL instead hold the `request_body` of a row
  carrying the copy's `request_parent_hash`, byte for byte: that body is not JSON and is never re-written.
- **`request_body_rebuild`** (`enum` of `stored`, `rebuilt`, `resolvable`, `partial`; nullable) SHALL say what
  `request_body_full` holds:
  - `NULL`, with `request_body_full` `NULL`, for a row with no payload row or a `NULL` `request_body`;
  - `stored`, with `request_body_full` equal to the stored `request_body` byte for byte, for a row whose
    `request_parent_hash` is all-zero and whose `request_cache_control` is `NULL` — a body stored whole under either
    mode, a root without markers, a body that is not a chat request, a row ingested before delta storage;
  - `rebuilt`, with the rebuilt body, for a row with a parent whose chain reaches a root, a root carrying cache
    markers, or a copy whose carrier was found;
  - `resolvable`, only when `request_body_rebuild` is read without `request_body_full`, for a row that would otherwise
    be checked for `rebuilt`: its chain was found, but no body was read (see below);
  - `partial`, with `request_body_full` equal to the stored `request_body` byte for byte, for a rebuild that cannot
    be completed (see below).

A rebuild SHALL NOT turn a stored body into `NULL` and SHALL NOT fail the read: every failure below SHALL return the
stored body marked `partial`. `request_body` SHALL keep returning exactly what is stored, whatever either field
returns.

**The chain is read partition-locally, in two phases.** Every row a rebuild reads SHALL lie in the requested row's
own UTC-day partition, which is where its chain lives (see "A parent never crosses a UTC day or a user scope"); a
rebuild SHALL NOT read any other partition. The first phase SHALL resolve each requested row's chain from the
chain columns alone — no body — looking paths up in batches, seeded from the requested row's
`request_ancestor_hashes` and, where a found row's parent is still missing, from that missing path and the found
row's own `request_ancestor_hashes`, round after round until every chain reaches a root, a round finds nothing new,
or a bound below is reached. Any row carrying a path SHALL serve, since every such row yields the same history. The
second phase SHALL read the bodies of the rows the chains name, by their `event_id`, and only those: its read SHALL be
narrowed by the payload table's primary key (`event_id`) to the granules holding those rows, and SHALL filter on
`event_id` before it reads a body, so its cost follows the rows it fetches, not the size of the day. Both phases
SHALL read deduplicated — the latest version per `event_id`, deduplicated inside each partition. The walk SHALL use
the parent link of the very row whose body it reads; when a row read in the second phase no longer carries the path
or parent the first phase found (it was re-ingested between the two reads), its chain SHALL be resolved again within
the remaining rounds or returned `partial`.

A rebuild SHALL return `partial` when: a path on the chain is carried by no row of the partition (the parent was
never stored, was dropped early by part-granular expiry, or was orphaned by a re-ingest after a canonical-form, element-hashing or
inline-file setting change); a bound below is reached before the chain is complete; a rebuild statement fails or the
read's budget runs out while the rebuild is in progress; or a body on the chain does not have the shape the rebuild
expects (for example, a stored root that is not a chat request, unless it is the carrier of a copy; or a row with
an empty stored body whose parent is not such a carrier).

**Bounds.** Two settings SHALL bound the work one read spends on rebuilds:
`query.request-body-rebuild.max-rounds` (`QUERY_REQUEST_BODY_REBUILD_MAX_ROUNDS`, default `8`), the number of
first-phase lookup rounds, and `query.request-body-rebuild.max-ancestors`
(`QUERY_REQUEST_BODY_REBUILD_MAX_ANCESTORS`, default `20000`), the number of distinct ancestor rows one read may
resolve. Each SHALL be at least `1`, or startup SHALL fail naming the setting. A row whose chain is incomplete when
either is reached SHALL be returned `partial`; rows whose chains completed SHALL be returned `rebuilt`. The rebuild
statements SHALL run under the same resource settings as the read that asked for them, sharing what is left of its
wall-clock ceiling rather than being granted a new one, and SHALL run after the read's own statements (its row query
and, when requested, its total count), so a rebuild never takes the time those need — except on a streamed result
(a streamed Flight result or a streamed CSV export), below, whose row statement is still open while each group is rebuilt. A rebuild statement SHALL NOT be
issued once less than one second of that ceiling is left; the rows it would have served SHALL be returned `partial`
with reason `failed`. A failed or skipped statement SHALL make `partial` only the rows of the UTC day it served; the
rows of other days SHALL keep resolving.

On a streamed Flight result (see the flight-sql-endpoint capability, "Flight streams the completed value of a
computed field") each group of rows read from ClickHouse, and on a streamed CSV export (see the query-csv-export
capability, "CSV cells of a computed field carry its completed value") each group of rows the export reads, SHALL be
one read for these bounds and for the WARN line below: the bounds SHALL apply to each group afresh, and a group's
rebuild statements SHALL run once that group's rows have been read, while the row statement stays open, sharing what
is left of the stream's wall-clock ceiling. A group ends at its row bound (`flight.batch-rows` on Flight, 1024 on a
CSV export) or once its rows are estimated at `query.stream.group-max-bytes` (8 MiB by default), whichever comes
first, and can be larger than that estimate (see the two capabilities above). A rebuilt body does not exist when its
row is read, and it is the row's own part plus its conversation's history, so its size does not follow the stored
part: a stream projecting `request_body_full` SHALL count each row as the larger of its own size as read and the
average completed row last measured, and SHALL hold up to `query.stream.rebuilt-group-start-rows` rows (16 by
default) in a group, whatever they rebuild to, until that average has been measured; a stream projecting
`request_body_rebuild` alone SHALL do neither. The average SHALL be the latest completed group's, taken over its rows
that have a body: a row with none says nothing of what the next rows rebuild to, so a group of such rows alone SHALL
measure nothing and leave the earlier average, or the `query.stream.rebuilt-group-start-rows` limit, in force.

**Access.** The fields SHALL be `sensitive` when `request_body` or `request_cache_control` is, since the rebuilt body
returns the values of both, and SHALL therefore be visible to a caller only when it may see every sensitive column
among the two. The ancestors a rebuild reads SHALL be read under the same governance as the requested row and
SHALL never be returned as rows of their own. Because a chain stays inside one project, user and UTC day and a
rebuilt body equals what the requested row's own request carried, a rebuild SHALL disclose nothing the same row
would not disclose had it been stored whole. Restricting the ancestors a rebuild reads by deployment or model
inside a project is not part of this requirement.

**Observability.** Every completed value SHALL be counted on `query.request.rebuild.rows`, tagged `outcome`
(`stored`, `rebuilt`, `resolvable`, `partial`) and `surface` (`query` for the query surfaces, `pipeline` for the pipeline data
plane), and every `partial` value additionally on `query.request.rebuild.partial`, tagged `reason`: `missing`,
`limit`, `failed` or `invalid`. A read that returns any `partial` value SHALL log one WARN line naming the counts per
reason and the number of rounds, and never a body or a hash. A read whose rows are all `stored` SHALL issue no
rebuild statement. A read projecting `request_body_rebuild` without `request_body_full` SHALL run the first phase
only and read no body, reporting `resolvable` for every chain that phase completes, a root carrying cache markers
included; projected together, the two fields SHALL always agree, and `resolvable` SHALL NOT be reported. `resolvable`
states that the chain was found, not that its bodies rebuild: a body or marker of the wrong shape (reason `invalid`)
is detected only by a read that also projects `request_body_full`, which may return `partial` for a row the
status-only read reported `resolvable`. `rebuilt` SHALL mean only that the body was rebuilt. Every rebuild statement SHALL carry a query id of its own, never the triggering statement's: on the
query surfaces `adas-query-rebuild-{uuid}`, on a pipeline read the id the enrichment-runtime capability prescribes, and
on an untagged pipeline read `adas-pipeline-rebuild-{uuid}`; each SHALL be logged on the statement logger like the
service's other statements, its bound paths and event ids counted rather than printed.

#### Scenario: A follow-up turn reads back whole

- **WHEN** turns A, B and C of one conversation were stored under `delta` and a query projects
  `dial_usage_log_payload.request_body_full` and `dial_usage_log_payload.request_body_rebuild` for C
- **THEN** the row carries C's body as it was sent — its whole message array, A's system prompt and A's `tools`
  included — and `request_body_rebuild` is `rebuilt`
- **AND** `dial_usage_log_payload.request_body` of the same row still holds only C's new messages

#### Scenario: A body stored whole is returned unchanged

- **WHEN** a row whose `request_parent_hash` is all-zero and whose `request_cache_control` is `NULL` is read with
  `request_body_full`
- **THEN** `request_body_full` equals the stored `request_body` byte for byte, `request_body_rebuild` is `stored`, and
  no rebuild statement is issued for it

#### Scenario: A root with cache markers gets its markers back

- **WHEN** a chat request that is a root carried `cache_control` on its last message and is read with
  `request_body_full`
- **THEN** the rebuilt body carries that marker where it was sent, `request_body_rebuild` is `rebuilt`, and no
  ancestor is read

#### Scenario: A missing ancestor returns the stored delta marked partial

- **WHEN** a row's chain names a path that no row of its partition carries
- **THEN** `request_body_full` equals the stored `request_body`, `request_body_rebuild` is `partial`,
  `query.request.rebuild.partial{reason=missing}` is incremented, and the read succeeds

#### Scenario: A chain deeper than the ancestor hint is followed

- **WHEN** a row's chain has 300 ancestors, so its `request_ancestor_hashes` holds only the nearest 128
- **THEN** later rounds resolve the rest from the found rows' own hints, and the row is `rebuilt`

#### Scenario: A bound makes the row partial, not the read fail

- **WHEN** `QUERY_REQUEST_BODY_REBUILD_MAX_ROUNDS=1` and a row's chain is longer than its hint covers
- **THEN** that row is returned `partial` with its stored body, `query.request.rebuild.partial{reason=limit}` is
  incremented, and the other rows of the read are unaffected

#### Scenario: A failing rebuild statement degrades to partial

- **WHEN** a rebuild statement fails after the read's own statement succeeded
- **THEN** every row whose rebuild needed it is returned `partial` with its stored body, the reason is `failed`, and
  the response is still `200`

#### Scenario: A spent budget stops the rebuild, not the read

- **WHEN** a read's own statements leave less than one second of its wall-clock ceiling and its rows need a rebuild
- **THEN** no rebuild statement is issued, those rows are returned `partial` with their stored bodies and reason
  `failed`, and the read, its total count included, succeeds

#### Scenario: A parent re-ingested between the two phases is not mixed

- **WHEN** an ancestor's event is re-ingested between the two phases and its surviving row links to a different
  parent
- **THEN** the rebuild either follows the surviving row's link and returns `rebuilt` with the requested row's exact
  body, or returns `partial` with the stored body — never a body assembled from two versions of one event

#### Scenario: Fetching one body selects its granule, not the day

- **WHEN** a day's partition holds 100 rows whose `request_body` is 400,000 bytes each, spread over more than two
  granules of the payload table, and the second phase fetches the body of one of them
- **THEN** its plan narrows the read by a primary key condition on `event_id` itself, not on an expression of it, and
  filters on `event_id` in `PREWHERE`
- **AND** the read selects at most two of the day's granules — the one holding the row and, when the row opens a
  granule, the one before it — whatever the granule size

#### Scenario: The rebuild never leaves the row's day

- **WHEN** a page of rows from 2026-03-02 and 2026-03-03 is read with `request_body_full`
- **THEN** every rebuild statement is restricted to those two partitions, and each row's ancestors are looked up in
  its own day only

#### Scenario: An invalid bound fails startup

- **WHEN** the service starts with `QUERY_REQUEST_BODY_REBUILD_MAX_ANCESTORS=0`
- **THEN** startup fails, naming the setting

#### Scenario: A row without a payload row reads null

- **WHEN** a `dial_usage_log` row whose payload row has expired is read with both fields
- **THEN** both fields are `NULL`

#### Scenario: Each group of a streamed Flight result is one read

- **WHEN** a streamed Flight result projects `dial_usage_log_payload.request_body_full` and its rows span several
  groups
- **THEN** each group's rebuild statements run before that group is sent and after its rows were read, the bounds
  count that group's ancestors alone, and a later group's rows are not made `partial` by an earlier group's use of
  the bounds

#### Scenario: Each group of a streamed CSV export is one read

- **WHEN** a streamed CSV export projects `dial_usage_log_payload.request_body_full` and its rows span several groups
- **THEN** each group's rebuild statements run before that group's records are written and after its rows were read,
  the bounds count that group's ancestors alone, and a later group's rows are not made `partial` by an earlier
  group's use of the bounds

#### Scenario: A stream of rebuilt bodies starts small and sizes groups by the average last measured

- **WHEN** a streamed result projects `dial_usage_log_payload.request_body_full` over rows whose rebuilt bodies are
  each about a thousand times their stored delta, with `query.stream.*` at its defaults
- **THEN** the first group holds up to 16 rows, each later group holds about as many rows as the previous group's
  average rebuilt row fits in 8 MiB, and every row arrives complete and in order

#### Scenario: Delta rows after rows stored whole stay in small groups

- **WHEN** a streamed result projects `dial_usage_log_payload.request_body_full`, its first group's rows are stored
  whole and rebuild to what they store, and the delta rows after them are small but rebuild to as much as those
- **THEN** the groups of delta rows hold about as many rows as the first group's average row fits in
  `query.stream.group-max-bytes`, not the row bound

#### Scenario: A group of rows with no body measures nothing

- **WHEN** a streamed result projects `dial_usage_log_payload.request_body_full`, the rows of its first group have no
  body, and the rows after them are small deltas that rebuild large
- **THEN** the group after the first holds up to `query.stream.rebuilt-group-start-rows` rows as well, and only the
  groups after that one are sized by its average rebuilt row

#### Scenario: A group of rows with no body keeps the earlier average

- **WHEN** a streamed result projects `dial_usage_log_payload.request_body_full`, its first group's rows rebuild large,
  the rows of the next group have no body, and the rows after them are small deltas that rebuild as large
- **THEN** the delta rows are still counted at the first group's average rebuilt row and stay in small groups, not the
  row bound

#### Scenario: Configured group sizes replace the defaults

- **WHEN** `QUERY_STREAM_GROUP_MAX_BYTES` and `QUERY_STREAM_REBUILT_GROUP_START_ROWS` are set below their defaults and
  a streamed result projects `dial_usage_log_payload.request_body_full`
- **THEN** its first group holds up to the configured start rows, and its groups end once their rows are estimated at
  the configured size, as the groups of a streamed result projecting no rebuilt body do

### Requirement: Pipelines binding the stored body are re-pointed before delta storage is enabled

`request_body` SHALL keep its meaning on every surface, so enabling `SYNC_REQUEST_BODY_MODE=delta` changes what
every existing reader of `dial_usage_log_payload.request_body` receives for a later chat turn, and for a copy (see
"A large request body equal to an earlier one is stored once"), whose `request_body` is the empty string. The
upgrade notes of the release that introduces copies SHALL say so, for deployments already running `delta`, and SHALL
say that an instance of an earlier release re-ingesting a carrier removes its hash, so a whole UTC day is
re-ingested on one release, and that an earlier release reads every copy as `partial` with an empty body, so a
deployment holding copies rolls back to `whole-with-path` on the release that introduces them, not to an earlier
release. The release notes for
the request-delta storage SHALL tell operators to re-point every pipeline whose `transform.inputs` binds
`dial_usage_log_payload.request_body`, and every saved query or other consumer that needs a turn's whole request, to
`dial_usage_log_payload.request_body_full` before enabling `delta`. ADAS SHALL NOT rewrite a stored pipeline or
saved query to do so.

#### Scenario: The upgrade notes name the replacement field

- **WHEN** an operator reads the release notes' row for request-delta storage
- **THEN** it names `dial_usage_log_payload.request_body_full` as the field to bind before enabling `delta`

#### Scenario: The upgrade notes name the empty body of a copy

- **WHEN** an operator running `delta` reads the upgrade notes of the release that introduces copies
- **THEN** they say that a repeated large non-JSON request body is stored with an empty `request_body`, name
  `dial_usage_log_payload.request_body_full` as the field that returns it, say that a UTC day holding copies
  is re-ingested whole, on one release, and name `whole-with-path` on that release as the rollback

### Requirement: A value that fails to coerce to its column's kind is counted and falls back like an absent one

The service SHALL read a present source value as its column's extraction kind strictly. A value the kind cannot
represent SHALL NOT be replaced by an invented value. A present value means one that is neither missing nor
JSON `null`.

| Kind            | Accepts                                                                                                                         |
|-----------------|---------------------------------------------------------------------------------------------------------------------------------|
| `long`          | An integral number that fits a signed 64-bit integer, or text whose trimmed form parses as one.                                 |
| `double`        | A number, or text whose trimmed form parses as a decimal; the producer's decimal value is preserved exactly.                    |
| `bool`          | `true` or `false`; the number `0` or `1`; the text `true`, `false`, `0` or `1` in any case, trimmed.                             |
| `array<string>` | An array. A scalar element is read as its text; an object or array element is read as its JSON text, as the `string` kind does. |
| `string`        | Any value. A scalar is read as its text; an object or array is read as its JSON text.                                           |
| `object`        | A JSON object, carried as it is.                                                                                                |

Blank text, meaning text that is empty after trimming, SHALL be **absent** for every kind other than `string`. It takes
the column's absent/blank fallback and is not a coercion failure.

Reading a number SHALL fail rather than spend unbounded work, or yield a value the column cannot store:
- text longer than 100 characters, after trimming, SHALL NOT be parsed as a number;
- a decimal whose exponent is wider than 76 digits either way SHALL NOT be read, because that is beyond the
  widest ClickHouse `Decimal`;
- a number that is not finite, such as `1e400`, SHALL NOT be read either.

Each of these is a coercion failure of that field alone. It SHALL NOT fail the record or the blob.

Any other present value is a **coercion failure**. Examples:
- a fractional number, a boolean, an object or an out-of-range number for `long`;
- unparseable text for `long` or `double`;
- any other number or text for `bool`;
- a scalar or an object for `array<string>`;
- a scalar or an array for `object`, since a ClickHouse `JSON` column refuses it and the refusal would fail the insert
  of every row of its blob.

A coercion failure SHALL take the column's absent/blank fallback: the configured default; otherwise `null` if
the column is nullable; otherwise the kind's zero value. A nullable column therefore records the value as
missing rather than as a false zero. A non-nullable column still inserts safely.

The kind decides what is read, not the column's storage type. A `long` value within the signed 64-bit range is
read even when the target column is narrower, for example `UInt16`. Out-of-range values are left to the table's
own type.

The derivers that read a number or a boolean from a present value SHALL apply the same rule and SHALL report a
failure to the mapping rather than their own fallback:
- `json-extract-uint`, which also refuses a negative number, since it fills unsigned columns;
- the HTTP-success predicate, for its `response.status` read;
- the rate normalizer, for a value that is neither a boolean, an integer, text that parses as one, nor blank
  text.

A deriver reading several sources takes the first source in which the value is present. When that value is
unreadable, it is a failure, and later sources SHALL NOT be tried, just as a readable value in an earlier source
wins over a later one.

A failure SHALL then be counted and fall back against the derived column, as for a mapped column. A deriver's
documented result for an **absent** value is unchanged. A failure is only a present value that cannot be read.
For example, the HTTP-success predicate still yields `false` for an absent status, and the length and
byte-count derivers still yield `0`.

Every coercion failure SHALL increment the counter `sync.values.coercion.failures`, tagged by `table`,
`column` and `kind`. It is attributed to the target table and column rather than to the ingest path, like the
inline-file counters, because every path writes through the same mapping.

The counter SHALL be the alerting signal for values lost this way: a coercion failure is not recorded in the failure
ledger and its blob is not parked, so an increase of `sync.values.coercion.failures` on any series means rows were
stored with a fallback in place of a producer value. It resets when the service restarts, so an alert SHALL compare
increases over a window rather than the counter's value.

The service SHALL also log a coercion failure at WARN, naming the table, the column, the kind, the JSON type of
the producer value and the blob. For a failure a deriver reported, it names `DERIVED` instead of the JSON type,
since the deriver read the value inside its sources. It SHALL write at most one such line per table and column per minute. The
first line after a quiet period SHALL carry the number of failures not logged since the previous line. The log
SHALL NOT include the value itself, since a field mapped as a number can carry arbitrary producer text.

Values are read this way for rows ingested from when the service runs it. Rows already stored keep the values
the earlier lenient reading gave them, and an operator backfill that includes already-ingested blobs applies
the strict reading to a range.

#### Scenario: Unreadable text in a nullable long column is stored as null

- **WHEN** a record's `token_usage.prompt_tokens` is the text `"abc"` and `prompt_tokens` is a nullable `long`
  column with no default
- **THEN** the row stores `null` for `prompt_tokens`, and `sync.values.coercion.failures{table=dial_usage_log,
  column=prompt_tokens, kind=long}` is incremented by one

#### Scenario: A fractional number is not truncated into a long column

- **WHEN** a record's `operation_duration_ms` is `12.7` and the column is a non-nullable `long` with no
  default
- **THEN** the row stores `0`, the kind's zero, rather than `12`, and the coercion failure is counted

#### Scenario: Numeric text is read as a number

- **WHEN** a record's `token_usage.total_tokens` is the text `" 42 "`
- **THEN** the row stores `42` and nothing is counted

#### Scenario: Blank text is absent, not a failure

- **WHEN** a record's `token_usage.total_tokens` is the text `""` and the column is nullable
- **THEN** the row stores `null` and the coercion-failure counter is not incremented

#### Scenario: A decimal price given as text keeps its precision

- **WHEN** a record's `token_usage.price` is the text `"0.000123"`
- **THEN** the row stores exactly `0.000123`, and nothing is counted

#### Scenario: An unreadable boolean is counted

- **WHEN** a `bool` column's source value is the text `"yes"`
- **THEN** the column takes its fallback and the coercion failure is counted, rather than the value being
  stored as `false` silently

#### Scenario: Structured array elements keep their content

- **WHEN** an `array<string>` column's source is `["a", {"k": 1}]`
- **THEN** the row stores the list `a`, `{"k":1}`, rather than `a` and an empty string

#### Scenario: A scalar for an array column is counted

- **WHEN** an `array<string>` column's source value is the text `"a"`
- **THEN** the column takes its fallback and the coercion failure is counted

#### Scenario: A value that is not an object for an object column is counted

- **WHEN** an `object` column's source value is the number `300`, the array `[{"1h": 1}]` or the boolean `true`
- **THEN** the column takes its fallback, the empty object `{}` for a column with no default, and the coercion failure
  is counted, rather than the value reaching ClickHouse and failing the blob's insert

#### Scenario: Blank text for an object column is absent

- **WHEN** an `object` column's source value is the text `" "`
- **THEN** the column stores `{}` and the coercion-failure counter is not incremented

#### Scenario: An unreadable number in a deriver is counted against the derived column

- **WHEN** the value at `usage.completion_tokens_details.reasoning_tokens` that `json-extract-uint` reads for
  `reasoning_tokens` is the text `"n/a"`
- **THEN** `reasoning_tokens` takes its fallback rather than `0` from the deriver, and
  `sync.values.coercion.failures{column=reasoning_tokens, kind=long}` is incremented

#### Scenario: An absent deriver input is not a failure

- **WHEN** a record has no `response.status`
- **THEN** `success` is `false` as before, and nothing is counted

#### Scenario: Repeated failures are logged once per minute per column

- **WHEN** one thousand records in a minute carry unreadable text in `prompt_tokens`
- **THEN** one WARN line names the table, column, kind, JSON type and blob without the value, the counter
  increases by one thousand, and the next line for that column after the minute reports how many were not
  logged

#### Scenario: A coercion failure is visible to an alert, not in the failure ledger

- **WHEN** a record's `token_usage.prompt_tokens` is the text `"abc"`
- **THEN** `sync.values.coercion.failures{table=dial_usage_log, column=prompt_tokens, kind=long}` increases, no failure
  is recorded in the failure ledger, and the blob is recorded as ingested

### Requirement: A large request body equal to an earlier one is stored once

A request body SHALL be **eligible for a body hash** when it is not JSON (a body truncated at 4 MiB and a
multipart upload are such bodies), holds at least 65,536 UTF-16 code units as ingest is about to store it, that
is, after the inline-file rewrite, its row has a project or a user, and its `request_time` is a date and time
written without a UTC offset or with `Z`; a time written with a numeric offset, `+00:00` included, is not eligible. A body is JSON when it is one syntactically valid JSON value with nothing
but whitespace around it, however
deeply nested, however long its numbers and strings, and whether or not an object names a member twice. A body
nested too deeply for ingest to read to its end SHALL be treated as JSON. A client whose conversation has outgrown the 4 MiB body
limit sends the same cut text on every later turn, so such bodies repeat exactly. A body that is JSON SHALL NOT be
eligible, whatever its size and shape, a JSON object naming one member twice included: its top-level members stay
readable from `request_body` on every row. Its **body hash** SHALL be a 128-bit hash of the project, the user, the UTC day of
`request_time` and the body text exactly as ingest is about to store it, that is, after the inline-file rewrite.
The body hash SHALL be computed under a seed of its own, apart from the chat prefix hashes. A chat request's parent
is always a prefix hash of its own history, which no body hash equals, so a chat request never takes a carrier as
its parent.

Under `whole-with-path`, an eligible row SHALL carry its body hash in `request_hash` and its body whole.

Under `delta`, an eligible row SHALL be stored as one of:

- a **carrier**: `request_body` whole, `request_hash` = its body hash, every other request-delta column except
  the identity columns at its default;
- a **copy**: `request_body` the empty string, `request_parent_hash` = its body hash, `request_ancestor_hashes`
  holding that hash alone, an all-zero `request_hash` and a `NULL` `request_cache_control`.

A row SHALL be a copy only when a carrier of its body hash with a strictly earlier `request_time`, compared as
instants at millisecond precision, is in the same insert or stored in the payload table; otherwise it SHALL be a
carrier. Only a row holding the body therefore carries the hash, and the earliest request with a given body is a
carrier however often its event is re-ingested, so a re-ingested carrier never becomes a copy of itself. Two
requests with equal bodies and equal `request_time` SHALL both be carriers. A stored carrier SHALL count only when
the current version of its row carries the hash: a row version that a re-ingest has since replaced SHALL NOT make
a copy, and neither SHALL the stored row of an event that is in the same insert, which that insert replaces. A
row with no carrier in its insert SHALL be a carrier whenever the lookup returns no stored one, for example
because only another instance's concurrent insert holds it, the lookup's bound on hashes per flush is reached, or
the lookup fails, or is not issued because the flush's lookup for chat parents failed. A failed lookup SHALL be logged and counted and SHALL NOT fail the insert. Each of these costs storage only. When a
batch is inserted in parts, a copy whose carrier lies in another part SHALL be stored as a carrier instead, so no
stored copy names a carrier that a refused part kept out of the table.

`dial_usage_log_payload.request_body_full` SHALL return, for a copy, the `request_body` of a row carrying its
parent hash byte for byte, with `request_body_rebuild` = `rebuilt` (`resolvable` when read without the body),
read through the same two phases, bounds and partition as any other rebuild. When no row of the partition carries
the hash, it SHALL return the stored empty body marked `partial` with reason `missing`. `request_body` SHALL keep
returning the stored empty string.

A copy holds none of its body, so it depends on its carrier more than a chat child does on its parent. What
"Rebuild equivalence" promises of a parent's path, that a row carrying it exists while the child does, holds for a
body hash only outside the cases below, which are an operator's to avoid. Re-ingesting a carrier gives its row another hash after a change
of `sync.inline-files-drop-truncated` or `sync.inline-files-max-size`, and no hash at all under `whole`, with
`request_body` left out of ingest (see "Sensitive columns can be excluded from ingest"), or on a release that predates body hashes or that changes which bodies
are eligible or how the hash is computed; a copy not re-ingested with it then names a hash no row carries. A carrier whose hash is removed between the lookup that found it and the insert
of its copy, and a carrier seen on a replica that has not yet received its replacement, orphan a copy the same
way. Re-ingesting whole UTC days under one configuration and release restores every copy of those days. As for a chat parent,
part-granular expiry MAY drop a carrier before its copy in the last day of a day's retention.

#### Scenario: A repeated truncated body is stored once

- **WHEN** a body of 70,000 characters that is not valid JSON is ingested under `delta` at `10:00:00.000`, and the
  same body arrives from the same project and user at `10:00:05.000` on the same UTC day
- **THEN** the first row carries the body and its body hash in `request_hash`, and the second carries an empty
  `request_body`, that hash in `request_parent_hash` and as the only element of `request_ancestor_hashes`, and an
  all-zero `request_hash`

#### Scenario: Equal bodies in one insert are stored once

- **WHEN** two requests of one project and user with equal eligible bodies, `request_time` `10:00:00.000` and
  `10:00:05.000`, are ingested in one batch that is inserted whole
- **THEN** the earlier row is a carrier and the later one a copy

#### Scenario: A body exactly at the size bound is hashed

- **WHEN** a body of exactly 65,536 UTF-16 code units that is not JSON is ingested under `delta`, and a body one
  unit shorter that is not JSON is ingested too
- **THEN** the first row carries its body hash in `request_hash`, and the second an all-zero `request_hash`

#### Scenario: The size is measured on the body as stored

- **WHEN** a truncated body holds 70,000 characters as received and 40,000 once the inline-file rewrite has
  removed a file from it
- **THEN** its row carries the rewritten body and an all-zero `request_hash`

#### Scenario: A body with neither project nor user is not hashed

- **WHEN** two equal eligible-sized bodies that are not JSON arrive with an empty `project_id` and an empty
  `user_hash`
- **THEN** both rows carry the body and an all-zero `request_hash`

#### Scenario: A request time with a UTC offset is not hashed

- **WHEN** an eligible-sized body that is not JSON arrives with a `request_time` carrying the offset `+02:00`
- **THEN** its row carries the body and an all-zero `request_hash`

#### Scenario: A carrier replaced by the same insert does not make a copy

- **WHEN** a carrier is stored, an inline-file setting changes, and one batch then carries that carrier's event,
  whose body now differs, together with a new request whose body equals the carrier's stored one
- **THEN** the new request's row holds its body and is a carrier

#### Scenario: A copy reads back whole

- **WHEN** a query projects `dial_usage_log_payload.request_body_full` and `request_body_rebuild` for a copy whose
  carrier is stored
- **THEN** the row carries the carrier's body byte for byte and `rebuilt`

#### Scenario: A copy whose carrier is gone is partial

- **WHEN** a copy is read and no row of its partition carries its parent hash
- **THEN** `request_body_full` is the empty string, `request_body_rebuild` is `partial`, and the value is counted
  with reason `missing`

#### Scenario: A copy read without its body is resolvable

- **WHEN** a query projects `request_body_rebuild` without `request_body_full` for a copy whose carrier is stored
- **THEN** the row carries `resolvable`, and no body is read

#### Scenario: A failed lookup stores a carrier

- **WHEN** an eligible body is ingested, no row of its insert carries its hash, and the payload-table lookup fails
- **THEN** its row holds the body and its hash, the batch is written, and the failure is counted

#### Scenario: A replaced row version is not a carrier

- **WHEN** a carrier was stored, its event was re-ingested under `whole` so that its current row carries no hash,
  the replaced version is still on disk, and an equal body is then ingested under `delta`
- **THEN** the new row holds the body and is a carrier

#### Scenario: Valid JSON beyond a parser's usual limits is not hashed

- **WHEN** two equal bodies of 70,000 characters, each one valid JSON array nested 2,000 levels deep, are
  ingested under `delta`
- **THEN** both rows carry the body and an all-zero `request_hash`

#### Scenario: A body nested too deeply to read is treated as JSON

- **WHEN** two equal bodies, each 100,001 `[` characters, are ingested under `delta`
- **THEN** both rows carry the body and an all-zero `request_hash`

#### Scenario: An earlier request arriving later becomes the carrier's peer

- **WHEN** a carrier with `request_time` `10:00:05.000` is stored, and a request with an equal body and
  `request_time` `10:00:00.000` is ingested afterwards
- **THEN** the new row is a carrier, and both rows hold the body

#### Scenario: A JSON object naming a member twice is not hashed

- **WHEN** two equal bodies of 70,000 characters, each a JSON object naming one member twice, are ingested under
  `delta`
- **THEN** both rows carry the body and an all-zero `request_hash`

#### Scenario: A body below the size bound is not hashed

- **WHEN** two equal bodies of 1,000 characters that are not JSON are ingested under `delta`
- **THEN** both rows carry the body and an all-zero `request_hash`

#### Scenario: A large JSON body is not hashed

- **WHEN** two equal MCP `tools/call` bodies of 70,000 characters, each valid JSON, are ingested under `delta`
- **THEN** both rows carry the body and an all-zero `request_hash`

#### Scenario: An equal body of another user, project or day is not a copy

- **WHEN** a body equal to a stored carrier's arrives from another user, another project, or on another UTC day
- **THEN** its row is a carrier with a different body hash

#### Scenario: A re-ingested carrier stays a carrier

- **WHEN** a carrier and its copy are stored and the carrier's event is ingested again
- **THEN** the surviving carrier row still holds the body and the hash, and the copy still reads back whole

#### Scenario: Equal bodies at the same instant are both carriers

- **WHEN** two requests with equal eligible bodies and equal `request_time` are ingested
- **THEN** both rows hold the body

#### Scenario: whole-with-path stamps an eligible body with its hash

- **WHEN** an eligible body is ingested under `whole-with-path`, and under `delta` the same body arrives later
- **THEN** the first row holds the body and its body hash, and the second is a copy of it

#### Scenario: A copy split from its carrier is stored whole

- **WHEN** a carrier and its copy are prepared in one batch that is then inserted in two parts, one row in each
- **THEN** both rows hold the body, each with the body hash in `request_hash` and an all-zero
  `request_parent_hash`

#### Scenario: A failed chat lookup stores the flush's bodies whole

- **WHEN** a flush carries a chat request and an eligible body, and the payload-table lookup for the chat request's
  parent fails
- **THEN** the eligible body's row holds the body and its hash, and the table is not asked about its hash

### Requirement: Reported spending limits are persisted

The service SHALL persist the spending-limits check a producer reports for a request, verbatim, in six columns of
`dial_usage_log`: `spending_limits_mode`, `budget_cost_object`, `budget_outcome`, `budget_policy`,
`budget_assignment` and `budget_package`. It SHALL NOT reject a mode or an outcome it does not know.

#### Scenario: A request paid by an assigned budget

- **WHEN** a record reports `spending_limits` with `mode` `enforce`, `cost_object` `project-a`, `outcome` `paid`,
  `policy` `engineering-pro` and `assignment` `project-a/a1`
- **THEN** the ingested row's `spending_limits_mode` is `enforce`, its `budget_cost_object` is `project-a`, its
  `budget_outcome` is `paid`, its `budget_policy` is `engineering-pro` and its `budget_assignment` is `project-a/a1`

#### Scenario: An unrecognized mode or outcome

- **WHEN** a record reports a `mode` other than `off`, `shadow` or `enforce`, or an `outcome` other than `paid`,
  `no_budget` or `exhausted`
- **THEN** the ingested row stores each value as reported, and the record is not rejected

### Requirement: Absent spending-limit fields read NULL

All six spending-limit columns SHALL be `Nullable`. A record that carries no spending-limits object, which the producer
omits on every row but a model call whose limits it checked (a row that is not a model's, a pass whose limits it does
not check, an API key caller while the mode is `off`, and an API key caller of a producer that checks token callers
only), SHALL store NULL in all six and SHALL be ingested normally. The producer checks a token caller's model call in
every mode and an API key caller's while the mode is `shadow` or `enforce`, so a mode of `off` comes from a token caller
only. The service SHALL NOT tell a token caller from an API key caller: a record that reports the object stores it
whichever kind of caller made the call. A record that reports some fields SHALL store those and NULL for the rest, and
a blank value SHALL be stored as NULL, like an absent one.

#### Scenario: A request paid by a policy that applies by itself

- **WHEN** a record reports `spending_limits` with `cost_object` `ORG`, `outcome` `paid` and `policy`
  `ORG/personal` and no `assignment`
- **THEN** the ingested row's `budget_policy` is `ORG/personal` and its `budget_assignment` is NULL

#### Scenario: Every budget used up in shadow mode

- **WHEN** a record reports `spending_limits` with `mode` `shadow`, `cost_object` `project-a` and `outcome`
  `exhausted`
- **THEN** the ingested row's `budget_outcome` is `exhausted`, and its `budget_policy` and `budget_assignment` are NULL

#### Scenario: Spending limits off

- **WHEN** a record reports `spending_limits` with `mode` `off` only
- **THEN** the ingested row's `spending_limits_mode` is `off` and the other five columns are NULL

#### Scenario: A request budgets did not apply to

- **WHEN** a record carries no `spending_limits`
- **THEN** the ingested row's six spending-limit columns are NULL, and the row is ingested normally

#### Scenario: A blank field reads as absent

- **WHEN** a record reports `spending_limits` with an empty `policy`
- **THEN** the ingested row's `budget_policy` is NULL

#### Scenario: Rows ingested before the columns existed

- **WHEN** a spending-limit column is added to a table that already holds rows
- **THEN** those rows read NULL in that column until their source blobs are re-ingested

### Requirement: Reported budget package is persisted

`budget_package` SHALL hold `spending_limits.package` as the producer reports it: the package through which the budget
that paid, or the budget or cap behind an `exhausted` outcome, covers the call. The service SHALL NOT derive it from
`budget_policy`, `deployment` or any other field, and SHALL store a reported package whatever the outcome. An absent
or blank value SHALL be stored as NULL.

#### Scenario: A budget pays through a package

- **WHEN** a record reports `spending_limits` with `mode` `enforce`, `cost_object` `project-a`, `outcome` `paid`,
  `package` `engineering`, `policy` `engineering-pro` and `assignment` `project-a/a1`
- **THEN** the ingested row's `budget_package` is `engineering`, its `budget_policy` is `engineering-pro` and its
  `budget_assignment` is `project-a/a1`

#### Scenario: A refusal by a used-up budget or cap

- **WHEN** a record reports `response.status` `429` and `spending_limits` with `mode` `enforce`, `cost_object`
  `project-a`, `outcome` `exhausted` and `package` `engineering`
- **THEN** the ingested row's `budget_outcome` is `exhausted`, its `budget_package` is `engineering`, and its
  `budget_policy` and `budget_assignment` are NULL

#### Scenario: A used-up budget in shadow mode

- **WHEN** a record reports `spending_limits` with `mode` `shadow`, `outcome` `exhausted` and `package` `engineering`
- **THEN** the ingested row's `budget_package` is `engineering`

#### Scenario: The budget covers the call without a package

- **WHEN** a record reports `spending_limits` with `outcome` `paid` and `policy` `ORG/personal` and no `package`
- **THEN** the ingested row's `budget_policy` is `ORG/personal` and its `budget_package` is NULL

#### Scenario: A blank package

- **WHEN** a record reports `spending_limits` with an empty `package`
- **THEN** the ingested row's `budget_package` is NULL

#### Scenario: A package is written whatever the sensitive-column setting

- **WHEN** `sync.sensitive-columns` is `none` and a record reports `spending_limits` with `package` `engineering` and
  `policy` `engineering-pro`
- **THEN** the ingested row's `budget_package` is `engineering` and its `budget_policy` is NULL

### Requirement: The budget cost object is the producer's

`budget_cost_object` SHALL hold the cost object the producer reports and SHALL NOT be derived from `project_id`. The
two can differ: when the caller's token carries no project, `project_id` is empty while the producer charges a
default cost object.

#### Scenario: The cost object is not taken from the project

- **WHEN** a record reports an empty `project.id` and `spending_limits` with `cost_object` `ORG`
- **THEN** the ingested row's `project_id` is empty and its `budget_cost_object` is `ORG`

### Requirement: Reported cost object is persisted

The service SHALL persist the cost object a producer reports in the record's top-level `cost_object` object, verbatim,
in two `Nullable` columns of `dial_usage_log`: `cost_object_id` SHALL hold `cost_object.id` and `cost_object_source`
SHALL hold `cost_object.source`. It is the cost object of the caller that started the call chain, which the producer
reports on every row of the request, model and non-model rows alike, whatever its spending-limits mode. The source is
`claim` (the token's claim at the identity provider's cost object path), `key` (the cost object of the API key's budget
binding, else the key's project), `header` (named by the root request's `X-DIAL-COST-OBJECT` or `X-DIAL-BUDGET`
header) or `default` (the producer's default cost object, for a caller with no project of its own). The service SHALL
store any other source as reported and SHALL NOT reject the record. Neither column SHALL be derived from `project_id`,
from `budget_cost_object` or from each other, and each column SHALL be filled independently of the spending-limits
columns.

A record without the `cost_object` object, which a producer predating it writes, as does a producer for the row of a
background job that started before the producer was upgraded, SHALL store NULL in both columns and SHALL be ingested
normally. A record whose object carries no `source` SHALL store its `id` and NULL in `cost_object_source`. A blank
value SHALL be stored as NULL, like an absent one.

#### Scenario: An API key caller with spending limits off

- **WHEN** a record carries no `spending_limits`, as the producer writes for an API key caller while the mode is `off`,
  and reports `cost_object` with `id` `project-a` and `source` `key`
- **THEN** the ingested row's `spending_limits_mode` and `budget_cost_object` are NULL, its `cost_object_id` is
  `project-a` and its
  `cost_object_source` is `key`

#### Scenario: A caller without a project

- **WHEN** a record reports an empty `project.id` and `cost_object` with `id` `ORG` and `source` `default`
- **THEN** the ingested row's `project_id` is empty, its `cost_object_id` is `ORG` and its `cost_object_source` is
  `default`

#### Scenario: Each column holds its own field

- **WHEN** a record reports `project.id` `project-a`, `spending_limits` with `cost_object` `project-b`, and
  `cost_object` with `id` `project-c` and `source` `header`
- **THEN** the ingested row's `project_id` is `project-a`, its `budget_cost_object` is `project-b`, its
  `cost_object_id` is `project-c` and its `cost_object_source` is `header`

#### Scenario: An unrecognized source

- **WHEN** a record reports `cost_object` with a `source` other than `claim`, `key`, `header` or `default`
- **THEN** the ingested row stores the source as reported in `cost_object_source`, and the record is not rejected

#### Scenario: A cost object without a source

- **WHEN** a record reports `cost_object` with `id` `project-a` and no `source`
- **THEN** the ingested row's `cost_object_id` is `project-a` and its `cost_object_source` is NULL

#### Scenario: A record without a cost object

- **WHEN** a record with `project.id` `project-a` carries no `cost_object`
- **THEN** the ingested row's `cost_object_id` and `cost_object_source` are NULL, not taken from `project_id`, and the
  row is ingested normally

#### Scenario: A blank cost object reads as absent

- **WHEN** a record reports `cost_object` with an empty `id` and an empty `source`
- **THEN** the ingested row's `cost_object_id` and `cost_object_source` are NULL

#### Scenario: Rows ingested before the cost object columns existed

- **WHEN** `cost_object_id` and `cost_object_source` are added to a table that already holds rows
- **THEN** those rows read NULL in both columns until their source blobs are re-ingested

### Requirement: Reported root deployment is persisted

The service SHALL persist the root deployment a producer reports for a record, verbatim, in the `root_deployment`
column of `dial_usage_log`. The producer reports the deployment or route the client called in the request that
started the chain, and every record of one request carries the same value, so a consumer groups a request's spend
by what the user called by grouping on this column and summing `deployment_price`. The service SHALL NOT normalize,
lower-case or resolve the value against any configuration, and SHALL NOT combine it with `deployment`,
`parent_deployment` or the route columns into a derived key.

#### Scenario: A model reached through an alias and a router

- **WHEN** a record reports `deployment` `m`, `parent_deployment` `channel`, `root_deployment` `tier` and
  `execution_path` `["tier", "r1", "channel", "m"]`
- **THEN** the ingested row's `root_deployment` is `tier`, its `deployment` is `m` and its `parent_deployment` is
  `channel`

#### Scenario: A call an interceptor makes

- **WHEN** a record reports `deployment` `guard`, `parent_deployment` `i1`, `root_deployment` `m` and
  `execution_path` `["i1", "i1", "guard"]`
- **THEN** the ingested row's `root_deployment` is `m`, a value its `execution_path` does not contain

#### Scenario: A route the client called

- **WHEN** a record reports `route_name` `vector-store` and `root_deployment` `vector-store`
- **THEN** the ingested row's `route_name` and `root_deployment` are both `vector-store`

#### Scenario: An application's call to an unknown deployment

- **WHEN** a record carries no `deployment` and reports `root_deployment` `my-app`
- **THEN** the ingested row's `root_deployment` is `my-app`

### Requirement: An absent root deployment reads NULL

A record that carries no `root_deployment` SHALL store NULL in the column, which is `Nullable`, and SHALL be
ingested normally. The producer omits the field when it answered the client's own call before resolving the
deployment or route, when the producer predates the field, and when a producer version that predates it minted the
call's key. A blank value SHALL be stored as NULL, like an absent one. The service SHALL NOT fill an absent value from `execution_path`, `parent_deployment` or `deployment`, at
ingest or for rows already stored: with an interceptor the path starts with the interceptor, so such a value would
name the wrong deployment.

#### Scenario: A record without a root deployment

- **WHEN** a record carries no `root_deployment`
- **THEN** the ingested row's `root_deployment` is NULL, and the row is ingested normally

#### Scenario: The root is not taken from the call path

- **WHEN** a record carries no `root_deployment` and reports `execution_path` `["i1", "m"]` and `deployment` `m`
- **THEN** the ingested row's `root_deployment` is NULL

#### Scenario: A blank root deployment reads as absent

- **WHEN** a record reports `root_deployment` as an empty string
- **THEN** the ingested row's `root_deployment` is NULL

#### Scenario: Rows ingested before the column existed

- **WHEN** the `root_deployment` column is added to a table that already holds rows
- **THEN** those rows read NULL in the column until their source blobs are re-ingested

### Requirement: Reported upstream id is persisted

The service SHALL persist the id of the model upstream the producer reports for a request, from `response.upstream_id`,
in the `response_upstream_id` column of `dial_usage_log`. It SHALL store the reported value verbatim and SHALL NOT
normalize it, resolve it against any configuration, or derive it from `response_upstream_uri`. `response_upstream_uri`
SHALL stay the reported `response.upstream_uri`.

The column is `Nullable`. A record that carries no `response.upstream_id`, which the producer emits for an upstream
with no id, a deployment without upstreams, a router's own record of a decided request and a feature call, SHALL store
NULL and SHALL be ingested normally rather than dropped. A blank value is stored as NULL, like an absent one. NULL is
therefore the "no upstream id reported" signal, so it never collides with a reported value.

A request the producer sends to a translator carries the id of the upstream it chose for that request although the
translator answers it, and the translator's call back is a separate record naming the upstream that answered. The
service SHALL store each record as reported and SHALL NOT merge them.

#### Scenario: An upstream with an endpoint and an id

- **WHEN** a record reports `response.upstream_uri` `http://up-a/v1` and `response.upstream_id` `a`
- **THEN** the ingested row's `response_upstream_uri` is `http://up-a/v1` and its `response_upstream_id` is `a`

#### Scenario: An upstream with an id and no endpoint

- **WHEN** a record reports `response.upstream_id` `b` and no `response.upstream_uri`
- **THEN** the ingested row's `response_upstream_id` is `b` and its `response_upstream_uri` is NULL

#### Scenario: An upstream with an endpoint and no id

- **WHEN** a record reports `response.upstream_uri` `http://up-a/v1` and no `response.upstream_id`
- **THEN** the ingested row's `response_upstream_uri` is `http://up-a/v1` and its `response_upstream_id` is NULL

#### Scenario: A record that names no upstream

- **WHEN** a record carries neither `response.upstream_uri` nor `response.upstream_id`
- **THEN** the ingested row's `response_upstream_uri` and `response_upstream_id` are both NULL, and the row is
  ingested normally

#### Scenario: A blank id reads as absent

- **WHEN** a record reports `response.upstream_id` as an empty string
- **THEN** the ingested row's `response_upstream_id` is NULL

#### Scenario: An id is stored as reported

- **WHEN** a record reports `response.upstream_id` `Region-1/Primary`
- **THEN** the ingested row's `response_upstream_id` is `Region-1/Primary`

#### Scenario: A pass sent to a translator and the call back

- **WHEN** one request yields a record naming upstream `a`, which was sent to a translator, and a child record whose
  `trace.core_parent_span_id` is the first record's `trace.core_span_id`, naming upstream `b`
- **THEN** the two ingested rows have `response_upstream_id` `a` and `b`

#### Scenario: Rows ingested before the column existed

- **WHEN** `response_upstream_id` is added to a table that already holds rows
- **THEN** those rows read NULL in it until their source blobs are re-ingested

### Requirement: A record for a failed request ingests like any record

A record the producer writes for an error answer it gives itself, or for a stream that breaks after its headers, SHALL
be ingested by the same mapping as any record into `dial_usage_log`. It SHALL NOT be dropped for lacking a field that
the producer omits on such a record, and the service SHALL add no column or setting for it. A member the record omits
SHALL take the absent or blank fallback of its column: NULL for a nullable column, and the kind's zero value for a
non-nullable one, so `deployment` is the empty string and `execution_path` is empty when the producer answered before
it resolved the deployment.

`response_status` SHALL hold the status the producer reports, which is what its client received, and `success` SHALL
stay derived from it, so a stream that breaks after its headers, which keeps the `200` the producer had set, reads as
successful. A record with no `token_usage` SHALL store NULL in `prompt_tokens`, `completion_tokens`, `total_tokens`,
`cached_prompt_tokens`, `cache_creation_tokens`, `total_price` and `deployment_price`, and 0 in `reasoning_tokens`,
which is not nullable.

A count of rows in `dial_usage_log` is therefore a count of passes the producer logged, which includes failed ones. A
consumer that counts answered requests filters on `success`. Two failures keep a successful status: a broken stream,
which a consumer leaves out with `total_tokens IS NOT NULL` among model calls, and a failed MCP call answered `2xx`,
which a consumer leaves out with `mcp_outcome` (see "Reported MCP call is persisted"). An answered call whose upstream
reported no usage has no `total_tokens` either.

A failed rate call is a row of `dial_usage_log` only: the `rate_analytics` requirements decide which calls are ratings.

#### Scenario: An error answer before the deployment is resolved

- **WHEN** a record reports `response.status` `403`, a `trace`, a `request`, a `project` and a `user`, and carries no
  `deployment`, `execution_path`, `token_usage` or `response.upstream_uri`
- **THEN** the row is ingested with `response_status` 403 and `success` false, with `deployment` empty,
  `execution_path` empty, the seven nullable token and price columns NULL, `reasoning_tokens` 0 and
  `response_upstream_uri` NULL

#### Scenario: No upstream is left

- **WHEN** a record reports `response.status` `503`, a `deployment`, an `execution_path` and no `token_usage`
- **THEN** the row is ingested with its `deployment`, `response_status` 503, `success` false and NULL token and price
  columns

#### Scenario: A stream that breaks after its headers

- **WHEN** a record reports `response.status` `200`, a `deployment`, a `request.body` and no `token_usage`
- **THEN** the row is ingested with `response_status` 200, `success` true and NULL `total_tokens`

#### Scenario: A refusal by spending limits

- **WHEN** a record reports `response.status` `429` and `spending_limits` with `mode` `enforce`, `cost_object`
  `project-a` and `outcome` `exhausted`
- **THEN** the row is ingested with `budget_outcome` `exhausted`, `spending_limits_mode` `enforce`, and `success` false

#### Scenario: A failed request is not dropped by the dedup-key check

- **WHEN** a record for a failed request carries a `trace.trace_id`, a `trace.core_span_id` and a `request.time`
- **THEN** the row is ingested, as for a record of an answered request

#### Scenario: A failed rate call

- **WHEN** a record for a `POST` to a deployment's `/rate` reports `response.status` `500` and a `request.body` with a
  `rate`
- **THEN** the row is ingested into `dial_usage_log` with `response_status` 500, and no `rate_analytics` row is written

### Requirement: Reported MCP call is persisted

The service SHALL persist the MCP call the producer reports in a record's `mcp` object into `dial_usage_log`:

- `mcp_outcome` SHALL hold `mcp.outcome` and `mcp_error_code` SHALL hold `mcp.error_code`, verbatim. The service
  SHALL NOT restrict the outcome to the values the producer documents (`success`, `tool_error`, `error`), so a new
  value ingests without a mapping change.
- `mcp_method` SHALL hold `mcp.method` and `mcp_tool_call_name` SHALL hold `mcp.tool`, verbatim, as the producer
  cut them.

Both new columns are `Nullable`. A record without `mcp`, or whose `mcp` has no `outcome` or no `error_code`, SHALL
store NULL in the column and SHALL be ingested normally. The producer omits the outcome for a non-`2xx` answer, an
answer without a JSON-RPC response, an answer it cannot parse or that is larger than it reads, a record it wrote
without bodies because its log writer was behind, and alias and router records. NULL in `mcp_outcome` is therefore
the "no outcome reported" signal, and `response_status` says what happened to such a call. An `error_code` that is
not an integer SHALL be stored as NULL and counted as a coercion failure. The service SHALL NOT derive an outcome or
an error code from the response body.

When a record has an `mcp` object, `mcp_method` and `mcp_tool_call_name` SHALL be read from it alone, and the
request body SHALL NOT be read for them, so a record whose `mcp` has no `tool` stores the empty string in
`mcp_tool_call_name`. Only when a record has no `mcp` object, which a producer predating the field writes, SHALL the
two columns be derived from `request.body`: `mcp_method` from its `method`, and `mcp_tool_call_name` from its
`params.name` only when that `method` is `tools/call`, compared case-insensitively. The two columns keep their
non-nullable type, so an absent value is the empty string.

`success` SHALL stay derived from `response.status` alone. A tool call answered `200` with an `error` or
`tool_error` outcome reads `success` true, and a consumer that counts failed tool calls combines `success` with
`mcp_outcome`.

#### Scenario: A tool call that succeeds

- **WHEN** a record reports `mcp` `{"method": "tools/call", "tool": "search", "outcome": "success"}` and
  `response.status` `200`
- **THEN** the ingested row has `mcp_method` `tools/call`, `mcp_tool_call_name` `search`, `mcp_outcome` `success`,
  `mcp_error_code` NULL and `success` true

#### Scenario: A tool call answered with a JSON-RPC error

- **WHEN** a record reports `mcp` `{"method": "tools/call", "tool": "search", "outcome": "error", "error_code":
  -32602}` and `response.status` `200`
- **THEN** the ingested row has `mcp_outcome` `error`, `mcp_error_code` -32602 and `success` true

#### Scenario: A tool error

- **WHEN** a record reports `mcp` `{"method": "tools/call", "tool": "search", "outcome": "tool_error"}`
- **THEN** the ingested row has `mcp_outcome` `tool_error` and `mcp_error_code` NULL

#### Scenario: A secured tool call without bodies

- **WHEN** a record reports `mcp` `{"method": "tools/call", "tool": "search", "outcome": "success"}` and carries no
  `request.body` and no `response.body`
- **THEN** the ingested row has `mcp_method` `tools/call`, `mcp_tool_call_name` `search` and `mcp_outcome` `success`

#### Scenario: An MCP call the origin refused

- **WHEN** a record reports `mcp` `{"method": "tools/call", "tool": "search"}` and `response.status` `500`
- **THEN** the ingested row has `mcp_tool_call_name` `search`, `mcp_outcome` NULL, `mcp_error_code` NULL and
  `response_status` 500

#### Scenario: A method that is not a tool call

- **WHEN** a record reports `mcp` `{"method": "prompts/get", "outcome": "success"}` and a `request.body` whose
  `params.name` is `summary`
- **THEN** the ingested row has `mcp_method` `prompts/get` and an empty `mcp_tool_call_name`, because the reported
  object is read alone

#### Scenario: The reported object wins over the request body

- **WHEN** a record reports `mcp` `{"method": "tools/call", "tool": "search"}` and a `request.body` whose `method` is
  `tools/call` and whose `params.name` is `search-full-name`
- **THEN** the ingested row's `mcp_tool_call_name` is `search`

#### Scenario: A record from a producer without the field

- **WHEN** a record carries no `mcp` and a `request.body` of `{"method": "tools/call", "params": {"name":
  "search"}}`
- **THEN** the ingested row has `mcp_method` `tools/call`, `mcp_tool_call_name` `search`, and `mcp_outcome` and
  `mcp_error_code` NULL

#### Scenario: A body-derived method that is not a tool call

- **WHEN** a record carries no `mcp` and a `request.body` of `{"method": "prompts/get", "params": {"name":
  "summary"}}`
- **THEN** the ingested row has `mcp_method` `prompts/get` and an empty `mcp_tool_call_name`

#### Scenario: A record that is not an MCP call

- **WHEN** a record carries no `mcp` and a chat completions `request.body`
- **THEN** the ingested row has an empty `mcp_method`, an empty `mcp_tool_call_name`, and `mcp_outcome` and
  `mcp_error_code` NULL

#### Scenario: An outcome the producer adds later

- **WHEN** a record reports `mcp.outcome` `cancelled`
- **THEN** the ingested row's `mcp_outcome` is `cancelled`

#### Scenario: An error code that is not an integer

- **WHEN** a record reports `mcp.error_code` `"bad"`
- **THEN** the ingested row's `mcp_error_code` is NULL, the coercion failure is counted against the column, and the
  row is ingested

#### Scenario: Rows ingested before the columns existed

- **WHEN** `mcp_outcome` and `mcp_error_code` are added to a table that already holds rows
- **THEN** those rows read NULL in both until their source blobs are re-ingested

### Requirement: Reported API key is persisted

The service SHALL persist the producer's top-level `api_key` object verbatim in two `Nullable` columns of
`dial_usage_log`: `api_key_id` SHALL hold `api_key.id` and `api_key_uid` SHALL hold `api_key.uid`. Neither SHALL be
derived from another column. A record without the object, or an object without a member, SHALL store NULL in the
column it lacks and SHALL be ingested normally. A blank value SHALL be stored as NULL.

#### Scenario: A key managed through the producer's API

- **WHEN** a record reports `api_key` with `id` `keys/platform/app-a` and `uid` `00000000-0000-4000-8000-000000000001`
- **THEN** the ingested row's `api_key_id` is `keys/platform/app-a` and its `api_key_uid` is
  `00000000-0000-4000-8000-000000000001`

#### Scenario: A key from a producer config file has no uid

- **WHEN** a record reports `api_key` with `id` `keys/platform/app-a` and no `uid`
- **THEN** the ingested row's `api_key_id` is `keys/platform/app-a` and its `api_key_uid` is NULL

#### Scenario: A token caller

- **WHEN** a record carries no `api_key`, as the producer writes for a caller with a token
- **THEN** the ingested row's `api_key_id` and `api_key_uid` are NULL, and the row is ingested normally

#### Scenario: The key is independent of the spending-limits columns

- **WHEN** a record carries no `spending_limits` and reports `api_key` with `id` `keys/platform/app-a`
- **THEN** the ingested row's `spending_limits_mode` is NULL and its `api_key_id` is `keys/platform/app-a`

#### Scenario: A blank key reads as absent

- **WHEN** a record reports `api_key` with an empty `id` and an empty `uid`
- **THEN** the ingested row's `api_key_id` and `api_key_uid` are NULL

#### Scenario: Rows ingested before the key columns existed

- **WHEN** `api_key_id` and `api_key_uid` are added to a table that already holds rows
- **THEN** those rows read NULL in both columns until their source blobs are re-ingested

### Requirement: Reported router pick is persisted

The service SHALL persist the producer's top-level `selection` object verbatim in two `Nullable` columns of
`dial_usage_log`: `selection_router` SHALL hold `selection.router` and `selection_attempt` SHALL hold
`selection.attempt` as a `long`. The producer writes the object only on the row of the deployment that served a
request a router decided. A record without it SHALL store NULL in both columns and SHALL be ingested normally.

#### Scenario: The router's first pick served

- **WHEN** a record reports `selection` with `router` `router-a` and `attempt` `1`
- **THEN** the ingested row's `selection_router` is `router-a` and its `selection_attempt` is `1`

#### Scenario: A fallback served

- **WHEN** a record reports `selection` with `router` `router-a` and `attempt` `3`
- **THEN** the ingested row's `selection_attempt` is `3`

#### Scenario: A row without a router pick

- **WHEN** a record carries no `selection`, as the producer writes for the router's own row, a row below the serving
  one, and every row of a request no router decided
- **THEN** the ingested row's `selection_router` and `selection_attempt` are NULL

#### Scenario: An unreadable attempt

- **WHEN** a record reports `selection` with `router` `router-a` and `attempt` `"first"`
- **THEN** the ingested row's `selection_router` is `router-a`, its `selection_attempt` is NULL, and the coercion
  failure is counted

### Requirement: Reported cache writes per TTL are persisted

The service SHALL persist the producer's `token_usage.prompt_tokens_details.cache_write_tokens_by_ttl` object, cache
TTL to tokens, verbatim in the `JSON` column `cache_creation_tokens_by_ttl` of `dial_usage_log`, whatever TTL keys it
carries. It SHALL NOT be derived from or checked against `cache_creation_tokens`. A record without the object SHALL
store the empty object `{}`. A value that is not a JSON object SHALL be a coercion failure of that field alone, stored
as `{}`, so the rest of the record and the other rows of its blob are written.

#### Scenario: A split by two TTLs

- **WHEN** a record reports `cache_write_tokens` `500` and `cache_write_tokens_by_ttl` `{"1h": 300, "5m": 200}`
- **THEN** the ingested row's `cache_creation_tokens` is `500`, and
  `json_extract_long(cache_creation_tokens_by_ttl, '1h')` reads `300` and `'5m'` reads `200`

#### Scenario: A TTL the service has not seen before

- **WHEN** a record reports `cache_write_tokens_by_ttl` `{"24h": 100}`
- **THEN** the ingested row stores it as reported, and `json_extract_long(cache_creation_tokens_by_ttl, '24h')`
  reads `100`, with no schema or mapping change

#### Scenario: A split that covers part of the cache writes

- **WHEN** a record reports `cache_write_tokens` `500` and `cache_write_tokens_by_ttl` `{"1h": 300}`
- **THEN** the ingested row stores `500` and `{"1h": 300}` as reported, and the record is not rejected

#### Scenario: A record without a split

- **WHEN** a record carries no `cache_write_tokens_by_ttl`, as a producer predating it writes, and as it writes for an
  upstream that reports no split
- **THEN** the ingested row's `cache_creation_tokens_by_ttl` is `{}`, and
  `json_extract_long(cache_creation_tokens_by_ttl, '1h')` reads `0`

#### Scenario: A split that is not an object is stored as the empty object

- **WHEN** a record of a blob reports `cache_write_tokens_by_ttl` as the number `300`, and another record of it as the
  array `[]`
- **THEN** both rows store `{}` for `cache_creation_tokens_by_ttl` and every other column as reported,
  `sync.values.coercion.failures{table=dial_usage_log, column=cache_creation_tokens_by_ttl, kind=object}` increases by
  two, the other rows of the blob are written, and nothing is recorded in the failure ledger

#### Scenario: Rows ingested before the column existed

- **WHEN** `cache_creation_tokens_by_ttl` is added to a table that already holds rows
- **THEN** those rows read `{}` until their source blobs are re-ingested
