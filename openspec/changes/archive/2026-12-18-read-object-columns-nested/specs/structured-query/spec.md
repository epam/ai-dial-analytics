# Spec Delta

## MODIFIED Requirements

### Requirement: Response envelope

The system SHALL return query results as a response object carrying a `rows` array and a nullable
`totalCount`. Each row SHALL be a field-name → value map produced from the ClickHouse client's
records. Every projected column SHALL be present in every row, carrying a JSON `null` when its value
is null (notably an unmatched LEFT-JOINed enrichment column) — a null cell SHALL NOT be dropped from
the row object, so the row's key set matches the requested projection. Values SHALL be serialized in
their natural JSON form, with the ClickHouse client's internal array wrapper unwrapped **at every
depth**: an `array` cell SHALL serialize as a JSON array, and an `object` cell SHALL serialize as a
JSON object whose nested arrays are themselves JSON arrays — never the wrapper's own field shape
(`{"array": [...], "arrayOfObjects": [...]}`). An `object` cell SHALL be the **nested document the
column stores**, never the flat path map the ClickHouse client decodes it as: a stored
`{"ctx": {"tags": [...]}}` reads back as the member `ctx` holding the member `tags`, never as a
member `"ctx.tags"`. Every object inside an array in the cell SHALL be nested the same way, at any
depth. So SHALL every element of a column that collects `object` values into an array, such as
`group_uniq_array` over an `object` field. Each object's members SHALL be in key order, so a stored
document always serializes the same way. A key that itself contains a dot SHALL read back nested, as
ClickHouse renders it, because the `JSON` column does not tell `{"a.b": 1}` from `{"a": {"b": 1}}`.
The exception is a **URL key**, one that begins with a URI scheme and `://` (a namespaced claim such
as `https://example.com/roles`): from that key on, the rest of the path SHALL stay one key, because
its dots belong to the URL. The key reads back whole, and a member stored under it reads back under
its full dotted path (`"https://example.com/app_metadata.plan"`), where ClickHouse's own rendering
would split both at every dot. Where a path cannot nest because a shorter path of the same cell
holds a value (a stored `{"a": 1, "a.b": 2}`), the longer path SHALL keep the rest of its path as
one literal key at the level where the two meet (`{"a": 1, "a.b": 2}`), so no member is lost. A
`map` cell is not a document: its keys SHALL be returned exactly as stored, dots included. A member
whose stored value is null is **not materialized by the column at all**, so it is absent from the
row object rather than present as `null`. A null element *inside* an array (a stored `["a", null]`)
SHALL serialize as JSON `null` in place, and no nested null SHALL fail the request. The `totalCount`
SHALL be populated only for row-mode queries that opt in via the offset page's `include_total`,
computed as a separate count of the same filter; otherwise it SHALL be null.

#### Scenario: Total count returned when requested

- **WHEN** a row-mode query sets the offset page's `include_total` to true
- **THEN** the response `totalCount` is the count of all rows matching the filter, independent of the
  page's offset and limit

#### Scenario: Total count omitted by default

- **WHEN** a query does not request the total (or is aggregate-mode)
- **THEN** the response `totalCount` is null and only `rows` is populated

#### Scenario: Null projected cell is preserved in the row

- **WHEN** a row-mode query projects an enrichment column whose row has no matching enrichment record
  (so the LEFT-JOINed value is null)
- **THEN** the result row still contains that column's key with a JSON `null` value, rather than
  omitting the key

#### Scenario: Arrays nested inside an object cell serialize as JSON arrays

- **WHEN** a row-mode query projects an `object` column whose stored value contains an array member, directly or inside a nested object (e.g. `{"roles": ["admin"], "ctx": {"tags": ["a"]}}`)
- **THEN** the response renders those members as JSON arrays, not as the ClickHouse client's array-wrapper object

#### Scenario: Null array elements inside an object cell are preserved

- **WHEN** a row-mode query projects an `object` column whose stored value contains a null array element (e.g. `{"roles": ["a", null]}`)
- **THEN** the request succeeds and the element renders as JSON `null` in place

#### Scenario: Null object members are absent, not null

- **WHEN** a row-mode query projects an `object` column whose stored value had a null member (e.g. `{"sub": null}`)
- **THEN** the request succeeds and the `sub` key is absent from the object — the `JSON` column never materialized the path — rather than present with a `null` value

#### Scenario: Nested object members read back nested

- **WHEN** a row-mode query projects an `object` column whose stored value nests objects (e.g. `{"ctx": {"tags": ["a"], "depth": {"level": 2}}}`)
- **THEN** the cell is `{"ctx": {"depth": {"level": 2}, "tags": ["a"]}}`, and no member of it is a dotted key such as `"ctx.tags"`

#### Scenario: Objects inside an array read back nested

- **WHEN** a row-mode query projects an `object` column whose stored value holds an array of objects that themselves nest (e.g. `{"items": [{"meta": {"id": 1}}, {"meta": {"id": 2}}]}`)
- **THEN** each element of `items` is an object holding the member `meta`, never a member `"meta.id"`

#### Scenario: Objects collected into an array read back nested

- **WHEN** an aggregate query projects `group_uniq_array` over an `object` field whose stored value nests an object (e.g. `{"ctx": {"tags": ["a"]}}`)
- **THEN** each element of the array is an object holding the member `ctx`, never a member `"ctx.tags"`

#### Scenario: Object members are in key order

- **WHEN** a row-mode query projects an `object` column whose stored value is `{"b": 1, "a": {"d": 2, "c": 3}}`
- **THEN** the cell serializes as `{"a":{"c":3,"d":2},"b":1}`

#### Scenario: A dotted key reads back nested

- **WHEN** a row-mode query projects an `object` column whose stored value is `{"a.b": 1, "a": {"c": 2}}`
- **THEN** the cell is `{"a": {"b": 1, "c": 2}}`: the dotted key is read as the path it is stored as

#### Scenario: A URL key reads back whole

- **WHEN** a row-mode query projects an `object` column whose stored value is `{"https://example.com/roles": ["admin"], "https://example.com/app_metadata": {"plan": "pro"}, "ctx": {"https://example.org/tags": ["t"]}}`
- **THEN** the cell is `{"ctx": {"https://example.org/tags": ["t"]}, "https://example.com/app_metadata.plan": "pro", "https://example.com/roles": ["admin"]}`: no key is split inside a URL, and the member stored under a URL key keeps its full path as its key

#### Scenario: A value at a shorter path keeps a longer path whole

- **WHEN** a row-mode query projects an `object` column whose stored value is `{"a": 1, "a.b": 2}`
- **THEN** the cell is `{"a": 1, "a.b": 2}`: both members are present, the second under the literal key `"a.b"`

#### Scenario: A map cell keeps its dotted keys

- **WHEN** a row-mode query projects a `map` column whose stored value has the key `http.method`
- **THEN** the cell holds the key `"http.method"` as stored, not a nested `http` object

#### Scenario: Every read surface returns the nested document

- **WHEN** the same `object` cell with a nested member is read through `/v1/queries/execute`, a CSV download, Flight SQL and an enrich pipeline's input read, whether the surface collects its rows or streams them
- **THEN** each carries the same nested document
