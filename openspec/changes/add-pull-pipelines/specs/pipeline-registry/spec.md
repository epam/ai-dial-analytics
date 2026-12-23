# Spec Delta

## MODIFIED Requirements

### Requirement: Pipeline registry object

The system SHALL maintain a Postgres-backed registry of **pipelines** — declared row-producing
processes, each writing exactly one **target** table. A pipeline SHALL carry a `name` (the registry
key and the `{name}` in the API path), a `kind`, the `target` table it writes, and an `enabled` flag;
and it MAY carry, as its declaration is authored, its `inputs`, a kind-specific declaration and a
`trigger`. A pipeline is **data, not code**: registering one deploys nothing, and the platform's
generic executor runs it.

`name`, `kind` and `target` SHALL be required at registration, and they are the whole of what
registration requires. The three are not a compromise between strictness and convenience: `name` and
`kind` are the pipeline's identity, and `target` is the object every later authoring step is expressed
against — an `aggregate` pipeline's group keys are derived from the target's `ordering_key` and its
measures are checked against the target's columns, and an `enrich` pipeline's authored outputs are
**keyed by** target column name. A pipeline with no target could be stored but not meaningfully
continued. Keeping `target` required also keeps its `UNIQUE` constraint, its foreign key and its
`ON DELETE CASCADE` meaningful, so a pipeline cannot outlive the table it writes.

`kind` SHALL be a closed set. `aggregate`, `enrich` and `pull` SHALL be
implemented; the `kind` SHALL select both the declaration's vocabulary and **where the pipeline runs** — an `aggregate` pipeline is
refreshed by ADAS on its own cron, an `enrich` pipeline is driven by the Enrichment Runner through
the pipeline-scoped data plane, except for its Class-1 case which ADAS materializes in-database, and a `pull`
pipeline's source is fetched by the Enrichment Runner on the pipeline's cron and written by ADAS (see
[pull-pipeline](../pull-pipeline/spec.md)). A request naming an unimplemented kind SHALL be rejected with HTTP 422 naming the implemented kinds.
The unimplemented members SHALL therefore be part of the accepted vocabulary rather than omitted
from it — an omitted member is a deserialization failure, answered with a generic HTTP 400 that
names neither the offending value nor the alternatives, which is not the contract above. Only an
implemented kind is ever persisted.

`kind` SHALL be immutable: a different transform over the same target is a different pipeline, and a
patch that changes it SHALL be rejected.

**One pipeline per target**: a target table SHALL have at most one pipeline **of any kind**,
enforced by a database `UNIQUE (target)` constraint, and registering a second pipeline for the same
target SHALL be rejected with HTTP 409. This SHALL hold across kinds rather than by disjointness of
target shapes. The reasons are per-kind and both stand: a rollup's target replaces rows by key, and
an enrichment's target is a `ReplacingMergeTree` with full-row replace by grain, and a `pull` target is
compared with its source as a whole, so two pipelines
writing the same target would clobber each other's columns. Multi-label output is expressed as one
declaration emitting multiple output columns, not as a second pipeline.

`inputs` SHALL name at most one input table (multi-source input is post-v1). An `aggregate` pipeline
SHALL name its input **by the time it is armed**; an unarmed one MAY omit it while its declaration is
being authored. An `enrich` pipeline MAY omit it at any time, which SHALL mean "read the target
enrichment's own parent source"; the **compiled** projection SHALL echo the resolved input so a caller
can see what was chosen, and the **authored** projection SHALL echo the stored value — absent when the
pipeline declared none — so that a read fed back into a patch does not promote an inherited input into
a declared one. A `pull` pipeline reads no table and SHALL NOT declare `inputs`. The input SHALL NOT be the pipeline's own target — a
pipeline that reads what it writes SHALL be rejected with HTTP 422.

Pipeline registration, mutation, and deletion SHALL require `REGISTRY_ADMIN` in `oidc` mode; per-table
grants SHALL NOT authorize them. **Reading** a pipeline SHALL require `REGISTRY_READ`, which the
`READ_ONLY_ADMIN` bundle holds.

`REGISTRY_READ` is the same reach the previous rule described — "any mapped application role" — named as
a privilege instead of as the absence of a narrower one. The reasoning is unchanged and is what makes it
a *registry* privilege rather than a table one: the declaration is the answer to "what populates this
table, and is it running", which is the question the read-only catalog role exists to answer, and
withholding it while the table catalog and schema discovery were open to that role made the registry read the only closed catalog read, without closing anything the role could
not already reach.

