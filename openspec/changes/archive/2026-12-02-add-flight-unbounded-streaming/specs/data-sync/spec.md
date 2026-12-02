## MODIFIED Requirements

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
and, when requested, its total count), so a rebuild never takes the time those need — except on a streamed Flight
result, below, whose row statement is still open while each group is rebuilt. A rebuild statement SHALL NOT be
issued once less than one second of that ceiling is left; the rows it would have served SHALL be returned `partial`
with reason `failed`. A failed or skipped statement SHALL make `partial` only the rows of the UTC day it served; the
rows of other days SHALL keep resolving.

On a streamed Flight result (see the flight-sql-endpoint capability, "Flight streams the completed value of a
computed field") each group of up to `flight.batch-rows` rows read from ClickHouse SHALL be one read for these
bounds and for the WARN line below: the bounds SHALL apply to each group afresh, and a group's rebuild statements
SHALL run once that group's rows have been read, while the row statement goes on streaming, sharing what is left of
the stream's wall-clock ceiling.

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
  groups of `flight.batch-rows`
- **THEN** each group's rebuild statements run before that group is sent and after its rows were read, the bounds
  count that group's ancestors alone, and a later group's rows are not made `partial` by an earlier group's use of
  the bounds
