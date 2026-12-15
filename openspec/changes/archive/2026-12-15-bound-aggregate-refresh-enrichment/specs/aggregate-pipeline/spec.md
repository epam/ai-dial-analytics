# Spec Delta

## ADDED Requirements

### Requirement: A bucketed recompute bounds an aligned enrichment by the dirty buckets' span

When an aggregate declaration carries a time bucket over the source's partition column, its refresh recompute SHALL
restrict every partition-aligned enrichment it joins on that column by the dirty buckets' span: the same two bounds the
recompute applies to the bucketed column (from the first dirty bucket, before the end of the last one), placed on the
enrichment's own alignment column inside its derived table. The bounds SHALL replace the enrichment's two key sets
(`grain_key IN (…)` and `partition_column IN (…)`), which are keyed on the membership filter alone and so select every
grain key the filter admits over the whole input. A declaration with no source-only filter, whose enrichment was joined
whole, SHALL be bounded the same way. This SHALL hold for the form declaration (`AggregateCompiler`) and the SQL
declaration (`AggregateSqlCompiler`) alike.

It SHALL NOT apply:
- to an enrichment every group key reads, which keeps its dirty-key restriction (see **A refresh restricted through an
  aligned enrichment pre-selects partitions**). Its bucket reads that enrichment too, so such a declaration has no
  bucket over the source's partition column;
- to a declaration without a bucket, or whose bucket is over another column;
- to a join with no aligned partition pair;
- to the dirty-key sub-select, the bound sub-queries and the window probe, which are keyed on the window predicates;
- to the preview, which reads the whole input and has no span.

The restriction is exact. The recompute admits only source rows inside the span, an aligned join compares the
partition pair, and an aligned enrichment row carries its source row's partition value. So every admitted row's
enrichment row lies inside the span and is kept, and an enrichment row outside it matches no admitted row. An unmatched
row reads NULL as before. The recompute SHALL write the same rows as with the key sets.

Without this, each key set is a sub-select over the whole source, so a refresh that dirtied a few buckets still read
the whole input twice, at a cost that grew with history rather than with the window. A filter selective enough to bound
the key sets does not help a rollup whose filter admits most of the input.

#### Scenario: An hourly rollup joining the identity enrichment reads only the dirty span

- **GIVEN** an SQL aggregate declaration grouping by `user_hash`, `date_trunc('hour', request_time)` and
  `coalesce("usage_client_identity.client_type", '')`, with `WHERE user_hash <> ''`
- **AND** `usage_client_identity` aligned with `dial_usage_log` on `request_time`
- **WHEN** a refresh recomputes the buckets its window dirtied
- **THEN** the recompute's `usage_client_identity` derived table carries `usage_client_identity.request_time >= (…)`
  and `usage_client_identity.request_time < (…) + INTERVAL 1 HOUR`, over the same sub-queries as the source's bound
- **AND** it carries neither `usage_client_identity.event_id IN (SELECT …)` nor `usage_client_identity.request_time IN
  (SELECT …)`
- **AND** the join condition still compares `event_id` and `request_time`

#### Scenario: The form declaration is bounded the same way

- **GIVEN** a form declaration grouping by `deployment` and a `day` bucket over `request_time`, whose measure reads
  a column of an enrichment aligned on `request_time`
- **WHEN** its refresh statement is rendered
- **THEN** the recompute's derived table for that enrichment carries the span's two bounds and no key set

#### Scenario: Without a filter the enrichment is bounded rather than joined whole

- **GIVEN** the same form declaration with no `filter`
- **WHEN** its refresh statement is rendered
- **THEN** the recompute joins that enrichment through a derived table carrying the span's two bounds, not the bare
  enrichment table

#### Scenario: Without a bucket the key sets stay

- **GIVEN** a declaration grouping by `deployment` only, whose measure reads an aligned enrichment
- **WHEN** its refresh statement is rendered
- **THEN** the enrichment's derived table carries both key sets, exactly as before

#### Scenario: A bucket over another column keeps the key sets

- **GIVEN** a declaration bucketed on `_ingested_at` that reads an enrichment aligned on `request_time`
- **WHEN** its refresh statement is rendered
- **THEN** the enrichment's derived table carries both key sets, exactly as before

#### Scenario: The bounded recompute writes every row

- **GIVEN** source rows over three days and their aligned enrichment rows
- **WHEN** a day-bucketed SQL rollup grouping by an enrichment column is refreshed
- **THEN** it writes one row per day and enrichment value, counting every source row, and its recompute's enrichment
  derived table carries the span's lower bound
- **AND** when a later row dirties one day alone, the next refresh recomputes that day with every row's enrichment
  value and leaves the other days as they were

## MODIFIED Requirements

### Requirement: The cost of an enrichment-joined refresh is documented

The read cost an enrichment join adds to a refresh SHALL be measured and documented as a property of the
declaration, in the same place the unbucketed-grain cost is documented, so that whoever declares an
enrichment-fed rollup can weigh it before enabling one.

The cost is not incidental. A hash join reads its right-hand table in full to build its hash table and does
not push the left side's keys down into it. So an enrichment join that nothing restricts is built from the
whole enrichment on every tick, at every statement carrying it. The window probe, the dirty-key sub-select and
the bucket bounds are keyed on the window predicates. What the recompute costs depends on the enrichment:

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
