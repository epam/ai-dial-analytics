# Design

## Context

ADAS reads query results through the ClickHouse Java client (`client-v2`) in RowBinary. For a `JSON` column the
client's `BinaryStreamReader.readJsonData` returns a `HashMap` keyed by each leaf's full path (`usage.input`,
`tools.search.calls`). An array of objects inside the document is an `Array(JSON)` value, whose elements come back as
the same flat maps. ClickHouse itself stores the same paths whether the input was `{"a.b": 1}` or `{"a": {"b": 1}}`,
and renders them nested in every text format and through `toJSONString`.

Rows reach callers through two code paths, both in `StructuredQueryExecutor`, and every read surface goes through one
of them:

- `materialize` collects `GenericRecord`s from `ClickHouseClientWrapper.query`. It serves `/v1/queries/execute`,
  `execute-sql`, Flight SQL's non-streamed statements and every pipeline read (`executeScan`: enrich scan, group
  fetch, preview, Class-1 materialize, aggregate refresh sample).
- `streamed` takes rows from `ClickHouseClientWrapper.stream`, which builds each row's map from the reader. It serves
  the CSV downloads and Flight SQL's streamed statements.

Each cell then goes through `normalize`, which unwraps the client's `ArrayValue` and `EnumValue` but keeps maps as they
are. Arrow and CSV serialize the normalized cell with the same `JsonMapper` as the JSON body, so they all agree on the
flat shape today.

## Goals / Non-Goals

**Goals:**

- Return the stored document from both read paths, so every surface agrees on the nested shape without each one
  changing on its own.
- Leave `map` (`Map(String, …)`) cells alone: their keys are data and may contain dots (`http.method`).

**Non-Goals:**

- Telling a literal dotted key from a nested one. ClickHouse does not store the difference (see the spec scenario on
  dotted keys). Its `json_type_escape_dots_in_keys` setting would, but it changes how values are written and is out of
  scope.
- Changing how object filters, document comparisons or `json_extract_*` work. They run in ClickHouse over its paths
  and never see the client's map.

## Decisions

**Rebuild the document from the decoded paths, chosen by the column's ClickHouse type.** A small
`clickhouse/JsonDocuments` helper turns one `JSON` cell into the nested document. It sorts the cell's paths, splits
each on `.` and walks or creates one map per segment. It recurses into lists and the client's `ArrayValue`, so objects
inside arrays are rebuilt too. A column counts as a document when its `ClickHouseColumn` data type is `JSON`, which a
`Nullable(JSON)` under `join_use_nulls` also reports, or an array whose innermost element type is `JSON`.
`group_uniq_array` over an `object` field returns `Array(JSON)`, and the client decodes each element as the same flat
map, so the same rebuild applies. The helper never guesses from a value's Java class. A `Map` column also decodes to a
`Map`, so a class-based rule would nest `http.method` too.

- *Rejected: rebuild inside `normalize` for every `Map`.* `normalize` has no column type, and a `map` column's dotted
  keys would be nested by mistake.
- *Rejected: ask ClickHouse for the text (`output_format_binary_write_json_as_string = 1`) and parse it with
  Jackson.* That gives ClickHouse's own rendering exactly, but it adds a server setting to every read, and the
  executor still needs the column type to know which string cells to parse. It also changes how numbers decode:
  64-bit integers may come back quoted, depending on `output_format_json_quote_64bit_integers`, and values would lose
  the client's typed decoding. Rebuilding keeps the values exactly as the client decodes them today.

**Apply it where each read path still has the result schema.** `ClickHouseClientWrapper.read` marks the `JSON`
columns once from `reader.getSchema()` and hands each such cell over already rebuilt. `ClickHouseClientWrapper.stream`'s
contract becomes "a row of documents". `StructuredQueryExecutor.materialize` rebuilds through
`JsonDocuments.values(record)`, which reads `record.getSchema()`. A record without a schema, as a unit-test mock has,
passes through unchanged. `ClickHouseClientWrapper.query` keeps returning the client's raw records, because its other
callers read no `JSON` column. `normalize` runs after the rebuild, unchanged.

- *Rejected: a new callback on `stream` that hands the executor the schema.* That changes the stream API and its test
  stubs only to move the same three lines into the executor.

