# Tasks

## 1. Bound the joining probe by its candidate span

- [x] 1.1 `AggregateRefreshService.probe`: when the filter joins an enrichment, build the candidate span
  (`candidateSpan`), add "at most the span's end" to the predicates the probe applies and keys its joins on, read the
  span's count and end back in `windowEnd`, and decide `has_more` from the span. Unjoined probes build no span.
  Verified by `AggregateRefreshServiceTest` (`joiningProbeIsBoundedByItsCandidateSpanOverTheSourceAlone`,
  `theCandidateSpanCarriesTheFiltersSourceOnlyConjuncts`, `probeJoiningNothingRendersTheStatementItAlwaysDid`).
- [x] 1.2 `AggregateRefreshService.passOver`: an unmatched span writes nothing and stores `min(spanEnd, clampBound)`.
  A bound at or below the stored cursor holds instead. Verified by `AggregateRefreshServiceTest`
  (`unmatchedCandidateSpanPassesTheCursorToItsEndAndWritesNothing`,
  `filledUnmatchedCandidateSpanReportsMoreWorkRemaining`, `passingOverUnmatchedSpanIsCappedAtTheEnrichmentClamp`,
  `unmatchedSpanBelowEnrichmentPositionIsPassedOverWhole`, `clampAtOrBelowTheCursorLeavesNothingToPassOver`,
  `emptyCandidateSpanIsNoOp`).
- [x] 1.3 Against ClickHouse: `AggregateWindowLimitIntegrationTest.joiningProbePassesOverCandidateSpanThatMatchesNothing`
  (form `filter`, window limit 3) and `AggregateSqlDeclarationIntegrationTest.unmatchedRowsAboveTheEnrichmentsPositionAreNotPassedOver`
  (SQL `WHERE`, clamp at the cursor). The existing enrichment, aligned-enrichment and SQL-declaration integration
  classes pass unchanged.

## 2. Spec and docs

- [x] 2.1 Delta spec for `aggregate-pipeline`: the new candidate-span requirement, with the refresh, probe-cost,
  entity-read and enrichment-cost requirements corrected. `perl .claude/skills/pr-ready/openspec-validate.pl
  bound-aggregate-probe-enrichment-join` exits 0 and `DeltaSpecStructureTest` passes.
- [x] 2.2 Operator row in `docs/release-0.25-upgrade.md`. No configuration property changes, so `docs/configuration.md`
  is untouched.

## 3. Verification

- [x] 3.1 `./gradlew clean build` passes, and `perl .claude/skills/pr-ready/hygiene-sweep.pl` reports no real hit on the
  added text.
