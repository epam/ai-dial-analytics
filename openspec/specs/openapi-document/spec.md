# openapi-document Specification

## Purpose

The published OpenAPI description of the `/v1` surface, for client generators and API reviewers. The document
the service serves on `/v3/api-docs` is committed as `docs/openapi.json` in a byte-stable normal form, and the
build fails when the file drifts from the code. Every operation carries an explicit, unique operation id and
exactly one tag. The extensions `x-preview` and `x-internal` tell a generator which operations may still change
and which are not for API clients.

## Requirements

### Requirement: The OpenAPI document is committed as a versioned file

The repository SHALL contain the service's OpenAPI document at `docs/openapi.json`. The file SHALL be the
document `/v3/api-docs` serves for the same commit, after the normalisation defined below, so a consumer can
read the API contract of any commit or release tag without running the service. The file SHALL be produced
only by the regenerate command (`./gradlew updateOpenApi`) and never edited by hand.

#### Scenario: A consumer reads the contract of a release

- **WHEN** a consumer checks out a release tag and reads `docs/openapi.json`
- **THEN** the file describes every `/v1` operation that release serves, with the same paths, parameters,
  request bodies, responses, schemas, operation ids, tags and extensions that `/v3/api-docs` of that release
  returns

#### Scenario: The file is regenerated from code

- **WHEN** a developer changes a controller or DTO annotation and runs `./gradlew updateOpenApi`
- **THEN** `docs/openapi.json` is rewritten from the document the changed code serves, and no other file
  changes

### Requirement: The committed document is normalised to be byte-stable

The committed document SHALL be normalised so that the same code always gives the same bytes, whatever the
host, port, JVM or bean scan order. Every JSON object's keys SHALL be sorted lexicographically, and array
order SHALL be kept as the service serves it. The served top-level `tags` SHALL be sorted by name, because
springdoc's own order for them is hash order. The top-level `servers` member SHALL be removed. The file SHALL be
UTF-8 JSON, pretty-printed with two-space indentation, and end with a single newline. Normalisation SHALL NOT
add, drop or rewrite any other member, so the file is semantically equal to the served document apart from
`servers`.

#### Scenario: Two regenerations of unchanged code

- **WHEN** `./gradlew updateOpenApi` runs twice on the same commit, on different machines or ports
- **THEN** both runs write byte-identical files

#### Scenario: A tag description changes

- **WHEN** a change edits the description of one tag and regenerates the file
- **THEN** the top-level `tags` stay in name order, and the diff touches only that tag's description

#### Scenario: The servers member is not committed

- **WHEN** the served document carries a `servers` entry naming the host and port of the test server
- **THEN** the committed file has no top-level `servers` member

### Requirement: The build fails when the committed document drifts from the code

`./gradlew build` SHALL include a check that compares the normalised served document with
`docs/openapi.json` and fails when they differ. The failure message SHALL name the regenerate command
`./gradlew updateOpenApi` and the first JSON path at which the two documents differ. The check SHALL also fail
when `docs/openapi.json` is missing. The check SHALL run without ClickHouse and without credentials: it
reads the document in-process from the same Spring context the existing PostgreSQL-backed integration tests
use.

#### Scenario: An annotation change without regeneration

- **WHEN** a change edits an `@Operation` summary, adds a request parameter, or renames a DTO field, and
  does not regenerate `docs/openapi.json`
- **THEN** `./gradlew build` fails, naming `./gradlew updateOpenApi` and the JSON path of the first difference

#### Scenario: A regenerated change passes

- **WHEN** the same change also commits the file `./gradlew updateOpenApi` wrote
- **THEN** the drift check passes

#### Scenario: The file is deleted

- **WHEN** `docs/openapi.json` does not exist
- **THEN** `./gradlew build` fails, naming `./gradlew updateOpenApi`

### Requirement: The document does not depend on deployment configuration

