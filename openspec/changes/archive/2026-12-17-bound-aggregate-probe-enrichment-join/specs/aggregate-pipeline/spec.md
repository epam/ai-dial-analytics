# Spec Delta

## ADDED Requirements

### Requirement: A window probe that joins an enrichment is bounded by its candidate span

When a refresh's window probe joins an enrichment, because the `filter` (or an SQL declaration's `WHERE`) reads an
enrichment column, the probe SHALL first take its candidate span inside the same statement. The span is the first
`aggregate.window-limit` input rows past the cursor, in cursor order, that the window predicates and the filter's
source-only conjuncts admit, read from the source alone. The probe and every key sub-select of its grain joins SHALL
be bounded by the span's end.

`has_more` SHALL report whether the span filled the window limit, except that a refresh the enrichment clamp holds
reports false, as it does for a window wholly above the bound. A span holding rows of which none matches SHALL write
nothing and advance the cursor to the span's end, capped at the enrichment clamp's bound (see **A refresh window is
clamped to its referenced enrichments' materialized positions**); a bound at or below the stored cursor SHALL leave the
cursor where it is. An enrichment that imposes no clamp caps nothing, so the cursor passes over the whole span.
When some rows match, the window SHALL end at the last matching row and be clamped as before. A probe that joins
no enrichment SHALL render exactly the statement it rendered before this requirement.

The probe's `LIMIT` applies only after its join. Keyed on the window predicates alone, the join's right-hand side is
every grain key past the cursor, so a probe from cursor zero or behind a long backlog hashed the whole enrichment to
pick one tuple, and failed against the pipeline memory budget on every tick. The span bounds it by the window limit
instead. Every row the probe can match is in the span, since the probe applies the same predicates and the whole filter
besides. The advance over an unmatched span is what keeps a pipeline moving past a run of non-matching rows longer
than the window limit. Capping it at the clamp keeps it from carrying the cursor past a row whose enrichment value is
late rather than absent. Without a clamp, an absent value is treated as final, as it already is for an unmatched row
below a written window's end. Before this requirement, a probe that matched nothing left the cursor where it was, so
rows at the input's tail waited for such an enrichment's values. An enrichment whose writing pipeline reads a
different table carries that exposure, which the clamp requirement already admits and reports.

#### Scenario: A probe whose filter reads only an enrichment column joins at most the window limit's rows

- **GIVEN** an aggregate pipeline whose `filter` is `length("usage_client_identity.client_session_id") > 0`
- **AND** its cursor at zero, or millions of input rows behind the input's tail
- **WHEN** a refresh runs
- **THEN** the probe's grain join is keyed on at most `aggregate.window-limit` input rows past the cursor, taken over
  the source alone, and the probe's cost does not grow with the backlog or with the enrichment's size

#### Scenario: The candidate span carries the filter's source-only conjuncts

- **GIVEN** a `filter` that is a source-column condition `AND` a condition on an enrichment column
- **WHEN** a refresh probes
- **THEN** the candidate span admits only input rows the source-column condition admits, and not the enrichment
  condition

#### Scenario: has_more is decided by the candidate span

- **GIVEN** a window limit of 3 and five input rows past the cursor, of which only the first matches the `filter`
- **WHEN** a refresh runs
- **THEN** the write ends at the matching row and `has_more` is true, because the span filled the limit
- **AND** with two input rows past the cursor, both matching, `has_more` is false

#### Scenario: A candidate span with no matching row passes the cursor over it

- **GIVEN** a window limit of 3 and five input rows past the cursor, of which only the last two match the `filter`
- **AND** no enrichment clamp that ends before the third row
- **WHEN** a refresh runs
- **THEN** no write is issued, `rows_written` is 0, `has_more` is true and the cursor is stored at the third row
- **AND** the next refresh writes the group of the last two rows and reports `has_more` false

#### Scenario: The advance over an unmatched span stops at the enrichment clamp

- **GIVEN** a candidate span with no matching row whose end lies past the position a referenced enrichment has been
  materialized through, and a stored cursor below that position
- **WHEN** a refresh runs
- **THEN** no write is issued, the cursor is stored at the enrichment's position and the state reports the clamp
- **AND** the rows above it are probed again once the enrichment has been written past them

#### Scenario: A clamp at or below the cursor leaves nothing to pass over

- **GIVEN** a candidate span with no matching row and a referenced enrichment materialized only through the stored
  cursor
- **WHEN** a refresh runs
- **THEN** no write is issued, the cursor is unchanged, `has_more` is false and the state reports the clamp

#### Scenario: An empty candidate span is a no-op

- **WHEN** a probe that joins an enrichment finds no input row past the cursor
- **THEN** no write is issued, the cursor is unchanged and no clamp is reported

#### Scenario: A probe that joins nothing is unchanged

- **GIVEN** a pipeline whose `filter` reads source columns only, or that declares none
- **WHEN** a refresh probes
- **THEN** the probe statement carries no candidate span and is the statement it was before this requirement, and a
  probe that matches nothing leaves the cursor unchanged

#### Scenario: An SQL declaration's WHERE reading an enrichment column is bounded the same way

- **GIVEN** an armed SQL declaration whose `WHERE` reads `length("gizmo_owner.owner") > 0`
- **WHEN** a refresh probes
- **THEN** its probe takes the candidate span, and passes over or holds unmatched rows exactly as a form `filter`
  does

## MODIFIED Requirements

### Requirement: Scheduled refresh recomputes every affected group key in full

The system SHALL refresh an enabled `aggregate` pipeline on its declared cron, and on demand via
`POST /v1/pipelines/{name}/refresh`. One refresh SHALL run as two statements:

1. a **probe** that fixes the window end over the input's cursor tuple (its version and identity
   columns), applying the pipeline's `filter` (for an SQL declaration, the statement's own `WHERE`), the
   configured safety lag, and a keyset seek past the stored cursor; then