**Order members by key at every level.** Each level is built as a sorted map. The client's `HashMap` order is
arbitrary, so without sorting the same stored document could serialize differently from one read to the next. Key
order is a rule that is easy to state and test. ClickHouse's own text order is not specified, so the spec doesn't
promise to match it.

**A value at a shorter path keeps a longer path whole.** Paths are processed in sorted order, and a prefix always sorts
before the paths that extend it. So the only possible collision is a longer path that meets a value already placed at
one of its prefixes (`a` = 1, then `a.b` = 2). The rest of that path then goes under one literal key at that level
(`"a.b"`). That keeps every member without inventing structure ClickHouse does not have.
ClickHouse accepts such a document, so the case is reachable, and an integration test pins it. Here the rule departs
from ClickHouse's own text on purpose: `toJSONString` repeats the key (`{"a":1,"a":{"b":2}}`), and a JSON parser
keeps only one of the two members.

**A URL key is a leaf.** From a key that begins with a URI scheme and `://`, the rest of the path is one key. OIDC
providers name custom claims by URL (`https://example.com/claims/groups/developer`), and splitting every dot would
read one such claim back as `{"https://example": {"com/claims/groups/developer": [...]}}`, a structure no writer sent.
The dots after the host are no safer: a URL's path may hold dots too (`/v1.2/roles`, `/claims.json`), so the whole
remainder stays one key, and an object stored under a URL key reads back under its full dotted path
(`"https://example.com/app_metadata.plan"`). That is the flat form the client decodes today, so such a member keeps
the shape it has. A scheme is a letter, then letters, digits, `+` or `-`. RFC 3986 also allows `.` in a scheme, but
a dot there is far more likely a level separator, so `a.b://c` stays the member `a` holding the URL key `b://c`. The
rule only applies to a URL that starts a key, never to one inside it: `note:https://x.y` still splits.

- *Rejected: keep only `scheme://host` whole and split the URL's path at its dots.* It nests
  `https://example.com/app_metadata.plan` under the URL key, but it also splits a URL whose path holds a dot, which
  reads back as invented structure exactly like the host case.
- *Rejected: recognize URLs by their host's top-level domain.* It needs a domain list that ages, and it still cannot
  tell a URL's own dots from nesting after the host.

**Empty segments are kept.** Splitting keeps empty segments, so a key `""` or a path such as `a..b` rebuilds the
empty-keyed level it came from rather than dropping it.

**The replaced scenario is renamed in the main spec.** A MODIFIED requirement cannot drop a scenario by name, and
"Nested object members keep their dotted path keys" states the behaviour this change removes. So the scenario is
renamed and rewritten in `openspec/specs/structured-query/spec.md` itself, and the delta's MODIFIED block carries it
under its new name. Archive then merges that block over an identical scenario.

- *Rejected: REMOVED "Response envelope" plus a renamed ADDED copy.* It moves the requirement to the end of the spec.
  It also forces a verbatim MODIFIED copy of "Relative time expressions", only to update its `(see "Response
  envelope")` reference.

## Risks / Trade-offs

- [A client that reads nested members by dotted key breaks] → The fix is the change itself. The 0.25 upgrade guide
  tells analytics consumers to read nested members, and the spec scenario pins the new shape.
- [An enrich pipeline with an `object` input now sends the model the nested form] → It is the shape the pipeline
  wrote and preview shows. Stored outputs do not change until the pipeline next enriches a row. Nothing hashes inputs,
  so no re-enrichment is triggered.
- [A `transform.inputs` JSONata expression that reads a nested member by its dotted key (`"ctx.tags"`) evaluates to
  nothing] → The runner evaluates the expression over the scanned row, which now carries the nested document. ADAS
  only parses it, and a quoted dotted key is valid JSONata, so nothing refuses the expression. The 0.25 upgrade guide
  tells operators to find such pipelines, disable them across the deploy and read the member by its path.
- [Rebuild cost per cell] → One sort and one split per path. Documents hold tens to hundreds of paths, which is small
  next to decoding and serializing the same cell.

## Migration Plan

No migration or configuration. Deploying the build changes the read shape. Rolling back returns the flat shape. No
stored value changes either way.
