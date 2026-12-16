## MODIFIED Requirements

### Requirement: Static governance gate on arming and execution

The system SHALL statically validate an `enrich` pipeline's declaration at every moment the
declaration is about to mean something and has not already been judged — a write that leaves the
pipeline **armed** (`enabled: true`, whether by `POST /v1/pipelines`, `PATCH /v1/pipelines/{name}` or
the enable path) and `POST /v1/pipelines/{name}/preview` of a **disabled** pipeline. It SHALL NOT run
on a write that leaves the pipeline disabled, nor on a preview of a pipeline that is **enabled**: an
armed pipeline's declaration was gated at the instant it was armed, so re-asking would refuse a
preview for drift the operator did not cause. The two halves of that rule are one rule read twice —
the gate runs where a declaration is about to act and nothing has yet vouched for it. Each failure
SHALL be rejected with HTTP 422 (except entitlement and immutability, which keep their own codes) with
detail identifying the failing check. Throughout this requirement a **gated request** means one of
those two moments, and every scenario below that says "the request is rejected" means a gated request;
the same declaration written to a disabled pipeline is stored without complaint, because an author
composing a declaration is at a stage rather than in error.

**The four data-plane entry points SHALL NOT run this gate.** `…/scan`, `…/group-rows`,
`…/materialize` and `…/rows` refuse a declaration whose required members are **absent**, and
`…/materialize` additionally re-checks the result-type fit against the bound target column and the
row-grain rule against the read source's `identity_column`. Nothing else of this gate reaches them,
because importing it would stop a running pipeline — or a paused one's reads — for drift the operator
did not cause and cannot see from there. The two writing entry points, `…/materialize` and `…/rows`,
additionally refuse a disabled pipeline with HTTP 409, so nothing is written from a declaration that
was never armed (see
[enrichment-runtime](../enrichment-runtime/spec.md), "The governed data plane refuses an absent
declaration, and materialize re-checks two rules"). A refusal one of those endpoints **already owns**
unconditionally is untouched by this and stays unconditional in either state — the no-transform
refusal below, and the null `trigger.group_by` crash fix — because turning a server fault into a
refusal is not a new gate.

**The gate has two halves and only one of them is deferred.** *Derivation* — resolving the output
mapping from the declaration's outputs against the target's columns — SHALL run on **every**
declaration write, armed or not, best-effort: where it resolves it replaces the stored mapping, and
where it cannot (no transform yet, an output naming a column that does not exist) it SHALL leave the
stored mapping untouched rather than writing an empty one. This is not politeness towards the author;
`output_bindings` is the only record of which columns the pipeline writes, and the schema patch guard
that protects those columns resolves them from it (see "A column an enrich pipeline writes is
protected against drop and rename"), so a write that erased the derived mapping would disarm that
guard and let a column the pipeline writes be dropped. *Refusal* — every check that throws — is the
half that runs only on a gated request. A derived member SHALL be stored as an **empty collection,
never null**, so a partially authored declaration has one representation everywhere.

Every refusal this gate produces SHALL carry the one code **`pipeline_validation_failed`**, whether
the problem is a declaration member that is **absent** or one that is present and defective, and SHALL
report **one problem per refusal**, which is the shape every other refusal on this surface already
has. An author arming a half-finished declaration is therefore told what to fix one round trip at a
time, in the messages the gate already writes — "a transform requires at least one output",
"trigger.kind is required". A single response carrying every problem at once, keyed by field, is a
payload of its own and belongs to a change of its own.

**The entitlement check moves with the refusal half, and this requirement SHALL say what that is worth
on each surface rather than describe a caller who cannot exist.** Entitlement to a column is the calling
identity's effective read-column policy on the table that owns it (see "Sensitive-column entitlement"): one
predicate decides it, admitting every caller when security is off. The authoring surfaces —
`POST /v1/pipelines`, `PATCH /v1/pipelines/{name}`, `…/preview` and `…/refresh` — require `REGISTRY_ADMIN`,
which confers no table privilege, so on those surfaces the in-gate check is **reachable**: a gated request by an
author whose effective read-column policy excludes a column the declaration reads is refused
`403 column_not_entitled`, and an author holding only `REGISTRY_ADMIN` is judged as a `non_sensitive` reader, so it
is refused every `sensitive` column. Such an author may store a disabled declaration naming that column, and is
refused when it arms or previews it. The check is equally load-bearing on the data plane: the scan and
group-assembly endpoints, `/materialize` and `/rows` are reachable by an identity holding the target
enrichment's WRITE grant without `REGISTRY_ADMIN`, and re-apply the check against the calling identity on
every call (see [enrichment-runtime](../enrichment-runtime/spec.md)). Storing a disabled declaration that names
a sensitive column reads nothing: the derivation half reads the target's column list only, and the
scheduler never selects a disabled pipeline.

The gate SHALL enforce: (1) the
`target` exists, is `ACTIVE`, and is kind=enrichment, and every one of the declaration's **resolved**
outputs names a column that exists on it, at a type the shared JSON→ClickHouse type-mapping util
accepts; (2) the pipeline's **read source** resolves — a declared `inputs` entry names an existing `source`-kind
table, and an omitted one defaults to the target enrichment's `source_table` — and satisfies the
grain-key-reachable and scan-metadata invariants (see "A pipeline's read source is declarable");
(3) `filter` parses under the existing Calcite SQL front-end, is boolean over the read source's
**entity fields**, uses the bounded grammar (no joins/subqueries/CTEs), and is **entity-scoped** (see
below), with referenced columns extracted; (4) the `transform` block is present and internally
consistent for its `type`; (5) `trigger.kind ∈ {schedule, group}` and the trigger's
declaration is internally consistent; (6) the type-specific checks; (7) the group-trigger checks below.

"**Resolved** outputs" is load-bearing wherever it appears in this requirement: outputs are read
through the single accessor that returns `transform.outputs` when present and `transform.output_vars`
otherwise (see "A transform's outputs are one fact in two stored shapes"). The gate SHALL require at
least **one resolved output**, never at least one `outputs` entry — a declaration folded from an
old-shape evaluator version has no `outputs` at all, and a gate that demanded that member would refuse
every pipeline the fold migration produced.

**Entity-scoping.** Every governed SQL fragment a pipeline carries — `filter`, `trigger.ready_when.signal`,
`trigger.member_select.prefer_sql`, and a `sql` transform's output expressions — is validated by embedding it in
a statement over the pipeline's **read source**, so the gate SHALL additionally confirm that what the front
end accepted actually reads that source's entity: the translated statement's entity SHALL equal the
pipeline's read source (compared case-insensitively), and every referenced column SHALL be either a declared
column of that source (matched on either its logical `name` or its `source_name`) or the **qualified**
flat name `<enrichment>.<column>` of a column of one of that source's `ACTIVE` enrichments. Both are
rejected with HTTP 422 `pipeline_validation_failed`. Making the read source declarable SHALL NOT weaken
either check: a pipeline reads exactly one source table, and entity-scoping is what confines it to that
source and the enrichments reached through its own grain joins.

Neither check is redundant with the front end. A fragment that supplies its own `FROM` clause — an
expression ending in a SQL line comment, say — parses as a single valid `SELECT` over a *different*
table, and the sensitive-column entitlement check resolves referenced columns against the
**pipeline's read source's** entity, where such columns are absent, so it would find nothing to
gate. Separately, the query model publishes an enrichment's columns only under their qualified flat
name, so a fragment naming an enrichment column of some *other* source, or naming an enrichment
column under a bare unqualified spelling, parses cleanly against no field the pipeline's own
statement joins — and the rendered statement would reference a table absent from its own `FROM`
clause, which ClickHouse rejects at execution. Rejecting both on every gated request keeps the
entitlement gate total — no declaration runs without having passed it — and turns an execution
failure into the validation failure it always was.

The gate SHALL be **dispatched on the declaration's `transform.type`**:

- **`llm`** — the declaration SHALL carry a non-blank `model`; and every `transform.inputs` JSONata
  expression and every resolved output's `jsonata` SHALL parse (static parse only — runtime evaluation
  is the runner's). The `request_template`'s placeholder check needs **no carve-out any more** — see
  "A transform's template placeholders are validated against the pipeline's trigger grain", which owns
  the rule and times it to "armed or previewed". That was the one check already living at the arming
  boundary, and the carve-out existed only because the rest of this gate ran on register; with the
  whole refusal half timed the same way the two agree by construction.
- **`sql`** — `model` SHALL NOT be required and JSONata SHALL NOT be parsed (there is none); every
  resolved output expression SHALL pass Class-1 expression governance (see
  [class1-enrichment](../class1-enrichment/spec.md)); the pipeline SHALL declare no `transform.inputs`, SHALL
  declare at least one output resolving to a column on the target, and it SHALL target
  an enrichment keyed on the **read source's**
  identity column; and the `group` trigger SHALL be rejected, because a group-grain deterministic pipeline
  is an aggregation.

Because the source is now always in hand wherever an expression is read, a `sql` transform's
expressions SHALL be validated at **every gated request** — the arming write and a disabled pipeline's
preview — and an expression naming a column the
read source does not have SHALL be refused there rather than at the next materialize. What this loses against the earlier
"validated at registration, patch and read alike" is only the moment: the expression is still never
executed unvalidated, and the author who wants the answer before arming has preview, which on a
disabled pipeline runs this check in full.

**"At read" SHALL NOT mean that a read of the declaration can be refused.** The fold migration copies a
stored declaration verbatim by design, so it can produce a declaration this gate rejects — an
`array<string>` type token in a folded `output_vars`, an expression naming a column the source has since
lost. A read that refused such a pipeline would make it unrepairable, because `GET … ?view=source` is
the only way to obtain the body a patch would fix it with. `GET /v1/pipelines/{name}` and
`GET /v1/pipelines` SHALL therefore always serve the authored declaration, and a validation failure
encountered while resolving the **compiled** projection SHALL omit that entry from a listing and log it
(as the feed already does for an unresolvable mapping) rather than failing the whole read. Refusal
belongs to an arming write, a preview and an execution.

An **incomplete** declaration reaches that same omission by a different road, and SHALL NOT be logged
as an error when the pipeline is disabled: a disabled pipeline whose compiled projection does not
resolve is the expected state of a declaration being authored, not a fault, and a listing that logged
one line per draft would bury the drifted declarations the log exists to surface. The compiled
projection of a single named pipeline is a different question — the caller asked for that pipeline's
compiled form specifically — and is refused rather than emptied; the `pipeline-registry` capability
owns that refusal and its code.

The **output mapping SHALL be derived, not declared**. `output_bindings` SHALL NO LONGER be accepted
on `POST /v1/pipelines` or `PATCH /v1/pipelines/{name}` — it is an unrecognized member, refused with
HTTP 400 `bad_request` naming the field — and the mapping SHALL instead be resolved by matching each
of the declaration's resolved output names against the target enrichment's columns. The gate SHALL
derive it on **every** declaration write — register, patch, arming or not — and SHALL persist it with
the declaration, so every write path keeps an exact allow-list of the columns the pipeline may write.
Derivation is the half that is never deferred precisely because that allow-list is load-bearing
elsewhere: where the outputs do not yet resolve, the write SHALL keep the mapping it had rather than
replace it with an empty one, so the columns a pipeline writes stay declared through every
intermediate save of an edit.

A derived binding's `column` SHALL be **the target enrichment's physical column name** (its
`source_name`). Both write paths address the target physically — the Class-1 materialize statement
renders the column list into an `INSERT`, and the pipeline-scoped write-back reconciles caller rows
against the target's physical columns — so resolving the spelling at declaration time is what keeps a
renamed column writable instead of failing at execution. A pipeline read back through the API therefore
reports the physical column.

The mapping SHALL be **one-to-one** by construction: an output name SHALL be declared at most once, and
it SHALL be matched against the target column's **exposed `name` only** —
deliberately not against `source_name` as well, which would make a name ambiguous in principle and
could resolve two outputs onto one physical column. A name matching only a column's `source_name` SHALL be
rejected with HTTP 422 naming the exposed spelling to use.

A **`transform.inputs` entry's** `column` SHALL name a field of the read source's entity, under the same
resolution as a governed fragment's column reference: a source column under either spelling, or an
enrichment column under its qualified flat name. An entry naming no field of the entity SHALL be
rejected with HTTP 422 `pipeline_validation_failed`.

The **group-trigger checks** SHALL be:

1. `trigger_kind = group` ⇒ `trigger.group_by` is present and **resolves to the target enrichment's
grain key**: either equal to it, or the qualified flat name of an enrichment column whose last
segment is it. Any other value SHALL be rejected, because the enrichment is physically keyed on its
grain and collapses by it, so a pipeline grouping by another column would write many groups onto one
key. Since the grain key is also required to be reachable on the pipeline's read source's entity, a
`group` pipeline always groups the rows it reads by a value those rows carry. 2. `trigger.group_by`
and `trigger.ready_when` SHALL be rejected on a non-`group` trigger. This is the enforceable form of
"`schedule` stays row-grain": a grain key carries no row-vs-group marker, so the gate constrains
the *declaration* rather than inferring the grain's nature. 3. `trigger.ready_when.signal`, when
present, SHALL parse under the same bounded Calcite grammar as `filter`, SHALL be boolean over the
**read source's entity fields**, and its referenced columns SHALL run the sensitive-column
entitlement check. 4. `trigger.ready_when.idle` and `trigger.ready_when.max_staleness`, when
present, SHALL parse as positive durations (both the short form `10m` and ISO-8601 `PT10M` are
accepted); `trigger.ready_when.cost_ceiling`, when present, SHALL be a positive integer. 5.
`trigger_kind = group` ⇒ `trigger.ready_when` SHALL declare at least one of `signal`, `idle`, or
`max_staleness`. A readiness declaration with none would mark a group dirty forever and never ready,
so the pipeline would silently do nothing.

Note (the model check): the gate does NOT verify that an `llm` transform's `model` names a
live DIAL deployment — ADAS has no deployment-listing client to reuse (only caller-key
introspection). Live deployment verification is deferred; only a non-blank model is enforced here.

#### Scenario: An output naming no target column is rejected

- **WHEN** a declaration carries an output whose name matches no column of the
  target enrichment
- **THEN** the request is rejected with HTTP 422 and error code `pipeline_validation_failed` naming
  the output, and stating that an output resolves to a target column of the same name

#### Scenario: An output whose target column has an incompatible type is rejected

- **WHEN** a declaration carries an output binding to a target column of a type the
  shared type mapping does not accept
- **THEN** the request is rejected with HTTP 422 and error code `pipeline_validation_failed`

#### Scenario: A derived binding names the column's physical spelling

- **WHEN** a declaration carries an output matching a target column whose logical `name`
  differs from its `source_name`
- **THEN** the pipeline is accepted, the derived and returned binding names the column's
  `source_name`, and both write paths address the column ClickHouse actually carries

#### Scenario: An output matching only a column's source_name is rejected

- **WHEN** a declaration carries an output name matching a target column's `source_name`
  but not its exposed `name`
- **THEN** the request is rejected with HTTP 422 naming the exposed spelling to declare instead

#### Scenario: A declared output_bindings member is refused by name

- **WHEN** `POST /v1/pipelines` or `PATCH /v1/pipelines/{name}` carries `output_bindings`, whether or
  not it agrees with what would have been derived
- **THEN** the request is rejected with HTTP 400 `bad_request` naming the field, and nothing is
  persisted

#### Scenario: A target column no output writes keeps its existing values

- **WHEN** a target enrichment carries a column that the declaration declares no output for
- **THEN** the pipeline is accepted, that column is absent from the derived mapping, and it is never
  written — so a deprecated column retains its historical values

#### Scenario: Unparseable or unbounded filter is rejected

- **WHEN** `filter` fails to parse, is not boolean, references columns reachable on neither the
  pipeline's read source nor its `ACTIVE` enrichments, or uses a join/subquery/CTE
- **THEN** the request is rejected with HTTP 422 and error code `pipeline_validation_failed`

#### Scenario: Governed SQL reaching outside the pipeline's read source's entity is rejected

- **WHEN** a pipeline's `filter`, `trigger.ready_when.signal`, `trigger.member_select.prefer_sql`,
  or `sql` output expression resolves against an entity other than the pipeline's read source, or
  references a column that is neither that source's own nor the qualified `<enrichment>.<column>` of
  one of that source's `ACTIVE` enrichments
- **THEN** the request is rejected with HTTP 422 and error code `pipeline_validation_failed`, rather
  than passing the gate with an unentitled column reference or failing later at execution

#### Scenario: A filter over an enrichment column of the read source is accepted

- **WHEN** a pipeline declares `inputs: ["dial_usage_log"]` and a `filter` of
  `length("usage_client_identity.client_session_id") > 0`, where `usage_client_identity` is an `ACTIVE`
  enrichment of `dial_usage_log`
- **THEN** the pipeline is accepted, and the scan and group-assembly statements emit the grain join
  for that enrichment

#### Scenario: A vars entry over an enrichment column is accepted

- **WHEN** a pipeline declares a `transform.inputs` entry bound to `"usage_client_identity.client_type"`
- **THEN** the pipeline is accepted, and the binding is stored under that qualified name

#### Scenario: A vars entry naming no entity field is rejected

- **WHEN** a pipeline declares a `transform.inputs` entry bound to a column reachable on neither the read
  source nor its `ACTIVE` enrichments
- **THEN** the request is rejected with HTTP 422 and error code `pipeline_validation_failed`

#### Scenario: A missing model on an llm declaration is rejected

- **WHEN** a declaration's `transform.type` is `llm` and its `model` is blank or absent
- **THEN** the request is rejected with HTTP 422 and error code `pipeline_validation_failed`

#### Scenario: Disallowed trigger kind is rejected

- **WHEN** a pipeline declares a `trigger.kind` outside `{schedule, group}` (e.g.
  `push`), or declares `group` for a `transform.type: sql`
- **THEN** the request is rejected with HTTP 422 and error code `pipeline_validation_failed`

#### Scenario: The retired on_ingest trigger kind is refused naming its replacement

- **WHEN** `POST /v1/pipelines` or `PATCH /v1/pipelines/{name}` declares `trigger.kind: "on_ingest"`,
  armed or not
- **THEN** the request is rejected with HTTP 422 and error code `pipeline_validation_failed`, the
  message naming `on_ingest` as retired and `schedule` as the row-grain trigger to declare instead,
  and nothing is persisted

#### Scenario: Unparseable JSONata expression is rejected

- **WHEN** any `transform.inputs` or resolved-output JSONata expression of an `llm` pipeline fails to parse
- **THEN** the request is rejected with HTTP 422 and error code `pipeline_validation_failed`

#### Scenario: A sql pipeline is validated without a model or JSONata

- **WHEN** a pipeline declares `transform.type: sql`, carrying no `model` and no JSONata
- **THEN** the model and JSONata checks are skipped, the `sql` expressions are validated instead,
  and a well-formed declaration is accepted

#### Scenario: A group key not resolving to the target grain is rejected

- **WHEN** a `group` pipeline declares a `trigger.group_by` that neither equals the target
  enrichment's grain key nor is the qualified flat name of an enrichment column whose last segment
  is that grain key
- **THEN** the request is rejected with HTTP 422 and error code `pipeline_validation_failed`

#### Scenario: A group key or readiness declaration on a non-group trigger is rejected

- **WHEN** a `schedule` pipeline declares `trigger.group_by` or `trigger.ready_when`
- **THEN** the request is rejected with HTTP 422 and error code `pipeline_validation_failed`

#### Scenario: An unparseable or non-boolean readiness signal is rejected

- **WHEN** a `group` pipeline's `trigger.ready_when.signal` fails to parse, is not boolean,
  references columns reachable on neither the read source nor its `ACTIVE` enrichments, or uses a
  join/subquery/CTE
- **THEN** the request is rejected with HTTP 422 and error code `pipeline_validation_failed`

#### Scenario: An unparseable readiness duration or non-positive ceiling is rejected

- **WHEN** a `group` pipeline's `trigger.ready_when.idle`/`max_staleness` is not a parseable
  duration, or its `cost_ceiling` is zero or negative
- **THEN** the request is rejected with HTTP 422 and error code `pipeline_validation_failed`

#### Scenario: A readiness declaration with no condition is rejected

- **WHEN** a `group` pipeline's `trigger.ready_when` declares none of `signal`, `idle`, or
  `max_staleness`
- **THEN** the request is rejected with HTTP 422 and error code `pipeline_validation_failed`

#### Scenario: A group pipeline referencing a sensitive column is accepted for an entitled author

- **WHEN** a `FULL_ADMIN` caller whose roles carry no entry narrowing its columns on the read source (or any caller
  in `none` mode) arms or previews a `group` pipeline whose `trigger.ready_when.signal` or `filter` references a
  `sensitive` column of the pipeline's read source
- **THEN** the pipeline is accepted

#### Scenario: A caller who may not see sensitive columns cannot author the declaration at all

- **GIVEN** a caller holding `REGISTRY_ADMIN` and no role that reads the pipeline's read source, so it is judged
  there as a `non_sensitive` reader
- **WHEN** it arms or previews the same declaration
- **THEN** the request is refused with HTTP 403 `column_not_entitled`, and the pipeline is left as it was
- **AND WHEN** it saves the same declaration on a pipeline that stays disabled
- **THEN** the write is accepted, and the refusal arrives when the declaration is armed or previewed

#### Scenario: A FULL_ADMIN author may store the same declaration while it stays disabled

- **WHEN** a `FULL_ADMIN` caller saves the same declaration with `enabled: false`
- **THEN** the write is accepted and nothing is read from the sensitive column, because a disabled
  pipeline is never scheduled and its derivation reads the target's column list only

#### Scenario: A folded legacy declaration passes the gate on enable

- **WHEN** an `enrich` pipeline whose `transform` carries `output_vars` and no `outputs` is enabled
- **THEN** the gate resolves its outputs through the single accessor, finds them, validates them
  against the target, and accepts

#### Scenario: A declaration with no resolvable output at all is refused when it arms

- **WHEN** a write leaves a pipeline armed whose `transform` carries neither `outputs` nor
  `output_vars`
- **THEN** the request is rejected with HTTP 422 `pipeline_validation_failed` naming the absent
  outputs, and the pipeline is left as it was

#### Scenario: The same declaration is stored while the pipeline stays disabled

- **WHEN** `POST /v1/pipelines` or `PATCH /v1/pipelines/{name}` stores that declaration with the
  pipeline disabled
- **THEN** the write is accepted and the declaration is stored as given, because an author who has
  not written the outputs yet is at a stage rather than in error

#### Scenario: Arming a declaration missing several members names one of them

- **WHEN** a write arms a pipeline whose declaration is missing several independent members — no
  trigger kind and no resolvable output, say
- **THEN** the request is rejected with HTTP 422 `pipeline_validation_failed` naming one of them, and
  the pipeline is left as it was; the remaining member is named by the next attempt to arm it

#### Scenario: A non-arming write never erases the derived mapping

- **WHEN** a disabled pipeline whose `output_bindings` are derived and stored is patched with a
  declaration whose outputs do not resolve against the target
- **THEN** the write is accepted, the previously derived mapping is kept rather than replaced with an
  empty one, and the columns that pipeline writes stay protected against drop and rename

#### Scenario: A sql expression naming an unknown source column is refused when it arms or is previewed

- **WHEN** a write arms a pipeline, or a disabled pipeline is previewed, whose `sql` transform's
  expression references a column the pipeline's read source does not have
- **THEN** the request is rejected with HTTP 422 `pipeline_validation_failed` naming the expression
  and the column, rather than at the next materialize

### Requirement: Sensitive-column entitlement

A pipeline SHALL reference only columns the caller is permitted to use, in its `filter`, `bound` input
bindings, `trigger.group_by`, `ready_when.signal`, `member_select` policy and `sql` output expressions,
and in the target's grain key. `trigger.group_by` and the grain key are named because they were
once the two references that joined the gate's reference set unexamined, and both are copied into the
target: the grain key is read by every derivation and stored as the target's key, so a sensitive one is
copied into the target on every row. A column SHALL be usable in a pipeline only by a caller whose
effective read-column policy on **the table that owns the column** admits it (see `table-access-control`, "Column
visibility by caller role") — for an enrichment's column, the policy of its source under the qualified name
`<enrichment>.<column>`, a `non_sensitive` selector judging it by the enrichment column's own `sensitive` flag (see
`table-access-control`, "An enrichment's read-side access is its source's") — or any caller when `security.mode` is
`none` — mirroring the filter
applied on the query surface, which is likewise decided per owning table. A `sensitive` column is therefore
usable by a caller whose governing roles admit it through the `all` selector or an explicit list naming it, and
not by one they confine to `non_sensitive`; an explicit list admits exactly the columns it names, so a column it
omits is refused whether or not it is `sensitive`. A caller with no read-governing role on the owning table — an
author holding only `REGISTRY_ADMIN`, say — SHALL be judged there as a `non_sensitive` reader. A pipeline
referencing a column by a caller not so entitled SHALL be rejected with HTTP 403 `column_not_entitled`; no
separate clearance and no separate code apply to a `sensitive` column.

**This is now a second, independent requirement on the author, and that is a change.** While register
and enable were full-admin-only, a legitimately authorized author always satisfied the entitlement check
as a side effect; register and enable now require `REGISTRY_ADMIN`, which confers no table privilege at
all. So an author mapped to `REGISTRY_ADMIN` alone is refused `403 column_not_entitled` on a
sensitive-referencing declaration where the same authority previously always succeeded, and must also carry a
role that reads the read source — globally or by a grant — with `columns` admitting that column: the `all`
selector, or an explicit list naming it. That is the point of separating the
two: authoring what a pipeline computes and being entitled to the values it reads are different
authorities, and the second is now grantable per table rather than only as part of a bundle. The same rule SHALL be re-applied on the
runner's read path (see the enrichment scan): a scan whose projection includes a column the scanning caller's
effective read-column policy excludes SHALL be rejected with the same status and code, so a
runner without that entitlement cannot read the column even though the stored declaration
references it.

The author's entitlement is checked when the gate runs and is **not** re-checked afterwards: an enabled
pipeline keeps running as declared even if a column it reads is later marked `sensitive`, or its author
loses the entitlement. No approval is stored for a later read to be compared against. This is a deliberate
scope decision. An operator who marks a column `sensitive` and wants its derived copies stopped disables
the pipelines that read it; enabling one again runs the gate against whoever enables it.

#### Scenario: Sensitive reference by an entitled caller is accepted

- **WHEN** a caller whose effective read-column policy on the read source is the `all` selector (or any caller in
  `none` mode) registers a pipeline whose filter or bound input binding references a `sensitive`-flagged source
  column
- **THEN** the entitlement check passes

#### Scenario: Sensitive reference by a non-entitled caller is rejected

- **WHEN** a caller whose effective read-column policy on the read source is `non_sensitive`, or who has no role
  reading the read source, references a `sensitive`-flagged source column in a pipeline's filter or a bound input
  binding
- **THEN** the request is rejected with HTTP 403 and error code `column_not_entitled`

#### Scenario: Non-sensitive reference is accepted

- **WHEN** a caller whose effective read-column policy on the read source is `non_sensitive`, or who has no role
  reading the read source, registers a pipeline whose filter and bound bindings reference only non-`sensitive`
  source columns
- **THEN** the entitlement check passes

#### Scenario: Editing a transform re-runs the full gate

- **GIVEN** an enabled `sql` pipeline whose target carries no `sensitive` column
- **WHEN** a caller holding `REGISTRY_ADMIN` whose effective read-column policy on the read source excludes a
  `sensitive` column of it
  patches its `transform` so an output expression reads that column
- **THEN** the patch is rejected `403 column_not_entitled`, and the stored declaration is
  unchanged — the expression lives on the pipeline row, so there is no way to change what a stored
  pipeline reads that bypasses this gate

#### Scenario: An explicit list admits exactly the columns it names

- **GIVEN** a read source with non-`sensitive` columns `model` and `project_id` and a `sensitive` column `user_email`,
  and a caller holding `REGISTRY_ADMIN` whose only role reading the source carries `read` and `columns`
  `["model", "user_email"]`
- **WHEN** it registers an enabled pipeline whose `filter` references `user_email` and `model`
- **THEN** the entitlement check passes, with no further clearance
- **AND WHEN** it registers an enabled pipeline whose `filter` references `project_id`
- **THEN** the request is rejected with HTTP 403 and error code `column_not_entitled`

### Requirement: Sensitive-column entitlement crosses the grain join

The sensitive-column rule SHALL apply to an enrichment column exactly as it applies to a read-source
column. A column of an `ACTIVE` enrichment of the pipeline's read source SHALL be
referenceable only by a caller whose effective read-column policy on that enrichment admits it — which is the
policy of the enrichment's **source**, naming the column `<enrichment>.<column>`, with a `non_sensitive` selector
judging it by the enrichment column's own `sensitive` flag (see `table-access-control`, "An enrichment's read-side
access is its source's") — and a reference by any other caller SHALL be rejected with HTTP 403
`column_not_entitled`.

Every enrichment of the read source therefore shares the read source's entitlement: a caller whose read source policy
is `all` is entitled to every column of each of its enrichments, one confined to `non_sensitive` to their
non-`sensitive` columns, and one holding an explicit list to the qualified names that list carries.
The rule is kept as its own requirement because an enrichment column's entitlement is still decided on the table the
enrichment hangs off, which, for an enrichment reached through the read source's grain join, is the read source.

Because such a column is **hidden** from a non-entitled caller's schema view rather than forbidden
to it, a governed fragment naming one fails to parse for that caller. That failure SHALL be
re-attributed to HTTP 403 `column_not_entitled` rather than reported as HTTP 422
`pipeline_validation_failed`: the pipeline is not malformed, the caller is not entitled, and the
contract promises the 403.

A column the caller's effective read-column policy excludes (see
[table-access-control](../table-access-control/spec.md), "Column visibility by caller role") — on the read source, or
on an enrichment, named in the source's entries as `<enrichment>.<column>`; a `sensitive` column a `non_sensitive`
selector excludes as much as a column an explicit list omits — is hidden from its schema view the same way. A
reference to one SHALL be refused with HTTP 403 `column_not_entitled`, and a governed fragment's parse failure SHALL
be re-attributed to `column_not_entitled` when the read source or one of its active enrichments has a column hidden
from the caller by its effective read-column policy, independent of the order those tables are visited in. A parse
failure SHALL be reported as `422 pipeline_validation_failed` only to a caller from whom no column of those tables is
hidden.
A caller with no read-governing role on the read source is not narrowed by another role's column policies, and is
judged there as a `non_sensitive` reader (see table-access-control, "Pipeline paths refuse a hidden
column"), so a `sensitive` column of the read source or of one of its enrichments is hidden from it.

The pipeline governs **who may reference** the column, and nothing more. A derived enrichment column
SHALL NOT inherit sensitivity from an enrichment column any more than it does from a source column —
the existing "Runner identity and derived-column sensitivity posture" requirement applies unchanged,
and this capability SHALL NOT introduce an exception to it for a value that happens to arrive
through a grain join. Controlling a derived column's exposure remains the enrichment author's
decision, taken by declaring that target column `sensitive`.

#### Scenario: A sensitive enrichment column is accepted for an entitled author

- **WHEN** a caller whose effective read-column policy on that enrichment's source is the `all` selector (or any
  caller in `none` mode)
  registers a pipeline referencing a `sensitive` column of an `ACTIVE` enrichment of its read source
- **THEN** the pipeline is accepted

#### Scenario: A sensitive enrichment column is refused for a non-entitled author

- **WHEN** a caller confined to `non_sensitive` on that enrichment's source, or with no role reading it, registers
  the same declaration
- **THEN** the request is rejected with HTTP 403 and error code `column_not_entitled`, not
  with HTTP 422 reporting an unknown column

#### Scenario: A derived column does not inherit an enrichment column's sensitivity

- **WHEN** a `type=sql` pipeline's output expression reads a `sensitive` enrichment column and binds
  the result to a target column that is not itself `sensitive`
- **THEN** the pipeline is accepted and the target column's `sensitive` flag is left as the table
  author declared it, exactly as for a `sensitive` column of the read source — an enrichment column
  reached through the grain join is governed no differently from one the source declares

#### Scenario: An enrichment's sensitive column is referenceable with the source's entitlement

- **GIVEN** a read source with an `ACTIVE` enrichment carrying a `sensitive` column
- **WHEN** a caller whose only role reading the read source carries `read` and `columns` `{"selector": "all"}`
  registers a pipeline whose filter references `"<enrichment>.<column>"`
- **THEN** the entitlement check passes
- **AND WHEN** a caller whose only role reading the read source carries `read` and `columns`
  `{"selector": "non_sensitive"}` registers the same pipeline
- **THEN** the request is rejected with HTTP 403 and error code `column_not_entitled`
- **AND WHEN** a caller whose only role reading the read source carries `read` and an explicit `columns` list naming
  `"<enrichment>.<column>"` registers the same pipeline
- **THEN** the entitlement check passes, with no further clearance

#### Scenario: An enrichment column hidden by the source's column policy is refused

- **GIVEN** a read source with an `ACTIVE` enrichment `e`, and a caller holding `TABLE_READ` on the
  read source whose only governing role's `columns` list does not name `e.label`
- **WHEN** it registers a pipeline whose filter references `"e.label"`
- **THEN** the request is rejected with HTTP 403 and error code `column_not_entitled`, not with HTTP 422

### Requirement: Runner identity and derived-column sensitivity posture

The Enrichment Runner SHALL hold `TABLE_READ` on a pipeline's read source, with an effective read-column policy
there that admits every column the pipeline reads — for a pipeline that references a `sensitive` column of it, the
`all` selector or an explicit list naming that column — each globally or **granted on that table**. The entitlement
check itself is unchanged: it is applied at pipeline registration and again at every read/derive egress,
against the **calling** identity, per owning table.

What changed is that a narrower grant now exists. The original least-privilege stance ("per-target grants
only, no global admin") was superseded for these pipelines only because `SensitiveColumnAccess` admitted
nothing but the full administrative role; with read-column policies stated per table entry, a runner operating a
sensitive-touching pipeline needs `REGISTRY_READ` for the sync feed plus two per-table grants —
`read` on the read source, its entry's `columns` admitting the columns the pipeline reads, and `write` on
the target — and no global authority at all. The
least-privilege stance therefore stands for every pipeline again.

What bounds such a runner is unchanged, and no longer has to carry the argument alone: the surface stays
pipeline-scoped in both directions: a scan projects only declaration-referenced columns, a
group fetch returns only the pipeline's membership, and a write-back rejects any column outside the
pipeline's declared outputs — the entitlement changes *which columns a pipeline may reference*, not
*which pipelines the runner may operate*. The per-table `read` grant with its `columns` **is** the narrower
sensitive grant this requirement named as a deferred follow-up; a per-pipeline one remains out of
scope.

Derived enrichment columns SHALL NOT inherit sensitivity. A pipeline whose filter, input bindings, or
`sql` expressions reference a `sensitive` source column and whose output bindings target a
**non-`sensitive`** enrichment column SHALL be accepted as registered: the system SHALL NOT mark the
target column `sensitive` as a side effect, and SHALL NOT reject the pipeline. Pipeline registration never
mutates catalog metadata, because doing so would silently change which callers can read an existing
column. The consequence is explicit and accepted: a value derived from sensitive data can be readable
by callers who may not read its source. Controlling that is the enrichment author's decision, taken by
declaring the target column `sensitive` when defining the enrichment's schema
(`POST /v1/tables/{name}/schema`) or by patching it later (`PATCH /v1/tables/{name}/schema`).

#### Scenario: A pipeline deriving a non-sensitive column from a sensitive source is accepted unchanged

- **WHEN** a `FULL_ADMIN` caller registers a pipeline whose expression or filter reads a `sensitive`
  source column and whose output binding targets a non-`sensitive` enrichment column
- **THEN** the pipeline is accepted, and the target column's `sensitive` flag is left exactly as the
  table author declared it

#### Scenario: A non-entitled runner cannot operate a sensitive-referencing pipeline

- **WHEN** a caller whose effective read-column policy on the read source is `non_sensitive` invokes any
  pipeline-scoped read or derive path for a pipeline referencing a `sensitive` source column
- **THEN** the request is rejected with HTTP 403 and error code `column_not_entitled`

#### Scenario: A runner granted a sensitive column by list operates the pipeline

- **GIVEN** a pipeline whose `filter` references the `sensitive` column `user_email` of its read source, and a runner
  identity holding `REGISTRY_READ`, `write` on the target and, on the read source, `read` with a `columns` list naming
  every column the pipeline reads, `user_email` included
- **WHEN** it scans the pipeline
- **THEN** the scan proceeds, with no further clearance and no global privilege

### Requirement: A computed field may be bound as a transform input and nowhere else

A `transform.inputs` entry's `column` SHALL be allowed to name a computed field of the read source's entity —
`dial_usage_log_payload.request_body_full` or `dial_usage_log_payload.request_body_rebuild` (see the data-sync
capability, "A rebuilt request body is readable beside the stored one") — under the entry's existing resolution
and its existing sensitive-column entitlement check, which SHALL admit the field only to a caller whose effective
read-column policy admits every stored column whose values it returns — `dial_usage_log_payload.request_body` and
`dial_usage_log_payload.request_cache_control` — so a `non_sensitive` reader is refused it when either is
`sensitive`, and an explicit list must name both (see `table-access-control`, "Column visibility by caller role"). A
computed field is nullable, so the rule that an enrichment-sourced value is
readable only where absence is representable SHALL admit it.

Every other place a declaration names a column SHALL refuse a computed field with HTTP 422
`pipeline_validation_failed`, naming the field and stating that it can only be bound as a transform input: `filter`,
`trigger.ready_when.signal`, `trigger.member_select.prefer_sql`, `trigger.member_select.order_by`,
`trigger.group_by`, and a `sql` transform's output expressions. The refusal SHALL apply when a declaration is
created, patched, previewed or imported, a write that leaves the pipeline disabled included: it is a check by name,
like the trigger contradictions refused on every write, because no further authoring makes such a declaration valid
and the data plane reads a draft as stored. A name inside a fragment's string literal or comment is not a reference.
Being by name, it SHALL NOT depend on the caller's entitlement, and it SHALL precede the sensitive-column entitlement
check, which governs the one accepted place: a caller not entitled to the field is refused binding it in
`transform.inputs` exactly as binding `request_body` is.

The scan and group-assembly reads SHALL refuse, with the same 422, a stored declaration whose
`trigger.member_select.order_by` or `trigger.group_by` names a computed field (its fragments are refused by name when
they are parsed), so a declaration stored before this refusal existed is never ranked or grouped by the value a
statement reads in the field's place.

#### Scenario: Binding the rebuilt body is accepted

- **WHEN** an entitled author declares a `transform.inputs` entry `{"conversation": {"column":
  "dial_usage_log_payload.request_body_full"}}` on a pipeline reading `dial_usage_log`
- **THEN** the pipeline is accepted and the binding is stored under that qualified name

#### Scenario: A computed field in a filter is refused

- **WHEN** a declaration's `filter` reads `"dial_usage_log_payload.request_body_rebuild" = 'rebuilt'`
- **THEN** the request is rejected with HTTP 422 `pipeline_validation_failed` naming the field

#### Scenario: Ranking members by a computed field is refused

- **WHEN** a group declaration's `trigger.member_select.order_by` names `dial_usage_log_payload.request_body_full`
- **THEN** the request is rejected with HTTP 422 `pipeline_validation_failed` naming the field

#### Scenario: A draft cannot store a computed ranking

- **WHEN** a registration with `"enabled": false`, or a patch leaving the pipeline disabled, declares
  `trigger.member_select.order_by` naming `dial_usage_log_payload.request_body_full`
- **THEN** the request is rejected with HTTP 422 `pipeline_validation_failed` naming the field, and nothing is stored

#### Scenario: A field named in a literal is no reference

- **WHEN** a draft's `filter` reads `deployment = 'dial_usage_log_payload.request_body_full'`
- **THEN** the declaration is stored

#### Scenario: A stored computed ranking is not read

- **WHEN** a group pipeline stored with `trigger.member_select.order_by` naming a computed field is assembled
- **THEN** the read is refused with HTTP 422 `pipeline_validation_failed` naming the field, before any statement runs

#### Scenario: A sql transform cannot read a computed field

- **WHEN** a `type=sql` declaration's output expression reads `dial_usage_log_payload.request_body_full`
- **THEN** the request is rejected with HTTP 422 `pipeline_validation_failed` naming the field

#### Scenario: A non-entitled author cannot bind it

- **WHEN** `dial_usage_log_payload.request_body` is `sensitive`, and an author whose effective read-column policy on
  `dial_usage_log` is `non_sensitive` binds `dial_usage_log_payload.request_body_full`
- **THEN** the request is refused exactly as binding `dial_usage_log_payload.request_body` is

#### Scenario: Sensitive markers make the rebuilt body sensitive

- **WHEN** `dial_usage_log_payload.request_body` is not `sensitive`, `dial_usage_log_payload.request_cache_control`
  is, and an author whose effective read-column policy on `dial_usage_log` is `non_sensitive` binds
  `dial_usage_log_payload.request_body_full`
- **THEN** the request is rejected with HTTP 403 `column_not_entitled`
- **AND WHEN** the author's only role reading `dial_usage_log` instead carries a `columns` list naming
  `dial_usage_log_payload.request_body` but not `dial_usage_log_payload.request_cache_control`
- **THEN** the request is rejected with HTTP 403 `column_not_entitled`
- **AND WHEN** that list names both columns
- **THEN** the binding passes the entitlement check

### Requirement: Registry reads and writes are authorized by registry privileges

The **pipeline registry** SHALL be authorized by privilege rather than by application role.
Reading it, the runner's pipeline sync feed included, SHALL require `REGISTRY_READ`. An enrichment's
definition is authored on its pipeline as `transform`, so authoring it is `REGISTRY_ADMIN` on the
pipeline surface. The pipeline endpoints the sync feed and the ENRICH declaration share with the
aggregate kind are specified once, in [aggregate-pipeline](../aggregate-pipeline/spec.md).

`REGISTRY_READ` SHALL NOT confer any table privilege: an identity holding it may enumerate pipelines
without being able to read the tables they reference. Conversely a table privilege SHALL
NOT confer `REGISTRY_READ`.

Registry payloads name columns — a pipeline's `filter_sql`, `group_by`, `member_select` and
`ready_when`, and the `transform`'s request template — and the service SHALL NOT redact them.
`REGISTRY_READ` therefore discloses column names, consistent with column names not being secret;
column **values** remain governed by the table privileges, with one registry-level exception: a pipeline's cursor and
position members (`state.cursor_version`, `state.cursor_identity`, `state.materialized_through_version`,
`state.materialized_through_identity`, `state.clamp.cursor_version`, `state.clamp.cursor_identity`) carry version and
identity values of its input and are returned to every `REGISTRY_READ` holder regardless of table privileges, sensitive
flags and column policies; `REGISTRY_READ` is the privilege that governs them (see
[table-access-control](../table-access-control/spec.md), "Pipeline paths refuse a hidden column").

#### Scenario: Registry read does not confer table read

- **WHEN** a caller holding `REGISTRY_READ` and no table privilege lists pipelines and then queries the
  source one of those pipelines reads
- **THEN** the pipeline listing succeeds and the query reports an unknown entity

#### Scenario: Authoring requires REGISTRY_ADMIN

- **WHEN** a caller holding `REGISTRY_READ` but not `REGISTRY_ADMIN` registers a pipeline
- **THEN** the response is `403 forbidden`

#### Scenario: The sync feed needs only REGISTRY_READ

- **WHEN** an Enrichment Runner holding `REGISTRY_READ` and per-table grants requests the pipeline sync
  feed
- **THEN** the feed is returned, and the runner needs no bundle conferring global table read