2. a single `INSERT … SELECT` on the writer credential that recomputes, **in full**, every group key the
   probed window touched — the set of dirty keys being a sub-select over exactly that window — and stamps
   the target's version column.

Recomputing each affected key in full SHALL be the contract, not an optimization detail. The target
collapses by key, so a write **replaces** rather than accumulates: a partial per-window aggregate would
overwrite a bucket's running total with only the newest slice. Full recomputation of the dirty keys is
the only shape that is correct under `upsert_by_key`, and it gives two further properties:

- **Idempotence** — a retried or duplicated run re-probes the same window, derives the same key set, and
  writes the same values, which the target collapses. A refresh that fails or times out therefore leaves
  the target unchanged for that window and is safe to repeat, and concurrent runs on multiple instances
  need no coordination.
- **Late-arriving data self-heals** — a row arriving for an already-materialized bucket re-dirties that
  key, and the next refresh recomputes the whole bucket rather than adding to it.

A refresh SHALL advance the pipeline's stored cursor only after the write succeeds. A refresh whose probe
finds no new input row SHALL be a no-op that leaves the cursor unmoved. A probe that joins an enrichment and finds
input rows none of which matches SHALL write nothing and pass the cursor over them, no further than the enrichment
clamp allows (see **A window probe that joins an enrichment is bounded by its candidate span**).

Refresh SHALL be bounded: the probe SHALL apply a configured window limit, and a run that fills its limit
SHALL report that more work remains so the next tick continues from the new cursor. For a probe that joins an
enrichment, the limit bounds its candidate span, and the span filling it is what reports more work.

When the declaration carries a time bucket, the recompute SHALL additionally be bounded to the span of the
buckets the window dirtied, on the bucketed column itself. This narrows nothing — every row of a dirty
bucket lies inside that span, so the recomputed values are identical — but it is the only bound the engine
can prune on: a tuple of *expressions* tested against a sub-select gives the partition and primary-key
indexes nothing to work with, so without it every refresh reads the whole input. The bound SHALL be derived
and stepped inside the statement rather than marshalled through the service, so the step past the last
bucket stays in the same calendar and time zone the bucketing used.

