# Tasks

## 1. Bound the recompute's aligned enrichment by the dirty span

- [x] 1.1 `AggregateCompiler`: turn the bucket bound into a `BucketSpan` (the two scalar sub-selects and the step),
  usable on any column. Add `spanRestrictions`, which maps each partition-aligned enrichment whose source partition
  column is the bucketed column to the span on its alignment column. Pass it to the recompute's joins when no
  enrichment carries the dirty-key restriction; the two never meet.
- [x] 1.2 `AggregateSqlCompiler.compileRefresh`: the same restrictions when no dirty-key one applies, through its
  `LeafRestriction`.

## 2. Tests

- [x] 2.1 `AggregateSqlCompilerTest`: the recompute's derived table carries the span and no key set. The preview, an
  unbucketed declaration, a bucket over another column, and a join without an aligned pair keep the key sets.
- [x] 2.2 `AggregateCompilerTest`: the same for the form path, bucketed and unbucketed.
- [x] 2.3 `AlignedEnrichmentIntegrationTest`: a day-bucketed SQL rollup over an aligned enrichment writes every row,
  and its recompute's enrichment carries the span.

## 3. Spec and docs

- [x] 3.1 Delta specs for `aggregate-pipeline` and `structured-query`.
- [x] 3.2 Operator row in `docs/release-0.25-upgrade.md`.
- [x] 3.3 `./gradlew clean build` passes.