Being its own privilege has one consequence worth stating: `REGISTRY_READ` neither confers nor is
conferred by any table privilege. A caller holding `TABLE_READ` on every table cannot list pipelines, and
a caller holding `REGISTRY_READ` can enumerate pipelines whose sources it cannot read — which is sound
precisely because a read exposes no row value (below). A read
therefore exposes the declaration in full — `filter`, `expression`, measures, bindings, the `enrich`
kind's `transform` including its prompt, and the **names** of `sensitive` columns the declaration
references. What a read SHALL NOT expose is any `sensitive` column **value**; see **A pipeline read
carries no row values**.

The prompt SHALL be visible to this role because the prompt **is** the declaration — the answer to
"what populates this table" — and the pipeline read is the only place that question is answered. The
prompt therefore appears in **both** projections, the authored one included.

**A read of an historical revision** (`GET /v1/pipelines/{name}/revision/{revision}`) SHALL be
understood to return the stored declaration **re-serialized in the current shape**, not the bytes
that were stored. A member that has since stopped being part of a declaration is therefore silently
absent from a revision read, even though the revision recorded it. This is a stated limitation rather
than a behaviour to rely on; returning the raw stored JSON for a revision read is the fix and is not
specified here. One instance: a revision recorded before the transform was inlined named its evaluator
by reference, which the current shape has no member for, so a revision read of it answers with no
transform and no evaluator reference at all. It is also why the persistence codec's tolerance of
unknown stored members is **permanent**: stored declarations are deliberately not rewritten when the
request vocabulary changes.

#### Scenario: Register a pipeline

- **WHEN** `POST /v1/pipelines` is called with a valid declaration of an implemented kind
- **THEN** the response is 201 with the stored pipeline, `enabled: false`

#### Scenario: Register a pipeline with identity and target alone

- **WHEN** `POST /v1/pipelines` is called with only `name`, `kind` and `target`
- **THEN** the response is 201 with the stored pipeline, `enabled: false`, and the declaration members
  the caller did not supply are absent from the read rather than served as empty — `trigger` included,
  which is absent rather than `{}` — with one exception: an `aggregate` pipeline's `trigger.kind`
  defaults to `schedule` and is served as such

#### Scenario: A registration with no target is rejected

- **WHEN** `POST /v1/pipelines` is called with `name` and `kind` and no `target`
- **THEN** the request is rejected and nothing is persisted

#### Scenario: A second pipeline for the same target is rejected

- **WHEN** `POST /v1/pipelines` names a `target` that already has a pipeline
- **THEN** the request is rejected with HTTP 409 and nothing is persisted

#### Scenario: The one-writer rule holds across kinds

- **WHEN** `POST /v1/pipelines` registers an `enrich` pipeline whose `target` is already written by
  an `aggregate` pipeline, or the reverse
- **THEN** the request is rejected with HTTP 409 by the same constraint, not admitted because the two
  kinds were once separate registries

#### Scenario: Register a pull pipeline

- **WHEN** `POST /v1/pipelines` is called with `kind` `pull`, a `name` and an existing `target`
- **THEN** the response is 201 with the stored pipeline, `enabled: false`

#### Scenario: An unimplemented kind is rejected

- **WHEN** `POST /v1/pipelines` is called with a `kind` that is part of the vocabulary but not
  implemented
- **THEN** the request is rejected with HTTP 422 naming the implemented kinds

#### Scenario: A pipeline reading its own target is rejected

- **WHEN** `POST /v1/pipelines` names the same table in `inputs` and `target`
- **THEN** the request is rejected with HTTP 422 (a cycle)

#### Scenario: An enrich pipeline may omit its input

- **WHEN** `POST /v1/pipelines` registers an `enrich` pipeline with no `inputs`
- **THEN** the pipeline is accepted and reads its target enrichment's parent source, and the compiled
  projection echoes that resolved input while the authored projection omits `inputs`

#### Scenario: A revision read is re-serialized in the current shape

- **WHEN** `GET /v1/pipelines/{name}/revision/{revision}` reads a revision stored before a member
  stopped being part of the declaration vocabulary
- **THEN** the response carries the declaration in the current shape, with that member absent, and the
  read succeeds rather than failing on the unknown stored member

#### Scenario: A pre-fold revision read carries no transform and no evaluator reference

