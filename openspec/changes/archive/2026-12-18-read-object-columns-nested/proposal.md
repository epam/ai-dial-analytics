# Proposal

## Why

An `object` column reads back flattened. A stored `{"usage": {"input": 100}, "tools": {"search": {"calls": 3}}}` is
returned as `{"usage.input": 100, "tools.search.calls": 3}`, with its members in no stable order. The document a pipeline
preview shows, the one it writes, and the one a query returns are therefore different shapes of the same value. The
flattening comes from the ClickHouse Java client, not from ClickHouse. Its binary reader decodes a `JSON` value as a
hash map keyed by each leaf's full path. ClickHouse itself renders the nested document, both in its text formats and
through `toJSONString`, which the query surface already treats as a document's canonical text. The structured-query
spec states the flat layout as a property of the `JSON` column, and a test pins it, so the defect reads as a contract.

## What Changes

- An `object` cell reads back as the nested JSON document it stores, on every read surface: `/v1/queries/execute` and
  `execute-sql`, their CSV twins, Flight SQL and Arrow, saved queries and dashboards, and pipeline reads.
- Inside an object cell, every array element that is itself an object is rebuilt the same way, at any depth. So is
  every element of a column that collects `object` values into an array (`group_uniq_array` over an `object` field).
- Each object's members are in key order, so the same document always serializes the same way.
- A path that cannot nest because a shorter path holds a value (a stored `{"a": 1, "a.b": 2}`) keeps the rest of its
  path as one literal key at the level where the two meet, so no member is lost.
- A key that itself contains a dot reads back nested, as ClickHouse renders it: the `JSON` type does not tell
  `{"a.b": 1}` from `{"a": {"b": 1}}`.
- A URL key, such as a namespaced claim `https://example.com/roles`, stays one key, and so does the rest of any path
  below it, because its dots belong to the URL.
- `map` cells are unchanged. Their keys are data, so `{"http.method": "GET"}` stays flat.
- **BREAKING** for a client that reads nested members by dotted key (`row["claims"]["ctx.tags"]`). It must read them as
  nested members (`row["claims"]["ctx"]["tags"]`).

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `structured-query`: the "Response envelope" requirement is rewritten. An object cell is the nested document, its
  members in key order, with the prefix-collision and URL-key rules above. The "Nested object members keep their dotted
  path keys" scenario becomes one for nested reads, and new scenarios cover arrays of objects, key order, dotted keys
  and URL keys. The Flight SQL, REST SQL and CSV specs already require each surface to carry exactly what the JSON body
  carries, so they follow without a delta.

## Impact

- Code: a new `clickhouse/JsonDocuments` helper that rebuilds a `JSON` cell; `ClickHouseClientWrapper.read` (the
  streamed read) and `StructuredQueryExecutor.materialize` (the collected read) apply it to `JSON`-typed columns.
- Pipelines: an enrich pipeline input bound to an `object` column now receives the nested document, so a template that
  renders it with `:json` sends the model the nested form. A `transform.inputs` JSONata expression that reads a nested
  member by its dotted key evaluates to nothing and must read it by its path. No stored value changes. A pipeline that
  writes an `object` column writes the same ClickHouse paths whether it read flat or nested.
- Tests: `StructuredQueryExecutionIntegrationTest` flips its dotted-key assertion; new unit tests for the helper and
  integration tests for the streamed and CSV reads.
- Docs: a row in `docs/release-0.25-upgrade.md`, "Changes for analytics consumers", and a note in its Deploy step for
  enrich pipelines whose JSONata input reads an object member by a dotted key.
- No catalog schema, configuration key or migration change.
