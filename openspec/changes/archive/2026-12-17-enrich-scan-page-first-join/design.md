# Design

## Context

`ScanService` renders three row-grain reads from one `ScanPlan` through `base()`: the runner's scan page
(`buildScan`, ascending cursor tuple), the preview sample and the trial-input read (`newestFirst`, descending). Each
joins every enrichment its statement names through `EnrichmentJoins.addReferenced`, as a derived table keyed on the
source predicates plus the filter's source-only conjuncts. The `WHERE` carries the whole filter and the `LIMIT` cuts
the page, but the hash build of each join holds every enrichment row the key sub-select admits. For a payload
enrichment bound as an input, that means every body in the span.

The query surface solved the same problem for its own row pages. `StructuredQueryBuilder.shaped` renders a page
block that projects the page's keys, and `EnrichmentJoins` joins each late enrichment as the bare table with
`(grain_key, partition_col) IN (K)` in its `ON` (`Shaping.pageKeys`). Both references to `K` stand in the outer
scope, so ClickHouse evaluates the page once. The `structured-query` spec pins this shape, its exactness argument
and its single-evaluation rule. It also excludes every pipeline statement from it today.

## Goals / Non-Goals

**Goals:**

- The cost of a row-grain scan, preview sample or trial-input read in a deferred enrichment is proportional to its
  `LIMIT`, not to the span between its lower bound and the horizon.
- The rows, values, `next_cursor` and `has_more` stay byte-for-byte what they are today.

**Non-Goals:**

- A filter that reads a heavy column. Its enrichment must be joined to evaluate the page, so it is keyed as today.
  Such a pipeline keeps its current cost.
- Group-pipeline scans (they project no bound input), group-input assembly (its own caps and one-heavy-column
  statements), Class-1 materialize and aggregate refresh (no page `LIMIT`; they derive the whole window).
- The cost of the page selection's own joins (light enrichments the filter reads, such as `usage_client_identity`).
  They stay keyed on the span. That is today's cost, and it is small.

## Decisions

### Page first, with the whole filter in the page selection

The page selection is the scan's own statement with its projection dropped. It carries the filter, every source
predicate (safety lag, window, seek, freshness clamp, partition floor), the joins the filter reads, the read's
`ORDER BY` and its `LIMIT`. A join only the projection reads is left out of it, deferred or not: a `LEFT JOIN` cannot
drop a row, and a fan-out it adds in the read only makes the read's `LIMIT` reach fewer source rows, all of them in
the page. A non-deferred enrichment the projection reads is joined once, in the read, as today. It projects the source grain key, plus the
aligned source partition column when the deferred enrichments are aligned. Because every conjunct that can drop a
row is evaluated there, the page selection picks exactly the rows the unshaped read returns, including when a
conjunct reads an enrichment column.

Alternatives rejected:

- **Over-fetch** (page keys under `LIMIT n × k`, cut again outside). Inexact whenever an enrichment conjunct drops
  more than the factor allows. It still reads up to `k` times the bodies, and needs a retry loop to stay exact.
- **Iterate in the application** (select keys, then fetch bodies in a second statement). Two statements see two
  snapshots, so a row merged or ingested in between can be read with an unmatched body and no error. It also moves
  the join out of ClickHouse for no gain. The single-scope `IN (K)` already gives one evaluation.
- **Narrow the key sub-select further** (more source conjuncts, a window cap). Any bound on the span still leaves a
  span, and the cursor's lag is not ours to bound.

### Which enrichments are deferred

An enrichment is deferred when it is keyable and the statement reads it only through bound input columns. That
excludes every enrichment named by the filter, the readiness signal, the group key or the partition echo. Heavy or
light does not matter for deferral: the scan returns every bound column whole, so a light bound enrichment is also
cheaper read for the page only, and one rule is easier to state and test than the query surface's heavy/light split.
It matters for the key join when candidates sit on different source keys: the key join is the first candidate by
table name that binds a `heavy` column, else the first by table name. Those on its keys are deferred, and the rest
are joined as today. A body is what exceeds the budget, so a light candidate whose name happens to sort first must
not leave it keyed on the span. The catalog does not fix the enrichment order, so the table name breaks ties.

### Reuse the query surface's page-keyed join, not a second implementation

The scan passes `Shaping.pageKeyed(K)` for each deferred enrichment through the existing `addReferenced` overload
that takes a shaping map. `K` and the outer `WHERE`'s `(key, part) IN (K) OR key IS NULL OR part IS NULL` come from
`EnrichmentJoins.pageKeys` and `EnrichmentJoins.onPage`, which the query path's late materialization uses too, so the
single-scope shape is written once. The page selection is rendered by the same `base()` path over the filter's
columns. The outer statement keeps its `ORDER BY` and `LIMIT`, so ties, the cursor tuple and `has_more`
come out exactly as today. A row outside the page but sharing a key with one in it ranks after the page and is cut.

### No switch

No config key. The shape is exact, it is already proven on the query path, and its correctness is pinned by an
unshaped-equality integration test. A kill switch would add a property, a `docs/configuration.md` row and a second
code path to keep tested for a read whose only externally visible effect is that it stops failing.

### No runner contract change

The request and response shapes of `/scan`, the preview and the trial-input read are unchanged, so
`RunnerContract.VERSION` stays as it is.

## Risks / Trade-offs

- [The page selection is evaluated in one scope but ClickHouse could still re-evaluate `K`] → Both references stand
  in the outer scope, as on the query path. The existing "page keys are evaluated once" test pattern (random
  ordering) is repeated for the scan.
- [The page selection scans the source over the whole span to find the first `n` rows] → It reads only light source
  columns and the filter's light joins, which is what the `WHERE` already reads today. The partition floor still
  prunes. The body read is what goes away.
- [A deferred enrichment that is not aligned joins on the grain key alone] → `K` then carries the grain key only, as
  the query path does. Without a partition column the body read is a key lookup across all parts. That is still
  bounded by the page's rows, not the span.
- [`FINAL` semantics] → The outer statement keeps the read's `final` setting, so a page-keyed join reads merged
  versions exactly as the unshaped one does.

## Migration Plan

None. The change is a rendering change behind unchanged endpoints. Rolling back the build restores today's
statement. A pipeline refused for budget before the upgrade needs no action. Its next scan tick succeeds.