The served document SHALL have the same paths, operations, schemas, operation ids, tags, extensions and
security schemes in every deployment that serves it, whatever the authentication mode, the
`DISABLE_SWAGGER_AUTHORIZATION` setting, or feature and integration settings. A handler SHALL NOT be added to
or removed from the document by a configuration property. Configuration decides only whether the document is
served (`API_DOCS_ENABLED`) and whether reading it needs a credential (owned by the `authentication`
capability). That is what lets one committed file stand for every deployment of a release. The build SHALL
fail, naming the controller, when the context the document is generated from does not register a
`@RestController` of the application.

#### Scenario: A controller the document's context leaves out

- **WHEN** a change adds a `@RestController` that the PostgreSQL-backed test context does not register, for
  example one gated by a property that context turns off
- **THEN** `./gradlew build` fails, naming the controller

#### Scenario: Authentication mode does not change the document

- **WHEN** the document is read from an instance in `none` mode and from an instance of the same release in
  `oidc` mode with a valid credential
- **THEN** both documents normalise to the same bytes as the release's `docs/openapi.json`

### Requirement: Published schemas describe the wire format

A schema in the document SHALL accept every body the service accepts and describe every body it writes, so a
client generated from the document can send what the service reads. In particular:

- An enum in a JSON body SHALL publish the values the service writes: lower case, unless the enum pins its own
  token with `@JsonValue`. Reads are case-insensitive, so the written values are also accepted. An enum request
  parameter SHALL publish the spelling its binder accepts: the constant names under Spring's default converter
  (`resolution_policy`), the wire tokens where the handler binds them itself (`kind`, `view`, `state`).
- A polymorphic body whose subtype is chosen by a discriminator property SHALL publish a discriminator `mapping`
  from each value the service reads to that subtype's schema, on the base schema and on every `oneOf` of the subtypes
  a member is published as. Each subtype SHALL pin the discriminator property to the values that select it, so the
  subtypes of a `oneOf` are disjoint for a validator that ignores the discriminator.
- A polymorphic member SHALL publish only the subtypes a body can carry. A subtype the service builds internally and
  never reads or writes (the subquery predicate and scalar subquery of the SQL surface) SHALL NOT be published.
- A member held as an arbitrary JSON value SHALL publish the type its annotation declares, or any JSON value when it
  declares none. It SHALL NOT publish the JSON tree class as a model of its own. An object schema that names no
  members, no `additionalProperties` and no composition, such as a free-form `object` member or request body, SHALL
  publish `additionalProperties: true`: a generator reads an object schema with no properties as an object that may
  hold none. Member annotations SHALL declare the
  OpenAPI 3.1 `types`, never `type`: under 3.1 the generator publishes a member that declares `type` as `string`,
  whatever the type names. The build SHALL fail, naming the member, when a member declares `type` on a field, a
  getter or a constructor parameter, directly or in the item or array schema of an `@ArraySchema`.
- A request member whose `null` the service gives a meaning (absent, none, leave unchanged), as its description or
  its model's documentation says, SHALL admit `null`: in its published `type`, or, for a member that references
  another schema, as `oneOf` the reference and `null`. A literal's `value` admits `null`, which a literal of
  `value_type` `null` carries.
- A response member the service always writes, `null` included, SHALL admit `null`. A reference that admits `null`
  SHALL be published as `oneOf` the reference and `null`, never as the reference with a sibling `type`, which admits
  `null` alone. A response member the service omits when it is `null` is not published as nullable.
- A legacy spelling the service still reads but no client is offered is not published: a saved query chart's
  `y_field` is published as an array, and the single string older clients send is read as a one-element array.
- A request body the handler cannot run without SHALL be published as `required`.
- The build SHALL validate request bodies the service reads against the JSON request schema their operation
  publishes, with a JSON Schema validator under the OpenAPI 3.1 dialect, and fail, naming every body and violation,
  when one does not validate. The bodies cover each request member above whose `null` has a meaning, `null` sent, and
  each free-form request object, the OTLP export bodies included. Each body SHALL also be read as the service reads
  a request body, unknown members refused, so a misspelt member cannot pass for the one it names.

