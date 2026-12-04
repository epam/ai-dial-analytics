## MODIFIED Requirements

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
second phase SHALL read the bodies of the rows the chains name, by their `event_id`, and only those. Both phases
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