**When the declaration carries no time bucket, there is no such bound, and the recompute reads the whole
input on every refresh.** This is a property of the grain, not a gap in the implementation. The bucket
bound exists only because a time bucket *implies* it: every row of bucket `b` has its bucketed column
inside `[b, b + one unit)`, so the dirty buckets' own span bounds the rows that can belong to them, on a
raw column an index can prune. A plain group key carries no such implication — a key's rows may lie
anywhere in the input — so the only restriction left is the dirty-key tuple `IN`, which the indexes cannot
use.

A plain group key SHOULD therefore be a primary-key prefix of the input, or carry an index that prunes
usefully at the expected dirty-set size. A key that is neither costs a full input read per refresh, and
that cost is chosen at declaration time — the only moment it can still be changed. Narrowing the
pipeline's `filter` on a column that *is* a primary-key prefix prunes both halves of the write and is the
cheapest lever where such a column is populated.

The absence of a bound SHALL NOT be closed by bounding the recompute on a time column. The recompute must
see **every** row of every dirty key, and neither candidate column carries that guarantee for a plain
key: bounding on the window's own ingest-time axis excludes a key's rows ingested before the window, and
bounding on the event-time column excludes a key's rows whose events fall outside the window's span.
Either would produce plausible measures with nothing recording the loss — precisely the failure the
"recompute every affected group key in full" contract exists to prevent.

A time bucket SHALL be aligned in **UTC**, pinned explicitly in the compiled statement rather than inherited
from the bucketed column's declared zone (which, when the column declares none, is the ClickHouse server's
— deployment configuration). A `day` bucket therefore means UTC midnight on every deployment, and the same
declaration over the same rows is reproducible across them. Leaving it to the column would make a rollup's
day boundary a property of where it runs, and a server-zone change would re-align every future bucket while
already-materialized ones kept the old boundary — two alignments in one column, indistinguishable in the
output, since both render a bucket start of `00:00:00`.