#### Scenario: An enum written in lower case

- **WHEN** the document is read for the `preset` of a pipeline transform
- **THEN** it publishes `chat_completion` and `dial_app_route`, not the constant names

#### Scenario: An enum that pins its own token

- **WHEN** the document is read for the `import_action` of a catalog import entry
- **THEN** it publishes the upper-case tokens the service writes (`CREATE`, `UPDATE`, `SKIP`, `FAIL`)

#### Scenario: An enum request parameter

- **WHEN** the document is read for the `resolution_policy` parameter of `POST /v1/catalog/import`
- **THEN** it publishes the constant names `FAIL_IF_EXISTS`, `SKIP_IF_EXISTS` and `OVERWRITE`

#### Scenario: An enum request parameter its handler binds

- **WHEN** the document is read for the `kind` parameter of `GET /v1/pipelines`
- **THEN** it publishes the wire tokens `aggregate`, `enrich` and `external`, which the handler binds

#### Scenario: A query expression's discriminator

- **WHEN** the document is read for the query expression schema `Expr`
- **THEN** its discriminator maps `field`, `value`, `param`, `fn`, `array`, `case`, `window`, `lambda` and
  `lambda_param` each to its subtype's schema, the page schema `PageSpec` maps `offset` and `cursor` likewise, no schema
  in the document carries a discriminator without a mapping, and every mapping names a schema the document publishes

#### Scenario: A member published as a oneOf of expression subtypes

- **WHEN** the document is read for `expr` of a structured query's output column and for the query's `page`
- **THEN** each `oneOf` carries its base's discriminator and mapping, and `FieldExpr` pins `type` to `field` and
  requires it, so `{"type": "field", "name": "x"}` matches `FieldExpr` alone

#### Scenario: A filter node

- **WHEN** the document is read for `having` of a structured query
- **THEN** it is a `oneOf` of the comparison and logical nodes only, whose `op` values do not overlap, and no
  subquery predicate or relation schema is published

#### Scenario: A JSON-valued member with a declared type

- **WHEN** the document is read for `settings` and `generation` of the dashboard request
- **THEN** `settings` publishes `object` or `null` and `generation` publishes `integer` or `null` (on a create `null`
  counts as absent), the returned dashboard's `settings` publishes `object`, and no schema named `JsonNode` is
  published

#### Scenario: A free-form object

- **WHEN** the document is read for `settings` of the dashboard and widget, in the request and in the response, and
  for the request body of the OTLP export operations
- **THEN** each publishes `additionalProperties: true`

#### Scenario: A null literal

- **WHEN** the document is read for `value` of the query literal `ValueExpr`
- **THEN** its `type` is `string` or `null`, so a filter comparing a field with `{"type": "value", "value_type": "null",
  "value": null}` validates

#### Scenario: A request reference whose null means none or unchanged

- **WHEN** the document is read for `rows` of `PUT /v1/tables/{name}/access`, `ttl` of a schema patch, and `time` of
  a saved query and a dashboard request
- **THEN** each publishes `oneOf` its reference and `null`

#### Scenario: Bodies the service reads validate against the document

- **WHEN** the build validates bodies the service reads, among them a literal with `"value": null`, an access entry
  with `"rows": null`, a dashboard with free-form and `null` `settings` and a `null` `time`, a saved query with a
  `null` `time` and `chart` members, a schema patch with `"ttl": null` and `null` column metadata, a table update
  with `null` `description` and `tag_order`, and OTLP export bodies, against the request schema of their operation
- **THEN** each validates, and a body with a wrong member type, such as a string `settings`, does not

#### Scenario: A member declaring type instead of types

- **WHEN** a change annotates a field, a getter, a constructor parameter or an `@ArraySchema` item with
  `@Schema(type = "integer")`
