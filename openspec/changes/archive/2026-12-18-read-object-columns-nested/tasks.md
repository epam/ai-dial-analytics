# Tasks

## 1. Rebuild a `JSON` cell

- [x] 1.1 Add `clickhouse/JsonDocuments`. `isDocument(ClickHouseColumn)` is true for a `JSON` data type and for an
  array of `JSON` at any depth. `document(Object)` rebuilds one cell: paths sorted, split on `.` with empty segments
  kept, one key-ordered map per level, the rest of a path kept as one literal key where a shorter path already holds a
  value or where a key begins with a URI scheme and `://`, and lists and the client's `ArrayValue` recursed into.
  `values(GenericRecord)` rebuilds a record's document columns and passes through a record without a schema. Verify
  with `JsonDocumentsTest`: nesting, key order at every level, arrays of objects at depth, `ArrayValue` input, prefix
  collision, a map among the values kept as a value, URL keys (top level, nested, with a member under them, after a
  collision) and keys that only look like URLs, empty segments, empty map, null cell, an `Array(JSON)` column rebuilt
  element by element, a non-`JSON` column untouched, a schema-less record.

## 2. Apply it on both read paths

- [x] 2.1 `ClickHouseClientWrapper.read` marks the `JSON` columns once from the reader's schema and hands each such
  cell over rebuilt. Update the `stream` Javadoc. `StructuredQueryExecutor.materialize` reads rows through
  `JsonDocuments.values(record)`. Update the `normalize` Javadoc, which describes nested members as maps carrying
  wrappers. Verify that the existing `StructuredQueryExecutorTest` and `ClickHouseStreamIntegrationTest` pass unchanged.
- [x] 2.2 Collected read against ClickHouse: in `StructuredQueryExecutionIntegrationTest`, flip
  `objectColumnSerializesAsJsonWithArraysUnwrappedAtEveryDepth` to read `ctx.tags` nested. Add tests for a deeper nest,
  objects inside an array, key order (assert the raw serialized cell text), a dotted key merging with its nested
  sibling (`{"a.b": 1, "a": {"c": 2}}`), URL keys read back whole (`urlKeyReadsBackWhole`), the
  `{"a": 1, "a.b": 2}` collision, and `group_uniq_array` over an `object` field, an `Array(JSON)` column whose elements
  read back nested (`objectsCollectedIntoAnArrayReadBackNested`). If ClickHouse refuses that document
  on insert, record it in `design.md` and keep the collision rule covered by the unit test alone. Verify that
  `OtelSinkIntegrationTest`'s `log_attributes['http.method']` map assertion still passes.
- [x] 2.3 Streamed read: add `CsvStreamingIntegrationTest.objectCellStreamsAsItsNestedDocument` (that context sets
  `query.csv.streaming=true`, so the export takes the streamed path), asserting the exact CSV cell. Verify that it
  passes, and that it fails with the stream-path rebuild reverted. Also extend
  `FlightSqlIntegrationTest.objectColumnStreamsAsJsonText` with a nested claim, so the Arrow cell is pinned too. Flight
  defaults to capped mode, so its `doGet` takes the collected path.
- [x] 2.4 Pipeline read: add an `EnrichPreviewIntegrationTest` case where an `llm` pipeline input is bound to the
  `object` column `dial_usage_log_payload.jwt_claims`, and assert that the preview row carries the nested claim.
  Verify that the test passes.

## 3. Spec and docs

- [x] 3.1 Delta spec for `structured-query` ("Response envelope" rewritten with its scenarios kept, the dotted-key
  scenario renamed in the main spec and the nested ones added; see `design.md`). Verify that
  `perl .claude/skills/pr-ready/openspec-validate.pl read-object-columns-nested` exits 0 and `DeltaSpecStructureTest`
  passes.
- [x] 3.2 Add a row to "Changes for analytics consumers" in `docs/release-0.25-upgrade.md` (nested reads; read nested
  members by path, not by dotted key; `map` cells unchanged), and widen checklist step 7 to name it. In its Deploy
  step, tell operators to find enrich pipelines whose JSONata input reads an object member by a dotted key, disable
  them across the deploy and rewrite the key as a path. No configuration property changes, so `docs/configuration.md`
  is untouched. Verify that the guide's links resolve.

## 4. Verification

- [x] 4.1 `./gradlew clean build` passes, and `perl .claude/skills/pr-ready/hygiene-sweep.pl` reports no real hit on
  the added text.

## Workflow follow-up

- Archive the change with `/openspec-archive-change` once the pull request is reviewed.
