# Design

## Context

`AggregateRefreshService.probe` composes one statement: the source, the grain joins the membership filter needs,
`filter AND windowPredicates`, `ORDER BY` the cursor tuple, `LIMIT aggregate.window-limit`, collapsed in the engine to a
count and the window's start and end tuples. The joins are keyed by `AggregateCompiler.keyPredicates`: the window
predicates (safety lag, seek past the stored cursor) plus the filter's source-only conjuncts. When the filter reads only
an enrichment column, the only keys are the window predicates, which are unbounded above the cursor. The write is
pinned with `CursorPredicates.atMost(probedEnd)`, so it is bounded once the probe has run. Form and SQL declarations
both hand the probe a `CompiledFilter` (`FormDeclaration.filter()`, `SqlDeclaration.filter()` via
`AggregateSqlCompiler.where`), so one change covers both.

## Goals / Non-Goals

**Goals:**
- A joining probe's memory follows `aggregate.window-limit`, not the backlog or the enrichment's size.
- No pipeline stalls behind a run of non-matching rows longer than the window limit.
- The enrichment clamp keeps every guarantee it gives today.
- A probe that joins nothing renders byte for byte what it rendered before.

**Non-Goals:**
- The enrich-pipeline scan and the Class-1 materialize probe (see Risks).
- The recompute half of the write, whose enrichment cost is a property of the grain (see the cost requirement).

## Decisions

**Bound by a candidate span over the source, in the same statement.** The span is a scalar sub-query
`(count(*), argMax((v, id), (v, id)))` over `SELECT v, id FROM source WHERE keyPredicates ORDER BY v, id LIMIT N`. The
probe adds `(v, id) <= tupleElement(span, 2)` to the predicates it applies and keys its joins on, and the collapsed
select reads `tupleElement` of the count and of the end tuple. The span uses the same predicates the probe keys on, the
window predicates plus the source-only conjuncts, so every row the probe can match is a candidate. The scalar is
rendered identically wherever it stands (the probe's `WHERE`, each key `IN` sub-select, the three read-back columns),
so the engine evaluates it once per statement. On an input of millions of rows, probed from cursor zero, the probe
keyed on the window predicates alone exceeds the default `pipeline.budget.max-memory` (ClickHouse code 241 in
`FillingRightJoinSide`). Bounded by the span, it peaks on the order of hundreds of MiB, the same as a
`WITH (…) AS pre_end` form of the same bound.

- *Rejected: a separate Java round trip for the span.* It breaks the one-statement probe, and the span and the probe
  could then disagree about a source that moved between them.
- *Rejected: `WITH (…) AS alias` scalar syntax.* jOOQ has no rendering for ClickHouse's scalar `WITH`, so it would
  mean concatenating strings around a `SelectQuery`. The repeated identical sub-query costs the same.
- *Rejected: lowering the window limit for joining pipelines.* It moves the ceiling, it does not remove the dependence
  on the backlog.

**`has_more` from the span.** With the span, matched ≤ candidates ≤ N, so "matched == N" would under-report whenever
the filter is selective, and a draining pipeline would wait for its cron with input left behind.

**The matched case keeps ending at the last matching row.** Ending at the span's end instead would advance further per
run, but it would also carry the cursor past unmatched rows of an enrichment no pipeline writes on every run with a
match, not only on unmatched spans. `inputRowTheEnrichmentHasNotReachedIsExcludedByTheFilter` pins that behaviour.
Ending at the last match keeps today's semantics for every run that writes. The next run's span starts just past it,
so progress is still at least one matching row or one full span per run.

**Pass over an unmatched span, capped at the clamp.** `passOver` stores `min(spanEnd, clampBound)` as the cursor and
writes nothing. A bound at or below the stored cursor would move the cursor backwards, so it is treated as the existing
"wholly above the bound" hold: no move, `ABOVE_BOUND` logged, clamp recorded. A span below every bound is passed over
whole with no clamp recorded, like a write that ends below the bound. The existing `startsPast`/`endsPast` handling of
a matched window is unchanged. With no clamp (no pipeline writes the enrichment, or one reads a different table), an
unmatched row is passed over. That matches what a matched window already does to an unmatched row below its end, and
the clamp requirement's rule that such an enrichment's absent values are final.

**No change for unjoined probes.** `probe` decides `joins` with `EnrichmentJoins.referencedEnrichments(model,
filter.columns())`, the same question `addReferenced` answers. When it is false, no span is built, the predicate list
is the window predicates, and `windowEnd` adds no column. A unit test pins the rendered statement literally.

## Risks / Trade-offs

- [The span reads the source's cursor columns past the cursor in full to take its top N.] → It streams with a
  top-N sort of N two-column rows. The keying sub-selects it replaces read the same columns anyway.
- [Repeated scalar sub-query text makes the probe statement longer.] → The statement is logged only at DEBUG. The
  engine caches the scalar by its tree hash, so the extra length costs no extra reads.
- [An unclamped enrichment's late value for a passed-over row is never aggregated.] → This is already so for rows
  below a matched window's end, and it is what the clamp exists to prevent wherever a pipeline writes the enrichment.
- [Same exposure elsewhere, out of scope.] `MaterializeService.probeWindow` (the Class-1 materialize probe) joins
  the enrichments its filter names, keyed on the window's source-only predicates (safety lag, the optional
  `(from, to]` window, the seek), then applies `LIMIT`. With a filter that reads only an enrichment column and no
  lower bound (first run, no `from`), it hashes every grain key past the cursor, as this probe did. `ScanService`'s
  scan and preview statements key their joins the same way and carry the same exposure on a first scan with no cursor
  and no `from`. Both are candidates for the same candidate-span bound in a follow-up change.

## Migration Plan

None. No schema, configuration or API change. On deploy, a pipeline that was failing its probe against the memory
budget refreshes on its next tick. One that was stalled behind non-matching rows passes over them in spans of the
window limit.