- **THEN** `./gradlew build` fails, naming the member

#### Scenario: A partially configured chart

- **WHEN** the document is read for `x_field` of a saved query's chart
- **THEN** its `type` is `string` or `null`

#### Scenario: An access entry with no row policy and no column allowlist

- **WHEN** the document is read for `rows` and `columns` of the entry `GET /v1/tables/{name}/access` returns
- **THEN** `columns` publishes `array` or `null`, `rows` publishes `oneOf` the row policy schema and `null`, and no
  reference in the document carries a sibling `type`

#### Scenario: A member whose null leaves a value unchanged

- **WHEN** the document is read for `description` and `sensitive` of a column metadata update in a schema patch
- **THEN** `description` publishes `string` or `null` and `sensitive` publishes `boolean` or `null`

#### Scenario: A catalog import without a file

- **WHEN** the document is read for `POST /v1/catalog/import` and `POST /v1/catalog/import/preview`
- **THEN** each request body is `required`, and its multipart schema requires the `file` part

### Requirement: Every operation has an explicit, unique, stable operation id

Every operation in the document SHALL carry an `operationId` declared explicitly on its handler, never derived
from the Java method name. Ids SHALL be lowerCamelCase, begin with a verb (`list`, `get`, `create`,
`replace`, `update`, `delete`, `execute`, `translate`, `validate`, `preview`, `export`, `import` and the like)
and name their resource (`listPipelines`, `getDashboard`, `executeSqlCsv`). They SHALL be unique across the
whole document. No id SHALL end in the `_<digits>` suffix springdoc appends on a collision. Once released, an
id SHALL change only together with a breaking change to that operation, because a generated client's
method names come from it. The build SHALL fail when any of these rules is broken, and the failure SHALL name
the offending handler.

#### Scenario: A new handler without an explicit id

- **WHEN** a change adds a handler whose `@Operation` declares no `operationId`
- **THEN** `./gradlew build` fails, naming the controller class and method

#### Scenario: Two handlers declare the same id

- **WHEN** two handlers declare the same `operationId`
- **THEN** `./gradlew build` fails, naming both handlers

#### Scenario: Handlers that share a Java method name

- **WHEN** the document is read for the dashboard, saved-query and table handlers whose Java methods are all
  named `create`
- **THEN** each publishes its own resource-named id (for example `createDashboard`, `createSavedQuery`,
  `createTable`) and none carries a `_<digits>` suffix

### Requirement: Every operation carries exactly one tag

Every operation in the document SHALL carry exactly one tag, and every tag in use SHALL be declared in the
document's top-level `tags` with a description. The tag groups the operation by the resource or surface it
serves, so a generator emits one client class per resource. Every declaration of the same tag name SHALL carry
the same description, so the published description doesn't depend on scan order. Tag names SHALL name the
resource only. Stability notes such as "experimental" belong in the description, not the name. The query
surfaces under `/v1/queries` (structured query, SQL, CSV export, translation, SQL validation and schema
discovery) SHALL share the tag `Queries`, and no operation outside `/v1/queries` SHALL carry it. The build SHALL
fail on an operation with no tag or with more than one tag, on a tag name declared with two different
descriptions, and on an operation whose path and `Queries` tag disagree.

#### Scenario: A controller without a tag

- **WHEN** a change adds a controller with no `@Tag`, so its operations publish no tag
- **THEN** `./gradlew build` fails, naming the operations without a tag

#### Scenario: The query surfaces share the Queries tag

- **WHEN** the document is read for `POST /v1/queries/execute`, `POST /v1/queries/execute-sql`,
  `POST /v1/queries/execute-csv`, `POST /v1/queries/translate` and the `/v1/queries` schema discovery reads
- **THEN** each carries exactly the tag `Queries`, the top-level `tags` declares `Queries` once with a
  description that states the surface is experimental, and no operation carries
  `Structured Queries (experimental)`