- **WHEN** `GET /v1/pipelines/{name}/revision/{revision}` reads an `enrich` pipeline's revision
  recorded before the fold
- **THEN** the response carries the declaration in the current shape, with no `transform` and no
  `evaluator_name`, and the read succeeds

#### Scenario: An aggregate pipeline may omit its input while unarmed

- **GIVEN** `POST /v1/pipelines` registers an `aggregate` pipeline with no `inputs`
- **THEN** the pipeline is created disabled
- **AND WHEN** it is later armed with a declaration otherwise complete — a `trigger.cron` included —
  but still no `inputs`
- **THEN** arming is refused with HTTP 422 naming the absent `inputs`; without a cron it is refused
  first for `trigger.cron`, since the defaulted `schedule` trigger is checked before the inputs

#### Scenario: The kind cannot be changed

- **WHEN** `PATCH /v1/pipelines/{name}` supplies a different `kind`
- **THEN** the request is rejected with HTTP 422 and the stored kind is unchanged

#### Scenario: A patch may restate the identity it read, but not change it

- **WHEN** `PATCH /v1/pipelines/{name}` carries a `name` and `kind` equal to the pipeline's own — the shape
  a full-body or read-modify-write caller sends
- **THEN** the request is accepted and neither member has any effect

#### Scenario: A patch naming another pipeline is refused, not applied to the path's

- **WHEN** `PATCH /v1/pipelines/{name}` carries a `name` other than the one in the path, whether or not it
  also carries a declaration
- **THEN** the request is rejected with HTTP 422 and the pipeline the path names is left untouched

`name` and `kind` are therefore part of the patch vocabulary while remaining unpatchable, and the check
SHALL precede the enable-only short-circuit: neither member is a declaration, so a body carrying only a
foreign `name` and an `enabled` flag would otherwise flip the pipeline in the URL rather than being
refused — the one failure of this kind that acts on a pipeline the caller did not mean to touch.

#### Scenario: Pipeline management requires admin

- **WHEN** a caller holding no `REGISTRY_ADMIN` invokes a mutating `/v1/pipelines` registry endpoint in
  `oidc` mode — register, patch, or delete
- **THEN** the request is rejected with HTTP 403

#### Scenario: A read-only admin may read the registry

- **WHEN** a caller holding only the `READ_ONLY_ADMIN` bundle calls `GET /v1/pipelines`,
  `GET /v1/pipelines/{name}`, or `GET /v1/pipelines/{name}/revision/{revision}` in `oidc` mode
- **THEN** each request succeeds with the same body a fully-privileged caller receives, field for field

#### Scenario: A read-only admin sees the declaration, prompt included

- **WHEN** a caller holding only the `READ_ONLY_ADMIN` bundle reads an `enrich` pipeline whose transform
  carries a prompt template, and whose `filter` references a column marked `sensitive`
- **THEN** the response carries the transform's prompt template and the `filter` text naming that
  column, because both are declaration rather than row content

#### Scenario: A caller with no application role still cannot read the registry

- **WHEN** a caller holding no `REGISTRY_READ` — including one authorized entirely by per-table grants,
  and one holding `TABLE_READ` over every table — calls any `GET /v1/pipelines` endpoint in `oidc` mode
- **THEN** the request is rejected with HTTP 403; a table privilege SHALL NOT authorize a registry read
  any more than it authorizes a registry write

#### Scenario: Operator actions on a pipeline still require full admin

- **WHEN** a caller holding `REGISTRY_READ` but not `REGISTRY_ADMIN` calls
  `POST /v1/pipelines/{name}/preview` or `POST /v1/pipelines/{name}/refresh`
- **THEN** the request is rejected with HTTP 403, because each executes a query against the input or
  writes rows to the target rather than reporting registered state. `DATA_SYNC_OPERATE` does not
  authorize them either: it covers advancing ingestion without reference to a stored declaration

#### Scenario: Widening the registry read does not widen the data plane

- **WHEN** a caller holding only the `READ_ONLY_ADMIN` bundle, and no `write` grant on the pipeline's
  target, calls `POST /v1/pipelines/{name}/scan`, `/group-rows`, `/materialize`, or `/rows`
- **THEN** the request is rejected by the pipeline's own grant check, which now requires `TABLE_READ` on
  the read source **and** `TABLE_WRITE` on the target (see `enrichment-runtime`); `REGISTRY_READ` SHALL
  NOT authorize any pipeline-scoped data-plane call