An SQL declaration's time bucket SHALL be held to the same alignment. A bucket function takes no
time-zone argument, and every bucket call SHALL be compiled pinned to UTC (see **An SQL declaration
refreshes under the form path's contract**).

#### Scenario: A time-bucketed refresh does not read the whole input

- **WHEN** a pipeline grouping by a time bucket refreshes over a window covering a few buckets
- **THEN** the recompute is bounded to those buckets' span on the bucketed column, and the measures are the
  same as they would be unbounded

#### Scenario: A grain with no time bucket has no prunable bound

- **WHEN** a pipeline grouping only by plain columns refreshes
- **THEN** the recompute carries the dirty-key restriction alone, with no bound on any raw column, so it
  reads the whole input; the measures are correct, and the cost follows from the grain rather than from
  the size of the window

#### Scenario: Bucket alignment does not depend on the server's time zone

- **WHEN** a pipeline groups by a `day` bucket over a timestamp column that declares no time zone
- **THEN** the compiled statement pins the alignment to UTC, so each bucket starts at UTC midnight rather
  than at midnight in the ClickHouse server's zone

#### Scenario: A bucket recomputed after new rows arrive holds the total, not the increment

- **WHEN** a rollup bucket has been materialized from 10 input rows, 5 more rows land in the same
  bucket, and a refresh runs
- **THEN** the bucket's measures reflect all 15 rows

#### Scenario: Re-running a refresh changes nothing

- **WHEN** a refresh runs and then the identical refresh is run again with no new input rows
- **THEN** the target's rows and measures are unchanged

#### Scenario: A late row corrects its bucket rather than double-counting

- **WHEN** a row whose event time falls in an already-materialized bucket is ingested and a refresh runs
- **THEN** that bucket is recomputed to include the late row and no second row appears for the key

#### Scenario: A failed write leaves the cursor unmoved

- **WHEN** the `INSERT … SELECT` fails
- **THEN** the target is unchanged for that window, the stored cursor is not advanced, and the failure is
  reported without leaking ClickHouse internals

#### Scenario: An empty window is a no-op

- **WHEN** a refresh runs and the probe finds no input row past the cursor
- **THEN** no write is issued and the cursor is unchanged

#### Scenario: Only due pipelines run

- **WHEN** the scheduler tick fires and an enabled pipeline's next run time has not arrived
- **THEN** that pipeline is not refreshed on this tick

#### Scenario: An SQL declaration's probe filters by its WHERE

- **GIVEN** an armed SQL declaration whose `WHERE` reads source columns only and excludes every row of the next
  window
- **WHEN** a refresh runs
- **THEN** the probe matches nothing, no write is issued and the cursor is unchanged, exactly as for a
  form declaration whose `filter` excludes those rows
- **AND** a `WHERE` that reads an enrichment column passes the cursor over a candidate span with no matching row,
  exactly as such a form `filter` does

### Requirement: The window probe's cost is independent of its window's size

The probe that fixes a refresh's window SHALL derive both of the facts it needs — the window's end cursor
tuple, and whether the window filled its configured limit — **inside the engine**, returning a result whose
size does not grow with the window. It SHALL NOT transfer the window's rows to the service in order to
inspect them.

The probe needs one tuple and one boolean. Obtaining them by reading the window and taking its last row
satisfies every functional requirement above while moving up to `aggregate.window-limit` rows across the
wire on every tick of every enabled pipeline — 100,000 by default, against a default tick of one minute.
The window limit exists to bound how much a refresh *recomputes*; it is not a budget for how much the
service *reads*, and using it as one makes the cost of scheduling more pipelines superlinear in a
dimension nobody is measuring.

This matches the property the write half of the same refresh states: the derived values are computed
inside ClickHouse and no row payload crosses the wire. A refresh therefore moves a constant amount of data
regardless of how much input its window covers.

The window this yields SHALL be defined solely by its predicates, ordering and limit — the end tuple and
the more-work-remains flag are the ones that window implies — so where the two facts are computed is
invisible in every observable outcome: `rows_written`, `has_more`, `lag_seconds`, the stored cursor, and
the rows written to the target. For a probe that joins an enrichment, its candidate span is part of that definition
(see **A window probe that joins an enrichment is bounded by its candidate span**): the span is derived inside the same statement, the result
still does not grow with the window, and the span's count and end are read back beside the window's end.

#### Scenario: The probe returns a bounded result regardless of window size

- **WHEN** a refresh probes a window containing far more rows than it will report on
- **THEN** the probe's result size does not grow with the number of rows in the window

#### Scenario: The window does not depend on how its bounds are derived

- **WHEN** a refresh runs over a window holding many rows
- **THEN** the stored cursor, `rows_written`, `has_more` and the rows written to the target are those the
  window's own predicates, ordering and limit define — deriving the bounds in the engine rather than in
  the service is not observable in any of them

#### Scenario: A filled window still reports more work remains

- **WHEN** a probe's window fills its configured limit, or, for a probe that joins an enrichment, its candidate span
  does
- **THEN** `has_more` is true and the next refresh continues from the newly stored cursor, exactly as
  before

#### Scenario: An empty window is still a no-op

- **WHEN** a probe finds no input row past the cursor (for a probe that joins an enrichment, an empty candidate span)
- **THEN** no write is issued and the cursor is unchanged

### Requirement: An aggregate pipeline reads its input entity, not only its input table

A pipeline's `inputs` SHALL name a **source**. An enrichment SHALL NOT be declarable as an input, and a
declaration naming one SHALL be rejected with HTTP 422 saying so. An enrichment is reached *through* its
source's grain join, never named directly — the shape the read path and the enrich declaration surface
already state.

Every field reference a declaration makes — `group_by[].column`, `group_by[].trunc.col`,
`measures[].column`, `filter` and `measures[].where` — SHALL resolve against the input's **flat entity
field set**: the source's exposed columns plus the exposed columns of each of its ACTIVE enrichments,
enrichment columns addressed by the qualified flat name (`"<enrichment>.<column>"`). This SHALL be the
same field set `GET /v1/queries/entities/{name}` publishes and the same spelling the query DSL, the SQL
front end and Flight resolve, so a rollup's declaration and a query over the same entity name a column
identically. No pipeline-specific naming scheme SHALL be introduced.

The compiled statements SHALL join an enrichment when, and only when, a reference to one of its exposed
columns survives into that statement. The join SHALL be the entity model's own grain join — a `LEFT JOIN`
on `source.grain_key = enrichment.grain_key`, cardinality 0..1, so no join can multiply the input's rows
and no measure can be inflated by one. Each join SHALL be keyed on the statement's source-only conjuncts
— the window predicates for the probe and the dirty-key sub-selects (for the probe, ending at its candidate span's
end; for the dirty-key sub-selects, at the probed end), plus each top-level conjunct of the
membership filter that names source columns only (the whole filter when it names no enrichment column); for the
recompute and the preview, those filter conjuncts alone, and no keying when there are none — so the enrichment
side is restricted to the grain keys those conjuncts select rather than hashed whole. Every such statement
carries the whole filter in its own `WHERE`, so the keying never changes what it reads. An enrichment no reference touches SHALL contribute no
join, so a pipeline referencing none SHALL compile exactly the statements it compiles today.

**The recompute SHALL instead restrict, by the window's dirty keys, an enrichment that every group key
reads.** When every group key — a plain column or a time bucket — reads a column of one and the same
enrichment, and each of those columns is declared nullable, the recompute SHALL emit that enrichment as a
derived table whose `WHERE` is the dirty-key restriction itself: the group-key tuple `IN` the same
dirty-key sub-select the outer `WHERE` applies. That restriction SHALL replace the enrichment's keying
rather than accompany it. The derived table SHALL carry no grain-key or partition restriction, because
both are drawn from source predicates and the dirty keys already select a superset of the rows the
recompute reads.

The restriction is not keying in the sense of **A keyed grain join is bounded by an aligned partition
column**. Every other case SHALL compile the recompute it compiles today:
- a grain mixing source and enrichment keys;
- a grain reading two enrichments;
- a grain of source columns only;
- an enrichment that no group key reads, joined beside a restricted one;
- a group key over an enrichment column that is not nullable (an `array`).

Without the restriction, the dirty-key `IN` applies only after the join, and the hash join is built from the
whole enrichment on every refresh. Its memory then grows with the enrichment's size rather than with the
window's (see **The cost of an enrichment-joined refresh is documented**).

The restriction SHALL narrow nothing the recompute aggregates.
- **A dirty key's rows survive.** Every input row of a dirty key reaches an enrichment row whose key is
  dirty, so that row survives the restriction.
- **Every other row stays excluded.** An input row whose enrichment row lies outside the dirty keys was
  already excluded by the outer dirty-key `IN`. With the restriction it reads as unmatched instead, and it
  stays excluded:
  - each restricted group key is declared nullable (see **An enrichment-sourced value is readable only
    where absence is representable**), so an unmatched row reads NULL;
  - a NULL never satisfies `IN` while `transform_null_in = 0`.
- **The restriction is applied after version collapsing.** The query-level `final = 1` collapses the
  enrichment's `ReplacingMergeTree` versions before the derived table's `WHERE` runs, so a superseded
  version carrying another key neither enters nor leaves the restricted set.

Every pipeline statement SHALL therefore run with `transform_null_in = 0`, so that exactness does not
depend on a deployment's settings profile.

**Every statement a refresh or preview composes SHALL carry the joins its own references require**, not
only the statement that produces the rollup's rows. A refresh composes several independent statements
over the input — the window probe, the recompute select, the dirty-key sub-select, and the pruning
bounds a bucketed declaration derives — and preview composes its sample besides. These are not
correlated sub-queries: a reference to an enrichment column standing in one of them without its join is
unresolvable where it stands, and fails the refresh rather than skewing it. Which statements a reference
reaches follows from where it was declared: a `filter` reaches all of them, a group key reaches the
recompute, the dirty-key select and the bounds, and a measure reaches only the recompute.

The join emission SHALL be the same mechanism the read path uses rather than a second implementation, so
the two cannot drift into disagreeing about what a column name means or about when a join fires.

#### Scenario: An enrichment named as an input is rejected

- **WHEN** a pipeline declares an enrichment table in `inputs`
- **THEN** the request is rejected with HTTP 422 stating that an input must be a source and that an
  enrichment is reached through its source

#### Scenario: A rollup grouped by an enrichment column is registered and refreshes

- **GIVEN** a source with an ACTIVE enrichment publishing a column, and a target keyed on it
- **WHEN** the pipeline is registered with that qualified name as its group key and a `filter` excluding
  its NULLs, then previewed, enabled and refreshed
- **THEN** the declaration is accepted and the refresh writes rows keyed by the enrichment's values

#### Scenario: A referenced enrichment is joined in every statement that needs it

- **WHEN** a declaration references an enrichment column in its `filter`
- **THEN** the window probe, the recompute select, the dirty-key sub-select, the pruning bounds and the
  preview sample each carry the grain join, and none of them references the enrichment unjoined

#### Scenario: A filter's source-only conjuncts key the joins beside an enrichment conjunct

- **GIVEN** a declaration whose `filter` is a source-column time bound `AND` a condition on an enrichment column
- **WHEN** its statements are compiled
- **THEN** each statement's grain join is keyed on its window predicates, where it has them, and on the time
  bound, and not on the enrichment-column condition
- **AND** a `filter` reading source columns only keys the joins on itself whole, and one whose every conjunct reads
  an enrichment adds nothing to the keys

#### Scenario: An untouched enrichment contributes no join

- **GIVEN** a source carrying ACTIVE enrichments
- **WHEN** a pipeline references none of their columns
- **THEN** no statement it compiles contains a join, and the SQL is what the same declaration compiled
  before enrichment reads were possible

#### Scenario: The pipeline path and the query path agree on a column's value

- **WHEN** a rollup aggregates an enrichment column and a structured query reads the same column of the
  same entity over the same rows
- **THEN** the two report the same values

#### Scenario: A rollup grouped by an enrichment column joins only its dirty keys' enrichment rows

- **GIVEN** a pipeline whose only group key reads a nullable enrichment column
- **WHEN** a refresh runs over a window that dirties a few keys of a large enrichment
- **THEN** the recompute's join is built from that enrichment's rows for those keys only, and the target
  receives the same rows and measures an unrestricted recompute would write

#### Scenario: A time bucket over an enrichment column restricts by the bucket

- **GIVEN** a pipeline whose only group key is a time bucket over a nullable enrichment column
- **WHEN** its refresh is compiled
- **THEN** that enrichment's derived table is restricted by the bucket expression `IN` the dirty-key
  sub-select, and the recompute writes the same rows an unrestricted one would

#### Scenario: An input row outside the dirty keys is still excluded

- **GIVEN** a pipeline whose group key reads an enrichment column, and input rows in the dirty keys' range
  that have no enrichment row, an enrichment row with a NULL key, or an enrichment row whose key is not dirty
- **WHEN** a refresh runs
- **THEN** none of those rows contributes to any recomputed key, exactly as without the restriction, and
  the refresh write runs with `transform_null_in = 0`

#### Scenario: A superseded enrichment version does not move a row between keys

- **GIVEN** an enrichment row whose latest version carries a key outside the dirty keys and whose
  superseded version carries a dirty key
- **WHEN** a refresh runs
- **THEN** the row contributes to no dirty key, exactly as without the restriction

#### Scenario: A restriction carries no grain-key keying

- **GIVEN** a pipeline grouped by a nullable enrichment column whose `filter` names source columns only
- **WHEN** its refresh is compiled
- **THEN** the restricted derived table carries the dirty-key restriction alone, with no
  `grain_key IN (SELECT … FROM source …)` and no partition restriction

#### Scenario: Other grains compile as before

- **GIVEN** a pipeline grouped by a source column and an enrichment column, or by source columns only with
  a `filter` naming an enrichment column
- **WHEN** its refresh is compiled
- **THEN** the recompute's joins are emitted exactly as before this restriction existed, and carry no
  dirty-key restriction

#### Scenario: An enrichment no group key reads is joined as before

- **GIVEN** a pipeline grouped by a nullable column of one enrichment and measuring a column of a second
- **WHEN** its refresh is compiled
- **THEN** the first enrichment is restricted by the dirty keys and the second is joined exactly as before

### Requirement: The cost of an enrichment-joined refresh is documented

The read cost an enrichment join adds to a refresh SHALL be measured and documented as a property of the
declaration, in the same place the unbucketed-grain cost is documented, so that whoever declares an
enrichment-fed rollup can weigh it before enabling one.

The cost is not incidental. A hash join reads its right-hand table in full to build its hash table and does
not push the left side's keys down into it. So an enrichment join that nothing restricts is built from the
whole enrichment on every tick, at every statement carrying it. The window predicates — the safety lag and the seek
past the cursor — bound nothing on their own: from cursor zero, or behind a long backlog, they admit every input row
past the cursor. The window probe is therefore keyed on the window predicates up to the end of its candidate span, so
its join holds at most `aggregate.window-limit` input rows' keys (see **A window probe that joins an enrichment is bounded by its candidate span**).
The dirty-key sub-select and the bucket bounds are keyed on the window predicates up to the probed end, which lies
within that span, so their joins follow the window too. What the recompute costs depends on the enrichment:

- **An enrichment every group key reads.** The recompute restricts it by the dirty keys (see **An aggregate
  pipeline reads its input entity, not only its input table**), so its join follows the window rather than
  the enrichment's size. What bounds it is the window's row limit (`aggregate.window-limit`): a wider window
  dirties more keys and builds a larger join. Unrestricted, a rollup grouped by
  `usage_client_identity.client_session_id` would hash the whole enrichment to write a handful of rows;
  restricted, the join holds only the dirty keys' rows and writes the same result.
- **An aligned enrichment of a bucketed declaration.** When the bucket is over the source's partition column and the
  enrichment is aligned on it, the recompute bounds the enrichment by the dirty buckets' span (see **A bucketed
  recompute bounds an aligned enrichment by the dirty buckets' span**), so its join follows the window as the
  input's own read does.
- **Any other enrichment the recompute joins.** This covers grains mixing source and enrichment keys, source
  grains with an enrichment `filter` or measure, and a second enrichment read only by measures, where neither case
  above applies. The join is keyed at most by a source-only `filter`, which the window does not bound. With no `filter`, or one naming
  an enrichment column, it is built from the whole enrichment on every tick. The recompute cannot be bounded
  against this by construction: it must see every row of every dirty key, so the set of grain keys it needs
  from such an enrichment is not bounded by the window the way the dirty-key select's is. This is the cost
  class the bucketed pruning bound exists to avoid on the input side, arriving on the other side of the
  join. A declaration that is cheap against a small enrichment is not cheap against a large one.

The input side keeps its own cost either way. An unbucketed grain still reads the whole input on every
refresh (see **Scheduled refresh recomputes every affected group key in full**), and a restricted enrichment
is still scanned in full to evaluate its restriction, because its key column is not in its sort key. Both
reads stream, so they cost time rather than join memory.

Documenting SHALL NOT be read as accepting any cost: where the measurement shows an enrichment-joined
refresh is not viable at the sizes the capability expects, that is a finding to act on rather than a
number to publish.

#### Scenario: The cost is stated where a declarer will find it

- **WHEN** an operator consults the capability's cost guidance before declaring a rollup over an
  enrichment column
- **THEN** the guidance states that an enrichment every group key reads is joined for its dirty keys' rows
  only, so its join cost follows the window
- **AND** it states that an enrichment aligned on the bucketed column of a bucketed declaration is joined for the
  dirty buckets' span only
- **AND** it states that any other enrichment the recompute joins is read in full unless a source-only
  `filter` keys it, at a cost that scales with the enrichment's size rather than with the window's
- **AND** it states that the window probe's join, and those of the statements bounded by the probed window, hold at
  most `aggregate.window-limit` input rows' keys