#### Scenario: A query endpoint declares another tag

- **WHEN** a change adds an operation under `/v1/queries` whose controller declares a tag other than `Queries`
- **THEN** `./gradlew build` fails, naming the operation

#### Scenario: One tag name declared with two descriptions

- **WHEN** two controllers declare `@Tag` with the same name and different descriptions
- **THEN** `./gradlew build` fails, naming both controllers

### Requirement: Non-client operations are marked internal

Operations meant for machine producers rather than API clients SHALL carry the operation-level extension
`x-internal: true`. All other operations SHALL NOT carry it. These operations are the OTLP/HTTP receivers
under `/v1/otel/sink/{sinkName}/v1/*`, which OpenTelemetry exporters call, and the Enrichment Runner data plane
under `/v1/pipelines/{name}`, the contract-header-guarded `POST` handlers other than `preview` and `refresh`.
Marked operations SHALL stay in the served document and in the Swagger UI, because operators still exercise
them there. The marking only tells client generators and renderers they may skip them. The build SHALL fail
when a runner data-plane handler or an OTLP ingest handler is not marked, or when any other handler is.

#### Scenario: The OTLP receivers are marked

- **WHEN** the document is read for `POST /v1/otel/sink/{sinkName}/v1/logs`, `.../traces` and `.../metrics`
- **THEN** each operation carries `x-internal: true`

#### Scenario: The runner data plane is marked, operator surfaces are not

- **WHEN** the document is read for the `POST` handlers under `/v1/pipelines/{name}`
- **THEN** `scan`, `group-rows`, `materialize` and `rows` carry `x-internal: true`, and `preview` and
  `refresh` do not

#### Scenario: Client operations are not marked

- **WHEN** the document is read for `GET /v1/pipelines`, `POST /v1/queries/execute` or `POST /v1/otel/sinks`
- **THEN** none of them carries `x-internal`

#### Scenario: A new runner endpoint is added unmarked

- **WHEN** a change adds a contract-guarded `POST` handler under `/v1/pipelines/{name}` without the
  `x-internal` marking
- **THEN** `./gradlew build` fails, naming the handler

### Requirement: Preview operations are marked x-preview

Operations that are part of the client API but may still change SHALL carry the operation-level extension
`x-preview: true`, published as a JSON boolean. These are exactly the operations under `/v1/queries`, which are
the operations tagged `Queries`: structured query, SQL, CSV export, translation, SQL validation and schema
discovery. All other
operations SHALL NOT carry it. This is the extension DIAL Core uses for endpoints still under development, so
a client generator built against both services can treat ADAS preview operations the same way. Declaring a
`/v1/queries` operation stable means removing its `x-preview` in a change that also updates this requirement.
No operation SHALL carry both `x-preview` and `x-internal`. The build SHALL fail when a `Queries` operation is
not marked, when an operation under `/v1/queries` is not marked whatever its tag, when any other operation is
marked, or when an operation carries both extensions.

#### Scenario: The query surfaces are marked preview

- **WHEN** the document is read for `POST /v1/queries/execute`, `POST /v1/queries/execute-sql`,
  `POST /v1/queries/translate` and `GET /v1/queries/entities`
- **THEN** each operation carries `x-preview: true` as a boolean, not as the string `"true"`

#### Scenario: Stable client operations are not marked preview

- **WHEN** the document is read for `GET /v1/pipelines`, `POST /v1/saved-queries` or `GET /v1/dashboards`
- **THEN** none of them carries `x-preview`

#### Scenario: A new query endpoint is preview by construction

- **WHEN** a change adds a handler to a controller tagged `Queries`, or an operation under `/v1/queries` with
  any tag, without the `x-preview` marking
- **THEN** `./gradlew build` fails, naming the handler or operation

#### Scenario: An operation marked both preview and internal

- **WHEN** a handler carries both `x-preview` and `x-internal`
- **THEN** `./gradlew build` fails, naming the handler
