# Spec Delta

## MODIFIED Requirements

### Requirement: A partition-only key on an aligned enrichment is transferred, not keyed

On the query surface, a keyed join to a partition-aligned enrichment SHALL be restricted by the source's
partition-column bounds themselves, rendered on the enrichment's alignment column, **in place of** both key sets
(`grain_key IN (…)` and `partition_column IN (…)`), when every source predicate that keys it is such a bound. A
bound is a top-level source-only comparison of the statement's filter that reads the source's partition column
and nothing else, and holds no subquery.

The statements this applies to are the single-entity read statement (including the page block of a
late-materialized read), its `include_total` count statement, and the entity blocks of a composite SQL statement.
The enrichment scan, the group fetch, the Class-1 materialize and the aggregate refresh and its preview SHALL NOT
take this transfer. They render as they did before this requirement, except that a bucketed refresh recompute bounds an
aligned enrichment by the dirty buckets' span, as the aggregate-pipeline capability states ("A bucketed recompute
bounds an aligned enrichment by the dirty buckets' span").

The join SHALL keep every other part of its derived table: the projection, the projection pruning of `object`
paths, the pushed enrichment conjuncts and computed columns, and the `FINAL` modifier. Only the two key sets are
replaced. The join condition SHALL remain the aligned pair's tuple equality.

The key sets SHALL be kept, exactly as before, when any source predicate that keys the join is not a bound. That
covers:
- an equality or range on any other source column;
- a bound on the partition column that holds a subquery, or that reads another column as well;
- a disjunction;
- a key conjunct a composite join's reduction hands to the block.

A point lookup such as `trace_id = X` therefore keeps the grain-key set that confines its read to one granule. A
join with no aligned pair and an unkeyed join SHALL render exactly as before, and a late-materialized join SHALL render
as "Projection-only enrichment columns are fetched for the returned page only" states.

The transfer is sound for the same reason the partition restriction is: the alignment invariant gives each
admitted source row an enrichment row with the same partition value, so the bound holds for that enrichment row
whenever it holds for the source row, and the `LEFT JOIN` result is unchanged. The derived table then holds every
enrichment row of the bounded partitions. For a row-grain aligned enrichment that is no more than one row per
source row the window admits.

The key sets cost more than they restrict for a window-only read. Each holds every value the window selects (millions
of values over a month of history) and is built in full before the scan. The grain-key set prunes nothing
on a table sorted by a random key, and the partition set restates a range ClickHouse can apply directly.

Removing both builds is what makes a window-only read cheap. With a pushed conjunct narrowing the enrichment (an
equality on an enrichment column, or a path filter on an `object` column) it uses about an order of magnitude less
time and memory. A read that joins per-user totals back over a long window fits a memory budget that the two sets
exceeded. Full-window aggregates run several times faster, with peak memory unchanged or lower. Point lookups by
`trace_id`, `event_id` or `chat_id` are unchanged, because they are not window-only.

#### Scenario: A window-only read transfers its window onto the aligned enrichment

- **GIVEN** a source partitioned on `day` and an enrichment aligned with it on `day`
- **AND** a query whose filter is `day >= T` and which selects and sorts by an enrichment column, so the block is
  not late-materialized (see "Projection-only enrichment columns are fetched for the returned page only")
- **WHEN** the statement is rendered
- **THEN** the enrichment's derived table carries `enrichment.day >= T`
- **AND** it carries neither `enrichment.grain_key IN (SELECT …)` nor `enrichment.day IN (SELECT …)`
- **AND** the join condition still compares the grain key and `day`

#### Scenario: A window-only page projecting the aligned enrichment only is page-keyed instead

- **GIVEN** the same aligned pair and a row-mode query whose filter is `day >= T`, which selects an enrichment column
  and neither filters nor sorts on one
- **WHEN** the statement is rendered
- **THEN** the block is late-materialized: the enrichment is joined as its own table for the page's keys, with
  neither a transferred window nor a key set, and the page block does not join it

#### Scenario: A pushed enrichment conjunct stays beside the transferred window

- **GIVEN** the same aligned pair and a filter `day >= T AND enrichment_column = X`
- **WHEN** the statement is rendered
- **THEN** the derived table carries `enrichment.day >= T` and `enrichment_column = X`
- **AND** no key set

#### Scenario: Any other source predicate keeps both key sets

- **GIVEN** the same aligned pair, a filter `day >= T AND deployment = 'd'`, and a query that selects and sorts by an
  enrichment column
- **WHEN** the statement is rendered
- **THEN** the derived table carries both key sets over both conjuncts, exactly as before

#### Scenario: A join without an aligned pair is keyed as before

- **GIVEN** an enrichment keyed on another source column with no partition pair, and a window-only filter
- **WHEN** the statement is rendered
- **THEN** its derived table carries its grain-key set over the window, exactly as before

#### Scenario: The count statement transfers as its page does

- **GIVEN** an offset-paged query with `include_total` whose filter is `day >= T AND enrichment_column = X`
- **WHEN** the count statement is rendered
- **THEN** the enrichment's derived table carries `enrichment.day >= T` and no key set

#### Scenario: A composite reduction keeps the key sets

- **GIVEN** a composite SQL join whose entity operand carries a window and receives a one-hop reduction of its
  join key
- **WHEN** the operand's block is rendered
- **THEN** its aligned enrichment joins carry both key sets

#### Scenario: The aggregate refresh and its preview keep the key sets

- **GIVEN** an SQL aggregate declaration with no time bucket, whose `WHERE` is only a bound on the source's partition
  column and whose block reads an aligned enrichment
- **WHEN** its refresh statement and its preview are rendered
- **THEN** that enrichment's derived table carries both key sets in each, exactly as before

#### Scenario: The transferred read returns the keyed read's rows

- **GIVEN** an aligned source and enrichment holding rows inside and outside a window
- **WHEN** the same window-only query, sorted on the enrichment column so it is not late-materialized, runs rendered
  with the transfer and with both key sets
- **THEN** both return identical rows
